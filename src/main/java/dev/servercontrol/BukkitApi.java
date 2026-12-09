package dev.servercontrol;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.bukkit.BanEntry;
import org.bukkit.BanList;
import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.Statistic;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.potion.PotionEffect;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * {@link Api} implementation on top of the Bukkit/Paper API. Every call is
 * executed on the server main thread.
 */
public final class BukkitApi implements Api {

    private final ServerControlPlugin plugin;
    private final State state;

    public BukkitApi(ServerControlPlugin plugin, State state) {
        this.plugin = plugin;
        this.state = state;
    }

    @Override
    public JsonObject status() {
        return Sync.call(() -> {
            Server server = Bukkit.getServer();
            double[] tps = plugin.tps().tps();
            Runtime runtime = Runtime.getRuntime();
            long used = runtime.totalMemory() - runtime.freeMemory();
            long max = runtime.maxMemory();
            State.Sample sample = state.lastSample();

            JsonArray worlds = new JsonArray();
            int entities = 0;
            int chunks = 0;
            for (World world : server.getWorlds()) {
                int worldEntities = sample != null ? -1 : world.getEntities().size();
                worlds.add(Json.obj(
                        "name", world.getName(),
                        "environment", world.getEnvironment().name(),
                        "players", world.getPlayers().size(),
                        "difficulty", world.getDifficulty().name(),
                        "time", world.getTime(),
                        "storm", world.hasStorm(),
                        "thundering", world.isThundering(),
                        "pvp", world.getPVP(),
                        "seed", world.getSeed(),
                        "loadedChunks", world.getLoadedChunks().length
                ));
                chunks += world.getLoadedChunks().length;
                if (worldEntities > 0) {
                    entities += worldEntities;
                }
            }

            JsonArray plugins = new JsonArray();
            for (Plugin p : server.getPluginManager().getPlugins()) {
                plugins.add(Json.obj("name", p.getName(), "version", p.getDescription().getVersion(), "enabled", p.isEnabled()));
            }

            return Json.obj(
                    "server", Json.obj(
                            "name", server.getName(),
                            "version", server.getVersion(),
                            "bukkitVersion", server.getBukkitVersion(),
                            "minecraftVersion", Compat.minecraftVersion(server),
                            "motd", server.getMotd(),
                            "ip", server.getIp(),
                            "port", server.getPort(),
                            "maxPlayers", server.getMaxPlayers(),
                            "online", server.getOnlinePlayers().size(),
                            "whitelist", server.hasWhitelist(),
                            "onlineMode", server.getOnlineMode(),
                            "viewDistance", server.getViewDistance()
                    ),
                    "tps", Json.obj("1m", round(tps.length > 0 ? tps[0] : 20), "5m", round(tps.length > 1 ? tps[1] : 20), "15m", round(tps.length > 2 ? tps[2] : 20)),
                    "mspt", round(plugin.tps().mspt()),
                    "cpu", State.processCpuLoad() < 0 ? null : round(State.processCpuLoad()),
                    "memory", Json.obj("usedMb", used / 1048576, "maxMb", max / 1048576, "usedBytes", used, "maxBytes", max),
                    "entities", sample != null ? sample.entities() : entities,
                    "chunks", sample != null ? sample.chunks() : chunks,
                    "disk", disk(),
                    "javaVersion", System.getProperty("java.version"),
                    "uptimeSeconds", state.uptimeMillis() / 1000,
                    "uptime", Util.duration(state.uptimeMillis()),
                    "worlds", worlds,
                    "plugins", plugins,
                    "api", Json.obj("version", plugin.getDescription().getVersion(), "eventStreams", plugin.events() == null ? 0 : plugin.events().subscriberCount()),
                    "tls", plugin.tlsEnabled()
                            ? Json.obj("enabled", true, "port", plugin.tlsPort(),
                                    "fingerprint", plugin.tlsFingerprint(),
                                    "fingerprintPlain", plugin.tlsFingerprintPlain(),
                                    "spki", plugin.tlsPublicKeyPin())
                            : null,
                    "time", Instant.now().toString(),
                    "timestamp", System.currentTimeMillis()
            );
        });
    }

    @Override
    public JsonArray players() {
        return Sync.call(() -> {
            List<Player> players = new ArrayList<>(Bukkit.getOnlinePlayers());
            players.sort(Comparator.comparing(Player::getName, String.CASE_INSENSITIVE_ORDER));
            JsonArray result = new JsonArray();
            for (Player player : players) {
                result.add(playerJson(player));
            }
            return result;
        });
    }

    @Override
    public JsonObject player(String name) {
        return Sync.call(() -> playerJson(requireOnline(name)));
    }

