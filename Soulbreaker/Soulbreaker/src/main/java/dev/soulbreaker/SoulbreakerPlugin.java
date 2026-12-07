package dev.soulbreaker;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityResurrectEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Soulbreaker - a netherite sword themed around chains, mobility and imprisonment.
 */
public class SoulbreakerPlugin extends JavaPlugin implements Listener, CommandExecutor {

    // ------------------------------------------------------------------ config
    private static final int MAX_CHARGES = 15;

    private static final long DASH_COOLDOWN_MS = 8_000L;
    private static final long FREEZE_COOLDOWN_MS = 45_000L;
    private static final long FREEZE_ARMED_MS = 15_000L;   // how long you have to land the hit after pressing F
    private static final int FREEZE_DURATION_TICKS = 100;  // 5 seconds

    private static final double DASH_RANGE = 30.0;
    private static final double DASH_SPEED = 1.4;
    private static final int DASH_MAX_TICKS = 30;

    private static final long TOTEM_WINDOW_MS = 3_000L;    // how recently you must have hit the victim
    private static final int TOTEM_ENEMY_TICKS = 60 * 20;
    private static final int TOTEM_SELF_TICKS = 15 * 20;

    private static final int CAGE_COLUMNS = 8;
    private static final double CAGE_RADIUS = 0.9;

    private static final Particle.DustOptions CHAIN_DUST = new Particle.DustOptions(Color.fromRGB(35, 35, 45), 1.3f);

    // ------------------------------------------------------------------- state
    private NamespacedKey key;

    private final Map<UUID, Integer> charges = new HashMap<>();
    private final Map<UUID, Long> dashCooldown = new HashMap<>();
    private final Map<UUID, Long> freezeCooldown = new HashMap<>();
    private final Map<UUID, Long> armedUntil = new HashMap<>();
    private final Map<UUID, Frozen> frozen = new HashMap<>();
    private final Map<UUID, LastHit> lastHit = new HashMap<>();
    private final Map<UUID, Flash> flashes = new HashMap<>();

    private record LastHit(UUID attacker, long time) {}

    private record Flash(Component message, long until) {}

    private static class Frozen {
        BukkitTask task;
        final List<BlockDisplay> displays = new ArrayList<>();
        final List<double[]> offsets = new ArrayList<>();
    }

