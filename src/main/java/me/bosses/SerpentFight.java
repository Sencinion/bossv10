package me.bosses;

import org.bukkit.*;
import org.bukkit.entity.*;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Vector;

import java.util.List;

/** The Ocean Serpent. It swims below the surface and is moved by hand; a guardian carries the hitbox. */
final class SerpentFight extends BaseFight {
    /** While true the serpent is busy biting or leaping and does not chase. */
    private boolean locked;

    SerpentFight(BossPlugin plugin, Combat combat) { super(plugin, Boss.SERPENT, combat); }

    @Override protected Mob createBody(Location at) { return at.getWorld().spawn(at, Guardian.class, g -> g.setGravity(false)); }
    @Override protected double bodyScale() { return 6; }
    @Override protected float modelScale() { return 2.63f; }
    @Override protected double defaultHealth() { return 300; }   // 1.5x the Ender Dragon
    @Override protected double spawnDy() { return -6; }          // starts in the water
    @Override protected void onStop() { locked = false; }

    private Location center() { return body.getLocation().add(0, body.getHeight() / 2, 0); }

    private void face(Location toward) {
        Location at = body.getLocation();
        body.setRotation((float) Math.toDegrees(Math.atan2(-(toward.getX() - at.getX()), toward.getZ() - at.getZ())), 0f);
    }

    /** The serpent breaks walls and pillars anywhere in the water or above it, but never the seabed. */
    @Override protected int smashFloor() { return floorY - 8; }
    @Override protected double smashPad() { return 2; }

    /** True when solid blocks sit between the serpent and the point. */
    private boolean walled(Location from, Location to) {
        Vector d = to.toVector().subtract(from.toVector());
        double len = d.length();
        if (len < 1) return false;
        return from.getWorld().rayTraceBlocks(from, d.normalize(), len, FluidCollisionMode.NEVER, true) != null;
    }

    @Override protected void steer(List<Player> near) {
        if (locked || near.isEmpty()) return;
        Player t = near.get(0);
        Location at = body.getLocation();
        Location goal = t.getLocation().add(0, 1, 0);
        double dx = t.getX() - at.getX(), dz = t.getZ() - at.getZ(), dist = Math.hypot(dx, dz);
        if (walled(center(), goal)) {
            // a wall is in the way: swim straight through it, breaking it (see smashFloor), up or down to the player
            Vector to = goal.toVector().subtract(center().toVector());
            double d3 = to.length();
            if (d3 > 7) {
                Vector step = to.normalize().multiply(.8);
                double nx = at.getX() + step.getX(), nz = at.getZ() + step.getZ();
                at.setX(nx);
                at.setZ(nz);
                at.setY(Math.max(floorY - 9, Math.min(floorY + 25, at.getY() + step.getY())));
            }
        } else {
            double wantY = Math.max(floorY - 8, Math.min(floorY - 3, t.getY() - 2));
            at.setY(at.getY() + Math.max(-.3, Math.min(.3, wantY - at.getY())));
            if (dist > 7) {
                double nx = at.getX() + dx / dist * .7, nz = at.getZ() + dz / dist * .7;
                at.setX(nx);
                at.setZ(nz);
            }
        }
        at.setYaw((float) Math.toDegrees(Math.atan2(-dx, dz)));
        body.teleport(at);
    }

    // ---------- main: three water shots ----------

    @Override protected void main(List<Player> near) {
        Player target = near.get(0);
        for (int i = 0; i < 3; i++)
            Bukkit.getScheduler().runTaskLater(plugin, () -> { if (body != null && Fx.alive(target)) waterShot(target); }, i * 6L);
    }

    private void waterShot(Player target) {
        double damage = cfg("damage.water", 6);   // 3 hearts per shot, armor ignored
        Location from = center().add(body.getLocation().getDirection().setY(0).normalize().multiply(3));
        Vector aim = target.getLocation().add(0, 1, 0).toVector().subtract(from.toVector()).normalize();
        from.getWorld().playSound(from, Sound.ENTITY_DOLPHIN_SPLASH, 2f, .7f);
        Fx.shoot(plugin, from, aim.multiply(1.3), Fx.blockDisplay(from, Material.LIGHT_BLUE_STAINED_GLASS, .9f), 1.3, 70,
                p -> Fx.hurt(p, damage),
                l -> l.getWorld().spawnParticle(Particle.SPLASH, l, 8, .2, .2, .2, .05),
                l -> l.getWorld().spawnParticle(Particle.SPLASH, l, 40, .5, .5, .5, .2));
    }

    // ---------- secondary: the bite ----------

