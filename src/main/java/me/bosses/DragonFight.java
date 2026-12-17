package me.bosses;

import org.bukkit.*;
import org.bukkit.entity.*;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.List;
import java.util.Random;

/** The Fire Dragon: it walks like a dragon in a fantasy film instead of flying. A ravager carries the hitbox. */
final class DragonFight extends BaseFight {
    private boolean locked;
    private final Random random = new Random();

    DragonFight(BossPlugin plugin, Combat combat) { super(plugin, Boss.DRAGON, combat); }

    @Override protected Mob createBody(Location at) { return at.getWorld().spawn(at, Ravager.class, r -> { }); }
    @Override protected double bodyScale() { return 3.8; }
    @Override protected float modelScale() { return 2.81f; }
    @Override protected double defaultHealth() { return 400; }   // 2x the Ender Dragon
    @Override protected boolean pathfinds() { return true; }
    @Override protected float yaw() { return body.getBodyYaw(); }
    @Override protected boolean stomp() { return true; }
    @Override protected void onStop() { locked = false; }

    @Override protected void steer(List<Player> near) {
        if (near.isEmpty()) return;
        if (locked) { body.getPathfinder().stopPathfinding(); return; }
        if (ticks % 10 == 0) body.getPathfinder().moveTo(near.get(0), 1.0);
    }

    // ---------- main: fireball ----------

    @Override protected void main(List<Player> near) {
        Player t = near.get(0);
        double damage = cfg("damage.fireball", 6);   // 3 hearts, armor bypassed
        Location from = body.getLocation().add(0, body.getHeight() * .7, 0)
                .add(body.getLocation().getDirection().setY(0).normalize().multiply(2.5));
        Vector aim = t.getLocation().add(0, 1, 0).toVector().subtract(from.toVector()).normalize();
        from.getWorld().playSound(from, Sound.ENTITY_GHAST_SHOOT, 3f, .5f);
        // 2.5x a ghast fireball's size, flying at 2 blocks per tick
        Fx.shoot(plugin, from, aim.multiply(2.0), Fx.itemDisplay(from, Material.FIRE_CHARGE, 2.5f), 1.8, 80,
                p -> {
                    p.setFireTicks(200);
                    Fx.hurt(p, damage);
                },
                l -> l.getWorld().spawnParticle(Particle.FLAME, l, 6, .5, .5, .5, .02),
                l -> {
                    l.getWorld().spawnParticle(Particle.EXPLOSION, l, 2, .5, .5, .5);
                    l.getWorld().spawnParticle(Particle.FLAME, l, 60, 1.2, 1.2, 1.2, .1);
                    l.getWorld().playSound(l, Sound.ENTITY_GENERIC_EXPLODE, 2f, .8f);
                });
    }

    // ---------- secondary: fiery wing swipe ----------

    @Override protected void secondary(List<Player> near) {
        Player t = near.get(0);
        locked = true;
        anim.play("swipe");
        body.getPathfinder().stopPathfinding();
        Vector dir = t.getLocation().toVector().subtract(body.getLocation().toVector()).setY(0);
        if (dir.lengthSquared() < .01) dir = new Vector(0, 0, 1);
        dir.normalize();
        Vector facing = dir;
        body.setRotation((float) Math.toDegrees(Math.atan2(-dir.getX(), dir.getZ())), 0f);
        body.getWorld().playSound(body.getLocation(), Sound.ENTITY_ENDER_DRAGON_GROWL, 3f, .7f);
        new BukkitRunnable() {
            int age;
            @Override public void run() {
                if (body == null) { cancel(); return; }
                age++;
                Location c = body.getLocation();
                for (int a = -70; a <= 70; a += 10) {          // telegraph: the arc the wing will sweep
                    Vector d = facing.clone().rotateAroundY(Math.toRadians(a));
                    c.getWorld().spawnParticle(Particle.FLAME, c.clone().add(d.multiply(20)).add(0, .3, 0), 1, 0, 0, 0, 0);
                }
                if (age < 20) return;
                cancel();
                locked = false;
                c.getWorld().playSound(c, Sound.ENTITY_PLAYER_ATTACK_SWEEP, 3f, .4f);
                for (int r = 4; r <= 20; r += 4)
                    for (int a = -70; a <= 70; a += 14)
                        c.getWorld().spawnParticle(Particle.SWEEP_ATTACK, c.clone().add(facing.clone().rotateAroundY(Math.toRadians(a)).multiply(r)).add(0, 1.5, 0), 1);
                for (Player p : fighters(25)) {
                    Vector to = p.getLocation().toVector().subtract(c.toVector()).setY(0);
                    double dist = to.length();
                    if (dist > 20 || dist < .01 || to.normalize().dot(facing) < Math.cos(Math.toRadians(75))) continue;
                    Fx.hurt(p, cfg("damage.swipe", 8));          // 4 hearts, armor ignored
                    p.removePotionEffect(PotionEffectType.FIRE_RESISTANCE);
                    p.setVelocity(to.multiply(.9).setY(.35));     // about 3 blocks back
                }
            }
        }.runTaskTimer(plugin, 1L, 1L);
    }

