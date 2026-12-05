package spelunk.analysis;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

public final class Analysis {
    private Analysis() {}

    public static final String METHOD_ENTRY = "METHOD";
    public static final String ENTRY_PREFIX = "entry:";
    private static final Pattern ENTRY_ALIAS = Pattern.compile("[a-z0-9][a-z0-9._-]{0,79}");

    public record Location(String file, int line) {}

    public record Route(String httpMethod, String path, String methodId, Location location) {
        public boolean methodEntry() {
            return METHOD_ENTRY.equals(httpMethod) && path != null && path.startsWith(ENTRY_PREFIX);
        }
    }

    public record Call(String callerId, String calleeId, Location location) {}

    interface SourceSymbol {
        String id();
        String file();
        int line();
        int lastLine();
        boolean hasBody();
        String text();
    }

    public record TableAccess(String table, String access) {}

    public record Sql(String id, String operation, String text, Location location, List<TableAccess> tables) {
        public Sql {
            tables = List.copyOf(tables);
        }
    }

    public record Report(List<Route> routes, List<Call> calls, List<Sql> sql, List<String> diagnostics) {
        public Report {
            routes = List.copyOf(routes);
            calls = List.copyOf(calls);
            sql = List.copyOf(sql);
            diagnostics = List.copyOf(diagnostics);
        }
    }

    record RuleSnapshot(Report report, Map<String, ? extends SourceSymbol> methodSources) {}

    public static Report scan(Path root) throws IOException {
        return scan(root, Map.of());
    }

    /** Includes registered Java and PHP symbols as entry points alongside any automatic HTTP routes. */
    public static Report scan(Path root, Map<String, String> entries) throws IOException {
        return scan(root, null, entries).report();
    }

    static RuleSnapshot scanWithSources(Path root, Set<String> methods, Report previousScan) throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        for (Route route : previousScan.routes()) {
            if (route.methodEntry()) {
                entries.put(route.path().substring(ENTRY_PREFIX.length()), route.methodId());
            }
        }
        return scan(root, Set.copyOf(methods), entries);
    }

    private static RuleSnapshot scan(Path root, Set<String> methods, Map<String, String> entries) throws IOException {
        Path sourceRoot = root.toAbsolutePath().normalize();
        if (!Files.isDirectory(sourceRoot)) {
            throw new IOException("Source root is not a directory: " + sourceRoot);
        }
        Map<String, String> javaEntries = new TreeMap<>();
        Map<String, String> phpEntries = new TreeMap<>();
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            String alias = entry.getKey();
            if (alias == null || !ENTRY_ALIAS.matcher(alias).matches()) {
                throw new IOException("invalid entry alias. Use 1 to 80 lowercase letters, digits, dots, underscores "
                        + "or hyphens, beginning with a letter or digit");
            }
            String id = entry.getValue();
            (isPhpSymbol(id) ? phpEntries : javaEntries).put(alias, id);
        }

        List<Route> routes = new ArrayList<>();
        List<Call> calls = new ArrayList<>();
        List<Sql> sql = new ArrayList<>();
        List<String> diagnostics = new ArrayList<>();
        Map<String, SourceSymbol> methodSources = new LinkedHashMap<>();
        if (methods == null) {
            JavaFlow.scan(sourceRoot, routes, calls, diagnostics, javaEntries);
        } else {
            methodSources.putAll(JavaFlow.scanWithSources(sourceRoot, routes, calls, diagnostics, methods, javaEntries));
        }
        if (!phpEntries.isEmpty()) {
            methodSources.putAll(PhpFlow.scan(sourceRoot, routes, calls, diagnostics, phpEntries, methods));
        }
        MyBatisScan.scan(sourceRoot, sql, diagnostics);
        return new RuleSnapshot(new Report(routes, calls, sql, diagnostics), methodSources);
    }

    public static boolean isPhpSymbol(String id) {
        return id != null && id.startsWith("php:") && id.length() > "php:".length();
    }

    /** Returns the identity used for stored PHP symbols; Java and other identities are returned unchanged. */
    public static String canonicalSymbolId(String id) {
        return isPhpSymbol(id) ? PhpFlow.normalize(id) : id;
    }
}
