package dev.servercontrol;

import com.google.gson.JsonObject;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.RemoteServerCommandEvent;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Everything that happens on the server and is worth monitoring ends up here:
 * chat, commands, joins, quits and deaths go to the ring buffers, the SSE stream
 * and the configured webhooks.
 */
public final class EventListeners implements Listener {

    private final ServerControlPlugin plugin;
    private final State state;
    /** Block breaks in the last second, per player, for the nuker check. */
    private final Map<UUID, Deque<Long>> breaks = new ConcurrentHashMap<>();
    /** The last few hit angles, per player: one odd hit is lag, a run of them isn't. */
    private final Map<UUID, Deque<Double>> angles = new ConcurrentHashMap<>();
    private static final int ANGLE_SAMPLES = 5;

    public EventListeners(ServerControlPlugin plugin) {
        this.plugin = plugin;
        this.state = plugin.state();
    }

    private SseHub hub() {
        return plugin.events();
    }

    private Webhooks webhooks() {
        return plugin.webhooks();
    }

    private Settings settings() {
        return plugin.settings();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        if (!settings().trackJoins) {
            return;
        }
        Player player = event.getPlayer();
        String message = Compat.eventText(event, "joinMessage", "getJoinMessage");
        if (message == null || message.isBlank()) {
            message = player.getName() + " joined the game";
        }
        recordEvent("join", player.getName(), message);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        breaks.remove(event.getPlayer().getUniqueId());
        angles.remove(event.getPlayer().getUniqueId());
        if (!settings().trackJoins) {
            return;
        }
        Player player = event.getPlayer();
        String message = Compat.eventText(event, "quitMessage", "getQuitMessage");
        if (message == null || message.isBlank()) {
            message = player.getName() + " left the game";
        }
        recordEvent("quit", player.getName(), message);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        if (!settings().trackDeaths) {
            return;
        }
        String message = Compat.eventText(event, "deathMessage", "getDeathMessage");
        if (message == null || message.isBlank()) {
            message = event.getEntity().getName() + " died";
        }
        recordEvent("death", event.getEntity().getName(), message);
    }

    /**
     * Notes hits no vanilla client can make: too far, behind the back or through
     * a solid block. It only notes them; the hit still happens as usual.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent event) {
        if (!settings().anticheat) {
            return;
        }
        if (!(event.getDamager() instanceof Player player) || !(event.getEntity() instanceof LivingEntity victim)) {
            return;
        }
        if (player.isOp()) {
            return; // operators are admins here: not the suspects, never checked
        }
        GameMode mode = player.getGameMode();
        if (mode == GameMode.CREATIVE || mode == GameMode.SPECTATOR) {
            return; // creative can reach further, and admins aren't the suspects here
        }
        if (victim.getUniqueId().equals(player.getUniqueId())) {
            return;
        }
        if (event.getCause() == EntityDamageEvent.DamageCause.ENTITY_SWEEP_ATTACK) {
            return; // a sword's sweep hits the whole group around the target, not each one aimed at
        }
        Location eye = player.getEyeLocation();
        BoundingBox box = victim.getBoundingBox();
        int ping = player.getPing();
        double distance = distanceToBox(eye.toVector(), box);
        double allowed = settings().anticheatReach + Math.min(ping, 500) / 1000.0 * 0.5;
        if (distance > allowed) {
            plugin.suspicion().record(player.getName(), "reach",
                    String.format(Locale.ROOT, "%.1f бл, пинг %d", distance, ping), 1);
        }
        Vector toVictim = closestPoint(eye.toVector(), box).subtract(eye.toVector());
        double length = toVictim.length();
        if (length <= 1.2) {
            return;
        }
        double dot = eye.getDirection().dot(toVictim.multiply(1 / length));
        double angle = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, dot))));
        double average = averageAngle(player.getUniqueId(), angle);
        if (average > settings().anticheatAngle) {
            plugin.suspicion().record(player.getName(), "angle",
                    String.format(Locale.ROOT, "%.0f° в среднем", average), 1);
        }
        double reach = length - 0.6;
        if (reach <= 0.3) {
            return;
        }
        RayTraceResult hit = player.getWorld().rayTraceBlocks(eye, toVictim.clone().multiply(1 / length),
                reach, FluidCollisionMode.NEVER, true);
        if (hit != null && hit.getHitBlock() != null && hit.getHitBlock().getType().isOccluding()) {
            Block block = hit.getHitBlock();
            plugin.suspicion().record(player.getName(), "wall",
                    "через " + block.getType().getKey().getKey(), 2);
        }
    }

    /** Notes a player breaking far more blocks per second than survival allows. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        if (!settings().anticheat) {
            return;
        }
        Player player = event.getPlayer();
        if (player.isOp()) {
            return; // operators are admins here: not the suspects, never checked
        }
        if (player.getGameMode() != GameMode.SURVIVAL) {
            return;
        }
        long now = System.currentTimeMillis();
        Deque<Long> times = breaks.computeIfAbsent(player.getUniqueId(), key -> new ArrayDeque<>());
        int count;
        synchronized (times) {
            times.addLast(now);
            while (!times.isEmpty() && now - times.peekFirst() > 1000) {
                times.removeFirst();
            }
            count = times.size();
        }
        if (count > settings().anticheatMaxBreaks) {
            plugin.suspicion().record(player.getName(), "nuker", count + " блоков/с", 1);
        }
    }

    /**
     * Averages the last few hit angles; a single odd one is lag or a bouncing mob,
     * hitting behind the back again and again is not.
     */
    private double averageAngle(UUID player, double angle) {
        Deque<Double> samples = angles.computeIfAbsent(player, key -> new ArrayDeque<>());
        synchronized (samples) {
            samples.addLast(angle);
            while (samples.size() > ANGLE_SAMPLES) {
                samples.removeFirst();
            }
            if (samples.size() < ANGLE_SAMPLES) {
                return 0;
            }
            double sum = 0;
            for (double sample : samples) {
                sum += sample;
            }
            return sum / samples.size();
        }
    }

