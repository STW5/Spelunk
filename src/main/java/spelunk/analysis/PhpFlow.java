package spelunk.analysis;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Reads source as data through PHP's tokenizer. Only the bundled worker is executed. */
final class PhpFlow {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_FILE_BYTES = 512 * 1024;
    private static final long MAX_SOURCE_BYTES = 32L * 1024 * 1024;
    private static final int MAX_FILES = 5_000;
    private static final long MAX_OUTPUT_BYTES = 64L * 1024 * 1024;

    private record Site(int line, List<String> candidates, String uncertainty, boolean requiresStatic,
                        String receiverType) {}

    private record Symbol(String id, int line, int lastLine, int startOffset, int endOffset, List<Site> calls,
                          boolean staticMethod, boolean publicMethod) {}

    private record Diagnostic(int line, String code, String detail) {}

    private record DeclaredType(String id, boolean concrete) {}

    private record TokenizedFile(String file, List<Symbol> symbols, List<DeclaredType> types,
                                 List<Diagnostic> diagnostics) {}

    private record Located(String file, Symbol symbol) {
        Analysis.Location declaration() {
            return new Analysis.Location(file, symbol.line());
        }
    }

    private record Source(String id, String file, int line, int lastLine, String text)
            implements Analysis.SourceSymbol {
        @Override
        public boolean hasBody() {
            return true;
        }
    }

    private PhpFlow() {}

    static Map<String, Source> scan(Path root, List<Analysis.Route> routes, List<Analysis.Call> graph,
                                    List<String> diagnostics, Map<String, String> entries, Set<String> wanted)
            throws IOException {
        List<Path> files = SourceFiles.find(root, PhpFlow::isPhpFile, diagnostics, Set.of("vendor", "tests"));
        if (files.size() > MAX_FILES) {
            throw new IOException("PHP scan exceeds " + MAX_FILES + " source files; scan a narrower root");
        }
        Path directory = Files.createTempDirectory("spelunk-php-");
        Path script = directory.resolve("php-scan.php");
        Path input = directory.resolve("source.ndjson");
        Path output = directory.resolve("tokens.ndjson");
        try {
            try (InputStream bundled = PhpFlow.class.getResourceAsStream("php-scan.php")) {
                if (bundled == null) {
                    throw new IOException("bundled PHP tokenizer worker is missing");
                }
                Files.copy(bundled, script);
            }
            Map<String, byte[]> sources = writeInput(root, files, input, diagnostics, wanted != null);
            run(directory, script, input, output);
            Map<String, Boolean> concreteTypes = new LinkedHashMap<>();
            Map<String, List<Located>> symbols = index(output, sources.keySet(), concreteTypes, diagnostics);
            for (var entry : entries.entrySet()) {
                String alias = Analysis.ENTRY_PREFIX + entry.getKey();
                String id = normalize(entry.getValue());
                List<Located> declarations = symbols.getOrDefault(id, List.of());
                if (declarations.size() != 1) {
                    throw new IOException(alias + ": " + (declarations.isEmpty() ? "PHP symbol not found: "
                            : "PHP symbol has multiple declarations: ") + id);
                }
                routes.add(new Analysis.Route(Analysis.METHOD_ENTRY, alias, id, declarations.get(0).declaration()));
            }
            link(symbols, concreteTypes, graph, diagnostics);
            Map<String, Source> evidence = new LinkedHashMap<>();
            if (wanted != null) {
                for (String id : wanted) {
                    if (!Analysis.isPhpSymbol(id)) {
                        continue;
                    }
                    List<Located> found = symbols.getOrDefault(id, List.of());
                    if (found.size() == 1) {
                        Located location = found.get(0);
                        evidence.put(id, evidence(location, sources.get(location.file())));
                    }
                }
            }
            return evidence;
        } finally {
            Files.deleteIfExists(output);
            Files.deleteIfExists(input);
            Files.deleteIfExists(script);
            Files.deleteIfExists(directory);
        }
    }

