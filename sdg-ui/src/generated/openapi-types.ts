/* eslint-disable */
// AUTO-GENERATED from sdg-ui/openapi/platform-openapi.json by scripts/generate-openapi-types.mjs
// Do not edit by hand — run `npm run gen:api-types` after changing PlatformOpenApiBuilder.java.

export const OPENAPI_SPEC_VERSION = '3.1.0' as const;
export const OPENAPI_API_VERSION = '0.11.0' as const;
export const OPENAPI_SCHEMA_COUNT = 85 as const;

export interface CursorPage<T = Record<string, unknown>> {
  data: T[];
  hasMore: boolean;
  nextCursor: string | null;
  total: number;
}

/** RFC 9457 error payload (application/problem+json) */
export interface ProblemDetail {
  code?: string;
  detail?: string;
  fieldErrors?: {
    field?: string;
    message?: string;
  }[];
  requestId?: string;
  status?: number;
  title?: string;
  type?: string;
}

/** Enabled server-side named secret reference backends (zero secret values returned) */
export interface SecretProvidersResponse {
  allowedEnvPrefixes?: string[];
  awsSecretsEnabled?: boolean;
  envEnabled?: boolean;
  examples?: string[];
  fileEnabled?: boolean;
  filesBaseDir?: string;
  vaultEnabled?: boolean;
}

