package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.sdg.core.api.PublicApi;

import java.util.ArrayList;
import java.util.List;

/**
 * Declarative projection sink configuration for emitting Debezium CDC envelopes,
 * hierarchical NDJSON documents, or Elasticsearch {@code _bulk} payloads from relational generation.
 */
@PublicApi
@JsonInclude(JsonInclude.Include.NON_NULL)
public class TargetProjectionConfig {

    @PublicApi
    public enum ProjectionType {
        CDC_DEBEZIUM,
        DOCUMENT_NDJSON,
        ELASTICSEARCH_BULK
    }

    private String id;
    private ProjectionType type = ProjectionType.DOCUMENT_NDJSON;
    private String rootTable;
    private List<String> embedChildren = new ArrayList<>();
    private Integer maxEmbeddedChildren = 100;
    private String topicPrefix;
    private String indexPrefix;
    private boolean emitDeleteEvents;
    private Double deleteEventRate = 0.05;
    private boolean emitSchemaEnvelope;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public ProjectionType getType() {
        return type == null ? ProjectionType.DOCUMENT_NDJSON : type;
    }

    public void setType(ProjectionType type) {
        this.type = type == null ? ProjectionType.DOCUMENT_NDJSON : type;
    }

    public String getRootTable() {
        return rootTable;
    }

    public void setRootTable(String rootTable) {
        this.rootTable = rootTable;
    }

    public List<String> getEmbedChildren() {
        return embedChildren == null ? List.of() : embedChildren;
    }

    public void setEmbedChildren(List<String> embedChildren) {
        this.embedChildren = embedChildren == null ? new ArrayList<>() : new ArrayList<>(embedChildren);
    }

    public Integer getMaxEmbeddedChildren() {
        return maxEmbeddedChildren;
    }

    public void setMaxEmbeddedChildren(Integer maxEmbeddedChildren) {
        this.maxEmbeddedChildren = maxEmbeddedChildren;
    }

    public String getTopicPrefix() {
        return topicPrefix;
    }

    public void setTopicPrefix(String topicPrefix) {
        this.topicPrefix = topicPrefix;
    }

    public String getIndexPrefix() {
        return indexPrefix;
    }

    public void setIndexPrefix(String indexPrefix) {
        this.indexPrefix = indexPrefix;
    }

    public boolean isEmitDeleteEvents() {
        return emitDeleteEvents;
    }

    public void setEmitDeleteEvents(boolean emitDeleteEvents) {
        this.emitDeleteEvents = emitDeleteEvents;
    }

    public Double getDeleteEventRate() {
        return deleteEventRate;
    }

    public void setDeleteEventRate(Double deleteEventRate) {
        this.deleteEventRate = deleteEventRate;
    }

    public boolean isEmitSchemaEnvelope() {
        return emitSchemaEnvelope;
    }

    public void setEmitSchemaEnvelope(boolean emitSchemaEnvelope) {
        this.emitSchemaEnvelope = emitSchemaEnvelope;
    }
}
