import { MantineProvider } from '@mantine/core';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { NewProjectModal } from '../components/modals/ProjectLifecycleModals';
import { UploadDdlModal } from '../components/modals/UploadDdlModal';
import { WarehouseDdlModal } from '../components/modals/WarehouseDdlModal';
import { RunLauncherCard } from '../components/runs/RunLauncherCard';
import { DataSourceCardsSection } from '../components/sources/DataSourceCardsSection';
import { buildDialectOptions } from '../components/sources/sourceHelpers';
import { ColumnLedgerTable } from '../components/tables/ColumnLedgerTable';
import { QualityGatesSection } from '../components/templates/QualityGatesSection';
import { formatDialectLabel, type ProjectConfig, type SchemaResponse, type TableDef } from '../types';

function renderWithQueryClient(ui: React.ReactNode) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={client}>
      <MantineProvider env="test">{ui}</MantineProvider>
    </QueryClientProvider>
  );
}

describe('v0.11.0 Tier-A Dialects, Schema Import, Formats, Warehouse DDL & TypeSpec UI', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('supports Tier-A and dynamic /api/metadata dialects in labels, options, NewProjectModal, and DataSourceCardsSection', async () => {
    expect(formatDialectLabel('MARIADB')).toBe('MariaDB');
    expect(formatDialectLabel('COCKROACHDB')).toBe('CockroachDB');
    expect(formatDialectLabel('DUCKDB')).toBe('DuckDB');
    expect(formatDialectLabel('CLICKHOUSE')).toBe('ClickHouse');
    expect(formatDialectLabel('ACME_CUSTOM')).toBe('ACME_CUSTOM');

    const opts = buildDialectOptions(['POSTGRESQL', 'DUCKDB', 'SNOWFLAKE_PLUGIN']);
    expect(opts.map((o) => o.value)).toEqual(
      expect.arrayContaining(['MARIADB', 'COCKROACHDB', 'DUCKDB', 'CLICKHOUSE', 'SNOWFLAKE_PLUGIN'])
    );

    vi.spyOn(api, 'getMetadata').mockResolvedValue({
      dialects: ['POSTGRESQL', 'MARIADB', 'COCKROACHDB', 'DUCKDB', 'CLICKHOUSE', 'ACME_CUSTOM'],
      exportFormats: ['SQL', 'DELTA'],
      pluginExportFormats: ['ICEBERG_PLUGIN'],
      warehouseTargets: ['SNOWFLAKE', 'BIGQUERY', 'DATABRICKS', 'REDSHIFT'],
      supportedSchemaImportFormats: ['SQL_DDL', 'DBT_MANIFEST', 'FLYWAY_SQL', 'LIQUIBASE_CHANGELOG'],
    });

    const onDialectChange = vi.fn();
    renderWithQueryClient(
      <>
        <NewProjectModal
          opened
          name="duck-proj"
          dialect="DUCKDB"
          onClose={vi.fn()}
          onNameChange={vi.fn()}
          onDialectChange={onDialectChange}
          onCreate={vi.fn()}
        />
        <DataSourceCardsSection
          workspace="duck-proj"
          dataSources={[{ id: 'duck', name: 'Local DuckDB', dialect: 'DUCKDB', ddlFiles: [] }]}
          tables={[]}
          tablesWithRulesCount={0}
          projectScope={{ hasScope: false, coreIds: new Set(), fkDepIds: new Set(), corePlusFkIds: new Set() }}
          canEdit
          onRefresh={vi.fn().mockResolvedValue(undefined)}
          onOpenUploadDdl={vi.fn()}
          onOpenLiveDb={vi.fn()}
        />
      </>
    );

    expect((await screen.findAllByText('DuckDB')).length).toBeGreaterThanOrEqual(1);
    expect(await screen.findByText('ACME_CUSTOM')).toBeInTheDocument();
  });

  it('supports dbt manifest, Flyway, Liquibase, and safe relative asset path in UploadDdlModal', () => {
    const onPasteNameChange = vi.fn();
    const onPasteSubmit = vi.fn();
    const onDropFiles = vi.fn();

    render(
      <MantineProvider env="test">
        <UploadDdlModal
          opened
          pasteName="schema.sql"
          pasteSql='{"nodes":{"model.demo.orders":{"name":"orders","columns":{}}}}'
          onClose={vi.fn()}
          onDropFiles={onDropFiles}
          onPasteNameChange={onPasteNameChange}
          onPasteSqlChange={vi.fn()}
          onPasteSubmit={onPasteSubmit}
        />
      </MantineProvider>
    );

    fireEvent.click(screen.getByText('dbt manifest'));
    expect(onPasteNameChange).toHaveBeenCalledWith('manifest.json');

    fireEvent.click(screen.getByText('Liquibase'));
    expect(onPasteNameChange).toHaveBeenCalledWith('changelog.xml');

    const relInput = screen.getByLabelText(/Relative asset path/i);
    fireEvent.change(relInput, { target: { value: '../escape' } });
    expect(screen.getByText(/Use a relative path without leading \/ or \.\. segments/i)).toBeVisible();
    expect(screen.getByRole('button', { name: /Parse & Save DDL/i })).toBeDisabled();

    fireEvent.change(relInput, { target: { value: 'changelogs/v1/' } });
    const submitBtn = screen.getByRole('button', { name: /Parse & Save DDL/i });
    expect(submitBtn).toBeEnabled();
    fireEvent.click(submitBtn);
    expect(onPasteSubmit).toHaveBeenCalledWith('changelogs/v1');
  });

  it('generates and downloads Warehouse DDL for Snowflake and Databricks via WarehouseDdlModal', async () => {
    const genSpy = vi.spyOn(api, 'generateWarehouseDdl').mockResolvedValue({
      target: 'SNOWFLAKE',
      fileName: 'shop-snowflake.sql',
      sqlScript:
        "CREATE TABLE IF NOT EXISTS PUBLIC.ORDERS (ID BIGINT);\nCOPY INTO PUBLIC.ORDERS FROM '@SDG_STAGE/orders.parquet';",
      statementsByTable: { ORDERS: 'CREATE TABLE ...' },
      tableCount: 1,
    });

    const createObjSpy = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:mock');
    const revokeSpy = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {});

    renderWithQueryClient(
      <WarehouseDdlModal
        opened
        onClose={vi.fn()}
        workspace="shop"
        dataSources={[{ id: 'pg', name: 'PG', dialect: 'POSTGRESQL', ddlFiles: [] }]}
      />
    );

    fireEvent.change(screen.getByLabelText('Schema (optional)'), { target: { value: 'PUBLIC' } });
    fireEvent.click(screen.getByRole('button', { name: 'Generate Warehouse DDL' }));

    await waitFor(() =>
      expect(genSpy).toHaveBeenCalledWith('shop', expect.objectContaining({ target: 'SNOWFLAKE', schema: 'PUBLIC' }))
    );
    const sqlOutput = await screen.findByTestId('warehouse-ddl-sql-output');
    expect(sqlOutput).toHaveTextContent(/COPY INTO PUBLIC\.ORDERS/);
    expect(sqlOutput).toHaveAttribute('tabindex', '0');
    expect(sqlOutput).toHaveAttribute('role', 'region');
    expect(sqlOutput).toHaveAttribute('aria-label', 'Generated Warehouse DDL SQL');
    expect(screen.getByText('1 table · shop-snowflake.sql')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: /Download shop-snowflake\.sql/i }));
    expect(createObjSpy).toHaveBeenCalledTimes(1);
    expect(revokeSpy).toHaveBeenCalledTimes(1);
  });

  it('renders DELTA/CDC/Document/ES formats, plugin format chips, and Warehouse DDL trigger in RunLauncherCard', async () => {
    vi.spyOn(api, 'getMetadata').mockResolvedValue({
      dialects: ['POSTGRESQL'],
      exportFormats: ['SQL', 'DELTA', 'CDC_DEBEZIUM', 'DOCUMENT_NDJSON', 'ELASTICSEARCH_BULK'],
      pluginExportFormats: ['CUSTOM_ARROW_PLUGIN'],
      warehouseTargets: ['SNOWFLAKE', 'BIGQUERY', 'DATABRICKS', 'REDSHIFT'],
      supportedSchemaImportFormats: ['SQL_DDL'],
    });
    const onFormatsChange = vi.fn();
    const onPluginFormatsChange = vi.fn();

    renderWithQueryClient(
      <RunLauncherCard
        workspace="shop"
        tables={[]}
        projectScope={{ hasScope: false, coreIds: new Set(), fkDepIds: new Set(), corePlusFkIds: new Set() }}
        canRun
        canEdit
        hasBlockingErrors={false}
        hasUnsavedChanges={false}
        validationIssues={[]}
        formats={['DELTA', 'CDC_DEBEZIUM']}
        onFormatsChange={onFormatsChange}
        pluginFormats={[]}
        onPluginFormatsChange={onPluginFormatsChange}
        generateBulkScripts={false}
        onGenerateBulkScriptsChange={vi.fn()}
        seedOverride={42}
        onSeedOverrideChange={vi.fn()}
        scopeMode="all"
        onScopeModeChange={vi.fn()}
        subsetTables={[]}
        onSubsetTablesChange={vi.fn()}
        includeChildTables={false}
        onIncludeChildTablesChange={vi.fn()}
        effectiveSources={[{ id: 'pg', name: 'PG', dialect: 'POSTGRESQL', ddlFiles: [] }]}
        targets={{}}
        onUpdateTarget={vi.fn()}
        onApplyFirstCredentialsToAll={vi.fn()}
        testResults={{}}
        testingDs={null}
        onTestTarget={vi.fn()}
        launching={false}
        onStartRun={vi.fn()}
      />
    );

    expect(screen.getByText('Delta Lake')).toBeVisible();
    expect(screen.getByText('Debezium CDC')).toBeVisible();
    expect(screen.getByText('Document NDJSON')).toBeVisible();
    expect(screen.getByText('Elasticsearch _bulk')).toBeVisible();
    expect(await screen.findByText('CUSTOM_ARROW_PLUGIN')).toBeVisible();

    fireEvent.click(screen.getByText('CUSTOM_ARROW_PLUGIN'));
    expect(onPluginFormatsChange).toHaveBeenCalledWith(['CUSTOM_ARROW_PLUGIN']);

    fireEvent.click(screen.getByRole('button', { name: 'Warehouse DDL' }));
    expect(await screen.findByText('Warehouse DDL & Load Script Generator')).toBeVisible();
  });

  it('displays ColumnTypeSpec badges in ColumnLedgerTable and maxSlicedWasserstein in QualityGatesSection', () => {
    const table: TableDef = {
      id: { dataSource: null, schema: 'PUBLIC', name: 'EVENTS' },
      columns: [
        {
          name: 'EMBEDDING',
          rawSqlType: 'VECTOR(128)',
          logicalType: 'VECTOR',
          typeSpec: { kind: 'VECTOR', vectorDimensions: 128, vectorElementType: 'FLOAT' },
          length: null,
          precision: null,
          scale: null,
          nullable: false,
          defaultExpression: null,
          identity: false,
          computed: false,
          temporal: false,
        },
      ],
      primaryKeyColumns: [],
      foreignKeys: [],
      checkConstraints: [],
    };
    const config: ProjectConfig = {
      name: 'demo',
      dialect: 'POSTGRESQL',
      seed: 42,
      defaultRows: 100,
      edgeCaseRate: 0,
      chunkCommitSize: 1000,
      ddlFiles: [],
      assertions: [{ name: 'SW2 check', table: 'PUBLIC.EVENTS', maxSlicedWasserstein: 0.25 }],
      tables: {},
    };
    const schema: SchemaResponse = {
      workspace: 'demo',
      dialect: 'POSTGRESQL',
      dataSources: [],
      tables: [table],
      plan: { insertOrder: [], deleteOrder: [], deferredCycleUpdates: [] },
      validationIssues: [],
      diff: null,
    };

    render(
      <MantineProvider env="test">
        <ColumnLedgerTable
          table={table}
          tableCfg={{}}
          filteredColumns={table.columns}
          pkColSet={new Set()}
          fkColSet={new Set()}
          correlatedByCol={new Map()}
          editingColName={null}
          focusedColName={null}
          isWideStudio
          canEdit
          onInspectColumn={vi.fn()}
          onClearFilters={vi.fn()}
        />
        <QualityGatesSection schema={schema} config={config} canEdit onConfigChange={vi.fn()} />
      </MantineProvider>
    );

    const colRegion = screen.getByRole('region', { name: 'Columns for EVENTS' });
    expect(within(colRegion).getByText('VECTOR(128)', { selector: '.mantine-Badge-label' })).toBeVisible();
    expect(screen.getByText('max SW2 <= 0.25')).toBeVisible();
  });
});
