import dns from "node:dns";
import dgram from "node:dgram";
import http from "node:http";
import http2 from "node:http2";
import https from "node:https";
import net from "node:net";
import tls from "node:tls";

const GUARD_SYMBOL = Symbol.for("eve.phase1.offlineNetworkGuard");

const LOOPBACK_HOSTS = new Set([
  "localhost",
  "127.0.0.1",
  "::1",
  "[::1]",
  "0.0.0.0",
  "::ffff:127.0.0.1",
]);

export class OfflineNetworkViolationError extends Error {
  constructor(category, transport) {
    super(`Blocked unexpected outbound ${transport} attempt (category=${category})`);
    this.name = "OfflineNetworkViolationError";
    this.category = category;
    this.transport = transport;
  }
}

export function isLoopbackHost(host) {
  if (!host) return false;
  const normalized = String(host).trim().toLowerCase().replace(/^\[|\]$/g, "");
  if (!normalized) return false;
  if (LOOPBACK_HOSTS.has(normalized) || normalized === "localhost" || normalized.endsWith(".localhost")) {
    return true;
  }
  if (/^127\.\d{1,3}\.\d{1,3}\.\d{1,3}$/.test(normalized)) return true;
  if (/^::ffff:127\.\d{1,3}\.\d{1,3}\.\d{1,3}$/.test(normalized)) return true;
  return false;
}

export function classifyServiceCategory(rawTarget) {
  let host = "";
  let path = "";
  let scheme = "";
  try {
    if (typeof rawTarget === "string" && (rawTarget.includes("://") || rawTarget.startsWith("//"))) {
      const parsed = new URL(rawTarget.startsWith("//") ? `https:${rawTarget}` : rawTarget);
      host = parsed.hostname.toLowerCase();
      path = parsed.pathname.toLowerCase();
      scheme = parsed.protocol.replace(":", "").toLowerCase();
    } else if (rawTarget && typeof rawTarget === "object") {
      if (typeof rawTarget.url === "string") {
        return classifyServiceCategory(rawTarget.url);
      }
      if (typeof rawTarget.hostname === "string" || typeof rawTarget.host === "string") {
        host = String(rawTarget.hostname || rawTarget.host).split(":")[0].toLowerCase();
        path = String(rawTarget.pathname || rawTarget.path || "").split("?")[0].toLowerCase();
        scheme = String(rawTarget.protocol || "").replace(":", "").toLowerCase();
      }
    } else if (typeof rawTarget === "string") {
      host = rawTarget.split(":")[0].toLowerCase();
    }
  } catch {
    return "external_unparsed";
  }

  if (!host) return "external_unknown";
  if (host === "www.googleapis.com" && path.includes("/jwk/")) return "firebase_jwks";
  if (host === "oauth2.googleapis.com") return "google_oauth";
  if (host === "fcm.googleapis.com") return "firebase_fcm";
  if (host === "generativelanguage.googleapis.com") return "gemini_api";
  if (host === "api.telegram.org") return "telegram_api";
  if (host === "identitytoolkit.googleapis.com" || host === "securetoken.googleapis.com") return "firebase_auth";
  if (host.endsWith(".googleapis.com")) return "google_api";
  if (host === "androidpublisher.googleapis.com") return "google_play";
  if (scheme) return `external_${scheme}`;
  return "external_network";
}

function extractHostFromUrlLike(input) {
  if (!input) return null;
  if (input instanceof URL) return input.hostname;
  if (typeof input === "string") {
    try {
      return new URL(input).hostname;
    } catch {
      return null;
    }
  }
  if (typeof input === "object") {
    if (typeof input.url === "string") {
      try {
        return new URL(input.url).hostname;
      } catch {
        return null;
      }
    }
    if (typeof input.hostname === "string" && input.hostname) return input.hostname;
    if (typeof input.host === "string" && input.host) {
      const raw = input.host;
      return raw.startsWith("[") ? raw.slice(0, raw.indexOf("]") + 1) : raw.split(":")[0];
    }
  }
  return null;
}

function extractTargetForCategory(input, fallbackProtocol = "") {
  if (input instanceof URL) return input.toString();
  if (typeof input === "string") return input;
  if (input && typeof input === "object") {
    if (typeof input.url === "string") return input.url;
    return {
      protocol: input.protocol || fallbackProtocol,
      hostname: input.hostname || input.host || "",
      pathname: String(input.pathname || input.path || "").split("?")[0],
    };
  }
  return "";
}

