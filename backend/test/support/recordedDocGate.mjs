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
