package me.bosses;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Leaves;
import org.bukkit.block.data.type.Lantern;

import static org.bukkit.Material.*;

/**
 * The spawn temple: a round platform with a great domed rotunda, a colonnade, four gates and four beacon towers.
 * y is the floor layer; ox and oz are its center. The pedestals stay at (+-7, +-7) under the dome.
 */
final class Temple {
    /** The square around the temple that is saved and rebuilt; HEIGHT blocks up and BELOW blocks down from the floor layer. */
    static final int R = 22, HEIGHT = 40, BELOW = 5;
    /** Bumped whenever the design changes, so an older temple is removed and its land put back first. */
    static final int VERSION = 2;
    private static final double PLATFORM = 21.5, DOME = 15;
    private final World w;
    private final int ox, y, oz;

    private Temple(World w, int ox, int y, int oz) { this.w = w; this.ox = ox; this.y = y; this.oz = oz; }

    private void set(int x, int dy, int z, Material m) {
        BlockData d = m.createBlockData();
        if (d instanceof Leaves l) l.setPersistent(true);
        w.getBlockAt(ox + x, y + dy, oz + z).setBlockData(d, false);
    }

    private void hanging(int x, int dy, int z, Material m) {
        Lantern l = (Lantern) m.createBlockData();
        l.setHanging(true);
        w.getBlockAt(ox + x, y + dy, oz + z).setBlockData(l, false);
    }

    private void square(int cx, int cz, int r, int dy, Material m) {
        for (int x = -r; x <= r; x++)
            for (int z = -r; z <= r; z++) set(cx + x, dy, cz + z, m);
    }

    private void column(int x, int z, int from, int to, Material m) {
        for (int dy = from; dy <= to; dy++) set(x, dy, z, m);
    }

    /** Builds the temple centered on x = ox, z = oz, with y as the floor layer. */
    static void build(World w, int ox, int y, int oz) { new Temple(w, ox, y, oz).build(); }

    // ---------- the four realms ----------

    /** Which boss a spot belongs to: the pedestals are in the corners (-7,-7) golem, (7,-7) serpent, (-7,7) dragon, (7,7) cosmos. */
    private static Boss realm(int x, int z) {
        if (x < 0) return z < 0 ? Boss.GOLEM : Boss.DRAGON;
        return z < 0 ? Boss.SERPENT : Boss.COSMOS;
    }

    private static Material outer(Boss b) {
        return switch (b) {
            case GOLEM -> MOSS_BLOCK; case SERPENT -> DARK_PRISMARINE;
            case DRAGON -> POLISHED_BLACKSTONE_BRICKS; case COSMOS -> PURPUR_BLOCK; };
    }

    private static Material glow(Boss b) {
        return switch (b) {
            case GOLEM -> VERDANT_FROGLIGHT; case SERPENT -> SEA_LANTERN;
            case DRAGON -> SHROOMLIGHT; case COSMOS -> PEARLESCENT_FROGLIGHT; };
    }

    private static Material glass(Boss b) {
        return switch (b) {
            case GOLEM -> LIME_STAINED_GLASS; case SERPENT -> CYAN_STAINED_GLASS;
            case DRAGON -> RED_STAINED_GLASS; case COSMOS -> PURPLE_STAINED_GLASS; };
    }

    // ---------- build ----------

    private void build() {
        // clear everything above the floor in the whole square
        for (int x = -R; x <= R; x++)
            for (int z = -R; z <= R; z++)
                for (int dy = 1; dy < HEIGHT; dy++) set(x, dy, z, AIR);
        platform();
        plots();
        dome();
        nexus();
        colonnade();
        gates();
        towers();
        avenues();
    }

    private void platform() {
        for (int x = -R; x <= R; x++)
            for (int z = -R; z <= R; z++) {
                double d = Math.hypot(x, z);
                if (d > PLATFORM) continue;
                int noise = Math.floorMod(x * 31 + z * 17 + x * z, 11);
                // foundation, so the temple stands level even on uneven ground
                for (int dy = -BELOW; dy < 0; dy++)
                    set(x, dy, z, d > PLATFORM - 2 ? DEEPSLATE_BRICKS : noise < 3 ? COBBLED_DEEPSLATE : STONE_BRICKS);
                set(x, 0, z, floor(x, z, d, noise));
            }
    }

