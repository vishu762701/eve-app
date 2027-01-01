import crypto from "node:crypto";
import { createRequire } from "node:module";
import fs from "node:fs";
import path from "node:path";
import { pathToFileURL } from "node:url";

const require = createRequire(import.meta.url);
const ts = require("typescript");

export const FILE_MAX_BYTES = 80_000;
export const FILE_MAX_LINES = 1_800;
export const METHOD_MAX_LINES = 150;
export const D1_MAX_BINDS = 100;

export function countPhysicalLines(buf) {
  if (buf.length === 0) return 0;
  let count = 1;
  for (let i = 0; i < buf.length; i++) {
    if (buf[i] === 0x0a) count++;
  }
  if (buf[buf.length - 1] === 0x0a) count--;
  return Math.max(1, count);
}

export function listBackendProductionTs(repoRoot) {
  const srcRoot = path.join(repoRoot, "backend", "src");
  const out = [];
  if (!fs.existsSync(srcRoot)) {
    throw new Error(`Missing backend production source root: ${srcRoot}`);
  }
  function walk(dir) {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true }).sort((a, b) => a.name.localeCompare(b.name))) {
      const full = path.join(dir, entry.name);
      if (entry.isDirectory()) walk(full);
      else if (entry.name.endsWith(".ts") && !entry.name.endsWith(".d.ts")) {
        out.push(path.relative(repoRoot, full).replace(/\\/g, "/"));
      }
    }
  }
  walk(srcRoot);
  return out.sort();
}

function getEnclosingRouteLabel(node, sf) {
  const parent = node.parent;
  if (ts.isCallExpression(parent) && ts.isPropertyAccessExpression(parent.expression)) {
    const method = parent.expression.name.text;
    const args = parent.arguments;
    if (["get", "post", "put", "delete", "patch", "all", "use", "on"].includes(method) && args.length >= 1) {
      const first = args[0];
      if (ts.isStringLiteralLike(first)) {
        return `route:${method.toUpperCase()} ${first.text}`;
      }
    }
  }
  return null;
}

function getCallableName(node, _sf, localCbIndex) {
  if (ts.isFunctionDeclaration(node)) {
    return { name: node.name ? node.name.text : "<anonymous_fn>", kind: "function" };
  }
  if (ts.isMethodDeclaration(node)) {
    return { name: node.name.getText(_sf), kind: "method" };
  }
  if (ts.isConstructorDeclaration(node)) {
    return { name: "constructor", kind: "constructor" };
  }
  if (ts.isGetAccessorDeclaration(node)) {
    return { name: `get:${node.name.getText(_sf)}`, kind: "getter" };
  }
  if (ts.isSetAccessorDeclaration(node)) {
    return { name: `set:${node.name.getText(_sf)}`, kind: "setter" };
  }
  if (ts.isClassStaticBlockDeclaration(node)) {
    return { name: "<static>", kind: "static_block" };
  }
  const route = getEnclosingRouteLabel(node, _sf);
  if (route) return { name: route, kind: ts.isArrowFunction(node) ? "route_arrow" : "route_fn" };

  if (ts.isVariableDeclaration(node.parent) && ts.isIdentifier(node.parent.name)) {
    return { name: node.parent.name.text, kind: ts.isArrowFunction(node) ? "arrow" : "function_expr" };
  }
  if (ts.isPropertyAssignment(node.parent)) {
    return { name: node.parent.name.getText(_sf), kind: ts.isArrowFunction(node) ? "arrow" : "function_expr" };
  }
  if (ts.isBinaryExpression(node.parent) && node.parent.operatorToken.kind === ts.SyntaxKind.EqualsToken) {
    return { name: node.parent.left.getText(_sf).slice(0, 60), kind: ts.isArrowFunction(node) ? "arrow" : "function_expr" };
  }
  return { name: `<callback#${localCbIndex}>`, kind: ts.isArrowFunction(node) ? "arrow" : "function_expr" };
}

function getScopePrefix(stack) {
  return stack.length > 0 ? `${stack.join(".")}#` : "";
}

function collectBindingNames(bindingName, out = []) {
  if (!bindingName) return out;
  if (ts.isIdentifier(bindingName)) {
    out.push(bindingName.text);
  } else if (ts.isObjectBindingPattern(bindingName) || ts.isArrayBindingPattern(bindingName)) {
    for (const el of bindingName.elements) {
      if (ts.isBindingElement(el)) collectBindingNames(el.name, out);
    }
  }
  return out;
}

function unwrapExpr(expr) {
  let cur = expr;
  while (
    cur &&
    (ts.isParenthesizedExpression(cur) || ts.isAsExpression(cur) || ts.isSatisfiesExpression(cur) || ts.isNonNullExpression(cur))
  ) {
    cur = cur.expression;
  }
  return cur;
}

function evalStaticFromScopes(expr, envStack) {
  const e = unwrapExpr(expr);
  if (!e) return null;
  if (ts.isStringLiteralLike(e)) return e.text;
  if (ts.isNoSubstitutionTemplateLiteral(e)) return e.text;
  if (ts.isBinaryExpression(e) && e.operatorToken.kind === ts.SyntaxKind.PlusToken) {
    const l = evalStaticFromScopes(e.left, envStack);
    const r = evalStaticFromScopes(e.right, envStack);
    if (l !== null && r !== null) return l + r;
    return null;
  }
  if (ts.isIdentifier(e)) {
    for (let i = envStack.length - 1; i >= 0; i--) {
      if (envStack[i].has(e.text)) {
        const entry = envStack[i].get(e.text);
        return entry.kind === "const" ? entry.value : null;
      }
    }
    return null;
  }
  return null;
}

function evalNumericFromScopes(expr, envStack) {
  const e = unwrapExpr(expr);
  if (!e) return null;
  if (ts.isNumericLiteral(e)) {
    const n = Number(e.text);
    return Number.isSafeInteger(n) && n >= 0 ? n : null;
  }
  if (ts.isIdentifier(e)) {
    for (let i = envStack.length - 1; i >= 0; i--) {
      if (envStack[i].has(e.text)) {
        const entry = envStack[i].get(e.text);
        return entry.kind === "const_num" ? entry.numValue : null;
      }
    }
  }
  return null;
}

function tryEvalStaticSql(expr, evalStatic) {
  if (!expr) return { kind: "dynamic", sql: null, raw: "", expr_hash: crypto.createHash("sha256").update("").digest("hex").slice(0, 16) };
  const s = evalStatic(expr);
  if (s !== null) {
    return { kind: "static", sql: s, raw: s, expr_hash: null };
  }
  const e = unwrapExpr(expr);
  if (e !== expr) {
    return tryEvalStaticSql(e, evalStatic);
  }
  const fullText = expr.getText();
  const exprHash = crypto.createHash("sha256").update(fullText).digest("hex").slice(0, 16);
  return { kind: "dynamic", sql: null, raw: fullText.slice(0, 240), expr_hash: exprHash };
}

function normalizeSqlShape(expr, sf) {
  const e = unwrapExpr(expr);
  if (!e) return "";
  let raw;
  if (ts.isStringLiteralLike(e) || ts.isNoSubstitutionTemplateLiteral(e)) {
    raw = e.text;
  } else if (ts.isTemplateExpression(e)) {
    raw = e.head.text + e.templateSpans.map((sp) => "${...}" + sp.literal.text).join("");
  } else {
    raw = e.getText(sf);
  }
  return raw.replace(/\s+/g, " ").trim();
}

function countBindPlaceholders(sql) {
  if (!sql) return 0;
  let cleaned = "";
  let inSingle = false;
  let inDouble = false;
  let inBacktick = false;
  let inBracket = false;
  let inLineComment = false;
  let inBlockComment = false;
  for (let i = 0; i < sql.length; i++) {
    const ch = sql[i];
    const next = sql[i + 1];
    if (inLineComment) {
      if (ch === "\n") inLineComment = false;
      continue;
    }
    if (inBlockComment) {
      if (ch === "*" && next === "/") {
        inBlockComment = false;
        i++;
      }
      continue;
    }
    if (inSingle) {
      if (ch === "'" && next === "'") i++;
      else if (ch === "'") inSingle = false;
      continue;
    }
    if (inDouble) {
      if (ch === '"' && next === '"') i++;
      else if (ch === '"') inDouble = false;
      continue;
    }
    if (inBacktick) {
      if (ch === "`" && next === "`") i++;
      else if (ch === "`") inBacktick = false;
      continue;
    }
    if (inBracket) {
      if (ch === "]") inBracket = false;
      continue;
    }
    if (ch === "-" && next === "-") {
      inLineComment = true;
      i++;
      continue;
    }
    if (ch === "/" && next === "*") {
      inBlockComment = true;
      i++;
      continue;
    }
    if (ch === "'") {
      inSingle = true;
      continue;
    }
    if (ch === '"') {
      inDouble = true;
      continue;
    }
    if (ch === "`") {
      inBacktick = true;
      continue;
    }
    if (ch === "[") {
      inBracket = true;
      continue;
    }
    cleaned += ch;
  }

  // Exact SQLite sqlite3_bind_parameter_count semantics:
  // - `?NNN`: occupies slot NNN (NNN == 0 is invalid/unsupported)
  // - `?`: occupies maxSlot + 1
  // - `:name`, `@name`, `$name`: first unique occurrence occupies maxSlot + 1
  let maxSlot = 0;
  const namedSlots = new Map();
  const re = /\?(\d+)|\?|::|([:@$][A-Za-z_][A-Za-z0-9_]*)/g;
  let m;
  while ((m = re.exec(cleaned)) !== null) {
    if (m[0] === "::") continue;
    if (m[1] !== undefined) {
      const idx = Number(m[1]);
      if (!Number.isSafeInteger(idx) || idx < 1) {
        throw new Error(`Unsupported or invalid SQLite bind parameter '?${m[1]}'`);
      }
      if (idx > maxSlot) maxSlot = idx;
    } else if (m[2] !== undefined) {
      const name = m[2];
      if (!namedSlots.has(name)) {
        maxSlot += 1;
        namedSlots.set(name, maxSlot);
      }
    } else {
      maxSlot += 1;
    }
  }
  return maxSlot;
}

const READ_ONLY_COLLECTION_METHODS = new Set([
  "map",
  "filter",
  "slice",
  "concat",
  "join",
  "some",
  "every",
  "find",
  "findIndex",
  "includes",
  "indexOf",
  "lastIndexOf",
  "forEach",
  "reduce",
  "reduceRight",
  "flat",
  "flatMap",
  "values",
  "keys",
  "entries",
  "has",
  "get",
  "toString",
  "toLocaleString",
  "at",
  "toSorted",
  "toReversed",
  "toSpliced",
  "with",
]);

const NON_GROWING_MUTATORS = new Set(["sort", "reverse", "fill", "pop", "shift", "delete"]);

function createAbsState(params = []) {
  return {
    nextGroupId: 1,
    groups: new Map(), // groupId -> { bound: number | null, evidence: string, originParam: string | null, paramExtra: number }
    vars: new Map(), // varName -> { groupIds: Set<number>, varCap: number | null, varCapEvidence: string | null }
    numConsts: new Map(), // constName -> number
    numBounds: new Map(), // varName -> { bound: number, evidence: string }
    hasMoreVars: new Map(), // boolVar -> { arr: string, capVar: string }
    queryResults: new Map(), // queryResVar -> { bound: number, evidence: string }
    paramSet: new Set(params.flatMap((p) => collectBindingNames(p.name))),
  };
}

function normMinBound(info) {
  return info && Number.isSafeInteger(info.minBound) && info.minBound >= 0 ? info.minBound : 0;
}

function allocGroup(state, info) {
  const gid = state.nextGroupId++;
  state.groups.set(gid, {
    bound: info.bound ?? null,
    minBound: normMinBound(info),
    evidence: info.evidence || "unresolved",
    originParam: info.originParam ?? null,
    paramExtra: info.paramExtra ?? 0,
  });
  return gid;
}

function cloneAbsState(state) {
  const groups = new Map();
  for (const [gid, g] of state.groups) groups.set(gid, { ...g });
  const vars = new Map();
  for (const [k, v] of state.vars) {
    vars.set(k, {
      groupIds: new Set(v.groupIds),
      varCap: v.varCap,
      varCapEvidence: v.varCapEvidence,
    });
  }
  const numBounds = new Map();
  for (const [k, v] of state.numBounds) numBounds.set(k, { ...v });
  const hasMoreVars = new Map();
  for (const [k, v] of state.hasMoreVars) hasMoreVars.set(k, { ...v });
  const queryResults = new Map();
  for (const [k, v] of state.queryResults) queryResults.set(k, { ...v });
  return {
    nextGroupId: state.nextGroupId,
    groups,
    vars,
    numConsts: new Map(state.numConsts),
    numBounds,
    hasMoreVars,
    queryResults,
    paramSet: new Set(state.paramSet),
  };
}

function joinGroupInfo(a, b) {
  if (!a) return b ? { ...b, minBound: normMinBound(b) } : { bound: null, minBound: 0, evidence: "unresolved", originParam: null, paramExtra: 0 };
  if (!b) return { ...a, minBound: normMinBound(a) };
  const minBound = Math.min(normMinBound(a), normMinBound(b));
  if (a.bound !== null && b.bound !== null) {
    return a.bound >= b.bound ? { ...a, minBound } : { ...b, minBound };
  }
  if (a.bound === null && b.bound === null && a.originParam && a.originParam === b.originParam) {
    return {
      bound: null,
      minBound,
      originParam: a.originParam,
      paramExtra: Math.max(a.paramExtra || 0, b.paramExtra || 0),
      evidence: a.paramExtra >= b.paramExtra ? a.evidence : b.evidence,
    };
  }
  if (a.bound === 0 && b.bound === null && b.originParam) return { ...b, minBound };
  if (b.bound === 0 && a.bound === null && a.originParam) return { ...a, minBound };
  if (a.bound === null) return { bound: null, minBound, evidence: a.evidence, originParam: null, paramExtra: 0 };
  return { bound: null, minBound, evidence: b.evidence, originParam: null, paramExtra: 0 };
}

function combineAdditiveInfo(a, b, label = "add") {
  if (!a || !b) return { bound: null, minBound: 0, evidence: `unresolved_${label}`, originParam: null, paramExtra: 0 };
  const minBound = normMinBound(a) + normMinBound(b);
  if (a.bound !== null && b.bound !== null) {
    const total = a.bound + b.bound;
    return { bound: total, minBound, evidence: `${label}:${total}`, originParam: null, paramExtra: 0 };
  }
  if (a.originParam && b.bound !== null) {
    const extra = (a.paramExtra || 0) + b.bound;
    return { bound: null, minBound, originParam: a.originParam, paramExtra: extra, evidence: `param:${a.originParam}+${extra}` };
  }
  if (b.originParam && a.bound !== null) {
    const extra = (b.paramExtra || 0) + a.bound;
    return { bound: null, minBound, originParam: b.originParam, paramExtra: extra, evidence: `param:${b.originParam}+${extra}` };
  }
  const reason = a.bound === null ? a.evidence : b.evidence;
  return { bound: null, minBound, evidence: `unresolved_${label}(${reason})`, originParam: null, paramExtra: 0 };
}

function getVarGroupMax(state, entry) {
  if (!entry || entry.groupIds.size === 0) {
    return { bound: null, minBound: 0, evidence: "unresolved", originParam: null, paramExtra: 0 };
  }
  let acc = null;
  for (const gid of entry.groupIds) {
    const g = state.groups.get(gid) || { bound: null, minBound: 0, evidence: "unresolved", originParam: null, paramExtra: 0 };
    acc = acc ? joinGroupInfo(acc, g) : { ...g, minBound: normMinBound(g) };
  }
  return acc;
}

function readVarInfo(state, name) {
  const entry = state.vars.get(name);
  if (!entry) {
    if (state.paramSet.has(name)) {
      return { bound: null, minBound: 0, evidence: `param:${name}`, originParam: name, paramExtra: 0 };
    }
    return { bound: null, minBound: 0, evidence: `unresolved:${name}`, originParam: null, paramExtra: 0 };
  }
  const gMax = getVarGroupMax(state, entry);
  if (entry.varCap !== null && (gMax.bound === null || entry.varCap < gMax.bound)) {
    return {
      bound: entry.varCap,
      minBound: Math.min(normMinBound(gMax), entry.varCap),
      evidence: entry.varCapEvidence || `guard:${name}<=${entry.varCap}`,
      originParam: null,
      paramExtra: 0,
    };
  }
  return gMax;
}

function ensureVarEntry(state, name) {
  if (!state.vars.has(name)) {
    const info = state.paramSet.has(name)
      ? { bound: null, evidence: `param:${name}`, originParam: name, paramExtra: 0 }
      : { bound: null, evidence: `unresolved:${name}`, originParam: null, paramExtra: 0 };
    const gid = allocGroup(state, info);
    state.vars.set(name, { groupIds: new Set([gid]), varCap: null, varCapEvidence: null });
  }
  return state.vars.get(name);
}

function invalidateHasMoreFor(state, name) {
  for (const [k, hm] of state.hasMoreVars) {
    if (hm.arr === name || hm.capVar === name) state.hasMoreVars.delete(k);
  }
}

function invalidateHasMoreForGroups(state, gids) {
  for (const [k, hm] of state.hasMoreVars) {
    const ae = state.vars.get(hm.arr);
    if (ae && [...ae.groupIds].some((g) => gids.has(g))) {
      state.hasMoreVars.delete(k);
    }
  }
}

function mutateVarGroups(state, name, mutatorFn, minMode = "reset") {
  const entry = ensureVarEntry(state, name);
  const gids = entry.groupIds;
  const isMayAlias = gids.size > 1;
  for (const gid of gids) {
    const prev = state.groups.get(gid) || { bound: null, minBound: 0, evidence: "unresolved", originParam: null, paramExtra: 0 };
    const next = mutatorFn(prev, gid);
    let nextMin;
    if (typeof minMode === "function") {
      nextMin = isMayAlias ? normMinBound(prev) : minMode(prev, next, gid);
    } else if (minMode === "preserve") {
      nextMin = normMinBound(prev);
    } else if (minMode === "take") {
      nextMin = normMinBound(next);
    } else {
      nextMin = 0;
    }
    state.groups.set(gid, { ...next, minBound: nextMin >= 0 && Number.isSafeInteger(nextMin) ? nextMin : 0 });
  }
  // Update or invalidate varCap on any variable that may alias any mutated group.
  for (const [, other] of state.vars) {
    if (other.varCap === null) continue;
    let intersects = false;
    for (const gid of other.groupIds) {
      if (gids.has(gid)) {
        intersects = true;
        break;
      }
    }
    if (intersects) {
      const updated = mutatorFn(
        { bound: other.varCap, evidence: other.varCapEvidence || "guard", originParam: null, paramExtra: 0 },
        -1
      );
      if (updated.bound !== null) {
        other.varCap = updated.bound;
        other.varCapEvidence = updated.evidence;
      } else {
        other.varCap = null;
        other.varCapEvidence = null;
      }
    }
  }
  invalidateHasMoreForGroups(state, gids);
}

function applyGuardCap(state, name, capBound, evidence) {
  if (!Number.isSafeInteger(capBound) || capBound < 0) return;
  const entry = ensureVarEntry(state, name);
  if (entry.groupIds.size === 1) {
    const [gid] = entry.groupIds;
    const prev = state.groups.get(gid);
    if (!prev || prev.bound === null || capBound < prev.bound) {
      state.groups.set(gid, { bound: capBound, minBound: Math.min(normMinBound(prev), capBound), evidence, originParam: null, paramExtra: 0 });
    }
  } else {
    if (entry.varCap === null || capBound < entry.varCap) {
      entry.varCap = capBound;
      entry.varCapEvidence = evidence;
    }
  }
}