    private static double distanceToBox(Vector point, BoundingBox box) {
        return closestPoint(point, box).distance(point);
    }

    private static Vector closestPoint(Vector point, BoundingBox box) {
        return new Vector(
                Math.max(box.getMinX(), Math.min(box.getMaxX(), point.getX())),
                Math.max(box.getMinY(), Math.min(box.getMaxY(), point.getY())),
                Math.max(box.getMinZ(), Math.min(box.getMaxZ(), point.getZ())));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerCommand(PlayerCommandPreprocessEvent event) {
        if (!settings().trackCommands) {
            return;
        }
        recordEvent("command", event.getPlayer().getName(), event.getMessage());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onServerCommand(ServerCommandEvent event) {
        if (!settings().trackCommands) {
            return;
        }
        recordEvent("command", "CONSOLE", event.getCommand());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onRemoteCommand(RemoteServerCommandEvent event) {
        if (!settings().trackCommands) {
            return;
        }
        recordEvent("command", "RCON", event.getCommand());
    }

    void recordChat(String player, String uuid, String message, String type, boolean cancelled) {
        long now = System.currentTimeMillis();
        State.ChatMsg chat = new State.ChatMsg(now, type, player, uuid, message, cancelled);
        RingBuffer.Item<State.ChatMsg> item = state.chat.add(chat);
        hub().broadcast("chat", chat.toJson(item.id()));
        webhooks().send("chat", "[" + type + "] " + player + ": " + message,
                Json.obj("player", player, "uuid", uuid, "message", message, "type", type));
    }

    private void recordEvent(String type, String player, String message) {
        long now = System.currentTimeMillis();
        State.Event event = new State.Event(now, type, player, message);
        RingBuffer.Item<State.Event> item = state.events.add(event);
        hub().broadcast(type, event.toJson(item.id()));
        if (!type.equals("command") || settings().trackCommands) {
            webhooks().send(type, "[" + type + "] " + message,
                    Json.obj("player", player, "message", message, "type", type));
        }
    }

    public static String serverName() {
        try {
            return Bukkit.getServer().getName();
        } catch (Throwable t) {
            return "server";
        }
    }
}
