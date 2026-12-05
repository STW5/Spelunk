package spelunk.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class OpenAiCompatibleRuleModelTest {

    private static final String PATH = "/v1/chat/completions";
    private static final String SCHEMA = "{\"type\":\"object\",\"additionalProperties\":false}";
    private static final String TOKEN = "synthetic-token";
    private static final String PROMPT = "synthetic source snippet";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private HttpServer server;
    private String endpoint;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + PATH;
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void postsProvidedSchemaAndPromptAndReadsTheStructuredCompletion() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> method = new AtomicReference<>();
        AtomicReference<JsonNode> request = new AtomicReference<>();
        server.createContext(PATH, exchange -> {
            method.set(exchange.getRequestMethod());
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            request.set(JSON.readTree(exchange.getRequestBody()));
            reply(exchange, 200, completion("stop", Map.of("content", "{\"rules\":[]}")));
        });
        server.start();

        OpenAiCompatibleRuleModel model = model(4_096, Duration.ofSeconds(4));
        assertEquals("{\"rules\":[]}", model.extract(PROMPT, SCHEMA));
        assertEquals("openai-compatible:test-model", model.id());
        assertEquals("POST", method.get());
        assertEquals("Bearer " + TOKEN, authorization.get());
        JsonNode json = request.get();
        assertEquals("test-model", json.path("model").asString());
        assertEquals("user", json.at("/messages/0/role").asString());
        assertEquals(PROMPT, json.at("/messages/0/content").asString());
        assertEquals("json_schema", json.at("/response_format/type").asString());
        assertTrue(json.at("/response_format/json_schema/strict").asBoolean());
        assertEquals(JSON.readTree(SCHEMA), json.at("/response_format/json_schema/schema"));
    }

    @Test
    void neverFollowsRedirectsOrEchoesTheResponse() {
        AtomicInteger redirected = new AtomicInteger();
        server.createContext(PATH, exchange -> {
            exchange.getResponseHeaders().set("Location", "/redirect-target");
            reply(exchange, 307, "do not echo: " + TOKEN + " " + PROMPT);
        });
        server.createContext("/redirect-target", exchange -> {
            redirected.incrementAndGet();
            reply(exchange, 200, "unreachable");
        });
        server.start();

        IOException error = assertThrows(IOException.class,
                () -> model(4_096, Duration.ofSeconds(4)).extract(PROMPT, SCHEMA));
        assertEquals("Model API returned HTTP 307", error.getMessage());
        assertEquals(0, redirected.get());
    }

    @Test
    void rejectsRefusalsAndTruncationBeforeTheCallerCanStoreRules() {
        AtomicReference<String> response = new AtomicReference<>(
                completion("stop", Map.of("refusal", "sensitive refusal")));
        server.createContext(PATH, exchange -> reply(exchange, 200, response.get()));
        server.start();

        OpenAiCompatibleRuleModel model = model(4_096, Duration.ofSeconds(4));
        assertEquals("Model API refused rule extraction",
                assertThrows(IOException.class, () -> model.extract(PROMPT, SCHEMA)).getMessage());
        response.set(completion("length", Map.of("content", "{\"rules\":[]}")));
        assertEquals("Model API returned an incomplete completion",
                assertThrows(IOException.class, () -> model.extract(PROMPT, SCHEMA)).getMessage());
        response.set(completion("stop", Map.of("content", "bad JSON with " + TOKEN)));
        assertEquals("Model API returned invalid JSON",
                assertThrows(IOException.class, () -> model.extract(PROMPT, SCHEMA)).getMessage());
    }

    @Test
    void capsAChunkedResponseBeforeParsing() {
        server.createContext(PATH, exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (var body = exchange.getResponseBody()) {
                body.write("x".repeat(2_048).getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();

        IOException error = assertThrows(IOException.class,
                () -> model(128, Duration.ofSeconds(4)).extract(PROMPT, SCHEMA));
        assertEquals("Model API response exceeded the configured byte limit", error.getMessage());
    }

    @Test
    void deadlineCoversTheBodyAfterResponseHeadersArrive() {
        CountDownLatch sentHeaders = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        server.createContext(PATH, exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (var body = exchange.getResponseBody()) {
                body.write('{');
                body.flush();
                sentHeaders.countDown();
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();

        try {
            IOException error = assertThrows(IOException.class,
                    () -> model(4_096, Duration.ofMillis(900)).extract(PROMPT, SCHEMA));
            assertEquals(0, sentHeaders.getCount());
            assertEquals("Model API timed out", error.getMessage());
        } finally {
            release.countDown();
        }
    }

    @Test
    void validatesOperatorConfigurationWithoutPrintingSecrets() {
        Duration timeout = Duration.ofSeconds(4);
        assertThrows(IllegalArgumentException.class, () ->
                new OpenAiCompatibleRuleModel("http://example.com" + PATH, "test-model", TOKEN, timeout, 128, JSON));
        IllegalArgumentException invalidToken = assertThrows(IllegalArgumentException.class, () ->
                new OpenAiCompatibleRuleModel(endpoint, "test-model", TOKEN + "\n", timeout, 128, JSON));
        assertFalse(invalidToken.getMessage().contains(TOKEN));
    }

    private OpenAiCompatibleRuleModel model(int responseLimit, Duration timeout) {
        return new OpenAiCompatibleRuleModel(endpoint, "test-model", TOKEN, timeout, responseLimit, JSON);
    }

    private static String completion(String finish, Map<String, String> message) {
        return JSON.writeValueAsString(Map.of("choices", new Object[]{
                Map.of("message", message, "finish_reason", finish)
        }));
    }

    private static void reply(HttpExchange exchange, int status, String text) throws IOException {
        byte[] response = text.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, response.length);
        try (var body = exchange.getResponseBody()) {
            body.write(response);
        }
    }
}
