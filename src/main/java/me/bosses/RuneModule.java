package me.bosses;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityDismountEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.*;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.bukkit.util.Vector;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Runes: gemstones dropped by the Rune Bearer. Drag one onto a weapon and right click to apply it.
 * Strength and Range are passives, Magic, Stun and Equestrian are right click abilities.
 * Everything is configured in runes.yml. The Rune Bearer itself is in RuneBearers.
 */
final class RuneModule implements Listener {
    private static final class Mount {
        final SkeletonHorse horse;
        final int slot;
        final ItemStack stashed;      // the item the Ghost Spear replaced, null if it used an empty hotbar slot
        final long until;
        BukkitRunnable task;
        Mount(SkeletonHorse horse, int slot, ItemStack stashed, long until) {
            this.horse = horse; this.slot = slot; this.stashed = stashed; this.until = until;
        }
    }

    final BossPlugin plugin;
    YamlConfiguration cfg;
    RuneBearers bearers;
    /** The Rune Reroll recipe as /recipe shows it; null result if runes.yml has a bad recipe. */
    private ItemStack[] recipeGrid = new ItemStack[9];
    private ItemStack recipeResult;

    private final NamespacedKey runeKey, weaponKey, loreKey, rerollKey, spearKey, rangeMod, recipeKey;
    private final Map<UUID, EnumMap<Rune, Long>> cooldown = new HashMap<>();
    private final Map<UUID, Long> stunned = new HashMap<>();
    private final Map<UUID, Mount> mounts = new HashMap<>();
    private BukkitRunnable rangeTask, orbTask;

    RuneModule(BossPlugin plugin) {
        this.plugin = plugin;
        runeKey = new NamespacedKey(plugin, "rune");
        weaponKey = new NamespacedKey(plugin, "weapon_runes");
        loreKey = new NamespacedKey(plugin, "rune_lore_lines");
        rerollKey = new NamespacedKey(plugin, "rune_reroll");
        spearKey = new NamespacedKey(plugin, "ghost_spear");
        rangeMod = new NamespacedKey(plugin, "rune_range");
        recipeKey = new NamespacedKey(plugin, "rune_reroll_recipe");
    }

    // ================================================================ lifecycle

    void enable() {
        load();
        bearers = new RuneBearers(plugin, this);
        Bukkit.getPluginManager().registerEvents(this, plugin);
        Bukkit.getPluginManager().registerEvents(bearers, plugin);
        registerRecipe();
        bearers.start();
        rangeTask = new BukkitRunnable() {
            @Override public void run() { tickRange(); }
        };
        rangeTask.runTaskTimer(plugin, 10L, 4L);
        orbTask = new BukkitRunnable() {
            @Override public void run() { orbTick(); }
        };
        orbTask.runTaskTimer(plugin, 10L, 1L);
    }

    void reload() {
        load();
        registerRecipe();
        bearers.restart();
    }

