package dev.sdg.server.jobs;

import dev.sdg.server.ApiDtos;
import dev.sdg.server.storage.RunRecord;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Manages live Server-Sent Event (SSE) subscriptions for running jobs, cleanly decoupled from
 * run persistence and execution orchestration.
 */
@Component
public class RunEventBroadcaster {

    private static final long SSE_TIMEOUT_MS = 300_000L;
    private final Map<String, CopyOnWriteArrayList<SseEmitter>> emittersByRun = new ConcurrentHashMap<>();

    public SseEmitter subscribe(RunRecord record) {
        String runId = record.runId();
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        CopyOnWriteArrayList<SseEmitter> list = emittersByRun.computeIfAbsent(runId, _ -> new CopyOnWriteArrayList<>());
        list.add(emitter);

        Runnable cleanup = () -> removeEmitter(runId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(_ -> cleanup.run());

        try {
            emitter.send(SseEmitter.event().name("status").data(record.toResponse()));
            if (record.isTerminal()) {
                emitter.complete();
                removeEmitter(runId, emitter);
            }
        } catch (IOException ignored) {
            removeEmitter(runId, emitter);
        }
        return emitter;
    }

    public void broadcast(RunRecord record) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByRun.get(record.runId());
        if (list == null || list.isEmpty()) return;
        ApiDtos.RunStatusResponse payload = record.toResponse();
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name("status").data(payload));
            } catch (IOException e) {
                list.remove(emitter);
            }
        }
    }

    public void complete(RunRecord record) {
        broadcast(record);
        CopyOnWriteArrayList<SseEmitter> list = emittersByRun.remove(record.runId());
        if (list == null) return;
        for (SseEmitter emitter : list) {
            try { emitter.complete(); } catch (Exception ignored) {}
        }
    }

    private void removeEmitter(String runId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByRun.get(runId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emittersByRun.remove(runId, list);
            }
        }
    }
}
