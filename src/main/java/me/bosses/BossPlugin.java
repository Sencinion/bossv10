package me.bosses;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.*;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityCombustEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

public final class BossPlugin extends JavaPlugin implements Listener {
    private GolemFight golem;
    private Abilities abilities;
    private Races races;
    private RuneModule runes;
    private Mobs mobs;
    private Rerolls rerolls;
    private final Map<Boss, Fight> fights = new EnumMap<>(Boss.class);
    private final Map<Boss, List<Entity>> previews = new EnumMap<>(Boss.class);
    private final Map<Boss, BossBar> bars = new EnumMap<>(Boss.class);
    private NamespacedKey owner, sword, body;
    private final Map<Boss, Location> auras = new EnumMap<>(Boss.class);

    private static final class Menu implements InventoryHolder {
        final Boss boss;
        final Material[] items;
        final int[] amounts;
        Inventory inv;
        Menu(Boss boss, Material[] items, int[] amounts) { this.boss = boss; this.items = items; this.amounts = amounts; }
        @Override public Inventory getInventory() { return inv; }
    }

    @Override public void onEnable() {
        owner = new NamespacedKey(this, "owner");
        sword = new NamespacedKey(this, "sword");
        body = new NamespacedKey(this, "bossbody");
        getServer().getPluginManager().registerEvents(this, this);
        golem = new GolemFight(this);
        Combat combat = new Combat(this);
        fights.put(Boss.GOLEM, golem);
        fights.put(Boss.SERPENT, new SerpentFight(this, combat));
        fights.put(Boss.DRAGON, new DragonFight(this, combat));
        fights.put(Boss.COSMOS, new CosmosFight(this, combat));
        for (Fight f : fights.values()) getServer().getPluginManager().registerEvents((Listener) f, this);
        getServer().getPluginManager().registerEvents(combat, this);
        abilities = new Abilities(this, combat);
        getServer().getPluginManager().registerEvents(abilities, this);
        saveDefaultConfig();
        // add any settings this version introduced, and drop the old resource pack server settings
        getConfig().options().copyDefaults(true);
        getConfig().set("pack", null);
        getConfig().set("swords.cooldown-seconds", null);   // replaced by swords.<sword>.cooldown
        // read the version from the file itself, not the defaults inside the jar
        int version = getConfig().contains("config-version", true) ? getConfig().getInt("config-version") : 1;
        if (version < 2) getConfig().set("serpent.damage.water", 14);
        if (version < 3) getConfig().set("golem.damage.swipe", 20);       // existing servers get the 10 heart swipe too
        // v15 and v16 both wrote version 4, so a v15 config (no mobs section yet) still needs the v16 changes
        if (version < 4 || !getConfig().contains("mobs", true)) {
            for (String boss : new String[]{"golem", "serpent", "dragon", "cosmos"})
                getConfig().set(boss + ".attack-every-seconds.main", 3);   // every main attack now lands every 3 seconds
            getConfig().set("warnings.3", false);
            getConfig().set("cosmos.ultimate.path-seconds", null);          // the void path was replaced by the scatter
            getConfig().set("cosmos.ultimate.fall-delay-seconds", 1.5);
        }
        getConfig().set("config-version", 4);
        saveConfig();
        Models.textured = getConfig().getBoolean("models.textured", true);
        races = new Races(this);
        getServer().getPluginManager().registerEvents(races, this);
        mobs = new Mobs(this);
        getServer().getPluginManager().registerEvents(mobs, this);
        runes = new RuneModule(this);
        runes.enable();
        rerolls = new Rerolls(this);
        getServer().getPluginManager().registerEvents(rerolls, this);
        getServer().getScheduler().runTaskTimer(this,
                () -> auras.forEach((b, at) -> Models.aura(b, at, scale(b))), 20L, 4L);
    }