function joinAbsStates(a, b) {
  if (!a) return b ? cloneAbsState(b) : null;
  if (!b) return cloneAbsState(a);
  const nextGroupId = Math.max(a.nextGroupId, b.nextGroupId);
  const groups = new Map();
  const allGids = new Set([...a.groups.keys(), ...b.groups.keys()]);
  for (const gid of allGids) {
    const ga = a.groups.get(gid);
    const gb = b.groups.get(gid);
    if (ga && gb) groups.set(gid, joinGroupInfo(ga, gb));
    else groups.set(gid, { ...(ga || gb) });
  }
  const vars = new Map();
  const allVars = new Set([...a.vars.keys(), ...b.vars.keys()]);
  for (const k of allVars) {
    const va = a.vars.get(k);
    const vb = b.vars.get(k);
    if (va && vb) {
      const mergedGids = new Set([...va.groupIds, ...vb.groupIds]);
      let varCap = null;
      let varCapEvidence = null;
      const ba = va.varCap !== null ? va.varCap : getVarGroupMax(a, va).bound;
      const bb = vb.varCap !== null ? vb.varCap : getVarGroupMax(b, vb).bound;
      if ((va.varCap !== null || vb.varCap !== null) && ba !== null && bb !== null) {
        varCap = Math.max(ba, bb);
        varCapEvidence = ba >= bb ? (va.varCapEvidence || `cond_max:${k}<=${varCap}`) : (vb.varCapEvidence || `cond_max:${k}<=${varCap}`);
      }
      vars.set(k, { groupIds: mergedGids, varCap, varCapEvidence });
    } else {
      const v = va || vb;
      vars.set(k, { groupIds: new Set(v.groupIds), varCap: v.varCap, varCapEvidence: v.varCapEvidence });
    }
  }
  const numConsts = new Map();
  for (const [k, v] of a.numConsts) {
    if (b.numConsts.get(k) === v) numConsts.set(k, v);
  }
  const numBounds = new Map();
  for (const [k, va] of a.numBounds) {
    const vb = b.numBounds.get(k);
    if (vb) {
      numBounds.set(k, va.bound >= vb.bound ? { ...va } : { ...vb });
    }
  }
  const hasMoreVars = new Map();
  for (const [k, va] of a.hasMoreVars) {
    const vb = b.hasMoreVars.get(k);
    if (vb && vb.arr === va.arr && vb.capVar === va.capVar) hasMoreVars.set(k, { ...va });
  }
  const queryResults = new Map();
  for (const [k, va] of a.queryResults) {
    const vb = b.queryResults.get(k);
    if (vb) queryResults.set(k, va.bound >= vb.bound ? { ...va } : { ...vb });
  }
  return { nextGroupId, groups, vars, numConsts, numBounds, hasMoreVars, queryResults, paramSet: new Set(a.paramSet) };
}

function getNumericUpperBound(expr, state) {
  const e = unwrapExpr(expr);
  if (!e) return null;
  if (ts.isNumericLiteral(e)) {
    const n = Number(e.text);
    return Number.isSafeInteger(n) && n >= 0 ? { bound: n, evidence: `lit:${n}` } : null;
  }
  if (ts.isIdentifier(e)) {
    if (state.numConsts.has(e.text)) {
      const n = state.numConsts.get(e.text);
      return { bound: n, evidence: `const:${e.text}=${n}` };
    }
    if (state.numBounds.has(e.text)) {
      return state.numBounds.get(e.text);
    }
    return null;
  }
  if (ts.isCallExpression(e)) {
    const callee = unwrapExpr(e.expression);
    if (
      ts.isPropertyAccessExpression(callee) &&
      ts.isIdentifier(callee.expression) &&
      callee.expression.text === "Math" &&
      callee.name.text === "min"
    ) {
      let minLit = null;
      for (const arg of e.arguments) {
        const nb = getNumericUpperBound(arg, state);
        if (nb !== null && (minLit === null || nb.bound < minLit)) minLit = nb.bound;
      }
      if (minLit !== null) return { bound: minLit, evidence: `math_min<=${minLit}` };
    }
  }
  return null;
}

function extractGuardEffects(cond, state) {
  const empty = () => ({ caps: [], dynamicCaps: [] });
  const merge = (a, b) => ({ caps: [...a.caps, ...b.caps], dynamicCaps: [...a.dynamicCaps, ...b.dynamicCaps] });

  function analyze(expr) {
    const e = unwrapExpr(expr);
    if (!e) return { whenTrue: empty(), whenFalse: empty() };
    if (ts.isPrefixUnaryExpression(e) && e.operator === ts.SyntaxKind.ExclamationToken) {
      const inner = analyze(e.operand);
      return { whenTrue: inner.whenFalse, whenFalse: inner.whenTrue };
    }
    if (ts.isBinaryExpression(e)) {
      const op = e.operatorToken.kind;
      if (op === ts.SyntaxKind.AmpersandAmpersandToken) {
        const l = analyze(e.left);
        const r = analyze(e.right);
        return { whenTrue: merge(l.whenTrue, r.whenTrue), whenFalse: empty() };
      }
      if (op === ts.SyntaxKind.BarBarToken) {
        const l = analyze(e.left);
        const r = analyze(e.right);
        return { whenTrue: empty(), whenFalse: merge(l.whenFalse, r.whenFalse) };
      }

      // Normalize `x.length OP rhs` or `lhs OP x.length`
      let target = null;
      let prop = null;
      let boundExpr = null;
      let normOp = op;

      const left = unwrapExpr(e.left);
      const right = unwrapExpr(e.right);
      const isLenProp = (node) =>
        ts.isPropertyAccessExpression(node) &&
        (node.name.text === "length" || node.name.text === "size") &&
        ts.isIdentifier(unwrapExpr(node.expression));

      if (isLenProp(left)) {
        target = unwrapExpr(left.expression).text;
        prop = left.name.text;
        boundExpr = right;
      } else if (isLenProp(right)) {
        target = unwrapExpr(right.expression).text;
        prop = right.name.text;
        boundExpr = left;
        if (op === ts.SyntaxKind.LessThanToken) normOp = ts.SyntaxKind.GreaterThanToken;
        else if (op === ts.SyntaxKind.LessThanEqualsToken) normOp = ts.SyntaxKind.GreaterThanEqualsToken;
        else if (op === ts.SyntaxKind.GreaterThanToken) normOp = ts.SyntaxKind.LessThanToken;
        else if (op === ts.SyntaxKind.GreaterThanEqualsToken) normOp = ts.SyntaxKind.LessThanEqualsToken;
      }

      if (target && prop) {
        const nb = getNumericUpperBound(boundExpr, state);
        if (nb === null) {
          return {
            whenTrue: { caps: [], dynamicCaps: [target] },
            whenFalse: { caps: [], dynamicCaps: [target] },
          };
        }
        const n = nb.bound;
        if (normOp === ts.SyntaxKind.GreaterThanToken) {
          return {
            whenTrue: empty(),
            whenFalse: { caps: [{ name: target, prop, op: "gt", maxBound: n, rawBound: n, evidence: `${prop}_gt:${target}<=${n}` }], dynamicCaps: [] },
          };
        }
        if (normOp === ts.SyntaxKind.GreaterThanEqualsToken) {
          const strictCap = Math.max(0, n - 1);
          return {
            whenTrue: empty(),
            whenFalse: { caps: [{ name: target, prop, op: "gte", maxBound: strictCap, rawBound: n, evidence: `${prop}_gte:${target}<=${strictCap}` }], dynamicCaps: [] },
          };
        }
        if (normOp === ts.SyntaxKind.LessThanToken) {
          const strictCap = Math.max(0, n - 1);
          return {
            whenTrue: { caps: [{ name: target, prop, op: "lt", maxBound: strictCap, rawBound: n, evidence: `${prop}_lt:${target}<=${strictCap}` }], dynamicCaps: [] },
            whenFalse: empty(),
          };
        }
        if (normOp === ts.SyntaxKind.LessThanEqualsToken) {
          return {
            whenTrue: { caps: [{ name: target, prop, op: "lte", maxBound: n, rawBound: n, evidence: `${prop}_lte:${target}<=${n}` }], dynamicCaps: [] },
            whenFalse: empty(),
          };
        }
        if (normOp === ts.SyntaxKind.EqualsEqualsEqualsToken || normOp === ts.SyntaxKind.EqualsEqualsToken) {
          return {
            whenTrue: { caps: [{ name: target, prop, op: "eq", maxBound: n, rawBound: n, evidence: `${prop}_eq:${target}<=${n}` }], dynamicCaps: [] },
            whenFalse: empty(),
          };
        }
      }
    }
    return { whenTrue: empty(), whenFalse: empty() };
  }

  return analyze(cond);
}

function applyGuardEffect(state, eff) {
  if (!state || !eff) return;
  for (const cap of eff.caps) {
    applyGuardCap(state, cap.name, cap.maxBound, cap.evidence);
  }
}

function checkDbQueryLimitVar(expr) {
  let cur = unwrapExpr(expr);
  if (ts.isAwaitExpression(cur)) cur = unwrapExpr(cur.expression);
  if (cur && ts.isCallExpression(cur) && ts.isPropertyAccessExpression(cur.expression) && cur.expression.name.text === "all") {
    cur = unwrapExpr(cur.expression.expression);
  }
  if (cur && ts.isCallExpression(cur) && ts.isPropertyAccessExpression(cur.expression) && cur.expression.name.text === "bind") {
    const bindArgs = cur.arguments;
    const prepCall = unwrapExpr(cur.expression.expression);
    if (prepCall && ts.isCallExpression(prepCall) && ts.isPropertyAccessExpression(prepCall.expression) && prepCall.expression.name.text === "prepare") {
      const lastArg = bindArgs.length > 0 ? unwrapExpr(bindArgs[bindArgs.length - 1]) : null;
      if (lastArg && ts.isIdentifier(lastArg)) {
        return lastArg.text;
      }
    }
  }
  return null;
}

const INDIRECT_MUTATOR_METHODS = new Set(["push", "unshift", "splice", "pop", "shift", "delete", "clear"]);
const ALL_SHRINK_OR_MUTATOR_METHODS = new Set(["push", "unshift", "splice", "pop", "shift", "delete", "clear"]);

function isLengthPropAccess(node) {
  if (!node) return false;
  if (ts.isPropertyAccessExpression(node)) return node.name.text === "length";
  if (ts.isElementAccessExpression(node)) {
    const arg = unwrapExpr(node.argumentExpression);
    return arg && ts.isStringLiteralLike(arg) && arg.text === "length";
  }
  return false;
}

function getMemberCallName(callee) {
  if (ts.isPropertyAccessExpression(callee)) return { name: callee.name.text, recvNode: unwrapExpr(callee.expression), isBracket: false };
  if (ts.isElementAccessExpression(callee)) {
    const arg = unwrapExpr(callee.argumentExpression);
    if (arg && ts.isStringLiteralLike(arg)) {
      return { name: arg.text, recvNode: unwrapExpr(callee.expression), isBracket: true };
    }
  }
  return null;
}

function resetVarMinBound(state, name) {
  const entry = state.vars.get(name);
  if (!entry) return;
  for (const gid of entry.groupIds) {
    const prev = state.groups.get(gid);
    if (prev && normMinBound(prev) > 0) {
      state.groups.set(gid, { ...prev, minBound: 0 });
    }
  }
}

function collectMutatedVarsInSubtree(node, includeShrinking = false) {
  const mutated = new Set();
  function walk(cur) {
    if (!cur) return;
    if (ts.isCallExpression(cur)) {
      const mc = getMemberCallName(unwrapExpr(cur.expression));
      if (mc) {
        const { name: m, recvNode: recv } = mc;
        const skipNonGrowing = !includeShrinking && NON_GROWING_MUTATORS.has(m);
        if (ts.isIdentifier(recv) && !READ_ONLY_COLLECTION_METHODS.has(m) && !skipNonGrowing) {
          mutated.add(recv.text);
        }
        // Object.assign(target, ...)
        if (m === "assign" && ts.isIdentifier(recv) && recv.text === "Object" && cur.arguments.length >= 1) {
          const target = unwrapExpr(cur.arguments[0]);
          if (target && ts.isIdentifier(target)) mutated.add(target.text);
        }
        // arr.push.apply(target, ...) / Array.prototype.pop.call(target, ...)
        if (
          (m === "apply" || m === "call") &&
          ts.isPropertyAccessExpression(recv) &&
          INDIRECT_MUTATOR_METHODS.has(recv.name.text) &&
          cur.arguments.length >= 1
        ) {
          const target = unwrapExpr(cur.arguments[0]);
          if (target && ts.isIdentifier(target)) mutated.add(target.text);
        }
        // Reflect.apply(fn, target, args)
        if (
          m === "apply" &&
          ts.isIdentifier(recv) &&
          recv.text === "Reflect" &&
          cur.arguments.length >= 2
        ) {
          const fnArg = unwrapExpr(cur.arguments[0]);
          const target = unwrapExpr(cur.arguments[1]);
          if (
            target &&
            ts.isIdentifier(target) &&
            (!fnArg ||
              (ts.isPropertyAccessExpression(fnArg) && INDIRECT_MUTATOR_METHODS.has(fnArg.name.text)) ||
              ts.isIdentifier(fnArg))
          ) {
            mutated.add(target.text);
          }
        }
        if (includeShrinking && !READ_ONLY_COLLECTION_METHODS.has(m)) {
          for (const a of cur.arguments) {
            const ae = unwrapExpr(a);
            if (ae && ts.isIdentifier(ae)) mutated.add(ae.text);
          }
        }
      } else if (includeShrinking) {
        for (const a of cur.arguments) {
          const ae = unwrapExpr(a);
          if (ae && ts.isIdentifier(ae)) mutated.add(ae.text);
        }
      }
    }
    if (
      ts.isBinaryExpression(cur) &&
      (cur.operatorToken.kind === ts.SyntaxKind.EqualsToken ||
        (includeShrinking && cur.operatorToken.kind >= ts.SyntaxKind.FirstCompoundAssignment && cur.operatorToken.kind <= ts.SyntaxKind.LastCompoundAssignment)) &&
      isLengthPropAccess(unwrapExpr(cur.left)) &&
      ts.isIdentifier(unwrapExpr(unwrapExpr(cur.left).expression))
    ) {
      mutated.add(unwrapExpr(unwrapExpr(cur.left).expression).text);
    }
    if (
      includeShrinking &&
      (ts.isPrefixUnaryExpression(cur) || ts.isPostfixUnaryExpression(cur)) &&
      (cur.operator === ts.SyntaxKind.PlusPlusToken || cur.operator === ts.SyntaxKind.MinusMinusToken) &&
      isLengthPropAccess(unwrapExpr(cur.operand)) &&
      ts.isIdentifier(unwrapExpr(unwrapExpr(cur.operand).expression))
    ) {
      mutated.add(unwrapExpr(unwrapExpr(cur.operand).expression).text);
    }
    if (
      ts.isBinaryExpression(cur) &&
      cur.operatorToken.kind === ts.SyntaxKind.EqualsToken &&
      ts.isElementAccessExpression(unwrapExpr(cur.left)) &&
      ts.isIdentifier(unwrapExpr(unwrapExpr(cur.left).expression))
    ) {
      mutated.add(unwrapExpr(unwrapExpr(cur.left).expression).text);
    }
    ts.forEachChild(cur, walk);
  }
  walk(node);
  return mutated;
}

function collectReassignedVarsInSubtree(node) {
  const reassigned = new Set();
  function walk(cur) {
    if (!cur) return;
    if (
      cur !== node &&
      (ts.isFunctionDeclaration(cur) || ts.isFunctionExpression(cur) || ts.isArrowFunction(cur))
    ) {
      return;
    }
    if (
      ts.isBinaryExpression(cur) &&
      cur.operatorToken.kind === ts.SyntaxKind.EqualsToken &&
      ts.isIdentifier(unwrapExpr(cur.left))
    ) {
      reassigned.add(unwrapExpr(cur.left).text);
    }
    ts.forEachChild(cur, walk);
  }
  walk(node);
  return reassigned;
}

function collectMutatedGroupsInLoop(loopBody, state) {
  const mutatedNames = collectMutatedVarsInSubtree(loopBody);
  const aliasEdges = []; // [lhsName, rhsName]
  function extractAliasSources(expr) {
    const e = unwrapExpr(expr);
    if (!e) return [];
    if (ts.isIdentifier(e)) return [e.text];
    if (ts.isConditionalExpression(e)) {
      return [...extractAliasSources(e.whenTrue), ...extractAliasSources(e.whenFalse)];
    }
    if (ts.isBinaryExpression(e)) {
      const op = e.operatorToken.kind;
      if (op === ts.SyntaxKind.BarBarToken || op === ts.SyntaxKind.QuestionQuestionToken) {
        return [...extractAliasSources(e.left), ...extractAliasSources(e.right)];
      }
      if (op === ts.SyntaxKind.AmpersandAmpersandToken || op === ts.SyntaxKind.CommaToken) {
        return extractAliasSources(e.right);
      }
    }
    return [];
  }
  function walkAliases(cur) {
    if (!cur) return;
    if (ts.isVariableDeclaration(cur) && ts.isIdentifier(cur.name) && cur.initializer) {
      for (const src of extractAliasSources(cur.initializer)) aliasEdges.push([cur.name.text, src]);
    } else if (
      ts.isBinaryExpression(cur) &&
      cur.operatorToken.kind === ts.SyntaxKind.EqualsToken &&
      ts.isIdentifier(unwrapExpr(cur.left))
    ) {
      const lhs = unwrapExpr(cur.left).text;
      for (const src of extractAliasSources(cur.right)) aliasEdges.push([lhs, src]);
    }
    ts.forEachChild(cur, walkAliases);
  }
  walkAliases(loopBody);

  // Back-propagate mutation through local aliases until fixed point.
  const expandedNames = new Set(mutatedNames);
  let changed = true;
  while (changed) {
    changed = false;
    for (const [lhs, rhs] of aliasEdges) {
      if (expandedNames.has(lhs) && !expandedNames.has(rhs)) {
        expandedNames.add(rhs);
        changed = true;
      }
    }
  }
  const mutatedGids = new Set();
  for (const nm of expandedNames) {
    const entry = state.vars.get(nm);
    if (entry) {
      for (const g of entry.groupIds) mutatedGids.add(g);
    }
  }
  return mutatedGids;
}

function collectBlockScopedNames(stmts) {
  const names = new Set();
  if (!stmts) return names;
  for (const st of stmts) {
    if (ts.isVariableStatement(st)) {
      const flags = st.declarationList.flags;
      const isBlockScoped = (flags & (ts.NodeFlags.Let | ts.NodeFlags.Const)) !== 0;
      if (isBlockScoped) {
        for (const decl of st.declarationList.declarations) {
          for (const nm of collectBindingNames(decl.name)) names.add(nm);
        }
      }
    } else if (ts.isClassDeclaration(st) && st.name) {
      names.add(st.name.text);
    }
  }
  return names;
}

