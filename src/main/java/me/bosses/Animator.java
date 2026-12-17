package me.bosses;

import org.bukkit.Location;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Plays the frames in anims.txt (boss clip frame part x y z qx qy qz qw) on a model. One frame is 3 ticks. */
final class Animator {
    private static final Map<String, List<List<float[]>>> CLIPS = load();

    private final Boss boss;
    private final List<Entity> parts;
    private final float scale;
    private String clip = "", once;
    private int frame, hold, movingFor;
    private Location last;

    Animator(Boss boss, List<Entity> parts, float scale) {
        this.boss = boss;
        this.parts = parts;
        this.scale = scale;
        // the stretched serpent reaches far behind its body, so widen the area in which it is still drawn
        if (boss == Boss.SERPENT) for (Entity e : parts) if (e instanceof Display d) d.setDisplayWidth(scale * 14);
    }

    /** Plays a clip once, for example an attack. */
    void play(String name) {
        once = name;
        clip = "";
    }

    void tick(int ticks, Location at) {
        if (ticks % 3 != 0) return;
        boolean moved = last != null && last.getWorld() == at.getWorld() && last.distanceSquared(at) > .02;
        last = at.clone();
        movingFor = moved ? 8 : Math.max(0, movingFor - 1);   // short stops do not break the walk
        if (hold > 0) { hold--; return; }

        String move = boss == Boss.SERPENT ? "slither" : "walk";
        String next = once != null ? once
                : movingFor > 0 && CLIPS.containsKey(boss.id() + " " + move) ? move : "idle";
        List<List<float[]>> frames = CLIPS.get(boss.id() + " " + next);
        if (frames == null) return;
        boolean changed = !next.equals(clip);
        if (changed) { frame = 0; clip = next; }
        // a change of loop is blended over a longer time, so the serpent uncoils instead of snapping
        boolean blend = changed && once == null;
        apply(frames.get(frame % frames.size()), blend ? 9 : 3);
        if (blend) hold = 2;
        frame++;
        if (once != null && frame >= frames.size()) once = null;
    }

    private void apply(List<float[]> pose, int duration) {
        for (float[] p : pose) {
            int index = (int) p[0];
            if (index >= parts.size() || !(parts.get(index) instanceof Display d) || !d.isValid()) continue;
            Vector3f size = new Vector3f(d.getTransformation().getScale());
            Quaternionf rot = new Quaternionf(p[4], p[5], p[6], p[7]);
            Vector3f position = new Vector3f(p[1], p[2], p[3]).mul(scale);
            // item models are centered, block models start at a corner
            if (!(d instanceof ItemDisplay)) position.sub(new Vector3f(size).mul(0.5f).rotate(rot));
            d.setInterpolationDelay(0);
            d.setInterpolationDuration(duration);
            d.setTransformation(new Transformation(position, rot, size, new Quaternionf()));
        }
    }

    private static Map<String, List<List<float[]>>> load() {
        Map<String, List<List<float[]>>> clips = new HashMap<>();
        try (InputStream in = Animator.class.getResourceAsStream("/anims.txt");
             BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            for (String line : r.lines().toList()) {
                String[] a = line.split(" ");
                List<List<float[]>> frames = clips.computeIfAbsent(a[0] + " " + a[1], k -> new ArrayList<>());
                int f = Integer.parseInt(a[2]);
                while (frames.size() <= f) frames.add(new ArrayList<>());
                float[] p = new float[8];
                for (int i = 0; i < 8; i++) p[i] = Float.parseFloat(a[i + 3]);
                frames.get(f).add(p);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return clips;
    }
}
