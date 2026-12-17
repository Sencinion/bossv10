package me.bosses;

/** The five starter races. Each one is represented by a charm item. */
enum Race {
    VILLAGER("Villager", 0xB07A52),
    SPIDER("Spider", 0x7A6A62),
    GIRAFFE("Giraffe", 0xE8B04A),
    ENDERMAN("Enderman", 0x9B4DCA),
    BLAZE("Blaze", 0xF8A21A),
    ANGELIC("Angelic", 0xF5E6A3);

    final String display;
    final int color;

    Race(String display, int color) { this.display = display; this.color = color; }

    String id() { return name().toLowerCase(); }

    /** "&#RRGGBB" for this race's theme color. */
    String hex() { return String.format("&#%06X", color); }

    static Race find(String s) {
        if (s == null) return null;
        for (Race r : values()) if (r.id().equalsIgnoreCase(s)) return r;
        return null;
    }
}