function snapshotBindings(state, names) {
  const snap = new Map();
  for (const nm of names) {
    snap.set(nm, {
      hasVar: state.vars.has(nm),
      varEntry: state.vars.has(nm)
        ? {
            groupIds: new Set(state.vars.get(nm).groupIds),
            varCap: state.vars.get(nm).varCap,
            varCapEvidence: state.vars.get(nm).varCapEvidence,
          }
        : null,
      hasConst: state.numConsts.has(nm),
      numConst: state.numConsts.get(nm),
      hasNumBound: state.numBounds.has(nm),
      numBound: state.numBounds.has(nm) ? { ...state.numBounds.get(nm) } : null,
      hasMore: state.hasMoreVars.has(nm),
      hasMoreVal: state.hasMoreVars.has(nm) ? { ...state.hasMoreVars.get(nm) } : null,
      hasQueryRes: state.queryResults.has(nm),
      queryRes: state.queryResults.has(nm) ? { ...state.queryResults.get(nm) } : null,
    });
  }
  return snap;
}

function clearBindings(state, names) {
  for (const nm of names) {
    state.vars.delete(nm);
    state.numConsts.delete(nm);
    state.numBounds.delete(nm);
    state.hasMoreVars.delete(nm);
    state.queryResults.delete(nm);
  }
}

function restoreBindings(state, snap) {
  if (!state || !snap) return;
  for (const [nm, saved] of snap) {
    if (saved.hasVar) {
      state.vars.set(nm, {
        groupIds: new Set(saved.varEntry.groupIds),
        varCap: saved.varEntry.varCap,
        varCapEvidence: saved.varEntry.varCapEvidence,
      });
    } else {
      state.vars.delete(nm);
    }
    if (saved.hasConst) state.numConsts.set(nm, saved.numConst);
    else state.numConsts.delete(nm);
    if (saved.hasNumBound) state.numBounds.set(nm, { ...saved.numBound });
    else state.numBounds.delete(nm);
    if (saved.hasMore) state.hasMoreVars.set(nm, { ...saved.hasMoreVal });
    else state.hasMoreVars.delete(nm);
    if (saved.hasQueryRes) state.queryResults.set(nm, { ...saved.queryRes });
    else state.queryResults.delete(nm);
  }
}

function joinSiteBoundInfo(prev, next) {
  if (!prev) return next;
  if (!next) return prev;
  const minBound = Math.min(normMinBound(prev), normMinBound(next));
  if (prev.bound !== null && next.bound !== null) {
    const pick = next.bound >= prev.bound ? next : prev;
    return { ...pick, minBound };
  }
  if (prev.bound === null && next.bound === null && prev.originParam && prev.originParam === next.originParam) {
    const pick = (next.paramExtra || 0) >= (prev.paramExtra || 0) ? next : prev;
    return { ...pick, minBound };
  }
  if (prev.bound === null) return { ...prev, minBound };
  return { ...next, minBound };
}

