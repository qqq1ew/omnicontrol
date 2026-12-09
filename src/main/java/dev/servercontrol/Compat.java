package dev.servercontrol;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.entity.Player;

import java.lang.reflect.Method;

/**
 * One jar for Paper, its forks and plain Spigot/CraftBukkit.
 *
 * <p>Paper adds a few methods the plugin would like to have (TPS, MSPT, the
 * client brand, the last-seen time, Adventure chat components) that Spigot and
 * CraftBukkit do not have. Everything here goes through reflection so no Paper
 * class is ever linked when the plugin runs on Spigot; where a method is
 * missing the caller falls back to what the Bukkit API has (the plugin's own
 * TPS meter, {@code getLastPlayed()}, legacy text).</p>
 */
public final class Compat {

    private static Boolean paper;
    private static Boolean folia;
    private static Object plainSerializer;
    private static Method plainSerialize;

    private Compat() {
    }

    /** True when the server has the Paper API (Paper, Purpur, Pufferfish, Leaf…). */
    public static boolean paper() {
        if (paper == null) {
            paper = has("io.papermc.paper.event.player.AsyncChatEvent");
        }
        return paper;
    }

    /** True on Folia, whose region threads this plugin does not support. */
    public static boolean folia() {
        if (folia == null) {
            try {
                folia = Bukkit.getServer().getName().toLowerCase(java.util.Locale.ROOT).contains("folia");
            } catch (Throwable ignored) {
                folia = false;
            }
        }
        return folia;
    }

    /** Paper's TPS array (1, 5, 15 minutes); null on Spigot. */
    public static double[] tps() {
        try {
            Method method = Server.class.getMethod("getTPS");
            Object value = method.invoke(Bukkit.getServer());
            return value instanceof double[] array ? array : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Paper's average tick time in milliseconds; null on Spigot. */
    public static Double mspt() {
        try {
            Method method = Server.class.getMethod("getAverageTickTime");
            Object value = method.invoke(Bukkit.getServer());
            return value instanceof Number number ? number.doubleValue() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Minecraft version, e.g. {@code 1.21.11}; Spigot only knows its Bukkit version. */
    public static String minecraftVersion(Server server) {
        try {
            Object value = Server.class.getMethod("getMinecraftVersion").invoke(server);
            if (value != null) {
                return value.toString();
            }
        } catch (Throwable ignored) {
            // Spigot: parse it out of the Bukkit version
        }
        String bukkit = server.getBukkitVersion();
        int dash = bukkit == null ? -1 : bukkit.indexOf('-');
        return dash > 0 ? bukkit.substring(0, dash) : bukkit;
    }

    /** The mod/launcher brand the player connected with; null on Spigot. */
    public static String clientBrand(Player player) {
        try {
            Method method = Player.class.getMethod("getClientBrandName");
            Object value = method.invoke(player);
            return value == null ? null : value.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * When the player was last online. Paper has {@code getLastSeen()}; Spigot
     * only {@code getLastPlayed()}, which is the last join.
     */
    public static long lastSeen(OfflinePlayer player) {
        try {
            Object value = OfflinePlayer.class.getMethod("getLastSeen").invoke(player);
            if (value instanceof Number number) {
                return number.longValue();
            }
        } catch (Throwable ignored) {
            // Spigot: fall through
        }
        try {
            Object value = OfflinePlayer.class.getMethod("getLastPlayed").invoke(player);
            if (value instanceof Number number) {
                return number.longValue();
            }
        } catch (Throwable ignored) {
            // no such method either: no date
        }
        return 0L;
    }

    /** Display name as plain text: Adventure on Paper, legacy text elsewhere. */
    public static String displayName(Player player) {
        try {
            Object component = Player.class.getMethod("displayName").invoke(player);
            if (component != null) {
                return plain(component);
            }
        } catch (Throwable ignored) {
            // Spigot: no Adventure name
        }
        return Util.stripColors(player.getDisplayName());
    }

    /**
     * Text of a join/quit/death event: the Adventure getter ({@code
     * joinMessage()}) when the server has one, else the String getter
     * ({@code getJoinMessage()}). Returns null when the event has no message.
     */
    public static String eventText(Object event, String componentMethod, String stringMethod) {
        try {
            Object component = event.getClass().getMethod(componentMethod).invoke(event);
            if (component != null) {
                return plain(component);
            }
        } catch (Throwable ignored) {
            // older API: the String getter below
        }
        try {
            Object text = event.getClass().getMethod(stringMethod).invoke(event);
            return text == null ? null : Util.stripColors(text.toString());
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Plain text of an Adventure component, without compiling against Adventure. */
    public static String plain(Object component) {
        if (component == null) {
            return "";
        }
        try {
            if (plainSerializer == null || plainSerialize == null) {
                Class<?> serializerClass = Class.forName(
                        "net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer");
                plainSerializer = serializerClass.getMethod("plainText").invoke(null);
                plainSerialize = serializerClass.getMethod("serialize",
                        Class.forName("net.kyori.adventure.text.Component"));
            }
            Object text = plainSerialize.invoke(plainSerializer, component);
            return text == null ? "" : text.toString();
        } catch (Throwable ignored) {
            return Util.stripColors(String.valueOf(component));
        }
    }

    private static boolean has(String className) {
        try {
            Class.forName(className);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
