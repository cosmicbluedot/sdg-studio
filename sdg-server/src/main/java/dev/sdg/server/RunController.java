package dev.sdg.server;

import dev.sdg.exporters.JdbcRunRollback;
import dev.sdg.server.storage.ArtifactStore;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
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
            @RequestBody ApiDtos.GenerateRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) throws IOException {
        return jobService.startGeneration(name, req, idempotencyKey);
    }

    @GetMapping("/workspaces/{name}/runs")
    public Object listWorkspaceRuns(
            @PathVariable String name,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit
    ) {
        List<ApiDtos.RunStatusResponse> runs = jobService.listRuns(name);
        return (cursor != null || limit != null) ? CursorPage.slice(runs, cursor, limit) : runs;
    }

    @GetMapping("/runs")
    public Object listRuns(
            @RequestParam(required = false) String workspace,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit
    ) {
        List<ApiDtos.RunStatusResponse> runs = jobService.listRuns(workspace);
        return (cursor != null || limit != null) ? CursorPage.slice(runs, cursor, limit) : runs;
    }

    @GetMapping("/runs/{runId}")
    public ApiDtos.RunStatusResponse getRun(@PathVariable String runId) {
        return jobService.getRun(runId);
    }

    @PostMapping("/runs/{runId}/cancel")
    public ApiDtos.RunStatusResponse cancelRun(@PathVariable String runId) {
        return jobService.cancelRun(runId);
    }

    @GetMapping(value = "/runs/{runId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamRunEvents(
            @PathVariable String runId,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId
    ) {
        return jobService.subscribe(runId, lastEventId);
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
    ) throws IOException {
        String prefix = "/api/runs/" + runId + "/files/";
        String relPath = request.getRequestURI().substring(request.getRequestURI().indexOf(prefix) + prefix.length());
        ArtifactStore.ArtifactStream artifact = jobService.openArtifact(runId, relPath);
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + artifact.filename() + "\"")
                .contentType(MediaType.APPLICATION_OCTET_STREAM);
        if (artifact.contentLength() >= 0) {
            builder.contentLength(artifact.contentLength());
        }
        return builder.body(new InputStreamResource(artifact.inputStream()));
    }

    @PostMapping("/runs/{runId}/rollback")
    public JdbcRunRollback.RollbackResult rollbackRun(
            @PathVariable String runId,
            @RequestBody ApiDtos.RollbackRequest req
    ) throws Exception {
        return jobService.rollbackRun(runId, req);
    }
}
