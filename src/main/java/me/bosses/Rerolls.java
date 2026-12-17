package me.bosses;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.*;
import org.bukkit.entity.Display;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.*;

/**
 * Using a Race Reroll or a Rune Reroll opens a menu: reroll your race, or one of the runes in your inventory.
 * The result is decided with the chances from config.yml (races) and runes.yml (runes), and every possible result
 * then spins around you like a sideways slot machine until it stops on the winner.
 */
final class Rerolls implements Listener {
    private static final int RACE_SLOT = 10;

    private static final class Menu implements InventoryHolder {
        Inventory inv;
        final Map<Integer, Rune> runeAt = new HashMap<>();
        @Override public Inventory getInventory() { return inv; }
    }

    private final BossPlugin plugin;
    private final Map<UUID, Roll> rolls = new HashMap<>();

    Rerolls(BossPlugin plugin) { this.plugin = plugin; }

    private Races races() { return plugin.races(); }

    private RuneModule runes() { return plugin.runes(); }

    boolean rolling(Player p) { return rolls.containsKey(p.getUniqueId()); }

    void shutdown() { for (Roll r : new ArrayList<>(rolls.values())) r.finish(); }

    @EventHandler public void onQuit(PlayerQuitEvent e) {
        Roll r = rolls.get(e.getPlayer().getUniqueId());
        if (r != null) r.finish();      // the result was already given when the roll started
    }

    // ================================================================ the menu

    private static String percent(double part, double total) {
        double v = total <= 0 ? 0 : part / total * 100;
        return v == Math.rint(v) ? String.valueOf((long) v) : String.format(Locale.ROOT, "%.1f", v);
    }

    private ItemStack icon(String model, String name, List<String> lore, boolean glint) {
        ItemStack item = new ItemStack(Material.PAPER);
        ItemMeta m = item.getItemMeta();
        m.displayName(BossPlugin.text(name));
        List<Component> l = new ArrayList<>();
        for (String s : lore) l.add(BossPlugin.text(s));
        m.lore(l);
        m.setItemModel(new NamespacedKey("bosses", model));
        if (glint) m.setEnchantmentGlintOverride(true);
        item.setItemMeta(m);
        return item;
    }

    void openMenu(Player p) {
        if (rolling(p)) { p.sendActionBar(BossPlugin.text("&cYou are already rolling!")); return; }
        Menu menu = new Menu();
        menu.inv = Bukkit.createInventory(menu, 27, BossPlugin.text("&8&lChoose a Reroll"));
        ItemStack pane = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta pm = pane.getItemMeta();
        pm.displayName(Component.empty());
        pane.setItemMeta(pm);
        for (int i = 0; i < 27; i++) menu.inv.setItem(i, pane);

        // race
        Race cur = races().raceOf(p);
        boolean same = plugin.getConfig().getBoolean("charms.reroll-allow-same", false);
        double total = 0;
        for (Race r : Race.values()) if (same || r != cur) total += races().weight(r);
        List<String> lore = new ArrayList<>();
        lore.add("&7Current race: " + (cur == null ? "&fnone" : cur.hex() + cur.display));
        lore.add("");
        for (Race r : Race.values()) {
            if (!same && r == cur) continue;
            lore.add(r.hex() + r.display + " &7" + percent(races().weight(r), total) + "%");
        }
        lore.add("");
        lore.add("&eClick to spin for a new race.");
        menu.inv.setItem(RACE_SLOT, icon("race_reroll", "&#F5C542&lReroll Race", lore, true));

        // runes in the inventory, one button for each kind
        EnumMap<Rune, Integer> have = new EnumMap<>(Rune.class);
        for (ItemStack it : p.getInventory().getContents()) {
            Rune r = runes().runeOf(it);
            if (r != null) have.merge(r, it.getAmount(), Integer::sum);
        }
        boolean sameRune = runes().cfg.getBoolean("reroll.allow-same", false);
        int slot = 13;
        for (Map.Entry<Rune, Integer> en : have.entrySet()) {
            Rune r = en.getKey();
            double rt = 0;
            for (Rune o : Rune.values()) if (sameRune || o != r) rt += runes().weight(o);
            List<String> rl = new ArrayList<>();
            rl.add("&7You have &f" + en.getValue());
            rl.add("");
            for (Rune o : Rune.values()) {
                if (!sameRune && o == r) continue;
                rl.add(runes().legacyName(o) + " &7" + percent(runes().weight(o), rt) + "%");
            }
            rl.add("");
            rl.add("&eClick to spin this rune into a new one.");
            menu.inv.setItem(slot, icon(r.model(), runes().legacyName(r), rl, true));
            menu.runeAt.put(slot++, r);
        }
        if (have.isEmpty())
            menu.inv.setItem(15, icon("rune_reroll", "&cNo runes", List.of("&7You have no runes in your inventory.", "&7Pick one up to reroll it."), false));
        p.openInventory(menu.inv);
    }

