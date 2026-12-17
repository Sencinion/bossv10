package me.bosses;

import com.google.common.collect.Multimap;
import net.kyori.adventure.text.Component;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.Block;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockCookEvent;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.EquipmentSlotGroup;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Bears and boars. A hoglin carries the hitbox (so they charge and toss you like a hoglin) and is invisible;
 * an animated item-model body from the resource pack follows it. Both spawn next to natural wolf spawns.
 * Also owns their drops: meat (raw, or cooked when killed burning), the Bear Claw and the Boar Tusk.
 */
final class Mobs implements Listener {
    enum Kind {
        BEAR("bear", "Bear", 0xB5835A), BOAR("boar", "Boar", 0xC9A27A);
        final String id, display;
        final int color;
        Kind(String id, String display, int color) { this.id = id; this.display = display; this.color = color; }
        static Kind find(String s) { for (Kind k : values()) if (k.id.equalsIgnoreCase(s)) return k; return null; }
    }

    private enum Role { BODY, HEAD, FL, FR, BL, BR }

    /** A part of a model: its joint (in sixteenths of a block, +Z is the front) and what it does when animated. */
    private record Part(String name, Role role, float jx, float jy, float jz) { }

    /** A bear or boar alive in the world. */
    private static final class Wild {
        final Kind kind;
        final Hoglin body;
        final Map<Part, ItemDisplay> parts = new LinkedHashMap<>();
        Location last;
        double phase;
        float amp;
        int attack;
        Wild(Kind kind, Hoglin body) { this.kind = kind; this.body = body; }
    }

    /** What each item is made of. */
    private record Def(Material base, String model, String path, String name, int color) { }

    private static final Map<String, Def> ITEMS = new LinkedHashMap<>();
    static {
        ITEMS.put("bear_meat_raw", new Def(Material.BEEF, "bear_meat_raw", "mob-items.bear-meat-raw", "Raw Bear Meat", 0xC0504D));
        ITEMS.put("bear_meat", new Def(Material.COOKED_BEEF, "bear_meat_cooked", "mob-items.bear-meat", "Bear Meat", 0x8B5A3C));
        ITEMS.put("boar_meat_raw", new Def(Material.BEEF, "boar_meat_raw", "mob-items.boar-meat-raw", "Raw Boar Meat", 0xD98880));
        ITEMS.put("boar_meat", new Def(Material.COOKED_BEEF, "boar_meat_cooked", "mob-items.boar-meat", "Boar Meat", 0xA9714B));
        ITEMS.put("bear_claw", new Def(Material.NAUTILUS_SHELL, "bear_claw", "bear-claw", "Bear Claw", 0xB5835A));
        ITEMS.put("boar_tusk", new Def(Material.DISC_FRAGMENT_5, "boar_tusk", "boar-tusk", "Boar Tusk", 0xEADFC0));
    }

    private static final Map<Kind, List<Part>> PARTS = loadParts();

    private final BossPlugin plugin;
    private final NamespacedKey kindKey, itemKey, bleedKey, tuskKey;
    private final Map<UUID, Wild> wild = new HashMap<>();
    private final Set<UUID> bleeding = new HashSet<>();
    private int tick;

