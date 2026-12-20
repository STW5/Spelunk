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
 * F2 rule model backed by the Claude Code CLI in non-interactive mode.
 *
 * <p>Each call starts {@code claude --print} as a direct child process (no shell), sends the
 * prompt on stdin, and asks for a single JSON result validated against the caller's schema
 * ({@code --json-schema}). The {@code structured_output} value of that result is returned as
 * compact JSON.
 *
 * <p>The child is isolated from the host configuration: no built-in tools, no MCP servers, no
 * user/project/local settings (and so no settings hooks), safe mode for plugins and other
 * customizations, no slash commands, no session persistence, and an empty temporary working
 * directory so no project {@code CLAUDE.md} or {@code .claude/} is discovered. Authentication is
 * left to the CLI's own login; this class never reads or passes credentials.
 *
 * <p>Process limits and error reporting are shared with other CLI-backed models through
 * {@link CliProcess}: bounded time and output, and messages that never include the prompt,
 * schema, or raw CLI output.
 */
@Component
@ConditionalOnProperty(name = "spelunk.llm.provider", havingValue = "claude-code", matchIfMissing = true)
class ClaudeRuleModel implements RuleModel {

    static final String MODEL = "claude-opus-5-5";
    static final String EFFORT = "medium";

    private static final String LABEL = "Claude CLI";

    private final List<String> launcher;
    private final CliProcess process;
    private final JsonMapper json = JsonMapper.builder().build();

    @Autowired
    ClaudeRuleModel(
            @Value("${spelunk.claude.executable:claude}") String executable,
            @Value("${spelunk.claude.timeout:PT5M}") Duration timeout,
            @Value("${spelunk.claude.max-response-bytes:1048576}") int maxResponseBytes) {
        this(List.of(executable), timeout, maxResponseBytes);
    }

    /**
     * @param launcher the executable followed by any fixed leading arguments; started directly,
     *                 never through a shell
     */
    ClaudeRuleModel(List<String> launcher, Duration timeout, int maxResponseBytes) {
        if (launcher.isEmpty() || launcher.get(0).isBlank()) {
            throw new IllegalArgumentException("Claude CLI executable must not be blank");
        }
        this.process = new CliProcess(LABEL, timeout, maxResponseBytes);
        this.launcher = List.copyOf(launcher);
    }

    @Override
    public String id() {
        return "claude-code:" + MODEL;
    }

    @Override
    public String extract(String prompt, String jsonSchema) throws IOException {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Rule prompt must not be blank");
        }
        String schema = compactSchema(jsonSchema);
        Path workDir = Files.createTempDirectory("spelunk-claude-");
        try {
            byte[] stdout = process.run(command(schema), prompt.getBytes(StandardCharsets.UTF_8), workDir, env -> {
                // Do not let the child think it is nested inside the host Claude Code session.
                env.remove("CLAUDECODE");
                env.remove("CLAUDE_CODE_ENTRYPOINT");
            });
            return structuredOutput(stdout);
        } finally {
            CliProcess.deleteQuietly(workDir);
        }
    }

    /** Flags follow `claude --help` (2.1.x) and the Claude Code CLI reference. */
    List<String> command(String schema) {
        List<String> cmd = new ArrayList<>(launcher);
        cmd.addAll(List.of(
                "--print",
                "--model", MODEL,
                "--effort", EFFORT,
                "--output-format", "json",
                "--json-schema", schema,
                "--tools", "",
                "--strict-mcp-config",
                "--setting-sources", "",
                "--safe-mode",
                "--disable-slash-commands",
                "--no-session-persistence",
                "--no-chrome",
                "--permission-mode", "dontAsk"));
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
            throw new IOException("Claude CLI response was not valid JSON");
        }
        if (envelope == null || !envelope.isObject()) {
            throw new IOException("Claude CLI response was not a JSON object");
        }
        JsonNode isError = envelope.get("is_error");
        String subtype = envelope.path("subtype").asString("");
        if ((isError != null && isError.asBoolean(false)) || (!subtype.isEmpty() && !"success".equals(subtype))) {
            throw new IOException("Claude CLI reported an error" + (CliProcess.safeToken(subtype) ? " (" + subtype + ")" : ""));
        }
        JsonNode structured = envelope.get("structured_output");
        if (structured == null || structured.isNull() || structured.isMissingNode()) {
            throw new IOException("Claude CLI response had no structured_output");
        }
        return json.writeValueAsString(structured);
    }
}
