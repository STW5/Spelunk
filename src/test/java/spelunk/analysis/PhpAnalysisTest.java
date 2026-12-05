package spelunk.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import spelunk.application.RuleModel;
import spelunk.application.SpelunkService;
import spelunk.storage.Store;
import spelunk.testing.AppFixture;
import tools.jackson.databind.json.JsonMapper;

class PhpAnalysisTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String QUOTE = "php:legacy\\quote";
    private static final String ENTRY = "entry:quote";

    @BeforeAll
    static void phpExecutable() throws Exception {
        if (System.getenv("SPELUNK_PHP_EXECUTABLE") != null) {
            return; // A configured launcher must actually work in every test.
        }
        boolean available;
        try {
            var php = new ProcessBuilder("php", "-n", "-d", "extension=tokenizer", "-r",
                    "exit(PHP_VERSION_ID >= 80100 && class_exists('PhpToken') ? 0 : 1);")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            available = php.waitFor(10, TimeUnit.SECONDS) && php.exitValue() == 0;
            if (php.isAlive()) {
                php.destroyForcibly();
            }
        } catch (IOException e) {
            available = false;
        }
        if ("true".equals(System.getenv("SPELUNK_REQUIRE_PHP_TESTS"))) {
            assertTrue(available, "PHP with the Tokenizer extension is required in CI");
        }
        assumeTrue(available, "PHP CLI with Tokenizer is needed for the PHP integration tests");
    }

    @Test
    void jarScansProceduralScriptAcrossIncludeAndFunctionCalls(@TempDir Path work) throws Exception {
        Path source = Path.of("examples/php-legacy").toAbsolutePath();
        Path database = work.resolve("checkout.db");
        var scan = AppFixture.run(work, "scan", source.toString(), "--db", database.toString(),
                "--entry", "checkout=php:file:checkout.php", "--entry", "quote=php:Legacy\\Quote");
        assertEquals(0, scan.exit(), scan.err());
        var flow = AppFixture.run(work, "flow", "entry:checkout", "--db", database.toString(), "--tree");
        assertEquals(0, flow.exit(), flow.err());
        assertTrue(flow.out().contains("php:file:pricing.inc") && flow.out().contains(QUOTE)
                && flow.out().contains("php:legacy\\total"), flow.out());
        Analysis.Report report = new Store().load(database);
        assertEquals(Set.of("checkout.php:1", "pricing.inc:4"), report.routes().stream()
                .map(route -> route.location().file() + ":" + route.location().line()).collect(Collectors.toSet()));
        assertEquals(Set.of("entry:checkout", ENTRY), new Queries(report).impactOfChange("php:legacy\\total").stream()
                .map(Analysis.Route::path).collect(Collectors.toSet()));
    }

    @Test
    void unknownRuntimeTargetsRemainDiagnosticsAndSourceDoesNotExecute(@TempDir Path root) throws Exception {
        Path marker = root.resolve("should-not-exist");
        Files.writeString(root.resolve("handler.php"), """
                <?php
                namespace Legacy;
                file_put_contents(%s, 'unexpected');
                function run($handler) {
                    $handler(7);
                    $handler->process();
                    return fallback();
                }
                function fallback() { return 1; }
                """.formatted("'" + marker + "'"));
        Files.writeString(root.resolve("decoy.php"), "<?php function fallback() { return 2; }\n");
        Analysis.Report report = Analysis.scan(root, Map.of("run", "php:legacy\\run"));
        Queries.Flow flow = new Queries(report).getApiFlow("entry:run").get(0);
        assertEquals(List.of(), flow.calls());
        assertFalse(Files.exists(marker));
        assertTrue(report.diagnostics().stream().anyMatch(d -> d.contains("AMBIGUOUS_CALL") && d.contains("fallback")),
                report.diagnostics()::toString);
        assertTrue(report.diagnostics().stream().filter(d -> d.contains("UNRESOLVED_CALL")
                && d.contains("php:legacy\\run")).count() >= 2, report.diagnostics()::toString);
    }

    @Test
    void keepsPhpEvidenceWithinItsFunctionAndRejectsInventedLocations(@TempDir Path root) throws Exception {
        Path source = root.resolve("source.php");
        Files.writeString(source, "<?php\r\nnamespace Legacy;\r\n"
                + "function quote() { return '금액'; } function outside() { return 'neighbor'; }\r\n");
        Path database = root.resolve("analysis.db");
        AtomicBoolean invalid = new AtomicBoolean(true);
        RuleModel model = new RuleModel() {
            @Override
            public String id() {
                return "fixture";
            }

            @Override
            public String extract(String prompt, String schema) {
                assertTrue(prompt.contains("금액"), prompt);
                assertFalse(prompt.contains("neighbor"), prompt);
                return """
                        {"rules":[{"type":"output","subject":"quote","condition":"","outcome":"금액",
                          "evidence":[{"sourceId":"E1","line":%d}]}]}
                        """.formatted(invalid.get() ? 999 : 3);
            }
        };
        SpelunkService service = new SpelunkService(new Store(), model, JSON);
        service.scan(root, database, Map.of("quote", QUOTE));
        assertTrue(assertThrows(IOException.class, () -> service.extractRules(database, ENTRY))
                .getMessage().contains("outside the submitted source"));
        assertEquals("not_extracted", service.businessRules(database, ENTRY).body().get("status"));
        invalid.set(false);
        assertEquals("extracted", service.extractRules(database, ENTRY).body().get("status"));
        assertEquals("extracted", service.businessRules(database, ENTRY).body().get("status"));
    }

    @Test
    void reportsParseErrorsWithoutGuessingAndRejectsAmbiguousRegisteredSymbols(@TempDir Path root) throws Exception {
        Files.writeString(root.resolve("valid.php"), "<?php function good() { return 1; }\n");
        Files.writeString(root.resolve("bad.php"), "<?php function broken( {\n");
        Analysis.Report report = Analysis.scan(root, Map.of("good", "php:good"));
        assertTrue(report.diagnostics().stream().anyMatch(d -> d.contains("PARSE") && d.contains("bad.php")),
                report.diagnostics()::toString);
        Files.writeString(root.resolve("duplicate.php"), "<?php function good() { return 2; }\n");
        assertTrue(assertThrows(IOException.class, () -> Analysis.scan(root, Map.of("good", "php:good")))
                .getMessage().contains("multiple declarations"));
    }

    @Test
    void resolvesClassAndFunctionAliasesWithoutLinkingInstanceOrConditionalDeclarations(@TempDir Path root)
            throws Exception {
        Files.writeString(root.resolve("utilities.php"), """
                <?php
                namespace Vendor;
                function add() { return 1; }
                class Calculator {
                    public static function total($value) { return $value * 15; }
                    public function instanceOnly() { return -1; }
                }
                """);
        Files.writeString(root.resolve("checkout.php"), """
                <?php
                namespace Shop;
                use Vendor as Tool;
                use function Vendor\\add as quantity;
                use Vendor\\Calculator as Price;
                if (false):
                    function conditional() { return 0; }
                endif;
                function checkout() {
                    Price::instanceOnly();
                    conditional();
                    return Price::total(quantity() + Tool\\add());
                }
                """);
        Analysis.Report report = Analysis.scan(root, Map.of("checkout", "php:shop\\checkout"));
        Queries.Flow flow = new Queries(report).getApiFlow("entry:checkout").get(0);
        Set<String> names = flow.calls().stream().map(Analysis.Call::calleeId).collect(Collectors.toSet());
        assertEquals(Set.of("php:vendor\\calculator::total", "php:vendor\\add"), names);
        assertTrue(report.diagnostics().stream().anyMatch(message -> message.contains("non-static method")
                && message.contains("instanceonly")), report.diagnostics()::toString);
        assertTrue(report.diagnostics().stream().anyMatch(message -> message.contains("requires runtime context")),
                report.diagnostics()::toString);
    }

    @Test
    void followsLocallyAllocatedPublicReceiverAcrossFiles(@TempDir Path root) throws Exception {
        Files.writeString(root.resolve("calculator.php"), """
                <?php
                namespace Vendor;
                class Calculator {
                    public function total($units) { return self::unitPrice() * $units; }
                    public static function unitPrice() { return 15; }
                }
                """);
        Files.writeString(root.resolve("checkout.php"), """
                <?php
                namespace Shop;
                use Vendor\\Calculator as QuoteCalculator;
                function checkout($units) {
                    $quote = new QuoteCalculator();
                    return $quote->total($units);
                }
                """);
        Analysis.Report report = Analysis.scan(root, Map.of("checkout", "php:shop\\checkout"));
        Queries queries = new Queries(report);
        Queries.Flow flow = queries.getApiFlow("entry:checkout").get(0);
        assertEquals(List.of(
                new Analysis.Call("php:shop\\checkout", "php:vendor\\calculator::total",
                        new Analysis.Location("checkout.php", 6)),
                new Analysis.Call("php:vendor\\calculator::total", "php:vendor\\calculator::unitprice",
                        new Analysis.Location("calculator.php", 4))
        ), flow.calls());
        assertEquals(List.of("entry:checkout"), queries.impactOfChange("php:vendor\\calculator::total")
                .stream().map(Analysis.Route::path).toList());
        assertTrue(RuleSource.collectForScan(root, flow, report).stream().anyMatch(
                snippet -> snippet.target().equals("php:vendor\\calculator::total")
                        && snippet.text().contains("self::unitPrice()")));
    }

    @Test
    void withholdsReceiverLinksWhenValuesCanChangeOrDeclarationsAreUnclear(@TempDir Path root) throws Exception {
        Files.writeString(root.resolve("receivers.php"), """
                <?php
                namespace Shop;
                use function extract as fill;
                class Initial {
                    public function total() { return 10; }
                    private function internal() { return 20; }
                }
                class Other {
                    public function total() { return 30; }
                }
                class Duplicate {
                    public function total() { return 40; }
                }
                abstract class AbstractQuote {
                    public function total() { return 50; }
                }
                class HiddenConstructor {
                    private function __construct() {}
                    public function total() { return 60; }
                }
                function reassigned($flag) {
                    $quote = new Initial();
                    if ($flag) { $quote = new Other(); }
                    return $quote->total();
                }
                function aliased() {
                    $quote = new Initial();
                    $alias =& $quote;
                    return $quote->total();
                }
                function referenceParameter(&$quote) {
                    $quote = new Initial();
                    return $quote->total();
                }
                function conditional($flag) {
                    if ($flag) { $quote = new Initial(); }
                    return $quote->total();
                }
                function importedExtract($values) {
                    $quote = new Initial();
                    fill($values);
                    return $quote->total();
                }
                function privateMethod() {
                    $quote = new Initial();
                    return $quote->internal();
                }
                function duplicateClass() {
                    $quote = new Duplicate();
                    return $quote->total();
                }
                function dynamicMethod($method) {
                    $quote = new Initial();
                    return $quote->$method();
                }
                function abstractClass() {
                    $quote = new AbstractQuote();
                    return $quote->total();
                }
                function hiddenConstructor() {
                    $quote = new HiddenConstructor();
                    return $quote->total();
                }
                function constructorExpression() {
                    $quote = new Initial() ?: new Other();
                    return $quote->total();
                }
                function byReferenceArgument() {
                    $quote = new Initial();
                    settype($quote, 'string');
                    return $quote->total();
                }
                function closureCapture() {
                    $quote = new Initial();
                    $assign = function () use (&$quote) { $quote = new Other(); };
                    $assign();
                    return $quote->total();
                }
                """);
        Files.writeString(root.resolve("duplicate.php"), """
                <?php
                namespace Shop;
                class Duplicate { public function unrelated() {} }
                """);
        List<String> handlers = List.of("reassigned", "aliased", "referenceParameter", "conditional", "importedExtract",
                "privateMethod", "duplicateClass", "dynamicMethod", "abstractClass", "hiddenConstructor",
                "constructorExpression", "byReferenceArgument", "closureCapture");
        Map<String, String> entries = handlers.stream()
                .collect(Collectors.toMap(name -> name.toLowerCase(Locale.ROOT), name -> "php:shop\\" + name));
        Analysis.Report report = Analysis.scan(root, entries);
        Queries queries = new Queries(report);
        for (String alias : entries.keySet()) {
            assertEquals(List.of(), queries.getApiFlow("entry:" + alias).get(0).calls(), alias);
            assertTrue(report.diagnostics().stream().anyMatch(d -> d.contains("UNRESOLVED_CALL")
                    && d.contains("php:shop\\" + alias)), alias);
        }
        assertTrue(report.diagnostics().stream().anyMatch(d -> d.contains("public instance declaration required")));
        assertTrue(report.diagnostics().stream().anyMatch(d -> d.contains("duplicateclass")
                && d.contains("receiver requires a unique concrete class")));
        assertTrue(report.diagnostics().stream().anyMatch(d -> d.contains("abstractclass")
                && d.contains("receiver requires a unique concrete class")));
        assertTrue(report.diagnostics().stream().anyMatch(d -> d.contains("hiddenconstructor")
                && d.contains("constructor is not public")));
    }
}
