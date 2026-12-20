package spelunk.llm;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import spelunk.application.RuleModel;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * F2 rule model backed by the Google Antigravity CLI ({@code agy}) in print mode.
 *
 * <p>agy signs in with the operator's Google account and draws on that account's Google AI plan
 * quota, so extraction adds no per-token charge. Each call starts {@code agy} as a direct child
 * process (no shell), pipes the prompt on stdin (agy reads a piped prompt when no {@code -p} value
 * is given), and asks for one JSON result validated against the caller's schema
 * ({@code --json-schema}). The {@code structured_output} value of that result is returned as
 * compact JSON.
 *
 * <p>The child runs in read-only plan mode with terminal sandboxing and an embedded server, in an
 * empty temporary working directory. agy has no switch that removes its tools, so these modes are
 * the isolation boundary; headless runs fail instead of waiting when a tool needs permission. Gemini API key variables are removed from its environment so a bring-your-own-key
 * setup can never route extraction to a billed API. Authentication is left to {@code agy login};
 * this class never reads or passes credentials. Limits and error reporting follow
 * {@link CliProcess}.
 */
@Component
@ConditionalOnProperty(name = "spelunk.llm.provider", havingValue = "antigravity")
class AntigravityRuleModel implements RuleModel {

    static final String DEFAULT_MODEL = "gemini-helium-high";
    /** Environment variables that would let agy bill a Gemini API key instead of the plan quota. */
    static final List<String> BILLED_KEY_VARIABLES = List.of(
            "GEMINI_API_KEY", "GOOGLE_API_KEY", "GOOGLE_GENAI_USE_VERTEXAI", "GOOGLE_APPLICATION_CREDENTIALS");

    private static final String LABEL = "Antigravity CLI";

    private final List<String> launcher;
    private final String model;
    private final CliProcess process;
    private final JsonMapper json = JsonMapper.builder().build();

    @Autowired
    AntigravityRuleModel(
            @Value("${spelunk.antigravity.executable:agy}") String executable,
            @Value("${spelunk.antigravity.model:" + DEFAULT_MODEL + "}") String model,
            @Value("${spelunk.antigravity.timeout:PT5M}") Duration timeout,
            @Value("${spelunk.antigravity.max-response-bytes:1048576}") int maxResponseBytes) {
        this(List.of(executable), model, timeout, maxResponseBytes);
    }

    /**
     * @param launcher the executable followed by any fixed leading arguments; started directly,
     *                 never through a shell
     */
    AntigravityRuleModel(List<String> launcher, String model, Duration timeout, int maxResponseBytes) {
        if (launcher.isEmpty() || launcher.get(0).isBlank()) {
            throw new IllegalArgumentException(LABEL + " executable must not be blank");
        }
        if (model == null || !model.matches("[a-z0-9][a-z0-9.\\-]{0,63}")) {
            throw new IllegalArgumentException(LABEL + " model must be an agy model id such as " + DEFAULT_MODEL);
        }
        this.process = new CliProcess(LABEL, timeout, maxResponseBytes);
        this.launcher = List.copyOf(launcher);
        this.model = model;
    }

    @Override
    public String id() {
        return "antigravity:" + model;
    }

    @Override
    public String extract(String prompt, String jsonSchema) throws IOException {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Rule prompt must not be blank");
        }
        if (prompt.stripLeading().startsWith("/")) {
            // agy would expand a leading slash as a command or skill (expansion stays on for plan mode).
            throw new IllegalArgumentException("Rule prompt must not start with a slash");
        }
        String schema = compactSchema(jsonSchema);
        Path workDir = Files.createTempDirectory("spelunk-agy-");
        try {
            byte[] stdout = process.run(command(schema), prompt.getBytes(StandardCharsets.UTF_8), workDir,
                    env -> BILLED_KEY_VARIABLES.forEach(env::remove));
            return structuredOutput(stdout);
        } finally {
            CliProcess.deleteQuietly(workDir);
        }
    }

    /**
     * Flags follow `agy --help` (1.6.x). No {@code -p}: the prompt is piped on stdin so source code
     * never appears in the process list. Slash-command expansion stays on because plan mode depends
     * on it, and {@link #extract} rejects a prompt that starts with a slash. {@code --no-server}
     * keeps each call off the operator's shared agy server and its sessions.
     */
    List<String> command(String schema) {
        List<String> cmd = new ArrayList<>(launcher);
        cmd.addAll(List.of(
                "--no-server",
                "--model", model,
                "--mode", "plan",
                "--sandbox",
                "--output-format", "json",
                "--json-schema", schema));
        return cmd;
    }

    private String compactSchema(String jsonSchema) {
        if (jsonSchema == null) {
            throw new IllegalArgumentException("Rule JSON schema must not be null");
        }
        JsonNode node;
        try {
            node = json.readTree(jsonSchema);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Rule JSON schema is not valid JSON");
        }
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("Rule JSON schema must be a JSON object");
        }
        return json.writeValueAsString(node);
    }

    private String structuredOutput(byte[] stdout) throws IOException {
        JsonNode envelope;
        try {
            envelope = json.readTree(stdout);
        } catch (JacksonException e) {
            // Deliberately unchained: parser messages quote the raw output.
            throw new IOException(LABEL + " response was not valid JSON");
        }
        if (envelope == null || !envelope.isObject()) {
            throw new IOException(LABEL + " response was not a JSON object");
        }
        String status = envelope.path("status").asString("");
        if (!"SUCCESS".equals(status)) {
            // The error text can quote the prompt, so only a safe status token is reported.
            throw new IOException(LABEL + " reported an error" + (CliProcess.safeToken(status) ? " (" + status + ")" : ""));
        }
        JsonNode structured = envelope.get("structured_output");
        if (structured == null || structured.isNull() || structured.isMissingNode()) {
            throw new IOException(LABEL + " response had no structured_output");
        }
        return json.writeValueAsString(structured);
    }
}
