package me.bosses;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.block.Block;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.*;

/** The Mossy Golem: an invisible iron golem carries the hitbox, the display model follows it. */
final class GolemFight implements Fight, Listener {
    private final BossPlugin plugin;
    private final NamespacedKey debris;
    private final Map<UUID, Long> launched = new HashMap<>();
    private World ticketWorld;
    private final List<int[]> tickets = new ArrayList<>();
    private IronGolem golem;
    private List<Entity> model = new ArrayList<>();
    private Animator anim;
    private BossBar bar;
    private Location home, last;
    private int seconds, ticks;
    private boolean building;

    GolemFight(BossPlugin plugin) {
        this.plugin = plugin;
        debris = new NamespacedKey(plugin, "debris");
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    @Override public boolean busy() { return building || golem != null; }

    private double cfg(String path, double fallback) { return plugin.getConfig().getDouble("golem." + path, fallback); }

    /** Max health from config.yml. The game allows 1 to 1024 unless spigot.yml raises that. */
    private double maxHealth() {
        double hp = cfg("health", 200);
        if (hp < 1 || hp > 1024) {
            plugin.getLogger().warning("golem.health must be between 1 and 1024 (it is " + hp + "), using "
                    + Math.max(1, Math.min(1024, hp)) + ".");
            hp = Math.max(1, Math.min(1024, hp));
        }
        return hp;
    }

    /** Called by a correct offering: builds the arena, then spawns the boss in it. */
    @Override public void startInArena(Player by) {
        World w = Bukkit.getWorlds().get(0);
        int x = plugin.getConfig().getInt("arena.golem.x"), z = plugin.getConfig().getInt("arena.golem.z");
        building = true;
        by.sendMessage("The arena is forming at X: " + x + "  Z: " + z);
        Arena.build(plugin, Boss.GOLEM, w, x, z, ok -> {
            building = false;
            if (!ok) {
                by.sendMessage("The arena could not be built. Check the console.");
                return;
            }
            ticketWorld = w;
            for (int cx = (x - Arena.R) >> 4; cx <= (x + Arena.R) >> 4; cx++)
                for (int cz = (z - Arena.R) >> 4; cz <= (z + Arena.R) >> 4; cz++) {
                    w.addPluginChunkTicket(cx, cz, plugin);
                    tickets.add(new int[]{cx, cz});
                }
            spawn(new Location(w, x + .5, plugin.getConfig().getInt("arena.golem.y") + 1, z + .5));
            by.sendMessage("The Mossy Golem has awoken!");
        });
    }

    @Override public void spawn(Location at) {
        despawn();   // not stop(): the chunk tickets startInArena just added must stay, or the arena unloads
        home = at.clone();
        at.setPitch(0);
        golem = at.getWorld().spawn(at, IronGolem.class, g -> {
            g.setInvisible(true);
            g.setSilent(true);   // the boss makes its own hurt sound
            g.setPersistent(false);
            g.setRemoveWhenFarAway(false);
            plugin.markBody(g);
            g.getAttribute(Attribute.SCALE).setBaseValue(1.85);
            double hp = maxHealth();
            g.getAttribute(Attribute.MAX_HEALTH).setBaseValue(hp);
            g.getAttribute(Attribute.STEP_HEIGHT).setBaseValue(1.5);
            g.setHealth(hp);
        });
        Bukkit.getMobGoals().removeAllGoals(golem);
        model = Models.spawn(Boss.GOLEM, golem.getLocation(), 2.2f, e -> {
            e.setPersistent(false);
            if (e instanceof Display d) d.setTeleportDuration(2);
        });
        anim = new Animator(Boss.GOLEM, model, 2.2f);
        bar = BossBar.bossBar(BossPlugin.text(Boss.GOLEM.title), 1f, BossBar.Color.GREEN, BossBar.Overlay.PROGRESS);
        seconds = 0;
        ticks = 0;
        last = null;
    }

    /** Removes the boss, its model and its boss bar, but keeps the arena's chunks loaded. */
    private void despawn() {
        if (golem != null) golem.remove();
        golem = null;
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

    private List<Player> fighters(double range) {
        Location at = golem.getLocation();
        return at.getWorld().getPlayers().stream()
                .filter(p -> !p.isDead() && (p.getGameMode() == GameMode.SURVIVAL || p.getGameMode() == GameMode.ADVENTURE))
                .filter(p -> p.getLocation().distanceSquared(at) <= range * range)
                .sorted(Comparator.comparingDouble((Player p) -> p.getLocation().distanceSquared(at)))
                .toList();
    }

    private void tick() {
        if (golem == null) return;
        if (golem.isDead() || !golem.isValid()) { stop(); return; }
        ticks++;
        anim.tick(ticks, golem.getLocation());
        if (ticks % 2 == 0) follow();
        if (ticks % 10 != 0) return;
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getWorld() == golem.getWorld() && p.getLocation().distanceSquared(golem.getLocation()) < 70 * 70) p.showBossBar(bar);
            else p.hideBossBar(bar);
        }
        bar.progress((float) Math.max(0, Math.min(1, golem.getHealth() / golem.getAttribute(Attribute.MAX_HEALTH).getValue())));
        // the Golem follows players wherever they go; it is only put back if it falls out of the world
        Location now = golem.getLocation();
        if (now.getY() < home.getY() - 40 || now.getY() > home.getY() + 90) golem.teleport(home);
        List<Player> near = fighters(Math.max(10, plugin.getConfig().getDouble("follow-range", 64)));
        boolean stunned = plugin.isStunned(golem);     // a Stun rune freezes the Golem: no moving, no attacking
        if (stunned) golem.getPathfinder().stopPathfinding();
        else if (!near.isEmpty()) golem.getPathfinder().moveTo(near.get(0), 1.1);
        else if (now.distanceSquared(home) > 36) golem.getPathfinder().moveTo(home, 1.0);   // nobody left: wait in the middle
        smash();
        Models.aura(Boss.GOLEM, golem.getLocation(), 2.2);
        if (ticks % 20 == 0 && !near.isEmpty() && !stunned) attacks();
    }

