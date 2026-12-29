// EVE-P3-4A: deterministic verification of server-read page evidence.
// Never uses a network model, a filename, or caller-provided OCR as proof.
import { extractPagesFromPdfBytes, type PdfPagesExtractionResult } from "../util/pdfText";
import { extractPaperNumbers, extractStageToken, isAllowlistedOfficialUrl, isDelegatedOfficialCdnUrl, sha256Hex } from "./adminAiCopilot";
import { expandExamSearchTokens, unscopedRajasthanConstableChoices } from "./examDiscoveryBudget";
import { resolveMatchingAuthorities, normalizeCatalogQuery } from "./officialExamCatalog";
import {
  canonicalBoard, canonicalSubject, detectPosts, detectKnownSubjects,
  extractDepartmentToken, extractQualificationLevel, evaluateOfficialDocGate,
  type DirectoryAuthorityEvidence,
  type OfficialDocGateResult, type OfficialDocTargetExam,
} from "./officialDocGate";

export const LOCAL_VERIFIER_VERSION = "eve-official-text-v5";
export const RETIRED_LOCAL_VERIFIER_VERSIONS = ["eve-official-text-v1", "eve-official-text-v2", "eve-official-text-v3", "eve-official-text-v4"];
export function hasEligibleLocalProof(version: string, verifyJson: string | undefined, sha256: string | undefined, sourceUrl?:string, allowManualReview=false): boolean {
  // Historical classifier records are readable but not proof of this policy.
  if (version !== LOCAL_VERIFIER_VERSION) return false;
  try {
    const evidence=JSON.parse(verifyJson||"{}");
    const ev=evidence.scopeEvidence;
    const coverage=ev?.coverage;
    const range=evidence.syllabus_pages;
    return /^[a-f0-9]{64}$/.test(sha256||"") && evidence.verifiedPdfSha256===sha256 &&
      typeof ev?.heading==="string" && ev.heading.length>0 &&
      Array.isArray(ev.variants) && ev.variants.every((v:unknown)=>typeof v==="string") &&
      Array.isArray(ev.excluded) && Array.isArray(ev.restrictions) &&
      typeof ev.sourceUrl==="string" && (ev.origin==="official_source" && isAllowlistedOfficialUrl(ev.sourceUrl) || allowManualReview && ev.origin==="manual_review") && (sourceUrl===undefined || ev.sourceUrl===sourceUrl) &&
      Number.isInteger(ev.cycle) && ev.cycle>=1990 &&
      Number.isInteger(ev.pageCount) && ev.pageCount>0 && ev.pageCount<=200 &&
      Array.isArray(coverage) && coverage.length===ev.pageCount &&
      coverage.every((p:any,i:number)=>p?.page===i+1 && /^[a-f0-9]{64}$/.test(p.textSha256) &&
        Number.isInteger(p.chars) && (p.chars>0 && ["text","visual"].includes(p.method) || p.chars===0 && p.method==="blank" && p.textSha256==="e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")) &&
      Array.isArray(ev.reviewedPages) && ev.reviewedPages.length===ev.pageCount &&
      ev.reviewedPages.every((p:unknown,i:number)=>p===i+1) &&
      Array.isArray(range) && range.length===2 && range.every(Number.isInteger) &&
      range[0]>=1 && range[1]>=range[0] && range[1]<=ev.pageCount;
  } catch { return false; }
}

export interface OfficialListingEvidence {
  // Produced only by server traversal of an official listing, never read from request JSON.
  url: string;
  title: string;
}