function collectFunctionScopeFacts(fnBody, params = []) {
  const siteBounds = new Map(); // bind CallExpression node -> { bound, minBound, evidence, originParam, paramExtra }
  const callSiteBounds = new Map(); // CallExpression node -> Array<{ bound, minBound, evidence, originParam, paramExtra }>

  function recordBindCall(bindCall, state) {
    let total = 0;
    let totalMin = 0;
    let totalOrigin = null;
    let totalExtra = 0;
    const evParts = [];
    let resolved = true;
    for (const arg of bindCall.arguments) {
      if (!ts.isSpreadElement(arg)) continue;
      const info = evalExprBound(arg.expression, state);
      totalMin += normMinBound(info);
      if (info.bound !== null) {
        total += info.bound;
        evParts.push(info.evidence);
      } else if (info.originParam && !totalOrigin) {
        totalOrigin = info.originParam;
        totalExtra += info.paramExtra || 0;
        evParts.push(info.evidence);
      } else {
        resolved = false;
        evParts.push(info.evidence);
        // Still keep summing minBound for remaining spread arguments!
      }
    }
    let rec;
    if (!resolved) {
      rec = { bound: null, minBound: totalMin, evidence: evParts.join("+") || "unresolved", originParam: null, paramExtra: 0 };
    } else if (totalOrigin) {
      rec = {
        bound: null,
        minBound: totalMin,
        evidence: evParts.join("+") || `param:${totalOrigin}`,
        originParam: totalOrigin,
        paramExtra: totalExtra + total,
      };
    } else {
      rec = { bound: total, minBound: totalMin, evidence: evParts.join("+") || "no_spread", originParam: null, paramExtra: 0 };
    }
    siteBounds.set(bindCall, joinSiteBoundInfo(siteBounds.get(bindCall), rec));
  }

  function evalArgsDelta(args, state, label) {
    let total = 0;
    let minTotal = 0;
    let resolved = true;
    const parts = [];
    for (const arg of args) {
      if (ts.isSpreadElement(arg)) {
        const info = evalExprBound(arg.expression, state);
        minTotal += normMinBound(info);
        if (info.bound === null) {
          resolved = false;
          parts.push(`unresolved_${label}(${info.evidence})`);
        } else {
          total += info.bound;
          parts.push(info.evidence);
        }
      } else {
        evalExprBound(arg, state);
        total += 1;
        minTotal += 1;
      }
    }
    return {
      delta: resolved ? total : null,
      minDelta: minTotal,
      evidence: parts.join("+"),
    };
  }

  function inspectInlineCallback(cbNode, state, isPerElement = false, iterBound = null) {
    if (!cbNode) return;
    if (!(ts.isArrowFunction(cbNode) || ts.isFunctionExpression(cbNode))) return;
    if (!cbNode.body) return;
    if (isPerElement) {
      // Handle `.forEach(cb)` identically to a loop over the receiver.
      const bodyStmt = ts.isBlock(cbNode.body) ? cbNode.body : ts.factory.createExpressionStatement(cbNode.body);
      execLoop(bodyStmt, iterBound, new Set(), state, false);
      return;
    }
    // For `.map`/`.filter`/etc., conservatively invalidate any outer tracked variable mutated in the callback.
    const muts = collectMutatedVarsInSubtree(cbNode.body, false);
    for (const vName of muts) {
      if (state.vars.has(vName)) {
        mutateVarGroups(state, vName, () => ({
          bound: null,
          evidence: `unresolved_cb_mutation:${vName}`,
          originParam: null,
          paramExtra: 0,
        }));
      }
    }
    const shrinkMuts = collectMutatedVarsInSubtree(cbNode.body, true);
    for (const vName of shrinkMuts) {
      if (state.vars.has(vName)) resetVarMinBound(state, vName);
    }
  }

  function evalExprBound(expr, state, recordCalls = true) {
    const e = unwrapExpr(expr);
    if (!e) return { bound: null, evidence: "unresolved", originParam: null, paramExtra: 0 };

    if (ts.isIdentifier(e)) {
      const info = readVarInfo(state, e.text);
      const entry = state.vars.get(e.text);
      return entry ? { ...info, aliasGroupIds: new Set(entry.groupIds) } : info;
    }

    if (ts.isAwaitExpression(e)) {
      return evalExprBound(e.expression, state, recordCalls);
    }

    if (ts.isArrayLiteralExpression(e)) {
      let acc = { bound: 0, minBound: 0, evidence: "literal_array:0", originParam: null, paramExtra: 0 };
      let literalCount = 0;
      for (const el of e.elements) {
        if (ts.isSpreadElement(el)) {
          const sInfo = evalExprBound(el.expression, state, recordCalls);
          acc = combineAdditiveInfo(acc, sInfo, "spread_array");
        } else {
          evalExprBound(el, state, recordCalls);
          literalCount += 1;
          acc = combineAdditiveInfo(acc, { bound: 1, minBound: 1, evidence: "el:1", originParam: null, paramExtra: 0 }, "array");
        }
      }
      if (acc.bound !== null && e.elements.every((el) => !ts.isSpreadElement(el))) {
        acc.evidence = `literal_array:${literalCount}`;
      }
      return acc;
    }

    if (ts.isObjectLiteralExpression(e)) {
      for (const prop of e.properties) {
        if (ts.isPropertyAssignment(prop)) evalExprBound(prop.initializer, state, recordCalls);
        else if (ts.isSpreadAssignment(prop)) evalExprBound(prop.expression, state, recordCalls);
      }
      return { bound: null, evidence: "object_literal", originParam: null, paramExtra: 0 };
    }

    if (ts.isTemplateExpression(e)) {
      for (const sp of e.templateSpans) evalExprBound(sp.expression, state, recordCalls);
      return { bound: null, evidence: "template", originParam: null, paramExtra: 0 };
    }

    if (ts.isPropertyAccessExpression(e)) {
      const recv = unwrapExpr(e.expression);
      if (e.name.text === "results") {
        if (ts.isIdentifier(recv) && state.queryResults.has(recv.text)) {
          return { ...state.queryResults.get(recv.text), originParam: null, paramExtra: 0 };
        }
      }
      if (ts.isIdentifier(recv) && state.vars.has(recv.text) && ALL_SHRINK_OR_MUTATOR_METHODS.has(e.name.text)) {
        resetVarMinBound(state, recv.text);
      }
      return evalExprBound(e.expression, state, recordCalls);
    }

    if (ts.isElementAccessExpression(e)) {
      const recv = unwrapExpr(e.expression);
      const arg = unwrapExpr(e.argumentExpression);
      if (ts.isIdentifier(recv) && state.vars.has(recv.text) && arg && ts.isStringLiteralLike(arg) && ALL_SHRINK_OR_MUTATOR_METHODS.has(arg.text)) {
        resetVarMinBound(state, recv.text);
      }
      evalExprBound(e.expression, state, recordCalls);
      evalExprBound(e.argumentExpression, state, recordCalls);
      return { bound: null, evidence: "element_access", originParam: null, paramExtra: 0 };
    }

    if (ts.isBinaryExpression(e)) {
      const op = e.operatorToken.kind;
      if (op === ts.SyntaxKind.EqualsToken) {
        const lhs = unwrapExpr(e.left);
        if (ts.isIdentifier(lhs)) {
          const name = lhs.text;
          const rhsInfo = evalAssignmentRhs(name, e.right, state, true, recordCalls);
          return rhsInfo;
        }
        if (isLengthPropAccess(lhs) && ts.isIdentifier(unwrapExpr(lhs.expression))) {
          const arrName = unwrapExpr(lhs.expression).text;
          const nb = getNumericUpperBound(e.right, state);
          if (nb !== null) {
            const isExactLit = ts.isNumericLiteral(unwrapExpr(e.right));
            mutateVarGroups(state, arrName, () => ({
              bound: nb.bound,
              minBound: isExactLit ? nb.bound : 0,
              evidence: `length_set:${arrName}<=${nb.bound}`,
              originParam: null,
              paramExtra: 0,
            }), isExactLit ? "take" : "reset");
          } else {
            mutateVarGroups(state, arrName, () => ({
              bound: null,
              minBound: 0,
              evidence: `length_set_dynamic:${arrName}`,
              originParam: null,
              paramExtra: 0,
            }), "reset");
          }
          return { bound: null, minBound: 0, evidence: "length_assign", originParam: null, paramExtra: 0 };
        }
        if (ts.isElementAccessExpression(lhs) && ts.isIdentifier(unwrapExpr(lhs.expression))) {
          const arrName = unwrapExpr(lhs.expression).text;
          const idxNode = unwrapExpr(lhs.argumentExpression);
          evalExprBound(e.right, state, recordCalls);
          if (idxNode && ts.isNumericLiteral(idxNode) && Number.isSafeInteger(Number(idxNode.text)) && Number(idxNode.text) >= 0) {
            const minLen = Number(idxNode.text) + 1;
            mutateVarGroups(state, arrName, (prev) => ({
              bound: prev.bound === null ? null : Math.max(prev.bound, minLen),
              evidence: prev.bound === null ? prev.evidence : `idx_assign:${arrName}<=${Math.max(prev.bound, minLen)}`,
              originParam: null,
              paramExtra: 0,
            }), "preserve");
          } else {
            mutateVarGroups(state, arrName, () => ({
              bound: null,
              evidence: `idx_assign_dynamic:${arrName}`,
              originParam: null,
              paramExtra: 0,
            }), "preserve");
          }
          return { bound: null, minBound: 0, evidence: "elem_assign", originParam: null, paramExtra: 0 };
        }
        evalExprBound(e.left, state, recordCalls);
        return evalExprBound(e.right, state, recordCalls);
      }

      if (op >= ts.SyntaxKind.FirstCompoundAssignment && op <= ts.SyntaxKind.LastCompoundAssignment) {
        const lhs = unwrapExpr(e.left);
        if (isLengthPropAccess(lhs) && ts.isIdentifier(unwrapExpr(lhs.expression))) {
          const arrName = unwrapExpr(lhs.expression).text;
          evalExprBound(e.right, state, recordCalls);
          mutateVarGroups(state, arrName, (prev) => ({
            ...prev,
            bound: op === ts.SyntaxKind.MinusEqualsToken ? prev.bound : null,
            minBound: 0,
          }), "reset");
          return { bound: null, minBound: 0, evidence: "length_compound_assign", originParam: null, paramExtra: 0 };
        }
      }

      if (op === ts.SyntaxKind.CommaToken) {
        evalExprBound(e.left, state, recordCalls);
        return evalExprBound(e.right, state, recordCalls);
      }

      if (op === ts.SyntaxKind.QuestionQuestionToken || op === ts.SyntaxKind.BarBarToken) {
        const lInfo = evalExprBound(e.left, state, recordCalls);
        const r = unwrapExpr(e.right);
        if (ts.isArrayLiteralExpression(r) && r.elements.length === 0) {
          return { ...lInfo, minBound: 0, aliasGroupIds: undefined };
        }
        const rhsState = cloneAbsState(state);
        if (op === ts.SyntaxKind.BarBarToken) {
          applyGuardEffect(rhsState, extractGuardEffects(e.left, rhsState).whenFalse);
        }
        const rInfo = evalExprBound(e.right, rhsState, recordCalls);
        const joined = joinAbsStates(state, rhsState);
        Object.assign(state, joined);
        const outInfo = joinGroupInfo(lInfo, rInfo);
        const mergedAliases = new Set([
          ...(lInfo.aliasGroupIds || []),
          ...(rInfo.aliasGroupIds || []),
        ]);
        if (mergedAliases.size > 0) outInfo.aliasGroupIds = mergedAliases;
        return outInfo;
      }

      if (op === ts.SyntaxKind.AmpersandAmpersandToken) {
        evalExprBound(e.left, state, recordCalls);
        const rhsState = cloneAbsState(state);
        applyGuardEffect(rhsState, extractGuardEffects(e.left, rhsState).whenTrue);
        const rInfo = evalExprBound(e.right, rhsState, recordCalls);
        const fallthrough = cloneAbsState(state);
        applyGuardEffect(fallthrough, extractGuardEffects(e.left, fallthrough).whenFalse);
        const joined = joinAbsStates(fallthrough, rhsState);
        Object.assign(state, joined);
        return rInfo;
      }

      evalExprBound(e.left, state, recordCalls);
      evalExprBound(e.right, state, recordCalls);
      return { bound: null, evidence: "binary", originParam: null, paramExtra: 0 };
    }

    if (ts.isConditionalExpression(e)) {
      const cond = unwrapExpr(e.condition);
      const t = unwrapExpr(e.whenTrue);
      const f = unwrapExpr(e.whenFalse);
      // Exact clamp pattern: hasMore ? arr.slice(0, limit) : arr
      const hm = ts.isIdentifier(cond) ? state.hasMoreVars.get(cond.text) : null;
      if (
        hm &&
        ts.isIdentifier(f) &&
        f.text === hm.arr &&
        ts.isCallExpression(t) &&
        ts.isPropertyAccessExpression(t.expression) &&
        t.expression.name.text === "slice" &&
        ts.isIdentifier(unwrapExpr(t.expression.expression)) &&
        unwrapExpr(t.expression.expression).text === hm.arr &&
        t.arguments.length >= 2 &&
        ts.isIdentifier(unwrapExpr(t.arguments[1])) &&
        unwrapExpr(t.arguments[1]).text === hm.capVar
      ) {
        const capNb = getNumericUpperBound(t.arguments[1], state);
        if (capNb !== null) {
          return { bound: capNb.bound, evidence: capNb.evidence, originParam: null, paramExtra: 0 };
        }
      }

      const condRes = evalConditionWithEffects(e.condition, state, recordCalls);
      const tState = condRes.whenTrue;
      const fState = condRes.whenFalse;
      const tInfo = evalExprBound(e.whenTrue, tState, recordCalls);
      const fInfo = evalExprBound(e.whenFalse, fState, recordCalls);
      const joined = joinAbsStates(tState, fState);
      Object.assign(state, joined);
      const outInfo = joinGroupInfo(tInfo, fInfo);
      const mergedAliases = new Set([
        ...(tInfo.aliasGroupIds || []),
        ...(fInfo.aliasGroupIds || []),
      ]);
      if (mergedAliases.size > 0) {
        if (!tInfo.aliasGroupIds || tInfo.aliasGroupIds.size === 0) {
          mergedAliases.add(allocGroup(state, tInfo));
        }
        if (!fInfo.aliasGroupIds || fInfo.aliasGroupIds.size === 0) {
          mergedAliases.add(allocGroup(state, fInfo));
        }
        outInfo.aliasGroupIds = mergedAliases;
      }
      return outInfo;
    }

    if (ts.isNewExpression(e)) {
      if (ts.isIdentifier(e.expression) && e.expression.text === "Set") {
        if (!e.arguments || e.arguments.length === 0) {
          return { bound: 0, minBound: 0, evidence: "new_set:0", originParam: null, paramExtra: 0 };
        }
        return { ...evalExprBound(e.arguments[0], state, recordCalls), minBound: 0, aliasGroupIds: undefined };
      }
      if (e.arguments) {
        for (const a of e.arguments) evalExprBound(a, state, recordCalls);
      }
      return { bound: null, minBound: 0, evidence: "new_expr", originParam: null, paramExtra: 0 };
    }

    if (ts.isPrefixUnaryExpression(e) || ts.isPostfixUnaryExpression(e)) {
      if (e.operator === ts.SyntaxKind.PlusPlusToken || e.operator === ts.SyntaxKind.MinusMinusToken) {
        const opTarget = unwrapExpr(e.operand);
        if (isLengthPropAccess(opTarget) && ts.isIdentifier(unwrapExpr(opTarget.expression))) {
          const arrName = unwrapExpr(opTarget.expression).text;
          mutateVarGroups(state, arrName, (prev) => ({
            ...prev,
            bound: e.operator === ts.SyntaxKind.MinusMinusToken ? prev.bound : null,
            minBound: 0,
          }), "reset");
          return { bound: null, minBound: 0, evidence: "length_unary_mut", originParam: null, paramExtra: 0 };
        }
      }
      evalExprBound(e.operand, state, recordCalls);
      return { bound: null, minBound: 0, evidence: "unary", originParam: null, paramExtra: 0 };
    }

    if (ts.isSpreadElement(e)) {
      return evalExprBound(e.expression, state, recordCalls);
    }

    if (ts.isCallExpression(e)) {
      const callee = unwrapExpr(e.expression);

      // Record caller argument bounds for cross-function resolution (e.g. hydrateRoomMessages)
      if (recordCalls && ts.isIdentifier(callee)) {
        const argInfos = e.arguments.map((a) => evalExprBound(a, state, recordCalls));
        if (!callSiteBounds.has(e)) {
          callSiteBounds.set(e, argInfos);
        } else {
          const prev = callSiteBounds.get(e);
          callSiteBounds.set(e, argInfos.map((ai, i) => joinGroupInfo(prev[i], ai)));
        }
        if (callee.text === "Array" && e.arguments.length >= 1) {
          return { ...argInfos[0], aliasGroupIds: undefined };
        }
        for (const a of e.arguments) {
          const ae = unwrapExpr(a);
          if (ae && ts.isIdentifier(ae) && state.vars.has(ae.text)) {
            resetVarMinBound(state, ae.text);
          }
        }
        return { bound: null, evidence: `call:${callee.text}`, originParam: null, paramExtra: 0 };
      }

      const memberCall = getMemberCallName(callee);
      if (memberCall) {
        const { name: methodName, recvNode } = memberCall;

        // Record `.bind(...)` on `.prepare(...)` right at this exact execution point
        if (methodName === "bind") {
          const prepCall = recvNode;
          if (
            prepCall &&
            ts.isCallExpression(prepCall) &&
            ts.isPropertyAccessExpression(prepCall.expression) &&
            prepCall.expression.name.text === "prepare" &&
            prepCall.arguments.length === 1
          ) {
            evalExprBound(prepCall.arguments[0], state, recordCalls);
            for (const a of e.arguments) {
              if (!ts.isSpreadElement(a)) evalExprBound(a, state, recordCalls);
            }
            if (recordCalls) recordBindCall(e, state);
            return { bound: null, evidence: "bind_stmt", originParam: null, paramExtra: 0 };
          }
        }

        // Array.from(x[, mapFn])
        if (methodName === "from" && ts.isIdentifier(recvNode) && recvNode.text === "Array" && e.arguments.length >= 1) {
          const srcNode = unwrapExpr(e.arguments[0]);
          const srcInfo = evalExprBound(e.arguments[0], state, recordCalls);
          if (e.arguments.length >= 2) {
            inspectInlineCallback(unwrapExpr(e.arguments[1]), state, false);
            const afterSrc = srcNode && ts.isIdentifier(srcNode) ? readVarInfo(state, srcNode.text) : srcInfo;
            return { ...srcInfo, minBound: Math.min(normMinBound(srcInfo), normMinBound(afterSrc)), aliasGroupIds: undefined };
          }
          return { ...srcInfo, aliasGroupIds: undefined };
        }

        // Evaluate receiver
        const recvInfo = evalExprBound(recvNode, state, recordCalls);
        const recvId = ts.isIdentifier(recvNode) ? recvNode.text : null;

        if (methodName === "slice") {
          for (const a of e.arguments) evalExprBound(a, state, recordCalls);
          if (e.arguments.length >= 2) {
            const startArg = unwrapExpr(e.arguments[0]);
            const capArg = unwrapExpr(e.arguments[1]);
            const startIsZero = startArg && ts.isNumericLiteral(startArg) && Number(startArg.text) === 0;
            const capNb = getNumericUpperBound(capArg, state);
            if (capNb !== null) {
              let bound = capNb.bound;
              if (startArg && ts.isNumericLiteral(startArg)) {
                const s = Number(startArg.text);
                if (Number.isSafeInteger(s) && s >= 0) bound = Math.max(0, bound - s);
              }
              const minBound = startIsZero && ts.isNumericLiteral(capArg) ? Math.min(normMinBound(recvInfo), capNb.bound) : 0;
              if (recvInfo.bound !== null && recvInfo.bound < bound) return { ...recvInfo, minBound, aliasGroupIds: undefined };
              return { bound, minBound, evidence: `slice<=${bound}`, originParam: null, paramExtra: 0 };
            }
            if (
              ts.isBinaryExpression(capArg) &&
              capArg.operatorToken.kind === ts.SyntaxKind.PlusToken &&
              startArg &&
              ts.isIdentifier(startArg) &&
              ts.isIdentifier(unwrapExpr(capArg.left)) &&
              unwrapExpr(capArg.left).text === startArg.text
            ) {
              const chunkNb = getNumericUpperBound(capArg.right, state);
              if (chunkNb !== null) {
                return { bound: chunkNb.bound, minBound: 0, evidence: `slice_chunk<=${chunkNb.bound}`, originParam: null, paramExtra: 0 };
              }
            }
          }
          return { ...recvInfo, minBound: 0, aliasGroupIds: undefined };
        }

        if (methodName === "map" || methodName === "filter") {
          for (const a of e.arguments) inspectInlineCallback(unwrapExpr(a), state, false);
          const afterRecv = recvId && state.vars.has(recvId) ? readVarInfo(state, recvId) : recvInfo;
          const minBound = methodName === "map" ? Math.min(normMinBound(recvInfo), normMinBound(afterRecv)) : 0;
          return { ...recvInfo, minBound, aliasGroupIds: undefined };
        }

        if (methodName === "forEach") {
          if (e.arguments.length >= 1) {
            inspectInlineCallback(unwrapExpr(e.arguments[0]), state, true, recvInfo.bound);
          }
          return { bound: null, minBound: 0, evidence: "forEach", originParam: null, paramExtra: 0 };
        }

        if (methodName === "concat") {
          let acc = recvInfo;
          for (const a of e.arguments) {
            const ai = evalExprBound(a, state, recordCalls);
            acc = combineAdditiveInfo(acc, ai, "concat");
          }
          return acc;
        }

        // Known mutators on array / Set variables
        if (recvId && (methodName === "push" || methodName === "unshift")) {
          const { delta, minDelta, evidence } = evalArgsDelta(e.arguments, state, methodName);
          mutateVarGroups(
            state,
            recvId,
            (prev) => {
              if (delta === null) {
                return { bound: null, evidence: evidence || `unresolved_${methodName}:${recvId}`, originParam: null, paramExtra: 0 };
              }
              if (prev.bound !== null) {
                const next = prev.bound + delta;
                return { bound: next, evidence: `${methodName}:${recvId}<=${next}`, originParam: null, paramExtra: 0 };
              }
              if (prev.originParam) {
                const extra = (prev.paramExtra || 0) + delta;
                return { bound: null, originParam: prev.originParam, paramExtra: extra, evidence: `param:${prev.originParam}+${extra}` };
              }
              return { bound: null, evidence: prev.evidence, originParam: null, paramExtra: 0 };
            },
            (prev) => normMinBound(prev) + minDelta
          );
          return { bound: null, minBound: 0, evidence: `${methodName}:${recvId}`, originParam: null, paramExtra: 0 };
        }

        if (recvId && methodName === "splice") {
          if (e.arguments.length <= 2) {
            for (const a of e.arguments) evalExprBound(a, state, recordCalls);
            mutateVarGroups(state, recvId, (prev) => prev, "reset");
            return { bound: null, minBound: 0, evidence: `splice:${recvId}`, originParam: null, paramExtra: 0 };
          }
          evalExprBound(e.arguments[0], state, recordCalls);
          const delArg = unwrapExpr(e.arguments[1]);
          const delIsZero = delArg && ts.isNumericLiteral(delArg) && Number(delArg.text) === 0;
          evalExprBound(e.arguments[1], state, recordCalls);
          const { delta, minDelta, evidence } = evalArgsDelta(e.arguments.slice(2), state, "splice");
          mutateVarGroups(
            state,
            recvId,
            (prev) => {
              if (delta === null) {
                return { bound: null, evidence: evidence || `unresolved_splice:${recvId}`, originParam: null, paramExtra: 0 };
              }
              if (prev.bound !== null) {
                const next = prev.bound + delta;
                return { bound: next, evidence: `splice:${recvId}<=${next}`, originParam: null, paramExtra: 0 };
              }
              if (prev.originParam) {
                const extra = (prev.paramExtra || 0) + delta;
                return { bound: null, originParam: prev.originParam, paramExtra: extra, evidence: `param:${prev.originParam}+${extra}` };
              }
              return { bound: null, evidence: prev.evidence, originParam: null, paramExtra: 0 };
            },
            delIsZero ? (prev) => normMinBound(prev) + minDelta : "reset"
          );
          return { bound: null, minBound: 0, evidence: `splice:${recvId}`, originParam: null, paramExtra: 0 };
        }

        if (recvId && methodName === "add") {
          for (const a of e.arguments) evalExprBound(a, state, recordCalls);
          mutateVarGroups(
            state,
            recvId,
            (prev) => {
              if (prev.bound !== null) {
                const next = prev.bound + 1;
                return { bound: next, evidence: `add:${recvId}<=${next}`, originParam: null, paramExtra: 0 };
              }
              if (prev.originParam) {
                const extra = (prev.paramExtra || 0) + 1;
                return { bound: null, originParam: prev.originParam, paramExtra: extra, evidence: `param:${prev.originParam}+${extra}` };
              }
              return { bound: null, evidence: prev.evidence, originParam: null, paramExtra: 0 };
            },
            "preserve"
          );
          return { bound: null, minBound: 0, evidence: `add:${recvId}`, originParam: null, paramExtra: 0 };
        }

        if (recvId && methodName === "clear") {
          mutateVarGroups(state, recvId, () => ({ bound: 0, minBound: 0, evidence: `clear:${recvId}=0`, originParam: null, paramExtra: 0 }), "reset");
          return { bound: 0, minBound: 0, evidence: `clear:${recvId}=0`, originParam: null, paramExtra: 0 };
        }

        if (recvId && state.vars.has(recvId) && (methodName === "pop" || methodName === "shift" || methodName === "delete")) {
          for (const a of e.arguments) evalExprBound(a, state, recordCalls);
          mutateVarGroups(state, recvId, (prev) => ({ ...prev, minBound: 0 }), "reset");
          return { bound: null, minBound: 0, evidence: `shrink:${recvId}.${methodName}`, originParam: null, paramExtra: 0 };
        }

        // Evaluate arguments (and any inline callbacks) for all other method calls
        for (const a of e.arguments) {
          const ae = unwrapExpr(a);
          if (ts.isArrowFunction(ae) || ts.isFunctionExpression(ae)) {
            inspectInlineCallback(ae, state, false);
          } else {
            evalExprBound(a, state, recordCalls);
          }
        }

        // Indirect mutators: Object.assign(target, ...), arr.push.apply/call(target, ...), Reflect.apply(fn, target, ...)
        if (methodName === "assign" && ts.isIdentifier(recvNode) && recvNode.text === "Object" && e.arguments.length >= 1) {
          const target = unwrapExpr(e.arguments[0]);
          if (target && ts.isIdentifier(target) && state.vars.has(target.text)) {
            mutateVarGroups(state, target.text, () => ({
              bound: null,
              evidence: `object_assign:${target.text}`,
              originParam: null,
              paramExtra: 0,
            }));
          }
          return { bound: null, evidence: "object_assign", originParam: null, paramExtra: 0 };
        }
        if (
          (methodName === "apply" || methodName === "call") &&
          ts.isPropertyAccessExpression(recvNode) &&
          INDIRECT_MUTATOR_METHODS.has(recvNode.name.text) &&
          e.arguments.length >= 1
        ) {
          const target = unwrapExpr(e.arguments[0]);
          if (target && ts.isIdentifier(target) && state.vars.has(target.text)) {
            mutateVarGroups(state, target.text, () => ({
              bound: null,
              evidence: `indirect_${recvNode.name.text}:${target.text}`,
              originParam: null,
              paramExtra: 0,
            }));
          }
          return { bound: null, evidence: `indirect_${recvNode.name.text}`, originParam: null, paramExtra: 0 };
        }
        if (methodName === "apply" && ts.isIdentifier(recvNode) && recvNode.text === "Reflect" && e.arguments.length >= 2) {
          const fnArg = unwrapExpr(e.arguments[0]);
          const target = unwrapExpr(e.arguments[1]);
          if (
            target &&
            ts.isIdentifier(target) &&
            state.vars.has(target.text) &&
            (!fnArg ||
              (ts.isPropertyAccessExpression(fnArg) && INDIRECT_MUTATOR_METHODS.has(fnArg.name.text)) ||
              ts.isIdentifier(fnArg))
          ) {
            mutateVarGroups(state, target.text, () => ({
              bound: null,
              evidence: `reflect_apply:${target.text}`,
              originParam: null,
              paramExtra: 0,
            }));
          }
          return { bound: null, evidence: "reflect_apply", originParam: null, paramExtra: 0 };
        }

        // Conservative: unknown method called directly on a tracked array/Set variable invalidates its bound
        if (recvId && state.vars.has(recvId) && !READ_ONLY_COLLECTION_METHODS.has(methodName) && !NON_GROWING_MUTATORS.has(methodName)) {
          mutateVarGroups(state, recvId, () => ({
            bound: null,
            evidence: `unknown_method:${recvId}.${methodName}`,
            originParam: null,
            paramExtra: 0,
          }));
        }
        // Conservative for lower bound: passing a tracked variable to an unknown method may mutate/shrink it.
        if (!READ_ONLY_COLLECTION_METHODS.has(methodName)) {
          for (const a of e.arguments) {
            const ae = unwrapExpr(a);
            if (ae && ts.isIdentifier(ae) && state.vars.has(ae.text)) {
              resetVarMinBound(state, ae.text);
            }
          }
        }
        return { bound: null, evidence: `method:${methodName}`, originParam: null, paramExtra: 0 };
      }

      // Generic call (including IIFEs like `(() => { b.pop(); })()`)
      if (ts.isArrowFunction(callee) || ts.isFunctionExpression(callee)) {
        inspectInlineCallback(callee, state, false);
      } else {
        evalExprBound(callee, state, recordCalls);
      }
      for (const a of e.arguments) {
        evalExprBound(a, state, recordCalls);
        const ae = unwrapExpr(a);
        if (ae && ts.isIdentifier(ae) && state.vars.has(ae.text)) {
          resetVarMinBound(state, ae.text);
        }
      }
      return { bound: null, evidence: "call", originParam: null, paramExtra: 0 };
    }

    return { bound: null, evidence: "unresolved", originParam: null, paramExtra: 0 };
  }

  function assignFreshGroup(state, name, info) {
    const gid = allocGroup(state, info);
    state.vars.set(name, { groupIds: new Set([gid]), varCap: null, varCapEvidence: null });
    invalidateHasMoreFor(state, name);
  }

  function evalAssignmentRhs(name, rhsNode, state, isReassign, recordCalls) {
    const rhs = unwrapExpr(rhsNode);
    if (!rhs) {
      state.numBounds.delete(name);
      state.numConsts.delete(name);
      assignFreshGroup(state, name, { bound: null, evidence: `unresolved:${name}`, originParam: null, paramExtra: 0 });
      return { bound: null, evidence: `unresolved:${name}`, originParam: null, paramExtra: 0 };
    }

    // Track numeric upper bounds (`let limit = 50; limit = Math.min(100, x);`)
    const nb = getNumericUpperBound(rhs, state);
    if (nb !== null) {
      state.numBounds.set(name, { bound: nb.bound, evidence: `math_min:${name}<=${nb.bound}` });
    } else if (isReassign) {
      state.numBounds.delete(name);
      state.numConsts.delete(name);
    }

    // Track `const hasMore = rawRows.length > limit;`
    if (
      ts.isBinaryExpression(rhs) &&
      rhs.operatorToken.kind === ts.SyntaxKind.GreaterThanToken &&
      ts.isPropertyAccessExpression(unwrapExpr(rhs.left)) &&
      unwrapExpr(rhs.left).name.text === "length" &&
      ts.isIdentifier(unwrapExpr(unwrapExpr(rhs.left).expression)) &&
      ts.isIdentifier(unwrapExpr(rhs.right))
    ) {
      state.hasMoreVars.set(name, {
        arr: unwrapExpr(unwrapExpr(rhs.left).expression).text,
        capVar: unwrapExpr(rhs.right).text,
      });
    } else {
      state.hasMoreVars.delete(name);
    }

    // Direct identifier assignment creates a TRUE alias (shares backing groupIds!)
    if (ts.isIdentifier(rhs)) {
      const targetEntry = ensureVarEntry(state, rhs.text);
      state.vars.set(name, {
        groupIds: new Set(targetEntry.groupIds),
        varCap: targetEntry.varCap,
        varCapEvidence: targetEntry.varCapEvidence,
      });
      invalidateHasMoreFor(state, name);
      return readVarInfo(state, name);
    }

    // Direct property `.results` on a query result variable
    const rhsInfo = evalExprBound(rhs, state, recordCalls);
    // Compound may-alias (e.g. `cond ? a : b`, `a || b`, `a ?? b`) preserves backing groupIds
    if (rhsInfo.aliasGroupIds && rhsInfo.aliasGroupIds.size > 0) {
      state.vars.set(name, {
        groupIds: new Set(rhsInfo.aliasGroupIds),
        varCap: null,
        varCapEvidence: null,
      });
      invalidateHasMoreFor(state, name);
      return readVarInfo(state, name);
    }
    // Preserve readable slice:<name> / math_min:<name> evidence when available
    if (rhsInfo.evidence && rhsInfo.evidence.startsWith("slice<=")) {
      rhsInfo.evidence = `slice:${name}<=${rhsInfo.bound}`;
    } else if (rhsInfo.evidence && rhsInfo.evidence.startsWith("slice_chunk<=")) {
      rhsInfo.evidence = `slice_chunk:${name}<=${rhsInfo.bound}`;
    }
    assignFreshGroup(state, name, rhsInfo);
    return rhsInfo;
  }

  function findSelfCapCandidates(loopBody, entryState) {
    const cands = new Map(); // gid -> { name, rawBound, strictCap, evidence }
    function walk(node) {
      if (!node) return;
      if (
        node !== loopBody &&
        (ts.isForOfStatement(node) ||
          ts.isForInStatement(node) ||
          ts.isForStatement(node) ||
          ts.isWhileStatement(node) ||
          ts.isDoStatement(node) ||
          ts.isFunctionDeclaration(node) ||
          ts.isFunctionExpression(node) ||
          ts.isArrowFunction(node))
      ) {
        return;
      }
      if (ts.isIfStatement(node) && isAlwaysBreak(node.thenStatement)) {
        const eff = extractGuardEffects(node.expression, entryState);
        for (const cap of eff.whenFalse.caps) {
          const entry = entryState.vars.get(cap.name);
          if (entry && entry.groupIds.size === 1) {
            const [gid] = entry.groupIds;
            const prev = cands.get(gid);
            if (!prev || cap.maxBound < prev.strictCap) {
              cands.set(gid, {
                name: cap.name,
                prop: cap.prop,
                op: cap.op,
                rawBound: cap.rawBound,
                strictCap: cap.maxBound,
              });
            }
          }
        }
      }
      ts.forEachChild(node, walk);
    }
    walk(loopBody);
    return cands;
  }

  function isAlwaysBreak(stmt) {
    if (!stmt) return false;
    if (ts.isBreakStatement(stmt)) return true;
    if (ts.isBlock(stmt)) return stmt.statements.some((s) => ts.isBreakStatement(s));
    return false;
  }

  function isAlwaysTerminating(res) {
    return res.state === null;
  }

  function emptyFlowResult(state) {
    return { state, returns: [], breaks: [], continues: [] };
  }

  function evalConditionWithEffects(cond, state, recordCalls) {
    const e = unwrapExpr(cond);
    if (!e) {
      return { whenTrue: cloneAbsState(state), whenFalse: cloneAbsState(state) };
    }
    if (ts.isPrefixUnaryExpression(e) && e.operator === ts.SyntaxKind.ExclamationToken) {
      const inner = evalConditionWithEffects(e.operand, state, recordCalls);
      return { whenTrue: inner.whenFalse, whenFalse: inner.whenTrue };
    }
    if (ts.isBinaryExpression(e)) {
      const op = e.operatorToken.kind;
      if (op === ts.SyntaxKind.AmpersandAmpersandToken) {
        const l = evalConditionWithEffects(e.left, state, recordCalls);
        const r = evalConditionWithEffects(e.right, l.whenTrue, recordCalls);
        return { whenTrue: r.whenTrue, whenFalse: joinAbsStates(l.whenFalse, r.whenFalse) };
      }
      if (op === ts.SyntaxKind.BarBarToken) {
        const l = evalConditionWithEffects(e.left, state, recordCalls);
        const r = evalConditionWithEffects(e.right, l.whenFalse, recordCalls);
        return { whenTrue: joinAbsStates(l.whenTrue, r.whenTrue), whenFalse: r.whenFalse };
      }
    }
    const baseState = cloneAbsState(state);
    evalExprBound(e, baseState, recordCalls);
    const muts = collectMutatedVarsInSubtree(e);
    const eff = extractGuardEffects(e, baseState);
    const filterCaps = (effObj) => {
      if (!effObj || muts.size === 0) return effObj;
      return {
        caps: effObj.caps.filter((c) => !muts.has(c.name)),
        dynamicCaps: effObj.dynamicCaps,
      };
    };
    const tState = cloneAbsState(baseState);
    applyGuardEffect(tState, filterCaps(eff.whenTrue));
    const fState = cloneAbsState(baseState);
    applyGuardEffect(fState, filterCaps(eff.whenFalse));
    return { whenTrue: tState, whenFalse: fState };
  }

  function execLoop(loopBody, iterBound, iterGroupIds, state, allowBreakInduction = true) {
    const mutatedGids = collectMutatedGroupsInLoop(loopBody, state);

    const provedGids = new Set();
    const headerState = cloneAbsState(state);

    // 1. Self-capping loop break induction (e.g. `dedup.add(...); if (dedup.size >= 200) break;`)
    if (allowBreakInduction && mutatedGids.size > 0) {
      const selfCaps = findSelfCapCandidates(loopBody, state);
      for (const [gid, cap] of selfCaps) {
        if (!mutatedGids.has(gid)) continue;
        const entryG = state.groups.get(gid);
        if (!entryG || entryG.bound === null || entryG.bound > cap.rawBound) continue;

        let proved = false;
        let exitBound = null;
        // Try standard invariant `inv = strictCap` (handles add-then-check), then retry once with `backEdge` (handles check-then-add)
        const candidates = [cap.strictCap];
        for (let attempt = 0; attempt < candidates.length; attempt++) {
          const invBound = candidates[attempt];
          if (entryG.bound > invBound) continue;
          const testState = cloneAbsState(state);
          for (const mg of mutatedGids) {
            if (mg === gid) {
              testState.groups.set(gid, { bound: invBound, evidence: `${cap.prop}_${cap.op}:${cap.name}<=${invBound}`, originParam: null, paramExtra: 0 });
            } else {
              testState.groups.set(mg, { bound: null, evidence: "loop_mutated", originParam: null, paramExtra: 0 });
            }
          }
          // Invalidate varCaps on mutated groups
          for (const [, v] of testState.vars) {
            if ([...v.groupIds].some((g) => mutatedGids.has(g))) {
              v.varCap = null;
              v.varCapEvidence = null;
            }
          }
          const res = execStmt(loopBody, testState, false);
          let backEdge = res.state;
          for (const c of res.continues) backEdge = joinAbsStates(backEdge, c);
          let breakExit = null;
          for (const b of res.breaks) breakExit = joinAbsStates(breakExit, b);
          const backG = backEdge ? backEdge.groups.get(gid) : null;
          const breakG = breakExit ? breakExit.groups.get(gid) : null;
          const backOk = !backEdge || (backG && backG.bound !== null && backG.bound <= invBound);
          if (backOk) {
            const vals = [entryG.bound];
            if (backG && backG.bound !== null) vals.push(backG.bound);
            if (breakG && breakG.bound !== null) vals.push(breakG.bound);
            exitBound = Math.max(...vals);
            proved = true;
            headerState.groups.set(gid, { bound: invBound, evidence: `${cap.prop}_${cap.op}:${cap.name}<=${invBound}`, originParam: null, paramExtra: 0 });
            state.groups.set(gid, { bound: exitBound, evidence: `${cap.prop}_${cap.op}:${cap.name}<=${exitBound}`, originParam: null, paramExtra: 0 });
            provedGids.add(gid);
            break;
          }
          if (
            attempt === 0 &&
            backG &&
            backG.bound !== null &&
            breakG &&
            breakG.bound !== null &&
            breakG.bound <= cap.strictCap &&
            backG.bound > invBound &&
            backG.bound <= cap.rawBound + 32
          ) {
            candidates.push(backG.bound);
          }
        }
        if (!proved) {
          // Induction failed -> leave unproved for step 2/3
        }
      }
    }

    // 2. Bounded-trip for-of delta propagation (e.g. `for (const x of rawViewed) { viewedMsgIds.push(x); }`)
    if (iterBound !== null && mutatedGids.size > 0) {
      for (const gid of mutatedGids) {
        if (provedGids.has(gid) || iterGroupIds.has(gid)) continue;
        const entryG = state.groups.get(gid);
        if (!entryG || entryG.bound === null) continue;
        const deltaState = cloneAbsState(state);
        for (const mg of mutatedGids) {
          if (mg === gid) {
            deltaState.groups.set(gid, { bound: 0, evidence: "delta:0", originParam: null, paramExtra: 0 });
          } else {
            deltaState.groups.set(mg, { bound: null, evidence: "loop_mutated", originParam: null, paramExtra: 0 });
          }
        }
        for (const [, v] of deltaState.vars) {
          if ([...v.groupIds].some((g) => mutatedGids.has(g))) {
            v.varCap = null;
            v.varCapEvidence = null;
          }
        }
        const res = execStmt(loopBody, deltaState, false);
        let oneIter = res.state;
        for (const c of res.continues) oneIter = joinAbsStates(oneIter, c);
        for (const b of res.breaks) oneIter = joinAbsStates(oneIter, b);
        const dG = oneIter ? oneIter.groups.get(gid) : null;
        if (dG && dG.bound !== null) {
          const total = entryG.bound + iterBound * dG.bound;
          const ev = dG.bound === 0 ? entryG.evidence : `loop_add:${total}(${entryG.bound}+${iterBound}*${dG.bound})`;
          state.groups.set(gid, { bound: total, evidence: ev, originParam: null, paramExtra: 0 });
          headerState.groups.set(gid, { bound: total, evidence: ev, originParam: null, paramExtra: 0 });
          provedGids.add(gid);
        }
      }
    }

    // 3. Any remaining mutated group inside the loop is unbounded (and conservatively resets minBound)
    for (const gid of mutatedGids) {
      if (provedGids.has(gid)) continue;
      state.groups.set(gid, { bound: null, minBound: 0, evidence: "unresolved_loop_mutation", originParam: null, paramExtra: 0 });
      headerState.groups.set(gid, { bound: null, minBound: 0, evidence: "unresolved_loop_mutation", originParam: null, paramExtra: 0 });
    }
    for (const [, v] of state.vars) {
      if ([...v.groupIds].some((g) => mutatedGids.has(g))) {
        v.varCap = null;
        v.varCapEvidence = null;
      }
    }
    for (const [, v] of headerState.vars) {
      if ([...v.groupIds].some((g) => mutatedGids.has(g))) {
        v.varCap = null;
        v.varCapEvidence = null;
      }
    }

    // Also conservatively handle outer variables reassigned inside the loop
    const reassigned = collectReassignedVarsInSubtree(loopBody);
    const hasVarReadInLoop = (name) => {
      let found = false;
      function scanRead(cur) {
        if (!cur || found) return;
        if (cur !== loopBody && (ts.isFunctionDeclaration(cur) || ts.isFunctionExpression(cur) || ts.isArrowFunction(cur))) return;
        if (ts.isIdentifier(cur) && cur.text === name) {
          const p = cur.parent;
          const isAssignLhs = p && ts.isBinaryExpression(p) && p.operatorToken.kind === ts.SyntaxKind.EqualsToken && p.left === cur;
          if (!isAssignLhs) {
            found = true;
            return;
          }
        }
        ts.forEachChild(cur, scanRead);
      }
      scanRead(loopBody);
      return found;
    };
    for (const nm of reassigned) {
      if (state.vars.has(nm) || state.numBounds.has(nm)) {
        if (state.vars.has(nm)) {
          const entryInfo = readVarInfo(state, nm);
          const entryBound = entryInfo.bound;
          const runWithProbe = (probeVal) => {
            const ps = cloneAbsState(headerState);
            assignFreshGroup(ps, nm, { bound: probeVal, evidence: `probe:${probeVal}`, originParam: null, paramExtra: 0 });
            const r = execStmt(loopBody, ps, false);
            let after = r.state;
            for (const c of r.continues) after = joinAbsStates(after, c);
            for (const b of r.breaks) after = joinAbsStates(after, b);
            return after ? readVarInfo(after, nm) : null;
          };
          const probe0 = runWithProbe(0);
          const probe10 = runWithProbe(10);
          const b0 = probe0 ? probe0.bound : null;
          const b10 = probe10 ? probe10.bound : null;
          const aliasesIter = [...state.vars.get(nm).groupIds].some((g) => iterGroupIds.has(g));
          if (iterBound !== null && entryBound !== null && b0 !== null && b10 !== null && b10 === b0 + 10 && !aliasesIter) {
            // Purely additive reassignment per bounded iteration (e.g. `arr = [...arr, x]`)
            const total = entryBound + iterBound * b0;
            const ev = b0 === 0 ? entryInfo.evidence : `loop_reassign_add:${total}(${entryBound}+${iterBound}*${b0})`;
            assignFreshGroup(state, nm, { bound: total, evidence: ev, originParam: null, paramExtra: 0 });
            assignFreshGroup(headerState, nm, { bound: total, evidence: ev, originParam: null, paramExtra: 0 });
          } else if (b0 !== null && b10 !== null && b0 === b10 && !hasVarReadInLoop(nm)) {
            // Pure constant reset (nm is never read in loopBody, e.g. `arr = raw.slice(0, 50)`)
            const maxB = entryBound !== null ? Math.max(entryBound, b0) : null;
            const ev = maxB !== null ? `loop_reassign_const:${nm}<=${maxB}` : `unresolved_loop_reassign:${nm}`;
            assignFreshGroup(state, nm, { bound: maxB, evidence: ev, originParam: null, paramExtra: 0 });
            assignFreshGroup(headerState, nm, { bound: maxB, evidence: ev, originParam: null, paramExtra: 0 });
          } else {
            // Unbounded, self-dependent, or non-additive reassignment inside a loop -> fail closed!
            assignFreshGroup(state, nm, { bound: null, evidence: `unresolved_loop_reassign:${nm}`, originParam: null, paramExtra: 0 });
            assignFreshGroup(headerState, nm, { bound: null, evidence: `unresolved_loop_reassign:${nm}`, originParam: null, paramExtra: 0 });
          }
        }
        if (state.numBounds.has(nm)) {
          const res = execStmt(loopBody, cloneAbsState(headerState), false);
          let after = res.state;
          for (const c of res.continues) after = joinAbsStates(after, c);
          for (const b of res.breaks) after = joinAbsStates(after, b);
          const prevNb = state.numBounds.get(nm);
          const nextNb = after ? after.numBounds.get(nm) : null;
          if (!nextNb || !prevNb || nextNb.bound > prevNb.bound) {
            state.numBounds.delete(nm);
            headerState.numBounds.delete(nm);
          }
        }
      }
    }

    // 4. Execute loop body once strictly to record any `.bind(...)` / call sites inside the loop body
    execStmt(loopBody, cloneAbsState(headerState), true);
    const shrinkLoopMuts = collectMutatedVarsInSubtree(loopBody, true);
    for (const nm of shrinkLoopMuts) {
      if (state.vars.has(nm)) resetVarMinBound(state, nm);
    }
    invalidateHasMoreForGroups(state, mutatedGids);
    return emptyFlowResult(state);
  }

  function execStmt(node, state, recordCalls = true) {
    if (!node || !state) return emptyFlowResult(state);

    if (
      ts.isFunctionDeclaration(node) ||
      ts.isFunctionExpression(node) ||
      ts.isArrowFunction(node) ||
      ts.isMethodDeclaration(node) ||
      ts.isClassDeclaration(node) ||
      ts.isInterfaceDeclaration(node) ||
      ts.isTypeAliasDeclaration(node) ||
      ts.isImportDeclaration(node) ||
      ts.isExportDeclaration(node)
    ) {
      return emptyFlowResult(state);
    }

    if (ts.isBlock(node) || ts.isSourceFile(node)) {
      const isNestedBlock = ts.isBlock(node) && node !== fnBody;
      const shadowedNames = isNestedBlock ? collectBlockScopedNames(node.statements) : new Set();
      const savedSnap = shadowedNames.size > 0 ? snapshotBindings(state, shadowedNames) : null;
      if (shadowedNames.size > 0) clearBindings(state, shadowedNames);
      let cur = state;
      const returns = [];
      const breaks = [];
      const continues = [];
      for (const st of node.statements) {
        if (!cur) break;
        const r = execStmt(st, cur, recordCalls);
        returns.push(...r.returns);
        breaks.push(...r.breaks);
        continues.push(...r.continues);
        cur = r.state;
      }
      if (savedSnap) {
        restoreBindings(cur, savedSnap);
        for (const rs of returns) restoreBindings(rs, savedSnap);
        for (const bs of breaks) restoreBindings(bs, savedSnap);
        for (const cs of continues) restoreBindings(cs, savedSnap);
      }
      return { state: cur, returns, breaks, continues };
    }

    if (ts.isVariableStatement(node)) {
      const list = node.declarationList;
      const isConst = (list.flags & ts.NodeFlags.Const) !== 0;
      for (const decl of list.declarations) {
        if (ts.isIdentifier(decl.name) && decl.initializer) {
          const nm = decl.name.text;
          const init = unwrapExpr(decl.initializer);
          if (isConst && init && ts.isNumericLiteral(init)) {
            const n = Number(init.text);
            if (Number.isSafeInteger(n) && n >= 0) state.numConsts.set(nm, n);
          }
          evalAssignmentRhs(nm, decl.initializer, state, false, recordCalls);
        } else if (ts.isObjectBindingPattern(decl.name) && decl.initializer) {
          // Handle `const { results: msgRows } = await db.prepare(...).bind(room.id, ...affectedMsgIds).all()`
          let init = unwrapExpr(decl.initializer);
          if (ts.isAwaitExpression(init)) init = unwrapExpr(init.expression);
          let spreadBound = null;
          if (init && ts.isCallExpression(init) && ts.isPropertyAccessExpression(init.expression) && init.expression.name.text === "all") {
            const bindCall = unwrapExpr(init.expression.expression);
            if (bindCall && ts.isCallExpression(bindCall) && ts.isPropertyAccessExpression(bindCall.expression) && bindCall.expression.name.text === "bind") {
              const sArgs = bindCall.arguments.filter((a) => ts.isSpreadElement(a));
              if (sArgs.length > 0) {
                let sum = 0;
                let ok = true;
                for (const sa of sArgs) {
                  const sInfo = evalExprBound(sa.expression, state, false);
                  if (sInfo.bound === null) { ok = false; break; }
                  sum += sInfo.bound;
                }
                if (ok) spreadBound = { bound: sum, evidence: `query_results<=${sum}`, originParam: null, paramExtra: 0 };
              }
            }
          }
          evalExprBound(decl.initializer, state, recordCalls);
          const rawDestrSrc = unwrapExpr(decl.initializer);
          for (const el of decl.name.elements) {
            if (ts.isBindingElement(el) && ts.isIdentifier(el.name)) {
              const propName = el.propertyName && ts.isIdentifier(el.propertyName) ? el.propertyName.text : el.name.text;
              if (rawDestrSrc && ts.isIdentifier(rawDestrSrc) && state.vars.has(rawDestrSrc.text) && ALL_SHRINK_OR_MUTATOR_METHODS.has(propName)) {
                resetVarMinBound(state, rawDestrSrc.text);
              }
              if (propName === "results" && spreadBound) {
                assignFreshGroup(state, el.name.text, spreadBound);
              }
            }
          }
        } else if (ts.isArrayBindingPattern(decl.name) && decl.initializer) {
          // Handle `const [eventsRes, ...] = await Promise.all([db.prepare(...).bind(..., limit).all(), ...])`
          let init = unwrapExpr(decl.initializer);
          if (ts.isAwaitExpression(init)) init = unwrapExpr(init.expression);
          if (
            init &&
            ts.isCallExpression(init) &&
            ts.isPropertyAccessExpression(init.expression) &&
            init.expression.name.text === "all" &&
            init.arguments.length === 1 &&
            ts.isArrayLiteralExpression(unwrapExpr(init.arguments[0]))
          ) {
            const arr = unwrapExpr(init.arguments[0]);
            decl.name.elements.forEach((el, idx) => {
              if (idx < arr.elements.length) {
                const elExpr = arr.elements[idx];
                const qLim = checkDbQueryLimitVar(elExpr);
                const limNb = qLim ? getNumericUpperBound(ts.factory.createIdentifier(qLim), state) : null;
                evalExprBound(elExpr, state, recordCalls);
                if (ts.isBindingElement(el) && ts.isIdentifier(el.name) && limNb !== null) {
                  state.queryResults.set(el.name.text, { bound: limNb.bound, evidence: `query_limit:${el.name.text}<=${limNb.bound}` });
                }
              }
            });
          } else {
            evalExprBound(decl.initializer, state, recordCalls);
          }
        } else if (decl.initializer) {
          evalExprBound(decl.initializer, state, recordCalls);
        }
      }
      return emptyFlowResult(state);
    }

    if (ts.isExpressionStatement(node)) {
      evalExprBound(node.expression, state, recordCalls);
      return emptyFlowResult(state);
    }

    if (ts.isReturnStatement(node)) {
      if (node.expression) evalExprBound(node.expression, state, recordCalls);
      return { state: null, returns: [state], breaks: [], continues: [] };
    }

    if (ts.isThrowStatement(node)) {
      if (node.expression) evalExprBound(node.expression, state, recordCalls);
      return { state: null, returns: [], breaks: [], continues: [] };
    }

    if (ts.isBreakStatement(node)) {
      return { state: null, returns: [], breaks: [state], continues: [] };
    }

    if (ts.isContinueStatement(node)) {
      return { state: null, returns: [], breaks: [], continues: [state] };
    }

    if (ts.isIfStatement(node)) {
      const condRes = evalConditionWithEffects(node.expression, state, recordCalls);
      const tRes = execStmt(node.thenStatement, condRes.whenTrue, recordCalls);
      const fRes = node.elseStatement ? execStmt(node.elseStatement, condRes.whenFalse, recordCalls) : emptyFlowResult(condRes.whenFalse);
      return {
        state: joinAbsStates(tRes.state, fRes.state),
        returns: [...tRes.returns, ...fRes.returns],
        breaks: [...tRes.breaks, ...fRes.breaks],
        continues: [...tRes.continues, ...fRes.continues],
      };
    }

    if (ts.isForOfStatement(node)) {
      const iterInfo = evalExprBound(node.expression, state, recordCalls);
      const iterNode = unwrapExpr(node.expression);
      const iterGroupIds = ts.isIdentifier(iterNode) && state.vars.has(iterNode.text)
        ? new Set(state.vars.get(iterNode.text).groupIds)
        : new Set();
      let forSnap = null;
      if (ts.isVariableDeclarationList(node.initializer) && (node.initializer.flags & (ts.NodeFlags.Let | ts.NodeFlags.Const)) !== 0) {
        const names = new Set();
        for (const d of node.initializer.declarations) {
          for (const nm of collectBindingNames(d.name)) names.add(nm);
        }
        forSnap = snapshotBindings(state, names);
        clearBindings(state, names);
      }
      const res = execLoop(node.statement, iterInfo.bound, iterGroupIds, state, true);
      if (forSnap) {
        restoreBindings(res.state, forSnap);
        for (const rs of res.returns) restoreBindings(rs, forSnap);
        for (const bs of res.breaks) restoreBindings(bs, forSnap);
        for (const cs of res.continues) restoreBindings(cs, forSnap);
      }
      return res;
    }

    if (ts.isForInStatement(node)) {
      evalExprBound(node.expression, state, recordCalls);
      let forSnap = null;
      if (ts.isVariableDeclarationList(node.initializer) && (node.initializer.flags & (ts.NodeFlags.Let | ts.NodeFlags.Const)) !== 0) {
        const names = new Set();
        for (const d of node.initializer.declarations) {
          for (const nm of collectBindingNames(d.name)) names.add(nm);
        }
        forSnap = snapshotBindings(state, names);
        clearBindings(state, names);
      }
      const res = execLoop(node.statement, null, new Set(), state, true);
      if (forSnap) {
        restoreBindings(res.state, forSnap);
        for (const rs of res.returns) restoreBindings(rs, forSnap);
        for (const bs of res.breaks) restoreBindings(bs, forSnap);
        for (const cs of res.continues) restoreBindings(cs, forSnap);
      }
      return res;
    }

    if (ts.isForStatement(node)) {
      let forSnap = null;
      if (node.initializer && ts.isVariableDeclarationList(node.initializer) && (node.initializer.flags & (ts.NodeFlags.Let | ts.NodeFlags.Const)) !== 0) {
        const names = new Set();
        for (const d of node.initializer.declarations) {
          for (const nm of collectBindingNames(d.name)) names.add(nm);
        }
        forSnap = snapshotBindings(state, names);
        clearBindings(state, names);
      }
      if (node.initializer) {
        if (ts.isVariableDeclarationList(node.initializer)) {
          for (const d of node.initializer.declarations) {
            if (ts.isIdentifier(d.name) && d.initializer) {
              evalAssignmentRhs(d.name.text, d.initializer, state, false, recordCalls);
            } else if (d.initializer) {
              evalExprBound(d.initializer, state, recordCalls);
            }
          }
        } else {
          evalExprBound(node.initializer, state, recordCalls);
        }
      }
      if (node.condition) evalExprBound(node.condition, state, recordCalls);
      const res = execLoop(node.statement, null, new Set(), state, true);
      if (forSnap) {
        restoreBindings(res.state, forSnap);
        for (const rs of res.returns) restoreBindings(rs, forSnap);
        for (const bs of res.breaks) restoreBindings(bs, forSnap);
        for (const cs of res.continues) restoreBindings(cs, forSnap);
      }
      return res;
    }

    if (ts.isWhileStatement(node) || ts.isDoStatement(node)) {
      if (node.expression) evalExprBound(node.expression, state, recordCalls);
      return execLoop(node.statement, null, new Set(), state, true);
    }

    if (ts.isTryStatement(node)) {
      const preTryState = cloneAbsState(state);
      const tryRes = execStmt(node.tryBlock, cloneAbsState(state), recordCalls);
      const tryMuts = collectMutatedVarsInSubtree(node.tryBlock);
      const tryReassigns = collectReassignedVarsInSubtree(node.tryBlock);
      let catchRes = emptyFlowResult(null);
      if (node.catchClause) {
        let catchEntry = joinAbsStates(preTryState, tryRes.state);
        for (const s of [...tryRes.returns, ...tryRes.breaks, ...tryRes.continues]) {
          catchEntry = joinAbsStates(catchEntry, s);
        }
        // Any mutation inside tryBlock might have thrown partway through
        for (const nm of tryMuts) {
          if (catchEntry && catchEntry.vars.has(nm)) {
            const origG = preTryState.vars.has(nm) ? getVarGroupMax(preTryState, preTryState.vars.get(nm)) : { bound: null, evidence: "try_mut" };
            const afterG = tryRes.state && tryRes.state.vars.has(nm)
              ? getVarGroupMax(tryRes.state, tryRes.state.vars.get(nm))
              : { bound: null, evidence: "try_mut" };
            if (origG.bound === null || afterG.bound === null || afterG.bound > origG.bound) {
              mutateVarGroups(catchEntry, nm, () => joinGroupInfo(origG, afterG));
            }
          }
        }
        // Any reassignment inside tryBlock might have occurred before throw
        if (tryReassigns.size > 0 && catchEntry) {
          const throwProbe = execStmt(node.tryBlock, cloneAbsState(preTryState), false);
          for (const nm of tryReassigns) {
            if (!catchEntry.vars.has(nm)) continue;
            const origG = preTryState.vars.has(nm) ? getVarGroupMax(preTryState, preTryState.vars.get(nm)) : { bound: null, evidence: "try_reassign" };
            let afterG = throwProbe.state && throwProbe.state.vars.has(nm)
              ? getVarGroupMax(throwProbe.state, throwProbe.state.vars.get(nm))
              : null;
            // Also scan tryBlock for direct assignments to nm (handles `nm = expr; throw ...`)
            function findReassignRhsMax(cur) {
              if (!cur) return;
              if (cur !== node.tryBlock && (ts.isFunctionDeclaration(cur) || ts.isFunctionExpression(cur) || ts.isArrowFunction(cur))) return;
              if (ts.isBinaryExpression(cur) && cur.operatorToken.kind === ts.SyntaxKind.EqualsToken && ts.isIdentifier(unwrapExpr(cur.left)) && unwrapExpr(cur.left).text === nm) {
                const ri = evalExprBound(cur.right, cloneAbsState(preTryState), false);
                afterG = afterG ? joinGroupInfo(afterG, ri) : ri;
              }
              ts.forEachChild(cur, findReassignRhsMax);
            }
            findReassignRhsMax(node.tryBlock);
            const joined = afterG ? joinGroupInfo(origG, afterG) : { bound: null, evidence: `try_reassign:${nm}`, originParam: null, paramExtra: 0 };
            if (origG.bound === null || joined.bound === null || joined.bound > origG.bound) {
              assignFreshGroup(catchEntry, nm, joined);
            }
          }
        }
        catchRes = execStmt(node.catchClause.block, catchEntry, recordCalls);
      }
      let after = joinAbsStates(tryRes.state, catchRes.state);
      const returns = [...tryRes.returns, ...catchRes.returns];
      const breaks = [...tryRes.breaks, ...catchRes.breaks];
      const continues = [...tryRes.continues, ...catchRes.continues];
      if (node.finallyBlock) {
        let finallyEntry = after ? cloneAbsState(after) : null;
        for (const s of [...returns, ...breaks, ...continues]) {
          finallyEntry = joinAbsStates(finallyEntry, s);
        }
        if (!finallyEntry) {
          finallyEntry = cloneAbsState(preTryState);
          for (const nm of tryMuts) {
            if (finallyEntry.vars.has(nm)) {
              mutateVarGroups(finallyEntry, nm, () => ({ bound: null, evidence: `try_finally_mut:${nm}`, originParam: null, paramExtra: 0 }));
            }
          }
          for (const nm of tryReassigns) {
            if (finallyEntry.vars.has(nm)) {
              assignFreshGroup(finallyEntry, nm, { bound: null, evidence: `try_finally_reassign:${nm}`, originParam: null, paramExtra: 0 });
            }
          }
        }
        if (after) {
          // Record bind sites across ALL paths entering finally (including early return/break/continue)
          if (recordCalls && (returns.length > 0 || breaks.length > 0 || continues.length > 0)) {
            execStmt(node.finallyBlock, finallyEntry, true);
          }
          const finRes = execStmt(node.finallyBlock, after, recordCalls);
          after = finRes.state;
          returns.push(...finRes.returns);
          breaks.push(...finRes.breaks);
          continues.push(...finRes.continues);
        } else {
          execStmt(node.finallyBlock, finallyEntry, recordCalls);
        }
      }
      return { state: after, returns, breaks, continues };
    }

    if (ts.isSwitchStatement(node)) {
      evalExprBound(node.expression, state, recordCalls);
      let hasDefault = false;
      let mergedExit = null;
      const returns = [];
      const continues = [];
      let fallthrough = null;
      for (const clause of node.caseBlock.clauses) {
        if (ts.isDefaultClause(clause)) hasDefault = true;
        else if (clause.expression) evalExprBound(clause.expression, state, recordCalls);
        let cur = joinAbsStates(cloneAbsState(state), fallthrough);
        const cBreaks = [];
        for (const st of clause.statements) {
          if (!cur) break;
          const r = execStmt(st, cur, recordCalls);
          returns.push(...r.returns);
          continues.push(...r.continues);
          cBreaks.push(...r.breaks);
          cur = r.state;
        }
        for (const b of cBreaks) mergedExit = joinAbsStates(mergedExit, b);
        fallthrough = cur;
      }
      mergedExit = joinAbsStates(mergedExit, fallthrough);
      if (!hasDefault) mergedExit = joinAbsStates(mergedExit, state);
      return { state: mergedExit, returns, breaks: [], continues };
    }

    if (ts.isLabeledStatement(node)) {
      return execStmt(node.statement, state, recordCalls);
    }

    return emptyFlowResult(state);
  }

  const initState = createAbsState(params);
  execStmt(fnBody, initState, true);

  return { siteBounds, callSiteBounds, varCaps: new Map(), paramSet: initState.paramSet };
}

