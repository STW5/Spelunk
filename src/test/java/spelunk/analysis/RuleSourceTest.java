package spelunk.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuleSourceTest {

    private static final String P = "demo.rules";
    private static final String CTRL = P + ".OrderController";
    private static final String SVC = P + ".OrderService";
    private static final String IMPL = P + ".OrderServiceImpl";
    private static final String MAPPER = P + ".OrderMapper";

    @TempDir
    Path root;

    @TempDir
    Path outside;

    private void write(Path base, String rel, String source) throws IOException {
        Path file = base.resolve(rel);
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
    }

    private void src(String simpleName, String body) throws IOException {
        write(root, "src/main/java/demo/rules/" + simpleName + ".java", "package " + P + ";\n" + body);
    }

    /**
     * Two routes. /order/{id} reaches the int overload of find, a same-line neighbor, and the mapper.
     * /report reaches a separate service method only. Plus an unrelated component in another file.
     */
    private void fixture() throws IOException {
        src("OrderController", """
                import org.springframework.stereotype.Controller;
                import org.springframework.web.bind.annotation.*;

                @Controller
                public class OrderController {
                  private final OrderService orderService;

                  OrderController(OrderService orderService) { this.orderService = orderService; }

                  @GetMapping("/order/{id}")
                  public String view(@PathVariable int id) {
                    if (orderService.find(id) == null) {
                      return "missing";
                    }
                    return "order";
                  }

                  @GetMapping("/report")
                  public String report() { return orderService.report(); }
                }
                """);
        src("OrderService", """
                public interface OrderService {
                  Object find(int id);
                  Object find(String code);
                  String report();
                }
                """);
        src("OrderServiceImpl", """
                import org.springframework.stereotype.Service;

                @Service
                public class OrderServiceImpl implements OrderService {
                  private final OrderMapper orderMapper;

                  OrderServiceImpl(OrderMapper orderMapper) { this.orderMapper = orderMapper; }

                  public Object find(int id) {
                    return id > 0 ? check(orderMapper.getOrder(id)) : null;
                  }

                  public Object find(String code) { return orderMapper.getOrderByCode(code); }

                  int before() { return 0; } Object check(Object o) { return o; } int after() { return 1; }

                  public String report() { return "r"; }
                }
                """);
        src("OrderMapper", """
                import org.apache.ibatis.annotations.Mapper;

                @Mapper
                public interface OrderMapper {
                  Object getOrder(int id);
                  Object getOrderByCode(String code);
                }
                """);
        src("AuditService", """
                import org.springframework.stereotype.Service;

                @Service
                public class AuditService {
                  public void audit() { }
                }
                """);
        write(root, "src/main/resources/demo/rules/OrderMapper.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <mapper namespace="demo.rules.OrderMapper">
                  <select id="getOrder">
                    SELECT ORDERID, STATUS
                    FROM ORDERS
                    WHERE ORDERID = #{id}
                  </select>
                  <select id="getOrderByCode">
                    SELECT ORDERID FROM ORDERS WHERE CODE = #{code}
                  </select>
                </mapper>
                """);
    }

    private Queries.Flow flow(String path) throws IOException {
        List<Queries.Flow> flows = new Queries(Analysis.scan(root)).getApiFlow(path);
        assertEquals(1, flows.size(), "flows for " + path);
        return flows.get(0);
    }

    private static Map<String, RuleSource.Snippet> byTarget(List<RuleSource.Snippet> snippets) {
        return snippets.stream().collect(Collectors.toMap(RuleSource.Snippet::target, Function.identity()));
    }

    @Test
    void selectsOnlyTheRequestedRouteGraphWithExactRanges() throws IOException {
        fixture();
        List<RuleSource.Snippet> snippets = RuleSource.collect(root, flow("GET /order/7"));
        Map<String, RuleSource.Snippet> t = byTarget(snippets);

        assertEquals(List.of(CTRL + "#view(int)", IMPL + "#find(int)", IMPL + "#check(java.lang.Object)",
                        "demo.rules.OrderMapper.getOrder"),
                snippets.stream().map(RuleSource.Snippet::target).toList());
        assertEquals(List.of("E1", "E2", "E3", "E4"), snippets.stream().map(RuleSource.Snippet::key).toList());

        RuleSource.Snippet route = t.get(CTRL + "#view(int)");
        assertEquals(new Analysis.Location("src/main/java/demo/rules/OrderController.java", 11), route.location());
        assertEquals(17, route.lastLine());
        assertTrue(route.text().startsWith("@GetMapping(\"/order/{id}\")\n  public String view(@PathVariable int id) {"),
                route.text());
        assertTrue(route.text().endsWith("return \"order\";\n  }"), route.text());

        // Overloads: only the int overload, with its exact physical lines.
        RuleSource.Snippet find = t.get(IMPL + "#find(int)");
        assertEquals(new Analysis.Location("src/main/java/demo/rules/OrderServiceImpl.java", 10), find.location());
        assertEquals(12, find.lastLine());
        assertEquals("public Object find(int id) {\n    return id > 0 ? check(orderMapper.getOrder(id)) : null;\n  }",
                find.text());
        assertFalse(t.containsKey(IMPL + "#find(java.lang.String)"));
        assertFalse(snippets.stream().anyMatch(s -> s.text().contains("getOrderByCode")));

        // Unrelated route, unrelated file, interface/mapper declarations: excluded.
        assertFalse(t.containsKey(CTRL + "#report()"));
        assertFalse(t.containsKey(IMPL + "#report()"));
        assertFalse(t.containsKey(SVC + "#find(int)"), "bodiless interface declaration");
        assertFalse(t.containsKey(MAPPER + "#getOrder(int)"), "bodiless mapper declaration");
        assertFalse(snippets.stream().anyMatch(s -> s.location().file().contains("AuditService")));

        // Java declarations are verbatim source.
        snippets.stream().filter(s -> s.target().contains("#"))
                .forEach(s -> assertEquals(RuleSource.TextKind.SOURCE, s.kind(), s.target()));

        // SQL from the analyzed report: rendered text anchored at the statement's start tag.
        Analysis.Sql sql = flow("GET /order/7").sql().get(0);
        RuleSource.Snippet sqlSnippet = t.get("demo.rules.OrderMapper.getOrder");
        assertEquals(RuleSource.TextKind.RENDERED_SQL, sqlSnippet.kind());
        assertEquals(new Analysis.Location("src/main/resources/demo/rules/OrderMapper.xml", 3), sqlSnippet.location());
        assertEquals(sql.location(), sqlSnippet.location());
        assertEquals(sql.location().line(), sqlSnippet.lastLine());
        assertEquals(sql.text(), sqlSnippet.text());

        assertEquals(snippets.size(), new HashSet<>(snippets.stream().map(RuleSource.Snippet::key).toList()).size());
        assertEquals(snippets, RuleSource.collect(root, flow("GET /order/7")), "deterministic");
    }

    @Test
    void clipsSameLineNeighborsToColumns() throws IOException {
        fixture();
        RuleSource.Snippet check = byTarget(RuleSource.collect(root, flow("/order/1")))
                .get(IMPL + "#check(java.lang.Object)");
        assertEquals("Object check(Object o) { return o; }", check.text());
        assertEquals(new Analysis.Location("src/main/java/demo/rules/OrderServiceImpl.java", 16), check.location());
        assertEquals(16, check.lastLine());
    }

    @Test
    void otherRouteSelectsItsOwnGraphOnly() throws IOException {
        fixture();
        List<RuleSource.Snippet> snippets = RuleSource.collect(root, flow("GET /report"));
        assertEquals(List.of(CTRL + "#report()", IMPL + "#report()"),
                snippets.stream().map(RuleSource.Snippet::target).toList());
        assertEquals("@GetMapping(\"/report\")\n  public String report() { return orderService.report(); }",
                snippets.get(0).text());
        assertEquals("public String report() { return \"r\"; }", snippets.get(1).text());
    }

    @Test
    void failsWhenTheRouteMethodIsMissing() throws IOException {
        fixture();
        Queries.Flow real = flow("GET /order/7");
        Analysis.Route gone = new Analysis.Route("GET", "/gone", CTRL + "#gone()",
                new Analysis.Location("src/main/java/demo/rules/OrderController.java", 1));
        assertThrows(IOException.class, () -> RuleSource.collect(root, new Queries.Flow(gone, real.calls(), real.sql())));
        Analysis.Route bad = new Analysis.Route("GET", "/bad", "not-a-method", gone.location());
        assertThrows(IOException.class, () -> RuleSource.collect(root, new Queries.Flow(bad, List.of(), List.of())));
    }

    @Test
    void ignoresUnresolvedCalleesAndFlowSuppliedPaths() throws IOException {
        fixture();
        Queries.Flow real = flow("GET /report");
        // An unresolved callee and a library method in the flow add nothing; locations are never read.
        List<Analysis.Call> calls = new java.util.ArrayList<>(real.calls());
        calls.add(new Analysis.Call(IMPL + "#report()", "unresolved", new Analysis.Location("../../etc/passwd", 1)));
        calls.add(new Analysis.Call(IMPL + "#report()", "java.lang.String#trim()",
                new Analysis.Location("/etc/passwd", 1)));
        List<RuleSource.Snippet> snippets = RuleSource.collect(root,
                new Queries.Flow(real.route(), calls, real.sql()));
        assertEquals(List.of(CTRL + "#report()", IMPL + "#report()"),
                snippets.stream().map(RuleSource.Snippet::target).toList());
    }

    @Test
    void neverReadsSymlinkedSourcesOutsideRoot() throws IOException {
        fixture();
        write(outside, "demo/rules/LeakController.java", """
                package demo.rules;
                import org.springframework.stereotype.Controller;
                import org.springframework.web.bind.annotation.GetMapping;
                @Controller
                public class LeakController {
                  @GetMapping("/leak") public String leak() { return "secret"; }
                }
                """);
        Path link = root.resolve("src/main/java/demo/rules/linked");
        try {
            Files.createSymbolicLink(link, outside.resolve("demo/rules"));
            Files.createSymbolicLink(root.resolve("src/main/java/demo/rules/Leak2Controller.java"),
                    outside.resolve("demo/rules/LeakController.java"));
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "symbolic links unavailable: " + e);
        }
        Analysis.Route leak = new Analysis.Route("GET", "/leak", "demo.rules.LeakController#leak()",
                new Analysis.Location("src/main/java/demo/rules/linked/LeakController.java", 6));
        assertThrows(IOException.class, () -> RuleSource.collect(root, new Queries.Flow(leak, List.of(), List.of())));
        // The in-root flows are unchanged by the links.
        assertEquals(4, RuleSource.collect(root, flow("GET /order/7")).size());
    }

    @Test
    void scanBehaviorIsUnchanged() throws IOException {
        fixture();
        Analysis.Report report = Analysis.scan(root);
        assertTrue(report.calls().stream().anyMatch(c -> c.callerId().equals(CTRL + "#view(int)")
                && c.calleeId().equals(SVC + "#find(int)")));
        assertTrue(report.calls().stream().anyMatch(c -> c.callerId().equals(SVC + "#find(int)")
                && c.calleeId().equals(IMPL + "#find(int)")));
    }

    @Test
    void renderedSqlIsExplicitAndAnchoredAtTheStatementStartTag() throws IOException {
        fixture();
        write(root, "src/main/resources/demo/rules/OrderMapper.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <mapper namespace="demo.rules.OrderMapper">
                  <sql id="cols">ORDERID, STATUS</sql>
                  <select id="getOrder">
                    SELECT <include refid="cols"/>
                    FROM ORDERS
                    <where>
                      <if test="id > 0">ORDERID = #{id}</if>
                    </where>
                  </select>
                </mapper>
                """);
        RuleSource.Snippet sql = byTarget(RuleSource.collect(root, flow("GET /order/7")))
                .get("demo.rules.OrderMapper.getOrder");

        assertEquals(RuleSource.TextKind.RENDERED_SQL, sql.kind());
        // Anchor: the line reported for the single-line <select> opening tag (4), not the fragment (3)
        // or any clause line.
        assertEquals(new Analysis.Location("src/main/resources/demo/rules/OrderMapper.xml", 4), sql.location());
        assertEquals(4, sql.lastLine());
        // Rendered: include expanded, dynamic branch merged, whitespace normalized; not a file slice.
        assertTrue(sql.text().contains("ORDERID, STATUS"), sql.text());
        assertTrue(sql.text().contains("ORDERID = #{id}"), sql.text());
        assertFalse(sql.text().contains("\n"), sql.text());
        assertFalse(sql.text().contains("<include"), sql.text());
    }

    @Test
    void textKindsHaveStableWireNamesAndCompatibleConstructor() {
        assertEquals("source", RuleSource.TextKind.SOURCE.wireName());
        assertEquals("rendered_sql", RuleSource.TextKind.RENDERED_SQL.wireName());
        assertEquals("rendered_sql", RuleSource.TextKind.RENDERED_SQL.toString());

        Analysis.Location at = new Analysis.Location("A.java", 3);
        RuleSource.Snippet legacy = new RuleSource.Snippet("E1", "a.A#m()", at, 5, "void m() {}");
        assertEquals(RuleSource.TextKind.SOURCE, legacy.kind());
        assertEquals(new RuleSource.Snippet("E1", "a.A#m()", at, 5, "void m() {}", RuleSource.TextKind.SOURCE), legacy);

        Analysis.Location xml = new Analysis.Location("M.xml", 4);
        assertEquals(4, new RuleSource.Snippet("E2", "ns.q", xml, 4, "SELECT 1", RuleSource.TextKind.RENDERED_SQL)
                .lastLine());
        assertThrows(IllegalArgumentException.class,
                () -> new RuleSource.Snippet("E2", "ns.q", xml, 6, "SELECT 1", RuleSource.TextKind.RENDERED_SQL));
        assertThrows(NullPointerException.class, () -> new RuleSource.Snippet("E2", "ns.q", xml, 4, "x", null));
    }

    @Test
    void inMemoryOverloadMatchesFileCollectionAndUsesOnlyFlowIds() throws IOException {
        fixture();
        Queries.Flow flow = flow("GET /order/7");
        Set<String> ids = RuleSource.methodIds(flow);
        assertEquals(List.of(CTRL + "#view(int)", SVC + "#find(int)", IMPL + "#find(int)",
                IMPL + "#check(java.lang.Object)"), ids.stream().filter(id -> !id.startsWith(MAPPER)).toList());

        Map<String, JavaFlow.MethodSource> sources = new LinkedHashMap<>(JavaFlow.methodSources(root, ids, new ArrayList<>()));
        assertEquals(RuleSource.collect(root, flow), RuleSource.collect(flow, sources));

        // Entries outside the flow's IDs, or filed under another ID, are never used.
        JavaFlow.MethodSource report = JavaFlow.methodSources(root, Set.of(IMPL + "#report()"), new ArrayList<>())
                .get(IMPL + "#report()");
        sources.put(IMPL + "#report()", report);
        sources.put(IMPL + "#check(java.lang.Object)", report);
        List<RuleSource.Snippet> snippets = RuleSource.collect(flow, sources);
        assertFalse(snippets.stream().anyMatch(s -> s.text().contains("\"r\"")), snippets.toString());
        assertFalse(snippets.stream().anyMatch(s -> s.target().equals(IMPL + "#check(java.lang.Object)")));

        assertThrows(IOException.class, () -> RuleSource.collect(flow, Map.of()));
        Analysis.Route bad = new Analysis.Route("GET", "/bad", "not-a-method", flow.route().location());
        assertThrows(IOException.class, () -> RuleSource.methodIds(new Queries.Flow(bad, List.of(), List.of())));
    }

    @Test
    void sliceFollowsJavaParserLineEnds() {
        String text = "ab\r\ncd\ref\ngh";
        assertEquals("d\ref\ng", JavaFlow.slice(text, 2, 2, 4, 1));
        assertEquals("ab", JavaFlow.slice(text, 1, 1, 1, 2));
    }
}
