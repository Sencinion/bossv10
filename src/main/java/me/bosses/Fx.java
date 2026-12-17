package me.bosses;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.List;
import java.util.function.Consumer;

/** Small helpers shared by every boss fight. */
final class Fx {
    private Fx() {}

    static boolean alive(Player p) {
        return !p.isDead() && (p.getGameMode() == GameMode.SURVIVAL || p.getGameMode() == GameMode.ADVENTURE);
    }

    /** Boss attack damage. It ignores armor (magic damage). */
    static void hurt(Player p, double amount) {
        p.damage(amount, DamageSource.builder(DamageType.MAGIC).build());
    }

    /** Damage dealt by a player's sword ability. It ignores armor and counts as the player's kill. */
    static void hurt(LivingEntity target, double amount, Player by) {
        target.damage(amount, DamageSource.builder(DamageType.MAGIC).withCausingEntity(by).withDirectEntity(by).build());
    }

    /** True when a stronger attack fires at the same moment the attack with "left" seconds to go would, so its warning is skipped. */
    static boolean shadowed(int seconds, int left, int... stronger) {
        int at = seconds + left;
        for (int every : stronger) if (every > 0 && at % every == 0) return true;
        return false;
    }

    /** Every water spout that is alive right now, so they can all be removed if the plugin stops. */
    private static final java.util.Set<BlockDisplay> SPOUTS = new java.util.HashSet<>();

    static void clearSpouts() {
        for (BlockDisplay d : SPOUTS) if (d.isValid()) d.remove();
        SPOUTS.clear();
    }

    /** A column of water that grows from a point on the ground, for a moment, then shrinks away and is removed. */
    static void spout(Plugin plugin, Location base, float height, int life) {
        World w = base.getWorld();
        BlockDisplay column = w.spawn(base, BlockDisplay.class, d -> {
            d.setBlock(Material.LIGHT_BLUE_STAINED_GLASS.createBlockData());
            d.setBrightness(new Display.Brightness(15, 15));
            d.setInterpolationDuration(4);
            d.setPersistent(false);
            d.setTransformation(new Transformation(new Vector3f(-.6f, 0, -.6f), new Quaternionf(), new Vector3f(1.2f, .1f, 1.2f), new Quaternionf()));
        });
        SPOUTS.add(column);
        w.playSound(base, Sound.ENTITY_GENERIC_SPLASH, 2f, .6f);
        // safety net: whatever happens inside the animation, the column is gone shortly after it should end
        Bukkit.getScheduler().runTaskLater(plugin, () -> { if (column.isValid()) column.remove(); SPOUTS.remove(column); }, life + 12L);
        new BukkitRunnable() {
            int t;
            @Override public void run() {
                try {
                    t += 2;
                    if (!column.isValid()) { cancel(); return; }
                    if (t >= life) {                       // done attacking: the column drops away and disappears
                        column.remove();
                        SPOUTS.remove(column);
                        w.spawnParticle(Particle.SPLASH, base.clone().add(0, .3, 0), 30, .6, .2, .6, .2);
                        cancel();
                        return;
                    }
                    float h = Math.min(height, t * .9f);
                    column.setInterpolationDelay(0);
                    column.setTransformation(new Transformation(new Vector3f(-.6f, 0, -.6f), new Quaternionf(), new Vector3f(1.2f, h, 1.2f), new Quaternionf()));
                    for (double y = 0; y < h; y += 1.5) {
                        w.spawnParticle(Particle.SPLASH, base.clone().add(0, y, 0), 8, .5, .2, .5, .1);
                        w.spawnParticle(Particle.BUBBLE_COLUMN_UP, base.clone().add(0, y, 0), 3, .4, .2, .4, 0);
                    }
                } catch (RuntimeException ex) {            // an error must never leave the column standing
                    column.remove();
                    SPOUTS.remove(column);
                    cancel();
                    plugin.getLogger().warning("Water spout error: " + ex);
                }
            }
        }.runTaskTimer(plugin, 1L, 2L);
    }

