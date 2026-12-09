package dev.servercontrol;

import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * All the text the plugin shows to a person: API errors, command output and the
 * dashboard, in one file per language.
 *
 * <p>English and Russian ship inside the jar. Every other language is a
 * {@code plugins/ServerControl/lang/<code>.yml} file a server owner writes by copying
 * {@code en.yml} and translating the values; nothing needs rebuilding. A file in
 * that folder wins over the bundled one, good for changing a wording without a
 * new jar. The config's {@code language} is {@code auto} (the machine's locale),
 * a code such as {@code ru}, or anything else with a file of its own.
 *
 * <p>API requests can pick a language per request with {@code ?lang=xx} or
 * {@code Accept-Language}, so the phone's widget gets its own language even when
 * the server's console is English. A language without a file falls back to
 * English, key by key.
 */
public final class Lang {

    /** Bundled files; the jar's resources are also where a fresh lang folder is filled from. */
    private static final String[] BUNDLED = {"en", "ru"};

    private static final Map<String, Map<String, String>> LANGUAGES = new LinkedHashMap<>();
    private static final ThreadLocal<String> REQUEST = new ThreadLocal<>();
    private static String defaultCode = "en";
    private static Logger logger;
    private static Path folder;

    static {
        // Bundled files are always there; load() re-reads them from disk and adds
        // the server's own lang/*.yml. This also keeps the API usable in tests
        // and tools that build an ApiServer without the plugin.
        for (String code : BUNDLED) {
            Map<String, String> messages = readResource(code);
            if (messages != null) {
                LANGUAGES.put(code, messages);
            }
        }
    }

    private Lang() {
    }

    // ------------------------------------------------------------------ setup

    public static synchronized void load(Path dataFolder, Logger log) {
        logger = log;
        folder = dataFolder.resolve("lang");
        LANGUAGES.clear();
        try {
            Files.createDirectories(folder);
        } catch (IOException e) {
            log.warning("Could not make " + folder + ": " + e.getMessage());
        }
        for (String code : BUNDLED) {
            Map<String, String> messages = readResource(code);
            if (messages != null) {
                LANGUAGES.put(code, messages);
            }
            // Give the owner a file to translate; never overwrite an existing one.
            Path file = folder.resolve(code + ".yml");
            if (!Files.isRegularFile(file)) {
                copyResource(code, file);
            }
        }
        try (var files = Files.list(folder)) {
            List<Path> custom = new ArrayList<>();
            files.filter(path -> path.getFileName().toString().endsWith(".yml")).forEach(custom::add);
            custom.sort((a, b) -> a.getFileName().toString().compareToIgnoreCase(b.getFileName().toString()));
            for (Path file : custom) {
                String name = file.getFileName().toString();
                String code = name.substring(0, name.length() - 4).toLowerCase(Locale.ROOT);
                Map<String, String> messages = readFile(file);
                if (messages == null) {
                    continue;
                }
                Map<String, String> merged = LANGUAGES.computeIfAbsent(code, key -> new LinkedHashMap<>());
                merged.putAll(messages);
            }
        } catch (IOException e) {
            log.warning("Could not read " + folder + ": " + e.getMessage());
        }
        if (!LANGUAGES.containsKey("en")) {
            LANGUAGES.put("en", new LinkedHashMap<>());
        }
    }

    private static Map<String, String> readResource(String code) {
        String name = "lang/" + code + ".yml";
        try (InputStream in = Lang.class.getClassLoader().getResourceAsStream(name)) {
            if (in == null) {
                return null;
            }
            return read(new InputStreamReader(in, StandardCharsets.UTF_8), name);
        } catch (IOException e) {
            if (logger != null) {
                logger.warning("Could not read bundled " + name + ": " + e.getMessage());
            }
            return null;
        }
    }

