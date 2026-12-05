package spelunk.analysis;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;

final class SourceFiles {
    private static final Set<String> GENERATED_DIRECTORIES = Set.of("build", "target", "out", "node_modules");

    private SourceFiles() {}

    static List<Path> find(Path root, Predicate<Path> matches, List<String> diagnostics) throws IOException {
        return find(root, matches, diagnostics, Set.of());
    }

    static List<Path> find(Path root, Predicate<Path> matches, List<String> diagnostics, Set<String> excluded)
            throws IOException {
        List<Path> files = new ArrayList<>();
        Set<String> skipped = new TreeSet<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) {
                String name = directory.equals(root) ? "" : directory.getFileName().toString();
                boolean testSource = name.equals("test") && directory.getParent().endsWith("src");
                if (name.startsWith(".") || GENERATED_DIRECTORIES.contains(name) || excluded.contains(name)
                        || testSource) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isRegularFile() && matches.test(file)) {
                    files.add(file);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException cause) throws IOException {
                return skipUnreadable(file, cause);
            }

            @Override
            public FileVisitResult postVisitDirectory(Path directory, IOException cause) throws IOException {
                return cause == null ? FileVisitResult.CONTINUE : skipUnreadable(directory, cause);
            }

            private FileVisitResult skipUnreadable(Path path, IOException cause) throws IOException {
                if (path.equals(root)) {
                    throw cause;
                }
                skipped.add("source discovery: " + relative(root, path) + ": "
                        + cause.getClass().getSimpleName());
                return FileVisitResult.CONTINUE;
            }
        });
        for (String diagnostic : skipped) {
            if (!diagnostics.contains(diagnostic)) {
                diagnostics.add(diagnostic);
            }
        }
        files.sort(Comparator.comparing(file -> relative(root, file)));
        return files;
    }

    private static String relative(Path root, Path file) {
        return root.relativize(file).toString().replace('\\', '/');
    }
}