    private JsonObject playerJson(Player player) {
        Location location = player.getLocation();
        String address = null;
        try {
            if (player.getAddress() != null && player.getAddress().getAddress() != null) {
                address = player.getAddress().getAddress().getHostAddress();
            }
        } catch (Exception ignored) {
        }
        String brand = null;
        try {
            brand = Compat.clientBrand(player);
        } catch (Throwable ignored) {
        }
        JsonArray effects = new JsonArray();
        try {
            for (PotionEffect effect : player.getActivePotionEffects()) {
                effects.add(Json.obj(
                        "type", effect.getType().getKey().getKey(),
                        "duration", effect.getDuration(),
                        "amplifier", effect.getAmplifier()));
            }
        } catch (Throwable ignored) {
            // an older API without potion keys: leave the list empty
        }
        return Json.obj(
                "name", player.getName(),
                "uuid", player.getUniqueId().toString(),
                "displayName", Compat.displayName(player),
                "world", player.getWorld().getName(),
                "x", round(location.getX()),
                "y", round(location.getY()),
                "z", round(location.getZ()),
                "yaw", round(location.getYaw()),
                "pitch", round(location.getPitch()),
                "dimension", player.getWorld().getEnvironment().name(),
                "ping", player.getPing(),
                "health", round(player.getHealth()),
                "maxHealth", round(player.getMaxHealth()),
                "food", player.getFoodLevel(),
                "level", player.getLevel(),
                "experience", round(player.getExp()),
                "gameMode", player.getGameMode().name(),
                "op", player.isOp(),
                "whitelisted", player.isWhitelisted(),
                "address", address,
                "clientBrand", brand,
                "effects", effects,
                "playedTicks", stat(player, Statistic.PLAY_ONE_MINUTE),
                "deaths", stat(player, Statistic.DEATHS),
                "playerKills", stat(player, Statistic.PLAYER_KILLS),
                "mobKills", stat(player, Statistic.MOB_KILLS),
                "suspicion", plugin.suspicion().json(player.getName()),
                "firstPlayed", Instant.ofEpochMilli(player.getFirstPlayed()).toString(),
                "lastSeen", Instant.ofEpochMilli(Compat.lastSeen(player)).toString()
        );
    }

    @Override
    public JsonArray worlds() {
        return Sync.call(() -> {
            JsonArray result = new JsonArray();
            for (World world : Bukkit.getWorlds()) {
                long size = state.worldSize(world.getName());
                result.add(Json.obj(
                        "name", world.getName(),
                        "uuid", world.getUID().toString(),
                        "environment", world.getEnvironment().name(),
                        "difficulty", world.getDifficulty().name(),
                        "players", world.getPlayers().size(),
                        "entities", world.getEntities().size(),
                        "loadedChunks", world.getLoadedChunks().length,
                        "sizeBytes", size < 0 ? null : size,
                        "sizeMb", size < 0 ? null : round(size / 1048576.0),
                        "time", world.getTime(),
                        "fullTime", world.getFullTime(),
                        "storm", world.hasStorm(),
                        "thundering", world.isThundering(),
                        "weatherDuration", world.getWeatherDuration(),
                        "pvp", world.getPVP(),
                        "seed", world.getSeed(),
                        "autoSave", world.isAutoSave(),
                        "spawn", Json.obj(
                                "x", round(world.getSpawnLocation().getX()),
                                "y", round(world.getSpawnLocation().getY()),
                                "z", round(world.getSpawnLocation().getZ())
                        )
                ));
            }
            return result;
        });
    }

    @Override
    public JsonArray plugins() {
        return Sync.call(() -> {
            JsonArray result = new JsonArray();
            for (Plugin p : Bukkit.getPluginManager().getPlugins()) {
                result.add(Json.obj(
                        "name", p.getName(),
                        "version", p.getDescription().getVersion(),
                        "enabled", p.isEnabled(),
                        "description", p.getDescription().getDescription(),
                        "authors", p.getDescription().getAuthors(),
                        "commands", p.getDescription().getCommands() == null ? List.of() : p.getDescription().getCommands().keySet()
                ));
            }
            return result;
        });
    }

