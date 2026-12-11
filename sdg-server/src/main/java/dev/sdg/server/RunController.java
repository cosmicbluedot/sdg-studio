package dev.sdg.server;

import dev.sdg.exporters.JdbcRunRollback;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

@RestController
@RequestMapping("/api")
public class RunController {

    private final GenerationJobService jobService;

    public RunController(GenerationJobService jobService) {
        this.jobService = jobService;
    }

    @PostMapping("/workspaces/{name}/generate")
    public ApiDtos.RunStatusResponse startGeneration(
            @PathVariable String name,
            @RequestBody ApiDtos.GenerateRequest req
    ) throws IOException {
        return jobService.startGeneration(name, req);
    }

    @GetMapping("/workspaces/{name}/runs")
    public List<ApiDtos.RunStatusResponse> listWorkspaceRuns(@PathVariable String name) {
        return jobService.listRuns(name);
    }

    @GetMapping("/runs")
    public List<ApiDtos.RunStatusResponse> listRuns(@RequestParam(required = false) String workspace) {
        return jobService.listRuns(workspace);
    }

    @GetMapping("/runs/{runId}")
    public ApiDtos.RunStatusResponse getRun(@PathVariable String runId) {
        return jobService.getRun(runId);
    }

    @GetMapping(value = "/runs/{runId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamRunEvents(@PathVariable String runId) {
        return jobService.subscribe(runId);
    }

    @GetMapping("/runs/{runId}/download-zip")
    public void downloadRunZip(@PathVariable String runId, HttpServletResponse response) throws IOException {
        ApiDtos.RunStatusResponse run = jobService.getRun(runId);
        response.setContentType("application/zip");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"" + run.workspace() + "-" + runId + ".zip\"");
        jobService.streamRunZip(runId, response.getOutputStream());
    }

    @GetMapping("/runs/{runId}/files/**")
    public ResponseEntity<Resource> downloadArtifact(
            @PathVariable String runId,
            jakarta.servlet.http.HttpServletRequest request
    ) {
        String prefix = "/api/runs/" + runId + "/files/";
        String relPath = request.getRequestURI().substring(request.getRequestURI().indexOf(prefix) + prefix.length());
        Path file = jobService.resolveArtifact(runId, relPath);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + file.getFileName() + "\"")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(new FileSystemResource(file));
    }

    @PostMapping("/runs/{runId}/rollback")
    public JdbcRunRollback.RollbackResult rollbackRun(
            @PathVariable String runId,
            @RequestBody ApiDtos.RollbackRequest req
    ) throws Exception {
        return jobService.rollbackRun(runId, req);
    }
}
