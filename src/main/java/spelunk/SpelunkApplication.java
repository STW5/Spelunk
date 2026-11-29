package spelunk;

import java.util.Arrays;
import java.util.Map;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.ConfigurableEnvironment;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Starts the Spring MVC server for {@code web}, or runs the CLI and MCP stdio in a non-web context.
 * stdout stays available for CLI results and MCP protocol frames.
 */
@SpringBootApplication
public class SpelunkApplication {

    public static void main(String[] args) {
        boolean web = args.length > 0 && args[0].equals("web");
        WebApplicationType mode = web ? WebApplicationType.SERVLET : WebApplicationType.NONE;
        SpringApplication app = new SpringApplication(SpelunkApplication.class) {
            @Override
            protected void bindToSpringApplication(ConfigurableEnvironment environment) {
                super.bindToSpringApplication(environment);
                // The command selects the mode, even when the host config sets spring.main.web-application-type.
                setWebApplicationType(mode);
            }
        };
        app.setWebApplicationType(mode);
        app.setBannerMode(Banner.Mode.OFF);
        app.setLogStartupInfo(false);
        // Only web uses Spring properties from command-line options.
        app.setAddCommandLineProperties(web);
        if (web) {
            app.setDefaultProperties(Map.of(
                    "server.address", "127.0.0.1",
                    "logging.level.org.springframework.boot.tomcat", "INFO"));
            app.run(Arrays.copyOfRange(args, 1, args.length));
            return;
        }
        System.exit(SpringApplication.exit(app.run(args)));
    }

    /** JSON mapper used for CLI output, MCP tool payloads and HTTP bodies (Jackson 3, as the MCP SDK uses). */
    @Bean
    public JsonMapper spelunkJsonMapper() {
        return JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();
    }
}
