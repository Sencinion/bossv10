package me.bosses;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityTransformEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;
import org.bukkit.util.Vector;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The Rune Bearer: every few minutes one spawns near a random player. It looks like a player (a mannequin with the
 * Herobrine skin and full Protection IV netherite) but is driven by an invisible husk, which does the walking,
 * the fighting and the taking of damage. The armor is only worn and never drops. On death it drops a random rune.
 */
final class RuneBearers implements Listener {
    static final String DRIVER = "rune_bearer", VISUAL = "rune_bearer_visual";

    private static final class Bearer {
        final Husk driver;
        LivingEntity visual;
        BossBar bar;
        final long born = System.currentTimeMillis();
        int lastAttack = -1000, lastWind = -1000, nextCoords;
        boolean airborne;
        double apex;
        Bearer(Husk driver) { this.driver = driver; }
    }

    private final BossPlugin plugin;
    private final RuneModule runes;
    private final Map<UUID, Bearer> alive = new HashMap<>();
    private BukkitTask spawnTask, tickTask;
    private int tick;

    RuneBearers(BossPlugin plugin, RuneModule runes) { this.plugin = plugin; this.runes = runes; }

    private double num(String key, double fallback) { return runes.cfg.getDouble("bearer." + key, fallback); }

    // ================================================================ lifecycle

    void start() {
        sweep();
        tickTask = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
        if (runes.cfg.getBoolean("spawn.enabled", true)) {
            long period = Math.max(20L, (long) (runes.cfg.getDouble("spawn.interval-minutes", 10) * 1200));
            spawnTask = Bukkit.getScheduler().runTaskTimer(plugin, this::spawnRandom, period, period);
        }
    }

    void restart() { stopTasks(); start(); }

    private void stopTasks() {
        if (spawnTask != null) spawnTask.cancel();
        if (tickTask != null) tickTask.cancel();
        spawnTask = tickTask = null;
    }

    void shutdown() { stopTasks(); clear(); }

    /** Removes every Rune Bearer. Returns how many were alive. */
    int clear() {
        int n = alive.size();
        for (Bearer b : new ArrayList<>(alive.values())) cleanup(b);
        alive.clear();
        return n;
    }

    /** Removes leftovers from a crash (they are tagged, never saved, but chunk data can be old). */
    private void sweep() {
        for (World w : Bukkit.getWorlds()) for (Entity e : w.getEntities())
            if (isLeftover(e)) e.remove();
    }

    private boolean isLeftover(Entity e) {
        Set<String> tags = e.getScoreboardTags();
        return (tags.contains(DRIVER) || tags.contains(VISUAL)) && !tracked(e);
    }

    private boolean tracked(Entity e) {
        for (Bearer b : alive.values()) if (b.driver == e || b.visual == e) return true;
        return false;
    }

    @EventHandler public void onEntitiesLoad(EntitiesLoadEvent e) {
        for (Entity en : e.getEntities()) if (isLeftover(en)) en.remove();
    }

    // ================================================================ spawning

