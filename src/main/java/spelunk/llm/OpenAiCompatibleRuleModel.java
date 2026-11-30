package spelunk.llm;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import spelunk.application.RuleModel;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** An operator-configured Chat Completions endpoint with JSON Schema support. */
@Component
@Lazy
@ConditionalOnProperty(name = "spelunk.llm.provider", havingValue = "openai-compatible")
class OpenAiCompatibleRuleModel implements RuleModel {

    private static final String DEFAULT_ENDPOINT = "https://api.openai.com/v1/chat/completions";

    private final HttpClient client;
    private final JsonMapper json;
    private final URI endpoint;
    private final String model;
    private final String apiKey;
    private final Duration timeout;
    private final long timeoutNanos;
    private final int responseLimit;

    @Autowired
    OpenAiCompatibleRuleModel(Environment environment, JsonMapper json) {
        this(environment.getProperty("spelunk.llm.endpoint", DEFAULT_ENDPOINT),
                environment.getProperty("spelunk.llm.model", ""),
                environment.getProperty("spelunk.llm.api-key", ""),
                environment.getProperty("spelunk.llm.timeout", Duration.class, Duration.ofMinutes(2)),
                environment.getProperty("spelunk.llm.max-response-bytes", Integer.class, 1_048_576),
                json);
    }

    OpenAiCompatibleRuleModel(String endpoint, String model, String apiKey, Duration timeout,
                              int responseLimit, JsonMapper json) {
        this.endpoint = parseEndpoint(endpoint);
        if (model.isBlank()) {
            throw new IllegalArgumentException("SPELUNK_LLM_MODEL must name a model");
        }
        if (apiKey.isBlank() || apiKey.chars().anyMatch(c -> c < '!' || c > '~')) {
            throw new IllegalArgumentException("SPELUNK_LLM_API_KEY must be a valid bearer token");
        }
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("SPELUNK_LLM_TIMEOUT must be positive");
        }
        if (responseLimit <= 0) {
            throw new IllegalArgumentException("SPELUNK_LLM_MAX_RESPONSE_BYTES must be positive");
        }
        this.model = model.strip();
        this.apiKey = apiKey;
        this.timeout = timeout;
        this.timeoutNanos = timeout.toNanos();
        this.responseLimit = responseLimit;
        this.json = json;
        client = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public String id() {
        return "openai-compatible:" + model;
    }

    @Override
    public String extract(String prompt, String jsonSchema) throws IOException {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Rule prompt must not be blank");
        }
        JsonNode schema;
        try {
            schema = json.readTree(jsonSchema);
        } catch (JacksonException | IllegalArgumentException e) {
            throw new IOException("Rule schema must be a JSON object");
        }
        if (schema == null || !schema.isObject()) {
            throw new IOException("Rule schema must be a JSON object");
        }
        String body = json.writeValueAsString(Map.of(
                "model", model,
                "messages", List.of(Map.of("role", "user", "content", prompt)),
                "response_format", Map.of(
                        "type", "json_schema",
                        "json_schema", Map.of("name", "spelunk_rules", "strict", true, "schema", schema))));
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<byte[]> response = send(request);
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("Model API returned HTTP " + response.statusCode());
        }
        return structuredOutput(response.body());
    }

    private HttpResponse<byte[]> send(HttpRequest request) throws IOException {
        CompletableFuture<HttpResponse<byte[]>> pending = client.sendAsync(request,
                ignored -> new BoundedBody(responseLimit));
        try {
            return pending.get(timeoutNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw new IOException("Model API timed out");
        } catch (InterruptedException e) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Model API request interrupted");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof HttpTimeoutException) {
                throw new IOException("Model API timed out");
            }
            if (cause instanceof OversizedResponse) {
                throw new IOException("Model API response exceeded the configured byte limit");
            }
            throw new IOException("Model API request failed");
        }
    }

    private String structuredOutput(byte[] response) throws IOException {
        try {
            JsonNode completion = json.readTree(response);
            if (completion == null || !completion.isObject()) {
                throw new IOException("Model API returned an invalid completion");
            }
            JsonNode choices = completion.path("choices");
            if (!choices.isArray() || choices.size() != 1) {
                throw new IOException("Model API returned an invalid completion");
            }
            JsonNode choice = choices.get(0);
            JsonNode message = choice.path("message");
            if (message.hasNonNull("refusal")) {
                throw new IOException("Model API refused rule extraction");
            }
            if (!"stop".equals(choice.path("finish_reason").asString())) {
                throw new IOException("Model API returned an incomplete completion");
            }
            JsonNode content = message.path("content");
            if (content.isString() && !content.asString().isBlank()) {
                JsonNode output = json.readTree(content.asString());
                if (output != null && output.isObject()) {
                    return output.toString();
                }
            }
            throw new IOException("Model API returned invalid structured output");
        } catch (JacksonException e) {
            throw new IOException("Model API returned invalid JSON");
        }
    }

    private static URI parseEndpoint(String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("SPELUNK_LLM_ENDPOINT must be a valid URI");
        }
        String host = uri.getHost();
        boolean loopback = "127.0.0.1".equals(host) || "[::1]".equals(host);
        boolean secure = "https".equalsIgnoreCase(uri.getScheme());
        if (host == null || uri.getUserInfo() != null || uri.getFragment() != null
                || !(secure || (loopback && "http".equalsIgnoreCase(uri.getScheme())))) {
            throw new IllegalArgumentException("SPELUNK_LLM_ENDPOINT requires HTTPS or literal loopback HTTP");
        }
        return uri;
    }

    private static final class OversizedResponse extends IOException {}

    /** Counts bytes as the client reads them, including when a server streams without Content-Length. */
    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final int limit;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;

        BoundedBody(int limit) {
            this.limit = limit;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                int length = buffer.remaining();
                if (length > limit - bytes.size()) {
                    result.completeExceptionally(new OversizedResponse());
                    subscription.cancel();
                    return;
                }
                byte[] chunk = new byte[length];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable error) {
            result.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            result.complete(bytes.toByteArray());
        }
    }
}
