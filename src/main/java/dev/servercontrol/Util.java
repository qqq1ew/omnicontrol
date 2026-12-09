package dev.servercontrol;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

public final class Util {

    private static final SecureRandom RANDOM = new SecureRandom();
    /** Legacy colour codes (§a, §l…) that Spigot hands out in display names. */
    private static final Pattern COLORS = Pattern.compile("(?i)\u00a7[0-9a-fk-orx]");

    private Util() {
    }

    public static String stripColors(String text) {
        return text == null ? null : COLORS.matcher(text).replaceAll("");
    }

    public static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    public static String duration(long millis) {
        long seconds = millis / 1000;
        long days = seconds / 86400;
        long hours = (seconds % 86400) / 3600;
        long minutes = (seconds % 3600) / 60;
        long secs = seconds % 60;
        StringBuilder sb = new StringBuilder();
        if (days > 0) sb.append(days).append("d ");
        if (hours > 0 || days > 0) sb.append(hours).append("h ");
        sb.append(minutes).append("m ").append(secs).append("s");
        return sb.toString().trim();
    }

    /** Best effort list of addresses people can use to reach this machine. */
    public static List<String> localAddresses() {
        List<String> result = new ArrayList<>();
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp() || nic.isLoopback()) {
                    continue;
                }
                for (InetAddress address : Collections.list(nic.getInetAddresses())) {
                    if (address.getAddress().length == 4) {
                        result.add(address.getHostAddress());
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return result;
    }
}