    void disable() {
        if (rangeTask != null) rangeTask.cancel();
        if (orbTask != null) orbTask.cancel();
        for (Orbs o : orbs.values()) hide(o);
        orbs.clear();
        for (ItemDisplay d : new ArrayList<>(flights)) d.remove();
        flights.clear();
        for (UUID id : new ArrayList<>(mounts.keySet())) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) endMount(p); else mounts.remove(id);
        }
        for (Player p : Bukkit.getOnlinePlayers()) applyRange(p, 0);
        if (bearers != null) bearers.shutdown();
        Bukkit.removeRecipe(recipeKey);
    }

    private void load() {
        File f = new File(plugin.getDataFolder(), "runes.yml");
        if (!f.exists()) plugin.saveResource("runes.yml", false);
        cfg = YamlConfiguration.loadConfiguration(f);
        try (InputStream in = plugin.getResource("runes.yml")) {
            if (in != null) cfg.setDefaults(YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8)));
        } catch (IOException ignored) { }
    }

    // ================================================================ config + text helpers

    private double num(Rune r, String key, double fallback) { return cfg.getDouble("runes." + r.id() + "." + key, fallback); }

    private ConfigurationSection section(Rune r) { return cfg.getConfigurationSection("runes." + r.id()); }

    private String color(Rune r) { return cfg.getString("runes." + r.id() + ".color", "&f"); }

    static String plain(Object o) {
        if (o instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())) return String.valueOf(n.longValue());
        if (o instanceof Number n) return String.format(Locale.ROOT, "%.1f", n.doubleValue());
        return String.valueOf(o);
    }

    private String fill(String line, ConfigurationSection s, String color) {
        String l = line.replace("{color}", color);
        if (s != null) for (String k : s.getKeys(false)) {
            if (s.isList(k) || s.isConfigurationSection(k)) continue;
            l = l.replace("{" + k + "}", plain(s.get(k)));
        }
        return l;
    }

    Component runeName(Rune r) { return BossPlugin.text(fill(cfg.getString("runes." + r.id() + ".name", r.id()), section(r), color(r))); }

    private List<Component> runeLore(Rune r) {
        List<Component> out = new ArrayList<>();
        for (String line : section(r).getStringList("lore")) out.add(BossPlugin.text(fill(line, section(r), color(r))));
        return out;
    }

    private void bar(Player p, String legacy) { p.sendActionBar(BossPlugin.text(legacy)); }

    private void give(Player p, ItemStack item) {
        p.getInventory().addItem(item).values().forEach(left -> p.getWorld().dropItem(p.getLocation(), left));
    }

    // ================================================================ items

    ItemStack runeItem(Rune r) {
        ItemStack item = new ItemStack(Material.AMETHYST_SHARD);
        ItemMeta m = item.getItemMeta();
        m.displayName(runeName(r));
        m.lore(runeLore(r));
        m.setItemModel(new NamespacedKey("bosses", r.model()));
        m.setEnchantmentGlintOverride(true);
        m.getPersistentDataContainer().set(runeKey, PersistentDataType.STRING, r.id());
        item.setItemMeta(m);
        return item;
    }

    ItemStack rerollItem(int amount) {
        ItemStack item = new ItemStack(Material.PRISMARINE_CRYSTALS, Math.max(1, amount));
        ItemMeta m = item.getItemMeta();
        m.displayName(BossPlugin.text(cfg.getString("reroll.name", "&bRune Reroll")));
        List<Component> lore = new ArrayList<>();
        for (String l : cfg.getStringList("reroll.lore")) lore.add(BossPlugin.text(l));
        m.lore(lore);
        m.setItemModel(new NamespacedKey("bosses", "rune_reroll"));
        m.setEnchantmentGlintOverride(true);
        m.getPersistentDataContainer().set(rerollKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(m);
        return item;
    }

    Rune runeOf(ItemStack item) {
        if (item == null || item.getType().isAir() || !item.hasItemMeta()) return null;
        return Rune.find(item.getItemMeta().getPersistentDataContainer().get(runeKey, PersistentDataType.STRING));
    }

    boolean isReroll(ItemStack item) {
        return item != null && !item.getType().isAir() && item.hasItemMeta()
                && item.getItemMeta().getPersistentDataContainer().has(rerollKey, PersistentDataType.BYTE);
    }

    private boolean isGhostSpear(ItemStack item) {
        return item != null && !item.getType().isAir() && item.hasItemMeta()
                && item.getItemMeta().getPersistentDataContainer().has(spearKey, PersistentDataType.BYTE);
    }

    private boolean isWeapon(ItemStack item) {
        if (item == null || item.getType().isAir()) return false;
        String n = item.getType().name();
        for (String w : cfg.getStringList("apply.weapons")) {
            String t = w.toUpperCase(Locale.ROOT);
            if (n.equals(t) || n.endsWith("_" + t)) return true;
        }
        return false;
    }

    /** Chance (in percent, they do not have to add up to 100) of a rune in runes.yml under chances. */
    double weight(Rune r) {
        double fallback = switch (r) {
            case STRENGTH -> 20;
            case RANGE, STUN -> 30;
            case MAGIC, EQUESTRIAN -> 10;
        };
        return Math.max(0, cfg.getDouble("chances." + r.id(), fallback));
    }

    private Rune pick(List<Rune> pool) {
        double total = 0;
        for (Rune r : pool) total += weight(r);
        if (total <= 0) return pool.get(ThreadLocalRandom.current().nextInt(pool.size()));
        double roll = ThreadLocalRandom.current().nextDouble() * total;
        for (Rune r : pool) {
            roll -= weight(r);
            if (roll < 0) return r;
        }
        return pool.get(pool.size() - 1);
    }

    /** A random rune using the chances in runes.yml. The Rune Bearer drops runes with the same chances. */
    Rune randomRune() { return pick(List.of(Rune.values())); }

    // ================================================================ runes on weapons

    List<Rune> runesOf(ItemStack weapon) {
        List<Rune> out = new ArrayList<>();
        if (weapon == null || weapon.getType().isAir() || !weapon.hasItemMeta()) return out;
        String csv = weapon.getItemMeta().getPersistentDataContainer().get(weaponKey, PersistentDataType.STRING);
        if (csv == null || csv.isEmpty()) return out;
        for (String s : csv.split(",")) { Rune r = Rune.find(s); if (r != null) out.add(r); }
        return out;
    }

    private boolean has(ItemStack weapon, Rune r) { return runesOf(weapon).contains(r); }

    /** Writes the runes (and their lore, replacing the lore the old runes added) on the weapon. */
    private void writeRunes(ItemStack weapon, List<Rune> runes) {
        ItemMeta m = weapon.getItemMeta();
        List<Component> lore = m.lore() == null ? new ArrayList<>() : new ArrayList<>(m.lore());
        int old = m.getPersistentDataContainer().getOrDefault(loreKey, PersistentDataType.INTEGER, 0);
        // the old rune block starts with the blank line above "Rune: ..."; lore added after it must stay
        int at = lore.size();
        for (int i = 1; old > 0 && i < lore.size(); i++)
            if (PlainTextComponentSerializer.plainText().serialize(lore.get(i)).startsWith("Rune: ")) {
                at = i - 1;
                lore.subList(at, Math.min(lore.size(), at + old)).clear();
                break;
            }
        List<Component> after = new ArrayList<>(lore.subList(at, lore.size()));
        lore.subList(at, lore.size()).clear();
        int added = 0;
        for (Rune r : runes) {
            lore.add(BossPlugin.text(""));
            lore.add(BossPlugin.text("&7Rune: ").append(runeName(r)));
            List<Component> body = runeLore(r);
            // the last line of a rune's own lore is the "drag onto a weapon" hint, which does not belong here
            int n = Math.max(0, body.size() - 2);
            lore.addAll(body.subList(0, n));
            added += 2 + n;
        }
        lore.addAll(after);
        m.lore(lore.isEmpty() ? null : lore);
        if (runes.isEmpty()) {
            m.getPersistentDataContainer().remove(weaponKey);
            m.getPersistentDataContainer().remove(loreKey);
        } else {
            StringJoiner sj = new StringJoiner(",");
            runes.forEach(r -> sj.add(r.id()));
            m.getPersistentDataContainer().set(weaponKey, PersistentDataType.STRING, sj.toString());
            m.getPersistentDataContainer().set(loreKey, PersistentDataType.INTEGER, added);
        }
        weapon.setItemMeta(m);
    }

    private enum Applied { OK, ALREADY, FULL }

    private Applied apply(ItemStack weapon, Rune r) {
        List<Rune> on = runesOf(weapon);
        if (on.contains(r)) return Applied.ALREADY;
        // a weapon holds one rune: a second rune can never be put on top of it (the Bear Claw is separate and still works)
        if (!on.isEmpty()) return Applied.FULL;
        on.add(r);
        writeRunes(weapon, on);
        return Applied.OK;
    }

    /** What a reroll turns this rune into, using the chances in runes.yml. */
    Rune reroll(Rune old) {
        List<Rune> pool = new ArrayList<>(List.of(Rune.values()));
        if (!cfg.getBoolean("reroll.allow-same", false)) pool.remove(old);
        return pick(pool);
    }

    // ================================================================ inventory clicks: apply and reroll

    @EventHandler(priority = EventPriority.HIGH) public void onClick(InventoryClickEvent e) {
        Player p = (Player) e.getWhoClicked();
        // the Ghost Spear never leaves the player's inventory
        ItemStack cur = e.getCurrentItem(), cursor = e.getCursor();
        if (isGhostSpear(cur) || isGhostSpear(cursor)) {
            boolean inside = e.getView().getTopInventory().getType() == InventoryType.CRAFTING;
            if (!inside || e.getClick() == ClickType.DROP || e.getClick() == ClickType.CONTROL_DROP
                    || e.getSlotType() == InventoryType.SlotType.OUTSIDE) e.setCancelled(true);
            return;
        }

        if (cursor == null || cursor.getType().isAir() || cur == null || cur.getType().isAir()) return;

        Rune rune = runeOf(cursor);
        if (rune != null && isWeapon(cur) && e.getClick() == ClickType.RIGHT) {
            e.setCancelled(true);
            ItemStack weapon = cur;
            Applied res = apply(weapon, rune);
            switch (res) {
                case OK -> {
                    e.setCurrentItem(weapon);
                    ItemStack left = cursor.clone();
                    left.setAmount(left.getAmount() - 1);
                    p.setItemOnCursor(left.getAmount() <= 0 ? null : left);
                    p.playSound(p.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 1.5f, 1.2f);
                    p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, .6f, 1.6f);
                    bar(p, "&7Applied " + legacyName(rune) + "&7!");
                }
                case ALREADY -> bar(p, "&cThat weapon already has this rune.");
                case FULL -> bar(p, "&cThis weapon already has a rune.");
            }
            return;
        }
        if (isReroll(cursor) && runeOf(cur) != null && (e.getClick() == ClickType.LEFT || e.getClick() == ClickType.RIGHT)) {
            e.setCancelled(true);
            if (plugin.rerolls().rolling(p)) { bar(p, "&cYou are already rolling!"); return; }
            Rune made = reroll(runeOf(cur));
            ItemStack result = runeItem(made);
            if (cur.getAmount() <= 1) e.setCurrentItem(result);
            else {
                ItemStack rest = cur.clone();
                rest.setAmount(cur.getAmount() - 1);
                e.setCurrentItem(rest);
                give(p, result);
            }
            ItemStack left = cursor.clone();
            left.setAmount(left.getAmount() - 1);
            p.setItemOnCursor(left.getAmount() <= 0 ? null : left);
            plugin.rerolls().spinRune(p, made);
        }
    }

    /** The reveal after a rune reroll: sounds, sparkles and a message. */
    void rerollFx(Player p, Rune made) {
        p.playSound(p.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 1.5f, .8f);
        p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.3f);
        p.getWorld().spawnParticle(Particle.END_ROD, p.getLocation().add(0, 1.2, 0), 25, .4, .4, .4, .05);
        bar(p, "&7Rerolled into " + legacyName(made) + "&7!");
    }

    String legacyName(Rune r) {
        return fill(cfg.getString("runes." + r.id() + ".name", r.id()), section(r), color(r)) + "&r";
    }

    @EventHandler public void onDrag(InventoryDragEvent e) {
        if (isGhostSpear(e.getOldCursor()) && e.getView().getTopInventory().getType() != InventoryType.CRAFTING)
            e.setCancelled(true);
    }

    @EventHandler public void onDrop(PlayerDropItemEvent e) {
        if (isGhostSpear(e.getItemDrop().getItemStack())) e.setCancelled(true);
    }

    // ================================================================ right click: abilities

    @EventHandler public void onUse(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND || !e.getAction().isRightClick()) return;
        Player p = e.getPlayer();
        ItemStack item = p.getInventory().getItemInMainHand();

        // a reroll opens a menu: reroll your race or one of your runes
        if (isReroll(item)) {
            e.setCancelled(true);
            plugin.rerolls().openMenu(p);
            return;
        }
        if (runeOf(item) != null) { e.setCancelled(true); bar(p, "&7Drag this onto a weapon in your inventory and right click."); return; }

        List<Rune> runes = runesOf(item);
        if (runes.isEmpty()) return;
        org.bukkit.block.Block clicked = e.getClickedBlock();   // opening a chest or door is not an ability
        if (clicked != null && clicked.getType().isInteractable() && !p.isSneaking()) return;
        for (Rune r : runes) {
            if (r == Rune.STRENGTH || r == Rune.RANGE) continue;
            if (r == Rune.MAGIC) { magic(p); continue; }    // magic has no shared cooldown: each orb recharges on its own
            long left = cooldownLeft(p, r);
            if (left > 0) { bar(p, color(r) + "&l" + r.name().charAt(0) + r.name().substring(1).toLowerCase(Locale.ROOT)
                    + " &7on cooldown: &f" + ((left + 999) / 1000) + "s"); continue; }
            boolean used = switch (r) {
                case MAGIC -> magic(p);
                case STUN -> stun(p);
                case EQUESTRIAN -> equestrian(p);
                default -> false;
            };
            if (used) startCooldown(p, r);
        }
    }

    private long cooldownLeft(Player p, Rune r) {
        EnumMap<Rune, Long> map = cooldown.get(p.getUniqueId());
        Long ready = map == null ? null : map.get(r);
        return ready == null ? 0 : Math.max(0, ready - System.currentTimeMillis());
    }

    private void startCooldown(Player p, Rune r) {
        cooldown.computeIfAbsent(p.getUniqueId(), k -> new EnumMap<>(Rune.class))
                .put(r, System.currentTimeMillis() + (long) (num(r, "cooldown", 10) * 1000));
    }

    boolean targetable(Entity en, Player self) {
        return en instanceof LivingEntity le && en != self && !le.isDead()
                && !en.getScoreboardTags().contains(RuneBearers.VISUAL)
                && !(en instanceof ArmorStand)
                && !(en instanceof Player pl && pl.getGameMode() == GameMode.SPECTATOR)
                && !(mounts.containsKey(self.getUniqueId()) && mounts.get(self.getUniqueId()).horse == en);
    }

    // ---------------------------------------------------------------- strength + range

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player p)) return;
        if (e.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK
                && e.getCause() != EntityDamageEvent.DamageCause.ENTITY_SWEEP_ATTACK) return;
        if (!has(p.getInventory().getItemInMainHand(), Rune.STRENGTH)) return;
        e.setDamage(e.getDamage() * num(Rune.STRENGTH, "multiplier", 1.5));
    }

    private void tickRange() {
        int count = Math.max(1, (int) num(Rune.MAGIC, "projectiles", 5));
        for (Player p : Bukkit.getOnlinePlayers()) {
            ItemStack hand = p.getInventory().getItemInMainHand();
            applyRange(p, has(hand, Rune.RANGE) ? num(Rune.RANGE, "bonus", 1) : 0);
            boolean magic = has(hand, Rune.MAGIC);
            Orbs o = orbs.get(p.getUniqueId());
            if (o != null && o.disp.length != count) { hide(o); orbs.remove(p.getUniqueId()); o = null; }
            if (o == null && magic) { o = new Orbs(count); orbs.put(p.getUniqueId(), o); }
            if (o != null) o.holding = magic;
        }
    }

    /** Adds (or with 0 removes) the extra reach. Transient, so it never sticks after logout. */
    private void applyRange(Player p, double extra) {
        AttributeInstance reach = p.getAttribute(Attribute.ENTITY_INTERACTION_RANGE);
        if (reach == null) return;
        AttributeModifier old = null;
        for (AttributeModifier m : reach.getModifiers()) if (rangeMod.equals(m.getKey())) old = m;
        if (extra <= 0) { if (old != null) reach.removeModifier(old); return; }
        if (old != null && old.getAmount() == extra) return;
        if (old != null) reach.removeModifier(old);
        reach.addTransientModifier(new AttributeModifier(rangeMod, extra, AttributeModifier.Operation.ADD_NUMBER, EquipmentSlotGroup.ANY));
    }

    // ---------------------------------------------------------------- magic

    /** The orbs circling a player's head while they hold a weapon with the Magic rune. */
    private static final class Orbs {
        final ItemDisplay[] disp;
        final long[] back;          // 0 = ready, otherwise when the orb comes back
        boolean holding;
        long lastShot;
        double angle;
        Orbs(int n) { disp = new ItemDisplay[n]; back = new long[n]; }
    }

    private final Map<UUID, Orbs> orbs = new HashMap<>();
    private final Set<ItemDisplay> flights = new HashSet<>();

    private void hide(Orbs o) {
        for (int i = 0; i < o.disp.length; i++) {
            if (o.disp[i] != null && o.disp[i].isValid()) o.disp[i].remove();
            o.disp[i] = null;
        }
    }

    private ItemDisplay spawnOrb(Location at) {
        ItemStack item = new ItemStack(Material.PAPER);
        ItemMeta m = item.getItemMeta();
        m.setItemModel(new NamespacedKey("bosses", "magic_orb"));
        item.setItemMeta(m);
        return at.getWorld().spawn(at, ItemDisplay.class, d -> {
            d.setItemStack(item);
            d.setBillboard(Display.Billboard.CENTER);
            d.setBrightness(new Display.Brightness(15, 15));
            d.setTeleportDuration(1);
            d.setPersistent(false);
            d.setViewRange(.6f);
            float s = (float) num(Rune.MAGIC, "orb-size", .4);
            d.setTransformation(new Transformation(new Vector3f(), new Quaternionf(), new Vector3f(s, s, s), new Quaternionf()));
        });
    }

    /** Every tick: bring back recharged orbs and keep the ready ones spinning around the head of whoever holds the weapon. */
    private void orbTick() {
        long now = System.currentTimeMillis();
        double speed = num(Rune.MAGIC, "orbit-speed", .11), radius = num(Rune.MAGIC, "orbit-radius", .85);
        for (Iterator<Map.Entry<UUID, Orbs>> it = orbs.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<UUID, Orbs> en = it.next();
            Player p = Bukkit.getPlayer(en.getKey());
            Orbs o = en.getValue();
            if (p == null || !p.isOnline()) { hide(o); it.remove(); continue; }
            for (int i = 0; i < o.back.length; i++)
                if (o.back[i] != 0 && now >= o.back[i]) {
                    o.back[i] = 0;
                    if (o.holding) p.playSound(p.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, .6f, 1.8f);
                }
            if (!o.holding || p.isDead() || p.getGameMode() == GameMode.SPECTATOR) { hide(o); continue; }
            o.angle += speed;
            Location c = p.getEyeLocation().add(0, .3, 0);
            int n = o.disp.length;
            for (int i = 0; i < n; i++) {
                if (o.back[i] != 0) {
                    if (o.disp[i] != null && o.disp[i].isValid()) o.disp[i].remove();
                    o.disp[i] = null;
                    continue;
                }
                double a = o.angle + i * Math.PI * 2 / n;
                Location at = c.clone().add(Math.cos(a) * radius, Math.sin(o.angle * 2 + i) * .08, Math.sin(a) * radius);
                if (o.disp[i] == null || !o.disp[i].isValid()) o.disp[i] = spawnOrb(at);
                else o.disp[i].teleport(at);
            }
        }
    }

    /** Right click: one orb leaves your head and flies where you are looking. Each orb recharges on its own. */
    private boolean magic(Player p) {
        Orbs o = orbs.get(p.getUniqueId());
        if (o == null) return false;
        long now = System.currentTimeMillis();
        if (now - o.lastShot < (long) (num(Rune.MAGIC, "shot-delay", .3) * 1000)) return false;
        int idx = -1;
        for (int i = 0; i < o.back.length && idx < 0; i++) if (o.back[i] == 0 && o.disp[i] != null && o.disp[i].isValid()) idx = i;
        for (int i = 0; i < o.back.length && idx < 0; i++) if (o.back[i] == 0) idx = i;
        if (idx < 0) { bar(p, "&dYour orbs are recharging..."); return false; }
        o.lastShot = now;
        o.back[idx] = now + (long) (num(Rune.MAGIC, "recharge-seconds", 6) * 1000);
        ItemDisplay orb = o.disp[idx];
        o.disp[idx] = null;
        launch(p, orb);
        return false;
    }

    private void launch(Player p, ItemDisplay orb) {
        double damage = num(Rune.MAGIC, "damage-hearts", 2) * 2, speed = num(Rune.MAGIC, "speed", 1.4);
        double range = num(Rune.MAGIC, "range", 30);
        boolean bypass = cfg.getBoolean("runes.magic.armor-bypass", true);
        World w = p.getWorld();
        Location eye = p.getEyeLocation();
        Vector look = eye.getDirection();
        // the orb flies from your head to the spot you are aiming at
        RayTraceResult aim = w.rayTrace(eye, look, range, FluidCollisionMode.NEVER, true, .3, en -> targetable(en, p));
        Vector target = aim == null ? eye.toVector().add(look.clone().multiply(range)) : aim.getHitPosition();
        Location start = orb != null && orb.isValid() ? orb.getLocation() : eye.clone().add(look.clone().multiply(.8));
        Vector dir = target.clone().subtract(start.toVector());
        dir = dir.lengthSquared() < .01 ? look.clone() : dir.normalize();
        final Vector fly = dir;
        if (orb != null) flights.add(orb);
        w.playSound(eye, Sound.ENTITY_EVOKER_CAST_SPELL, 1.5f, 1.3f);
        Particle.DustOptions dust = new Particle.DustOptions(Color.fromRGB(0x9D4EDD), 1.3f);
        new BukkitRunnable() {
            Vector pos = start.toVector();
            double travelled;
            private void end() {
                if (orb != null) { if (orb.isValid()) orb.remove(); flights.remove(orb); }
                cancel();
            }
            @Override public void run() {
                Location from = pos.toLocation(w);
                RayTraceResult hit = w.rayTrace(from, fly, speed, FluidCollisionMode.NEVER, true, .3, en -> targetable(en, p));
                Vector stop = hit == null ? pos.clone().add(fly.clone().multiply(speed)) : hit.getHitPosition();
                double len = stop.clone().subtract(pos).length();
                for (double k = 0; k < len; k += .5) {
                    Location at = pos.clone().add(fly.clone().multiply(k)).toLocation(w);
                    w.spawnParticle(Particle.DUST, at, 1, 0, 0, 0, 0, dust);
                }
                if (orb != null && orb.isValid()) orb.teleport(stop.toLocation(w));
                if (hit != null) {
                    if (hit.getHitEntity() instanceof LivingEntity t) {
                        t.setNoDamageTicks(0);
                        if (bypass) Fx.hurt(t, damage, p); else t.damage(damage, p);
                    }
                    Location at = stop.toLocation(w);
                    w.spawnParticle(Particle.WITCH, at, 14, .25, .25, .25, .05);
                    w.playSound(at, Sound.ENTITY_ILLUSIONER_MIRROR_MOVE, 1f, 1.6f);
                    end();
                    return;
                }
                pos = stop;
                travelled += speed;
                if (travelled > range || !p.isOnline()) end();
            }
        }.runTaskTimer(plugin, 0L, 1L);
    }

    // ---------------------------------------------------------------- stun

    private boolean stun(Player p) {
        double range = num(Rune.STUN, "range", 20);
        Location eye = p.getEyeLocation();
        RayTraceResult hit = p.getWorld().rayTrace(eye, eye.getDirection(), range, FluidCollisionMode.NEVER, true, .6,
                en -> targetable(en, p));
        if (hit == null || !(hit.getHitEntity() instanceof LivingEntity t)) { bar(p, "&cNo target!"); return false; }
        int ticks = (int) (num(Rune.STUN, "duration", 1.5) * 20);
        stunEntity(t, ticks);
        p.getWorld().playSound(p.getLocation(), Sound.BLOCK_ANVIL_LAND, 1f, 1.7f);
        return true;
    }

    boolean isStunned(Entity e) {
        Long until = stunned.get(e.getUniqueId());
        return until != null && until > System.currentTimeMillis();
    }

    private void stunEntity(LivingEntity t, int ticks) {
        if (isStunned(t)) return;
        stunned.put(t.getUniqueId(), System.currentTimeMillis() + ticks * 50L);
        boolean aware = t instanceof Mob m && m.isAware();
        if (t instanceof Mob m) { m.setAware(false); m.setTarget(null); }    // no thinking, no attacking...
        if (!(t instanceof Player))                                          // ...and no walking, for every mob there is
            t.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, ticks + 4, 254, true, false, false));
        if (t instanceof Player tp) bar(tp, "&e&lStunned!");
        new BukkitRunnable() {
            int n;
            @Override public void run() {
                n += 2;
                if (!t.isValid() || n >= ticks) {
                    stunned.remove(t.getUniqueId());
                    if (t instanceof Mob m && t.isValid()) m.setAware(aware);
                    if (t.isValid() && !(t instanceof Player)) t.removePotionEffect(PotionEffectType.SLOWNESS);
                    cancel();
                    return;
                }
                Vector v = t.getVelocity();
                t.setVelocity(new Vector(0, Math.min(v.getY(), 0), 0));   // held in place, but gravity still works
                t.getWorld().spawnParticle(Particle.ELECTRIC_SPARK, t.getEyeLocation().add(0, .5, 0), 6, .3, .2, .3, .1);
            }
        }.runTaskTimer(plugin, 1L, 2L);
    }

    /** A stunned player cannot walk or jump (they can still look around). */
    @EventHandler public void onMove(PlayerMoveEvent e) {
        if (!isStunned(e.getPlayer())) return;
        Location from = e.getFrom(), to = e.getTo();
        if (to == null) return;
        double y = to.getY() > from.getY() && e.getPlayer().isOnGround() ? from.getY() : to.getY();
        e.setTo(new Location(to.getWorld(), from.getX(), y, from.getZ(), to.getYaw(), to.getPitch()));
    }

    // ---------------------------------------------------------------- equestrian

    private ItemStack ghostSpear() {
        Material mat = Material.matchMaterial("NETHERITE_SPEAR");
        ItemStack item = new ItemStack(mat == null ? Material.NETHERITE_SWORD : mat);
        ItemMeta m = item.getItemMeta();
        m.displayName(BossPlugin.gradient("Ghost Spear", 0xA8F0E4, 0x4F8FBA));
        m.addEnchant(Enchantment.SHARPNESS, (int) num(Rune.EQUESTRIAN, "spear-sharpness", 5), true);
        m.setUnbreakable(true);
        m.lore(List.of(BossPlugin.text("&7Summoned by the Equestrian Rune."), BossPlugin.text("&7It vanishes when the ride ends.")));
        m.getPersistentDataContainer().set(spearKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(m);
        return item;
    }

    private boolean equestrian(Player p) {
        if (mounts.containsKey(p.getUniqueId())) return false;
        PlayerInventory inv = p.getInventory();
        int slot = -1;
        for (int i = 0; i < 9; i++) { ItemStack it = inv.getItem(i); if (it == null || it.getType().isAir()) { slot = i; break; } }
        ItemStack stashed = null;
        if (slot < 0) {   // hotbar full: the main hand item is swapped out and comes back afterwards
            slot = inv.getHeldItemSlot();
            stashed = inv.getItem(slot).clone();
        }
        int seconds = (int) num(Rune.EQUESTRIAN, "duration", 30);
        p.leaveVehicle();
        Location at = p.getLocation();
        SkeletonHorse horse = p.getWorld().spawn(at, SkeletonHorse.class, h -> {
            h.setTamed(true);
            h.setOwner(p);
            h.setAdult();
            h.setPersistent(false);
            h.setRemoveWhenFarAway(false);
            h.setInvulnerable(true);
            h.getInventory().setSaddle(new ItemStack(Material.SADDLE));
            AttributeInstance speed = h.getAttribute(Attribute.MOVEMENT_SPEED);
            if (speed != null) speed.setBaseValue(num(Rune.EQUESTRIAN, "horse-speed", .35));
            AttributeInstance jump = h.getAttribute(Attribute.JUMP_STRENGTH);
            if (jump != null) jump.setBaseValue(num(Rune.EQUESTRIAN, "horse-jump", 1.0));
        });
        inv.setItem(slot, ghostSpear());
        inv.setHeldItemSlot(slot);
        horse.addPassenger(p);
        Mount m = new Mount(horse, slot, stashed, System.currentTimeMillis() + seconds * 1000L);
        mounts.put(p.getUniqueId(), m);
        p.getWorld().playSound(at, Sound.ENTITY_SKELETON_HORSE_AMBIENT, 2f, .7f);
        p.getWorld().playSound(at, Sound.ENTITY_WITHER_SPAWN, .5f, 1.8f);
        p.getWorld().spawnParticle(Particle.SOUL_FIRE_FLAME, at.clone().add(0, 1, 0), 40, .6, .8, .6, .05);
        m.task = new BukkitRunnable() {
            @Override public void run() {
                long left = m.until - System.currentTimeMillis();
                if (!p.isOnline() || p.isDead() || !horse.isValid() || left <= 0) { cancel(); endMount(p); return; }
                if (!horse.getPassengers().contains(p)) { cancel(); endMount(p); return; }   // got off: the ability ends
                bar(p, color(Rune.EQUESTRIAN) + "&lGhost Rider &7" + ((left + 999) / 1000) + "s");
                horse.getWorld().spawnParticle(Particle.SOUL, horse.getLocation().add(0, .6, 0), 2, .3, .2, .3, .01);
            }
        };
        m.task.runTaskTimer(plugin, 5L, 5L);
        return true;
    }

    /** Ends the ride: horse gone, spear gone, the swapped out item comes back. */
    void endMount(Player p) {
        Mount m = mounts.remove(p.getUniqueId());
        if (m == null) return;
        if (m.task != null) m.task.cancel();
        if (m.horse.isValid()) {
            m.horse.getWorld().spawnParticle(Particle.SOUL, m.horse.getLocation().add(0, 1, 0), 30, .4, .6, .4, .05);
            m.horse.remove();
        }
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < inv.getSize(); i++) if (isGhostSpear(inv.getItem(i))) inv.setItem(i, null);
        if (isGhostSpear(p.getItemOnCursor())) p.setItemOnCursor(null);
        if (m.stashed != null) {
            ItemStack there = inv.getItem(m.slot);
            if (there == null || there.getType().isAir()) inv.setItem(m.slot, m.stashed);
            else give(p, m.stashed);
        }
        p.playSound(p.getLocation(), Sound.ENTITY_SKELETON_HORSE_DEATH, 1f, 1.2f);
    }

    @EventHandler public void onDismount(EntityDismountEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        Mount m = mounts.get(p.getUniqueId());
        if (m == null || e.getDismounted() != m.horse) return;
        // sneaking gets you off the ghost horse and ends the ability (the spear and the horse vanish)
        if (p.isSneaking() || !p.isOnline() || p.isDead() || m.until <= System.currentTimeMillis()) {
            Bukkit.getScheduler().runTask(plugin, () -> endMount(p));
            return;
        }
        if (!cfg.getBoolean("runes.equestrian.allow-dismount", false)) e.setCancelled(true);
    }

    @EventHandler public void onHorseDeath(EntityDeathEvent e) {
        for (Map.Entry<UUID, Mount> en : new ArrayList<>(mounts.entrySet())) {
            if (en.getValue().horse != e.getEntity()) continue;
            e.getDrops().clear();
            Player p = Bukkit.getPlayer(en.getKey());
            if (p != null) endMount(p); else mounts.remove(en.getKey());
        }
    }

    @EventHandler public void onDeath(PlayerDeathEvent e) {
        Player p = e.getEntity();
        Mount m = mounts.get(p.getUniqueId());
        if (m == null) return;
        e.getDrops().removeIf(this::isGhostSpear);
        if (m.stashed != null) {
            if (e.getKeepInventory()) p.getInventory().setItem(m.slot, m.stashed);
            else e.getDrops().add(m.stashed);
        }
        Mount gone = mounts.remove(p.getUniqueId());
        if (gone.task != null) gone.task.cancel();
        if (gone.horse.isValid()) gone.horse.remove();
        if (e.getKeepInventory()) {
            PlayerInventory inv = p.getInventory();
            for (int i = 0; i < inv.getSize(); i++) if (isGhostSpear(inv.getItem(i))) inv.setItem(i, null);
            if (m.stashed != null) inv.setItem(m.slot, m.stashed);
        }
    }

    @EventHandler public void onQuit(PlayerQuitEvent e) {
        endMount(e.getPlayer());
        applyRange(e.getPlayer(), 0);
        cooldown.remove(e.getPlayer().getUniqueId());
        Orbs o = orbs.remove(e.getPlayer().getUniqueId());
        if (o != null) hide(o);
        stunned.remove(e.getPlayer().getUniqueId());
    }

    // ================================================================ recipe + /recipes

    private void registerRecipe() {
        Bukkit.removeRecipe(recipeKey);
        recipeGrid = new ItemStack[9];
        recipeResult = null;
        try {
            List<String> shape = cfg.getStringList("reroll.recipe.shape");
            ConfigurationSection ing = cfg.getConfigurationSection("reroll.recipe.ingredients");
            int amount = Math.max(1, cfg.getInt("reroll.recipe.amount", 1));
            ShapedRecipe r = new ShapedRecipe(recipeKey, rerollItem(amount));
            r.shape(shape.toArray(new String[0]));
            Map<Character, ItemStack> letters = new HashMap<>();
            if (ing != null) for (String k : ing.getKeys(false)) {
                Material mat = Material.matchMaterial(ing.getString(k, ""));
                if (mat == null || k.length() != 1) { plugin.getLogger().warning("Rune Reroll recipe: bad ingredient " + k); continue; }
                r.setIngredient(k.charAt(0), mat);
                letters.put(k.charAt(0), new ItemStack(mat));
            }
            Bukkit.addRecipe(r);
            ItemStack[] grid = new ItemStack[9];
            for (int row = 0; row < shape.size() && row < 3; row++)
                for (int col = 0; col < shape.get(row).length() && col < 3; col++) {
                    ItemStack it = letters.get(shape.get(row).charAt(col));
                    grid[row * 3 + col] = it == null ? null : it.clone();
                }
            recipeGrid = grid;
            recipeResult = rerollItem(amount);
            for (Player p : Bukkit.getOnlinePlayers()) p.discoverRecipe(recipeKey);
        } catch (RuntimeException ex) {
            plugin.getLogger().warning("The Rune Reroll recipe in runes.yml is invalid: " + ex.getMessage());
        }
    }

    @EventHandler public void onJoin(PlayerJoinEvent e) { e.getPlayer().discoverRecipe(recipeKey); }

    ItemStack[] recipeGrid() { return recipeGrid; }

    ItemStack recipeResult() { return recipeResult; }

    // ================================================================ commands

    /** /boss rune <give|bearer|clear|reload> ... Returns false to show the usage. */
    boolean command(CommandSender s, String[] a) {
        if (!s.hasPermission("boss.admin")) { s.sendMessage("You cannot use this."); return true; }
        if (a.length == 1 && a[0].equalsIgnoreCase("reload")) { plugin.reloadConfig(); reload(); s.sendMessage("Runes reloaded."); return true; }
        if (a.length == 1 && a[0].equalsIgnoreCase("clear")) { s.sendMessage("Removed " + bearers.clear() + " Rune Bearer(s)."); return true; }
        if (a.length >= 1 && a[0].equalsIgnoreCase("bearer")) {
            Player target = a.length > 1 ? Bukkit.getPlayerExact(a[1]) : s instanceof Player p ? p : null;
            if (target == null) { s.sendMessage("Usage: /boss rune bearer [player]"); return true; }
            bearers.spawnNear(target, true);
            s.sendMessage("Summoning a Rune Bearer near " + target.getName() + ".");
            return true;
        }
        if (a.length >= 2 && a[0].equalsIgnoreCase("give")) {
            Player target = a.length > 2 ? Bukkit.getPlayerExact(a[2]) : s instanceof Player p ? p : null;
            if (target == null) { s.sendMessage("Player not found."); return true; }
            int amount = 1;
            try { if (a.length > 3) amount = Math.max(1, Math.min(64, Integer.parseInt(a[3]))); } catch (NumberFormatException ex) { return false; }
            ItemStack item;
            if (a[1].equalsIgnoreCase("reroll")) item = rerollItem(amount);
            else {
                Rune r = a[1].equalsIgnoreCase("random") ? randomRune() : Rune.find(a[1]);
                if (r == null) return false;
                item = runeItem(r);
                item.setAmount(amount);
            }
            give(target, item);
            return true;
        }
        s.sendMessage("Usage: /boss rune give <rune|random|reroll> [player] [amount], /boss rune bearer [player], /boss rune clear, /boss rune reload");
        return true;
    }

    /** Tab completion for what comes after /boss rune. */
    List<String> complete(String[] a) {
        List<String> out = new ArrayList<>();
        if (a.length == 1) out.addAll(List.of("give", "bearer", "clear", "reload"));
        else if (a.length == 2 && a[0].equalsIgnoreCase("give")) {
            for (Rune r : Rune.values()) out.add(r.id());
            out.addAll(List.of("random", "reroll"));
        } else if ((a.length == 3 && a[0].equalsIgnoreCase("give")) || (a.length == 2 && a[0].equalsIgnoreCase("bearer")))
            Bukkit.getOnlinePlayers().forEach(p -> out.add(p.getName()));
        return out.stream().filter(o -> o.toLowerCase(Locale.ROOT).startsWith(a[a.length - 1].toLowerCase(Locale.ROOT))).toList();
    }
}
