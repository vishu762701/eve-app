// Recorded classifier JSON fixture helper for backend tests (NO live Gemini calls).

export function makeApprovedClassification(overrides = {}) {
  return {
    doc_type: "syllabus",
    page1_heading: "Official Competitive Examination Detailed Syllabus",
    board: "",
    post: "",
    level: "",
    subject: "",
    paper: "",
    advt_no: "01/2025",
    issue_date: "2025-01-15",
    cycle_year: 2025,
    syllabus_pages: [1, 4],
    topic_samples: [
      { page: 1, text: "General Knowledge and Current Affairs" },
      { page: 2, text: "Quantitative Aptitude and Reasoning" },
      { page: 3, text: "Language Comprehension and Subject Fundamentals" },
    ],
    ...overrides,
  };
}

export function approvedClassifier(overrides = {}) {
  return async () => ({
    classification: makeApprovedClassification(overrides),
    modelUsed: "recorded-json",
  });
}

/**
 * Intercepts Gemini Files API upload/generateContent/DELETE calls inside a globalThis.fetch mock
 * so direct route tests (e.g. POST /api/exams/:id/syllabus) pass the real BLIND officialDocGate.
 */
export function maybeHandleGeminiGateFetch(url, init, overrides = {}) {
  const s = String(url);
  if (s.includes("/upload/v1beta/files")) {
    return new Response(
      JSON.stringify({
        file: {
          name: "files/recorded_gate_pdf",
          uri: "https://generativelanguage.googleapis.com/v1beta/files/recorded_gate_pdf",
          mimeType: "application/pdf",
          state: "ACTIVE",
        },
      }),
      { status: 200, headers: { "Content-Type": "application/json" } }
    );
  }
  if ((init?.method || "GET") === "GET" && s.includes("/v1beta/files/recorded_gate_pdf")) {
    return new Response(
      JSON.stringify({
        name: "files/recorded_gate_pdf",
        uri: "https://generativelanguage.googleapis.com/v1beta/files/recorded_gate_pdf",
        mimeType: "application/pdf",
        state: "ACTIVE",
      }),
      { status: 200, headers: { "Content-Type": "application/json" } }
    );
  }
  if (
    s.includes("generativelanguage.googleapis.com") &&
    s.includes(":generateContent") &&
    String(init?.body || "").includes("files/recorded_gate_pdf")
  ) {
    return new Response(
      JSON.stringify({
        candidates: [
          {
            content: {
              parts: [{ text: JSON.stringify(makeApprovedClassification(overrides)) }],
            },
          },
        ],
      }),
      { status: 200, headers: { "Content-Type": "application/json" } }
    );
  }
  if ((init?.method || "GET") === "DELETE" && s.includes("files/recorded_gate_pdf")) {
    return new Response("{}", { status: 200, headers: { "Content-Type": "application/json" } });
  }
  return null;
}

// These helpers are for persistence/transport fixtures, not classifier tests.
// The bytes are a real, page-tree PDF; persisted proof describes those exact
// bytes and known fixture pages. Production never imports this module.
import { createHash } from "node:crypto";
import { extractPagesFromPdfBytes } from "../../src/util/pdfText.ts";
import { LOCAL_VERIFIER_VERSION, postScopeVariants, verifyOfficialSyllabusText } from "../../src/services/officialSyllabusVerification.ts";

