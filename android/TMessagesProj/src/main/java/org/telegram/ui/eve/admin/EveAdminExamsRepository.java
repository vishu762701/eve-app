package org.telegram.ui.eve.admin;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.ui.eve.auth.EveBackendClient;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Future;

/**
 * Domain repository for Exams, Sub-Exams, Generated Tests, Questions, Syllabus PDFs,
 * Cutoffs, AI Prompt settings, and Exam/Test avatars.
 */
public final class EveAdminExamsRepository {

    private final EveAdminRepoCore core;

    EveAdminExamsRepository(EveAdminRepoCore core) {
        this.core = core;
    }

    public EveAdminRepository.ExamsCatalogData getCachedExamsCatalog() {
        Object mem = core.parsedMemoryCache.get("parsed:catalog");
        if (mem instanceof EveAdminRepository.ExamsCatalogData) {
            return (EveAdminRepository.ExamsCatalogData) mem;
        }
        if (EveAdminRepoCore.isMainThread()) {
            core.runOnBackgroundQueue(this::hydrateExamsCatalogFromDisk);
            return null;
        }
        return hydrateExamsCatalogFromDisk();
    }

    @Nullable
    private EveAdminRepository.ExamsCatalogData hydrateExamsCatalogFromDisk() {
        String exRaw = core.getSwrJson("catalog_exams");
        String tsRaw = core.getSwrJson("catalog_tests");
        if (exRaw.isEmpty()) return null;
        try {
            List<EveAdminModels.AdminExamItem> ex = EveAdminModels.AdminExamItem.parseList(new JSONArray(exRaw));
            List<EveAdminModels.AdminGeneratedTestItem> ts = tsRaw.isEmpty()
                    ? Collections.emptyList()
                    : EveAdminModels.AdminGeneratedTestItem.parseList(new JSONArray(tsRaw));
            EveAdminRepository.ExamsCatalogData data = new EveAdminRepository.ExamsCatalogData(ex, ts);
            core.parsedMemoryCache.put("parsed:catalog", data);
            return data;
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminExamsRepository", "getCachedExamsCatalog parse failed", t);
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    public List<EveAdminModels.AdminGeneratedTestItem> getCachedGeneratedTests(String examId) {
        String cleanExamId = examId != null ? examId.trim() : "";
        String key = !cleanExamId.isEmpty() ? "tests_" + cleanExamId : "catalog_tests";
        String parsedKey = "parsed:tests:" + key;
        Object mem = core.parsedMemoryCache.get(parsedKey);
        if (mem instanceof List<?>) {
            return (List<EveAdminModels.AdminGeneratedTestItem>) mem;
        }
        if (EveAdminRepoCore.isMainThread()) {
            core.runOnBackgroundQueue(() -> hydrateGeneratedTestsFromDisk(cleanExamId, key, parsedKey));
            return Collections.emptyList();
        }
        return hydrateGeneratedTestsFromDisk(cleanExamId, key, parsedKey);
    }

    private List<EveAdminModels.AdminGeneratedTestItem> hydrateGeneratedTestsFromDisk(String cleanExamId, String key, String parsedKey) {
        String raw = core.getSwrJson(key);
        if (raw.isEmpty() && !"catalog_tests".equals(key)) {
            String allRaw = core.getSwrJson("catalog_tests");
            if (!allRaw.isEmpty()) {
                try {
                    List<EveAdminModels.AdminGeneratedTestItem> out = new ArrayList<>();
                    for (EveAdminModels.AdminGeneratedTestItem t : EveAdminModels.AdminGeneratedTestItem.parseList(new JSONArray(allRaw))) {
                        if (cleanExamId.equals(t.examId)) out.add(t);
                    }
                    core.parsedMemoryCache.put(parsedKey, Collections.unmodifiableList(out));
                    return out;
                } catch (Throwable t) {
                    EveErrorReporter.report("EveAdminExamsRepository", "getCachedGeneratedTests fallback parse failed", t);
                }
            }
            return Collections.emptyList();
        }
        if (raw.isEmpty()) return Collections.emptyList();
        try {
            List<EveAdminModels.AdminGeneratedTestItem> parsed =
                    Collections.unmodifiableList(EveAdminModels.AdminGeneratedTestItem.parseList(new JSONArray(raw)));
            core.parsedMemoryCache.put(parsedKey, parsed);
            return parsed;
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminExamsRepository", "getCachedGeneratedTests parse failed", t);
            return Collections.emptyList();
        }
    }

    public void loadExamsCatalogAsync(EveAdminRepository.ResultCallback<EveAdminRepository.ExamsCatalogData> callback) {
        core.withAdminToken(callback, token -> {
            Future<JSONArray> examsArrFuture = core.executor.submit(() -> core.client.fetchExamsJson(token));
            Future<JSONArray> testsArrFuture = core.executor.submit(() -> core.client.fetchGeneratedTestsJson(token, null));
            try {
                JSONArray exArr = examsArrFuture.get();
                JSONArray tsArr = testsArrFuture.get();
                if (exArr != null) core.putSwrJson("catalog_exams", exArr.toString());
                if (tsArr != null) core.putSwrJson("catalog_tests", tsArr.toString());
                EveAdminRepository.ExamsCatalogData result = new EveAdminRepository.ExamsCatalogData(
                        EveAdminModels.AdminExamItem.parseList(exArr),
                        EveAdminModels.AdminGeneratedTestItem.parseList(tsArr));
                core.parsedMemoryCache.put("parsed:catalog", result);
                core.postSuccess(callback, result);
            } catch (Exception ex) {
                throw EveAdminRepoCore.unwrapBackendException(ex, "/api/exams");
            }
        });
    }

    public List<EveAdminModels.AdminGeneratedTestItem> fetchGeneratedTests(String token, String examId) throws EveBackendClient.BackendException {
        JSONArray arr = core.client.fetchGeneratedTestsJson(token, examId);
        List<EveAdminModels.AdminGeneratedTestItem> parsed = EveAdminModels.AdminGeneratedTestItem.parseList(arr);
        if (arr != null) {
            String key = examId != null && !examId.trim().isEmpty()
                    ? "tests_" + examId.trim() : "catalog_tests";
            core.putSwrJson(key, arr.toString());
            core.parsedMemoryCache.put("parsed:tests:" + key, Collections.unmodifiableList(parsed));
        }
        return parsed;
    }

    public String createExamWithParent(
            String token,
            String examName,
            String category,
            int timeLimitMinutes,
            int questionCount,
            String testNumber,
            String negativeMarkingText,
            String publishMode,
            String generationPrompt,
            String parentExamId) throws EveBackendClient.BackendException {
        return createExamWithParent(
                token, examName, category, timeLimitMinutes, questionCount, testNumber,
                negativeMarkingText, publishMode, generationPrompt, parentExamId, "bilingual");
    }

    public String createExamWithParent(
            String token,
            String examName,
            String category,
            int timeLimitMinutes,
            int questionCount,
            String testNumber,
            String negativeMarkingText,
            String publishMode,
            String generationPrompt,
            String parentExamId,
            @Nullable String aiLanguage) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("examName", examName);
            payload.put("category", category);
            payload.put("timeLimitMinutes", timeLimitMinutes);
            payload.put("questionCount", questionCount);
            payload.put("testNumber", testNumber);
            payload.put("negativeMarkingText", negativeMarkingText);
            payload.put("publishMode", publishMode);
            payload.put("generationPrompt", generationPrompt != null ? generationPrompt : "");
            String cleanLang = aiLanguage != null && !aiLanguage.trim().isEmpty()
                    ? aiLanguage.trim().toLowerCase(Locale.US)
                    : "bilingual";
            payload.put("aiLanguage", cleanLang);
            if (parentExamId != null && !parentExamId.trim().isEmpty()) {
                payload.put("parentExamId", parentExamId.trim());
            }
        } catch (JSONException ignored) {
            // Literal JSON keys with primitive/String values cannot throw JSONException.
        }
        JSONObject root = core.client.postJsonRoot("/api/exams", token, payload);
        core.invalidateExamAndTestCaches(null);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return data != null ? data.optString("id", "") : "";
    }

    public JSONObject createExamFullPayload(String token, JSONObject payload) throws EveBackendClient.BackendException {
        JSONObject root = core.client.postJsonRoot("/api/exams", token, payload != null ? payload : new JSONObject());
        core.invalidateExamAndTestCaches(null);
        return root != null ? root.optJSONObject("data") : null;
    }

    public void updateExamFullPayload(String token, String examId, JSONObject payload) throws EveBackendClient.BackendException {
        core.client.putJsonRoot("/api/exams/" + EveAdminRepoCore.encode(examId), token, payload != null ? payload : new JSONObject());
        core.invalidateExamAndTestCaches(examId);
    }

    /** R2/R3: Fetch server-authoritative official syllabus metadata & readiness on exam reopen. */
    @Nullable
    public EveAdminModels.OfficialSyllabusMeta fetchExamOfficialSyllabusMeta(
            String token,
            @NonNull String examId) throws EveBackendClient.BackendException {
        String cleanId = examId.trim();
        if (cleanId.isEmpty()) return null;
        JSONObject root = core.client.getJsonRoot("/api/exams/" + EveAdminRepoCore.encode(cleanId), token);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        if (data == null) return null;
        return EveAdminModels.OfficialSyllabusMeta.fromJson(data.optJSONObject("officialSyllabusMeta"));
    }

