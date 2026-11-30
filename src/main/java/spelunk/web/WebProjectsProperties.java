package spelunk.web;

import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Operator-only web settings under {@code spelunk.web}.
 *
 * <pre>
 * spelunk.web.projects.&lt;id&gt;.name=표시 이름
 * spelunk.web.projects.&lt;id&gt;.database=/srv/spelunk/&lt;id&gt;.db
 * spelunk.web.default-project=&lt;id&gt;      # optional; lexically first id otherwise
 * spelunk.web.database=spelunk.db        # used only when no project is registered
 * </pre>
 *
 * <p>Requests never supply any of these values; they only name a registered project ID.
 */
@ConfigurationProperties(prefix = "spelunk.web")
public record WebProjectsProperties(Map<String, Project> projects, String defaultProject, String database) {

    /** One registered analysis store. */
    public record Project(String name, String database) {
    }
}
