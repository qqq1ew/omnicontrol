package dev.servercontrol;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The HTTP/JSON API and the built in dashboard.
 */
public final class ApiServer implements AutoCloseable {

    private static final int MAX_BODY_BYTES = 64 * 1024;

    private final Host host;
    private final Settings settings;
    private final State state;
    private final SseHub hub;
    private final Api api;
    private final Webhooks webhooks;

    private final List<Route> routes = new ArrayList<>();
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final AtomicLong requests = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();

    private final List<HttpServer> servers = new ArrayList<>();
    private final Map<String, Download> downloads = new ConcurrentHashMap<>();
    private Tls tls;
    private ExecutorService executor;
    private String dashboardTemplate = "";
    private final Map<String, String> dashboards = new LinkedHashMap<>();
    private String openapiYaml = "";

    private enum Role {NONE, READONLY, ADMIN}

    private interface Handler {
        JsonElement handle(Ctx ctx) throws Exception;
    }

    private record Route(String method, Pattern pattern, List<String> names, Handler handler, boolean write) {
    }

    /** A one-time link the widget's curl can fetch without carrying the API token. */
    private record Download(long expires, String source, String level, String filter, int limit) {
    }

    private static final class Bucket {
        double tokens;
        long lastRefill;

        Bucket(double tokens) {
            this.tokens = tokens;
            this.lastRefill = System.nanoTime();
        }

        synchronized boolean take(double ratePerSecond, double burst) {
            long now = System.nanoTime();
            double elapsed = (now - lastRefill) / 1_000_000_000.0;
            lastRefill = now;
            tokens = Math.min(burst, tokens + elapsed * ratePerSecond);
            if (tokens < 1.0) {
                return false;
            }
            tokens -= 1.0;
            return true;
        }
    }

    public static final class Ctx {
        private final Map<String, String> params;
        private final JsonObject body;
        private final String ip;
        private final String method;
        private final String path;
        private final Map<String, List<String>> query;
        private String role = "admin";

        Ctx(Map<String, String> params, JsonObject body, String ip, String method, String path, Map<String, List<String>> query) {
            this.params = params;
            this.body = body;
            this.ip = ip;
            this.method = method;
            this.path = path;
            this.query = query;
        }

        public String role() {
            return role;
        }

        public String ip() {
            return ip;
        }

        public String method() {
            return method;
        }

        public String path() {
            return path;
        }

        public String param(String name) {
            String value = params.get(name);
            if (value == null) {
                throw ApiException.badRequest(Lang.tr("api_missing_path", "name", name));
            }
            return value;
        }

        public String bodyRaw() {
            return body.toString();
        }

        public String query(String name, String fallback) {
            List<String> values = query.get(name);
            return values == null || values.isEmpty() ? fallback : values.get(0);
        }

        public int queryInt(String name, int fallback) {
            String raw = query(name, null);
            if (raw == null || raw.isBlank()) {
                return fallback;
            }
            try {
                return Integer.parseInt(raw.trim());
            } catch (NumberFormatException e) {
                throw ApiException.badRequest(Lang.tr("api_bad_number", "name", name));
            }
        }

        public long queryLong(String name, long fallback) {
            String raw = query(name, null);
            if (raw == null || raw.isBlank()) {
                return fallback;
            }
            try {
                return Long.parseLong(raw.trim());
            } catch (NumberFormatException e) {
                throw ApiException.badRequest(Lang.tr("api_bad_number", "name", name));
            }
        }

        public boolean has(String name) {
            return body.has(name) && !body.get(name).isJsonNull();
        }

        public String optional(String name) {
            return has(name) ? body.get(name).getAsString() : null;
        }

        public String str(String name) {
            String value = optional(name);
            if (value == null || value.isBlank()) {
                throw ApiException.badRequest(Lang.tr("api_required_field", "name", name));
            }
            return value;
        }

        public String str(String name, String fallback) {
            String value = optional(name);
            return value == null || value.isBlank() ? fallback : value;
        }

        public int num(String name, int fallback) {
            return has(name) ? body.get(name).getAsInt() : fallback;
        }

        public double dec(String name, double fallback) {
            return has(name) ? body.get(name).getAsDouble() : fallback;
        }

        public boolean bool(String name, boolean fallback) {
            return has(name) ? body.get(name).getAsBoolean() : fallback;
        }
    }

    public ApiServer(Host host, Settings settings, State state, SseHub hub, Api api, Webhooks webhooks) {
        this.host = host;
        this.settings = settings;
        this.state = state;
        this.hub = hub;
        this.api = api;
        this.webhooks = webhooks;
        registerRoutes();
        loadResources();
    }

    // ------------------------------------------------------------------ setup

    private void loadResources() {
        dashboardTemplate = readResource("dashboard.html");
        openapiYaml = readResource("openapi.yaml");
        dashboards.clear();
        for (String code : Lang.available()) {
            dashboards.put(code, renderDashboard(code));
        }
    }