function resolveFunctionParamBoundFromCallers(sf, fnName, paramIndex, functionNodesByName) {
  const callerBounds = [];
  let sawCaller = false;

  function enclosingScopeOf(callNode) {
    let cur = callNode.parent;
    while (cur) {
      if (
        ts.isFunctionDeclaration(cur) ||
        ts.isFunctionExpression(cur) ||
        ts.isArrowFunction(cur) ||
        ts.isMethodDeclaration(cur) ||
        ts.isSourceFile(cur)
      ) {
        return cur;
      }
      cur = cur.parent;
    }
    return sf;
  }

  const scopeFactsCache = new Map();
  function getFacts(scopeNode) {
    if (!scopeFactsCache.has(scopeNode)) {
      const body = ts.isSourceFile(scopeNode) ? scopeNode : scopeNode.body;
      const params = ts.isSourceFile(scopeNode) ? [] : (scopeNode.parameters || []);
      scopeFactsCache.set(scopeNode, body ? collectFunctionScopeFacts(body, params) : null);
    }
    return scopeFactsCache.get(scopeNode);
  }

  function walk(node) {
    if (ts.isCallExpression(node) && ts.isIdentifier(node.expression) && node.expression.text === fnName) {
      sawCaller = true;
      const arg = node.arguments[paramIndex];
      if (!arg) {
        callerBounds.push({ bound: null, evidence: `missing_arg:${fnName}` });
      } else {
        const scopeNode = enclosingScopeOf(node);
        const facts = getFacts(scopeNode);
        const callArgs = facts ? facts.callSiteBounds.get(node) : null;
        if (callArgs && paramIndex < callArgs.length && callArgs[paramIndex]) {
          callerBounds.push(callArgs[paramIndex]);
        } else {
          callerBounds.push({ bound: null, evidence: `unresolved_caller_arg:${fnName}` });
        }
      }
    }
    ts.forEachChild(node, walk);
  }
  walk(sf);
  if (!sawCaller) return { bound: null, evidence: `no_callers:${fnName}` };
  let maxB = 0;
  const evParts = [];
  for (const r of callerBounds) {
    if (r.bound === null) return { bound: null, evidence: `caller_unresolved:${fnName}(${r.evidence})` };
    if (r.bound > maxB) maxB = r.bound;
    evParts.push(r.evidence);
  }
  return { bound: maxB, evidence: `caller_max:${fnName}<=${maxB}[${[...new Set(evParts)].join("|")}]` };
}

