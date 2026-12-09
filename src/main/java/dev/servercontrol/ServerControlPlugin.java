package dev.servercontrol;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;

/**
 * Server Control - a full HTTP/JSON control and monitoring API for Paper servers.
 */
public final class ServerControlPlugin extends JavaPlugin implements CommandExecutor, TabCompleter, Host {

    private Settings settings;
    private State state;
    private Suspicion suspicion;
    private SseHub hub;
    private Webhooks webhooks;
    private Api api;
    private MetricsCollector metrics;
    private LogCapture logCapture;
    private ApiServer apiServer;
    private org.bukkit.scheduler.BukkitTask worldSizeTask;
    private final TpsMeter tps = new TpsMeter();
    private final AtomicLong commandsRun = new AtomicLong();

    @Override
    public void onEnable() {
        migrateLegacyData();
        saveDefaultConfig();
        settings = Settings.load(getConfig());
        Lang.load(getDataFolder().toPath(), getLogger());
        Lang.setDefault(Lang.resolve(settings.language));
        if (Compat.folia()) {
            getLogger().severe(Lang.tr("con_folia"));
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        if (settings.token == null || settings.token.isBlank()) {
            settings.token = Util.newToken();
            getConfig().set("token", settings.token);
            saveConfig();
            getLogger().info(Lang.tr("con_token_generated"));
        }

        Sync.init(this, settings.mainThreadTimeout);
        state = new State(settings);
        hub = new SseHub(settings.maxEventStreams);
        webhooks = new Webhooks(settings.webhooks, getLogger());
        api = new BukkitApi(this, state);
        suspicion = new Suspicion(settings);

        EventListeners listeners = new EventListeners(this);
        Bukkit.getPluginManager().registerEvents(listeners, this);
        if (!ChatListener.register(this, listeners)) {
            getLogger().warning(Lang.tr("con_chat_legacy"));
        }
        tps.start(this);

        if (settings.logCapture) {
            logCapture = LogCapture.install(state, hub, settings);
            if (logCapture == null) {
                getLogger().warning(Lang.tr("con_logs_off"));
            }
        }

        metrics = new MetricsCollector(this);
        metrics.start();

        startApi();
        startWorldSizes();
        startSuspicionCleanup();

        PluginCommand command = getCommand("servercontrol");
        if (command != null) {
            command.setExecutor(this);
            command.setTabCompleter(this);
        }

        getLogger().info(Lang.tr("con_enabled", "version", getDescription().getVersion()));
        if (apiServer != null) {
            getLogger().info(Lang.tr("con_dashboard", "url", dashboardUrl()));
            getLogger().info(Lang.tr("con_token", "token", settings.token));
        }
    }

    @Override
    public void onDisable() {
        if (worldSizeTask != null) {
            worldSizeTask.cancel();
            worldSizeTask = null;
        }
        if (metrics != null) {
            metrics.stop();
        }
        tps.stop();
        if (logCapture != null) {
            logCapture.uninstall();
        }
        stopApi();
        if (hub != null) {
            hub.close();
        }
        getLogger().info(Lang.tr("con_disabled"));
    }

    /** TPS and MSPT, measured by the server (Paper) or by us (Spigot). */
    public TpsMeter tps() {
        return tps;
    }

    // ------------------------------------------------------------- wiring

    private void startApi() {
        if (!settings.httpEnabled) {
            getLogger().info(Lang.tr("con_http_off"));
            return;
        }
        if (settings.token == null || settings.token.isBlank()) {
            getLogger().severe(Lang.tr("con_refuse_token"));
            return;
        }
        try {
            if (settings.tlsEnabled
                    && (settings.keystorePassword == null || settings.keystorePassword.isBlank())) {
                settings.keystorePassword = Util.newToken();
                getConfig().set("http.tls.keystore-password", settings.keystorePassword);
                saveConfig();
            }
            ApiServer server = new ApiServer(this, settings, state, hub, api, webhooks);
            server.start();
            apiServer = server;
            if (server.tlsEnabled()) {
                getLogger().info(Lang.tr("con_https", "url", dashboardUrl()));
                getLogger().info(Lang.tr("con_cert", "fingerprint", server.tlsFingerprint()));
                getLogger().info(Lang.tr("con_widget"));
            }
        } catch (Exception e) {
            getLogger().log(Level.SEVERE, Lang.tr("con_port_busy", "bind", settings.bind, "port", settings.port), e);
            getLogger().severe(Lang.tr("con_port_hint"));
        }
    }

    private void stopApi() {
        if (apiServer != null) {
            apiServer.close();
            apiServer = null;
        }
    }

    /**
     * Measures each world folder in the background every five minutes, so
     * /api/v1/worlds can show sizes without walking gigabytes on the main thread.
     */
    /** Drops old suspicion notes now and then; nothing else to schedule for them. */
    private void startSuspicionCleanup() {
        Bukkit.getScheduler().runTaskTimer(this, () -> suspicion.cleanup(), 6000L, 6000L);
    }

    private void startWorldSizes() {
        if (worldSizeTask != null) {
            worldSizeTask.cancel();
        }
        worldSizeTask = Bukkit.getScheduler().runTaskTimerAsynchronously(this, () -> {
            try {
                Map<String, Long> sizes = new HashMap<>();
                for (World world : Bukkit.getWorlds()) {
                    long total = 0;
                    try (var files = Files.walk(world.getWorldFolder().toPath())) {
                        total = files.filter(Files::isRegularFile)
                                .mapToLong(path -> {
                                    try {
                                        return Files.size(path);
                                    } catch (IOException ignored) {
                                        return 0;
                                    }
                                })
                                .sum();
                    } catch (Exception ignored) {
                        // a world being saved or deleted: keep the last size
                    }
                    sizes.put(world.getName(), total);
                }
                state.worldSizes(sizes);
            } catch (Throwable ignored) {
                // never let a size walk hurt the server
            }
        }, 100L, 20L * 300);
    }

    /** Reloads config.yml and restarts the HTTP listener. Buffers keep their content. */
    public void reloadAll() {
        stopApi();
        reloadConfig();
        Settings loaded = Settings.load(getConfig());
        if (loaded.token == null || loaded.token.isBlank()) {
            loaded.token = settings.token;
            getConfig().set("token", loaded.token);
            saveConfig();
        }
        settings = loaded;
        Lang.load(getDataFolder().toPath(), getLogger());
        Lang.setDefault(Lang.resolve(settings.language));
        if (suspicion != null) {
            suspicion.markScore(settings.anticheatMarkScore);
        }
        Sync.init(this, settings.mainThreadTimeout);
        webhooks = new Webhooks(settings.webhooks, getLogger());
        if (metrics != null) {
            metrics.start();
        }
        startApi();
    }

    public Settings settings() {
        return settings;
    }

    public SseHub events() {
        return hub;
    }

    public Webhooks webhooks() {
        return webhooks;
    }

    public State state() {
        return state;
    }

    public Suspicion suspicion() {
        return suspicion;
    }

    public Api api() {
        return api;
    }

    public ApiServer apiServer() {
        return apiServer;
    }

    @Override
    public String version() {
        return getDescription().getVersion();
    }

    @Override
    public java.util.logging.Logger logger() {
        return getLogger();
    }

    @Override
    public String serverName() {
        return getServer().getName();
    }

    @Override
    public void reload() {
        reloadAll();
    }

    @Override
    public java.nio.file.Path dataFolder() {
        return getDataFolder().toPath();
    }

    @Override
    public boolean tlsEnabled() {
        return apiServer != null && apiServer.tlsEnabled();
    }

    @Override
    public int tlsPort() {
        return settings.tlsPort;
    }

    @Override
    public String tlsFingerprint() {
        return apiServer == null ? null : apiServer.tlsFingerprint();
    }

    @Override
    public String tlsFingerprintPlain() {
        return apiServer == null ? null : apiServer.tlsFingerprintPlain();
    }

    public String tlsPublicKeyPin() {
        return apiServer == null ? null : apiServer.tlsPublicKeyPin();
    }

    public AtomicLong commandsRun() {
        return commandsRun;
    }

    public String dashboardUrl() {
        if (apiServer == null) {
            return "(HTTP API is off)";
        }
        String host = settings.bind;
        if (host == null || host.isBlank() || host.equals("0.0.0.0") || host.equals("::")) {
            List<String> addresses = Util.localAddresses();
            host = addresses.isEmpty() ? "localhost" : addresses.get(0);
        }
        return apiServer.scheme() + "://" + host + ":" + apiServer.publicPort() + "/";
    }

    // ------------------------------------------------------------- command

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "status" : args[0].toLowerCase(Locale.ROOT);
        String lc = Lang.forSender(sender);
        switch (sub) {
            case "status" -> {
                sender.sendMessage("Server Control " + getDescription().getVersion());
                sender.sendMessage(Lang.at(lc, "cmd_api", "value",
                        apiServer == null ? Lang.at(lc, "cmd_disabled") : dashboardUrl()));
                sender.sendMessage(Lang.at(lc, "cmd_token", "value",
                        sender.isOp() ? settings.token : Lang.at(lc, "cmd_hidden")));
                sender.sendMessage(Lang.at(lc, "cmd_readonly",
                        "value", settings.hasReadonlyToken() ? Lang.at(lc, "cmd_yes") : Lang.at(lc, "cmd_no"),
                        "rate", settings.rateLimitPerSecond));
                if (apiServer != null) {
                    sender.sendMessage(Lang.at(lc, "cmd_requests",
                            "requests", apiServer.requestCount(),
                            "errors", apiServer.errorCount(),
                            "streams", hub.subscriberCount()));
                }
                sender.sendMessage(Lang.at(lc, "cmd_players",
                        "online", Bukkit.getOnlinePlayers().size(),
                        "max", Bukkit.getMaxPlayers(),
                        "tps", String.format(Locale.ROOT, "%.2f", tps().tps()[0]),
                        "mspt", String.format(Locale.ROOT, "%.2f", tps().mspt())));
                sender.sendMessage(Lang.at(lc, "cmd_buffers",
                        "chat", state.chat.size(),
                        "logs", state.logs.size(),
                        "commands", commandsRun.get()));
            }
            case "url" -> sender.sendMessage(Lang.at(lc, "cmd_url", "url", dashboardUrl()));
            case "tls", "https", "cert" -> {
                if (apiServer == null || !apiServer.tlsEnabled()) {
                    sender.sendMessage(Lang.at(lc, "cmd_tls_off"));
                } else {
                    sender.sendMessage(Lang.at(lc, "cmd_tls", "url", dashboardUrl()));
                    sender.sendMessage(Lang.at(lc, "cmd_cert", "fingerprint", apiServer.tlsFingerprint()));
                    sender.sendMessage(Lang.at(lc, "cmd_cert_phone"));
                    sender.sendMessage(Lang.at(lc, "cmd_cert_file"));
                }
            }
            case "token" -> {
                if (!sender.isOp() && !(sender instanceof org.bukkit.command.ConsoleCommandSender)) {
                    sender.sendMessage(Lang.at(lc, "cmd_token_ops_only"));
                    return true;
                }
                if (args.length > 1 && args[1].equalsIgnoreCase("new")) {
                    String token = Util.newToken();
                    getConfig().set("token", token);
                    saveConfig();
                    settings.token = token;
                    sender.sendMessage(Lang.at(lc, "cmd_new_token", "token", token));
                    sender.sendMessage(Lang.at(lc, "cmd_new_token_note"));
                } else {
                    sender.sendMessage(Lang.at(lc, "cmd_token_value", "token", settings.token));
                    sender.sendMessage(Lang.at(lc, "cmd_token_rotate"));
                }
            }
            case "lang", "language" -> {
                String codes = String.join(", ", Lang.available());
                if (args.length > 1) {
                    String wanted = args[1].trim().toLowerCase(Locale.ROOT);
                    if (!wanted.equals("auto") && !Lang.isKnown(wanted)) {
                        sender.sendMessage(Lang.at(lc, "cmd_lang_unknown", "code", args[1], "codes", codes));
                        return true;
                    }
                    getConfig().set("language", wanted);
                    saveConfig();
                    settings.language = wanted;
                    Lang.load(getDataFolder().toPath(), getLogger());
                    Lang.setDefault(Lang.resolve(wanted));
                    if (apiServer != null) {
                        apiServer.reloadLanguages();
                    }
                    String code = Lang.defaultCode();
                    sender.sendMessage(Lang.at(code, "cmd_lang_set", "code", code,
                            "name", Lang.languageName(code)));
                    if (apiServer == null) {
                        sender.sendMessage(Lang.at(code, "cmd_reload_off"));
                    }
                } else {
                    String code = Lang.defaultCode();
                    sender.sendMessage(Lang.at(lc, "cmd_lang_current",
                            "code", code,
                            "name", Lang.languageName(code),
                            "codes", codes));
                }
            }
            case "who" -> {
                List<String> names = new ArrayList<>();
                Bukkit.getOnlinePlayers().forEach(player -> names.add(player.getName()));
                sender.sendMessage(Lang.at(lc, "cmd_who",
                        "count", names.size(),
                        "names", names.isEmpty() ? "-" : String.join(", ", names)));
            }
            case "reload" -> {
                reloadAll();
                if (apiServer == null) {
                    sender.sendMessage(Lang.at(Lang.defaultCode(), "cmd_reload_off"));
                } else {
                    sender.sendMessage(Lang.at(Lang.defaultCode(), "cmd_reload_url", "url", dashboardUrl()));
                }
            }
            case "test" -> {
                try {
                    JsonObjectHolder holder = new JsonObjectHolder(api.status());
                    sender.sendMessage(Lang.at(lc, "cmd_test_ok", "version",
                            holder.json.get("server").getAsJsonObject().get("version").getAsString()));
                } catch (Exception e) {
                    sender.sendMessage(Lang.at(lc, "cmd_test_fail", "message", e.getMessage()));
                }
            }
            default -> {
                sender.sendMessage(Lang.at(lc, "cmd_usage", "label", label));
                return true;
            }
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> options = new ArrayList<>(List.of("status", "url", "tls", "token", "who", "reload", "lang", "test"));
            options.removeIf(option -> !option.startsWith(args[0].toLowerCase(Locale.ROOT)));
            return options;
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("token")) {
            return List.of("show", "new");
        }
        if (args.length == 2 && (args[0].equalsIgnoreCase("lang") || args[0].equalsIgnoreCase("language"))) {
            List<String> options = new ArrayList<>(List.of("auto"));
            options.addAll(Lang.available());
            options.removeIf(option -> !option.startsWith(args[1].toLowerCase(Locale.ROOT)));
            return options;
        }
        return List.of();
    }

