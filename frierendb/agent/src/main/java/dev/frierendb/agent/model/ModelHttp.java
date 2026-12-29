package dev.frierendb.agent.model;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** JSON over HTTP for model providers: credentials, and which failures are worth retrying. */
final class ModelHttp {

    private static final int MAX_ERROR_BODY_CHARS = 300;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final OpenAiCompatibleModel.Config config;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    ModelHttp(OpenAiCompatibleModel.Config config) {
        this.config = config;
    }

    JsonNode post(String path, JsonNode body) {
        URI uri = URI.create(config.baseUrl().toString().replaceAll("/+$", "") + path);
        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .timeout(config.requestTimeout())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (config.apiKey() != null && !config.apiKey().isBlank()) {
            request.header("Authorization", "Bearer " + config.apiKey());
        }
        HttpResponse<String> response;
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new ModelException("Could not reach the model server: " + e.getClass().getSimpleName(), true, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelException("Interrupted while waiting for the model", false, e);
        }
        int status = response.statusCode();
        if (status == 401 || status == 403) {
            throw new ModelException("The model server rejected the credentials (HTTP " + status + ")", false);
        }
        if (status == 429 || status >= 500) {
            throw new ModelException("The model server is unavailable or rate limiting (HTTP " + status + ")", true);
        }
        if (status != 200) {
            throw new ModelException("The model server returned HTTP " + status + ": " + abbreviate(response.body()), false);
        }
        try {
            return MAPPER.readTree(response.body());
        } catch (JsonProcessingException e) {
            throw new ModelException("The model server returned invalid JSON", false, e);
        }
    }

    /** Tool arguments arrive as JSON text. Bad JSON is retryable because the model may do better next time. */
    static JsonNode parseArguments(JsonNode arguments) {
        if (arguments.isObject()) {
            return arguments;
        }
        if (!arguments.isTextual() || arguments.asText().isBlank()) {
            return MAPPER.createObjectNode();
        }
        try {
            JsonNode parsed = MAPPER.readTree(arguments.asText());
            if (!parsed.isObject()) {
                throw new ModelException("The model sent tool arguments that are not a JSON object", true);
            }
            return parsed;
        } catch (JsonProcessingException e) {
            throw new ModelException("The model sent malformed tool arguments", true, e);
        }
    }

    private static String abbreviate(String text) {
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() <= MAX_ERROR_BODY_CHARS ? flat : flat.substring(0, MAX_ERROR_BODY_CHARS) + "...";
    }
}
