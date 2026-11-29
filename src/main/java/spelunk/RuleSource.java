package spelunk;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Deterministic source evidence for business-rule extraction from one {@link Queries.Flow}.
 *
 * <p>Java snippets are the exact declarations of the route handler and of every method the flow
 * reaches (callers and callees of its calls), in flow order: the route first, then each call's
 * caller and callee as they appear in {@link Queries.Flow#calls()}. Method IDs are matched against
 * {@link JavaFlow}'s own IDs over the same discovered source files, so no file path is taken from
 * the flow, and symbolic links or files resolving outside the root are never read. Callees that are
 * not source methods (SQL IDs, libraries, unresolved calls) are skipped, and so are bodiless
 * declarations (interface or abstract methods) other than the route handler itself.
 *
 * <p>Then each SQL statement of the flow follows as single-line evidence at its report location,
 * with the analyzed statement text. Keys are {@code E1}, {@code E2}, ... in that order.
 */
public final class RuleSource {

    public record Snippet(String key, String target, Analysis.Location location, int lastLine, String text) {
        public Snippet {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(location, "location");
            Objects.requireNonNull(text, "text");
            if (lastLine < location.line()) {
                throw new IllegalArgumentException("lastLine " + lastLine + " precedes line " + location.line());
            }
        }
    }

    private RuleSource() {}

    /**
     * Collects the evidence snippets of {@code flow} under {@code root}.
     *
     * @throws IOException when sources cannot be read, or when the route handler is not declared in
     *                     the discovered sources under {@code root}
     */
    public static List<Snippet> collect(Path root, Queries.Flow flow) throws IOException {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(flow, "flow");
        Analysis.Route route = Objects.requireNonNull(flow.route(), "flow.route");
        String routeMethod = route.methodId();
        if (!Queries.isMethodId(routeMethod)) {
            throw new IOException("route handler is not a method ID: " + routeMethod);
        }

        Set<String> methods = new LinkedHashSet<>();
        methods.add(routeMethod);
        for (Analysis.Call call : flow.calls()) {
            if (call == null) {
                continue;
            }
            if (Queries.isMethodId(call.callerId())) {
                methods.add(call.callerId());
            }
            if (Queries.isMethodId(call.calleeId())) {
                methods.add(call.calleeId());
            }
        }

        Map<String, JavaFlow.MethodSource> sources = JavaFlow.methodSources(root, methods, new ArrayList<>());
        if (!sources.containsKey(routeMethod)) {
            throw new IOException("route handler " + routeMethod + " is not declared in the sources under " + root);
        }

        List<Snippet> out = new ArrayList<>();
        for (String id : methods) {
            JavaFlow.MethodSource m = sources.get(id);
            if (m == null || (!m.hasBody() && !id.equals(routeMethod))) {
                continue;
            }
            out.add(new Snippet(key(out), id, new Analysis.Location(m.file(), m.line()), m.lastLine(), m.text()));
        }
        Set<Analysis.Sql> seen = new LinkedHashSet<>();
        for (Analysis.Sql sql : flow.sql()) {
            if (sql == null || sql.id() == null || sql.id().isBlank() || sql.location() == null || !seen.add(sql)) {
                continue;
            }
            Analysis.Location at = sql.location();
            out.add(new Snippet(key(out), sql.id(), at, at.line(), sql.text() == null ? "" : sql.text()));
        }
        return List.copyOf(out);
    }

    private static String key(List<Snippet> soFar) {
        return "E" + (soFar.size() + 1);
    }
}
