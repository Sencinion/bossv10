package me.bosses;

import org.bukkit.*;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Leaves;
import org.bukkit.scheduler.BukkitRunnable;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static org.bukkit.Material.*;

/**
 * The four round boss arenas, 100 blocks across (golem, serpent, dragon, cosmos).
 * The original land is saved before the first build and put back by restore().
 * Saving, building and restoring are spread over many ticks so the server does not freeze.
 */
final class Arena {
    static final int R = 50;
    /** Layout version. 1 was the square 100x100 arena; 2 is the tall round one. Saves of older arenas are restored first. */
    static final int VERSION = 2;
    private static final int SIDE = 2 * R + 1;
    private static final int SAVE_PER_TICK = 300, BUILD_PER_TICK = 150;
    private static final Set<Boss> working = EnumSet.noneOf(Boss.class);
    private static final Map<Material, BlockData> DATA = new EnumMap<>(Material.class);
    private static final Material[] CORALS = {TUBE_CORAL_BLOCK, BRAIN_CORAL_BLOCK, BUBBLE_CORAL_BLOCK,
            FIRE_CORAL_BLOCK, HORN_CORAL_BLOCK};

    private Arena() {}

    static boolean working(Boss b) { return working.contains(b); }

    /** Blocks saved and rebuilt below the surface line. Version 1 values are kept so old saves still restore. */
    private static int below(Boss b, int v) {
        if (v < 2) return switch (b) { case GOLEM -> 1; case SERPENT -> 12; case DRAGON -> 6; case COSMOS -> 12; };
        return switch (b) { case GOLEM -> 4; case SERPENT -> 14; case DRAGON -> 8; case COSMOS -> 26; };
    }

    /** Blocks saved and rebuilt above the surface line. */
    private static int top(Boss b, int v) {
        if (v < 2) return switch (b) { case GOLEM -> 20; case SERPENT -> 20; case DRAGON -> 30; case COSMOS -> 30; };
        return switch (b) { case GOLEM -> 46; case SERPENT -> 42; case DRAGON -> 46; case COSMOS -> 48; };
    }

    /** Version 2 arenas are round: columns outside the circle are never touched. */
    private static boolean inside(int x, int z, int v) { return v < 2 || x * x + z * z <= R * R; }

    private static File file(BossPlugin plugin, Boss b) { return new File(plugin.getDataFolder(), b.id() + "-land.gz"); }

    // ---------- shared plumbing ----------

    /** Loads every chunk of the arena, keeps them loaded while we work, then runs the task on the main thread. */
    private static void load(BossPlugin plugin, World w, int cx, int cz, Runnable then) {
        List<CompletableFuture<Chunk>> loading = new ArrayList<>();
        for (int x = (cx - R) >> 4; x <= (cx + R) >> 4; x++)
            for (int z = (cz - R) >> 4; z <= (cz + R) >> 4; z++) loading.add(w.getChunkAtAsync(x, z));
        CompletableFuture.allOf(loading.toArray(CompletableFuture[]::new))
                .thenRun(() -> Bukkit.getScheduler().runTask(plugin, () -> {
                    tickets(plugin, w, cx, cz, true);
                    then.run();
                }));
    }

    private static void tickets(BossPlugin plugin, World w, int cx, int cz, boolean on) {
        for (int x = (cx - R) >> 4; x <= (cx + R) >> 4; x++)
            for (int z = (cz - R) >> 4; z <= (cz + R) >> 4; z++) {
                if (on) w.addPluginChunkTicket(x, z, plugin);
                else w.removePluginChunkTicket(x, z, plugin);
            }
    }

    private static void set(World w, int x, int y, int z, Material m) {
        w.getBlockAt(x, y, z).setBlockData(DATA.computeIfAbsent(m, Arena::data), false);
    }

    private static BlockData data(Material m) {
        BlockData d = m.createBlockData();
        if (d instanceof Leaves l) l.setPersistent(true);
        return d;
    }

    private static void fill(World w, int x, int z, int from, int to, int y, Material m) {
        for (int dy = from; dy <= to; dy++) set(w, x, y + dy, z, m);
    }

    private static int noise(int x, int z, int a, int b, int mod) {
        return Math.floorMod(x * a ^ z * b ^ x * z, mod);
    }

    /** The surface line of a new arena. The Nether and End use a fixed height from config.yml. */
    private static int surface(BossPlugin plugin, Boss boss, World w, int cx, int cz) {
        return switch (boss) {
            case GOLEM, SERPENT -> w.getHighestBlockYAt(cx, cz, HeightMap.MOTION_BLOCKING_NO_LEAVES);
            case DRAGON -> plugin.getConfig().getInt("arenas.dragon-y", 70);
            case COSMOS -> plugin.getConfig().getInt("arenas.cosmos-y", 64);
        };
    }

    // ---------- build ----------