export function readableFixturePdf(heading, year=2026, extra="", pageCount=1, options={}) {
  const pageTexts=options.pageTexts || Array.from({length:pageCount},(_,i)=>[
    i===0?heading+" Examination "+year+" Syllabus":"Continuation of syllabus",
    "History and development of Indian civilization",
    "Geography and environmental science fundamentals",
    "Constitutional law and public administration",
    extra||"Quantitative aptitude and reasoning exercises"
  ]);
  pageCount=pageTexts.length;
  const objects=["<< /Type /Catalog /Pages 2 0 R >>", "<< /Type /Pages /Kids ["+pageTexts.map((_,i)=>(3+i*2)+" 0 R").join(" ")+"] /Count "+pageCount+" >>"];
  for(const [i,lines] of pageTexts.entries()){
    const stream="BT /F1 12 Tf 40 750 Td "+lines.map((line,j)=>(j?"0 -20 Td ":"")+(/[^\x00-\x7f]/.test(line)?"<FEFF"+Buffer.from(line,"utf16le").swap16().toString("hex")+"> Tj":"("+line.replace(/[\\()]/g,"\\$&")+") Tj")).join("\n")+" ET";
    objects.push("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 "+(3+pageCount*2)+" 0 R >> >> /Contents "+(4+i*2)+" 0 R >>",
      "<< /Length "+Buffer.byteLength(stream)+" >>\nstream\n"+stream+"\nendstream");
  }
  objects.push("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>");
  let pdf="%PDF-1.4\n"; const offsets=[0];
  for(const [i,obj] of objects.entries()){offsets.push(Buffer.byteLength(pdf));pdf+=(i+1)+" 0 obj\n"+obj+"\nendobj\n";}
  const tail=(xref)=>"xref\n0 "+offsets.length+"\n0000000000 65535 f \n"+offsets.slice(1).map(o=>String(o).padStart(10,"0")+" 00000 n \n").join("")+"trailer\n<< /Root 1 0 R /Size "+offsets.length+" >>\nstartxref\n"+xref+"\n%%EOF\n";
  const bodySize=Buffer.byteLength(pdf);
  if(options.sizeBytes){
    let pad=options.sizeBytes-bodySize-Buffer.byteLength(tail(bodySize));
    for(let i=0;i<4;i++) pad=options.sizeBytes-bodySize-Buffer.byteLength(tail(bodySize+pad));
    if(pad<0) throw new Error("Fixture exceeds requested size");
    // PDF comments before xref, not garbage appended after EOF. Xref offsets
    // remain correct and startxref includes the padding.
    const row="%"+ " ".repeat(78)+"\n";
    pdf+=row.repeat(Math.floor(pad/80));
    if(pad%80) pdf+=" ".repeat(pad%80);
  }
  pdf+=tail(Buffer.byteLength(pdf));
  if(options.sizeBytes && Buffer.byteLength(pdf)!==options.sizeBytes) throw new Error("Incorrect fixture size");
  return new Uint8Array(Buffer.from(pdf));
}

export async function currentFixtureProof(bytes,{heading,sourceUrl,year=2026,manual=false,classification={},pageRange}){
  const extracted=await extractPagesFromPdfBytes(bytes);
  if(!extracted.pageAssociationVerified||!extracted.pages.length||extracted.pages.some(p=>!p.text.trim()||p.unsupportedReason||p.containsRasterContent)) throw new Error("Fixture has no complete readable page coverage: "+heading);
  const sha256=createHash("sha256").update(bytes).digest("hex");
  const pageCount=extracted.totalPages;
  const verifyJson=JSON.stringify({...classification,syllabus_pages:pageRange||[1,pageCount],verifiedPdfSha256:sha256,scopeEvidence:{
    heading,sourceUrl,origin:manual?"manual_review":"official_source",cycle:year,pageCount,variants:postScopeVariants(heading),excluded:[],restrictions:[],shared:false,
    reviewedPages:extracted.pages.map(p=>p.pageNumber),coverage:extracted.pages.map(p=>({page:p.pageNumber,textSha256:createHash("sha256").update(p.text).digest("hex"),chars:p.text.length,method:"text"}))
  }});
  return {sha256,verifierVersion:LOCAL_VERIFIER_VERSION,verifyJson,fileSizeBytes:bytes.byteLength};
}

/** Current proof from the actual production gate, not a recorded classifier. */
export async function verifiedFixtureProof(bytes,{heading,sourceUrl,year=2026,manual=false,target={}}) {
  const gate=await verifyOfficialSyllabusText({pdfBytes:bytes,sourceUrl,
    target:{examName:heading,officialYear:year,...target},
    manual,trustedStandalone:!manual});
  if(!gate.approved || !gate.scopeEvidence) throw new Error("Invalid approved fixture: "+heading+" / "+gate.errorCode+" / "+gate.reason);
  const sha256=createHash("sha256").update(bytes).digest("hex");
  return {sha256,verifierVersion:gate.verifierVersion,fileSizeBytes:bytes.length,
    verifyJson:JSON.stringify({...gate.classification,scopeEvidence:gate.scopeEvidence,verifiedPdfSha256:sha256})};
}
