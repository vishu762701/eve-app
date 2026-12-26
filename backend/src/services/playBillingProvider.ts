// ============================================================================
// Payment Provider Abstraction & Google Play Developer API Billing Provider
// Pure Cloudflare Workers runtime (Web Crypto only, zero Node-only packages)
// ============================================================================

import { Env } from "../types";

export interface PlayPurchaseVerificationResult {
  valid: boolean;
  kind: "product" | "subscription";
  packageName: string;
  productId: string;
  orderId: string;
  purchaseState: "PURCHASED" | "PENDING" | "CANCELLED" | "ON_HOLD" | "PAUSED" | "EXPIRED" | "UNKNOWN";
  acknowledgementState: "ACKNOWLEDGED" | "UNACKNOWLEDGED";
  obfuscatedExternalAccountId?: string;
  basePlanId?: string;
  orderIdSource?: "line_item" | "legacy_top_level" | "missing";
  expiryTimeMillis?: number | null;
  autoRenewing?: boolean;
  isTestPurchase?: boolean;
  rawState?: string;
  httpStatus?: number;
  error?: string;
}

export interface PaymentProvider {
  readonly name: string;
  isConfigured(env: Pick<Env, "GOOGLE_PLAY_SERVICE_ACCOUNT_JSON" | "GOOGLE_PLAY_PACKAGE_NAME">): boolean;
  verifyPurchase(
    env: Pick<Env, "GOOGLE_PLAY_SERVICE_ACCOUNT_JSON" | "GOOGLE_PLAY_PACKAGE_NAME">,
    params: {
      productId: string;
      purchaseToken: string;
      kind?: "product" | "subscription";
      basePlanId?: string;
    },
    fetchImpl?: typeof fetch
  ): Promise<PlayPurchaseVerificationResult>;
  acknowledgePurchase(
    env: Pick<Env, "GOOGLE_PLAY_SERVICE_ACCOUNT_JSON" | "GOOGLE_PLAY_PACKAGE_NAME">,
    params: {
      productId: string;
      purchaseToken: string;
      kind?: "product" | "subscription";
    },
    fetchImpl?: typeof fetch
  ): Promise<{ acknowledged: boolean; error?: string }>;
}

interface ParsedPlayServiceAccount {
  client_email: string;
  private_key: string;
}

let cachedPlayToken: { token: string; expiresAt: number; clientEmail: string } | null = null;

export function resetPlayBillingTokenCacheForTests(): void {
  cachedPlayToken = null;
}

