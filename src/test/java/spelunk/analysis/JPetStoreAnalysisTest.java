package spelunk.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class JPetStoreAnalysisTest {
    private static final String MAPPER_PACKAGE = "org.mybatis.jpetstore.mapper.";

    @Test
    void matchesManuallyLabeledRoutesAndSqlLinks() throws IOException {
        String directory = System.getenv("SPELUNK_JPETSTORE");
        assumeTrue(directory != null && !directory.isBlank(), "JPetStore 6.4.0 checkout not configured");
        Path root = Path.of(directory);
        assertTrue(Files.isDirectory(root), "JPetStore checkout directory does not exist");

        Set<String> expectedRoutes = new TreeSet<>();
        Set<String> expectedSqlLinks = new TreeSet<>();
        try (var lines = new BufferedReader(new InputStreamReader(Objects.requireNonNull(
                getClass().getResourceAsStream("/jpetstore-6.4.0-routes-and-sql.tsv")),
                StandardCharsets.UTF_8))) {
            for (String line : lines.lines().filter(JPetStoreAnalysisTest::isLabel).toList()) {
                String[] cells = line.split("\t");
                String routeKey = cells[0] + " " + cells[1];
                expectedRoutes.add(routeKey + " " + cells[2] + "#" + cells[3]);
                if (!cells[4].equals("-")) {
                    for (String sql : cells[4].split(" ")) {
                        expectedSqlLinks.add(routeKey + " -> " + MAPPER_PACKAGE + sql);
                    }
                }
            }
        }

        Analysis.Report report = Analysis.scan(root);
        Queries queries = new Queries(report);
        Set<String> actualRoutes = new TreeSet<>();
        Set<String> actualSqlLinks = new TreeSet<>();
        for (Analysis.Route route : report.routes()) {
            String key = routeKey(route);
            String ownerAndMethod = route.methodId().substring(0, route.methodId().indexOf('('));
            int lastPackageSeparator = ownerAndMethod.lastIndexOf('.', ownerAndMethod.indexOf('#'));
            actualRoutes.add(key + " " + ownerAndMethod.substring(lastPackageSeparator + 1));
            queries.getApiFlow(key).stream()
                    .filter(flow -> flow.route().equals(route))
                    .flatMap(flow -> flow.sql().stream())
                    .forEach(sql -> actualSqlLinks.add(key + " -> " + sql.id()));
        }

        assertEquals(25, report.routes().size());
        assertEquals(expectedRoutes, actualRoutes);
        assertEquals(29, expectedSqlLinks.size());
        assertEquals(expectedSqlLinks, actualSqlLinks);
        assertEquals(Set.of("GET /order/list READ", "GET /order/view READ", "POST /order/new WRITE"),
                queries.findTableUsage("ORDERSTATUS").stream()
                        .map(usage -> routeKey(usage.route()) + " " + usage.access().access())
                        .collect(Collectors.toSet()));
        assertEquals(List.of("POST /order/new"),
                queries.impactOfChange("org.mybatis.jpetstore.service.OrderService#getNextId(java.lang.String)")
                        .stream().map(JPetStoreAnalysisTest::routeKey).toList());
    }

    private static boolean isLabel(String line) {
        return !line.startsWith("#") && !line.startsWith("http_method") && !line.isBlank();
    }

    private static String routeKey(Analysis.Route route) {
        return route.httpMethod() + " " + route.path();
    }
}