    @SuppressWarnings("unchecked")
    public List<EveAdminModels.ExamPresetItem> getCachedExamPresets() {
        Object mem = core.parsedMemoryCache.get("parsed:exam_presets");
        if (mem instanceof List<?>) {
            return (List<EveAdminModels.ExamPresetItem>) mem;
        }
        String raw = core.getSwrJson("exam_presets");
        if (raw.isEmpty()) return Collections.emptyList();
        try {
            List<EveAdminModels.ExamPresetItem> parsed =
                    Collections.unmodifiableList(EveAdminModels.ExamPresetItem.parseList(new JSONArray(raw)));
            core.parsedMemoryCache.put("parsed:exam_presets", parsed);
            return parsed;
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    public List<EveAdminModels.ExamPresetItem> fetchExamPresets(
            String token,
            @Nullable String region,
            @Nullable String query) throws EveBackendClient.BackendException {
        StringBuilder path = new StringBuilder("/api/admin/exam-presets");
        String sep = "?";
        if (region != null && !region.trim().isEmpty()) {
            path.append(sep).append("region=").append(EveAdminRepoCore.encode(region.trim()));
            sep = "&";
        }
        if (query != null && !query.trim().isEmpty()) {
            path.append(sep).append("q=").append(EveAdminRepoCore.encode(query.trim()));
        }
        JSONObject root = core.client.getJsonRoot(path.toString(), token);
        JSONArray arr = root != null ? root.optJSONArray("data") : null;
        if (arr != null && (region == null || region.trim().isEmpty()) && (query == null || query.trim().isEmpty())) {
            core.putSwrJson("exam_presets", arr.toString());
        }
        List<EveAdminModels.ExamPresetItem> parsed =
                Collections.unmodifiableList(EveAdminModels.ExamPresetItem.parseList(arr));
        if ((region == null || region.trim().isEmpty()) && (query == null || query.trim().isEmpty())) {
            core.parsedMemoryCache.put("parsed:exam_presets", parsed);
        }
        return parsed;
    }

    public EveAdminModels.ExamPresetItem saveExamPreset(
            String token,
            @Nullable String presetId,
            JSONObject payload) throws EveBackendClient.BackendException {
        JSONObject root = (presetId == null || presetId.trim().isEmpty())
                ? core.client.postJsonRoot("/api/admin/exam-presets", token, payload)
                : core.client.putJsonRoot("/api/admin/exam-presets/" + EveAdminRepoCore.encode(presetId.trim()), token, payload);
        core.parsedMemoryCache.remove("parsed:exam_presets");
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return EveAdminModels.ExamPresetItem.fromJson(data);
    }

    /**
     * Pack 8C: Fast live online exam suggestions for the New Exam autocomplete field.
     * Uses D1 cache + 60/hr suggest budget on the Worker and never mutates D1 exams.
     */
    public EveAdminModels.AiExamSuggestResult suggestExamsWithAi(
            String token,
            String query) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("query", query != null ? query.trim() : "");
        } catch (JSONException ignored) {
        }
        try {
            JSONObject root = core.client.postJsonRootWithTimeout(
                    "/api/admin/ai/exam-suggest",
                    token,
                    payload,
                    20_000);
            JSONObject data = root != null ? root.optJSONObject("data") : null;
            return EveAdminModels.AiExamSuggestResult.fromJson(data);
        } catch (EveBackendClient.BackendException e) {
            // R1: Render deterministic fallbackSuggestions ONLY for HTTP 429/503 while preserving
            //     strict quota/Retry-After/status metadata. Never reinterpret 401/403 auth failures.
            if (e.httpStatus == 429 || e.httpStatus == 503) {
                EveAdminModels.AiExamSuggestResult fallback =
                        EveAdminModels.AiExamSuggestResult.parseFallbackSuggestionsFromErrorBody(
                                query, e.rawErrorBody, e.httpStatus, e.retryAfterMs);
                if (fallback != null && !fallback.suggestions.isEmpty()) {
                    return fallback;
                }
            }
            throw e;
        }
    }

    /**
     * Pack 8A: Server-side Admin AI Copilot exam lookup (search | url | pdf).
     * Never mutates `exams` on the server; admin explicitly reviews & applies to the editor form.
     */
    public EveAdminModels.AiExamLookupResult lookupExamWithAi(
            String token,
            JSONObject payload) throws EveBackendClient.BackendException {
        JSONObject root = core.client.postJsonRootWithTimeout(
                "/api/admin/ai/exam-lookup",
                token,
                payload != null ? payload : new JSONObject(),
                45_000);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return EveAdminModels.AiExamLookupResult.fromJson(data);
    }

    /** Pack 10A/12: Stage official syllabus PDF in Media Vault before exam creation (never blocks create). */
    public EveAdminModels.StagedSyllabusResult stageOfficialSyllabusPdf(
            String token,
            @Nullable String officialSyllabusUrl,
            @Nullable String officialWebsiteUrl,
            @Nullable String preferredFileName) throws EveBackendClient.BackendException {
        return stageOfficialSyllabusPdf(
                token, officialSyllabusUrl, officialWebsiteUrl, preferredFileName, null, null, null);
    }

    public EveAdminModels.StagedSyllabusResult stageOfficialSyllabusPdf(
            String token,
            @Nullable String officialSyllabusUrl,
            @Nullable String officialWebsiteUrl,
            @Nullable String preferredFileName,
            @Nullable List<String> sourceUrls,
            @Nullable String examName,
            @Nullable String pdfBase64) throws EveBackendClient.BackendException {
        return stageOfficialSyllabusPdf(
                token, officialSyllabusUrl, officialWebsiteUrl, preferredFileName, sourceUrls, examName, null, pdfBase64);
    }

    public EveAdminModels.StagedSyllabusResult stageOfficialSyllabusPdf(
            String token,
            @Nullable String officialSyllabusUrl,
            @Nullable String officialWebsiteUrl,
            @Nullable String preferredFileName,
            @Nullable List<String> sourceUrls,
            @Nullable String examName,
            @Nullable String boardName,
            @Nullable String pdfBase64) throws EveBackendClient.BackendException {
        return stageOfficialSyllabusPdf(
                token, officialSyllabusUrl, officialWebsiteUrl, preferredFileName,
                sourceUrls, examName, boardName, pdfBase64, null);
    }

