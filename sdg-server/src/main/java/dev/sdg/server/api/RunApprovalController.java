package dev.sdg.server.api;

import dev.sdg.server.ApiDtos;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.jobs.RunApprovalService;
import dev.sdg.server.jobs.RunQuotaService;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.Permission;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;

/**
 * REST endpoints for four-eyes run approvals ({@code /api/v1/runs/{runId}/approve|reject},
 * {@code /api/v1/approvals/pending}) and per-project concurrency quotas.
 */
@RestController
@RequestMapping("/api/v1")
public class RunApprovalController {

    private final RunApprovalService approvalService;
    private final RunQuotaService quotaService;
    private final AuthorizationService authz;

    public RunApprovalController(
            RunApprovalService approvalService,
            RunQuotaService quotaService,
            AuthorizationService authz
    ) {
        this.approvalService = approvalService;
        this.quotaService = quotaService;
        this.authz = authz;
    }

    @PostMapping("/runs/{runId}/approve")
    public ApiDtos.RunStatusResponse approveRun(
            @PathVariable String runId,
            @RequestBody(required = false) OpsDtos.ApproveRunRequest req
    ) throws IOException {
        return approvalService.approveRun(runId, req != null ? req.comment() : null);
    }

    @PostMapping("/runs/{runId}/reject")
    public ApiDtos.RunStatusResponse rejectRun(
            @PathVariable String runId,
            @RequestBody(required = false) OpsDtos.RejectRunRequest req
    ) {
        return approvalService.rejectRun(runId, req != null ? req.reason() : null);
    }

    @GetMapping("/approvals/pending")
    public List<OpsDtos.ApprovalPending> listPendingApprovals(
            @RequestParam(required = false) String project
    ) {
        return approvalService.listPendingApprovals(project);
    }

    @GetMapping("/projects/{project}/quotas")
    public OpsDtos.ConcurrencyQuotaStatus getProjectQuotas(@PathVariable String project) {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(project);
        authz.requirePermission(safeWs, Permission.RUN_READ);
        return quotaService.getProjectStatus(safeWs);
    }
}
