package me.bosses;

import org.bukkit.Location;
import org.bukkit.entity.Player;

/** What /boss and the summoning menu need from a boss fight. */
interface Fight {
    boolean busy();
    void startInArena(Player by);
    void spawn(Location at);
    void stop();
}
