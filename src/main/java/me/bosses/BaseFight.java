package me.bosses;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;

import java.util.*;

/**
 * Everything the Ocean Serpent, Fire Dragon and Cosmos Eye share: an invisible mob carries the hitbox,
 * the display model follows it, three timed attacks, a boss bar, a red flash when hit, and block breaking.
 */
abstract class BaseFight implements Fight, Listener {
    private static final Set<EntityDamageEvent.DamageCause> IGNORED = EnumSet.of(
            EntityDamageEvent.DamageCause.SUFFOCATION, EntityDamageEvent.DamageCause.FIRE,
            EntityDamageEvent.DamageCause.FIRE_TICK, EntityDamageEvent.DamageCause.LAVA,
            EntityDamageEvent.DamageCause.HOT_FLOOR, EntityDamageEvent.DamageCause.DROWNING,
            EntityDamageEvent.DamageCause.FALL, EntityDamageEvent.DamageCause.CRAMMING);

    protected final BossPlugin plugin;
    protected final Boss boss;
    protected final Combat combat;
    protected Mob body;
    protected List<Entity> model = new ArrayList<>();
    protected BossBar bar;
    protected Location home;
    protected int ticks, seconds, floorY, cx, cz;
    private boolean building;
    private Location last;
    protected Animator anim;
    private World ticketWorld;
    private final List<int[]> tickets = new ArrayList<>();

