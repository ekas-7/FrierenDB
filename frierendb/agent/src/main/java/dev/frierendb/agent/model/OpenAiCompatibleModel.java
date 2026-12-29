package dev.frierendb.agent.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Chat-completions client for any server speaking the OpenAI tool-calling protocol (OpenAI, Ollama,
 * vLLM and others). The API key is never logged and never appears in error messages.
 */
public final class OpenAiCompatibleModel implements ChatModel {

    public record Config(URI baseUrl, String apiKey, String model, Duration requestTimeout) {

        public Config {
            if (model == null || model.isBlank()) {
                throw new IllegalArgumentException("model must not be blank");
            }
        }

        @Override
        public String toString() {
            return "Config[baseUrl=" + baseUrl + ", apiKey=" + (apiKey == null ? "none" : "***")
                    + ", model=" + model + ", requestTimeout=" + requestTimeout + "]";
        }
    }

    private final Config config;
    private final ModelHttp http;
    private final ObjectMapper mapper = new ObjectMapper();

    public OpenAiCompatibleModel(Config config) {
        this.config = config;
        this.http = new ModelHttp(config);
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolSpec> tools) {
        return parse(http.post("/chat/completions", body(messages, tools)));
    }

    private ObjectNode body(List<Message> messages, List<ToolSpec> tools) {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", config.model());
        body.put("temperature", 0);
        body.set("messages", messagesJson(messages));
        if (!tools.isEmpty()) {
            body.set("tools", toolsJson(tools));
            body.put("tool_choice", "auto");
        }
        return body;
    }

    private ArrayNode messagesJson(List<Message> messages) {
        ArrayNode array = mapper.createArrayNode();
        for (Message message : messages) {
            ObjectNode node = array.addObject();
            switch (message) {
                case Message.SystemMessage m -> {
                    node.put("role", "system");
                    node.put("content", m.content());
                }
                case Message.UserMessage m -> {
                    node.put("role", "user");
                    node.put("content", m.content());
                }
                case Message.AssistantMessage m -> {
                    node.put("role", "assistant");
                    if (m.content() == null) {
                        node.putNull("content");
                    } else {
                        node.put("content", m.content());
                    }
                    if (!m.toolCalls().isEmpty()) {
                        ArrayNode calls = node.putArray("tool_calls");
                        for (ToolCall call : m.toolCalls()) {
                            ObjectNode c = calls.addObject();
                            c.put("id", call.id());
                            c.put("type", "function");
                            ObjectNode function = c.putObject("function");
                            function.put("name", call.name());
                            function.put("arguments", call.arguments().toString());
                        }
                    }
                }
                case Message.ToolResultMessage m -> {
                    node.put("role", "tool");
                    node.put("tool_call_id", m.toolCallId());
                    node.put("content", m.content());
                }
            }
        }
        return array;
    }

    private ArrayNode toolsJson(List<ToolSpec> tools) {
        ArrayNode array = mapper.createArrayNode();
        for (ToolSpec tool : tools) {
            ObjectNode node = array.addObject();
            node.put("type", "function");
            ObjectNode function = node.putObject("function");
            function.put("name", tool.name());
            function.put("description", tool.description());
            function.set("parameters", tool.parametersSchema());
        }
        return array;
    }

    private ModelResponse parse(JsonNode root) {
        JsonNode message = root.path("choices").path(0).path("message");
        if (message.isMissingNode() || !message.isObject()) {
            throw new ModelException("The model server response has no choices[0].message", false);
        }
        String text = message.path("content").isTextual() ? message.get("content").asText() : null;
        JsonNode toolCalls = message.path("tool_calls");
        if (!toolCalls.isArray() || toolCalls.isEmpty()) {
            return new ModelResponse.Answer(text == null ? "" : text);
        }
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode call : toolCalls) {
            String name = call.path("function").path("name").asText("");
            String id = call.path("id").asText("");
            if (name.isEmpty() || id.isEmpty()) {
                throw new ModelException("The model sent a tool call without an id or name", true);
            }
            calls.add(new ToolCall(id, name, ModelHttp.parseArguments(call.path("function").path("arguments"))));
        }
        return new ModelResponse.ToolRequest(text, calls);
    }
}
