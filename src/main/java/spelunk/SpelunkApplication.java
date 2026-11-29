package spelunk;

import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring Boot entry point for the Spelunk CLI and MCP stdio server.
 *
 * <p>Non-web: no embedded HTTP server is started. stdout is reserved for command output or MCP
 * JSON-RPC frames; logging is routed to stderr. The analyzers ({@link Analysis}, {@link JavaFlow},
 * {@link MyBatisScan}) and {@link Queries} stay framework-independent and are only called from here.
 */
@SpringBootApplication
public class SpelunkApplication {

    public static final String NAME = "spelunk";
    public static final String VERSION = "0.2.0-SNAPSHOT";

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(SpelunkApplication.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setBannerMode(Banner.Mode.OFF);
        app.setLogStartupInfo(false);
        // CLI arguments such as `--db x` are ours, not Spring property overrides.
        app.setAddCommandLineProperties(false);
        System.exit(SpringApplication.exit(app.run(args)));
    }

    /** JSON mapper used for CLI output and MCP tool payloads (Jackson 3, as the MCP SDK uses). */
    @Bean
    public JsonMapper spelunkJsonMapper() {
        return JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();
    }
}
