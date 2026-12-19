package dev.sdg.server.vending;

import dev.sdg.server.CursorPage;
import dev.sdg.server.vending.VendingModels.*;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * REST endpoints for the Phase 4 Test Data Vending API &amp; TTL-leased checkout pools.
 * Authenticated via existing Scoped API Tokens ({@code X-SDG-API-Key} / {@code Bearer sdg_pat_...}),
 * Bearer JWT, or OIDC session cookie under {@code /api/**}.
 */
@RestController
@RequestMapping("/api/v1/vend/{workspace}")
public class VendingController {

    private final VendingService vendingService;

    public VendingController(VendingService vendingService) {
        this.vendingService = vendingService;
    }

    @PostMapping
    public VendResponse vendStateless(
            @PathVariable String workspace,
            @RequestBody(required = false) VendRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) throws IOException {
        return vendingService.vendStateless(workspace, request, idempotencyKey);
    }

    @GetMapping("/scenarios")
    public List<ScenarioSummary> listScenarios(@PathVariable String workspace) {
        return vendingService.listScenarios(workspace);
    }

    @PostMapping("/scenarios")
    public ScenarioSummary createScenario(
            @PathVariable String workspace,
            @RequestBody SaveScenarioRequest request
    ) throws IOException {
        return vendingService.createScenario(workspace, request);
    }

    @PutMapping("/scenarios/{slug}")
    public ScenarioSummary updateScenario(
            @PathVariable String workspace,
            @PathVariable String slug,
            @RequestBody SaveScenarioRequest request
    ) {
        return vendingService.updateScenario(workspace, slug, request);
    }

    @DeleteMapping("/scenarios/{slug}")
    public void deleteScenario(@PathVariable String workspace, @PathVariable String slug) {
        vendingService.deleteScenario(workspace, slug);
    }

    @PostMapping("/scenarios/{slug}/refill")
    public RefillResponse refillPool(
            @PathVariable String workspace,
            @PathVariable String slug,
            @RequestBody(required = false) RefillRequest request
    ) throws IOException {
        return vendingService.refillPool(workspace, slug, request != null ? request.count() : null);
    }

    @PostMapping("/scenarios/{slug}/checkout")
    public CheckoutResponse checkout(
            @PathVariable String workspace,
            @PathVariable String slug,
            @RequestBody(required = false) CheckoutRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) throws Exception {
        return vendingService.checkout(workspace, slug, request, idempotencyKey);
    }

    @GetMapping("/leases")
    public Object listLeases(
            @PathVariable String workspace,
            @RequestParam(required = false) String scenario,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Boolean paged
    ) {
        if (cursor != null || Boolean.TRUE.equals(paged)) {
            List<LeaseView> all = vendingService.listLeases(workspace, scenario, CursorPage.MAX_LIMIT);
            return CursorPage.slice(all, cursor, limit);
        }
        return vendingService.listLeases(workspace, scenario, limit);
    }

    @PostMapping("/leases/{leaseId}/renew")
    public LeaseView renewLease(
            @PathVariable String workspace,
            @PathVariable String leaseId,
            @RequestBody(required = false) RenewRequest request
    ) {
        return vendingService.renewLease(workspace, leaseId, request != null ? request.ttlSeconds() : null);
    }

    @PostMapping("/leases/{leaseId}/release")
    public ReleaseResponse releaseLease(
            @PathVariable String workspace,
            @PathVariable String leaseId,
            @RequestBody(required = false) ReleaseRequest request
    ) throws Exception {
        return vendingService.releaseLease(workspace, leaseId, request);
    }

    @GetMapping("/openapi.json")
    public Map<String, Object> openApiSpec(@PathVariable String workspace) {
        return vendingService.buildOpenApiSpec(workspace);
    }
}