    /**
     * Builds the arena centered on cx, cz. done receives true when it finished and false if something failed.
     * Callers check working(boss) first; a second build of the same arena is ignored.
     */
    static void build(BossPlugin plugin, Boss boss, World w, int cx, int cz, Consumer<Boolean> done) {
        String old = "arena." + boss.id();
        if (plugin.getConfig().contains(old + ".y") && plugin.getConfig().getInt(old + ".v", 1) != VERSION) {
            // an arena of an older design: put its land back first, then build the new one on the original land
            plugin.getLogger().info("Replacing the old " + boss.id() + " arena with the new design.");
            restore(plugin, boss, w, ok -> {
                if (!ok) { done.accept(false); return; }
                plugin.getConfig().set(old + ".y", null);
                plugin.getConfig().set(old + ".v", null);
                plugin.saveConfig();
                build(plugin, boss, w, cx, cz, done);
            });
            return;
        }
        if (!working.add(boss)) return;
        Consumer<Boolean> end = ok -> {
            tickets(plugin, w, cx, cz, false);
            working.remove(boss);
            done.accept(ok);
        };
        load(plugin, w, cx, cz, () -> {
            String path = "arena." + boss.id();
            boolean first = !plugin.getConfig().contains(path + ".y");
            int y = first ? surface(plugin, boss, w, cx, cz) : plugin.getConfig().getInt(path + ".y");
            Runnable paint = () -> paint(plugin, boss, w, cx, y, cz, end);
            if (first) {
                save(plugin, boss, w, cx, y, cz, end, () -> {
                    plugin.getConfig().set(path + ".y", y);
                    plugin.getConfig().set(path + ".v", VERSION);
                    plugin.saveConfig();
                    paint.run();
                });
            } else {
                paint.run();
            }
        });
    }