    /** The boss turns red for a moment and makes the same sound a hurt player makes. */
    static void flash(Plugin plugin, List<Entity> parts, Location at) {
        for (Entity e : parts) {
            if (e instanceof Display d) {
                d.setGlowColorOverride(Color.RED);
                d.setGlowing(true);
            }
        }
        at.getWorld().playSound(at, Sound.ENTITY_PLAYER_HURT, 1.5f, 1f);
        at.getWorld().spawnParticle(Particle.DAMAGE_INDICATOR, at.clone().add(0, 1.5, 0), 6, .6, .8, .6, 0);
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            for (Entity e : parts) if (e.isValid()) e.setGlowing(false);
        }, 6L);
    }

    /** Breaks every solid block inside the box that sits above the arena floor and away from the outer wall. */
    static void smash(BoundingBox box, World w, int floorY, int cx, int cz, int max) {
        int broken = 0;
        for (int x = (int) Math.floor(box.getMinX()); x <= (int) Math.floor(box.getMaxX()); x++)
            for (int y = (int) Math.floor(box.getMinY()); y <= (int) Math.floor(box.getMaxY()); y++)
                for (int z = (int) Math.floor(box.getMinZ()); z <= (int) Math.floor(box.getMaxZ()); z++) {
                    if (y <= floorY || broken >= max) continue;
                    if (Math.hypot(x - cx, z - cz) >= Arena.R - 3) continue;
                    Block b = w.getBlockAt(x, y, z);
                    Material t = b.getType();
                    if (!t.isSolid() || t == Material.BEDROCK || t == Material.BARRIER) continue;
                    w.spawnParticle(Particle.BLOCK, b.getLocation().add(.5, .5, .5), 8, .3, .3, .3, b.getBlockData());
                    b.setType(Material.AIR);
                    broken++;
                }
        if (broken > 0) w.playSound(box.getCenter().toLocation(w), Sound.BLOCK_STONE_BREAK, 2f, .6f);
    }

    /** Removes a block and lets its debris drop or fly as a harmless falling block. */
    static void fall(Plugin plugin, Block b, Vector velocity) {
        BlockData data = b.getBlockData();
        Location l = b.getLocation().add(.5, .5, .5);
        b.setType(Material.AIR, false);
        l.getWorld().spawn(l, FallingBlock.class, f -> {
            f.setBlockData(data);
            f.setDropItem(false);
            f.setHurtEntities(false);
            f.setPersistent(false);
            f.setVelocity(velocity);
            // GolemFight removes anything with this tag when it lands, so it never turns back into a block
            f.getPersistentDataContainer().set(new NamespacedKey(plugin, "debris"), PersistentDataType.BYTE, (byte) 1);
        });
    }

    /** Occupied boats shatter and disappear; their riders are thrown out. */
    static void shatterBoats(World w, Location center, double r) {
        for (Entity e : w.getNearbyEntities(center, r, r, r)) {
            String n = e.getType().name();
            if (!(n.endsWith("BOAT") || n.endsWith("RAFT")) || e.getPassengers().isEmpty()) continue;
            e.eject();
            w.spawnParticle(Particle.BLOCK, e.getLocation(), 40, .5, .3, .5, Material.OAK_PLANKS.createBlockData());
            w.playSound(e.getLocation(), Sound.BLOCK_WOOD_BREAK, 2f, .7f);
            e.remove();
        }
    }

    static ItemDisplay itemDisplay(Location at, Material item, float size) {
        return at.getWorld().spawn(at, ItemDisplay.class, d -> {
            d.setItemStack(new ItemStack(item));
            d.setTransformation(new Transformation(new Vector3f(), new Quaternionf(), new Vector3f(size, size, size), new Quaternionf()));
            d.setBillboard(Display.Billboard.CENTER);
            d.setBrightness(new Display.Brightness(15, 15));
            d.setTeleportDuration(1);
            d.setPersistent(false);
        });
    }

    static BlockDisplay blockDisplay(Location at, Material block, float size) {
        return at.getWorld().spawn(at, BlockDisplay.class, d -> {
            d.setBlock(block.createBlockData());
            d.setTransformation(new Transformation(new Vector3f(-size / 2, -size / 2, -size / 2), new Quaternionf(),
                    new Vector3f(size, size, size), new Quaternionf()));
            d.setBrightness(new Display.Brightness(15, 15));
            d.setTeleportDuration(1);
            d.setPersistent(false);
        });
    }

    /**
     * Flies a display along a straight line, a few steps per tick so nothing is skipped.
     * onHit gets the first player touched; onEnd runs wherever the shot stops (player, wall or end of range).
     */
    static void shoot(Plugin plugin, Location from, Vector step, Display shown, double radius, int maxAge,
                      Consumer<Player> onHit, Consumer<Location> trail, Consumer<Location> onEnd) {
        Location pos = from.clone();
        int n = Math.max(1, (int) Math.ceil(step.length() / .5));
        Vector sub = step.clone().multiply(1.0 / n);
        new BukkitRunnable() {
            int age;
            void finish() { onEnd.accept(pos.clone()); shown.remove(); cancel(); }
            @Override public void run() {
                if (!shown.isValid()) { cancel(); return; }
                for (int i = 0; i < n; i++) {
                    pos.add(sub);
                    for (Player p : pos.getWorld().getPlayers()) {
                        if (alive(p) && p.getLocation().add(0, 1, 0).distanceSquared(pos) <= radius * radius) {
                            onHit.accept(p);
                            finish();
                            return;
                        }
                    }
                    if (pos.getBlock().getType().isSolid()) { finish(); return; }
                }
                shown.teleport(pos);
                trail.accept(pos);
                if (++age > maxAge) finish();
            }
        }.runTaskTimer(plugin, 1L, 1L);
    }

    /** A thick glowing beam from a point along a direction, for a few ticks. */
    static void beam(Plugin plugin, Location from, Vector dir, double length, float width, int life, Material block, int rgb) {
        Vector3f d = new Vector3f((float) dir.getX(), (float) dir.getY(), (float) dir.getZ()).normalize();
        Quaternionf rot = new Quaternionf().rotationTo(new Vector3f(0, 0, 1), d);
        Vector3f shift = rot.transform(new Vector3f(-width / 2, -width / 2, 0));
        Location origin = from.clone();
        origin.setYaw(0);   // the direction is already in rot; the spawn location must not turn it again
        origin.setPitch(0);
        BlockDisplay b = from.getWorld().spawn(origin, BlockDisplay.class, e -> {
            e.setBlock(block.createBlockData());
            e.setTransformation(new Transformation(shift, rot, new Vector3f(width, width, (float) length), new Quaternionf()));
            e.setBrightness(new Display.Brightness(15, 15));
            e.setGlowColorOverride(Color.fromRGB(rgb));
            e.setGlowing(true);
            e.setDisplayWidth((float) length * 2);
            e.setDisplayHeight((float) length * 2);
            e.setViewRange(2f);
            e.setPersistent(false);
        });
        Bukkit.getScheduler().runTaskLater(plugin, b::remove, life);
    }

    static void dust(Location from, Vector dir, double length, int rgb, float size) {
        Particle.DustOptions o = new Particle.DustOptions(Color.fromRGB(rgb), size);
        Vector step = dir.clone().normalize().multiply(.6);
        Location l = from.clone();
        for (double d = 0; d < length; d += .6) {
            from.getWorld().spawnParticle(Particle.DUST, l, 1, 0, 0, 0, 0, o);
            l.add(step);
        }
    }

    static double segDist(Vector p, Vector a, Vector b) {
        Vector ab = b.clone().subtract(a);
        double len2 = ab.lengthSquared();
        double t = len2 == 0 ? 0 : Math.max(0, Math.min(1, p.clone().subtract(a).dot(ab) / len2));
        return a.clone().add(ab.multiply(t)).distance(p);
    }
}