    @Override public void onDisable() {
        if (abilities != null) abilities.shutdown();
        if (races != null) races.shutdown();
        if (mobs != null) mobs.shutdown();
        if (rerolls != null) rerolls.shutdown();
        if (runes != null) runes.disable();
        Fx.clearSpouts();
        for (Fight f : fights.values()) f.stop();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getOpenInventory().getTopInventory().getHolder() instanceof Menu m) {
                refund(p, m);
                p.closeInventory();
            }
        }
        for (Boss b : Boss.values()) kill(b);
    }

    /** Marks the hitbox mob of a boss, so sword abilities leave it alone. */
    void markBody(Entity e) { e.getPersistentDataContainer().set(body, PersistentDataType.BYTE, (byte) 1); }

    Races races() { return races; }
    RuneModule runes() { return runes; }
    Rerolls rerolls() { return rerolls; }
    Mobs mobs() { return mobs; }
    /** True while a Stun rune has this entity frozen. Boss fights check it so stunned bosses stop moving and attacking. */
    boolean isStunned(Entity e) { return runes != null && runes.isStunned(e); }

    boolean isBossBody(Entity e) { return e.getPersistentDataContainer().has(body); }

    static Component text(String legacy) {
        return LegacyComponentSerializer.builder().character('&').hexColors().build()
                .deserialize(legacy).decoration(TextDecoration.ITALIC, false);
    }

    static Component gradient(String s, int from, int to) {
        Component out = Component.empty().decoration(TextDecoration.ITALIC, false);
        for (int i = 0; i < s.length(); i++) {
            float t = s.length() < 2 ? 0 : (float) i / (s.length() - 1);
            TextColor c = TextColor.lerp(t, TextColor.color(from), TextColor.color(to));
            out = out.append(Component.text(String.valueOf(s.charAt(i)), c, TextDecoration.BOLD));
        }
        return out;
    }

    static World world(World.Environment env) {
        return Bukkit.getWorlds().stream().filter(w -> w.getEnvironment() == env).findFirst().orElse(null);
    }

    // ---------- temple ----------

    private java.io.File templeFile() { return new java.io.File(getDataFolder(), "temple-land.gz"); }

    private int tx() { return getConfig().getInt("temple.x", 0); }
    private int tz() { return getConfig().getInt("temple.z", 0); }

    /**
     * Builds the temple centered on the player who runs the command (its floor is the block under their feet),
     * puts them on the entrance path, then gives every player online a charm.
     */
    private void setup(CommandSender s) {
        World w = world(World.Environment.NORMAL);
        // an older temple (other size or design) is removed first so its saved land stays correct
        if (getConfig().contains("temple.y") && getConfig().getInt("temple.v", 1) != Temple.VERSION) removeTemple();
        boolean built = getConfig().contains("temple.y");
        int ox = 0, oz = 0, y;
        if (built) {
            ox = tx();
            oz = tz();
            y = getConfig().getInt("temple.y");
        } else if (s instanceof Player p && p.getWorld().equals(w)) {
            ox = p.getLocation().getBlockX();
            oz = p.getLocation().getBlockZ();
            y = p.getLocation().getBlockY() - 1;
        } else {
            y = w.getHighestBlockYAt(0, 0, HeightMap.MOTION_BLOCKING_NO_LEAVES);
            if (s instanceof Player) s.sendMessage("Stand in the overworld to build the temple under your feet. Building it at 0, 0 instead.");
        }
        if (!built) {
            getDataFolder().mkdirs();
            try (java.io.Writer out = new java.io.OutputStreamWriter(new java.util.zip.GZIPOutputStream(
                    java.nio.file.Files.newOutputStream(templeFile().toPath())), java.nio.charset.StandardCharsets.UTF_8)) {
                for (int x = -Temple.R; x <= Temple.R; x++)
                    for (int dy = -Temple.BELOW; dy < Temple.HEIGHT; dy++)
                        for (int z = -Temple.R; z <= Temple.R; z++)
                            out.write(w.getBlockAt(ox + x, y + dy, oz + z).getBlockData().getAsString() + "\n");
            } catch (java.io.IOException e) {
                getLogger().log(java.util.logging.Level.SEVERE, "Could not save the land under the temple", e);
                s.sendMessage("The temple could not be built. Check the console.");
                return;
            }
            getConfig().set("temple.x", ox);
            getConfig().set("temple.y", y);
            getConfig().set("temple.z", oz);
            getConfig().set("temple.r", Temple.R);
            getConfig().set("temple.h", Temple.HEIGHT);
            getConfig().set("temple.b", Temple.BELOW);
            getConfig().set("temple.v", Temple.VERSION);
            saveConfig();
        }
        Temple.build(w, ox, y, oz);

        for (Boss b : Boss.values()) {
            w.getBlockAt(ox + b.dx, y + 1, oz + b.dz).setType(Material.CHISELED_DEEPSLATE, false);
            for (org.bukkit.block.BlockFace f : new org.bukkit.block.BlockFace[]{
                    org.bukkit.block.BlockFace.NORTH, org.bukkit.block.BlockFace.SOUTH,
                    org.bukkit.block.BlockFace.EAST, org.bukkit.block.BlockFace.WEST}) {
                BlockData data = Material.SPRUCE_SHELF.createBlockData();
                ((Directional) data).setFacing(f);
                w.getBlockAt(ox + b.dx + f.getModX(), y + 1, oz + b.dz + f.getModZ()).setBlockData(data, false);
            }
            pedestal(b);
        }
        s.sendMessage("Temple built at " + ox + ", " + y + ", " + oz + ".");
        // the temple's center was built where the player stood, so move them onto the entrance path
        if (!built && s instanceof Player p && p.getWorld().equals(w))
            p.teleport(new Location(w, ox + .5, y + 1, oz + 8.5, 180f, 0f));

        getConfig().set("charms.enabled", true);   // players who join later get a race too
        saveConfig();
        int n = races.assignAll();
        s.sendMessage("Every player online now has a charm (" + n + " new race" + (n == 1 ? "" : "s") + " rolled).");
    }

    private void pedestal(Boss b) {
        World w = world(World.Environment.NORMAL);
        clearEntities(b);
        int y = getConfig().getInt("temple.y");
        Location at = new Location(w, tx() + b.dx + .5, y + 2.4, tz() + b.dz + .5);
        at.setYaw((float) Math.toDegrees(Math.atan2(b.dx, -b.dz)));
        Models.spawn(b, at, b == Boss.SERPENT || b == Boss.COSMOS ? 0.65f : 0.8f, e -> e.getPersistentDataContainer().set(owner, PersistentDataType.STRING, b.id()));
        w.spawn(at.clone().add(0, -.3, 0), Interaction.class, e -> {
            e.setInteractionWidth(1.8f);
            e.setInteractionHeight(2f);
            e.getPersistentDataContainer().set(owner, PersistentDataType.STRING, b.id());
        });
        String dimension = switch (b.env) {
            case NETHER -> "&c&lNether";
            case THE_END -> "&d&lThe End";
            default -> "&a&lOverworld";
        };
        String coords = getConfig().contains("arena." + b.id())
                ? "&fX: " + getConfig().getInt("arena." + b.id() + ".x") + "  Z: " + getConfig().getInt("arena." + b.id() + ".z")
                : "&7X: ???  Z: ???";
        w.spawn(at.clone().add(0, 2.6, 0), TextDisplay.class, e -> {
            e.text(text(dimension).appendNewline().append(text(coords)).appendNewline().append(text(b.title)));
            e.setBillboard(Display.Billboard.CENTER);
            e.getPersistentDataContainer().set(owner, PersistentDataType.STRING, b.id());
        });
    }

    private void clearEntities(Boss b) {
        World w = world(World.Environment.NORMAL);
        for (int cx = (tx() - Temple.R) >> 4; cx <= (tx() + Temple.R) >> 4; cx++)
            for (int cz = (tz() - Temple.R) >> 4; cz <= (tz() + Temple.R) >> 4; cz++)
                for (Entity e : w.getChunkAt(cx, cz).getEntities())
                    if (b.id().equals(e.getPersistentDataContainer().get(owner, PersistentDataType.STRING))) e.remove();
    }

    private void removeTemple() {
        for (Boss b : Boss.values()) { kill(b); clearEntities(b); }
        if (!getConfig().contains("temple.y")) return;
        World w = world(World.Environment.NORMAL);
        int y = getConfig().getInt("temple.y");
        int ox = tx(), oz = tz();
        int R = getConfig().getInt("temple.r", 11), HEIGHT = getConfig().getInt("temple.h", 10), BELOW = getConfig().getInt("temple.b", 0);
        java.util.Iterator<String> lines;
        java.io.BufferedReader in = null;
        if (getConfig().contains("temple.blocks")) {            // temples saved by version 0.14 and older
            lines = getConfig().getStringList("temple.blocks").iterator();
        } else {
            try {
                in = new java.io.BufferedReader(new java.io.InputStreamReader(new java.util.zip.GZIPInputStream(
                        java.nio.file.Files.newInputStream(templeFile().toPath())), java.nio.charset.StandardCharsets.UTF_8));
            } catch (java.io.IOException e) {
                getLogger().log(java.util.logging.Level.SEVERE, "Could not read the saved land under the temple", e);
                getConfig().set("temple", null);
                saveConfig();
                return;
            }
            lines = in.lines().iterator();
        }
        Map<String, BlockData> palette = new HashMap<>();
        for (int x = -R; x <= R; x++)
            for (int dy = -BELOW; dy < HEIGHT; dy++)
                for (int z = -R; z <= R; z++)
                    w.getBlockAt(ox + x, y + dy, oz + z).setBlockData(palette.computeIfAbsent(lines.next(), Bukkit::createBlockData), false);
        if (in != null) { try { in.close(); } catch (java.io.IOException ignored) { } }
        templeFile().delete();
        getConfig().set("temple", null);
        saveConfig();
    }

    // ---------- preview bosses ----------

    private static float scale(Boss b) {
        return switch (b) { case GOLEM -> 2.2f; case SERPENT -> 2.63f; case DRAGON -> 2.81f; case COSMOS -> 3.12f; };
    }

    private void summon(Boss b, Player p) {
        kill(b);
        Location at = p.getLocation().add(p.getLocation().getDirection().setY(0).normalize().multiply(10));
        at.setYaw(p.getLocation().getYaw() + 180);
        at.setPitch(0);
        if (b == Boss.COSMOS) at.add(0, 2 + 0.45 * scale(b), 0); // hovers 2 blocks up
        previews.put(b, Models.spawn(b, at, scale(b), e -> e.setPersistent(false)));
        auras.put(b, at);
        BossBar bar = BossBar.bossBar(text(b.title), 1f, b.bar, BossBar.Overlay.PROGRESS);
        bars.put(b, bar);
        Bukkit.getOnlinePlayers().forEach(o -> o.showBossBar(bar));
    }

    private void kill(Boss b) {
        auras.remove(b);
        List<Entity> parts = previews.remove(b);
        if (parts != null) parts.forEach(Entity::remove);
        BossBar bar = bars.remove(b);
        if (bar != null) Bukkit.getOnlinePlayers().forEach(o -> o.hideBossBar(bar));
    }

    @EventHandler public void onJoin(PlayerJoinEvent e) {
        bars.values().forEach(e.getPlayer()::showBossBar);
    }

    // ---------- summoning menu ----------

    /** The items a pedestal asks for, from offerings.<boss> in config.yml (up to 3). Falls back to the built-in list. */
    private Menu menuFor(Boss b) {
        List<Material> items = new ArrayList<>();
        List<Integer> amounts = new ArrayList<>();
        org.bukkit.configuration.ConfigurationSection sec = getConfig().getConfigurationSection("offerings." + b.id());
        if (sec != null) {
            for (String key : sec.getKeys(false)) {
                Material m = Material.matchMaterial(key);
                if (m == null || !m.isItem() || m.isAir()) {
                    getLogger().warning("offerings." + b.id() + "." + key + " is not an item, ignoring it.");
                    continue;
                }
                if (items.contains(m)) continue;
                if (items.size() == 3) {
                    getLogger().warning("offerings." + b.id() + " has more than 3 items, ignoring " + key + ".");
                    continue;
                }
                int amount = sec.getInt(key, 1);
                if (amount < 1 || amount > 64) {
                    getLogger().warning("offerings." + b.id() + "." + key + " must be between 1 and 64 (it is " + amount + ").");
                    amount = Math.max(1, Math.min(64, amount));
                }
                items.add(m);
                amounts.add(amount);
            }
        }
        if (items.isEmpty()) {
            for (int n = 0; n < b.items.length; n++) { items.add(b.items[n]); amounts.add(b.amounts[n]); }
        }
        return new Menu(b, items.toArray(Material[]::new), amounts.stream().mapToInt(Integer::intValue).toArray());
    }

    @EventHandler public void onUse(PlayerInteractEntityEvent e) {
        if (e.getHand() != EquipmentSlot.HAND || !(e.getRightClicked() instanceof Interaction i)) return;
        Boss b = Boss.find(i.getPersistentDataContainer().getOrDefault(owner, PersistentDataType.STRING, ""));
        if (b == null) return;
        e.setCancelled(true);
        Menu m = menuFor(b);
        m.inv = Bukkit.createInventory(m, InventoryType.DROPPER, gradient("MATERIALS", b.from, b.to));
        ItemStack pane = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta meta = pane.getItemMeta();
        meta.displayName(text("&e&lNEEDED"));
        pane.setItemMeta(meta);
        ItemStack blank = new ItemStack(Material.BLACK_STAINED_GLASS_PANE);
        ItemMeta bm = blank.getItemMeta();
        bm.displayName(text("&8 "));
        blank.setItemMeta(bm);
        for (int n = 0; n < 3; n++) {
            if (n < m.items.length) {
                m.inv.setItem(n, new ItemStack(m.items[n], m.amounts[n]));
                m.inv.setItem(3 + n, pane);
            } else {
                m.inv.setItem(n, blank);
                m.inv.setItem(3 + n, blank);
            }
        }
        e.getPlayer().openInventory(m.inv);
    }

    @EventHandler public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Menu) e.setCancelled(true);
    }

    /** Every click is cancelled and items are moved by hand, which prevents duplication. */
    @EventHandler public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Menu m)) return;
        e.setCancelled(true);
        Player p = (Player) e.getWhoClicked();
        ItemStack clicked = e.getCurrentItem();
        if (clicked == null || clicked.isEmpty()) return;
        int slot = e.getRawSlot();
        if (slot >= 6 && slot < 9) {
            give(p, clicked.clone());
            m.inv.setItem(slot, null);
            return;
        }
        if (slot < 9) return;
        for (int n = 0; n < m.items.length; n++) {
            if (clicked.getType() != m.items[n]) continue;
            int have = 0, free = -1;
            for (int in = 6; in < 9; in++) {
                ItemStack there = m.inv.getItem(in);
                if (there == null) { if (free < 0) free = in; }
                else if (there.getType() == clicked.getType()) have += there.getAmount();
            }
            int take = Math.min(clicked.getAmount(), m.amounts[n] - have);
            if (take <= 0) return;
            // add to the existing stack of this material, else use an empty slot
            int target = free;
            for (int in = 6; in < 9; in++)
                if (m.inv.getItem(in) != null && m.inv.getItem(in).getType() == clicked.getType()) target = in;
            ItemStack moved = clicked.clone();
            moved.setAmount(have + take);
            m.inv.setItem(target, moved);
            clicked.setAmount(clicked.getAmount() - take);
            if (complete(m)) {
                chooseArena(m.boss);
                Fight fight = fights.get(m.boss);
                if (world(m.boss.env) == null) p.sendMessage(text("&eThere is no " + m.boss.env.name().toLowerCase(Locale.ROOT) + " world on this server, so your items are returned."));
                else if (fight.busy()) p.sendMessage(text("&eThis boss is already awake, so your items are returned."));
                else {
                    for (int in = 6; in < 9; in++) m.inv.setItem(in, null); // consumed
                    fight.startInArena(p);
                }
                getServer().getScheduler().runTask(this, () -> p.closeInventory());
            }
            return;
        }
    }

    private boolean complete(Menu m) {
        for (int n = 0; n < m.items.length; n++) {
            int have = 0;
            for (int in = 6; in < 9; in++) {
                ItemStack i = m.inv.getItem(in);
                if (i != null && i.getType() == m.items[n]) have += i.getAmount();
            }
            if (have < m.amounts[n]) return false;
        }
        return true;
    }

    private void give(Player p, ItemStack item) {
        p.getInventory().addItem(item).values().forEach(left -> p.getWorld().dropItem(p.getLocation(), left));
    }

    private void refund(Player p, Menu m) {
        for (int in = 6; in < 9; in++) {
            ItemStack i = m.inv.getItem(in);
            if (i != null) { give(p, i); m.inv.setItem(in, null); }
        }
    }

    @EventHandler public void onClose(InventoryCloseEvent e) {
        if (e.getInventory().getHolder() instanceof Menu m) refund((Player) e.getPlayer(), m);
    }

    /** Picks the permanent arena spot once: away from spawn and from other arenas. */
    private void chooseArena(Boss b) {
        String path = "arena." + b.id();
        if (getConfig().contains(path)) return;
        int min = b.env == World.Environment.THE_END ? 1500 : 500;
        ThreadLocalRandom r = ThreadLocalRandom.current();
        int x, z;
        boolean bad;
        do {
            x = r.nextInt(-b.radius, b.radius + 1);
            z = r.nextInt(-b.radius, b.radius + 1);
            double d = Math.hypot(x, z);
            bad = d < min || d > b.radius;
            for (Boss o : Boss.values())
                if (o.env == b.env && getConfig().contains("arena." + o.id())
                        && Math.hypot(x - getConfig().getInt("arena." + o.id() + ".x"),
                                      z - getConfig().getInt("arena." + o.id() + ".z")) < 300) bad = true;
        } while (bad);
        getConfig().set(path + ".x", x);
        getConfig().set(path + ".z", z);
        saveConfig();
        if (getConfig().contains("temple.y")) pedestal(b);
    }

    // ---------- swords ----------

    boolean isSwordOf(ItemStack item, Boss b) {
        return item != null && item.hasItemMeta()
                && b.id().equals(item.getItemMeta().getPersistentDataContainer().get(sword, PersistentDataType.STRING));
    }

    /** Extra max health the Sword of the Cosmos gives for an absorbed mob with this much max health. */
    double absorbBonus(double mobMaxHealth) {
        return mobMaxHealth * getConfig().getDouble("swords.cosmos.absorb-bonus-percent", 20) / 100;
    }

    /** Health as hearts for display: 4 health is 2 hearts. */
    static String hearts(double health) { return plain(health / 2); }

    private static String plain(Object o) {
        if (o instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())) return String.valueOf(n.longValue());
        if (o instanceof Number n) return String.format(Locale.ROOT, "%.1f", n.doubleValue());
        return String.valueOf(o);
    }

    /** The lore of a sword from config.yml (swords.<sword>.lore). The Cosmos sword also shows what it holds. */
    List<Component> lore(Boss b, org.bukkit.persistence.PersistentDataContainer pdc) {
        org.bukkit.configuration.ConfigurationSection s = getConfig().getConfigurationSection("swords." + b.swordKey());
        String color = String.format("&#%06X", b.from);
        List<Component> out = new ArrayList<>();
        if (s != null) {
            for (String line : s.getStringList("lore")) {
                String l = line.replace("{color}", color);
                for (String k : s.getKeys(false)) {
                    if (s.isList(k) || s.isConfigurationSection(k)) continue;
                    l = l.replace("{" + k + "}", plain(s.get(k)));
                }
                out.add(text(l));
            }
        }
        if (b == Boss.COSMOS) {
            String name = pdc.get(new NamespacedKey(this, "abs_name"), PersistentDataType.STRING);
            Double hp = pdc.get(new NamespacedKey(this, "abs_hp"), PersistentDataType.DOUBLE);
            out.add(text(""));
            out.add(text(name == null || hp == null ? color + "Absorbed: &8nothing"
                    : color + "Absorbed: &f" + name + " &7(+" + hearts(absorbBonus(hp)) + " hearts)"));
        }
        return out;
    }

    ItemStack swordOf(Boss b) {
        ItemStack item = new ItemStack(Material.NETHERITE_SWORD);
        ItemMeta m = item.getItemMeta();
        m.displayName(gradient(b.sword, b.from, b.to));
        int sharpness = getConfig().getInt("swords.sharpness", 5);
        if (sharpness > 0) m.addEnchant(Enchantment.SHARPNESS, sharpness, true);
        m.addEnchant(Enchantment.UNBREAKING, 3, true);
        m.addEnchant(Enchantment.MENDING, 1, true);
        m.addEnchant(Enchantment.LOOTING, 4, true);
        m.setUnbreakable(true);
        m.setItemModel(new NamespacedKey("bosses", b.id() + "_sword"));
        m.getPersistentDataContainer().set(sword, PersistentDataType.STRING, b.id());
        m.lore(lore(b, m.getPersistentDataContainer()));
        item.setItemMeta(m);
        return item;
    }

    private boolean isSword(Entity e) {
        return e instanceof Item i && i.getItemStack().hasItemMeta()
                && i.getItemStack().getItemMeta().getPersistentDataContainer().has(sword);
    }

    @EventHandler public void onItemSpawn(ItemSpawnEvent e) {
        if (!isSword(e.getEntity())) return;
        e.getEntity().setInvulnerable(true);
        e.getEntity().setUnlimitedLifetime(true);
    }

    @EventHandler public void onItemDamage(EntityDamageEvent e) { if (isSword(e.getEntity())) e.setCancelled(true); }

    @EventHandler public void onItemBurn(EntityCombustEvent e) { if (isSword(e.getEntity())) e.setCancelled(true); }

    // ---------- commands ----------

    @Override public boolean onCommand(CommandSender s, Command c, String label, String[] a) {
        if (a.length >= 1 && a[0].equalsIgnoreCase("rune")) {
            if (!runes.command(s, Arrays.copyOfRange(a, 1, a.length))) s.sendMessage("Usage: /boss rune <give|bearer|clear|reload>");
            return true;
        }
        if (c.getName().equalsIgnoreCase("recipe")) {
            if (!(s instanceof Player p)) { s.sendMessage("Only players can open the recipe screen."); return true; }
            races.openRecipe(p, runes.recipeGrid(), runes.recipeResult());
            return true;
        }
        if (a.length >= 2 && a[0].equalsIgnoreCase("race")) {
            Player target = Bukkit.getPlayerExact(a[1]);
            if (target == null) { s.sendMessage("That player is not online."); return true; }
            if (a.length == 2) { s.sendMessage(target.getName() + " is a " + races.raceOf(target)); return true; }
            Race r = Race.find(a[2]);
            if (r == null && !a[2].equalsIgnoreCase("none")) return false;
            races.setRace(target, r, r != null);
            s.sendMessage(target.getName() + " is now " + (r == null ? "raceless" : "a " + r.display) + ".");
            return true;
        }
        if (a.length == 3 && a[0].equalsIgnoreCase("item") && a[1].equalsIgnoreCase("give") && a[2].equalsIgnoreCase("reroll")) {
            if (!(s instanceof Player p)) return false;
            give(p, races.reroll());
            return true;
        }
        if (a.length == 3 && a[0].equalsIgnoreCase("item") && a[1].equalsIgnoreCase("give") && mobs.item(a[2].toLowerCase()) != null) {
            if (!(s instanceof Player p)) return false;
            give(p, mobs.item(a[2].toLowerCase()));
            return true;
        }
        if (a.length == 3 && a[0].equalsIgnoreCase("mob") && a[1].equalsIgnoreCase("spawn")) {
            Mobs.Kind k = Mobs.Kind.find(a[2]);
            if (k == null || !(s instanceof Player p)) return false;
            mobs.spawn(k, p.getLocation().add(p.getLocation().getDirection().setY(0).normalize().multiply(5)));
            s.sendMessage("Spawned a " + k.display.toLowerCase() + ".");
            return true;
        }
        if (a.length == 1 && a[0].equalsIgnoreCase("setup")) { setup(s); return true; }
        if (a.length == 1 && a[0].equalsIgnoreCase("reload")) {
            reloadConfig();
            Models.textured = getConfig().getBoolean("models.textured", true);
            races.registerRecipe();
            if (runes != null) runes.reload();
            s.sendMessage("Config reloaded. New health and damage values apply to the next fight.");
            return true;
        }
        if (a.length == 3 && a[0].equalsIgnoreCase("item") && a[1].equalsIgnoreCase("give") && Boss.find(a[2]) != null) {
            Boss b = Boss.find(a[2]);
            if (b == null || !(s instanceof Player p)) return false;
            give(p, swordOf(b));
            return true;
        }
        if (a.length == 3 && a[0].equalsIgnoreCase("arena") && a[1].equalsIgnoreCase("remove")) {
            Boss b = Boss.find(a[2]);
            if (b == null) return false;
            removeArena(s, b);
            return true;
        }
        if (a.length != 2) return false;
        if (a[0].equalsIgnoreCase("remove") && a[1].equalsIgnoreCase("temple")) {
            removeTemple();
            s.sendMessage("Temple removed and land restored.");
            return true;
        }
        Boss b = Boss.find(a[1]);
        if (b == null) return false;
        switch (a[0].toLowerCase()) {
            case "summon" -> {
                if (!(s instanceof Player p)) return false;
                fights.get(b).spawn(p.getLocation().add(p.getLocation().getDirection().setY(0).normalize().multiply(10)));
            }
            case "kill" -> { kill(b); fights.get(b).stop(); }
            case "arena" -> {
                if (!(s instanceof Player p)) return false;
                World aw = world(b.env);
                if (aw == null) {
                    s.sendMessage("There is no " + b.env.name().toLowerCase(Locale.ROOT) + " world on this server.");
                    return true;
                }
                if (Arena.working(b) || fights.get(b).busy()) {
                    s.sendMessage("That arena is busy, try again in a moment.");
                    return true;
                }
                chooseArena(b);
                int ax = getConfig().getInt("arena." + b.id() + ".x"), az = getConfig().getInt("arena." + b.id() + ".z");
                s.sendMessage("Building the " + b.id() + " arena at X: " + ax + "  Z: " + az + ". This takes a few seconds.");
                Arena.build(this, b, aw, ax, az, ok -> {
                    if (!ok) { p.sendMessage("The arena could not be built. Check the console."); return; }
                    p.teleportAsync(new Location(aw, ax + .5, getConfig().getInt("arena." + b.id() + ".y") + 1, az + .5));
                    p.sendMessage("The " + b.id() + " arena is ready.");
                });
                return true;
            }
            case "remove" -> { removeArena(s, b); return true; }
            default -> { return false; }
        }
        s.sendMessage("Done: " + a[0] + " " + b.id());
        return true;
    }

    /** Removes the boss (if it is awake) and its arena, and puts the original land back. */
    private void removeArena(CommandSender s, Boss b) {
        World aw = world(b.env);
        if (Arena.working(b)) {
            s.sendMessage("That arena is busy, try again in a moment.");
            return;
        }
        kill(b);
        fights.get(b).stop();
        clearEntities(b);
        Runnable forget = () -> {
            getConfig().set("arena." + b.id(), null);
            saveConfig();
            if (getConfig().contains("temple.y")) pedestal(b);   // the sign goes back to X: ???  Z: ???
            s.sendMessage("The " + b.id() + " boss and arena were removed and the land was restored.");
        };
        if (aw == null) forget.run();
        else Arena.restore(this, b, aw, ok -> {
            if (ok) forget.run();
            else s.sendMessage("The land of the " + b.id() + " arena could not be restored. Check the console.");
        });
    }

    @Override public List<String> onTabComplete(CommandSender s, Command c, String label, String[] a) {
        if (c.getName().equalsIgnoreCase("recipe")) return List.of();
        if (a.length >= 2 && a[0].equalsIgnoreCase("rune")) return runes.complete(Arrays.copyOfRange(a, 1, a.length));
        List<String> names = new ArrayList<>(Arrays.stream(Boss.values()).map(Boss::id).toList());
        List<String> options = switch (a.length) {
            case 1 -> List.of("setup", "summon", "kill", "remove", "arena", "reload", "item", "race", "mob", "rune");
            case 2 -> {
                if (a[0].equalsIgnoreCase("mob")) yield List.of("spawn");
                if (a[0].equalsIgnoreCase("race")) yield Bukkit.getOnlinePlayers().stream().map(Player::getName).toList();
                if (a[0].equalsIgnoreCase("item")) yield List.of("give");
                if (a[0].equalsIgnoreCase("remove")) names.add("temple");
                if (a[0].equalsIgnoreCase("arena")) names.add("remove");
                yield names;
            }
            case 3 -> {
                if (a[0].equalsIgnoreCase("race")) {
                    List<String> r = new ArrayList<>(Arrays.stream(Race.values()).map(Race::id).toList());
                    r.add("none");
                    yield r;
                }
                if (a[0].equalsIgnoreCase("mob")) yield Arrays.stream(Mobs.Kind.values()).map(k -> k.id).toList();
                if (a[0].equalsIgnoreCase("item")) { List<String> n = new ArrayList<>(names); n.add("reroll"); n.addAll(Mobs.itemIds()); yield n; }
                yield a[0].equalsIgnoreCase("arena") && a[1].equalsIgnoreCase("remove") ? names : List.of();
            }
            default -> List.of();
        };
        return options.stream().filter(o -> o.startsWith(a[a.length - 1].toLowerCase())).toList();
    }
}
