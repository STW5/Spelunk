package spelunk.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Drives {@link ClaudeRuleModel} against {@link FakeClaude}, a JVM child that stands in for the
 * Claude Code CLI. No live or paid model call is made.
 */
class ClaudeRuleModelTest {

    private static final String PROMPT = "SYNTHETIC-PROMPT order total must be positive";
    private static final String SCHEMA = "{ \"type\": \"object\", \"properties\": { \"rules\": { \"type\": \"array\" } } }";

    @TempDir
    Path tmp;

    private ClaudeRuleModel model(String mode) {
        return model(mode, Duration.ofSeconds(30), 1 << 20);
    }

    private ClaudeRuleModel model(String mode, Duration timeout, int maxBytes) {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return new ClaudeRuleModel(
                List.of(java, "-cp", System.getProperty("java.class.path"), FakeClaude.class.getName(),
                        mode, tmp.toString()),
                timeout, maxBytes);
    }

    private List<String> recordedArgs() throws IOException {
        List<String> lines = Files.readAllLines(tmp.resolve("args.txt"), StandardCharsets.UTF_8);
        return lines.stream().map(s -> s.replace("\\n", "\n")).toList();
    }

    private static String flag(List<String> args, String name) {
        int i = args.indexOf(name);
        assertTrue(i >= 0 && i + 1 < args.size(), "missing " + name);
        return args.get(i + 1);
    }

    private static String trace(Throwable e) {
        StringWriter w = new StringWriter();
        e.printStackTrace(new PrintWriter(w));
        return w.toString();
    }

    @Test
    void returnsStructuredOutputAndUsesIsolatedPrintMode() throws Exception {
        String result = model("success").extract(PROMPT, SCHEMA);

        assertEquals("{\"rules\":[{\"kind\":\"branch\",\"line\":42}]}", result);

        List<String> args = recordedArgs();
        assertEquals("--print", args.get(0));
        assertEquals("claude-opus-5-5", flag(args, "--model"));
        assertEquals("medium", flag(args, "--effort"));
        assertEquals("json", flag(args, "--output-format"));
        assertEquals("{\"type\":\"object\",\"properties\":{\"rules\":{\"type\":\"array\"}}}", flag(args, "--json-schema"));
        assertEquals("", flag(args, "--tools"));
        assertEquals("", flag(args, "--setting-sources"));
        assertEquals("dontAsk", flag(args, "--permission-mode"));
        for (String f : List.of("--strict-mcp-config", "--safe-mode", "--disable-slash-commands",
                "--no-session-persistence", "--no-chrome")) {
            assertTrue(args.contains(f), f);
        }
        assertFalse(args.contains("--mcp-config"));
        assertFalse(args.contains("--bare"), "--bare would bypass the CLI login");
        assertTrue(args.stream().noneMatch(a -> a.contains("SYNTHETIC-PROMPT")), "prompt must not be an argument");

        assertEquals(PROMPT, Files.readString(tmp.resolve("stdin.txt"), StandardCharsets.UTF_8));

        Path cwd = Path.of(Files.readString(tmp.resolve("cwd.txt"), StandardCharsets.UTF_8));
        assertTrue(cwd.getFileName().toString().startsWith("spelunk-claude-"));
        assertFalse(Files.exists(cwd), "temporary working directory is removed");
        assertEquals("absent", Files.readString(tmp.resolve("env.txt"), StandardCharsets.UTF_8));
    }

    @Test
    void shellMetacharactersAreNotInterpreted() throws Exception {
        String prompt = "$(touch " + tmp.resolve("pwned") + "); `id` | rm -rf / ; 'q\" \n line2";
        String schema = "{\"description\":\"$(touch " + tmp.resolve("pwned2") + ") ; `id`\"}";

        model("success").extract(prompt, schema);

        assertEquals(prompt, Files.readString(tmp.resolve("stdin.txt"), StandardCharsets.UTF_8));
        assertTrue(flag(recordedArgs(), "--json-schema").contains("$(touch "));
        assertFalse(Files.exists(tmp.resolve("pwned")));
        assertFalse(Files.exists(tmp.resolve("pwned2")));
    }