    // --------------------------------------------------------------- lifecycle
    @Override
    public void onEnable() {
        key = new NamespacedKey(this, "soulbreaker");
        Bukkit.getPluginManager().registerEvents(this, this);
        if (getCommand("soulbreaker") != null) {
            getCommand("soulbreaker").setExecutor(this);
        }

        // Action bar (Chain Energy / READY / cooldowns)
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (isSoulbreaker(p.getInventory().getItemInMainHand())) {
                    p.sendActionBar(buildActionBar(p));
                }
            }
        }, 0L, 4L);
    }

    @Override
    public void onDisable() {
        for (UUID id : new ArrayList<>(frozen.keySet())) {
            unfreeze(id);
        }
    }

    // ------------------------------------------------------------------- item
    private ItemStack createItem() {
        ItemStack item = new ItemStack(Material.NETHERITE_SWORD);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text("Soulbreaker", NamedTextColor.DARK_PURPLE, TextDecoration.BOLD)
                .decoration(TextDecoration.ITALIC, false));
        meta.lore(List.of(
                line("Forged from chains and broken souls.", NamedTextColor.GRAY),
                Component.empty(),
                line("Chain Energy: hits build charge (max 15).", NamedTextColor.DARK_PURPLE),
                line("Right Click: Chain Dash (8s)", NamedTextColor.LIGHT_PURPLE),
                line("F (at 15 charges): Chain Freeze (45s)", NamedTextColor.LIGHT_PURPLE),
                line("Totem Punishment: pop a totem to empower yourself.", NamedTextColor.DARK_PURPLE)
        ));
        meta.setUnbreakable(true);
        meta.setEnchantmentGlintOverride(true);
        meta.getPersistentDataContainer().set(key, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    private Component line(String text, NamedTextColor color) {
        return Component.text(text, color).decoration(TextDecoration.ITALIC, false);
    }

    private boolean isSoulbreaker(ItemStack item) {
        if (item == null || item.getType() != Material.NETHERITE_SWORD || !item.hasItemMeta()) return false;
        return item.getItemMeta().getPersistentDataContainer().has(key, PersistentDataType.BYTE);
    }

    // ---------------------------------------------------------------- command
    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("soulbreaker.give")) {
            sender.sendMessage(Component.text("You don't have permission.", NamedTextColor.RED));
            return true;
        }
        if (args.length == 0 || !args[0].equalsIgnoreCase("give")) {
            sender.sendMessage(Component.text("Usage: /soulbreaker give [player]", NamedTextColor.RED));
            return true;
        }
        Player target;
        if (args.length >= 2) {
            target = Bukkit.getPlayer(args[1]);
        } else if (sender instanceof Player self) {
            target = self;
        } else {
            sender.sendMessage(Component.text("Console must specify a player.", NamedTextColor.RED));
            return true;
        }
        if (target == null) {
            sender.sendMessage(Component.text("Player not found.", NamedTextColor.RED));
            return true;
        }
        Map<Integer, ItemStack> leftover = target.getInventory().addItem(createItem());
        for (ItemStack rest : leftover.values()) {
            target.getWorld().dropItemNaturally(target.getLocation(), rest);
        }
        sender.sendMessage(Component.text("Gave the Soulbreaker to " + target.getName() + ".", NamedTextColor.DARK_PURPLE));
        return true;
    }

    // ------------------------------------------------------- passive: Chain Energy / hits
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player attacker)) return;
        if (!(e.getEntity() instanceof LivingEntity victim) || victim instanceof ArmorStand) return;
        if (e.getCause() != DamageCause.ENTITY_ATTACK) return;
        if (!isSoulbreaker(attacker.getInventory().getItemInMainHand())) return;

        long now = System.currentTimeMillis();

        if (victim instanceof Player victimPlayer && !victimPlayer.equals(attacker)) {
            // remember who hit whom, for Totem Punishment
            lastHit.put(victimPlayer.getUniqueId(), new LastHit(attacker.getUniqueId(), now));

            // Chain Freeze is armed -> next hit on a player triggers it
            if (armedUntil.getOrDefault(attacker.getUniqueId(), 0L) > now) {
                armedUntil.remove(attacker.getUniqueId());
                freeze(attacker, victimPlayer);
                return;
            }
        }

        addCharge(attacker);
    }

    private void addCharge(Player p) {
        UUID id = p.getUniqueId();
        int c = charges.getOrDefault(id, 0);
        if (c >= MAX_CHARGES) return;
        c++;
        charges.put(id, c);
        if (c == MAX_CHARGES) {
            p.playSound(p.getLocation(), Sound.BLOCK_BEACON_ACTIVATE, 1f, 1.6f);
            p.getWorld().spawnParticle(Particle.SOUL_FIRE_FLAME, p.getLocation().add(0, 1, 0), 25, 0.4, 0.6, 0.4, 0.02);
        } else {
            p.playSound(p.getLocation(), Sound.BLOCK_ANVIL_LAND, 0.25f, 1.2f + (c / (float) MAX_CHARGES));
        }
    }

    // --------------------------------------------------------------- action bar
    private Component buildActionBar(Player p) {
        UUID id = p.getUniqueId();
        long now = System.currentTimeMillis();

        Flash flash = flashes.get(id);
        if (flash != null) {
            if (flash.until() > now) return flash.message();
            flashes.remove(id);
        }

        if (armedUntil.getOrDefault(id, 0L) > now) {
            return Component.text("\u26D3 CHAIN FREEZE ARMED \u26D3  hit a player!", NamedTextColor.RED, TextDecoration.BOLD);
        }

        int c = charges.getOrDefault(id, 0);
        TextComponent.Builder b = Component.text();

        if (c >= MAX_CHARGES) {
            b.append(Component.text("\u26D3 READY \u26D3", NamedTextColor.GOLD, TextDecoration.BOLD));
            b.append(Component.text(" (F)", NamedTextColor.GRAY));
        } else {
            b.append(Component.text("Chain Energy ", NamedTextColor.GRAY));
            b.append(Component.text("\u25A0".repeat(c), NamedTextColor.DARK_PURPLE));
            b.append(Component.text("\u25A0".repeat(MAX_CHARGES - c), NamedTextColor.DARK_GRAY));
            b.append(Component.text(" " + c + "/" + MAX_CHARGES, NamedTextColor.WHITE));
        }

        b.append(Component.text("  |  ", NamedTextColor.DARK_GRAY));
        long dashRem = dashCooldown.getOrDefault(id, 0L) - now;
        if (dashRem > 0) {
            b.append(Component.text("Dash " + ceilSeconds(dashRem) + "s", NamedTextColor.RED));
        } else {
            b.append(Component.text("Dash \u2714", NamedTextColor.GREEN));
        }

        long freezeRem = freezeCooldown.getOrDefault(id, 0L) - now;
        if (freezeRem > 0) {
            b.append(Component.text("  Freeze " + ceilSeconds(freezeRem) + "s", NamedTextColor.RED));
        }
        return b.build();
    }

    private long ceilSeconds(long ms) {
        return (ms + 999) / 1000;
    }

    private void flash(Player p, Component message) {
        flashes.put(p.getUniqueId(), new Flash(message, System.currentTimeMillis() + 1500L));
        p.sendActionBar(message);
    }

    // ------------------------------------------------------------ ability: Chain Dash
    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player p = e.getPlayer();
        if (!isSoulbreaker(p.getInventory().getItemInMainHand())) return;

        // don't dash when the player is just opening a chest/door/etc.
        if (e.getAction() == Action.RIGHT_CLICK_BLOCK && e.getClickedBlock() != null
                && e.getClickedBlock().getType().isInteractable() && !p.isSneaking()) {
            return;
        }
        chainDash(p);
    }

    private void chainDash(Player p) {
        UUID id = p.getUniqueId();
        long now = System.currentTimeMillis();

        long rem = dashCooldown.getOrDefault(id, 0L) - now;
        if (rem > 0) {
            flash(p, Component.text("Chain Dash on cooldown: " + ceilSeconds(rem) + "s", NamedTextColor.RED));
            p.playSound(p.getLocation(), Sound.BLOCK_DISPENSER_FAIL, 0.6f, 1f);
            return;
        }

        Location eye = p.getEyeLocation();
        RayTraceResult result = p.getWorld().rayTrace(
                eye, eye.getDirection(), DASH_RANGE, FluidCollisionMode.NEVER, true, 0.5,
                en -> en instanceof Player t && !t.equals(p) && t.getGameMode() != GameMode.SPECTATOR);

        if (result == null) {
            flash(p, Component.text("No target in range", NamedTextColor.GRAY));
            return;
        }

        final Player targetPlayer = result.getHitEntity() instanceof Player t ? t : null;
        final Location fixedDest;
        if (targetPlayer == null) {
            Vector normal = result.getHitBlockFace() != null ? result.getHitBlockFace().getDirection() : new Vector();
            fixedDest = result.getHitPosition().toLocation(p.getWorld()).add(normal.multiply(0.9));
        } else {
            fixedDest = null;
        }

        dashCooldown.put(id, now + DASH_COOLDOWN_MS);
        p.getWorld().playSound(eye, Sound.ITEM_TRIDENT_THROW, 1f, 0.6f);

        new BukkitRunnable() {
            int ticks = 0;
            int stuck = 0;
            Location last = p.getLocation();

            @Override
            public void run() {
                if (!p.isOnline() || p.isDead()) {
                    cancel();
                    return;
                }
                Location dest;
                if (targetPlayer != null) {
                    if (!targetPlayer.isOnline() || targetPlayer.isDead()) {
                        finish(false);
                        return;
                    }
                    dest = targetPlayer.getEyeLocation();
                } else {
                    dest = fixedDest;
                }

                Location eyeNow = p.getEyeLocation();
                if (dest.getWorld() != eyeNow.getWorld()) {
                    finish(false);
                    return;
                }

                drawChain(eyeNow.clone().subtract(0, 0.3, 0), dest);

                Vector toDest = dest.toVector().subtract(eyeNow.toVector());
                double dist = toDest.length();
                double stopDistance = targetPlayer != null ? 2.0 : 1.2;

                if (p.getLocation().distanceSquared(last) < 0.01) stuck++; else stuck = 0;
                last = p.getLocation();

                if (dist < stopDistance || ++ticks > DASH_MAX_TICKS || (ticks > 4 && stuck >= 3)) {
                    finish(dist < stopDistance + 1.5);
                    return;
                }

                double speed = Math.min(DASH_SPEED, dist * 0.5 + 0.3);
                p.setVelocity(toDest.normalize().multiply(speed));
                p.setFallDistance(0f);
            }

            private void finish(boolean connected) {
                p.setVelocity(p.getVelocity().multiply(0.35));
                p.setFallDistance(0f);
                if (connected) {
                    p.getWorld().playSound(p.getLocation(), Sound.ENTITY_IRON_GOLEM_ATTACK, 1f, 0.7f);
                    p.getWorld().spawnParticle(Particle.CRIT, p.getLocation().add(0, 1, 0), 15, 0.3, 0.5, 0.3, 0.1);
                }
                cancel();
            }
        }.runTaskTimer(SoulbreakerPlugin.this, 0L, 1L);
    }

    private void drawChain(Location from, Location to) {
        World w = from.getWorld();
        Vector v = to.toVector().subtract(from.toVector());
        double len = v.length();
        if (len < 0.2) return;
        Vector step = v.clone().normalize().multiply(0.6);
        int n = Math.min(80, (int) (len / 0.6));
        Location cur = from.clone();
        for (int i = 0; i < n; i++) {
            w.spawnParticle(Particle.DUST, cur, 1, 0, 0, 0, 0, CHAIN_DUST);
            if (i % 3 == 0) w.spawnParticle(Particle.CRIT, cur, 1, 0, 0, 0, 0);
            cur.add(step);
        }
    }

    // ----------------------------------------------------------- ability: Chain Freeze
    @EventHandler(priority = EventPriority.HIGH)
    public void onSwapHands(PlayerSwapHandItemsEvent e) {
        // getOffHandItem() = the item currently in the main hand that is being moved to the off hand
        if (!isSoulbreaker(e.getOffHandItem())) return;
        e.setCancelled(true);
        activateChainFreeze(e.getPlayer());
    }

    private void activateChainFreeze(Player p) {
        UUID id = p.getUniqueId();
        long now = System.currentTimeMillis();

        int c = charges.getOrDefault(id, 0);
        if (armedUntil.getOrDefault(id, 0L) > now) {
            flash(p, Component.text("Chain Freeze is already armed!", NamedTextColor.RED));
            return;
        }
        if (c < MAX_CHARGES) {
            flash(p, Component.text("Chain Freeze needs " + MAX_CHARGES + " charges (" + c + "/" + MAX_CHARGES + ")", NamedTextColor.RED));
            p.playSound(p.getLocation(), Sound.BLOCK_DISPENSER_FAIL, 0.6f, 1f);
            return;
        }
        long rem = freezeCooldown.getOrDefault(id, 0L) - now;
        if (rem > 0) {
            flash(p, Component.text("Chain Freeze on cooldown: " + ceilSeconds(rem) + "s", NamedTextColor.RED));
            p.playSound(p.getLocation(), Sound.BLOCK_DISPENSER_FAIL, 0.6f, 1f);
            return;
        }

        charges.put(id, 0);
        freezeCooldown.put(id, now + FREEZE_COOLDOWN_MS);
        armedUntil.put(id, now + FREEZE_ARMED_MS);

        p.getWorld().playSound(p.getLocation(), Sound.BLOCK_ANVIL_PLACE, 1f, 0.5f);
        p.getWorld().playSound(p.getLocation(), Sound.ENTITY_WITHER_SPAWN, 0.4f, 1.8f);
        p.getWorld().spawnParticle(Particle.DUST, p.getLocation().add(0, 1, 0), 40, 0.5, 0.8, 0.5, 0, CHAIN_DUST);
        flash(p, Component.text("\u26D3 CHAIN FREEZE ARMED \u26D3  hit a player!", NamedTextColor.RED, TextDecoration.BOLD));
    }

    private Material chainMaterial() {
        // renamed in newer versions, so try both
        Material m = Material.matchMaterial("IRON_CHAIN");
        if (m == null) m = Material.matchMaterial("CHAIN");
        return m;
    }

    private void freeze(Player attacker, Player victim) {
        UUID vid = victim.getUniqueId();
        unfreeze(vid);
        victim.leaveVehicle();

        final Frozen f = new Frozen();
        final Material chain = chainMaterial();
        final World world = victim.getWorld();
        Location base = victim.getLocation();

        if (chain != null) {
            for (int i = 0; i < CAGE_COLUMNS; i++) {
                double angle = 2 * Math.PI * i / CAGE_COLUMNS;
                double ox = Math.cos(angle) * CAGE_RADIUS;
                double oz = Math.sin(angle) * CAGE_RADIUS;
                for (int h = 0; h < 2; h++) {
                    Location spawnAt = base.clone().add(ox - 0.5, h, oz - 0.5);
                    BlockDisplay d = world.spawn(spawnAt, BlockDisplay.class, bd -> {
                        bd.setBlock(chain.createBlockData());
                        bd.setPersistent(false);
                    });
                    f.displays.add(d);
                    f.offsets.add(new double[]{ox, h, oz});
                }
            }
        }

        frozen.put(vid, f);

        // dramatic start: dark chains spiral around the victim
        for (double h = 0; h < 2.2; h += 0.1) {
            double a = h * 7;
            world.spawnParticle(Particle.DUST, base.getX() + Math.cos(a) * 0.8, base.getY() + h, base.getZ() + Math.sin(a) * 0.8,
                    2, 0.05, 0.05, 0.05, 0, CHAIN_DUST);
            world.spawnParticle(Particle.DUST, base.getX() + Math.cos(a + Math.PI) * 0.8, base.getY() + h, base.getZ() + Math.sin(a + Math.PI) * 0.8,
                    2, 0.05, 0.05, 0.05, 0, CHAIN_DUST);
        }
        world.spawnParticle(Particle.SMOKE, base.clone().add(0, 1, 0), 30, 0.5, 0.8, 0.5, 0.02);
        world.playSound(base, Sound.BLOCK_ANVIL_PLACE, 1f, 0.5f);
        world.playSound(base, Sound.ENTITY_ZOMBIE_ATTACK_IRON_DOOR, 1f, 0.6f);
        world.playSound(base, Sound.ENTITY_WITHER_SPAWN, 0.5f, 1.5f);

        victim.sendActionBar(Component.text("\u26D3 You are bound by chains! \u26D3", NamedTextColor.DARK_GRAY, TextDecoration.BOLD));
        flash(attacker, Component.text("\u26D3 CHAIN FREEZE \u26D3  " + victim.getName() + " is imprisoned!", NamedTextColor.DARK_PURPLE, TextDecoration.BOLD));

        BukkitRunnable runnable = new BukkitRunnable() {
            int ticks = 0;

            @Override
            public void run() {
                if (!victim.isOnline() || victim.isDead() || ticks >= FREEZE_DURATION_TICKS) {
                    boolean expired = victim.isOnline() && !victim.isDead();
                    if (expired) {
                        victim.getWorld().playSound(victim.getLocation(), Sound.BLOCK_ANVIL_LAND, 0.8f, 1.4f);
                        victim.getWorld().spawnParticle(Particle.CRIT, victim.getLocation().add(0, 1, 0), 30, 0.5, 0.8, 0.5, 0.2);
                    }
                    unfreeze(vid);
                    return;
                }

                Location loc = victim.getLocation();
                for (int i = 0; i < f.displays.size(); i++) {
                    BlockDisplay d = f.displays.get(i);
                    double[] o = f.offsets.get(i);
                    if (d.isValid()) {
                        d.teleport(loc.clone().add(o[0] - 0.5, o[1], o[2] - 0.5));
                    }
                }

                // particle cage (also acts as the visual if the chain block isn't available)
                World w = loc.getWorld();
                for (int i = 0; i < CAGE_COLUMNS; i++) {
                    double angle = 2 * Math.PI * i / CAGE_COLUMNS;
                    double x = loc.getX() + Math.cos(angle) * CAGE_RADIUS;
                    double z = loc.getZ() + Math.sin(angle) * CAGE_RADIUS;
                    for (double h = 0; h <= 2.0; h += 0.5) {
                        w.spawnParticle(Particle.DUST, x, loc.getY() + h, z, 1, 0, 0, 0, 0, CHAIN_DUST);
                    }
                }
                if (ticks % 10 == 0) {
                    w.playSound(loc, Sound.BLOCK_ANVIL_PLACE, 0.2f, 1.8f);
                }
                victim.sendActionBar(Component.text("\u26D3 Frozen: " + String.format("%.1f", (FREEZE_DURATION_TICKS - ticks) / 20.0) + "s \u26D3",
                        NamedTextColor.DARK_GRAY, TextDecoration.BOLD));
                ticks += 2;
            }
        };
        f.task = runnable.runTaskTimer(this, 0L, 2L);
    }

    private void unfreeze(UUID id) {
        Frozen f = frozen.remove(id);
        if (f == null) return;
        if (f.task != null) f.task.cancel();
        for (BlockDisplay d : f.displays) {
            if (d.isValid()) d.remove();
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        if (!frozen.containsKey(e.getPlayer().getUniqueId())) return;
        Location from = e.getFrom();
        Location to = e.getTo();
        if (to == null) return;
        Location fixed = to.clone();
        fixed.setX(from.getX());
        fixed.setZ(from.getZ());
        if (fixed.getY() > from.getY()) fixed.setY(from.getY()); // no jumping, but gravity still works
        e.setTo(fixed);
    }

    @EventHandler(ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        if (!frozen.containsKey(e.getPlayer().getUniqueId())) return;
        if (e.getCause() == PlayerTeleportEvent.TeleportCause.ENDER_PEARL
                || e.getCause() == PlayerTeleportEvent.TeleportCause.CHORUS_FRUIT) {
            e.setCancelled(true);
        }
    }

    // --------------------------------------------------- passive: Totem Punishment
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTotemPop(EntityResurrectEvent e) {
        if (!(e.getEntity() instanceof Player victim)) return;

        LastHit hit = lastHit.get(victim.getUniqueId());
        if (hit == null || System.currentTimeMillis() - hit.time() > TOTEM_WINDOW_MS) return;

        Player attacker = Bukkit.getPlayer(hit.attacker());
        if (attacker == null || !attacker.isOnline() || attacker.equals(victim)) return;

        // The totem clears all effects while it pops, so apply ours one tick later.
        Bukkit.getScheduler().runTask(this, () -> {
            if (victim.isOnline() && !victim.isDead()) {
                victim.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, TOTEM_ENEMY_TICKS, 1));
                victim.addPotionEffect(new PotionEffect(PotionEffectType.WEAKNESS, TOTEM_ENEMY_TICKS, 0));
            }
            if (attacker.isOnline() && !attacker.isDead()) {
                attacker.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, TOTEM_SELF_TICKS, 2));
                attacker.addPotionEffect(new PotionEffect(PotionEffectType.HASTE, TOTEM_SELF_TICKS, 3));
                attacker.addPotionEffect(new PotionEffect(PotionEffectType.STRENGTH, TOTEM_SELF_TICKS, 2));

                attacker.playSound(attacker.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 1f, 0.8f);
                attacker.playSound(attacker.getLocation(), Sound.BLOCK_BEACON_ACTIVATE, 1f, 0.7f);
                attacker.playSound(attacker.getLocation(), Sound.ENTITY_WITHER_SPAWN, 0.5f, 1.4f);
                attacker.getWorld().spawnParticle(Particle.SOUL_FIRE_FLAME, attacker.getLocation().add(0, 1, 0), 40, 0.5, 0.8, 0.5, 0.05);
                flash(attacker, Component.text("\u26D3 TOTEM PUNISHMENT \u26D3", NamedTextColor.GOLD, TextDecoration.BOLD));
            }
        });
    }

    // ----------------------------------------------------------------- cleanup
    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        unfreeze(id);
        charges.remove(id);
        armedUntil.remove(id);
        flashes.remove(id);
        lastHit.remove(id);
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        UUID id = e.getEntity().getUniqueId();
        unfreeze(id);
        armedUntil.remove(id);
    }
}
