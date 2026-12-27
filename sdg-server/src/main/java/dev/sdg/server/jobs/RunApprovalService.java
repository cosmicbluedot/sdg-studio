package dev.sdg.server.jobs;

import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.GenerationJobService;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.api.OpsDtos;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.Permission;
import dev.sdg.server.security.SdgPrincipal;
import dev.sdg.server.security.SecurityRepository;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.RunStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Enforces four-eyes approval checks ({@code APPROVAL_PENDING} -> {@code PENDING} / {@code REJECTED}),
 * atomic conditional state transitions, quota enforcement, and deferred payload decryption.
 */
@Service
public class RunApprovalService {

    private final RunStore runStore;
    private final AuditStore auditStore;
    private final AuthorizationService authz;
    private final SecurityRepository securityRepo;
    private final RunQuotaService quotaService;
    private final GenerationJobService jobService;
    private final RunEventBroadcaster broadcaster;
    private final ServerSecretService secrets;
    private final SdgProperties props;

    public RunApprovalService(
            RunStore runStore,
            AuditStore auditStore,
            AuthorizationService authz,
            SecurityRepository securityRepo,
            RunQuotaService quotaService,
            GenerationJobService jobService,
            RunEventBroadcaster broadcaster,
            ServerSecretService secrets,
            SdgProperties props
    ) {
        this.runStore = runStore;
        this.auditStore = auditStore;
        this.authz = authz;
        this.securityRepo = securityRepo;
        this.quotaService = quotaService;
        this.jobService = jobService;
        this.broadcaster = broadcaster;
        this.secrets = secrets;
        this.props = props;
    }

    public ApiDtos.RunStatusResponse approveRun(String runId, String comment) throws IOException {
        RunRecord record = runStore.findById(runId)
                .orElseThrow(() -> new NoSuchElementException("Run not found: " + runId));
        authz.requirePermission(record.workspace(), Permission.JOB_APPROVE);
        SdgPrincipal caller = authz.currentPrincipal();
        assertDistinctFourEyesApprover(caller, record);

        if (!"APPROVAL_PENDING".equals(record.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Run " + runId + " is not pending approval (current status: " + record.status() + ").");
        }

        DeferredRunPayloadCodec codec = new DeferredRunPayloadCodec(secrets.secretCipher());
        DeferredRunPayloadCodec.DeferredEnvelope env = codec.decode(runId, record.deferredRequestJson());

        Instant approvedAt = Instant.now();
        boolean transitioned = quotaService.approveWithQuotaCheck(record.workspace(), runId, () ->
                runStore.tryTransitionStatus(runId, "APPROVAL_PENDING", "PENDING", r -> {
                    r.setApprovedBy(caller.actorLabel());
                    r.setApprovedAt(approvedAt);
                    if (comment != null && !comment.isBlank()) {
                        String existing = r.approvalReason();
                        r.setApprovalReason((existing != null && !existing.isBlank())
                                ? existing + " | Approved: " + comment.trim()
                                : comment.trim());
                    }
                }));
        if (!transitioned) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Run " + runId + " is no longer pending approval.");
        }

        RunRecord fresh = runStore.findById(runId).orElse(record);
        try {
            auditStore.record(caller.userId(), caller.email(), "RUN_APPROVED", record.workspace(), null,
                    Map.of("runId", runId,
                            "requestedBy", record.requestedByUserId() != null ? record.requestedByUserId() : ""));
            jobService.dispatchApprovedRun(fresh, env, caller);
            return fresh.toResponse();
        } catch (Throwable t) {
            if (!fresh.isTerminal()) {
                fresh.setStatus("FAILED");
                fresh.setFinishedAt(Instant.now());
                String sanitized = JdbcSecurityValidator.sanitizeErrorMessage(t.getMessage());
                fresh.setError(sanitized != null && !sanitized.isBlank()
                        ? sanitized
                        : t.getClass().getSimpleName());
                runStore.persist(fresh);
                broadcaster.complete(fresh);
            }
            throw t;
        }
    }