const _canonicalHashCache = new WeakMap();

function isTriviaOrDocNode(node) {
  return (
    node.kind === ts.SyntaxKind.JSDoc ||
    node.kind === ts.SyntaxKind.SingleLineCommentTrivia ||
    node.kind === ts.SyntaxKind.MultiLineCommentTrivia
  );
}

function serializeCanonicalTokens(node, sf, out) {
  if (!node || isTriviaOrDocNode(node)) return;
  const children = node.getChildren(sf);
  if (children.length === 0) {
    out.push(`${node.kind}:${node.getText(sf)}`);
    return;
  }
  for (const ch of children) {
    serializeCanonicalTokens(ch, sf, out);
  }
}

function canonicalNodeHash(node, sf) {
  if (!node) return "";
  if (_canonicalHashCache.has(node)) return _canonicalHashCache.get(node);
  const parts = [];
  serializeCanonicalTokens(node, sf, parts);
  const h = crypto.createHash("sha256").update(parts.join("\0")).digest("hex").slice(0, 32);
  _canonicalHashCache.set(node, h);
  return h;
}

function isScopeBoundaryNode(node) {
  return (
    ts.isFunctionDeclaration(node) ||
    ts.isFunctionExpression(node) ||
    ts.isArrowFunction(node) ||
    ts.isMethodDeclaration(node) ||
    ts.isConstructorDeclaration(node) ||
    ts.isGetAccessorDeclaration(node) ||
    ts.isSetAccessorDeclaration(node) ||
    ts.isClassStaticBlockDeclaration(node) ||
    ts.isClassDeclaration(node)
  );
}

function getOutermostCallableNode(node, sf) {
  let outer = null;
  let cur = node.parent;
  while (cur && cur !== sf) {
    if (isScopeBoundaryNode(cur)) outer = cur;
    cur = cur.parent;
  }
  if (outer && ts.isMethodDeclaration(outer) && outer.parent && ts.isObjectLiteralExpression(outer.parent)) {
    return getTopLevelStatementOf(outer, sf);
  }
  return outer || sf;
}

function getInnermostCallableNode(node, sf) {
  let cur = node.parent;
  while (cur && cur !== sf) {
    if (isScopeBoundaryNode(cur)) return cur;
    cur = cur.parent;
  }
  return null;
}

function getTopLevelStatementOf(node, sf) {
  let cur = node;
  while (cur && cur.parent && cur.parent !== sf) {
    cur = cur.parent;
  }
  return cur && cur.parent === sf ? cur : node;
}

function getOuterCallableName(outerNode) {
  if (!outerNode) return null;
  if ((ts.isFunctionDeclaration(outerNode) || ts.isClassDeclaration(outerNode)) && outerNode.name) {
    return outerNode.name.text;
  }
  if (ts.isVariableDeclaration(outerNode.parent) && ts.isIdentifier(outerNode.parent.name)) {
    return outerNode.parent.name.text;
  }
  if (ts.isVariableStatement(outerNode) && outerNode.declarationList.declarations.length === 1) {
    const d = outerNode.declarationList.declarations[0];
    if (ts.isIdentifier(d.name)) return d.name.text;
  }
  return null;
}

function isNodeExported(stmt) {
  if (!stmt) return false;
  if (ts.isExportAssignment(stmt)) return true;
  if (ts.canHaveModifiers(stmt)) {
    const mods = ts.getModifiers(stmt);
    if (mods && mods.some((m) => m.kind === ts.SyntaxKind.ExportKeyword)) return true;
  }
  return false;
}

function collectReferencedIdentifiers(rootNode) {
  const refs = new Set();
  function walk(cur) {
    if (!cur || isTriviaOrDocNode(cur)) return;
    if (
      ts.isTypeNode(cur) ||
      ts.isInterfaceDeclaration(cur) ||
      ts.isTypeAliasDeclaration(cur) ||
      ts.isImportDeclaration(cur)
    ) {
      return;
    }
    if (ts.isIdentifier(cur)) {
      const p = cur.parent;
      // Skip non-computed property names (obj.prop or { prop: val })
      if (p && ts.isPropertyAccessExpression(p) && p.name === cur) return;
      if (p && ts.isPropertyAssignment(p) && p.name === cur) return;
      if (p && ts.isMethodDeclaration(p) && p.name === cur) return;
      if (p && ts.isPropertyDeclaration(p) && p.name === cur) return;
      if (p && ts.isPropertySignature(p) && p.name === cur) return;
      if (p && ts.isMethodSignature(p) && p.name === cur) return;
      if (p && ts.isEnumMember(p) && p.name === cur) return;
      if (p && ts.isExportSpecifier(p) && p.name === cur) return;
      refs.add(cur.text);
      return;
    }
    ts.forEachChild(cur, walk);
  }
  walk(rootNode);
  return refs;
}

function buildFileIndex(sf) {
  const topDecls = new Map(); // name -> Statement[]
  const imports = new Map(); // localName -> { spec, exportedName }
  const exports = new Map(); // exportName -> { kind: "local"|"alias"|"reexport", node?, local?, spec?, exportedName? }
  const starReexports = [];

  for (const st of sf.statements) {
    if (ts.isImportDeclaration(st) && ts.isStringLiteralLike(st.moduleSpecifier)) {
      const spec = st.moduleSpecifier.text;
      const ic = st.importClause;
      if (spec.startsWith(".") && ic && !ic.isTypeOnly) {
        if (ic.name) {
          imports.set(ic.name.text, { spec, exportedName: "default" });
        }
        const nb = ic.namedBindings;
        if (nb && ts.isNamespaceImport(nb)) {
          imports.set(nb.name.text, { spec, exportedName: "*" });
        } else if (nb && ts.isNamedImports(nb)) {
          for (const el of nb.elements) {
            if (el.isTypeOnly) continue;
            const imported = el.propertyName ? el.propertyName.text : el.name.text;
            imports.set(el.name.text, { spec, exportedName: imported });
          }
        }
      }
      continue;
    }

    if (ts.isExportDeclaration(st)) {
      if (st.isTypeOnly) continue;
      const spec = st.moduleSpecifier && ts.isStringLiteralLike(st.moduleSpecifier) ? st.moduleSpecifier.text : null;
      if (spec && !spec.startsWith(".")) continue;
      if (!st.exportClause) {
        if (spec) starReexports.push(spec);
      } else if (ts.isNamedExports(st.exportClause)) {
        for (const el of st.exportClause.elements) {
          if (el.isTypeOnly) continue;
          const localOrOrig = el.propertyName ? el.propertyName.text : el.name.text;
          const expName = el.name.text;
          if (spec) {
            exports.set(expName, { kind: "reexport", spec, exportedName: localOrOrig });
          } else {
            exports.set(expName, { kind: "alias", local: localOrOrig });
          }
        }
      } else if (ts.isNamespaceExport(st.exportClause) && spec) {
        exports.set(st.exportClause.name.text, { kind: "reexport", spec, exportedName: "*" });
      }
      continue;
    }

    if (ts.isExportAssignment(st)) {
      const expr = unwrapExpr(st.expression);
      if (expr && ts.isIdentifier(expr)) {
        exports.set("default", { kind: "alias", local: expr.text, node: st });
      } else {
        exports.set("default", { kind: "local", node: st });
      }
      continue;
    }

    const addTop = (name) => {
      if (!topDecls.has(name)) topDecls.set(name, []);
      topDecls.get(name).push(st);
      if (isNodeExported(st)) {
        exports.set(name, { kind: "local", node: st });
      }
    };

    if ((ts.isFunctionDeclaration(st) || ts.isClassDeclaration(st) || ts.isEnumDeclaration(st)) && st.name) {
      addTop(st.name.text);
      if (
        ts.canHaveModifiers(st) &&
        ts.getModifiers(st)?.some((m) => m.kind === ts.SyntaxKind.DefaultKeyword)
      ) {
        exports.set("default", { kind: "local", node: st });
      }
    } else if (ts.isVariableStatement(st)) {
      for (const decl of st.declarationList.declarations) {
        for (const nm of collectBindingNames(decl.name)) addTop(nm);
      }
    }
  }

  return { sf, topDecls, imports, exports, starReexports };
}