function parseConnectHost(args) {
  if (args.length === 0) return null;
  const first = args[0];
  if (typeof first === "object" && first !== null) {
    // Array form from Socket._normalizeArgs: [{ host, port }, cb]
    if (Array.isArray(first)) return parseConnectHost(first);
    if (first.path && !first.host && !first.port) {
      // Local UNIX domain socket / named pipe
      return "127.0.0.1";
    }
    return first.host || first.hostname || "localhost";
  }
  if (typeof first === "number") {
    return typeof args[1] === "string" ? args[1] : "localhost";
  }
  if (typeof first === "string") {
    // IPC path (starts with / or \\.\pipe)
    if (first.startsWith("/") || first.startsWith("\\\\.\\pipe")) return "127.0.0.1";
    return first;
  }
  return null;
}

function getState() {
  if (!globalThis[GUARD_SYMBOL]) {
    globalThis[GUARD_SYMBOL] = {
      installed: false,
      suppressed: false,
      violations: [],
      originals: {},
      mockFetch: null,
      exitHookRegistered: false,
    };
  }
  return globalThis[GUARD_SYMBOL];
}

function recordViolation(transport, target) {
  const state = getState();
  const category = classifyServiceCategory(target);
  const err = new OfflineNetworkViolationError(category, transport);
  if (!state.suppressed) {
    state.violations.push({ transport, category, at: Date.now() });
  }
  return err;
}

export function getOutboundViolations() {
  return [...getState().violations];
}

export function getOutboundSummary() {
  const counts = {};
  for (const v of getState().violations) {
    const key = `${v.transport}:${v.category}`;
    counts[key] = (counts[key] || 0) + 1;
  }
  return { total: getState().violations.length, byCategory: counts };
}

export function resetOutboundViolationsForTest() {
  getState().violations = [];
}

/** Capture violations inside a scoped self-test without poisoning the parent run exit code. */
export async function captureViolationsForTest(fn) {
  const state = getState();
  const prevSuppressed = state.suppressed;
  const captured = [];
  const prevViolations = state.violations;
  state.violations = [];
  state.suppressed = false;
  try {
    const result = await fn();
    captured.push(...state.violations);
    return { result, violations: captured };
  } finally {
    state.violations = prevViolations;
    state.suppressed = prevSuppressed;
  }
}

/** Install a temporary fetch fixture and reliably restore the prior fetch implementation. */
export async function withMockedFetch(handler, fn) {
  const prevFetch = globalThis.fetch;
  globalThis.fetch = handler;
  try {
    return await fn();
  } finally {
    globalThis.fetch = prevFetch;
  }
}

