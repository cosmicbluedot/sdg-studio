import { formatTableId, type TableDef } from '../../types';

export const STAR_HUB_MIN_IN_DEGREE = 12;

export interface ErGraphIndex {
  tableById: Map<string, TableDef>;
  parentsByTable: Map<string, string[]>;
  childrenByTable: Map<string, string[]>;
  neighborsByTable: Map<string, Set<string>>;
  connectedColsByTable: Map<string, Set<string>>;
  inDegreeByTable: Map<string, number>;
  starHubIds: Set<string>;
}

/**
 * Builds an O(V + E) graph index for fast lineage traversal, star-hub detection,
 * and zero-allocation hover neighbor highlighting across 500-3,000+ table catalogs.
 */
export function buildErGraphIndex(tables: TableDef[]): ErGraphIndex {
  const tableById = new Map<string, TableDef>();
  const parentSets = new Map<string, Set<string>>();
  const childSets = new Map<string, Set<string>>();
  const neighborsByTable = new Map<string, Set<string>>();
  const connectedColsByTable = new Map<string, Set<string>>();

  const ensureSets = (id: string) => {
    if (!parentSets.has(id)) parentSets.set(id, new Set());
    if (!childSets.has(id)) childSets.set(id, new Set());
    if (!neighborsByTable.has(id)) neighborsByTable.set(id, new Set([id]));
  };

  const addCol = (id: string, colName: string) => {
    let cols = connectedColsByTable.get(id);
    if (!cols) {
      cols = new Set();
      connectedColsByTable.set(id, cols);
    }
    cols.add(colName.toUpperCase());
  };

  for (const t of tables) {
    const id = formatTableId(t.id);
    tableById.set(id, t);
    ensureSets(id);
  }

  for (const t of tables) {
    const childId = formatTableId(t.id);
    for (const fk of t.foreignKeys) {
      const parentId = formatTableId(fk.targetTable);
      for (const c of fk.sourceColumns) addCol(childId, c);
      for (const c of fk.targetColumns) addCol(parentId, c);

      if (parentId === childId || !tableById.has(parentId)) continue;
      ensureSets(parentId);
      parentSets.get(childId)!.add(parentId);
      childSets.get(parentId)!.add(childId);
      neighborsByTable.get(childId)!.add(parentId);
      neighborsByTable.get(parentId)!.add(childId);
    }
  }

  const parentsByTable = new Map<string, string[]>();
  const childrenByTable = new Map<string, string[]>();
  const inDegreeByTable = new Map<string, number>();
  const starHubIds = new Set<string>();

  for (const id of tableById.keys()) {
    const parents = Array.from(parentSets.get(id) ?? []);
    const children = Array.from(childSets.get(id) ?? []);
    parentsByTable.set(id, parents);
    childrenByTable.set(id, children);
    const inDeg = children.length;
    inDegreeByTable.set(id, inDeg);
    if (inDeg >= STAR_HUB_MIN_IN_DEGREE) {
      starHubIds.add(id);
    }
  }

  return {
    tableById,
    parentsByTable,
    childrenByTable,
    neighborsByTable,
    connectedColsByTable,
    inDegreeByTable,
    starHubIds,
  };
}

/**
 * Directional Dual-BFS lineage cone from `anchorId`.
 * Walks upstream parents up to `hops` and downstream children up to `hops` independently
 * so lateral siblings sharing a parent are never pulled into the slice.
 * Upstream traversal includes referenced Star Hubs without expanding through them.
 */
export function computeLineageCone(
  index: ErGraphIndex,
  anchorId: string,
  hops: 1 | 2,
  starHubOverride?: Set<string>
): Set<string> {
  const result = new Set<string>();
  if (!index.tableById.has(anchorId)) return result;
  result.add(anchorId);

  const hubs = starHubOverride ?? index.starHubIds;

  // Upstream BFS (parents)
  const upVisited = new Set<string>([anchorId]);
  let upFrontier: string[] = [anchorId];
  for (let depth = 0; depth < hops && upFrontier.length > 0; depth++) {
    const nextFrontier: string[] = [];
    for (const current of upFrontier) {
      if (current !== anchorId && hubs.has(current)) continue;
      for (const parent of index.parentsByTable.get(current) ?? []) {
        result.add(parent);
        if (!upVisited.has(parent)) {
          upVisited.add(parent);
          if (!hubs.has(parent)) nextFrontier.push(parent);
        }
      }
    }
    upFrontier = nextFrontier;
  }

  // Downstream BFS (children)
  const downVisited = new Set<string>([anchorId]);
  let downFrontier: string[] = [anchorId];
  for (let depth = 0; depth < hops && downFrontier.length > 0; depth++) {
    const nextFrontier: string[] = [];
    for (const current of downFrontier) {
      if (current !== anchorId && hubs.has(current)) continue;
      for (const child of index.childrenByTable.get(current) ?? []) {
        result.add(child);
        if (!downVisited.has(child)) {
          downVisited.add(child);
          if (!hubs.has(child)) nextFrontier.push(child);
        }
      }
    }
    downFrontier = nextFrontier;
  }

  return result;
}

/** Computes weakly connected components across a subset of nodes, ignoring edges to excluded hubs. */
export function computeWeakComponents(
  nodeIds: string[],
  parentsByTable: Map<string, string[]>,
  childrenByTable: Map<string, string[]>
): string[][] {
  const allowed = new Set(nodeIds);
  const visited = new Set<string>();
  const components: string[][] = [];

  for (const start of nodeIds) {
    if (visited.has(start)) continue;
    const comp: string[] = [];
    const queue: string[] = [start];
    visited.add(start);
    let head = 0;
    while (head < queue.length) {
      const curr = queue[head++];
      comp.push(curr);
      for (const p of parentsByTable.get(curr) ?? []) {
        if (allowed.has(p) && !visited.has(p)) {
          visited.add(p);
          queue.push(p);
        }
      }
      for (const c of childrenByTable.get(curr) ?? []) {
        if (allowed.has(c) && !visited.has(c)) {
          visited.add(c);
          queue.push(c);
        }
      }
    }
    components.push(comp);
  }

  components.sort((a, b) => b.length - a.length);
  return components;
}
