package org.telegram.ui.eve.admin;


import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Pure Pack 5A business-logic helper for {@link EveAdminExamEditorFragment}:
 * rational marking rules builder, hard/soft validators, extensible keyed cutoffs,
 * full API payload serializer (including atomic bundles <= 10), and local draft JSON persistence.
 */
public final class EveAdminExamEditorHelper {

    public static final int MAX_QUESTIONS = 500;
    public static final int MAX_MINUTES = 600;
    public static final int MAX_BUNDLE_SUB_EXAMS = 10;
    public static final int DEFAULT_AUTO_CUTOFF_MIN_SAMPLE = 30;

    private static final Pattern ISO_DATE_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");

    public static final List<String> STANDARD_CUTOFF_CATEGORIES = Collections.unmodifiableList(Arrays.asList(
            "General",
            "EWS",
            "OBC (NCL)",
            "MBC (NCL)",
            "SC",
            "ST",
            "PwD"
    ));

    private EveAdminExamEditorHelper() {
    }

    public static final class Pack5AValidation {
        public String nameError = "";
        public String minutesError = "";
        public String countError = "";
        public String totalMarksError = "";
        public String wrongPenaltyError = "";
        public String blankPenaltyError = "";
        public String disqualifyPctError = "";
        public String extraMinutesError = "";
        public String sectionsError = "";
        public String accessError = "";
        public String targetDateError = "";
        public String cutoffError = "";
        public String officialCutoffError = "";
        public String minSampleError = "";

        public boolean isValid() {
            return nameError.isEmpty()
                    && minutesError.isEmpty()
                    && countError.isEmpty()
                    && totalMarksError.isEmpty()
                    && wrongPenaltyError.isEmpty()
                    && blankPenaltyError.isEmpty()
                    && disqualifyPctError.isEmpty()
                    && extraMinutesError.isEmpty()
                    && sectionsError.isEmpty()
                    && accessError.isEmpty()
                    && targetDateError.isEmpty()
                    && cutoffError.isEmpty()
                    && officialCutoffError.isEmpty()
                    && minSampleError.isEmpty();
        }

        @NonNull
        public String firstSummary() {
            for (String e : new String[] {
                    nameError, minutesError, countError, totalMarksError,
                    wrongPenaltyError, blankPenaltyError, disqualifyPctError, extraMinutesError,
                    sectionsError, accessError, targetDateError, cutoffError, officialCutoffError, minSampleError
            }) {
                if (!e.isEmpty()) {
                    return e;
                }
            }
            return "";
        }
    }

    /**
     * EVE-4B R5: Build marking rules without silently manufacturing totalMarks from questionCount
     * when metadata is unresolved/review-required or blank in draft mode.
     */
    @Nullable
    public static EveAdminModels.MarkingRules buildMarkingRulesOptional(
            int questionCount,
            @Nullable String totalMarksRaw,
            @Nullable String wrongPenaltyRaw,
            boolean omrFifthOptionEnabled,
            @Nullable String explicitEPenaltyRaw,
            @Nullable String blankPenaltyRaw,
            @Nullable String disqualifyBlankPctRaw,
            @Nullable String extraMinutesForERaw,
            boolean metadataReviewRequired) {
        String trimmedMarks = totalMarksRaw != null ? totalMarksRaw.trim() : "";
        if (questionCount <= 0 || (metadataReviewRequired && trimmedMarks.isEmpty())) {
            return null;
        }
        return buildMarkingRules(
                questionCount, totalMarksRaw, wrongPenaltyRaw, omrFifthOptionEnabled,
                explicitEPenaltyRaw, blankPenaltyRaw, disqualifyBlankPctRaw, extraMinutesForERaw);
    }

    @NonNull
    public static EveAdminModels.MarkingRules buildMarkingRules(
            int questionCount,
            @Nullable String totalMarksRaw,
            @Nullable String wrongPenaltyRaw,
            boolean omrFifthOptionEnabled,
            @Nullable String explicitEPenaltyRaw,
            @Nullable String blankPenaltyRaw,
            @Nullable String disqualifyBlankPctRaw,
            @Nullable String extraMinutesForERaw) {
        int safeQs = Math.max(1, questionCount);
        double parsedTotalMarks = parsePositiveDoubleOrFallback(totalMarksRaw, safeQs);
        long scaledTotal = Math.max(1L, Math.round(parsedTotalMarks * 10000.0));
        long scaledQs = (long) safeQs * 10000L;
        int[] mpqFrac = reduceLongFraction(scaledTotal, scaledQs);
        double exactTotalMarks = Math.round(((mpqFrac[0] * (double) safeQs) / Math.max(1, mpqFrac[1])) * 10000.0) / 10000.0;

        String cleanWrong = normalizePenaltyText(wrongPenaltyRaw, "0");
        int[] wrongFrac = EveAdminModels.MarkingRules.parseRatio(cleanWrong);

        String cleanE = omrFifthOptionEnabled ? normalizePenaltyText(explicitEPenaltyRaw, "0") : "0";
        int[] eFrac = omrFifthOptionEnabled ? EveAdminModels.MarkingRules.parseRatio(cleanE) : new int[] { 0, 1 };

        String cleanBlank = omrFifthOptionEnabled ? normalizePenaltyText(blankPenaltyRaw, "0") : "0";
        int[] blankFrac = omrFifthOptionEnabled ? EveAdminModels.MarkingRules.parseRatio(cleanBlank) : new int[] { 0, 1 };

        double dqPct = parsePositiveDoubleOrFallback(disqualifyBlankPctRaw, 10.0);
        if (dqPct < 1.0 || dqPct > 100.0) {
            dqPct = 10.0;
        }
        int extraMins = 0;
        if (omrFifthOptionEnabled && extraMinutesForERaw != null && !extraMinutesForERaw.trim().isEmpty()) {
            try {
                extraMins = Math.max(0, Math.min(60, Integer.parseInt(extraMinutesForERaw.trim())));
            } catch (NumberFormatException ignored) {
                extraMins = 0;
            }
        }
        return new EveAdminModels.MarkingRules(
                exactTotalMarks,
                safeQs,
                mpqFrac[0],
                mpqFrac[1],
                wrongFrac[0],
                wrongFrac[1],
                cleanWrong,
                omrFifthOptionEnabled,
                eFrac[0],
                eFrac[1],
                cleanE,
                blankFrac[0],
                blankFrac[1],
                cleanBlank,
                dqPct,
                extraMins
        );
    }

    @NonNull
    public static Pack5AValidation validatePack5AForm(
            @Nullable String name,
            @Nullable String minutesRaw,
            @Nullable String countRaw,
            @Nullable String totalMarksRaw,
            @Nullable String wrongPenaltyRaw,
            boolean omrFifthOptionEnabled,
            @Nullable String blankPenaltyRaw,
            @Nullable String disqualifyBlankPctRaw,
            @Nullable String extraMinutesForERaw,
            @Nullable List<EveAdminModels.ExamSectionItem> sections,
            @Nullable String accessRule,
            @Nullable String freeMockLimitRaw,
            @Nullable String targetExamDate,
            @Nullable String cutoffMode,
            @Nullable String autoCutoffMinSampleRaw,
            @Nullable Map<String, String> rawManualCutoffs,
            @Nullable String officialCutoffYearRaw,
            @Nullable Map<String, String> rawOfficialCutoffs,
            int bundleSubExamCount) {
        Pack5AValidation errs = new Pack5AValidation();
        String trimmedName = name != null ? name.trim() : "";
        if (trimmedName.isEmpty()) {
            errs.nameError = "Exam name cannot be empty.";
        }

        int mins = -1;
        try {
            mins = Integer.parseInt(minutesRaw != null ? minutesRaw.trim() : "");
            if (mins == 0) {
                errs.minutesError = "Untimed exams (0 min) are not supported by server-authoritative timing. Enter 1\u2013" + MAX_MINUTES + " min.";
            } else if (mins < 1 || mins > MAX_MINUTES) {
                errs.minutesError = "Time limit must be between 1 and " + MAX_MINUTES + " minutes.";
            }
        } catch (NumberFormatException ex) {
            errs.minutesError = "Enter a valid time limit (1\u2013" + MAX_MINUTES + " min).";
        }

        int qCount = -1;
        try {
            qCount = Integer.parseInt(countRaw != null ? countRaw.trim() : "");
            if (qCount < 1 || qCount > MAX_QUESTIONS) {
                errs.countError = "Questions per test must be between 1 and " + MAX_QUESTIONS + ".";
            }
        } catch (NumberFormatException ex) {
            errs.countError = "Enter a valid question count (1\u2013" + MAX_QUESTIONS + ").";
        }

        if (totalMarksRaw != null && !totalMarksRaw.trim().isEmpty()) {
            try {
                double tm = Double.parseDouble(totalMarksRaw.trim());
                if (Double.isNaN(tm) || Double.isInfinite(tm) || tm <= 0.0 || tm > 5000.0) {
                    errs.totalMarksError = "Total marks must be greater than 0 (up to 5000).";
                }
            } catch (NumberFormatException ex) {
                errs.totalMarksError = "Enter a valid Total Marks value.";
            }
        } else {
            errs.totalMarksError = "Total marks cannot be empty.";
        }

        if (!isValidPenaltyInput(wrongPenaltyRaw, true)) {
            errs.wrongPenaltyError = "Invalid wrong penalty (use 0, 1/3, 1/4, 0.25, etc.).";
        }

        if (omrFifthOptionEnabled) {
            if (!isValidPenaltyInput(blankPenaltyRaw, true)) {
                errs.blankPenaltyError = "Invalid blank penalty ratio (use 0, 1/3, 0.33, etc.).";
            }
            if (disqualifyBlankPctRaw != null && !disqualifyBlankPctRaw.trim().isEmpty()) {
                try {
                    double dq = Double.parseDouble(disqualifyBlankPctRaw.trim());
                    if (Double.isNaN(dq) || Double.isInfinite(dq) || dq < 1.0 || dq > 100.0) {
                        errs.disqualifyPctError = "Blank disqualification threshold must be 1%\u2013100%.";
                    }
                } catch (NumberFormatException ex) {
                    errs.disqualifyPctError = "Enter a valid disqualification percentage (1\u2013100).";
                }
            }
            if (extraMinutesForERaw != null && !extraMinutesForERaw.trim().isEmpty()) {
                try {
                    int em = Integer.parseInt(extraMinutesForERaw.trim());
                    if (em < 0 || em > 60) {
                        errs.extraMinutesError = "Extra minutes for Option E must be 0\u201360.";
                    }
                } catch (NumberFormatException ex) {
                    errs.extraMinutesError = "Enter a valid extra minutes integer (0\u201360).";
                }
            }
        }

        if (sections != null && !sections.isEmpty()) {
            int sum = 0;
            for (EveAdminModels.ExamSectionItem s : sections) {
                if (s == null || s.name.isEmpty()) {
                    errs.sectionsError = "Every section must have a name.";
                    break;
                }
                if (s.questionCount <= 0) {
                    errs.sectionsError = "Section '" + s.name + "' must have at least 1 question.";
                    break;
                }
                sum += s.questionCount;
            }
            if (errs.sectionsError.isEmpty() && qCount > 0 && sum != qCount) {
                errs.sectionsError = "Section question sum (" + sum + ") must equal Total Questions (" + qCount + ").";
            }
        }

        if (bundleSubExamCount > MAX_BUNDLE_SUB_EXAMS) {
            errs.sectionsError = "At most " + MAX_BUNDLE_SUB_EXAMS + " bundle sub-exams allowed in one batch.";
        }

        String acc = accessRule != null ? accessRule.trim().toLowerCase(Locale.US) : "free";
        if ("first_n_free".equals(acc)) {
            try {
                int limit = Integer.parseInt(freeMockLimitRaw != null ? freeMockLimitRaw.trim() : "0");
                if (limit < 1 || limit > 100) {
                    errs.accessError = "Free mock limit must be 1\u2013100 for First N Mocks Free.";
                }
            } catch (NumberFormatException ex) {
                errs.accessError = "Enter a valid free mock limit (1\u2013100).";
            }
        }

        String cleanDate = targetExamDate != null ? targetExamDate.trim() : "";
        if (!cleanDate.isEmpty() && !ISO_DATE_PATTERN.matcher(cleanDate).matches()) {
            errs.targetDateError = "Target exam date must be YYYY-MM-DD (or left blank).";
        }

        String cMode = cutoffMode != null ? cutoffMode.trim().toLowerCase(Locale.US) : "off";
        if ("manual".equals(cMode) && rawManualCutoffs != null) {
            String err = validateCutoffMapInputs(rawManualCutoffs);
            if (!err.isEmpty()) {
                errs.cutoffError = err;
            }
        } else if ("auto".equals(cMode)) {
            try {
                int minSample = Integer.parseInt(autoCutoffMinSampleRaw != null ? autoCutoffMinSampleRaw.trim() : "30");
                if (minSample < 5 || minSample > 500) {
                    errs.minSampleError = "Auto cutoff min sample must be between 5 and 500.";
                }
            } catch (NumberFormatException ex) {
                errs.minSampleError = "Enter a valid integer (5\u2013500) for auto cutoff min sample.";
            }
        }

        if (officialCutoffYearRaw != null && !officialCutoffYearRaw.trim().isEmpty()) {
            try {
                int y = Integer.parseInt(officialCutoffYearRaw.trim());
                if (y != 0 && (y < 1990 || y > 2100)) {
                    errs.officialCutoffError = "Official cutoff year must be between 1990 and 2100.";
                }
            } catch (NumberFormatException ex) {
                errs.officialCutoffError = "Enter a valid official cutoff year (e.g. 2024).";
            }
        }
        if (errs.officialCutoffError.isEmpty() && rawOfficialCutoffs != null) {
            String offErr = validateCutoffMapInputs(rawOfficialCutoffs);
            if (!offErr.isEmpty()) {
                errs.officialCutoffError = offErr;
            }
        }

        return errs;
    }

