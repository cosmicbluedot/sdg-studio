package dev.sdg.server;

import dev.sdg.core.security.JdbcSecurityValidator;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final SdgProperties props;

    public WebConfig(SdgProperties props) {
        this.props = props;
        JdbcSecurityValidator.setDefaultAllowPrivateNetworks(props.isPrivateJdbcHostsAllowed());
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        List<String> origins = props.corsAllowedOrigins();
        if (origins == null || origins.isEmpty()) {
            return;
        }
        registry.addMapping("/api/**")
                .allowedOriginPatterns(origins.toArray(String[]::new))
                .allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .exposedHeaders("ETag", "X-SDG-Version", "X-Request-Id", "Location", "Deprecation", "Sunset", "Link")
                .allowCredentials(true);
    }
}
