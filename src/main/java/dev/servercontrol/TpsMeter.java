package dev.servercontrol;

import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * Works out TPS and MSPT on servers that do not report them (Spigot and
 * CraftBukkit); on Paper the server's own numbers are used directly and no
 * task is scheduled at all.
 *
 * <p>The fallback counts how often a task that is scheduled every tick actually
 * runs: if the server keeps up there are twenty runs per second, if it lags
 * there are fewer. That is the same TPS players feel. MSPT is then the average
 * time between two ticks (about 50 on a healthy server).</p>
 */
public final class TpsMeter {

    private static final int CAPACITY = 20 * 15 * 60 + 40;
    private static final long[] WINDOWS = {60, 300, 900};

    private final long[] ticks = new long[CAPACITY];
    private int size;
    private int next;
    private int countdown;
    private BukkitTask task;
    private double[] current = {20, 20, 20};
    private double mspt = 50;

    public void start(JavaPlugin plugin) {
        stop();
        if (Compat.tps() != null) {
            return; // Paper measures TPS itself
        }
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    public void stop() {
        if (task != null) {
            task.cancel();
            task = null;
        }
    }

    /** 1, 5 and 15 minute TPS, like Paper reports them. */
    public double[] tps() {
        double[] paper = Compat.tps();
        return paper != null ? paper : current;
    }

    /** Average tick time in milliseconds; Paper's number when it has one. */
    public double mspt() {
        Double paper = Compat.mspt();
        return paper != null ? paper : mspt;
    }

    private void tick() {
        long now = System.nanoTime();
        ticks[next] = now;
        next = (next + 1) % CAPACITY;
        if (size < CAPACITY) {
            size++;
        }
        if (--countdown > 0) {
            return;
        }
        countdown = 20; // once a second is enough
        recalculate(now);
    }

    private void recalculate(long now) {
        double[] result = new double[WINDOWS.length];
        for (int i = 0; i < WINDOWS.length; i++) {
            long from = now - WINDOWS[i] * 1_000_000_000L;
            int count = 0;
            long oldest = now;
            for (int n = 0; n < size; n++) {
                long time = ticks[(next - 1 - n + CAPACITY * 2) % CAPACITY];
                if (time < from) {
                    break;
                }
                count++;
                oldest = time;
            }
            double span = Math.min(WINDOWS[i], (now - oldest) / 1_000_000_000.0);
            result[i] = span <= 0.05 ? 20 : Math.min(20, count / span);
        }
        current = result;

        int samples = Math.min(size, 100);
        if (samples > 1) {
            long newest = ticks[(next - 1 + CAPACITY) % CAPACITY];
            long oldest = ticks[(next - samples + CAPACITY * 2) % CAPACITY];
            mspt = (newest - oldest) / 1_000_000.0 / (samples - 1);
        }
    }
}
