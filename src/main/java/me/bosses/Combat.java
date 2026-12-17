package me.bosses;

import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.util.Vector;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Shared player-side effects of boss attacks: launches with a special landing, and stuns. */
final class Combat implements Listener {
    enum Land {
        /** Fall damage as if landing on a stalagmite: double the normal fall damage, plus 1 heart (see config.yml). */
        DRIPSTONE,
        /** A fixed amount of damage no matter how far you fell. */
        FIXED
    }

    private record Launch(Land kind, double fixed, int stun, long until) { }

    /** A stun that starts at from and ends at until (milliseconds). */
    private record Stun(long from, long until) { }

    private final BossPlugin plugin;
    private final Map<UUID, Launch> launches = new HashMap<>();
    private final Map<UUID, Stun> stunned = new HashMap<>();

    Combat(BossPlugin plugin) { this.plugin = plugin; }

    /** Throws a player straight up. Landing is handled in onFall. */
    void launch(Player p, double vy, Land kind, double fixedDamage, int stunTicks) {
        p.setVelocity(new Vector(0, vy, 0));
        launches.put(p.getUniqueId(), new Launch(kind, fixedDamage, stunTicks, System.currentTimeMillis() + 15_000));
    }

    /**
     * A stunned player cannot walk or jump. The stun starts after delayTicks so that a launch can leave the ground first.
     */
    void stun(Player p, int ticks, int delayTicks) {
        long now = System.currentTimeMillis();
        stunned.put(p.getUniqueId(), new Stun(now + delayTicks * 50L, now + (delayTicks + ticks) * 50L));
        p.sendActionBar(Component.text("Stunned!"));
    }

    @EventHandler(ignoreCancelled = true) public void onFall(EntityDamageEvent e) {
        if (e.getCause() != EntityDamageEvent.DamageCause.FALL || !(e.getEntity() instanceof Player p)) return;
        Launch l = launches.remove(p.getUniqueId());
        if (l == null || l.until() < System.currentTimeMillis()) return;
        double fall = p.getFallDistance();
        double multiplier = plugin.getConfig().getDouble("serpent.damage.slam-fall-multiplier", 2);
        double bonus = plugin.getConfig().getDouble("serpent.damage.slam-fall-bonus", 2);
        e.setDamage(l.kind() == Land.DRIPSTONE ? multiplier * Math.max(0, fall - 3) + bonus : l.fixed());
        if (l.stun() > 0) stun(p, l.stun(), 0);
    }

    /** A stunned player cannot walk or jump. */
    @EventHandler public void onMove(PlayerMoveEvent e) {
        Stun s = stunned.get(e.getPlayer().getUniqueId());
        if (s == null) return;
        long now = System.currentTimeMillis();
        if (s.until() < now) { stunned.remove(e.getPlayer().getUniqueId()); return; }
        if (now < s.from()) return;
        Location from = e.getFrom(), to = e.getTo();
        if (to == null) return;
        double y = to.getY() > from.getY() && e.getPlayer().isOnGround() ? from.getY() : to.getY();
        e.setTo(new Location(to.getWorld(), from.getX(), y, from.getZ(), to.getYaw(), to.getPitch()));
    }
}
