package spelunk.web;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Immutable, server-configured set of analysis stores the web can read.
 *
 * <p>Built once at startup from {@link WebProjectsProperties}. Store paths are normalized here and
 * never leave the server; a request only names a project ID, which is looked up as an exact map key
 * and is never interpreted as a path. With no registered project the registry holds the single
 * {@value #FALLBACK_ID} project backed by {@code spelunk.web.database} (or {@code spelunk.db}).
 */
public final class ProjectRegistry {

    static final String FALLBACK_ID = "default";
    static final String FALLBACK_NAME = "기본 프로젝트";
    static final String FALLBACK_DATABASE = "spelunk.db";

    /** Lowercase URL-safe IDs: alphanumeric words joined by single hyphens. */
    private static final Pattern ID = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private static final int MAX_ID_LENGTH = 64;

    /** A registered project. {@code database} is server-side only and must not be serialized. */
    public record Project(String id, String name, Path database) {
    }

    private final Map<String, Project> projects; // sorted by id
    private final Project defaultProject;

    private ProjectRegistry(Map<String, Project> projects, Project defaultProject) {
        this.projects = Collections.unmodifiableMap(projects);
        this.defaultProject = defaultProject;
    }

    /**
     * Validates the operator configuration.
     *
     * @throws IllegalStateException for an invalid ID, a missing store path or an unknown default
     */
    public static ProjectRegistry from(WebProjectsProperties properties) {
        Map<String, WebProjectsProperties.Project> configured =
                properties.projects() == null ? Map.of() : properties.projects();
        String requestedDefault = strip(properties.defaultProject());
        TreeMap<String, Project> projects = new TreeMap<>();

        if (configured.isEmpty()) {
            String database = strip(properties.database());
            projects.put(FALLBACK_ID, new Project(FALLBACK_ID, FALLBACK_NAME,
                    normalize(database.isEmpty() ? FALLBACK_DATABASE : database)));
        } else {
            for (Map.Entry<String, WebProjectsProperties.Project> entry : configured.entrySet()) {
                String id = entry.getKey();
                if (id == null || id.length() > MAX_ID_LENGTH || !ID.matcher(id).matches()) {
                    throw new IllegalStateException("spelunk.web.projects: invalid project id '" + id
                            + "' (use lowercase letters, digits and single hyphens)");
                }
                WebProjectsProperties.Project p = entry.getValue();
                String database = p == null ? "" : strip(p.database());
                if (database.isEmpty()) {
                    throw new IllegalStateException("spelunk.web.projects." + id + ".database is required");
                }
                String name = p.name() == null ? "" : p.name().strip();
                projects.put(id, new Project(id, name.isEmpty() ? id : name, normalize(database)));
            }
        }

        Project defaultProject;
        if (requestedDefault.isEmpty()) {
            defaultProject = projects.firstEntry().getValue();
        } else {
            defaultProject = projects.get(requestedDefault);
            if (defaultProject == null) {
                throw new IllegalStateException(
                        "spelunk.web.default-project '" + requestedDefault + "' is not a registered project");
            }
        }
        return new ProjectRegistry(projects, defaultProject);
    }

    /**
     * Selects the project for a request: absent selects the default; any other value must be an exact
     * registered ID. Blank and unknown values are empty, without fallback.
     */
    public Optional<Project> select(String requested) {
        if (requested == null) {
            return Optional.of(defaultProject);
        }
        return Optional.ofNullable(projects.get(requested));
    }

    /** Projects sorted by ID. */
    public List<Project> projects() {
        return List.copyOf(projects.values());
    }

    public Project defaultProject() {
        return defaultProject;
    }

    private static Path normalize(String database) {
        return Path.of(database).toAbsolutePath().normalize();
    }

    private static String strip(String value) {
        return value == null ? "" : value.strip();
    }
}
