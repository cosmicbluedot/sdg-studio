package dev.sdg.server.security;

import dev.sdg.core.security.KeyProvider;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.storage.StorageConfiguration;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.ClientRegistrations;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.oidc.IdTokenClaimNames;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.util.matcher.RequestMatcher;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Spring Security 7 configuration supporting three clean enterprise auth modes:
 * <ul>
 *   <li>{@code none}: Open quickstart mode (zero auth friction for standalone local runs &amp; CI tests)</li>
 *   <li>{@code dev}: Offline local role switcher ({@link DevPersonaFilter}) + Scoped API Tokens</li>
 *   <li>{@code oidc}: Production Server-Side BFF ({@code oauth2Login()} + {@code HttpOnly; SameSite=Lax}
 *       session cookie + SPA CSRF) + Bearer JWT ({@code oauth2ResourceServer()}) for external BFF Gateways
 *       + Scoped API Tokens ({@code sdg_pat_...}) for CI/CD</li>
 * </ul>
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    public static final String OIDC_REGISTRATION_ID = "sdg";

    @Bean
    public KeyProvider keyProvider(
            SdgProperties props,
            StorageConfiguration.StorageBackend storageBackend,
            ServerSecretService secrets,
            @Value("${sdg.security.attestation-key-path:}") String attestationKeyPath
    ) {
        SdgProperties.KmsProperties kms = props != null ? props.kms() : SdgProperties.KmsProperties.defaults();
        SdgProperties.SecretProperties sec = props != null ? props.secrets() : null;
        String effectiveAttestationPath = !kms.attestationKeyPath().isBlank()
                ? kms.attestationKeyPath() : (attestationKeyPath != null ? attestationKeyPath : "");
        String vaultAddr = !kms.vault().addr().isBlank() ? kms.vault().addr()
                : (sec != null ? sec.vaultAddr() : "");
        String vaultToken = !kms.vault().token().isBlank() ? kms.vault().token()
                : (sec != null ? sec.vaultToken() : "");
        String vaultNs = !kms.vault().namespace().isBlank() ? kms.vault().namespace()
                : (sec != null ? sec.vaultNamespace() : "");
        String awsRegion = !kms.aws().region().isBlank() ? kms.aws().region()
                : (sec != null ? sec.awsRegion() : "us-east-1");
        String awsAk = !kms.aws().accessKey().isBlank() ? kms.aws().accessKey()
                : (sec != null ? sec.awsAccessKey() : "");
        String awsSk = !kms.aws().secretKey().isBlank() ? kms.aws().secretKey()
                : (sec != null ? sec.awsSecretKey() : "");
        String awsSt = !kms.aws().sessionToken().isBlank() ? kms.aws().sessionToken()
                : (sec != null ? sec.awsSessionToken() : "");
        KeyProviderFactory.KmsConfig kmsConfig = new KeyProviderFactory.KmsConfig(
                kms.provider(),
                effectiveAttestationPath,
                vaultAddr,
                vaultToken,
                vaultNs,
                kms.vault().mount(),
                kms.vault().keyName(),
                awsRegion,
                awsAk,
                awsSk,
                awsSt,
                kms.aws().signingKeyId(),
                kms.aws().dataKeyId(),
                kms.aws().endpoint(),
                props == null || props.isPrivateJdbcHostsAllowed()
        );
        KeyProvider kp = KeyProviderFactory.create(kmsConfig, storageBackend, secrets);
        if (storageBackend != null && storageBackend.auditStore() != null) {
            storageBackend.auditStore().attachKeyProvider(kp);
        }
        return kp;
    }

    /** Backwards-compatible non-bean overload used by unit tests. */
    public KeyProvider keyProvider(
            StorageConfiguration.StorageBackend storageBackend,
            ServerSecretService secrets,
            String attestationKeyPath
    ) {
        KeyProviderFactory.KmsConfig kmsConfig = new KeyProviderFactory.KmsConfig(
                "auto", attestationKeyPath != null ? attestationKeyPath : "",
                "", "", "", "transit", "", "us-east-1", "", "", "", "", "", "", true);
        KeyProvider kp = KeyProviderFactory.create(kmsConfig, storageBackend, secrets);
        if (storageBackend != null && storageBackend.auditStore() != null) {
            storageBackend.auditStore().attachKeyProvider(kp);
        }
        return kp;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            SdgProperties props,
            SecurityRepository securityRepo,
            OidcPrincipalMapper principalMapper
    ) throws Exception {
        SdgProperties.AuthProperties auth = props.auth();

        if (auth.isNone()) {
            log.info("SDG auth mode: NONE (open single-user local mode)");
            configureSpaCsrf(http, true);
            return http
                    .cors(Customizer.withDefaults())
                    .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                    .build();
        }

        ApiTokenAuthenticationFilter apiTokenFilter = new ApiTokenAuthenticationFilter(securityRepo);

        if (auth.isDev()) {
            log.info("SDG auth mode: DEV (local role switcher enabled; NOT for production)");
            DevPersonaFilter devFilter = new DevPersonaFilter(securityRepo);
            configureSpaCsrf(http, true);
            return http
                    .cors(Customizer.withDefaults())
                    .addFilterBefore(apiTokenFilter, UsernamePasswordAuthenticationFilter.class)
                    .addFilterAfter(devFilter, ApiTokenAuthenticationFilter.class)
                    .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                    .build();
        }

        // Production / Keycloak OIDC mode (Server-Side BFF + Bearer JWT + Scoped API Tokens)
        SdgProperties.OidcProperties oidc = auth.oidc();
        if (oidc.issuerUri().isBlank() || oidc.clientId().isBlank()) {
            throw new IllegalStateException(
                    "SDG_AUTH_MODE=oidc requires SDG_OIDC_ISSUER_URI and SDG_OIDC_CLIENT_ID to be set.");
        }

        log.info("SDG auth mode: OIDC (provider='{}', issuer='{}', backchannel='{}')",
                oidc.providerName(), oidc.issuerUri(), oidc.effectiveBackchannelUri());

        ClientRegistration registration = buildClientRegistration(oidc);
        ClientRegistrationRepository clientRegistrationRepo = new InMemoryClientRegistrationRepository(registration);
        String endSessionEndpoint = resolveEndSessionEndpoint(registration, oidc);
        JwtDecoder jwtDecoder = buildJwtDecoder(oidc);
        OidcUserService oidcUserService = new OidcUserService();

        configureSpaCsrf(http, false);
        http
                .cors(Customizer.withDefaults())
                .addFilterBefore(apiTokenFilter, UsernamePasswordAuthenticationFilter.class)
                .authorizeHttpRequests(a -> a
                        .requestMatchers(
                                "/", "/index.html", "/assets/**", "/favicon.ico", "/*.svg", "/*.png",
                                "/projects", "/projects/**", "/admin", "/admin/**",
                                "/actuator/health", "/actuator/health/**",
                                "/.well-known/jwks.json",
                                "/api/v1/openapi.json", "/api/v1/docs",
                                "/api/auth/me", "/api/auth/logout",
                                "/oauth2/**", "/login/**"
                        ).permitAll()
                        .requestMatchers("/actuator/prometheus", "/actuator/metrics", "/actuator/metrics/**").hasRole("APP_ADMIN")
                        .requestMatchers("/actuator/**").authenticated()
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().permitAll()
                )
                .oauth2Login(oauth2 -> oauth2
                        .clientRegistrationRepository(clientRegistrationRepo)
                        .userInfoEndpoint(u -> u.oidcUserService(oidcUserService))
                        .successHandler((request, response, authentication) -> {
                            if (authentication.getPrincipal() instanceof OidcUser oidcUser) {
                                Map<String, Object> mergedClaims = new LinkedHashMap<>(oidcUser.getClaims());
                                var userInfo = oidcUser.getUserInfo();
                                if (userInfo != null) {
                                    mergedClaims.putAll(userInfo.getClaims());
                                }
                                SdgPrincipal sdgPrincipal = principalMapper.mapClaims(
                                        mergedClaims, SdgPrincipal.AuthMethod.OIDC_SESSION);
                                SecurityContextHolder.getContext()
                                        .setAuthentication(new SdgPrincipalAuthenticationToken(sdgPrincipal));
                                var session = request.getSession(true);
                                session.setAttribute("SPRING_SECURITY_CONTEXT",
                                        SecurityContextHolder.getContext());
                                if (oidcUser.getIdToken() != null) {
                                    session.setAttribute("SDG_OIDC_ID_TOKEN", oidcUser.getIdToken().getTokenValue());
                                }
                            }
                            response.sendRedirect("/");
                        })
                )
                .oauth2ResourceServer(rs -> rs
                        .jwt(jwt -> jwt
                                .decoder(jwtDecoder)
                                .jwtAuthenticationConverter(jwtToSdgAuthConverter(principalMapper))
                        )
                )
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((req, res, _) -> {
                            res.setStatus(HttpStatus.UNAUTHORIZED.value());
                            res.setContentType(MediaType.APPLICATION_JSON_VALUE);
                            res.setCharacterEncoding(StandardCharsets.UTF_8.name());
                            res.getWriter().write(
                                    "{\"status\":401,\"error\":\"Unauthorized\",\"message\":\"Sign in required\",\"loginUrl\":\"/oauth2/authorization/"
                                            + OIDC_REGISTRATION_ID + "\"}");
                        })
                )
                .logout(logout -> logout
                        .logoutUrl("/api/auth/logout")
                        .addLogoutHandler((req, _, _) -> {
                            var session = req.getSession(false);
                            if (session != null) {
                                Object idTok = session.getAttribute("SDG_OIDC_ID_TOKEN");
                                if (idTok instanceof String s && !s.isBlank()) {
                                    req.setAttribute("SDG_LOGOUT_ID_TOKEN", s);
                                }
                            }
                        })
                        .invalidateHttpSession(true)
                        .deleteCookies("JSESSIONID", "XSRF-TOKEN")
                        .logoutSuccessHandler((req, res, _) -> {
                            res.setStatus(HttpStatus.OK.value());
                            res.setContentType(MediaType.APPLICATION_JSON_VALUE);
                            res.setCharacterEncoding(StandardCharsets.UTF_8.name());
                            String endUrl = buildEndSessionRedirect(
                                    endSessionEndpoint,
                                    oidc.clientId(),
                                    (String) req.getAttribute("SDG_LOGOUT_ID_TOKEN"),
                                    resolveBaseUrl(req)
                            );
                            Map<String, Object> body = new LinkedHashMap<>();
                            body.put("loggedOut", true);
                            if (endUrl != null) {
                                body.put("endSessionUrl", endUrl);
                            }
                            JSON_MAPPER.writeValue(res.getOutputStream(), body);
                        })
                );

        return http.build();
    }

    /**
     * Configures SPA Cookie CSRF protection across all auth modes.
     * Stateless API calls carrying {@code X-SDG-API-Key} or {@code Authorization: Bearer ...} bypass CSRF;
     * in local-only {@code none}/{@code dev} modes, requests carrying no browser {@code Cookie} header
     * (CLI, curl, SDKs) also bypass CSRF because CSRF only applies to cookie-authenticated browser requests.
     */
    private static void configureSpaCsrf(HttpSecurity http, boolean allowCookieLessLocalRequests) throws Exception {
        RequestMatcher statelessMatcher = (HttpServletRequest req) -> {
            String apiKey = req.getHeader(ApiTokenAuthenticationFilter.API_KEY_HEADER);
            if (apiKey != null && !apiKey.isBlank()) return true;
            String authHdr = req.getHeader(HttpHeaders.AUTHORIZATION);
            if (authHdr != null && authHdr.startsWith("Bearer ")) return true;
            if (allowCookieLessLocalRequests) {
                String cookieHdr = req.getHeader(HttpHeaders.COOKIE);
                boolean hasCookies = (cookieHdr != null && !cookieHdr.isBlank())
                        || (req.getCookies() != null && req.getCookies().length > 0);
                return !hasCookies;
            }
            return false;
        };

        CookieCsrfTokenRepository csrfRepo = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrfRepo.setCookiePath("/");
        CsrfTokenRequestAttributeHandler csrfHandler = new CsrfTokenRequestAttributeHandler();
        csrfHandler.setCsrfRequestAttributeName(null);

        http.csrf(csrf -> csrf
                .csrfTokenRepository(csrfRepo)
                .csrfTokenRequestHandler(csrfHandler)
                .ignoringRequestMatchers(statelessMatcher)
        );
    }

    private static String resolveEndSessionEndpoint(
            ClientRegistration reg,
            SdgProperties.OidcProperties oidc
    ) {
        Object meta = reg.getProviderDetails().getConfigurationMetadata().get("end_session_endpoint");
        if (meta instanceof String s && !s.isBlank()) {
            return s;
        }
        if (!oidc.issuerUri().isBlank()) {
            return oidc.issuerUri() + "/protocol/openid-connect/logout";
        }
        return null;
    }

    private static String buildEndSessionRedirect(
            String endSessionEndpoint,
            String clientId,
            String idTokenHint,
            String baseUrl
    ) {
        if (endSessionEndpoint == null || endSessionEndpoint.isBlank()) return null;
        StringBuilder sb = new StringBuilder(endSessionEndpoint);
        sb.append(endSessionEndpoint.contains("?") ? "&" : "?");
        sb.append("post_logout_redirect_uri=")
                .append(java.net.URLEncoder.encode(baseUrl + "/", StandardCharsets.UTF_8));
        if (clientId != null && !clientId.isBlank()) {
            sb.append("&client_id=").append(java.net.URLEncoder.encode(clientId, StandardCharsets.UTF_8));
        }
        if (idTokenHint != null && !idTokenHint.isBlank()) {
            sb.append("&id_token_hint=").append(java.net.URLEncoder.encode(idTokenHint, StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    private static String resolveBaseUrl(HttpServletRequest req) {
        String proto = req.getHeader("X-Forwarded-Proto");
        String host = req.getHeader("X-Forwarded-Host");
        if (proto != null && host != null) {
            String safeProto = proto.trim().toLowerCase(java.util.Locale.ROOT);
            String safeHost = host.trim();
            if (("http".equals(safeProto) || "https".equals(safeProto))
                    && safeHost.matches("[A-Za-z0-9._:\\[\\]-]{1,253}")) {
                return safeProto + "://" + safeHost;
            }
        }
        String scheme = "https".equalsIgnoreCase(req.getScheme()) ? "https" : "http";
        String server = req.getServerName();
        int port = req.getServerPort();
        boolean defaultPort = ("http".equals(scheme) && port == 80)
                || ("https".equals(scheme) && port == 443);
        return defaultPort ? scheme + "://" + server : scheme + "://" + server + ":" + port;
    }

    private static Converter<Jwt, AbstractAuthenticationToken> jwtToSdgAuthConverter(
            OidcPrincipalMapper mapper
    ) {
        return jwt -> {
            SdgPrincipal principal = mapper.mapClaims(jwt.getClaims(), SdgPrincipal.AuthMethod.BEARER_JWT);
            return new SdgPrincipalAuthenticationToken(principal);
        };
    }

    private static ClientRegistration buildClientRegistration(SdgProperties.OidcProperties oidc) {
        if (oidc.backchannelUri().isBlank()) {
            // Standard cloud OIDC discovery (Microsoft Entra ID, Okta, Google, public Keycloak)
            return ClientRegistrations.fromIssuerLocation(oidc.issuerUri())
                    .registrationId(OIDC_REGISTRATION_ID)
                    .clientId(oidc.clientId())
                    .clientSecret(oidc.clientSecret())
                    .clientName(oidc.providerName())
                    .scope("openid", "profile", "email")
                    .build();
        }

        // Split browser-vs-container backchannel URIs (e.g. browser -> localhost:8180, server -> sdg-keycloak:8080)
        String pub = oidc.issuerUri();
        String back = oidc.effectiveBackchannelUri();
        return ClientRegistration.withRegistrationId(OIDC_REGISTRATION_ID)
                .clientName(oidc.providerName())
                .clientId(oidc.clientId())
                .clientSecret(oidc.clientSecret())
                .clientAuthenticationMethod(
                        oidc.clientSecret().isBlank()
                                ? ClientAuthenticationMethod.NONE
                                : ClientAuthenticationMethod.CLIENT_SECRET_BASIC
                )
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                .scope("openid", "profile", "email")
                .issuerUri(pub)
                .authorizationUri(pub + "/protocol/openid-connect/auth")
                .tokenUri(back + "/protocol/openid-connect/token")
                .userInfoUri(back + "/protocol/openid-connect/userinfo")
                .jwkSetUri(back + "/protocol/openid-connect/certs")
                .userNameAttributeName(IdTokenClaimNames.SUB)
                .build();
    }

    private static JwtDecoder buildJwtDecoder(SdgProperties.OidcProperties oidc) {
        String jwkUri = oidc.backchannelUri().isBlank()
                ? null
                : oidc.effectiveBackchannelUri() + "/protocol/openid-connect/certs";
        NimbusJwtDecoder decoder = jwkUri != null
                ? NimbusJwtDecoder.withJwkSetUri(jwkUri).build()
                : NimbusJwtDecoder.withIssuerLocation(oidc.issuerUri()).build();
        OAuth2TokenValidator<Jwt> validator = JwtValidators.createDefaultWithIssuer(oidc.issuerUri());
        decoder.setJwtValidator(validator);
        return decoder;
    }
}