    /**
     * Re-renders the dashboard after the language files changed, without
     * touching the listener: a language added with a file in lang/ shows up
     * immediately, and an API request that changes the language still gets its
     * answer (restarting the listener would drop it).
     */
    public void reloadLanguages() {
        loadResources();
    }
    
    /**
     * Fills the dashboard template for one language. {@code {{t:key}}} is text
     * (HTML-escaped), {{@code {{j:key}}}} a complete JavaScript string literal,
     * and the other placeholders are the language picker and its dictionary.
     */
    private String renderDashboard(String code) {
        Map<String, String> dictionary = Lang.dictionary(code);
        com.google.gson.Gson gson = new com.google.gson.Gson();
        String i18nJson = gson.toJson(dictionary).replace("</", "<\\/");
        List<Map<String, String>> languages = new ArrayList<>();
        for (Map.Entry<String, String> entry : Lang.availableNamed()) {
            languages.add(Map.of("code", entry.getKey(), "name", entry.getValue()));
        }
        String languagesJson = gson.toJson(languages).replace("</", "<\\/");
        StringBuilder options = new StringBuilder();
        for (Map.Entry<String, String> entry : Lang.availableNamed()) {
            options.append("<option value=\"")
                    .append(escapeHtml(entry.getKey()))
                    .append("\"")
                    .append(entry.getKey().equals(code) ? " selected" : "")
                    .append(">")
                    .append(escapeHtml(entry.getValue()))
                    .append("</option>");
        }
        Matcher matcher = Pattern.compile("\\{\\{(t|h|j):([A-Za-z0-9_]+)\\}\\}").matcher(dashboardTemplate);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String value = dictionary.getOrDefault(matcher.group(2), matcher.group(2));
            String replacement = switch (matcher.group(1)) {
                case "t" -> escapeHtml(value);
                case "h" -> value; // a translation may carry markup such as <code>
                default -> gson.toJson(value).replace("</", "<\\/");
            };
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString()
                .replace("{{lang_code}}", escapeHtml(code))
                .replace("{{i18n_json}}", i18nJson)
                .replace("{{languages_json}}", languagesJson)
                .replace("{{lang_options}}", options.toString());
    }