    Mobs(BossPlugin plugin) {
        this.plugin = plugin;
        kindKey = new NamespacedKey(plugin, "wild");
        itemKey = new NamespacedKey(plugin, "mobitem");
        bleedKey = new NamespacedKey(plugin, "bleed");
        tuskKey = new NamespacedKey(plugin, "tusks");
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 2L, 1L);
        // models of mobs already in loaded chunks (after a reload)
        Bukkit.getScheduler().runTask(plugin, () -> {
            for (World w : Bukkit.getWorlds()) for (Hoglin h : w.getEntitiesByClass(Hoglin.class)) attach(h);
        });
    }

    private static Map<Kind, List<Part>> loadParts() {
        Map<Kind, List<Part>> map = new EnumMap<>(Kind.class);
        try (InputStream in = Mobs.class.getResourceAsStream("/mobparts.txt");
             BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            for (String line : r.lines().toList()) {
                String[] a = line.trim().split(" ");
                if (a.length < 6) continue;      // kind part role x y z
                Kind k = Kind.find(a[0]);
                if (k == null) continue;
                map.computeIfAbsent(k, x -> new ArrayList<>()).add(new Part(a[1], Role.valueOf(a[2]),
                        Float.parseFloat(a[3]), Float.parseFloat(a[4]), Float.parseFloat(a[5])));
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Could not read mobparts.txt", ex);
        }
        return map;
    }

    // ---------- config ----------

    private double cfg(Kind k, String key, double fallback) {
        return plugin.getConfig().getDouble("mobs." + k.id + "." + key, fallback);
    }

    // ---------- items ----------

    ItemStack item(String id) {
        Def d = ITEMS.get(id);
        if (d == null) return null;
        ItemStack stack = new ItemStack(d.base());
        ItemMeta m = stack.getItemMeta();
        ConfigurationSection s = plugin.getConfig().getConfigurationSection(d.path());
        String name = s == null ? d.name() : s.getString("name", d.name());
        // meat keeps its normal name (Raw Beef, Steak); only the claw and the tusk are named
        if (!id.endsWith("meat") && !id.endsWith("meat_raw"))
            m.displayName(BossPlugin.text(name.contains("&") ? name : String.format("&#%06X&l%s", d.color(), name)));
        m.lore(lines(d.path(), "lore", String.format("&#%06X", d.color())));
        m.setItemModel(new NamespacedKey("bosses", d.model()));
        m.getPersistentDataContainer().set(itemKey, PersistentDataType.STRING, id);
        stack.setItemMeta(m);
        return stack;
    }

    static Set<String> itemIds() { return ITEMS.keySet(); }

    private String itemId(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return null;
        return it.getItemMeta().getPersistentDataContainer().get(itemKey, PersistentDataType.STRING);
    }

    private static String plain(Object o) {
        if (o instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())) return String.valueOf(n.longValue());
        return String.valueOf(o);
    }

    /** The lore list at path.key in config.yml. {color} and every number in that section are placeholders. */
    private List<Component> lines(String path, String key, String color) {
        List<Component> out = new ArrayList<>();
        ConfigurationSection s = plugin.getConfig().getConfigurationSection(path);
        if (s == null) return out;
        for (String line : s.getStringList(key)) {
            String l = line.replace("{color}", color);
            for (String k : s.getKeys(false)) {
                if (s.isList(k) || s.isConfigurationSection(k)) continue;
                l = l.replace("{" + k + "}", plain(s.get(k)));
            }
            if (path.equals("bear-claw")) l = l.replace("{chance}", plain(cfg(Kind.BEAR, "claw-chance", .1) * 100));
            if (path.equals("boar-tusk")) l = l.replace("{chance}", plain(cfg(Kind.BOAR, "tusk-chance", .1) * 100));
            out.add(BossPlugin.text(l));
        }
        return out;
    }

    @EventHandler public void onCraft(PrepareItemCraftEvent e) {
        for (ItemStack it : e.getInventory().getMatrix())
            if (itemId(it) != null) { e.getInventory().setResult(null); return; }
    }

    /** Raw bear and boar meat cook into their own cooked meat in a furnace, smoker or campfire. */
    @EventHandler public void onCook(BlockCookEvent e) {
        String id = itemId(e.getSource());
        if (id == null) return;
        String cooked = switch (id) { case "bear_meat_raw" -> "bear_meat"; case "boar_meat_raw" -> "boar_meat"; default -> null; };
        if (cooked != null) e.setResult(item(cooked));
    }

    // ---------- spawning ----------

    Hoglin spawn(Kind k, Location at) {
        Hoglin h = at.getWorld().spawn(at, Hoglin.class, mob -> {
            mob.getPersistentDataContainer().set(kindKey, PersistentDataType.STRING, k.id);
            mob.setImmuneToZombification(true);
            mob.setAdult();
            mob.setSilent(true);              // the model makes its own sounds
            mob.setInvisible(true);
            mob.setRemoveWhenFarAway(true);
            mob.getAttribute(Attribute.SCALE).setBaseValue(cfg(k, "scale", k == Kind.BEAR ? 1.2 : .85));
            double hp = Math.max(1, Math.min(1024, cfg(k, "health", k == Kind.BEAR ? 40 : 24)));
            mob.getAttribute(Attribute.MAX_HEALTH).setBaseValue(hp);
            mob.setHealth(hp);
            mob.getAttribute(Attribute.ATTACK_DAMAGE).setBaseValue(cfg(k, "damage", k == Kind.BEAR ? 8 : 6));
            plugin.markBody(mob);             // swords leave it alone (no absorbing it, no spout)
        });
        attach(h);
        return h;
    }

    private Kind kindOf(Entity e) {
        return Kind.find(e.getPersistentDataContainer().get(kindKey, PersistentDataType.STRING));
    }

    /** Every natural wolf spawn also spawns a bear and a boar next to it, with the chance from config.yml. */
    @EventHandler(ignoreCancelled = true) public void onSpawn(CreatureSpawnEvent e) {
        if (e.getEntityType() != EntityType.WOLF || !plugin.getConfig().getBoolean("mobs.enabled", true)) return;
        CreatureSpawnEvent.SpawnReason r = e.getSpawnReason();
        if (r != CreatureSpawnEvent.SpawnReason.NATURAL && r != CreatureSpawnEvent.SpawnReason.CHUNK_GEN) return;
        double chance = plugin.getConfig().getDouble("mobs.spawn-chance", 1.0);
        Location l = e.getLocation().clone();
        for (Kind k : Kind.values()) {
            if (ThreadLocalRandom.current().nextDouble() >= chance) continue;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!l.getWorld().isChunkLoaded(l.getBlockX() >> 4, l.getBlockZ() >> 4)) return;
                Location at = spotNear(l);
                if (at != null) spawn(k, at);
            });
        }
    }

    private Location spotNear(Location l) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        World w = l.getWorld();
        for (int i = 0; i < 10; i++) {
            int x = l.getBlockX() + rnd.nextInt(-4, 5), z = l.getBlockZ() + rnd.nextInt(-4, 5);
            for (int dy = 2; dy >= -2; dy--) {
                int y = l.getBlockY() + dy;
                Block below = w.getBlockAt(x, y - 1, z);
                if (!below.getType().isSolid() || below.isLiquid()) continue;
                if (!w.getBlockAt(x, y, z).isPassable() || !w.getBlockAt(x, y + 1, z).isPassable()
                        || !w.getBlockAt(x, y + 2, z).isPassable()) continue;
                if (w.getBlockAt(x, y, z).isLiquid()) continue;
                return new Location(w, x + .5, y, z + .5, rnd.nextFloat() * 360f, 0f);
            }
        }
        return null;
    }

    @EventHandler public void onLoad(EntitiesLoadEvent e) {
        for (Entity en : e.getEntities()) if (en instanceof Hoglin h) attach(h);
    }

    // ---------- the model ----------

    private void attach(Hoglin h) {
        Kind k = kindOf(h);
        if (k == null || wild.containsKey(h.getUniqueId()) || !h.isValid()) return;
        Wild w = new Wild(k, h);
        for (Part p : PARTS.getOrDefault(k, List.of())) {
            ItemStack item = new ItemStack(Material.PAPER);
            ItemMeta m = item.getItemMeta();
            m.setItemModel(new NamespacedKey("bosses", k.id + "_" + p.name()));
            item.setItemMeta(m);
            ItemDisplay d = h.getWorld().spawn(h.getLocation(), ItemDisplay.class, e -> {
                e.setItemStack(item);
                e.setTransformation(transform(p, new Quaternionf(), 0));
                e.setTeleportDuration(2);
                e.setInterpolationDuration(2);
                e.setDisplayWidth(4);
                e.setDisplayHeight(3);
                e.setPersistent(false);
            });
            w.parts.put(p, d);
        }
        wild.put(h.getUniqueId(), w);
    }

    private static Transformation transform(Part p, Quaternionf rot, float bob) {
        return new Transformation(new Vector3f(p.jx() / 16f, p.jy() / 16f + bob, p.jz() / 16f), rot,
                new Vector3f(1, 1, 1), new Quaternionf());
    }

    private static float wrap(float deg) {
        deg %= 360;
        if (deg >= 180) deg -= 360;
        if (deg < -180) deg += 360;
        return deg;
    }

    private void tick() {
        tick++;
        Iterator<Wild> it = wild.values().iterator();
        while (it.hasNext()) {
            Wild w = it.next();
            Hoglin b = w.body;
            if (!b.isValid() || b.isDead()) {
                w.parts.values().forEach(Entity::remove);
                it.remove();
                continue;
            }
            if (tick % 2 != 0) continue;
            Location at = b.getLocation();
            double dist = w.last == null || w.last.getWorld() != at.getWorld() ? 0
                    : Math.hypot(at.getX() - w.last.getX(), at.getZ() - w.last.getZ());
            w.last = at.clone();
            boolean moving = dist > .02;
            if (moving) w.phase += Math.min(dist, .6) * 3.5;
            w.amp += ((moving ? 1f : 0f) - w.amp) * .35f;
            float swing = (float) Math.sin(w.phase) * .75f * w.amp;
            float bob = (float) Math.abs(Math.sin(w.phase)) * .012f * w.amp;

            float bodyYaw = b.getBodyYaw();
            float rel = Math.max(-35, Math.min(35, wrap(at.getYaw() - bodyYaw)));
            float pitch = Math.max(-12, Math.min(18, at.getPitch() * .5f));
            float head = (float) Math.toRadians(pitch) + (float) Math.sin(tick * .07) * .03f;
            if (w.attack > 0) {                  // the head dips, then throws up like a hoglin's toss
                int t = 12 - w.attack;
                head += t < 4 ? .35f * t / 4f : t < 8 ? .35f - .9f * (t - 4) / 4f : -.55f + .55f * (t - 8) / 4f;
                w.attack -= 2;
            }
            Location face = at.clone();
            face.setYaw(bodyYaw);
            face.setPitch(0);
            for (Map.Entry<Part, ItemDisplay> en : w.parts.entrySet()) {
                Part p = en.getKey();
                ItemDisplay d = en.getValue();
                if (!d.isValid()) continue;
                Quaternionf q = new Quaternionf();
                switch (p.role()) {
                    case HEAD -> q.rotationYXZ((float) -Math.toRadians(rel), head, 0);
                    case FL, BR -> q.rotationX(swing);
                    case FR, BL -> q.rotationX(-swing);
                    default -> { }
                }
                d.setInterpolationDelay(0);
                d.setTransformation(transform(p, q, p.role() == Role.BODY ? bob : 0));
                d.teleport(face);
            }
            if (tick % 40 == 0 && ThreadLocalRandom.current().nextInt(6) == 0) sound(w.kind, "ambient", at);
        }
    }

    private void sound(Kind k, String what, Location at) {
        Sound s = switch (k) {
            case BEAR -> switch (what) {
                case "hurt" -> Sound.ENTITY_POLAR_BEAR_HURT;
                case "death" -> Sound.ENTITY_POLAR_BEAR_DEATH;
                case "attack" -> Sound.ENTITY_POLAR_BEAR_WARNING;
                default -> Sound.ENTITY_POLAR_BEAR_AMBIENT;
            };
            case BOAR -> switch (what) {
                case "hurt" -> Sound.ENTITY_HOGLIN_HURT;
                case "death" -> Sound.ENTITY_HOGLIN_DEATH;
                case "attack" -> Sound.ENTITY_HOGLIN_ATTACK;
                default -> Sound.ENTITY_HOGLIN_AMBIENT;
            };
        };
        at.getWorld().playSound(at, s, 1.4f, k == Kind.BEAR ? .8f : 1f);
    }

    /** The body flashes red and the mob grunts when hurt. */
    @EventHandler(ignoreCancelled = true) public void onHurt(EntityDamageEvent e) {
        Wild w = wild.get(e.getEntity().getUniqueId());
        if (w == null) return;
        sound(w.kind, "hurt", e.getEntity().getLocation());
        for (ItemDisplay d : w.parts.values()) {
            d.setGlowColorOverride(Color.RED);
            d.setGlowing(true);
        }
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            for (ItemDisplay d : w.parts.values()) if (d.isValid()) d.setGlowing(false);
        }, 6L);
    }

    /** When the mob hits something, the head swings. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true) public void onAttack(EntityDamageByEntityEvent e) {
        Wild w = wild.get(e.getDamager().getUniqueId());
        if (w != null) {
            w.attack = 12;
            sound(w.kind, "attack", e.getDamager().getLocation());
        }
        bleedCheck(e);
    }

    // ---------- drops ----------

    @EventHandler public void onDeath(EntityDeathEvent e) {
        Kind k = kindOf(e.getEntity());
        if (k == null) return;
        e.getDrops().clear();
        LivingEntity dead = e.getEntity();
        sound(k, "death", dead.getLocation());
        Wild w = wild.remove(dead.getUniqueId());
        if (w != null) w.parts.values().forEach(Entity::remove);
        Player killer = dead.getKiller();
        ItemStack weapon = killer == null ? null : killer.getInventory().getItemInMainHand();
        int looting = weapon == null ? 0 : weapon.getEnchantmentLevel(Enchantment.LOOTING);
        boolean cooked = dead.getFireTicks() > 0 || (weapon != null && weapon.getEnchantmentLevel(Enchantment.FIRE_ASPECT) > 0);
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        int min = (int) cfg(k, "meat-min", 1), max = Math.max(min, (int) cfg(k, "meat-max", 3));
        int n = min + rnd.nextInt(max - min + 1) + (looting > 0 ? rnd.nextInt(looting + 1) : 0);
        ItemStack meat = item(k.id + (cooked ? "_meat" : "_meat_raw"));
        meat.setAmount(Math.max(1, n));
        e.getDrops().add(meat);                   // always: meat drops 100% of the time
        double chance = cfg(k, k == Kind.BEAR ? "claw-chance" : "tusk-chance", .1);
        // Angelic players get the claw and the tusk much more often
        if (killer != null && plugin.races() != null && plugin.races().raceOf(killer) == Race.ANGELIC)
            chance = plugin.getConfig().getDouble("charms.angelic.drop-chance", .5);
        if (rnd.nextDouble() < chance) e.getDrops().add(item(k == Kind.BEAR ? "bear_claw" : "boar_tusk"));
    }

    // ---------- applying a claw or a tusk ----------

    private static boolean isSword(ItemStack it) { return it.getType().name().endsWith("_SWORD"); }

    private static EquipmentSlot armorSlot(ItemStack it) {
        String n = it.getType().name();
        if (n.endsWith("_HELMET")) return EquipmentSlot.HEAD;
        if (n.endsWith("_CHESTPLATE")) return EquipmentSlot.CHEST;
        if (n.endsWith("_LEGGINGS")) return EquipmentSlot.LEGS;
        if (n.endsWith("_BOOTS")) return EquipmentSlot.FEET;
        return null;
    }

    private static EquipmentSlotGroup group(EquipmentSlot s) {
        return switch (s) {
            case HEAD -> EquipmentSlotGroup.HEAD;
            case CHEST -> EquipmentSlotGroup.CHEST;
            case LEGS -> EquipmentSlotGroup.LEGS;
            default -> EquipmentSlotGroup.FEET;
        };
    }

    /** Hold the claw or tusk on your cursor and right click the sword or armor piece in your inventory. */
    @EventHandler public void onApply(InventoryClickEvent e) {
        if (e.getClick() != ClickType.RIGHT || !(e.getWhoClicked() instanceof Player p)) return;
        ItemStack cursor = e.getCursor(), target = e.getCurrentItem();
        if (cursor == null || target == null || cursor.getType().isAir() || target.getType().isAir()) return;
        String id = itemId(cursor);
        boolean claw = "bear_claw".equals(id), tusk = "boar_tusk".equals(id);
        if (!claw && !tusk) return;
        if (claw && !isSword(target)) return;
        if (tusk && armorSlot(target) == null) return;
        e.setCancelled(true);
        ItemMeta m = target.getItemMeta();
        List<Component> lore = m.lore() == null ? new ArrayList<>() : new ArrayList<>(m.lore());
        if (claw) {
            if (m.getPersistentDataContainer().has(bleedKey)) { p.sendActionBar(BossPlugin.text("&cThis sword already has a claw.")); return; }
            m.getPersistentDataContainer().set(bleedKey, PersistentDataType.BYTE, (byte) 1);
            lore.addAll(lines("bear-claw", "sword-lore", String.format("&#%06X", Kind.BEAR.color)));
        } else {
            EquipmentSlot slot = armorSlot(target);
            int have = m.getPersistentDataContainer().getOrDefault(tuskKey, PersistentDataType.INTEGER, 0);
            if (have >= plugin.getConfig().getInt("boar-tusk.max-per-piece", 1)) {
                p.sendActionBar(BossPlugin.text("&cThis armor already has " + have + " tusk" + (have == 1 ? "" : "s") + "."));
                return;
            }
            if (!m.hasAttributeModifiers()) {   // keep the armor's own armor points when adding ours
                Multimap<Attribute, AttributeModifier> def = target.getType().getDefaultAttributeModifiers(slot);
                if (def != null) for (Map.Entry<Attribute, AttributeModifier> en : def.entries()) m.addAttributeModifier(en.getKey(), en.getValue());
            }
            double armor = plugin.getConfig().getDouble("boar-tusk.armor", 1);
            m.addAttributeModifier(Attribute.ARMOR, new AttributeModifier(new NamespacedKey(plugin, "tusk_" + (have + 1)),
                    armor, AttributeModifier.Operation.ADD_NUMBER, group(slot)));
            m.getPersistentDataContainer().set(tuskKey, PersistentDataType.INTEGER, have + 1);
            lore.addAll(lines("boar-tusk", "armor-lore", String.format("&#%06X", Kind.BOAR.color)));
        }
        m.lore(lore);
        target.setItemMeta(m);
        e.setCurrentItem(target);
        ItemStack rest = cursor.clone();
        rest.setAmount(cursor.getAmount() - 1);
        e.setCursor(rest.getAmount() <= 0 ? null : rest);
        p.playSound(p.getLocation(), Sound.BLOCK_SMITHING_TABLE_USE, 1f, 1.2f);
        p.sendActionBar(BossPlugin.text(claw ? "&cClaw applied!" : "&6Tusk applied!"));
    }

    // ---------- bleeding ----------

    private void bleedCheck(EntityDamageByEntityEvent e) {
        if (e.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK || !(e.getDamager() instanceof Player p)
                || !(e.getEntity() instanceof LivingEntity t) || bleeding.contains(t.getUniqueId())) return;
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (!hand.hasItemMeta() || !hand.getItemMeta().getPersistentDataContainer().has(bleedKey)) return;
        int ticks = Math.max(1, plugin.getConfig().getInt("bear-claw.ticks", 1));
        int interval = Math.max(1, plugin.getConfig().getInt("bear-claw.interval", 20));
        double damage = plugin.getConfig().getDouble("bear-claw.damage", 1);
        new BukkitRunnable() {
            int n;
            @Override public void run() {
                if (!t.isValid() || t.isDead()) { cancel(); return; }
                t.getWorld().spawnParticle(Particle.DUST, t.getLocation().add(0, t.getHeight() * .6, 0), 14, .25, .3, .25, 0,
                        new Particle.DustOptions(Color.fromRGB(0xA00000), 1.3f));
                bleeding.add(t.getUniqueId());
                try { Fx.hurt(t, damage, p); } finally { bleeding.remove(t.getUniqueId()); }
                if (++n >= ticks) cancel();
            }
        }.runTaskTimer(plugin, interval, interval);
    }

    void shutdown() {
        for (Wild w : wild.values()) w.parts.values().forEach(Entity::remove);
        wild.clear();
    }
}