function getExportNamesForLocal(idx, localName, outerNode = null) {
  const names = new Set();
  if (outerNode && ts.isExportAssignment(outerNode)) {
    names.add("default");
  }
  if (localName) {
    for (const [expName, entry] of idx.exports) {
      if (expName === localName && entry.kind === "local") {
        names.add(expName);
      } else if (entry.kind === "alias" && entry.local === localName) {
        names.add(expName);
      } else if (expName === "default" && entry.kind === "local" && entry.node && outerNode && entry.node === outerNode) {
        names.add("default");
      }
    }
  }
  return [...names];
}

function collectIntraFileClosure(sf, targetNode, fileIndex = null) {
  const idx = fileIndex || buildFileIndex(sf);
  const outerNode = getOutermostCallableNode(targetNode, sf);
  const outerName = getOuterCallableName(outerNode);
  const visitedNodes = new Set([outerNode]);
  const visitedDecls = []; // { name, node, hash }
  const visitedCallers = []; // { node, hash }
  const queue = [outerNode];
  const seenDeclNodes = new Set([outerNode]);
  const seenCallerNodes = new Set([outerNode]);

  // Include same-file callers (direct, aliased, callback-ref, nested-capture, and transitive)
  if (outerName && outerNode !== sf) {
    const callerNameQueue = [outerName];
    const seenCallerNames = new Set([outerName]);
    const skipIdent = (cur) => {
      const p = cur.parent;
      if (!p) return false;
      if (ts.isPropertyAccessExpression(p) && p.name === cur) return true;
      if (ts.isPropertyAssignment(p) && p.name === cur) return true;
      if (ts.isMethodDeclaration(p) && p.name === cur) return true;
      if (ts.isPropertyDeclaration(p) && p.name === cur) return true;
      if (ts.isPropertySignature(p) && p.name === cur) return true;
      if (ts.isMethodSignature(p) && p.name === cur) return true;
      if (ts.isEnumMember(p) && p.name === cur) return true;
      if (ts.isExportSpecifier(p)) return true;
      return false;
    };
    while (callerNameQueue.length > 0) {
      const curName = callerNameQueue.shift();
      function walkCallers(cur) {
        if (!cur || cur === outerNode || isTriviaOrDocNode(cur)) return;
        if (
          ts.isTypeNode(cur) ||
          ts.isInterfaceDeclaration(cur) ||
          ts.isTypeAliasDeclaration(cur) ||
          ts.isImportDeclaration(cur) ||
          ts.isExportDeclaration(cur)
        ) {
          return;
        }
        if (ts.isIdentifier(cur) && cur.text === curName && !skipIdent(cur)) {
          let callerNode = getOutermostCallableNode(cur, sf);
          if (callerNode === sf) callerNode = getTopLevelStatementOf(cur, sf);
          if (callerNode && !seenCallerNodes.has(callerNode)) {
            seenCallerNodes.add(callerNode);
            visitedCallers.push({ node: callerNode, hash: canonicalNodeHash(callerNode, sf) });
            if (!visitedNodes.has(callerNode)) {
              visitedNodes.add(callerNode);
              queue.push(callerNode);
            }
            const cName = getOuterCallableName(callerNode);
            if (cName && !seenCallerNames.has(cName)) {
              seenCallerNames.add(cName);
              callerNameQueue.push(cName);
            }
          }
          return;
        }
        ts.forEachChild(cur, walkCallers);
      }
      walkCallers(sf);
    }
  }

  const allRefs = new Set();
  while (queue.length > 0) {
    const curNode = queue.shift();
    const refs = collectReferencedIdentifiers(curNode);
    for (const r of refs) {
      allRefs.add(r);
      const decls = idx.topDecls.get(r);
      if (!decls) continue;
      for (const st of decls) {
        if (seenDeclNodes.has(st)) continue;
        seenDeclNodes.add(st);
        visitedDecls.push({ name: r, node: st, hash: canonicalNodeHash(st, sf) });
        if (!visitedNodes.has(st)) {
          visitedNodes.add(st);
          queue.push(st);
        }
      }
    }
  }

  const outerHash = canonicalNodeHash(outerNode, sf);
  const declEntries = visitedDecls
    .map((d) => `decl:${d.name}:${d.hash}`)
    .sort();
  const callerEntries = visitedCallers
    .map((c) => `caller:${c.hash}`)
    .sort();
  const payload = [`outer:${outerHash}`, ...declEntries, ...callerEntries].join("\n");
  const logicHash = crypto.createHash("sha256").update(payload).digest("hex").slice(0, 32);
  const outerExportNames = getExportNamesForLocal(idx, outerName, outerNode);

  return {
    logic_hash: logicHash,
    outerNode,
    outerName,
    outerExported: outerExportNames.length > 0,
    outerExportNames,
    allRefs,
    visitedNodes,
    fileIndex: idx,
  };
}

function resolveRelativeTsModule(fromRel, spec, availableFilesSet) {
  if (!spec || !spec.startsWith(".")) return null;
  const baseDir = path.posix.dirname(fromRel);
  const raw = path.posix.normalize(path.posix.join(baseDir, spec));
  const candidates = [
    raw,
    `${raw}.ts`,
    `${raw}.mts`,
    `${raw}/index.ts`,
    `${raw}/index.mts`,
  ];
  for (const cand of candidates) {
    if (availableFilesSet.has(cand)) return cand;
  }
  return null;
}

function computeSiteLogicFingerprint(sf, prepareNode) {
  const closure = collectIntraFileClosure(sf, prepareNode);
  return { logic_hash: closure.logic_hash };
}

function computeCrossFileDepsHash(site, sfMap, indexMap, availableFilesSet, callersByExport) {
  const fileIndex = indexMap.get(site.file);
  if (!fileIndex) return "";
  const sf = fileIndex.sf;
  // Locate the exact prepare node by line
  let targetNode = null;
  function findPrepare(cur) {
    if (targetNode) return;
    if (
      ts.isCallExpression(cur) &&
      ts.isPropertyAccessExpression(cur.expression) &&
      cur.expression.name.text === "prepare" &&
      cur.arguments.length === 1
    ) {
      const ln = sf.getLineAndCharacterOfPosition(cur.getStart(sf)).line + 1;
      if (ln === site.line && (!site.sql_shape || normalizeSqlShape(cur.arguments[0], sf) === site.sql_shape)) {
        targetNode = cur;
        return;
      }
    }
    ts.forEachChild(cur, findPrepare);
  }
  findPrepare(sf);
  if (!targetNode) return "";

  const closure = collectIntraFileClosure(sf, targetNode, fileIndex);
  const depEntries = new Set();
  const seenExportKeys = new Set();
  const work = [];

  function enqueueImports(fromRel, refsSet) {
    const idx = indexMap.get(fromRel);
    if (!idx) return;
    for (const refName of refsSet) {
      const imp = idx.imports.get(refName);
      if (!imp) continue;
      const modRel = resolveRelativeTsModule(fromRel, imp.spec, availableFilesSet);
      if (!modRel) {
        // Record unresolvable relative import conservatively
        depEntries.add(`unresolved_import:${fromRel}:${imp.spec}:${imp.exportedName}`);
        continue;
      }
      work.push({ modRel, exportedName: imp.exportedName });
    }
  }

  function expandLocalDecl(modRel, modIdx, startNode, seenLocal) {
    const localQueue = [startNode];
    seenLocal.add(startNode);
    while (localQueue.length > 0) {
      const n = localQueue.shift();
      const refs = collectReferencedIdentifiers(n);
      enqueueImports(modRel, refs);
      for (const r of refs) {
        const decls = modIdx.topDecls.get(r);
        if (!decls) continue;
        for (const d of decls) {
          if (seenLocal.has(d)) continue;
          seenLocal.add(d);
          depEntries.add(`dep:${modRel}:${r}:${canonicalNodeHash(d, modIdx.sf)}`);
          localQueue.push(d);
        }
      }
    }
  }

  enqueueImports(site.file, closure.allRefs);

  while (work.length > 0) {
    const { modRel, exportedName } = work.shift();
    const key = `${modRel}#${exportedName}`;
    if (seenExportKeys.has(key)) continue;
    seenExportKeys.add(key);

    const modIdx = indexMap.get(modRel);
    if (!modIdx) continue;

    if (exportedName === "*") {
      depEntries.add(`ns:${modRel}:${canonicalNodeHash(modIdx.sf, modIdx.sf)}`);
      for (const starSpec of modIdx.starReexports) {
        const starRel = resolveRelativeTsModule(modRel, starSpec, availableFilesSet);
        if (starRel) work.push({ modRel: starRel, exportedName: "*" });
      }
      for (const expEntry of modIdx.exports.values()) {
        if (expEntry.kind === "reexport" && expEntry.spec) {
          const targetRel = resolveRelativeTsModule(modRel, expEntry.spec, availableFilesSet);
          if (targetRel) work.push({ modRel: targetRel, exportedName: expEntry.exportedName });
        } else if (expEntry.kind === "alias" && expEntry.local) {
          const imp = modIdx.imports.get(expEntry.local);
          if (imp) {
            const targetRel = resolveRelativeTsModule(modRel, imp.spec, availableFilesSet);
            if (targetRel) work.push({ modRel: targetRel, exportedName: imp.exportedName });
          }
        }
      }
      continue;
    }

    const expEntry = modIdx.exports.get(exportedName);
    if (!expEntry) {
      // Check star re-exports
      let foundStar = false;
      for (const starSpec of modIdx.starReexports) {
        const starRel = resolveRelativeTsModule(modRel, starSpec, availableFilesSet);
        if (starRel && indexMap.get(starRel)?.exports.has(exportedName)) {
          work.push({ modRel: starRel, exportedName });
          foundStar = true;
        }
      }
      if (!foundStar) {
        // Fallback: look up topDecls directly (e.g. local alias)
        const decls = modIdx.topDecls.get(exportedName) || [];
        const seenLocal = new Set();
        for (const d of decls) {
          depEntries.add(`dep:${modRel}:${exportedName}:${canonicalNodeHash(d, modIdx.sf)}`);
          expandLocalDecl(modRel, modIdx, d, seenLocal);
        }
      }
      continue;
    }

    if (expEntry.kind === "local" && expEntry.node) {
      depEntries.add(`dep:${modRel}:${exportedName}:${canonicalNodeHash(expEntry.node, modIdx.sf)}`);
      expandLocalDecl(modRel, modIdx, expEntry.node, new Set());
    } else if (expEntry.kind === "alias" && expEntry.local) {
      if (expEntry.node) {
        depEntries.add(`dep:${modRel}:${exportedName}:${canonicalNodeHash(expEntry.node, modIdx.sf)}`);
      }
      const decls = modIdx.topDecls.get(expEntry.local) || [];
      const seenLocal = new Set();
      for (const d of decls) {
        depEntries.add(`dep:${modRel}:${exportedName}:${canonicalNodeHash(d, modIdx.sf)}`);
        expandLocalDecl(modRel, modIdx, d, seenLocal);
      }
      const imp = modIdx.imports.get(expEntry.local);
      if (imp) {
        const targetRel = resolveRelativeTsModule(modRel, imp.spec, availableFilesSet);
        if (targetRel) work.push({ modRel: targetRel, exportedName: imp.exportedName });
      }
    } else if (expEntry.kind === "reexport" && expEntry.spec) {
      const targetRel = resolveRelativeTsModule(modRel, expEntry.spec, availableFilesSet);
      if (targetRel) work.push({ modRel: targetRel, exportedName: expEntry.exportedName });
    }
  }

  // Cross-file direct and transitive callers for all export names of the enclosing callable
  if (closure.outerExportNames && closure.outerExportNames.length > 0) {
    const callerQueue = closure.outerExportNames.map((nm) => `${site.file}#${nm}`);
    const seenCallerKeys = new Set();
    while (callerQueue.length > 0) {
      const callerKey = callerQueue.shift();
      if (seenCallerKeys.has(callerKey)) continue;
      seenCallerKeys.add(callerKey);
      const callers = callersByExport.get(callerKey) || [];
      for (const c of callers) {
        depEntries.add(c.entry);
        for (const nextKey of c.callerExportKeys) {
          if (!seenCallerKeys.has(nextKey)) callerQueue.push(nextKey);
        }
      }
    }
  }

  const sorted = [...depEntries].sort();
  return crypto.createHash("sha256").update(sorted.join("\n")).digest("hex").slice(0, 32);
}

function resolveCanonicalExports(modRel, exportedName, indexMap, availableFilesSet, visited = new Set()) {
  const key = `${modRel}#${exportedName}`;
  if (visited.has(key)) return [];
  visited.add(key);
  const modIdx = indexMap.get(modRel);
  if (!modIdx) return [{ modRel, exportedName }];

  const out = [{ modRel, exportedName }];
  const expEntry = modIdx.exports.get(exportedName);
  if (expEntry) {
    if (expEntry.kind === "reexport" && expEntry.spec) {
      const targetRel = resolveRelativeTsModule(modRel, expEntry.spec, availableFilesSet);
      if (targetRel) {
        out.push(...resolveCanonicalExports(targetRel, expEntry.exportedName, indexMap, availableFilesSet, visited));
      }
    } else if (expEntry.kind === "alias" && expEntry.local) {
      const imp = modIdx.imports.get(expEntry.local);
      if (imp) {
        const targetRel = resolveRelativeTsModule(modRel, imp.spec, availableFilesSet);
        if (targetRel) {
          out.push(...resolveCanonicalExports(targetRel, imp.exportedName, indexMap, availableFilesSet, visited));
        }
      }
    }
  } else {
    for (const starSpec of modIdx.starReexports) {
      const starRel = resolveRelativeTsModule(modRel, starSpec, availableFilesSet);
      if (starRel) {
        out.push(...resolveCanonicalExports(starRel, exportedName, indexMap, availableFilesSet, visited));
      }
    }
  }
  return out;
}

function buildCrossFileCallerIndex(rels, indexMap, availableFilesSet) {
  const callersByExport = new Map(); // `${targetRel}#${exportName}` -> Array<{ entry, callerExportKeys }>
  function addCaller(targetRel, propName, rel, callerNode, idx) {
    const sf = idx.sf;
    const h = canonicalNodeHash(callerNode, sf);
    const outerCaller = getOutermostCallableNode(callerNode, sf);
    const outerCallerNode = outerCaller === sf ? getTopLevelStatementOf(callerNode, sf) : outerCaller;
    const outerCallerName = getOuterCallableName(outerCallerNode);
    const callerExportKeys = getExportNamesForLocal(idx, outerCallerName, outerCallerNode).map(
      (nm) => `${rel}#${nm}`
    );
    const targets = resolveCanonicalExports(targetRel, propName, indexMap, availableFilesSet);
    for (const t of targets) {
      const key = `${t.modRel}#${t.exportedName}`;
      if (!callersByExport.has(key)) callersByExport.set(key, []);
      callersByExport.get(key).push({
        entry: `caller:${rel}:${propName}:${h}`,
        callerExportKeys,
      });
    }
  }

  for (const rel of rels) {
    const idx = indexMap.get(rel);
    if (!idx) continue;
    const sf = idx.sf;
    for (const [localName, imp] of idx.imports) {
      const targetRel = resolveRelativeTsModule(rel, imp.spec, availableFilesSet);
      if (!targetRel) continue;
      if (imp.exportedName === "*") {
        // Namespace import: match ns.prop, ns["prop"], and const { prop } = ns
        function walkNs(cur) {
          if (!cur || isTriviaOrDocNode(cur)) return;
          if (ts.isPropertyAccessExpression(cur) && ts.isIdentifier(cur.expression) && cur.expression.text === localName) {
            const propName = cur.name.text;
            const callerNode = getOutermostCallableNode(cur, sf);
            addCaller(targetRel, propName, rel, callerNode === sf ? getTopLevelStatementOf(cur, sf) : callerNode, idx);
          } else if (
            ts.isElementAccessExpression(cur) &&
            ts.isIdentifier(cur.expression) &&
            cur.expression.text === localName
          ) {
            const arg = unwrapExpr(cur.argumentExpression);
            if (arg && ts.isStringLiteralLike(arg)) {
              const callerNode = getOutermostCallableNode(cur, sf);
              addCaller(targetRel, arg.text, rel, callerNode === sf ? getTopLevelStatementOf(cur, sf) : callerNode, idx);
            }
          } else if (
            ts.isVariableDeclaration(cur) &&
            ts.isObjectBindingPattern(cur.name) &&
            cur.initializer &&
            ts.isIdentifier(unwrapExpr(cur.initializer)) &&
            unwrapExpr(cur.initializer).text === localName
          ) {
            const callerNode = getOutermostCallableNode(cur, sf);
            const effCaller = callerNode === sf ? getTopLevelStatementOf(cur, sf) : callerNode;
            for (const el of cur.name.elements) {
              if (ts.isBindingElement(el) && ts.isIdentifier(el.name)) {
                const propName = el.propertyName && ts.isIdentifier(el.propertyName) ? el.propertyName.text : el.name.text;
                addCaller(targetRel, propName, rel, effCaller, idx);
              }
            }
          }
          ts.forEachChild(cur, walkNs);
        }
        walkNs(sf);
      } else {
        // Direct / aliased import: find references to localName outside import declarations
        const seenCallers = new Set();
        function walkRefs(cur) {
          if (!cur || isTriviaOrDocNode(cur) || ts.isImportDeclaration(cur) || ts.isTypeNode(cur)) return;
          if (ts.isIdentifier(cur) && cur.text === localName) {
            const p = cur.parent;
            if (p && ts.isPropertyAccessExpression(p) && p.name === cur) return;
            const outerCaller = getOutermostCallableNode(cur, sf);
            const callerNode = outerCaller === sf ? getTopLevelStatementOf(cur, sf) : outerCaller;
            if (!seenCallers.has(callerNode)) {
              seenCallers.add(callerNode);
              addCaller(targetRel, imp.exportedName, rel, callerNode, idx);
            }
          }
          ts.forEachChild(cur, walkRefs);
        }
        walkRefs(sf);
      }
    }
  }
  return callersByExport;
}