    private void follow() {
        Location at = golem.getLocation();
        float yaw = golem.getBodyYaw();
        boolean moving = last != null && last.distanceSquared(at) > .01;
        last = at.clone();
        at.setYaw(yaw);
        at.setPitch(0);
        if (moving) at.add(0, Math.abs(Math.sin(ticks * .35)) * .25, 0); // stomping walk
        for (Entity e : model) e.teleport(at);
    }

    /** Charging, pathfinding and attacking break every block of the arena in the Golem's way (never the floor or outer wall). */
    private void smash() {
        boolean arena = plugin.getConfig().contains("arena.golem.y");
        int fy = arena ? plugin.getConfig().getInt("arena.golem.y") : home.getBlockY() - 1;
        int x = arena ? plugin.getConfig().getInt("arena.golem.x") : home.getBlockX();
        int z = arena ? plugin.getConfig().getInt("arena.golem.z") : home.getBlockZ();
        Fx.smash(golem.getBoundingBox().expand(1.2, .3, 1.2), golem.getWorld(), fy, x, z, 40);
    }

    /** One attack per second at most; the stronger one wins when they overlap. */
    private void attacks() {
        seconds++;
        int m = every("main", 3), s = every("secondary", 30), u = every("ultimate", 90);
        // a warning is skipped when a stronger attack lands at the same moment, to save chat space
        warn("Main attack", m - seconds % m, m, s, u);
        warn("Secondary Attack", s - seconds % s, s, u);
        warn("Ultimate attack", u - seconds % u, u);
        if (seconds % u == 0) earthquake();
        else if (seconds % s == 0) swipe();
        else if (seconds % m == 0) rocks();
    }

    private int every(String attack, int fallback) {
        return Math.max(1, (int) cfg("attack-every-seconds." + attack, fallback));
    }

    private void warn(String name, int left, int every, int... stronger) {
        if (left >= every || !plugin.getConfig().getBoolean("warnings." + left)) return;
        if (Fx.shadowed(seconds, left, stronger)) return;
        Component msg = BossPlugin.gradient(name + " in " + left + " seconds", Boss.GOLEM.from, Boss.GOLEM.to);
        fighters(70).forEach(p -> p.sendMessage(msg));
    }

    private static void hurt(Player p, double amount) {
        p.damage(amount, DamageSource.builder(DamageType.MAGIC).build());
    }

    private void rocks() {
        anim.play("slam");
        golem.getWorld().playSound(golem.getLocation(), Sound.ENTITY_IRON_GOLEM_ATTACK, 2f, .6f);
        debris(golem.getLocation(), 16, 5);
        fighters(50).stream().limit(2).forEach(this::throwRock);
    }

    private void throwRock(Player target) {
        double damage = cfg("damage.rocks", 6);
        Location from = golem.getLocation().add(0, 5, 0);
        Vector step = target.getLocation().add(0, 1, 0).toVector().subtract(from.toVector()).normalize().multiply(1.1);
        BlockDisplay rock = from.getWorld().spawn(from, BlockDisplay.class, d -> {
            d.setBlock(Material.MOSSY_COBBLESTONE.createBlockData());
            d.setTransformation(new org.bukkit.util.Transformation(new org.joml.Vector3f(-.75f, -.75f, -.75f),
                    new org.joml.Quaternionf(), new org.joml.Vector3f(1.5f, 1.5f, 1.5f), new org.joml.Quaternionf()));
            d.setTeleportDuration(1);
            d.setPersistent(false);
        });
        new BukkitRunnable() {
            int age;
            @Override public void run() {
                Location next = rock.getLocation().add(step);
                rock.teleport(next);
                boolean hit = false;
                for (Player p : next.getWorld().getPlayers()) {
                    if (p.getLocation().add(0, 1, 0).distanceSquared(next) < 2.5) { hurt(p, damage); hit = true; }
                }
                if (hit || ++age > 60 || next.getBlock().getType().isSolid()) {
                    next.getWorld().spawnParticle(Particle.BLOCK, next, 40, Material.MOSSY_COBBLESTONE.createBlockData());
                    rock.remove();
                    cancel();
                }
            }
        }.runTaskTimer(plugin, 1L, 1L);
    }

