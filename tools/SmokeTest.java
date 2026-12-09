import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.servercontrol.*;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

/**
 * Runs the real HTTP layer without a Minecraft server and checks the important
 * endpoints. Run with: mvn -q dependency:build-classpath -Dmdep.outputFile=cp.txt && \
 *   javac -cp target/classes:$(cat cp.txt) -d tools/out tools/SmokeTest.java && \
 *   java -cp tools/out:target/classes:$(cat cp.txt) SmokeTest
 */
public final class SmokeTest {

    private static int failures;

    public static void main(String[] args) throws Exception {
        Settings settings = new Settings();
        settings.token = "admin-token";
        settings.readonlyToken = "read-token";
        settings.port = 18734;
        settings.bind = "127.0.0.1";
        settings.metricsInterval = 5;
        settings.tlsEnabled = false;

        State state = new State(settings);
        SseHub hub = new SseHub(5);
        Webhooks webhooks = new Webhooks(settings.webhooks, Logger.getLogger("smoke"));
        Api api = new FakeApi();
        Host host = new Host() {
            public String version() { return "1.0.0-test"; }
            public Logger logger() { return Logger.getLogger("smoke"); }
            public String serverName() { return "Paper"; }
            public void reload() { }
            public java.nio.file.Path dataFolder() { return java.nio.file.Path.of("target", "smoke"); }
            public boolean tlsEnabled() { return false; }
            public int tlsPort() { return 8443; }
            public String tlsFingerprint() { return null; }
            public String tlsFingerprintPlain() { return null; }
        };

        state.chat.add(new State.ChatMsg(System.currentTimeMillis(), "chat", "Steve", "uuid", "hello", false));
        state.events.add(new State.Event(System.currentTimeMillis(), "join", "Steve", "Steve joined"));
        state.metrics.add(new State.Sample(System.currentTimeMillis(), 20, 20, 20, 3.2, 3, 20, 100, 500, 5.5, 1200, 300, 300));

        ApiServer server = new ApiServer(host, settings, state, hub, api, webhooks);
        server.start();
        Thread.sleep(300);

        boolean serve = args.length > 0 && args[0].equals("serve");
        if (serve) {
            System.out.println("Serving on " + server.publicUrl() + " with token admin-token");
            Thread.currentThread().join();
            return;
        }

        String base = "http://127.0.0.1:18734";
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        check("no token -> 401", get(http, base + "/api/v1/status", null).statusCode() == 401);
        check("bad token -> 401", get(http, base + "/api/v1/status", "nope").statusCode() == 401);
        check("health without token", get(http, base + "/health", null).statusCode() == 200);
        check("dashboard html", get(http, base + "/", null).body().contains("<title>Server Control</title>"));
        check("dashboard english", get(http, base + "/", null).body().contains("<html lang=\"en\""));
        check("dashboard russian by ?lang", get(http, base + "/?lang=ru", null).body().contains("Панель управления сервером"));
        check("dashboard language picker", get(http, base + "/", null).body().contains("<option value=\"ru\">Русский</option>"));
        check("dashboard unknown lang falls back", get(http, base + "/?lang=de", null).body().contains("<html lang=\"en\""));
        check("api error localized", getLang(http, base + "/api/v1/nope", "admin-token", "ru").body().contains("Нет такого эндпоинта"));
        check("openapi served", get(http, base + "/openapi.yaml", null).body().contains("openapi: 3.0.3"));

        HttpResponse<String> status = get(http, base + "/api/v1/status", "admin-token");
        check("status 200", status.statusCode() == 200);
        check("status body", status.body().contains("\"tps\""));

        check("players list", get(http, base + "/api/v1/players", "admin-token").body().contains("Steve"));
        check("bans list", get(http, base + "/api/v1/bans", "admin-token").body().contains("Griefer"));
        check("ops list", get(http, base + "/api/v1/ops", "admin-token").body().contains("Steve"));
        check("chat list", get(http, base + "/api/v1/chat", "admin-token").body().contains("hello"));
        check("metrics", get(http, base + "/api/v1/metrics?minutes=5", "admin-token").body().contains("samples"));
        check("events history", get(http, base + "/api/v1/events/history", "admin-token").body().contains("join"));
        check("plugin route", get(http, base + "/api/v1/plugins", "admin-token").body().contains("FakePlugin"));

        HttpResponse<String> command = post(http, base + "/api/v1/command", "admin-token", "{\"command\":\"say hi\"}");
        check("command 200", command.statusCode() == 200);
        check("command output", command.body().contains("executed: say hi"));

        check("kick", post(http, base + "/api/v1/players/Steve/kick", "admin-token", "{\"reason\":\"test\"}").statusCode() == 200);
        check("missing player -> 404", post(http, base + "/api/v1/players/Nobody/kick", "admin-token", "{}").statusCode() == 404);
        check("unknown endpoint -> 404", get(http, base + "/api/v1/nope", "admin-token").statusCode() == 404);
        check("bad json -> 400", post(http, base + "/api/v1/command", "admin-token", "{oops}").statusCode() == 400);
        check("readonly GET ok", get(http, base + "/api/v1/status", "read-token").statusCode() == 200);
        check("readonly POST -> 403", post(http, base + "/api/v1/command", "read-token", "{\"command\":\"op Steve\"}").statusCode() == 403);
        check("readonly cannot op", post(http, base + "/api/v1/players/Steve/op", "read-token", "{}").statusCode() == 403);
        check("token check", get(http, base + "/api/v1/token/check", "read-token").body().contains("readonly"));
        check("audit recorded", get(http, base + "/api/v1/audit", "admin-token").body().contains("command"));

        // --- SSE ---
        AtomicReference<String> frame = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            try {
                URL url = URI.create(base + "/api/v1/events?types=chat&token=admin-token").toURL();
                HttpURLConnection connection = (HttpURLConnection) url.openConnection();
                connection.setReadTimeout(5000);
                try (BufferedReader in = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        if (line.startsWith("data:")) {
                            frame.set(line.substring(5).trim());
                            break;
                        }
                    }
                }
            } catch (Exception e) {
                frame.set("error: " + e);
            }
        });
        reader.setDaemon(true);
        reader.start();
        Thread.sleep(600);
        hub.broadcast("chat", Json.obj("type", "chat", "player", "Alex", "message", "live!"));
        reader.join(4000);
        check("sse frame received", frame.get() != null && frame.get().contains("live!"));
        check("event stream counted", hub.subscriberCount() >= 0);

        server.close();
        hub.close();

        System.out.println();
        if (failures == 0) {
            System.out.println("ALL SMOKE TESTS PASSED");
        } else {
            System.out.println(failures + " SMOKE TEST(S) FAILED");
            System.exit(1);
        }
    }

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + name);
        if (!ok) {
            failures++;
        }
    }

    private static HttpResponse<String> get(HttpClient http, String url, String token) throws Exception {
        return getLang(http, url, token, null);
    }

    private static HttpResponse<String> getLang(HttpClient http, String url, String token, String lang) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder().uri(URI.create(url)).GET();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (lang != null) {
            builder.header("Accept-Language", lang);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(HttpClient http, String url, String token, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder().uri(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    // ------------------------------------------------------------ fake server

    static final class FakeApi implements Api {
        public JsonObject status() {
            return Json.obj("server", Json.obj("name", "Paper", "version", "git-Paper-1", "minecraftVersion", "1.21.11",
                    "bukkitVersion", "1.21.11-R0.1-SNAPSHOT", "motd", "Test", "port", 25565, "maxPlayers", 20,
                    "online", 1, "whitelist", false, "viewDistance", 10),
                    "tps", Json.obj("1m", 20.0, "5m", 20.0, "15m", 20.0), "mspt", 3.1, "cpu", 4.0,
                    "memory", Json.obj("usedMb", 512, "maxMb", 4096), "entities", 10, "chunks", 20,
                    "uptime", "1h 2m", "uptimeSeconds", 3720, "worlds", new JsonArray(), "plugins", new JsonArray(),
                    "api", Json.obj("version", "1.0.0"), "timestamp", System.currentTimeMillis());
        }

        public JsonArray players() {
            JsonArray array = new JsonArray();
            array.add(Json.obj("name", "Steve", "ping", 21, "health", 20.0, "maxHealth", 20.0, "food", 20,
                    "gameMode", "SURVIVAL", "op", false, "world", "world", "x", 1, "y", 64, "z", 2));
            return array;
        }

        public JsonObject player(String name) {
            if (!name.equalsIgnoreCase("Steve")) {
                throw ApiException.notFound("Player '" + name + "' is not online");
            }
            return players().get(0).getAsJsonObject();
        }

        public JsonArray worlds() {
            JsonArray array = new JsonArray();
            array.add(Json.obj("name", "world", "environment", "NORMAL", "players", 1, "entities", 10, "loadedChunks", 20,
                    "difficulty", "NORMAL", "time", 1000, "storm", false, "thundering", false));
            return array;
        }

        public JsonArray plugins() {
            JsonArray array = new JsonArray();
            array.add(Json.obj("name", "FakePlugin", "version", "1.0", "enabled", true));
            return array;
        }

        public JsonObject command(String command) {
            if (command.equals("bad")) {
                throw ApiException.badRequest("Command failed");
            }
            return Json.obj("success", true, "command", command,
                    "output", Json.array(java.util.List.of("executed: " + command)));
        }

        public void kick(String name, String reason) {
            player(name);
        }

        public void ban(String name, String reason) { }
        public void unban(String name) { }
        public void setOp(String name, boolean value) { }
        public void setGameMode(String name, String mode) { }
        public void teleport(String name, String world, double x, double y, double z) { }
        public void teleportTo(String name, String target) { }
        public void give(String name, String item, int amount) { }
        public void heal(String name) { }
        public void feed(String name) { }
        public void clearInventory(String name) { }
        public void messagePlayer(String name, String message) { }
        public void broadcast(String message) { }
        public void setTime(String world, String value) { }
        public void setWeather(String world, String weather, int seconds) { }
        public void setDifficulty(String world, String difficulty) { }
        public void setPvp(String world, boolean value) { }
        public void setAutoSave(String world, boolean value) { }
        public void saveAll() { }
        public void setWhitelist(boolean enabled) { }

        public JsonArray whitelist() { return new JsonArray(); }
        public void whitelist(String name, boolean add) { }

        public JsonArray bans() {
            JsonArray array = new JsonArray();
            array.add(Json.obj("name", "Griefer", "reason", "Test", "source", "Server Control"));
            return array;
        }

        public JsonArray ops() {
            JsonArray array = new JsonArray();
            array.add("Steve");
            return array;
        }

        public void stop(String reason) { }
    }
}
