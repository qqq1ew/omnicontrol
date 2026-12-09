package dev.servercontrol;

import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.scheduler.BukkitTask;

import java.util.logging.Level;

/**
 * Collects one sample every N seconds (TPS, MSPT, memory, players, entities)
 * and pushes it to the history buffer and the live event stream.
 */
public final class MetricsCollector {

    private final ServerControlPlugin plugin;
    private final State state;
    private BukkitTask task;
    private long lastHeavySample;
    private int entities;
    private int chunks;

    public MetricsCollector(ServerControlPlugin plugin) {
        this.plugin = plugin;
        this.state = plugin.state();
    }

    public void start() {
        stop();
        long period = Math.max(1, plugin.settings().metricsInterval) * 20L;
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::sample, 20L, period);
    }

    public void stop() {
        if (task != null) {
            task.cancel();
            task = null;
        }
    }

    private void sample() {
        try {
            Server server = Bukkit.getServer();
            double[] tps = plugin.tps().tps();
            Runtime runtime = Runtime.getRuntime();
            long used = runtime.totalMemory() - runtime.freeMemory();
            long max = runtime.maxMemory();

            long now = System.currentTimeMillis();
            if (now - lastHeavySample >= 60_000L) {
                lastHeavySample = now;
                int entityCount = 0;
                int chunkCount = 0;
                for (World world : server.getWorlds()) {
                    entityCount += world.getEntities().size();
                    chunkCount += world.getLoadedChunks().length;
                }
                entities = entityCount;
                chunks = chunkCount;
            }

            State.Sample sample = new State.Sample(
                    now,
                    tps.length > 0 ? tps[0] : 20,
                    tps.length > 1 ? tps[1] : 20,
                    tps.length > 2 ? tps[2] : 20,
                    plugin.tps().mspt(),
                    server.getOnlinePlayers().size(),
                    server.getMaxPlayers(),
                    used,
                    max,
                    State.processCpuLoad(),
                    entities,
                    chunks,
                    chunks
            );
            state.metrics.add(sample);
            state.lastSample(sample);
            plugin.events().broadcast("status", sample.toJson());
        } catch (Throwable t) {
            plugin.getLogger().log(Level.FINE, "Metrics sample failed", t);
        }
    }
}
