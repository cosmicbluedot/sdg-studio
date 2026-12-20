package dev.sdg.server.security;

import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.security.SecurityDtos.AuthMeResponse;
import dev.sdg.server.security.SecurityDtos.CreateApiTokenRequest;
import dev.sdg.server.security.SecurityDtos.DevSwitchRequest;
import dev.sdg.server.security.SecurityDtos.UserInfo;
import dev.sdg.server.storage.AuditStore;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * REST endpoints for authentication session identity ({@code /api/auth/me}),
 * Dev Role Switcher ({@code /api/auth/dev-switch}), and personal/scoped CI/CD API tokens
 * ({@code /api/tokens}).
 */
@RestController
@RequestMapping("/api")
public class AuthSessionController {

    private final SdgProperties props;
    private final SecurityRepository securityRepo;
    private final AuthorizationService authz;
    private final AuditStore auditStore;

    public AuthSessionController(
            SdgProperties props,
            SecurityRepository securityRepo,
            AuthorizationService authz,
            AuditStore auditStore
    ) {
        this.props = props;
        this.securityRepo = securityRepo;
        this.authz = authz;
        this.auditStore = auditStore;
    }

    @GetMapping("/auth/me")
    public AuthMeResponse me() {
        SdgProperties.AuthProperties auth = props.auth();
        Optional<SdgPrincipal> principalOpt = authz.currentPrincipalOptional();

        UserInfo userInfo = principalOpt.map(this::toUserInfo).orElse(null);

        String loginUrl = auth.isOidc() ? "/oauth2/authorization/" + SecurityConfig.OIDC_REGISTRATION_ID : null;
        String logoutUrl = auth.isOidc() ? "/api/auth/logout" : null;
        List<DevPersonas.DevPersona> personas = auth.isDev() ? DevPersonas.ALL : List.of();

        return new AuthMeResponse(
                userInfo != null,
                auth.mode(),
                props.appName(),
                auth.oidc().providerName(),
                loginUrl,
                logoutUrl,
                userInfo,
                personas
        );
    }

    @PostMapping("/auth/dev-switch")
    public AuthMeResponse switchDevPersona(
            @RequestBody DevSwitchRequest req,
            HttpServletRequest httpRequest,
            HttpServletResponse response
    ) {
        if (!props.auth().isDev()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Dev role switcher is only available when SDG_AUTH_MODE=dev.");
        }
        DevPersonas.DevPersona persona = DevPersonas.find(req.persona())
                .orElseThrow(() -> new IllegalArgumentException("Unknown dev persona: " + req.persona()));

        Cookie cookie = new Cookie(DevPersonaFilter.COOKIE_NAME, persona.email());
        cookie.setPath("/");
        cookie.setHttpOnly(true);
        cookie.setSecure(httpRequest.isSecure());
        cookie.setMaxAge(60 * 60 * 24 * 7);
        response.addCookie(cookie);

        SecurityRepository.UserRecord provisioned = securityRepo.upsertUserOnLogin(
                "dev-switcher", persona.id(), persona.email(), persona.displayName(), persona.appAdmin()
        );
        SdgPrincipal principal = new SdgPrincipal(
                provisioned.userId(), provisioned.issuer(), provisioned.subject(),
                provisioned.email(), provisioned.displayName(), provisioned.appAdmin(),
                persona.groups(), SdgPrincipal.AuthMethod.DEV_SWITCHER, null, null
        );

        return new AuthMeResponse(
                true,
                props.auth().mode(),
                props.appName(),
                props.auth().oidc().providerName(),
                null,
                null,
                toUserInfo(principal),
                DevPersonas.ALL
        );
    }

    @GetMapping("/tokens")
    public List<SecurityRepository.ApiTokenRecord> listApiTokens() {
        SdgPrincipal caller = authz.currentPrincipal();
        if (props.auth().isNone() || caller.appAdmin()) {
            return securityRepo.listApiTokens(null);
        }
        return securityRepo.listApiTokens(caller.userId());
    }