    BaseFight(BossPlugin plugin, Boss boss, Combat combat) {
        this.plugin = plugin;
        this.boss = boss;
        this.combat = combat;
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    // ---------- what each boss decides ----------

    /** Spawns the hitbox mob. Gravity, mob type and so on are up to the boss. */
    protected abstract Mob createBody(Location at);
    protected abstract double bodyScale();
    protected abstract float modelScale();
    protected abstract double defaultHealth();
    protected abstract void main(List<Player> near);
    protected abstract void secondary(List<Player> near);
    protected abstract void ultimate(List<Player> near);

    /** True when the boss walks by pathfinding; false when steer() moves it by hand. */
    protected boolean pathfinds() { return false; }
    /** Where the body's feet start in a new arena, relative to the block above the floor. */
    protected double spawnDy() { return 0; }
    /** Extra height above that for hovering bosses. */
    protected double hover() { return 0; }
    protected int ultimateEvery() { return 90; }
    /** Called every 2 ticks with the players in range, nearest first. */
    protected void steer(List<Player> near) { }
    /** Called every tick while the boss is alive. */
    protected void tickExtra() { }
    protected void onStop() { }
    protected float yaw() { return body.getLocation().getYaw(); }
    protected boolean stomp() { return false; }
    /** Blocks at or below this height are never broken by the boss moving through the arena. */
    protected int smashFloor() { return floorY; }
    /** How far past its hitbox the boss breaks blocks, sideways. */
    protected double smashPad() { return 1; }

    // ---------- shared ----------

    protected double cfg(String path, double fallback) {
        return plugin.getConfig().getDouble(boss.id() + "." + path, fallback);
    }

    private int every(String attack, int fallback) {
        return Math.max(1, (int) cfg("attack-every-seconds." + attack, fallback));
    }

    private double maxHealth() {
        double hp = cfg("health", defaultHealth());
        if (hp < 1 || hp > 1024) {
            plugin.getLogger().warning(boss.id() + ".health must be between 1 and 1024 (it is " + hp + "), using "
                    + Math.max(1, Math.min(1024, hp)) + ".");
            hp = Math.max(1, Math.min(1024, hp));
        }
        return hp;
    }

    @Override public boolean busy() { return building || body != null; }

    @Override public void startInArena(Player by) {
        World w = BossPlugin.world(boss.env);
        if (w == null) {
            by.sendMessage("There is no " + boss.env.name().toLowerCase(Locale.ROOT) + " world on this server.");
            return;
        }
        int x = plugin.getConfig().getInt("arena." + boss.id() + ".x"), z = plugin.getConfig().getInt("arena." + boss.id() + ".z");
        building = true;
        by.sendMessage("The arena is forming at X: " + x + "  Z: " + z);
        Arena.build(plugin, boss, w, x, z, ok -> {
            building = false;
            if (!ok) {
                by.sendMessage("The arena could not be built. Check the console.");
                return;
            }
            int y = plugin.getConfig().getInt("arena." + boss.id() + ".y");
            ticketWorld = w;
            for (int tx = (x - Arena.R) >> 4; tx <= (x + Arena.R) >> 4; tx++)
                for (int tz = (z - Arena.R) >> 4; tz <= (z + Arena.R) >> 4; tz++) {
                    w.addPluginChunkTicket(tx, tz, plugin);
                    tickets.add(new int[]{tx, tz});
                }
            spawn(new Location(w, x + .5, y + 1 + spawnDy(), z + .5));
            by.sendMessage("The boss has awoken!");
        });
    }

    @Override public void spawn(Location at) {
        despawn();   // not stop(): the chunk tickets startInArena just added must stay, or the arena unloads
        String path = "arena." + boss.id();
        boolean arena = plugin.getConfig().contains(path + ".y");
        floorY = arena ? plugin.getConfig().getInt(path + ".y") : at.getBlockY() - 1;
        cx = arena ? plugin.getConfig().getInt(path + ".x") : at.getBlockX();
        cz = arena ? plugin.getConfig().getInt(path + ".z") : at.getBlockZ();
        home = at.clone().add(0, hover(), 0);
        home.setPitch(0);
        Mob mob = createBody(home);
        body = mob;
        mob.setInvisible(true);
        mob.setPersistent(false);
        mob.setRemoveWhenFarAway(false);
        mob.setSilent(true);              // the boss makes its own hurt sound
        mob.setCanPickupItems(false);
        plugin.markBody(mob);
        mob.getAttribute(Attribute.SCALE).setBaseValue(bodyScale());
        double hp = maxHealth();
        mob.getAttribute(Attribute.MAX_HEALTH).setBaseValue(hp);
        mob.setHealth(hp);
        Bukkit.getMobGoals().removeAllGoals(mob);
        if (pathfinds()) mob.getAttribute(Attribute.STEP_HEIGHT).setBaseValue(2.0);
        else mob.setAware(false);
        model = Models.spawn(boss, home, modelScale(), e -> {
            e.setPersistent(false);
            if (e instanceof Display d) d.setTeleportDuration(2);
        });
        anim = new Animator(boss, model, modelScale());
        bar = BossBar.bossBar(BossPlugin.text(boss.title), 1f, boss.bar, BossBar.Overlay.PROGRESS);
        seconds = 0;
        ticks = 0;
        last = null;
    }

    /** Removes the boss, its model and its boss bar, but keeps the arena's chunks loaded. */
    private void despawn() {
        onStop();
        if (body != null) body.remove();
        body = null;
        model.forEach(Entity::remove);
        model = new ArrayList<>();
        if (bar != null) Bukkit.getOnlinePlayers().forEach(p -> p.hideBossBar(bar));
        bar = null;
    }

    /** Removes the boss and lets the arena's chunks unload again. */
    @Override public void stop() {
        despawn();
        if (ticketWorld != null) for (int[] t : tickets) ticketWorld.removePluginChunkTicket(t[0], t[1], plugin);
        tickets.clear();
    }

    protected double followRange() { return Math.max(10, plugin.getConfig().getDouble("follow-range", 64)); }

    protected List<Player> fighters(double range) {
        Location at = body.getLocation();
        return at.getWorld().getPlayers().stream()
                .filter(Fx::alive)
                .filter(p -> p.getLocation().distanceSquared(at) <= range * range)
                .sorted(Comparator.comparingDouble((Player p) -> p.getLocation().distanceSquared(at)))
                .toList();
    }

    private void tick() {
        if (body == null) return;
        if (body.isDead() || !body.isValid()) { stop(); return; }
        ticks++;
        tickExtra();
        if (body == null) return;
        anim.tick(ticks, body.getLocation());
        boolean stunned = plugin.isStunned(body);     // a Stun rune freezes the boss: no moving, no attacking
        if (ticks % 2 == 0 && !stunned) {
            List<Player> near = fighters(followRange());
            // with nobody around (everyone died or left) a walking boss goes back to the middle and waits there
            if (near.isEmpty() && pathfinds() && ticks % 20 == 0 && body.getLocation().distanceSquared(home) > 36)
                body.getPathfinder().moveTo(home, 1.0);
            steer(near);
            follow();
        }
        // charging, pathfinding and attacking all break the arena's blocks in the boss's way
        if (ticks % 6 == 0) Fx.smash(body.getBoundingBox().expand(smashPad(), .3, smashPad()), body.getWorld(), smashFloor(), cx, cz, 40);
        if (ticks % 10 != 0) return;
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getWorld() == body.getWorld() && p.getLocation().distanceSquared(body.getLocation()) < 70 * 70) p.showBossBar(bar);
            else p.hideBossBar(bar);
        }
        bar.progress((float) Math.max(0, Math.min(1, body.getHealth() / body.getAttribute(Attribute.MAX_HEALTH).getValue())));
        // the boss follows players wherever they go; it is only put back if it falls out of the world
        Location now = body.getLocation();
        if (now.getY() < floorY - 40 || now.getY() > floorY + 90) body.teleport(home);
        Models.aura(boss, body.getLocation(), modelScale());
        if (ticks % 20 == 0 && !stunned) {
            List<Player> near = fighters(followRange());
            if (!near.isEmpty()) attacks(near);
        }
    }

    private void follow() {
        Location at = body.getLocation();
        boolean moving = last != null && last.distanceSquared(at) > .01;
        last = at.clone();
        at.setYaw(yaw());
        at.setPitch(0);
        if (moving && stomp()) at.add(0, Math.abs(Math.sin(ticks * .35)) * .25, 0);
        for (Entity e : model) e.teleport(at);
    }

    /** One attack per second at most; the stronger one wins when they overlap. */
    private void attacks(List<Player> near) {
        seconds++;
        int m = every("main", 3), s = every("secondary", 30), u = every("ultimate", ultimateEvery());
        // a warning is skipped when a stronger attack lands at the same moment, to save chat space
        warn("Main attack", m - seconds % m, m, s, u);
        warn("Secondary Attack", s - seconds % s, s, u);
        warn("Ultimate attack", u - seconds % u, u);
        if (seconds % u == 0) ultimate(near);
        else if (seconds % s == 0) secondary(near);
        else if (seconds % m == 0) main(near);
    }

    private void warn(String name, int left, int every, int... stronger) {
        if (left >= every || !plugin.getConfig().getBoolean("warnings." + left)) return;
        if (Fx.shadowed(seconds, left, stronger)) return;
        Component msg = BossPlugin.gradient(name + " in " + left + " seconds", boss.from, boss.to);
        fighters(70).forEach(p -> p.sendMessage(msg));
    }

    // ---------- events ----------

    @EventHandler(ignoreCancelled = true) public void onDamage(EntityDamageEvent e) {
        if (body == null || !e.getEntity().equals(body)) return;
        if (IGNORED.contains(e.getCause())) { e.setCancelled(true); return; }
        Fx.flash(plugin, model, body.getLocation());
    }

    /** The boss only hurts through its attacks. */
    @EventHandler public void onBodyAttack(EntityDamageByEntityEvent e) {
        if (body != null && e.getDamager().equals(body)) e.setCancelled(true);
    }

    @EventHandler public void onDeath(EntityDeathEvent e) {
        if (body == null || !e.getEntity().equals(body)) return;
        e.getDrops().clear();
        e.getDrops().add(plugin.swordOf(boss));
        stop();
    }
}
