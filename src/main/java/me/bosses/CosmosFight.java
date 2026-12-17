package me.bosses;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.entity.*;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.*;

/** The Cosmos Eye: a floating eye that drifts after players. A ghast carries the hitbox: it has no glowing eyes that show through invisibility. */
final class CosmosFight extends BaseFight {
    private static final int PURPLE = 0x9863E7;
    private final Random random = new Random();
    /** A ghost copy: only a model, so hitting it does nothing. */
    private final class Clone {
        List<Entity> parts;
        Animator anim;
        Location at, goal;
        int goalTicks;
    }
    private final List<Clone> clones = new ArrayList<>();
    /** How long the fake eyes stay (ticks left) and when the real eye next swaps places with one of them. */
    private int dupe, swapIn;

    CosmosFight(BossPlugin plugin, Combat combat) { super(plugin, Boss.COSMOS, combat); }

    @Override protected Mob createBody(Location at) { return at.getWorld().spawn(at, Ghast.class, g -> g.setGravity(false)); }
    @Override protected double bodyScale() { return 2; }   // a ghast is 4 wide, so 8 blocks like the model
    @Override protected float modelScale() { return 3.12f; }
    @Override protected double defaultHealth() { return 600; }   // 3x the Ender Dragon
    @Override protected double hover() { return 2; }             // floats 2 blocks above the ground
    @Override protected int ultimateEvery() { return 150; }

    @Override protected void onStop() { removeClones(); }

    private Location eye() { return body.getLocation().add(0, body.getHeight() / 2, 0); }

    // ---------- movement ----------

    @Override protected void tickExtra() {
        for (Clone c : clones) c.anim.tick(ticks, c.at);   // the copies' rings spin too
        if (dupe > 0 && --dupe == 0) { removeClones(); return; }
        // now and then the real eye trades places with a copy, so nobody can tell which one is real
        if (dupe > 0 && !clones.isEmpty() && --swapIn <= 0) {
            swapIn = 60 + random.nextInt(50);
            swap();
        }
    }

    @Override protected void steer(List<Player> near) {
        if (near.isEmpty()) return;
        Player t = near.get(0);
        double step = dupe > 0 ? .9 : .45;   // the real eye is faster while the copies are out
        Location at = body.getLocation();
        drift(at, t, step);
        double wantY = floorY + 3 + Math.sin(ticks * .1) * .3;
        at.setY(at.getY() + Math.max(-.5, Math.min(.5, wantY - at.getY())));
        body.teleport(at);
        for (int i = 0; i < clones.size(); i++) flyClone(clones.get(i), near.get(i % near.size()));
    }

    /** A fake eye does not chase: it darts between random spots around its target and turns to watch it. */
    private void flyClone(Clone c, Player t) {
        if (c.goal == null || --c.goalTicks <= 0 || c.at.distanceSquared(c.goal) < 4) {
            double a = random.nextDouble() * Math.PI * 2, r = 6 + random.nextDouble() * 22;
            c.goal = new Location(c.at.getWorld(), t.getX() + Math.cos(a) * r, floorY + 2 + random.nextDouble() * 11, t.getZ() + Math.sin(a) * r);
            c.goalTicks = 15 + random.nextInt(20);      // counted in steer calls (2 ticks each)
        }
        Vector to = c.goal.toVector().subtract(c.at.toVector());
        double dist = to.length();
        if (dist > .01) c.at.add(to.normalize().multiply(Math.min(dist, 1.1)));
        c.at.add(Math.sin(ticks * .21) * .15, Math.cos(ticks * .17) * .1, Math.cos(ticks * .23) * .15);   // a wobble
        c.at.setYaw((float) Math.toDegrees(Math.atan2(-(t.getX() - c.at.getX()), t.getZ() - c.at.getZ())));
        for (Entity e : c.parts) e.teleport(c.at);
    }