    @Test
    void errorEnvelopeIsReportedWithoutOutput() {
        IOException e = assertThrows(IOException.class, () -> model("error").extract(PROMPT, SCHEMA));

        assertEquals("Claude CLI reported an error (error_max_structured_output_retries)", e.getMessage());
        assertFalse(trace(e).contains("SECRET-OUTPUT"));
        assertFalse(trace(e).contains("SYNTHETIC-PROMPT"));
    }

    @Test
    void invalidJsonIsReportedWithoutRawOutput() {
        IOException e = assertThrows(IOException.class, () -> model("invalid").extract(PROMPT, SCHEMA));

        assertEquals("Claude CLI response was not valid JSON", e.getMessage());
        assertNull(e.getCause());
        assertFalse(trace(e).contains("SECRET-OUTPUT"));
    }

    @Test
    void missingStructuredOutputIsRejected() {
        IOException e = assertThrows(IOException.class, () -> model("nostructured").extract(PROMPT, SCHEMA));

        assertEquals("Claude CLI response had no structured_output", e.getMessage());
        assertFalse(trace(e).contains("SECRET-OUTPUT"));
    }

    @Test
    void nonZeroExitReportsStatusOnly() {
        IOException e = assertThrows(IOException.class, () -> model("exit3").extract(PROMPT, SCHEMA));

        assertEquals("Claude CLI exited with status 3", e.getMessage());
        assertFalse(trace(e).contains("SECRET-OUTPUT"));
        assertFalse(trace(e).contains("SYNTHETIC-PROMPT"));
    }

    @Test
    void oversizedResponseIsRejected() {
        IOException e = assertThrows(IOException.class,
                () -> model("flood", Duration.ofSeconds(30), 4096).extract(PROMPT, SCHEMA));

        assertEquals("Claude CLI response exceeded 4096 bytes", e.getMessage());
    }

