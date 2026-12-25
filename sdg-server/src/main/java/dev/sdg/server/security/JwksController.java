package dev.sdg.server.security;

import dev.sdg.core.security.KeyProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.Map;
import java.util.Objects;

/**
 * Public RFC 7517 JSON Web Key Set (JWKS) discovery endpoint at {@code /.well-known/jwks.json}.
 *
 * <p>Annotated with {@link Controller} + {@link ResponseBody} (rather than {@code @RestController})
 * because {@code /.well-known/jwks.json} is a standardized root well-known URI rather than an
 * {@code /api/*} endpoint.</p>
 */
@Controller
public class JwksController {

    public static final String JWKS_PATH = "/.well-known/jwks.json";
    public static final MediaType APPLICATION_JWK_SET_JSON = MediaType.parseMediaType("application/jwk-set+json");

    private final KeyProvider keyProvider;

    public JwksController(KeyProvider keyProvider) {
        this.keyProvider = Objects.requireNonNull(keyProvider, "keyProvider must not be null");
    }

    @GetMapping(
            value = JWKS_PATH,
            produces = {"application/jwk-set+json", MediaType.APPLICATION_JSON_VALUE}
    )
    @ResponseBody
    public ResponseEntity<Map<String, Object>> jwks() {
        return ResponseEntity.ok()
                .contentType(APPLICATION_JWK_SET_JSON)
                .header(HttpHeaders.CACHE_CONTROL, "public, max-age=300")
                .body(Map.of("keys", keyProvider.verificationKeys()));
    }
}