    @Override protected void secondary(List<Player> near) {
        Player target = near.get(0);
        locked = true;
        center().getWorld().playSound(center(), Sound.ENTITY_GUARDIAN_ATTACK, 3f, .5f);
        new BukkitRunnable() {
            int t;
            Vector dir = new Vector(0, 0, 1);
            boolean hit;
            @Override public void run() {
                if (body == null) { cancel(); return; }
                t++;
                if (t <= 20) {          // wind-up: turn to the target and rear back
                    face(target.getLocation());
                    center().getWorld().spawnParticle(Particle.BUBBLE, center(), 12, 2, 1, 2, .1);
                    if (t == 20) dir = target.getLocation().toVector().subtract(body.getLocation().toVector()).normalize();
                    return;
                }
                Location at = body.getLocation().add(dir.clone().multiply(1.5));   // lunge
                at.setY(Math.min(at.getY(), floorY - 1.5));
                body.teleport(at);
                for (Player p : fighters(70)) {
                    if (p.getLocation().add(0, 1, 0).distance(center()) < 5) { bite(p); hit = true; break; }
                }
                if (hit || t > 32) {
                    if (!hit) missed();
                    locked = false;
                    cancel();
                }
            }
        }.runTaskTimer(plugin, 1L, 1L);
    }

    private void bite(Player p) {
        Fx.hurt(p, cfg("damage.bite", 15));   // 7.5 hearts, armor ignored
        p.addPotionEffect(new PotionEffect(PotionEffectType.BLINDNESS, 600, 0));
        p.addPotionEffect(new PotionEffect(PotionEffectType.NAUSEA, 600, 0));
        p.getWorld().playSound(p.getLocation(), Sound.ENTITY_GENERIC_EAT, 2f, .5f);
        p.getWorld().spawnParticle(Particle.DAMAGE_INDICATOR, p.getLocation().add(0, 1, 0), 15, .4, .6, .4);
    }

    /** A miss throws everyone nearby back, twice as hard as a wind charge. */
    private void missed() {
        Location c = center();
        c.getWorld().playSound(c, Sound.ENTITY_PLAYER_ATTACK_SWEEP, 2f, .4f);
        c.getWorld().spawnParticle(Particle.SPLASH, c, 80, 3, 2, 3, .3);
        for (Player p : fighters(14)) {
            Vector away = p.getLocation().toVector().subtract(c.toVector()).setY(0);
            if (away.lengthSquared() < .01) away = new Vector(1, 0, 0);
            p.setVelocity(away.normalize().multiply(1.8).setY(.5));
        }
    }

    // ---------- ultimate: leap out of the water and crash back ----------

    @Override protected void ultimate(List<Player> near) {
        locked = true;
        double baseY = body.getLocation().getY();
        double height = floorY + 13 - baseY;
        Location c = center();
        c.getWorld().playSound(c, Sound.ENTITY_GENERIC_SPLASH, 3f, .5f);
        new BukkitRunnable() {
            int t;
            @Override public void run() {
                if (body == null) { cancel(); return; }
                t++;
                Location at = body.getLocation();
                at.setY(baseY + height * Math.sin(Math.PI * Math.min(1, t / 40.0)));
                body.teleport(at);
                if (t == 10) at.getWorld().spawnParticle(Particle.SPLASH, at.clone().add(0, floorY + 1 - at.getY(), 0), 200, 4, 1, 4, .5);
                if (t >= 40) {
                    cancel();
                    slam();
                    locked = false;
                }
            }
        }.runTaskTimer(plugin, 1L, 1L);
    }

    private void slam() {
        Location at = body.getLocation();
        World w = at.getWorld();
        w.playSound(at, Sound.ENTITY_GENERIC_EXPLODE, 4f, .5f);
        w.playSound(at, Sound.ENTITY_GENERIC_SPLASH, 4f, .4f);
        w.spawnParticle(Particle.EXPLOSION_EMITTER, at, 3, 3, 1, 3);
        w.spawnParticle(Particle.SPLASH, at.clone().add(0, floorY + 1 - at.getY(), 0), 600, 12, 2, 12, .8);
        double half = cfg("ultimate.size", 40) / 2;
        Fx.shatterBoats(w, at, half + 4);
        for (Player p : fighters(half * 1.5)) {
            double dx = Math.abs(p.getX() - at.getX()), dz = Math.abs(p.getZ() - at.getZ());
            if (dx > half || dz > half) continue;
            double closeness = 1 - Math.max(dx, dz) / half;
            Fx.hurt(p, cfg("damage.slam", 20));   // the crash itself, armor ignored
            // 1.343 reaches about 10 blocks and 2.0 about 20 (20 = closest)
            combat.launch(p, 1.343 + .656 * closeness, Combat.Land.DRIPSTONE, 0, 0);
        }
    }
}
