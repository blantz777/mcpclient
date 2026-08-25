#!/usr/bin/env node
'use strict';

const fs = require('fs');
const path = require('path');

function fail(msg) {
  process.stderr.write('Error: ' + msg + '\n');
  process.exit(1);
}

const inputPath = process.argv[2];
const outputPath = process.argv[3];

if (!inputPath || !outputPath) {
  fail('Usage: node ua-tour-analyze.js <input.json> <output.json>');
}

let raw;
try {
  raw = fs.readFileSync(inputPath, 'utf8');
} catch (e) {
  fail('Could not read input file: ' + e.message);
}

let data;
try {
  data = JSON.parse(raw);
} catch (e) {
  fail('Could not parse input JSON: ' + e.message);
}

const nodes = Array.isArray(data.nodes) ? data.nodes : [];
const edges = Array.isArray(data.edges) ? data.edges : [];
const layers = Array.isArray(data.layers) ? data.layers : [];

// Build node index
const nodeById = new Map();
for (const n of nodes) {
  nodeById.set(n.id, n);
}

// Only consider edges whose endpoints are known nodes for structural metrics
// (some edges may point to class:... nodes not in the node list)
const validEdges = edges.filter(e => nodeById.has(e.source) && nodeById.has(e.target));

// A. Fan-In Ranking
const fanIn = new Map();
for (const n of nodes) fanIn.set(n.id, 0);
for (const e of validEdges) {
  fanIn.set(e.target, (fanIn.get(e.target) || 0) + 1);
}
const fanInRanking = [...fanIn.entries()]
  .map(([id, count]) => ({ id, fanIn: count, name: nodeById.get(id)?.name }))
  .sort((a, b) => b.fanIn - a.fanIn)
  .slice(0, 20);

// B. Fan-Out Ranking
const fanOut = new Map();
for (const n of nodes) fanOut.set(n.id, 0);
for (const e of validEdges) {
  fanOut.set(e.source, (fanOut.get(e.source) || 0) + 1);
}
const fanOutRanking = [...fanOut.entries()]
  .map(([id, count]) => ({ id, fanOut: count, name: nodeById.get(id)?.name }))
  .sort((a, b) => b.fanOut - a.fanOut)
  .slice(0, 20);

// Percentile helpers for entry point scoring
const fanOutValues = [...fanOut.values()].sort((a, b) => a - b);
const fanInValues = [...fanIn.values()].sort((a, b) => a - b);

function percentileThreshold(values, percentile) {
  if (values.length === 0) return 0;
  const idx = Math.floor(values.length * percentile);
  return values[Math.min(idx, values.length - 1)];
}

const fanOutTop10Threshold = percentileThreshold(fanOutValues, 0.9);
const fanInBottom25Threshold = percentileThreshold(fanInValues, 0.25);

// C. Entry Point Candidates
const ENTRY_FILENAMES = new Set([
  'index.ts', 'index.js', 'main.ts', 'main.js', 'app.ts', 'app.js',
  'server.ts', 'server.js', 'mod.rs', 'main.go', 'main.py', 'main.rs',
  'manage.py', 'app.py', 'wsgi.py', 'asgi.py', 'run.py', '__main__.py',
  'Application.java', 'Main.java', 'Program.cs', 'config.ru', 'index.php',
  'App.swift', 'Application.kt', 'main.cpp', 'main.c'
]);

function pathDepth(filePath) {
  if (!filePath) return Infinity;
  const parts = filePath.split('/').filter(Boolean);
  return parts.length - 1; // 0 = root file
}

const entryScores = [];
for (const n of nodes) {
  let score = 0;
  const fp = n.filePath || '';
  const base = path.basename(fp);

  if (n.type === 'document') {
    if (base === 'README.md' && pathDepth(fp) === 0) {
      score += 5;
    } else if (base.endsWith('.md') && pathDepth(fp) === 0) {
      score += 2;
    }
  } else {
    if (ENTRY_FILENAMES.has(base)) score += 3;
    if (pathDepth(fp) <= 1) score += 1;
    if ((fanOut.get(n.id) || 0) >= fanOutTop10Threshold && fanOutTop10Threshold > 0) score += 1;
    if ((fanIn.get(n.id) || 0) <= fanInBottom25Threshold) score += 1;
  }

  if (score > 0) {
    entryScores.push({ id: n.id, score, name: n.name, summary: n.summary });
  }
}
entryScores.sort((a, b) => b.score - a.score);
const entryPointCandidates = entryScores.slice(0, 5);

// D. BFS from top code entry point (skip document nodes)
const codeEntryCandidates = entryScores.filter(c => {
  const n = nodeById.get(c.id);
  return n && n.type !== 'document';
});
const bfsStart = codeEntryCandidates.length > 0 ? codeEntryCandidates[0].id : null;

const adjacency = new Map();
for (const n of nodes) adjacency.set(n.id, []);
for (const e of validEdges) {
  if (e.type === 'imports' || e.type === 'calls') {
    adjacency.get(e.source).push(e.target);
  }
}