    private void swap() {
        Clone c = clones.get(random.nextInt(clones.size()));
        Location real = body.getLocation(), fake = c.at.clone();
        World w = real.getWorld();
        for (Location l : new Location[]{real, fake}) {
            w.spawnParticle(Particle.REVERSE_PORTAL, l.clone().add(0, 2, 0), 80, 2, 2, 2, .2);
            w.playSound(l, Sound.ENTITY_ENDERMAN_TELEPORT, 2f, .7f);
        }
        fake.setYaw(real.getYaw());
        body.teleport(fake);
        c.at = real;
        c.goal = null;
        for (Entity e : c.parts) e.teleport(c.at);
    }

    /** The eye drifts after its target from any distance; there is no limit to where it can go. */
    private void drift(Location at, Player t, double step) {
        double dx = t.getX() - at.getX(), dz = t.getZ() - at.getZ(), dist = Math.hypot(dx, dz);
        if (dist > 9) {
            at.setX(at.getX() + dx / dist * step);
            at.setZ(at.getZ() + dz / dist * step);
        }
        at.setYaw((float) Math.toDegrees(Math.atan2(-dx, dz)));
    }

    private void removeClones() {
        for (Clone c : clones) c.parts.forEach(Entity::remove);
        clones.clear();
        dupe = 0;
    }

    // ---------- main: laser eye ----------

    @Override protected void main(List<Player> near) {
        Player target = near.get(0);
        center().getWorld().playSound(center(), Sound.BLOCK_BEACON_POWER_SELECT, 3f, 1.5f);
        new BukkitRunnable() {
            int t;
            Vector aim = new Vector(0, 0, 1);
            @Override public void run() {
                if (body == null) { cancel(); return; }
                t++;
                Location from = center();
                if (t <= 8 && Fx.alive(target)) aim = target.getLocation().add(0, 1, 0).toVector().subtract(from.toVector()).normalize();
                if (t < 14) {      // the line is visible while it charges, and locks for the last few ticks
                    Fx.dust(from, aim, 40, PURPLE, .8f);
                    return;
                }
                cancel();
                fire(from, aim);
            }
        }.runTaskTimer(plugin, 1L, 1L);
    }

    private Location center() { return eye(); }