export function installOfflineGuard() {
  const state = getState();
  if (state.installed) return;
  state.installed = true;

  const origFetch = globalThis.fetch?.bind(globalThis);
  const origHttpRequest = http.request.bind(http);
  const origHttpGet = http.get.bind(http);
  const origHttpsRequest = https.request.bind(https);
  const origHttpsGet = https.get.bind(https);
  const origHttp2Connect = http2.connect.bind(http2);
  const origNetConnect = net.connect.bind(net);
  const origNetCreateConnection = net.createConnection.bind(net);
  const origSocketConnect = net.Socket.prototype.connect;
  const origTlsConnect = tls.connect.bind(tls);
  const origDnsLookup = dns.lookup.bind(dns);
  const origDnsPromisesLookup = dns.promises.lookup.bind(dns.promises);
  const origDnsResolve = dns.resolve.bind(dns);
  const origDnsResolve4 = dns.resolve4.bind(dns);
  const origDnsResolve6 = dns.resolve6.bind(dns);
  const origDnsResolveAny = dns.resolveAny.bind(dns);
  const origDnsResolveCname = dns.resolveCname.bind(dns);
  const origDnsResolveMx = dns.resolveMx.bind(dns);
  const origDnsResolveNs = dns.resolveNs.bind(dns);
  const origDnsResolveTxt = dns.resolveTxt.bind(dns);
  const origDnsResolveSrv = dns.resolveSrv.bind(dns);
  const origDnsResolvePtr = dns.resolvePtr.bind(dns);
  const origDnsResolveSoa = dns.resolveSoa.bind(dns);
  const origDnsPromisesResolve = dns.promises.resolve.bind(dns.promises);
  const origDnsPromisesResolve4 = dns.promises.resolve4.bind(dns.promises);
  const origDnsPromisesResolve6 = dns.promises.resolve6.bind(dns.promises);
  const origDnsPromisesResolveAny = dns.promises.resolveAny.bind(dns.promises);
  const origDnsPromisesResolveCname = dns.promises.resolveCname.bind(dns.promises);
  const origDnsPromisesResolveMx = dns.promises.resolveMx.bind(dns.promises);
  const origDnsPromisesResolveNs = dns.promises.resolveNs.bind(dns.promises);
  const origDnsPromisesResolveTxt = dns.promises.resolveTxt.bind(dns.promises);
  const origDnsPromisesResolveSrv = dns.promises.resolveSrv.bind(dns.promises);
  const origDnsPromisesResolvePtr = dns.promises.resolvePtr.bind(dns.promises);
  const origDnsPromisesResolveSoa = dns.promises.resolveSoa.bind(dns.promises);
  const origDgramSend = dgram.Socket.prototype.send;
  const origDgramConnect = dgram.Socket.prototype.connect;

  state.originals = {
    fetch: origFetch,
    httpRequest: origHttpRequest,
    httpGet: origHttpGet,
    httpsRequest: origHttpsRequest,
    httpsGet: origHttpsGet,
    http2Connect: origHttp2Connect,
    netConnect: origNetConnect,
    netCreateConnection: origNetCreateConnection,
    socketConnect: origSocketConnect,
    tlsConnect: origTlsConnect,
    dnsLookup: origDnsLookup,
    dnsPromisesLookup: origDnsPromisesLookup,
    dnsResolve: origDnsResolve,
    dnsResolve4: origDnsResolve4,
    dnsResolve6: origDnsResolve6,
    dnsResolveAny: origDnsResolveAny,
    dnsResolveCname: origDnsResolveCname,
    dnsResolveMx: origDnsResolveMx,
    dnsResolveNs: origDnsResolveNs,
    dnsResolveTxt: origDnsResolveTxt,
    dnsResolveSrv: origDnsResolveSrv,
    dnsResolvePtr: origDnsResolvePtr,
    dnsResolveSoa: origDnsResolveSoa,
    dnsPromisesResolve: origDnsPromisesResolve,
    dnsPromisesResolve4: origDnsPromisesResolve4,
    dnsPromisesResolve6: origDnsPromisesResolve6,
    dnsPromisesResolveAny: origDnsPromisesResolveAny,
    dnsPromisesResolveCname: origDnsPromisesResolveCname,
    dnsPromisesResolveMx: origDnsPromisesResolveMx,
    dnsPromisesResolveNs: origDnsPromisesResolveNs,
    dnsPromisesResolveTxt: origDnsPromisesResolveTxt,
    dnsPromisesResolveSrv: origDnsPromisesResolveSrv,
    dnsPromisesResolvePtr: origDnsPromisesResolvePtr,
    dnsPromisesResolveSoa: origDnsPromisesResolveSoa,
    dgramSend: origDgramSend,
    dgramConnect: origDgramConnect,
  };

  if (origFetch) {
    globalThis.fetch = function guardedFetch(input, init) {
      const host = extractHostFromUrlLike(input);
      if (host && isLoopbackHost(host)) {
        return origFetch(input, init);
      }
      const err = recordViolation("fetch", extractTargetForCategory(input));
      return Promise.reject(err);
    };
  }

  function wrapHttpMethod(orig, protocol, transport) {
    return function guardedHttp(input, ...rest) {
      const host = extractHostFromUrlLike(input);
      if (host && isLoopbackHost(host)) {
        return orig(input, ...rest);
      }
      if (!host && typeof input === "object" && input !== null && !input.url && !input.host && !input.hostname) {
        // Node defaults unspecified host to localhost
        return orig(input, ...rest);
      }
      throw recordViolation(transport, extractTargetForCategory(input, protocol));
    };
  }

  http.request = wrapHttpMethod(origHttpRequest, "http:", "http");
  http.get = wrapHttpMethod(origHttpGet, "http:", "http");
  https.request = wrapHttpMethod(origHttpsRequest, "https:", "https");
  https.get = wrapHttpMethod(origHttpsGet, "https:", "https");

  http2.connect = function guardedHttp2Connect(authority, ...rest) {
    const host = extractHostFromUrlLike(authority);
    if (host && isLoopbackHost(host)) {
      return origHttp2Connect(authority, ...rest);
    }
    throw recordViolation("http2", extractTargetForCategory(authority, "https:"));
  };

  net.connect = function guardedNetConnect(...args) {
    const host = parseConnectHost(args);
    if (host && isLoopbackHost(host)) {
      return origNetConnect(...args);
    }
    throw recordViolation("net", host || "external");
  };

  net.createConnection = function guardedNetCreateConnection(...args) {
    const host = parseConnectHost(args);
    if (host && isLoopbackHost(host)) {
      return origNetCreateConnection(...args);
    }
    throw recordViolation("net", host || "external");
  };

  net.Socket.prototype.connect = function guardedSocketConnect(...args) {
    const host = parseConnectHost(args);
    if (host && isLoopbackHost(host)) {
      return origSocketConnect.apply(this, args);
    }
    throw recordViolation("socket", host || "external");
  };

  tls.connect = function guardedTlsConnect(...args) {
    const host = parseConnectHost(args);
    if (host && isLoopbackHost(host)) {
      return origTlsConnect(...args);
    }
    throw recordViolation("tls", host || "external");
  };

  dns.lookup = function guardedDnsLookup(hostname, ...rest) {
    if (isLoopbackHost(hostname)) {
      return origDnsLookup(hostname, ...rest);
    }
    const err = recordViolation("dns", hostname);
    const cb = rest[rest.length - 1];
    if (typeof cb === "function") {
      queueMicrotask(() => cb(err));
      return;
    }
    throw err;
  };

  dns.promises.lookup = async function guardedDnsPromisesLookup(hostname, ...rest) {
    if (isLoopbackHost(hostname)) {
      return origDnsPromisesLookup(hostname, ...rest);
    }
    throw recordViolation("dns", hostname);
  };

  for (const [name, orig] of [
    ["resolve", origDnsResolve],
    ["resolve4", origDnsResolve4],
    ["resolve6", origDnsResolve6],
    ["resolveAny", origDnsResolveAny],
    ["resolveCname", origDnsResolveCname],
    ["resolveMx", origDnsResolveMx],
    ["resolveNs", origDnsResolveNs],
    ["resolveTxt", origDnsResolveTxt],
    ["resolveSrv", origDnsResolveSrv],
    ["resolvePtr", origDnsResolvePtr],
    ["resolveSoa", origDnsResolveSoa],
  ]) {
    dns[name] = function guardedDnsResolve(hostname, ...rest) {
      if (isLoopbackHost(hostname)) {
        return orig(hostname, ...rest);
      }
      const err = recordViolation("dns", hostname);
      const cb = rest[rest.length - 1];
      if (typeof cb === "function") {
        queueMicrotask(() => cb(err));
        return;
      }
      throw err;
    };
  }

  for (const [name, orig] of [
    ["resolve", origDnsPromisesResolve],
    ["resolve4", origDnsPromisesResolve4],
    ["resolve6", origDnsPromisesResolve6],
    ["resolveAny", origDnsPromisesResolveAny],
    ["resolveCname", origDnsPromisesResolveCname],
    ["resolveMx", origDnsPromisesResolveMx],
    ["resolveNs", origDnsPromisesResolveNs],
    ["resolveTxt", origDnsPromisesResolveTxt],
    ["resolveSrv", origDnsPromisesResolveSrv],
    ["resolvePtr", origDnsPromisesResolvePtr],
    ["resolveSoa", origDnsPromisesResolveSoa],
  ]) {
    dns.promises[name] = async function guardedDnsPromisesResolve(hostname, ...rest) {
      if (isLoopbackHost(hostname)) {
        return orig(hostname, ...rest);
      }
      throw recordViolation("dns", hostname);
    };
  }

  dgram.Socket.prototype.connect = function guardedDgramConnect(port, address, ...rest) {
    const target = typeof address === "string" ? address : "localhost";
    if (isLoopbackHost(target)) {
      return origDgramConnect.call(this, port, address, ...rest);
    }
    throw recordViolation("udp", target);
  };

  dgram.Socket.prototype.send = function guardedDgramSend(msg, ...rest) {
    // send(msg, [offset, length,] port [, address] [, callback])
    let address = null;
    if (typeof rest[2] === "string") address = rest[2];
    else if (typeof rest[1] === "string") address = rest[1];
    else if (typeof rest[3] === "string") address = rest[3];
    if (!address || isLoopbackHost(address)) {
      return origDgramSend.call(this, msg, ...rest);
    }
    throw recordViolation("udp", address);
  };

  if (!state.exitHookRegistered) {
    state.exitHookRegistered = true;
    process.on("exit", () => {
      if (state.violations.length > 0) {
        const summary = getOutboundSummary();
        const cats = Object.entries(summary.byCategory)
          .sort(([a], [b]) => a.localeCompare(b))
          .map(([k, v]) => `${k}=${v}`)
          .join(", ");
        process.stderr.write(
          `\n[offline-network-guard] FAIL: ${summary.total} unexpected outbound attempt(s): ${cats}\n`
        );
        if (!process.exitCode || process.exitCode === 0) {
          process.exitCode = 1;
        }
      }
    });
  }
}

installOfflineGuard();
