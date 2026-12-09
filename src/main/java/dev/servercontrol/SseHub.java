package dev.servercontrol;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Server-Sent-Events fan out. Clients subscribe with a set of event types and
 * receive {@code event: type\ndata: json\n\n} frames until they disconnect.
 */
public final class SseHub implements AutoCloseable {

    public static final Set<String> KNOWN_TYPES = Set.of(
            "chat", "command", "join", "quit", "death", "log", "status", "audit", "console");

    private static final Logger LOG = Logger.getLogger("Server Control");

    public static final class Subscriber {
        private final String id;
        private final Set<String> types;
        private final OutputStream out;
        private final ArrayDeque<String> queue = new ArrayDeque<>(256);
        private final CountDownLatch closed = new CountDownLatch(1);
        private boolean dead;

        Subscriber(String id, Set<String> types, OutputStream out) {
            this.id = id;
            this.types = types;
            this.out = out;
        }

        public CountDownLatch closedLatch() {
            return closed;
        }

        public boolean isClosed() {
            return dead;
        }

        synchronized boolean wants(String type) {
            return types.isEmpty() || types.contains(type);
        }

        synchronized void enqueue(String frame) {
            if (dead) {
                return;
            }
            if (queue.size() >= 256) {
                queue.removeFirst();
            }
            queue.addLast(frame);
        }

        synchronized ArrayDeque<String> drain() {
            ArrayDeque<String> copy = new ArrayDeque<>(queue);
            queue.clear();
            return copy;
        }

        synchronized void kill() {
            dead = true;
            closed.countDown();
        }

        void sendRaw(String text) throws IOException {
            synchronized (out) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        }
    }

    private final Map<String, Subscriber> subscribers = new ConcurrentHashMap<>();
    private final ScheduledExecutorService executor;
    private final AtomicLong seq = new AtomicLong();
    private final int maxSubscribers;

    public SseHub(int maxSubscribers) {
        this.maxSubscribers = maxSubscribers;
        this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "ServerControl-SSE");
            t.setDaemon(true);
            return t;
        });
        this.executor.scheduleAtFixedRate(this::flush, 200, 200, TimeUnit.MILLISECONDS);
        this.executor.scheduleAtFixedRate(this::heartbeat, 15, 15, TimeUnit.SECONDS);
    }

    public Subscriber subscribe(OutputStream out, Set<String> types) {
        if (subscribers.size() >= maxSubscribers) {
            throw new ApiException(503, Lang.tr("api_streams"));
        }
        String id = "s" + seq.incrementAndGet();
        Subscriber sub = new Subscriber(id, types, out);
        subscribers.put(id, sub);
        return sub;
    }

    public void unsubscribe(Subscriber subscriber) {
        subscriber.kill();
    }

    public int subscriberCount() {
        return subscribers.size();
    }

    public void broadcast(String type, com.google.gson.JsonElement payload) {
        broadcast(type, payload.toString());
    }

    public void broadcast(String type, String json) {
        if (subscribers.isEmpty()) {
            return;
        }
        String frame = "event: " + type + "\ndata: " + json + "\n\n";
        for (Subscriber sub : subscribers.values()) {
            if (sub.wants(type)) {
                sub.enqueue(frame);
            }
        }
    }

    /** Writes pending frames to every connected client. */
    private void flush() {
        for (Map.Entry<String, Subscriber> entry : subscribers.entrySet()) {
            Subscriber sub = entry.getValue();
            if (sub.isClosed()) {
                subscribers.remove(entry.getKey());
                continue;
            }
            ArrayDeque<String> pending = sub.drain();
            if (pending.isEmpty()) {
                continue;
            }
            try {
                for (String frame : pending) {
                    sub.sendRaw(frame);
                }
            } catch (IOException | RuntimeException e) {
                subscribers.remove(entry.getKey());
                sub.kill();
                try {
                    sub.out.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private void heartbeat() {
        for (Map.Entry<String, Subscriber> entry : subscribers.entrySet()) {
            Subscriber sub = entry.getValue();
            try {
                sub.sendRaw(": ping " + System.currentTimeMillis() + "\n\n");
            } catch (IOException | RuntimeException e) {
                subscribers.remove(entry.getKey());
                sub.kill();
            }
        }
    }

    public static Set<String> parseTypes(String raw) {
        Set<String> types = new LinkedHashSet<>();
        if (raw == null || raw.isBlank() || raw.equalsIgnoreCase("all")) {
            return types;
        }
        for (String part : raw.split(",")) {
            String type = part.trim().toLowerCase(Locale.ROOT);
            if (!type.isEmpty() && KNOWN_TYPES.contains(type)) {
                types.add(type);
            }
        }
        return types;
    }

    @Override
    public void close() {
        executor.shutdownNow();
        for (Subscriber sub : subscribers.values()) {
            sub.kill();
            try {
                sub.out.close();
            } catch (IOException ignored) {
            }
        }
        subscribers.clear();
    }

    public static void log(Level level, String message) {
        LOG.log(level, message);
    }
}
