#!/usr/bin/env node
// Builds an adblock-rust resources.json (scriptlets + redirect resources) from a checkout of
// uBlock Origin, optionally merging Brave's own resources.json.
//
//   node scripts/build-ubo-resources.mjs <ublock-dir> <out.json> [brave-resources.json]
//
// uBO's sources are parsed statically with acorn and never executed: we read the
// `registerScriptlet(fn, { name, aliases, dependencies, requiresTrust })` calls and the
// source text of the referenced function and class declarations, including those imported
// from uBO's main code base (src/js/*.js).
//
// Scriptlets that uBO marks `requiresTrust` get permission bit 0 (value 1). The app parses
// uBO's own lists with that permission so `trusted-*` scriptlets (YouTube etc.) work, while
// third-party lists cannot use them.
import { readFileSync, writeFileSync, existsSync, readdirSync } from 'node:fs';
import { join, extname } from 'node:path';
import * as acorn from 'acorn';

const [, , uboDir, outPath, bravePath] = process.argv;
if (!uboDir || !outPath) {
  console.error('usage: build-ubo-resources.mjs <ublock-dir> <out.json> [brave-resources.json]');
  process.exit(2);
}

const b64 = (data) => Buffer.from(data).toString('base64');
const parse = (src) => acorn.parse(src, { ecmaVersion: 'latest', sourceType: 'module' });

/** Statically evaluates simple literals: strings, numbers, booleans, arrays and objects. */
function literal(node, idents) {
  switch (node.type) {
    case 'Literal': return node.value;
    case 'TemplateLiteral': return node.expressions.length === 0 ? node.quasis[0].value.cooked : undefined;
    case 'ArrayExpression': return node.elements.map((e) => (e ? literal(e, idents) : undefined));
    case 'ObjectExpression': {
      const o = {};
      for (const p of node.properties) {
        if (p.type !== 'Property') continue;
        const key = p.key.type === 'Identifier' ? p.key.name : p.key.value;
        o[key] = literal(p.value, idents);
      }
      return o;
    }
    case 'Identifier': return idents ? { ref: node.name } : undefined;
    default: return undefined;
  }
}

function walk(node, visit) {
  if (!node || typeof node.type !== 'string') return;
  visit(node);
  for (const key of Object.keys(node)) {
    const v = node[key];
    if (Array.isArray(v)) v.forEach((c) => c && typeof c.type === 'string' && walk(c, visit));
    else if (v && typeof v.type === 'string') walk(v, visit);
  }
}

// ---- Scriptlets -----------------------------------------------------------------------------
const resDir = join(uboDir, 'src/js/resources');
const functions = new Map(); // identifier -> source text
const registrations = []; // { fnIdent, details }
/** The source of the top-level function or class named `name` in a module, if any. */
function declarationIn(path, name) {
  if (!existsSync(path)) return undefined;
  const src = readFileSync(path, 'utf8');
  for (let stmt of parse(src).body) {
    if (stmt.type === 'ExportNamedDeclaration' && stmt.declaration) stmt = stmt.declaration;
    if ((stmt.type === 'FunctionDeclaration' || stmt.type === 'ClassDeclaration') && stmt.id?.name === name) {
      return src.slice(stmt.start, stmt.end);
    }
  }
  return undefined;
}
for (const file of readdirSync(resDir).filter((f) => f.endsWith('.js'))) {
  const src = readFileSync(join(resDir, file), 'utf8');
  const ast = parse(src);
  // Code from uBO's main code base exposed as scriptlets (jsonpath.fn, urlskip.fn, ...):
  //   import { urlSkip } from '../urlskip.js'; registerScriptlet(urlSkip, ...)
  //   import { JSONPath as __JSONPath__ } from '../jsonpath.js'; export const JSONPath = __JSONPath__;
  const imported = new Map(); // local name -> source text
  for (let stmt of ast.body) {
    if (stmt.type === 'ImportDeclaration' && stmt.source.value.startsWith('../')) {
      for (const s of stmt.specifiers) {
        if (s.type !== 'ImportSpecifier') continue;
        const source = declarationIn(join(resDir, stmt.source.value), s.imported.name);
        if (!source) { console.error(`warning: ${s.imported.name} not found in ${stmt.source.value}`); continue; }
        imported.set(s.local.name, source);
        if (s.local.name === s.imported.name) functions.set(s.local.name, source);
      }
    }
    if (stmt.type === 'ExportNamedDeclaration' && stmt.declaration) stmt = stmt.declaration;
    if ((stmt.type === 'FunctionDeclaration' || stmt.type === 'ClassDeclaration') && stmt.id) {
      functions.set(stmt.id.name, src.slice(stmt.start, stmt.end));
    }
    if (stmt.type === 'VariableDeclaration') {
      for (const d of stmt.declarations) {
        if (d.id.type === 'Identifier' && d.init?.type === 'Identifier' && imported.has(d.init.name)) {
          functions.set(d.id.name, imported.get(d.init.name));
        }
      }
    }
  }
  walk(ast, (n) => {
    if (n.type === 'CallExpression' && n.callee.type === 'Identifier' && n.callee.name === 'registerScriptlet'
        && n.arguments.length >= 2 && n.arguments[0].type === 'Identifier') {
      registrations.push({ fnIdent: n.arguments[0].name, details: literal(n.arguments[1], true) });
    }
    // Older form: builtinScriptlets.push({ name, fn: ident, dependencies, requiresTrust })
    if (n.type === 'CallExpression' && n.callee.type === 'MemberExpression'
        && n.callee.property?.name === 'push' && n.callee.object?.type === 'Identifier'
        && /Scriptlets$/.test(n.callee.object.name) && n.arguments[0]?.type === 'ObjectExpression') {
      const details = literal(n.arguments[0], true);
      if (details?.fn?.ref) registrations.push({ fnIdent: details.fn.ref, details });
    }
  });
}