    public ApiDtos.RunStatusResponse rejectRun(String runId, String reason) {
        RunRecord record = runStore.findById(runId)
                .orElseThrow(() -> new NoSuchElementException("Run not found: " + runId));
        authz.requirePermission(record.workspace(), Permission.JOB_APPROVE);
        SdgPrincipal caller = authz.currentPrincipal();

        if (!"APPROVAL_PENDING".equals(record.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Run " + runId + " is not pending approval (current status: " + record.status() + ").");
        }

        String cleanReason = (reason == null || reason.isBlank())
                ? "Rejected by " + caller.actorLabel()
                : reason.trim();
        Instant now = Instant.now();
        boolean transitioned = runStore.tryTransitionStatus(runId, "APPROVAL_PENDING", "REJECTED", r -> {
            r.setApprovedBy(caller.actorLabel());
            r.setApprovedAt(now);
            r.setRejectionReason(cleanReason);
            r.setFinishedAt(now);
        });
        if (!transitioned) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Run " + runId + " is no longer pending approval.");
        }

        RunRecord updated = runStore.findById(runId).orElse(record);
        auditStore.record(caller.userId(), caller.email(), "RUN_REJECTED", record.workspace(), null,
                Map.of("runId", runId, "reason", cleanReason));
        broadcaster.complete(updated);
        return updated.toResponse();
    }

    public List<OpsDtos.ApprovalPending> listPendingApprovals(String projectFilter) {
        if (projectFilter != null && !projectFilter.isBlank()) {
            String safeWs = WorkspaceService.sanitizeWorkspaceName(projectFilter);
            authz.requirePermission(safeWs, Permission.JOB_APPROVE);
            return runStore.findPendingApprovals(safeWs).stream()
                    .map(RunApprovalService::toPendingDto)
                    .toList();
        }
        return runStore.findPendingApprovals(null).stream()
                .filter(r -> authz.hasPermission(r.workspace(), Permission.JOB_APPROVE))
                .map(RunApprovalService::toPendingDto)
                .toList();
    }

    private void assertDistinctFourEyesApprover(SdgPrincipal caller, RunRecord record) {
        if (caller.authMethod() == SdgPrincipal.AuthMethod.OPEN) {
            if (props.approval().isAllowSelfApprovalInNoneMode()) {
                return;
            }
            if (matchesRequester(caller.userId(), record)
                    || matchesRequester(caller.email(), record)
                    || matchesRequester(caller.actorLabel(), record)
                    || (record.requestedByUserId() == null && "local-admin".equalsIgnoreCase(caller.userId()))) {
                throw new SecurityException(
                        "Four-eyes policy forbids self-approval in open mode. Configure distinct identities or opt in via SDG_APPROVAL_ALLOW_SELF_APPROVAL_IN_NONE_MODE=true.");
            }
            return;
        }

        if (caller.authMethod() == SdgPrincipal.AuthMethod.API_TOKEN) {
            SecurityRepository.ApiTokenRecord token = securityRepo.listApiTokens(null).stream()
                    .filter(t -> t.tokenId().equals(caller.subject()))
                    .findFirst()
                    .orElse(null);
            if (token == null || token.ownerUserId() == null || token.ownerUserId().isBlank()) {
                throw new SecurityException(
                        "Four-eyes policy forbids API token approval without a verified distinct token owner.");
            }
            if (matchesRequester(token.ownerUserId(), record)) {
                throw new SecurityException("Four-eyes policy forbids self-approval by the API token owner.");
            }
            SecurityRepository.UserRecord ownerUser = securityRepo.findUserById(token.ownerUserId()).orElse(null);
            if (ownerUser != null && (matchesRequester(ownerUser.email(), record)
                    || matchesRequester(ownerUser.userId(), record))) {
                throw new SecurityException("Four-eyes policy forbids self-approval by the API token owner.");
            }
        }

        if (matchesRequester(caller.userId(), record)
                || matchesRequester(caller.email(), record)
                || matchesRequester(caller.actorLabel(), record)
                || matchesRequester(caller.subject(), record)) {
            throw new SecurityException(
                    "Four-eyes policy forbids self-approval. Another PROJECT_ADMIN or APP_ADMIN must approve this run.");
        }
    }

    private static boolean matchesRequester(String candidate, RunRecord record) {
        if (candidate == null || candidate.isBlank()) {
            return false;
        }
        String clean = candidate.trim();
        if (record.requestedByUserId() != null && !record.requestedByUserId().isBlank()
                && clean.equalsIgnoreCase(record.requestedByUserId().trim())) {
            return true;
        }
        return record.triggeredBy() != null && !record.triggeredBy().isBlank()
                && clean.equalsIgnoreCase(record.triggeredBy().trim());
    }

    private static OpsDtos.ApprovalPending toPendingDto(RunRecord r) {
        return new OpsDtos.ApprovalPending(
                r.runId(),
                r.workspace(),
                r.status(),
                r.approvalReason(),
                r.requestedByUserId(),
                r.triggeredBy(),
                r.startedAt(),
                r.formats()
        );
    }
}