    private static void save(BossPlugin plugin, Boss boss, World w, int cx, int y, int cz,
                             Consumer<Boolean> end, Runnable next) {
        plugin.getDataFolder().mkdirs();
        Writer out;
        try {
            out = new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(file(plugin, boss).toPath())),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            plugin.getLogger().log(Level.SEVERE, "Could not save the original land of the " + boss.id() + " arena", e);
            end.accept(false);
            return;
        }
        int below = below(boss, VERSION), top = top(boss, VERSION);
        new BukkitRunnable() {
            int i;
            @Override public void run() {
                try {
                    for (int n = 0; n < SAVE_PER_TICK && i < SIDE * SIDE; n++, i++) {
                        int x = -R + i / SIDE, z = -R + i % SIDE;
                        if (!inside(x, z, VERSION)) continue;
                        for (int dy = -below; dy <= top; dy++)
                            out.write(w.getBlockAt(cx + x, y + dy, cz + z).getBlockData().getAsString() + "\n");
                    }
                    if (i >= SIDE * SIDE) {
                        out.close();
                        cancel();
                        next.run();
                    }
                } catch (IOException | RuntimeException e) {
                    cancel();
                    plugin.getLogger().log(Level.SEVERE, "Could not save the original land of the " + boss.id() + " arena", e);
                    try { out.close(); } catch (IOException ignored) { }
                    file(plugin, boss).delete();
                    end.accept(false);
                }
            }
        }.runTaskTimer(plugin, 1L, 1L);
    }

    private static void paint(BossPlugin plugin, Boss boss, World w, int cx, int y, int cz, Consumer<Boolean> end) {
        new BukkitRunnable() {
            int i;
            @Override public void run() {
                try {
                    for (int n = 0; n < BUILD_PER_TICK && i < SIDE * SIDE; n++, i++)
                        column(boss, w, cx, y, cz, -R + i / SIDE, -R + i % SIDE);
                    if (i >= SIDE * SIDE) {
                        cancel();
                        features(boss, w, cx, y, cz);
                        end.accept(true);
                    }
                } catch (RuntimeException e) {
                    cancel();
                    plugin.getLogger().log(Level.SEVERE, "Could not build the " + boss.id() + " arena", e);
                    end.accept(false);
                }
            }
        }.runTaskTimer(plugin, 1L, 1L);
    }

    // ---------- restore ----------

    /** Puts the original land back, then deletes the save. done receives true on success, or when nothing was saved. */
    static void restore(BossPlugin plugin, Boss boss, World w, Consumer<Boolean> done) {
        String path = "arena." + boss.id();
        if (!plugin.getConfig().contains(path + ".y") || !file(plugin, boss).exists()) {
            done.accept(true);
            return;
        }
        if (!working.add(boss)) {
            done.accept(false);
            return;
        }
        int cx = plugin.getConfig().getInt(path + ".x"), cz = plugin.getConfig().getInt(path + ".z");
        int y = plugin.getConfig().getInt(path + ".y");
        int v = plugin.getConfig().getInt(path + ".v", 1);
        int below = below(boss, v), top = top(boss, v);
        Consumer<Boolean> end = ok -> {
            tickets(plugin, w, cx, cz, false);
            working.remove(boss);
            done.accept(ok);
        };
        load(plugin, w, cx, cz, () -> {
            BufferedReader in;
            try {
                in = new BufferedReader(new InputStreamReader(
                        new GZIPInputStream(Files.newInputStream(file(plugin, boss).toPath())), StandardCharsets.UTF_8));
            } catch (IOException e) {
                plugin.getLogger().log(Level.SEVERE, "Could not read the saved land of the " + boss.id() + " arena", e);
                end.accept(false);
                return;
            }
            Map<String, BlockData> palette = new HashMap<>();
            new BukkitRunnable() {
                int i;
                @Override public void run() {
                    try {
                        for (int n = 0; n < BUILD_PER_TICK && i < SIDE * SIDE; n++, i++) {
                            int x = -R + i / SIDE, z = -R + i % SIDE;
                            if (!inside(x, z, v)) continue;
                            for (int dy = -below; dy <= top; dy++) {
                                String line = in.readLine();
                                if (line == null) throw new IOException("the saved land file is too short");
                                w.getBlockAt(cx + x, y + dy, cz + z)
                                        .setBlockData(palette.computeIfAbsent(line, Bukkit::createBlockData), false);
                            }
                        }
                        if (i >= SIDE * SIDE) {
                            in.close();
                            cancel();
                            file(plugin, boss).delete();
                            end.accept(true);
                        }
                    } catch (IOException | RuntimeException e) {
                        cancel();
                        plugin.getLogger().log(Level.SEVERE, "Could not restore the land of the " + boss.id() + " arena", e);
                        try { in.close(); } catch (IOException ignored) { }
                        end.accept(false);
                    }
                }
            }.runTaskTimer(plugin, 1L, 1L);
        });
    }

    // ---------- layouts ----------

    private static void column(Boss boss, World w, int cx, int y, int cz, int x, int z) {
        if (!inside(x, z, VERSION)) return;
        int wx = cx + x, wz = cz + z;
        switch (boss) {
            case GOLEM -> golem(w, wx, y, wz, x, z);
            case SERPENT -> serpent(w, wx, y, wz, x, z);
            case DRAGON -> dragon(w, wx, y, wz, x, z);
            case COSMOS -> cosmos(w, wx, y, wz, x, z);
        }
    }

    private static void features(Boss boss, World w, int cx, int y, int cz) {
        switch (boss) {
            case GOLEM -> golemFeatures(w, cx, y, cz);
            case SERPENT -> serpentFeatures(w, cx, y, cz);
            case DRAGON -> dragonFeatures(w, cx, y, cz);
            case COSMOS -> cosmosFeatures(w, cx, y, cz);
        }
    }

    // ---------- shape helpers ----------

    /** Colors one cell of a pillar: dy is the height, x is 0 or 1, i is the pillar's number in its ring. */
    private interface Pick { Material at(int dy, int x, int i); }

    /** A 2x2 pillar with a ragged top. */
    private static void pillar(World w, int px, int y, int pz, int from, int h, int i, Pick pick) {
        for (int x = 0; x < 2; x++)
            for (int z = 0; z < 2; z++)
                for (int dy = from; dy <= h - (x + z * 2 + i) % 3; dy++) set(w, px + x, y + dy, pz + z, pick.at(dy, x, i));
    }

    /** A square tower from dy from to dy to, reaching half blocks out from its center. */
    private static void tower(World w, int tx, int y, int tz, int half, int from, int to, Material m) {
        for (int x = -half; x <= half; x++)
            for (int z = -half; z <= half; z++) fill(w, tx + x, tz + z, from, to, y, m);
    }

    /** A round spire that gets thinner as it climbs, h blocks tall. */
    private static void spire(World w, int tx, int y, int tz, double r0, int h, int i, Pick pick) {
        for (int dy = 1; dy <= h; dy++) {
            double rad = Math.max(.6, r0 * (1.0 - (double) dy / (h + 4)));
            int r = (int) Math.ceil(rad);
            for (int x = -r; x <= r; x++)
                for (int z = -r; z <= r; z++)
                    if (x * x + z * z <= rad * rad + .4) set(w, tx + x, y + dy, tz + z, pick.at(dy, Math.abs(x) + Math.abs(z), i));
        }
    }

    /** A flat disc of radius r at height dy. */
    private static void disc(World w, int cx, int y, int cz, double r, int dy, Material m) {
        int n = (int) Math.ceil(r);
        for (int x = -n; x <= n; x++)
            for (int z = -n; z <= n; z++) if (x * x + z * z <= r * r) set(w, cx + x, y + dy, cz + z, m);
    }

    /** A solid ellipsoid around an absolute height. Only cells at or above minY are placed. */
    private static void blob(World w, int bx, int by, int bz, double rx, double ry, double rz, int minY, Material m) {
        for (int x = (int) -rx; x <= rx; x++)
            for (int yy = (int) -ry; yy <= ry; yy++)
                for (int z = (int) -rz; z <= rz; z++) {
                    if (by + yy < minY) continue;
                    if (x * x / (rx * rx) + yy * yy / (ry * ry) + z * z / (rz * rz) <= 1) set(w, bx + x, by + yy, bz + z, m);
                }
    }

    /** A cone pointing down from absolute height topY. */
    private static void cone(World w, int bx, int topY, int bz, double r, int len, Material m) {
        for (int k = 0; k < len; k++) {
            double rad = Math.max(.5, r * (1 - (double) k / len));
            int n = (int) Math.ceil(rad);
            for (int x = -n; x <= n; x++)
                for (int z = -n; z <= n; z++) if (x * x + z * z <= rad * rad + .3) set(w, bx + x, topY - k, bz + z, m);
        }
    }

    /** A straight row of blocks between two columns at one height. */
    private static void line(World w, int x1, int z1, int x2, int z2, int yy, Material m) {
        int n = (int) Math.max(Math.abs(x2 - x1), Math.abs(z2 - z1));
        for (int k = 0; k <= n; k++) {
            double t = n == 0 ? 0 : (double) k / n;
            set(w, (int) Math.round(x1 + (x2 - x1) * t), yy, (int) Math.round(z1 + (z2 - z1) * t), m);
        }
    }

    /** Roughly how far a spot is from the nearest of n * 2 rays that leave the middle (n = 4 gives 8 rays). */
    private static double spoke(double d, double ang, int n) { return d * Math.abs(Math.sin(ang * n)) / n; }

    private static int ringX(int cx, double r, double a) { return cx + (int) Math.round(Math.cos(a) * r); }
    private static int ringZ(int cz, double r, double a) { return cz + (int) Math.round(Math.sin(a) * r); }

    // ----- Mossy Golem: an overgrown ruined colosseum -----

    private static void golem(World w, int wx, int y, int wz, int x, int z) {
        int noise = noise(x, z, 73, 151, 17);
        double d = Math.hypot(x, z), ang = Math.atan2(z, x);
        Material floor = noise < 6 ? MOSS_BLOCK : noise < 9 ? MOSSY_COBBLESTONE : noise < 11 ? COARSE_DIRT : GRASS_BLOCK;
        if (d > 6 && d < 46 && spoke(d, ang, 4) < 1.4) floor = noise % 3 == 0 ? MOSSY_STONE_BRICKS : noise % 3 == 1 ? STONE_BRICKS : CRACKED_STONE_BRICKS;
        if (Math.abs(d - 18) < 1.2 || Math.abs(d - 32) < 1 || d < 4) floor = noise % 4 == 0 ? CRACKED_STONE_BRICKS : MOSSY_STONE_BRICKS;
        if (Math.abs(d - 5.5) < .7 || Math.abs(d - 25) < .6) floor = CHISELED_STONE_BRICKS;
        fill(w, wx, wz, -4, -1, y, STONE);
        set(w, wx, y, wz, floor);
        fill(w, wx, wz, 1, 46, y, AIR);
        // scatter: azalea bushes, ferns and moss carpet on the soft ground
        if (floor == MOSS_BLOCK || floor == GRASS_BLOCK) {
            if (noise == 3 && d > 8) set(w, wx, y + 1, wz, AZALEA);
            else if (noise == 4 && d > 8) set(w, wx, y + 1, wz, FLOWERING_AZALEA);
            else if (noise == 5 || noise == 12) set(w, wx, y + 1, wz, FERN);
            else if (noise == 13 || noise == 14) set(w, wx, y + 1, wz, MOSS_CARPET);
        }
        // the colosseum wall: three blocks thick, with tall buttresses, arched windows and a ragged top
        if (d >= R - 3) {
            boolean buttress = Math.abs(Math.sin(ang * 8)) > .93;
            boolean window = !buttress && Math.abs(Math.sin(ang * 16)) > .975;
            int h = 9 + noise % 4 + (buttress ? 8 : 0);
            for (int dy = 1; dy <= h; dy++) {
                if (window && dy >= 4 && dy <= 8 && !(dy == 8 && d > R - 1.5)) continue;
                Material m = (dy + noise) % 7 == 0 ? MOSSY_COBBLESTONE : dy % 5 == 0 ? CHISELED_STONE_BRICKS : noise % 3 == 0 ? STONE_BRICKS : MOSSY_STONE_BRICKS;
                if (dy == h && (x + z) % 2 == 0) continue;
                set(w, wx, y + dy, wz, m);
            }
            if (noise < 5) set(w, wx, y + h + 1, wz, noise % 2 == 0 ? AZALEA_LEAVES : FLOWERING_AZALEA_LEAVES);
            if (buttress && d >= R - 1.5) set(w, wx, y + h + 1, wz, noise % 2 == 0 ? VERDANT_FROGLIGHT : OCHRE_FROGLIGHT);
        }
    }

    private static void giantTree(World w, int tx, int y, int tz, int h) {
        int top = y + h;
        blob(w, tx, top - 2, tz, 11, 5, 11, top - 8, AZALEA_LEAVES);
        blob(w, tx + 7, top - 5, tz, 6, 4, 6, top - 9, AZALEA_LEAVES);
        blob(w, tx - 7, top - 5, tz + 2, 6, 4, 6, top - 9, FLOWERING_AZALEA_LEAVES);
        blob(w, tx, top - 5, tz - 7, 6, 4, 6, top - 9, FLOWERING_AZALEA_LEAVES);
        blob(w, tx + 1, top + 3, tz, 6, 3, 6, top, FLOWERING_AZALEA_LEAVES);
        for (int x = -10; x <= 10; x++)
            for (int z = -10; z <= 10; z++)
                if (x * x + z * z <= 90 && Math.floorMod(x * 7 + z * 13, 11) == 0) {
                    set(w, tx + x, top - 8, tz + z, HANGING_ROOTS);
                    set(w, tx + x, top - 9, tz + z, HANGING_ROOTS);
                }
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) fill(w, tx + x, tz + z, 1, h, y, DARK_OAK_LOG);
        for (int x = -3; x <= 3; x++)
            for (int z = -3; z <= 3; z++) {
                int q = x * x + z * z;
                if (q > 2 && q <= 10) fill(w, tx + x, tz + z, 1, q < 6 ? 3 : 2, y, DARK_OAK_LOG);
            }
        disc(w, tx, y, tz, 7, 0, MOSS_BLOCK);
    }

    private static void golemFeatures(World w, int cx, int y, int cz) {
        // eight colossal pillars around the middle, some whole and some broken
        for (int i = 0; i < 8; i++) {
            double a = i * Math.PI / 4 + Math.PI / 8;
            int px = ringX(cx, 18, a), pz = ringZ(cz, 18, a);
            int h = 16 + (i * 5) % 9;
            pillar(w, px, y, pz, 1, h, i, (dy, x, n) -> dy % 6 == 0 ? CHISELED_STONE_BRICKS : (dy + x + n) % 4 == 0 ? MOSSY_COBBLESTONE : MOSSY_STONE_BRICKS);
            for (int x = -1; x <= 2; x++) for (int z = -1; z <= 2; z++) set(w, px + x, y + 1, pz + z, CHISELED_STONE_BRICKS);
            if (i % 2 == 0) {
                for (int x = -1; x <= 2; x++) for (int z = -1; z <= 2; z++) set(w, px + x, y + h + 1, pz + z, STONE_BRICK_SLAB);
                set(w, px, y + h + 2, pz, i % 4 == 0 ? OCHRE_FROGLIGHT : VERDANT_FROGLIGHT);
            } else {
                blob(w, px, y + h, pz, 2.5, 1.5, 2.5, y + h, AZALEA_LEAVES);
            }
        }
        // sixteen shorter pillars further out, with broken arches between them
        int[] top = new int[16];
        for (int i = 0; i < 16; i++) {
            double a = i * Math.PI / 8;
            int px = ringX(cx, 34, a), pz = ringZ(cz, 34, a);
            top[i] = 9 + (i * 7) % 8;
            pillar(w, px, y, pz, 1, top[i], i, (dy, x, n) -> (dy + x + n) % 4 == 0 ? MOSSY_COBBLESTONE : MOSSY_STONE_BRICKS);
        }
        for (int i = 0; i < 16; i += 2) {
            double a = i * Math.PI / 8, b = (i + 1) * Math.PI / 8;
            int lintel = Math.min(top[i], top[i + 1]) + 1;
            line(w, ringX(cx, 34, a), ringZ(cz, 34, a), ringX(cx, 34, b), ringZ(cz, 34, b), y + lintel, STONE_BRICKS);
            line(w, ringX(cx, 34, a) + 1, ringZ(cz, 34, a) + 1, ringX(cx, 34, b) + 1, ringZ(cz, 34, b) + 1, y + lintel, MOSSY_STONE_BRICKS);
        }
        // ancient trees in the four corners of the ruin
        for (int k = 0; k < 4; k++) {
            double a = k * Math.PI / 2 + Math.PI / 4;
            giantTree(w, ringX(cx, 38, a), y, ringZ(cz, 38, a), 24 + k % 2 * 3);
        }
        // overgrown boulders and a ring of low altar stones near the middle
        for (int i = 0; i < 12; i++) {
            double a = i * Math.PI / 6 + .3, r = i % 2 == 0 ? 26 : 43;
            blob(w, ringX(cx, r, a), y, ringZ(cz, r, a), 3.5, 3, 3.5, y + 1, MOSSY_COBBLESTONE);
            blob(w, ringX(cx, r, a), y + 3, ringZ(cz, r, a), 2.5, 1, 2.5, y + 3, MOSS_BLOCK);
        }
        for (int i = 0; i < 6; i++) {
            double a = i * Math.PI / 3;
            int px = ringX(cx, 10, a), pz = ringZ(cz, 10, a);
            fill(w, px, pz, 1, 3 + i % 3, y, MOSSY_STONE_BRICKS);
            set(w, px, y + 4 + i % 3, pz, i % 2 == 0 ? VERDANT_FROGLIGHT : MOSSY_COBBLESTONE);
        }
    }

    // ----- Ocean Serpent: a sunken lagoon with a drowned citadel. The surface line is the water level. -----

    private static void serpent(World w, int wx, int y, int wz, int x, int z) {
        int noise = noise(x, z, 61, 139, 13);
        double d = Math.hypot(x, z), ang = Math.atan2(z, x);
        if (d >= R - 3) {                                            // sea wall, rising out of the water
            boolean buttress = Math.abs(Math.sin(ang * 8)) > .93;
            boolean window = !buttress && Math.abs(Math.sin(ang * 16)) > .975;
            int h = 8 + noise % 3 + (buttress ? 9 : 0);
            for (int dy = -14; dy <= h; dy++) {
                if (window && dy >= 3 && dy <= 6) { set(w, wx, y + dy, wz, dy <= 0 ? WATER : AIR); continue; }
                Material m = dy % 6 == 0 && dy > 0 ? SEA_LANTERN : (dy + noise) % 3 == 0 ? PRISMARINE : noise % 4 == 0 ? DARK_PRISMARINE : PRISMARINE_BRICKS;
                if (dy == h && (x + z) % 2 == 0) continue;
                set(w, wx, y + dy, wz, m);
            }
            fill(w, wx, wz, h + 1, 42, y, AIR);
            return;
        }
        int floor = -10;                                             // seabed, 10 blocks under the water level
        Material bed = noise < 5 ? SAND : noise < 8 ? GRAVEL : noise < 11 ? PRISMARINE : DARK_PRISMARINE;
        if (spoke(d, ang, 3) < 1.6 && d > 8) bed = noise % 2 == 0 ? PRISMARINE_BRICKS : DARK_PRISMARINE;
        if (noise == 4 && d > 8) bed = SEA_LANTERN;
        if (Math.abs(d - 18) < 1 || Math.abs(d - 34) < .8) bed = PRISMARINE_BRICKS;
        if (Math.abs(d - 6) < .6) bed = noise % 3 == 0 ? SEA_LANTERN : PRISMARINE_BRICKS;
        if (d < 9) floor = -8;                                       // a stepped dais in the middle
        if (d < 4) { floor = -6; bed = PRISMARINE_BRICKS; }
        fill(w, wx, wz, -14, floor - 1, y, PRISMARINE);
        set(w, wx, y + floor, wz, bed);
        fill(w, wx, wz, floor + 1, 0, y, WATER);
        if (d > 8) {
            if (noise == 2 || noise == 7) {                          // little coral stacks
                int hh = 1 + Math.floorMod(x + z, 3);
                for (int k = 1; k <= hh; k++) set(w, wx, y + floor + k, wz, CORALS[Math.floorMod(x * 3 + z + k, CORALS.length)]);
            } else if (noise == 11 && d > 10) {                      // kelp
                int hh = 3 + Math.floorMod(x * 5 + z, 5);
                for (int k = 1; k < hh; k++) set(w, wx, y + floor + k, wz, KELP_PLANT);
                set(w, wx, y + floor + hh, wz, KELP);
            } else if (noise == 12) {
                set(w, wx, y + floor + 1, wz, SEAGRASS);
            }
        }
        fill(w, wx, wz, 1, 42, y, AIR);
    }

    private static void serpentFeatures(World w, int cx, int y, int cz) {
        // eight giant pillars rising out of the water, banded with sea lanterns
        for (int i = 0; i < 8; i++) {
            double a = i * Math.PI / 4 + Math.PI / 8;
            int px = ringX(cx, 18, a), pz = ringZ(cz, 18, a);
            int h = 18 + (i * 5) % 8;
            pillar(w, px, y, pz, -9, h, i, (dy, x, n) -> dy % 7 == 0 ? SEA_LANTERN : dy % 7 == 1 ? DARK_PRISMARINE : PRISMARINE_BRICKS);
            for (int x = -1; x <= 2; x++) for (int z = -1; z <= 2; z++) {
                set(w, px + x, y - 9, pz + z, DARK_PRISMARINE);
                set(w, px + x, y + h + 1, pz + z, PRISMARINE_BRICK_SLAB);
            }
            set(w, px, y + h + 2, pz, SEA_LANTERN);
        }
        // sixteen shorter pillars with arches between them
        int[] top = new int[16];
        for (int i = 0; i < 16; i++) {
            double a = i * Math.PI / 8;
            top[i] = 9 + (i * 7) % 6;
            pillar(w, ringX(cx, 34, a), y, ringZ(cz, 34, a), -9, top[i], i, (dy, x, n) -> (dy + n) % 5 == 0 ? SEA_LANTERN : PRISMARINE_BRICKS);
        }
        for (int i = 0; i < 16; i += 2) {
            double a = i * Math.PI / 8, b = (i + 1) * Math.PI / 8;
            int lintel = Math.min(top[i], top[i + 1]) + 1;
            line(w, ringX(cx, 34, a), ringZ(cz, 34, a), ringX(cx, 34, b), ringZ(cz, 34, b), y + lintel, PRISMARINE_BRICKS);
            line(w, ringX(cx, 34, a), ringZ(cz, 34, a), ringX(cx, 34, b), ringZ(cz, 34, b), y + lintel + 1, DARK_PRISMARINE);
        }
        // four drowned towers with pointed roofs
        for (int k = 0; k < 4; k++) {
            double a = k * Math.PI / 2 + Math.PI / 4;
            int tx = ringX(cx, 38, a), tz = ringZ(cz, 38, a);
            spire(w, tx, y - 10, tz, 4.5, 46, k, (dy, r, n) -> dy % 9 == 0 ? SEA_LANTERN : dy % 9 == 8 ? DARK_PRISMARINE : dy > 36 ? PRISMARINE : PRISMARINE_BRICKS);
            set(w, tx, y + 36, tz, SEA_LANTERN);
        }
        // six little islands at the surface where a fighter can stand
        for (int i = 0; i < 6; i++) {
            double a = i * Math.PI / 3 + .5;
            int px = ringX(cx, 27, a), pz = ringZ(cz, 27, a);
            disc(w, px, y, pz, 4.2, -9, PRISMARINE);
            for (int dy = -8; dy <= 0; dy++) disc(w, px, y, pz, 4.2, dy, dy % 4 == 0 ? DARK_PRISMARINE : PRISMARINE_BRICKS);
            disc(w, px, y, pz, 3.2, 1, PRISMARINE_BRICK_SLAB);
            fill(w, px, pz, 1, 3, y, PRISMARINE_WALL);
            set(w, px, y + 4, pz, SEA_LANTERN);
        }
        // a ring of glowing reef around the dais
        for (int i = 0; i < 12; i++) {
            double a = i * Math.PI / 6;
            int px = ringX(cx, 12, a), pz = ringZ(cz, 12, a);
            for (int k = 1; k <= 3 + i % 3; k++) set(w, px, y - 10 + k, pz, CORALS[i % CORALS.length]);
        }
    }

    // ----- Fire Dragon: a domed Nether cathedral with lava pools -----

    private static int ceiling(World w, int y, double d) {
        int c = 28 + (int) Math.round(17 * (1 - d * d / (R * R)));
        return Math.min(c, w.getMaxHeight() - 3 - y);
    }

    private static void dragon(World w, int wx, int y, int wz, int x, int z) {
        int noise = noise(x, z, 83, 131, 17);
        double d = Math.hypot(x, z), ang = Math.atan2(z, x);
        int ceil = ceiling(w, y, d);
        double rib = spoke(d, ang, 4);
        // the cathedral wall: floor to ceiling, with ribbed buttresses on the inside
        if (d >= R - 2.5) {
            for (int dy = -8; dy <= ceil + 1; dy++) set(w, wx, y + dy, wz, noise % 3 == 0 ? BASALT : BLACKSTONE);
            return;
        }
        fill(w, wx, wz, -8, -1, y, BLACKSTONE);
        Material floor = noise < 6 ? BLACKSTONE : noise < 9 ? BASALT : noise < 12 ? SMOOTH_BASALT : POLISHED_BLACKSTONE;
        if (d > 8 && rib < 1.2) floor = noise % 2 == 0 ? POLISHED_BLACKSTONE_BRICKS : CRACKED_POLISHED_BLACKSTONE_BRICKS;
        if (Math.abs(d - 18) < 1 || Math.abs(d - 34) < .8 || d < 4) floor = noise % 2 == 0 ? POLISHED_BLACKSTONE_BRICKS : CRACKED_POLISHED_BLACKSTONE_BRICKS;
        if (Math.abs(d - 7) < .7) floor = noise % 3 == 0 ? GILDED_BLACKSTONE : CHISELED_POLISHED_BLACKSTONE;
        if (noise == 0 && d > 9) floor = MAGMA_BLOCK;
        set(w, wx, y, wz, floor);
        fill(w, wx, wz, 1, ceil - 1, y, AIR);
        // buttresses: the ribs run down the wall in thick stone
        if (d >= R - 6 && rib < 1.6) fill(w, wx, wz, 1, ceil - 1, y, noise % 5 == 0 ? GILDED_BLACKSTONE : POLISHED_BLACKSTONE_BRICKS);
        // the ceiling dome, with ribs, stalactites and glowing clusters
        Material roof = noise == 0 ? SHROOMLIGHT : noise == 1 ? GLOWSTONE : noise % 2 == 0 ? BLACKSTONE : BASALT;
        if (d > 10 && rib < 1.4) {
            roof = POLISHED_BLACKSTONE_BRICKS;
            set(w, wx, y + ceil - 1, wz, (int) d % 8 == 0 ? SHROOMLIGHT : CHISELED_POLISHED_BLACKSTONE);
        }
        set(w, wx, y + ceil, wz, roof);
        set(w, wx, y + ceil + 1, wz, BLACKSTONE);
        if (d > 8 && noise % 7 == 0 && rib >= 1.6) {
            int len = 2 + noise % 5 + (int) (d / 12);
            for (int k = 1; k <= len; k++) set(w, wx, y + ceil - k, wz, k == len && noise % 2 == 0 ? SHROOMLIGHT : k > len - 2 ? BLACKSTONE : BASALT);
        }
    }

    private static void dragonFeatures(World w, int cx, int y, int cz) {
        // eight towering gilded pillars, topped with fire
        for (int i = 0; i < 8; i++) {
            double a = i * Math.PI / 4 + Math.PI / 8;
            int px = ringX(cx, 18, a), pz = ringZ(cz, 18, a);
            int h = 24 + (i * 5) % 9;
            pillar(w, px, y, pz, 1, h, i, (dy, x, n) -> dy % 8 == 0 ? CHISELED_POLISHED_BLACKSTONE : (dy + x + n) % 5 == 0 ? GILDED_BLACKSTONE : POLISHED_BLACKSTONE_BRICKS);
            for (int x = -1; x <= 2; x++) for (int z = -1; z <= 2; z++) {
                set(w, px + x, y + 1, pz + z, CHISELED_POLISHED_BLACKSTONE);
                set(w, px + x, y + h + 1, pz + z, POLISHED_BLACKSTONE_BRICK_SLAB);
            }
            set(w, px, y + h + 2, pz, MAGMA_BLOCK);
            set(w, px + 1, y + h + 2, pz + 1, SHROOMLIGHT);
        }
        // fourteen shorter basalt pillars
        for (int i = 0; i < 14; i++) {
            double a = i * Math.PI * 2 / 14;
            int px = ringX(cx, 34, a), pz = ringZ(cz, 34, a);
            int h = 12 + (i * 5) % 11;
            pillar(w, px, y, pz, 1, h, i, (dy, x, n) -> (dy + x + n) % 4 == 0 ? GILDED_BLACKSTONE : BASALT);
            set(w, px, y + h - i % 3 + 1, pz, MAGMA_BLOCK);
        }
        // four basalt spires, each ending in a shroomlight
        for (int k = 0; k < 4; k++) {
            double a = k * Math.PI / 2 + Math.PI / 4;
            int tx = ringX(cx, 40, a), tz = ringZ(cz, 40, a);
            int sh = ceiling(w, y, 40) - 3;   // reaches almost to the dome
            spire(w, tx, y, tz, 4.5, sh, k, (dy, r, n) -> dy % 10 == 0 ? MAGMA_BLOCK : (dy + r) % 6 == 0 ? BLACKSTONE : BASALT);
            set(w, tx, y + sh + 1, tz, SHROOMLIGHT);
        }
        // eight braziers close to the middle
        for (int i = 0; i < 8; i++) {
            double a = i * Math.PI / 4;
            int px = ringX(cx, 11, a), pz = ringZ(cz, 11, a);
            fill(w, px, pz, 1, 3, y, POLISHED_BLACKSTONE_BRICKS);
            set(w, px, y + 4, pz, GILDED_BLACKSTONE);
            set(w, px, y + 5, pz, i % 2 == 0 ? MAGMA_BLOCK : SHROOMLIGHT);
        }
        // six wide, deep lava pools. The sides are floor blocks and the bed is blackstone, so the lava stays put.
        for (int i = 0; i < 6; i++) {
            double a = i * Math.PI / 3 + .5;
            int px = ringX(cx, 27, a), pz = ringZ(cz, 27, a);
            for (int x = -6; x <= 6; x++)
                for (int z = -6; z <= 6; z++) {
                    int q = x * x + z * z;
                    if (q <= 20) {
                        set(w, px + x, y, pz + z, LAVA);
                        set(w, px + x, y - 1, pz + z, LAVA);
                        set(w, px + x, y - 2, pz + z, BLACKSTONE);
                    } else if (q <= 30) {
                        set(w, px + x, y, pz + z, q % 3 == 0 ? MAGMA_BLOCK : POLISHED_BLACKSTONE_BRICKS);
                    }
                }
        }
    }

    // ----- Cosmos Eye: a floating end citadel with an inverted-cone island -----

    private static void cosmos(World w, int wx, int y, int wz, int x, int z) {
        int noise = noise(x, z, 97, 113, 17);
        double d = Math.hypot(x, z), ang = Math.atan2(z, x);
        // how many layers the island is thick here: deepest in the middle, a rugged point underneath
        int depth = Math.max(1, (int) (24 * Math.pow(1 - d / (R + 1), 1.25)) + 1 - noise % 3);
        Material top = noise < 7 ? END_STONE : noise < 10 ? END_STONE_BRICKS : noise < 12 ? OBSIDIAN : noise < 14 ? PURPUR_BLOCK : CRYING_OBSIDIAN;
        if (d > 7 && d < 47 && spoke(d, ang, 4) < 1.2) top = noise % 3 == 0 ? CRYING_OBSIDIAN : PURPUR_PILLAR;     // an eight pointed star
        if (Math.abs(d - 18) < 1 || Math.abs(d - 34) < .8) top = noise % 3 == 0 ? CRYING_OBSIDIAN : END_STONE_BRICKS;
        if (Math.abs(d - 7) < .8) top = CRYING_OBSIDIAN;
        if (d < 6.2) top = noise % 4 == 0 ? PURPUR_PILLAR : PURPUR_BLOCK;
        for (int dy = -26; dy <= 0; dy++)
            set(w, wx, y + dy, wz, dy <= -depth ? AIR : dy == 0 ? top : noise % 5 == 0 ? OBSIDIAN : dy < -depth + 3 && noise % 3 == 0 ? CRYING_OBSIDIAN : END_STONE);
        // a ring of obsidian battlements with tall spiked posts keeps people on the island
        boolean rim = d >= R - 3;
        boolean post = Math.abs(Math.sin(ang * 8)) > .93;
        int h = rim ? 3 + noise % 2 + (post ? 5 : 0) : 0;
        for (int dy = 1; dy <= 48; dy++) {
            Material m = AIR;
            if (dy <= h && !(dy == h && !post && (x + z) % 2 == 0)) m = dy % 5 == 0 ? CRYING_OBSIDIAN : noise % 3 == 0 ? CRYING_OBSIDIAN : OBSIDIAN;
            set(w, wx, y + dy, wz, m);
        }
        if (rim && post && d >= R - 1.5) set(w, wx, y + h + 1, wz, END_ROD);
    }

    private static void cosmosFeatures(World w, int cx, int y, int cz) {
        // eight tall obsidian spires, each with an amethyst crown and an end rod
        for (int i = 0; i < 8; i++) {
            double a = i * Math.PI / 4 + Math.PI / 8;
            int px = ringX(cx, 18, a), pz = ringZ(cz, 18, a);
            int h = 20 + (i * 7) % 13;
            pillar(w, px, y, pz, 1, h, i, (dy, x, n) -> dy % 6 == 0 ? PURPUR_PILLAR : (dy + x + n) % 5 == 0 ? CRYING_OBSIDIAN : OBSIDIAN);
            int cap = y + h - i % 3 + 1;
            blob(w, px, cap + 1, pz, 2, 1.6, 2, cap, AMETHYST_BLOCK);
            set(w, px, cap + 3, pz, END_ROD);
        }
        // sixteen smaller ones
        for (int i = 0; i < 16; i++) {
            double a = i * Math.PI / 8;
            int px = ringX(cx, 34, a), pz = ringZ(cz, 34, a);
            int h = 10 + (i * 7) % 12;
            pillar(w, px, y, pz, 1, h, i, (dy, x, n) -> (dy + x + n) % 5 == 0 ? CRYING_OBSIDIAN : OBSIDIAN);
            int cap = y + h - i % 3 + 1;
            set(w, px, cap, pz, AMETHYST_BLOCK);
            set(w, px, cap + 1, pz, END_ROD);
        }
        // four great obelisks with a floating crystal above each
        for (int k = 0; k < 4; k++) {
            double a = k * Math.PI / 2 + Math.PI / 4;
            int tx = ringX(cx, 40, a), tz = ringZ(cz, 40, a);
            spire(w, tx, y, tz, 4.5, 34, k, (dy, r, n) -> dy % 8 == 0 ? CRYING_OBSIDIAN : dy % 8 == 4 ? PURPUR_PILLAR : OBSIDIAN);
            blob(w, tx, y + 41, tz, 2.4, 3.4, 2.4, y + 36, AMETHYST_BLOCK);
            set(w, tx, y + 41, tz, SEA_LANTERN);
            set(w, tx, y + 45, tz, END_ROD);
        }
        // small islands floating high over the arena
        for (int i = 0; i < 10; i++) {
            double a = i * Math.PI / 5 + .3, r = 24 + (i * 7) % 18;
            int px = ringX(cx, r, a), pz = ringZ(cz, r, a), cy = y + 12 + (i * 5) % 14;
            double rad = 3 + i % 3;
            blob(w, px, cy, pz, rad, 1.6, rad, cy, END_STONE);
            blob(w, px, cy - 1, pz, rad - .6, 1.2, rad - .6, cy - 2, END_STONE_BRICKS);
            cone(w, px, cy - 2, pz, rad - 1, 5 + i % 4, OBSIDIAN);
            set(w, px, cy + 1, pz, i % 2 == 0 ? AMETHYST_BLOCK : CRYING_OBSIDIAN);
            set(w, px, cy + 2, pz, END_ROD);
        }
        // a halo of obsidian floating high over the middle
        for (int i = 0; i < 48; i++) {
            double a = i * Math.PI / 24;
            int px = ringX(cx, 13, a), pz = ringZ(cz, 13, a);
            set(w, px, y + 26, pz, i % 4 == 0 ? CRYING_OBSIDIAN : OBSIDIAN);
            if (i % 6 == 0) set(w, px, y + 27, pz, END_ROD);
        }
    }
}