const nameOfFn = new Map(registrations.map((r) => [r.fnIdent, r.details?.name]));
const out = [];
const seen = new Set();
const add = (res) => {
  if (!res.name || seen.has(res.name)) return;
  seen.add(res.name);
  out.push(res);
};

let skipped = 0;
for (const { fnIdent, details } of registrations) {
  const source = functions.get(fnIdent);
  if (!details?.name || !source) { skipped++; continue; }
  const deps = (details.dependencies ?? [])
    .map((d) => (typeof d === 'string' ? d : d?.ref ? nameOfFn.get(d.ref) : undefined))
    .filter(Boolean);
  add({
    name: details.name,
    aliases: (details.aliases ?? []).filter((a) => typeof a === 'string'),
    kind: { mime: details.name.endsWith('.js') ? 'application/javascript' : 'fn/javascript' },
    content: b64(source),
    dependencies: deps,
    permission: details.requiresTrust === true ? 1 : 0,
  });
}
const scriptletCount = out.length;

// ---- Redirect resources ---------------------------------------------------------------------
const MIME = {
  '.gif': 'image/gif', '.png': 'image/png', '.js': 'application/javascript', '.css': 'text/css',
  '.html': 'text/html', '.json': 'application/json', '.mp3': 'audio/mp3', '.mp4': 'video/mp4',
  '.txt': 'text/plain', '.xml': 'text/xml', '.vtt': 'text/plain',
};
const redirectAst = parse(readFileSync(join(uboDir, 'src/js/redirect-resources.js'), 'utf8'));
walk(redirectAst, (n) => {
  if (n.type !== 'NewExpression' || n.callee.name !== 'Map' || n.arguments[0]?.type !== 'ArrayExpression') return;
  for (const entry of n.arguments[0].elements) {
    const pair = entry && literal(entry, false);
    if (!Array.isArray(pair) || typeof pair[0] !== 'string') continue;
    const [name, props] = pair;
    const file = join(uboDir, 'src/web_accessible_resources', name);
    if (!existsSync(file)) continue;
    const alias = props?.alias;
    add({
      name,
      aliases: Array.isArray(alias) ? alias : alias ? [alias] : [],
      kind: { mime: MIME[extname(name)] ?? 'application/octet-stream' },
      content: b64(readFileSync(file)),
    });
  }
});

const redirectCount = out.length - scriptletCount;
// resources.json only ever comes from the APK: if uBO changes how it registers scriptlets or
// redirects, writing an empty file would strip +js() fixes (YouTube etc.) from every user.
if (scriptletCount < 100 || redirectCount < 20) {
  console.error(`error: found only ${scriptletCount} scriptlets and ${redirectCount} redirect resources in ${uboDir}; ${outPath} not written`);
  process.exit(1);
}

if (bravePath && existsSync(bravePath)) {
  for (const r of JSON.parse(readFileSync(bravePath, 'utf8'))) add(r);
}

writeFileSync(outPath, JSON.stringify(out));
console.error(`resources: ${scriptletCount} scriptlets (${skipped} skipped), ${out.length - scriptletCount} others -> ${outPath}`);