    private static Map<String, String> readFile(Path file) {
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            return read(reader, file.toString());
        } catch (IOException e) {
            if (logger != null) {
                logger.warning("Could not read " + file + ": " + e.getMessage());
            }
            return null;
        }
    }

    private static Map<String, String> read(Reader reader, String what) {
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(reader);
        Map<String, String> messages = new LinkedHashMap<>();
        for (String key : yaml.getKeys(false)) {
            String value = yaml.getString(key);
            if (value != null) {
                messages.put(key, value);
            }
        }
        if (logger != null && !messages.containsKey("language_name")) {
            logger.warning(what + " has no language_name key; the dashboard will show its code");
        }
        return messages;
    }

    private static void copyResource(String code, Path target) {
        String name = "lang/" + code + ".yml";
        try (InputStream in = Lang.class.getClassLoader().getResourceAsStream(name)) {
            if (in != null) {
                Files.write(target, in.readAllBytes());
            }
        } catch (IOException e) {
            if (logger != null) {
                logger.warning("Could not write " + target + ": " + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------- language

    /** {@code auto} follows the machine's locale; a code picks that file; unknown falls back to en. */
    public static String resolve(String configured) {
        if (configured == null || configured.isBlank() || configured.equalsIgnoreCase("auto")) {
            String system = Locale.getDefault().getLanguage();
            if (isKnown(system)) {
                return system;
            }
            String full = Locale.getDefault().toString().toLowerCase(Locale.ROOT).replace('_', '-');
            if (isKnown(full)) {
                return full;
            }
            return isKnown("en") ? "en" : available().get(0);
        }
        String code = configured.trim().toLowerCase(Locale.ROOT);
        if (isKnown(code)) {
            return code;
        }
        if (logger != null) {
            logger.warning("Language '" + configured + "' has no lang/" + code
                    + ".yml; using en. Available: " + String.join(", ", available()));
        }
        return isKnown("en") ? "en" : available().get(0);
    }

    public static synchronized List<String> available() {
        List<String> codes = new ArrayList<>(LANGUAGES.keySet());
        codes.sort((a, b) -> {
            if (a.equals("en")) {
                return -1;
            }
            if (b.equals("en")) {
                return 1;
            }
            if (a.equals("ru")) {
                return -1;
            }
            if (b.equals("ru")) {
                return 1;
            }
            return a.compareToIgnoreCase(b);
        });
        return codes;
    }

    public static synchronized boolean isKnown(String code) {
        return code != null && LANGUAGES.containsKey(code.toLowerCase(Locale.ROOT));
    }

    public static synchronized void setDefault(String code) {
        defaultCode = isKnown(code) ? code.toLowerCase(Locale.ROOT) : "en";
    }

    public static synchronized String defaultCode() {
        return defaultCode;
    }

    /** The language of the API request being answered, else the configured one. */
    public static String current() {
        String code = REQUEST.get();
        return code == null ? defaultCode() : code;
    }

    public static void request(String code) {
        if (code == null || code.isBlank()) {
            REQUEST.remove();
        } else {
            REQUEST.set(code);
        }
    }

    public static void clearRequest() {
        REQUEST.remove();
    }

    /** A player's own client language when the plugin has it; otherwise the server's. */
    public static String forSender(CommandSender sender) {
        if (sender instanceof Player player) {
            String locale = player.getLocale(); // like ru_ru or en_us
            if (locale != null && !locale.isBlank()) {
                String code = locale.toLowerCase(Locale.ROOT).replace('_', '-');
                if (isKnown(code)) {
                    return code;
                }
                String shortCode = code.split("-")[0];
                if (isKnown(shortCode)) {
                    return shortCode;
                }
            }
        }
        return current();
    }

    // ------------------------------------------------------------------ text

    /** Text in the current request's language, else the configured one. */
    public static String tr(String key, Object... values) {
        return at(current(), key, values);
    }

    public static synchronized String at(String code, String key, Object... values) {
        String value = lookup(code, key);
        if (value == null) {
            value = lookup("en", key);
        }
        if (value == null) {
            return key;
        }
        for (int i = 0; i + 1 < values.length; i += 2) {
            value = value.replace("{" + values[i] + "}", String.valueOf(values[i + 1]));
        }
        return value;
    }

    private static String lookup(String code, String key) {
        Map<String, String> messages = LANGUAGES.get(code);
        return messages == null ? null : messages.get(key);
    }

    /** The name a language file gives itself, for the dashboard's picker. */
    public static synchronized String languageName(String code) {
        String name = lookup(code, "language_name");
        return name == null || name.isBlank() ? code : name;
    }

    /** A full code → text map with English filling the gaps, for the dashboard's JavaScript. */
    public static synchronized Map<String, String> dictionary(String code) {
        Map<String, String> result = new LinkedHashMap<>();
        Map<String, String> english = LANGUAGES.getOrDefault("en", Map.of());
        result.putAll(english);
        Map<String, String> chosen = LANGUAGES.get(code);
        if (chosen != null) {
            result.putAll(chosen);
        }
        return result;
    }

    /** The codes and names for the dashboard's language picker. */
    public static synchronized List<Map.Entry<String, String>> availableNamed() {
        List<Map.Entry<String, String>> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>(available());
        for (String code : seen) {
            result.add(Map.entry(code, languageName(code)));
        }
        return result;
    }

    // ---------------------------------------------------------------- detect

    /**
     * {@code ?lang=xx}, then the {@code lang} cookie, then the browser's
     * {@code Accept-Language}, then the server's language. Only languages the
     * plugin has are accepted, so a request can never pick a missing file.
     */
    public static String detect(com.sun.net.httpserver.HttpExchange exchange) {
        String query = exchange.getRequestURI().getRawQuery();
        String fromQuery = queryValue(query, "lang");
        if (isKnown(fromQuery)) {
            return fromQuery.toLowerCase(Locale.ROOT);
        }
        String cookie = cookieValue(exchange, "lang");
        if (isKnown(cookie)) {
            return cookie.toLowerCase(Locale.ROOT);
        }
        String header = exchange.getRequestHeaders().getFirst("Accept-Language");
        if (header != null) {
            for (String part : header.split(",")) {
                String tag = part.split(";")[0].trim().toLowerCase(Locale.ROOT);
                if (isKnown(tag)) {
                    return tag;
                }
                String shortTag = tag.split("-")[0];
                if (isKnown(shortTag)) {
                    return shortTag;
                }
            }
        }
        return current();
    }

    private static String queryValue(String rawQuery, String name) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return null;
        }
        for (String pair : rawQuery.split("&")) {
            int index = pair.indexOf('=');
            String key = index >= 0 ? pair.substring(0, index) : pair;
            if (key.equalsIgnoreCase(name)) {
                return java.net.URLDecoder.decode(
                        index >= 0 ? pair.substring(index + 1) : "", StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static String cookieValue(com.sun.net.httpserver.HttpExchange exchange, String name) {
        List<String> cookies = exchange.getRequestHeaders().get("Cookie");
        if (cookies == null) {
            return null;
        }
        for (String header : cookies) {
            for (String part : header.split(";")) {
                String[] pair = part.trim().split("=", 2);
                if (pair.length == 2 && pair[0].equalsIgnoreCase(name)) {
                    return pair[1].trim();
                }
            }
        }
        return null;
    }
}
