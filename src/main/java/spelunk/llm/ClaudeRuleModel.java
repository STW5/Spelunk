package spelunk.llm;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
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
 * <p>Execution is bounded by a wall-clock timeout and a stdout byte cap. On timeout, overflow or
 * interrupt the child and its descendants are killed. Error messages name only the failure kind
 * and never include the prompt, schema, or raw CLI output.
 */
@Component
@ConditionalOnProperty(name = "spelunk.llm.provider", havingValue = "claude-code", matchIfMissing = true)
class ClaudeRuleModel implements RuleModel {

    static final String MODEL = "claude-opus-5-5";
    static final String EFFORT = "medium";

    private static final int STDERR_LIMIT = 64 * 1024;
    private static final Duration KILL_GRACE = Duration.ofSeconds(5);

    private final List<String> launcher;
    private final Duration timeout;
    private final int maxResponseBytes;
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
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("Claude CLI timeout must be positive");
        }
        if (maxResponseBytes <= 0) {
            throw new IllegalArgumentException("Claude CLI response limit must be positive");
        }
        this.launcher = List.copyOf(launcher);
        this.timeout = timeout;
        this.maxResponseBytes = maxResponseBytes;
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
            byte[] stdout = run(command(schema), prompt.getBytes(StandardCharsets.UTF_8), workDir);
            return structuredOutput(stdout);
        } finally {
            deleteQuietly(workDir);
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

    private byte[] run(List<String> cmd, byte[] input, Path workDir) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(workDir.toFile());
        Map<String, String> env = pb.environment();
        // Do not let the child think it is nested inside the host Claude Code session.
        env.remove("CLAUDECODE");
        env.remove("CLAUDE_CODE_ENTRYPOINT");

        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            throw new IOException("Claude CLI could not be started");
        }

        BoundedSink out = new BoundedSink(maxResponseBytes);
        BoundedSink err = new BoundedSink(STDERR_LIMIT);
        AtomicBoolean overflow = new AtomicBoolean();
        Thread writer = daemon("claude-stdin", () -> writeAll(process.getOutputStream(), input));
        Thread outReader = daemon("claude-stdout", () -> {
            if (!out.drain(process.getInputStream())) {
                overflow.set(true);
                kill(process);
            }
        });
        Thread errReader = daemon("claude-stderr", () -> err.drain(process.getErrorStream()));
        writer.start();
        outReader.start();
        errReader.start();

        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                kill(process);
                throw new IOException("Claude CLI timed out after " + timeout);
            }
            outReader.join(KILL_GRACE.toMillis());
            errReader.join(KILL_GRACE.toMillis());
            if (outReader.isAlive()) {
                // A leftover descendant still holds stdout open; the response may be incomplete.
                kill(process);
                throw new IOException("Claude CLI output did not close after exit");
            }
        } catch (InterruptedException e) {
            kill(process);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Claude CLI call was interrupted");
        }

        if (overflow.get() || out.truncated()) {
            throw new IOException("Claude CLI response exceeded " + maxResponseBytes + " bytes");
        }
        int status = process.exitValue();
        if (status != 0) {
            throw new IOException("Claude CLI exited with status " + status);
        }
        return out.bytes();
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
            throw new IOException("Claude CLI reported an error" + (safeToken(subtype) ? " (" + subtype + ")" : ""));
        }
        JsonNode structured = envelope.get("structured_output");
        if (structured == null || structured.isNull() || structured.isMissingNode()) {
            throw new IOException("Claude CLI response had no structured_output");
        }
        return json.writeValueAsString(structured);
    }

    private static boolean safeToken(String s) {
        return !s.isEmpty() && s.length() <= 64 && s.matches("[A-Za-z0-9_\\-]+");
    }

    private static void writeAll(OutputStream stdin, byte[] input) {
        try (stdin) {
            stdin.write(input);
        } catch (IOException ignored) {
            // The child exited or closed stdin early; its exit status reports the failure.
        }
    }

    private static void kill(Process process) {
        ProcessHandle handle = process.toHandle();
        List<ProcessHandle> descendants = handle.descendants().toList();
        descendants.forEach(ProcessHandle::destroy);
        process.destroy();
        try {
            if (!process.waitFor(KILL_GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
        descendants.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
    }

    private static Thread daemon(String name, Runnable body) {
        Thread t = new Thread(body, name);
        t.setDaemon(true);
        return t;
    }

    private static void deleteQuietly(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // Best effort: a leftover empty temp directory is harmless.
                }
            });
        } catch (IOException ignored) {
            // Best effort.
        }
    }

    /** Collects up to {@code limit} bytes and keeps draining past it so the child never blocks. */
    private static final class BoundedSink {
        private final int limit;
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        private volatile boolean truncated;

        BoundedSink(int limit) {
            this.limit = limit;
        }

        /** @return false when the stream exceeded the limit */
        boolean drain(InputStream in) {
            byte[] chunk = new byte[8192];
            try (in) {
                int n;
                while ((n = in.read(chunk)) != -1) {
                    int room = limit - buf.size();
                    if (n > room) {
                        buf.write(chunk, 0, Math.max(room, 0));
                        truncated = true;
                        return false;
                    }
                    buf.write(chunk, 0, n);
                }
            } catch (IOException ignored) {
                // Stream closed because the process was killed.
            }
            return true;
        }

        boolean truncated() {
            return truncated;
        }

        byte[] bytes() {
            return buf.toByteArray();
        }
    }
}
