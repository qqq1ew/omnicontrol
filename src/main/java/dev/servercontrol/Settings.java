package dev.servercontrol;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Typed view of config.yml.
 */
public final class Settings {

    public String token = "";
    public String readonlyToken = "";

    /** auto = the machine's locale; a code such as ru picks plugins/ServerControl/lang/ru.yml. */
    public String language = "auto";

    public boolean httpEnabled = true;
    public String bind = "127.0.0.1";
    public int port = 8734;
    public boolean tlsEnabled = false;
    public int tlsPort = 8443;
    public String tlsBind = "";
    public String keystore = "";
    public String keystorePassword = "";
    public List<String> tlsNames = new ArrayList<>();
    public List<String> allowedIps = new ArrayList<>();
    public int rateLimitPerSecond = 30;
    public boolean dashboard = true;
    public int maxEventStreams = 25;
    public boolean trustProxy = false;

    public int mainThreadTimeout = 15;

    public int chatBuffer = 1000;
    public int logBuffer = 2000;
    public int eventBuffer = 1000;
    public int auditBuffer = 1000;

    public boolean logCapture = true;
    public String logLevel = "INFO";

    public int metricsInterval = 5;
    public int metricsHistoryMinutes = 180;

    public boolean trackCommands = true;
    public boolean trackDeaths = true;
    public boolean trackJoins = true;

    public boolean anticheat = true;
    public int anticheatMarkScore = 3;
    public double anticheatReach = 3.9;
    public double anticheatAngle = 100;
    public int anticheatMaxBreaks = 30;

    public boolean allowStop = false;
    public boolean allowOp = true;

    public Webhooks.Config webhooks = new Webhooks.Config();

    public static Settings load(FileConfiguration config) {
        Settings s = new Settings();
        s.token = trim(config.getString("token", ""));
        s.readonlyToken = trim(config.getString("readonly-token", ""));
        s.language = trim(config.getString("language", "auto"));
        if (s.language.isEmpty()) {
            s.language = "auto";
        }

        s.httpEnabled = config.getBoolean("http.enabled", true);
        s.bind = config.getString("http.bind", "127.0.0.1");
        s.port = clamp(config.getInt("http.port", 8734), 1, 65535);
        s.tlsEnabled = config.getBoolean("http.tls.enabled", true);
        s.tlsPort = clamp(config.getInt("http.tls.port", 8443), 1, 65535);
        s.tlsBind = trim(config.getString("http.tls.bind", ""));
        s.keystore = config.getString("http.tls.keystore", "");
        s.keystorePassword = config.getString("http.tls.keystore-password", "");
        s.tlsNames = new ArrayList<>();
        for (String name : config.getStringList("http.tls.names")) {
            if (name != null && !name.isBlank()) {
                s.tlsNames.add(name.trim());
            }
        }
        s.allowedIps = new ArrayList<>();
        for (String ip : config.getStringList("http.allowed-ips")) {
            if (ip != null && !ip.isBlank()) {
                s.allowedIps.add(ip.trim());
            }
        }
        s.rateLimitPerSecond = clamp(config.getInt("http.rate-limit-per-second", 30), 1, 1000);
        s.dashboard = config.getBoolean("http.dashboard", true);
        s.maxEventStreams = clamp(config.getInt("http.max-event-streams", 25), 1, 500);
        s.trustProxy = config.getBoolean("http.trust-proxy", false);
        s.mainThreadTimeout = clamp(config.getInt("http.main-thread-timeout-seconds", 15), 1, 120);

        s.chatBuffer = clamp(config.getInt("buffers.chat", 1000), 10, 100000);
        s.logBuffer = clamp(config.getInt("buffers.logs", 2000), 10, 100000);
        s.eventBuffer = clamp(config.getInt("buffers.events", 1000), 10, 100000);
        s.auditBuffer = clamp(config.getInt("buffers.audit", 1000), 10, 100000);

        s.logCapture = config.getBoolean("logs.enabled", true);
        s.logLevel = config.getString("logs.level", "INFO").toUpperCase(Locale.ROOT);

        s.metricsInterval = clamp(config.getInt("metrics.interval-seconds", 5), 1, 300);
        s.metricsHistoryMinutes = clamp(config.getInt("metrics.history-minutes", 180), 1, 10080);

        s.trackCommands = config.getBoolean("events.track-commands", true);
        s.trackDeaths = config.getBoolean("events.track-deaths", true);
        s.trackJoins = config.getBoolean("events.track-joins", true);

        s.anticheat = config.getBoolean("anticheat.enabled", true);
        s.anticheatMarkScore = clamp(config.getInt("anticheat.mark-at", 3), 1, 99);
        s.anticheatReach = clampDouble(config.getDouble("anticheat.reach-blocks", 3.9), 2.5, 8.0);
        s.anticheatAngle = clampDouble(config.getDouble("anticheat.angle-degrees", 100), 30, 180);
        s.anticheatMaxBreaks = clamp(config.getInt("anticheat.max-block-breaks", 30), 5, 200);

        s.allowStop = config.getBoolean("danger.allow-stop", false);
        s.allowOp = config.getBoolean("danger.allow-op", true);

        ConfigurationSection wh = config.getConfigurationSection("webhooks");
        if (wh != null) {
            s.webhooks.discord.enabled = wh.getBoolean("discord.enabled", false);
            s.webhooks.discord.url = wh.getString("discord.url", "");
            s.webhooks.discord.username = wh.getString("discord.username", "Minecraft");
            s.webhooks.discord.events = events(wh, "discord.events");

            s.webhooks.telegram.enabled = wh.getBoolean("telegram.enabled", false);
            s.webhooks.telegram.botToken = wh.getString("telegram.bot-token", "");
            s.webhooks.telegram.chatId = wh.getString("telegram.chat-id", "");
            s.webhooks.telegram.events = events(wh, "telegram.events");

            s.webhooks.generic.enabled = wh.getBoolean("generic.enabled", false);
            s.webhooks.generic.url = wh.getString("generic.url", "");
            s.webhooks.generic.secret = wh.getString("generic.secret", "");
            s.webhooks.generic.events = events(wh, "generic.events");
        }
        return s;
    }

    private static List<String> events(ConfigurationSection section, String path) {
        List<String> list = section.getStringList(path);
        if (list.isEmpty()) {
            return new ArrayList<>(List.of("chat", "join", "quit", "death"));
        }
        List<String> result = new ArrayList<>();
        for (String s : list) {
            if (s != null && !s.isBlank()) {
                result.add(s.trim().toLowerCase(Locale.ROOT));
            }
        }
        return result;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double clampDouble(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    public boolean hasReadonlyToken() {
        return readonlyToken != null && !readonlyToken.isBlank();
    }
}
