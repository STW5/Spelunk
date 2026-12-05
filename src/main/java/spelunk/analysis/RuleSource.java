package spelunk.analysis;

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
 * <p>Java snippets ({@link TextKind#SOURCE}) are the exact declarations of the route handler and of
 * every method the flow reaches (callers and callees of its calls), in flow order: the route first,
 * then each call's caller and callee as they appear in {@link Queries.Flow#calls()}. Method IDs are
 * matched against {@link JavaFlow}'s own IDs over the same discovered source files, so no file path is
 * taken from the flow, and symbolic links or files resolving outside the root are never read. Callees
 * that are not source methods (SQL IDs, libraries, unresolved calls) are skipped, and so are bodiless
 * declarations (interface or abstract methods) other than the route handler itself.
 *
 * <p>Then each SQL statement of the flow follows as {@link TextKind#RENDERED_SQL} evidence: the
 * analyzed statement text anchored at the line the mapper parser reports for the statement's opening
 * tag. Keys are {@code E1},
 * {@code E2}, ... in that order.
 */
public final class RuleSource {

    /** How a snippet's text relates to its source location. */
    public enum TextKind {
        /**
         * {@code text} is the verbatim source from ({@code location.line()}, first column of the
         * declaration) through {@code lastLine}; every line in that range may be cited.
         */
        SOURCE("source"),
        /**
         * {@code text} is MyBatis SQL as the analyzer rendered it: whitespace-normalized, with
         * {@code <include>} fragments (possibly defined elsewhere) expanded and all dynamic branches
         * ({@code <if>}, {@code <choose>}, ...) merged. It is not a slice of the file. {@code location}
         * is the statement anchor: the line the mapper parser reports for the statement's opening tag
         * ({@code <select id=...>} and so on; for a tag spanning several lines the SAX location can be
         * its last line), and {@code lastLine == location.line()}. A citation of that line means "this
         * mapped statement", not the physical line of any clause in the text.
         */
        RENDERED_SQL("rendered_sql");

        private final String wireName;

        TextKind(String wireName) {
            this.wireName = wireName;
        }

        /** Stable serialized name: {@code source} or {@code rendered_sql}. */
        public String wireName() {
            return wireName;
        }

        @Override
        public String toString() {
            return wireName;
        }
    }

    public record Snippet(String key, String target, Analysis.Location location, int lastLine, String text,
                          TextKind kind) {
        public Snippet {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(location, "location");
            Objects.requireNonNull(text, "text");
            Objects.requireNonNull(kind, "kind");
            if (lastLine < location.line()) {
                throw new IllegalArgumentException("lastLine " + lastLine + " precedes line " + location.line());
            }
            if (kind == TextKind.RENDERED_SQL && lastLine != location.line()) {
                throw new IllegalArgumentException("rendered SQL is anchored at a single statement line");
            }
        }

        /** Verbatim source snippet ({@link TextKind#SOURCE}). */
        public Snippet(String key, String target, Analysis.Location location, int lastLine, String text) {
            this(key, target, location, lastLine, text, TextKind.SOURCE);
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
        Set<String> methods = methodIds(flow);
        if (Analysis.isPhpSymbol(flow.route().methodId())) {
            Analysis.Report entry = new Analysis.Report(List.of(flow.route()), List.of(), List.of(), List.of());
            return collect(flow, Analysis.scanWithSources(root, methods, entry).methodSources());
        }
        return collect(flow, JavaFlow.methodSources(root, methods, new ArrayList<>()));
    }

    /**
     * Re-scans {@code root}, reading the declarations {@code flow} needs, and collects its evidence
     * only when the fresh analysis still equals {@code expectedReport} (the report the flow came from).
     *
     * @throws IOException when sources cannot be read, when the route handler is not a method ID or is
     *                     not declared under {@code root}, or when the source analysis has changed
     */
    public static List<Snippet> collectForScan(Path root, Queries.Flow flow, Analysis.Report expectedReport)
            throws IOException {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(expectedReport, "expectedReport");
        Analysis.RuleSnapshot snapshot = Analysis.scanWithSources(root, methodIds(flow), expectedReport);
        if (!expectedReport.equals(snapshot.report())) {
            throw new IOException("source analysis changed; re-scan the source before extracting rules");
        }
        return collect(flow, snapshot.methodSources());
    }

    /**
     * Method IDs whose declarations serve as evidence for {@code flow}: the route handler first, then
     * each call's caller and callee in flow order, method IDs only, without duplicates.
     *
     * @throws IOException when the route handler is not a method ID
     */
    static Set<String> methodIds(Queries.Flow flow) throws IOException {
        Objects.requireNonNull(flow, "flow");
        Analysis.Route route = Objects.requireNonNull(flow.route(), "flow.route");
        String routeMethod = route.methodId();
        if (!Queries.isSourceSymbol(routeMethod)) {
            throw new IOException("route handler is not a method ID: " + routeMethod);
        }
        Set<String> methods = new LinkedHashSet<>();
        methods.add(routeMethod);
        for (Analysis.Call call : flow.calls()) {
            if (call == null) {
                continue;
            }
            if (Queries.isSourceSymbol(call.callerId())) {
                methods.add(call.callerId());
            }
            if (Queries.isSourceSymbol(call.calleeId())) {
                methods.add(call.calleeId());
            }
        }
        return methods;
    }

    /**
     * Shapes the evidence of {@code flow} from method declarations already read (for example by
     * {@link JavaFlow#methodSources}). Only IDs from {@link #methodIds(Queries.Flow)} are used; other
     * entries of {@code sources} are ignored.
     *
     * @throws IOException when the route handler is not a method ID or is absent from {@code sources}
     */
    static List<Snippet> collect(Queries.Flow flow, Map<String, ? extends Analysis.SourceSymbol> sources)
            throws IOException {
        Objects.requireNonNull(sources, "sources");
        Set<String> methods = methodIds(flow);
        String routeMethod = flow.route().methodId();
        if (!sources.containsKey(routeMethod)) {
            throw new IOException("route handler " + routeMethod + " is not declared in the analyzed sources");
        }

        List<Snippet> out = new ArrayList<>();
        for (String id : methods) {
            Analysis.SourceSymbol m = sources.get(id);
            if (m == null || !id.equals(m.id()) || (!m.hasBody() && !id.equals(routeMethod))) {
                continue;
            }
            out.add(new Snippet(key(out), id, new Analysis.Location(m.file(), m.line()), m.lastLine(), m.text(),
                    TextKind.SOURCE));
        }
        Set<Analysis.Sql> seen = new LinkedHashSet<>();
        for (Analysis.Sql sql : flow.sql()) {
            if (sql == null || sql.id() == null || sql.id().isBlank() || !anchored(sql.location()) || !seen.add(sql)) {
                continue;
            }
            Analysis.Location at = sql.location();
            out.add(new Snippet(key(out), sql.id(), at, at.line(), sql.text() == null ? "" : sql.text(),
                    TextKind.RENDERED_SQL));
        }
        return List.copyOf(out);
    }

    /** A statement anchor names a mapper file and the 1-based line reported for its opening tag. */
    private static boolean anchored(Analysis.Location at) {
        return at != null && at.file() != null && !at.file().isBlank() && at.line() >= 1;
    }

    private static String key(List<Snippet> soFar) {
        return "E" + (soFar.size() + 1);
    }
}