    private Material floor(int x, int z, double d, int noise) {
        int ax = Math.abs(x), az = Math.abs(z);
        Material m = noise < 2 ? MOSSY_STONE_BRICKS : noise == 2 ? CRACKED_STONE_BRICKS : STONE_BRICKS;
        if (Math.abs(d - 17) < .6 || Math.abs(d - 11.5) < .5) m = CHISELED_STONE_BRICKS;
        if (d >= PLATFORM - 3.5) m = POLISHED_DEEPSLATE;
        if (d >= PLATFORM - 1.5) m = DEEPSLATE_TILES;
        if ((ax <= 2 || az <= 2) && d > 6) {                                    // the four avenues to the gates
            m = ax == 0 || az == 0 ? CHISELED_STONE_BRICKS : ax == 2 || az == 2 ? POLISHED_DEEPSLATE : POLISHED_ANDESITE;
        }
        if (Math.abs(ax - az) <= 1 && ax >= 3 && ax <= 9) {                      // a path to each pedestal in its realm's colors
            Boss b = realm(x, z);
            m = (ax + az) % 4 == 0 ? glow(b) : outer(b);
        }
        if (d < 6) {                                                             // the medallion: four realms around a gold heart
            m = outer(realm(x, z));
            if (ax == 0 || az == 0 || d < 2.2) m = GOLD_BLOCK;
            if (Math.abs(d - 5) < .6) m = DEEPSLATE_TILES;
        }
        return m;
    }

    /** A themed plot under each pedestal. */
    private void plots() {
        for (Boss b : Boss.values()) {
            square(b.dx, b.dz, 2, 0, outer(b));
            for (int sx : new int[]{-2, 2}) for (int sz : new int[]{-2, 2}) set(b.dx + sx, 0, b.dz + sz, glow(b));
        }
    }

    /** The rotunda: a hollow stone dome with ribs, stained glass windows, four portals and a round opening at the top. */
    private void dome() {
        int n = (int) DOME + 1;
        for (int x = -n; x <= n; x++)
            for (int z = -n; z <= n; z++)
                for (int dy = 1; dy <= n; dy++) {
                    double r = Math.sqrt(x * x + dy * dy + z * z);
                    if (r < DOME - 1.0 || r > DOME + .6) continue;
                    int ax = Math.abs(x), az = Math.abs(z);
                    double hr = Math.hypot(x, z);
                    // portals on the four sides
                    if (ax <= 3 && az > 6 && dy <= (int) (Math.sqrt(16 - ax * ax) + 4)) continue;
                    if (az <= 3 && ax > 6 && dy <= (int) (Math.sqrt(16 - az * az) + 4)) continue;
                    boolean frame = (ax <= 4 && az > 6 && dy <= Math.sqrt(25 - ax * ax) + 4.5)
                            || (az <= 4 && ax > 6 && dy <= Math.sqrt(25 - az * az) + 4.5);
                    // the oculus
                    if (hr < 3.4 && dy >= 13) continue;
                    double eighth = Math.atan2(z, x) / (Math.PI / 4);               // ribs lie on whole numbers
                    double frac = eighth - Math.floor(eighth);
                    double toRib = Math.min(frac, 1 - frac) * (Math.PI / 4) * hr;
                    double toWindow = Math.abs(frac - .5) * (Math.PI / 4) * hr;
                    Boss b = realm(x, z);
                    Material m;
                    if (hr < 4.8 && dy >= 12) m = dy == 12 ? SEA_LANTERN : CHISELED_DEEPSLATE;
                    else if (frame) m = CHISELED_STONE_BRICKS;
                    else if (dy >= 6 && dy <= 11 && toWindow < 1.3 && Math.abs(dy - 8.5) <= 3 - toWindow && hr > 5) m = glass(b);
                    else if (toRib < 1.0 && hr > 4) m = dy % 5 == 0 ? SEA_LANTERN : CHISELED_DEEPSLATE;
                    else if (dy < 6) m = Math.floorMod(x * 7 + z * 3 + dy, 9) < 2 ? MOSSY_STONE_BRICKS : STONE_BRICKS;
                    else m = dy % 6 == 0 ? DEEPSLATE_BRICKS : dy < 11 ? POLISHED_DEEPSLATE : DEEPSLATE_TILES;
                    set(x, dy, z, m);
                }
    }