    @PostMapping("/tokens")
    public SecurityRepository.CreatedApiToken createApiToken(@RequestBody CreateApiTokenRequest req) {
        SdgPrincipal caller = authz.currentPrincipal();
        if (!props.auth().isNone() && !authz.canManageApiTokens(caller)) {
            throw new SecurityException("Viewer accounts cannot mint CI/CD API tokens.");
        }
        if (req.tokenName() == null || req.tokenName().isBlank()) {
            throw new IllegalArgumentException("tokenName is required");
        }
        ProjectRole requestedRole = req.role() != null ? req.role() : ProjectRole.RUNNER;
        String scope = (req.projectScope() != null && !req.projectScope().isBlank())
                ? WorkspaceService.sanitizeWorkspaceName(req.projectScope())
                : null;

        if (!props.auth().isNone() && !caller.appAdmin()) {
            if (scope == null) {
                throw new SecurityException("Only APP_ADMIN can create global (all-project) API tokens.");
            }
            ProjectRole myRole = authz.effectiveRole(caller, scope)
                    .orElseThrow(() -> new SecurityException("Access denied on project '" + scope + "'."));
            if (requestedRole.ordinal() > myRole.ordinal()) {
                throw new SecurityException("Cannot grant role " + requestedRole + " above your role " + myRole + ".");
            }
        }

        Instant expiresAt = (req.expiresInDays() != null && req.expiresInDays() > 0)
                ? Instant.now().plus(Math.min(req.expiresInDays(), 365), ChronoUnit.DAYS)
                : Instant.now().plus(90, ChronoUnit.DAYS);

        SecurityRepository.CreatedApiToken created = securityRepo.createApiToken(
                req.tokenName().trim(), caller.userId(), scope, requestedRole, expiresAt
        );
        auditStore.record(
                caller.userId(), caller.email(), "API_TOKEN_CREATED", scope, null,
                Map.of("tokenId", created.token().tokenId(),
                        "tokenName", created.token().tokenName(),
                        "role", created.token().role().name())
        );
        return created;
    }

    @DeleteMapping("/tokens/{tokenId}")
    public void revokeApiToken(@PathVariable String tokenId) {
        SdgPrincipal caller = authz.currentPrincipal();
        if (!props.auth().isNone() && !caller.appAdmin()) {
            boolean owns = securityRepo.listApiTokens(caller.userId()).stream()
                    .anyMatch(t -> t.tokenId().equals(tokenId));
            if (!owns) {
                throw new SecurityException("Access denied: you can only revoke your own API tokens.");
            }
        }
        securityRepo.revokeApiToken(tokenId);
        auditStore.record(
                caller.userId(), caller.email(), "API_TOKEN_REVOKED", null, null,
                Map.of("tokenId", tokenId)
        );
    }

    private UserInfo toUserInfo(SdgPrincipal p) {
        boolean canCreate = authz.canCreateProject(p);
        boolean canAdminPortal = authz.canAccessAdminPortal(p);
        boolean canTokens = authz.canManageApiTokens(p);
        boolean openOrAppAdmin = props.auth().isNone() || p.appAdmin();

        Set<String> effectiveGroups = new LinkedHashSet<>(p.groups());
        effectiveGroups.addAll(securityRepo.findTeamsForEmail(p.email()));

        List<String> globalPerms = new ArrayList<>();
        if (canCreate) globalPerms.add("PROJECT_CREATE");
        if (canAdminPortal) globalPerms.add("ADMIN_PORTAL_ACCESS");
        if (canTokens) globalPerms.add("API_TOKEN_MANAGE");
        if (openOrAppAdmin) {
            globalPerms.add("DRIVER_UPLOAD");
            globalPerms.add("USERS_MANAGE");
            globalPerms.add("GLOBAL_AUDIT_READ");
        }
        return new UserInfo(
                p.userId(),
                p.email(),
                p.displayName(),
                p.appAdmin(),
                Set.copyOf(effectiveGroups),
                p.authMethod().name(),
                canCreate,
                canAdminPortal,
                canTokens,
                List.copyOf(globalPerms)
        );
    }
}
