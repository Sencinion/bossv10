package me.bosses;

import net.kyori.adventure.bossbar.BossBar;
import org.bukkit.Material;
import org.bukkit.World;

import static org.bukkit.Material.*;

enum Boss {
    GOLEM("&#54F4A3&lM&#50EA95&lO&#4BDF87&lS&#47D578&lS&#42CA6A&lY &#3AB64E&lG&#35AB40&lO&#31A131&lL&#2C9623&lE&#288C15&lM",
          "Sword of Nature", 0x54F4A3, 0x288C15, BossBar.Color.GREEN, World.Environment.NORMAL, 5000, -7, -7,
          new Material[]{EMERALD_BLOCK, VINE, MOSSY_COBBLESTONE}, new int[]{4, 8, 4}),
    SERPENT("&#5FE2C5&lO&#5DDCC7&lC&#5BD6C9&lE&#58D0CB&lA&#56C9CC&lN &#52BDD0&lS&#4FB7D2&lE&#4DB1D4&lR&#4BABD6&lP&#49A4D7&lE&#469ED9&lN&#4498DB&lT",
          "Sword of the Ocean", 0x5FE2C5, 0x4498DB, BossBar.Color.BLUE, World.Environment.NORMAL, 5000, 7, -7,
          new Material[]{DIAMOND, WATER_BUCKET, BOOK}, new int[]{4, 1, 4}),
    DRAGON("&#E25F5F&lF&#DA5656&lI&#D24E4E&lR&#CA4545&lE &#BB3434&lD&#B32B2B&lR&#AB2222&lA&#A31919&lG&#9B1111&lO&#930808&lN",
          "Sword of the Hearth", 0xE25F5F, 0x930808, BossBar.Color.RED, World.Environment.NETHER, 2500, -7, 7,
          new Material[]{BLAZE_ROD, BLACKSTONE, LAVA_BUCKET}, new int[]{2, 8, 1}),
    COSMOS("&#9863E7&lC&#8858CD&lO&#784DB4&lS&#67429A&lM&#573781&lO&#472D67&lS &#261734&lE&#160C1B&lY&#060101&lE",
          "Sword of the Cosmos", 0x9863E7, 0x472D67, BossBar.Color.PURPLE, World.Environment.THE_END, 5000, 7, 7,
          new Material[]{NETHERITE_INGOT, COAL, ENDER_EYE}, new int[]{1, 32, 1});

    final String title, sword;
    final int from, to, radius, dx, dz;
    final BossBar.Color bar;
    final World.Environment env;
    final Material[] items;
    final int[] amounts;

    Boss(String title, String sword, int from, int to, BossBar.Color bar, World.Environment env,
         int radius, int dx, int dz, Material[] items, int[] amounts) {
        this.title = title; this.sword = sword; this.from = from; this.to = to; this.bar = bar;
        this.env = env; this.radius = radius; this.dx = dx; this.dz = dz;
        this.items = items; this.amounts = amounts;
    }

    String id() { return name().toLowerCase(); }

    /** The name of this boss's sword in config.yml (swords.<key>). */
    String swordKey() {
        return switch (this) { case GOLEM -> "nature"; case SERPENT -> "ocean"; case DRAGON -> "hearth"; case COSMOS -> "cosmos"; };
    }

    static Boss find(String s) {
        for (Boss b : values()) if (b.id().equalsIgnoreCase(s)) return b;
        return null;
    }
}
