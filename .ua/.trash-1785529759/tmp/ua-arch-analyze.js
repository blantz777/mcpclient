#!/usr/bin/env node
'use strict';

const fs = require('fs');
const path = require('path');

function main() {
  const inputPath = process.argv[2];
  const outputPath = process.argv[3];
  if (!inputPath || !outputPath) {
    console.error('Usage: node ua-arch-analyze.js <input.json> <output.json>');
    process.exit(1);
  }

  let input;
  try {
    input = JSON.parse(fs.readFileSync(inputPath, 'utf8'));
  } catch (e) {
    console.error('Failed to read/parse input JSON: ' + e.message);
    process.exit(1);
  }

  try {
    const result = analyze(input);
    fs.writeFileSync(outputPath, JSON.stringify(result, null, 2));
    process.exit(0);
  } catch (e) {
    console.error('Fatal error during analysis: ' + (e.stack || e.message));
    process.exit(1);
  }
}

function analyze(input) {
  const fileNodes = input.fileNodes || [];
  const importEdges = input.importEdges || [];
  const allEdges = input.allEdges || [];

  const nodeById = new Map();
  for (const n of fileNodes) nodeById.set(n.id, n);

  // A. Directory Grouping
  const filePaths = fileNodes.map(n => n.filePath || n.name || '');
  const commonPrefix = computeCommonPrefixDir(filePaths);
  const directoryGroups = {};
  const groupOfNode = new Map();

  const hasSubdirs = fileNodes.some(n => {
    let p = n.filePath || '';
    if (commonPrefix && p.startsWith(commonPrefix)) p = p.slice(commonPrefix.length);
    return p.includes('/');
  });

  for (const n of fileNodes) {
    let group;
    if (hasSubdirs) {
      let p = n.filePath || '';
      if (commonPrefix && p.startsWith(commonPrefix)) p = p.slice(commonPrefix.length);
      const parts = p.split('/').filter(Boolean);
      if (parts.length > 1) {
        group = parts[0];
      } else {
        // file directly under common prefix (or root) with no subdir
        group = commonPrefix ? '(root)' : '(root)';
      }
    } else {
      // flat structure - group by file type/extension pattern
      group = classifyFlatFile(n.filePath || n.name || '');
    }
    groupOfNode.set(n.id, group);
    if (!directoryGroups[group]) directoryGroups[group] = [];
    directoryGroups[group].push(n.id);
  }

  // B. Node Type Grouping
  const nodeTypeGroups = {};
  for (const n of fileNodes) {
    const t = n.type || 'file';
    if (!nodeTypeGroups[t]) nodeTypeGroups[t] = [];
    nodeTypeGroups[t].push(n.id);
  }

  // C. Import Adjacency Matrix
  const fileFanOut = {};
  const fileFanIn = {};
  const importAdj = new Map(); // id -> Set of imported ids
  for (const n of fileNodes) {
    fileFanOut[n.id] = 0;
    fileFanIn[n.id] = 0;
    importAdj.set(n.id, new Set());
  }
  for (const e of importEdges) {
    if (!nodeById.has(e.source) || !nodeById.has(e.target)) continue;
    fileFanOut[e.source] = (fileFanOut[e.source] || 0) + 1;
    fileFanIn[e.target] = (fileFanIn[e.target] || 0) + 1;
    importAdj.get(e.source).add(e.target);
  }

  const groupImportsTo = {}; // group -> Set(groups)
  const groupImportedByFrom = {}; // group -> Set(groups)
  for (const g of Object.keys(directoryGroups)) {
    groupImportsTo[g] = new Set();
    groupImportedByFrom[g] = new Set();
  }
  for (const e of importEdges) {
    if (!nodeById.has(e.source) || !nodeById.has(e.target)) continue;
    const gs = groupOfNode.get(e.source);
    const gt = groupOfNode.get(e.target);
    if (gs && gt && gs !== gt) {
      groupImportsTo[gs].add(gt);
      groupImportedByFrom[gt].add(gs);
    }
  }

  // D. Cross-Category Dependency Analysis
  const crossCategoryCounts = new Map(); // key: fromType|toType|edgeType -> count
  const nodeTypeOf = new Map();
  for (const n of fileNodes) nodeTypeOf.set(n.id, n.type || 'file');

  for (const e of allEdges) {
    const fromType = nodeTypeOf.get(e.source);
    const toType = nodeTypeOf.get(e.target);
    if (!fromType || !toType) continue; // skip edges touching non-file-node ids (e.g. class nodes)
    if (fromType === toType) continue; // focus on cross-category
    const key = fromType + '|' + toType + '|' + e.type;
    crossCategoryCounts.set(key, (crossCategoryCounts.get(key) || 0) + 1);
  }
  const crossCategoryEdges = [];
  for (const [key, count] of crossCategoryCounts.entries()) {
    const [fromType, toType, edgeType] = key.split('|');
    crossCategoryEdges.push({ fromType, toType, edgeType, count });
  }

  // E. Inter-Group Import Frequency
  const interGroupCounts = new Map(); // "from|to" -> count
  for (const e of importEdges) {
    if (!nodeById.has(e.source) || !nodeById.has(e.target)) continue;
    const gs = groupOfNode.get(e.source);
    const gt = groupOfNode.get(e.target);
    if (gs === gt) continue;
    const key = gs + '|' + gt;
    interGroupCounts.set(key, (interGroupCounts.get(key) || 0) + 1);
  }
  const interGroupImports = [];
  for (const [key, count] of interGroupCounts.entries()) {
    const [from, to] = key.split('|');
    interGroupImports.push({ from, to, count });
  }

  // F. Intra-Group Import Density
  const intraGroupDensity = {};
  for (const g of Object.keys(directoryGroups)) {
    let internalEdges = 0;
    let totalEdges = 0;
    for (const e of importEdges) {
      if (!nodeById.has(e.source) || !nodeById.has(e.target)) continue;
      const gs = groupOfNode.get(e.source);
      const gt = groupOfNode.get(e.target);
      if (gs !== g && gt !== g) continue;
      totalEdges++;
      if (gs === g && gt === g) internalEdges++;
    }
    intraGroupDensity[g] = {
      internalEdges,
      totalEdges,
      density: totalEdges > 0 ? round(internalEdges / totalEdges) : 0
    };
  }

  // G. Directory Pattern Matching
  const dirPatternMap = buildDirPatternMap();
  const patternMatches = {};
  for (const g of Object.keys(directoryGroups)) {
    const label = dirPatternMap[g.toLowerCase()];
    if (label) patternMatches[g] = label;
  }
  // Also file-level pattern overrides could refine, but we keep at group granularity per spec output.

  // H. Deployment Topology Detection
  const infraFiles = [];
  let hasDockerfile = false, hasCompose = false, hasK8s = false, hasTerraform = false, hasCI = false;
  for (const n of fileNodes) {
    const fp = n.filePath || '';
    const base = path.basename(fp);
    if (/^Dockerfile/i.test(base)) { hasDockerfile = true; infraFiles.push(fp); }
    else if (/^docker-compose/i.test(base)) { hasCompose = true; infraFiles.push(fp); }
    else if (/\.ya?ml$/i.test(base) && /(k8s|kubernetes|helm)/i.test(fp)) { hasK8s = true; infraFiles.push(fp); }
    else if (/\.tf$|\.tfvars$/i.test(base)) { hasTerraform = true; infraFiles.push(fp); }
    else if (/^\.github\/workflows\//.test(fp) || /^\.gitlab-ci\.yml$/i.test(base) || /^Jenkinsfile$/i.test(base)) { hasCI = true; infraFiles.push(fp); }
    else if (/^Makefile$/i.test(base)) { infraFiles.push(fp); }
  }

  // I. Data Pipeline Detection
  const schemaFiles = [];
  const migrationFiles = [];
  const dataModelFiles = [];
  const apiHandlerFiles = [];
  for (const n of fileNodes) {
    const fp = n.filePath || '';
    const base = path.basename(fp).toLowerCase();
    if (/\.sql$/.test(base) || /\.graphql$/.test(base) || /\.gql$/.test(base) || /\.proto$/.test(base)) schemaFiles.push(fp);
    if (/migrations?\//i.test(fp) && /\.sql$/.test(base)) migrationFiles.push(fp);
    const tags = n.tags || [];
    if (tags.includes('data-model') || /models?\//i.test(fp) || /pojo\//i.test(fp) || /entities?\//i.test(fp)) dataModelFiles.push(fp);
    if (tags.includes('api-handler') || /routes?\//i.test(fp) || /controllers?\//i.test(fp) || /endpoints?\//i.test(fp)) apiHandlerFiles.push(fp);
  }

  // J. Documentation Coverage
  const docFileBasenames = new Set();
  for (const n of fileNodes) {
    if ((n.type || '') === 'document') docFileBasenames.add(path.basename(n.filePath || '').toLowerCase());
  }
  let groupsWithDocs = 0;
  const totalGroups = Object.keys(directoryGroups).length;
  const undocumentedGroups = [];
  const docEdgesByTarget = new Set();
  for (const e of allEdges) {
    if (nodeTypeOf.get(e.source) === 'document') docEdgesByTarget.add(e.target);
  }
  for (const g of Object.keys(directoryGroups)) {
    const members = directoryGroups[g];
    const hasDocRef = members.some(id => docEdgesByTarget.has(id));
    const hasReadmeInGroup = members.some(id => {
      const n = nodeById.get(id);
      return n && (n.type === 'document');
    });
    if (hasDocRef || hasReadmeInGroup) groupsWithDocs++;
    else undocumentedGroups.push(g);
  }
  const coverageRatio = totalGroups > 0 ? round(groupsWithDocs / totalGroups) : 0;

  // K. Dependency Direction
  const dependencyDirection = [];
  const seenPairs = new Set();
  for (const e of interGroupImports) {
    const forward = interGroupCounts.get(e.from + '|' + e.to) || 0;
    const backward = interGroupCounts.get(e.to + '|' + e.from) || 0;
    const pairKey = [e.from, e.to].sort().join('|');
    if (seenPairs.has(pairKey)) continue;
    seenPairs.add(pairKey);
    if (forward > backward) {
      dependencyDirection.push({ dependent: e.from, dependsOn: e.to });
    } else if (backward > forward) {
      dependencyDirection.push({ dependent: e.to, dependsOn: e.from });
    }
  }

  // fileStats
  const filesPerGroup = {};
  for (const g of Object.keys(directoryGroups)) filesPerGroup[g] = directoryGroups[g].length;
  const nodeTypeCounts = {};
  for (const t of Object.keys(nodeTypeGroups)) nodeTypeCounts[t] = nodeTypeGroups[t].length;

  return {
    scriptCompleted: true,
    directoryGroups,
    nodeTypeGroups,
    crossCategoryEdges,
    interGroupImports,
    intraGroupDensity,
    patternMatches,
    deploymentTopology: {
      hasDockerfile,
      hasCompose,
      hasK8s,
      hasTerraform,
      hasCI,
      infraFiles
    },
    dataPipeline: {
      schemaFiles,
      migrationFiles,
      dataModelFiles,
      apiHandlerFiles
    },
    docCoverage: {
      groupsWithDocs,
      totalGroups,
      coverageRatio,
      undocumentedGroups
    },
    dependencyDirection,
    fileStats: {
      totalFileNodes: fileNodes.length,
      filesPerGroup,
      nodeTypeCounts
    },
    fileFanIn,
    fileFanOut
  };
}

function computeCommonPrefixDir(paths) {
  if (paths.length === 0) return '';
  const splitPaths = paths.map(p => p.split('/'));
  const minLen = Math.min(...splitPaths.map(p => p.length));
  let commonParts = [];
  for (let i = 0; i < minLen - 1; i++) { // -1 so we don't consume the filename itself
    const seg = splitPaths[0][i];
    if (splitPaths.every(p => p[i] === seg)) {
      commonParts.push(seg);
    } else {
      break;
    }
  }
  if (commonParts.length === 0) return '';
  return commonParts.join('/') + '/';
}

function classifyFlatFile(filePath) {
  const base = path.basename(filePath);
  if (/\.test\.|\.spec\.|^test_|_test\.go$|Test\.java$|_spec\.rb$|Test\.php$|Tests\.cs$/.test(base)) return 'test';
  if (/\.config\.|^config\./i.test(base)) return 'config';
  return 'root';
}

function round(x) {
  return Math.round(x * 100) / 100;
}

function buildDirPatternMap() {
  const map = {};
  const add = (names, label) => { for (const n of names) map[n.toLowerCase()] = label; };
  add(['routes', 'api', 'controllers', 'endpoints', 'handlers'], 'api');
  add(['services', 'core', 'lib', 'domain', 'logic'], 'service');
  add(['models', 'db', 'data', 'persistence', 'repository', 'entities'], 'data');
  add(['components', 'views', 'pages', 'ui', 'layouts', 'screens'], 'ui');
  add(['middleware', 'plugins', 'interceptors', 'guards'], 'middleware');
  add(['utils', 'helpers', 'common', 'shared', 'tools'], 'utility');
  add(['config', 'constants', 'env', 'settings'], 'config');
  add(['__tests__', 'test', 'tests', 'spec', 'specs'], 'test');
  add(['types', 'interfaces', 'schemas', 'contracts', 'dtos'], 'types');
  add(['hooks'], 'hooks');
  add(['store', 'state', 'reducers', 'actions', 'slices'], 'state');
  add(['assets', 'static', 'public'], 'assets');
  add(['migrations'], 'data');
  add(['management', 'commands'], 'config');
  add(['templatetags'], 'utility');
  add(['signals'], 'service');
  add(['serializers'], 'api');
  add(['cmd'], 'entry');
  add(['internal'], 'service');
  add(['pkg'], 'utility');
  add(['src/main/java'], 'service');
  add(['src/test/java'], 'test');
  add(['dto', 'request', 'response'], 'types');
  add(['entity'], 'data');
  add(['controller'], 'api');
  add(['routers'], 'api');
  add(['composables'], 'service');
  add(['blueprints'], 'api');
  add(['mailers', 'jobs', 'channels'], 'service');
  add(['bin'], 'entry');
  add(['docs', 'documentation', 'wiki'], 'documentation');
  add(['deploy', 'deployment', 'infra', 'infrastructure'], 'infrastructure');
  add(['.github', '.gitlab', '.circleci'], 'ci-cd');
  add(['k8s', 'kubernetes', 'helm', 'charts'], 'infrastructure');
  add(['terraform', 'tf'], 'infrastructure');
  add(['docker'], 'infrastructure');
  add(['sql', 'database', 'schema'], 'data');
  return map;
}

main();