    /**
     * The plugin used to be called OmniControl, so its data sat in
     * plugins/OmniControl: config.yml, the token and the HTTPS keystore.
     * Copy that folder once, before saveDefaultConfig() makes a new one, so an
     * update keeps the token and the certificate.
     */
    private void migrateLegacyData() {
        Path target = getDataFolder().toPath();
        Path plugins = target.getParent();
        if (plugins == null) {
            return;
        }
        Path legacy = plugins.resolve("OmniControl");
        if (!Files.isDirectory(legacy)) {
            return;
        }
        if (Files.isDirectory(target) && target.toFile().list() != null
                && target.toFile().list().length > 0) {
            return;
        }
        try {
            Files.createDirectories(target);
            try (var paths = Files.walk(legacy)) {
                for (Path source : (Iterable<Path>) paths::iterator) {
                    Path relative = legacy.relativize(source);
                    String name = relative.toString().replace('\\', '/');
                    // Let the new jar write en.yml and ru.yml: the old copies
                    // still have the old name and the old command in them.
                    if (name.equals("lang/en.yml") || name.equals("lang/ru.yml")) {
                        continue;
                    }
                    Path destination = target.resolve(relative.toString());
                    if (Files.isDirectory(source)) {
                        Files.createDirectories(destination);
                    } else {
                        Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING,
                                StandardCopyOption.COPY_ATTRIBUTES);
                    }
                }
            }
            getLogger().info("Copied settings and certificates from plugins/OmniControl to plugins/ServerControl");
        } catch (IOException e) {
            getLogger().warning("Could not copy plugins/OmniControl to plugins/ServerControl: " + e);
        }
    }

    /** Tiny holder so /servercontrol test does not need a Gson import in the command. */
    private record JsonObjectHolder(com.google.gson.JsonObject json) {
    }
}
