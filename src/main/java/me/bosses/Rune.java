package me.bosses;

import java.util.Locale;

/** The five runes. Settings, names and lore live in runes.yml. */
enum Rune {
    STRENGTH, RANGE, MAGIC, STUN, EQUESTRIAN;

    String id() { return name().toLowerCase(Locale.ROOT); }

    /** The item model in the resource pack (assets/bosses/items/rune_<id>.json). */
    String model() { return "rune_" + id(); }

    static Rune find(String s) {
        if (s == null) return null;
        for (Rune r : values()) if (r.id().equalsIgnoreCase(s.trim())) return r;
        return null;
    }
}
