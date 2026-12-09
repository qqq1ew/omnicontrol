package dev.servercontrol;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.Collection;
import java.util.Map;

/**
 * Small helpers around Gson so that handlers stay readable.
 */
public final class Json {

    public static final Gson GSON = new GsonBuilder()
            .disableHtmlEscaping()
            .serializeNulls()
            .create();

    private Json() {
    }

    /** Builds a JsonObject from alternating key/value pairs. */
    public static JsonObject obj(Object... keyValues) {
        JsonObject result = new JsonObject();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            result.add(String.valueOf(keyValues[i]), tree(keyValues[i + 1]));
        }
        return result;
    }

    public static JsonElement tree(Object value) {
        if (value == null) {
            return JsonNull.INSTANCE;
        }
        if (value instanceof JsonElement element) {
            return element;
        }
        return GSON.toJsonTree(value);
    }

    public static JsonArray array(Collection<?> values) {
        JsonArray array = new JsonArray();
        if (values != null) {
            for (Object value : values) {
                array.add(tree(value));
            }
        }
        return array;
    }

    public static JsonArray array(Map<String, ?> values) {
        JsonArray array = new JsonArray();
        if (values != null) {
            values.forEach((k, v) -> array.add(obj("name", k, "value", v)));
        }
        return array;
    }

    public static JsonObject parseObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return new JsonObject();
        }
        try {
            JsonElement parsed = JsonParser.parseString(raw);
            if (parsed.isJsonObject()) {
                return parsed.getAsJsonObject();
            }
            if (parsed.isJsonNull()) {
                // "null" as the whole body means "no fields", as an empty body does;
                // a widget's post(url, null, …) may send it.
                return new JsonObject();
            }
            throw ApiException.badRequest(Lang.tr("api_json_object"));
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException e) {
            throw ApiException.badRequest(Lang.tr("api_invalid_json", "message", e.getMessage()));
        }
    }

    public static String write(JsonElement element) {
        return GSON.toJson(element);
    }
}
