package spelunk.llm;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Runs a local agent CLI as a direct child process (never through a shell) for a rule model.
 *
 * <p>The prompt goes to stdin so it never appears in the process list. Execution is bounded by a
 * wall-clock timeout and a stdout byte cap; on timeout, overflow or interrupt the child and its
 * descendants are killed. Error messages name only the CLI ({@code label}) and the failure kind,
 * never the prompt or raw output.
 */
final class CliProcess {

    private static final int STDERR_LIMIT = 64 * 1024;
    private static final Duration KILL_GRACE = Duration.ofSeconds(5);

    private final String label;
    private final Duration timeout;
    private final int maxResponseBytes;

    CliProcess(String label, Duration timeout, int maxResponseBytes) {
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException(label + " timeout must be positive");
        }
        if (maxResponseBytes <= 0) {
            throw new IllegalArgumentException(label + " response limit must be positive");
        }
        this.label = label;
        this.timeout = timeout;
        this.maxResponseBytes = maxResponseBytes;
    }

    /** @return the child's stdout when it exits with status 0 within the limits */
    byte[] run(List<String> cmd, byte[] input, Path workDir, Consumer<Map<String, String>> env)
            throws IOException {
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(workDir.toFile());
        env.accept(pb.environment());

        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            throw new IOException(label + " could not be started");
        }

        AtomicBoolean overflow = new AtomicBoolean();
        // An oversized response is useless, so stop the child as soon as stdout passes the cap.
        BoundedSink out = new BoundedSink(maxResponseBytes, () -> {
            overflow.set(true);
            kill(process);
        });
        // stderr is only a diagnostic stream: keep the first part and discard the rest.
        BoundedSink err = new BoundedSink(STDERR_LIMIT, null);
        Thread writer = daemon("cli-stdin", () -> writeAll(process.getOutputStream(), input));
        Thread outReader = daemon("cli-stdout", () -> out.drain(process.getInputStream()));
        Thread errReader = daemon("cli-stderr", () -> err.drain(process.getErrorStream()));
        writer.start();
        outReader.start();
        errReader.start();

        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                kill(process);
                throw new IOException(label + " timed out after " + timeout);
            }
            outReader.join(KILL_GRACE.toMillis());
            errReader.join(KILL_GRACE.toMillis());
            if (outReader.isAlive()) {
                // A leftover descendant still holds stdout open; the response may be incomplete.
                kill(process);
                throw new IOException(label + " output did not close after exit");
            }
        } catch (InterruptedException e) {
            kill(process);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException(label + " call was interrupted");
        }

        if (overflow.get() || out.truncated()) {
            throw new IOException(label + " response exceeded " + maxResponseBytes + " bytes");
        }
        int status = process.exitValue();
        if (status != 0) {
            throw new IOException(label + " exited with status " + status);
        }
        return out.bytes();
    }

    static boolean safeToken(String s) {
        return !s.isEmpty() && s.length() <= 64 && s.matches("[A-Za-z0-9_\\-]+");
    }

    static void deleteQuietly(Path dir) {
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

    /** Collects up to {@code limit} bytes and keeps draining past it so the child never blocks. */
    private static final class BoundedSink {
        private final int limit;
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        private final Runnable onOverflow;
        private volatile boolean truncated;

        BoundedSink(int limit, Runnable onOverflow) {
            this.limit = limit;
            this.onOverflow = onOverflow;
        }

        /** Reads to end of stream; past the limit, bytes are discarded. @return false when truncated */
        boolean drain(InputStream in) {
            byte[] chunk = new byte[8192];
            try (in) {
                int n;
                while ((n = in.read(chunk)) != -1) {
                    if (truncated) {
                        continue; // keep the pipe empty so the child never blocks on a full buffer
                    }
                    int room = limit - buf.size();
                    if (n > room) {
                        buf.write(chunk, 0, Math.max(room, 0));
                        truncated = true;
                        if (onOverflow != null) {
                            onOverflow.run();
                        }
                        continue;
                    }
                    buf.write(chunk, 0, n);
                }
            } catch (IOException ignored) {
                // Stream closed because the process was killed.
            }
            return !truncated;
        }

        boolean truncated() {
            return truncated;
        }

        byte[] bytes() {
            return buf.toByteArray();
        }
    }
}