    @Override
    public JsonObject command(String command) {
        String line = command.trim();
        if (line.startsWith("/")) {
            line = line.substring(1);
        }
        if (line.isEmpty()) {
            throw ApiException.badRequest("Command must not be empty");
        }
        String cmd = line;
        CommandOutput.Partial partial;
        try {
            partial = Sync.call(() -> CommandOutput.execute(
                    () -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd), state));
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(400, Lang.tr("api_command_failed", "message", e.getMessage()), e);
        }
        // The wait for async console feedback must not block the main thread.
        CommandOutput.Result result = CommandOutput.finish(partial, state);
        List<String> lines = result.lines();
        if (!result.success() && lines.isEmpty()) {
            lines = List.of(Lang.tr("api_unknown_command"));
        }
        plugin.commandsRun().incrementAndGet();
        return Json.obj(
                "success", result.success(),
                "command", cmd,
                "output", Json.array(lines),
                "outputText", String.join("\n", lines)
        );
    }

    @Override
    public void kick(String name, String reason) {
        Sync.run(() -> requireOnline(name).kickPlayer(reason));
    }

    @Override
    public void ban(String name, String reason) {
        Sync.run(() -> {
            Bukkit.getBanList(BanList.Type.NAME).addBan(name, reason, (Date) null, "Server Control");
            Player online = Bukkit.getPlayerExact(name);
            if (online != null) {
                online.kickPlayer(reason);
            }
        });
    }

    @Override
    public void unban(String name) {
        Sync.run(() -> Bukkit.getBanList(BanList.Type.NAME).pardon(name));
    }

    @Override
    public void setOp(String name, boolean value) {
        if (!plugin.settings().allowOp) {
            throw ApiException.forbidden(Lang.tr("api_op_disabled"));
        }
        Sync.run(() -> Bukkit.getOfflinePlayer(name).setOp(value));
    }

    @Override
    public void setGameMode(String name, String mode) {
        GameMode gameMode;
        try {
            gameMode = GameMode.valueOf(mode.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(Lang.tr("api_unknown_gamemode", "mode", mode));
        }
        Sync.run(() -> requireOnline(name).setGameMode(gameMode));
    }

    @Override
    public void teleport(String name, String world, double x, double y, double z) {
        Sync.run(() -> {
            Player player = requireOnline(name);
            World target = Bukkit.getWorld(world);
            if (target == null) {
                throw ApiException.notFound(Lang.tr("api_no_world", "name", world));
            }
            player.teleport(new Location(target, x, y, z));
        });
    }

    @Override
    public void teleportTo(String name, String target) {
        Sync.run(() -> {
            Player player = requireOnline(name);
            Player other = requireOnline(target);
            player.teleport(other.getLocation());
        });
    }

    @Override
    public void give(String name, String item, int amount) {
        Material material = Material.matchMaterial(item);
        if (material == null || !material.isItem()) {
            throw ApiException.badRequest(Lang.tr("api_unknown_item", "item", item));
        }
        int stack = Math.max(1, Math.min(amount, 2304));
        Sync.run(() -> {
            Player player = requireOnline(name);
            ItemStack stackItem = new ItemStack(material, Math.min(stack, material.getMaxStackSize()));
            int remaining = stack - stackItem.getAmount();
            player.getInventory().addItem(stackItem).values()
                    .forEach(left -> player.getWorld().dropItemNaturally(player.getLocation(), left));
            while (remaining > 0) {
                int chunk = Math.min(remaining, material.getMaxStackSize());
                ItemStack extra = new ItemStack(material, chunk);
                player.getInventory().addItem(extra).values()
                        .forEach(left -> player.getWorld().dropItemNaturally(player.getLocation(), left));
                remaining -= chunk;
            }
            player.updateInventory();
        });
    }

    @Override
    public void heal(String name) {
        Sync.run(() -> {
            Player player = requireOnline(name);
            player.setHealth(player.getMaxHealth());
            player.setFireTicks(0);
            player.setFoodLevel(20);
            player.setSaturation(20);
        });
    }

    @Override
    public void feed(String name) {
        Sync.run(() -> {
            Player player = requireOnline(name);
            player.setFoodLevel(20);
            player.setSaturation(20);
        });
    }

    @Override
    public void clearInventory(String name) {
        Sync.run(() -> requireOnline(name).getInventory().clear());
    }

    @Override
    public void messagePlayer(String name, String message) {
        Sync.run(() -> requireOnline(name).sendMessage(message));
    }

    @Override
    public void broadcast(String message) {
        Sync.run(() -> Bukkit.broadcastMessage(message));
    }

    @Override
    public void setTime(String world, String value) {
        Sync.run(() -> {
            World target = requireWorld(world);
            long time;
            switch (value.toLowerCase(Locale.ROOT)) {
                case "day", "morning" -> time = 1000;
                case "noon" -> time = 6000;
                case "sunset", "evening" -> time = 12000;
                case "night" -> time = 13000;
                case "midnight" -> time = 18000;
                default -> {
                    try {
                        time = Long.parseLong(value);
                    } catch (NumberFormatException e) {
                        throw ApiException.badRequest("Use day, noon, sunset, night, midnight or a tick value 0-24000");
                    }
                }
            }
            target.setTime(time);
        });
    }

    @Override
    public void setWeather(String world, String weather, int seconds) {
        Sync.run(() -> {
            World target = requireWorld(world);
            int duration = Math.max(10, Math.min(seconds, 86400)) * 20;
            switch (weather.toLowerCase(Locale.ROOT)) {
                case "clear", "sun" -> {
                    target.setStorm(false);
                    target.setThundering(false);
                }
                case "rain" -> {
                    target.setStorm(true);
                    target.setThundering(false);
                    target.setWeatherDuration(duration);
                }
                case "thunder", "storm" -> {
                    target.setStorm(true);
                    target.setThundering(true);
                    target.setWeatherDuration(duration);
                    target.setThunderDuration(duration);
                }
                default -> throw ApiException.badRequest(Lang.tr("api_bad_weather"));
            }
        });
    }

    @Override
    public void setDifficulty(String world, String difficulty) {
        Difficulty value;
        try {
            value = Difficulty.valueOf(difficulty.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(Lang.tr("api_bad_difficulty"));
        }
        Sync.run(() -> requireWorld(world).setDifficulty(value));
    }

    @Override
    public void setPvp(String world, boolean value) {
        Sync.run(() -> requireWorld(world).setPVP(value));
    }

    @Override
    public void setAutoSave(String world, boolean value) {
        Sync.run(() -> requireWorld(world).setAutoSave(value));
    }

    @Override
    public void saveAll() {
        Sync.run(() -> {
            for (World world : Bukkit.getWorlds()) {
                world.save();
            }
            Bukkit.savePlayers();
        });
    }

    @Override
    public void setWhitelist(boolean enabled) {
        Sync.run(() -> Bukkit.getServer().setWhitelist(enabled));
    }

    @Override
    public JsonArray whitelist() {
        return Sync.call(() -> {
            JsonArray array = new JsonArray();
            Bukkit.getServer().getWhitelistedPlayers().stream()
                    .map(OfflinePlayer::getName)
                    .filter(java.util.Objects::nonNull)
                    .sorted(String.CASE_INSENSITIVE_ORDER)
                    .forEach(array::add);
            return array;
        });
    }

    @Override
    public void whitelist(String name, boolean add) {
        Sync.run(() -> Bukkit.getOfflinePlayer(name).setWhitelisted(add));
    }

    @Override
    public JsonArray bans() {
        return Sync.call(() -> {
            JsonArray result = new JsonArray();
            BanList<? extends BanEntry<?>> list = Bukkit.getBanList(BanList.Type.NAME);
            for (BanEntry<?> entry : list.getBanEntries()) {
                result.add(Json.obj(
                        "name", entry.getTarget(),
                        "reason", entry.getReason(),
                        "source", entry.getSource(),
                        "created", entry.getCreated() == null ? null : entry.getCreated().toInstant().toString(),
                        "expires", entry.getExpiration() == null ? null : entry.getExpiration().toInstant().toString()
                ));
            }
            return result;
        });
    }

    @Override
    public JsonArray ops() {
        return Sync.call(() -> {
            JsonArray result = new JsonArray();
            Bukkit.getOperators().stream()
                    .map(OfflinePlayer::getName)
                    .filter(java.util.Objects::nonNull)
                    .sorted(String.CASE_INSENSITIVE_ORDER)
                    .forEach(result::add);
            return result;
        });
    }

    @Override
    public void stop(String reason) {
        if (!plugin.settings().allowStop) {
            throw ApiException.forbidden(Lang.tr("api_stop_disabled"));
        }
        plugin.getLogger().warning("Server stop requested over HTTP: " + reason);
        Sync.run(() -> Bukkit.broadcastMessage(reason));
        Sync.runLater(() -> Bukkit.shutdown(), 40L);
    }

    private static Player requireOnline(String name) {
        Player player = Bukkit.getPlayerExact(name);
        if (player == null) {
            throw ApiException.notFound(Lang.tr("api_no_player", "name", name));
        }
        return player;
    }

    private static World requireWorld(String name) {
        World world = Bukkit.getWorld(name);
        if (world == null) {
            throw ApiException.notFound(Lang.tr("api_no_world", "name", name));
        }
        return world;
    }

    private static long stat(Player player, Statistic statistic) {
        try {
            return player.getStatistic(statistic);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /** Free and total space where the worlds live, in MB. */
    private static JsonObject disk() {
        try {
            java.io.File container = Bukkit.getWorldContainer();
            long free = container.getUsableSpace();
            long total = container.getTotalSpace();
            return Json.obj(
                    "freeMb", free / 1048576,
                    "totalMb", total / 1048576,
                    "usedPct", total <= 0 ? null : round((total - free) * 100.0 / total)
            );
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}