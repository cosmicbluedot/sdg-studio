package dev.sdg.server.storage;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Classifies audit actions into OCSF v1.1 classes/severities and formats chained audit logs
 * into OCSF JSON, ArcSight CEF, or raw JSON exports for SIEM ingestion.
 */
public final class AuditSiemFormatter {

    public static final int OCSF_AUTHENTICATION = 3002;
    public static final int OCSF_ENTITY_MANAGEMENT = 3004;
    public static final int OCSF_API_ACTIVITY = 6003;

    public static final int SEV_INFO = 1;
    public static final int SEV_LOW = 2;
    public static final int SEV_MEDIUM = 3;
    public static final int SEV_HIGH = 4;

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private AuditSiemFormatter() {}

    public static int ocsfClassUid(String action) {
        if (action == null) return OCSF_API_ACTIVITY;
        String up = action.toUpperCase(Locale.ROOT);
        if (up.contains("ACCESS_DENIED") || up.contains("API_TOKEN_") || up.contains("LOGIN") || up.contains("AUTH")) {
            return OCSF_AUTHENTICATION;
        }
        if (up.contains("MEMBER") || up.contains("TEAM") || up.contains("USER_") || up.contains("PROJECT_")) {
            return OCSF_ENTITY_MANAGEMENT;
        }
        return OCSF_API_ACTIVITY;
    }

    public static int severityId(String action) {
        if (action == null) return SEV_INFO;
        String up = action.toUpperCase(Locale.ROOT);
        if (up.contains("ACCESS_DENIED") || up.contains("VIOLATION")) {
            return SEV_HIGH;
        }
        if (up.contains("REJECTED") || up.contains("FAILED") || up.contains("REVOKED")) {
            return SEV_MEDIUM;
        }
        if (up.contains("CANCEL") || up.contains("PRUNED") || up.contains("DELETE")) {
            return SEV_LOW;
        }
        return SEV_INFO;
    }

    public static String formatExport(
            String format,
            List<AuditStore.AuditChainEntry> entries,
            JsonMapper mapper
    ) {
        String fmt = format == null ? "json" : format.trim().toLowerCase(Locale.ROOT);
        return switch (fmt) {
            case "ocsf" -> formatOcsf(entries, mapper);
            case "cef" -> formatCef(entries);
            case "json" -> formatRawJson(entries, mapper);
            default -> throw new IllegalArgumentException(
                    "Unsupported audit export format '" + format + "'. Expected: ocsf, cef, or json.");
        };
    }

    private static String formatOcsf(List<AuditStore.AuditChainEntry> entries, JsonMapper mapper) {
        List<Map<String, Object>> out = new ArrayList<>(entries.size());
        for (AuditStore.AuditChainEntry e : entries) {
            int classUid = e.ocsfClassUid() > 0 ? e.ocsfClassUid() : ocsfClassUid(e.action());
            int categoryUid = classUid / 1000;
            int sevId = e.severityId() > 0 ? e.severityId() : severityId(e.action());

            Map<String, Object> ocsf = new LinkedHashMap<>();
            ocsf.put("class_uid", classUid);
            ocsf.put("category_uid", categoryUid);
            ocsf.put("activity_id", 99);
            ocsf.put("activity_name", e.action());
            ocsf.put("severity_id", sevId);
            ocsf.put("time", e.occurredAt().toEpochMilli());
            ocsf.put("time_dt", e.occurredAt().toString());
            ocsf.put("status", sevId >= SEV_MEDIUM ? "Failure" : "Success");

            Map<String, Object> user = new LinkedHashMap<>();
            if (e.actorId() != null) user.put("uid", e.actorId());
            if (e.actorEmail() != null) user.put("email_addr", e.actorEmail());
            ocsf.put("actor", Map.of("user", user));

            if (e.projectName() != null) {
                ocsf.put("resources", List.of(Map.of("name", e.projectName(), "type", "sdg_project")));
            }
            ocsf.put("metadata", Map.of(
                    "version", "1.1.0",
                    "uid", e.eventId(),
                    "product", Map.of("name", "SDG Studio", "vendor_name", "SDG")
            ));

            Map<String, Object> unmapped = new LinkedHashMap<>();
            unmapped.put("seq_no", e.seqNo());
            unmapped.put("prev_hash", e.prevHash());
            unmapped.put("entry_hash", e.entryHash());
            if (e.targetEnv() != null) unmapped.put("target_env", e.targetEnv());
            if (e.checkpointSig() != null) unmapped.put("checkpoint_sig", e.checkpointSig());
            if (e.metadataJson() != null && !e.metadataJson().isBlank()) {
                try {
                    unmapped.put("event_metadata", mapper.readValue(e.metadataJson(), MAP_TYPE));
                } catch (Exception ignored) {
                    unmapped.put("event_metadata_raw", e.metadataJson());
                }
            }
            ocsf.put("unmapped", unmapped);
            out.add(ocsf);
        }
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(out);
    }

    private static String formatCef(List<AuditStore.AuditChainEntry> entries) {
        StringBuilder sb = new StringBuilder();
        for (AuditStore.AuditChainEntry e : entries) {
            int sev = e.severityId() > 0 ? e.severityId() : severityId(e.action());
            int cefSev = Math.min(10, Math.max(1, sev * 2));
            String actor = e.actorEmail() != null && !e.actorEmail().isBlank()
                    ? e.actorEmail()
                    : (e.actorId() != null ? e.actorId() : "unknown");
            sb.append("CEF:0|SDG Studio|sdg-server|0.10.0|")
                    .append(escapeCefHeader(e.action()))
                    .append('|')
                    .append(escapeCefHeader(e.action()))
                    .append('|')
                    .append(cefSev)
                    .append('|')
                    .append("rt=").append(e.occurredAt().toEpochMilli())
                    .append(" externalId=").append(escapeCefExt(e.eventId()))
                    .append(" suser=").append(escapeCefExt(actor))
                    .append(" cs1Label=seqNo cs1=").append(e.seqNo())
                    .append(" cs2Label=entryHash cs2=").append(escapeCefExt(e.entryHash()));
            if (e.projectName() != null) {
                sb.append(" cs3Label=project cs3=").append(escapeCefExt(e.projectName()));
            }
            if (e.targetEnv() != null) {
                sb.append(" cs4Label=targetEnv cs4=").append(escapeCefExt(e.targetEnv()));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String formatRawJson(List<AuditStore.AuditChainEntry> entries, JsonMapper mapper) {
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(entries);
    }

    private static String escapeCefHeader(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("|", "\\|").replace("\r", " ").replace("\n", " ");
    }

    private static String escapeCefExt(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("=", "\\=").replace("\r", " ").replace("\n", " ");
    }
}