    @EventHandler public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Menu menu)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p) || e.getClickedInventory() == null
                || !e.getClickedInventory().equals(e.getView().getTopInventory())) return;
        int slot = e.getSlot();
        if (slot == RACE_SLOT) Bukkit.getScheduler().runTask(plugin, () -> { p.closeInventory(); chooseRace(p); });
        else if (menu.runeAt.containsKey(slot)) {
            Rune r = menu.runeAt.get(slot);
            Bukkit.getScheduler().runTask(plugin, () -> { p.closeInventory(); chooseRune(p, r); });
        }
    }

    @EventHandler public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Menu) e.setCancelled(true);
    }

    // ================================================================ rolling

    private boolean anyReroll(ItemStack it) { return races().isReroll(it) || runes().isReroll(it); }

    /** Uses up one reroll item (the one in your hand first). */
    private boolean takeReroll(Player p) {
        PlayerInventory inv = p.getInventory();
        ItemStack hand = inv.getItemInMainHand();
        if (anyReroll(hand)) { hand.setAmount(hand.getAmount() - 1); return true; }
        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack it = inv.getItem(i);
            if (!anyReroll(it)) continue;
            it.setAmount(it.getAmount() - 1);
            return true;
        }
        return false;
    }

    private void chooseRace(Player p) {
        if (!p.isOnline() || rolling(p)) return;
        if (!takeReroll(p)) { p.sendActionBar(BossPlugin.text("&cYou have no reroll left.")); return; }
        Race result = races().rollRace(p);
        races().setRace(p, result, false);     // decided and applied now; the spin only reveals it
        spinRace(p, result);
    }

    private void chooseRune(Player p, Rune old) {
        if (!p.isOnline() || rolling(p)) return;
        PlayerInventory inv = p.getInventory();
        int at = -1;
        for (int i = 0; i < inv.getSize() && at < 0; i++) if (runes().runeOf(inv.getItem(i)) == old) at = i;
        if (at < 0) { p.sendActionBar(BossPlugin.text("&cYou no longer have that rune.")); return; }
        if (!takeReroll(p)) { p.sendActionBar(BossPlugin.text("&cYou have no reroll left.")); return; }
        ItemStack rune = inv.getItem(at);
        rune.setAmount(rune.getAmount() - 1);
        Rune result = runes().reroll(old);
        inv.addItem(runes().runeItem(result)).values().forEach(left -> p.getWorld().dropItem(p.getLocation(), left));
        spinRune(p, result);
    }

    /** Spins every race around the player and stops on the result. The race itself is already set. */
    void spinRace(Player p, Race result) {
        List<ItemStack> icons = new ArrayList<>();
        for (Race r : Race.values()) icons.add(races().charm(r, false));
        start(p, icons, result.ordinal(), BossPlugin.text(result.hex() + "&l" + result.display), () -> races().announceRace(p, result));
    }

    /** Spins every rune around the player and stops on the result. The rune is already in the inventory. */
    void spinRune(Player p, Rune result) {
        List<ItemStack> icons = new ArrayList<>();
        for (Rune r : Rune.values()) icons.add(runes().runeItem(r));
        start(p, icons, result.ordinal(), runes().runeName(result), () -> runes().rerollFx(p, result));
    }

    private void start(Player p, List<ItemStack> icons, int winner, Component name, Runnable reveal) {
        Roll old = rolls.get(p.getUniqueId());
        if (old != null) old.finish();
        Roll roll = new Roll(p, icons, winner, name, reveal);
        rolls.put(p.getUniqueId(), roll);
        roll.runTaskTimer(plugin, 0L, 1L);
    }

    private final class Roll extends BukkitRunnable {
        final Player p;
        final List<ItemDisplay> items = new ArrayList<>();
        final int n, winner, spin, hold = 24;
        final double finalAngle, radius;
        final Component name;
        final Runnable reveal;
        int t, lastFront = -1;
        boolean held, done;

        Roll(Player p, List<ItemStack> icons, int winner, Component name, Runnable reveal) {
            this.p = p;
            this.n = icons.size();
            this.winner = winner;
            this.name = name;
            this.reveal = reveal;
            this.spin = Math.max(20, (int) (plugin.getConfig().getDouble("rerolls.spin-seconds", 3) * 20));
            this.radius = plugin.getConfig().getDouble("rerolls.radius", 1.7);
            double turns = plugin.getConfig().getDouble("rerolls.turns", 3);
            // item i sits at angle i * 2pi / n + A, and the winner must end up at angle 0, straight in front of you
            this.finalAngle = Math.PI * 2 * turns + ((n - winner) % n) * Math.PI * 2 / n;
            Location c = center();
            for (ItemStack icon : icons) items.add(spawn(c, icon));
            p.playSound(p.getLocation(), Sound.BLOCK_BEACON_ACTIVATE, .8f, 1.6f);
        }

        Location center() { return p.getLocation().add(0, 1.35, 0); }

        ItemDisplay spawn(Location at, ItemStack icon) {
            return at.getWorld().spawn(at, ItemDisplay.class, d -> {
                d.setItemStack(icon);
                d.setBillboard(Display.Billboard.CENTER);
                d.setBrightness(new Display.Brightness(15, 15));
                d.setTeleportDuration(1);
                d.setInterpolationDuration(1);
                d.setPersistent(false);
                d.setViewRange(.8f);
                d.setTransformation(scale(.5f));
            });
        }

        Transformation scale(float s) {
            return new Transformation(new Vector3f(), new Quaternionf(), new Vector3f(s, s, s), new Quaternionf());
        }

        void finish() {
            if (done) return;
            done = true;
            items.forEach(d -> { if (d.isValid()) d.remove(); });
            rolls.remove(p.getUniqueId(), this);
            cancel();
        }

        @Override public void run() {
            t++;
            if (!p.isOnline() || p.isDead()) { finish(); return; }
            Location c = center();
            double yaw = Math.toRadians(c.getYaw());
            Vector front = new Vector(-Math.sin(yaw), 0, Math.cos(yaw)), side = new Vector(Math.cos(yaw), 0, Math.sin(yaw));
            if (t <= spin) {
                double x = (double) t / spin, ease = 1 - Math.pow(1 - x, 3);   // fast at first, slower and slower
                double angle = finalAngle * ease;
                int closest = -1;
                double best = 9;
                for (int i = 0; i < n; i++) {
                    double phi = i * Math.PI * 2 / n + angle;
                    Location at = c.clone().add(front.clone().multiply(Math.cos(phi) * radius)).add(side.clone().multiply(Math.sin(phi) * radius));
                    ItemDisplay d = items.get(i);
                    d.teleport(at);
                    float s = (float) (.42 + .22 * (Math.cos(phi) + 1) / 2);    // the ones in front are bigger
                    d.setInterpolationDelay(0);
                    d.setTransformation(scale(s));
                    double off = Math.abs(Math.atan2(Math.sin(phi), Math.cos(phi)));
                    if (off < best) { best = off; closest = i; }
                }
                if (closest != lastFront) {
                    lastFront = closest;
                    p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_HAT, .6f, (float) (.9 + ease * .9));
                }
            } else {
                if (!held) {
                    held = true;
                    for (int i = 0; i < n; i++) if (i != winner) { items.get(i).remove(); }
                    p.playSound(p.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 1.4f, 1.3f);
                    p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, .8f, 1.5f);
                    p.showTitle(Title.title(name, Component.empty(),
                            Title.Times.times(java.time.Duration.ZERO, java.time.Duration.ofMillis(1500), java.time.Duration.ofMillis(400))));
                }
                ItemDisplay w = items.get(winner);
                if (w.isValid()) {
                    w.teleport(c.clone().add(front.clone().multiply(radius * .75)));
                    w.setInterpolationDelay(0);
                    w.setTransformation(scale((float) (.85 + Math.sin(t * .5) * .05)));
                    if (t % 3 == 0) p.getWorld().spawnParticle(Particle.END_ROD, w.getLocation(), 2, .2, .2, .2, .02);
                }
                if (t >= spin + hold) {
                    reveal.run();
                    p.getWorld().spawnParticle(Particle.TOTEM_OF_UNDYING, p.getLocation().add(0, 1, 0), 40, .4, .8, .4, .3);
                    finish();
                }
            }
        }
    }
}