    /** S2C R7: Canonical identity-aware official syllabus discovery and staging over JSON. */
    public EveAdminModels.StagedSyllabusResult stageOfficialSyllabusPdf(
            String token,
            @Nullable String officialSyllabusUrl,
            @Nullable String officialWebsiteUrl,
            @Nullable String preferredFileName,
            @Nullable List<String> sourceUrls,
            @Nullable String examName,
            @Nullable String boardName,
            @Nullable String pdfBase64,
            @Nullable EveAdminModels.SyllabusIdentityRequest identity) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            if (officialSyllabusUrl != null && !officialSyllabusUrl.trim().isEmpty()) {
                payload.put("officialSyllabusUrl", officialSyllabusUrl.trim());
            }
            if (officialWebsiteUrl != null && !officialWebsiteUrl.trim().isEmpty()) {
                payload.put("officialWebsiteUrl", officialWebsiteUrl.trim());
            }
            if (preferredFileName != null && !preferredFileName.trim().isEmpty()) {
                payload.put("fileName", preferredFileName.trim());
            }
            if (examName != null && !examName.trim().isEmpty()) {
                payload.put("examName", examName.trim());
            }
            String effBoard = (identity != null && !identity.boardName.isEmpty())
                    ? identity.boardName
                    : (boardName != null ? boardName.trim() : "");
            if (!effBoard.isEmpty()) {
                payload.put("boardName", effBoard);
            }
            if (identity != null) {
                if (!identity.department.isEmpty()) payload.put("department", identity.department);
                if (!identity.post.isEmpty()) payload.put("post", identity.post);
                if (!identity.level.isEmpty()) payload.put("level", identity.level);
                if (!identity.stage.isEmpty()) payload.put("stage", identity.stage);
                if (!identity.paper.isEmpty()) payload.put("paper", identity.paper);
                if (!identity.paperRole.isEmpty()) payload.put("paperRole", identity.paperRole);
                if (!identity.subject.isEmpty()) payload.put("subject", identity.subject);
                if (!identity.sectionLabel.isEmpty()) payload.put("sectionLabel", identity.sectionLabel);
                if (identity.officialYear >= 1990 && identity.officialYear <= 2100) {
                    payload.put("officialYear", identity.officialYear);
                }
                if (!identity.syllabusPageRange.isEmpty()) {
                    payload.put("syllabusPageRange", identity.syllabusPageRange);
                }
                if (identity.forceRefresh) {
                    payload.put("forceRefresh", true);
                }
                if (!identity.examId.isEmpty()) {
                    payload.put("examId", identity.examId);
                }
            }
            if (pdfBase64 != null && !pdfBase64.trim().isEmpty()) {
                payload.put("pdfBase64", pdfBase64.trim());
            }
            if (sourceUrls != null && !sourceUrls.isEmpty()) {
                org.json.JSONArray arr = new org.json.JSONArray();
                for (String s : sourceUrls) {
                    if (s != null && !s.trim().isEmpty()) {
                        arr.put(s.trim());
                    }
                }
                if (arr.length() > 0) {
                    payload.put("sourceUrls", arr);
                }
            }
        } catch (JSONException ignored) {
        }
        JSONObject root = core.client.postJsonRootWithTimeout(
                "/api/admin/ai/syllabus-stage",
                token,
                payload,
                35_000);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return EveAdminModels.StagedSyllabusResult.fromJson(data);
    }

    /** Batch 1.7 R1: Explicit admin confirmation of a server-staged pendingReview PDF using HMAC reviewToken. */
    public EveAdminModels.StagedSyllabusResult confirmReviewedSyllabusPdf(
            String token,
            @NonNull String reviewToken,
            @Nullable String reviewOpId,
            @Nullable String officialSyllabusUrl,
            @Nullable String sourceKind,
            @Nullable String examName,
            @Nullable String boardName,
            @Nullable String examId,
            @Nullable EveAdminModels.SyllabusIdentityRequest identity) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("reviewedConfirm", true);
            payload.put("reviewToken", reviewToken.trim());
            if (reviewOpId != null && !reviewOpId.trim().isEmpty()) {
                payload.put("reviewOpId", reviewOpId.trim());
            }
            if (officialSyllabusUrl != null && !officialSyllabusUrl.trim().isEmpty()) {
                payload.put("officialSyllabusUrl", officialSyllabusUrl.trim());
            }
            if (sourceKind != null && !sourceKind.trim().isEmpty()) {
                payload.put("sourceKind", sourceKind.trim());
            }
            if (examId != null && !examId.trim().isEmpty()) {
                payload.put("examId", examId.trim());
            }
            if (examName != null && !examName.trim().isEmpty()) {
                payload.put("examName", examName.trim());
            }
            String effBoard = (identity != null && !identity.boardName.isEmpty())
                    ? identity.boardName
                    : (boardName != null ? boardName.trim() : "");
            if (!effBoard.isEmpty()) {
                payload.put("boardName", effBoard);
            }
            if (identity != null) {
                if (!identity.department.isEmpty()) payload.put("department", identity.department);
                if (!identity.post.isEmpty()) payload.put("post", identity.post);
                if (!identity.level.isEmpty()) payload.put("level", identity.level);
                if (!identity.stage.isEmpty()) payload.put("stage", identity.stage);
                if (!identity.paper.isEmpty()) payload.put("paper", identity.paper);
                if (!identity.paperRole.isEmpty()) payload.put("paperRole", identity.paperRole);
                if (!identity.subject.isEmpty()) payload.put("subject", identity.subject);
                if (!identity.sectionLabel.isEmpty()) payload.put("sectionLabel", identity.sectionLabel);
                if (identity.officialYear >= 1990 && identity.officialYear <= 2100) {
                    payload.put("officialYear", identity.officialYear);
                }
            }
        } catch (JSONException ignored) {
        }
        JSONObject root = core.client.postJsonRootWithTimeout(
                "/api/admin/ai/syllabus-stage",
                token,
                payload,
                35_000);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return EveAdminModels.StagedSyllabusResult.fromJson(data);
    }

    /** Pack 20A/20B: Re-run BLIND gate on an existing exam's attached syllabus PDF. */
    public EveAdminModels.SyllabusRecheckResult recheckAttachedSyllabus(
            String token,
            @NonNull String examId) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("examId", examId.trim());
        } catch (JSONException ignored) {
        }
        JSONObject root = core.client.postJsonRootWithTimeout(
                "/api/admin/ai/syllabus-recheck",
                token,
                payload,
                45_000);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return EveAdminModels.SyllabusRecheckResult.fromJson(data);
    }

    /** Pack 19: Binary multipart/form-data staging (up to 15 MB, zero base64). */
    public EveAdminModels.StagedSyllabusResult stageOfficialSyllabusPdfMultipart(
            String token,
            @NonNull byte[] pdfBytes,
            @Nullable String fileName,
            @Nullable String sourceUrl,
            @Nullable String captureMethod,
            @Nullable String boardName,
            @Nullable String examName,
            int officialYear,
            @Nullable String syllabusPageRange,
            @Nullable String examId) throws EveBackendClient.BackendException {
        return stageOfficialSyllabusPdfMultipart(
                token, pdfBytes, fileName, sourceUrl, captureMethod, boardName, examName,
                officialYear, syllabusPageRange, examId, null);
    }

    /** S2C R7: Binary multipart/form-data staging with full canonical paper identity parity (up to 15 MB, zero base64). */
    public EveAdminModels.StagedSyllabusResult stageOfficialSyllabusPdfMultipart(
            String token,
            @NonNull byte[] pdfBytes,
            @Nullable String fileName,
            @Nullable String sourceUrl,
            @Nullable String captureMethod,
            @Nullable String boardName,
            @Nullable String examName,
            int officialYear,
            @Nullable String syllabusPageRange,
            @Nullable String examId,
            @Nullable EveAdminModels.SyllabusIdentityRequest identity) throws EveBackendClient.BackendException {
        java.util.Map<String, String> fields = new java.util.LinkedHashMap<>();
        String safeName = fileName != null && !fileName.trim().isEmpty() ? fileName.trim() : "official-syllabus.pdf";
        fields.put("fileName", safeName);
        if (sourceUrl != null && !sourceUrl.trim().isEmpty()) {
            fields.put("sourceUrl", sourceUrl.trim());
        }
        if (captureMethod != null && !captureMethod.trim().isEmpty()) {
            fields.put("captureMethod", captureMethod.trim());
        }
        String effBoard = (identity != null && !identity.boardName.isEmpty())
                ? identity.boardName
                : (boardName != null ? boardName.trim() : "");
        if (!effBoard.isEmpty()) {
            fields.put("boardName", effBoard);
        }
        if (examName != null && !examName.trim().isEmpty()) {
            fields.put("examName", examName.trim());
        }
        int effYear = (officialYear >= 1990 && officialYear <= 2100)
                ? officialYear
                : (identity != null ? identity.officialYear : 0);
        if (effYear >= 1990 && effYear <= 2100) {
            fields.put("officialYear", String.valueOf(effYear));
        }
        String effPageRange = (syllabusPageRange != null && !syllabusPageRange.trim().isEmpty())
                ? syllabusPageRange.trim()
                : (identity != null ? identity.syllabusPageRange : "");
        if (!effPageRange.isEmpty()) {
            fields.put("syllabusPageRange", effPageRange);
        }
        if (identity != null) {
            if (!identity.department.isEmpty()) fields.put("department", identity.department);
            if (!identity.post.isEmpty()) fields.put("post", identity.post);
            if (!identity.level.isEmpty()) fields.put("level", identity.level);
            if (!identity.stage.isEmpty()) fields.put("stage", identity.stage);
            if (!identity.paper.isEmpty()) fields.put("paper", identity.paper);
            if (!identity.paperRole.isEmpty()) fields.put("paperRole", identity.paperRole);
            if (!identity.subject.isEmpty()) fields.put("subject", identity.subject);
            if (!identity.sectionLabel.isEmpty()) fields.put("sectionLabel", identity.sectionLabel);
        }
        String effExamId = (examId != null && !examId.trim().isEmpty())
                ? examId.trim()
                : (identity != null ? identity.examId : "");
        if (!effExamId.isEmpty()) {
            fields.put("examId", effExamId);
        }
        JSONObject root = core.client.postMultipartPdfRootWithTimeout(
                "/api/admin/ai/syllabus-stage",
                token,
                pdfBytes,
                safeName,
                fields,
                15_000,
                60_000);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return EveAdminModels.StagedSyllabusResult.fromJson(data);
    }

    /** Pack 19: Binary multipart/form-data local-only metadata inspection strictly from attached PDF bytes. */
    public EveAdminModels.PdfMetadataResult inspectPdfMetadataMultipart(
            String token,
            @NonNull byte[] pdfBytes,
            @Nullable String fileName) throws EveBackendClient.BackendException {
        java.util.Map<String, String> fields = new java.util.LinkedHashMap<>();
        String safeName = fileName != null && !fileName.trim().isEmpty() ? fileName.trim() : "official-syllabus.pdf";
        fields.put("fileName", safeName);
        fields.put("metadataMode", "local");
        JSONObject root = core.client.postMultipartPdfRootWithTimeout(
                "/api/admin/ai/pdf-metadata",
                token,
                pdfBytes,
                safeName,
                fields,
                15_000,
                45_000);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return EveAdminModels.PdfMetadataResult.fromJson(data);
    }

    /** Pack 10A + EVE-P3-4A R4: Download staged PDF strictly into account/doc-isolated private cacheDir with origin-bound auth, safe redirects, %PDF- magic bytes, and optional SHA-256 check. */
    public java.io.File downloadStagedSyllabusToCache(
            android.content.Context context,
            String token,
            String syllabusUrl,
            String fileName) throws Exception {
        return downloadStagedSyllabusToCache(context, token, syllabusUrl, fileName, null, "");
    }

    public java.io.File downloadStagedSyllabusToCache(
            android.content.Context context,
            String token,
            String syllabusUrl,
            String fileName,
            @Nullable String expectedSha256,
            @Nullable String ownerScope) throws Exception {
        if (context == null || syllabusUrl == null || syllabusUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("Missing staged PDF URL.");
        }
        String raw = syllabusUrl.trim();
        String baseUrl = core.client.getBaseUrl();
        java.net.URL baseParsed = new java.net.URL(baseUrl);
        String fullUrl = raw.startsWith("http://") || raw.startsWith("https://")
                ? raw
                : (baseUrl + (raw.startsWith("/") ? raw : "/" + raw));
        java.net.URL currentUrl = new java.net.URL(fullUrl);
        boolean sameOrigin = isSameOrigin(baseParsed, currentUrl);
        if (!sameOrigin && (raw.startsWith("/api/") || fullUrl.contains("/syllabus-stage/preview"))) {
            throw new SecurityException("Refusing to send admin credentials to untrusted origin.");
        }
        int maxRedirects = 3;
        java.net.HttpURLConnection conn = null;
        int code = 0;
        for (int hop = 0; hop <= maxRedirects; hop++) {
            boolean hopSameOrigin = isSameOrigin(baseParsed, currentUrl);
            conn = (java.net.HttpURLConnection) currentUrl.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(15_000);
            // EVE-P3-4A R4: Confine Bearer token strictly to EVE's exact backend origin.
            if (hopSameOrigin && token != null && !token.trim().isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + token.trim());
            }
            code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.trim().isEmpty() || hop == maxRedirects) {
                    throw new IllegalStateException("Staged PDF redirect could not be verified.");
                }
                java.net.URL nextUrl = new java.net.URL(currentUrl, loc.trim());
                if (!isSameOrigin(baseParsed, nextUrl)) {
                    throw new SecurityException("Refusing cross-origin redirect on authenticated staged PDF.");
                }
                currentUrl = nextUrl;
                continue;
            }
            break;
        }
        if (conn == null || code < 200 || code >= 300) {
            if (conn != null) conn.disconnect();
            throw new IllegalStateException("Staged PDF returned HTTP " + code);
        }
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        try (java.io.InputStream is = conn.getInputStream()) {
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            int maxBytes = org.telegram.ui.eve.exams.EvePdfHelper.OFFICIAL_MAX_PDF_BYTES;
            while ((n = is.read(buf)) >= 0) {
                total += n;
                if (total > maxBytes) {
                    throw new IllegalStateException("PDF exceeds 15 MB limit.");
                }
                baos.write(buf, 0, n);
            }
        } finally {
            conn.disconnect();
        }
        byte[] bytes = baos.toByteArray();
        if (bytes.length < 5
                || bytes[0] != '%' || bytes[1] != 'P' || bytes[2] != 'D' || bytes[3] != 'F' || bytes[4] != '-') {
            throw new IllegalStateException("Downloaded file is not a valid PDF.");
        }
        String actualSha = sha256HexLower(bytes);
        String expSha = expectedSha256 != null ? expectedSha256.trim().toLowerCase(java.util.Locale.US) : "";
        if (expSha.length() == 64 && !expSha.equals(actualSha)) {
            throw new IllegalStateException("Staged PDF integrity check failed (SHA-256 mismatch).");
        }
        String scopeKey = sha256HexLower(((ownerScope != null ? ownerScope.trim() : "") + "|" + raw).getBytes("UTF-8")).substring(0, 16);
        java.io.File dir = new java.io.File(context.getCacheDir(), "eve_staged_syllabus");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        String safeName = (fileName != null ? fileName.trim() : "official-syllabus.pdf")
                .replaceAll("[^a-zA-Z0-9._-]", "_");
        if (!safeName.toLowerCase(java.util.Locale.US).endsWith(".pdf")) {
            safeName += ".pdf";
        }
        java.io.File outFile = new java.io.File(dir, "staged_" + scopeKey + "_" + actualSha.substring(0, 12) + "_" + safeName);
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(outFile)) {
            fos.write(bytes);
        }
        return outFile;
    }

    private static boolean isSameOrigin(@NonNull java.net.URL a, @NonNull java.net.URL b) {
        String sa = a.getProtocol() != null ? a.getProtocol().toLowerCase(java.util.Locale.US) : "";
        String sb = b.getProtocol() != null ? b.getProtocol().toLowerCase(java.util.Locale.US) : "";
        if (!sa.equals(sb)) return false;
        String ha = a.getHost() != null ? a.getHost().toLowerCase(java.util.Locale.US) : "";
        String hb = b.getHost() != null ? b.getHost().toLowerCase(java.util.Locale.US) : "";
        if (!ha.equals(hb)) return false;
        int pa = a.getPort() != -1 ? a.getPort() : a.getDefaultPort();
        int pb = b.getPort() != -1 ? b.getPort() : b.getDefaultPort();
        return pa == pb;
    }

    private static String sha256HexLower(byte[] bytes) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(bytes);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : digest) {
            sb.append(String.format(java.util.Locale.US, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    /** Pack 8B: Preview official syllabus fetch (search | url | pdf). Never mutates `exams`. */
    public EveAdminModels.AiSyllabusFetchResult fetchOfficialSyllabusWithAi(
            String token,
            JSONObject payload) throws EveBackendClient.BackendException {
        JSONObject root = core.client.postJsonRootWithTimeout(
                "/api/admin/ai/syllabus-fetch",
                token,
                payload != null ? payload : new JSONObject(),
                45_000);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return EveAdminModels.AiSyllabusFetchResult.fromJson(data);
    }

    /** Pack 8B: Commit admin-confirmed syllabus PDF/outline into Telegram Media Vault + D1. */
    public EveAdminModels.AiSyllabusAttachResult attachOfficialSyllabusWithAi(
            String token,
            String examId,
            JSONObject payload) throws EveBackendClient.BackendException {
        JSONObject root = core.client.postJsonRootWithTimeout(
                "/api/admin/ai/syllabus-attach",
                token,
                payload != null ? payload : new JSONObject(),
                45_000);
        core.invalidateExamAndTestCaches(examId);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return EveAdminModels.AiSyllabusAttachResult.fromJson(data);
    }

    /** Pack 8B: Preview 8–18 weighted topic clusters (server-normalized to 100). Never mutates D1. */
    public EveAdminModels.AiSyllabusTopicsPreview previewSyllabusTopicsWithAi(
            String token,
            JSONObject payload) throws EveBackendClient.BackendException {
        JSONObject root = core.client.postJsonRootWithTimeout(
                "/api/admin/ai/syllabus-topics",
                token,
                payload != null ? payload : new JSONObject(),
                45_000);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return EveAdminModels.AiSyllabusTopicsPreview.fromJson(data);
    }

    /** Pack 8B: Atomic safe upsert of admin-reviewed topic clusters preserving existing topic.id. */
    public EveAdminModels.AiSyllabusTopicsApplyResult applySyllabusTopicsWithAi(
            String token,
            String examId,
            JSONObject payload) throws EveBackendClient.BackendException {
        JSONObject root = core.client.postJsonRootWithTimeout(
                "/api/admin/ai/syllabus-topics/apply",
                token,
                payload != null ? payload : new JSONObject(),
                45_000);
        core.invalidateSwrKey("topics_" + (examId != null ? examId.trim() : ""));
        core.invalidateExamAndTestCaches(examId);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return EveAdminModels.AiSyllabusTopicsApplyResult.fromJson(data);
    }

    public JSONObject archiveExam(String token, String examId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.postJsonRoot("/api/exams/" + EveAdminRepoCore.encode(examId) + "/archive", token, new JSONObject());
        core.invalidateExamAndTestCaches(examId);
        return root != null ? root.optJSONObject("data") : null;
    }

    public JSONObject softDeleteExam(String token, String examId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.postJsonRoot("/api/exams/" + EveAdminRepoCore.encode(examId) + "/soft-delete", token, new JSONObject());
        core.invalidateExamAndTestCaches(examId);
        return root != null ? root.optJSONObject("data") : null;
    }

    public JSONObject restoreExam(String token, String examId, @Nullable String publishMode) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        if (publishMode != null && !publishMode.trim().isEmpty()) {
            try {
                payload.put("publishMode", publishMode.trim());
            } catch (JSONException ignored) {
            }
        }
        JSONObject root = core.client.postJsonRoot("/api/exams/" + EveAdminRepoCore.encode(examId) + "/restore", token, payload);
        core.invalidateExamAndTestCaches(examId);
        return root != null ? root.optJSONObject("data") : null;
    }

    public void updateExamSettings(
            String token,
            String examId,
            String examName,
            String category,
            int timeLimitMinutes,
            int questionCount,
            String negativeMarkingText,
            String publishMode,
            Map<String, Double> cutoffs,
            Boolean autoGenEnabled,
            String autoGenTime) throws EveBackendClient.BackendException {
        updateExamSettings(
                token, examId, examName, category, timeLimitMinutes, questionCount,
                negativeMarkingText, publishMode, cutoffs, autoGenEnabled, autoGenTime, null);
    }

    public void updateExamSettings(
            String token,
            String examId,
            String examName,
            String category,
            int timeLimitMinutes,
            int questionCount,
            String negativeMarkingText,
            String publishMode,
            Map<String, Double> cutoffs,
            Boolean autoGenEnabled,
            String autoGenTime,
            @Nullable String aiLanguage) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("examName", examName);
            payload.put("category", category);
            payload.put("timeLimitMinutes", timeLimitMinutes);
            payload.put("questionCount", questionCount);
            payload.put("negativeMarkingText", negativeMarkingText);
            payload.put("publishMode", publishMode);
            if (aiLanguage != null && !aiLanguage.trim().isEmpty()) {
                payload.put("aiLanguage", aiLanguage.trim().toLowerCase(Locale.US));
            }
            if (cutoffs != null) {
                JSONObject cutoffsObj = new JSONObject();
                for (Map.Entry<String, Double> e : cutoffs.entrySet()) {
                    if (e.getValue() != null && e.getValue() >= 0.0) {
                        cutoffsObj.put(e.getKey(), e.getValue());
                    }
                }
                payload.put("cutoffs", cutoffsObj);
            }
            if (autoGenEnabled != null) {
                payload.put("autoGenEnabled", autoGenEnabled);
            }
            if (autoGenTime != null && !autoGenTime.trim().isEmpty()) {
                payload.put("autoGenTime", autoGenTime.trim());
            }
        } catch (JSONException ignored) {
            // Literal JSON keys with primitive/String/JSONObject values cannot throw JSONException.
        }
        core.client.putJsonRoot("/api/exams/" + EveAdminRepoCore.encode(examId), token, payload);
        core.invalidateExamAndTestCaches(examId);
    }

    public JSONObject assembleTestFromBank(
            String token,
            String examId,
            int questionCount,
            String testNumber) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("examId", examId);
            if (questionCount > 0) {
                payload.put("questionCount", questionCount);
            }
            if (testNumber != null && !testNumber.trim().isEmpty()) {
                payload.put("testNumber", testNumber.trim());
            }
        } catch (JSONException ignored) {
            // Literal JSON keys with primitive/String values cannot throw JSONException.
        }
        JSONObject res = core.client.postJsonRoot("/api/generated-tests/assemble-from-bank", token, payload);
        core.invalidateExamAndTestCaches(examId);
        return res;
    }

    public void saveExamAiSettings(
            String token,
            String examId,
            String aiPrompt,
            String aiLanguage,
            String aiDifficulty) throws EveBackendClient.BackendException {
        saveExamAiSettings(token, examId, aiPrompt, aiLanguage, aiDifficulty, null);
    }

    public void saveExamAiSettings(
            String token,
            String examId,
            String aiPrompt,
            String aiLanguage,
            String aiDifficulty,
            @Nullable Integer easyEveryNTests) throws EveBackendClient.BackendException {
        saveExamAiSettings(token, examId, aiPrompt, aiLanguage, aiDifficulty, easyEveryNTests, null);
    }

    public void saveExamAiSettings(
            String token,
            String examId,
            String aiPrompt,
            String aiLanguage,
            String aiDifficulty,
            @Nullable Integer easyEveryNTests,
            @Nullable String customPromptNotes) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            String cleanPrompt = aiPrompt != null ? aiPrompt.trim() : "";
            payload.put("aiPrompt", cleanPrompt);
            payload.put("generationPrompt", cleanPrompt);
            if (aiLanguage != null && !aiLanguage.trim().isEmpty()) {
                payload.put("aiLanguage", aiLanguage.trim().toLowerCase(Locale.US));
            }
            if (aiDifficulty != null && !aiDifficulty.trim().isEmpty()) {
                payload.put("aiDifficulty", aiDifficulty.trim().toLowerCase(Locale.US));
            }
            if (easyEveryNTests != null) {
                int val = easyEveryNTests.intValue();
                payload.put("easyEveryNTests", (val >= 2 && val <= 10) ? val : 0);
            }
            if (customPromptNotes != null) {
                payload.put("customPromptNotes", customPromptNotes.trim());
            }
        } catch (JSONException ignored) {
            // Literal JSON keys with primitive/String values cannot throw JSONException.
        }
        core.client.putJsonRoot("/api/exams/" + EveAdminRepoCore.encode(examId), token, payload);
        core.invalidateExamAndTestCaches(examId);
    }

    public void updateExamEasyEveryNTests(String token, String examId, int easyEveryNTests) throws EveBackendClient.BackendException {
        int val = (easyEveryNTests >= 2 && easyEveryNTests <= 10) ? easyEveryNTests : 0;
        JSONObject payload = new JSONObject();
        try {
            payload.put("easyEveryNTests", val);
        } catch (JSONException ignored) {
        }
        core.client.putJsonRoot("/api/exams/" + EveAdminRepoCore.encode(examId), token, payload);
        core.invalidateExamAndTestCaches(examId);
    }

    public EveAdminModels.ExamHealthSummary fetchExamHealth(String token, String examId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot(
                "/api/admin/exams/" + EveAdminRepoCore.encode(examId) + "/health",
                token);
        return EveAdminExamModels.parseExamHealthSummary(root != null ? root.optJSONObject("data") : null);
    }

    public void updateExamSyllabusOutline(String token, String examId, String syllabusOutline) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("syllabusOutline", syllabusOutline != null ? syllabusOutline.trim() : "");
        } catch (JSONException ignored) {
        }
        core.client.putJsonRoot("/api/exams/" + EveAdminRepoCore.encode(examId), token, payload);
        core.invalidateExamAndTestCaches(examId);
    }

    public static boolean isValidOfficialSyllabusUrl(@Nullable String rawUrl) {
        if (rawUrl == null) return true;
        String trimmed = rawUrl.trim();
        if (trimmed.isEmpty()) return true;
        String lower = trimmed.toLowerCase(Locale.US);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return false;
        }
        try {
            java.net.URI uri = java.net.URI.create(trimmed);
            String host = uri.getHost();
            return host != null && !host.trim().isEmpty() && uri.getUserInfo() == null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public JSONObject updateOfficialSyllabusUrl(String token, String examId, @Nullable String officialSyllabusUrl)
            throws EveBackendClient.BackendException {
        String cleanUrl = officialSyllabusUrl != null ? officialSyllabusUrl.trim() : "";
        JSONObject payload = new JSONObject();
        try {
            payload.put("officialSyllabusUrl", cleanUrl);
        } catch (JSONException ignored) {
        }
        JSONObject root = core.client.putJsonRoot("/api/exams/" + EveAdminRepoCore.encode(examId), token, payload);
        core.invalidateExamAndTestCaches(examId);
        return root != null ? root.optJSONObject("data") : null;
    }

    public void updateExamDifficulty(String token, String examId, String aiDifficulty) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("aiDifficulty", aiDifficulty != null ? aiDifficulty.trim().toLowerCase(Locale.US) : "mixed");
        } catch (JSONException ignored) {
        }
        core.client.putJsonRoot("/api/exams/" + EveAdminRepoCore.encode(examId), token, payload);
        core.invalidateExamAndTestCaches(examId);
    }

    public JSONObject ingestExamSyllabusPdf(String token, String examId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.postJsonRoot(
                "/api/admin/exams/" + EveAdminRepoCore.encode(examId) + "/syllabus/ingest",
                token,
                new JSONObject());
        core.invalidateExamAndTestCaches(examId);
        return root != null ? root.optJSONObject("data") : null;
    }

    public void updateExamTopic(
            String token,
            String examId,
            String topicId,
            @Nullable String title,
            @Nullable String unitName,
            @Nullable Integer syllabusWeight,
            @Nullable Boolean isActive,
            @Nullable String difficultyOverride) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            if (title != null) payload.put("title", title.trim());
            if (unitName != null) payload.put("unitName", unitName.trim());
            if (syllabusWeight != null) payload.put("syllabusWeight", Math.max(0, Math.min(100, syllabusWeight.intValue())));
            if (isActive != null) payload.put("isActive", isActive.booleanValue());
            if (difficultyOverride != null) payload.put("difficultyOverride", difficultyOverride.trim().toLowerCase(Locale.US));
        } catch (JSONException ignored) {
        }
        core.client.putJsonRoot(
                "/api/admin/exams/" + EveAdminRepoCore.encode(examId) + "/topics/" + EveAdminRepoCore.encode(topicId),
                token,
                payload);
        core.invalidateSwrKey("topics_" + (examId != null ? examId.trim() : ""));
        core.invalidateExamAndTestCaches(examId);
    }

    public org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme saveExamLeaderboardTheme(
            String token,
            String examId,
            org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme theme,
            boolean resetToGlobal) throws EveBackendClient.BackendException {
        return saveExamLeaderboardTheme(token, examId, theme, resetToGlobal, null);
    }

    public org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme saveExamLeaderboardTheme(
            String token,
            String examId,
            org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme theme,
            boolean resetToGlobal,
            @androidx.annotation.Nullable List<String> selectedExamIds) throws EveBackendClient.BackendException {
        org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme safeTheme =
                theme != null ? theme : org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme.EMPTY;
        JSONObject payload = new JSONObject();
        try {
            payload.put("resetToGlobal", resetToGlobal);
            if (!resetToGlobal) {
                payload.put("leaderboardTheme", safeTheme.toJson());
                if (selectedExamIds != null && !selectedExamIds.isEmpty()) {
                    JSONArray idsArr = new JSONArray();
                    for (String id : selectedExamIds) {
                        if (id != null && !id.trim().isEmpty()) {
                            idsArr.put(id.trim());
                        }
                    }
                    if (idsArr.length() > 0) {
                        payload.put("examIds", idsArr);
                    }
                }
            }
        } catch (JSONException ignored) {
        }
        JSONObject root = core.client.putJsonRoot(
                "/api/exams/" + EveAdminRepoCore.encode(examId) + "/leaderboard-theme",
                token,
                payload);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme saved =
                resetToGlobal
                        ? org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme.EMPTY
                        : (data != null && data.optJSONObject("leaderboardTheme") != null
                                ? org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme.fromJson(data.optJSONObject("leaderboardTheme"))
                                : safeTheme);
        boolean bulkTarget = selectedExamIds != null && !selectedExamIds.isEmpty();
        core.invalidateExamAndTestCaches(bulkTarget ? null : examId);
        org.telegram.ui.eve.exams.EveExamRepository examRepo = org.telegram.ui.eve.exams.EveExamRepository.getInstance();
        examRepo.onLeaderboardThemeUpdated(examId, saved, false);
        if (bulkTarget) {
            for (String targetId : selectedExamIds) {
                if (targetId != null && !targetId.trim().isEmpty() && !targetId.trim().equals(examId)) {
                    examRepo.onLeaderboardThemeUpdated(targetId.trim(), saved, false);
                }
            }
        }
        return saved;
    }

    public JSONObject uploadGeneratedTestAvatarImage(String token, String testId, byte[] imageBytes, String mimeType, String avatarEmojiDescriptor) throws EveBackendClient.BackendException {
        if (imageBytes == null || imageBytes.length == 0) {
            throw new IllegalArgumentException("Avatar image is empty");
        }
        String effectiveMime = mimeType != null && !mimeType.trim().isEmpty() ? mimeType.trim() : "image/jpeg";
        Map<String, String> headers = null;
        if (avatarEmojiDescriptor != null && !avatarEmojiDescriptor.trim().isEmpty()) {
            headers = Collections.singletonMap("X-Eve-Avatar-Emoji", avatarEmojiDescriptor.trim());
        }
        JSONObject root = core.client.postBinaryRoot("/api/generated-tests/" + EveAdminRepoCore.encode(testId) + "/avatar", token, effectiveMime, imageBytes, headers);
        core.invalidateExamAndTestCaches(null);
        return root != null ? root.optJSONObject("data") : null;
    }

    public JSONObject deleteGeneratedTestAvatar(String token, String testId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.deleteJsonRoot("/api/generated-tests/" + EveAdminRepoCore.encode(testId) + "/avatar", token);
        core.invalidateExamAndTestCaches(null);
        return root != null ? root.optJSONObject("data") : null;
    }

    public JSONObject setGeneratedTestAvatarEmoji(
            String token,
            String testId,
            String emoji,
            Integer colorIndex,
            boolean preserveAvatarUrl) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("avatarEmoji", emoji != null ? emoji.trim() : "");
            if (colorIndex != null && colorIndex >= 0) {
                payload.put("avatarColor", colorIndex.intValue());
            } else if (!preserveAvatarUrl) {
                payload.put("avatarColor", JSONObject.NULL);
            }
            if (preserveAvatarUrl) {
                payload.put("preserveAvatarUrl", true);
            }
        } catch (JSONException ignored) {
            // Literal JSON keys cannot throw JSONException.
        }
        JSONObject root = core.client.postJsonRoot("/api/generated-tests/" + EveAdminRepoCore.encode(testId) + "/avatar", token, payload);
        core.invalidateExamAndTestCaches(null);
        return root != null ? root.optJSONObject("data") : null;
    }

    public JSONObject bulkCopyExamAvatarToTests(String token, String examId) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("copyFromExam", true);
        } catch (JSONException ignored) {
        }
        JSONObject root = core.client.postJsonRoot("/api/exams/" + EveAdminRepoCore.encode(examId) + "/tests/avatar", token, payload);
        core.invalidateExamAndTestCaches(examId);
        return root != null ? root.optJSONObject("data") : null;
    }

    public JSONObject bulkUploadExamTestsAvatarImage(
            String token,
            String examId,
            byte[] imageBytes,
            String mimeType,
            @Nullable String avatarEmojiDescriptor) throws EveBackendClient.BackendException {
        if (imageBytes == null || imageBytes.length == 0) {
            throw new IllegalArgumentException("Avatar image is empty");
        }
        String effectiveMime = mimeType != null && !mimeType.trim().isEmpty() ? mimeType.trim() : "image/jpeg";
        Map<String, String> headers = null;
        if (avatarEmojiDescriptor != null && !avatarEmojiDescriptor.trim().isEmpty()) {
            headers = Collections.singletonMap("X-Eve-Avatar-Emoji", avatarEmojiDescriptor.trim());
        }
        JSONObject root = core.client.postBinaryRoot(
                "/api/exams/" + EveAdminRepoCore.encode(examId) + "/tests/avatar",
                token, effectiveMime, imageBytes, headers);
        core.invalidateExamAndTestCaches(examId);
        return root != null ? root.optJSONObject("data") : null;
    }

    public JSONObject bulkSetExamTestsAvatarPlayback(
            String token,
            String examId,
            String playbackMode) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("playbackMode", EveAnimatedEmojiHelper.normalizePlaybackMode(playbackMode));
        } catch (JSONException ignored) {
        }
        JSONObject root = core.client.postJsonRoot(
                "/api/exams/" + EveAdminRepoCore.encode(examId) + "/tests/avatar",
                token, payload);
        core.invalidateExamAndTestCaches(examId);
        return root != null ? root.optJSONObject("data") : null;
    }

    public JSONObject bulkSetExamTestsAvatarEmoji(
            String token,
            String examId,
            String emoji,
            @Nullable Integer colorIndex,
            boolean preserveAvatarUrl) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("avatarEmoji", emoji != null ? emoji.trim() : "");
            if (colorIndex != null && colorIndex >= 0) {
                payload.put("avatarColor", colorIndex.intValue());
            } else if (!preserveAvatarUrl) {
                payload.put("avatarColor", JSONObject.NULL);
            }
            if (preserveAvatarUrl) {
                payload.put("preserveAvatarUrl", true);
            }
        } catch (JSONException ignored) {
        }
        JSONObject root = core.client.postJsonRoot(
                "/api/exams/" + EveAdminRepoCore.encode(examId) + "/tests/avatar",
                token, payload);
        core.invalidateExamAndTestCaches(examId);
        return root != null ? root.optJSONObject("data") : null;
    }

    public static JSONObject buildTestKindPayload(String testKind, @Nullable String topicId) {
        String normalized = testKind != null ? testKind.trim().toLowerCase(Locale.US) : "full";
        if (!"full".equals(normalized) && !"topic".equals(normalized) && !"pyq".equals(normalized)) {
            normalized = "full";
        }
        JSONObject payload = new JSONObject();
        try {
            payload.put("testKind", normalized);
            if ("topic".equals(normalized) && topicId != null && !topicId.trim().isEmpty()) {
                payload.put("topicId", topicId.trim());
            }
        } catch (JSONException ignored) {
            // Literal JSON keys with String values cannot throw JSONException.
        }
        return payload;
    }

    public void updateGeneratedTestKind(
            String token,
            String testId,
            String testKind,
            @Nullable String topicId) throws EveBackendClient.BackendException {
        JSONObject payload = buildTestKindPayload(testKind, topicId);
        core.client.putJsonRoot("/api/generated-tests/" + EveAdminRepoCore.encode(testId) + "/kind", token, payload);
        core.invalidateExamAndTestCaches(null);
    }

    public void updateGeneratedTestStatus(String token, String testId, String status) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("status", status);
        } catch (JSONException ignored) {
            // Literal JSON keys with primitive/String values cannot throw JSONException.
        }
        core.client.putJsonRoot("/api/generated-tests/" + EveAdminRepoCore.encode(testId) + "/status", token, payload);
        core.invalidateExamAndTestCaches(null);
    }

    public void deleteGeneratedTest(String token, String testId) throws EveBackendClient.BackendException {
        core.client.deleteJsonRoot("/api/generated-tests/" + EveAdminRepoCore.encode(testId), token);
        core.invalidateExamAndTestCaches(null);
    }

    public List<EveAdminModels.AdminQuestionItem> fetchQuestions(String token, String examId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/questions/exam/" + EveAdminRepoCore.encode(examId), token);
        return EveAdminModels.AdminQuestionItem.parseList(root.optJSONArray("data"));
    }

    public String createQuestion(
            String token,
            String examId,
            String questionText,
            String optionA,
            String optionB,
            String optionC,
            String optionD,
            String correctAnswer,
            String explanation,
            String topic) throws EveBackendClient.BackendException {
        JSONObject payload = EveAdminRepoCore.buildQuestionPayload(examId, questionText, optionA, optionB, optionC, optionD, correctAnswer, explanation, topic);
        JSONObject root = core.client.postJsonRoot("/api/questions", token, payload);
        core.invalidateExamAndTestCaches(examId);
        JSONObject data = root.optJSONObject("data");
        return data != null ? data.optString("id", "") : "";
    }

    public void unpublishExamTests(String token, String examId) throws EveBackendClient.BackendException {
        core.client.postJsonRoot("/api/exams/" + EveAdminRepoCore.encode(examId) + "/unpublish-tests", token, new JSONObject());
        core.invalidateExamAndTestCaches(examId);
    }

    public void scheduleGeneratedTest(String token, String testId, long availableFromMs) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("availableFrom", Math.max(0L, availableFromMs));
        } catch (JSONException ignored) {
            // Literal JSON keys with primitive/String values cannot throw JSONException.
        }
        core.client.putJsonRoot("/api/generated-tests/" + EveAdminRepoCore.encode(testId) + "/schedule", token, payload);
        core.invalidateExamAndTestCaches(null);
    }

    public List<EveAdminModels.AdminQuestionItem> fetchGeneratedTestQuestions(String token, String testId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/generated-tests/" + EveAdminRepoCore.encode(testId), token);
        JSONObject data = root.optJSONObject("data");
        return EveAdminModels.AdminQuestionItem.parseList(data != null ? data.optJSONArray("questions") : null);
    }

    public static final class BatchImportResult {
        public final int count;
        public final boolean replayed;
        public final String examId;
        public final String batchId;
        public final int chunkIndex;
        public final String payloadSha256;

        public BatchImportResult(int count, boolean replayed, String examId, String batchId, int chunkIndex, String payloadSha256) {
            this.count = count;
            this.replayed = replayed;
            this.examId = examId != null ? examId : "";
            this.batchId = batchId != null ? batchId : "";
            this.chunkIndex = chunkIndex;
            this.payloadSha256 = payloadSha256 != null ? payloadSha256 : "";
        }
    }

    public int batchImportQuestions(String token, JSONArray questionsArray) throws EveBackendClient.BackendException {
        return batchImportQuestionsChunk(token, null, null, -1, questionsArray).count;
    }

    public BatchImportResult batchImportQuestionsChunk(
            String token,
            @Nullable String examId,
            @Nullable String batchId,
            int chunkIndex,
            JSONArray questionsArray) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            if (examId != null && !examId.trim().isEmpty()) {
                payload.put("examId", examId.trim());
            }
            if (batchId != null && !batchId.trim().isEmpty()) {
                payload.put("batchId", batchId.trim());
                payload.put("chunkIndex", Math.max(0, chunkIndex));
            }
            payload.put("questions", questionsArray != null ? questionsArray : new JSONArray());
        } catch (JSONException ignored) {
            // Literal JSON keys with primitive/String/JSONArray values cannot throw JSONException.
        }
        JSONObject root = core.client.postJsonRoot("/api/questions/batch", token, payload);
        if (root == null || !root.has("count") || root.isNull("count")) {
            throw new EveBackendClient.BackendException(
                    0,
                    "/api/questions/batch",
                    "INVALID_RESPONSE",
                    EveBackendClient.ErrorKind.INVALID_RESPONSE,
                    "Server did not confirm imported question count.");
        }
        Object rawCount = root.opt("count");
        if (!(rawCount instanceof Integer) && !(rawCount instanceof Long)) {
            throw new EveBackendClient.BackendException(
                    0,
                    "/api/questions/batch",
                    "INVALID_RESPONSE",
                    EveBackendClient.ErrorKind.INVALID_RESPONSE,
                    "Server returned an invalid import count.");
        }
        long countLong = ((Number) rawCount).longValue();
        if (countLong < 0 || countLong > Integer.MAX_VALUE) {
            throw new EveBackendClient.BackendException(
                    0,
                    "/api/questions/batch",
                    "INVALID_RESPONSE",
                    EveBackendClient.ErrorKind.INVALID_RESPONSE,
                    "Server returned an out-of-range import count.");
        }
        core.invalidateExamAndTestCaches(examId);
        return new BatchImportResult(
                (int) countLong,
                root.optBoolean("replayed", false),
                root.optString("examId", examId != null ? examId : ""),
                root.optString("batchId", batchId != null ? batchId : ""),
                root.optInt("chunkIndex", chunkIndex),
                root.optString("payloadSha256", ""));
    }

    public void updateQuestion(
            String token,
            String questionId,
            String examId,
            String questionText,
            String optionA,
            String optionB,
            String optionC,
            String optionD,
            String correctAnswer,
            String explanation,
            String topic) throws EveBackendClient.BackendException {
        JSONObject payload = EveAdminRepoCore.buildQuestionPayload(examId, questionText, optionA, optionB, optionC, optionD, correctAnswer, explanation, topic);
        core.client.putJsonRoot("/api/questions/" + EveAdminRepoCore.encode(questionId), token, payload);
        core.invalidateExamAndTestCaches(examId);
    }

    public void deleteQuestion(String token, String questionId) throws EveBackendClient.BackendException {
        core.client.deleteJsonRoot("/api/questions/" + EveAdminRepoCore.encode(questionId), token);
        core.invalidateExamAndTestCaches(null);
    }

    public JSONObject fetchExamDeletionInfo(String token, String examId) throws EveBackendClient.BackendException {
        return core.client.getJsonRoot("/api/exams/" + EveAdminRepoCore.encode(examId) + "/deletion-info", token).optJSONObject("data");
    }

    public void deleteExam(String token, String examId) throws EveBackendClient.BackendException {
        core.client.deleteJsonRoot("/api/exams/" + EveAdminRepoCore.encode(examId), token);
        core.invalidateExamAndTestCaches(examId);
    }

    public JSONObject uploadExamAvatarImage(String token, String examId, byte[] imageBytes, String mimeType, String avatarEmojiDescriptor) throws EveBackendClient.BackendException {
        if (imageBytes == null || imageBytes.length == 0) {
            throw new IllegalArgumentException("Avatar image is empty");
        }
        String effectiveMime = mimeType != null && !mimeType.trim().isEmpty() ? mimeType.trim() : "image/jpeg";
        Map<String, String> headers = null;
        if (avatarEmojiDescriptor != null && !avatarEmojiDescriptor.trim().isEmpty()) {
            headers = Collections.singletonMap("X-Eve-Avatar-Emoji", avatarEmojiDescriptor.trim());
        }
        JSONObject root = core.client.postBinaryRoot("/api/exams/" + EveAdminRepoCore.encode(examId) + "/avatar", token, effectiveMime, imageBytes, headers);
        core.invalidateExamAndTestCaches(examId);
        return root != null ? root.optJSONObject("data") : null;
    }

    public JSONObject setExamAvatarEmoji(String token, String examId, String emoji, Integer colorIndex) throws EveBackendClient.BackendException {
        return setExamAvatarEmoji(token, examId, emoji, colorIndex, false);
    }

    public JSONObject setExamAvatarEmoji(String token, String examId, String emoji, Integer colorIndex, boolean preserveAvatarUrl) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("avatarEmoji", emoji != null ? emoji.trim() : "");
            if (colorIndex != null && colorIndex >= 0) {
                payload.put("avatarColor", colorIndex.intValue());
            } else if (!preserveAvatarUrl) {
                payload.put("avatarColor", JSONObject.NULL);
            }
            if (preserveAvatarUrl) {
                payload.put("preserveAvatarUrl", true);
            }
        } catch (JSONException ignored) {
            // Literal JSON keys with primitive/String/JSONObject values cannot throw JSONException.
        }
        JSONObject root = core.client.postJsonRoot("/api/exams/" + EveAdminRepoCore.encode(examId) + "/avatar", token, payload);
        core.invalidateExamAndTestCaches(examId);
        return root != null ? root.optJSONObject("data") : null;
    }

    public JSONObject deleteExamAvatar(String token, String examId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.deleteJsonRoot("/api/exams/" + EveAdminRepoCore.encode(examId) + "/avatar", token);
        core.invalidateExamAndTestCaches(examId);
        return root != null ? root.optJSONObject("data") : null;
    }

    public JSONObject uploadExamSyllabusPdf(String token, String examId, String fileName, byte[] pdfBytes) throws EveBackendClient.BackendException {
        if (pdfBytes == null || pdfBytes.length == 0) {
            throw new IllegalArgumentException("Syllabus PDF is empty");
        }
        JSONObject payload = new JSONObject();
        try {
            payload.put("fileName", fileName != null && !fileName.trim().isEmpty() ? fileName.trim() : "syllabus.pdf");
            payload.put("base64", android.util.Base64.encodeToString(pdfBytes, android.util.Base64.NO_WRAP));
        } catch (JSONException ignored) {
            // Literal JSON keys with String values cannot throw JSONException.
        }
        JSONObject root = core.client.postJsonRoot("/api/exams/" + EveAdminRepoCore.encode(examId) + "/syllabus", token, payload);
        core.invalidateExamAndTestCaches(examId);
        return root != null ? root.optJSONObject("data") : null;
    }

    public void removeSyllabus(String token, String examId) throws EveBackendClient.BackendException {
        core.client.deleteJsonRoot("/api/exams/" + EveAdminRepoCore.encode(examId) + "/syllabus", token);
        core.invalidateExamAndTestCaches(examId);
    }

    public void reassignSyllabus(
            String token,
            String sourceExamId,
            String targetExamId,
            String expectedSyllabusUrl,
            String expectedSyllabusFileName) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("targetExamId", targetExamId);
            if (expectedSyllabusUrl != null && !expectedSyllabusUrl.trim().isEmpty()) {
                payload.put("expectedSyllabusUrl", expectedSyllabusUrl.trim());
            }
            if (expectedSyllabusFileName != null && !expectedSyllabusFileName.trim().isEmpty()) {
                payload.put("expectedSyllabusFileName", expectedSyllabusFileName.trim());
            }
        } catch (JSONException ignored) {
            // Literal JSON keys with String values cannot throw JSONException.
        }
        core.client.postJsonRoot("/api/exams/" + EveAdminRepoCore.encode(sourceExamId) + "/syllabus/reassign", token, payload);
        core.invalidateExamAndTestCaches(null);
    }

    public int shareSyllabusToSubExams(String token, String parentExamId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.postJsonRoot(
                "/api/exams/" + EveAdminRepoCore.encode(parentExamId) + "/syllabus/share-sub-exams",
                token,
                new JSONObject());
        core.invalidateExamAndTestCaches(null);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return data != null ? data.optInt("sharedCount", 0) : 0;
    }

    public int bulkDeleteQuestions(String token, List<String> ids) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            JSONArray arr = new JSONArray();
            if (ids != null) {
                for (String id : ids) arr.put(id);
            }
            payload.put("ids", arr);
        } catch (JSONException ignored) {
            // Literal JSON keys with JSONArray value cannot throw JSONException.
        }
        JSONObject root = core.client.postJsonRoot("/api/questions/bulk-delete", token, payload);
        core.invalidateExamAndTestCaches(null);
        return root != null ? root.optInt("count", ids != null ? ids.size() : 0) : 0;
    }

    public String createQuestionFull(
            String token,
            String examId,
            String questionText,
            String optionA,
            String optionB,
            String optionC,
            String optionD,
            String correctAnswer,
            String explanation,
            String topic,
            boolean isPyq,
            int pyqYear,
            String pyqPaper,
            String questionTextHi,
            String optionAHi,
            String optionBHi,
            String optionCHi,
            String optionDHi,
            String explanationHi) throws EveBackendClient.BackendException {
        JSONObject payload = EveAdminRepoCore.buildQuestionPayloadFull(
                examId, questionText, optionA, optionB, optionC, optionD,
                correctAnswer, explanation, topic, isPyq, pyqYear, pyqPaper,
                questionTextHi, optionAHi, optionBHi, optionCHi, optionDHi, explanationHi);
        JSONObject root = core.client.postJsonRoot("/api/questions", token, payload);
        core.invalidateExamAndTestCaches(examId);
        JSONObject data = root.optJSONObject("data");
        return data != null ? data.optString("id", "") : "";
    }

    public void updateQuestionFull(
            String token,
            String questionId,
            String examId,
            String questionText,
            String optionA,
            String optionB,
            String optionC,
            String optionD,
            String correctAnswer,
            String explanation,
            String topic,
            boolean isPyq,
            int pyqYear,
            String pyqPaper,
            String questionTextHi,
            String optionAHi,
            String optionBHi,
            String optionCHi,
            String optionDHi,
            String explanationHi) throws EveBackendClient.BackendException {
        JSONObject payload = EveAdminRepoCore.buildQuestionPayloadFull(
                examId, questionText, optionA, optionB, optionC, optionD,
                correctAnswer, explanation, topic, isPyq, pyqYear, pyqPaper,
                questionTextHi, optionAHi, optionBHi, optionCHi, optionDHi, explanationHi);
        core.client.putJsonRoot("/api/questions/" + EveAdminRepoCore.encode(questionId), token, payload);
        core.invalidateExamAndTestCaches(examId);
    }

    public int bulkUpdateQuestionTopic(String token, List<String> ids, String topic) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            JSONArray arr = new JSONArray();
            if (ids != null) {
                for (String id : ids) arr.put(id);
            }
            payload.put("ids", arr);
            payload.put("topic", topic != null ? topic.trim() : "");
        } catch (JSONException ignored) {}
        JSONObject root = core.client.postJsonRoot("/api/questions/bulk-topic", token, payload);
        core.invalidateExamAndTestCaches(null);
        return root != null ? root.optInt("count", ids != null ? ids.size() : 0) : 0;
    }

    public void reorderExams(String token, List<String> orderedIds) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            JSONArray arr = new JSONArray();
            if (orderedIds != null) {
                for (String id : orderedIds) arr.put(id);
            }
            payload.put("orderedIds", arr);
        } catch (JSONException ignored) {}
        core.client.putJsonRoot("/api/exams/reorder", token, payload);
        core.invalidateExamAndTestCaches(null);
    }

    public List<EveAdminModels.FailedGenerationItem> fetchFailedGenerations(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/generated-tests/failures", token);
        return EveAdminModels.FailedGenerationItem.parseList(root != null ? root.optJSONArray("data") : null);
    }

    public int bulkUpdateGeneratedTestsStatus(String token, List<String> ids, String status) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            JSONArray arr = new JSONArray();
            if (ids != null) {
                for (String id : ids) arr.put(id);
            }
            payload.put("ids", arr);
            payload.put("status", status);
        } catch (JSONException ignored) {}
        JSONObject root = core.client.postJsonRoot("/api/generated-tests/bulk-status", token, payload);
        core.invalidateExamAndTestCaches(null);
        return root != null ? root.optInt("count", ids != null ? ids.size() : 0) : 0;
    }

    public int approveAllCleanGeneratedTests(
            String token,
            @Nullable String scopedExamId,
            @Nullable List<String> candidateIds) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            if (scopedExamId != null && !scopedExamId.trim().isEmpty()) {
                payload.put("examId", scopedExamId.trim());
            }
            if (candidateIds != null && !candidateIds.isEmpty()) {
                JSONArray arr = new JSONArray();
                for (String id : candidateIds) arr.put(id);
                payload.put("ids", arr);
            }
        } catch (JSONException ignored) {}
        JSONObject root = core.client.postJsonRoot("/api/generated-tests/approve-all-clean", token, payload);
        core.invalidateExamAndTestCaches(scopedExamId);
        return root != null ? root.optInt("count", 0) : 0;
    }

    @Nullable
    @SuppressWarnings("unchecked")
    public List<EveAdminModels.ExamTopicItem> getCachedExamTopics(@Nullable String examId) {
        if (examId == null || examId.trim().isEmpty()) return null;
        String cleanId = examId.trim();
        String parsedKey = "parsed:topics:" + cleanId;
        Object mem = core.parsedMemoryCache.get(parsedKey);
        if (mem instanceof List<?>) {
            return (List<EveAdminModels.ExamTopicItem>) mem;
        }
        if (EveAdminRepoCore.isMainThread()) {
            core.runOnBackgroundQueue(() -> hydrateExamTopicsFromDisk(cleanId, parsedKey));
            return null;
        }
        return hydrateExamTopicsFromDisk(cleanId, parsedKey);
    }

    @Nullable
    private List<EveAdminModels.ExamTopicItem> hydrateExamTopicsFromDisk(String cleanId, String parsedKey) {
        String raw = core.getSwrJson("topics_" + cleanId);
        if (raw.isEmpty()) return null;
        try {
            List<EveAdminModels.ExamTopicItem> parsed =
                    Collections.unmodifiableList(EveAdminExamModels.parseExamTopics(new JSONArray(raw)));
            core.parsedMemoryCache.put(parsedKey, parsed);
            return parsed;
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminExamsRepository", "getCachedExamTopics parse failed", t);
            return null;
        }
    }

    public int getCachedTopicCount(@Nullable String examId) {
        List<EveAdminModels.ExamTopicItem> cached = getCachedExamTopics(examId);
        return cached != null ? cached.size() : -1;
    }

    public List<EveAdminModels.ExamTopicItem> fetchExamTopics(String token, String examId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot(
                "/api/admin/exams/" + EveAdminRepoCore.encode(examId) + "/topics",
                token);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        JSONArray topicsArr = data != null ? data.optJSONArray("topics") : null;
        List<EveAdminModels.ExamTopicItem> parsed = EveAdminExamModels.parseExamTopics(topicsArr);
        if (topicsArr != null && examId != null && !examId.trim().isEmpty()) {
            String cleanId = examId.trim();
            core.putSwrJson("topics_" + cleanId, topicsArr.toString());
            core.parsedMemoryCache.put("parsed:topics:" + cleanId, Collections.unmodifiableList(parsed));
        }
        return parsed;
    }

    public EveAdminModels.ExamTopicItem createExamTopic(
            String token,
            String examId,
            String title,
            String unitName,
            int weight) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("title", title != null ? title.trim() : "");
            payload.put("unitName", unitName != null ? unitName.trim() : "");
            payload.put("syllabusWeight", Math.max(0, Math.min(100, weight)));
        } catch (JSONException ignored) {
        }
        JSONObject root = core.client.postJsonRoot(
                "/api/admin/exams/" + EveAdminRepoCore.encode(examId) + "/topics",
                token,
                payload);
        core.invalidateSwrKey("topics_" + (examId != null ? examId.trim() : ""));
        JSONObject d = root != null ? root.optJSONObject("data") : null;
        if (d == null) return null;
        return new EveAdminModels.ExamTopicItem(
                EveAdminSystemModels.clean(d, "id", ""),
                EveAdminSystemModels.clean(d, "examId", examId),
                EveAdminSystemModels.clean(d, "title", title),
                EveAdminSystemModels.clean(d, "unitName", unitName),
                d.optInt("syllabusWeight", weight),
                d.optInt("sortOrder", 0),
                d.optBoolean("isActive", true),
                d.optInt("testCount", 0),
                d.optInt("questionCount", 0));
    }

    public void deleteExamTopic(String token, String examId, String topicId) throws EveBackendClient.BackendException {
        core.client.deleteJsonRoot(
                "/api/admin/exams/" + EveAdminRepoCore.encode(examId) + "/topics/" + EveAdminRepoCore.encode(topicId),
                token);
        core.invalidateExamAndTestCaches(examId);
    }

    public void reorderExamTopics(String token, String examId, List<String> orderedIds) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            JSONArray arr = new JSONArray();
            if (orderedIds != null) {
                for (String id : orderedIds) arr.put(id);
            }
            payload.put("orderedIds", arr);
        } catch (JSONException ignored) {
        }
        core.client.postJsonRoot(
                "/api/admin/exams/" + EveAdminRepoCore.encode(examId) + "/topics/reorder",
                token,
                payload);
    }

    public EveAdminModels.QuestionFreshnessSummary fetchExamFreshness(String token, String examId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot(
                "/api/admin/exams/" + EveAdminRepoCore.encode(examId) + "/freshness",
                token);
        return EveAdminExamModels.parseFreshnessSummary(root != null ? root.optJSONObject("data") : null);
    }

    public EveAdminModels.QuestionFreshnessSummary scanExamFreshness(String token, String examId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.postJsonRoot(
                "/api/admin/exams/" + EveAdminRepoCore.encode(examId) + "/freshness/scan",
                token,
                new JSONObject());
        return EveAdminExamModels.parseFreshnessSummary(root != null ? root.optJSONObject("data") : null);
    }

    public EveAdminModels.QuestionFreshnessSummary resolveExamFreshness(
            String token,
            String examId,
            String questionId,
            String action) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("questionId", questionId);
            payload.put("action", action);
        } catch (JSONException ignored) {
        }
        JSONObject root = core.client.postJsonRoot(
                "/api/admin/exams/" + EveAdminRepoCore.encode(examId) + "/freshness/resolve",
                token,
                payload);
        core.invalidateExamAndTestCaches(examId);
        return EveAdminExamModels.parseFreshnessSummary(root != null ? root.optJSONObject("data") : null);
    }

    /** Part 3 R2/R3: Fast local nationwide exam catalog search (zero AI calls, zero D1 writes). */
    public JSONObject searchOfficialExamCatalogLocal(String token, String query, int limit)
            throws EveBackendClient.BackendException {
        String q = EveAdminRepoCore.encode(query != null ? query.trim() : "");
        int bounded = Math.max(1, Math.min(25, limit));
        return core.client.getJsonRoot(
                "/api/admin/ai/catalog-search?q=" + q + "&limit=" + bounded,
                token);
    }

    /** EVE-4B R1: Explicit user-triggered Tavily official search (NEVER called on typing/autocomplete). */
    public JSONObject searchOfficialSources(
            String token,
            @NonNull String query,
            @Nullable String boardName,
            @Nullable EveAdminModels.SyllabusIdentityRequest identity,
            boolean forceRefresh) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("query", query.trim());
            if (boardName != null && !boardName.trim().isEmpty()) payload.put("boardName", boardName.trim());
            if (identity != null) {
                if (!identity.department.isEmpty()) payload.put("department", identity.department);
                if (!identity.post.isEmpty()) payload.put("post", identity.post);
                if (!identity.stage.isEmpty()) payload.put("stage", identity.stage);
                if (!identity.level.isEmpty()) payload.put("level", identity.level);
                if (!identity.paper.isEmpty()) payload.put("paper", identity.paper);
                if (!identity.subject.isEmpty()) payload.put("subject", identity.subject);
                if (identity.officialYear >= 1990) payload.put("officialYear", identity.officialYear);
            }
            payload.put("forceRefresh", forceRefresh);
        } catch (JSONException ignored) {
        }
        return core.client.postJsonRoot("/api/admin/ai/official-search", token, payload);
    }

    /** Part 3 R12/R15: Extract or reuse cached per-field evidence for a Vault/staged PDF reference. */
    public JSONObject extractOfficialExamEvidence(
            String token,
            @Nullable String documentId,
            @Nullable String pdfSha256,
            @Nullable String examId,
            @Nullable String scopeKey,
            @Nullable String pageRange) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            if (documentId != null && !documentId.trim().isEmpty()) payload.put("documentId", documentId.trim());
            if (pdfSha256 != null && !pdfSha256.trim().isEmpty()) payload.put("pdfSha256", pdfSha256.trim());
            if (examId != null && !examId.trim().isEmpty()) payload.put("examId", examId.trim());
            if (scopeKey != null && !scopeKey.trim().isEmpty()) payload.put("scopeKey", scopeKey.trim());
            if (pageRange != null && !pageRange.trim().isEmpty()) payload.put("pageRange", pageRange.trim());
        } catch (JSONException ignored) {
        }
        return core.client.postJsonRoot("/api/admin/ai/evidence/extract", token, payload);
    }

    /** Part 3 R11/R15: Record an audited admin correction scoped strictly to exam + source SHA + scope + page range. */
    public JSONObject recordAdminFieldCorrection(
            String token,
            @NonNull String examId,
            @NonNull String fieldKey,
            @NonNull Object correctedValue,
            @NonNull String sourceSha256,
            @Nullable String scopeKey,
            @Nullable String pageRange,
            @Nullable Integer sourcePage,
            @Nullable String reason) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("examId", examId.trim());
            payload.put("fieldKey", fieldKey.trim());
            payload.put("correctedValue", correctedValue);
            payload.put("sourceSha256", sourceSha256.trim().toLowerCase(java.util.Locale.US));
            if (scopeKey != null && !scopeKey.trim().isEmpty()) payload.put("scopeKey", scopeKey.trim());
            if (pageRange != null && !pageRange.trim().isEmpty()) payload.put("pageRange", pageRange.trim());
            if (sourcePage != null && sourcePage > 0) payload.put("sourcePage", sourcePage.intValue());
            if (reason != null && !reason.trim().isEmpty()) payload.put("reason", reason.trim());
        } catch (JSONException ignored) {
        }
        return core.client.postJsonRoot("/api/admin/ai/evidence/correct", token, payload);
    }

    /** Part 3 R15/R16: Fetch supported-only PYQ pattern summary for an exam. */
    public JSONObject fetchPreviousPaperSummary(String token, @NonNull String examId)
            throws EveBackendClient.BackendException {
        return core.client.getJsonRoot(
                "/api/admin/ai/pyq/summary/" + EveAdminRepoCore.encode(examId.trim()),
                token);
    }

    /** Part 3 R15/R16: Import an authorized PYQ record (origin separation enforced server-side). */
    public JSONObject importPreviousPaper(String token, @NonNull JSONObject payload)
            throws EveBackendClient.BackendException {
        return core.client.postJsonRoot("/api/admin/ai/pyq/import", token, payload);
    }

    /** Part 3 R15/R16: Approve or reject a PYQ record. */
    public JSONObject reviewPreviousPaper(
            String token,
            @NonNull String paperId,
            @NonNull String decision,
            @Nullable String reviewNotes) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("decision", decision.trim());
            if (reviewNotes != null && !reviewNotes.trim().isEmpty()) payload.put("reviewNotes", reviewNotes.trim());
        } catch (JSONException ignored) {
        }
        return core.client.postJsonRoot(
                "/api/admin/ai/pyq/" + EveAdminRepoCore.encode(paperId.trim()) + "/review",
                token,
                payload);
    }

    /** Part 3 R15/R16: Revoke a PYQ record and invalidate stale blueprints server-side. */
    public JSONObject revokePreviousPaper(
            String token,
            @NonNull String paperId,
            @Nullable String reason) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("reason", reason != null && !reason.trim().isEmpty() ? reason.trim() : "Revoked by admin");
        } catch (JSONException ignored) {
        }
        return core.client.postJsonRoot(
                "/api/admin/ai/pyq/" + EveAdminRepoCore.encode(paperId.trim()) + "/revoke",
                token,
                payload);
    }

    /** Part 3 R15: List pending/approved/dismissed syllabus freshness updates. */
    public JSONObject listPendingSyllabusUpdates(String token, @Nullable String status, int limit)
            throws EveBackendClient.BackendException {
        String st = status != null && !status.trim().isEmpty() ? status.trim() : "pending";
        int bounded = Math.max(1, Math.min(100, limit));
        return core.client.getJsonRoot(
                "/api/admin/ai/syllabus-updates?status=" + EveAdminRepoCore.encode(st) + "&limit=" + bounded,
                token);
    }

    /** Part 3 R15: Explicitly approve or dismiss a pending syllabus freshness update. */
    public JSONObject decidePendingSyllabusUpdate(
            String token,
            @NonNull String updateId,
            @NonNull String decision,
            @Nullable String examId) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("decision", decision.trim());
            if (examId != null && !examId.trim().isEmpty()) {
                payload.put("examId", examId.trim());
                payload.put("attachToExam", true);
            }
        } catch (JSONException ignored) {
        }
        return core.client.postJsonRoot(
                "/api/admin/ai/syllabus-updates/" + EveAdminRepoCore.encode(updateId.trim()) + "/decision",
                token,
                payload);
    }
}