    private static String escapeHtml(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private String readResource(String name) {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(name)) {
            if (in == null) {
                host.logger().warning("Bundled resource " + name + " is missing");
                return "";
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            host.logger().log(Level.WARNING, "Could not read bundled resource " + name, e);
            return "";
        }
    }

    public void start() throws Exception {
        executor = Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "ServerControl-HTTP");
            thread.setDaemon(true);
            return thread;
        });

        if (settings.tlsEnabled) {
            try {
                if (settings.tlsPort == settings.port && sameBind(settings.bind, settings.tlsBind)) {
                    throw new IllegalStateException("http.port and http.tls.port are both " + settings.port
                            + "; give HTTPS a port of its own, e.g. 8443");
                }
                tls = Tls.loadOrCreate(keystorePath(), settings.keystorePassword, settings.tlsNames, host.logger());
                HttpsServer https = HttpsServer.create(
                        new InetSocketAddress(bindForTls(), settings.tlsPort), 0);
                https.setHttpsConfigurator(new HttpsConfigurator(tls.context()));
                listen(https);
            } catch (Exception e) {
                tls = null;
                host.logger().severe("HTTPS is off: " + e.getMessage());
                host.logger().severe("Plain HTTP keeps working; delete plugins/ServerControl/keystore.p12 to have a new certificate made");
            }
        }

        HttpServer http = HttpServer.create(new InetSocketAddress(settings.bind, settings.port), 0);
        listen(http);
        if (tls != null && !isLoopback(settings.bind)) {
            host.logger().warning("Plain HTTP on " + settings.bind + ":" + settings.port
                    + " is not encrypted. The widget uses HTTPS :" + settings.tlsPort
                    + "; set http.bind: 127.0.0.1 to keep plain HTTP on this machine only.");
        }
    }

    private void listen(HttpServer server) {
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
        servers.add(server);
    }

    private String bindForTls() {
        return settings.tlsBind == null || settings.tlsBind.isBlank() ? settings.bind : settings.tlsBind;
    }

    private static boolean sameBind(String a, String b) {
        String x = a == null ? "" : a;
        String y = b == null || b.isBlank() ? x : b;
        return x.equals(y);
    }

    /** {@code plugins/ServerControl/keystore.p12} unless config.yml names another file. */
    private java.nio.file.Path keystorePath() {
        java.nio.file.Path folder = host.dataFolder();
        String name = settings.keystore == null ? "" : settings.keystore.trim();
        if (name.isEmpty()) {
            return folder.resolve("keystore.p12");
        }
        java.nio.file.Path path = java.nio.file.Path.of(name);
        return path.isAbsolute() ? path : folder.resolve(path);
    }

    public boolean tlsEnabled() {
        return tls != null;
    }

    public String tlsFingerprint() {
        return tls == null ? null : tls.fingerprint();
    }

    public String tlsFingerprintPlain() {
        return tls == null ? null : tls.fingerprintPlain();
    }

    /** {@code sha256//…} for curl's {@code --pinnedpubkey}; null when HTTPS is off. */
    public String tlsPublicKeyPin() {
        return tls == null ? null : tls.publicKeyPin();
    }

    public int tlsPort() {
        return settings.tlsPort;
    }

    public String scheme() {
        return tls != null ? "https" : "http";
    }

    public int publicPort() {
        return tls != null ? settings.tlsPort : settings.port;
    }

    public String publicUrl() {
        String host = tls != null && settings.tlsBind != null && !settings.tlsBind.isBlank()
                ? settings.tlsBind : settings.bind;
        if (host == null || host.isBlank() || host.equals("0.0.0.0") || host.equals("::")) {
            host = "localhost";
        }
        return scheme() + "://" + host + ":" + publicPort() + "/";
    }

    public long requestCount() {
        return requests.get();
    }

    public long errorCount() {
        return errors.get();
    }

    /** `/status` also says which languages exist and which one this request got. */
    private JsonObject withLanguages(JsonObject status) {
        List<Map<String, String>> languages = new ArrayList<>();
        for (Map.Entry<String, String> entry : Lang.availableNamed()) {
            languages.add(Map.of("code", entry.getKey(), "name", entry.getValue()));
        }
        status.add("languages", Json.tree(languages));
        status.addProperty("language", Lang.current());
        return status;
    }

    // ---------------------------------------------------------------- routing

    private void registerRoutes() {
        get("/api/v1", ctx -> Json.obj(
                "name", "Server Control",
                "version", host.version(),
                "server", host.serverName(),
                "auth", "Send 'Authorization: Bearer <token>' or '?token=<token>'",
                "docs", "/openapi.yaml",
                "dashboard", "/",
                "eventStream", "/api/v1/events?types=chat,join,quit,death,command,status,log",
                "endpoints", Json.array(List.of(
                        "GET  /api/v1/status",
                        "GET  /api/v1/metrics?minutes=60",
                        "GET  /api/v1/players",
                        "GET  /api/v1/players/{name}",
                        "POST /api/v1/players/{name}/kick|ban|unban|op|gamemode|teleport|give|heal|feed|clear|message",
                        "GET  /api/v1/chat?limit=100&since=0",
                        "POST /api/v1/chat",
                        "GET  /api/v1/logs?limit=200&since=0&level=INFO",
                        "GET  /api/v1/logs/export?source=buffer|file&level=INFO&q=... (a text file)",
                        "POST /api/v1/logs/download-token (one-time link for the widget)",
                        "GET  /api/v1/events/history?limit=100",
                        "GET  /api/v1/events (Server-Sent Events)",
                        "POST /api/v1/command",
                        "GET  /api/v1/worlds",
                        "POST /api/v1/worlds/{world}/time|weather|difficulty|pvp|autosave",
                        "GET  /api/v1/plugins",
                        "POST /api/v1/server/save|broadcast|reload|whitelist|stop",
                        "GET  /api/v1/whitelist",
                        "POST /api/v1/whitelist",
                        "DEL  /api/v1/whitelist/{name}",
                        "GET  /api/v1/bans",
                        "DEL  /api/v1/bans/{name}",
                        "GET  /api/v1/ops",
                        "GET  /api/v1/audit?limit=100"
                ))
        ));

        get("/api/v1/health", ctx -> Json.obj(
                "ok", true,
                "time", java.time.Instant.now().toString(),
                "uptimeSeconds", state.uptimeMillis() / 1000,
                "requests", requests.get(),
                "errors", errors.get(),
                "eventStreams", hub.subscriberCount()
        ));

        get("/api/v1/token/check", ctx -> Json.obj("ok", true, "role", ctx.role()));

        get("/api/v1/status", ctx -> withLanguages(api.status()));

        get("/api/v1/metrics", ctx -> {
            int minutes = Math.max(1, Math.min(ctx.queryInt("minutes", 60), settings.metricsHistoryMinutes));
            int needed = Math.min(20000, (minutes * 60) / Math.max(1, settings.metricsInterval) + 5);
            long from = System.currentTimeMillis() - minutes * 60_000L;
            JsonArray samples = new JsonArray();
            for (RingBuffer.Item<State.Sample> item : state.metrics.latest(needed)) {
                if (item.value().time() >= from) {
                    samples.add(item.value().toJson());
                }
            }
            return Json.obj("minutes", minutes, "intervalSeconds", settings.metricsInterval, "samples", samples);
        });

        get("/api/v1/players", ctx -> api.players());
        get("/api/v1/players/{name}", ctx -> api.player(ctx.param("name")));

        post("/api/v1/players/{name}/kick", ctx -> {
            api.kick(ctx.param("name"), ctx.str("reason", "Kicked by an operator"));
            return ok("kicked", ctx.param("name"));
        });
        post("/api/v1/players/{name}/ban", ctx -> {
            api.ban(ctx.param("name"), ctx.str("reason", "Banned by an operator"));
            return ok("banned", ctx.param("name"));
        });
        post("/api/v1/players/{name}/unban", ctx -> {
            api.unban(ctx.param("name"));
            return ok("unbanned", ctx.param("name"));
        });
        post("/api/v1/players/{name}/op", ctx -> {
            api.setOp(ctx.param("name"), ctx.bool("value", true));
            return ok("op", ctx.param("name"));
        });
        post("/api/v1/players/{name}/gamemode", ctx -> {
            api.setGameMode(ctx.param("name"), ctx.str("mode"));
            return ok("gamemode", ctx.param("name"));
        });
        post("/api/v1/players/{name}/teleport", ctx -> {
            if (ctx.has("to")) {
                api.teleportTo(ctx.param("name"), ctx.str("to"));
            } else {
                api.teleport(ctx.param("name"), ctx.str("world", "world"),
                        ctx.dec("x", 0), ctx.dec("y", 64), ctx.dec("z", 0));
            }
            return ok("teleported", ctx.param("name"));
        });
        post("/api/v1/players/{name}/give", ctx -> {
            api.give(ctx.param("name"), ctx.str("item"), ctx.num("amount", 1));
            return ok("given", ctx.param("name"));
        });
        post("/api/v1/players/{name}/heal", ctx -> {
            api.heal(ctx.param("name"));
            return ok("healed", ctx.param("name"));
        });
        post("/api/v1/players/{name}/feed", ctx -> {
            api.feed(ctx.param("name"));
            return ok("fed", ctx.param("name"));
        });
        post("/api/v1/players/{name}/clear", ctx -> {
            api.clearInventory(ctx.param("name"));
            return ok("cleared", ctx.param("name"));
        });
        post("/api/v1/players/{name}/message", ctx -> {
            api.messagePlayer(ctx.param("name"), ctx.str("message"));
            return ok("messaged", ctx.param("name"));
        });

        get("/api/v1/chat", ctx -> chatPage(ctx.queryInt("limit", 100), ctx.queryLong("since", 0)));
        post("/api/v1/chat", ctx -> {
            String message = ctx.str("message");
            if (ctx.has("player")) {
                api.messagePlayer(ctx.str("player"), message);
                return ok("message_sent", ctx.str("player"));
            }
            api.broadcast(message);
            state.chat.add(new State.ChatMsg(System.currentTimeMillis(), "server", "Server", null, message, false));
            hub.broadcast("chat", Json.obj("type", "server", "player", "Server", "message", message,
                    "time", java.time.Instant.now().toString()));
            webhooks.send("broadcast", "[Server] " + message, Json.obj("player", "Server", "message", message));
            return ok("broadcast", message);
        });

        get("/api/v1/logs", ctx -> {
            int limit = Math.max(1, Math.min(ctx.queryInt("limit", 200), 2000));
            long since = ctx.queryLong("since", 0);
            String level = ctx.query("level", null);
            String filter = ctx.query("q", null);
            JsonArray items = new JsonArray();
            for (RingBuffer.Item<State.LogLine> item : state.logs.since(since, limit)) {
                State.LogLine line = item.value();
                if (level != null && !level.isBlank()
                        && severity(line.level()) < severity(level)) {
                    continue;
                }
                if (filter != null && !filter.isBlank()
                        && !line.message().toLowerCase(Locale.ROOT).contains(filter.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                items.add(line.toJson(item.id()));
            }
            return Json.obj("items", items, "lastId", state.logs.lastId());
        });

        post("/api/v1/logs/download-token", ctx -> {
            long now = System.currentTimeMillis();
            downloads.entrySet().removeIf(entry -> entry.getValue().expires() < now);
            String code = Util.newToken();
            downloads.put(code, new Download(
                    now + 120_000L,
                    ctx.str("source", "buffer"),
                    ctx.str("level", ""),
                    ctx.str("q", ""),
                    Math.max(1, Math.min(ctx.num("limit", 100000), 100000))));
            return Json.obj(
                    "code", code,
                    "expiresIn", 120,
                    "pin", tls == null ? "" : tls.publicKeyPin());
        });

        get("/api/v1/events/history", ctx -> {
            int limit = Math.max(1, Math.min(ctx.queryInt("limit", 100), 2000));
            long since = ctx.queryLong("since", 0);
            Set<String> types = SseHub.parseTypes(ctx.query("types", null));
            JsonArray items = new JsonArray();
            for (RingBuffer.Item<State.Event> item : state.events.since(since, limit)) {
                if (types.isEmpty() || types.contains(item.value().type())) {
                    items.add(item.value().toJson(item.id()));
                }
            }
            return Json.obj("items", items, "lastId", state.events.lastId());
        });

        post("/api/v1/command", ctx -> api.command(ctx.str("command")));

        get("/api/v1/worlds", ctx -> api.worlds());
        post("/api/v1/worlds/{world}/time", ctx -> {
            api.setTime(ctx.param("world"), ctx.str("value"));
            return ok("time", ctx.param("world"));
        });
        post("/api/v1/worlds/{world}/weather", ctx -> {
            api.setWeather(ctx.param("world"), ctx.str("weather"), ctx.num("seconds", 600));
            return ok("weather", ctx.param("world"));
        });
        post("/api/v1/worlds/{world}/difficulty", ctx -> {
            api.setDifficulty(ctx.param("world"), ctx.str("difficulty"));
            return ok("difficulty", ctx.param("world"));
        });
        post("/api/v1/worlds/{world}/pvp", ctx -> {
            boolean enabled = ctx.bool("enabled", true);
            api.setPvp(ctx.param("world"), enabled);
            return Json.obj("ok", true, "pvp", enabled);
        });
        post("/api/v1/worlds/{world}/autosave", ctx -> {
            boolean enabled = ctx.bool("enabled", true);
            api.setAutoSave(ctx.param("world"), enabled);
            return Json.obj("ok", true, "autosave", enabled);
        });

        get("/api/v1/plugins", ctx -> api.plugins());

        post("/api/v1/server/save", ctx -> {
            api.saveAll();
            return ok("saved", "all worlds");
        });
        post("/api/v1/server/broadcast", ctx -> {
            api.broadcast(ctx.str("message"));
            return ok("broadcast", ctx.str("message"));
        });
        post("/api/v1/server/reload", ctx -> {
            host.reload();
            return Json.obj("ok", true, "message", "config.yml and the HTTP listener were reloaded");
        });
        post("/api/v1/server/whitelist", ctx -> {
            boolean enabled = ctx.bool("enabled", true);
            api.setWhitelist(enabled);
            return Json.obj("ok", true, "whitelist", enabled);
        });
        post("/api/v1/server/stop", ctx -> {
            api.stop(ctx.str("reason", Lang.tr("api_stop_reason")));
            return ok("stopping", "server");
        });

        get("/api/v1/whitelist", ctx -> Json.obj("items", api.whitelist()));
        post("/api/v1/whitelist", ctx -> {
            api.whitelist(ctx.str("name"), true);
            return ok("whitelisted", ctx.str("name"));
        });
        delete("/api/v1/whitelist/{name}", ctx -> {
            api.whitelist(ctx.param("name"), false);
            return ok("unwhitelisted", ctx.param("name"));
        });

        get("/api/v1/bans", ctx -> Json.obj("items", api.bans()));
        delete("/api/v1/bans/{name}", ctx -> {
            api.unban(ctx.param("name"));
            return ok("unbanned", ctx.param("name"));
        });
        get("/api/v1/ops", ctx -> Json.obj("items", api.ops()));

        get("/api/v1/audit", ctx -> {
            int limit = Math.max(1, Math.min(ctx.queryInt("limit", 100), 1000));
            JsonArray items = new JsonArray();
            state.audit.latest(limit).forEach(item -> items.add(item.value().toJson(item.id())));
            return Json.obj("items", items);
        });
    }

    private JsonObject chatPage(int limit, long since) {
        int capped = Math.max(1, Math.min(limit, 1000));
        JsonArray items = new JsonArray();
        for (RingBuffer.Item<State.ChatMsg> item : state.chat.since(since, capped)) {
            items.add(item.value().toJson(item.id()));
        }
        return Json.obj("items", items, "lastId", state.chat.lastId());
    }

    private static JsonObject ok(String action, String detail) {
        return Json.obj("ok", true, "action", action, "detail", detail);
    }

    private static int severity(String level) {
        if (level == null) {
            return 0;
        }
        return switch (level.toUpperCase(Locale.ROOT)) {
            case "TRACE" -> 1;
            case "DEBUG" -> 2;
            case "INFO" -> 3;
            case "WARN", "WARNING" -> 4;
            case "ERROR", "SEVERE" -> 5;
            case "FATAL" -> 6;
            default -> 3;
        };
    }

    private void get(String template, Handler handler) {
        route("GET", template, handler);
    }

    private void post(String template, Handler handler) {
        route("POST", template, handler);
    }

    private void delete(String template, Handler handler) {
        route("DELETE", template, handler);
    }

    private void route(String method, String template, Handler handler) {
        List<String> names = new ArrayList<>();
        StringBuilder regex = new StringBuilder("^");
        for (String part : template.split("/")) {
            if (part.isEmpty()) {
                continue;
            }
            regex.append('/');
            if (part.startsWith("{") && part.endsWith("}")) {
                names.add(part.substring(1, part.length() - 1));
                regex.append("([^/]+)");
            } else {
                regex.append(Pattern.quote(part));
            }
        }
        regex.append("/?$");
        routes.add(new Route(method, Pattern.compile(regex.toString()), names, handler, !method.equals("GET")));
    }

    // --------------------------------------------------------------- handling

    private void handle(HttpExchange exchange) {
        requests.incrementAndGet();
        String ip = clientIp(exchange);
        Lang.request(Lang.detect(exchange));
        try {
            String method = exchange.getRequestMethod();
            if ("OPTIONS".equalsIgnoreCase(method)) {
                cors(exchange);
                exchange.sendResponseHeaders(204, -1);
                return;
            }

            String path = exchange.getRequestURI().getPath();
            if (path == null || path.isEmpty()) {
                path = "/";
            }

            if (path.equals("/")) {
                if (!settings.dashboard) {
                    throw ApiException.notFound(Lang.tr("api_dashboard_off"));
                }
                String code = Lang.detect(exchange);
                String html = dashboards.getOrDefault(code, dashboards.getOrDefault("en", dashboardTemplate));
                send(exchange, 200, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (path.equals("/openapi.yaml") || path.equals("/openapi.yml")) {
                send(exchange, 200, "application/yaml; charset=utf-8", openapiYaml.getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (path.equals("/favicon.ico")) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            if (path.equals("/api/v1/health") || path.equals("/health")) {
                sendJson(exchange, 200, Json.obj(
                        "ok", true,
                        "time", java.time.Instant.now().toString(),
                        "uptimeSeconds", state.uptimeMillis() / 1000,
                        "requests", requests.get(),
                        "errors", errors.get(),
                        "eventStreams", hub.subscriberCount()));
                return;
            }

            if (!ipAllowed(ip)) {
                throw ApiException.forbidden(Lang.tr("api_ip_denied", "ip", ip));
            }
            double rate = settings.rateLimitPerSecond;
            Bucket bucket = buckets.computeIfAbsent(ip, key -> new Bucket(rate * 2));
            if (!bucket.take(rate, rate * 2)) {
                throw new ApiException(429, Lang.tr("api_rate"));
            }

            if (path.startsWith("/api/v1/logs/download/")) {
                downloadLogs(exchange, path.substring("/api/v1/logs/download/".length()));
                return;
            }
            if (path.equals("/api/v1/logs/export")) {
                Role exportRole = authenticate(exchange);
                if (exportRole == Role.NONE) {
                    throw new ApiException(401, Lang.tr("api_no_token"));
                }
                exportLogs(exchange, ctxQuery(exchange));
                return;
            }

            Role role = authenticate(exchange);
            if (role == Role.NONE) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"Server Control\"");
                throw new ApiException(401, Lang.tr("api_no_token_hint"));
            }

            if (path.equals("/api/v1/events")) {
                streamEvents(exchange, ctxQuery(exchange));
                return;
            }

            Matcher matcher;
            Route matched = null;
            for (Route route : routes) {
                if (!route.method().equalsIgnoreCase(method)) {
                    continue;
                }
                matcher = route.pattern().matcher(path);
                if (matcher.matches()) {
                    matched = route;
                    Map<String, String> params = new LinkedHashMap<>();
                    for (int i = 0; i < route.names().size(); i++) {
                        params.put(route.names().get(i), decode(matcher.group(i + 1)));
                    }
                    if (role == Role.READONLY && route.write()) {
                        throw ApiException.forbidden(Lang.tr("api_readonly"));
                    }
                    JsonObject body = readBody(exchange);
                    Ctx ctx = new Ctx(params, body, ip, method, path, ctxQuery(exchange));
                    ctx.role = role == Role.ADMIN ? "admin" : "readonly";
                    JsonElement result;
                    long started = System.currentTimeMillis();
                    try {
                        result = route.handler().handle(ctx);
                    } catch (Exception e) {
                        if (route.write()) {
                            state.audit(ip, method + " " + path, auditDetail(body, e.getMessage()), false);
                        }
                        throw e;
                    }
                    if (route.write()) {
                        state.audit(ip, method + " " + path, auditDetail(body, "ok in " + (System.currentTimeMillis() - started) + "ms"), true);
                    }
                    sendJson(exchange, 200, result == null ? Json.obj("ok", true) : result);
                    return;
                }
            }
            throw ApiException.notFound(Lang.tr("api_no_endpoint", "method", method, "path", path));
        } catch (ApiException e) {
            errors.incrementAndGet();
            sendError(exchange, e.status(), e.getMessage());
        } catch (Throwable t) {
            errors.incrementAndGet();
            host.logger().log(Level.WARNING, "API request failed: " + exchange.getRequestURI(), t);
            sendError(exchange, 500, t.getClass().getSimpleName() + ": " + (t.getMessage() == null ? "internal error" : t.getMessage()));
        } finally {
            Lang.clearRequest();
            exchange.close();
        }
    }

    private static String auditDetail(JsonObject body, String suffix) {
        String raw = body == null || body.isEmpty() ? "" : body.toString();
        return Util.truncate(raw, 300) + " -> " + suffix;
    }

    // ------------------------------------------------------------ log export

    private void downloadLogs(HttpExchange exchange, String code) throws IOException {
        Download download = downloads.remove(code);
        if (download == null || download.expires() < System.currentTimeMillis()) {
            sendText(exchange, 404, "This download link has expired; create a new one.\n");
            return;
        }
        writeLogs(exchange, download.source(), download.level(), download.filter(), download.limit());
    }

    private void exportLogs(HttpExchange exchange, Map<String, List<String>> query) throws IOException {
        int limit = 100000;
        String raw = first(query, "limit");
        if (raw != null && !raw.isBlank()) {
            try {
                limit = Math.max(1, Math.min(Integer.parseInt(raw.trim()), 100000));
            } catch (NumberFormatException ignored) {
                // keep the default
            }
        }
        String source = first(query, "source");
        writeLogs(exchange, source == null ? "buffer" : source, first(query, "level"), first(query, "q"), limit);
    }

    /**
     * Sends the console log as a plain text file: the ring buffer with the levels and
     * search applied, or the server's own {@code logs/latest.log} when asked for it.
     * The transport is HTTPS; the file itself is deliberately unencrypted so it opens
     * in any editor on the phone.
     */
    private void writeLogs(HttpExchange exchange, String source, String level, String filter, int limit)
            throws IOException {
        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(java.time.LocalDateTime.now());
        boolean file = "file".equalsIgnoreCase(source);
        String filename = "omnicontrol-logs-" + stamp + (file ? "-latest.log" : ".txt");
        exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + filename + "\"");
        if (file) {
            Path logFile = host.dataFolder().toAbsolutePath().getParent().getParent().resolve("logs").resolve("latest.log");
            if (!Files.isRegularFile(logFile)) {
                sendText(exchange, 404, "logs/latest.log is missing on the server; use source=buffer.\n");
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            cors(exchange);
            exchange.sendResponseHeaders(200, Files.size(logFile));
            try (InputStream in = Files.newInputStream(logFile);
                 OutputStream out = exchange.getResponseBody()) {
                in.transferTo(out);
            }
            return;
        }
        StringBuilder text = new StringBuilder();
        for (RingBuffer.Item<State.LogLine> item : state.logs.latest(limit)) {
            State.LogLine line = item.value();
            if (level != null && !level.isBlank() && severity(line.level()) < severity(level)) {
                continue;
            }
            if (filter != null && !filter.isBlank()
                    && !line.message().toLowerCase(Locale.ROOT).contains(filter.toLowerCase(Locale.ROOT))) {
                continue;
            }
            text.append(Instant.ofEpochMilli(line.time()).atZone(ZoneId.systemDefault())
                            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
                    .append(' ').append(line.level())
                    .append(' ').append(line.logger() == null ? "" : line.logger())
                    .append(" | ").append(line.message()).append('\n');
        }
        send(exchange, 200, "text/plain; charset=utf-8", text.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void sendText(HttpExchange exchange, int status, String body) throws IOException {
        send(exchange, status, "text/plain; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean isLoopback(String bind) {
        return bind == null || bind.isBlank()
                || bind.equals("127.0.0.1") || bind.equalsIgnoreCase("localhost")
                || bind.equals("::1") || bind.equals("0:0:0:0:0:0:0:1");
    }

    private void streamEvents(HttpExchange exchange, Map<String, List<String>> query) throws IOException {
        Set<String> types = SseHub.parseTypes(first(query, "types"));
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache, no-transform");
        exchange.getResponseHeaders().set("Connection", "keep-alive");
        exchange.getResponseHeaders().set("X-Accel-Buffering", "no");
        cors(exchange);
        exchange.sendResponseHeaders(200, 0);
        OutputStream out = exchange.getResponseBody();
        SseHub.Subscriber subscriber = hub.subscribe(out, types);
        try {
            out.write((": connected " + java.time.Instant.now() + "\n\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            subscriber.closedLatch().await(3600, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // client went away
        } finally {
            hub.unsubscribe(subscriber);
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
    }

    private JsonObject readBody(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        if (method.equals("GET") || method.equals("HEAD") || method.equals("DELETE")) {
            return new JsonObject();
        }
        exchange.getRequestBody().skip(0);
        byte[] bytes = exchange.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
        if (bytes.length > MAX_BODY_BYTES) {
            throw new ApiException(413, Lang.tr("api_body_large", "max", MAX_BODY_BYTES));
        }
        if (bytes.length == 0) {
            return new JsonObject();
        }
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        String raw = new String(bytes, StandardCharsets.UTF_8);
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("application/x-www-form-urlencoded")) {
            JsonObject body = new JsonObject();
            for (Map.Entry<String, List<String>> entry : ctxQuery(exchange).entrySet()) {
                if (!entry.getValue().isEmpty()) {
                    body.addProperty(entry.getKey(), entry.getValue().get(0));
                }
            }
            return body;
        }
        return Json.parseObject(raw);
    }

    private Role authenticate(HttpExchange exchange) {
        String token = extractToken(exchange);
        if (token == null || token.isEmpty()) {
            return Role.NONE;
        }
        if (constantEquals(token, settings.token)) {
            return Role.ADMIN;
        }
        if (settings.hasReadonlyToken() && constantEquals(token, settings.readonlyToken)) {
            return Role.READONLY;
        }
        return Role.NONE;
    }

    private static String extractToken(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header != null && !header.isBlank()) {
            header = header.trim();
            if (header.toLowerCase(Locale.ROOT).startsWith("bearer ")) {
                return header.substring(7).trim();
            }
            if (header.toLowerCase(Locale.ROOT).startsWith("token ")) {
                return header.substring(6).trim();
            }
            return header;
        }
        String direct = exchange.getRequestHeaders().getFirst("X-Api-Token");
        if (direct != null && !direct.isBlank()) {
            return direct.trim();
        }
        return first(ctxQuery(exchange), "token");
    }

    private static boolean constantEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        byte[] left = a.getBytes(StandardCharsets.UTF_8);
        byte[] right = b.getBytes(StandardCharsets.UTF_8);
        if (left.length != right.length) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < left.length; i++) {
            diff |= left[i] ^ right[i];
        }
        return diff == 0;
    }

    private boolean ipAllowed(String ip) {
        if (settings.allowedIps.isEmpty()) {
            return true;
        }
        for (String pattern : settings.allowedIps) {
            if (ipMatches(pattern, ip)) {
                return true;
            }
        }
        return false;
    }

    private static boolean ipMatches(String pattern, String ip) {
        if (pattern == null || pattern.isBlank()) {
            return false;
        }
        pattern = pattern.trim();
        if (pattern.equals("*") || pattern.equals("0.0.0.0/0")) {
            return true;
        }
        try {
            if (pattern.contains("/")) {
                String[] parts = pattern.split("/");
                int bits = Integer.parseInt(parts[1]);
                byte[] network = InetAddress.getByName(parts[0]).getAddress();
                byte[] address = InetAddress.getByName(ip).getAddress();
                if (network.length != address.length) {
                    return false;
                }
                int full = bits / 8;
                int remainder = bits % 8;
                for (int i = 0; i < full; i++) {
                    if (network[i] != address[i]) {
                        return false;
                    }
                }
                if (remainder > 0) {
                    int mask = 0xFF << (8 - remainder);
                    if ((network[full] & mask) != (address[full] & mask)) {
                        return false;
                    }
                }
                return true;
            }
            if (pattern.contains("*") || pattern.contains("?")) {
                String regex = Pattern.quote(pattern)
                        .replace("*", "\\E.*\\Q")
                        .replace("?", "\\E.\\Q");
                return ip.matches(regex);
            }
        } catch (Exception ignored) {
            return false;
        }
        return pattern.equals(ip);
    }

    private String clientIp(HttpExchange exchange) {
        if (settings.trustProxy) {
            String forwarded = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                return forwarded.split(",")[0].trim();
            }
        }
        try {
            return exchange.getRemoteAddress().getAddress().getHostAddress();
        } catch (Exception e) {
            return "unknown";
        }
    }

    private static Map<String, List<String>> ctxQuery(HttpExchange exchange) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw == null || raw.isEmpty()) {
            return result;
        }
        for (String pair : raw.split("&")) {
            int index = pair.indexOf('=');
            String key = index >= 0 ? pair.substring(0, index) : pair;
            String value = index >= 0 ? pair.substring(index + 1) : "";
            result.computeIfAbsent(decode(key), k -> new ArrayList<>()).add(decode(value));
        }
        return result;
    }

    private static String first(Map<String, List<String>> query, String key) {
        List<String> values = query.get(key);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private void sendJson(HttpExchange exchange, int status, JsonElement body) throws IOException {
        send(exchange, status, "application/json; charset=utf-8", body.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void sendError(HttpExchange exchange, int status, String message) {
        try {
            if (exchange.getResponseCode() != -1) {
                return;
            }
            sendJson(exchange, status, Json.obj("ok", false, "status", status, "error", message));
        } catch (IOException ignored) {
        }
    }

    private void send(HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        cors(exchange);
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }

    private static void cors(HttpExchange exchange) {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Authorization, Content-Type, X-Api-Token");
        exchange.getResponseHeaders().set("Access-Control-Max-Age", "86400");
    }

    @Override
    public void close() {
        for (HttpServer server : servers) {
            try {
                server.stop(0);
            } catch (Exception ignored) {
            }
        }
        servers.clear();
        tls = null;
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        buckets.clear();
        routes.clear();
    }
}