    // ---------- ultimate: awakened volcano ----------

    @Override protected void ultimate(List<Player> near) {
        body.getWorld().playSound(body.getLocation(), Sound.ENTITY_ENDER_DRAGON_GROWL, 4f, .5f);
        int warning = (int) cfg("ultimate.warning-ticks", 20);
        for (Player p : near) erupt(p.getLocation().getBlockX(), p.getLocation().getBlockZ(), warning);
    }

    /** Marks a 3x3 under a player's feet, then erupts there. Whoever is still standing in it is thrown up. */
    private void erupt(int bx, int bz, int warning) {
        World w = body.getWorld();
        new BukkitRunnable() {
            int age;
            @Override public void run() {
                if (body == null) { cancel(); return; }
                age += 2;
                if (age < warning) {
                    for (int i = -1; i <= 2; i++) {
                        w.spawnParticle(Particle.FLAME, bx + i, floorY + 1.1, bz - 1, 1, 0, 0, 0, 0);
                        w.spawnParticle(Particle.FLAME, bx + i, floorY + 1.1, bz + 2, 1, 0, 0, 0, 0);
                        w.spawnParticle(Particle.FLAME, bx - 1, floorY + 1.1, bz + i, 1, 0, 0, 0, 0);
                        w.spawnParticle(Particle.FLAME, bx + 2, floorY + 1.1, bz + i, 1, 0, 0, 0, 0);
                    }
                    return;
                }
                cancel();
                boom(w, bx, bz);
            }
        }.runTaskTimer(plugin, 1L, 2L);
    }

    private void boom(World w, int bx, int bz) {
        Location c = new Location(w, bx + .5, floorY + 1, bz + .5);
        w.playSound(c, Sound.ENTITY_GENERIC_EXPLODE, 3f, .6f);
        w.playSound(c, Sound.BLOCK_LAVA_EXTINGUISH, 3f, .5f);
        double up = cfg("ultimate.launch-velocity", 1.3);
        for (Player p : fighters(80)) {
            if (Math.abs(p.getX() - c.getX()) > 1.5 || Math.abs(p.getZ() - c.getZ()) > 1.5) continue;
            Fx.hurt(p, cfg("damage.volcano-up", 6));                                       // 3 hearts
            combat.launch(p, up, Combat.Land.FIXED, cfg("damage.volcano-land", 8), 40);    // 4 hearts, then 2 seconds stunned
        }
        // the crater: 1 block deep at the edge, 2 in the middle. Lava pools are not solid, so they are left alone.
        for (int dx = -1; dx <= 1; dx++)
            for (int dz = -1; dz <= 1; dz++)
                for (int k = 0; k < (dx == 0 && dz == 0 ? 2 : 1); k++) {
                    var b = w.getBlockAt(bx + dx, floorY - k, bz + dz);
                    if (!b.getType().isSolid() || b.getType() == Material.BEDROCK) continue;
                    Fx.fall(plugin, b, new Vector(random.nextDouble() * .4 - .2, .6 + random.nextDouble() * .5, random.nextDouble() * .4 - .2));
                }
        // the spout of lava
        BlockDisplay spout = w.spawn(c, BlockDisplay.class, d -> {
            d.setBlock(Material.MAGMA_BLOCK.createBlockData());
            d.setBrightness(new Display.Brightness(15, 15));
            d.setInterpolationDuration(2);
            d.setPersistent(false);
            d.setTransformation(new Transformation(new Vector3f(-1.2f, 0, -1.2f), new Quaternionf(), new Vector3f(2.4f, .1f, 2.4f), new Quaternionf()));
        });
        new BukkitRunnable() {
            int t;
            @Override public void run() {
                t += 2;
                spout.setInterpolationDelay(0);
                spout.setTransformation(new Transformation(new Vector3f(-1.2f, 0, -1.2f), new Quaternionf(),
                        new Vector3f(2.4f, Math.min(12f, t * .6f), 2.4f), new Quaternionf()));
                for (int y = 0; y < Math.min(12, t * .6); y += 2) {
                    w.spawnParticle(Particle.LAVA, c.clone().add(0, y, 0), 3, 1, .3, 1, 0);
                    w.spawnParticle(Particle.FLAME, c.clone().add(0, y, 0), 4, 1, .3, 1, .05);
                }
                if (t >= 30) { spout.remove(); cancel(); }
            }
        }.runTaskTimer(plugin, 1L, 2L);
    }
}
