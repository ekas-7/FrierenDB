package dev.frierendb.agent.model;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;

/**
 * Client for OpenAI's Responses API, which newer reasoning models require for tool calls. Nothing is
 * stored on the server; the model's encrypted reasoning travels with the conversation instead.
 */
public final class OpenAiResponsesModel implements ChatModel {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final OpenAiCompatibleModel.Config config;
    private final ModelHttp http;

    public OpenAiResponsesModel(OpenAiCompatibleModel.Config config) {
        this.config = config;
        this.http = new ModelHttp(config);
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolSpec> tools) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", config.model());
        body.put("store", false);
        body.putArray("include").add("reasoning.encrypted_content");
        body.set("input", input(messages));
        if (!tools.isEmpty()) {
            ArrayNode array = body.putArray("tools");
            for (ToolSpec tool : tools) {
                ObjectNode node = array.addObject();
                node.put("type", "function");
                node.put("name", tool.name());
                node.put("description", tool.description());
                node.set("parameters", tool.parametersSchema());
                node.put("strict", false);
            }
        }
        return parse(http.post("/responses", body));
    }

    private static ArrayNode input(List<Message> messages) {
        ArrayNode input = MAPPER.createArrayNode();
        for (Message message : messages) {
            switch (message) {
                case Message.SystemMessage m -> input.addObject().put("role", "system").put("content", m.content());
                case Message.UserMessage m -> input.addObject().put("role", "user").put("content", m.content());
                case Message.AssistantMessage m -> addAssistant(input, m);
                case Message.ToolResultMessage m -> input.addObject().put("type", "function_call_output")
                        .put("call_id", m.toolCallId()).put("output", m.content());
            }
        }
        return input;
    }

    private static void addAssistant(ArrayNode input, Message.AssistantMessage message) {
        if (message.providerState() != null) {
            try {
                MAPPER.readTree(message.providerState()).forEach(input::add);
                return;
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException("Provider state was not produced by this client", e);
            }
        }
        if (message.content() != null) {
            input.addObject().put("role", "assistant").put("content", message.content());
        }
        for (ToolCall call : message.toolCalls()) {
            input.addObject().put("type", "function_call").put("call_id", call.id())
                    .put("name", call.name()).put("arguments", call.arguments().toString());
        }
    }

    private static ModelResponse parse(JsonNode root) {
        JsonNode output = root.path("output");
        if (!output.isArray()) {
            throw new ModelException("The model server response has no output", false);
        }
        StringBuilder text = new StringBuilder();
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode item : output) {
            switch (item.path("type").asText()) {
                case "message" -> item.path("content").forEach(part -> text.append(part.path("text").asText("")));
                case "function_call" -> {
                    String id = item.path("call_id").asText("");
                    String name = item.path("name").asText("");
                    if (id.isEmpty() || name.isEmpty()) {
                        throw new ModelException("The model sent a tool call without an id or name", true);
                    }
                    calls.add(new ToolCall(id, name, ModelHttp.parseArguments(item.path("arguments"))));
                }
                default -> { } // reasoning, which is only passed back
            }
        }
        if (calls.isEmpty()) {
            return new ModelResponse.Answer(text.toString());
        }
        return new ModelResponse.ToolRequest(text.isEmpty() ? null : text.toString(), calls, output.toString());
    }
}
