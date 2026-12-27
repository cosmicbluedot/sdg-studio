import { notifications } from '@mantine/notifications';
import { useState } from 'react';
import { api } from '../api';
import type { DialectType, ProjectConfig, SchemaDiff, SchemaResponse } from '../types';

interface UseLiveDbModalOptions {
  activeWs: string | null;
  schema: SchemaResponse | null;
  config: ProjectConfig | null;
  onDriftDetected: (diff: SchemaDiff) => void;
  onRefreshProject: () => Promise<void>;
}

export function useLiveDbModal({ activeWs, schema, config, onDriftDetected, onRefreshProject }: UseLiveDbModalOptions) {
  const [opened, setOpened] = useState(false);
  const [targetDs, setTargetDs] = useState<string | undefined>(undefined);
  const [url, setUrl] = useState('');
  const [user, setUser] = useState('');
  const [pass, setPass] = useState('');
  const [schemas, setSchemas] = useState('');
  const [discoveredSchemas, setDiscoveredSchemas] = useState<string[]>([]);
  const [discoveredTables, setDiscoveredTables] = useState<string[]>([]);
  const [selectedTables, setSelectedTables] = useState<string[]>([]);
  const [discovering, setDiscovering] = useState(false);
  const [busy, setBusy] = useState(false);

  function open(dsId?: string, dialect?: DialectType) {
    setTargetDs(dsId);
    setDiscoveredSchemas([]);
    setDiscoveredTables([]);
    const dsCfg = schema?.dataSources.find((d) => d.id === dsId);
    setSelectedTables(dsCfg?.includeTables ?? []);
    if (dsCfg?.jdbcUrl) {
      setUrl(dsCfg.jdbcUrl);
      const isLocalDemo = dsCfg.jdbcUrl.includes('sdg-postgres') || dsCfg.jdbcUrl.includes('sdg-mysql');
      setUser(isLocalDemo ? 'sdg' : '');
      setPass(isLocalDemo ? 'sdg_dev_password' : '');
      setSchemas((dsCfg.schemas ?? []).join(', '));
    } else if (dialect === 'POSTGRESQL') {
      setUrl('jdbc:postgresql://sdg-postgres:5432/sdg_demo');
      setUser('sdg');
      setPass('sdg_dev_password');
      setSchemas('shop');
    } else if (dialect === 'MYSQL') {
      setUrl('jdbc:mysql://sdg-mysql:3306/sdg_analytics?allowPublicKeyRetrieval=true&useSSL=false');
      setUser('sdg');
      setPass('sdg_dev_password');
      setSchemas('sdg_analytics');
    } else if (dialect === 'MARIADB') {
      setUrl('jdbc:mariadb://host:3306/app');
      setUser('sdg');
      setPass('');
      setSchemas('app');
    } else if (dialect === 'COCKROACHDB') {
      setUrl('jdbc:cockroachdb://host:26257/defaultdb');
      setUser('root');
      setPass('');
      setSchemas('public');
    } else if (dialect === 'DUCKDB') {
      setUrl('jdbc:duckdb::memory:');
      setUser('');
      setPass('');
      setSchemas('main');
    } else if (dialect === 'CLICKHOUSE') {
      setUrl('jdbc:clickhouse://host:8123/default');
      setUser('default');
      setPass('');
      setSchemas('default');
    } else if (dialect === 'SQL_SERVER') {
      setUrl('jdbc:sqlserver://sdg-mssql:1433;databaseName=master;encrypt=false');
      setUser('sa');
      setPass('');
      setSchemas('dbo');
    } else if (dialect === 'DB2_ZOS' || dialect === 'DB2_LUW') {
      setUrl('jdbc:db2://host:50000/DBNAME');
      setUser('db2inst1');
      setPass('');
      setSchemas('CORE');
    } else {
      setUrl('');
      setUser('');
      setPass('');
      setSchemas('');
    }
    setOpened(true);
  }

  async function discoverSchemasAction() {
    if (!url.trim()) return;
    setDiscovering(true);
    const dsDialect = schema?.dataSources.find((d) => d.id === targetDs)?.dialect ?? config?.dialect;
    try {
      const res = await api.discoverSchemas({
        jdbcUrl: url,
        username: user,
        password: pass,
        dialect: dsDialect,
      });
      if (res.error) {
        notifications.show({ title: 'Discovery failed', message: res.error, color: 'red' });
      } else {
        setDiscoveredSchemas(res.items);
        notifications.show({
          title: 'Schemas discovered',
          message: `Found ${res.items.length} schema(s) on target database`,
          color: 'indigo',
        });
      }
    } catch (e) {
      notifications.show({ title: 'Discovery failed', message: String(e), color: 'red' });
    } finally {
      setDiscovering(false);
    }
  }

  async function discoverTablesAction() {
    if (!url.trim()) return;
    setDiscovering(true);
    const dsDialect = schema?.dataSources.find((d) => d.id === targetDs)?.dialect ?? config?.dialect;
    const schemasList = schemas
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean);
    try {
      const res = await api.discoverTables({
        jdbcUrl: url,
        username: user,
        password: pass,
        dialect: dsDialect,
        schemas: schemasList,
      });
      if (res.error) {
        notifications.show({ title: 'Table discovery failed', message: res.error, color: 'red' });
      } else {
        setDiscoveredTables(res.items);
        notifications.show({
          title: 'Tables discovered',
          message: `Found ${res.items.length} table(s). Leave filter empty to introspect all, or pick a subset.`,
          color: 'indigo',
        });
      }
    } catch (e) {
      notifications.show({ title: 'Table discovery failed', message: String(e), color: 'red' });
    } finally {
      setDiscovering(false);
    }
  }

  async function runAction(mode: 'test' | 'introspect' | 'profile') {
    if (!activeWs) return;
    setBusy(true);
    const schemasList = schemas
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean);
    const dsDialect = schema?.dataSources.find((d) => d.id === targetDs)?.dialect ?? config?.dialect;

    try {
      if (mode === 'test') {
        const res = await api.testDb({ jdbcUrl: url, username: user, password: pass, dialect: dsDialect });
        notifications.show({
          title: res.connected ? 'Connection OK' : 'Connection Failed',
          message: res.connected ? `${res.productName} ${res.productVersion}` : (res.error ?? 'Failed'),
          color: res.connected ? 'teal' : 'red',
        });
      } else if (mode === 'introspect') {
        const res = await api.introspectLiveDb(activeWs, {
          jdbcUrl: url,
          username: user,
          password: pass,
          dialect: dsDialect,
          schemas: schemasList,
          dataSourceId: targetDs,
          includeTables: selectedTables,
        });
        if (res.diff?.hasChanges) onDriftDetected(res.diff);
        setOpened(false);
        await onRefreshProject();
        notifications.show({
          title: 'Introspected Live DB',
          message: `Found ${res.tables.length} tables`,
          color: 'teal',
        });
      } else {
        await api.profileLiveDb(activeWs, {
          jdbcUrl: url,
          username: user,
          password: pass,
          dialect: dsDialect,
          schemas: schemasList,
          dataSourceId: targetDs,
          includeTables: selectedTables,
        });
        setOpened(false);
        await onRefreshProject();
        notifications.show({
          title: 'Privacy-Safe Profiling Complete',
          message: 'Auto-suggested code sets, ranges & null rates saved to project YAML',
          color: 'teal',
        });
      }
    } catch (e) {
      notifications.show({ title: 'Database error', message: String(e), color: 'red' });
    } finally {
      setBusy(false);
    }
  }

  return {
    opened,
    setOpened,
    targetDs,
    url,
    setUrl,
    user,
    setUser,
    pass,
    setPass,
    schemas,
    setSchemas,
    discoveredSchemas,
    discoveredTables,
    setDiscoveredTables,
    selectedTables,
    setSelectedTables,
    discovering,
    busy,
    open,
    discoverSchemasAction,
    discoverTablesAction,
    runAction,
  };
}

export type LiveDbController = ReturnType<typeof useLiveDbModal>;
