package dev.servercontrol;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * Everything the HTTP layer needs from the server. Implemented by {@link BukkitApi}.
 * Kept as an interface so the API can be smoke tested without a running Minecraft server.
 */
public interface Api {

    JsonObject status() throws Exception;

    JsonArray players() throws Exception;

    JsonObject player(String name) throws Exception;

    JsonArray worlds() throws Exception;

    JsonArray plugins() throws Exception;

    JsonObject command(String command) throws Exception;

    void kick(String name, String reason) throws Exception;

    void ban(String name, String reason) throws Exception;

    void unban(String name) throws Exception;

    void setOp(String name, boolean value) throws Exception;

    void setGameMode(String name, String mode) throws Exception;

    void teleport(String name, String world, double x, double y, double z) throws Exception;

    void teleportTo(String name, String target) throws Exception;

    void give(String name, String item, int amount) throws Exception;

    void heal(String name) throws Exception;

    void feed(String name) throws Exception;

    void clearInventory(String name) throws Exception;

    void messagePlayer(String name, String message) throws Exception;

    void broadcast(String message) throws Exception;

    void setTime(String world, String value) throws Exception;

    void setWeather(String world, String weather, int seconds) throws Exception;

    void setDifficulty(String world, String difficulty) throws Exception;

    void setPvp(String world, boolean value) throws Exception;

    void setAutoSave(String world, boolean value) throws Exception;

    void saveAll() throws Exception;

    void setWhitelist(boolean enabled) throws Exception;

    JsonArray whitelist() throws Exception;

    void whitelist(String name, boolean add) throws Exception;

    JsonArray bans() throws Exception;

    JsonArray ops() throws Exception;

    void stop(String reason) throws Exception;
}
