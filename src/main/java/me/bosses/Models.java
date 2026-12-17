package me.bosses;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.Particle;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/** Builds models from models.txt: boss material center(x y z) size(w h d) yaw pitch roll glow. +Z is the front. */
final class Models {
    /** true: custom item models from the resource pack players install themselves; false: vanilla blocks (models.textured in config.yml) */
    static boolean textured;

    static List<Entity> spawn(Boss boss, Location at, float s, Consumer<Entity> tag) {
        List<Entity> parts = new ArrayList<>();
        try (InputStream in = Models.class.getResourceAsStream("/models.txt");
             BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            for (String line : r.lines().toList()) {
                String[] a = line.split(" ");
                if (!a[0].equals(boss.id())) continue;
                float[] n = new float[9];
                for (int i = 0; i < 9; i++) n[i] = Float.parseFloat(a[i + 2]);
                Material material = Material.valueOf(a[1]);
                Quaternionf rot = new Quaternionf().rotationYXZ((float) Math.toRadians(n[6]),
                        (float) Math.toRadians(n[7]), (float) Math.toRadians(n[8]));
                Vector3f size = new Vector3f(n[3], n[4], n[5]).mul(s);
                // the block's origin is its corner, so step back half a size from the center
                Vector3f corner = new Vector3f(n[0], n[1], n[2]).mul(s)
                        .sub(new Vector3f(size).mul(0.5f).rotate(rot));
                boolean glow = a[11].equals("1");
                Consumer<Display> style = e -> {
                    e.setDisplayWidth(s * 4);
                    e.setDisplayHeight(s * 3);
                    if (glow) e.setBrightness(new Display.Brightness(15, 15));
                    tag.accept(e);
                };
                if (textured) {
                    // item models are centered on the entity, block models start at a corner
                    Vector3f center = new Vector3f(n[0], n[1], n[2]).mul(s);
                    ItemStack item = new ItemStack(Material.PAPER);
                    ItemMeta meta = item.getItemMeta();
                    meta.setItemModel(new NamespacedKey("bosses", "boss_" + material.name().toLowerCase(Locale.ROOT)));
                    item.setItemMeta(meta);
                    parts.add(at.getWorld().spawn(at, ItemDisplay.class, e -> {
                        e.setItemStack(item);
                        e.setTransformation(new Transformation(center, rot, size, new Quaternionf()));
                        style.accept(e);
                    }));
                } else {
                    parts.add(at.getWorld().spawn(at, BlockDisplay.class, e -> {
                        e.setBlock(material.createBlockData());
                        e.setTransformation(new Transformation(corner, rot, size, new Quaternionf()));
                        style.accept(e);
                    }));
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Could not read models.txt", ex);
        }
        return parts;
    }

    /** Particle aura around a full-size boss. */
    static void aura(Boss boss, Location at, double s) {
        Particle[] p = switch (boss) {
            case GOLEM -> new Particle[]{Particle.HAPPY_VILLAGER, Particle.SPORE_BLOSSOM_AIR};
            case SERPENT -> new Particle[]{Particle.NAUTILUS, Particle.END_ROD};
            case DRAGON -> new Particle[]{Particle.FLAME, Particle.LAVA};
            case COSMOS -> new Particle[]{Particle.REVERSE_PORTAL, Particle.END_ROD};
        };
        Location mid = at.clone().add(0, s * 0.9, 0);
        for (Particle particle : p) {
            at.getWorld().spawnParticle(particle, mid, 14, s * 0.55, s * 0.55, s * 0.55, 0.02);
        }
    }
}
