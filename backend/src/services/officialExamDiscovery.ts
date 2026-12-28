// Public official authority bootstrap; no external search or model API.
import { fetchOfficialUrlSafe, isAllowlistedOfficialUrl } from "./adminAiCopilot";
import { normalizeCatalogQuery, resolveMatchingAuthorities } from "./officialExamCatalog";
import { extractBoardCandidateLinksFromHtml, isMachineListingUrl, resolveBoardAdaptersForExam, type OfficialBoardAdapter } from "./officialBoardAdapters";

export interface DirectoryAuthorityEvidence {
  directoryUrl: string;
  title: string;
  homepage: string;
}

function textOnly(html: string): string {
  return html.replace(/<[^>]*>/g, " ").replace(/&amp;/g, "&").replace(/&nbsp;/g, " ").replace(/\s+/g, " ").trim();
}

/** Search explicitly named authorities in the NIC-maintained IGOD directory.
 * Do not derive guessed hosts or treat arbitrary search results as issuer evidence.
 */
export async function discoverDirectoryAuthority(
  query: string, fetchImpl: typeof fetch = fetch
): Promise<DirectoryAuthorityEvidence | null> {
  const normalized = normalizeCatalogQuery(query);
  const authorityPrefix = normalized.match(/^(.+?\b(?:commission|board|department|authority|university|council)\b)/i)?.[1];
  const q = authorityPrefix || (/^[a-z]{3,10}$/i.test(normalized) ? normalized : "");
  if (!q || q.length > 120) return null;
  const url = "https://igod.gov.in/search?keyword=" + encodeURIComponent(q);
  const page = await fetchOfficialUrlSafe(url, fetchImpl, 8_000, ["igod.gov.in"]).catch(() => null);
  if (!page || page.kind !== "html" || !page.rawHtml || new URL(page.finalUrl).hostname !== "igod.gov.in") return null;
  const hits = new Map<string, DirectoryAuthorityEvidence>();
  for (const m of page.rawHtml.matchAll(/<a\b[^>]*href\s*=\s*["']([^"']+)["'][^>]*>([\s\S]*?)<\/a>/gi)) {
    const title = textOnly(m[2]).slice(0, 220);
    const norm = normalizeCatalogQuery(title);
    // All typed words must establish an exact, contiguous authority name.
    if (!(" " + norm + " ").includes(" " + q + " ")) continue;
    const raw = m[1].replace(/&amp;/g, "&");
    if (!isAllowlistedOfficialUrl(raw)) continue;
    const host = new URL(raw).hostname.toLowerCase();
    if (host === "igod.gov.in") continue;
    hits.set(host, { directoryUrl: page.finalUrl, title, homepage: raw });
  }
  return hits.size === 1 ? [...hits.values()][0] : null;
}

export function isAuthorityOnlyQuery(query: string, boardName: string): boolean {
  const q = normalizeCatalogQuery(query);
  if (!q) return false;
  const auth = resolveMatchingAuthorities(boardName || query);
  return auth.some(a => [a.displayName, a.boardKey, ...a.aliases, boardName].some(label =>
    normalizeCatalogQuery(label) === q));
}

/** Return actual linked notice titles for an unscoped authority, never fill fields from a directory lead. */
export async function discoverAuthorityExamChoices(query: string, boardName: string, fetchImpl: typeof fetch) {
  const authorities = resolveMatchingAuthorities([query, boardName].join(" "));
  const adapters = resolveBoardAdaptersForExam(query, boardName);
  const seeds = new Map<string, OfficialBoardAdapter | undefined>();
  for (const a of adapters) for (const u of a.listingUrls) seeds.set(u, a);
  for (const a of authorities) for (const u of a.listingUrls || a.officialHosts.map(h => "https://" + h + "/")) {
    if (!seeds.has(u)) seeds.set(u, undefined);
  }
  const options = new Set<string>();
  let portal = "";
  const started = Date.now();
  for (const [url, adapter] of [...seeds.entries()].slice(0, 4)) {
    if (Date.now() - started > 13_000) break;
    const page = await fetchOfficialUrlSafe(url, fetchImpl, 4_000, adapter?.officialHosts || authorities.flatMap(a => a.officialHosts)).catch(() => null);
    if (!page || page.kind !== "html" || !page.rawHtml) continue;
    const host = new URL(page.finalUrl).hostname;
    if (!authorities.some(a => a.officialHosts.some(h => host === h || host.endsWith("." + h)))) continue;
    const candidatePortal = isMachineListingUrl(page.finalUrl) ? ([...seeds.keys()].find(u => !isMachineListingUrl(u)) || "") : page.finalUrl;
    const rows = extractBoardCandidateLinksFromHtml(page.rawHtml, page.finalUrl, { examName: query, boardName }, adapter);
    for (const row of rows.pdfCandidates) {
      const title = textOnly(row.contextText || row.anchorText || "").slice(0, 180);
      if (title.length < 12 || !row.cycleYear ||
          /\b(?:result|admit card|answer key|press note|standing order|amendment|corrigendum|extension)\b|परिणाम|प्रेस नोट|उत्तर कुंजी|प्रवेश पत्र|स्थाय[ीि] आदेश|स्थाई आदेश|आवेदन तिथि|अस्वीकृत|रोजगार उत्सव|परीक्षा तिथि|के संबंध|के सम्बंध/iu.test(title)) continue;
      options.add(title);
      if (!portal) portal = candidatePortal;
      if (options.size >= 12) break;
    }
    if (options.size >= 12) break;
  }
  return { options: [...options], portal: portal || [...seeds.keys()].find(u => !isMachineListingUrl(u)) || "" };
}