export function analyzeTsFile(relPath, contentBuffer) {
  const text = contentBuffer.toString("utf8");
  const utf8Bytes = contentBuffer.length;
  const physicalLines = countPhysicalLines(contentBuffer);
  const sf = ts.createSourceFile(relPath, text, ts.ScriptTarget.Latest, true, ts.ScriptKind.TS);

  const parseDiagnostics = sf.parseDiagnostics || [];
  if (parseDiagnostics.length > 0) {
    const first = parseDiagnostics[0];
    throw new Error(`TypeScript parse error in ${relPath}: ${ts.flattenDiagnosticMessageText(first.messageText, "\n")}`);
  }

  const callables = [];
  const prepareSites = [];
  const scopeStack = [];
  const callableStack = []; // line-free enclosing callable names
  const seenCallableKeys = new Map(); // `${symbol}|${kind}` -> count
  const localCbCounterStack = [0];
  const envStack = []; // lexical scopes: Map<name, { kind, value, numValue }>
  const fnEnvDepthStack = []; // indices in envStack of active function/source-file frames
  const fnNodeByName = new Map();
  const fnFactsCache = new Map();
  const callerParamBoundCache = new Map();

  function getFnFacts(scopeNode) {
    if (!fnFactsCache.has(scopeNode)) {
      const body = ts.isSourceFile(scopeNode) ? scopeNode : scopeNode.body;
      const params = ts.isSourceFile(scopeNode) ? [] : (scopeNode.parameters || []);
      fnFactsCache.set(scopeNode, body ? collectFunctionScopeFacts(body, params) : null);
    }
    return fnFactsCache.get(scopeNode);
  }

  function predeclareVarHoists(node, fnEnv) {
    if (!node || !fnEnv) return;
    function markHoisted(nm) {
      fnEnv.set(nm, { kind: "other", value: null, numValue: null, hoistedVar: true });
    }
    function walkHoist(cur) {
      if (!cur) return;
      if (
        cur !== node &&
        (ts.isFunctionDeclaration(cur) ||
          ts.isFunctionExpression(cur) ||
          ts.isArrowFunction(cur) ||
          ts.isMethodDeclaration(cur) ||
          ts.isConstructorDeclaration(cur) ||
          ts.isGetAccessorDeclaration(cur) ||
          ts.isSetAccessorDeclaration(cur) ||
          ts.isClassStaticBlockDeclaration(cur))
      ) {
        return;
      }
      if (ts.isVariableStatement(cur)) {
        const flags = cur.declarationList.flags;
        const isBlockScoped = (flags & (ts.NodeFlags.Let | ts.NodeFlags.Const)) !== 0;
        if (!isBlockScoped) {
          for (const decl of cur.declarationList.declarations) {
            for (const nm of collectBindingNames(decl.name)) markHoisted(nm);
          }
        }
      } else if (ts.isForStatement(cur) && cur.initializer && ts.isVariableDeclarationList(cur.initializer)) {
        const isBlockScoped = (cur.initializer.flags & (ts.NodeFlags.Let | ts.NodeFlags.Const)) !== 0;
        if (!isBlockScoped) {
          for (const decl of cur.initializer.declarations) {
            for (const nm of collectBindingNames(decl.name)) markHoisted(nm);
          }
        }
      } else if ((ts.isForInStatement(cur) || ts.isForOfStatement(cur)) && ts.isVariableDeclarationList(cur.initializer)) {
        const isBlockScoped = (cur.initializer.flags & (ts.NodeFlags.Let | ts.NodeFlags.Const)) !== 0;
        if (!isBlockScoped) {
          for (const decl of cur.initializer.declarations) {
            for (const nm of collectBindingNames(decl.name)) markHoisted(nm);
          }
        }
      }
      ts.forEachChild(cur, walkHoist);
    }
    walkHoist(node);
  }

  function predeclareBlockStatements(stmts) {
    const curEnv = envStack[envStack.length - 1];
    if (!curEnv || !stmts) return;
    for (const st of stmts) {
      if (ts.isVariableStatement(st)) {
        for (const decl of st.declarationList.declarations) {
          for (const nm of collectBindingNames(decl.name)) {
            curEnv.set(nm, { kind: "other", value: null, numValue: null });
          }
        }
      } else if (ts.isFunctionDeclaration(st) && st.name) {
        curEnv.set(st.name.text, { kind: "other", value: null, numValue: null });
      } else if (ts.isClassDeclaration(st) && st.name) {
        curEnv.set(st.name.text, { kind: "other", value: null, numValue: null });
      } else if (ts.isImportDeclaration(st) && st.importClause) {
        if (st.importClause.name) {
          curEnv.set(st.importClause.name.text, { kind: "other", value: null, numValue: null });
        }
        const nb = st.importClause.namedBindings;
        if (nb && ts.isNamespaceImport(nb)) {
          curEnv.set(nb.name.text, { kind: "other", value: null, numValue: null });
        } else if (nb && ts.isNamedImports(nb)) {
          for (const el of nb.elements) {
            curEnv.set(el.name.text, { kind: "other", value: null, numValue: null });
          }
        }
      }
    }
  }

  function recordCallable(node) {
    const startPos = node.getStart(sf);
    const endPos = node.getEnd();
    const startLine = sf.getLineAndCharacterOfPosition(startPos).line + 1;
    const endLine = sf.getLineAndCharacterOfPosition(Math.max(startPos, endPos - 1)).line + 1;
    const lines = Math.max(1, endLine - startLine + 1);
    const curIdx = localCbCounterStack.length - 1;
    const { name, kind } = getCallableName(node, sf, localCbCounterStack[curIdx] + 1);
    if (name.startsWith("<callback#")) {
      localCbCounterStack[curIdx] += 1;
    }
    const baseSymbol = `${getScopePrefix(scopeStack)}${name}`;
    const key = `${baseSymbol}|${kind}`;
    const seen = (seenCallableKeys.get(key) || 0) + 1;
    seenCallableKeys.set(key, seen);
    const symbol = seen === 1 ? baseSymbol : `${baseSymbol}#${seen}`;
    callables.push({ symbol, kind, start_line: startLine, end_line: endLine, lines });
    return symbol;
  }

  function findChainedBindCallNode(prepareCall) {
    let p = prepareCall.parent;
    while (p && ts.isParenthesizedExpression(p)) p = p.parent;
    if (p && ts.isPropertyAccessExpression(p) && p.expression === prepareCall && p.name.text === "bind") {
      const bindCall = p.parent;
      if (bindCall && ts.isCallExpression(bindCall) && bindCall.expression === p) {
        return bindCall;
      }
    }
    return null;
  }

  function findChainedBindInfo(prepareCall) {
    const bindCall = findChainedBindCallNode(prepareCall);
    if (bindCall) {
      const hasSpread = bindCall.arguments.some((a) => ts.isSpreadElement(a));
      const fixedCount = bindCall.arguments.filter((a) => !ts.isSpreadElement(a)).length;
      const spreadArgs = bindCall.arguments.filter((a) => ts.isSpreadElement(a));
      const spreadVars = spreadArgs.map((a) => {
        const inner = unwrapExpr(a.expression);
        return ts.isIdentifier(inner) ? inner.text : null;
      });
      return {
        has_bind: true,
        has_spread: hasSpread,
        fixed_bind_args: fixedCount,
        spread_bind_args: spreadArgs.length,
        spread_vars: spreadVars,
        raw_bind_text: bindCall.arguments.map((a) => a.getText(sf)).join(", ").slice(0, 180),
      };
    }
    return { has_bind: false, has_spread: false, fixed_bind_args: 0, spread_bind_args: 0, spread_vars: [], raw_bind_text: "" };
  }

  function isSqlPrepareCall(node) {
    if (!ts.isCallExpression(node)) return false;
    if (!ts.isPropertyAccessExpression(node.expression)) return false;
    if (node.expression.name.text !== "prepare") return false;
    if (node.arguments.length !== 1) return false;
    return true;
  }

  // For `push`/`unshift`/`add`, preserve minBound? No, wait — we already checked shrinkable ops above on `pop`/`shift`/`delete`/`clear`/`splice`!
  // Let's also reset minBound if `node.tryBlock` contains any mutation or reassignment on `catchEntry`:
  function isFnLikeNode(node) {
    return (
      ts.isFunctionDeclaration(node) ||
      ts.isFunctionExpression(node) ||
      ts.isArrowFunction(node) ||
      ts.isMethodDeclaration(node) ||
      ts.isConstructorDeclaration(node) ||
      ts.isGetAccessorDeclaration(node) ||
      ts.isSetAccessorDeclaration(node) ||
      ts.isClassStaticBlockDeclaration(node)
    );
  }

  function resolveSpreadDynamicBound(scopeNode, bindInfo, bindCallNode) {
    if (!bindInfo.has_spread || bindInfo.spread_bind_args === 0) {
      return { live_max_dynamic_items: 0, live_min_dynamic_items: 0, bound_evidence: "no_spread" };
    }
    const facts = getFnFacts(scopeNode);
    if (!facts) {
      return { live_max_dynamic_items: null, live_min_dynamic_items: 0, bound_evidence: "unresolved_no_scope" };
    }
    let res = bindCallNode ? facts.siteBounds.get(bindCallNode) : null;
    if (!res) {
      return { live_max_dynamic_items: null, live_min_dynamic_items: 0, bound_evidence: "unresolved_bind_site" };
    }
    const localMin = normMinBound(res);
    if (res.bound === null && res.originParam && ts.isFunctionDeclaration(scopeNode) && scopeNode.name) {
      const paramIdx = scopeNode.parameters.findIndex((p) => collectBindingNames(p.name).includes(res.originParam));
      if (paramIdx >= 0) {
        const cacheKey = `${scopeNode.name.text}:${paramIdx}`;
        if (!callerParamBoundCache.has(cacheKey)) {
          callerParamBoundCache.set(
            cacheKey,
            resolveFunctionParamBoundFromCallers(sf, scopeNode.name.text, paramIdx, fnNodeByName)
          );
        }
        const callerRes = callerParamBoundCache.get(cacheKey);
        if (callerRes && callerRes.bound !== null) {
          const extra = res.paramExtra || 0;
          const total = callerRes.bound + extra;
          return {
            live_max_dynamic_items: total,
            live_min_dynamic_items: localMin,
            bound_evidence: extra > 0 ? `${callerRes.evidence}+${extra}` : callerRes.evidence,
          };
        }
        return {
          live_max_dynamic_items: null,
          live_min_dynamic_items: localMin,
          bound_evidence: callerRes ? callerRes.evidence : res.evidence,
        };
      }
    }
    if (res.bound === null) {
      return { live_max_dynamic_items: null, live_min_dynamic_items: localMin, bound_evidence: res.evidence };
    }
    return { live_max_dynamic_items: res.bound, live_min_dynamic_items: normMinBound(res), bound_evidence: res.evidence };
  }

  function visit(node, enclosingScopeNode) {
    let pushedScope = false;
    let pushedCallable = false;
    let pushedEnv = false;
    let pushedCbCounter = false;
    let nextScopeNode = enclosingScopeNode;

    const isFnLike =
      ts.isFunctionDeclaration(node) ||
      ts.isFunctionExpression(node) ||
      ts.isArrowFunction(node) ||
      ts.isMethodDeclaration(node) ||
      ts.isConstructorDeclaration(node) ||
      ts.isGetAccessorDeclaration(node) ||
      ts.isSetAccessorDeclaration(node) ||
      ts.isClassStaticBlockDeclaration(node);

    const isBlockLike =
      ts.isSourceFile(node) ||
      ts.isBlock(node) ||
      ts.isForStatement(node) ||
      ts.isForInStatement(node) ||
      ts.isForOfStatement(node) ||
      ts.isCatchClause(node) ||
      ts.isCaseBlock(node);

    if (isBlockLike || isFnLike) {
      envStack.push(new Map());
      pushedEnv = true;
      if (ts.isSourceFile(node) || isFnLike) {
        fnEnvDepthStack.push(envStack.length - 1);
      }
      if (ts.isSourceFile(node) || ts.isBlock(node)) {
        predeclareBlockStatements(node.statements);
      }
      if (ts.isSourceFile(node)) {
        predeclareVarHoists(node, envStack[envStack.length - 1]);
      } else if (isFnLike && node.body) {
        predeclareVarHoists(node.body, envStack[envStack.length - 1]);
      }
      if (ts.isCatchClause(node) && node.variableDeclaration) {
        for (const nm of collectBindingNames(node.variableDeclaration.name)) {
          envStack[envStack.length - 1].set(nm, { kind: "other", value: null, numValue: null });
        }
      }
      if (isFnLike && node.parameters) {
        for (const p of node.parameters) {
          for (const nm of collectBindingNames(p.name)) {
            envStack[envStack.length - 1].set(nm, { kind: "other", value: null, numValue: null });
          }
        }
      }
      if ((ts.isForStatement(node) || ts.isForInStatement(node) || ts.isForOfStatement(node)) && node.initializer && ts.isVariableDeclarationList(node.initializer)) {
        for (const decl of node.initializer.declarations) {
          for (const nm of collectBindingNames(decl.name)) {
            envStack[envStack.length - 1].set(nm, { kind: "other", value: null, numValue: null });
          }
        }
      }
    }

    if (ts.isClassDeclaration(node) && node.name) {
      scopeStack.push(node.name.text);
      pushedScope = true;
      localCbCounterStack.push(0);
      pushedCbCounter = true;
    } else if (ts.isFunctionDeclaration(node)) {
      const sym = recordCallable(node);
      callableStack.push(sym);
      pushedCallable = true;
      if (node.name) {
        fnNodeByName.set(node.name.text, node);
        scopeStack.push(node.name.text);
        pushedScope = true;
      }
      localCbCounterStack.push(0);
      pushedCbCounter = true;
      nextScopeNode = node;
    } else if (ts.isMethodDeclaration(node)) {
      const sym = recordCallable(node);
      callableStack.push(sym);
      pushedCallable = true;
      scopeStack.push(node.name.getText(sf));
      pushedScope = true;
      localCbCounterStack.push(0);
      pushedCbCounter = true;
      nextScopeNode = node;
    } else if (
      ts.isConstructorDeclaration(node) ||
      ts.isGetAccessorDeclaration(node) ||
      ts.isSetAccessorDeclaration(node) ||
      ts.isClassStaticBlockDeclaration(node) ||
      ts.isFunctionExpression(node) ||
      ts.isArrowFunction(node)
    ) {
      const sym = recordCallable(node);
      callableStack.push(sym);
      pushedCallable = true;
      localCbCounterStack.push(0);
      pushedCbCounter = true;
      nextScopeNode = node;
    }

    if (ts.isVariableDeclaration(node) && ts.isIdentifier(node.name) && node.initializer) {
      const list = node.parent;
      const curEnv = envStack[envStack.length - 1];
      const fnStartIdx = fnEnvDepthStack.length > 0 ? fnEnvDepthStack[fnEnvDepthStack.length - 1] : 0;
      const hoistedInFn = envStack[fnStartIdx]?.get(node.name.text)?.hoistedVar === true;
      if (curEnv && ts.isVariableDeclarationList(list) && (list.flags & ts.NodeFlags.Const) !== 0 && !hoistedInFn) {
        const strVal = evalStaticFromScopes(node.initializer, envStack);
        const numVal = evalNumericFromScopes(node.initializer, envStack);
        if (strVal !== null) {
          curEnv.set(node.name.text, { kind: "const", value: strVal, numValue: null });
        } else if (numVal !== null) {
          curEnv.set(node.name.text, { kind: "const_num", value: null, numValue: numVal });
        } else {
          curEnv.set(node.name.text, { kind: "other", value: null, numValue: null });
        }
      }
    }

    if (isSqlPrepareCall(node)) {
      const line = sf.getLineAndCharacterOfPosition(node.getStart(sf)).line + 1;
      const arg = node.arguments[0];
      const classified = tryEvalStaticSql(arg, (expr) => evalStaticFromScopes(expr, envStack));
      const bindInfo = findChainedBindInfo(node);
      let placeholders = null;
      let placeholderError = null;
      if (classified.kind === "static") {
        try {
          placeholders = countBindPlaceholders(classified.sql);
        } catch (err) {
          placeholderError = err instanceof Error ? err.message : String(err);
        }
      }
      const symbol = scopeStack.length > 0 ? scopeStack.join(".") : "<module>";
      const enclosingCallable = callableStack.length > 0 ? callableStack[callableStack.length - 1] : "<module>";
      const sqlShape = normalizeSqlShape(arg, sf);
      const bindCallNode = findChainedBindCallNode(node);
      const dynamicBound = resolveSpreadDynamicBound(nextScopeNode, bindInfo, bindCallNode);
      const logicMeta =
        bindInfo.has_spread && dynamicBound.live_max_dynamic_items === null
          ? computeSiteLogicFingerprint(sf, node)
          : undefined;
      prepareSites.push({
        file: relPath,
        line,
        symbol,
        enclosing_callable: enclosingCallable,
        sql_shape: sqlShape,
        classification: classified.kind,
        sql: classified.sql,
        raw_expr: classified.kind === "dynamic" ? classified.raw : undefined,
        expr_hash: classified.kind === "dynamic" ? classified.expr_hash : undefined,
        placeholders,
        placeholder_error: placeholderError || undefined,
        ...bindInfo,
        ...dynamicBound,
        ...(logicMeta ? { logic_hash: logicMeta.logic_hash } : {}),
      });
    }

    ts.forEachChild(node, (child) => visit(child, nextScopeNode));
    if (pushedCbCounter) localCbCounterStack.pop();
    if (pushedCallable) callableStack.pop();
    if (pushedScope) scopeStack.pop();
    if (pushedEnv) {
      if (ts.isSourceFile(node) || isFnLike) {
        fnEnvDepthStack.pop();
      }
      envStack.pop();
    }
  }

  visit(sf, sf);

  // If this file is the embedded Mini App script, also expose the embedded script length explicitly
  const isMiniApp = relPath.startsWith("backend/src/miniapp/");

  return {
    path: relPath,
    utf8_bytes: utf8Bytes,
    physical_lines: physicalLines,
    is_miniapp: isMiniApp,
    callables,
    prepare_sites: prepareSites,
  };
}

export function scanBackendSources(repoRoot, fileList = null) {
  const rels = fileList || listBackendProductionTs(repoRoot);
  const allRepoRels = listBackendProductionTs(repoRoot);
  const availableFilesSet = new Set(allRepoRels);
  const files = [];
  const prepareSites = [];
  for (const rel of rels) {
    const full = path.join(repoRoot, rel);
    const buf = fs.readFileSync(full);
    const res = analyzeTsFile(rel, buf);
    files.push({
      path: res.path,
      utf8_bytes: res.utf8_bytes,
      physical_lines: res.physical_lines,
      is_miniapp: res.is_miniapp,
      callables: res.callables,
    });
    prepareSites.push(...res.prepare_sites);
  }
  // Enrich unresolved spread sites with cross-file dependency and caller fingerprints (deps_hash).
  const unresolvedSpreadSites = prepareSites.filter((s) => s.has_spread && s.live_max_dynamic_items === null);
  if (unresolvedSpreadSites.length > 0) {
    const indexMap = new Map();
    for (const rel of allRepoRels) {
      const full = path.join(repoRoot, rel);
      const text = fs.readFileSync(full, "utf8");
      const sf = ts.createSourceFile(rel, text, ts.ScriptTarget.Latest, true, ts.ScriptKind.TS);
      indexMap.set(rel, buildFileIndex(sf));
    }
    const callersByExport = buildCrossFileCallerIndex(allRepoRels, indexMap, availableFilesSet);
    for (const site of unresolvedSpreadSites) {
      site.deps_hash = computeCrossFileDepsHash(site, indexMap, indexMap, availableFilesSet, callersByExport);
    }
  }
  const staticSites = prepareSites.filter((s) => s.classification === "static").length;
  const dynamicSites = prepareSites.filter((s) => s.classification === "dynamic").length;
  return {
    files,
    prepare_sites: prepareSites,
    sql_summary: {
      total_prepare_sites: prepareSites.length,
      static_sites: staticSites,
      dynamic_sites: dynamicSites,
    },
  };
}

export { countBindPlaceholders };

// CLI entry point for Python orchestrator
if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
  const args = process.argv.slice(2);
  const mode = args[0] || "scan";
  const repoRoot = path.resolve(args[1] || process.cwd());
  if (mode === "scan") {
    const explicitFiles = args.slice(2);
    const result = scanBackendSources(repoRoot, explicitFiles.length > 0 ? explicitFiles : null);
    process.stdout.write(JSON.stringify(result));
  } else {
    process.stderr.write(`Unknown mode: ${mode}\n`);
    process.exit(2);
  }
}