    private void fire(Location from, Vector aim) {
        double len = 80;
        RayTraceResult r = from.getWorld().rayTraceBlocks(from, aim, len, FluidCollisionMode.NEVER, true);
        if (r != null) len = r.getHitPosition().distance(from.toVector());
        from.getWorld().playSound(from, Sound.BLOCK_BEACON_ACTIVATE, 3f, 1.8f);
        Fx.beam(plugin, from, aim, len, .5f, 10, Material.PURPLE_STAINED_GLASS, PURPLE);
        Vector a = from.toVector(), b = a.clone().add(aim.clone().multiply(len));
        for (Player p : fighters(90)) {
            if (Fx.segDist(p.getLocation().add(0, 1, 0).toVector(), a, b) > 1.3) continue;
            Fx.hurt(p, cfg("damage.laser", 6));    // 3 hearts, armor ignored
            p.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, 100, 2));   // slowness III for 5s
        }
    }

    // ---------- secondary: duplicating eyes ----------

    @Override protected void secondary(List<Player> near) {
        removeClones();
        Location at = body.getLocation();
        int count = Math.max(1, Math.min(12, (int) cfg("secondary.clones", 3)));
        double a0 = random.nextDouble() * Math.PI * 2;
        for (int i = 0; i < count; i++) {
            double a = a0 + i * Math.PI * 2 / count;
            Clone c = new Clone();
            c.at = at.clone().add(Math.cos(a) * 8, 0, Math.sin(a) * 8);
            c.parts = Models.spawn(Boss.COSMOS, c.at, modelScale(), e -> {
                e.setPersistent(false);
                if (e instanceof Display d) d.setTeleportDuration(2);
            });
            c.anim = new Animator(Boss.COSMOS, c.parts, modelScale());
            clones.add(c);
            at.getWorld().spawnParticle(Particle.REVERSE_PORTAL, c.at.clone().add(0, 2, 0), 120, 3, 3, 3, .2);
        }
        dupe = Math.max(40, (int) (cfg("secondary.clone-seconds", 11) * 20));
        swapIn = 50;
        at.getWorld().playSound(at, Sound.ENTITY_ENDERMAN_TELEPORT, 3f, .5f);
        // each eye fires 6 lasers, one every second
        for (int i = 0; i < 6; i++)
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (body == null || dupe <= 0) return;
                List<Player> now = fighters(80);
                if (now.isEmpty()) return;
                zap(eye(), now.get(0));
                for (int k = 0; k < clones.size(); k++) {
                    Clone c = clones.get(k);
                    zap(c.at.clone().add(0, body.getHeight() / 2, 0), now.get(k % now.size()));
                }
            }, 20L + i * 20L);
    }

    /** A thin instant laser: half a heart to everyone it touches. */
    private void zap(Location from, Player target) {
        Vector aim = target.getLocation().add(0, 1, 0).toVector().subtract(from.toVector());
        if (aim.lengthSquared() < .01) return;
        aim.normalize();
        double len = 80;
        RayTraceResult r = from.getWorld().rayTraceBlocks(from, aim, len, FluidCollisionMode.NEVER, true);
        if (r != null) len = r.getHitPosition().distance(from.toVector());
        Fx.dust(from, aim, len, 0xB070FF, 1.2f);
        from.getWorld().playSound(from, Sound.ENTITY_BLAZE_SHOOT, 1.5f, 1.8f);
        Vector a = from.toVector(), b = a.clone().add(aim.clone().multiply(len));
        for (Player p : fighters(90))
            if (Fx.segDist(p.getLocation().add(0, 1, 0).toVector(), a, b) < 1.0) Fx.hurt(p, cfg("damage.zap", 1));
    }

    // ---------- ultimate: scatter and collapse ----------

    /**
     * Every player is thrown to a random spot within 30 blocks of the Eye (config.yml), then random 2x2 patches
     * of the island (never where a player landed) glow and fall away into the void. Nothing grows back.
     */
    @Override protected void ultimate(List<Player> near) {
        World w = body.getWorld();
        w.playSound(center(), Sound.ENTITY_ENDER_DRAGON_GROWL, 4f, .4f);
        double radius = cfg("ultimate.teleport-radius", 30);
        List<int[]> safe = new ArrayList<>();      // {x, z} where players were sent
        for (Player p : near) {
            Location to = randomSpot(radius, safe);
            if (to == null) continue;
            Location from = p.getLocation();
            w.spawnParticle(Particle.REVERSE_PORTAL, from.clone().add(0, 1, 0), 80, .4, .8, .4, .3);
            w.playSound(from, Sound.ENTITY_ENDERMAN_TELEPORT, 2f, .6f);
            to.setYaw(from.getYaw());
            to.setPitch(from.getPitch());
            p.teleport(to);
            p.setFallDistance(0);
            w.spawnParticle(Particle.REVERSE_PORTAL, to.clone().add(0, 1, 0), 80, .4, .8, .4, .3);
            w.playSound(to, Sound.ENTITY_ENDERMAN_TELEPORT, 2f, .9f);
            safe.add(new int[]{to.getBlockX(), to.getBlockZ()});
        }
        fallingPatches(radius, safe);
    }

    private boolean standable(World w, int x, int z) {
        return w.getBlockAt(x, floorY, z).getType().isSolid()
                && w.getBlockAt(x, floorY + 1, z).isPassable() && w.getBlockAt(x, floorY + 2, z).isPassable();
    }

    /** A random standable floor spot within radius of the boss that is not next to another player's spot. */
    private Location randomSpot(double radius, List<int[]> taken) {
        World w = body.getWorld();
        Location c = body.getLocation();
        for (int i = 0; i < 80; i++) {
            double a = random.nextDouble() * Math.PI * 2, r = Math.sqrt(random.nextDouble()) * radius * .98;
            int x = (int) Math.floor(c.getX() + Math.cos(a) * r), z = (int) Math.floor(c.getZ() + Math.sin(a) * r);
            if (Math.hypot(x + .5 - (cx + .5), z + .5 - (cz + .5)) > Arena.R - 6) continue;
            if (!standable(w, x, z)) continue;
            boolean close = false;
            for (int[] t : taken) if (Math.abs(t[0] - x) < 3 && Math.abs(t[1] - z) < 3) close = true;
            if (!close) return new Location(w, x + .5, floorY + 1, z + .5);
        }
        return null;
    }

    private void fallingPatches(double radius, List<int[]> safe) {
        World w = body.getWorld();
        Location c = body.getLocation();
        int count = Math.max(1, (int) cfg("ultimate.holes", 40));
        int delay = Math.max(10, (int) (cfg("ultimate.fall-delay-seconds", 1.5) * 20));
        List<int[]> patches = new ArrayList<>();
        Set<Long> used = new HashSet<>();
        for (int i = 0; i < count * 8 && patches.size() < count; i++) {
            double a = random.nextDouble() * Math.PI * 2, r = Math.sqrt(random.nextDouble()) * radius;
            int px = (int) Math.floor(c.getX() + Math.cos(a) * r), pz = (int) Math.floor(c.getZ() + Math.sin(a) * r);
            int x = cx + Math.floorDiv(px - cx, 2) * 2, z = cz + Math.floorDiv(pz - cz, 2) * 2;   // snapped to a 2x2 grid
            if (Math.hypot(x + 1 - (cx + .5), z + 1 - (cz + .5)) > Arena.R - 6) continue;
            if (!used.add(((long) x << 32) ^ (z & 0xffffffffL))) continue;
            if (!w.getBlockAt(x, floorY, z).getType().isSolid()) continue;
            boolean nearPlayer = false;     // never under a spot a player was just sent to
            for (int[] s : safe) if (s[0] >= x - 3 && s[0] <= x + 4 && s[1] >= z - 3 && s[1] <= z + 4) nearPlayer = true;
            if (!nearPlayer) patches.add(new int[]{x, z});
        }
        List<BlockDisplay> markers = new ArrayList<>();
        for (int[] p : patches)
            markers.add(w.spawn(new Location(w, p[0], floorY + 1.02, p[1]), BlockDisplay.class, d -> {
                d.setBlock(Material.PURPLE_CONCRETE.createBlockData());
                d.setTransformation(new org.bukkit.util.Transformation(new org.joml.Vector3f(0, 0, 0),
                        new org.joml.Quaternionf(), new org.joml.Vector3f(2, .05f, 2), new org.joml.Quaternionf()));
                d.setBrightness(new Display.Brightness(15, 15));
                d.setGlowColorOverride(Color.fromRGB(PURPLE));
                d.setGlowing(true);
                d.setPersistent(false);
            }));
        w.playSound(c, Sound.BLOCK_BEACON_DEACTIVATE, 4f, .6f);
        new BukkitRunnable() {
            int age;
            @Override public void run() {
                age += 2;
                if (body == null || age >= delay) {
                    markers.forEach(Entity::remove);
                    cancel();
                    if (body != null) {
                        int n = 0;
                        for (int[] p : patches) drop(w, p[0], p[1], n++ < 5);
                    }
                    return;
                }
                for (int[] p : patches) w.spawnParticle(Particle.PORTAL, p[0] + 1, floorY + 1.3, p[1] + 1, 3, .8, .1, .8, .2);
            }
        }.runTaskTimer(plugin, 1L, 2L);
    }

    /** Removes a 2x2 column of the island all the way through, permanently. */
    private void drop(World w, int x, int z, boolean loud) {
        if (loud) {
            w.playSound(new Location(w, x + 1, floorY, z + 1), Sound.ENTITY_ENDERMAN_TELEPORT, 1.5f, .4f);
            w.spawnParticle(Particle.REVERSE_PORTAL, x + 1, floorY + 1, z + 1, 40, 1, .3, 1, .2);
        }
        for (int dx = 0; dx <= 1; dx++)
            for (int dz = 0; dz <= 1; dz++)
                for (int y = floorY; y >= floorY - 24; y--) {
                    Block b = w.getBlockAt(x + dx, y, z + dz);
                    if (b.getType().isAir() || b.getType() == Material.BEDROCK) continue;
                    if (y == floorY) Fx.fall(plugin, b, new Vector(0, 0, 0));   // the top layer visibly falls into the void
                    else b.setType(Material.AIR, false);
                }
    }
}
