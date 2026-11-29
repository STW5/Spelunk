package spelunk.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
}
