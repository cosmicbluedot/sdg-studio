package dev.sdg.server.api;

import dev.sdg.server.api.DomainPackDtos.*;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

/**
 * Canonical {@code /api/v1} controller exposing built-in composable domain YAML packs
 * and RBAC-guarded application onto projects.
 */
@RestController
@RequestMapping("/api/v1")
public class DomainPackV1Controller {

    private final DomainPackService service;

    public DomainPackV1Controller(DomainPackService service) {
        this.service = service;
    }

    @GetMapping("/packs")
    public PackCatalogResponse listPacks() {
        return service.listPacks();
    }

    @PostMapping("/projects/{project}/packs/apply")
    public ApplyPackResponse applyPack(
            @PathVariable String project,
            @Valid @RequestBody ApplyPackRequest request
    ) throws IOException {
        return service.applyPack(project, request);
    }
}