    /** The heart of the temple: stepped dais, an altar and a floating crystal. */
    private void nexus() {
        for (int x = -6; x <= 6; x++)
            for (int z = -6; z <= 6; z++) {
                double d = Math.hypot(x, z);
                if (d < 5.6) set(x, 1, z, POLISHED_DEEPSLATE);
                if (d < 3.8) set(x, 2, z, DEEPSLATE_TILES);
                if (d < 2.0) set(x, 3, z, CHISELED_DEEPSLATE);
            }
        set(0, 4, 0, LODESTONE);
        for (int x = -2; x <= 2; x++)
            for (int dy = 5; dy <= 9; dy++)
                for (int z = -2; z <= 2; z++)
                    if (Math.abs(x) + Math.abs(dy - 7) + Math.abs(z) <= 2) set(x, dy, z, AMETHYST_BLOCK);
        set(0, 7, 0, SEA_LANTERN);
        column(0, 0, 10, 13, END_ROD);
        // four lit pillars around the dais
        for (int sx : new int[]{-4, 4}) for (int sz : new int[]{-4, 4}) {
            column(sx, sz, 1, 9, POLISHED_DEEPSLATE);
            for (int dy = 1; dy <= 9; dy += 4) set(sx, dy, sz, CHISELED_DEEPSLATE);
            set(sx, 10, sz, glow(realm(sx, sz)));
        }
    }

    /** Sixteen columns in a ring, joined by an architrave. The gap by each gate is closed by the gate itself. */
    private void colonnade() {
        for (int k = 0; k < 24; k++) {
            double a = Math.toRadians(7.5 + 15 * k);
            int px = (int) Math.round(Math.cos(a) * 19), pz = (int) Math.round(Math.sin(a) * 19);
            if (Math.min(Math.abs(px), Math.abs(pz)) <= 6) continue;
            for (int x = -1; x <= 2; x++) for (int z = -1; z <= 2; z++) {
                set(px + x, 1, pz + z, DEEPSLATE_BRICKS);
                set(px + x, 2, pz + z, CHISELED_STONE_BRICKS);
                set(px + x, 12, pz + z, DEEPSLATE_TILES);
            }
            for (int dy = 3; dy <= 11; dy++)
                for (int x = 0; x <= 1; x++) for (int z = 0; z <= 1; z++)
                    set(px + x, dy, pz + z, dy % 4 == 3 ? CHISELED_STONE_BRICKS : STONE_BRICKS);
            // the realm's lantern hangs between this column and the next
            double mid = a + Math.toRadians(7.5);
            int lx = (int) Math.round(Math.cos(mid) * 18.5), lz = (int) Math.round(Math.sin(mid) * 18.5);
            if (Math.min(Math.abs(lx), Math.abs(lz)) > 5) hanging(lx, 12, lz, k % 2 == 0 ? LANTERN : SOUL_LANTERN);
        }
        for (int x = -R; x <= R; x++)
            for (int z = -R; z <= R; z++) {
                double d = Math.hypot(x, z);
                if (d < 17.6 || d > 20.9 || Math.min(Math.abs(x), Math.abs(z)) <= 5) continue;
                set(x, 13, z, d > 18.4 && d < 20.1 ? STONE_BRICKS : DEEPSLATE_BRICKS);
                if (d > 17.9 && d < 20.6) set(x, 14, z, DEEPSLATE_TILE_SLAB);
            }
        // a hedge along the outer edge between the gates
        for (int x = -R; x <= R; x++)
            for (int z = -R; z <= R; z++) {
                double d = Math.hypot(x, z);
                if (d < 20.9 || d > 21.7 || Math.min(Math.abs(x), Math.abs(z)) <= 5) continue;
                boolean flower = Math.floorMod(x * 5 + z * 3, 4) == 0;
                set(x, 1, z, flower ? FLOWERING_AZALEA_LEAVES : AZALEA_LEAVES);
                if (Math.floorMod(x + z * 2, 5) == 0) set(x, 2, z, flower ? FLOWERING_AZALEA_LEAVES : AZALEA_LEAVES);
            }
    }