    @NonNull
    private static String validateCutoffMapInputs(@NonNull Map<String, String> rawMap) {
        for (Map.Entry<String, String> e : rawMap.entrySet()) {
            String cat = e.getKey() != null ? e.getKey().trim() : "";
            String v = e.getValue() != null ? e.getValue().trim() : "";
            if (cat.isEmpty() || v.isEmpty()) {
                continue;
            }
            try {
                double d = Double.parseDouble(v);
                if (Double.isNaN(d) || Double.isInfinite(d) || d < 0.0) {
                    return cat + " cutoff must be 0 or higher.";
                }
            } catch (NumberFormatException ex) {
                return cat + " cutoff must be a valid number.";
            }
        }
        return "";
    }

    /**
     * Option A Soft Publish Readiness check:
     * Never hard-blocks saving Draft/Paused or valid configuration, only warns admin
     * before setting status = Live when syllabus is missing or exam has 0 live tests.
     */
    @NonNull
    public static String buildSoftPublishWarning(
            @Nullable String publishMode,
            @Nullable String syllabusUrl,
            @Nullable String syllabusFileName,
            boolean hasPendingSyllabusUpload,
            int existingLiveTestCount,
            int bundleSubExamCount) {
        if (!"live".equalsIgnoreCase(publishMode != null ? publishMode.trim() : "")) {
            return "";
        }
        boolean hasSyllabus = hasPendingSyllabusUpload
                || (syllabusUrl != null && !syllabusUrl.trim().isEmpty())
                || (syllabusFileName != null && !syllabusFileName.trim().isEmpty());
        boolean zeroLiveTests = existingLiveTestCount <= 0 && bundleSubExamCount <= 0;
        if (!hasSyllabus && zeroLiveTests) {
            return "This exam has no syllabus (URL/PDF) and 0 live tests. Publish Live anyway?";
        }
        if (!hasSyllabus) {
            return "Syllabus PDF or URL is missing. Publish Live anyway?";
        }
        if (zeroLiveTests) {
            return "This exam currently has 0 live tests (students will see an empty catalog until tests are added). Publish Live anyway?";
        }
        return "";
    }

