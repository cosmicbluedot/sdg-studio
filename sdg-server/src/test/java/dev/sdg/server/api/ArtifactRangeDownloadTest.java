package dev.sdg.server.api;

import dev.sdg.server.GenerationJobService;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.storage.ArtifactStore;
import dev.sdg.server.storage.FilesystemArtifactStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.servlet.HandlerMapping;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.NoSuchElementException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ArtifactRangeDownloadTest {

    @TempDir
    Path tempDir;

    @Test
    void handlesHeadSingleRangesIfRangeAnd416EdgeCases() throws Exception {
        byte[] content = "0123456789ABCDEF".getBytes(StandardCharsets.UTF_8);
        GenerationJobService jobs = mock(GenerationJobService.class);
        when(jobs.statArtifact("run-1", "sub/data.parquet"))
                .thenReturn(new ArtifactStore.ArtifactMetadata("data.parquet", content.length));
        when(jobs.openArtifact("run-1", "sub/data.parquet"))
                .thenAnswer(_ -> new ArtifactStore.ArtifactStream(
                        "data.parquet", content.length, content.length, new ByteArrayInputStream(content)));
        when(jobs.openArtifactRange(eq("run-1"), eq("sub/data.parquet"), anyLong(), anyLong()))
                .thenAnswer(inv -> {
                    long start = inv.getArgument(2, Long.class);
                    long end = inv.getArgument(3, Long.class);
                    int len = (int) (end - start + 1L);
                    byte[] slice = new byte[len];
                    System.arraycopy(content, (int) start, slice, 0, len);
                    return new ArtifactStore.ArtifactStream(
                            "data.parquet", len, content.length, new ByteArrayInputStream(slice));
                });

        // HEAD returns 200 OK, Accept-Ranges, relPath-scoped ETag, Content-Length, null body
        ResponseEntity<Resource> headRes = ProjectArtifactDownloadHelper.downloadArtifact(
                jobs, "run-1", null, fileReq("HEAD", "run-1", "sub/data.parquet"));
        assertThat(headRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(headRes.getHeaders().getFirst(HttpHeaders.ACCEPT_RANGES)).isEqualTo("bytes");
        assertThat(headRes.getHeaders().getContentLength()).isEqualTo(content.length);
        assertThat(headRes.getBody()).isNull();
        String expectedEtag = ProjectArtifactDownloadHelper.buildArtifactEtag("run-1", "sub/data.parquet", content.length);
        assertThat(headRes.getHeaders().getFirst(HttpHeaders.ETAG)).isEqualTo(expectedEtag);
        assertThat(expectedEtag).isNotEqualTo(
                ProjectArtifactDownloadHelper.buildArtifactEtag("run-1", "other/data.parquet", content.length));

        // Explicit start-end single byte range -> 206 Partial Content
        MockHttpServletRequest rangeReq = fileReq("GET", "run-1", "sub/data.parquet");
        rangeReq.addHeader(HttpHeaders.RANGE, "bytes=2-5");
        rangeReq.addHeader(HttpHeaders.IF_RANGE, expectedEtag);
        ResponseEntity<Resource> partRes = ProjectArtifactDownloadHelper.downloadArtifact(jobs, "run-1", null, rangeReq);
        assertThat(partRes.getStatusCode()).isEqualTo(HttpStatus.PARTIAL_CONTENT);
        assertThat(partRes.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes 2-5/16");
        assertThat(partRes.getHeaders().getContentLength()).isEqualTo(4L);
        assertThat(partRes.getBody().getInputStream().readAllBytes()).isEqualTo("2345".getBytes(StandardCharsets.UTF_8));

        // Suffix range bytes=-4 -> last 4 bytes (12-15)
        MockHttpServletRequest suffixReq = fileReq("GET", "run-1", "sub/data.parquet");
        suffixReq.addHeader(HttpHeaders.RANGE, "bytes=-4");
        ResponseEntity<Resource> suffixRes = ProjectArtifactDownloadHelper.downloadArtifact(jobs, "run-1", null, suffixReq);
        assertThat(suffixRes.getStatusCode()).isEqualTo(HttpStatus.PARTIAL_CONTENT);
        assertThat(suffixRes.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes 12-15/16");
        assertThat(suffixRes.getBody().getInputStream().readAllBytes()).isEqualTo("CDEF".getBytes(StandardCharsets.UTF_8));

        // Open-ended range past EOF clamps end to totalLength - 1 -> bytes=10- -> 10-15/16
        MockHttpServletRequest openReq = fileReq("GET", "run-1", "sub/data.parquet");
        openReq.addHeader(HttpHeaders.RANGE, "bytes=10-");
        ResponseEntity<Resource> openRes = ProjectArtifactDownloadHelper.downloadArtifact(jobs, "run-1", null, openReq);
        assertThat(openRes.getStatusCode()).isEqualTo(HttpStatus.PARTIAL_CONTENT);
        assertThat(openRes.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes 10-15/16");
        assertThat(openRes.getBody().getInputStream().readAllBytes()).isEqualTo("ABCDEF".getBytes(StandardCharsets.UTF_8));

        // Weak or mismatched If-Range falls back to 200 OK full stream
        MockHttpServletRequest weakIfRange = fileReq("GET", "run-1", "sub/data.parquet");
        weakIfRange.addHeader(HttpHeaders.RANGE, "bytes=0-3");
        weakIfRange.addHeader(HttpHeaders.IF_RANGE, "W/" + expectedEtag);
        ResponseEntity<Resource> weakRes = ProjectArtifactDownloadHelper.downloadArtifact(jobs, "run-1", null, weakIfRange);
        assertThat(weakRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(weakRes.getBody().getInputStream().readAllBytes()).isEqualTo(content);

        // Multi-range, invalid unit, out-of-bounds, and Long overflow -> 416 Range Not Satisfiable
        for (String invalidRange : List.of(
                "bytes=0-1,2-3",
                "items=0-5",
                "bytes=16-20",
                "bytes=5-2",
                "bytes=-0",
                "bytes=99999999999999999999999-1"
        )) {
            MockHttpServletRequest badRange = fileReq("GET", "run-1", "sub/data.parquet");
            badRange.addHeader(HttpHeaders.RANGE, invalidRange);
            ResponseEntity<Resource> badRes = ProjectArtifactDownloadHelper.downloadArtifact(jobs, "run-1", null, badRange);
            assertThat(badRes.getStatusCode()).isEqualTo(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE);
            assertThat(badRes.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes */16");
        }

        // totalLength == 0 -> 416 bytes */0
        when(jobs.statArtifact("run-empty", "empty.bin"))
                .thenReturn(new ArtifactStore.ArtifactMetadata("empty.bin", 0L));
        MockHttpServletRequest emptyRange = fileReq("GET", "run-empty", "empty.bin");
        emptyRange.addHeader(HttpHeaders.RANGE, "bytes=0-0");
        ResponseEntity<Resource> emptyRes = ProjectArtifactDownloadHelper.downloadArtifact(jobs, "run-empty", null, emptyRange);
        assertThat(emptyRes.getStatusCode()).isEqualTo(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE);
        assertThat(emptyRes.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes */0");

        // Unknown totalLength (< 0) falls back to 200 OK full download
        when(jobs.statArtifact("run-unknown", "stream.bin"))
                .thenReturn(new ArtifactStore.ArtifactMetadata("stream.bin", -1L));
        when(jobs.openArtifact("run-unknown", "stream.bin"))
                .thenReturn(new ArtifactStore.ArtifactStream("stream.bin", -1L, -1L, new ByteArrayInputStream(content)));
        MockHttpServletRequest unknownReq = fileReq("GET", "run-unknown", "stream.bin");
        unknownReq.addHeader(HttpHeaders.RANGE, "bytes=0-3");
        ResponseEntity<Resource> unknownRes = ProjectArtifactDownloadHelper.downloadArtifact(jobs, "run-unknown", null, unknownReq);
        assertThat(unknownRes.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void rejectsPathTraversalBackslashesNullBytesAndSymlinkEscapes() throws Exception {
        for (String unsafe : List.of("../secret.sql", "sub/../secret.sql", "%2e%2e/secret.sql", "a\\b.sql", "bad%00.sql")) {
            MockHttpServletRequest bad = new MockHttpServletRequest("GET", "/api/v1/runs/run-1/files/" + unsafe);
            bad.setAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE, "/api/v1/runs/run-1/files/" + unsafe);
            bad.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/v1/runs/{runId}/files/**");
            assertThatThrownBy(() -> ProjectArtifactDownloadHelper.extractRelativePath("run-1", bad))
                    .isInstanceOf(NoSuchElementException.class);
        }

        // Verify dot-segments inside real filenames with AntPathMatcher PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE still work
        MockHttpServletRequest valid = fileReq("GET", "run-1", "tables/public.orders.parquet");
        assertThat(ProjectArtifactDownloadHelper.extractRelativePath("run-1", valid))
                .isEqualTo("tables/public.orders.parquet");

        // FilesystemArtifactStore rejects symlinks escaping runOutputDir
        SdgProperties props = new SdgProperties(
                null, tempDir.resolve("ws").toString(), tempDir.resolve("drv").toString(),
                tempDir.resolve("out").toString(), tempDir.resolve("runs").toString(),
                null, true, false, false, true, List.of(), 4, 120, "filesystem",
                null, new SdgProperties.AuthProperties("none", null), null);
        FilesystemArtifactStore store = new FilesystemArtifactStore(props);
        Path runDir = store.allocateOutputDir("demo", "run-1");
        Path outside = tempDir.resolve("outside-secret.txt");
        Files.writeString(outside, "top-secret");
        Path link = runDir.resolve("leak.txt");
        Files.createSymbolicLink(link, outside);

        assertThatThrownBy(() -> store.resolveArtifact(runDir, "leak.txt"))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> store.resolveArtifact(runDir, "../outside-secret.txt"))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> store.resolveArtifact(runDir, "sub\\file.txt"))
                .isInstanceOf(NoSuchElementException.class);
    }

    private static MockHttpServletRequest fileReq(String method, String runId, String relPath) {
        String uri = "/api/v1/runs/" + runId + "/files/" + relPath;
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        req.setAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE, uri);
        req.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/v1/runs/{runId}/files/**");
        // Verify AntPathMatcher pattern matches cleanly just as Spring MVC dispatches
        assertThat(new AntPathMatcher().match("/api/v1/runs/{runId}/files/**", uri)).isTrue();
        return req;
    }
}