    @Test
    void timeoutKillsChild() throws Exception {
        long start = System.nanoTime();
        IOException e = assertThrows(IOException.class,
                () -> model("hang", Duration.ofMillis(1500), 1 << 20).extract(PROMPT, SCHEMA));

        assertEquals("Claude CLI timed out after PT1.5S", e.getMessage());
        assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(20)) < 0);
        assertChildGone();
    }

    @Test
    void interruptKillsChildAndKeepsInterruptFlag() throws Exception {
        ClaudeRuleModel m = model("hang", Duration.ofMinutes(5), 1 << 20);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<Boolean> interrupted = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                m.extract(PROMPT, SCHEMA);
            } catch (Throwable t) {
                failure.set(t);
                interrupted.set(Thread.currentThread().isInterrupted());
            }
        });
        caller.start();
        Path pid = tmp.resolve("pid.txt");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!Files.exists(pid) && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertTrue(Files.exists(pid), "fake child did not start");
        caller.interrupt();
        caller.join(TimeUnit.SECONDS.toMillis(20));

        assertFalse(caller.isAlive());
        assertInstanceOf(InterruptedIOException.class, failure.get());
        assertEquals("Claude CLI call was interrupted", failure.get().getMessage());
        assertTrue(interrupted.get());
        assertChildGone();
    }

    @Test
    void missingExecutableFailsCleanly() {
        ClaudeRuleModel m = new ClaudeRuleModel(List.of(tmp.resolve("no-such-claude").toString()),
                Duration.ofSeconds(5), 1024);

        IOException e = assertThrows(IOException.class, () -> m.extract(PROMPT, SCHEMA));
        assertEquals("Claude CLI could not be started", e.getMessage());
    }

    @Test
    void invalidInputsAreRejectedBeforeLaunch() {
        ClaudeRuleModel m = model("success");

        assertThrows(IllegalArgumentException.class, () -> m.extract(" ", SCHEMA));
        assertEquals("Rule JSON schema is not valid JSON",
                assertThrows(IllegalArgumentException.class, () -> m.extract(PROMPT, "{nope")).getMessage());
        assertThrows(IllegalArgumentException.class, () -> m.extract(PROMPT, "[]"));
        assertFalse(Files.exists(tmp.resolve("args.txt")), "no process was started");
        assertThrows(IllegalArgumentException.class, () -> new ClaudeRuleModel(List.of(" "), Duration.ofSeconds(1), 1));
        assertThrows(IllegalArgumentException.class, () -> new ClaudeRuleModel(List.of("claude"), Duration.ZERO, 1));
        assertThrows(IllegalArgumentException.class, () -> new ClaudeRuleModel(List.of("claude"), Duration.ofSeconds(1), 0));
    }

    @Test
    void idNamesTheModel() {
        assertEquals("claude-code:claude-opus-5-5", model("success").id());
    }

    private void assertChildGone() throws Exception {
        long pid = Long.parseLong(Files.readString(tmp.resolve("pid.txt")).trim());
        CompletableFuture<ProcessHandle> exit = ProcessHandle.of(pid).map(ProcessHandle::onExit)
                .orElse(CompletableFuture.completedFuture(null));
        exit.get(20, TimeUnit.SECONDS);
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "child still running");
    }

    /** Stand-in for the Claude CLI: {@code FakeClaude <mode> <recordDir> <claude args...>}. */
    public static final class FakeClaude {
        public static void main(String[] argv) throws Exception {
            String mode = argv[0];
            Path dir = Path.of(argv[1]);
            Files.writeString(dir.resolve("pid.txt"), Long.toString(ProcessHandle.current().pid()));
            StringBuilder args = new StringBuilder();
            for (int i = 2; i < argv.length; i++) {
                args.append(argv[i].replace("\n", "\\n")).append('\n');
            }
            Files.writeString(dir.resolve("args.txt"), args, StandardCharsets.UTF_8);
            Files.writeString(dir.resolve("cwd.txt"), Path.of("").toAbsolutePath().toString());
            Files.writeString(dir.resolve("env.txt"), System.getenv("CLAUDECODE") == null ? "absent" : "present");
            if ("hang".equals(mode)) {
                Thread.sleep(TimeUnit.MINUTES.toMillis(10));
                return;
            }
            byte[] stdin = System.in.readAllBytes();
            Files.write(dir.resolve("stdin.txt"), stdin);
            switch (mode) {
                case "success" -> System.out.print("{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,"
                        + "\"result\":\"SECRET-OUTPUT\",\"session_id\":\"x\",\"total_cost_usd\":0.01,"
                        + "\"structured_output\":{\"rules\":[{\"kind\":\"branch\",\"line\":42}]}}");
                case "error" -> System.out.print("{\"type\":\"result\",\"subtype\":\"error_max_structured_output_retries\","
                        + "\"is_error\":true,\"result\":\"SECRET-OUTPUT\"}");
                case "invalid" -> System.out.print("SECRET-OUTPUT {not json");
                case "nostructured" -> System.out.print("{\"type\":\"result\",\"subtype\":\"success\","
                        + "\"is_error\":false,\"result\":\"SECRET-OUTPUT\"}");
                case "exit3" -> {
                    System.out.print("SECRET-OUTPUT");
                    System.err.print("SECRET-OUTPUT on stderr");
                    System.out.flush();
                    System.exit(3);
                }
                case "flood" -> {
                    byte[] chunk = new byte[8192];
                    java.util.Arrays.fill(chunk, (byte) 'x');
                    for (int i = 0; i < 10_000; i++) {
                        System.out.write(chunk);
                    }
                }
                default -> System.exit(64);
            }
            System.out.flush();
        }
    }
}
