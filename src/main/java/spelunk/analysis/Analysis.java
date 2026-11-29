package spelunk.analysis;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class Analysis {
    private Analysis() {}

    public record Location(String file, int line) {}

    public record Route(String httpMethod, String path, String methodId, Location location) {}

    public record Call(String callerId, String calleeId, Location location) {}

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

    record RuleSnapshot(Report report, Map<String, JavaFlow.MethodSource> methodSources) {}

    public static Report scan(Path root) throws IOException {
        return scan(root, null).report();
    }

    static RuleSnapshot scanWithSources(Path root, Set<String> methods) throws IOException {
        return scan(root, Set.copyOf(methods));
    }

    private static RuleSnapshot scan(Path root, Set<String> methods) throws IOException {
        Path sourceRoot = root.toAbsolutePath().normalize();
        if (!Files.isDirectory(sourceRoot)) {
            throw new IOException("Source root is not a directory: " + sourceRoot);
        }

        List<Route> routes = new ArrayList<>();
        List<Call> calls = new ArrayList<>();
        List<Sql> sql = new ArrayList<>();
        List<String> diagnostics = new ArrayList<>();
        Map<String, JavaFlow.MethodSource> methodSources = Map.of();
        if (methods == null) {
            JavaFlow.scan(sourceRoot, routes, calls, diagnostics);
        } else {
            methodSources = JavaFlow.scanWithSources(sourceRoot, routes, calls, diagnostics, methods);
        }
        MyBatisScan.scan(sourceRoot, sql, diagnostics);
        return new RuleSnapshot(new Report(routes, calls, sql, diagnostics), methodSources);
    }
}