let bfsTraversal = { startNode: null, order: [], depthMap: {}, byDepth: {} };
if (bfsStart) {
  const visited = new Set([bfsStart]);
  const order = [bfsStart];
  const depthMap = { [bfsStart]: 0 };
  const queue = [bfsStart];
  while (queue.length > 0) {
    const cur = queue.shift();
    const neighbors = adjacency.get(cur) || [];
    for (const nb of neighbors) {
      if (!visited.has(nb)) {
        visited.add(nb);
        depthMap[nb] = depthMap[cur] + 1;
        order.push(nb);
        queue.push(nb);
      }
    }
  }
  const byDepth = {};
  for (const [id, d] of Object.entries(depthMap)) {
    byDepth[d] = byDepth[d] || [];
    byDepth[d].push(id);
  }
  bfsTraversal = { startNode: bfsStart, order, depthMap, byDepth };
}

// E. Non-Code File Inventory
const nonCodeFiles = {
  documentation: [],
  infrastructure: [],
  data: [],
  config: []
};
for (const n of nodes) {
  const entry = { id: n.id, name: n.name, type: n.type, summary: n.summary };
  if (n.type === 'document') nonCodeFiles.documentation.push(entry);
  else if (['service', 'pipeline', 'resource'].includes(n.type)) nonCodeFiles.infrastructure.push(entry);
  else if (['table', 'schema', 'endpoint'].includes(n.type)) nonCodeFiles.data.push(entry);
  else if (n.type === 'config') nonCodeFiles.config.push(entry);
}

// F. Tightly Coupled Clusters
// Find bidirectional pairs first
const edgeSet = new Set(validEdges.map(e => `${e.source}=>${e.target}:${e.type}`));
function hasEdge(a, b, type) {
  return edgeSet.has(`${a}=>${b}:${type}`);
}

const pairEdgeCount = new Map(); // key "a|b" sorted -> count of edges between them (either direction)
for (const e of validEdges) {
  const key = [e.source, e.target].sort().join('|');
  pairEdgeCount.set(key, (pairEdgeCount.get(key) || 0) + 1);
}

const bidirectionalPairs = [];
for (const e of validEdges) {
  if (e.type === 'imports' || e.type === 'calls') {
    if (hasEdge(e.target, e.source, e.type)) {
      bidirectionalPairs.push([e.source, e.target]);
    }
  }
}

// Union-Find to group bidirectional pairs into initial clusters
const parent = new Map();
function find(x) {
  if (!parent.has(x)) parent.set(x, x);
  while (parent.get(x) !== x) {
    parent.set(x, parent.get(parent.get(x)));
    x = parent.get(x);
  }
  return x;
}
function union(a, b) {
  const ra = find(a), rb = find(b);
  if (ra !== rb) parent.set(ra, rb);
}
for (const [a, b] of bidirectionalPairs) {
  union(a, b);
}

let clusterGroups = new Map(); // root -> Set of node ids
for (const [a, b] of bidirectionalPairs) {
  const root = find(a);
  if (!clusterGroups.has(root)) clusterGroups.set(root, new Set());
  clusterGroups.get(root).add(a);
  clusterGroups.get(root).add(b);
}

// Expand: add nodes connecting to 2+ existing cluster members (undirected adjacency)
const undirectedAdj = new Map();
for (const n of nodes) undirectedAdj.set(n.id, new Set());
for (const e of validEdges) {
  undirectedAdj.get(e.source).add(e.target);
  undirectedAdj.get(e.target).add(e.source);
}

for (const [root, members] of clusterGroups) {
  let changed = true;
  while (changed && members.size < 5) {
    changed = false;
    for (const n of nodes) {
      if (members.has(n.id)) continue;
      let connections = 0;
      for (const m of members) {
        if (undirectedAdj.get(n.id).has(m)) connections++;
      }
      if (connections >= 2) {
        members.add(n.id);
        changed = true;
        if (members.size >= 5) break;
      }
    }
  }
}

const clusters = [...clusterGroups.values()]
  .map(set => {
    const nodeIds = [...set].slice(0, 5);
    let edgeCount = 0;
    for (const e of validEdges) {
      if (nodeIds.includes(e.source) && nodeIds.includes(e.target)) edgeCount++;
    }
    return { nodes: nodeIds, edgeCount };
  })
  .filter(c => c.nodes.length >= 2)
  .sort((a, b) => b.edgeCount - a.edgeCount)
  .slice(0, 10);

// G. Layer List
const layersOutput = {
  count: layers.length,
  list: layers.map(l => ({ id: l.id, name: l.name, description: l.description }))
};

// H. Node Summary Index
const nodeSummaryIndex = {};
for (const n of nodes) {
  nodeSummaryIndex[n.id] = { name: n.name, type: n.type, summary: n.summary };
}

const result = {
  scriptCompleted: true,
  entryPointCandidates,
  fanInRanking,
  fanOutRanking,
  bfsTraversal,
  nonCodeFiles,
  clusters,
  layers: layersOutput,
  nodeSummaryIndex,
  totalNodes: nodes.length,
  totalEdges: edges.length
};

try {
  fs.writeFileSync(outputPath, JSON.stringify(result, null, 2), 'utf8');
} catch (e) {
  fail('Could not write output file: ' + e.message);
}

process.exit(0);