export interface ApiSchemas {
  ApplyPackRequest: {
    draftConfig?: ApiSchemas['ProjectConfigDocument'];
    expectedVersion?: number | null;
    overwriteExisting?: boolean;
    packId: string;
    save?: boolean;
  };
  ApplyPackResponse: {
    appliedSummaries: string[];
    config: ApiSchemas['ProjectConfigDocument'];
    issues: ApiSchemas['ValidationIssue'][];
    packId: string;
    packName: string;
    rulesAdded: number;
    rulesOverwritten: number;
    saved: boolean;
    tablesUpdated: number;
    version?: number | null;
  };
  ApprovalPending: {
    approvalReason?: string | null;
    formats?: string[];
    requestedByUserId?: string | null;
    runId: string;
    startedAt: string;
    status: string;
    triggeredBy?: string | null;
    workspace: string;
  };
  ApproveRunRequest: {
    comment?: string;
  };
  AuditVerificationResult: {
    checkpointsVerified?: number;
    entriesChecked: number;
    firstBrokenSeqNo?: number | null;
    latestEntryHash?: string | null;
    latestSeqNo?: number | null;
    message?: string | null;
    valid: boolean;
    verifiedAt?: string | null;
  };
  ChaosConfig: {
    allowConstraintViolations?: boolean;
    enabled?: boolean;
    maxInjections?: number | null;
    modes?: ("NULL_NON_NULLABLE" | "NUMERIC_OUTLIER" | "STRING_TRUNCATE_OVERFLOW" | "BAD_DATE_FORMAT" | "DUPLICATE_ROW" | "FK_ORPHAN")[];
    rate?: number;
    seed?: number | null;
    targetTables?: string[];
  };
  ChaosInjectionRecord: {
    column: string;
    injectedValue: string;
    mode: string;
    originalValue?: string | null;
    rowIndex: number;
    table: string;
  };
  ChaosManifest: {
    configuredRate: number;
    countsByMode: Record<string, unknown>;
    countsByTable: Record<string, unknown>;
    enabled: boolean;
    injections: ApiSchemas['ChaosInjectionRecord'][];
    totalInjections: number;
    totalRowsObserved: number;
  };
  CheckoutRequest: {
    format?: string;
    holder?: string;
    targetJdbc?: Record<string, unknown>;
    ttlSeconds?: number;
  };
  CheckoutResponse: {
    format: string;
    formattedText?: string | null;
    lease: ApiSchemas['LeaseView'];
    qualityPassed: boolean;
    replayedFromIdempotencyKey?: boolean;
    servedFromPool: boolean;
  };
  CloneProjectRequest: {
    targetName: string;
  };
  ColumnRuleSpec: {
    afterColumn?: string;
    alpha?: number;
    asNumber?: boolean;
    beta?: number;
    brackets?: ({
      flatFee?: number;
      rate?: number;
      upTo?: number | null;
    })[];
    businessDaysOnly?: boolean;
    cases?: {
      thenRule?: ApiSchemas['ColumnRuleSpec'];
      when?: string;
    }[];
    charset?: string;
    constantValue?: unknown;
    customRuleParams?: Record<string, unknown>;
    customRuleType?: string | null;
    dispersion?: number;
    distribution?: string;
    edgeCaseRate?: number;
    elseRule?: ApiSchemas['ColumnRuleSpec'];
    endDate?: string;
    expression?: string;
    format?: string;
    inputColumn?: string;
    mask?: string;
    max?: number;
    maxDays?: number;
    maxLength?: number;
    mean?: number;
    median?: number;
    min?: number;
    minDays?: number;
    minLength?: number;
    nullRate?: number;
    p10?: number;
    p90?: number;
    payloadFormat?: string;
    payloadTemplate?: string;
    provider?: string;
    quantiles?: {
      p: number;
      value: number;
    }[];
    regex?: string;
    scale?: number;
    seasonalPattern?: Record<string, unknown>;
    start?: number;
    startDate?: string;
    stdDev?: number;
    step?: number;
    template?: string;
    thenRule?: ApiSchemas['ColumnRuleSpec'];
    type?: string;
    unique?: boolean;
    values?: {
      value: string;
      weight?: number;
    }[];
    variants?: {
      label?: string;
      rule?: ApiSchemas['ColumnRuleSpec'];
      weight?: number;
    }[];
    whatIf?: Record<string, unknown>;
    when?: string;
    zeroRate?: number;
  };
  ColumnSchemaView: {
    computed: boolean;
    defaultExpression?: string | null;
    identity: boolean;
    length?: number | null;
    logicalType: string;
    name: string;
    nullable: boolean;
    precision?: number | null;
    rawSqlType: string;
    scale?: number | null;
    temporal: boolean;
    typeSpec?: ApiSchemas['ColumnTypeSpec'];
  };
  ColumnTypeSpec: {
    elementType?: ApiSchemas['ColumnTypeSpec'];
    fields?: {
      name: string;
      nullable: boolean;
      type: ApiSchemas['ColumnTypeSpec'];
    }[];
    kind: "SCALAR" | "ARRAY" | "STRUCT" | "JSONB" | "VECTOR";
    scalarType?: string | null;
    vectorDimensions?: number | null;
    vectorElementType?: string | null;
  };
  CompileRuleRequest: {
    draftConfig?: ApiSchemas['ProjectConfigDocument'];
    prompt: string;
    tableHint?: string | null;
  };
  CompileRuleResponse: {
    candidateConfig: ApiSchemas['ProjectConfigDocument'];
    candidateYaml: string;
    confidence: {
      type?: unknown;
    };
    issues: ApiSchemas['ValidationIssue'][];
    matched: boolean;
    patchYaml: string;
    ruleKind: string;
    summary: string;
    targetColumns: string[];
    targetTable?: string | null;
    warnings: string[];
  };
  ComplianceAttestation: {
    attestationId: string;
    generatedAt?: string;
    integrityAlgorithm: string;
    integrityDigest: string;
    kind: string;
    projectName: string;
    zeroPiiGuaranteed?: boolean;
  };
  ConcurrencyQuotaStatus: {
    clusterActiveRuns: number;
    maxActiveRunsPerProject: number;
    maxClusterActiveRuns: number;
    project?: string | null;
    projectActiveRuns?: number | null;
    projects?: Record<string, unknown>[];
  };
  ConfigRevisionView: {
    changeSummary?: string | null;
    configYaml?: string | null;
    contentHash: string;
    createdAt: string;
    createdBy?: string | null;
    projectName: string;
    revNo: number;
    revisionId: string;
  };
  CopyMaskPolicyReportRequest: {
    exemptions?: Record<string, unknown>;
    includedTables?: string[];
    masksByTable?: Record<string, unknown>;
  };
  CopyMaskStartRequest: {
    approvalReason?: string;
    executionMode?: "AUTO" | "TEMP_TABLE" | "OUT_OF_CORE";
    fkMode?: string;
    formats?: ("JDBC" | "SQL" | "CSV" | "JSON" | "NDJSON" | "PARQUET" | "DELTA" | "CDC_DEBEZIUM" | "DOCUMENT_NDJSON" | "ELASTICSEARCH_BULK")[];
    incrementalColumn?: string;
    pluginFormats?: string[];
    queryTimeoutSeconds?: number;
    requireApproval?: boolean;
    resume?: boolean;
    resumeRunId?: string;
    seed?: number;
    since?: string;
    sourceDataSourceId?: string;
    sourceDialect?: string | null;
    sourceJdbcUrl: string;
    sourcePassword?: string;
    sourceUsername?: string;
    targetJdbcUrl?: string;
    targetPassword?: string;
    targetUsername?: string;
  };
  CreateProjectRequest: {
    defaultRows?: number;
    dialect?: string;
    name: string;
    seed?: number;
  };
  CreateScenarioRequest: {
    autoReplenish?: boolean;
    defaultTtlSeconds?: number;
    description?: string | null;
    displayName: string;
    includeChildren?: boolean;
    outputFormat?: string;
    poolTargetSize?: number;
    rowsPerTable?: number;
    slug?: string;
    subsetTables?: string[];
  };
  CreateWebhookRequest: {
    enabled?: boolean;
    events: string[];
    signingSecret?: string;
    targetUrl: string;
  };
  CursorPage: CursorPage;
  FidelitySummary: {
    categoricals?: Record<string, unknown>[];
    columnCurves?: Record<string, unknown>[];
    correlations?: Record<string, unknown>[];
    diagnostics?: string[];
    multivariateFidelity?: ApiSchemas['SlicedWassersteinFidelity'][];
    overallScorePct?: number | null;
    rules?: Record<string, unknown>[];
    seasonals?: Record<string, unknown>[];
  };
  ForeignKeyView: {
    logical: boolean;
    name: string;
    sourceColumns: string[];
    sourceTable: {
      dataSource?: string | null;
      name: string;
      schema?: string | null;
    };
    targetColumns: string[];
    targetTable: {
      dataSource?: string | null;
      name: string;
      schema?: string | null;
    };
  };
  JoinSketchEstimate: {
    distinctChildFkValues: number;
    distinctParentPkValues: number;
    fanoutMax: number;
    fanoutP50: number;
    fanoutP95: number;
    fkColumns: string[];
    matchedChildRowRatio: number;
    nullFkCount: number;
    parentTable: string;
  };
  KmsStatus: {
    activeKeyId?: string | null;
    activeSecretKid?: string | null;
    awsRegion?: string | null;
    dynamicCredentialsEnabled?: boolean;
    keyringEnabled?: boolean;
    provider: string;
    retiredVerifyKeys?: number;
    signingAlgorithm?: string | null;
    totalKeys?: number;
    vaultAddr?: string | null;
  };
  LeaseView: {
    expiresAt?: string | null;
    holder?: string | null;
    leaseId: string;
    projectName: string;
    scenarioId?: string;
    scenarioSlug: string;
    seed: number;
    status: string;
  };
  LiveViewsIntrospectRequest: {
    dialect?: string | null;
    jdbcUrl: string;
    password?: string | null;
    passwordRef?: string | null;
    schemaFilter?: string | null;
    username?: string | null;
  };
  LiveViewsIntrospectResponse: {
    views: ({
      definitionSql?: string | null;
      name: string;
      qualifiedName: string;
      schema?: string | null;
    })[];
    warnings: string[];
  };
  MicroPreviewRequest: {
    draftConfig?: ApiSchemas['ProjectConfigDocument'];
    focusTable: string;
    includeSavedBaseline?: boolean;
    rows?: number | null;
    seed?: number | null;
    tableConfigOverride?: Record<string, unknown>;
  };
  MicroPreviewResult: {
    afterRows: Record<string, unknown>[];
    assertions: Record<string, unknown>[];
    beforeRows: Record<string, unknown>[];
    changedColumns: string[];
    columnHighlights: Record<string, unknown>[];
    columns: string[];
    durationMs: number;
    focusTable: string;
    seed: number;
    violations: ApiSchemas['PreviewViolation'][];
    warnings: string[];
  };
  PackCatalogResponse: {
    packs: ApiSchemas['PackSummary'][];
  };
  PackSummary: {
    description: string;
    domain: string;
    highlights: string[];
    holidayPresets: string[];
    id: string;
    name: string;
    ruleCount: number;
    slug: string;
    tables: string[];
  };
  ParquetColumnSchema: {
    name: string;
    nullable: boolean;
    type: string;
  };
  ParquetPreviewResponse: {
    codec: string;
    file: string;
    rowGroupCount: number;
    rows: Record<string, unknown>[];
    runId: string;
    schema: ApiSchemas['ParquetColumnSchema'][];
    totalRows: number;
  };
  PiiColumnFinding: {
    column: string;
    configuredStrategy?: string | null;
    detectedStrategy?: string | null;
    exempted: boolean;
    exemptionReason?: string | null;
    fkCoherenceDetail?: string | null;
    fkCoherenceDrift: boolean;
    piiCategory: string;
    status: "MASKED_FPE" | "MASKED_HMAC" | "MASKED_SYNTHETIC" | "EXEMPTED" | "UNMASKED_BLOCKER" | "FK_DRIFT_WARNING";
    table: string;
  };
  PiiPolicyReport: {
    detectedPiiColumns: number;
    exemptedColumns: number;
    findings: ApiSchemas['PiiColumnFinding'][];
    fkDriftWarnings: number;
    maskedColumns: number;
    passed: boolean;
    passedStrict: boolean;
    totalTablesEvaluated: number;
    unmaskedBlockers: number;
  };
  PlanShardsRequest: {
    draftConfig?: ApiSchemas['ProjectConfigDocument'];
    mode?: "COMPONENT" | "FACT_RANGE" | "ROOT_RANGE";
    phase?: "ALL" | "REPLICATED" | "SHARDED";
    referenceDate?: string | null;
    rootTable?: string | null;
    shardCount?: number;
  };
  PreviewRequest: {
    draftConfig?: ApiSchemas['ProjectConfigDocument'];
    focusTable?: string | null;
    includeChildTables?: boolean;
    rows?: number | null;
    seed?: number | null;
    subsetTables?: string[];
  };
  PreviewResult: {
    assertions: ({
      column?: string | null;
      detail?: string | null;
      name?: string;
      passed?: boolean;
      table?: string | null;
    })[];
    durationMs: number;
    seed: number;
    tables: {
      columnHighlights: {
        column?: string;
        foreignKey?: boolean;
        generatorType?: string;
        hasCheckConstraint?: boolean;
        hasMask?: boolean;
        primaryKey?: boolean;
      }[];
      columns: string[];
      mode: string;
      rows: Record<string, unknown>[];
      table: string;
      totalGenerated: number;
      truncated: boolean;
    }[];
    timedOut: boolean;
    totalInvariantViolations: number;
    totalInvariantsChecked: number;
    violations?: ApiSchemas['PreviewViolation'][];
    warnings: string[];
  };
  PreviewViolation: {
    column?: string | null;
    fkParentRowIndex?: number | null;
    fkParentTable?: string | null;
    message: string;
    rowIndex: number;
    ruleId: string;
    ruleKind: string;
    table: string;
  };
  ProblemDetail: ProblemDetail;
  ProjectConfigDocument: {
    assertions?: Record<string, unknown>[];
    chaos?: ApiSchemas['ChaosConfig'];
    chunkCommitSize?: number;
    dataSources?: ({
      ddlFiles?: string[];
      dialect?: string;
      id?: string;
      includeTables?: string[];
      jdbcUrl?: string | null;
      name?: string;
      schemas?: string[];
    })[];
    ddlFiles?: string[];
    defaultRows?: number;
    dialect: string;
    edgeCaseRate?: number;
    holidayCalendar?: Record<string, unknown>;
    includeChildTables?: boolean;
    invariants?: Record<string, unknown>[];
    locale?: string;
    logicalForeignKeys?: {
      name?: string;
      sourceColumns?: string[];
      sourceTable?: string;
      targetColumns?: string[];
      targetTable?: string;
    }[];
    masking?: Record<string, unknown>;
    name: string;
    projectTables?: string[];
    protectedHostPatterns?: string[];
    referenceDate?: string | null;
    schemaVersion?: string;
    seed?: number;
    subsetTables?: string[];
    tables?: Record<string, unknown>;
    targetProjections?: ApiSchemas['TargetProjectionConfig'][];
    templateColumnPatterns?: Record<string, unknown>;
    templates?: Record<string, unknown>;
  };
  ProjectSchemaResponse: {
    dataSources?: Record<string, unknown>[];
    detailedValidationIssues?: ApiSchemas['ValidationIssue'][];
    dialect: string;
    diff?: Record<string, unknown>;
    plan?: Record<string, unknown>;
    tables: ApiSchemas['TableSchemaView'][];
    validationIssues?: string[];
    workspace: string;
  };
  ProjectSummary: {
    dataSourceCount?: number;
    ddlFileCount?: number;
    dialect: string;
    myPermissions?: string[];
    myRole?: string;
    name: string;
    sample?: boolean;
    seed: number;
    tableCount: number;
    version?: number;
  };
  ProvisionPlan: {
    createTableStatements: string[];
    deferForeignKeys: boolean;
    destructive: boolean;
    dialect: string;
    dropStatements: string[];
    foreignKeyStatements: string[];
    mode: "CREATE_MISSING" | "CLEAN_RECREATE";
    schemaStatements: string[];
    tables: ({
      ddlStatements: string[];
      status: "MISSING" | "EXISTS_COMPATIBLE" | "EXISTS_WITH_DRIFT" | "WILL_RECREATE";
      table: string;
      warnings: string[];
    })[];
    targetDatabaseToken: string;
    warnings: string[];
  };
  ProvisionResult: {
    dialect: string;
    durationMs: number;
    executedStatements: string[];
    foreignKeysAdded: number;
    mode: "CREATE_MISSING" | "CLEAN_RECREATE";
    schemasCreated: number;
    tablesCreated: number;
    tablesDropped: number;
    tablesSkippedExisting: number;
    warnings: string[];
  };
  QualityReport: {
    allAssertionsPassed?: boolean;
    allForeignKeysVerified?: boolean;
    assertions?: Record<string, unknown>[];
    chaosManifest?: ApiSchemas['ChaosManifest'];
    durationMs?: number;
    projectName?: string;
    rowsPerSecond?: number;
    seed?: number;
    startedAt?: string;
    statisticalFidelity?: ApiSchemas['FidelitySummary'];
    tables?: Record<string, unknown>[];
    totalRowsGenerated?: number;
  };
  RejectRunRequest: {
    reason?: string;
  };
  ReleaseLeaseRequest: {
    burn?: boolean;
    skipRollback?: boolean;
    targetJdbc?: Record<string, unknown>;
  };
  ReleaseResponse: {
    lease: ApiSchemas['LeaseView'];
    message: string;
    rolledBackRows: number;
  };
  RenameProjectRequest: {
    name: string;
  };
  RetentionGcReport: {
    bytesReclaimed: number;
    dryRun: boolean;
    executedAt?: string | null;
    filesDeleted: number;
    notes?: string[];
    prunedRunIds?: string[];
    runsEvaluated: number;
    runsPruned: number;
  };
  RetentionStatus: {
    cron: string;
    dryRun: boolean;
    enabled: boolean;
    lastReport?: ApiSchemas['RetentionGcReport'];
    lastRunAt?: string | null;
    maxAgeDays: number;
    maxArtifactBytesPerProject: number;
    maxRunsPerProject: number;
  };
  RollbackRequest: {
    chunkSize?: number;
    jdbcUrl?: string;
    password?: string;
    username?: string;
  };
  RollbackResult: {
    deletedByTable?: Record<string, unknown>;
    runId: string;
    totalDeleted: number;
  };
  RunStatus: {
    approvalReason?: string | null;
    approvalRequired?: boolean;
    approvedAt?: string | null;
    approvedBy?: string | null;
    artifactsExpired?: boolean;
    chaosManifest?: ApiSchemas['ChaosManifest'];
    completedTables?: number;
    currentTable?: string | null;
    error?: string | null;
    estimatedTargetRows?: number;
    finishedAt?: string | null;
    formats?: ("JDBC" | "SQL" | "CSV" | "JSON" | "NDJSON" | "PARQUET" | "DELTA" | "CDC_DEBEZIUM" | "DOCUMENT_NDJSON" | "ELASTICSEARCH_BULK")[];
    qualityReport?: ApiSchemas['QualityReport'];
    rejectionReason?: string | null;
    requestedByUserId?: string | null;
    rowsEmitted: number;
    runId: string;
    startedAt: string;
    status: string;
    totalTables?: number;
    triggeredBy?: string;
    workspace: string;
  };
  SecretProvidersResponse: SecretProvidersResponse;
  ShardAllocation: {
    assignedTables: string[];
    estimatedRows: number;
    shardIndex: number;
    tableCount: number;
    weightPct: {
      type?: unknown;
    };
  };
  ShardPlanResponse: {
    helmValuesYaml: string;
    mode: string;
    phase: string;
    rootTable?: string | null;
    shardCount: number;
    shards: ApiSchemas['ShardAllocation'][];
    skewRatio: {
      type?: unknown;
    };
    totalEstimatedRows: number;
    warnings: string[];
  };
  SlicedWassersteinFidelity: {
    columns: string[];
    fidelityScorePct: number;
    projectionCount: number;
    referenceCount: number;
    sampleCount: number;
    status: "PASS" | "DRIFT" | "LOW_SAMPLE" | "SKIPPED";
    sw2Distance: number;
    table: string;
  };
  StartRunRequest: {
    allowProdOverride?: boolean;
    approvalReason?: string;
    bulkLoadMode?: string;
    chaosConfig?: ApiSchemas['ChaosConfig'];
    formats?: ("JDBC" | "SQL" | "CSV" | "JSON" | "NDJSON" | "PARQUET" | "DELTA" | "CDC_DEBEZIUM" | "DOCUMENT_NDJSON" | "ELASTICSEARCH_BULK")[];
    includeChildTables?: boolean;
    jdbcUrl?: string;
    loadMode?: string;
    noManifest?: boolean;
    parquetCompression?: "UNCOMPRESSED" | "SNAPPY" | "GZIP" | "ZSTD";
    parquetLogicalTypes?: boolean;
    password?: string;
    pluginFormats?: string[];
    provisionMissingTables?: boolean;
    requireApproval?: boolean;
    seedOverride?: number;
    subsetTables?: string[];
    username?: string;
    workers?: number;
  };
  StatisticalProfileDocument: {
    dialect?: string | null;
    generatedAt: string;
    joinSketches?: ApiSchemas['JoinSketchEstimate'][];
    notes?: string[];
    piiFindings?: Record<string, unknown>[];
    privacy?: {
      differentialPrivacyEnabled?: boolean;
      epsilon?: number | null;
      kAnonymityThreshold?: number;
      maxEnumCardinality?: number;
      maxSampleRowsPerTable?: number;
      seed?: number;
      suppressPiiHistograms?: boolean;
    };
    schemaVersion: number;
    sourceKind: string;
    tables: ApiSchemas['TableStatProfile'][];
  };
  TableConfigSpec: {
    cardinalityDispersion?: number | null;
    cardinalityDistribution?: string | null;
    cardinalityMean?: number | null;
    categoricalDependencies?: Record<string, unknown>[];
    columns?: Record<string, unknown>;
    correlatedGroups?: Record<string, unknown>[];
    dagEdges?: Record<string, unknown>[];
    exclusiveGroups?: Record<string, unknown>[];
    filteredForeignKeys?: Record<string, unknown>[];
    fkDistribution?: string;
    lifecycleChain?: Record<string, unknown>;
    linkedColumns?: Record<string, unknown>[];
    logicalUniqueKeys?: Record<string, unknown>[];
    lookupGroups?: Record<string, unknown>[];
    maxPerParent?: number | null;
    minPerParent?: number | null;
    mode?: "GENERATE" | "SKIP" | "EXISTING_DB" | "SEED_FILE";
    nonOverlappingRanges?: Record<string, unknown>[];
    nullGroups?: Record<string, unknown>[];
    parentCardinalityRules?: Record<string, unknown>[];
    parentTable?: string | null;
    polymorphicForeignKeys?: Record<string, unknown>[];
    rollups?: Record<string, unknown>[];
    rowInvariants?: Record<string, unknown>[];
    rows?: number | null;
    scd2?: Record<string, unknown>;
    scenarios?: Record<string, unknown>[];
    scopedForeignKeys?: Record<string, unknown>[];
    seedFile?: string | null;
    selfRefHierarchy?: Record<string, unknown>;
    siblingSplits?: Record<string, unknown>[];
    stateAccumulators?: Record<string, unknown>[];
    stateMachine?: Record<string, unknown>;
    timeSeriesDrifts?: Record<string, unknown>[];
  };
  TableSchemaView: {
    checkConstraints?: Record<string, unknown>[];
    columns: ApiSchemas['ColumnSchemaView'][];
    foreignKeys: ApiSchemas['ForeignKeyView'][];
    id: {
      dataSource?: string | null;
      name: string;
      schema?: string | null;
    };
    primaryKeyColumns: string[];
    uniqueConstraints?: {
      columns: string[];
      name: string;
      primaryKey: boolean;
    }[];
  };
  TableStatProfile: {
    cardinalities?: Record<string, unknown>[];
    categoricalDeps?: Record<string, unknown>[];
    columns: Record<string, unknown>[];
    correlations?: Record<string, unknown>[];
    joinSketches?: ApiSchemas['JoinSketchEstimate'][];
    nullGroups?: Record<string, unknown>[];
    profiledRows: number;
    rowCount: number;
    table: string;
    timeSeries?: Record<string, unknown>[];
  };
  TargetProjectionConfig: {
    deleteEventRate?: number | null;
    embedChildren?: string[];
    emitDeleteEvents?: boolean;
    emitSchemaEnvelope?: boolean;
    id: string;
    indexPrefix?: string | null;
    maxEmbeddedChildren?: number | null;
    rootTable?: string | null;
    topicPrefix?: string | null;
    type: "CDC_DEBEZIUM" | "DOCUMENT_NDJSON" | "ELASTICSEARCH_BULK";
  };
  TargetSchemaApplyRequest: {
    allowProtectedHost?: boolean;
    applyForeignKeysNow?: boolean;
    confirmDestructiveRecreate?: boolean;
    confirmTargetToken?: string | null;
    dataSourceId?: string | null;
    deferForeignKeys?: boolean;
    dialect?: string | null;
    includeCheckConstraints?: boolean;
    includeChildTables?: boolean;
    jdbcUrl: string;
    mode?: "CREATE_MISSING" | "CLEAN_RECREATE";
    password?: string | null;
    passwordRef?: string | null;
    subsetTables?: string[];
    username?: string | null;
  };
  TargetSchemaPlanRequest: {
    allowProtectedHost?: boolean;
    dataSourceId?: string | null;
    deferForeignKeys?: boolean;
    dialect?: string | null;
    includeCheckConstraints?: boolean;
    includeChildTables?: boolean;
    jdbcUrl: string;
    mode?: "CREATE_MISSING" | "CLEAN_RECREATE";
    password?: string | null;
    passwordRef?: string | null;
    subsetTables?: string[];
    username?: string | null;
  };
  ValidationIssue: {
    code: string;
    column?: string | null;
    message: string;
    precedenceNote?: string | null;
    quickFix?: {
      action?: string;
      description?: string | null;
      label?: string;
      params?: Record<string, unknown>;
    };
    ruleType?: string | null;
    severity: "ERROR" | "WARNING";
    table?: string | null;
  };
  VendRefillResponse: {
    added: number;
    counts?: Record<string, unknown>;
    scenarioSlug: string;
  };
  VendRequest: {
    format?: string;
    includeChildTables?: boolean;
    rowsPerTable?: number;
    seed?: number;
    subsetTables?: string[];
  };
  VendResponse: {
    durationMs?: number;
    format: string;
    formattedText?: string | null;
    qualityPassed: boolean;
    replayedFromIdempotencyKey?: boolean;
    rowCounts?: Record<string, unknown>;
    seed: number;
    truncated?: boolean;
    vendId: string;
    workspace: string;
  };
  VendScenarioSummary: {
    counts: {
      available?: number;
      checkedOut?: number;
      consumed?: number;
      expiredPendingRollback?: number;
    };
    scenario: Record<string, unknown>;
  };
  ViewAnalyzeRequest: {
    applyMode?: "MERGE_PROJECT_RULES" | "SAVE_SCENARIO";
    draftConfig?: ApiSchemas['ProjectConfigDocument'];
    previewRows?: number | null;
    scenarioCount?: number | null;
    scenarioName?: string | null;
    seed?: number | null;
    viewSql: string;
  };
  ViewAnalyzeResponse: {
    appliedRuleSummaries: string[];
    applyMode: "MERGE_PROJECT_RULES" | "SAVE_SCENARIO";
    baseTables: string[];
    compiledConfig: ApiSchemas['ProjectConfigDocument'];
    evaluatedRows: number;
    groupByColumns: string[];
    joins: ({
      kind?: string;
      leftColumn?: string | null;
      leftTable?: string | null;
      rawCondition?: string;
      rightColumn?: string | null;
      rightTable?: string | null;
    })[];
    matchedRows: number;
    predicates: ({
      compiledRuleSummary?: string;
      literalValues?: string[];
      operator?: string;
      rawSql?: string;
      rhsColumn?: string | null;
      rhsTable?: string | null;
      status?: "ENFORCED" | "APPROXIMATED" | "UNSUPPORTED_MANUAL";
      targetColumn?: string | null;
      targetTable?: string | null;
    })[];
    previewBaseTableRows: Record<string, unknown>;
    previewColumns: string[];
    previewViewRows: Record<string, unknown>[];
    projections: ({
      outputAlias?: string;
      rawExpression?: string;
      sourceColumn?: string | null;
      sourceTable?: string | null;
    })[];
    requiredParentTables: string[];
    unmappedTables: string[];
    validationIssues: string[];
    viewName: string;
    warnings: string[];
  };
  WarehouseDdlRequest: {
    catalog?: string | null;
    copyIntoForDatabricks?: boolean;
    dataSourceId?: string | null;
    iamRole?: string | null;
    includeChildTables?: boolean;
    schema?: string | null;
    stage?: string | null;
    subsetTables?: string[];
    target: "SNOWFLAKE" | "BIGQUERY" | "DATABRICKS" | "REDSHIFT";
    uriPrefix?: string | null;
  };
  WarehouseDdlResponse: {
    fileName: string;
    sqlScript: string;
    statementsByTable: Record<string, unknown>;
    tableCount: number;
    target: "SNOWFLAKE" | "BIGQUERY" | "DATABRICKS" | "REDSHIFT";
  };
  WebhookDeliveryView: {
    attempts: number;
    createdAt: string;
    deliveryId: string;
    eventType: string;
    lastError?: string | null;
    lastStatusCode?: number | null;
    maxAttempts: number;
    nextAttemptAt?: string | null;
    projectName: string;
    status: "PENDING" | "RETRYING" | "DELIVERED" | "FAILED";
    updatedAt: string;
    webhookId: string;
  };
  WebhookTestResult: {
    delivered: boolean;
    deliveryId: string;
    durationMs: number;
    error?: string | null;
    statusCode: number;
    webhookId: string;
  };
  WebhookView: {
    createdAt?: string;
    createdBy?: string;
    enabled: boolean;
    events: string[];
    projectName: string;
    signingSecret?: string;
    targetUrl: string;
    updatedAt?: string;
    webhookId: string;
  };
  WorkspaceMetadataResponse: {
    allowProjectDelete?: boolean;
    authMode?: string;
    correlatedGroupTypes?: string[];
    dialects: string[];
    exportFormats: ("JDBC" | "SQL" | "CSV" | "JSON" | "NDJSON" | "PARQUET" | "DELTA" | "CDC_DEBEZIUM" | "DOCUMENT_NDJSON" | "ELASTICSEARCH_BULK")[];
    fakerPresets?: string[];
    generatorTypes?: string[];
    pluginExportFormats?: string[];
    storageEngine?: string;
    storageMode?: string;
    supportedSchemaImportFormats: ("SQL_DDL" | "DBT_MANIFEST" | "FLYWAY_SQL" | "LIQUIBASE_CHANGELOG")[];
    tableModes?: string[];
    warehouseTargets: ("SNOWFLAKE" | "BIGQUERY" | "DATABRICKS" | "REDSHIFT")[];
  };
}

