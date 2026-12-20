package spelunk.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Drives {@link AntigravityRuleModel} against {@link FakeAgy}, a JVM child that stands in for the
 * Google Antigravity CLI ({@code agy}). No live or paid model call is made.
 */
class AntigravityRuleModelTest {

    private static final String MODEL = "gemini-helium-high";
    private static final String PROMPT = "SYNTHETIC-PROMPT order total must be positive";
    private static final String SCHEMA = "{ \"type\": \"object\", \"properties\": { \"rules\": { \"type\": \"array\" } } }";

    @TempDir
    Path tmp;

    private static String javaBin() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private AntigravityRuleModel model(String mode) {
        return model(mode, MODEL, Duration.ofSeconds(30), 1 << 20);
    }

    private AntigravityRuleModel model(String mode, Duration timeout, int maxBytes) {
        return model(mode, MODEL, timeout, maxBytes);
    }

    private AntigravityRuleModel model(String mode, String modelId, Duration timeout, int maxBytes) {
        return new AntigravityRuleModel(
                List.of(javaBin(), "-cp", System.getProperty("java.class.path"), FakeAgy.class.getName(),
                        mode, tmp.toString()),
                modelId, timeout, maxBytes);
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
    void returnsStructuredOutputAndUsesSandboxedPlanMode() throws Exception {
        String result = model("success").extract(PROMPT, SCHEMA);

        assertEquals("{\"rules\":[{\"kind\":\"branch\",\"line\":42}]}", result);

        List<String> args = recordedArgs();
        assertEquals(MODEL, flag(args, "--model"));
        assertEquals("plan", flag(args, "--mode"));
        assertTrue(args.contains("--sandbox"), "--sandbox");
        assertTrue(args.contains("--no-server"), "must not attach to the operator's shared agy server");
        assertEquals("json", flag(args, "--output-format"));
        assertEquals("{\"type\":\"object\",\"properties\":{\"rules\":{\"type\":\"array\"}}}", flag(args, "--json-schema"));
        assertFalse(args.contains("-p"), "prompt must be piped on stdin, not passed with -p");
        assertFalse(args.contains("--print"), "must not pass --print");
        assertTrue(args.stream().noneMatch(a -> a.contains("SYNTHETIC-PROMPT")), "prompt must not be an argument");

        assertEquals(PROMPT, Files.readString(tmp.resolve("stdin.txt"), StandardCharsets.UTF_8));

        Path cwd = Path.of(Files.readString(tmp.resolve("cwd.txt"), StandardCharsets.UTF_8));
        assertTrue(cwd.getFileName().toString().startsWith("spelunk-agy-"));
        assertFalse(Files.exists(cwd), "temporary working directory is removed");
        assertEquals("absent", Files.readString(tmp.resolve("env.txt"), StandardCharsets.UTF_8));
    }

    @Test
    void billedKeyVariablesAreRemovedFromChildEnvironment() throws Exception {
        ProcessBuilder pb = new ProcessBuilder(
                javaBin(), "-cp", System.getProperty("java.class.path"),
                EnvProbe.class.getName(), tmp.toString());
        Map<String, String> env = pb.environment();
        for (String name : AntigravityRuleModel.BILLED_KEY_VARIABLES) {
            env.put(name, "fake-secret-" + name);
        }
        Process probe = pb.start();
        assertTrue(probe.waitFor(30, TimeUnit.SECONDS), "env probe timed out");
        String output = new String(probe.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String stderr = new String(probe.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, probe.exitValue(), "env probe failed: " + stderr);
        assertEquals("{\"rules\":[{\"kind\":\"branch\",\"line\":42}]}", output);
        assertEquals("absent", Files.readString(tmp.resolve("env.txt"), StandardCharsets.UTF_8));
    }

    @Test
    void errorEnvelopeIsReportedWithoutOutput() {
        IOException e = assertThrows(IOException.class, () -> model("error").extract(PROMPT, SCHEMA));

        assertEquals("Antigravity CLI reported an error (ERROR)", e.getMessage());
        assertFalse(trace(e).contains("SECRET-OUTPUT"));
        assertFalse(trace(e).contains("SYNTHETIC-PROMPT"));
    }

    @Test
    void invalidJsonIsReportedWithoutRawOutput() {
        IOException e = assertThrows(IOException.class, () -> model("invalid").extract(PROMPT, SCHEMA));

        assertEquals("Antigravity CLI response was not valid JSON", e.getMessage());
        assertNull(e.getCause());
        assertFalse(trace(e).contains("SECRET-OUTPUT"));
    }

    @Test
    void missingStructuredOutputIsRejected() {
        IOException e = assertThrows(IOException.class, () -> model("nostructured").extract(PROMPT, SCHEMA));

        assertEquals("Antigravity CLI response had no structured_output", e.getMessage());
        assertFalse(trace(e).contains("SECRET-OUTPUT"));
    }

    @Test
    void nonZeroExitReportsStatusOnly() {
        IOException e = assertThrows(IOException.class, () -> model("exit3").extract(PROMPT, SCHEMA));

        assertEquals("Antigravity CLI exited with status 3", e.getMessage());
        assertFalse(trace(e).contains("SECRET-OUTPUT"));
        assertFalse(trace(e).contains("SYNTHETIC-PROMPT"));
    }

    @Test
    void oversizedResponseIsRejected() {
        IOException e = assertThrows(IOException.class,
                () -> model("flood", Duration.ofSeconds(30), 4096).extract(PROMPT, SCHEMA));

        assertEquals("Antigravity CLI response exceeded 4096 bytes", e.getMessage());
    }

    @Test
    void timeoutKillsChild() throws Exception {
        long start = System.nanoTime();
        IOException e = assertThrows(IOException.class,
                () -> model("hang", Duration.ofMillis(1500), 1 << 20).extract(PROMPT, SCHEMA));

        assertEquals("Antigravity CLI timed out after PT1.5S", e.getMessage());
        assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(20)) < 0);
        assertChildGone();
    }

