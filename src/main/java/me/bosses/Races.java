package me.bosses;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.Block;
import org.bukkit.block.data.Levelled;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Enderman;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityResurrectEvent;
import org.bukkit.event.entity.EntityTargetEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The starter races. A player's race is stored on the player; its charm is the item that shows it and
 * triggers its right-click ability. Also owns the Race Reroll item, its recipe and the /recipe screen.
 */
final class Races implements Listener {
    /** The /recipe screen. */
    private static final class RecipeMenu implements InventoryHolder {
        Inventory inv;
        @Override public Inventory getInventory() { return inv; }
    }

    private final BossPlugin plugin;
    private final NamespacedKey raceKey, charmKey, rerollKey, giraffeKey, tempKey, recipeKey;
    private final NamespacedKey hpMod, blockMod, entityMod;
    private final Map<UUID, Long> tpReady = new HashMap<>();
    private final Set<UUID> tpCooling = new HashSet<>();
    private final Map<UUID, Input> inputs = new HashMap<>();
    /** Cobwebs removed around spiders, and when they come back. */
    private final Map<Block, Long> webs = new LinkedHashMap<>();
    /** Lava turned into blackstone by blazes, and when it turns back. */
    private final Map<Block, Long> frozen = new LinkedHashMap<>();
    private int tick;