export type OpenApiSchema<K extends keyof ApiSchemas> = ApiSchemas[K];

export interface ApiPaths {
  '/api/admin/audit': {
    get: {
      queryParams?: { q?: string; category?: string; page?: number; size?: number };
      responses: {
        200: Record<string, unknown>;
      };
    };
  };
  '/api/admin/audit/export': {
    get: {
      queryParams?: { format?: "ocsf" | "cef" | "json"; since?: string; limit?: number };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/admin/audit/verify': {
    post: {
      responses: {
        200: ApiSchemas['AuditVerificationResult'];
      };
    };
  };
  '/api/admin/kms/status': {
    get: {
      responses: {
        200: ApiSchemas['KmsStatus'];
      };
    };
  };
  '/api/admin/ops/quotas': {
    get: {
      responses: {
        200: ApiSchemas['ConcurrencyQuotaStatus'];
      };
    };
  };
  '/api/admin/overview': {
    get: {
      responses: {
        200: Record<string, unknown>;
      };
    };
  };
  '/api/admin/retention/gc': {
    post: {
      queryParams?: { dryRun?: boolean };
      responses: {
        200: ApiSchemas['RetentionGcReport'];
      };
    };
  };
  '/api/admin/retention/status': {
    get: {
      responses: {
        200: ApiSchemas['RetentionStatus'];
      };
    };
  };
  '/api/admin/support-bundle': {
    get: {
      responses: {
        200: unknown;
      };
    };
  };
  '/api/auth/me': {
    get: {
      responses: {
        200: Record<string, unknown>;
      };
    };
  };
  '/api/drivers': {
    get: {
      responses: {
        200: {
            dialects: Record<string, unknown>[];
            uploadedJars: string[];
          };
      };
    };
  };
  '/api/metadata': {
    get: {
      responses: {
        200: ApiSchemas['WorkspaceMetadataResponse'];
      };
    };
  };
  '/api/stats/fit-samples': {
    post: {
      requestBody: {
        discrete?: boolean;
        samples: number[];
      };
      responses: {
        200: {
            explanation: string;
            fitScorePct: number;
            ksDistance: number;
            recommendedDistribution: string;
            suggestedRule: ApiSchemas['ColumnRuleSpec'];
          };
      };
    };
  };
  '/api/stats/preview-curve': {
    post: {
      requestBody: {
        buckets?: number;
        logicalType?: string;
        max?: number;
        min?: number;
        rule?: ApiSchemas['ColumnRuleSpec'];
        sampleCount?: number;
        seed?: number;
      };
      responses: {
        200: Record<string, unknown>;
      };
    };
  };
  '/api/stats/preview-drift': {
    post: {
      requestBody: Record<string, unknown>;
      responses: {
        200: Record<string, unknown>;
      };
    };
  };
  '/api/stats/preview-scatter': {
    post: {
      requestBody: {
        count?: number;
        maxX?: number;
        maxY?: number;
        minX?: number;
        minY?: number;
        r?: number;
        ruleX?: ApiSchemas['ColumnRuleSpec'];
        ruleY?: ApiSchemas['ColumnRuleSpec'];
        seed?: number;
        tailDegreesOfFreedom?: number | null;
      };
      responses: {
        200: Record<string, unknown>;
      };
    };
  };
  '/api/stats/repair-matrix': {
    post: {
      requestBody: {
        correlations?: Record<string, unknown>[];
        variables?: string[];
      };
      responses: {
        200: {
            correlations: Record<string, unknown>[];
            maxDelta: number;
            wasModified: boolean;
          };
      };
    };
  };
  '/api/tokens': {
    get: {
      responses: {
        200: Record<string, unknown>[];
      };
    };
    post: {
      requestBody: {
        expiresInDays?: number;
        projectScope?: string | null;
        role?: string;
        tokenName: string;
      };
      responses: {
        200: Record<string, unknown>;
      };
    };
  };
  '/api/tokens/{tokenId}': {
    delete: {
      pathParams: { tokenId: string };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/approvals/pending': {
    get: {
      queryParams?: { project?: string };
      responses: {
        200: ApiSchemas['ApprovalPending'][];
      };
    };
  };
  '/api/v1/packs': {
    get: {
      responses: {
        200: ApiSchemas['PackCatalogResponse'];
      };
    };
  };
  '/api/v1/projects': {
    get: {
      queryParams?: { cursor?: string; limit?: number };
      responses: {
        200: ApiSchemas['CursorPage'];
      };
    };
    post: {
      requestBody: ApiSchemas['CreateProjectRequest'];
      responses: {
        201: ApiSchemas['ProjectSummary'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/import-zip': {
    post: {
      queryParams?: { name?: string };
      responses: {
        200: ApiSchemas['ProjectSummary'];
      };
    };
  };
  '/api/v1/projects/{name}/mask/fpe-preview': {
    post: {
      pathParams: { name: string };
      requestBody: {
        fpeConfig?: Record<string, unknown>;
        maskSecret?: string;
        samples?: string[];
        seed?: number;
        strategy: string;
      };
      responses: {
        200: Record<string, unknown>;
      };
    };
  };
  '/api/v1/projects/{name}/memberships': {
    get: {
      pathParams: { name: string };
      responses: {
        200: Record<string, unknown>;
      };
    };
    post: {
      pathParams: { name: string };
      requestBody: {
        principalId: string;
        principalType: string;
        role: string;
      };
      responses: {
        200: Record<string, unknown>;
      };
    };
  };
  '/api/v1/projects/{name}/memberships/{membershipId}': {
    delete: {
      pathParams: { name: string; membershipId: string };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/projects/{name}/pii/apply': {
    post: {
      pathParams: { name: string };
      requestBody: {
        applyGenerationRules?: boolean;
        applyMaskingPolicy?: boolean;
        config?: ApiSchemas['ProjectConfigDocument'];
        findings?: Record<string, unknown>[];
        overwriteExisting?: boolean;
      };
      responses: {
        200: {
            config: ApiSchemas['ProjectConfigDocument'];
            details: string[];
            generationRulesAdded: number;
            issues: ApiSchemas['ValidationIssue'][];
            maskingRulesAdded: number;
          };
      };
    };
  };
  '/api/v1/projects/{name}/pii/scan': {
    post: {
      pathParams: { name: string };
      responses: {
        200: {
            findings: Record<string, unknown>[];
          };
      };
    };
  };
  '/api/v1/projects/{name}/profile/csv': {
    post: {
      pathParams: { name: string };
      queryParams?: { table?: string };
      responses: {
        200: {
            applyResult: Record<string, unknown>;
            profile: ApiSchemas['StatisticalProfileDocument'];
            saved: boolean;
          };
      };
    };
  };
  '/api/v1/projects/{name}/profile/import': {
    post: {
      pathParams: { name: string };
      requestBody: {
        configOverride?: ApiSchemas['ProjectConfigDocument'];
        options?: Record<string, unknown>;
        profile: ApiSchemas['StatisticalProfileDocument'];
      };
      responses: {
        200: {
            applyResult: Record<string, unknown>;
            profile: ApiSchemas['StatisticalProfileDocument'];
            saved: boolean;
          };
      };
    };
  };
  '/api/v1/projects/{name}/profile/jdbc': {
    post: {
      pathParams: { name: string };
      requestBody: {
        configOverride?: ApiSchemas['ProjectConfigDocument'];
        connection?: Record<string, unknown>;
        options?: Record<string, unknown>;
        privacy?: Record<string, unknown>;
        save?: boolean;
      };
      responses: {
        200: {
            applyResult: Record<string, unknown>;
            profile: ApiSchemas['StatisticalProfileDocument'];
            saved: boolean;
          };
      };
    };
  };
  '/api/v1/projects/{name}/schema/drift-heal': {
    post: {
      pathParams: { name: string };
      requestBody: {
        config?: ApiSchemas['ProjectConfigDocument'];
      };
      responses: {
        200: Record<string, unknown>;
      };
    };
  };
  '/api/v1/projects/{name}/schema/drift-impact': {
    post: {
      pathParams: { name: string };
      requestBody: {
        config?: ApiSchemas['ProjectConfigDocument'];
        diff?: Record<string, unknown>;
      };
      responses: {
        200: Record<string, unknown>[];
      };
    };
  };
  '/api/v1/projects/{name}/subset/estimate': {
    post: {
      pathParams: { name: string };
      requestBody: {
        configOverride?: ApiSchemas['ProjectConfigDocument'];
        seed?: number;
        sourceDataSourceId?: string;
        sourceDialect?: string;
        sourceJdbcUrl: string;
        sourcePassword?: string;
        sourceUsername?: string;
        subset: Record<string, unknown>;
      };
      responses: {
        200: Record<string, unknown>;
      };
    };
  };
  '/api/v1/projects/{name}/subset/plan': {
    post: {
      pathParams: { name: string };
      requestBody: {
        configOverride?: ApiSchemas['ProjectConfigDocument'];
        dataSourceId?: string | null;
        subset: Record<string, unknown>;
      };
      responses: {
        200: Record<string, unknown>;
      };
    };
  };
  '/api/v1/projects/{name}/validate': {
    post: {
      pathParams: { name: string };
      requestBody: ApiSchemas['ProjectConfigDocument'];
      responses: {
        200: ApiSchemas['ValidationIssue'][];
      };
    };
  };
  '/api/v1/projects/{name}/validate/apply-fix': {
    post: {
      pathParams: { name: string };
      requestBody: {
        config?: ApiSchemas['ProjectConfigDocument'];
        quickFix: Record<string, unknown>;
      };
      responses: {
        200: {
            config: ApiSchemas['ProjectConfigDocument'];
            issues: ApiSchemas['ValidationIssue'][];
          };
      };
    };
  };
  '/api/v1/projects/{project}': {
    delete: {
      pathParams: { project: string };
      responses: {
        204: undefined;
      };
    };
    get: {
      pathParams: { project: string };
      responses: {
        200: ApiSchemas['ProjectSummary'];
        404: ApiSchemas['ProblemDetail'];
      };
    };
    patch: {
      pathParams: { project: string };
      requestBody: ApiSchemas['RenameProjectRequest'];
      responses: {
        200: ApiSchemas['ProjectSummary'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/audit': {
    get: {
      pathParams: { project: string };
      queryParams?: { limit?: number };
      responses: {
        200: Record<string, unknown>[];
      };
    };
  };
  '/api/v1/projects/{project}/clone': {
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['CloneProjectRequest'];
      responses: {
        201: ApiSchemas['ProjectSummary'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/config': {
    get: {
      pathParams: { project: string };
      responses: {
        200: ApiSchemas['ProjectConfigDocument'];
      };
    };
    put: {
      pathParams: { project: string };
      queryParams?: { expectedVersion?: number; summary?: string };
      requestBody: ApiSchemas['ProjectConfigDocument'];
      responses: {
        200: ApiSchemas['ProjectConfigDocument'];
        409: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/config/yaml': {
    get: {
      pathParams: { project: string };
      responses: {
        200: unknown;
      };
    };
    put: {
      pathParams: { project: string };
      queryParams?: { expectedVersion?: number; summary?: string };
      responses: {
        200: ApiSchemas['ProjectConfigDocument'];
        409: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/copy-mask': {
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['CopyMaskStartRequest'];
      responses: {
        202: ApiSchemas['RunStatus'];
      };
    };
  };
  '/api/v1/projects/{project}/copy-mask/policy-report': {
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['CopyMaskPolicyReportRequest'];
      responses: {
        200: ApiSchemas['PiiPolicyReport'];
      };
    };
  };
  '/api/v1/projects/{project}/datasources': {
    post: {
      pathParams: { project: string };
      requestBody: {
        dialect?: string;
        id?: string;
        name?: string;
      };
      responses: {
        200: ApiSchemas['ProjectSchemaResponse'];
      };
    };
  };
  '/api/v1/projects/{project}/datasources/{dsId}': {
    delete: {
      pathParams: { project: string; dsId: string };
      responses: {
        200: ApiSchemas['ProjectSchemaResponse'];
      };
    };
  };
  '/api/v1/projects/{project}/ddls': {
    post: {
      pathParams: { project: string };
      queryParams?: { dataSourceId?: string };
      responses: {
        200: ApiSchemas['ProjectSchemaResponse'];
      };
    };
  };
  '/api/v1/projects/{project}/ddls/text': {
    post: {
      pathParams: { project: string };
      queryParams?: { filename?: string; dataSourceId?: string };
      responses: {
        200: ApiSchemas['ProjectSchemaResponse'];
      };
    };
  };
  '/api/v1/projects/{project}/ddls/{filename}': {
    get: {
      pathParams: { project: string; filename: string };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/projects/{project}/detect-pii': {
    get: {
      pathParams: { project: string };
      responses: {
        200: Record<string, unknown>[];
      };
    };
  };
  '/api/v1/projects/{project}/export-zip': {
    get: {
      pathParams: { project: string };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/projects/{project}/introspect': {
    post: {
      pathParams: { project: string };
      requestBody: Record<string, unknown>;
      responses: {
        200: ApiSchemas['ProjectSchemaResponse'];
      };
    };
  };
  '/api/v1/projects/{project}/leases': {
    get: {
      pathParams: { project: string };
      queryParams?: { cursor?: string; limit?: number };
      responses: {
        200: ApiSchemas['CursorPage'];
      };
    };
  };
  '/api/v1/projects/{project}/leases/{leaseId}/release': {
    post: {
      pathParams: { project: string; leaseId: string };
      requestBody: ApiSchemas['ReleaseLeaseRequest'];
      responses: {
        200: ApiSchemas['ReleaseResponse'];
      };
    };
  };
  '/api/v1/projects/{project}/leases/{leaseId}/renew': {
    post: {
      pathParams: { project: string; leaseId: string };
      requestBody: {
        ttlSeconds?: number;
      };
      responses: {
        200: ApiSchemas['LeaseView'];
      };
    };
  };
  '/api/v1/projects/{project}/mappings': {
    post: {
      pathParams: { project: string };
      requestBody: Record<string, unknown>;
      responses: {
        200: ApiSchemas['ProjectSchemaResponse'];
      };
    };
  };
  '/api/v1/projects/{project}/mappings/{mappingName}': {
    delete: {
      pathParams: { project: string; mappingName: string };
      responses: {
        200: ApiSchemas['ProjectSchemaResponse'];
      };
    };
  };
  '/api/v1/projects/{project}/packs/apply': {
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['ApplyPackRequest'];
      responses: {
        200: ApiSchemas['ApplyPackResponse'];
        400: ApiSchemas['ProblemDetail'];
        403: ApiSchemas['ProblemDetail'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/preview': {
    post: {
      pathParams: { project: string };
      requestBody: {
        configOverride?: ApiSchemas['ProjectConfigDocument'];
        sampleSize?: number;
        table?: string;
      };
      responses: {
        200: {
            columns: string[];
            rows: Record<string, unknown>[];
            table: string;
          };
      };
    };
  };
  '/api/v1/projects/{project}/preview-graph': {
    post: {
      pathParams: { project: string };
      requestBody: {
        includeChildTables?: boolean;
        rowsPerTable?: number;
        subsetTables?: string[];
      };
      responses: {
        200: {
            tables: Record<string, unknown>[];
          };
      };
    };
  };
  '/api/v1/projects/{project}/preview/live': {
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['PreviewRequest'];
      responses: {
        200: ApiSchemas['PreviewResult'];
        400: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/preview/micro': {
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['MicroPreviewRequest'];
      responses: {
        200: ApiSchemas['MicroPreviewResult'];
        400: ApiSchemas['ProblemDetail'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/profile': {
    post: {
      pathParams: { project: string };
      requestBody: Record<string, unknown>;
      responses: {
        200: ApiSchemas['ProjectConfigDocument'];
      };
    };
  };
  '/api/v1/projects/{project}/profile/attestation': {
    post: {
      pathParams: { project: string };
      queryParams?: { format?: "json" | "markdown" | "html" };
      requestBody: ApiSchemas['StatisticalProfileDocument'];
      responses: {
        200: ApiSchemas['ComplianceAttestation'];
      };
    };
  };
  '/api/v1/projects/{project}/quotas': {
    get: {
      pathParams: { project: string };
      responses: {
        200: ApiSchemas['ConcurrencyQuotaStatus'];
      };
    };
  };
  '/api/v1/projects/{project}/revisions': {
    get: {
      pathParams: { project: string };
      queryParams?: { cursor?: string; limit?: number };
      responses: {
        200: ApiSchemas['CursorPage'];
      };
    };
  };
  '/api/v1/projects/{project}/revisions/{revNo}': {
    get: {
      pathParams: { project: string; revNo: string };
      responses: {
        200: ApiSchemas['ConfigRevisionView'];
        404: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/revisions/{revNo}/restore': {
    post: {
      pathParams: { project: string; revNo: string };
      responses: {
        200: ApiSchemas['ProjectConfigDocument'];
      };
    };
  };
  '/api/v1/projects/{project}/rules/compile': {
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['CompileRuleRequest'];
      responses: {
        200: ApiSchemas['CompileRuleResponse'];
        400: ApiSchemas['ProblemDetail'];
        403: ApiSchemas['ProblemDetail'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/runs': {
    get: {
      pathParams: { project: string };
      queryParams?: { cursor?: string; limit?: number };
      responses: {
        200: ApiSchemas['CursorPage'];
      };
    };
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['StartRunRequest'];
      responses: {
        202: ApiSchemas['RunStatus'];
        409: ApiSchemas['ProblemDetail'];
        429: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/runs/plan-shards': {
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['PlanShardsRequest'];
      responses: {
        200: ApiSchemas['ShardPlanResponse'];
        400: ApiSchemas['ProblemDetail'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/scenarios': {
    get: {
      pathParams: { project: string };
      responses: {
        200: ApiSchemas['VendScenarioSummary'][];
      };
    };
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['CreateScenarioRequest'];
      responses: {
        201: ApiSchemas['VendScenarioSummary'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/scenarios/{slug}': {
    delete: {
      pathParams: { project: string; slug: string };
      responses: {
        204: undefined;
      };
    };
    put: {
      pathParams: { project: string; slug: string };
      requestBody: ApiSchemas['CreateScenarioRequest'];
      responses: {
        200: ApiSchemas['VendScenarioSummary'];
      };
    };
  };
  '/api/v1/projects/{project}/scenarios/{slug}/checkout': {
    post: {
      pathParams: { project: string; slug: string };
      requestBody: ApiSchemas['CheckoutRequest'];
      responses: {
        200: ApiSchemas['CheckoutResponse'];
        409: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/scenarios/{slug}/refill': {
    post: {
      pathParams: { project: string; slug: string };
      requestBody: {
        count?: number;
      };
      responses: {
        200: ApiSchemas['VendRefillResponse'];
      };
    };
  };
  '/api/v1/projects/{project}/schema': {
    get: {
      pathParams: { project: string };
      responses: {
        200: ApiSchemas['ProjectSchemaResponse'];
      };
    };
  };
  '/api/v1/projects/{project}/suggest-rules': {
    post: {
      pathParams: { project: string };
      queryParams?: { apply?: boolean };
      responses: {
        200: Record<string, unknown>;
      };
    };
  };
  '/api/v1/projects/{project}/target-schema/apply': {
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['TargetSchemaApplyRequest'];
      responses: {
        200: ApiSchemas['ProvisionResult'];
        400: ApiSchemas['ProblemDetail'];
        403: ApiSchemas['ProblemDetail'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/target-schema/plan': {
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['TargetSchemaPlanRequest'];
      responses: {
        200: ApiSchemas['ProvisionPlan'];
        403: ApiSchemas['ProblemDetail'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/vend': {
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['VendRequest'];
      responses: {
        200: ApiSchemas['VendResponse'];
      };
    };
  };
  '/api/v1/projects/{project}/views/analyze': {
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['ViewAnalyzeRequest'];
      responses: {
        200: ApiSchemas['ViewAnalyzeResponse'];
        400: ApiSchemas['ProblemDetail'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/views/introspect-live': {
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['LiveViewsIntrospectRequest'];
      responses: {
        200: ApiSchemas['LiveViewsIntrospectResponse'];
        403: ApiSchemas['ProblemDetail'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/warehouse-ddl': {
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['WarehouseDdlRequest'];
      responses: {
        200: ApiSchemas['WarehouseDdlResponse'];
        400: ApiSchemas['ProblemDetail'];
        403: ApiSchemas['ProblemDetail'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/webhooks': {
    get: {
      pathParams: { project: string };
      responses: {
        200: ApiSchemas['WebhookView'][];
      };
    };
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['CreateWebhookRequest'];
      responses: {
        201: ApiSchemas['WebhookView'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/webhooks/{webhookId}': {
    delete: {
      pathParams: { project: string; webhookId: string };
      responses: {
        204: undefined;
      };
    };
  };
  '/api/v1/projects/{project}/webhooks/{webhookId}/deliveries': {
    get: {
      pathParams: { project: string; webhookId: string };
      queryParams?: { limit?: number };
      responses: {
        200: ApiSchemas['WebhookDeliveryView'][];
      };
    };
  };
  '/api/v1/projects/{project}/webhooks/{webhookId}/test': {
    post: {
      pathParams: { project: string; webhookId: string };
      responses: {
        200: ApiSchemas['WebhookTestResult'];
      };
    };
  };
  '/api/v1/runs': {
    get: {
      queryParams?: { cursor?: string; limit?: number };
      responses: {
        200: ApiSchemas['CursorPage'];
      };
    };
  };
  '/api/v1/runs/{runId}': {
    get: {
      pathParams: { runId: string };
      responses: {
        200: ApiSchemas['RunStatus'];
        404: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/runs/{runId}/approve': {
    post: {
      pathParams: { runId: string };
      requestBody: ApiSchemas['ApproveRunRequest'];
      responses: {
        200: ApiSchemas['RunStatus'];
        403: ApiSchemas['ProblemDetail'];
        409: ApiSchemas['ProblemDetail'];
        429: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/runs/{runId}/attestation': {
    get: {
      pathParams: { runId: string };
      responses: {
        200: ApiSchemas['ComplianceAttestation'];
      };
    };
  };
  '/api/v1/runs/{runId}/cancel': {
    post: {
      pathParams: { runId: string };
      responses: {
        200: ApiSchemas['RunStatus'];
      };
    };
  };
  '/api/v1/runs/{runId}/download-zip': {
    get: {
      pathParams: { runId: string };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/runs/{runId}/events': {
    get: {
      pathParams: { runId: string };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/runs/{runId}/files/{path}': {
    get: {
      pathParams: { runId: string; path: string };
      queryParams?: { maxBytes?: number };
      responses: {
        200: unknown;
        206: unknown;
        416: unknown;
      };
    };
    head: {
      pathParams: { runId: string; path: string };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/runs/{runId}/parquet-preview': {
    get: {
      pathParams: { runId: string };
      queryParams?: { file?: string; limit?: number };
      responses: {
        200: ApiSchemas['ParquetPreviewResponse'];
      };
    };
  };
  '/api/v1/runs/{runId}/reject': {
    post: {
      pathParams: { runId: string };
      requestBody: ApiSchemas['RejectRunRequest'];
      responses: {
        200: ApiSchemas['RunStatus'];
        409: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/runs/{runId}/rollback': {
    post: {
      pathParams: { runId: string };
      requestBody: ApiSchemas['RollbackRequest'];
      responses: {
        200: ApiSchemas['RollbackResult'];
      };
    };
  };
  '/api/v1/secrets/providers': {
    get: {
      responses: {
        200: ApiSchemas['SecretProvidersResponse'];
      };
    };
  };
}

export type ApiPath = keyof ApiPaths;
