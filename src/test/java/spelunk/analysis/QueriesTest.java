package spelunk.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import spelunk.analysis.Analysis.Call;
import spelunk.analysis.Analysis.Location;
import spelunk.analysis.Analysis.Report;
import spelunk.analysis.Analysis.Route;
import spelunk.analysis.Analysis.Sql;
import spelunk.analysis.Analysis.TableAccess;

class QueriesTest {

    private static final String CTRL = "demo.web.OrderController";
    private static final String SVC = "demo.service.OrderService";
    private static final String MAPPER = "demo.mapper.OrderMapper";

    private static Location loc(String file, int line) {
        return new Location(file, line);
    }

    private static Call call(String caller, String callee) {
        return new Call(caller, callee, loc("src/main/java/" + caller.substring(0, caller.indexOf('#')).replace('.', '/') + ".java", 10));
    }

    private static Sql sql(String id, String op, TableAccess... tables) {
        return new Sql(id, op, op + " ...", loc("src/main/resources/mapper.xml", 5), List.of(tables));
    }

    private static Route route(String method, String path, String handler) {
        return new Route(method, path, handler, loc("src/main/java/demo/web/OrderController.java", 20));
    }

    private static Set<String> paths(List<Route> routes) {
        return routes.stream().map(r -> r.httpMethod() + " " + r.path()).collect(Collectors.toSet());
    }

    @Test
    void cyclesTerminateAndKeepEveryEdgeOnce() {
        String a = SVC + "#a()";
        String b = SVC + "#b(java.lang.String)";
        String find = MAPPER + "#find(int)";
        Route r = route("GET", "/loop", CTRL + "#loop()");
        Report report = new Report(
                List.of(r),
                List.of(call(r.methodId(), a), call(a, b), call(b, a), call(b, b), call(b, find)),
                List.of(sql(MAPPER + ".find", "SELECT", new TableAccess("ORDERS", "READ"))),
                List.of());
        Queries q = new Queries(report);

        List<Queries.Flow> flows = q.getApiFlow("/loop");
        assertEquals(1, flows.size());
        assertEquals(5, flows.get(0).calls().size());
        assertEquals(List.of(MAPPER + ".find"), flows.get(0).sql().stream().map(Sql::id).toList());

        assertEquals(List.of(r), q.impactOfChange(a));
        assertEquals(List.of(r), q.impactOfChange(find));
    }

    @Test
    void sharedCalleeIsAttributedToEveryRoute() {
        String shared = SVC + "#save(demo.domain.Order)";
        String audit = SVC + "#audit()";
        String insert = MAPPER + "#insertOrder(demo.domain.Order)";
        Route create = route("POST", "/orders", CTRL + "#create(demo.domain.Order)");
        Route copy = route("POST", "/orders/{id}/copy", CTRL + "#copy(int)");
        Route list = route("GET", "/orders", CTRL + "#list()");
        Report report = new Report(
                List.of(create, copy, list),
                List.of(call(create.methodId(), shared), call(copy.methodId(), shared),
                        call(copy.methodId(), audit), call(shared, insert),
                        call(list.methodId(), MAPPER + "#selectAll()")),
                List.of(sql(MAPPER + ".insertOrder", "INSERT", new TableAccess("ORDERS", "WRITE")),
                        sql(MAPPER + ".selectAll", "SELECT", new TableAccess("ORDERS", "READ"))),
                List.of());
        Queries q = new Queries(report);

        List<Queries.TableUsage> usage = q.findTableUsage("orders");
        assertEquals(3, usage.size());
        assertEquals(Set.of("POST /orders", "POST /orders/{id}/copy", "GET /orders"),
                paths(usage.stream().map(Queries.TableUsage::route).toList()));
        assertEquals(2, usage.stream().filter(u -> u.access().access().equals("WRITE")).count());

        assertEquals(List.of(create, copy), q.impactOfChange(shared));
        assertEquals(List.of(create, copy), q.impactOfChange(insert));
        assertEquals(List.of(copy), q.impactOfChange(audit));
        assertEquals(List.of(create, copy), q.impactOfChange(MAPPER + ".insertOrder"));
    }

    @Test
    void multipleRoutesAndVariantsResolve() {
        Route getById = route("GET", "/orders/{id}", CTRL + "#get(int)");
        Route postById = route("POST", "/orders/{id:\\d+}", CTRL + "#update(int)");
        Route newForm = route("GET", "/orders/new", CTRL + "#newForm()");
        Route any = route(null, "/files/**", CTRL + "#files()");
        Route viewCat = route("GET", "/actions/Catalog.action?viewCategory", "demo.web.CatalogActionBean#viewCategory()");
        Route viewProd = route("GET", "/actions/Catalog.action?viewProduct", "demo.web.CatalogActionBean#viewProduct()");
        Route catDefault = route("GET", "/actions/Catalog.action", "demo.web.CatalogActionBean#viewMain()");
        Queries q = new Queries(new Report(
                List.of(getById, postById, newForm, any, viewCat, viewProd, catDefault), List.of(), List.of(), List.of()));

        assertEquals(List.of(newForm), routesOf(q.getApiFlow("/orders/new")));
        assertEquals(List.of(getById, postById), routesOf(q.getApiFlow("/orders/42/")));
        assertEquals(List.of(postById), routesOf(q.getApiFlow("post /orders/42")));
        assertEquals(List.of(getById, postById), routesOf(q.getApiFlow("http://localhost:8080/orders/42?x=1")));
        assertEquals(List.of(getById), routesOf(q.getApiFlow("GET http://localhost:8080/orders/42#top")));
        // A literal template query matches the identically-declared route, not its regex sibling.
        assertEquals(List.of(getById), routesOf(q.getApiFlow("/orders/{id}")));
        assertEquals(List.of(any), routesOf(q.getApiFlow("/files/a/b/c.txt")));
        assertEquals(List.of(viewCat, viewProd, catDefault), routesOf(q.getApiFlow("/actions/Catalog.action")));
        assertEquals(List.of(viewProd),
                routesOf(q.getApiFlow("/actions/Catalog.action;jsessionid=AB?viewProduct=&productId=FI-SW-01")));
        assertEquals(List.of(catDefault), routesOf(q.getApiFlow("/actions/Catalog.action?foo=1")));
        assertTrue(q.getApiFlow("/nope").isEmpty());
        assertTrue(q.getApiFlow(" ").isEmpty());
    }

