package dev.servercontrol;

import com.google.gson.JsonObject;

import java.lang.management.ManagementFactory;
import java.time.Instant;

/**
 * Shared, Bukkit free state: ring buffers for chat/logs/events/metrics and a few counters.
 * Written by listeners and the metrics collector, read by the HTTP layer.
 */
public final class State {

    public record ChatMsg(long time, String type, String player, String uuid, String message, boolean cancelled) {
        public JsonObject toJson(long id) {
            return Json.obj(
                    "id", id,
                    "time", Instant.ofEpochMilli(time).toString(),
                    "timestamp", time,
                    "type", type,
                    "player", player,
                    "uuid", uuid,
                    "message", message,
                    "cancelled", cancelled
            );
        }
    }

    public record LogLine(long time, String level, String logger, String message) {
        public JsonObject toJson(long id) {
            return Json.obj(
                    "id", id,
                    "time", Instant.ofEpochMilli(time).toString(),
                    "timestamp", time,
                    "level", level,
                    "logger", logger,
                    "message", message
            );
        }
    }

    public record Event(long time, String type, String player, String message) {
        public JsonObject toJson(long id) {
            return Json.obj(
                    "id", id,
                    "time", Instant.ofEpochMilli(time).toString(),
                    "timestamp", time,
                    "type", type,
                    "player", player,
                    "message", message
            );
        }
    }

    public record Sample(long time, double tps1, double tps5, double tps15, double mspt,
                         int players, int maxPlayers, long memUsed, long memMax,
                         double cpu, int entities, int chunks, int loadedChunks) {
        public JsonObject toJson() {
            return Json.obj(
                    "time", Instant.ofEpochMilli(time).toString(),
                    "timestamp", time,
                    "tps", Json.obj("1m", round(tps1), "5m", round(tps5), "15m", round(tps15)),
                    "mspt", round(mspt),
                    "players", players,
                    "maxPlayers", maxPlayers,
                    "memory", Json.obj("used", memUsed, "max", memMax, "usedMb", memUsed / 1048576, "maxMb", memMax / 1048576),
                    "cpu", round(cpu),
                    "entities", entities,
                    "chunks", chunks,
                    "loadedChunks", loadedChunks
            );
        }

        private static double round(double value) {
            return Math.round(value * 100.0) / 100.0;
        }
    }

    public record Audit(long time, String ip, String action, String detail, boolean ok) {
        public JsonObject toJson(long id) {
            return Json.obj(
                    "id", id,
                    "time", Instant.ofEpochMilli(time).toString(),
                    "timestamp", time,
                    "ip", ip,
                    "action", action,
                    "detail", detail,
                    "ok", ok
            );
        }
    }

    public final RingBuffer<ChatMsg> chat;
    public final RingBuffer<LogLine> logs;
    public final RingBuffer<Event> events;
    public final RingBuffer<Sample> metrics;
    public final RingBuffer<Audit> audit;

    public final long startedAt = System.currentTimeMillis();
    private volatile Sample lastSample;
    private volatile java.util.Map<String, Long> worldSizes = java.util.Map.of();

    public State(Settings settings) {
        this.chat = new RingBuffer<>(settings.chatBuffer);
        this.logs = new RingBuffer<>(settings.logBuffer);
        this.events = new RingBuffer<>(settings.eventBuffer);
        this.metrics = new RingBuffer<>(Math.max(60, (settings.metricsHistoryMinutes * 60) / Math.max(1, settings.metricsInterval)));
        this.audit = new RingBuffer<>(settings.auditBuffer);
    }

    public void lastSample(Sample sample) {
        this.lastSample = sample;
    }

    public Sample lastSample() {
        return lastSample;
    }

    /** World folder sizes in bytes, refreshed in the background; -1 when not measured yet. */
    public void worldSizes(java.util.Map<String, Long> sizes) {
        this.worldSizes = sizes == null ? java.util.Map.of() : java.util.Map.copyOf(sizes);
    }

    public long worldSize(String name) {
        Long size = worldSizes.get(name);
        return size == null ? -1 : size;
    }

    public void audit(String ip, String action, String detail, boolean ok) {
        audit.add(new Audit(System.currentTimeMillis(), ip, action,
                detail == null ? null : detail.substring(0, Math.min(detail.length(), 512)), ok));
    }

    public long uptimeMillis() {
        return System.currentTimeMillis() - startedAt;
    }

    public static double processCpuLoad() {
        try {
            java.lang.management.OperatingSystemMXBean bean = ManagementFactory.getOperatingSystemMXBean();
            if (bean instanceof com.sun.management.OperatingSystemMXBean sun) {
                double load = sun.getProcessCpuLoad();
                if (load >= 0) {
                    return load * 100.0;
                }
            }
        } catch (Throwable ignored) {
            // not available on this JVM
        }
        return -1;
    }
}
