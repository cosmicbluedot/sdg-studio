package dev.sdg.server;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * Forwards clean History API SPA routes ({@code /projects/...} and {@code /admin}) to
 * {@code /index.html} while leaving {@code /api/**}, {@code /actuator/**}, {@code /oauth2/**},
 * {@code /login/**}, and static asset files untouched.
 */
@Controller
public class SpaForwardController {

    @GetMapping({"/projects", "/projects/{*path}", "/admin", "/admin/{*path}"})
    public String forwardToIndex() {
        return "forward:/index.html";
    }
}