    /** Four gates, one on each side, at the ends of the avenues. */
    private void gates() {
        for (int side : new int[]{-1, 1}) {
            for (int axis = 0; axis < 2; axis++) {
                for (int deep = 0; deep < 2; deep++) {
                    int g = side * (20 + deep);
                    for (int p : new int[]{-5, -4, 4, 5}) {
                        for (int dy = 1; dy <= 12; dy++) {
                            Material m = dy == 1 || dy == 12 || dy == 6 ? CHISELED_STONE_BRICKS : dy % 3 == 0 ? MOSSY_STONE_BRICKS : STONE_BRICKS;
                            put(axis, p, g, dy, m);
                        }
                    }
                    for (int p = -3; p <= 3; p++) {          // the arch narrows towards the top
                        if (Math.abs(p) >= 3) put(axis, p, g, 11, DEEPSLATE_BRICKS);
                        if (Math.abs(p) >= 2) put(axis, p, g, 12, DEEPSLATE_BRICKS);
                    }
                    for (int p = -5; p <= 5; p++) put(axis, p, g, 13, STONE_BRICKS);
                    for (int p = -6; p <= 6; p++) put(axis, p, g, 14, DEEPSLATE_TILE_SLAB);
                    for (int p = -2; p <= 2; p++) put(axis, p, g, 15, deep == 0 ? DEEPSLATE_TILES : DEEPSLATE_TILE_SLAB);
                }
                int g = side * 20;
                if (axis == 0) { hanging(0, 12, g, SOUL_LANTERN); set(0, 16, g, SEA_LANTERN); }
                else { hanging(g, 12, 0, SOUL_LANTERN); set(g, 16, 0, SEA_LANTERN); }
            }
        }
    }

    /** Places a gate block: axis 0 is a gate on the z sides (p runs along x), axis 1 on the x sides. */
    private void put(int axis, int p, int g, int dy, Material m) {
        if (axis == 0) set(p, dy, g, m);
        else set(g, dy, p, m);
    }

    /** Four beacon towers, each lit in the color of its realm. */
    private void towers() {
        for (int sx : new int[]{-15, 15}) for (int sz : new int[]{-15, 15}) {
            Boss b = realm(sx, sz);
            square(sx, sz, 2, 1, DEEPSLATE_BRICKS);
            square(sx, sz, 2, 2, CHISELED_STONE_BRICKS);
            for (int dy = 3; dy <= 22; dy++)
                square(sx, sz, 1, dy, dy % 5 == 0 ? CHISELED_STONE_BRICKS : dy % 7 == 0 ? MOSSY_STONE_BRICKS : STONE_BRICKS);
            for (int cx : new int[]{-2, 2}) for (int cz : new int[]{-2, 2}) {
                column(sx + cx, sz + cz, 3, 12, STRIPPED_DARK_OAK_LOG);
                set(sx + cx, 13, sz + cz, outer(b));
            }
            for (int dy = 8; dy <= 20; dy += 6) {                       // glass slits
                set(sx + 1, dy, sz, glass(b));
                set(sx - 1, dy, sz, glass(b));
                set(sx, dy, sz + 1, glass(b));
                set(sx, dy, sz - 1, glass(b));
            }
            square(sx, sz, 2, 23, DEEPSLATE_TILES);
            for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++)
                if ((Math.abs(x) == 2 || Math.abs(z) == 2) && (x + z) % 2 == 0) set(sx + x, 24, sz + z, DEEPSLATE_BRICKS);
            set(sx, 24, sz, outer(b));
            set(sx, 25, sz, glow(b));
            column(sx, sz, 26, 29, END_ROD);
        }
    }

    /** Lamp posts along the four avenues. */
    private void avenues() {
        for (int t : new int[]{9, 13, 17}) {
            for (int side : new int[]{-1, 1}) for (int s : new int[]{-3, 3}) {
                lamp(s, side * t);
                lamp(side * t, s);
            }
        }
    }

    private void lamp(int x, int z) {
        column(x, z, 1, 2, DEEPSLATE_BRICK_WALL);
        set(x, 3, z, LANTERN);
    }
}
