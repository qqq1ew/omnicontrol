package dev.servercontrol;

import com.google.gson.JsonObject;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Forwards server events (chat, joins, deaths, ...) to Discord, Telegram or any
 * other HTTP endpoint. Everything is fire and forget: the game is never blocked.
 */
public final class Webhooks {

    public static final class Discord {
        public boolean enabled;
        public String url = "";
        public String username = "Minecraft";
        public List<String> events = new ArrayList<>();
    }

    public static final class Telegram {
        public boolean enabled;
        public String botToken = "";
        public String chatId = "";
        public List<String> events = new ArrayList<>();
    }

    public static final class Generic {
        public boolean enabled;
        public String url = "";
        public String secret = "";
        public List<String> events = new ArrayList<>();
    }

    public static final class Config {
        public Discord discord = new Discord();
        public Telegram telegram = new Telegram();
        public Generic generic = new Generic();

        public boolean anyEnabled() {
            return discord.enabled || telegram.enabled || generic.enabled;
        }
    }

    private final Config config;
    private final Logger logger;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private final Gate gate = new Gate(10);

    public Webhooks(Config config, Logger logger) {
        this.config = config;
        this.logger = logger;
    }

    public boolean enabled() {
        return config.anyEnabled();
    }

    public void send(String type, String text, JsonObject data) {
        if (!config.anyEnabled()) {
            return;
        }
        if (!gate.allow()) {
            return;
        }
        String message = text == null ? "" : text;
        if (config.discord.enabled && accepts(config.discord.events, type)) {
            sendDiscord(message, data);
        }
        if (config.telegram.enabled && accepts(config.telegram.events, type)) {
            sendTelegram(message);
        }
        if (config.generic.enabled && accepts(config.generic.events, type)) {
            sendGeneric(type, message, data);
        }
    }

    private static boolean accepts(List<String> events, String type) {
        return events != null && (events.contains("*") || events.contains(type));
    }

    private void sendDiscord(String text, JsonObject data) {
        if (!secure(config.discord.url, "discord")) {
            return;
        }
        JsonObject payload = Json.obj(
                "content", Util.truncate(text, 1900),
                "username", config.discord.username == null ? "Minecraft" : config.discord.username
        );
        postJson(config.discord.url, payload, "discord");
    }

    private void sendTelegram(String text) {
        if (config.telegram.botToken == null || config.telegram.botToken.isBlank()
                || config.telegram.chatId == null || config.telegram.chatId.isBlank()) {
            return;
        }
        String body = "chat_id=" + encode(config.telegram.chatId)
                + "&disable_web_page_preview=true"
                + "&text=" + encode(Util.truncate(text, 4000));
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("https://api.telegram.org/bot" + config.telegram.botToken + "/sendMessage"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        send(request, "telegram");
    }

    private void sendGeneric(String type, String text, JsonObject data) {
        if (!secure(config.generic.url, "generic")) {
            return;
        }
        JsonObject payload = Json.obj(
                "type", type,
                "text", text,
                "time", java.time.Instant.now().toString(),
                "data", data
        );
        postJson(config.generic.url, payload, "generic");
    }

    /** Webhooks carry chat, commands and a secret; never let them go unencrypted. */
    private boolean secure(String url, String target) {
        if (url == null || url.isBlank()) {
            return false;
        }
        if (!url.toLowerCase(Locale.ROOT).startsWith("https://")) {
            logger.warning("Webhook " + target + " is not https:// — refused, its secret would travel unencrypted");
            return false;
        }
        return true;
    }

    private void postJson(String url, JsonObject payload, String target) {
        HttpRequest request;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "Server Control");
            if (target.equals("generic") && config.generic.secret != null && !config.generic.secret.isBlank()) {
                builder.header("X-ServerControl-Secret", config.generic.secret);
            }
            request = builder.POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8)).build();
        } catch (Exception e) {
            logger.log(Level.WARNING, "Webhook URL for " + target + " is invalid", e);
            return;
        }
        send(request, target);
    }

    private void send(HttpRequest request, String target) {
        http.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                .orTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .thenAccept(response -> {
                    if (response.statusCode() >= 300) {
                        logger.warning("Webhook " + target + " answered HTTP " + response.statusCode());
                    }
                })
                .exceptionally(error -> {
                    logger.log(Level.FINE, "Webhook " + target + " failed", error);
                    return null;
                });
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** Crude but effective flood protection so a busy chat cannot spam request queues. */
    private static final class Gate {
        private final int perSecond;
        private long windowStart = System.currentTimeMillis();
        private int count;

        Gate(int perSecond) {
            this.perSecond = perSecond;
        }

        synchronized boolean allow() {
            long now = System.currentTimeMillis();
            if (now - windowStart >= 1000) {
                windowStart = now;
                count = 0;
            }
            if (count >= perSecond) {
                return false;
            }
            count++;
            return true;
        }
    }

    public static List<String> splitEvents(String raw) {
        if (raw == null || raw.isBlank()) {
            return new ArrayList<>(List.of("chat", "join", "quit", "death"));
        }
        return Arrays.stream(raw.split(","))
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .filter(s -> !s.isEmpty())
                .toList();
    }
}
