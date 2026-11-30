package spelunk.web;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Binds and validates the web project registry; startup fails on an invalid configuration. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication
@EnableConfigurationProperties(WebProjectsProperties.class)
public class WebProjectsConfiguration {

    @Bean
    public ProjectRegistry projectRegistry(WebProjectsProperties properties) {
        return ProjectRegistry.from(properties);
    }
}
