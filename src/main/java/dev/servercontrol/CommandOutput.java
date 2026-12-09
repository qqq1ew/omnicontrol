package dev.servercontrol;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Runs a command and collects the text it produces.
 *
 * <p>Paper dispatches commands only for "vanilla" senders (a player, the
 * console, a command block, rcon or an entity), so a custom capturing
 * {@link org.bukkit.command.CommandSender} is rejected with
 * "Cannot make ... a vanilla command listener". The console sender is used
 * instead, and its feedback is picked up in two places:</p>
 *
 * <ul>
 *   <li>{@code System.out} — where the Bukkit console sender prints its
 *       lines (plugin commands, /tps and friends);</li>
 *   <li>the plugin's own console log buffer — where the server logs the
 *       feedback of vanilla commands such as /list or /say.</li>
 * </ul>
 */
public final class CommandOutput {

    private static final Pattern ANSI = Pattern.compile("\u001B\\[[0-9;]*[A-Za-z]");
    private static final int MAX_LINES = 400;
    private static final long MAX_WAIT_MS = 600;
    private static final long QUIET_MS = 120;
    private static final long POLL_MS = 20;

    /** A command to run; returning false means "unknown command / no permission". */
    public interface Body {
        boolean run() throws Exception;
    }

    public record Result(boolean success, List<String> lines) {
        public String text() {
            return String.join("\n", lines);
        }
    }

    /**
     * What a command produced while it ran on the main thread. The log buffer is
     * read later (see {@link #finish}), because Paper's console feedback can be
     * appended by an async logger a moment after the command returns.
     */
    public record Partial(boolean success, long before, String stdout) {
    }

    private CommandOutput() {
    }

    /** Runs the command on the calling (main) thread, capturing {@code System.out}. */
    public static Partial execute(Body body, State state) throws Exception {
        PrintStream original = System.out;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        PrintStream tee = new PrintStream(new OutputStream() {
            @Override
            public void write(int b) {
                original.write(b);
                buffer.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                original.write(b, off, len);
                buffer.write(b, off, len);
            }

            @Override
            public void flush() {
                original.flush();
            }
        }, true, StandardCharsets.UTF_8);

        long before = state.logs.lastId();
        boolean success;
        try {
            System.setOut(tee);
            success = body.run();
        } finally {
            tee.flush();
            System.setOut(original);
        }
        return new Partial(success, before, buffer.toString(StandardCharsets.UTF_8));
    }

    /**
     * Collects the result. Must run off the main thread: it briefly waits for
     * async log lines to arrive (a couple of ticks at most), so a console
     * command's output is not lost.
     */
    public static Result finish(Partial partial, State state) {
        List<RingBuffer.Item<State.LogLine>> items = waitForLogs(partial.before(), state);
        List<String> lines = new ArrayList<>();
        for (String raw : partial.stdout().split("\\R")) {
            add(lines, raw);
        }
        for (RingBuffer.Item<State.LogLine> item : items) {
            State.LogLine line = item.value();
            if (isBackgroundNoise(line.logger())) {
                continue;
            }
            add(lines, line.message());
        }
        return new Result(partial.success(), trim(lines));
    }

    /**
     * Waits until the log has new lines and has gone quiet for a moment.
     * Polls for at most {@link #MAX_WAIT_MS}, so a silent command does not stall
     * the caller for long.
     */
    private static List<RingBuffer.Item<State.LogLine>> waitForLogs(long before, State state) {
        long start = System.nanoTime();
        long lastChange = start;
        int seen = -1;
        List<RingBuffer.Item<State.LogLine>> items = List.of();
        while (true) {
            items = state.logs.since(before, MAX_LINES);
            if (items.size() != seen) {
                seen = items.size();
                lastChange = System.nanoTime();
            }
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            long quietMs = (System.nanoTime() - lastChange) / 1_000_000L;
            if (elapsedMs >= MAX_WAIT_MS) {
                break;
            }
            if (seen > 0 && quietMs >= QUIET_MS) {
                break;
            }
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return items;
    }

    /**
     * Loggers that keep talking in the background and have nothing to do with a
     * console command's result. Command feedback itself is logged by
     * {@code net.minecraft.server.*}, {@code Minecraft} or the root logger, and
     * plugin commands by their plugin's logger, so everything else is kept.
     */
    private static boolean isBackgroundNoise(String logger) {
        if (logger == null || logger.isEmpty()) {
            return false;
        }
        String l = logger.toLowerCase(Locale.ROOT);
        return l.startsWith("spark")
                || l.startsWith("bstats")
                || l.startsWith("protocollib")
                || l.startsWith("viaversion")
                || l.startsWith("com.destroystokyo.paper")
                || l.startsWith("io.papermc.paper.console");
    }

    private static void add(List<String> lines, String raw) {
        if (raw == null) {
            return;
        }
        for (String part : ANSI.matcher(raw).replaceAll("").split("\\R")) {
            String clean = part.strip();
            if (clean.isEmpty()) {
                continue;
            }
            clean = stripPrefix(clean);
            if (clean.isEmpty() || (!lines.isEmpty() && lines.get(lines.size() - 1).equals(clean))) {
                continue;
            }
            lines.add(clean);
        }
    }

    /** Drops the "thread/level:" and "HH:mm:ss LEVEL:" prefixes the server adds. */
    private static String stripPrefix(String clean) {
        if (clean.startsWith("[Server thread/") || clean.startsWith("[Server/")
                || clean.startsWith("[Async Chat Thread") || clean.startsWith("[Craft Scheduler")) {
            int end = clean.indexOf("]:");
            if (end > 0) {
                return clean.substring(end + 2).strip();
            }
        }
        if (clean.startsWith("[") && clean.contains(" INFO]: ")) {
            return clean.substring(clean.indexOf(" INFO]: ") + 7).strip();
        }
        if (clean.startsWith("[") && clean.contains(" WARN]: ")) {
            return clean.substring(clean.indexOf(" WARN]: ") + 7).strip();
        }
        return clean;
    }

    private static List<String> trim(List<String> lines) {
        int size = Math.min(lines.size(), MAX_LINES);
        return new ArrayList<>(lines.subList(0, size));
    }
}