    Races(BossPlugin plugin) {
        this.plugin = plugin;
        raceKey = new NamespacedKey(plugin, "race");
        charmKey = new NamespacedKey(plugin, "charm");
        rerollKey = new NamespacedKey(plugin, "race_reroll");
        giraffeKey = new NamespacedKey(plugin, "giraffe_speed");
        tempKey = new NamespacedKey(plugin, "race_ench");
        recipeKey = new NamespacedKey(plugin, "race_reroll");
        hpMod = new NamespacedKey(plugin, "race_health");
        blockMod = new NamespacedKey(plugin, "race_block_range");
        entityMod = new NamespacedKey(plugin, "race_entity_range");
        registerRecipe();
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 5L, 1L);
    }

    // ---------- config ----------

    private double cfg(Race r, String key, double fallback) {
        return plugin.getConfig().getDouble("charms." + r.id() + "." + key, fallback);
    }

    private static String plain(Object o) {
        if (o instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())) return String.valueOf(n.longValue());
        return String.valueOf(o);
    }

    private List<Component> lore(String path, String color) {
        ConfigurationSection s = plugin.getConfig().getConfigurationSection(path);
        List<Component> out = new ArrayList<>();
        if (s == null) return out;
        for (String line : s.getStringList("lore")) {
            String l = line.replace("{color}", color);
            for (String k : s.getKeys(false)) {
                if (s.isList(k) || s.isConfigurationSection(k)) continue;
                l = l.replace("{" + k + "}", plain(s.get(k)));
            }
            out.add(BossPlugin.text(l));
        }
        return out;
    }

    // ---------- items ----------

    ItemStack charm(Race r, boolean glint) {
        ItemStack item = new ItemStack(Material.PAPER);
        ItemMeta m = item.getItemMeta();
        m.displayName(BossPlugin.text(r.hex() + "&l" + r.display + " Charm"));
        m.lore(lore("charms." + r.id(), r.hex()));
        m.setItemModel(new NamespacedKey("bosses", "charm_" + r.id()));
        m.getPersistentDataContainer().set(charmKey, PersistentDataType.STRING, r.id());
        if (glint) m.setEnchantmentGlintOverride(true);
        item.setItemMeta(m);
        return item;
    }

    ItemStack reroll() {
        ItemStack item = new ItemStack(Material.PAPER);
        ItemMeta m = item.getItemMeta();
        m.displayName(BossPlugin.text(plugin.getConfig().getString("race-reroll.name", "&#F5C542&lRace Reroll")));
        m.lore(lore("race-reroll", "&#F5C542"));
        m.setItemModel(new NamespacedKey("bosses", "race_reroll"));
        m.setEnchantmentGlintOverride(true);
        m.getPersistentDataContainer().set(rerollKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(m);
        return item;
    }

    private Race charmRace(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return null;
        return Race.find(item.getItemMeta().getPersistentDataContainer().get(charmKey, PersistentDataType.STRING));
    }

    private boolean isCharm(ItemStack item) { return charmRace(item) != null; }

    boolean isReroll(ItemStack item) {
        return item != null && item.hasItemMeta() && item.getItemMeta().getPersistentDataContainer().has(rerollKey);
    }

    // ---------- race of a player ----------

    Race raceOf(Player p) {
        return Race.find(p.getPersistentDataContainer().get(raceKey, PersistentDataType.STRING));
    }

    private boolean giraffeOn(Player p) { return p.getPersistentDataContainer().has(giraffeKey); }

    /** Gives every online player without a race a random one, and every player a charm. Returns how many got a new race. */
    int assignAll() {
        int n = 0;
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (raceOf(p) == null) { setRace(p, randomRace(null), true); n++; }
            else { applyRace(p); giveCharm(p, false); }
        }
        return n;
    }

    /** Chance (in percent, they do not have to add up to 100) of a race in config.yml under charms.chances. */
    double weight(Race r) {
        double fallback = switch (r) {
            case VILLAGER, SPIDER, GIRAFFE -> 20;
            case BLAZE, ENDERMAN -> 15;
            case ANGELIC -> 10;
        };
        return Math.max(0, plugin.getConfig().getDouble("charms.chances." + r.id(), fallback));
    }

    /** A random race using the chances from config.yml, never the race "not" (pass null to allow all). */
    Race randomRace(Race not) {
        List<Race> pool = new ArrayList<>(List.of(Race.values()));
        if (not != null) pool.remove(not);
        double total = 0;
        for (Race r : pool) total += weight(r);
        if (total <= 0) return pool.get(ThreadLocalRandom.current().nextInt(pool.size()));
        double roll = ThreadLocalRandom.current().nextDouble() * total;
        for (Race r : pool) {
            roll -= weight(r);
            if (roll < 0) return r;
        }
        return pool.get(pool.size() - 1);
    }

    /** What a reroll gives this player: a different race, unless charms.reroll-allow-same is true. */
    Race rollRace(Player p) {
        return randomRace(plugin.getConfig().getBoolean("charms.reroll-allow-same", false) ? null : raceOf(p));
    }

    /** The title and sound that tell the player their race. */
    void announceRace(Player p, Race r) {
        p.showTitle(Title.title(BossPlugin.text(r.hex() + "&l" + r.display),
                BossPlugin.text("&7Your race. Check your " + r.display + " Charm.")));
        p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1.2f);
    }

    void setRace(Player p, Race r, boolean announce) {
        restoreInventory(p);
        PersistentDataContainer pdc = p.getPersistentDataContainer();
        pdc.remove(giraffeKey);
        p.removePotionEffect(PotionEffectType.SPEED);
        if (r == null) {
            pdc.remove(raceKey);
            removeCharms(p);
            applyRace(p);
            return;
        }
        pdc.set(raceKey, PersistentDataType.STRING, r.id());
        removeCharms(p);
        giveCharm(p, false);
        applyRace(p);
        if (announce) announceRace(p, r);
    }

    private void removeCharms(Player p) {
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < inv.getSize(); i++) if (isCharm(inv.getItem(i))) inv.setItem(i, null);
    }

    /** Makes sure the player holds exactly the charm of their race. */
    private void giveCharm(Player p, boolean force) {
        Race r = raceOf(p);
        if (r == null) return;
        PlayerInventory inv = p.getInventory();
        boolean has = false;
        for (int i = 0; i < inv.getSize(); i++) {
            Race have = charmRace(inv.getItem(i));
            if (have == null) continue;
            if (have == r && !has) { has = true; continue; }
            inv.setItem(i, null);   // a charm of another race, or a second copy
        }
        if (!has || force) {
            ItemStack c = charm(r, r == Race.GIRAFFE && giraffeOn(p));
            inv.addItem(c).values().forEach(left -> p.getWorld().dropItem(p.getLocation(), left));
        }
    }

    // ---------- attributes ----------

    private void setMod(Player p, Attribute a, NamespacedKey key, double amount) {
        AttributeInstance inst = p.getAttribute(a);
        if (inst == null) return;
        AttributeModifier old = null;
        for (AttributeModifier m : inst.getModifiers()) if (key.equals(m.getKey())) old = m;
        if (amount == 0) { if (old != null) inst.removeModifier(old); return; }
        if (old != null && old.getAmount() == amount) return;
        if (old != null) inst.removeModifier(old);
        inst.addTransientModifier(new AttributeModifier(key, amount, AttributeModifier.Operation.ADD_NUMBER, EquipmentSlotGroup.ANY));
        if (old == null && a == Attribute.MAX_HEALTH) {
            AttributeInstance max = p.getAttribute(Attribute.MAX_HEALTH);
            p.setHealth(Math.min(max.getValue(), p.getHealth() + amount));   // the new hearts start full
        }
    }

    /** Health, interaction range: everything that is a number on the player. Safe to call again and again. */
    void applyRace(Player p) {
        Race r = raceOf(p);
        double hearts = switch (r == null ? Race.VILLAGER : r) {
            case SPIDER -> cfg(Race.SPIDER, "hearts", 2);
            case GIRAFFE -> cfg(Race.GIRAFFE, "hearts", 4);
            case ENDERMAN -> cfg(Race.ENDERMAN, "hearts", 4);
            case ANGELIC -> cfg(Race.ANGELIC, "hearts", 1);
            default -> 0;
        };
        setMod(p, Attribute.MAX_HEALTH, hpMod, r == null ? 0 : hearts * 2);
        double blockExtra = 0, entityExtra = 0;
        if (r == Race.GIRAFFE) {
            double range = cfg(Race.GIRAFFE, "range", 6);
            AttributeInstance b = p.getAttribute(Attribute.BLOCK_INTERACTION_RANGE), e = p.getAttribute(Attribute.ENTITY_INTERACTION_RANGE);
            if (b != null) blockExtra = range - b.getBaseValue();
            if (e != null) entityExtra = range - e.getBaseValue();
        }
        setMod(p, Attribute.BLOCK_INTERACTION_RANGE, blockMod, blockExtra);
        setMod(p, Attribute.ENTITY_INTERACTION_RANGE, entityMod, entityExtra);
    }

    void shutdown() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            restoreInventory(p);
            setMod(p, Attribute.MAX_HEALTH, hpMod, 0);
            setMod(p, Attribute.BLOCK_INTERACTION_RANGE, blockMod, 0);
            setMod(p, Attribute.ENTITY_INTERACTION_RANGE, entityMod, 0);
        }
        for (Block b : new ArrayList<>(webs.keySet())) if (b.getType().isAir()) b.setType(Material.COBWEB, false);
        webs.clear();
        for (Block b : new ArrayList<>(frozen.keySet())) if (b.getType() == Material.BLACKSTONE) b.setType(Material.LAVA, false);
        frozen.clear();
    }

    // ---------- the tick ----------

    private void tick() {
        tick++;
        long now = System.currentTimeMillis();
        for (Player p : Bukkit.getOnlinePlayers()) {
            Race r = raceOf(p);
            if (r == null || p.isDead()) continue;
            switch (r) {
                case VILLAGER -> {
                    if (tick % 10 == 0) {
                        keep(p, PotionEffectType.HERO_OF_THE_VILLAGE, (int) cfg(r, "hero-level", 1) - 1);
                        keep(p, PotionEffectType.LUCK, (int) cfg(r, "luck-level", 1) - 1);
                        villagerTools(p);
                    }
                }
                case SPIDER -> {
                    climb(p);
                    if (tick % 2 == 0) clearWebs(p, now);
                }
                case GIRAFFE -> {
                    if (tick % 10 == 0 && giraffeOn(p)) keep(p, PotionEffectType.SPEED, (int) cfg(r, "speed-level", 2) - 1);
                }
                case ENDERMAN -> { if (tick % 4 == 0) tpBar(p, now); }
                case BLAZE -> {
                    if (tick % 10 == 0) keep(p, PotionEffectType.FIRE_RESISTANCE, 0);
                    if (tick % 2 == 0) lavaWalk(p, now);
                }
                case ANGELIC -> { }   // +1 heart (applyRace) and 50% claw/tusk drops (Mobs)
            }
            if (tick % 40 == 0) { applyRace(p); giveCharm(p, false); }
        }
        if (tick % 5 == 0) { restoreWebs(now); restoreLava(now); }
    }

    /** Keeps a hidden effect running without ever shortening a longer one that is already there. */
    private void keep(Player p, PotionEffectType type, int amp) {
        PotionEffect have = p.getPotionEffect(type);
        if (have != null && have.getAmplifier() >= amp && have.getDuration() > 40) return;
        p.addPotionEffect(new PotionEffect(type, 100, Math.max(0, amp), true, false, false));
    }

    // ---------- villager: fortune and looting on tools ----------

    private static boolean isDigTool(String n) {
        return n.endsWith("_PICKAXE") || n.endsWith("_SHOVEL") || n.endsWith("_HOE") || n.endsWith("_AXE");
    }

    private static boolean isWeapon(String n) { return n.endsWith("_SWORD") || n.endsWith("_SPEAR"); }

    private void villagerTools(Player p) {
        PlayerInventory inv = p.getInventory();
        int held = inv.getHeldItemSlot();
        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack it = inv.getItem(i);
            if (it == null || it.getType().isAir()) continue;
            if (i == held) boost(it, Race.VILLAGER); else boost(it, null);   // only the tool in hand is boosted
        }
    }

    /** Adds fortune or looting for as long as the item is held (race != null), or takes the added level away again. */
    private void boost(ItemStack it, Race race) {
        if (it == null || it.getType().isAir() || !it.hasItemMeta() && race == null) return;
        String n = it.getType().name();
        Enchantment want = null;
        int level = 0;
        if (race == Race.VILLAGER) {
            if (isDigTool(n) && !it.containsEnchantment(Enchantment.SILK_TOUCH)) {
                want = Enchantment.FORTUNE;
                level = (int) cfg(Race.VILLAGER, "fortune", 3);
            } else if (isWeapon(n)) {
                want = Enchantment.LOOTING;
                level = (int) cfg(Race.VILLAGER, "looting", 3);
            }
        }
        ItemMeta m = it.getItemMeta();
        if (m == null) return;
        PersistentDataContainer pdc = m.getPersistentDataContainer();
        String mark = pdc.get(tempKey, PersistentDataType.STRING);
        if (mark != null) {
            String[] parts = mark.split("=");
            Enchantment marked = Registry.ENCHANTMENT.get(NamespacedKey.minecraft(parts[0]));
            if (marked != null && marked.equals(want)) return;     // already boosted
            if (marked != null) {                                    // put the original level back
                int orig = Integer.parseInt(parts[1]);
                if (orig == 0) m.removeEnchant(marked); else m.addEnchant(marked, orig, true);
            }
            pdc.remove(tempKey);
            it.setItemMeta(m);
            if (want == null) return;
            m = it.getItemMeta();
            pdc = m.getPersistentDataContainer();
        }
        if (want == null) return;
        int have = m.getEnchantLevel(want);
        if (have >= level) return;
        pdc.set(tempKey, PersistentDataType.STRING, want.getKey().getKey() + "=" + have);
        m.addEnchant(want, level, true);
        it.setItemMeta(m);
    }

    /** Takes the borrowed enchantments off everything the player has. */
    private void restoreInventory(Player p) {
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < inv.getSize(); i++) boost(inv.getItem(i), null);
    }

    // ---------- spider: climbing and webs ----------

    @EventHandler public void onInput(PlayerInputEvent e) { inputs.put(e.getPlayer().getUniqueId(), e.getInput()); }

    private boolean touchingWall(Player p) {
        BoundingBox bb = p.getBoundingBox().expand(.15, 0, .15);
        World w = p.getWorld();
        for (int x = (int) Math.floor(bb.getMinX()); x <= (int) Math.floor(bb.getMaxX()); x++)
            for (int z = (int) Math.floor(bb.getMinZ()); z <= (int) Math.floor(bb.getMaxZ()); z++)
                for (int y = (int) Math.floor(bb.getMinY() + .1); y <= (int) Math.floor(bb.getMaxY() - .1); y++) {
                    Block b = w.getBlockAt(x, y, z);
                    if (!b.isPassable() && b.getType().isSolid()
                            && b.getBoundingBox().overlaps(bb) && !p.getBoundingBox().overlaps(b.getBoundingBox())) return true;
                }
        return false;
    }

    /** Pressing a movement key against a wall climbs it; sneaking holds you in place. */
    private void climb(Player p) {
        GameMode gm = p.getGameMode();
        if ((gm != GameMode.SURVIVAL && gm != GameMode.ADVENTURE) || p.isFlying() || p.isGliding()
                || p.isInWater() || p.isInsideVehicle() || p.isDead()) return;
        Input in = inputs.get(p.getUniqueId());
        if (in == null) return;
        boolean moving = in.isForward() || in.isBackward() || in.isLeft() || in.isRight();
        if (!moving && !in.isSneak()) return;
        if (!touchingWall(p)) return;
        Vector v = p.getVelocity();
        v.setY(in.isSneak() ? 0 : .2);
        p.setVelocity(v);
        p.setFallDistance(0);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH) public void onFall(EntityDamageEvent e) {
        if (e.getCause() == EntityDamageEvent.DamageCause.FALL && e.getEntity() instanceof Player p
                && raceOf(p) == Race.SPIDER) e.setCancelled(true);
    }

    /**
     * Cobwebs vanish around a spider and come back a few seconds later. (A server cannot switch off the web
     * slowdown that the player's own game applies, so the web is taken away instead.)
     */
    private void clearWebs(Player p, long now) {
        BoundingBox bb = p.getBoundingBox().expand(.3, .1, .3);
        World w = p.getWorld();
        for (int x = (int) Math.floor(bb.getMinX()); x <= (int) Math.floor(bb.getMaxX()); x++)
            for (int z = (int) Math.floor(bb.getMinZ()); z <= (int) Math.floor(bb.getMaxZ()); z++)
                for (int y = (int) Math.floor(bb.getMinY()); y <= (int) Math.floor(bb.getMaxY()); y++) {
                    Block b = w.getBlockAt(x, y, z);
                    if (b.getType() != Material.COBWEB) continue;
                    b.setType(Material.AIR, false);
                    webs.put(b, now + 3000);
                }
    }

    private boolean spiderNear(Block b) {
        BoundingBox box = BoundingBox.of(b).expand(.4, .15, .4);
        for (Player p : b.getWorld().getPlayers())
            if (raceOf(p) == Race.SPIDER && p.getBoundingBox().overlaps(box)) return true;
        return false;
    }

    private void restoreWebs(long now) {
        for (Iterator<Map.Entry<Block, Long>> it = webs.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Block, Long> en = it.next();
            if (en.getValue() > now) continue;
            Block b = en.getKey();
            if (!b.getType().isAir()) { it.remove(); continue; }
            if (spiderNear(b)) { en.setValue(now + 1500); continue; }
            b.setType(Material.COBWEB, false);
            it.remove();
        }
    }

    // ---------- giraffe and enderman: right click ----------

    @EventHandler public void onUse(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND || !e.getAction().isRightClick()) return;
        Player p = e.getPlayer();
        ItemStack item = p.getInventory().getItemInMainHand();
        boolean charm = isCharm(item), reroll = isReroll(item);
        if (!charm && !reroll) return;
        e.setUseItemInHand(Event.Result.DENY);
        Block clicked = e.getClickedBlock();   // opening a chest or a door is not an ability
        if (clicked != null && clicked.getType().isInteractable() && !p.isSneaking()) return;
        if (reroll) {            // a menu asks which reroll to use (race or rune), then the items spin around you
            plugin.rerolls().openMenu(p);
            return;
        }
        Race r = raceOf(p);
        if (r == null) return;
        if (r == Race.GIRAFFE) toggleSpeed(p);
        else if (r == Race.ENDERMAN) teleport(p);
    }

    private void bar(Player p, Race r, String text) {
        p.sendActionBar(BossPlugin.text(r.hex() + "&l" + text));
    }

    private void toggleSpeed(Player p) {
        PersistentDataContainer pdc = p.getPersistentDataContainer();
        boolean on = !giraffeOn(p);
        if (on) pdc.set(giraffeKey, PersistentDataType.BYTE, (byte) 1);
        else { pdc.remove(giraffeKey); p.removePotionEffect(PotionEffectType.SPEED); }
        giveCharm(p, false);
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < inv.getSize(); i++) {       // the charm glows while the speed is on
            ItemStack it = inv.getItem(i);
            if (charmRace(it) != Race.GIRAFFE) continue;
            ItemMeta m = it.getItemMeta();
            m.setEnchantmentGlintOverride(on ? Boolean.TRUE : null);
            it.setItemMeta(m);
        }
        if (on) keep(p, PotionEffectType.SPEED, (int) cfg(Race.GIRAFFE, "speed-level", 2) - 1);
        p.playSound(p.getLocation(), on ? Sound.ENTITY_PLAYER_LEVELUP : Sound.BLOCK_NOTE_BLOCK_BASS, .7f, on ? 1.6f : .8f);
        bar(p, Race.GIRAFFE, on ? "Speed " + (int) cfg(Race.GIRAFFE, "speed-level", 2) + " on" : "Speed off");
    }

    private void teleport(Player p) {
        long now = System.currentTimeMillis();
        Long ready = tpReady.get(p.getUniqueId());
        if (ready != null && ready > now) { bar(p, Race.ENDERMAN, "Teleport cooldown! " + (ready - now + 999) / 1000 + "s"); return; }
        Location to = randomSpot(p, (int) cfg(Race.ENDERMAN, "teleport-radius", 10));
        if (to == null) { bar(p, Race.ENDERMAN, "No room to teleport!"); return; }
        Location from = p.getLocation();
        to.setYaw(from.getYaw());
        to.setPitch(from.getPitch());
        World w = from.getWorld();
        w.spawnParticle(Particle.REVERSE_PORTAL, from.clone().add(0, 1, 0), 60, .4, .8, .4, .3);
        w.playSound(from, Sound.ENTITY_ENDERMAN_TELEPORT, 1.5f, 1f);
        p.teleport(to);
        p.setFallDistance(0);
        w.spawnParticle(Particle.REVERSE_PORTAL, to.clone().add(0, 1, 0), 60, .4, .8, .4, .3);
        w.playSound(to, Sound.ENTITY_ENDERMAN_TELEPORT, 1.5f, 1f);
        tpReady.put(p.getUniqueId(), now + (long) (cfg(Race.ENDERMAN, "cooldown", 5) * 1000));
        tpCooling.add(p.getUniqueId());
    }

    /** A safe place to stand within radius blocks of the player. */
    private Location randomSpot(Player p, int radius) {
        World w = p.getWorld();
        Location o = p.getLocation();
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        for (int i = 0; i < 40; i++) {
            double a = rnd.nextDouble() * Math.PI * 2, d = 2 + Math.sqrt(rnd.nextDouble()) * Math.max(0, radius - 2);
            int x = (int) Math.floor(o.getX() + Math.cos(a) * d), z = (int) Math.floor(o.getZ() + Math.sin(a) * d);
            for (int dy = 4; dy >= -6; dy--) {
                int y = o.getBlockY() + dy;
                if (y <= w.getMinHeight() || y >= w.getMaxHeight() - 2) continue;
                Block below = w.getBlockAt(x, y - 1, z), feet = w.getBlockAt(x, y, z), head = w.getBlockAt(x, y + 1, z);
                if (!below.getType().isSolid() || below.getType() == Material.MAGMA_BLOCK || below.getType() == Material.CACTUS) continue;
                if (!feet.isPassable() || feet.isLiquid() || !head.isPassable() || head.isLiquid()) continue;
                Material ft = feet.getType();
                if (ft == Material.FIRE || ft == Material.SOUL_FIRE || ft == Material.SWEET_BERRY_BUSH
                        || ft == Material.POWDER_SNOW || ft == Material.COBWEB) continue;
                Location l = new Location(w, x + .5, y, z + .5);
                if (!w.getWorldBorder().isInside(l)) continue;
                return l;
            }
        }
        return null;
    }

    private void tpBar(Player p, long now) {
        Long ready = tpReady.get(p.getUniqueId());
        if (ready != null && ready > now) bar(p, Race.ENDERMAN, "Teleport cooldown! " + (ready - now + 999) / 1000 + "s");
        else if (tpCooling.remove(p.getUniqueId())) bar(p, Race.ENDERMAN, "Teleport ready!");
    }

    /** Looking at an enderman does not anger it. Hitting it still does. */
    @EventHandler(ignoreCancelled = true) public void onTarget(EntityTargetLivingEntityEvent e) {
        if (e.getEntity() instanceof Enderman && e.getTarget() instanceof Player p && raceOf(p) == Race.ENDERMAN
                && e.getReason() == EntityTargetEvent.TargetReason.CLOSEST_PLAYER) e.setCancelled(true);
    }

    // ---------- blaze: lava walker ----------

    @EventHandler public void onResurrect(EntityResurrectEvent e) {
        if (e.getEntity() instanceof Player p && raceOf(p) == Race.BLAZE)    // a totem never takes fire resistance away
            Bukkit.getScheduler().runTask(plugin, () -> keep(p, PotionEffectType.FIRE_RESISTANCE, 0));
    }

    /** Frost Walker II, but for lava: source lava under and around your feet turns to blackstone for a few seconds. */
    private void lavaWalk(Player p, long now) {
        if (p.isFlying() || p.isDead()) return;
        int r = (int) cfg(Race.BLAZE, "walker-radius", 4);
        long life = (long) (cfg(Race.BLAZE, "revert-seconds", 5) * 1000);
        World w = p.getWorld();
        Location l = p.getLocation();
        int bx = l.getBlockX(), by = l.getBlockY() - 1, bz = l.getBlockZ();
        for (int dx = -r; dx <= r; dx++)
            for (int dz = -r; dz <= r; dz++) {
                if (dx * dx + dz * dz > r * r) continue;
                Block b = w.getBlockAt(bx + dx, by, bz + dz);
                if (b.getType() != Material.LAVA) continue;
                if (!(b.getBlockData() instanceof Levelled lv) || lv.getLevel() != 0) continue;
                if (!b.getRelative(0, 1, 0).getType().isAir()) continue;
                b.setType(Material.BLACKSTONE, false);
                frozen.put(b, now + life + ThreadLocalRandom.current().nextLong(0, 2000));
            }
    }

    private void restoreLava(long now) {
        int r = (int) cfg(Race.BLAZE, "walker-radius", 4) + 1;
        for (Iterator<Map.Entry<Block, Long>> it = frozen.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Block, Long> en = it.next();
            if (en.getValue() > now) continue;
            Block b = en.getKey();
            if (b.getType() != Material.BLACKSTONE) { it.remove(); continue; }
            boolean standing = false;           // never melt it under a blaze who is still walking on it
            for (Player p : b.getWorld().getPlayers()) {
                Location l = p.getLocation();
                if (raceOf(p) == Race.BLAZE && Math.abs(l.getBlockY() - b.getY()) <= 3
                        && Math.pow(l.getX() - b.getX() - .5, 2) + Math.pow(l.getZ() - b.getZ() - .5, 2) <= r * r) standing = true;
            }
            if (standing) { en.setValue(now + 2000); continue; }
            b.setType(Material.LAVA, false);
            it.remove();
        }
    }

    @EventHandler(ignoreCancelled = true) public void onBreak(BlockBreakEvent e) {
        if (frozen.containsKey(e.getBlock())) e.setCancelled(true);     // no free blackstone from the walker
    }

    // ---------- keeping charms and tools safe ----------

    @EventHandler public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        p.discoverRecipe(recipeKey);
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!p.isOnline()) return;
            if (raceOf(p) == null) {
                if (plugin.getConfig().getBoolean("charms.enabled", false) && plugin.getConfig().getBoolean("charms.give-on-join", true))
                    setRace(p, randomRace(null), true);
                return;
            }
            applyRace(p);
            giveCharm(p, false);
        }, 5L);
    }

    @EventHandler public void onRespawn(PlayerRespawnEvent e) {
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTaskLater(plugin, () -> { applyRace(p); giveCharm(p, false); }, 2L);
    }

    @EventHandler public void onDeath(PlayerDeathEvent e) {
        e.getDrops().removeIf(this::isCharm);
        for (ItemStack it : e.getDrops()) boost(it, null);
        if (e.getKeepInventory()) restoreInventory(e.getEntity());
    }

    @EventHandler public void onQuit(PlayerQuitEvent e) {
        restoreInventory(e.getPlayer());
        inputs.remove(e.getPlayer().getUniqueId());
    }

    @EventHandler(ignoreCancelled = true) public void onDrop(PlayerDropItemEvent e) {
        ItemStack it = e.getItemDrop().getItemStack();
        if (isCharm(it)) { e.setCancelled(true); return; }
        boost(it, null);
        e.getItemDrop().setItemStack(it);
    }

    @EventHandler public void onHeld(PlayerItemHeldEvent e) {
        Player p = e.getPlayer();
        if (raceOf(p) != Race.VILLAGER) return;
        PlayerInventory inv = p.getInventory();
        boost(inv.getItem(e.getPreviousSlot()), null);
        boost(inv.getItem(e.getNewSlot()), Race.VILLAGER);
    }

    @EventHandler public void onClick(InventoryClickEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof RecipeMenu) { e.setCancelled(true); return; }
        // borrowed enchantments never leave the hand with the item
        boost(e.getCurrentItem(), null);
        boost(e.getCursor(), null);
        if (e.getView().getTopInventory().getType() == InventoryType.CRAFTING) return;
        boolean top = e.getClickedInventory() != null && e.getClickedInventory().equals(e.getView().getTopInventory());
        boolean bad = (top && isCharm(e.getCursor()))
                || (!top && e.isShiftClick() && isCharm(e.getCurrentItem()))
                || (top && e.getClick() == ClickType.NUMBER_KEY && e.getWhoClicked() instanceof Player p
                    && isCharm(p.getInventory().getItem(e.getHotbarButton())))
                || (top && e.getClick() == ClickType.SWAP_OFFHAND && e.getWhoClicked() instanceof Player p2
                    && isCharm(p2.getInventory().getItemInOffHand()));
        if (bad) e.setCancelled(true);     // charms stay with the player
    }

    @EventHandler public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof RecipeMenu) { e.setCancelled(true); return; }
        if (!isCharm(e.getOldCursor())) return;
        int top = e.getView().getTopInventory().getSize();
        if (e.getView().getTopInventory().getType() != InventoryType.CRAFTING
                && e.getRawSlots().stream().anyMatch(s -> s < top)) e.setCancelled(true);
    }

    @EventHandler public void onCraft(PrepareItemCraftEvent e) {
        if (e.getRecipe() instanceof ShapedRecipe sr && recipeKey.equals(sr.getKey())) return;
        for (ItemStack it : e.getInventory().getMatrix())
            if (isCharm(it) || isReroll(it)) { e.getInventory().setResult(null); return; }
    }

    // ---------- the Race Reroll recipe and /recipe ----------

    private static final String[] DEFAULT_SHAPE = {"EGE", "DOD", "LIW"};
    private static final Map<Character, Material> DEFAULT_INGREDIENTS = Map.of(
            'E', Material.EMERALD_BLOCK, 'G', Material.GOLD_INGOT, 'D', Material.DIAMOND, 'O', Material.OBSIDIAN,
            'L', Material.LAVA_BUCKET, 'I', Material.IRON_BLOCK, 'W', Material.WATER_BUCKET);

    private String[] shape;
    private Map<Character, Material> ingredients;

    /** Reads the recipe from config.yml; a bad recipe falls back to the default with a warning. */
    private void readRecipe() {
        List<String> rows = plugin.getConfig().getStringList("race-reroll.recipe.shape");
        Map<Character, Material> map = new HashMap<>();
        ConfigurationSection ing = plugin.getConfig().getConfigurationSection("race-reroll.recipe.ingredients");
        boolean ok = !rows.isEmpty() && rows.size() <= 3 && ing != null;
        if (ok) {
            for (String row : rows) if (row.length() < 1 || row.length() > 3) ok = false;
            for (String k : ing.getKeys(false)) {
                Material m = Material.matchMaterial(String.valueOf(ing.get(k)));
                if (k.length() != 1 || m == null) {
                    plugin.getLogger().warning("race-reroll.recipe.ingredients." + k + " is not a valid ingredient.");
                    ok = false;
                } else map.put(k.charAt(0), m);
            }
            if (ok) for (String row : rows) for (char ch : row.toCharArray()) if (ch != ' ' && !map.containsKey(ch)) {
                plugin.getLogger().warning("race-reroll.recipe.shape uses '" + ch + "' which has no ingredient.");
                ok = false;
            }
        }
        if (!ok) {
            plugin.getLogger().warning("The race-reroll recipe in config.yml is not valid, using the default recipe.");
            shape = DEFAULT_SHAPE;
            ingredients = DEFAULT_INGREDIENTS;
        } else {
            shape = rows.toArray(new String[0]);
            ingredients = map;
        }
    }

    /** (Re)registers the crafting recipe. Called on start and on /boss reload. */
    void registerRecipe() {
        readRecipe();
        Bukkit.removeRecipe(recipeKey);
        ShapedRecipe recipe = new ShapedRecipe(recipeKey, reroll());
        recipe.shape(shape);
        Set<Character> used = new HashSet<>();
        for (String row : shape) for (char ch : row.toCharArray()) if (ch != ' ') used.add(ch);
        for (char ch : used) recipe.setIngredient(ch, ingredients.get(ch));
        Bukkit.addRecipe(recipe);
        for (Player p : Bukkit.getOnlinePlayers()) p.discoverRecipe(recipeKey);
    }

    /** The /recipe screen: Race Reroll in the top three rows, Rune Reroll in the bottom three. */
    void openRecipe(Player p, ItemStack[] runeGrid, ItemStack runeResult) {
        RecipeMenu holder = new RecipeMenu();
        holder.inv = Bukkit.createInventory(holder, 54, BossPlugin.text("&8&lRace & Rune Reroll Recipes"));
        ItemStack pane = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta pm = pane.getItemMeta();
        pm.displayName(Component.empty());
        pane.setItemMeta(pm);
        for (int i = 0; i < 54; i++) holder.inv.setItem(i, pane);
        ItemStack[] raceGrid = new ItemStack[9];
        for (int r = 0; r < 3; r++)
            for (int c = 0; c < 3; c++) {
                char ch = r < shape.length && c < shape[r].length() ? shape[r].charAt(c) : ' ';
                raceGrid[r * 3 + c] = ch == ' ' ? null : new ItemStack(ingredients.get(ch));
            }
        showRecipe(holder.inv, 0, raceGrid, reroll(), "&#F5C542Race Reroll");
        showRecipe(holder.inv, 27, runeGrid, runeResult, "&#7EF9FFRune Reroll");
        p.openInventory(holder.inv);
    }

    /** One recipe in three inventory rows: the grid, a named arrow and the result. */
    private void showRecipe(Inventory inv, int start, ItemStack[] grid, ItemStack result, String name) {
        for (int i = 0; i < 9; i++)
            inv.setItem(start + 1 + i % 3 + 9 * (i / 3), grid[i] == null ? null : grid[i].clone());
        ItemStack arrow = new ItemStack(Material.ARROW);
        ItemMeta m = arrow.getItemMeta();
        m.displayName(BossPlugin.text(name));
        m.lore(List.of(BossPlugin.text(result == null ? "&cThis recipe is not set up." : "&7Craft in a crafting table")));
        arrow.setItemMeta(m);
        inv.setItem(start + 14, arrow);
        if (result != null) inv.setItem(start + 16, result.clone());
    }
}
