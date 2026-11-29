package spelunk.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JavaFlowTest {

    private static final String P = "demo.shop";

    @TempDir
    Path root;

    private record Result(List<Analysis.Route> routes, List<Analysis.Call> calls, List<String> diagnostics) {
        Set<String> edges() {
            return calls.stream().map(c -> c.callerId() + " -> " + c.calleeId()).collect(Collectors.toSet());
        }

        Set<String> routeKeys() {
            return routes.stream().map(r -> r.httpMethod() + " " + r.path() + " " + r.methodId())
                    .collect(Collectors.toSet());
        }
    }

    private void write(String rel, String source) throws IOException {
        Path file = root.resolve(rel);
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
    }

    private void src(String simpleName, String body) throws IOException {
        write("src/main/java/demo/shop/" + simpleName + ".java", "package " + P + ";\n" + body);
    }

    private Result scan() throws IOException {
        return scan(root);
    }

    private static Result scan(Path dir) throws IOException {
        List<Analysis.Route> routes = new ArrayList<>();
        List<Analysis.Call> calls = new ArrayList<>();
        List<String> diagnostics = new ArrayList<>();
        JavaFlow.scan(dir, routes, calls, diagnostics);
        return new Result(routes, calls, diagnostics);
    }

    /** Controller -> service interface (unique impl, field injection) -> mapper (constructor injection). */
    private void shopFixture() throws IOException {
        src("ShopController", """
                import org.springframework.beans.factory.annotation.Autowired;
                import org.springframework.stereotype.Controller;
                import org.springframework.ui.Model;
                import org.springframework.web.bind.annotation.*;

                @Controller
                @RequestMapping("/shop")
                public class ShopController {
                  private static final String ITEMS = "/items";
                  @Autowired
                  private ShopService shopService;

                  @GetMapping({"", "/"})
                  public String home() { return "home"; }

                  @GetMapping(ITEMS)
                  public String items(@RequestParam("id") String id, Model model) {
                    model.addAttribute("item", shopService.findItem(id));
                    return "items";
                  }

                  @RequestMapping(value = "/order", method = {RequestMethod.GET, RequestMethod.POST})
                  public String order(Order order) {
                    shopService.placeOrder(order);
                    order.setStatus("NEW");
                    return render();
                  }

                  private String render() { return "done"; }
                }
                """);
        src("ShopService", """
                public interface ShopService {
                  Item findItem(String id);
                  void placeOrder(Order order);
                }
                """);
        src("ShopServiceImpl", """
                import org.springframework.stereotype.Service;
                import java.util.List;

                @Service
                public class ShopServiceImpl implements ShopService {
                  private final ItemMapper itemMapper;

                  public ShopServiceImpl(ItemMapper itemMapper) { this.itemMapper = itemMapper; }

                  public Item findItem(String id) { return itemMapper.getItem(id); }

                  public void placeOrder(Order order) {
                    List<String> ids = order.getItemIds();
                    ids.forEach(itemId -> itemMapper.updateStock(itemId, 1));
                  }
                }
                """);
        src("ItemMapper", """
                public interface ItemMapper {
                  Item getItem(String id);
                  void updateStock(String itemId, int delta);
                }
                """);
        src("Item", "public class Item { }\n");
        src("Order", """
                import java.util.List;
                public class Order {
                  private String status;
                  public void setStatus(String s) { status = s; }
                  public List<String> getItemIds() { return List.of(); }
                }
                """);
    }

    @Test
    void extractsSpringRoutesWithArraysAndEmptyVsSlashAliases() throws IOException {
        shopFixture();
        Result r = scan();
        String c = P + ".ShopController#";
        assertEquals(Set.of(
                "GET /shop " + c + "home()",
                "GET /shop/ " + c + "home()",
                "GET /shop/items " + c + "items(java.lang.String,org.springframework.ui.Model)",
                "GET /shop/order " + c + "order(" + P + ".Order)",
                "POST /shop/order " + c + "order(" + P + ".Order)"), r.routeKeys());
        assertEquals(5, r.routes().size());
        Analysis.Route home = r.routes().get(0);
        assertEquals("src/main/java/demo/shop/ShopController.java", home.location().file());
        assertEquals(14, home.location().line());
        assertEquals(List.of(), r.diagnostics());
    }

    @Test
    void extractsControllerServiceMapperGraphThroughUniqueImplementation() throws IOException {
        shopFixture();
        Result r = scan();
        String ctl = P + ".ShopController#";
        String svc = P + ".ShopService#";
        String impl = P + ".ShopServiceImpl#";
        String mapper = P + ".ItemMapper#";
        assertEquals(Set.of(
                ctl + "items(java.lang.String,org.springframework.ui.Model) -> " + svc + "findItem(java.lang.String)",
                ctl + "order(" + P + ".Order) -> " + svc + "placeOrder(" + P + ".Order)",
                ctl + "order(" + P + ".Order) -> " + ctl + "render()",
                svc + "findItem(java.lang.String) -> " + impl + "findItem(java.lang.String)",
                svc + "placeOrder(" + P + ".Order) -> " + impl + "placeOrder(" + P + ".Order)",
                impl + "findItem(java.lang.String) -> " + mapper + "getItem(java.lang.String)",
                impl + "placeOrder(" + P + ".Order) -> " + mapper + "updateStock(java.lang.String,int)"),
                r.edges());
        Analysis.Call dispatch = r.calls().stream()
                .filter(x -> x.calleeId().equals(impl + "findItem(java.lang.String)")).findFirst().orElseThrow();
        assertEquals(new Analysis.Location("src/main/java/demo/shop/ShopServiceImpl.java", 11), dispatch.location());
        Analysis.Call lambdaCall = r.calls().stream()
                .filter(x -> x.calleeId().startsWith(mapper + "updateStock")).findFirst().orElseThrow();
        assertEquals(15, lambdaCall.location().line());
        assertEquals(List.of(), r.diagnostics());
    }

    @Test
    void selectsOverloadsByArgumentTypesAndReportsAmbiguity() throws IOException {
        src("LookupController", """
                import org.springframework.web.bind.annotation.*;
                @RestController
                public class LookupController {
                  private final LookupService service;
                  LookupController(LookupService service) { this.service = service; }

                  @PostMapping("lookup")
                  public void lookup(String code, int n, Long boxed) {
                    service.find(code);
                    service.find(n);
                    service.find(code, n);
                    service.find(boxed);
                    service.find("literal", 2);
                    service.find(null);
                  }
                }
                """);
        src("LookupService", """
                @org.springframework.stereotype.Service
                public class LookupService {
                  public void find(String code) { }
                  public void find(int n) { }
                  public void find(String code, int n) { }
                  public void find(Long id) { }
                }
                """);
        Result r = scan();
        String caller = P + ".LookupController#lookup(java.lang.String,int,java.lang.Long)";
        String s = P + ".LookupService#";
        assertEquals(List.of(
                caller + " -> " + s + "find(java.lang.String)",
                caller + " -> " + s + "find(int)",
                caller + " -> " + s + "find(java.lang.String,int)",
                caller + " -> " + s + "find(java.lang.Long)"),
                r.calls().stream().map(c -> c.callerId() + " -> " + c.calleeId()).distinct().toList());
        assertEquals(5, r.calls().size(), "literal call adds a second find(String,int) edge at its own line");
        assertEquals("POST /lookup " + caller, r.routeKeys().iterator().next());
        assertEquals(1, r.diagnostics().size(), r.diagnostics().toString());
        String d = r.diagnostics().get(0);
        assertTrue(d.startsWith("java-flow: AMBIGUOUS_CALL src/main/java/demo/shop/LookupController.java:15 "), d);
        assertTrue(d.contains(s + "find(java.lang.String)") && d.contains(s + "find(java.lang.Long)"), d);
    }

    @Test
    void localReceiverFallbackUsesOnlyDeclarationsVisibleAtTheCallSite() throws IOException {
        src("ScopeController", """
                import java.util.List;
                @org.springframework.stereotype.Controller
                public class ScopeController {
                  private GammaService svc;
                  private AlphaService alpha;
                  private BetaService beta;
                  private List<BetaService> betas;

                  public void run() {
                    { AlphaService svc = alpha; svc.ping(); }
                    { BetaService svc = beta; }
                    svc.ping();
                    svc.ping(); AlphaService svc = alpha;
                    for (BetaService b : betas) { b.ping(); }
                    BetaService first = beta, second = first; second.ping();
                  }
                }
                """);
        for (String name : List.of("AlphaService", "BetaService", "GammaService")) {
            src(name, "@org.springframework.stereotype.Service\npublic class " + name
                    + " { public void ping() { } }\n");
        }
        Result r = scan();
        String caller = P + ".ScopeController#run()";
        assertEquals(List.of(
                caller + " -> " + P + ".AlphaService#ping() @11",
                caller + " -> " + P + ".GammaService#ping() @13",
                caller + " -> " + P + ".GammaService#ping() @14",
                caller + " -> " + P + ".BetaService#ping() @15",
                caller + " -> " + P + ".BetaService#ping() @16"),
                r.calls().stream().map(c -> c.callerId() + " -> " + c.calleeId() + " @" + c.location().line())
                        .toList());
        assertEquals(List.of(), r.diagnostics());
    }

    @Test
    void reportsUnresolvedRelevantCallsButIgnoresLibraryAndDomainCalls() throws IOException {
        src("BrokenController", """
                import org.springframework.stereotype.Controller;
                import org.springframework.web.bind.annotation.GetMapping;
                import com.example.external.Client;

                @Controller
                public class BrokenController {
                  private ShopMapper shopMapper;
                  private Client client;

                  @GetMapping(BrokenController.BASE + "/x")
                  public void x(StringBuilder sb) {
                    shopMapper.missing();
                    shopMapper.count(1, 2);
                    client.send();
                    sb.append("a");
                    lookupHelper().count();
                  }

                  @GetMapping(Paths.DYNAMIC)
                  public void y() { }

                  static final String BASE = "/broken";
                }
                """);
        src("ShopMapper", """
                @org.apache.ibatis.annotations.Mapper
                public interface ShopMapper { int count(); }
                """);
        Result r = scan();
        assertEquals(Set.of("GET /broken/x " + P + ".BrokenController#x(java.lang.StringBuilder)"), r.routeKeys());
        assertEquals(List.of(), r.calls());
        String f = "src/main/java/demo/shop/BrokenController.java";
        assertEquals(List.of(
                "java-flow: UNRESOLVED_ROUTE_PATH " + f + ":20 " + P + ".BrokenController#y(): mapping path is not a constant",
                "java-flow: UNRESOLVED_CALL " + f + ":13 " + P + ".BrokenController#x(java.lang.StringBuilder)"
                        + " -> shopMapper.missing(): no source method 'missing' in " + P + ".ShopMapper",
                "java-flow: UNRESOLVED_CALL " + f + ":14 " + P + ".BrokenController#x(java.lang.StringBuilder)"
                        + " -> shopMapper.count(1, 2): no overload of 'count' in " + P + ".ShopMapper takes 2 argument(s)",
                "java-flow: UNRESOLVED_CALL " + f + ":17 " + P + ".BrokenController#x(java.lang.StringBuilder)"
                        + " -> lookupHelper(): no source method 'lookupHelper' visible in " + P + ".BrokenController",
                "java-flow: UNRESOLVED_CALL " + f + ":17 " + P + ".BrokenController#x(java.lang.StringBuilder)"
                        + " -> lookupHelper().count(): receiver type unknown"),
                r.diagnostics());
    }

    @Test
    void resolvesMultipleImplementationsByQualifierPrimaryOrReportsAmbiguity() throws IOException {
        src("PayController", """
                import org.springframework.beans.factory.annotation.Autowired;
                import org.springframework.beans.factory.annotation.Qualifier;
                import org.springframework.stereotype.Controller;
                import org.springframework.web.bind.annotation.PostMapping;

                @Controller
                public class PayController {
                  @Autowired @Qualifier("cardPay")
                  private PayService qualified;
                  private final PayService byCtor;
                  @Autowired
                  private PayService anyPay;
                  @Autowired
                  private Notifier notifier;

                  PayController(@Qualifier("bankPay") PayService svc) { this.byCtor = svc; }

                  @PostMapping("/pay")
                  public void pay() {
                    qualified.pay();
                    byCtor.pay();
                    anyPay.pay();
                    notifier.send();
                  }
                }
                """);
        src("PayService", "public interface PayService { void pay(); }\n");
        src("CardPayService", """
                @org.springframework.stereotype.Service("cardPay")
                public class CardPayService implements PayService { public void pay() { } }
                """);
        src("BankPayService", """
                @org.springframework.stereotype.Service("bankPay")
                public class BankPayService implements PayService { public void pay() { } }
                """);
        src("Notifier", "public interface Notifier { void send(); }\n");
        src("MailNotifier", """
                @org.springframework.stereotype.Component
                public class MailNotifier implements Notifier { public void send() { } }
                """);
        src("SmsNotifier", """
                @org.springframework.context.annotation.Primary
                @org.springframework.stereotype.Component
                public class SmsNotifier implements Notifier { public void send() { } }
                """);
        Result r = scan();
        String caller = P + ".PayController#pay()";
        assertEquals(List.of(
                caller + " -> " + P + ".CardPayService#pay()",
                caller + " -> " + P + ".BankPayService#pay()",
                caller + " -> " + P + ".PayService#pay()",
                P + ".PayService#pay() -> " + P + ".BankPayService#pay()",
                P + ".PayService#pay() -> " + P + ".CardPayService#pay()",
                caller + " -> " + P + ".SmsNotifier#send()"),
                r.calls().stream().map(c -> c.callerId() + " -> " + c.calleeId()).toList());
        assertEquals(1, r.diagnostics().size(), r.diagnostics().toString());
        assertTrue(r.diagnostics().get(0).startsWith(
                "java-flow: AMBIGUOUS_DISPATCH src/main/java/demo/shop/PayController.java:23 "), r.diagnostics().get(0));
    }

    @Test
    void mapsSqlSessionStatementIdsAndFlagsDynamicIds() throws IOException {
        src("LegacyDao", """
                import org.apache.ibatis.session.SqlSession;
                import java.util.List;

                @org.springframework.stereotype.Repository
                public class LegacyDao {
                  private static final String NS = "demo.shop.LegacyDao.";
                  private SqlSession sqlSession;

                  public List<Object> list(String kind) {
                    sqlSession.selectList(NS + "list", kind);
                    return sqlSession.selectList("demo.shop.LegacyDao." + kind);
                  }
                }
                """);
        Result r = scan();
        assertEquals(List.of(new Analysis.Call(P + ".LegacyDao#list(java.lang.String)", "demo.shop.LegacyDao.list",
                new Analysis.Location("src/main/java/demo/shop/LegacyDao.java", 11))), r.calls());
        assertEquals(1, r.diagnostics().size());
        assertTrue(r.diagnostics().get(0).startsWith("java-flow: DYNAMIC_SQL_ID src/main/java/demo/shop/LegacyDao.java:12 "));
    }

    @Test
    void skipsTestSourcesReportsParseErrorsAndIsDeterministic() throws IOException {
        shopFixture();
        write("src/test/java/demo/shop/ShopControllerTest.java", """
                package demo.shop;
                @org.springframework.stereotype.Controller
                class ShopControllerTest { @org.springframework.web.bind.annotation.GetMapping("/t") void t() { } }
                """);
        write("src/main/java/demo/shop/Broken.java", "package demo.shop; class Broken { void x( }\n");
        Result first = scan();
        Result second = scan();
        assertEquals(first, second);
        assertFalse(first.routeKeys().stream().anyMatch(k -> k.contains("/t ")));
        assertEquals(1, first.diagnostics().size());
        assertTrue(first.diagnostics().get(0).startsWith("java-flow: PARSE_ERROR src/main/java/demo/shop/Broken.java:1 "));
    }

    @Test
    void combinesPathsLikeSpring() throws IOException {
        src("PathController", """
                import org.springframework.web.bind.annotation.*;
                @RestController
                @RequestMapping({"/a", "b/"})
                public class PathController {
                  @RequestMapping public void all() { }
                  @DeleteMapping(path = "/x") public void del() { }
                  @PutMapping("y") public void put() { }
                }
                """);
        src("RootController", """
                @org.springframework.stereotype.Controller
                public class RootController {
                  @org.springframework.web.bind.annotation.GetMapping("/") public String root() { return ""; }
                  @org.springframework.web.bind.annotation.GetMapping public String empty() { return ""; }
                }
                """);
        Set<String> got = scan().routes().stream().map(r -> r.httpMethod() + " " + r.path()).collect(Collectors.toSet());
        assertEquals(Set.of("ANY /a", "ANY /b/", "DELETE /a/x", "DELETE /b/x", "PUT /a/y", "PUT /b/y",
                "GET /"), got);
    }

    /**
     * Public evidence: point {@code -Dspelunk.jpetstore=<checkout of mybatis/jpetstore-6 tag jpetstore-6.4.0>}
     * at the official sources. Skipped when the property is absent.
     */
    @Test
    void jpetstore640Evidence() throws IOException {
        String dir = System.getProperty("spelunk.jpetstore", System.getenv("SPELUNK_JPETSTORE"));
        assumeTrue(dir != null && Files.isDirectory(Path.of(dir)), "JPetStore 6.4.0 checkout not configured");
        Result r = scan(Path.of(dir));
        String web = "org.mybatis.jpetstore.web.controllers.";
        String svc = "org.mybatis.jpetstore.service.";
        String map = "org.mybatis.jpetstore.mapper.";
        // 24 labeled controller mappings plus RootController GET "/".
        assertEquals(25, r.routes().size(), r.routes().toString());
        assertTrue(r.routeKeys().contains("GET /account " + web + "AccountController#signonForm()"));
        assertTrue(r.routeKeys().contains("GET /account/ " + web + "AccountController#signonForm()"));
        assertTrue(r.routeKeys().contains("GET / " + web + "RootController#redirectToHome()"));
        String newOrder = web + "OrderController#newOrder(org.mybatis.jpetstore.domain.Order,boolean,boolean,"
                + "javax.servlet.http.HttpSession,org.springframework.ui.Model)";
        assertTrue(r.routeKeys().contains("POST /order/new " + newOrder), r.routeKeys().toString());
        Set<String> e = r.edges();
        assertTrue(e.contains(newOrder + " -> " + svc + "OrderService#insertOrder(org.mybatis.jpetstore.domain.Order)"));
        assertTrue(e.contains(svc + "OrderService#insertOrder(org.mybatis.jpetstore.domain.Order) -> "
                + map + "ItemMapper#updateInventoryQuantity(java.util.Map)"), e.toString());
        assertTrue(e.contains(svc + "OrderService#insertOrder(org.mybatis.jpetstore.domain.Order) -> "
                + svc + "OrderService#getNextId(java.lang.String)"));
        assertTrue(e.contains(svc + "AccountService#getAccount(java.lang.String,java.lang.String) -> "
                + map + "AccountMapper#getAccountByUsernameAndPassword(java.lang.String,java.lang.String)"), e.toString());
        assertEquals(List.of(), r.diagnostics());
    }
}
