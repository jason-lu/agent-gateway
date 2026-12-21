package dev.kualu.llm.client;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import dev.kualu.http.HttpClient;
import dev.kualu.llm.LlmException;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** The model listing of an OpenAI-compatible upstream ({@code GET /models}), for the admin form. */
public final class ModelCatalog {

    private ModelCatalog() {
    }

    /**
     * Model IDs offered by an OpenAI-compatible upstream ({@code GET /models}).
     * Only the connection is needed — the model name is exactly what this listing
     * helps choose. Order follows the upstream response.
     */
    public static List<String> list(HttpClient http, String baseUrl, String apiKey) {
        Objects.requireNonNull(http, "http");
        requireText(baseUrl, "baseUrl");
        requireText(apiKey, "apiKey");

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + apiKey.trim());
        headers.put("Accept", "application/json");

        HttpResponse<String> response = http.get(apiRoot(baseUrl) + "/models", headers);
        int status = response.statusCode();
        String raw = response.body() == null ? "" : response.body();
        if (status < 200 || status >= 300) {
            throw new LlmException(LlmErrorMessages.forHttp(status, raw), status, raw);
        }
        return parseModelIds(raw, status);
    }

    /** The {@code data[].id} strings of a {@code GET /models} body. */
    private static List<String> parseModelIds(String raw, int status) {
        if (raw.isBlank()) {
            throw new LlmException("LLM model list response was empty", status, raw);
        }
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(raw);
        } catch (JsonSyntaxException e) {
            throw new LlmException("LLM model list response was not valid JSON", status, raw);
        }
        if (parsed == null || !parsed.isJsonObject()) {
            throw new LlmException("LLM model list response was not a JSON object", status, raw);
        }
        JsonObject root = parsed.getAsJsonObject();

        JsonElement error = root.get("error");
        if (error != null && !error.isJsonNull()) {
            throw new LlmException(LlmErrorMessages.fromApiError(error), status, raw);
        }

        JsonElement data = root.get("data");
        if (data == null || !data.isJsonArray()) {
            throw new LlmException("LLM model list response had no data array", status, raw);
        }
        List<String> ids = new ArrayList<>();
        for (JsonElement item : data.getAsJsonArray()) {
            if (item == null || !item.isJsonObject()) {
                continue;
            }
            JsonElement id = item.getAsJsonObject().get("id");
            if (id != null && id.isJsonPrimitive() && id.getAsJsonPrimitive().isString()) {
                String value = id.getAsString();
                if (!value.isBlank()) {
                    ids.add(value);
                }
            }
        }
        return List.copyOf(ids);
    }

    private static String apiRoot(String baseUrl) {
        String base = requireText(baseUrl, "baseUrl");
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.endsWith("/chat/completions")) {
            base = base.substring(0, base.length() - "/chat/completions".length());
        }
        return base;
    }

    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            throw new LlmException("LLM config " + name + " must not be blank");
        }
        return trimmed;
    }
}