    @NonNull
    public static Map<String, Double> buildCutoffMapFromInputs(@Nullable Map<String, String> rawInputs) {
        if (rawInputs == null || rawInputs.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Double> map = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : rawInputs.entrySet()) {
            String key = entry.getKey() != null ? entry.getKey().trim() : "";
            String rawVal = entry.getValue() != null ? entry.getValue().trim() : "";
            if (key.isEmpty() || rawVal.isEmpty()) {
                continue;
            }
            try {
                double d = Double.parseDouble(rawVal);
                if (!Double.isNaN(d) && !Double.isInfinite(d) && d >= 0.0) {
                    map.put(key, d);
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return map;
    }

    @NonNull
    public static JSONObject buildExamPayload(
            @NonNull String examName,
            @NonNull String category,
            int timeLimitMinutes,
            int questionCount,
            @NonNull EveAdminModels.MarkingRules markingRules,
            @NonNull String publishMode,
            @NonNull String aiLanguage,
            @Nullable String parentExamId,
            @Nullable String generationPrompt,
            @Nullable String syllabusUrl,
            @Nullable String syllabusOutline,
            @Nullable String targetExamDate,
            @Nullable String avatarEmoji,
            int avatarColor,
            @NonNull String accessRule,
            int freeMockLimit,
            boolean enableFullTests,
            boolean enableTopicTests,
            boolean enablePyqTests,
            boolean enableLeaderboard,
            @NonNull String cutoffMode,
            @Nullable Map<String, Double> manualCutoffs,
            int officialCutoffYear,
            @Nullable Map<String, Double> officialCutoffs,
            int autoCutoffMinSample,
            @Nullable List<EveAdminModels.ExamSectionItem> sections,
            @Nullable List<EveAdminModels.PresetSubExamBlueprint> bundleSubExams) {
        JSONObject payload = new JSONObject();
        try {
            payload.put("examName", examName.trim());
            payload.put("category", !category.trim().isEmpty() ? category.trim() : "General");
            payload.put("timeLimitMinutes", Math.max(1, timeLimitMinutes));
            payload.put("questionCount", Math.max(1, questionCount));
            payload.put("negativeMarkingText", markingRules.wrongPenaltyText);
            payload.put("publishMode", publishMode.trim());
            payload.put("aiLanguage", aiLanguage.trim());
            if (parentExamId != null && !parentExamId.trim().isEmpty()) {
                payload.put("parentExamId", parentExamId.trim());
            }
            if (generationPrompt != null) {
                payload.put("generationPrompt", generationPrompt.trim());
            }
            String trimmedSyllabusInput = syllabusUrl != null ? syllabusUrl.trim() : "";
            // Mission 2 R3: Omit syllabusUrl on unrelated edits instead of sending "" (prevents silent attachment wipe).
            // Explicit removal uses applyClearSyllabusToPayload(...) with clearSyllabus/removeSyllabus/expectedSyllabusUrl.
            if (org.telegram.ui.eve.exams.EvePdfHelper.isValidStoredSyllabusPdfRef(trimmedSyllabusInput)) {
                payload.put("syllabusUrl", trimmedSyllabusInput);
            } else if (isDirectDocumentUrl(trimmedSyllabusInput)) {
                payload.put("officialSyllabusUrl", trimmedSyllabusInput);
            }
            payload.put("syllabusOutline", syllabusOutline != null ? syllabusOutline.trim() : "");
            payload.put("targetExamDate", targetExamDate != null ? targetExamDate.trim() : "");

            if (avatarEmoji != null) {
                payload.put("avatarEmoji", avatarEmoji.trim());
            }
            if (avatarColor >= 0) {
                payload.put("avatarColor", avatarColor);
            }

            payload.put("accessRule", accessRule.trim());
            payload.put("freeMockLimit", "first_n_free".equals(accessRule) ? Math.max(1, freeMockLimit) : 0);
            payload.put("enableFullTests", enableFullTests);
            payload.put("enableTopicTests", enableTopicTests);
            payload.put("enablePyqTests", enablePyqTests);
            payload.put("enableLeaderboard", enableLeaderboard);

            payload.put("cutoffMode", cutoffMode.trim());
            payload.put("cutoffs", mapToJson(manualCutoffs));
            payload.put("officialCutoffYear", Math.max(0, officialCutoffYear));
            payload.put("officialCutoffs", mapToJson(officialCutoffs));
            payload.put("autoCutoffMinSample", Math.max(5, Math.min(500, autoCutoffMinSample)));

            payload.put("markingRules", markingRules.toJson());
            payload.put("sections", EveAdminModels.ExamSectionItem.toJsonArray(sections));

            if (bundleSubExams != null && !bundleSubExams.isEmpty() && (parentExamId == null || parentExamId.trim().isEmpty())) {
                JSONArray subArr = new JSONArray();
                int count = Math.min(MAX_BUNDLE_SUB_EXAMS, bundleSubExams.size());
                for (int i = 0; i < count; i++) {
                    EveAdminModels.PresetSubExamBlueprint sub = bundleSubExams.get(i);
                    if (sub == null || sub.examName.isEmpty()) continue;
                    JSONObject sObj = sub.toJson();
                    sObj.put("publishMode", publishMode.trim());
                    sObj.put("aiLanguage", aiLanguage.trim());
                    sObj.put("accessRule", accessRule.trim());
                    sObj.put("freeMockLimit", "first_n_free".equals(accessRule) ? Math.max(1, freeMockLimit) : 0);
                    sObj.put("enableFullTests", enableFullTests);
                    sObj.put("enableTopicTests", enableTopicTests);
                    sObj.put("enablePyqTests", enablePyqTests);
                    sObj.put("enableLeaderboard", enableLeaderboard);
                    sObj.put("cutoffMode", cutoffMode.trim());
                    sObj.put("cutoffs", mapToJson(manualCutoffs));
                    sObj.put("officialCutoffYear", Math.max(0, officialCutoffYear));
                    sObj.put("officialCutoffs", mapToJson(officialCutoffs));
                    sObj.put("autoCutoffMinSample", Math.max(5, Math.min(500, autoCutoffMinSample)));
                    subArr.put(sObj);
                }
                if (subArr.length() > 0) {
                    payload.put("subExams", subArr);
                }
            }
        } catch (JSONException ignored) {
        }
        return payload;
    }

    /**
     * Pack 10A: Pure helper to shorten long 2-line official exam names for student-facing cards
     * while preserving full official identity in locked credentials.
     */
    @NonNull
    public static String suggestShortDisplayName(@Nullable String officialName) {
        String s = officialName != null ? officialName.trim().replaceAll("\\s+", " ") : "";
        if (s.length() <= 28) {
            return s;
        }
        String shortened = s
                .replaceAll("(?i)\\s+(recruitment|competitive|entrance|preliminary|examination|exam|test|combined)(\\s+(examination|exam|test))?$", "")
                .replaceAll("(?i)\\s+recruitment\\s+examination$", "")
                .replaceAll("(?i)\\s+examination$", "")
                .replaceAll("(?i)^joint\\s+entrance\\s+examination\\s*\\(([^)]+)\\)$", "JEE $1")
                .trim();
        if (shortened.length() >= 4 && shortened.length() < s.length()) {
            return shortened;
        }
        return s;
    }

    /** Pack 10A: Resolved bundle totals container (prevents stale 25/25 defaults). */
    public static final class ResolvedBundleTotals {
        public final int questionCount;
        public final double totalMarks;
        public final int timeLimitMinutes;
        public final boolean totalsUnknown;

        public ResolvedBundleTotals(int questionCount, double totalMarks, int timeLimitMinutes, boolean totalsUnknown) {
            this.questionCount = Math.max(0, questionCount);
            this.totalMarks = totalMarks > 0.0 ? totalMarks : 0.0;
            this.timeLimitMinutes = Math.max(1, timeLimitMinutes);
            this.totalsUnknown = totalsUnknown;
        }
    }

    /** Pack 10A: Sum multi-paper sub-exam totals cleanly when top-level totals are missing/stale. */
    @NonNull
    public static ResolvedBundleTotals resolveBundleTotalsForEditor(
            boolean isBundle,
            int topQuestionCount,
            double topTotalMarks,
            int topTimeMinutes,
            @Nullable List<EveAdminModels.AiExamSubPaper> subExams) {
        int q = Math.max(0, topQuestionCount);
        double m = topTotalMarks > 0.0 ? topTotalMarks : 0.0;
        int t = Math.max(1, topTimeMinutes > 0 ? topTimeMinutes : 60);
        if (isBundle && subExams != null && !subExams.isEmpty()) {
            int sumQs = 0;
            double sumMarks = 0.0;
            int sumMins = 0;
            for (EveAdminModels.AiExamSubPaper p : subExams) {
                if (p == null) continue;
                sumQs += Math.max(0, p.questionCount);
                sumMarks += Math.max(0.0, p.totalMarks);
                sumMins += Math.max(0, p.timeLimitMinutes);
            }
            boolean staleTop = q <= 0 || m <= 0.0 || (q == 25 && Math.abs(m - 25.0) < 0.01 && sumQs > 25);
            boolean timeMatchesBundle = t > 0 && sumMins > 0 && Math.abs(t - sumMins) <= 30;
            if (staleTop || (subExams.size() >= 2 && sumQs > q && timeMatchesBundle)) {
                int effQs = sumQs > 0 ? (sumQs <= 500 ? sumQs : subExams.get(0).questionCount) : 0;
                double effMarks = sumMarks > 0.0 ? (sumQs <= 500 ? sumMarks : subExams.get(0).totalMarks) : 0.0;
                int effMins = sumMins > 0 ? (sumQs <= 500 ? Math.min(600, sumMins) : subExams.get(0).timeLimitMinutes) : t;
                return new ResolvedBundleTotals(effQs, effMarks, Math.max(1, effMins), effQs <= 0 || effMarks <= 0.0);
            }
        }
        return new ResolvedBundleTotals(q, m, t, q <= 0 || m <= 0.0);
    }

    /** Pack 10A: Effective displayed time limit = base + extra (only when Option E is ON). */
    public static int computeEffectiveTimeLimit(int baseMinutes, int extraMinutes, boolean optionEEnabled) {
        int safeBase = Math.max(1, Math.min(600, baseMinutes));
        int safeExtra = Math.max(0, Math.min(60, extraMinutes));
        return Math.max(1, Math.min(600, optionEEnabled ? (safeBase + safeExtra) : safeBase));
    }

    /** Pack 10A: Recover base duration from a manually edited displayed duration. */
    public static int computeBaseTimeLimit(int displayedMinutes, int extraMinutes, boolean optionEEnabled) {
        int safeDisplayed = Math.max(1, Math.min(600, displayedMinutes));
        int safeExtra = Math.max(0, Math.min(60, extraMinutes));
        return Math.max(1, Math.min(600, optionEEnabled ? Math.max(1, safeDisplayed - safeExtra) : safeDisplayed));
    }

    /** Pack 10A: Live breakdown label for Option E auto extra-time. */
    @NonNull
    public static String formatOptionETimeBreakdown(int baseMinutes, int extraMinutes, boolean optionEEnabled) {
        int safeBase = Math.max(1, baseMinutes);
        int safeExtra = Math.max(0, Math.min(60, extraMinutes));
        if (!optionEEnabled) {
            return "";
        }
        int total = computeEffectiveTimeLimit(safeBase, safeExtra, true);
        return safeBase + " min + " + safeExtra + " min Option E = " + total + " min";
    }

    /** Pack 10A: Attach staged official syllabus PDF metadata to create/update payload. */
    public static void applyStagedSyllabusToPayload(
            @NonNull JSONObject payload,
            @Nullable String stagedSyllabusUrl,
            @Nullable String stagedFileName,
            long stagedSizeBytes,
            @Nullable String stagedSha256,
            @Nullable String officialSyllabusUrl) {
        applyStagedSyllabusToPayload(
                payload, stagedSyllabusUrl, stagedFileName, stagedSizeBytes, stagedSha256,
                officialSyllabusUrl, null, null);
    }

    /** Mission 2 R3: Attach staged manual syllabus PDF metadata, signed reviewToken, and matching identity scope. */
    public static void applyStagedSyllabusToPayload(
            @NonNull JSONObject payload,
            @Nullable String stagedSyllabusUrl,
            @Nullable String stagedFileName,
            long stagedSizeBytes,
            @Nullable String stagedSha256,
            @Nullable String officialSyllabusUrl,
            @Nullable String reviewToken,
            @Nullable EveAdminModels.SyllabusIdentityRequest scopeIdentity) {
        try {
            if (stagedSyllabusUrl != null && !stagedSyllabusUrl.trim().isEmpty()) {
                payload.put("syllabusUrl", stagedSyllabusUrl.trim());
            }
            if (stagedFileName != null && !stagedFileName.trim().isEmpty()) {
                payload.put("syllabusFileName", stagedFileName.trim());
            }
            if (stagedSizeBytes > 0L) {
                payload.put("syllabusSizeBytes", stagedSizeBytes);
            }
            if (stagedSha256 != null && stagedSha256.trim().length() == 64) {
                payload.put("syllabusHash", stagedSha256.trim().toLowerCase(java.util.Locale.US));
            }
            if (officialSyllabusUrl != null && isDirectDocumentUrl(officialSyllabusUrl.trim())) {
                payload.put("officialSyllabusUrl", officialSyllabusUrl.trim());
            }
            if (reviewToken != null && !reviewToken.trim().isEmpty()) {
                payload.put("reviewToken", reviewToken.trim());
            }
            if (scopeIdentity != null) {
                boolean strictScope = reviewToken != null && !reviewToken.trim().isEmpty();
                putOrRemoveScope(payload, "boardName", scopeIdentity.boardName, strictScope);
                putOrRemoveScope(payload, "department", scopeIdentity.department, strictScope);
                putOrRemoveScope(payload, "post", scopeIdentity.post, strictScope);
                putOrRemoveScope(payload, "level", scopeIdentity.level, strictScope);
                putOrRemoveScope(payload, "stage", scopeIdentity.stage, strictScope);
                putOrRemoveScope(payload, "paper", scopeIdentity.paper, strictScope);
                putOrRemoveScope(payload, "paperRole", scopeIdentity.paperRole, strictScope);
                putOrRemoveScope(payload, "subject", scopeIdentity.subject, strictScope);
                putOrRemoveScope(payload, "sectionLabel", scopeIdentity.sectionLabel, strictScope);
                if (scopeIdentity.officialYear >= 1990 && scopeIdentity.officialYear <= 2100) {
                    payload.put("officialYear", scopeIdentity.officialYear);
                } else if (strictScope) {
                    payload.remove("officialYear");
                }
            }
        } catch (JSONException ignored) {
        }
    }

    private static void putOrRemoveScope(
            @NonNull JSONObject payload,
            @NonNull String key,
            @Nullable String value,
            boolean removeWhenEmpty) throws JSONException {
        String clean = value != null ? value.trim() : "";
        if (!clean.isEmpty()) {
            payload.put(key, clean);
        } else if (removeWhenEmpty) {
            payload.remove(key);
        }
    }

    /** Mission 2 R3: Mark an explicit syllabus removal with Mission 1 backend clear guards. */
    public static void applyClearSyllabusToPayload(
            @NonNull JSONObject payload,
            @Nullable String expectedSyllabusUrl) {
        try {
            payload.remove("syllabusUrl");
            payload.remove("reviewToken");
            payload.put("clearSyllabus", true);
            payload.put("removeSyllabus", true);
            if (expectedSyllabusUrl != null) {
                payload.put("expectedSyllabusUrl", expectedSyllabusUrl.trim());
            }
        } catch (JSONException ignored) {
        }
    }

    /**
     * Mission 2 R3: Auto-fill Syllabus Outline from top-level syllabus-stage response ONLY when:
     * - status is "extracted" and extracted outline is non-empty, AND
     * - current outline is empty OR was previously auto-generated (owner != "manual" && != "pdf_verified").
     * NEVER overwrites a manual admin outline with empty or "unavailable" results.
     */
    public static boolean shouldAutoFillOutlineAfterStage(
            @Nullable String currentOutline,
            @Nullable String outlineOwner,
            @Nullable String stagedOutline,
            @Nullable String stagedOutlineStatus) {
        String cleanStaged = stagedOutline != null ? stagedOutline.trim() : "";
        String status = stagedOutlineStatus != null ? stagedOutlineStatus.trim().toLowerCase(Locale.US) : "";
        if (cleanStaged.isEmpty() || !"extracted".equals(status)) {
            return false;
        }
        String owner = outlineOwner != null ? outlineOwner.trim().toLowerCase(Locale.US) : "none";
        if ("manual".equals(owner) || "pdf_verified".equals(owner)) {
            return false;
        }
        String cleanCurrent = currentOutline != null ? currentOutline.trim() : "";
        return cleanCurrent.isEmpty() || "auto".equals(owner);
    }

    /** Save-during-upload guard isolated from retired EveExamDiscoveryCoordinator. */
    public static boolean shouldConfirmSaveWhileUploadInFlight(boolean stagingBusy) {
        return stagingBusy;
    }

    @NonNull
    public static String normalizeQuery(@Nullable String raw) {
        String s = normalizeDevanagariDigits(raw)
                .replaceAll("[\\u200B-\\u200D\\uFEFF]", "")
                .replaceAll("\\s+", " ")
                .trim()
                .toLowerCase(Locale.US);
        if (s.isEmpty()) return "";
        s = s.replaceAll("\\bpaper\\s+iv\\b", "paper 4");
        s = s.replaceAll("\\bpaper\\s+iii\\b", "paper 3");
        s = s.replaceAll("\\bpaper\\s+ii\\b", "paper 2");
        s = s.replaceAll("\\bpaper\\s+i\\b", "paper 1");
        s = s.replaceAll("\\bpaper\\s+v\\b", "paper 5");
        return s.replaceAll("\\s+", " ").trim();
    }

    @NonNull
    public static String honestCatalogSourceBadge(@Nullable String sourceCategory) {
        String s = sourceCategory != null ? sourceCategory.trim().toLowerCase(Locale.US) : "";
        if ("vault_verified".equals(s)) return "Verified Vault";
        if ("admin_curated".equals(s)) return "Catalog";
        if ("adapter_listing".equals(s)) return "Official Portal";
        return "Board Seed";
    }

    @NonNull
    public static String inferCategoryFromIdentity(@Nullable String raw) {
        String s = normalizeQuery(raw);
        if (s.isEmpty()) return "";
        if (s.matches(".*\\b(school lecturer|senior teacher|primary teacher|assistant professor|reet|rtet|ctet|tet|pgt|tgt|prt|1st\\s*grade|2nd\\s*grade)\\b.*")
                || (s.matches(".*\\b(rpsc|rajasthan|teacher|lecturer|school|adhyapak|shikshak)\\b.*")
                && s.matches(".*\\b(grade\\s*[12]|first\\s*grade|second\\s*grade)\\b.*"))
                || s.contains("\u0935\u094d\u092f\u093e\u0916\u094d\u092f\u093e\u0924\u093e")
                || s.contains("\u0905\u0927\u094d\u092f\u093e\u092a\u0915")) {
            return "Teaching";
        }
        if (s.matches(".*\\b(police|constable|sub[\\s_-]*inspector|si|bsf|cisf|crpf|nda|cds|afcat|army|navy|air\\s*force|defence|defense|jail\\s*prahari|forest\\s*guard)\\b.*")
                || s.contains("\u092a\u0941\u0932\u093f\u0938")
                || s.contains("\u0915\u093e\u0902\u0938\u094d\u091f\u0947\u092c\u0932")) {
            return "Police & Defence";
        }
        if (s.matches(".*\\b(ras|rts|state pcs|uppsc|bpsc|mppsc|gpsc|mpsc|kpsc|tnpsc|opsc|keralapsc)\\b.*")) {
            return "RAS / State PCS";
        }
        if (s.matches(".*\\b(upsc|civil services|ias|ips|ifs|capf)\\b.*")) {
            return "UPSC / Civil Services";
        }
        if (s.matches(".*\\b(ssc|cgl|chsl|mts|cpo|steno)\\b.*")) {
            return "SSC";
        }
        if (s.matches(".*\\b(rrb|railway|ntpc|alp|group\\s*d)\\b.*")) {
            return "Railways";
        }
        if (s.matches(".*\\b(ibps|sbi|rbi|nabard|bank\\s*po|bank\\s*clerk|banking)\\b.*")) {
            return "Banking";
        }
        if (s.matches(".*\\b(neet|jee|gate|aiims|nmc)\\b.*")) {
            return "Medical & Engineering";
        }
        if (s.matches(".*\\b(cuet|ugc\\s*net|cat|clat|ignou|university entrance)\\b.*")) {
            return "University Entrance";
        }
        return "";
    }

    public static boolean isBareHomepageUrl(@Nullable String rawUrl) {
        if (rawUrl == null) return false;
        String trimmed = rawUrl.trim();
        if (trimmed.isEmpty()) return false;
        try {
            java.net.URI uri = new java.net.URI(trimmed);
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.US) : "";
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return false;
            }
            String path = uri.getPath() != null ? uri.getPath().trim().toLowerCase(Locale.US) : "";
            String query = uri.getQuery() != null ? uri.getQuery().trim() : "";
            if (!query.isEmpty()) {
                return false;
            }
            if (path.isEmpty() || "/".equals(path)) {
                return true;
            }
            return "/index.html".equals(path)
                    || "/index.htm".equals(path)
                    || "/index.php".equals(path)
                    || "/index.aspx".equals(path)
                    || "/default.aspx".equals(path)
                    || "/home".equals(path)
                    || "/home.aspx".equals(path)
                    || "/home.html".equals(path);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isDirectDocumentUrl(@Nullable String rawUrl) {
        if (rawUrl == null) return false;
        String trimmed = rawUrl.trim();
        if (trimmed.isEmpty()) return false;
        if (trimmed.startsWith("tg:")) return true;
        if (isBareHomepageUrl(trimmed)) return false;
        String lower = trimmed.toLowerCase(Locale.US);
        if (lower.matches(".*\\.pdf([?#&].*)?$")
                || lower.contains(".pdf?")
                || lower.contains("/static/syllabus/")
                || lower.contains("/uploads/")
                || (lower.contains("/api/exams/") && lower.contains("/syllabus"))
                || lower.contains("/getfile")
                || (lower.contains("/download") && (lower.contains("id=") || lower.contains("file=") || lower.contains("doc=")))
                || lower.contains("/document/")
                || lower.contains("?file=")
                || lower.contains("&file=")
                || lower.contains("?doc=")
                || lower.contains("&doc=")) {
            return !lower.endsWith(".html") && !lower.endsWith(".htm") && !lower.endsWith(".aspx")
                    && !lower.endsWith(".php") && !lower.endsWith(".jsp");
        }
        return false;
    }

    @NonNull
    public static String buildDraftKey(
            int mode,
            @Nullable String existingId,
            @Nullable String parentId) {
        if (mode == EveAdminExamEditorFragment.MODE_EDIT_EXAM && existingId != null && !existingId.trim().isEmpty()) {
            return "edit_" + existingId.trim();
        }
        if (mode == EveAdminExamEditorFragment.MODE_CREATE_SUB_EXAM && parentId != null && !parentId.trim().isEmpty()) {
            return "sub_" + parentId.trim();
        }
        if (mode == EveAdminExamEditorFragment.MODE_CLONE_EXAM && existingId != null && !existingId.trim().isEmpty()) {
            return "clone_" + existingId.trim();
        }
        return "create_root";
    }

    @NonNull
    public static String serializeDraftJson(
            @NonNull String name,
            @NonNull String category,
            @NonNull String minutes,
            @NonNull String questionCount,
            @NonNull String totalMarks,
            @NonNull String wrongPenalty,
            boolean omrFifth,
            @NonNull String explicitEPenalty,
            @NonNull String blankPenalty,
            @NonNull String disqualifyBlankPct,
            @NonNull String extraMinutesForE,
            @NonNull String publishMode,
            @NonNull String aiLanguage,
            @NonNull String syllabusUrl,
            @NonNull String syllabusOutline,
            @NonNull String targetExamDate,
            @NonNull String accessRule,
            @NonNull String freeMockLimit,
            boolean enableFull,
            boolean enableTopic,
            boolean enablePyq,
            boolean enableLeaderboard,
            @NonNull String cutoffMode,
            @NonNull String autoCutoffMinSample,
            @Nullable Map<String, String> rawManualCutoffs,
            @NonNull String officialCutoffYear,
            @Nullable Map<String, String> rawOfficialCutoffs,
            @NonNull String promptNotes,
            @Nullable List<EveAdminModels.ExamSectionItem> sections) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("savedAt", System.currentTimeMillis());
            obj.put("name", name);
            obj.put("category", category);
            obj.put("minutes", minutes);
            obj.put("questionCount", questionCount);
            obj.put("totalMarks", totalMarks);
            obj.put("wrongPenalty", wrongPenalty);
            obj.put("omrFifth", omrFifth);
            obj.put("explicitEPenalty", explicitEPenalty);
            obj.put("blankPenalty", blankPenalty);
            obj.put("disqualifyBlankPct", disqualifyBlankPct);
            obj.put("extraMinutesForE", extraMinutesForE);
            obj.put("publishMode", publishMode);
            obj.put("aiLanguage", aiLanguage);
            obj.put("syllabusUrl", syllabusUrl);
            obj.put("syllabusOutline", syllabusOutline);
            obj.put("targetExamDate", targetExamDate);
            obj.put("accessRule", accessRule);
            obj.put("freeMockLimit", freeMockLimit);
            obj.put("enableFull", enableFull);
            obj.put("enableTopic", enableTopic);
            obj.put("enablePyq", enablePyq);
            obj.put("enableLeaderboard", enableLeaderboard);
            obj.put("cutoffMode", cutoffMode);
            obj.put("autoCutoffMinSample", autoCutoffMinSample);
            obj.put("rawManualCutoffs", stringMapToJson(rawManualCutoffs));
            obj.put("officialCutoffYear", officialCutoffYear);
            obj.put("rawOfficialCutoffs", stringMapToJson(rawOfficialCutoffs));
            obj.put("promptNotes", promptNotes);
            obj.put("sections", EveAdminModels.ExamSectionItem.toJsonArray(sections));
        } catch (JSONException ignored) {
        }
        return obj.toString();
    }

    @Nullable
    public static JSONObject parseDraftJson(@Nullable String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        try {
            return new JSONObject(raw);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @NonNull
    public static Map<String, String> jsonToStringMap(@Nullable JSONObject obj) {
        Map<String, String> out = new LinkedHashMap<>();
        if (obj == null) return out;
        Iterator<String> it = obj.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (k == null || k.trim().isEmpty()) continue;
            String v = obj.optString(k, "").trim();
            if (!v.isEmpty()) {
                out.put(k.trim(), v);
            }
        }
        return out;
    }

    private static JSONObject mapToJson(@Nullable Map<String, Double> map) {
        JSONObject obj = new JSONObject();
        if (map == null || map.isEmpty()) return obj;
        for (Map.Entry<String, Double> e : map.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) continue;
            try {
                obj.put(e.getKey(), e.getValue());
            } catch (JSONException ignored) {
            }
        }
        return obj;
    }

    private static JSONObject stringMapToJson(@Nullable Map<String, String> map) {
        JSONObject obj = new JSONObject();
        if (map == null || map.isEmpty()) return obj;
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) continue;
            try {
                obj.put(e.getKey(), e.getValue());
            } catch (JSONException ignored) {
            }
        }
        return obj;
    }

    private static boolean isValidPenaltyInput(@Nullable String raw, boolean allowZero) {
        String s = raw != null ? raw.trim() : "";
        if (s.isEmpty() || "0".equals(s) || "0.0".equals(s) || "none".equalsIgnoreCase(s)) {
            return allowZero;
        }
        if (s.contains("/")) {
            String[] parts = s.split("/");
            if (parts.length != 2) return false;
            try {
                int a = Integer.parseInt(parts[0].trim());
                int b = Integer.parseInt(parts[1].trim());
                return a >= 0 && b > 0 && a <= b;
            } catch (NumberFormatException ex) {
                return false;
            }
        }
        try {
            double d = Double.parseDouble(s);
            return !Double.isNaN(d) && !Double.isInfinite(d) && d >= 0.0 && d <= 2.0;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    @NonNull
    public static String normalizePenaltyText(@Nullable String raw, @NonNull String fallback) {
        String s = raw != null ? raw.trim() : "";
        if (s.isEmpty()) return fallback;
        if ("none".equalsIgnoreCase(s) || "0.0".equals(s)) return "0";
        return s;
    }

    public static double parsePositiveDoubleOrFallback(@Nullable String raw, double fallback) {
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        try {
            double val = Double.parseDouble(raw.trim());
            return (!Double.isNaN(val) && !Double.isInfinite(val) && val > 0.0) ? val : fallback;
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    @NonNull
    public static String synthesizeSyllabusOutline(
            @Nullable String rawOutline,
            @Nullable List<EveAdminModels.ExamSectionItem> sections,
            @Nullable List<EveAdminModels.PresetSubExamBlueprint> subExams,
            @Nullable String examName) {
        String cleanRaw = rawOutline != null ? rawOutline.trim() : "";
        if (!cleanRaw.isEmpty()) {
            return cleanRaw.length() > 6000 ? cleanRaw.substring(0, 6000) : cleanRaw;
        }
        StringBuilder sb = new StringBuilder();
        if (sections != null && !sections.isEmpty()) {
            int unitNo = 0;
            for (int i = 0; i < sections.size(); i++) {
                EveAdminModels.ExamSectionItem sec = sections.get(i);
                if (sec == null || sec.name.trim().isEmpty()) continue;
                unitNo++;
                if (sb.length() > 0) sb.append('\n');
                sb.append("Unit ").append(unitNo).append(": ").append(sec.name.trim());
                appendSectionMeta(sb, sec.questionCount, sec.timeLimitMinutes);
            }
        }
        if (sb.length() == 0 && subExams != null && !subExams.isEmpty()) {
            int paperNo = 0;
            for (int i = 0; i < subExams.size(); i++) {
                EveAdminModels.PresetSubExamBlueprint sub = subExams.get(i);
                if (sub == null || sub.examName.trim().isEmpty()) continue;
                paperNo++;
                if (sb.length() > 0) sb.append('\n');
                sb.append("Paper ").append(paperNo).append(": ").append(sub.examName.trim());
                appendSectionMeta(sb, sub.questionCount, sub.timeLimitMinutes);
                if (sub.sections != null) {
                    int subUnitNo = 0;
                    for (int j = 0; j < sub.sections.size(); j++) {
                        EveAdminModels.ExamSectionItem sSec = sub.sections.get(j);
                        if (sSec == null || sSec.name.trim().isEmpty()) continue;
                        subUnitNo++;
                        sb.append("\n  - Unit ").append(subUnitNo).append(": ").append(sSec.name.trim());
                        appendSectionMeta(sb, sSec.questionCount, sSec.timeLimitMinutes);
                    }
                }
            }
        }
        if (sb.length() > 0) {
            String built = sb.toString();
            return built.length() > 6000 ? built.substring(0, 6000) : built;
        }
        String cleanName = examName != null ? examName.trim() : "";
        return cleanName.isEmpty() ? "" : "Official Syllabus & Exam Pattern — " + cleanName;
    }

    private static void appendSectionMeta(StringBuilder sb, int qCount, int mins) {
        if (qCount <= 0 && mins <= 0) return;
        sb.append(" (");
        boolean wrote = false;
        if (qCount > 0) {
            sb.append(qCount).append(" Qs");
            wrote = true;
        }
        if (mins > 0) {
            if (wrote) sb.append(", ");
            sb.append(mins).append(" min");
        }
        sb.append(')');
    }

    @NonNull
    public static String formatVerificationBadgeLabel(
            @Nullable String verificationStatus,
            @Nullable String captureMethod) {
        return formatVerificationBadgeLabel(verificationStatus, captureMethod, "");
    }

    @NonNull
    public static String formatVerificationBadgeLabel(
            @Nullable String verificationStatus,
            @Nullable String captureMethod,
            @Nullable String mirrorSourceUrl) {
        String norm = EveAdminModels.normalizeOfficialVerificationStatus(verificationStatus);
        if ("verified_official".equals(norm)) {
            return "\u2713 Verified Official";
        }
        if ("admin_uploaded".equals(norm)) {
            if (mirrorSourceUrl != null && !mirrorSourceUrl.trim().isEmpty()) {
                return "Official PDF (via Mirror) \u00b7 Review & Confirm";
            }
            String cap = captureMethod != null ? captureMethod.trim().toLowerCase(java.util.Locale.US) : "";
            if ("webview_capture".equals(cap)) {
                return "Captured from Official Site \u00b7 Admin Uploaded";
            }
            return "Admin Uploaded";
        }
        return "Unverified";
    }

    /** EVE-4B Batch 2.2 (R8): Crisp visual badge state for verified vs unverified indicators. */
    public enum VerificationBadgeVisual {
        VERIFIED_GREEN,
        OFFICIAL_BLUE,
        UNVERIFIED_RED
    }

    @NonNull
    public static VerificationBadgeVisual resolveVerificationBadgeVisual(
            @Nullable String verificationStatus,
            @Nullable String captureMethod,
            @Nullable String mirrorSourceUrl) {
        if (mirrorSourceUrl != null && !mirrorSourceUrl.trim().isEmpty()) {
            return VerificationBadgeVisual.UNVERIFIED_RED;
        }
        String norm = verificationStatus != null ? verificationStatus.trim().toLowerCase(java.util.Locale.US) : "";
        String cap = captureMethod != null ? captureMethod.trim().toLowerCase(java.util.Locale.US) : "";
        if ("verified_official".equals(norm)) {
            return "webview_capture".equals(cap)
                    ? VerificationBadgeVisual.OFFICIAL_BLUE
                    : VerificationBadgeVisual.VERIFIED_GREEN;
        }
        if ("issuer_backed".equals(norm)) {
            return VerificationBadgeVisual.OFFICIAL_BLUE;
        }
        return VerificationBadgeVisual.UNVERIFIED_RED;
    }

    @NonNull
    public static String resolveVerificationVisualLabel(@NonNull VerificationBadgeVisual visual) {
        if (visual == VerificationBadgeVisual.VERIFIED_GREEN) return "Verified";
        if (visual == VerificationBadgeVisual.OFFICIAL_BLUE) return "Official";
        return "Unverified";
    }

    /**
     * EVE-4B Batch 2.2 (R7): Context-sensitive visibility for the top-inline PDF/Link/Status bar.
     * Keeps the blank initial New Exam screen uncluttered; reveals immediately (never collapsed)
     * when actively searching/selecting an exam or when a PDF is staged/attached.
     */
    public static boolean shouldShowTopSyllabusBar(
            boolean isCreateMode,
            @Nullable String examName,
            boolean linkedActive,
            boolean hasStagedOrExistingPdf,
            boolean stagingBusy,
            boolean hasStatusNote,
            boolean hasSuggestions) {
        if (hasStagedOrExistingPdf || stagingBusy || hasStatusNote || linkedActive || hasSuggestions) {
            return true;
        }
        if (!isCreateMode) {
            return true;
        }
        return examName != null && examName.trim().length() >= 2;
    }

    /**
     * EVE-4B Batch 2.2 (R9): Determines when an Exam Name edit/clear must centrally invalidate
     * previous auto-owned Category, selectedOfficialYear, verification state, staged attachment,
     * and stale in-flight async callbacks (while preserving deliberate manual user edits).
     */
    public static boolean shouldInvalidateIdentityOnNameEdit(
            @Nullable String previousLinkedName,
            @Nullable String previousAutoFilledName,
            @Nullable String currentName) {
        String prevLinked = normalizeIdentityCompare(previousLinkedName);
        String prevAuto = normalizeIdentityCompare(previousAutoFilledName);
        String cur = normalizeIdentityCompare(currentName);
        if (cur.isEmpty()) {
            return !prevLinked.isEmpty() || !prevAuto.isEmpty();
        }
        if (!prevLinked.isEmpty()) {
            return !cur.equals(prevLinked) && (prevAuto.isEmpty() || !cur.equals(prevAuto));
        }
        if (!prevAuto.isEmpty()) {
            return !cur.equals(prevAuto);
        }
        return false;
    }

    @NonNull
    private static String normalizeIdentityCompare(@Nullable String raw) {
        if (raw == null) return "";
        return raw.replaceAll("\\s+", " ").trim().toLowerCase(java.util.Locale.US);
    }

    /**
     * EVE-4B Batch 2.2 (R4/R6): Reject raw web/coaching/unverified PDF lead badges from ever
     * rendering inside the Exam Name inline identity dropdown.
     */
    public static boolean isRawWebLeadForDropdown(
            @Nullable String badgeLabel,
            @Nullable String title,
            @Nullable String url) {
        String b = badgeLabel != null ? badgeLabel.trim().toLowerCase(java.util.Locale.US) : "";
        String t = title != null ? title.trim().toLowerCase(java.util.Locale.US) : "";
        if (b.contains("web page") || b.contains("web pdf") || b.contains("unverified pdf")) return true;
        if (t.contains("[web page]") || t.contains("[web pdf]") || t.contains("[unverified pdf]")) return true;
        if (url != null) {
            String u = url.trim().toLowerCase(java.util.Locale.US);
            if (u.contains("sarkariresult") || u.contains("testbook.com") || u.contains("adda247.com")
                    || u.contains("byjus.com") || u.contains("toppr.com") || u.contains("jagranjosh.com")
                    || u.contains("shiksha.com") || u.contains("careers360.com")) {
                return true;
            }
        }
        return false;
    }

    @NonNull
    public static String formatDocTypeLabel(@Nullable String docType) {
        String clean = docType != null ? docType.trim().toLowerCase(java.util.Locale.US) : "";
        if ("syllabus".equals(clean)) return "Official Syllabus";
        if ("notification_with_syllabus".equals(clean)) return "Notification with Syllabus";
        if ("training_course".equals(clean)) return "Training Course";
        if ("amendment".equals(clean)) return "Amendment Notice";
        if ("press_note".equals(clean)) return "Press Note";
        if ("interview_schedule".equals(clean)) return "Interview Schedule";
        if ("admit_card".equals(clean)) return "Admit Card";
        if ("result".equals(clean)) return "Result Notice";
        if ("answer_key".equals(clean)) return "Answer Key";
        if ("cutoff".equals(clean)) return "Cutoff Notice";
        return clean.replace('_', ' ');
    }

    @NonNull
    public static String formatOfficialFetchFailureMessage(@Nullable String failureReason) {
        return formatOfficialFetchFailureMessage(failureReason, "");
    }

    @NonNull
    public static String formatOfficialFetchFailureMessage(
            @Nullable String failureReason,
            @Nullable String detailReason) {
        String code = failureReason != null ? failureReason.trim().toLowerCase(java.util.Locale.US) : "";
        String detail = detailReason != null ? detailReason.trim() : "";
        if (("doc_gate_rejected".equals(code) || "needs_subject".equals(code)) && !detail.isEmpty()) {
            return detail;
        }
        if ("doc_gate_rejected".equals(code)) {
            return "PDF rejected by verification gate \u2014 upload the official recruitment exam syllabus PDF";
        }
        if ("needs_subject".equals(code)) {
            return "This PDF is subject-specific \u2014 specify the subject before attaching";
        }
        if ("http_403_waf".equals(code)) {
            return "Official portal blocked automated fetch (403/WAF) \u2014 pick the syllabus PDF manually";
        }
        if ("http_404".equals(code)) {
            return "Official PDF link returned 404 \u2014 pick the syllabus PDF manually";
        }
        if ("ssl_error".equals(code)) {
            return "Portal SSL certificate error \u2014 open in Chrome & upload manually";
        }
        if ("too_large".equals(code)) {
            return "PDF exceeds 15 MB limit";
        }
        if ("budget_exhausted".equals(code)) {
            return "Discovery time budget expired \u2014 tap Retry to continue";
        }
        if ("ai_timeout".equals(code)) {
            return "Document verification delayed \u2014 tap Retry";
        }
        if ("retryable_provider_failure".equals(code)) {
            return "Verification service temporarily unavailable \u2014 retry available";
        }
        if ("document_unavailable".equals(code)) {
            return "Official syllabus document not found yet \u2014 pick the syllabus PDF manually";
        }
        if ("timeout".equals(code)) {
            return "Portal timed out \u2014 pick the syllabus PDF manually";
        }
        if ("non_pdf_html".equals(code)) {
            return "Portal opened a web page instead of a direct PDF \u2014 pick the syllabus PDF manually";
        }
        if ("invalid_pdf_magic".equals(code)) {
            return "Selected file is not a valid PDF (%PDF- header missing)";
        }
        if ("http_5xx".equals(code)) {
            return "Official portal returned a server error \u2014 pick the syllabus PDF manually";
        }
        return !detail.isEmpty() ? detail : "Could not load PDF \u2014 pick the syllabus PDF manually";
    }

    /** S2C R6: Immutable async callback snapshot defending against A->B->A, account swap, admin lock, and destroy. */
    public static final class CallbackSnapshot {
        public final String ownerUid;
        public final int accountSlot;
        public final long accountGeneration;
        public final int selectionGeneration;
        public final int operationSequence;

        public CallbackSnapshot(
                @Nullable String ownerUid,
                int accountSlot,
                long accountGeneration,
                int selectionGeneration,
                int operationSequence) {
            this.ownerUid = ownerUid != null ? ownerUid.trim() : "";
            this.accountSlot = accountSlot;
            this.accountGeneration = accountGeneration;
            this.selectionGeneration = selectionGeneration;
            this.operationSequence = operationSequence;
        }

        public boolean matches(
                boolean destroyed,
                boolean adminSessionAvailable,
                @Nullable String currentOwnerUid,
                int currentAccountSlot,
                long currentAccountGeneration,
                int currentSelectionGeneration,
                int currentOperationSequence) {
            if (destroyed || !adminSessionAvailable) return false;
            String curOwner = currentOwnerUid != null ? currentOwnerUid.trim() : "";
            if (!ownerUid.equals(curOwner)) return false;
            return accountSlot == currentAccountSlot
                    && accountGeneration == currentAccountGeneration
                    && selectionGeneration == currentSelectionGeneration
                    && operationSequence == currentOperationSequence;
        }
    }

    /** S2C R2/R9: Distinguish unresolved (blank) negative marking from explicit zero ("0", "0.0", "none"). */
    public static boolean isUnresolvedPenalty(@Nullable String raw) {
        return raw == null || raw.trim().isEmpty();
    }

    /** S2C R2/R9: Returns true ONLY when negative marking is explicitly zero (never for missing/blank). */
    public static boolean isExplicitZeroPenalty(@Nullable String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        return "0".equals(s) || "0.0".equals(s) || "none".equalsIgnoreCase(s);
    }

    /** S2C R4: Normalize Devanagari digits (०-९) to ASCII digits (0-9). */
    @NonNull
    public static String normalizeDevanagariDigits(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch >= '\u0966' && ch <= '\u096F') {
                sb.append((char) ('0' + (ch - '\u0966')));
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    /** S2C R4: Never guess paperRole from generic substrings like "general" or "common". Accept explicit tokens only. */
    @NonNull
    public static String resolveExplicitPaperRole(@Nullable String explicitRole) {
        String s = explicitRole != null ? explicitRole.trim().toLowerCase(Locale.US) : "";
        if ("common".equals(s) || "common_paper".equals(s) || "compulsory_common".equals(s)) {
            return "common";
        }
        if ("subject_specific".equals(s) || "optional_subject".equals(s) || "subject".equals(s)) {
            return "subject_specific";
        }
        if ("standalone".equals(s) || "single_paper".equals(s) || "single".equals(s)) {
            return "standalone";
        }
        return "";
    }

    /** S2C R7: Attach canonical identity and field ownership metadata to draft JSON without fabricating verification. */
    public static void attachS2CMetadataToDraft(
            @NonNull JSONObject draftObj,
            @Nullable EveAdminModels.SyllabusIdentityRequest identity,
            @Nullable Map<String, String> fieldOwners,
            @Nullable String stagedSyllabusUrl,
            @Nullable String stagedFileName,
            @Nullable String stagedSha256,
            long stagedSizeBytes,
            @Nullable String stagedDocumentId,
            @Nullable String stagedCaptureMethod,
            @Nullable String stagedVerificationStatus,
            @Nullable List<String> availablePapers,
            @Nullable List<String> availableSubjects) {
        try {
            if (identity != null) {
                draftObj.put("canonicalIdentity", identity.toJson());
            }
            if (fieldOwners != null && !fieldOwners.isEmpty()) {
                draftObj.put("fieldOwners", stringMapToJson(fieldOwners));
            }
            if (stagedSyllabusUrl != null && !stagedSyllabusUrl.trim().isEmpty()) {
                draftObj.put("stagedSyllabusUrl", stagedSyllabusUrl.trim());
                draftObj.put("stagedFileName", stagedFileName != null ? stagedFileName.trim() : "");
                draftObj.put("stagedSha256", stagedSha256 != null ? stagedSha256.trim() : "");
                draftObj.put("stagedSizeBytes", Math.max(0L, stagedSizeBytes));
                draftObj.put("stagedDocumentId", stagedDocumentId != null ? stagedDocumentId.trim() : "");
                draftObj.put("stagedCaptureMethod", stagedCaptureMethod != null ? stagedCaptureMethod.trim() : "");
                // Never persist authoritative verified_official as trusted on reopen — always requires server reconfirmation.
                draftObj.put("stagedVerificationStatus",
                        "verified_official".equalsIgnoreCase(stagedVerificationStatus)
                                ? "reconfirm_required"
                                : (stagedVerificationStatus != null ? stagedVerificationStatus.trim() : "unverified"));
            }
            if (availablePapers != null && !availablePapers.isEmpty()) {
                JSONArray pa = new JSONArray();
                for (String p : availablePapers) {
                    if (p != null && !p.trim().isEmpty()) pa.put(p.trim());
                }
                draftObj.put("availablePapers", pa);
            }
            if (availableSubjects != null && !availableSubjects.isEmpty()) {
                JSONArray sa = new JSONArray();
                for (String s : availableSubjects) {
                    if (s != null && !s.trim().isEmpty()) sa.put(s.trim());
                }
                draftObj.put("availableSubjects", sa);
            }
        } catch (JSONException ignored) {
        }
    }

    /** R1: Returns true when AI lookup represents multiple independent papers requiring selection before apply. */
    public static boolean shouldRequireIndividualPaperSelection(@Nullable EveAdminModels.AiExamLookupResult result) {
        return result != null && result.isMultiPaper();
    }

    /** R1: Immutable single-paper credential bundle bound strictly to ONE chosen paper (never parent aggregates). */
    public static final class SinglePaperCredentials {
        public final String officialName;
        public final String displayName;
        public final String conductingBoard;
        public final String category;
        public final String post;
        public final String department;
        public final String level;
        public final String stage;
        public final String paper;
        public final String paperRole;
        public final String subject;
        public final String sectionLabel;
        public final int officialYear;
        public final int questionCount;
        public final double totalMarks;
        public final int timeLimitMinutes;
        public final boolean isUntimed;
        public final boolean timeUnknown;
        public final int omrFifthOptionExtraMinutes;
        public final boolean hasExplicitOmrExtraMinutes;
        public final boolean advisoryFifthOptionSuggested;
        public final String marksPerQuestion;
        public final String negativeMarkFraction;
        public final boolean negativeMarkUnknown;
        public final List<EveAdminModels.ExamSectionItem> sections;
        public final String instructions;
        public final String syllabusOutline;
        public final String officialSyllabusUrl;
        public final String officialWebsiteUrl;
        public final List<String> sourceUrls;
        public final List<EveAdminModels.AiDocumentCandidate> documentCandidates;
        public final List<String> availablePapers;
        public final List<String> availableSubjects;
        public final String syllabusPageRange;
        public final String verificationStatus;
        public final String captureMethod;
        public final boolean officialVerified;
        public final boolean totalsUnknown;

        public SinglePaperCredentials(
                String officialName,
                String displayName,
                String conductingBoard,
                String category,
                String post,
                String department,
                String level,
                String stage,
                String paper,
                String paperRole,
                String subject,
                String sectionLabel,
                int officialYear,
                int questionCount,
                double totalMarks,
                int timeLimitMinutes,
                int omrFifthOptionExtraMinutes,
                boolean advisoryFifthOptionSuggested,
                String marksPerQuestion,
                String negativeMarkFraction,
                List<EveAdminModels.ExamSectionItem> sections,
                String instructions,
                String syllabusOutline,
                String officialSyllabusUrl,
                String officialWebsiteUrl,
                List<String> sourceUrls,
                String syllabusPageRange,
                String verificationStatus,
                String captureMethod,
                boolean officialVerified,
                boolean totalsUnknown) {
            this(officialName, displayName, conductingBoard, category, post, department, level, stage,
                    paper, paperRole, subject, sectionLabel, officialYear,
                    questionCount, totalMarks, timeLimitMinutes, false, timeLimitMinutes <= 0,
                    omrFifthOptionExtraMinutes, omrFifthOptionExtraMinutes > 0,
                    advisoryFifthOptionSuggested, marksPerQuestion, negativeMarkFraction,
                    negativeMarkFraction == null || negativeMarkFraction.trim().isEmpty(),
                    sections, instructions, syllabusOutline, officialSyllabusUrl, officialWebsiteUrl,
                    sourceUrls, null, null, null, syllabusPageRange,
                    verificationStatus, captureMethod, officialVerified, totalsUnknown);
        }

        public SinglePaperCredentials(
                String officialName,
                String displayName,
                String conductingBoard,
                String category,
                String post,
                String department,
                String level,
                String stage,
                String paper,
                String paperRole,
                String subject,
                String sectionLabel,
                int officialYear,
                int questionCount,
                double totalMarks,
                int timeLimitMinutes,
                boolean isUntimed,
                boolean timeUnknown,
                int omrFifthOptionExtraMinutes,
                boolean hasExplicitOmrExtraMinutes,
                boolean advisoryFifthOptionSuggested,
                String marksPerQuestion,
                String negativeMarkFraction,
                boolean negativeMarkUnknown,
                List<EveAdminModels.ExamSectionItem> sections,
                String instructions,
                String syllabusOutline,
                String officialSyllabusUrl,
                String officialWebsiteUrl,
                List<String> sourceUrls,
                @Nullable List<EveAdminModels.AiDocumentCandidate> documentCandidates,
                @Nullable List<String> availablePapers,
                @Nullable List<String> availableSubjects,
                String syllabusPageRange,
                String verificationStatus,
                String captureMethod,
                boolean officialVerified,
                boolean totalsUnknown) {
            this.officialName = officialName;
            this.displayName = displayName;
            this.conductingBoard = conductingBoard;
            this.category = category;
            this.post = post;
            this.department = department;
            this.level = level;
            this.stage = stage;
            this.paper = paper;
            this.paperRole = paperRole;
            this.subject = subject;
            this.sectionLabel = sectionLabel;
            this.officialYear = officialYear;
            this.questionCount = questionCount;
            this.totalMarks = totalMarks;
            this.timeLimitMinutes = timeLimitMinutes;
            this.isUntimed = isUntimed;
            this.timeUnknown = timeUnknown;
            this.omrFifthOptionExtraMinutes = omrFifthOptionExtraMinutes;
            this.hasExplicitOmrExtraMinutes = hasExplicitOmrExtraMinutes;
            this.advisoryFifthOptionSuggested = advisoryFifthOptionSuggested;
            this.marksPerQuestion = marksPerQuestion;
            this.negativeMarkFraction = negativeMarkFraction;
            this.negativeMarkUnknown = negativeMarkUnknown;
            this.sections = sections;
            this.instructions = instructions;
            this.syllabusOutline = syllabusOutline;
            this.officialSyllabusUrl = officialSyllabusUrl;
            this.officialWebsiteUrl = officialWebsiteUrl;
            this.sourceUrls = sourceUrls;
            this.documentCandidates = documentCandidates != null
                    ? Collections.unmodifiableList(new java.util.ArrayList<>(documentCandidates))
                    : Collections.emptyList();
            this.availablePapers = availablePapers != null
                    ? Collections.unmodifiableList(new java.util.ArrayList<>(availablePapers))
                    : Collections.emptyList();
            this.availableSubjects = availableSubjects != null
                    ? Collections.unmodifiableList(new java.util.ArrayList<>(availableSubjects))
                    : Collections.emptyList();
            this.syllabusPageRange = syllabusPageRange;
            this.verificationStatus = verificationStatus;
            this.captureMethod = captureMethod;
            this.officialVerified = officialVerified;
            this.totalsUnknown = totalsUnknown;
        }
    }

    /**
     * R1/R2: Bind strictly ONE paper's own credentials, identity, sections, instructions, and outline.
     * Never falls back to parent bundle aggregate totals (questionCount / totalMarks / timeLimitMinutes / sections).
     * Lookup metadata alone NEVER mints officialVerified=true (requires Vault verification).
     */
    @NonNull
    public static SinglePaperCredentials buildSinglePaperCredentials(
            @NonNull EveAdminModels.AiExamLookupResult parentResult,
            @NonNull EveAdminModels.AiExamSubPaper paper) {
        String offName = !paper.officialName.isEmpty()
                ? paper.officialName
                : (!paper.examName.isEmpty() ? paper.examName : parentResult.officialName);
        String dispName = !paper.examName.isEmpty()
                ? suggestShortDisplayName(paper.examName)
                : suggestShortDisplayName(offName);
        String board = !paper.conductingBoard.isEmpty() ? paper.conductingBoard : parentResult.conductingBoard;
        String cat = !paper.category.isEmpty() ? paper.category : parentResult.category;
        // R2: Accept ONLY explicit role on the selected paper — never reuse previous paper's role or guess from substrings.
        String role = resolveExplicitPaperRole(paper.paperRole);
        String paperLabel = !paper.paper.isEmpty() ? paper.paper : paper.examName;
        int year = paper.officialYear >= 1990 ? paper.officialYear : parentResult.officialYear;
        int qCount = paper.questionCount > 0 ? paper.questionCount : 0;
        double marks = paper.totalMarks > 0.0 ? paper.totalMarks : 0.0;
        boolean untimed = paper.isUntimed;
        int mins = !untimed && paper.timeLimitMinutes > 0 ? paper.timeLimitMinutes : 0;
        boolean timeUnknown = !untimed && (paper.timeUnknown || mins <= 0);
        boolean unknown = paper.totalsUnknown || qCount <= 0 || marks <= 0.0 || timeUnknown;

        List<EveAdminModels.ExamSectionItem> ownSections = new java.util.ArrayList<>();
        for (int i = 0; i < paper.sections.size(); i++) {
            ownSections.add(paper.sections.get(i).toExamSectionItem(i));
        }

        // R3: Never inherit parent bundle syllabus URLs, source URLs, document candidates, OMR extra minutes, or advisory flags.
        // Shared authority website URL may remain a discovery seed only.
        String sylUrl = paper.officialSyllabusUrl;
        String webUrl = !paper.officialWebsiteUrl.isEmpty() ? paper.officialWebsiteUrl : parentResult.officialWebsiteUrl;
        List<String> srcUrls = paper.sourceUrls;

        // Preserve explicit zero extra minutes on the selected paper; never fall back to parent's value.
        boolean hasExplicitExtra = paper.hasExplicitOmrExtraMinutes;
        int extraMin = hasExplicitExtra ? Math.max(0, Math.min(60, paper.omrFifthOptionExtraMinutes)) : 0;
        boolean negUnknown = paper.negativeMarkUnknown || !paper.hasExplicitNegativeMark;

        return new SinglePaperCredentials(
                offName,
                dispName,
                board,
                cat,
                paper.post,
                paper.department,
                paper.level,
                paper.stage,
                paperLabel,
                role,
                paper.subject,
                paper.sectionLabel,
                year,
                qCount,
                marks,
                mins,
                untimed,
                timeUnknown,
                extraMin,
                hasExplicitExtra,
                paper.advisoryFifthOptionSuggested,
                paper.marksPerQuestion,
                negUnknown ? "" : paper.negativeMarkFraction,
                negUnknown,
                ownSections,
                paper.instructions,
                paper.syllabusOutline,
                sylUrl,
                webUrl,
                srcUrls,
                paper.documentCandidates,
                paper.availablePapers,
                paper.availableSubjects,
                paper.syllabusPageRange,
                "unverified",
                paper.captureMethod,
                false,
                unknown);
    }

    /** R2: Case-insensitive Devanagari-aware filter for searchable paper/subject pickers. */
    @NonNull
    public static List<String> filterChoices(@Nullable List<String> choices, @Nullable String query) {
        if (choices == null || choices.isEmpty()) {
            return Collections.emptyList();
        }
        String q = normalizeDevanagariDigits(query != null ? query.trim() : "").toLowerCase(Locale.US);
        List<String> out = new java.util.ArrayList<>();
        for (String item : choices) {
            if (item == null || item.trim().isEmpty()) continue;
            if (q.isEmpty() || normalizeDevanagariDigits(item).toLowerCase(Locale.US).contains(q)) {
                out.add(item);
            }
        }
        return out;
    }

    /** R1: Result of merging deterministic PDF credentials against existing editor values and field owners. */
    public static final class PdfCredentialMergeResult {
        @Nullable public final Integer applyQuestionCount;
        @Nullable public final Double applyTotalMarks;
        @Nullable public final Integer applyTimeLimitMinutes;
        @Nullable public final String applyNegativeMark;
        public final boolean applySections;
        public final List<String> conflicts;
        public final List<String> warnings;
        public final boolean reviewRequired;

        public PdfCredentialMergeResult(
                @Nullable Integer applyQuestionCount,
                @Nullable Double applyTotalMarks,
                @Nullable Integer applyTimeLimitMinutes,
                @Nullable String applyNegativeMark,
                boolean applySections,
                @NonNull List<String> conflicts,
                @NonNull List<String> warnings,
                boolean reviewRequired) {
            this.applyQuestionCount = applyQuestionCount;
            this.applyTotalMarks = applyTotalMarks;
            this.applyTimeLimitMinutes = applyTimeLimitMinutes;
            this.applyNegativeMark = applyNegativeMark;
            this.applySections = applySections;
            this.conflicts = Collections.unmodifiableList(new ArrayList<>(conflicts));
            this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
            this.reviewRequired = reviewRequired;
        }

        public boolean hasAnyAutoUpdate() {
            return applyQuestionCount != null
                    || applyTotalMarks != null
                    || applyTimeLimitMinutes != null
                    || applyNegativeMark != null
                    || applySections;
        }
    }

    /**
     * R4: Shared ownership check protecting BOTH manual admin edits (including intentional clears)
     * AND verified PDF values from being overwritten by late AI suggestions.
     */
    public static boolean isProtectedFromAiOverride(@Nullable Map<String, String> fieldOwners, @NonNull String fieldKey) {
        String owner = ownerOf(fieldOwners, fieldKey);
        return "manual".equals(owner) || "pdf_verified".equals(owner);
    }

    /**
     * EVE-4B Batch 2.0 (R3): Intentional Exam Card tap policy.
     * Primary identity fields ("name", "board") MUST update on explicit card tap even though
     * typing marked "name" as "manual". Independently edited fields (category, minutes, count,
     * totalMarks, neg) remain protected when owner is "manual" or "pdf_verified".
     */
    public static boolean shouldApplyIntentionalCardField(
            @Nullable Map<String, String> fieldOwners,
            @NonNull String fieldKey,
            boolean isPrimaryIdentityField) {
        if (isPrimaryIdentityField) {
            return true;
        }
        return !isProtectedFromAiOverride(fieldOwners, fieldKey);
    }

    /**
     * R0a: Remove only PDF-derived ownership entries ("pdf_verified", "pdf_extracted") when a staged
     * attachment is removed, replaced, revoked, or invalidated by scope change. Manual edits and
     * intentional manual clears ("manual") are always preserved.
     */
    public static void clearPdfFieldOwners(@Nullable Map<String, String> fieldOwners) {
        if (fieldOwners == null || fieldOwners.isEmpty()) {
            return;
        }
        java.util.Iterator<Map.Entry<String, String>> it = fieldOwners.entrySet().iterator();
        while (it.hasNext()) {
            String val = it.next().getValue();
            if ("pdf_verified".equals(val) || "pdf_extracted".equals(val)) {
                it.remove();
            }
        }
    }

    /**
     * R0b: Build a request dedup key using a precomputed SHA-256 hex digest (computed off the UI thread).
     */
    @NonNull
    public static String buildPreFetchedPdfRequestKey(@NonNull String baseKey, @Nullable String precomputedSha256Hex) {
        String hex = precomputedSha256Hex != null ? precomputedSha256Hex.trim().toLowerCase(Locale.US) : "";
        if (hex.isEmpty()) {
            return baseKey + "|unhashed=" + java.util.UUID.randomUUID();
        }
        return baseKey + "|sha=" + hex;
    }

    /**
     * R5: Disambiguate consecutive different selected files when the exam identity and URL are identical/empty.
     * Never falls back to file length alone (equal-size distinct PDFs must never collide).
     */
    @NonNull
    public static String buildPreFetchedPdfRequestKey(@NonNull String baseKey, @Nullable byte[] pdfBytes) {
        if (pdfBytes == null || pdfBytes.length == 0) {
            return baseKey;
        }
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(pdfBytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.US, "%02x", b & 0xff));
            }
            return baseKey + "|sha=" + sb;
        } catch (Throwable ignored) {
            return baseKey + "|unhashed=" + java.util.UUID.randomUUID();
        }
    }

    /**
     * R1/R4: Pure production precedence engine for PDF-extracted written exam credentials.
     * - Order: manual decision > reviewed verified PDF > unverified suggestion.
     * - Manual administrator edits ("manual", including intentional clears) are NEVER overwritten; conflicts are exposed.
     * - Disputed/review_required PDF evidence is NEVER auto-applied even to empty fields.
     */
    @NonNull
    public static PdfCredentialMergeResult resolveExtractedPdfCredentials(
            @NonNull EveAdminModels.ExtractedWrittenCredentials creds,
            boolean isAuthoritativePdf,
            @Nullable Map<String, String> fieldOwners,
            @Nullable String currentCountRaw,
            @Nullable String currentMarksRaw,
            @Nullable String currentMinutesRaw,
            @Nullable String currentNegRaw,
            int currentSectionCount) {
        List<String> conflicts = new ArrayList<>();
        List<String> warnings = new ArrayList<>(creds.warnings);
        boolean canOverrideAuto = isAuthoritativePdf && !creds.reviewRequired;
        boolean canFillEmpty = !creds.reviewRequired;
        boolean reviewRequired = creds.reviewRequired;

        String countOwner = ownerOf(fieldOwners, "count");
        String marksOwner = ownerOf(fieldOwners, "totalMarks");
        String minsOwner = ownerOf(fieldOwners, "minutes");
        String negOwner = ownerOf(fieldOwners, "neg");
        String sectionsOwner = ownerOf(fieldOwners, "sections");

        Integer applyQs = null;
        if (creds.questionCount > 0) {
            String cur = currentCountRaw != null ? currentCountRaw.trim() : "";
            String next = String.valueOf(creds.questionCount);
            if ("manual".equals(countOwner)) {
                if (!cur.equals(next)) {
                    conflicts.add("Questions: keeping your manual value " + (cur.isEmpty() ? "(cleared)" : cur) + " (PDF says " + next + ")");
                    reviewRequired = true;
                }
            } else if ((cur.isEmpty() && canFillEmpty) || (canOverrideAuto && !cur.equals(next))) {
                if (!cur.isEmpty() && !cur.equals(next)) {
                    conflicts.add("Questions: updated AI value " + cur + " \u2192 verified PDF " + next);
                }
                applyQs = creds.questionCount;
            } else if (!cur.equals(next)) {
                conflicts.add("Questions: current " + (cur.isEmpty() ? "(empty)" : cur) + " vs PDF " + next + " (review required)");
                reviewRequired = true;
            }
        }

        Double applyMarks = null;
        if (creds.writtenMarks > 0.0) {
            String cur = currentMarksRaw != null ? currentMarksRaw.trim() : "";
            String next = EveAdminModels.MarkingRules.formatCompactNumber(creds.writtenMarks);
            boolean differs = !cur.isEmpty() && !numbersEqualSafe(cur, creds.writtenMarks);
            if ("manual".equals(marksOwner)) {
                if (cur.isEmpty() || differs) {
                    conflicts.add("Written Marks: keeping your manual value " + (cur.isEmpty() ? "(cleared)" : cur) + " (PDF says " + next + ")");
                    reviewRequired = true;
                }
            } else if ((cur.isEmpty() && canFillEmpty) || (canOverrideAuto && differs)) {
                if (differs) {
                    conflicts.add("Written Marks: updated AI value " + cur + " \u2192 verified PDF " + next);
                }
                applyMarks = creds.writtenMarks;
            } else if (cur.isEmpty() || differs) {
                conflicts.add("Written Marks: current " + (cur.isEmpty() ? "(empty)" : cur) + " vs PDF " + next + " (review required)");
                reviewRequired = true;
            }
        }

        Integer applyMins = null;
        if (creds.timeLimitMinutes > 0 && creds.timeLimitMinutes <= MAX_MINUTES) {
            String cur = currentMinutesRaw != null ? currentMinutesRaw.trim() : "";
            String next = String.valueOf(creds.timeLimitMinutes);
            if ("manual".equals(minsOwner)) {
                if (!cur.equals(next)) {
                    conflicts.add("Duration: keeping your manual value " + (cur.isEmpty() ? "(cleared)" : (cur + "m")) + " (PDF says " + next + "m)");
                    reviewRequired = true;
                }
            } else if ((cur.isEmpty() && canFillEmpty) || (canOverrideAuto && !cur.equals(next))) {
                if (!cur.isEmpty() && !cur.equals(next)) {
                    conflicts.add("Duration: updated AI value " + cur + "m \u2192 verified PDF " + next + "m");
                }
                applyMins = creds.timeLimitMinutes;
            } else if (!cur.equals(next)) {
                conflicts.add("Duration: current " + (cur.isEmpty() ? "(empty)" : (cur + "m")) + " vs PDF " + next + "m (review required)");
                reviewRequired = true;
            }
        }

        String applyNeg = null;
        if (creds.hasNegativeMark) {
            String cur = currentNegRaw != null ? currentNegRaw.trim() : "";
            String next = creds.negativeMarkFraction;
            boolean differs = !cur.isEmpty() && !cur.equals(next);
            if ("manual".equals(negOwner)) {
                if (cur.isEmpty() || differs) {
                    conflicts.add("Negative Marking: keeping your manual value " + (cur.isEmpty() ? "(cleared)" : cur) + " (PDF says " + next + ")");
                    reviewRequired = true;
                }
            } else if ((cur.isEmpty() && canFillEmpty) || (canOverrideAuto && differs)) {
                if (differs) {
                    conflicts.add("Negative Marking: updated AI value " + cur + " \u2192 verified PDF " + next);
                }
                applyNeg = next;
            } else if (cur.isEmpty() || differs) {
                conflicts.add("Negative Marking: current " + (cur.isEmpty() ? "(empty)" : cur) + " vs PDF " + next + " (review required)");
                reviewRequired = true;
            }
        }

        boolean applySections = !creds.sections.isEmpty()
                && !"manual".equals(sectionsOwner)
                && !creds.reviewRequired
                && (currentSectionCount == 0 || canOverrideAuto);
        if (!creds.sections.isEmpty() && "manual".equals(sectionsOwner)) {
            conflicts.add("Sections: keeping your manual sections (PDF extracted " + creds.sections.size() + " section(s))");
            reviewRequired = true;
        }

        return new PdfCredentialMergeResult(
                applyQs, applyMarks, applyMins, applyNeg, applySections, conflicts, warnings, reviewRequired);
    }

    private static String ownerOf(@Nullable Map<String, String> owners, @NonNull String key) {
        if (owners == null) return "none";
        String v = owners.get(key);
        return v != null ? v.trim() : "none";
    }

    private static boolean numbersEqualSafe(@NonNull String raw, double target) {
        try {
            double parsed = Double.parseDouble(raw);
            return Math.abs(parsed - target) < 0.001;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    /** R2: Match a restored draft attachment strictly against current owner and identity scope. */
    public static boolean isDraftAttachmentCompatible(
            @Nullable String currentOwnerUid,
            @Nullable String draftOwnerUid,
            @Nullable String currentIdentityKey,
            @Nullable String draftIdentityKey,
            boolean draftRevoked) {
        if (draftRevoked) return false;
        String curOwner = currentOwnerUid != null ? currentOwnerUid.trim() : "";
        String drOwner = draftOwnerUid != null ? draftOwnerUid.trim() : "";
        if (!drOwner.isEmpty() && !curOwner.equals(drOwner)) return false;
        String curKey = currentIdentityKey != null ? currentIdentityKey.trim() : "";
        String drKey = draftIdentityKey != null ? draftIdentityKey.trim() : "";
        if (curKey.isEmpty() || drKey.isEmpty()) return false;
        return curKey.equals(drKey);
    }

    private static int[] reduceLongFraction(long num, long den) {
        if (num <= 0 || den <= 0) {
            return new int[] { 1, 1 };
        }
        long a = num;
        long b = den;
        while (b != 0) {
            long t = a % b;
            a = b;
            b = t;
        }
        long g = a <= 0 ? 1 : a;
        return new int[] { (int) (num / g), (int) (den / g) };
    }
}
