package me.bosses;

import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.Block;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.EquipmentSlotGroup;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.*;

/**
 * The four boss swords. Each has a passive that works while the sword is in your main hand and a right-click
 * ability on a cooldown (shown on the action bar):
 * Nature: vine grapple, no fall damage. Ocean: water spout that launches and stuns, water breathing.
 * Hearth: large fireball, regeneration circle. Cosmos: ghost form, absorbs mobs into the sword.
 */
final class Abilities implements Listener {
    /** State of a player in ghost form, to put things back the way they were. */
    private record Ghost(long until, boolean hadFlight, boolean wasFlying, boolean wasInvulnerable) { }

    private final BossPlugin plugin;
    private final Combat combat;
    private final Map<UUID, EnumMap<Boss, Long>> cooldown = new HashMap<>();
    private final Set<UUID> cooling = new HashSet<>();
    private final Map<UUID, Ghost> ghosts = new HashMap<>();
    private final Set<UUID> stunnedMobs = new HashSet<>();
    private final NamespacedKey bonus, absType, absName, absHp, absCur, absBaby, absCname;
    private int tick;

    Abilities(BossPlugin plugin, Combat combat) {
        this.plugin = plugin;
        this.combat = combat;
        bonus = new NamespacedKey(plugin, "cosmos_bonus");
        absType = new NamespacedKey(plugin, "abs_type");
        absName = new NamespacedKey(plugin, "abs_name");
        absHp = new NamespacedKey(plugin, "abs_hp");
        absCur = new NamespacedKey(plugin, "abs_cur");
        absBaby = new NamespacedKey(plugin, "abs_baby");
        absCname = new NamespacedKey(plugin, "abs_cname");
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 2L, 2L);
    }

    /** Called when the plugin turns off: nobody stays a ghost. */
    void shutdown() {
        for (UUID id : new ArrayList<>(ghosts.keySet())) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) endGhost(p);
        }
        for (Player p : Bukkit.getOnlinePlayers()) applyBonus(p, 0);
    }

    // ---------- config helpers ----------

    private double cfg(Boss b, String key, double fallback) {
        return plugin.getConfig().getDouble("swords." + b.swordKey() + "." + key, fallback);
    }

    private double cooldownSeconds(Boss b) { return cfg(b, "cooldown", b == Boss.COSMOS ? 30 : 10); }

    private Boss held(Player p) {
        ItemStack item = p.getInventory().getItemInMainHand();
        for (Boss b : Boss.values()) if (plugin.isSwordOf(item, b)) return b;
        return null;
    }

    // ---------- cooldown and action bar ----------

    private long cooldownLeft(Player p, Boss b, long now) {
        EnumMap<Boss, Long> map = cooldown.get(p.getUniqueId());
        Long ready = map == null ? null : map.get(b);
        return ready == null ? 0 : Math.max(0, ready - now);
    }

    private void startCooldown(Player p, Boss b) {
        cooldown.computeIfAbsent(p.getUniqueId(), k -> new EnumMap<>(Boss.class))
                .put(b, System.currentTimeMillis() + (long) (cooldownSeconds(b) * 1000));
    }

    private static long seconds(long millis) { return (millis + 999) / 1000; }

    private void bar(Player p, Boss b, String text) {
        p.sendActionBar(BossPlugin.gradient(text, b.from, b.to));
    }

    private void actionBar(Player p, Boss b, long now) {
        Ghost g = ghosts.get(p.getUniqueId());
        if (b == Boss.COSMOS && g != null) { bar(p, b, "Ghost form! " + seconds(g.until() - now) + "s"); return; }
        long left = cooldownLeft(p, b, now);
        if (left > 0) {
            bar(p, b, "Ability on cooldown! " + seconds(left) + "s");
            cooling.add(p.getUniqueId());
        } else if (cooling.remove(p.getUniqueId())) {
            bar(p, b, "Ability ready!");
        }
    }

    // ---------- passives ----------

    private void tick() {
        tick += 2;
        long now = System.currentTimeMillis();
        for (Player p : Bukkit.getOnlinePlayers()) {
            Ghost g = ghosts.get(p.getUniqueId());
            if (g != null && now >= g.until()) endGhost(p);
            Boss b = held(p);
            if (b != Boss.COSMOS) applyBonus(p, 0);
            if (b == null) { cooling.remove(p.getUniqueId()); continue; }
            if (tick % 10 == 0) {
                switch (b) {
                    case SERPENT -> p.addPotionEffect(new PotionEffect(PotionEffectType.WATER_BREATHING, 40, 0, true, false, false));
                    case DRAGON -> hearthlight(p);
                    case COSMOS -> applyBonus(p, absorbBonus(p.getInventory().getItemInMainHand()));
                    default -> { }
                }
            }
            if (tick % 4 == 0) actionBar(p, b, now);
        }
    }

    /** Sword of the Hearth: other players inside the circle regenerate, and the circle is drawn with hearts. */
    private void hearthlight(Player p) {
        double r = cfg(Boss.DRAGON, "radius", 5);
        int amp = Math.max(0, (int) cfg(Boss.DRAGON, "regen-level", 1) - 1);
        boolean self = plugin.getConfig().getBoolean("swords.hearth.heal-self", false);
        Location c = p.getLocation();
        for (int i = 0; i < 28; i++) {
            double a = Math.PI * 2 * i / 28;
            p.getWorld().spawnParticle(Particle.HEART, c.getX() + Math.cos(a) * r, c.getY() + .2, c.getZ() + Math.sin(a) * r,
                    1, 0, 0, 0, 0);
        }
        for (Player o : p.getWorld().getPlayers()) {
            if (o.isDead() || o.getGameMode() == GameMode.SPECTATOR || (o == p && !self)) continue;
            Location l = o.getLocation();
            if (Math.hypot(l.getX() - c.getX(), l.getZ() - c.getZ()) > r || Math.abs(l.getY() - c.getY()) > 4) continue;
            o.addPotionEffect(new PotionEffect(PotionEffectType.REGENERATION, 50, amp, true, true, true));
        }
    }

    /** Sword of Nature: no fall damage while it is in your main hand. */
    @EventHandler(ignoreCancelled = true) public void onFall(EntityDamageEvent e) {
        if (e.getCause() == EntityDamageEvent.DamageCause.FALL && e.getEntity() instanceof Player p
                && plugin.isSwordOf(p.getInventory().getItemInMainHand(), Boss.GOLEM)) e.setCancelled(true);
    }

    // ---------- right click ----------

    @EventHandler public void onUse(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND || !e.getAction().isRightClick()) return;
        Player p = e.getPlayer();
        Boss b = held(p);
        if (b == null) return;
        Block clicked = e.getClickedBlock();   // opening a chest or a door is not an ability
        if (clicked != null && clicked.getType().isInteractable() && !p.isSneaking()) return;
        if (b == Boss.COSMOS && p.isSneaking()) {
            e.setCancelled(true);
            release(p);
            return;
        }
        long now = System.currentTimeMillis(), left = cooldownLeft(p, b, now);
        if (left > 0) { bar(p, b, "Ability on cooldown! " + seconds(left) + "s"); return; }
        boolean used = switch (b) {
            case GOLEM -> vine(p);
            case SERPENT -> waterSpout(p);
            case DRAGON -> fireball(p);
            case COSMOS -> ghost(p);
        };
        if (used) startCooldown(p, b);
    }

    private static boolean targetable(Entity en, Player self) {
        return en instanceof LivingEntity le && en != self && !le.isDead()
                && !(en instanceof Player pl && pl.getGameMode() == GameMode.SPECTATOR);
    }

    // ---------- Sword of Nature: vine grapple ----------

    private boolean vine(Player p) {
        double range = cfg(Boss.GOLEM, "range", 20), speed = cfg(Boss.GOLEM, "pull-speed", 1.1);
        World w = p.getWorld();
        Location eye = p.getEyeLocation();
        Vector dir = eye.getDirection();
        RayTraceResult hit = w.rayTrace(eye, dir, range, FluidCollisionMode.NEVER, true, .4, en -> targetable(en, p));
        Vector fixed = hit == null ? eye.toVector().add(dir.clone().multiply(range)) : hit.getHitPosition();
        Entity target = hit == null ? null : hit.getHitEntity();
        w.playSound(p.getLocation(), Sound.ENTITY_FISHING_BOBBER_THROW, 2f, .6f);
        new BukkitRunnable() {
            int t;
            @Override public void run() {
                t++;
                if (!p.isOnline() || p.isDead() || p.getWorld() != w) { cancel(); return; }
                Vector from = p.getEyeLocation().toVector().add(new Vector(0, -.4, 0));
                Vector goal = target != null && target.isValid() ? target.getBoundingBox().getCenter() : fixed;
                if (t <= 3) { drawVine(w, from, goal, t / 3.0); return; }       // the vine shoots out
                if (hit == null) { cancel(); return; }                           // nothing was hit
                drawVine(w, from, goal, 1);
                Vector to = goal.clone().subtract(p.getLocation().toVector().add(new Vector(0, 1, 0)));
                double dist = to.length();
                if (dist < 2 || t > 40 || (target != null && !target.isValid())) {
                    p.setFallDistance(0);
                    w.playSound(p.getLocation(), Sound.BLOCK_GRASS_BREAK, 2f, .7f);
                    w.spawnParticle(Particle.HAPPY_VILLAGER, p.getLocation().add(0, 1, 0), 20, .5, .5, .5, 0);
                    cancel();
                    return;
                }
                p.setVelocity(to.normalize().multiply(Math.min(speed, dist * .4 + .3)).add(new Vector(0, .06, 0)));
                p.setFallDistance(0);
            }
        }.runTaskTimer(plugin, 1L, 1L);
        return true;
    }

    private static void drawVine(World w, Vector from, Vector to, double fraction) {
        Vector d = to.clone().subtract(from);
        double len = d.length() * fraction;
        if (len < .1) return;
        d.normalize();
        Particle.DustOptions dust = new Particle.DustOptions(Color.fromRGB(0x3AB64E), 1.4f);
        for (double k = 0; k < len; k += .5) {
            Vector pt = from.clone().add(d.clone().multiply(k));
            Location at = new Location(w, pt.getX(), pt.getY(), pt.getZ());
            w.spawnParticle(Particle.DUST, at, 1, 0, 0, 0, 0, dust);
            if (((int) (k * 2)) % 4 == 0) w.spawnParticle(Particle.HAPPY_VILLAGER, at, 1, .05, .05, .05, 0);
        }
    }

    // ---------- Sword of the Ocean: water spout ----------

    private boolean waterSpout(Player p) {
        double range = cfg(Boss.SERPENT, "range", 30);
        Location eye = p.getEyeLocation();
        RayTraceResult hit = p.getWorld().rayTrace(eye, eye.getDirection(), range, FluidCollisionMode.NEVER, true, .6,
                en -> targetable(en, p));
        if (hit == null || !(hit.getHitEntity() instanceof LivingEntity t)) {
            bar(p, Boss.SERPENT, "No target!");
            return false;
        }
        if (plugin.isBossBody(t)) {
            bar(p, Boss.SERPENT, "Too big to lift!");
            return false;
        }
        Location base = t.getLocation();
        Fx.spout(plugin, base, 7f, 16);
        t.setVelocity(new Vector(0, cfg(Boss.SERPENT, "launch-velocity", 1.1), 0));
        int stun = (int) (cfg(Boss.SERPENT, "stun", 3) * 20);
        if (t instanceof Player tp) combat.stun(tp, stun, 6);   // starts once the launch has left the ground
        else if (t instanceof Mob m) stunMob(m, stun);
        p.getWorld().playSound(p.getLocation(), Sound.ENTITY_DOLPHIN_SPLASH, 2f, .7f);
        return true;
    }

    /** A stunned mob keeps its physics (so it can be launched) but stops thinking, moving and attacking. */
    private void stunMob(Mob m, int ticks) {
        if (!stunnedMobs.add(m.getUniqueId())) return;
        boolean aware = m.isAware();
        m.setAware(false);
        m.setTarget(null);
        new BukkitRunnable() {
            int t;
            @Override public void run() {
                t += 4;
                if (!m.isValid()) { stunnedMobs.remove(m.getUniqueId()); cancel(); return; }
                m.getWorld().spawnParticle(Particle.ENCHANTED_HIT, m.getEyeLocation().add(0, .6, 0), 6, .3, .15, .3, .1);
                if (t >= ticks) {
                    stunnedMobs.remove(m.getUniqueId());
                    m.setAware(aware);
                    cancel();
                }
            }
        }.runTaskTimer(plugin, 1L, 4L);
    }

    // ---------- Sword of the Hearth: large fireball ----------

    private boolean fireball(Player p) {
        double damage = cfg(Boss.DRAGON, "fireball-damage", 15), size = cfg(Boss.DRAGON, "fireball-size", 2.5);
        double blast = cfg(Boss.DRAGON, "blast-radius", 4);
        World w = p.getWorld();
        Location eye = p.getEyeLocation();
        Vector dir = eye.getDirection();
        Location from = eye.clone().add(dir.clone().multiply(1.5));
        ItemDisplay shown = Fx.itemDisplay(from, Material.FIRE_CHARGE, (float) size);
        w.playSound(p.getLocation(), Sound.ENTITY_GHAST_SHOOT, 3f, .6f);
        Vector sub = dir.clone().multiply(1.3 / 3);   // 1.3 blocks per tick, in three steps so nothing is skipped
        double reach = Math.max(.8, size * .6);
        new BukkitRunnable() {
            final Location pos = from.clone();
            int age;
            @Override public void run() {
                if (!shown.isValid()) { cancel(); return; }
                for (int i = 0; i < 3; i++) {
                    pos.add(sub);
                    boolean boom = pos.getBlock().getType().isSolid();
                    if (!boom) {
                        for (Entity en : w.getNearbyEntities(pos, reach, reach, reach))
                            if (targetable(en, p) && !(en instanceof ArmorStand)) { boom = true; break; }
                    }
                    if (boom) {
                        shown.remove();
                        explode(p, pos.clone(), damage, blast);
                        cancel();
                        return;
                    }
                }
                shown.teleport(pos);
                w.spawnParticle(Particle.FLAME, pos, 6, .5, .5, .5, .02);
                if (++age > 80) { shown.remove(); cancel(); }
            }
        }.runTaskTimer(plugin, 1L, 1L);
        return true;
    }

    /** Hurts everything near the impact (never the shooter). Full damage on a direct hit, half at the edge. */
    private void explode(Player by, Location at, double damage, double radius) {
        World w = at.getWorld();
        w.spawnParticle(Particle.EXPLOSION_EMITTER, at, 1);
        w.spawnParticle(Particle.FLAME, at, 80, 1.5, 1.5, 1.5, .1);
        w.playSound(at, Sound.ENTITY_GENERIC_EXPLODE, 3f, .8f);
        Vector q = at.toVector();
        for (Entity en : w.getNearbyEntities(at, radius, radius, radius)) {
            if (!targetable(en, by) || en instanceof ArmorStand) continue;
            LivingEntity le = (LivingEntity) en;
            BoundingBox bb = le.getBoundingBox();
            Vector nearest = new Vector(Math.max(bb.getMinX(), Math.min(bb.getMaxX(), q.getX())),
                    Math.max(bb.getMinY(), Math.min(bb.getMaxY(), q.getY())),
                    Math.max(bb.getMinZ(), Math.min(bb.getMaxZ(), q.getZ())));
            double d = nearest.distance(q);
            if (d > radius) continue;
            Fx.hurt(le, damage * (1 - .5 * d / radius), by);
            le.setFireTicks(100);
        }
    }

    // ---------- Sword of the Cosmos: ghost form ----------

    private boolean ghost(Player p) {
        if (ghosts.containsKey(p.getUniqueId())) return false;
        int ticks = (int) (cfg(Boss.COSMOS, "ghost", 10) * 20);
        long until = System.currentTimeMillis() + ticks * 50L;
        ghosts.put(p.getUniqueId(), new Ghost(until, p.getAllowFlight(), p.isFlying(), p.isInvulnerable()));
        p.setInvulnerable(true);
        // invisible, but the glow outline shows everyone where you are
        p.addPotionEffect(new PotionEffect(PotionEffectType.INVISIBILITY, ticks + 20, 0, true, false, false));
        p.addPotionEffect(new PotionEffect(PotionEffectType.GLOWING, ticks + 20, 0, true, false, false));
        if (p.getGameMode() == GameMode.SURVIVAL || p.getGameMode() == GameMode.ADVENTURE) {
            p.setAllowFlight(true);
            p.setFlying(true);
        }
        for (Entity en : p.getNearbyEntities(48, 48, 48)) if (en instanceof Mob m && p.equals(m.getTarget())) m.setTarget(null);
        Location at = p.getLocation().add(0, 1, 0);
        at.getWorld().spawnParticle(Particle.REVERSE_PORTAL, at, 80, .4, .8, .4, .3);
        at.getWorld().playSound(at, Sound.ENTITY_ENDERMAN_TELEPORT, 2f, .6f);
        return true;
    }

    private void endGhost(Player p) {
        Ghost g = ghosts.remove(p.getUniqueId());
        if (g == null) return;
        p.setInvulnerable(g.wasInvulnerable());
        p.removePotionEffect(PotionEffectType.INVISIBILITY);
        p.removePotionEffect(PotionEffectType.GLOWING);
        if (p.getGameMode() == GameMode.SURVIVAL || p.getGameMode() == GameMode.ADVENTURE) {
            p.setAllowFlight(g.hadFlight());
            if (!g.hadFlight() || !g.wasFlying()) p.setFlying(false);
            p.setFallDistance(0);
            // a soft landing, so the end of the ghost form never drops you to your death
            p.addPotionEffect(new PotionEffect(PotionEffectType.SLOW_FALLING, 100, 0, true, false, false));
        }
        Location at = p.getLocation().add(0, 1, 0);
        at.getWorld().spawnParticle(Particle.REVERSE_PORTAL, at, 60, .4, .8, .4, .3);
        at.getWorld().playSound(at, Sound.ENTITY_ENDERMAN_TELEPORT, 2f, 1.2f);
    }

    /** Nothing can damage a ghost. */
    @EventHandler(priority = EventPriority.HIGHEST) public void onGhostDamage(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player p && ghosts.containsKey(p.getUniqueId())) e.setCancelled(true);
    }

    @EventHandler public void onTarget(EntityTargetLivingEntityEvent e) {
        if (e.getTarget() instanceof Player p && ghosts.containsKey(p.getUniqueId())) e.setCancelled(true);
    }

    @EventHandler public void onQuit(PlayerQuitEvent e) {
        endGhost(e.getPlayer());
        applyBonus(e.getPlayer(), 0);
        cooling.remove(e.getPlayer().getUniqueId());
    }

    // ---------- Sword of the Cosmos: absorbing mobs ----------

    /** Extra max health from the mob in the sword (a percent of the mob's max health, see config.yml). */
    private double absorbBonus(ItemStack sword) {
        if (sword == null || !sword.hasItemMeta()) return 0;
        Double hp = sword.getItemMeta().getPersistentDataContainer().get(absHp, PersistentDataType.DOUBLE);
        return hp == null ? 0 : plugin.absorbBonus(hp);
    }

    /** Adds (or with 0 removes) the bonus max health. It is transient, so it never sticks to a player after logout. */
    private void applyBonus(Player p, double extra) {
        AttributeInstance max = p.getAttribute(Attribute.MAX_HEALTH);
        if (max == null) return;
        AttributeModifier old = null;
        for (AttributeModifier m : max.getModifiers()) if (bonus.equals(m.getKey())) old = m;
        if (extra <= 0) { if (old != null) max.removeModifier(old); return; }
        if (old != null && old.getAmount() == extra) return;
        if (old != null) max.removeModifier(old);
        max.addTransientModifier(new AttributeModifier(bonus, extra, AttributeModifier.Operation.ADD_NUMBER, EquipmentSlotGroup.ANY));
        if (old == null) p.setHealth(Math.min(max.getValue(), p.getHealth() + extra));   // the new hearts start full
    }

    /** Shift + left click a mob with the sword. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true) public void onHit(EntityDamageByEntityEvent e) {
        if (e.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK || !(e.getDamager() instanceof Player p)
                || !p.isSneaking() || !(e.getEntity() instanceof Mob m)
                || !plugin.isSwordOf(p.getInventory().getItemInMainHand(), Boss.COSMOS)) return;
        e.setCancelled(true);
        absorb(p, m);
    }

    private static String pretty(EntityType type) {
        StringBuilder out = new StringBuilder();
        for (String word : type.name().toLowerCase(Locale.ROOT).split("_"))
            out.append(out.isEmpty() ? "" : " ").append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
        return out.toString();
    }

    private void absorb(Player p, Mob m) {
        ItemStack item = p.getInventory().getItemInMainHand();
        ItemMeta meta = item.getItemMeta();
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        if (pdc.has(absType, PersistentDataType.STRING)) {
            bar(p, Boss.COSMOS, "Already holding a " + pdc.get(absName, PersistentDataType.STRING) + "! Shift + Right Click to release it.");
            return;
        }
        List<String> banned = plugin.getConfig().getStringList("swords.cosmos.cannot-absorb");
        if (plugin.isBossBody(m) || banned.contains(m.getType().name())) {
            bar(p, Boss.COSMOS, "That cannot be absorbed!");
            return;
        }
        AttributeInstance max = m.getAttribute(Attribute.MAX_HEALTH);
        double maxHp = max == null ? m.getHealth() : max.getValue();
        String name = m.customName() != null
                ? PlainTextComponentSerializer.plainText().serialize(m.customName())
                : pretty(m.getType());
        pdc.set(absType, PersistentDataType.STRING, m.getType().getKey().toString());
        pdc.set(absName, PersistentDataType.STRING, name);
        pdc.set(absHp, PersistentDataType.DOUBLE, maxHp);
        pdc.set(absCur, PersistentDataType.DOUBLE, m.getHealth());
        pdc.set(absBaby, PersistentDataType.BYTE, (byte) (m instanceof Ageable a && !a.isAdult() ? 1 : 0));
        if (m.customName() != null)
            pdc.set(absCname, PersistentDataType.STRING, GsonComponentSerializer.gson().serialize(m.customName()));
        meta.lore(plugin.lore(Boss.COSMOS, pdc));
        item.setItemMeta(meta);
        // a trail of portal particles flies from the mob into the sword
        Location from = m.getLocation().add(0, m.getHeight() / 2, 0), to = p.getEyeLocation();
        Vector step = to.toVector().subtract(from.toVector());
        for (int i = 0; i <= 12; i++)
            p.getWorld().spawnParticle(Particle.REVERSE_PORTAL, from.clone().add(step.clone().multiply(i / 12.0)), 6, .1, .1, .1, .05);
        p.getWorld().playSound(p.getLocation(), Sound.ENTITY_ENDERMAN_TELEPORT, 2f, 1.5f);
        m.remove();
        double extra = plugin.absorbBonus(maxHp);
        bar(p, Boss.COSMOS, "Absorbed " + name + "! +" + plugin.hearts(extra) + " hearts");
        applyBonus(p, extra);
    }

    /** Shift + right click with the sword: the mob comes out again, with the health it went in with. */
    private void release(Player p) {
        ItemStack item = p.getInventory().getItemInMainHand();
        ItemMeta meta = item.getItemMeta();
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        String type = pdc.get(absType, PersistentDataType.STRING);
        if (type == null) { bar(p, Boss.COSMOS, "Nothing absorbed. Shift + Left Click a mob."); return; }
        NamespacedKey typeKey = NamespacedKey.fromString(type);
        EntityType et = typeKey == null ? null : Registry.ENTITY_TYPE.get(typeKey);
        if (et == null) { bar(p, Boss.COSMOS, "That mob no longer exists."); return; }
        Location at = p.getLocation().add(p.getLocation().getDirection().setY(0).normalize().multiply(2.5));
        if (!at.getBlock().isPassable()) at = p.getLocation();
        Entity out = p.getWorld().spawnEntity(at, et);
        if (out instanceof LivingEntity le) {
            Double cur = pdc.get(absCur, PersistentDataType.DOUBLE);
            AttributeInstance max = le.getAttribute(Attribute.MAX_HEALTH);
            if (cur != null && max != null) le.setHealth(Math.max(1, Math.min(cur, max.getValue())));
            String json = pdc.get(absCname, PersistentDataType.STRING);
            if (json != null) le.customName(GsonComponentSerializer.gson().deserialize(json));
            Byte baby = pdc.get(absBaby, PersistentDataType.BYTE);
            if (baby != null && baby == 1 && le instanceof Ageable a) a.setBaby();
        }
        for (NamespacedKey k : List.of(absType, absName, absHp, absCur, absBaby, absCname)) pdc.remove(k);
        meta.lore(plugin.lore(Boss.COSMOS, pdc));
        item.setItemMeta(meta);
        at.getWorld().spawnParticle(Particle.REVERSE_PORTAL, at.clone().add(0, 1, 0), 40, .4, .6, .4, .2);
        at.getWorld().playSound(at, Sound.ENTITY_ENDERMAN_TELEPORT, 2f, .8f);
        applyBonus(p, 0);
        bar(p, Boss.COSMOS, "Released!");
    }
}