const SYLLABUS = /\bsyllab(?:us|i)\b|पाठ्यक्रम/iu;
const NOT_SYLLABUS_HEADING = /\b(?:answer key|admit card|merit list|press note|result notice|training course|basic training|foundation course|induction training|probationer training|in-?service training|training academy|training manual|training programme|passing[\s-]*out parade|physical (?:efficiency|standard) test|withdrawn|cancelled)\b|उत्तर[\s-]*कुंजी|प्रवेश[\s-]*पत्र|परीक्षा[\s-]*परिणाम|निरस्त|प्रशिक्षण[\s-]*(?:पाठ्यक्रम|सत्र|नियमावली)|आधारभूत[\s-]*प्रशिक्षण/iu;
const TRAINING_COURSE_MARKER = /\b(?:basic\s+training\s+(?:syllabus|course|programme|curriculum|manual)|syllabus\s+for\s+(?:basic|induction|foundation|probationer|in-?service|recruit)\s+training|academy\s+training\s+(?:syllabus|curriculum|programme)|foundation\s+(?:course|training)\s+(?:syllabus|curriculum)|induction\s+training\s+(?:syllabus|curriculum)|probationer(?:s|'s)?\s+training\s+(?:syllabus|curriculum)|passing[\s-]*out\s+parade|drill\s+manual)\b|आधारभूत[\s-]*प्रशिक्षण[\s-]*पाठ्यक्रम|प्रशिक्षण[\s-]*पाठ्यक्रम/iu;
const TRAINING_INDOOR_OUTDOOR = /\bindoor\s+(?:subjects?|training|classes?|sessions?)\b[\s\S]{0,600}\boutdoor\s+(?:subjects?|training|classes?|sessions?|activities|drill)\b|\boutdoor\s+(?:subjects?|training|classes?|sessions?)\b[\s\S]{0,600}\bindoor\s+(?:subjects?|training|classes?|sessions?)\b/iu;
const NO_WRITTEN = /\bno written (?:test|examination|exam)\b|लिखित परीक्षा नहीं/iu;

function clean(text: string): string {
  return text.normalize("NFC").replace(/[०-९]/g, d => String("०१२३४५६७८९".indexOf(d)))
    // PDF drawing operators sometimes split a year over two text runs.
    .replace(/\b(19\d|20\d)\s*\n\s*(\d)\b/g, "$1$2")
    .replace(/\s+/g, " ").trim();
}

function cycles(text: string): number[] {
  return [...new Set(Array.from(text.matchAll(/(?:\b(?:exam(?:ination)?|recruitment)\b|भर्ती|परीक्षा)[\s,:–—._-]{0,8}(19\d{2}|20\d{2})\b/giu), m => Number(m[1])))];
}

function standaloneYears(text: string): number[] {
  return [...new Set(Array.from(clean(text).matchAll(/\b(19\d{2}|20\d{2})\b/g), m => Number(m[1])).filter(y => y >= 1990 && y <= 2100))];
}

/**
 * EVE-4B Batch 2.1 (R6): Extract a clean, deduplicated, <=4000-char Syllabus Outline
 * strictly from verified applicable physical pages (excluding instructions, eligibility,
 * exam pattern, and unrelated papers). Never fabricates topics when extraction fails.
 */
export function extractScopedSyllabusOutline(
  pages: ReadonlyArray<{ pageNumber: number; text: string }>,
  verifiedRange: readonly [number, number] | null | undefined,
  maxChars: number = 4000
): { outline: string; status: "extracted" | "unavailable"; pages: string } {
  if (!pages.length) return { outline: "", status: "unavailable", pages: "" };
  const startPage = verifiedRange && verifiedRange.length === 2 ? Math.max(1, verifiedRange[0]) : 1;
  const endPage = verifiedRange && verifiedRange.length === 2 ? Math.max(startPage, verifiedRange[1]) : pages[pages.length - 1].pageNumber;
  const scoped = pages.filter((p) => p.pageNumber >= startPage && p.pageNumber <= endPage);
  if (!scoped.length) return { outline: "", status: "unavailable", pages: "" };

  const SKIP_META_LINE = /^(?:note|notes|instruction|instructions|general instructions|eligibility|age limit|application fee|important dates?|how to apply|scheme of (?:the )?exam(?:ination)?|pattern of (?:question )?paper|exam(?:ination)? pattern|duration|maximum marks|total marks|negative marking|passing marks|minimum qualifying|page \d+|\d+\s*(?:of|\/)\s*\d+|copyright|all rights reserved|disclaimer|http)/iu;
  const HEADING_OR_UNIT = /^(?:unit|module|section|part|chapter|paper|subject|इकाई|भाग|खंड|अध्याय|विषय)[\s:–—._-]*(?:[ivx]+|\d+|[a-z]|[\u0966-\u096f]+)?(?=$|[\s:–—._-])/iu;

  const seen = new Set<string>();
  const kept: string[] = [];
  let charCount = 0;

  for (const page of scoped) {
    const rawLines = String(page.text || "").split(/\r?\n/).map((l) => l.replace(/\s+/g, " ").trim()).filter(Boolean);
    // Stop before explicit exam pattern / marking scheme block if present.
    const patternIdx = rawLines.findIndex((line, i) =>
      /\b(?:pattern\s+of\s+(?:question\s+)?paper|marking\s+scheme|scheme\s+of\s+examination|negative\s+marking)\b/iu.test(
        /^pattern\b/iu.test(line) ? [line, rawLines[i + 1] || ""].join(" ") : line
      )
    );
    const bodyLines = patternIdx >= 0 ? rawLines.slice(0, patternIdx) : rawLines;

    for (const line of bodyLines) {
      if (line.length < 4 || line.length > 260) continue;
      if (SKIP_META_LINE.test(line)) continue;
      if (/^[\d\s.,;:()\-–—/]+$/.test(line)) continue;
      const isUnit = HEADING_OR_UNIT.test(line);
      const hasTopicSubstance = line.split(/\s+/).length >= 2 || isUnit || line.includes(":") || line.includes(",");
      if (!hasTopicSubstance) continue;
      const key = line.normalize("NFC").toLowerCase().replace(/[^\p{L}\p{M}\p{N}]+/gu, " ").trim();
      if (!key || key.length < 4 || seen.has(key)) continue;
      const nextLen = charCount + (kept.length ? 1 : 0) + line.length;
      if (nextLen > maxChars) {
        const remaining = maxChars - charCount - (kept.length ? 1 : 0);
        if (remaining > 24 && kept.length < 2) {
          kept.push(line.slice(0, remaining).trimEnd());
        }
        charCount = maxChars;
        break;
      }
      seen.add(key);
      kept.push(line);
      charCount = nextLen;
    }
    if (charCount >= maxChars) break;
  }

  if (kept.length < 2) {
    return { outline: "", status: "unavailable", pages: "" };
  }
  const pageLabel = startPage === endPage ? `${startPage}` : `${startPage}-${endPage}`;
  return {
    outline: kept.join("\n").slice(0, maxChars).trim(),
    status: "extracted",
    pages: pageLabel,
  };
}

function authorityMatches(host: string, authority: { officialHosts: readonly string[] }): boolean {
  return authority.officialHosts.some(h => host === h || host.endsWith("." + h));
}

function words(s: string): Set<string> {
  return new Set(normalizeCatalogQuery(s).split(" ").filter(Boolean));
}

// These are post/stream qualifiers, not words found in the subject matter.
const VARIANT_PATTERNS: ReadonlyArray<[string, RegExp]> = [
  ["general", /\bgeneral\b(?![\s-]+(?:knowledge|science|studies|awareness|ability|english|hindi|intelligence|reasoning|aptitude|instructions?|conditions?|information|recruitment|notice|category rules))|सामान्य(?!\s+(?:ज्ञान|विज्ञान|अध्ययन|बुद्धि))/iu],
  ["driver", /\bdrivers?\b|चालक/iu],
  ["band", /\bband\b|बैंड|बैण्ड/iu],
  ["mounted", /\bmounted\b|घुड़सवार|घुड़सवार/iu],
  ["telecom", /\btelecom(?:munications?)?\b|दूर[\sं]*संचार|दूरंसचार/iu],
  ["intelligence", /\bintelligence\b|आसूचना/iu],
  ["sports", /\b(?:sports quota|sportsperson)\b|खिलाड़ी|खिलाड़ी/iu],
  ["nontechnical", /\bnon[\s-]*technical\b|गैर[\s-]*तकनीकी/iu],
  ["technical", /\btechnical\b|तकनीकी/iu],
  ["civil_engineering", /\bcivil\s+engineering\b/iu],
  ["mechanical", /\bmechanical\b|यांत्रिक/iu],
  ["electrical", /\belectrical\b|विद्युत/iu],
  ["electronics", /\belectronics\b|इलेक्ट्रॉनिक्स/iu],
];
export function postScopeVariants(raw: string): string[] {
  const value = clean(raw);
  const out = VARIANT_PATTERNS.filter(([, re]) => re.test(value)).map(([key]) => key);
  return out.includes("nontechnical") ? out.filter(v => v !== "technical") : out;
}
/**
 * Applicability is a relation, not a bag of words. A negative or exclusive
 * clause cannot create a positive variant merely by mentioning it. Unknown
 * negation binding in a scope heading fails closed instead of guessing.
 */
export interface PostApplicability {
  variants: string[];
  excluded: string[];
  ambiguous: boolean;
  exclusive: boolean;
}
const NEGATIVE_APPLICABILITY = /\b(?:no\s+longer\s+applicable(?:\s+to)?|no\s+written\s+(?:test|examination|exam|paper)(?:\s+for)?|not\s+(?:applicable|intended|valid|eligible)(?:\s+(?:to|for))?|not\s+for|not\s+shared\s+with|does(?:\s+not|n[’']t)\s+(?:apply|include|cover)(?:\s+to)?|(?:do|shall|will|must)\s+not\s+apply(?:\s+to)?|exclude[sd]?|excluding|except(?:\s+for)?|other\s+than|inapplicable(?:\s+to)?)\b|(?:लिखित\s*परीक्षा\s*नहीं|लागू\s*नहीं|नहीं\s*लागू|अमान्य|मान्य\s*नहीं|पात्र\s*नहीं|सम्मिलित\s*नहीं|शामिल\s*नहीं|के\s*लिए\s*नहीं|को\s*छोड़कर|को\s*छोड़कर|के\s*अतिरिक्त|के\s*अलावा|अपवर्जित|वर्जित)/giu;
const EXCLUSIVE_APPLICABILITY = /\bonly\b|\bsolely\b|\bexclusively\b|केवल|सिर्फ|मात्र/giu;
const SCOPE_BREAK = /[;.!?।\n]|\b(?:but|however|whereas)\b|लेकिन|परंतु|किन्तु/iu;

export function interpretPostApplicability(raw: string, applyExclusivity = true): PostApplicability {
  // Preserve physical line/paragraph boundaries so a negative clause on its
  // own row cannot consume a preceding positive shared heading.
  const rows = raw.split("\n").map(clean).filter(Boolean);
  const joined: string[] = [];
  const marker = (v:string) => new RegExp(NEGATIVE_APPLICABILITY.source,NEGATIVE_APPLICABILITY.flags).test(v);
  for(let i=0;i<rows.length;i++){
    let line=rows[i];
    if(marker(line) && !postScopeVariants(line).length) {
      const next=rows[i+1]||"";
      if(postScopeVariants(next).length && /(?:to|for|except|excluding|के लिए|को)\s*$/iu.test(line)) {
        line+=" "+next; i++;
      } else if(joined.length && postScopeVariants(joined[joined.length-1]).length) {
        line=joined.pop()+" "+line;
      }
    } else if (/^(?:only|solely|exclusively|मात्र)$/iu.test(line) && joined.length) {
      line=joined.pop()+" "+line;
    }
    joined.push(line);
  }
  const text = joined.join("\n");
  const mentioned = postScopeVariants(text);
  const excluded = new Set<string>();
  const exclusiveSets: string[][] = [];
  let ambiguous = false;
  let exclusive = false;
  // Bound each direction to the adjacent clause. For a prefix such as
  // "excluding Driver, Band", include the complete comma-separated list.
  for (const clause of text.split(SCOPE_BREAK)) {
    const variants = postScopeVariants(clause);
    for (const m of clause.matchAll(new RegExp(NEGATIVE_APPLICABILITY.source, NEGATIVE_APPLICABILITY.flags))) {
      const i = m.index || 0;
      const before = clause.slice(0,i).split(/[,;:]|\b(?:and|or)\b(?=\s*not\b)/iu).at(-1) || "";
      const after = clause.slice(i + m[0].length).split(/\b(?:but|however|whereas|applicable to|only for)\b|लेकिन|परंतु|केवल/iu)[0];
      const prefix = postScopeVariants(after);
      const suffix = postScopeVariants(before);
      // Hindi exclusion phrases and "Driver excluded"/"Driver not applicable"
      // naturally bind backwards. If both sides name variants and the grammar
      // doesn't bind cleanly, exclude both rather than allow a disputed scope.
      const backwards = /^(?:लागू|मान्य|पात्र|सम्मिलित|शामिल|के\s*लिए|को\s*छो|के\s*अतिरिक्त|के\s*अलावा|अपवर्जित|वर्जित)/u.test(m[0]) ||
        (/^(?:excluded|inapplicable|not applicable|not eligible)$/i.test(m[0]) && suffix.length>0 && !prefix.length);
      const bound = backwards ? [...suffix,...prefix] : prefix.length ? prefix : suffix;
      if (!bound.length) {
        if (variants.length || /\b(?:syllabus|applicable|post|written|recruitment)\b|पाठ्यक्रम|पद|भर्ती/iu.test(clause)) ambiguous=true;
      } else for (const v of bound) excluded.add(v);
    }
    if (!applyExclusivity) continue;
    for (const m of clause.matchAll(new RegExp(EXCLUSIVE_APPLICABILITY.source, EXCLUSIVE_APPLICABILITY.flags))) {
      if (!variants.length) continue;
      exclusive=true;
      const i=m.index||0;
      if (/\bnot\s*$/i.test(clause.slice(0,i))) continue; // "not only X but also Y" is inclusive.
      const before=clause.slice(0,i).split(/[,;:]/).at(-1)||"";
      const after=clause.slice(i+m[0].length).split(/[,;:]|\b(?:not|except|excluding)\b|नहीं|छोड़कर|छोड़कर/iu)[0];
      const b=postScopeVariants(before), a=postScopeVariants(after);
      if (a.length && b.length && !equalSet(a,b)) {ambiguous=true; continue;}
      const allowed=a.length?a:b;
      if (!allowed.length) ambiguous=true;
      else exclusiveSets.push(allowed);
    }
  }
  if (exclusive && !exclusiveSets.length) ambiguous=true;
  for (const allow of exclusiveSets) {
    for(const v of mentioned) if(!allow.includes(v)) excluded.add(v);
  }
  const variants=mentioned.filter(v=>!excluded.has(v));
  if (exclusiveSets.length>1 && exclusiveSets.some(a=>!equalSet(a,exclusiveSets[0]))) ambiguous=true;
  return {variants,excluded:[...excluded],ambiguous,exclusive};
}
/**
 * A page-bound applicability ledger. Extraction recognizes relation vocabulary;
 * policy evaluates the action, its object, and the named post separately.
 * Negative evidence is never converted to positive evidence by a later heading.
 */
export type SyllabusRestrictionKind = "excluded" | "separate_curriculum" | "no_written_exam" | "withdrawn" | "conflicting";
export interface SyllabusRestriction {
  kind: SyllabusRestrictionKind;
  page: number;
  quote: string;
  variants: string[];
}
const WRITTEN_OBJECT = /\b(?:written|objective|pen and paper)\s*(?:test|examination|exam|paper)?\b|लिखित\s*(?:परीक्षा|परीक्षण)?/iu;
const CURRICULUM_OBJECT = /\b(?:syllab(?:us|i)|curricul(?:um|a)|course outline|exam(?:ination)? scheme)\b|पाठ्यक्रम|परीक्षा योजना/iu;
const DOCUMENT_OBJECT = /\b(?:this|present|current|above|said|aforementioned)\s+(?:document|notice|notification|advertisement|syllabus)\b|(?:यह|इस|उक्त|वर्तमान)\s*(?:विज्ञप्ति|अधिसूचना|पाठ्यक्रम)/iu;
const LIFECYCLE_ACTION = /\b(?:withdraw(?:n|s|al)?|cancel(?:l?ed|lation)|supersed(?:ed|es|ing)|obsolete|rescinded|replaced|revoked|no longer (?:in force|effective|valid)|stands annulled)\b|निरस्त|वापस\s*(?:लिया|ले|ली)|रद्द|अधिक्रमित|प्रतिस्थापित|अप्रभावी/iu;
const EXAM_EXEMPTION = /\b(?:exempt(?:ed|ion)?|waiv(?:ed|er)|not required|need not|does not have to|will not (?:sit|appear|take)|shall not (?:sit|appear|take)|without (?:a |the )?written|no written)\b|छूट|आवश्यक\s*नहीं|अनिवार्य\s*नहीं|नहीं\s*देनी|नहीं\s*होगी|से\s*मुक्त/iu;
const DIFFERENT_CURRICULUM = /\b(?:separate|different|distinct|another|independent|alternative|instead)\b|पृथक|अलग|भिन्न|अन्य/iu;
const APPLICABILITY_ACTION = /\b(?:appl(?:ies|icable|y)|for|follow|govern(?:s|ed)?|prescribed|issued|notified|shall|will|has|have)\b|लागू|के\s*लिए|निर्धारित|प्रकाशित|जारी|होगा|होगी/iu;

// Policy statements are not curriculum topics. Extract relations over the
// population and selection modality; unknown selection policy is review-only.
const SELECTION_OBJECT = /\b(?:selection|recruitment|assessment|skill test|trade test|driving test|proficiency|interview|screening)\b|चयन|भर्ती|कौशल|साक्षात्कार|दक्षता/iu;
const MODALITY = /\b(?:must|shall|required|mandatory|compulsory|optional|may|can|not|no|without|only|alone|solely|exclusively|entirely|appl(?:ies|icable|y)|ceases?|instead|waiv\w*|may be|is|are|will|shall|takes?|consists?|determined|based)\b|केवल|सिर्फ|मात्र|अनिवार्य|वैकल्पिक|नहीं|लागू|आवश्यक|बिना|छूट/iu;
const NEGATED = /\b(?:not|no|without|never|neither)\b|नहीं|बिना|छूट/iu;
const OPTIONAL = /\b(?:optional|may|discretionary|if required|subject to)\b|वैकल्पिक|यदि|शर्त/iu;
const EXCLUSIVE_METHOD = /\b(?:only|alone|solely|exclusively|entirely|instead)\b|केवल|सिर्फ|मात्र/iu;
const CEASES = /\b(?:no longer|ceases? to|not in force|no effect|invalid|not applicable)\b|अप्रभावी|अमान्य|लागू नहीं/iu;
function classifySelectionPolicy(clause:string, population:string[]): {kind:SyllabusRestrictionKind; variants:string[]}[] {
  const variants=postScopeVariants(clause);
  const written=WRITTEN_OBJECT.test(clause);
  const curriculum=CURRICULUM_OBJECT.test(clause)||DOCUMENT_OBJECT.test(clause);
  const selection=SELECTION_OBJECT.test(clause);
  if(!(written||curriculum||selection)||!MODALITY.test(clause)) return [];
  if(!variants.length && curriculum && CEASES.test(clause)) return [{kind:"withdrawn",variants:[]}];
  if(!variants.length) return [];
  const out:{kind:SyllabusRestrictionKind;variants:string[]}[]=[];
  const direct=interpretPostApplicability(clause);
  if(direct.excluded.length) out.push({kind:"excluded",variants:direct.excluded});
  if((written||curriculum)&&EXCLUSIVE_METHOD.test(clause)){
    if(!direct.ambiguous && direct.variants.length && !NEGATED.test(clause)){
      out.push({kind:"excluded",variants:population.filter(v=>!direct.variants.includes(v))});
    } else if(!direct.excluded.length) out.push({kind:"conflicting",variants});
  }
  if(written && (NEGATED.test(clause)||OPTIONAL.test(clause))) {
    if(!direct.excluded.length && !/\bnot only\b/iu.test(clause)) out.push({kind:"conflicting",variants});
  }
  if(selection && !written && EXCLUSIVE_METHOD.test(clause)) out.push({kind:"no_written_exam",variants});
  if(selection && OPTIONAL.test(clause)) out.push({kind:"conflicting",variants});
  // A selection method statement names a decision-bearing population, but
  // does not itself prove that the written test is required. Only clear
  // additive language or a positive written requirement can resolve it.
  if(selection && !written && /\b(?:selection|assessment|skill test|trade test|driving test|proficiency)\b|चयन|कौशल|दक्षता/iu.test(clause) &&
     !/\b(?:in addition|also|followed by|after the written|alongside)\b|के अतिरिक्त|के साथ|इसके बाद/iu.test(clause) &&
     !out.length) out.push({kind:"conflicting",variants});
  return out.filter(r=>r.kind!=="excluded"||r.variants.length>0);
}
export function collectSyllabusRestrictions(pages: readonly {pageNumber:number;text:string}[]): SyllabusRestriction[] {
  const findings: SyllabusRestriction[] = [];
  const seen = new Set<string>();
  const population=postScopeVariants(pages.map(p=>p.text).join("\n"));
  const rows = pages.flatMap(p=>p.text.split("\n").map(clean).filter(Boolean).map(quote=>({page:p.pageNumber,quote})));
  const record = (kind:SyllabusRestrictionKind, page:number, quote:string, variants:string[])=>{
    const key=kind+":"+page+":"+quote+":"+variants.join(",");
    if(!seen.has(key)){seen.add(key);findings.push({kind,page,quote,variants});}
  };
  for(let i=0;i<rows.length;i++){
    const row=rows[i];
    if(findings.length>=512) return [{kind:"conflicting",page:row.page,quote:"Restriction evidence exceeded bounded review capacity.",variants:[]}];
    // A physical row may wrap at a page boundary. Do not merge complete
    // sentences with unrelated curriculum rows; consider bounded adjacent
    // fragments only when a restriction has an incomplete subject/object.
    const clauses=row.quote.split(/[;।!?]|\.(?=\s|$)/u).filter(Boolean);
    for(const clause of clauses){
      for(const relation of classifySelectionPolicy(clause,population)) record(relation.kind,row.page,clause,relation.variants);
      const own=interpretPostApplicability(clause,false);
      if(own.excluded.length) record("excluded",row.page,clause,own.excluded);
      const life=LIFECYCLE_ACTION.test(clause);
      const exemption=EXAM_EXEMPTION.test(clause);
      const separate=DIFFERENT_CURRICULUM.test(clause);
      const negative=new RegExp(NEGATIVE_APPLICABILITY.source,NEGATIVE_APPLICABILITY.flags).test(clause);
      if(!life&&!exemption&&!separate&&!negative) continue;
      const previous=rows[i-1]?.quote||"", next=rows[i+1]?.quote||"";
      const incomplete=!postScopeVariants(clause).length||!(CURRICULUM_OBJECT.test(clause)||WRITTEN_OBJECT.test(clause)||DOCUMENT_OBJECT.test(clause));
      const context=incomplete?[previous,clause,next].join(" ").slice(0,900):clause;
      const object=CURRICULUM_OBJECT.test(context)||DOCUMENT_OBJECT.test(context);
      const variants=postScopeVariants(clause);
      const bound=variants.length?variants:postScopeVariants(context);
      const currentReplacesOlder = /\b(?:this|current|new|revised)\s+(?:syllabus|curriculum|notification)\b.{0,80}\b(?:supersedes|replaces|superseded|replaced)\b.{0,40}\b(?:previous|earlier|old|original)\b/iu.test(clause);
      if(life && object && !currentReplacesOlder){
        // A relevant withdrawal/supersession is terminal. If scope isn't
        // explicit, the whole document must be reviewed/replaced.
        record("withdrawn",row.page,context,variants);
      }
      if(exemption && WRITTEN_OBJECT.test(context)) record(bound.length?"no_written_exam":"conflicting",row.page,context,bound);
      if(separate && CURRICULUM_OBJECT.test(context) && APPLICABILITY_ACTION.test(context) &&
          !SHARED_SCOPE.test(clause)){
        record(bound.length?"separate_curriculum":"conflicting",row.page,context,bound);
      }
      if(negative && !own.excluded.length){
        const wrapped=interpretPostApplicability([previous,clause,next].join("\n"),false);
        if(wrapped.excluded.length) record("excluded",row.page,context,wrapped.excluded);
      }
    }
  }
  return findings;
}
const SHARED_SCOPE = /\b(?:common|shared|for\s+both|applicable\s+to|for\s+all\s+of)\b|संयुक्त|समान|दोनों|के लिए समान/iu;

// Positive curriculum vocabulary, not a document-name allowlist. Unknown subjects
// and unsupported languages are review-only. A heading or generic exam scheme
// on its own cannot establish educational content.
const TOPIC_TERMS = /\b(?:history|historical|heritage|dynast(?:y|ies)|civilization|geograph(?:y|ical)|physiographic|rivers?|climate|agriculture|ecolog(?:y|ical)|biodiversity|natural resources|forests?|constitution(?:al)?|politic(?:al|s)|polity|governance|parliament|jurisprudence|legislation|civil liberties|fundamental rights|econom(?:y|ics|ic)|finance|banking|account(?:ing|ancy)|statistics|probability|algebra|arithmetic|geometry|trigonometry|calculus|matrices|determinants|vectors|ratio|percentage|mathematics|number system|reasoning|analogy|coding|syllogism|physics|chemistry|biology|botany|zoology|genetics|mechanics|kinematics|gravitation|oscillations|thermodynamics|electricity|electrostatics|magnetism|electromagnetic|optics|semiconductor(?:s)?|atomic|chemical|equilibrium|electrochemistry|kinetics|hydrocarbons|biomolecules|cell|physiology|anatomy|nutrition|microbiology|engineering|circuit|algorithm|database|computer|programming|networking|technology|scientific|science|literature|poetry|drama|linguistics|phonetics|grammar|syntax|morphology|vocabulary|synonyms|antonyms|tense|conjugation|punctuation|comprehension|translation|pedagogy|psychology|education|learning|curriculum|assessment|sociology|philosophy|culture|architecture|music|painting|current affairs|logical|mental ability|data interpretation)\b|इतिहास|भूगोल|संविधान|राजनीति|अर्थव्यवस्था|अर्थशास्त्र|गणित|बीजगणित|ज्यामिति|विज्ञान|भौतिकी|रसायन|जीवविज्ञान|पर्यावरण|वनस्पति|प्रौद्योगिकी|व्याकरण|संधि|समास|उपसर्ग|प्रत्यय|पर्यायवाची|विलोम|संज्ञा|सर्वनाम|विशेषण|क्रिया|वाक्य|मुहावरे|साहित्य|मनोविज्ञान|शिक्षण|तर्कशक्ति|सामयिक/giu;
const ADMIN_OR_SCHEME = /\b(?:apply|submit|submission|application|applicant|candidates?\s+(?:must|shall|should|may|are required)|payment|payable|fee|deadline|due date|last date|help\s*desk|contact|instructions?\s+(?:for|to)\s+candidates|eligibility criteria|educational qualifications?|minimum qualification|degree holders?|age limit|vacanc(?:y|ies)|admit card|document verification|selection process|maximum marks|duration of|negative marking|number of questions|multiple choice|equal marks|pattern of question paper)\b|आवेदन|शुल्क|अंतिम तिथि|अभ्यर्थी.*(?:करें|होगा)|प्रवेश पत्र|रिक्तियां|अधिकतम अंक|ऋणात्मक अंक/iu;
const NOT_PRESENT_SYLLABUS = /\bsyllab(?:us|i)\b.{0,100}\b(?:will be|shall be|to be)\s+(?:published|notified|issued|released|uploaded)|\b(?:syllabus|syllabi)\b.{0,80}\b(?:separately|in due course|not yet available)\b|पाठ्यक्रम.{0,80}(?:बाद में|पृथक|अलग से).{0,30}(?:जारी|प्रकाशित)/iu;
function topicTerms(line: string): string[] {
  return [...new Set(Array.from(line.matchAll(new RegExp(TOPIC_TERMS.source, TOPIC_TERMS.flags)), m => m[0].toLowerCase()))];
}
function substantiveTopic(line: string): boolean {
  return line.length >= 18 && line.length <= 300 && !/^(?:general knowledge(?: and general science)?|general studies|general science|general awareness|reasoning and mental ability)$/iu.test(line) && !ADMIN_OR_SCHEME.test(line) &&
    !SYLLABUS.test(line) && !/\b(?:recruitment|competitive examination|public service commission)\b|भर्ती|लोक सेवा आयोग/iu.test(line) &&
    !/[\uFFFD\u0080-\u009f\uE000-\uF8FF]/u.test(line) &&
    topicTerms(line).length > 0 && (line.match(/[\p{L}\p{M}]{2,}/gu) || []).length >= 3;
}
function scopeHeadingLines(text:string): string {
  const rows = text.split("\n").map(t => t.trim()).filter(Boolean);
  const firstTopic = rows.findIndex(substantiveTopic);
  // Stop before a curriculum row so topic names do not become post qualifiers.
  return rows.slice(0, firstTopic >= 0 ? Math.min(firstTopic, 18) : 18).join("\n").slice(0,500);
}
function scopeHeading(text: string): string { return clean(scopeHeadingLines(text)); }
/**
 * A legacy-font language paper may have explicit, server-readable grammar
 * glosses inside a numbered curriculum. Recognize those individual topics;
 * never treat the encoded glyphs or the marks/duration block as curriculum.
 * Restrict to a single-page, explicitly labelled language syllabus, an
 * independently obtained official listing and a bounded numbered outline.
 * This is document identity evidence, not transcription of the hidden glyphs.
 */
function languageGlossaryTopics(text: string, heading: string): string[] {
  if (!/\b(?:hindi|english|sanskrit|urdu)\b|\bदेवनागरी\b|हिन्दी|हिंदी|संस्कृत|उर्दू/iu.test(heading)) return [];
  const rows = text.split("\n").map(t => t.trim()).filter(Boolean);
  const subject = rows.findIndex(t => /^(?:hindi|english|sanskrit|urdu|हिन्दी|हिंदी|संस्कृत|उर्दू)$/iu.test(t));
  if (subject < 0) return [];
  const end = rows.findIndex((t,i) => i>subject && /\bpattern\s+of\s+(?:question\s+)?paper\b/iu.test([t,rows[i+1]||""].join(" ")));
  if (end < 0) return [];
  const block=rows.slice(subject+1,end);
  const numbered=block.map((t,i)=>({t,i})).filter(x=>/^\d{1,2}$/.test(x.t));
  if (numbered.length<5 || numbered.some((x,i)=>Number(x.t)!==i+1 ||
      !block.slice(x.i+1, numbered[i+1]?.i ?? block.length).some(row=>/[\p{L}]/u.test(row)))) return [];
  if (block.some(t=>ADMIN_OR_SCHEME.test(t))) return [];
  const terms = /^(?:mood|aspect|voice|tense|gender|number|person|case|noun|pronoun|adjective|verb|adverb|synonym|antonym|punctuation|syntax|morphology|phonetics)$/iu;
  return [...new Set(block.flatMap(t=>[...t.matchAll(/\(([A-Za-z]{3,25})\)/g)].map(m=>m[1]))
    .filter(t=>terms.test(t)))];
}
function equalSet(a: string[], b: string[]): boolean {
  return a.length === b.length && a.every(v => b.includes(v));
}

export async function verifyOfficialSyllabusText(params: {
  pdfBytes: Uint8Array;
  sourceUrl: string;
  target: OfficialDocTargetExam;
  listing?: OfficialListingEvidence;
  directory?: DirectoryAuthorityEvidence;
  manual?: boolean;
  trustedStandalone?: boolean;
  /** Server-originated visual transcript only; never populated from request JSON. */
  trustedVisualPages?: readonly {page:number;text:string}[];
}): Promise<OfficialDocGateResult> {
  const { target, sourceUrl, listing } = params;
  const reject = (errorCode: string, reason: string, restrictions?: SyllabusRestriction[]): OfficialDocGateResult => ({
    decision: "REJECT", approved: false, reason, errorCode,
    verifierVersion: LOCAL_VERIFIER_VERSION, sourceUrl,
    ...(restrictions?.length ? { restrictions } : {}),
  });
  const host = (() => { try { return new URL(sourceUrl).hostname.toLowerCase(); } catch { return ""; } })();
  // Avoid sending too much untrusted data through the lightweight Worker parser.
  if (params.pdfBytes.length > (params.manual ? 15 : 5) * 1024 * 1024) return reject("DOCUMENT_LIMIT_EXCEEDED", "Large PDF exceeds the bounded automatic verifier.");
  const extracted = await extractPagesFromPdfBytes(params.pdfBytes,{maxPages:200,maxTotalChars:500_000});
  let pageRes: PdfPagesExtractionResult=extracted;
  if(params.trustedVisualPages && extracted.pageAssociationVerified &&
      params.trustedVisualPages.length===extracted.totalPages &&
      params.trustedVisualPages.every((p,i)=>p.page===i+1 && (p.text.trim().length>=30 || extracted.pages[i].independentlyBlank && !p.text.trim()) && p.text.length<=12000)) {
    // Independently parsed readable text remains part of the evidence; visual
    // transcription cannot erase an existing exclusion.
    pageRes={...extracted,qualityStatus:"ok",readablePageCount:extracted.totalPages,pages:extracted.pages.map((p,i)=>p.independentlyBlank?p:({
      ...p,text:params.trustedVisualPages![i].text+"\n"+p.text,quality:"readable",unsupportedReason:undefined,
      containsRasterContent:false,legacyLanguageFont:false,chars:p.text.length+params.trustedVisualPages![i].text.length
    }))};
  }
  if (pageRes.totalPages>200 || pageRes.pages.reduce((n,p)=>n+p.text.length,0)>500_000) {
    return reject("DOCUMENT_LIMIT_EXCEEDED","Document evidence exceeds the bounded automatic verifier.");
  }
  const wanted = postScopeVariants([target.examName,target.post,target.subject].filter(Boolean).join(" "));
  // Evaluate known hard negatives before considering an unreadable-page fallback.
  const restrictions = collectSyllabusRestrictions(pageRes.pages);
  const listingRestrictions = listing ? collectSyllabusRestrictions([{pageNumber:0,text:listing.title}]) : [];
  const allRestrictions = [...restrictions,...listingRestrictions];
  const relevant = allRestrictions.filter(r=>!r.variants.length||wanted.some(v=>r.variants.includes(v)));
  const withdrawn = relevant.filter(r=>r.kind==="withdrawn");
  if(withdrawn.length) return reject("DOCUMENT_WITHDRAWN","Official evidence indicates withdrawal or supersession.",withdrawn);
  const denied = relevant.filter(r=>r.kind==="excluded"||r.kind==="no_written_exam"||r.kind==="separate_curriculum");
  if(denied.length) return reject("POST_APPLICABILITY_EXCLUDED","Official evidence excludes the selected post or assigns a separate curriculum.",denied);
  const conflicts=relevant.filter(r=>r.kind==="conflicting");
  if(conflicts.length) return reject("APPLICABILITY_CONFLICT","Official evidence contains an unresolved applicability restriction.",conflicts);
  if (!pageRes.pageAssociationVerified || pageRes.totalPages > 200 || !pageRes.pages.length) {
    return reject("UNSUPPORTED_DOCUMENT","Physical page structure is not verifiable within supported limits.");
  }
  if (pageRes.qualityStatus !== "ok" || pageRes.pages.some(p => !p.independentlyBlank && (p.quality !== "readable" || p.unsupportedReason || p.containsRasterContent))) {
    return {...reject("DOCUMENT_READABILITY_GAP", "Decision-relevant pages cannot be independently read; offline page review is required."),
      unreadablePages:pageRes.pages.filter(p=>!p.independentlyBlank&&(p.quality!=="readable"||p.unsupportedReason||p.containsRasterContent)).map(p=>p.pageNumber)};
  }
  // Explicitly headed standalone multi-paper documents: every physical page
  // must identify its paper, and the selected paper's pages must form one
  // contiguous section. Never infer a section from page position or a model.
  const selectedPaperNumbers = extractPaperNumbers([target.examName,target.paper].join(" "));
  const pageHeadings = pageRes.pages.map(p => ({
    page:p.pageNumber, heading:scopeHeading(p.text), papers:extractPaperNumbers(scopeHeading(p.text)),
  }));
  const allPaperNumbers = new Set(pageHeadings.flatMap(p=>p.papers));
  const multiPaper = selectedPaperNumbers.length===1 && allPaperNumbers.size>1 &&
    pageHeadings.every(p=>p.papers.length===1 && SYLLABUS.test(p.heading));
  const explicitPaperPages = multiPaper ? pageHeadings.filter(p=>p.papers[0]===selectedPaperNumbers[0]) : [];
  const paperPages = explicitPaperPages.length && explicitPaperPages.every((p,i)=>i===0||p.page===explicitPaperPages[i-1].page+1)
    ? new Set(explicitPaperPages.map(p=>p.page)) : null;
  const identityPage = paperPages ? pageRes.pages[explicitPaperPages[0].page-1] : pageRes.pages[0];
  const head = clean(identityPage?.text || "").slice(0, 400);
  const titleBlock = scopeHeading(identityPage?.text || "");
  const first = clean(identityPage?.text || "");
  const isNoticeHeading = /\b(?:advertisement|notification|recruitment notice)\b|विज्ञप्ति/iu.test(titleBlock);
  if (TRAINING_COURSE_MARKER.test(titleBlock) || TRAINING_COURSE_MARKER.test(head.slice(0, 260)) ||
      (!isNoticeHeading && TRAINING_INDOOR_OUTDOOR.test(first.slice(0, 2500)))) {
    return {...reject("DOC_TYPE_TRAINING_COURSE", "Document is a post-selection training curriculum, not a recruitment examination syllabus."), doc_type: "training_course"};
  }
  if (/\bpress note\b/iu.test(titleBlock) &&
      pageHeadings.every(p=>!SYLLABUS.test(p.heading)) &&
      !pageRes.pages.some(p=>SYLLABUS.test(p.text))) {
    return {...reject("LOCAL_PRESS_NOTE","Verified stored content is a press note, not a syllabus."),doc_type:"press_note"};
  }
  if(allPaperNumbers.size>1 && !paperPages && !/\b(?:notification|advertisement|recruitment notice)\b/iu.test(titleBlock))
    return reject("APPLICABILITY_CONFLICT","Multiple papers require explicit contiguous page headings and a selected paper.");
  const targetAuthorities = resolveMatchingAuthorities(target.boardName || target.examName);
  const documentAuthorities = resolveMatchingAuthorities(head);
  const isDelegatedCdn = isDelegatedOfficialCdnUrl(sourceUrl);
  let issuer = documentAuthorities.find(d => (authorityMatches(host, d) || (isDelegatedCdn && Boolean(listing) && isAllowlistedOfficialUrl(listing!.url) && authorityMatches(new URL(listing!.url).hostname.toLowerCase(), d))) &&
    targetAuthorities.some(t => t.boardKey === d.boardKey));
  if (!issuer && !targetAuthorities.length && params.directory) {
    const d = params.directory;
    const title = d.title.replace(/\s*\([^)]*\).*$/, "").replace(/,.*$/, "").trim();
    const name = normalizeCatalogQuery(title);
    if (isAllowlistedOfficialUrl(d.directoryUrl) && new URL(d.directoryUrl).hostname === "igod.gov.in" &&
        new URL(d.directoryUrl).pathname === "/search" && isAllowlistedOfficialUrl(d.homepage) &&
        new URL(d.homepage).hostname === host && name.length > 8 &&
        normalizeCatalogQuery(head).includes(name) &&
        normalizeCatalogQuery([target.boardName, target.examName].join(" ")).includes(name)) {
      issuer = { displayName: title, boardKey: host, stateCode: "IN", aliases: [title], officialHosts: [host] };
    }
  }
  if (!params.manual && (!isAllowlistedOfficialUrl(sourceUrl) || !issuer)) {
    return reject("ISSUER_UNESTABLISHED", "Official issuing authority could not be established from the source and document heading.");
  }
  if (params.manual && sourceUrl && targetAuthorities.length > 0) {
    const manualHostMatches = targetAuthorities.some((t) => authorityMatches(host, t));
    if (!manualHostMatches) {
      return reject("ISSUER_UNESTABLISHED", "Provided source URL host does not match the resolved issuing authority.");
    }
  }
  if (!params.manual && !params.trustedStandalone && target.requireExactExamIdentity) {
    if (!listing || !isAllowlistedOfficialUrl(listing.url) || !issuer ||
        !authorityMatches(new URL(listing.url).hostname.toLowerCase(), issuer)) {
      return reject("LISTING_EVIDENCE_REQUIRED", "A matching official notice or syllabus listing is required.");
    }
  }
  if (unscopedRajasthanConstableChoices(target.examName,target.boardName,target.post,target.officialYear).length) {
    return reject("POST_SCOPE_REQUIRED","Select a specific Constable post; a generic family name cannot authorize attachment.");
  }
  const targetLabel = [target.examName, target.post, target.subject].filter(Boolean).join(" ");
  const targetPosts = detectPosts(targetLabel);
  const wantedVariants = postScopeVariants(targetLabel);
  const targetVariantSet = new Set(wantedVariants);
  const notice = /\b(?:advertisement|notification|recruitment notice)\b|विज्ञप्ति/iu.test(titleBlock);
  const scopeSharedLine = (line: string, variants: string[]) => {
    const scope = interpretPostApplicability(line);
    // Prove sharing using the affirmative clause, not "applicable to" inside
    // a negative clause. A clearly excluded third variant does not prevent
    // legitimate sharing by the remaining explicitly named posts.
    const negative = [...line.matchAll(new RegExp(NEGATIVE_APPLICABILITY.source,NEGATIVE_APPLICABILITY.flags))][0];
    const positiveLine = negative ? line.slice(0,negative.index).replace(/[,;:\s]+$/,"") : line;
    return SYLLABUS.test(positiveLine) && variants.length > 1 && !scope.ambiguous &&
      (SHARED_SCOPE.test(positiveLine) || /\bfor\b.+\band\b|के लिए.+और/iu.test(positiveLine)) &&
      variants.every(v=>scope.variants.includes(v) && postScopeVariants(positiveLine).includes(v));
  };
  const sectionMatches = notice ? pageRes.pages.flatMap(p => {
    const heading = scopeHeading(p.text);
    const applicability = interpretPostApplicability(scopeHeadingLines(p.text));
    const variants = applicability.variants;
    const shared = p.text.split("\n").slice(0,18).some(line=>scopeSharedLine(line,variants));
    if (applicability.ambiguous || wantedVariants.some(v=>applicability.excluded.includes(v)) || !SYLLABUS.test(heading) || !/\b(?:written|objective)\b|लिखित/iu.test(heading) ||
        !wantedVariants.every(v=>variants.includes(v)) ||
        (!equalSet(wantedVariants,variants) && !(wantedVariants.length && shared)) ||
        NO_WRITTEN.test(heading)) return [];
    return [{page:p.pageNumber,heading,variants,shared,applicability}];
  }) : [];
  const selectedSection = sectionMatches.length === 1 ? sectionMatches[0] : undefined;
  if ((!SYLLABUS.test(titleBlock) && !selectedSection) || NOT_SYLLABUS_HEADING.test(head.slice(0, 160)) || NOT_PRESENT_SYLLABUS.test(first)) {
    return reject("LOCAL_DOC_TYPE_UNESTABLISHED", "Document heading or contents do not establish a written examination syllabus.");
  }
  if (notice && !selectedSection) return reject("APPLICABILITY_CONFLICT","A single applicable written syllabus section could not be established.");
  const actualHeading = selectedSection?.heading || titleBlock;
  const identityHeading = notice ? titleBlock + " " + actualHeading : titleBlock;
  const docPosts = detectPosts(identityHeading);
  const sectionPosts = detectPosts(actualHeading);
  if (!equalSet(targetPosts, docPosts) && !(selectedSection && equalSet(targetPosts,sectionPosts))) {
    return reject("POST_MISMATCH", "The PDF heading does not establish the requested post.");
  }
  const sourceWords = words(identityHeading);
  const group = (value: string) => {
    const token = clean(value).toLowerCase().match(/\bgroup[\s_-]*(iia|iv|iii|ii|i|[0-9]+a?|[a-f])\b/)?.[1] || "";
    return ({ i: "1", ii: "2", iia: "2a", iii: "3", iv: "4" } as Record<string, string>)[token] || token;
  };
  const targetGroup = group(targetLabel);
  if (targetGroup && group(identityHeading) !== targetGroup) return reject("GROUP_MISMATCH", "Exact examination group could not be established.");
  const authorityWords = words([target.boardName, issuer?.displayName, ...(issuer?.aliases || [])].join(" "));
  const ignored = new Set(["examination", "exam", "recruitment", "syllabus", "notice", "paper", "part", "stage", "of", "for", "the", "and", "i", "ii", "iii", "iv", "v", "combined", "competitive", "test", "prelims", "preliminary", "main", "mains", "in", "english", "hindi"]);
  const expandedPosts = detectPosts(expandExamSearchTokens(targetLabel).join(" "));
  const gradeWords = new Set(expandedPosts.some(p => ["school_lecturer", "senior_teacher", "primary_teacher"].includes(p)) ? ["grade", "1st", "2nd", "3rd", "first", "second", "third"] : []);
  // RPSC conducts the recruitment for the Police department; its issuer
  // heading need not repeat the employer name for an otherwise exact SI scope.
  const examTitle = issuer?.boardKey === "rpsc" && targetPosts.includes("sub_inspector")
    ? targetLabel.replace(/^rajasthan police\s+/i, "") : targetLabel;
  const selectedApplicability = selectedSection?.applicability || interpretPostApplicability(scopeHeadingLines(identityPage?.text || ""));
  let documentVariants = selectedApplicability.variants;
  // An explicit exclusion anywhere in the readable official document overrides
  // positive scope words, even across line/page boundaries. Never inherit
  // exclusivity from unrelated curriculum prose; inspect direct negative clauses.
  const excludedVariants=[...new Set([...selectedApplicability.excluded,...allRestrictions.filter(r=>r.kind!=="conflicting").flatMap(r=>r.variants)])];
  if (selectedApplicability.ambiguous || wantedVariants.some(v=>excludedVariants.includes(v))) {
    return reject("POST_APPLICABILITY_EXCLUDED", "The official document excludes the selected post or its applicability is conflicting.");
  }
  documentVariants = documentVariants.filter(v=>!excludedVariants.includes(v));
  const docVariantSet = new Set(documentVariants);
  const explicitShared = selectedSection?.shared || (identityPage?.text || "").split("\n").slice(0,18)
    .some(line=>scopeSharedLine(line,documentVariants));
  const sharedApplicable = wantedVariants.length > 0 &&
    wantedVariants.every(v => docVariantSet.has(v)) && explicitShared;
  if (!equalSet(wantedVariants, documentVariants) && !sharedApplicable) {
    return reject("POST_VARIANT_MISMATCH", "The document does not explicitly establish the selected post variant or a common syllabus covering it.");
  }
  const remaining = [...words(examTitle)].filter(w => !authorityWords.has(w) && !ignored.has(w) && !gradeWords.has(w) &&
    !/^\d+$/.test(w) && !detectPosts(w).some(p => targetPosts.includes(p)) &&
    !postScopeVariants(w).some(v => targetVariantSet.has(v)) &&
    !(group(targetLabel) && (w === "group" || /^[iv]+$/.test(w))));
  if ((!targetPosts.length && !remaining.length && !targetGroup) || remaining.some(w => !sourceWords.has(w))) {
    return reject("EXAM_IDENTITY_UNESTABLISHED", "The PDF does not establish a specific requested examination.");
  }
  if ((NO_WRITTEN.test(actualHeading) && !sharedApplicable) || (wantedVariants.includes("band") && NO_WRITTEN.test(pageRes.pages.map(p => p.text).join(" ")))) {
    return reject("NO_WRITTEN_PAPER", "The official document does not establish a written paper for the selected post.");
  }
  const wantedYear = target.officialYear || cycles(clean(target.examName))[0] ||
    Number(target.examName.match(/\b(19\d{2}|20\d{2})\b/)?.[1] || 0);
  const docYears = cycles(head);
  const headStandaloneYears = standaloneYears(head);
  if(paperPages && pageHeadings.some(p=>cycles(p.heading).length!==1 || cycles(p.heading)[0]!==docYears[0]))
    return reject("CYCLE_UNESTABLISHED","Multi-paper document contains ambiguous recruitment cycles.");
  if(paperPages && explicitPaperPages.some(p=>p.heading!==titleBlock))
    return reject("APPLICABILITY_CONFLICT","Selected paper has inconsistent page headings.");
  const listingExplicitYears = listing ? cycles(clean(listing.title)) : [];
  const listingYears = listingExplicitYears.length ? listingExplicitYears : (listing ? standaloneYears(listing.title) : []);
  // Allow authoritative listing context to establish cycle year ONLY when PDF heading omits
  // an explicit "exam/recruitment <year>" phrase and contains no conflicting year.
  let effectiveCycleYear = 0;
  if (docYears.length === 1) {
    effectiveCycleYear = docYears[0];
  } else if (docYears.length === 0 && listingYears.length === 1 && headStandaloneYears.every(y => y === listingYears[0])) {
    effectiveCycleYear = listingYears[0];
  } else if (docYears.length === 0 && headStandaloneYears.length === 1 && !listingYears.length) {
    effectiveCycleYear = headStandaloneYears[0];
  }
  if (!effectiveCycleYear || (wantedYear && effectiveCycleYear !== wantedYear) ||
      (listingYears.length && (listingYears.length !== 1 || listingYears[0] !== effectiveCycleYear))) {
    return reject("CYCLE_UNESTABLISHED", "Recruitment cycle is absent, ambiguous or conflicts with the selected cycle.");
  }
  const wantedPaper = extractPaperNumbers([target.examName, target.paper].join(" "));
  const papers = extractPaperNumbers(selectedSection ? actualHeading : head);
  if (wantedPaper.length && (wantedPaper.length !== 1 || papers.length !== 1 || wantedPaper[0] !== papers[0])) {
    return reject("PAPER_MISMATCH", "Exact paper could not be established from the PDF heading.");
  }
  const wantedStage = extractStageToken(target.stage || target.examName);
  if (wantedStage && extractStageToken(identityHeading) !== wantedStage) {
    return reject("STAGE_MISMATCH", "Exact stage could not be established.");
  }
  if (target.department && extractDepartmentToken(head) !== extractDepartmentToken(target.department)) {
    return reject("DEPARTMENT_MISMATCH", "Exact department could not be established.");
  }
  if (target.level && extractQualificationLevel(head) !== extractQualificationLevel(target.level)) {
    return reject("LEVEL_MISMATCH", "Exact level could not be established.");
  }
  if (listing && !params.manual) {
    const listed = clean(listing.title);
    const listedPosts = detectPosts(listed);
    const listedPapers = extractPaperNumbers(listed);
    const listedApplicability = interpretPostApplicability(listed);
    const listedVariants = listedApplicability.variants;
    let listingHostConfirmsExam = false;
    try {
      const lHost = new URL(listing.url).hostname.toLowerCase();
      const matchesHost = (d: string) => lHost === d || lHost.endsWith("." + d);
      const tLower = targetLabel.toLowerCase();
      const lLower = listed.toLowerCase();
      if (SYLLABUS.test(listed)) {
        if (matchesHost("jeemain.nta.nic.in") && /\bjee\b/.test(tLower) && !/\bjee\s*adv/.test(tLower) && !/\bjee\s*adv/.test(lLower) && !/\bneet\b/.test(lLower)) {
          listingHostConfirmsExam = true;
        } else if (matchesHost("jeeadv.ac.in") && /\bjee\s*adv/.test(tLower) && !/\bjee\s*main/.test(lLower) && !/\bneet\b/.test(lLower)) {
          listingHostConfirmsExam = true;
        } else if (matchesHost("neet.nta.nic.in") && /\bneet\b/.test(tLower) && !/\bjee\b/.test(lLower)) {
          listingHostConfirmsExam = true;
        }
      }
    } catch {}
    if (listedApplicability.ambiguous || wantedVariants.some(v=>listedApplicability.excluded.includes(v)) ||
        (targetPosts.length && !targetPosts.every(p => listedPosts.includes(p)) && !listingHostConfirmsExam) ||
        (listedVariants.length > 0 && !wantedVariants.every(v => listedVariants.includes(v))) ||
        (wantedPaper.length && (paperPages ? !listedPapers.includes(wantedPaper[0]) : listedPapers.length !== 1 || listedPapers[0] !== wantedPaper[0])) ||
        (targetGroup && group(listed) !== targetGroup)) {
      return reject("LISTING_IDENTITY_MISMATCH", "Official listing does not identify the selected examination scope.");
    }
  }
  const targetSubject = canonicalSubject(target.subject);
  // Only a subject in the document title (not its topic list) can establish scope.
  const explicitSubject = titleBlock.match(/(?:\bsubject\s*[:–—-]|विषय\s*[:–—-])\s*([^:–—]{2,80})/iu)?.[1] || "";
  const headerSubjects = detectKnownSubjects(explicitSubject || (targetSubject ? titleBlock : ""));
  if (targetSubject && !headerSubjects.includes(targetSubject)) {
    return reject("SUBJECT_MISMATCH", "Exact subject could not be established.");
  }
  if (notice && params.trustedStandalone) return reject("LISTING_EVIDENCE_REQUIRED", "A notice requires explicit section evidence from an official listing.");
  const evidence = pageRes.pages.flatMap(p => {
    if(paperPages && !paperPages.has(p.pageNumber)) return [];
    const lines = p.text.split("\n").map(t => t.trim()).filter(Boolean);
    // The exam-pattern block is metadata, not curriculum. Exclude all
    // rows from its explicit heading onwards even if subject names recur.
    const pattern = lines.findIndex((line, i) => /\bpattern\s+of\s+(?:question\s+)?paper\b/iu.test([line, lines[i+1] || ""].join(" ")));
    const beforeScheme = pattern >= 0 ? lines.slice(0, pattern) : lines;
    const subsectionStart = notice ? beforeScheme.findIndex(line=>SYLLABUS.test(line) &&
      !NOT_PRESENT_SYLLABUS.test(line) && (line.length <= 180)) : 0;
    if (subsectionStart < 0) return [];
    const applicableRows = beforeScheme.slice(subsectionStart);
    const otherScope = applicableRows.findIndex((line,i)=>i>0 &&
      (SYLLABUS.test(line) || /\b(?:written examination|written test)\b/iu.test(line)) &&
      postScopeVariants(line).some(v=>!targetVariantSet.has(v)) &&
      !SHARED_SCOPE.test(line));
    const scopedRows = otherScope >= 0 ? applicableRows.slice(0,otherScope) : applicableRows;
    if (notice && p.pageNumber !== selectedSection?.page) return [];
    const samples = scopedRows.filter(substantiveTopic).slice(0, 12);
    return samples.map(text => ({page:p.pageNumber,text}));
  });
  let usedLegacyGlossary = false;
  if (evidence.length < 3 && !params.manual && !notice && listing && SYLLABUS.test(listing.title) && wantedPaper.length === 1 && papers.length === 1 && pageRes.totalPages === 1 && pageRes.pages[0].legacyLanguageFont) {
    const glossary = languageGlossaryTopics(pageRes.pages[0].text,titleBlock);
    if (glossary.length >= 3) {
      usedLegacyGlossary = true;
      evidence.push(...glossary.map(text=>({page:1,text})));
    }
  }
  const seen = new Set<string>();
  const unique = evidence.filter(s => {
    const key = clean(s.text).toLowerCase().replace(/[^\p{L}\p{M}\p{N}]+/gu," ");
    if (seen.has(key)) return false;
    seen.add(key); return true;
  });
  const terms = new Set(unique.flatMap(s => [...topicTerms(s.text), ...(/^(?:mood|aspect|voice|gender|number|person|case|noun|pronoun|adjective|verb|adverb)$/i.test(s.text) ? [s.text] : [])]));
  const pages = [...new Set(unique.map(s => s.page))].sort((a,b)=>a-b);
  if (unique.length < 3 || terms.size < 3 || !pages.length || pages[0] !== 1 && !notice && !paperPages ||
      pages.some((p,i) => i > 0 && p !== pages[i-1]+1) || (notice && pages.length !== 1)) {
    return reject("INSUFFICIENT_CURRICULUM_EVIDENCE", "Insufficient distinct, readable curriculum topics in the applicable syllabus section.");
  }
  // Retain only page-bound direct quotations, not admin instructions or headings.
  if(paperPages && explicitPaperPages.some(p=>!evidence.some(e=>e.page===p.page)))
    return reject("INSUFFICIENT_CURRICULUM_EVIDENCE","A selected paper page is missing curriculum content.");
  const topic_samples = unique.slice(0, 20);
  const verifiedRange: [number, number] = paperPages ? [explicitPaperPages[0].page,explicitPaperPages.at(-1)!.page] : [pages[0], pages[pages.length - 1]];
  const outlineRes = extractScopedSyllabusOutline(pageRes.pages, verifiedRange, 4000);
  const result = evaluateOfficialDocGate({
    doc_type: notice ? "notification_with_syllabus" : "syllabus",
    is_original_govt_document: params.manual ? undefined : Boolean(issuer),
    page1_heading: head,
    board: issuer?.displayName || canonicalBoard(head),
    post: [...(selectedSection && sectionPosts.length ? sectionPosts : docPosts), ...documentVariants].join(" ").replace(/_/g, " "),
    department: extractDepartmentToken(head).replace(/_/g, " "),
    level: extractQualificationLevel(head),
    subject: targetSubject || (headerSubjects.length === 1 ? headerSubjects[0] : ""),
    paper: papers.map(n => "Paper " + n).join(" / "),
    advt_no: "", issue_date: "", cycle_year: effectiveCycleYear,
    syllabus_pages: verifiedRange, topic_samples,
  }, { ...target, requireExactExamIdentity: true }, { sourceUrl });
  return { ...result, verifierVersion: LOCAL_VERIFIER_VERSION, ...(listing ? { listingEvidence: listing } : {}), ...(params.directory ? { directoryEvidence: params.directory } : {}),
    ...(result.approved ? {
      syllabusOutline: outlineRes.outline,
      syllabusOutlineStatus: outlineRes.status,
      syllabusOutlinePages: outlineRes.pages,
      scopeEvidence: { variants: documentVariants, excluded: excludedVariants, shared: explicitShared, restrictions, reviewedPages: pageRes.pages.map(p=>p.pageNumber),
        heading: selectedSection && sectionPosts.length ? actualHeading : identityHeading,
        sourceUrl, origin:params.manual?"manual_review" as const:"official_source" as const, cycle:effectiveCycleYear, pageCount:extracted.totalPages,
        coverage:await Promise.all(pageRes.pages.map(async p=>({page:p.pageNumber,chars:p.text.length,textSha256:await sha256Hex(p.text),method:p.independentlyBlank?"blank" as const:params.trustedVisualPages?"visual" as const:"text" as const}))),
        method: usedLegacyGlossary ? "legacy_language_glossary" : "readable_curriculum" },
      reason: usedLegacyGlossary
        ? "Official document identity and numbered language syllabus verified from readable grammar glosses; encoded text still needs OCR review."
        : "Official source and readable curriculum verified without an external AI provider."
    } : {}) };
}