export async function sha256Hex(value: string): Promise<string> {
  const bytes = new TextEncoder().encode(value);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

export function timingSafeEqualStrings(a: string, b: string): boolean {
  const enc = new TextEncoder();
  const ab = enc.encode(a);
  const bb = enc.encode(b);
  const len = Math.max(ab.length, bb.length);
  let diff = ab.length ^ bb.length;
  for (let i = 0; i < len; i++) {
    diff |= (ab[i] ?? 0) ^ (bb[i] ?? 0);
  }
  return diff === 0;
}

function base64UrlEncode(data: Uint8Array | string): string {
  const bytes = typeof data === "string" ? new TextEncoder().encode(data) : data;
  let binary = "";
  for (let i = 0; i < bytes.length; i++) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

function pemToArrayBuffer(pem: string): ArrayBuffer {
  const clean = pem
    .replace(/-----BEGIN PRIVATE KEY-----/g, "")
    .replace(/-----END PRIVATE KEY-----/g, "")
    .replace(/\s+/g, "");
  const binary = atob(clean);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes.buffer;
}

export function parsePlayServiceAccount(raw?: string): ParsedPlayServiceAccount | null {
  if (!raw || typeof raw !== "string") return null;
  try {
    const parsed = JSON.parse(raw);
    if (
      parsed &&
      typeof parsed.client_email === "string" &&
      typeof parsed.private_key === "string" &&
      parsed.client_email.trim().length > 0 &&
      parsed.private_key.includes("PRIVATE KEY")
    ) {
      return {
        client_email: parsed.client_email.trim(),
        private_key: parsed.private_key,
      };
    }
  } catch {}
  return null;
}

export function getConfiguredPlayPackageName(
  env: Pick<Env, "GOOGLE_PLAY_PACKAGE_NAME">
): string {
  const pkg = String(env.GOOGLE_PLAY_PACKAGE_NAME || "").trim();
  return pkg || "com.eve.app";
}

async function getPlayAccessToken(
  sa: ParsedPlayServiceAccount,
  fetchImpl: typeof fetch
): Promise<string | null> {
  const now = Date.now();
  if (
    cachedPlayToken &&
    cachedPlayToken.clientEmail === sa.client_email &&
    cachedPlayToken.expiresAt > now + 60_000
  ) {
    return cachedPlayToken.token;
  }

  const nowSec = Math.floor(now / 1000);
  const header = base64UrlEncode(JSON.stringify({ alg: "RS256", typ: "JWT" }));
  const claim = base64UrlEncode(
    JSON.stringify({
      iss: sa.client_email,
      scope: "https://www.googleapis.com/auth/androidpublisher",
      aud: "https://oauth2.googleapis.com/token",
      iat: nowSec,
      exp: nowSec + 3600,
    })
  );
  const unsigned = `${header}.${claim}`;

  const key = await crypto.subtle.importKey(
    "pkcs8",
    pemToArrayBuffer(sa.private_key),
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const sig = new Uint8Array(
    await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(unsigned))
  );
  const assertion = `${unsigned}.${base64UrlEncode(sig)}`;

  const res = await fetchImpl("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: `grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion=${encodeURIComponent(assertion)}`,
  });
  if (!res.ok) return null;

  const json = (await res.json().catch(() => null)) as {
    access_token?: string;
    expires_in?: number;
  } | null;
  if (!json?.access_token) return null;

  const expiresInMs = Math.max(300, Number(json.expires_in || 3600)) * 1000;
  cachedPlayToken = {
    token: json.access_token,
    expiresAt: now + expiresInMs,
    clientEmail: sa.client_email,
  };
  return json.access_token;
}

export class GooglePlayBillingProvider implements PaymentProvider {
  readonly name = "PLAY_BILLING";

  isConfigured(env: Pick<Env, "GOOGLE_PLAY_SERVICE_ACCOUNT_JSON" | "GOOGLE_PLAY_PACKAGE_NAME">): boolean {
    return parsePlayServiceAccount(env.GOOGLE_PLAY_SERVICE_ACCOUNT_JSON) !== null;
  }

  async verifyPurchase(
    env: Pick<Env, "GOOGLE_PLAY_SERVICE_ACCOUNT_JSON" | "GOOGLE_PLAY_PACKAGE_NAME">,
    params: {
      productId: string;
      purchaseToken: string;
      kind?: "product" | "subscription";
      basePlanId?: string;
    },
    fetchImpl: typeof fetch = fetch
  ): Promise<PlayPurchaseVerificationResult> {
    const packageName = getConfiguredPlayPackageName(env);
    const kind = params.kind === "subscription" ? "subscription" : "product";
    const sa = parsePlayServiceAccount(env.GOOGLE_PLAY_SERVICE_ACCOUNT_JSON);
    if (!sa) {
      return {
        valid: false,
        kind,
        packageName,
        productId: params.productId,
        orderId: "",
        purchaseState: "UNKNOWN",
        acknowledgementState: "UNACKNOWLEDGED",
        error: "Google Play service account is not configured",
      };
    }

    const accessToken = await getPlayAccessToken(sa, fetchImpl).catch(() => null);
    if (!accessToken) {
      return {
        valid: false,
        kind,
        packageName,
        productId: params.productId,
        orderId: "",
        purchaseState: "UNKNOWN",
        acknowledgementState: "UNACKNOWLEDGED",
        httpStatus: 502,
        error: "Failed to authenticate with Google Play OAuth2",
      };
    }

    const encPkg = encodeURIComponent(packageName);
    const encProd = encodeURIComponent(params.productId);
    const encToken = encodeURIComponent(params.purchaseToken);
    const url =
      kind === "subscription"
        ? `https://androidpublisher.googleapis.com/androidpublisher/v3/applications/${encPkg}/purchases/subscriptionsv2/tokens/${encToken}`
        : `https://androidpublisher.googleapis.com/androidpublisher/v3/applications/${encPkg}/purchases/products/${encProd}/tokens/${encToken}`;

    let res: Response;
    try {
      res = await fetchImpl(url, {
        method: "GET",
        headers: { Authorization: `Bearer ${accessToken}` },
      });
    } catch {
      return {
        valid: false,
        kind,
        packageName,
        productId: params.productId,
        orderId: "",
        purchaseState: "UNKNOWN",
        acknowledgementState: "UNACKNOWLEDGED",
        httpStatus: 502,
        error: "Google Play API request failed",
      };
    }

    if (!res.ok) {
      return {
        valid: false,
        kind,
        packageName,
        productId: params.productId,
        orderId: "",
        purchaseState: "UNKNOWN",
        acknowledgementState: "UNACKNOWLEDGED",
        httpStatus: res.status,
        error: `Google Play verification returned HTTP ${res.status}`,
      };
    }

    const data = (await res.json().catch(() => null)) as Record<string, any> | null;
    if (!data || typeof data !== "object") {
      return {
        valid: false,
        kind,
        packageName,
        productId: params.productId,
        orderId: "",
        purchaseState: "UNKNOWN",
        acknowledgementState: "UNACKNOWLEDGED",
        httpStatus: 502,
        error: "Invalid JSON response from Google Play API",
      };
    }

    if (kind === "subscription") {
      const subState = String(data.subscriptionState || "").trim();
      const returnedPackage = String(data.packageName || "").trim();
      if (returnedPackage && returnedPackage !== packageName) {
        return {
          valid: false,
          kind,
          packageName: returnedPackage,
          productId: params.productId,
          orderId: "",
          purchaseState: "UNKNOWN",
          acknowledgementState: "UNACKNOWLEDGED",
          orderIdSource: "missing",
          rawState: subState,
          error: "Subscription package mismatch",
        };
      }

      const lineItems = Array.isArray(data.lineItems) ? data.lineItems : [];
      if (lineItems.length === 0) {
        return {
          valid: false,
          kind,
          packageName,
          productId: params.productId,
          orderId: "",
          purchaseState: "UNKNOWN",
          acknowledgementState: "UNACKNOWLEDGED",
          orderIdSource: "missing",
          httpStatus: 502,
          rawState: subState,
          error: "Subscription response missing line items",
        };
      }

      let candidateLines = lineItems;
      if (params.productId) {
        candidateLines = candidateLines.filter(
          (item: any) => String(item?.productId || "").trim() === params.productId
        );
        if (candidateLines.length === 0) {
          return {
            valid: false,
            kind,
            packageName,
            productId: String(lineItems[0]?.productId || "").trim(),
            orderId: "",
            purchaseState: "UNKNOWN",
            acknowledgementState: "UNACKNOWLEDGED",
            orderIdSource: "missing",
            rawState: subState,
            error: "Subscription product mismatch",
          };
        }
      }

      const expectedBasePlanId = String(params.basePlanId || "").trim();
      if (expectedBasePlanId) {
        candidateLines = candidateLines.filter(
          (item: any) => String(item?.offerDetails?.basePlanId || "").trim() === expectedBasePlanId
        );
        if (candidateLines.length === 0) {
          return {
            valid: false,
            kind,
            packageName,
            productId: params.productId,
            orderId: "",
            purchaseState: "UNKNOWN",
            acknowledgementState: "UNACKNOWLEDGED",
            orderIdSource: "missing",
            rawState: subState,
            error: "Subscription base plan mismatch",
          };
        }
      }

      if (candidateLines.length !== 1) {
        return {
          valid: false,
          kind,
          packageName,
          productId: params.productId,
          orderId: "",
          purchaseState: "UNKNOWN",
          acknowledgementState: "UNACKNOWLEDGED",
          orderIdSource: "missing",
          rawState: subState,
          error: "Ambiguous subscription line items",
        };
      }

      const selectedLine = candidateLines[0] || {};
      const returnedProductId = String(selectedLine.productId || params.productId || "").trim();
      const returnedBasePlanId = String(selectedLine.offerDetails?.basePlanId || "").trim();

      let orderId = "";
      let orderIdSource: PlayPurchaseVerificationResult["orderIdSource"] = "missing";
      const hasLineOrderField = Object.prototype.hasOwnProperty.call(selectedLine, "latestSuccessfulOrderId");
      const lineSuccessfulOrderId =
        typeof selectedLine.latestSuccessfulOrderId === "string"
          ? selectedLine.latestSuccessfulOrderId.trim()
          : "";
      if (lineSuccessfulOrderId) {
        orderId = lineSuccessfulOrderId;
        orderIdSource = "line_item";
      } else if (!hasLineOrderField && lineItems.length === 1) {
        const legacyOrderId = typeof data.latestOrderId === "string" ? data.latestOrderId.trim() : "";
        if (legacyOrderId) {
          orderId = legacyOrderId;
          orderIdSource = "legacy_top_level";
        }
      }

      const expiryParsed = selectedLine.expiryTime ? Date.parse(String(selectedLine.expiryTime)) : NaN;
      const expiryTimeMillis = Number.isFinite(expiryParsed) ? expiryParsed : null;

      let purchaseState: PlayPurchaseVerificationResult["purchaseState"] = "UNKNOWN";
      if (
        subState === "SUBSCRIPTION_STATE_ACTIVE" ||
        subState === "SUBSCRIPTION_STATE_IN_GRACE_PERIOD"
      ) {
        purchaseState = "PURCHASED";
      } else if (subState === "SUBSCRIPTION_STATE_PENDING") {
        purchaseState = "PENDING";
      } else if (subState === "SUBSCRIPTION_STATE_EXPIRED") {
        purchaseState = "EXPIRED";
      } else if (
        subState === "SUBSCRIPTION_STATE_CANCELED" ||
        subState === "SUBSCRIPTION_STATE_PENDING_PURCHASE_CANCELED"
      ) {
        purchaseState = "CANCELLED";
      } else if (subState === "SUBSCRIPTION_STATE_ON_HOLD") {
        purchaseState = "ON_HOLD";
      } else if (subState === "SUBSCRIPTION_STATE_PAUSED") {
        purchaseState = "PAUSED";
      }

      const ackState =
        String(data.acknowledgementState || "") === "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED"
          ? "ACKNOWLEDGED"
          : "UNACKNOWLEDGED";
      const obfuscatedExternalAccountId = String(
        data.externalAccountIdentifiers?.obfuscatedExternalAccountId || ""
      ).trim();

      return {
        valid: purchaseState === "PURCHASED",
        kind,
        packageName,
        productId: returnedProductId || params.productId,
        orderId,
        purchaseState,
        acknowledgementState: ackState,
        obfuscatedExternalAccountId: obfuscatedExternalAccountId || undefined,
        basePlanId: returnedBasePlanId || undefined,
        orderIdSource,
        expiryTimeMillis,
        autoRenewing: Boolean(selectedLine.autoRenewingPlan?.autoRenewEnabled),
        isTestPurchase: Boolean(data.testPurchaseContext),
        rawState: subState,
      };
    }

    // One-time product (purchases.products.get)
    const rawPurchaseState = Number(data.purchaseState);
    let purchaseState: PlayPurchaseVerificationResult["purchaseState"] = "UNKNOWN";
    if (rawPurchaseState === 0) purchaseState = "PURCHASED";
    else if (rawPurchaseState === 1) purchaseState = "CANCELLED";
    else if (rawPurchaseState === 2) purchaseState = "PENDING";

    const ackState = Number(data.acknowledgementState) === 1 ? "ACKNOWLEDGED" : "UNACKNOWLEDGED";
    const obfuscatedExternalAccountId = String(data.obfuscatedExternalAccountId || "").trim();

    return {
      valid: purchaseState === "PURCHASED",
      kind,
      packageName,
      productId: String(data.productId || params.productId).trim(),
      orderId: String(data.orderId || "").trim(),
      purchaseState,
      acknowledgementState: ackState,
      obfuscatedExternalAccountId: obfuscatedExternalAccountId || undefined,
      expiryTimeMillis: null,
      isTestPurchase: data.purchaseType === 0,
      rawState: String(data.purchaseState ?? ""),
    };
  }

  async acknowledgePurchase(
    env: Pick<Env, "GOOGLE_PLAY_SERVICE_ACCOUNT_JSON" | "GOOGLE_PLAY_PACKAGE_NAME">,
    params: {
      productId: string;
      purchaseToken: string;
      kind?: "product" | "subscription";
    },
    fetchImpl: typeof fetch = fetch
  ): Promise<{ acknowledged: boolean; error?: string }> {
    const packageName = getConfiguredPlayPackageName(env);
    const kind = params.kind === "subscription" ? "subscription" : "product";
    const sa = parsePlayServiceAccount(env.GOOGLE_PLAY_SERVICE_ACCOUNT_JSON);
    if (!sa) {
      return { acknowledged: false, error: "Google Play service account is not configured" };
    }
    const accessToken = await getPlayAccessToken(sa, fetchImpl).catch(() => null);
    if (!accessToken) {
      return { acknowledged: false, error: "Failed to authenticate with Google Play OAuth2" };
    }

    const encPkg = encodeURIComponent(packageName);
    const encProd = encodeURIComponent(params.productId);
    const encToken = encodeURIComponent(params.purchaseToken);
    const url =
      kind === "subscription"
        ? `https://androidpublisher.googleapis.com/androidpublisher/v3/applications/${encPkg}/purchases/subscriptions/${encProd}/tokens/${encToken}:acknowledge`
        : `https://androidpublisher.googleapis.com/androidpublisher/v3/applications/${encPkg}/purchases/products/${encProd}/tokens/${encToken}:acknowledge`;

    try {
      const res = await fetchImpl(url, {
        method: "POST",
        headers: {
          Authorization: `Bearer ${accessToken}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({ developerPayload: "eve_backend_verified" }),
      });
      if (!res.ok) {
        return { acknowledged: false, error: `Google Play acknowledge returned HTTP ${res.status}` };
      }
      return { acknowledged: true };
    } catch {
      return { acknowledged: false, error: "Google Play acknowledge request failed" };
    }
  }
}

export const defaultPlayBillingProvider = new GooglePlayBillingProvider();