    private static boolean isPhpFile(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".php") || name.endsWith(".inc");
    }

    static String normalize(String id) {
        if (id.startsWith("php:file:")) {
            return id;
        }
        String name = id.substring("php:".length());
        if (name.startsWith("\\")) {
            name = name.substring(1);
        }
        // PHP callable names are ASCII case-insensitive, including when extended bytes are present.
        StringBuilder normalized = new StringBuilder("php:");
        for (char c : name.toCharArray()) {
            normalized.append(c >= 'A' && c <= 'Z' ? (char) (c + ('a' - 'A')) : c);
        }
        return normalized.toString();
    }

    private static Map<String, byte[]> writeInput(Path root, List<Path> files, Path input,
                                                  List<String> diagnostics, boolean retainSource) throws IOException {
        Map<String, byte[]> sources = new LinkedHashMap<>();
        long total = 0;
        try (BufferedWriter writer = Files.newBufferedWriter(input)) {
            for (Path path : files) {
                String file = root.relativize(path).toString().replace('\\', '/');
                byte[] bytes;
                try (InputStream stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                    bytes = stream.readNBytes(MAX_FILE_BYTES + 1);
                } catch (IOException e) {
                    diagnostic(diagnostics, file, 1, "SOURCE_UNREADABLE", "could not read PHP file");
                    continue;
                }
                if (bytes.length > MAX_FILE_BYTES) {
                    diagnostic(diagnostics, file, 1, "SOURCE_TOO_LARGE", "PHP file exceeds 512 KiB");
                    continue;
                }
                total += bytes.length;
                if (total > MAX_SOURCE_BYTES) {
                    throw new IOException("PHP scan exceeds 32 MiB of source; scan a narrower root");
                }
                String source = new String(bytes, StandardCharsets.UTF_8);
                if (!Arrays.equals(bytes, source.getBytes(StandardCharsets.UTF_8))) {
                    diagnostic(diagnostics, file, 1, "SOURCE_ENCODING", "PHP file is not UTF-8");
                    continue;
                }
                sources.put(file, retainSource ? bytes : null);
                writer.write(JSON.writeValueAsString(Map.of("file", file, "source", source)));
                writer.newLine();
            }
        }
        return sources;
    }

    private static void run(Path directory, Path script, Path input, Path output) throws IOException {
        String executable = System.getenv().getOrDefault("SPELUNK_PHP_EXECUTABLE", "php");
        Process child;
        try {
            child = new ProcessBuilder(executable, "-n", "-d", "display_errors=stderr",
                    "-d", "display_startup_errors=0", "-d", "extension=tokenizer",
                    "-d", "memory_limit=128M", "-d", "allow_url_fopen=0", "-d", "short_open_tag=0", script.toString())
                    .directory(directory.toFile())
                    .redirectInput(input.toFile()).redirectOutput(output.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        } catch (IOException e) {
            throw new IOException("cannot start PHP CLI; install PHP with Tokenizer or set SPELUNK_PHP_EXECUTABLE");
        }
        try {
            if (!child.waitFor(120, TimeUnit.SECONDS)) {
                throw new IOException("PHP source analysis timed out; scan a narrower root");
            }
            if (child.exitValue() == 3) {
                throw new IOException("PHP worker produced too much analysis data; scan a narrower root");
            }
            if (child.exitValue() != 0) {
                throw new IOException("PHP tokenizer worker failed; use PHP 8.1+ with Tokenizer enabled");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("PHP source analysis interrupted");
        } finally {
            if (child.isAlive()) {
                child.descendants().forEach(ProcessHandle::destroyForcibly);
                child.destroyForcibly();
            }
        }
    }

    private static Map<String, List<Located>> index(Path output, Set<String> files,
                                                     Map<String, Boolean> concreteTypes, List<String> diagnostics)
            throws IOException {
        if (Files.size(output) > MAX_OUTPUT_BYTES) {
            throw new IOException("PHP worker produced too much analysis data");
        }
        Map<String, List<Located>> symbols = new LinkedHashMap<>();
        Set<String> returned = new LinkedHashSet<>();
        try (BufferedReader reader = Files.newBufferedReader(output)) {
            for (String line; (line = reader.readLine()) != null; ) {
                TokenizedFile parsed = JSON.readValue(line, TokenizedFile.class);
                if (parsed == null || !files.contains(parsed.file()) || !returned.add(parsed.file())
                        || parsed.symbols() == null || parsed.types() == null || parsed.diagnostics() == null) {
                    throw new IOException("invalid PHP tokenizer worker response");
                }
                for (Symbol symbol : parsed.symbols()) {
                    if (!Analysis.isPhpSymbol(symbol.id()) || symbol.line() < 1
                            || symbol.lastLine() < symbol.line() || symbol.calls() == null) {
                        throw new IOException("invalid PHP symbol in tokenizer worker response");
                    }
                    symbols.computeIfAbsent(symbol.id(), unused -> new ArrayList<>())
                            .add(new Located(parsed.file(), symbol));
                }
                for (Diagnostic finding : parsed.diagnostics()) {
                    diagnostic(diagnostics, parsed.file(), finding.line(), finding.code(), finding.detail());
                }
                for (DeclaredType type : parsed.types()) {
                    // A second declaration makes the name ambiguous even when method names differ.
                    concreteTypes.merge(type.id(), type.concrete(), (previous, duplicate) -> false);
                }
            }
        } catch (JacksonException e) {
            throw new IOException("invalid PHP tokenizer worker response");
        }
        if (!files.equals(returned)) {
            throw new IOException("PHP tokenizer worker skipped source files");
        }
        return symbols;
    }

    private static void link(Map<String, List<Located>> symbols, Map<String, Boolean> concreteTypes,
                             List<Analysis.Call> graph, List<String> diagnostics) {
        Set<Analysis.Call> edges = new LinkedHashSet<>();
        for (var entry : symbols.entrySet()) {
            if (entry.getValue().size() != 1) {
                Located first = entry.getValue().get(0);
                diagnostic(diagnostics, first.file(), first.symbol().line(), "AMBIGUOUS_DECLARATION", entry.getKey());
                continue;
            }
            Located from = entry.getValue().get(0);
            for (Site site : from.symbol().calls()) {
                String detail = site.uncertainty();
                if (detail != null && !detail.isBlank()) {
                    diagnostic(diagnostics, from.file(), site.line(), "UNRESOLVED_CALL", entry.getKey() + ": " + detail);
                    continue;
                }
                String receiver = site.receiverType();
                if (receiver != null && !concreteTypes.getOrDefault(receiver, false)) {
                    diagnostic(diagnostics, from.file(), site.line(), "UNRESOLVED_CALL",
                            entry.getKey() + " -> " + site.candidates() + ": receiver requires a unique concrete class");
                    continue;
                }
                if (receiver != null && symbols.getOrDefault("php:" + receiver + "::__construct", List.of()).stream()
                        .anyMatch(constructor -> !constructor.symbol().publicMethod())) {
                    diagnostic(diagnostics, from.file(), site.line(), "UNRESOLVED_CALL",
                            entry.getKey() + " -> " + site.candidates() + ": constructor is not public");
                    continue;
                }
                List<String> candidates = site.candidates().stream().filter(symbols::containsKey).distinct().toList();
                if (candidates.size() == 1 && symbols.get(candidates.get(0)).size() == 1) {
                    String target = candidates.get(0);
                    Symbol targetSymbol = symbols.get(target).get(0).symbol();
                    if (site.requiresStatic() && !targetSymbol.staticMethod()) {
                        diagnostic(diagnostics, from.file(), site.line(), "UNRESOLVED_CALL",
                                entry.getKey() + " -> " + target + ": non-static method requires a receiver");
                        continue;
                    }
                    if (receiver != null && (!targetSymbol.publicMethod() || targetSymbol.staticMethod())) {
                        diagnostic(diagnostics, from.file(), site.line(), "UNRESOLVED_CALL",
                                entry.getKey() + " -> " + target + ": public instance declaration required");
                        continue;
                    }
                    edges.add(new Analysis.Call(entry.getKey(), target, new Analysis.Location(from.file(), site.line())));
                } else {
                    String code = candidates.isEmpty() ? "EXTERNAL_OR_MISSING_CALL" : "AMBIGUOUS_CALL";
                    diagnostic(diagnostics, from.file(), site.line(), code, entry.getKey() + " -> " + site.candidates());
                }
            }
        }
        graph.addAll(edges);
    }

    private static Source evidence(Located location, byte[] bytes) throws IOException {
        Symbol symbol = location.symbol();
        if (symbol.startOffset() < 0 || symbol.endOffset() <= symbol.startOffset()
                || symbol.endOffset() > bytes.length) {
            throw new IOException("invalid PHP evidence range for " + symbol.id());
        }
        String source = new String(bytes, symbol.startOffset(), symbol.endOffset() - symbol.startOffset(),
                StandardCharsets.UTF_8);
        return new Source(symbol.id(), location.file(), symbol.line(), symbol.lastLine(), source);
    }

    private static void diagnostic(List<String> out, String file, int line, String code, String detail) {
        out.add("php-flow: " + code + " " + file + ":" + line + " " + detail);
    }
}