    /** Marks a spot for one second, then strikes it. */
    private void swipe() {
        List<Player> near = fighters(20);
        if (near.isEmpty()) return;
        anim.play("swipe");
        double damage = cfg("damage.swipe", 20);
        int poison = (int) (cfg("damage.swipe-poison-seconds", 15) * 20);
        Location from = golem.getLocation();
        Vector reach = near.get(0).getLocation().toVector().subtract(from.toVector());
        if (reach.length() > 7) reach.normalize().multiply(7);
        Location spot = from.clone().add(reach);
        spot.getWorld().spawnParticle(Particle.ANGRY_VILLAGER, spot.clone().add(0, 1, 0), 20, 1.2, .3, 1.2);
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (golem == null) return;
            spot.getWorld().spawnParticle(Particle.SWEEP_ATTACK, spot.clone().add(0, 1, 0), 12, 2, .5, 2);
            spot.getWorld().playSound(spot, Sound.ENTITY_PLAYER_ATTACK_SWEEP, 2f, .5f);
            for (Player p : fighters(30)) {
                double d = p.getLocation().distance(spot);
                if (d <= 2.5) hurt(p, damage);
                else if (d <= 5 && poison > 0) p.addPotionEffect(new PotionEffect(PotionEffectType.POISON, poison, 0));
            }
        }, 20L);
    }

    /** The ultimate: everyone inside a size x size square around the Golem is thrown up (50x50 by default). */
    private void earthquake() {
        anim.play("slam");
        Location at = golem.getLocation();
        double size = Math.max(2, cfg("ultimate.size", 50)), half = size / 2;
        at.getWorld().playSound(at, Sound.ENTITY_GENERIC_EXPLODE, 3f, .5f);
        debris(at, (int) Math.round(size * size / 16), (int) half);
        for (Player p : fighters(half * 1.5)) {   // 1.5 x half reaches the corners of the square
            double dx = Math.abs(p.getLocation().getX() - at.getX()), dz = Math.abs(p.getLocation().getZ() - at.getZ());
            if (dx > half || dz > half) continue;
            double closeness = 1 - Math.max(dx, dz) / half;
            p.setVelocity(new Vector(0, .85 + .4 * closeness, 0)); // about 5 to 10 blocks
            launched.put(p.getUniqueId(), System.currentTimeMillis() + 6000);
        }
    }

    private void debris(Location at, int count, int spread) {
        Random r = new Random();
        for (int i = 0; i < count; i++) {
            Location l = at.clone().add(r.nextInt(spread * 2 + 1) - spread, .2, r.nextInt(spread * 2 + 1) - spread);
            l.getWorld().spawn(l, FallingBlock.class, f -> {
                f.setBlockData(Material.MOSSY_COBBLESTONE.createBlockData());
                f.setDropItem(false);
                f.setHurtEntities(false);
                f.setPersistent(false);
                f.setVelocity(new Vector(r.nextDouble() * .2 - .1, .35 + r.nextDouble() * .4, r.nextDouble() * .2 - .1));
                f.getPersistentDataContainer().set(debris, org.bukkit.persistence.PersistentDataType.BYTE, (byte) 1);
            });
        }
    }

    @EventHandler public void onLand(EntityChangeBlockEvent e) {
        if (e.getEntity().getPersistentDataContainer().has(debris)) {
            e.setCancelled(true);
            e.getEntity().remove();
        }
    }

    @EventHandler(ignoreCancelled = true) public void onDamage(EntityDamageEvent e) {
        if (golem != null && e.getEntity().equals(golem)) {
            boolean arrow = e instanceof EntityDamageByEntityEvent by && by.getDamager() instanceof AbstractArrow;
            if (arrow || e.getCause() == EntityDamageEvent.DamageCause.SUFFOCATION) e.setCancelled(true);
            else Fx.flash(plugin, model, golem.getLocation());   // turns red and plays the hurt tick
            return;
        }
        // the golem only hurts through its attacks
        if (golem != null && e instanceof EntityDamageByEntityEvent by && by.getDamager().equals(golem)) {
            e.setCancelled(true);
            return;
        }
        if (e.getCause() == EntityDamageEvent.DamageCause.FALL && e.getEntity() instanceof Player p) {
            Long until = launched.remove(p.getUniqueId());
            if (until != null && until > System.currentTimeMillis()) e.setDamage(Math.max(0, p.getFallDistance() - .5) * cfg("damage.quake-fall", 2));
        }
    }

    @EventHandler public void onDeath(EntityDeathEvent e) {
        if (golem == null || !e.getEntity().equals(golem)) return;
        e.getDrops().clear();
        e.getDrops().add(plugin.swordOf(Boss.GOLEM));
        stop();
    }
}