    private void spawnRandom() {
        if (alive.size() >= (int) runes.cfg.getDouble("spawn.max-alive", 1)) return;
        List<String> envs = runes.cfg.getStringList("spawn.environments");
        List<Player> candidates = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (!Fx.alive(p)) continue;
            if (!envs.isEmpty() && envs.stream().noneMatch(s -> s.equalsIgnoreCase(p.getWorld().getEnvironment().name()))) continue;
            candidates.add(p);
        }
        if (candidates.isEmpty()) return;
        spawnNear(candidates.get(ThreadLocalRandom.current().nextInt(candidates.size())), false);
    }

    /** Tries to find a spot between min-distance and radius blocks from the player, then spawns a Rune Bearer there. */
    void spawnNear(Player p, boolean forced) { attempt(p, forced, 25); }

    private void attempt(Player p, boolean forced, int left) {
        if (left <= 0 || !p.isOnline()) {
            if (left <= 0) plugin.getLogger().info("Rune Bearer: no safe spot found near " + p.getName() + ", skipped.");
            return;
        }
        ThreadLocalRandom r = ThreadLocalRandom.current();
        double min = runes.cfg.getDouble("spawn.min-distance", 30), max = Math.max(min + 1, runes.cfg.getDouble("spawn.radius", 100));
        double angle = r.nextDouble() * Math.PI * 2, dist = min + r.nextDouble() * (max - min);
        World w = p.getWorld();
        int x = (int) Math.floor(p.getLocation().getX() + Math.cos(angle) * dist);
        int z = (int) Math.floor(p.getLocation().getZ() + Math.sin(angle) * dist);
        w.getChunkAtAsync(x >> 4, z >> 4).thenAccept(chunk -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (!p.isOnline() || p.getWorld() != w) return;
            Location spot = findSpot(w, x, z, p.getLocation().getBlockY());
            if (spot == null) { attempt(p, forced, left - 1); return; }
            if (!forced && alive.size() >= (int) runes.cfg.getDouble("spawn.max-alive", 1)) return;
            spawn(spot);
            if (runes.cfg.getBoolean("spawn.announce", true)) {
                String where = runes.cfg.getBoolean("spawn.coordinates-in-chat", true)
                        ? " &7at &f" + spot.getBlockX() + ", " + spot.getBlockY() + ", " + spot.getBlockZ() : "";
                Component msg = BossPlugin.gradient("RUNE BEARER", (int) hex("gradient-from", 0xB14FFF), (int) hex("gradient-to", 0x4FD1FF))
                        .append(BossPlugin.text(" &7has appeared near &f" + p.getName() + where + "&7!"));
                Bukkit.getServer().sendMessage(msg);
            }
        }));
    }

    private long hex(String key, long fallback) {
        try { return Integer.decode(runes.cfg.getString("bearer." + key, "")); } catch (RuntimeException e) { return fallback; }
    }

    /** A solid, dry spot with two blocks of air above it. */
    private Location findSpot(World w, int x, int z, int playerY) {
        int top, bottom;
        if (w.getEnvironment() == World.Environment.NORMAL) {
            top = w.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES) + 1;
            bottom = top - 1;
        } else {   // dimensions with a ceiling: look around the player's height
            top = Math.min(w.getMaxHeight() - 3, playerY + 16);
            bottom = Math.max(w.getMinHeight() + 1, playerY - 24);
        }
        for (int y = top; y >= bottom; y--) {
            var floor = w.getBlockAt(x, y - 1, z);
            var feet = w.getBlockAt(x, y, z);
            var head = w.getBlockAt(x, y + 1, z);
            if (floor.isSolid() && !floor.isLiquid() && floor.getType() != Material.MAGMA_BLOCK
                    && feet.isPassable() && !feet.isLiquid() && head.isPassable() && !head.isLiquid())
                return new Location(w, x + .5, y, z + .5);
        }
        return null;
    }

    /** Spawns a Rune Bearer right here. */
    Husk spawn(Location at) {
        double health = Math.max(1, num("health", 60));
        Husk husk = at.getWorld().spawn(at, Husk.class, h -> {
            h.setInvisible(true);
            h.setSilent(true);
            h.setBaby(false);
            h.setPersistent(false);
            h.setRemoveWhenFarAway(false);
            h.setCanPickupItems(false);
            h.addScoreboardTag(DRIVER);
            plugin.markBody(h);
            set(h, Attribute.MAX_HEALTH, health);
            set(h, Attribute.ATTACK_DAMAGE, 0);   // the Bearer's own sword hits are done in tick()
            set(h, Attribute.MOVEMENT_SPEED, num("move-speed", .3));
            set(h, Attribute.KNOCKBACK_RESISTANCE, num("knockback-resistance", .6));
            set(h, Attribute.FOLLOW_RANGE, Math.max(num("aggro-range", 40), 16));
            set(h, Attribute.ARMOR, num("armor", 20));
            set(h, Attribute.ARMOR_TOUGHNESS, num("armor-toughness", 12));
            set(h, Attribute.STEP_HEIGHT, 1.0);
            h.setHealth(health);
        });
        Bearer b = new Bearer(husk);
        b.visual = spawnVisual(at);
        Component name = BossPlugin.gradient(runes.cfg.getString("bearer.name", "RUNE BEARER"),
                (int) hex("gradient-from", 0xB14FFF), (int) hex("gradient-to", 0x4FD1FF));
        LivingEntity shown = b.visual != null ? b.visual : husk;
        if (b.visual == null) {   // the body could not be spawned: the husk wears the gear itself
            husk.setInvisible(false);
            husk.setSilent(false);
        }
        dress(shown.getEquipment());
        glow(shown);
        shown.customName(name);
        shown.setCustomNameVisible(true);
        int every = (int) runes.cfg.getDouble("spawn.coordinates-every-seconds", 60);
        b.nextCoords = every > 0 ? tick + every * 20 : Integer.MAX_VALUE;
        if (runes.cfg.getBoolean("bearer.boss-bar", true)) b.bar = BossBar.bossBar(name, 1f, BossBar.Color.PURPLE, BossBar.Overlay.PROGRESS);
        alive.put(husk.getUniqueId(), b);
        at.getWorld().playSound(at, Sound.ENTITY_WITHER_SPAWN, 1.2f, 1.6f);
        at.getWorld().spawnParticle(Particle.REVERSE_PORTAL, at.clone().add(0, 1, 0), 80, .4, .9, .4, .3);
        return husk;
    }

    private static void set(LivingEntity e, Attribute a, double v) {
        AttributeInstance i = e.getAttribute(a);
        if (i != null) i.setBaseValue(v);
    }

    /** Full netherite with Protection IV, and a Sharpness IV netherite sword. None of it drops. */
    private void dress(EntityEquipment eq) {
        if (eq == null) return;
        int prot = (int) num("protection-level", 4);
        eq.setHelmet(gear(Material.NETHERITE_HELMET, Enchantment.PROTECTION, prot));
        eq.setChestplate(gear(Material.NETHERITE_CHESTPLATE, Enchantment.PROTECTION, prot));
        eq.setLeggings(gear(Material.NETHERITE_LEGGINGS, Enchantment.PROTECTION, prot));
        eq.setBoots(gear(Material.NETHERITE_BOOTS, Enchantment.PROTECTION, prot));
        if (mace()) eq.setItemInMainHand(gear(Material.MACE, Enchantment.SHARPNESS, 0));    // a plain mace, no enchantments
        else eq.setItemInMainHand(gear(Material.NETHERITE_SWORD, Enchantment.SHARPNESS, (int) num("sword-sharpness", 4)));
        eq.setHelmetDropChance(0f);
        eq.setChestplateDropChance(0f);
        eq.setLeggingsDropChance(0f);
        eq.setBootsDropChance(0f);
        eq.setItemInMainHandDropChance(0f);
    }

    /** bearer.weapon: mace (default, with wind charges) or sword. */
    private boolean mace() { return !"sword".equalsIgnoreCase(runes.cfg.getString("bearer.weapon", "mace")); }

    /** The Bearer glows (purple, so he can be seen through walls) for as long as he is alive. */
    private void glow(LivingEntity e) {
        e.setGlowing(true);
        try {
            Scoreboard sb = Bukkit.getScoreboardManager().getMainScoreboard();
            Team team = sb.getTeam("rune_bearer");
            if (team == null) team = sb.registerNewTeam("rune_bearer");
            team.color(NamedTextColor.LIGHT_PURPLE);
            team.addEntry(e.getUniqueId().toString());
        } catch (RuntimeException ignored) { }
    }

    private void unglow(LivingEntity e) {
        try {
            Team team = Bukkit.getScoreboardManager().getMainScoreboard().getTeam("rune_bearer");
            if (team != null) team.removeEntry(e.getUniqueId().toString());
        } catch (RuntimeException ignored) { }
    }

    private void announceCoords(Bearer b) {
        Location l = b.driver.getLocation();
        String dim = switch (l.getWorld().getEnvironment()) {
            case NETHER -> " &7in the Nether";
            case THE_END -> " &7in the End";
            default -> "";
        };
        Bukkit.getServer().sendMessage(BossPlugin.gradient("RUNE BEARER", (int) hex("gradient-from", 0xB14FFF), (int) hex("gradient-to", 0x4FD1FF))
                .append(BossPlugin.text(" &7is at &f" + l.getBlockX() + ", " + l.getBlockY() + ", " + l.getBlockZ() + dim + "&7!")));
    }

    private static ItemStack gear(Material m, Enchantment e, int level) {
        ItemStack item = new ItemStack(m);
        ItemMeta meta = item.getItemMeta();
        if (level > 0) meta.addEnchant(e, level, true);
        meta.setUnbreakable(true);
        item.setItemMeta(meta);
        return item;
    }

    /**
     * The player-shaped body. A mannequin is summoned with the vanilla command so its skin can come from the
     * resource pack (profile.texture) without depending on a skin server. Returns null if that did not work.
     */
    private LivingEntity spawnVisual(Location at) {
        try {
            UUID id = UUID.randomUUID();
            String skin = runes.cfg.getString("bearer.skin", "bosses:entity/player/herobrine").replaceAll("[^a-zA-Z0-9_:/.\\-]", "");
            String cmd = String.format(Locale.ROOT,
                    "execute in %s run summon minecraft:mannequin %.3f %.3f %.3f "
                            + "{UUID:[I;%d,%d,%d,%d],NoGravity:1b,Silent:1b,Invulnerable:0b,Tags:[\"%s\"],immovable:1b,hide_description:1b,"
                            + "profile:{texture:\"%s\",model:\"wide\"}}",
                    at.getWorld().getKey(), at.getX(), at.getY(), at.getZ(),
                    (int) (id.getMostSignificantBits() >>> 32), (int) id.getMostSignificantBits(),
                    (int) (id.getLeastSignificantBits() >>> 32), (int) id.getLeastSignificantBits(), VISUAL, skin);
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd);
            Entity e = Bukkit.getEntity(id);
            if (e instanceof LivingEntity le) {
                le.setPersistent(false);
                le.setInvulnerable(false);    // it must be hittable: a hit on the body is passed on to the husk
                return le;
            }
            if (e != null) e.remove();
        } catch (RuntimeException ex) {
            plugin.getLogger().warning("Rune Bearer body could not be spawned: " + ex.getMessage());
        }
        plugin.getLogger().warning("Rune Bearer: the mannequin body failed, the husk is used instead.");
        return null;
    }

    private void cleanup(Bearer b) {
        if (b.visual != null) { unglow(b.visual); if (b.visual.isValid()) b.visual.remove(); }
        unglow(b.driver);
        if (b.driver.isValid()) b.driver.remove();
        if (b.bar != null) Bukkit.getOnlinePlayers().forEach(p -> p.hideBossBar(b.bar));
    }

    // ================================================================ every tick

    private void tick() {
        tick++;
        Iterator<Bearer> it = alive.values().iterator();
        while (it.hasNext()) {
            Bearer b = it.next();
            Husk d = b.driver;
            if (!d.isValid() || d.isDead()) {
                if (!d.isDead()) { cleanup(b); it.remove(); }   // unloaded or removed: dead ones are handled in onDeath
                continue;
            }
            double minutes = runes.cfg.getDouble("spawn.despawn-minutes", 0);
            if (minutes > 0 && System.currentTimeMillis() - b.born > minutes * 60_000) {
                d.getWorld().spawnParticle(Particle.POOF, d.getLocation().add(0, 1, 0), 40, .4, .8, .4, .05);
                cleanup(b);
                it.remove();
                continue;
            }
            Location l = d.getLocation();
            if (b.visual != null) {
                if (!b.visual.isValid()) { b.visual = spawnVisual(l); if (b.visual != null) { dress(b.visual.getEquipment()); glow(b.visual); } }
                if (b.visual != null) b.visual.teleport(l);
            }
            if (tick >= b.nextCoords) {
                announceCoords(b);
                b.nextCoords = tick + (int) runes.cfg.getDouble("spawn.coordinates-every-seconds", 60) * 20;
            }
            if (tick % 10 == 0) retarget(b);
            fight(b);
            if (tick % 10 == 0 && b.bar != null) updateBar(b);
        }
    }

    private void retarget(Bearer b) {
        Husk d = b.driver;
        double aggro = num("aggro-range", 40);
        LivingEntity cur = d.getTarget();
        if (cur instanceof Player cp && Fx.alive(cp) && cp.getWorld() == d.getWorld()
                && cp.getLocation().distanceSquared(d.getLocation()) <= aggro * aggro) return;
        Player best = null;
        double bestD = aggro * aggro;
        for (Player p : d.getWorld().getPlayers()) {
            if (!Fx.alive(p)) continue;
            double dist = p.getLocation().distanceSquared(d.getLocation());
            if (dist <= bestD) { bestD = dist; best = p; }
        }
        d.setTarget(best);
    }

    /** The weapon: 5 blocks of reach, so it hits before the husk's own (disabled) melee would. */
    private void fight(Bearer b) {
        Husk d = b.driver;
        if (!(d.getTarget() instanceof Player t) || !Fx.alive(t) || t.getWorld() != d.getWorld()) return;
        if (runes.isStunned(d)) return;
        if (mace()) windMace(b, t);
        if (tick - b.lastAttack < (int) num("attack-cooldown-ticks", 12)) return;
        double range = num("attack-range", 5);
        if (d.getLocation().distanceSquared(t.getLocation()) > range * range || !d.hasLineOfSight(t)) return;
        b.lastAttack = tick;
        LivingEntity shown = b.visual != null ? b.visual : d;
        shown.swingMainHand();
        double damage = num("attack-damage", 10.5);
        if (runes.cfg.getBoolean("bearer.attack-ignores-armor", false)) Fx.hurt(t, damage);
        else t.damage(damage, d);
        d.getWorld().playSound(d.getLocation(), Sound.ENTITY_PLAYER_ATTACK_STRONG, 1.2f, .9f);
    }

    /**
     * Wind charge + mace: when the target is a few blocks away the Bearer sets off a wind charge at his feet, flies
     * up and over, and comes down on them with a smash that grows with how far he fell (like a real mace).
     */
    private void windMace(Bearer b, Player t) {
        Husk d = b.driver;
        Location at = d.getLocation(), to = t.getLocation();
        if (d.isOnGround()) {
            if (b.airborne) {                    // he just landed: the fall smashes the ground
                b.airborne = false;
                if (b.apex - at.getY() >= 1.5) slam(b, b.apex - at.getY());
            }
            double dist = at.distance(to);
            if (tick - b.lastWind >= (int) num("wind.cooldown-ticks", 120) && dist >= num("wind.min-distance", 6)
                    && dist <= num("wind.max-distance", 20) && d.hasLineOfSight(t)) windJump(b, t);
            return;
        }
        if (!b.airborne) { b.airborne = true; b.apex = at.getY(); }
        b.apex = Math.max(b.apex, at.getY());
        Vector v = d.getVelocity();
        Vector toward = to.toVector().subtract(at.toVector());
        toward.setY(0);
        double flat = toward.length();
        if (flat > 2) d.setVelocity(v.add(toward.normalize().multiply(.05)));     // steer a little in the air
        double fall = b.apex - at.getY();
        if (v.getY() < 0 && fall >= 1.5 && at.getY() > to.getY() - .5 && flat <= 3 && tick - b.lastAttack >= 10) {
            b.lastAttack = tick;
            slam(b, fall);
            b.apex = at.getY();                  // the landing does not smash a second time
        }
    }

    private void windJump(Bearer b, Player t) {
        Husk d = b.driver;
        b.lastWind = tick;
        b.airborne = true;
        b.apex = d.getLocation().getY();
        Location feet = d.getLocation();
        try {                                    // a real wind charge goes off at his feet
            WindCharge charge = feet.getWorld().spawn(feet, WindCharge.class, c -> c.setShooter(d));
            charge.explode();
        } catch (RuntimeException ignored) { }
        feet.getWorld().playSound(feet, Sound.ENTITY_WIND_CHARGE_WIND_BURST, 1.4f, 1f);
        feet.getWorld().spawnParticle(Particle.CLOUD, feet.clone().add(0, .2, 0), 20, .3, .1, .3, .08);
        Vector dir = t.getLocation().toVector().subtract(feet.toVector());
        dir.setY(0);
        dir = dir.lengthSquared() < .01 ? new Vector() : dir.normalize();
        double h = num("wind.horizontal", .5);
        d.setVelocity(new Vector(dir.getX() * h, num("wind.launch", 1.15), dir.getZ() * h));
        LivingEntity shown = b.visual != null ? b.visual : d;
        shown.swingMainHand();
    }

    /** The mace smash: 6 damage plus what the fall adds (4 per block for 3 blocks, 2 per block for 5, then 1). */
    private void slam(Bearer b, double fall) {
        Husk d = b.driver;
        Location at = d.getLocation();
        double bonus = 4 * Math.min(fall, 3) + 2 * Math.min(Math.max(fall - 3, 0), 5) + Math.max(fall - 8, 0);
        double damage = (num("mace-damage", 6) + bonus) * num("smash-multiplier", 1);
        boolean ignore = runes.cfg.getBoolean("bearer.attack-ignores-armor", false);
        World w = at.getWorld();
        w.spawnParticle(Particle.EXPLOSION, at.clone().add(0, .3, 0), 1);
        w.spawnParticle(Particle.CLOUD, at.clone().add(0, .2, 0), 30, 1.2, .1, 1.2, .1);
        w.playSound(at, Sound.ENTITY_GENERIC_EXPLODE, .9f, 1.5f);
        for (Player p : w.getPlayers()) {
            if (!Fx.alive(p) || p.getLocation().distanceSquared(at) > 3.5 * 3.5) continue;
            if (ignore) Fx.hurt(p, damage); else p.damage(damage, d);
            Vector away = p.getLocation().toVector().subtract(at.toVector());
            away.setY(0);
            if (away.lengthSquared() > .01) p.setVelocity(p.getVelocity().add(away.normalize().multiply(.6).setY(.5)));
        }
    }

    private void updateBar(Bearer b) {
        Husk d = b.driver;
        AttributeInstance max = d.getAttribute(Attribute.MAX_HEALTH);
        double m = max == null ? 60 : max.getValue();
        b.bar.progress((float) Math.max(0, Math.min(1, d.getHealth() / m)));
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getWorld() == d.getWorld() && p.getLocation().distanceSquared(d.getLocation()) < 64 * 64) p.showBossBar(b.bar);
            else p.hideBossBar(b.bar);
        }
    }

    // ================================================================ damage and death

    private Bearer byVisual(Entity e) {
        for (Bearer b : alive.values()) if (b.visual == e) return b;
        return null;
    }

    /** Hits that land on the mannequin body are passed on to the husk, which is the one with the health. */
    @EventHandler(priority = EventPriority.LOWEST) public void onBodyDamage(EntityDamageEvent e) {
        if (!e.getEntity().getScoreboardTags().contains(VISUAL)) return;
        e.setCancelled(true);
        if (e instanceof EntityDamageByEntityEvent be) {
            Bearer b = byVisual(e.getEntity());
            if (b != null && b.driver.isValid()) b.driver.damage(be.getDamage(), be.getDamager());
        }
    }

    /** Protection IV on all four pieces, for the husk that carries the health. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true) public void onDriverDamage(EntityDamageEvent e) {
        if (!e.getEntity().getScoreboardTags().contains(DRIVER)) return;
        EntityDamageEvent.DamageCause c = e.getCause();
        if (c == EntityDamageEvent.DamageCause.VOID || c == EntityDamageEvent.DamageCause.KILL
                || c == EntityDamageEvent.DamageCause.SUICIDE) return;
        double epf = Math.min(20, 4 * num("protection-level", 4));
        if (epf > 0) e.setDamage(e.getDamage() * (1 - epf / 25.0));
        LivingEntity shown = byDriver(e.getEntity()) != null && byDriver(e.getEntity()).visual != null ? byDriver(e.getEntity()).visual : null;
        if (shown != null) shown.playHurtAnimation(0);
    }

    private Bearer byDriver(Entity e) { return alive.get(e.getUniqueId()); }

    @EventHandler public void onTransform(EntityTransformEvent e) {
        if (e.getEntity().getScoreboardTags().contains(DRIVER)) e.setCancelled(true);
    }

    @EventHandler public void onDeath(EntityDeathEvent e) {
        Bearer b = byDriver(e.getEntity());
        if (b == null) return;
        e.getDrops().clear();   // the armor and sword never drop
        e.setDroppedExp((int) num("xp", 100));
        int count = (int) runes.cfg.getDouble("bearer.drops.count", 1);
        List<String> names = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Rune r = runes.randomRune();
            e.getDrops().add(runes.runeItem(r));
            names.add(r.id());
        }
        Location at = e.getEntity().getLocation();
        at.getWorld().playSound(at, Sound.ENTITY_WITHER_DEATH, .8f, 1.7f);
        at.getWorld().spawnParticle(Particle.END_ROD, at.clone().add(0, 1, 0), 60, .5, .9, .5, .1);
        at.getWorld().spawnParticle(Particle.TOTEM_OF_UNDYING, at.clone().add(0, 1, 0), 40, .5, .9, .5, .3);
        Player killer = e.getEntity().getKiller();
        if (killer != null) Bukkit.getServer().sendMessage(BossPlugin.text("&f" + killer.getName() + " &7slew the ")
                .append(BossPlugin.gradient("RUNE BEARER", (int) hex("gradient-from", 0xB14FFF), (int) hex("gradient-to", 0x4FD1FF)))
                .append(BossPlugin.text("&7!")));
        cleanup(b);
        alive.remove(e.getEntity().getUniqueId());
    }
}
