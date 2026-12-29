package dev.frierendb.agent.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OpenAiResponsesModelTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CALL = """
            {"output":[{"type":"reasoning","encrypted_content":"opaque"},
              {"type":"function_call","call_id":"c1","name":"run_query","arguments":"{\\"sql\\":\\"select 1 from t\\"}"}]}""";
    private static final List<ToolSpec> TOOLS =
            List.of(new ToolSpec("run_query", "runs sql", MAPPER.createObjectNode().put("type", "object")));

    private HttpServer server;
    private volatile String path;
    private volatile String request;
    private volatile String response;
    private volatile int status = 200;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            path = exchange.getRequestURI().getPath();
            request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private ModelResponse chat(Message... messages) {
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        return new OpenAiResponsesModel(new OpenAiCompatibleModel.Config(base, "sk-secret", "m", Duration.ofSeconds(5)))
                .chat(List.of(messages), TOOLS);
    }

    @Test
    void reasoningIsPassedBackUnchangedWithTheToolResult() throws IOException {
        response = CALL;
        var question = new Message.UserMessage("q");
        ModelResponse.ToolRequest call = assertInstanceOf(ModelResponse.ToolRequest.class, chat(question));
        assertEquals("select 1 from t", call.calls().get(0).arguments().get("sql").asText());

        response = "{\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"one\"}]}]}";
        ModelResponse answer = chat(question, new Message.AssistantMessage(call.text(), call.calls(), call.providerState()),
                new Message.ToolResultMessage("c1", "RESULT"));

        assertEquals("one", assertInstanceOf(ModelResponse.Answer.class, answer).text());
        assertEquals("/v1/responses", path);
        JsonNode body = MAPPER.readTree(request);
        assertFalse(body.get("store").asBoolean());
        assertEquals("run_query", body.get("tools").get(0).get("name").asText());
        assertEquals("opaque", body.get("input").get(1).get("encrypted_content").asText());
        assertEquals("function_call", body.get("input").get(2).get("type").asText());
        assertEquals("RESULT", body.get("input").get(3).get("output").asText());
    }

    @Test
    void callsRecordedWithoutProviderStateAreRebuilt() throws IOException {
        response = "{\"output\":[]}";
        chat(new Message.AssistantMessage("thinking", List.of(new ToolCall("c1", "run_query", MAPPER.createObjectNode()))),
                new Message.ToolResultMessage("c1", "RESULT"));
        JsonNode input = MAPPER.readTree(request).get("input");
        assertEquals("thinking", input.get(0).get("content").asText());
        assertEquals("c1", input.get(1).get("call_id").asText());
    }

    @Test
    void failuresAreClassifiedLikeTheChatClient() {
        response = "{}";
        assertFalse(assertThrows(ModelException.class, () -> chat(new Message.UserMessage("q"))).retryable());
        status = 429;
        assertTrue(assertThrows(ModelException.class, () -> chat(new Message.UserMessage("q"))).retryable());
        status = 401;
        ModelException denied = assertThrows(ModelException.class, () -> chat(new Message.UserMessage("q")));
        assertFalse(denied.retryable());
        assertFalse(denied.getMessage().contains("sk-secret"));
    }
}
