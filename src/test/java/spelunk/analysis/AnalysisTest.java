package spelunk.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class AnalysisTest {
    @TempDir
    Path directory;

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void ignoresSourceFilesLinkedFromOutsideTheRoot() throws IOException {
        Path root = Files.createDirectory(directory.resolve("scan"));
        Path javaFile = Files.writeString(directory.resolve("OtherController.java"), """
                import org.springframework.stereotype.Controller;
                import org.springframework.web.bind.annotation.GetMapping;

                @Controller
                class OtherController {
                    @GetMapping("/other")
                    void route() {}
                }
                """);
        Path mapperFile = Files.writeString(directory.resolve("OtherMapper.xml"), """
                <mapper namespace="OtherMapper">
                    <select id="find">SELECT * FROM example</select>
                </mapper>
                """);
        Files.createSymbolicLink(root.resolve(javaFile.getFileName()), javaFile);
        Files.createSymbolicLink(root.resolve(mapperFile.getFileName()), mapperFile);

        Analysis.Report report = Analysis.scan(root);
        assertTrue(report.routes().isEmpty(), report.routes()::toString);
        assertTrue(report.sql().isEmpty(), report.sql()::toString);
    }

    @Test
    void excludesGeneratedTestAndToolStateCopiesOfMappers() throws IOException {
        String mapper = """
                <mapper namespace="ExampleMapper">
                    <select id="find">SELECT * FROM example</select>
                </mapper>
                """;
        for (String folder : new String[]{"src/main/resources", "src/test/resources", "out", ".omx"}) {
            Path location = Files.createDirectories(directory.resolve(folder));
            Files.writeString(location.resolve("ExampleMapper.xml"), mapper);
        }

        Analysis.Report report = Analysis.scan(directory);
        assertEquals(1, report.sql().size());
        assertEquals("src/main/resources/ExampleMapper.xml", report.sql().get(0).location().file());
    }

    @Test
    void followsFrameworkFreeTcpDispatchAndRecollectsItsSource() throws IOException {
        Files.writeString(directory.resolve("Listener.java"), """
                package fixture;
                import java.io.IOException;
                import java.net.Socket;
                class Listener {
                    private final Dispatcher dispatcher = new Dispatcher();
                    void receive(Socket socket) throws IOException {
                        int kind = socket.getInputStream().read();
                        if (kind >= 0) dispatcher.dispatch(kind);
                    }
                }
                class Dispatcher {
                    private final Ledger ledger = new Ledger();
                    void dispatch(int kind) {
                        if (kind == 7) ledger.persist();
                    }
                    void dispatch(String ignored) {}
                }
                class Ledger {
                    void persist() {}
                }
                """);
        String entryMethod = "fixture.Listener#receive(java.net.Socket)";
        String dispatch = "fixture.Dispatcher#dispatch(int)";
        String persist = "fixture.Ledger#persist()";
        assertTrue(Analysis.scan(directory).calls().isEmpty());

        Analysis.Report report = Analysis.scan(directory, Map.of("tcp.ledger", entryMethod));
        Queries query = new Queries(report);
        List<Queries.Flow> flows = query.getApiFlow("entry:tcp.ledger");
        assertEquals(1, flows.size());
        Queries.Flow flow = flows.get(0);
        assertTrue(flow.route().methodEntry());
        assertEquals(entryMethod, flow.route().methodId());
        assertEquals(new Analysis.Location("Listener.java", 6), flow.route().location());
        assertEquals(List.of(new Analysis.Call(entryMethod, dispatch, new Analysis.Location("Listener.java", 8)),
                             new Analysis.Call(dispatch, persist, new Analysis.Location("Listener.java", 14))),
                flow.calls());
        assertEquals(List.of(flow.route()), query.impactOfChange(persist));
        assertTrue(query.getApiFlow("/entry:tcp.ledger").isEmpty());
        assertTrue(query.getApiFlow("GET entry:tcp.ledger").isEmpty());
        assertTrue(query.getApiFlow("entry:tcp.ledger?x").isEmpty());

        List<RuleSource.Snippet> snippets = RuleSource.collectForScan(directory, flow, report);
        assertEquals(List.of(entryMethod, dispatch, persist), snippets.stream().map(RuleSource.Snippet::target).toList());
        assertTrue(snippets.get(0).text().contains("socket.getInputStream().read()"));
        assertTrue(snippets.get(1).text().contains("if (kind == 7) ledger.persist()"));
        assertFalse(snippets.get(1).text().contains("dispatch(String"));
    }

    @Test
    void rejectsUnknownBodilessAndDuplicateEntryMethodsWithActionableErrors() throws IOException {
        Files.writeString(directory.resolve("Receiver.java"), """
                package fixture;
                interface Receiver {
                    void handle(String message);
                    default void handle(int code) {}
                }
                """);
        IOException missing = assertThrows(IOException.class,
                () -> Analysis.scan(directory, Map.of("handle", "fixture.Receiver#handle")));
        assertTrue(missing.getMessage().contains("fixture.Receiver#handle(java.lang.String)"));
        assertTrue(missing.getMessage().contains("fixture.Receiver#handle(int)"));

        IOException bodiless = assertThrows(IOException.class,
                () -> Analysis.scan(directory, Map.of("handle", "fixture.Receiver#handle(java.lang.String)")));
        assertTrue(bodiless.getMessage().contains("source body"));
        assertThrows(IOException.class,
                () -> Analysis.scan(directory, Map.of("tcp/handle", "fixture.Receiver#handle(int)")));

        Files.writeString(directory.resolve("Duplicate.java"), """
                package fixture;
                interface Receiver {
                    default void handle(int code) {}
                }
                """);
        IOException duplicate = assertThrows(IOException.class,
                () -> Analysis.scan(directory, Map.of("handle", "fixture.Receiver#handle(int)")));
        assertTrue(duplicate.getMessage().contains("declared more than once"));
    }

    @Test
    void explicitJavaEntryDoesNotGuessADispatchTargetFromAFieldName(@TempDir Path source) throws IOException {
        Files.writeString(source.resolve("TcpController.java"), """
                package fixture;
                interface Handler { int handle(int command); }
                class PrimaryHandler implements Handler {
                    public int handle(int command) { return 10; }
                }
                class AlternateHandler implements Handler {
                    public int handle(int command) { return 20; }
                }
                class TcpController {
                    private final Handler primaryHandler = new AlternateHandler();
                    int receive(int command) { return primaryHandler.handle(command); }
                }
                """);
        Analysis.Report report = Analysis.scan(source, Map.of("tcp", "fixture.TcpController#receive(int)"));
        Queries.Flow flow = new Queries(report).getApiFlow("entry:tcp").get(0);
        assertTrue(flow.calls().stream().anyMatch(call -> call.calleeId().equals("fixture.AlternateHandler#handle(int)")));
        assertTrue(report.diagnostics().stream().anyMatch(message -> message.contains("AMBIGUOUS_DISPATCH")
                && message.contains("runtime target is unknown")));
    }
}