    @Test
    void missingExecutableFailsCleanly() {
        AntigravityRuleModel m = new AntigravityRuleModel(
                List.of(tmp.resolve("no-such-agy").toString()),
                MODEL, Duration.ofSeconds(5), 1024);

        IOException e = assertThrows(IOException.class, () -> m.extract(PROMPT, SCHEMA));
        assertEquals("Antigravity CLI could not be started", e.getMessage());
    }

    @Test
    void invalidModelIdsAndBlankExecutableAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new AntigravityRuleModel(List.of("agy"), "Gemini-Helium", Duration.ofSeconds(1), 1));
        assertThrows(IllegalArgumentException.class,
                () -> new AntigravityRuleModel(List.of("agy"), "gemini helium", Duration.ofSeconds(1), 1));
        assertThrows(IllegalArgumentException.class,
                () -> new AntigravityRuleModel(List.of("agy"), "--x", Duration.ofSeconds(1), 1));
        assertThrows(IllegalArgumentException.class,
                () -> new AntigravityRuleModel(List.of(" "), MODEL, Duration.ofSeconds(1), 1));
        assertThrows(IllegalArgumentException.class,
                () -> new AntigravityRuleModel(List.of(), MODEL, Duration.ofSeconds(1), 1));
    }

    @Test
    void slashPromptIsRejectedBeforeLaunch() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> model("success").extract("  /some-skill " + PROMPT, SCHEMA));
        assertEquals("Rule prompt must not start with a slash", e.getMessage());
        assertFalse(Files.exists(tmp.resolve("args.txt")), "agy must not be started");
    }

    @Test
    void idNamesTheModel() {
        assertEquals("antigravity:" + MODEL, model("success").id());
    }

    private void assertChildGone() throws Exception {
        long pid = Long.parseLong(Files.readString(tmp.resolve("pid.txt")).trim());
        CompletableFuture<ProcessHandle> exit = ProcessHandle.of(pid).map(ProcessHandle::onExit)
                .orElse(CompletableFuture.completedFuture(null));
        exit.get(20, TimeUnit.SECONDS);
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "child still running");
    }

    /**
     * Runs {@link AntigravityRuleModel} in a child JVM whose environment contains all
     * {@link AntigravityRuleModel#BILLED_KEY_VARIABLES}, so stripping is verified even when the
     * test JVM itself does not set them.
     */
    public static final class EnvProbe {
        public static void main(String[] argv) throws Exception {
            Path dir = Path.of(argv[0]);
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            AntigravityRuleModel m = new AntigravityRuleModel(
                    List.of(java, "-cp", System.getProperty("java.class.path"), FakeAgy.class.getName(),
                            "success", dir.toString()),
                    MODEL, Duration.ofSeconds(30), 1 << 20);
            System.out.print(m.extract(PROMPT, SCHEMA));
            System.out.flush();
        }
    }

    /** Stand-in for the Antigravity CLI: {@code FakeAgy <mode> <recordDir> <agy args...>}. */
    public static final class FakeAgy {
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
            List<String> leaked = AntigravityRuleModel.BILLED_KEY_VARIABLES.stream()
                    .filter(name -> System.getenv(name) != null)
                    .toList();
            Files.writeString(dir.resolve("env.txt"), leaked.isEmpty() ? "absent" : String.join(",", leaked));
            if ("hang".equals(mode)) {
                Thread.sleep(TimeUnit.MINUTES.toMillis(10));
                return;
            }
            byte[] stdin = System.in.readAllBytes();
            Files.write(dir.resolve("stdin.txt"), stdin);
            switch (mode) {
                case "success" -> System.out.print("{\"status\":\"SUCCESS\","
                        + "\"response\":\"SECRET-OUTPUT\","
                        + "\"structured_output\":{\"rules\":[{\"kind\":\"branch\",\"line\":42}]}}");
                case "error" -> System.out.print("{\"status\":\"ERROR\","
                        + "\"error\":\"SECRET-OUTPUT " + PROMPT + "\"}");
                case "invalid" -> System.out.print("SECRET-OUTPUT {not json");
                case "nostructured" -> System.out.print("{\"status\":\"SUCCESS\","
                        + "\"response\":\"SECRET-OUTPUT\"}");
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
