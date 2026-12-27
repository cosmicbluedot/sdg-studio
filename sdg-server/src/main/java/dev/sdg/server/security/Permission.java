package dev.sdg.server.security;

/**
 * Fine-grained authorization capabilities evaluated in O(1) via {@link java.util.EnumSet}.
 */
public enum Permission {
    PROJECT_READ,
    PROJECT_EDIT,
    PROJECT_DELETE,
    PII_POLICY_EDIT,
    SCHEMA_EDIT,
    REVISION_RESTORE,
    RUN_READ,
    RUN_EXECUTE,
    RUN_COPY_MASK_EXECUTE,
    RUN_ROLLBACK,
    JOB_APPROVE,
    MEMBERSHIP_MANAGE,
    AUDIT_READ
}