    @Test
    void overloadsMappingToOneStatementAreDiagnosedNotLinked() {
        String byName = MAPPER + "#find(java.lang.String)";
        String byId = MAPPER + "#find(int)";
        Route r1 = route("GET", "/a", CTRL + "#a()");
        Route r2 = route("GET", "/b", CTRL + "#b()");
        Queries q = new Queries(new Report(
                List.of(r1, r2),
                List.of(call(r1.methodId(), byName), call(r2.methodId(), byId)),
                List.of(sql(MAPPER + ".find", "SELECT", new TableAccess("ORDERS", "READ"))),
                List.of("extractor: dynamic SQL in find")));

        assertTrue(q.getApiFlow("/a").get(0).sql().isEmpty());
        assertTrue(q.findTableUsage("ORDERS").isEmpty());
        assertTrue(q.diagnostics().contains("extractor: dynamic SQL in find"));
        assertTrue(q.diagnostics().stream().anyMatch(d -> d.contains("ambiguous mapping") && d.contains(MAPPER + ".find")));

        assertEquals(List.of(r1), q.impactOfChange(byName));
        assertEquals(List.of(r1), q.impactOfChange(MAPPER + "#find(String)"));
        assertEquals(List.of(r1, r2), q.impactOfChange(MAPPER + "#find"));
        assertEquals(List.of(r1, r2), q.impactOfChange(MAPPER + ".find"));
    }

    @Test
    void qualifiedTableNamesMatchBySuffix() {
        Route r = route("GET", "/t", CTRL + "#t()");
        String m1 = MAPPER + "#q1()";
        String m2 = MAPPER + "#q2()";
        String m3 = MAPPER + "#q3()";
        Queries q = new Queries(new Report(
                List.of(r),
                List.of(call(r.methodId(), m1), call(r.methodId(), m2), call(r.methodId(), m3)),
                List.of(sql(MAPPER + ".q1", "SELECT", new TableAccess("jpetstore.ACCOUNT", "READ")),
                        sql(MAPPER + ".q2", "UPDATE", new TableAccess("ACCOUNT", "WRITE")),
                        sql(MAPPER + ".q3", "SELECT", new TableAccess("other.\"ACCOUNT\"", "READ"))),
                List.of()));

        assertEquals(3, q.findTableUsage("account").size());
        assertEquals(List.of("jpetstore.ACCOUNT", "ACCOUNT"),
                q.findTableUsage("`JPETSTORE`.`account`").stream().map(u -> u.access().table()).toList());
        assertEquals(1, q.findTableUsage("other.account").stream()
                .filter(u -> u.access().table().startsWith("other")).count());
        assertTrue(q.findTableUsage("accounts").isEmpty());
        assertTrue(q.findTableUsage("").isEmpty());
    }

    @Test
    void unresolvedCalleesAndDuplicateSqlIdsBecomeDiagnostics() {
        Route r = route("GET", "/x", CTRL + "#x()");
        String dup = MAPPER + "#dup()";
        Queries q = new Queries(new Report(
                List.of(r),
                List.of(call(r.methodId(), "#unknown(?)"), call(r.methodId(), null),
                        call(r.methodId(), dup)),
                List.of(sql(MAPPER + ".dup", "SELECT", new TableAccess("A", "READ")),
                        sql(MAPPER + ".dup", "SELECT", new TableAccess("B", "READ"))),
                List.of()));

        Queries.Flow flow = q.getApiFlow("/x").get(0);
        assertEquals(3, flow.calls().size());
        assertTrue(flow.sql().isEmpty());
        assertTrue(q.diagnostics().stream().anyMatch(d -> d.contains("unresolved callee")));
        assertTrue(q.diagnostics().stream().anyMatch(d -> d.contains("ambiguous SQL id '" + MAPPER + ".dup'")));
        assertEquals(List.of(r), q.impactOfChange(dup));
    }

    @Test
    void directStatementIdCallsAreLinked() {
        Route r = route("GET", "/legacy", CTRL + "#legacy()");
        String dao = "demo.dao.LegacyDao#load(java.lang.String)";
        Queries q = new Queries(new Report(
                List.of(r),
                List.of(call(r.methodId(), dao), call(dao, "demo.Legacy.load")),
                List.of(sql("demo.Legacy.load", "SELECT", new TableAccess("LEGACY", "READ"))),
                List.of()));

        assertEquals(1, q.findTableUsage("legacy").size());
        assertEquals(List.of(r), q.impactOfChange("demo.Legacy.load"));
    }

    private static List<Route> routesOf(List<Queries.Flow> flows) {
        return flows.stream().map(Queries.Flow::route).toList();
    }
}
