/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui.eve.admin;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Curated HTTPS registry of major Indian & Rajasthan official exam boards
 * for 1-tap launching inside {@link EveOfficialPortalWebViewSheet}.
 * Pure Java 8 with zero Android runtime dependency so unit tests run directly on JVM.
 */
public final class EveOfficialBoardRegistry {

    public static final class BoardEntry {
        @NonNull public final String id;
        @NonNull public final String displayName;
        @NonNull public final String officialUrl;
        @NonNull public final List<String> keywords;

        public BoardEntry(
                @NonNull String id,
                @NonNull String displayName,
                @NonNull String officialUrl,
                @NonNull List<String> keywords) {
            this.id = id;
            this.displayName = displayName;
            this.officialUrl = officialUrl;
            this.keywords = Collections.unmodifiableList(new ArrayList<>(keywords));
        }
    }

    private static final List<BoardEntry> BOARDS = Collections.unmodifiableList(Arrays.asList(
            new BoardEntry(
                    "rajasthan_police",
                    "Rajasthan Police",
                    "https://police.rajasthan.gov.in/",
                    Arrays.asList(
                            "rajasthan police",
                            "raj police",
                            "rajasthan police constable",
                            "rajasthan police si",
                            "rprpb",
                            "police constable",
                            "राजस्थान पुलिस",
                            "पुलिस कांस्टेबल")),
            new BoardEntry(
                    "rpsc",
                    "RPSC Rajasthan",
                    "https://rpsc.rajasthan.gov.in/viewcommon?Slice=SL",
                    Arrays.asList(
                            "rpsc",
                            "rajasthan public service commission",
                            "ras",
                            "rpsc ras",
                            "rpsc 1st grade",
                            "rpsc 2nd grade",
                            "1st grade",
                            "2nd grade",
                            "school lecturer",
                            "senior teacher",
                            "आरपीएससी",
                            "राजस्थान लोक सेवा आयोग")),
            new BoardEntry(
                    "rssb",
                    "RSSB / RSMSSB Rajasthan",
                    "https://rssb.rajasthan.gov.in/",
                    Arrays.asList(
                            "rssb",
                            "rsmssb",
                            "rajasthan staff selection board",
                            "rajasthan subordinate",
                            "patwari",
                            "rajasthan cet",
                            "cet graduation",
                            "cet senior secondary",
                            "rajasthan ldc",
                            "ldc",
                            "vdo",
                            "gram vikas adhikari",
                            "कर्मचारी चयन बोर्ड",
                            "पटवारी")),
            new BoardEntry(
                    "ssc",
                    "SSC (Staff Selection Commission)",
                    "https://ssc.gov.in/",
                    Arrays.asList(
                            "ssc",
                            "staff selection commission",
                            "ssc cgl",
                            "ssc chsl",
                            "ssc gd",
                            "ssc mts",
                            "ssc cpo",
                            "ssc je",
                            "ssc stenographer",
                            "कर्मचारी चयन आयोग")),
            new BoardEntry(
                    "upsc",
                    "UPSC",
                    "https://upsc.gov.in/",
                    Arrays.asList(
                            "upsc",
                            "union public service commission",
                            "upsc cse",
                            "upsc cds",
                            "upsc nda",
                            "civil services",
                            "ias",
                            "ips",
                            "cds",
                            "nda",
                            "capf",
                            "संघ लोक सेवा आयोग")),
            new BoardEntry(
                    "nta",
                    "NTA (National Testing Agency)",
                    "https://nta.ac.in/",
                    Arrays.asList(
                            "nta",
                            "national testing agency",
                            "jee",
                            "jee main",
                            "neet",
                            "neet ug",
                            "cuet",
                            "ugc net",
                            "राष्ट्रीय परीक्षा एजेंसी")),
            new BoardEntry(
                    "rrb",
                    "RRB Railways",
                    "https://www.rrbcdg.gov.in/",
                    Arrays.asList(
                            "rrb",
                            "railway recruitment board",
                            "railways",
                            "railway",
                            "rrb ntpc",
                            "rrb alp",
                            "rrb group d",
                            "rrb je",
                            "रेलवे",
                            "रेलवे भर्ती बोर्ड")),
            new BoardEntry(
                    "ibps",
                    "IBPS",
                    "https://www.ibps.in/",
                    Arrays.asList(
                            "ibps",
                            "institute of banking personnel selection",
                            "ibps po",
                            "ibps clerk",
                            "ibps so",
                            "ibps rrb")),
            new BoardEntry(
                    "sbi",
                    "SBI Careers",
                    "https://sbi.bank.in/web/careers",
                    Arrays.asList(
                            "sbi",
                            "state bank of india",
                            "sbi po",
                            "sbi clerk",
                            "sbi so",
                            "भारतीय स्टेट बैंक")),
            new BoardEntry(
                    "rbse_reet",
                    "REET / RBSE Rajasthan",
                    "https://rajeduboard.rajasthan.gov.in/",
                    Arrays.asList(
                            "reet",
                            "rbse",
                            "bser",
                            "board of secondary education rajasthan",
                            "rtet",
                            "रीट",
                            "माध्यमिक शिक्षा बोर्ड"))
    ));

    private EveOfficialBoardRegistry() {
    }

    @NonNull
    public static List<BoardEntry> getAllBoards() {
        return BOARDS;
    }

    @Nullable
    public static BoardEntry findBoard(@Nullable String examName, @Nullable String boardName) {
        String normBoard = padTokens(normalizeText(boardName));
        String normExam = padTokens(normalizeText(examName));
        if (normBoard.isEmpty() && normExam.isEmpty()) {
            return null;
        }
        BoardEntry best = null;
        int bestScore = 0;
        for (BoardEntry entry : BOARDS) {
            int entryScore = 0;
            for (String kw : entry.keywords) {
                String normKw = normalizeText(kw);
                if (normKw.isEmpty()) {
                    continue;
                }
                String paddedKw = " " + normKw + " ";
                if (!normBoard.isEmpty() && normBoard.contains(paddedKw)) {
                    int score = 1000 + normKw.length();
                    if (score > entryScore) {
                        entryScore = score;
                    }
                } else if (!normExam.isEmpty() && normExam.contains(paddedKw)) {
                    int score = 100 + normKw.length();
                    if (score > entryScore) {
                        entryScore = score;
                    }
                }
            }
            if (entryScore > bestScore) {
                bestScore = entryScore;
                best = entry;
            }
        }
        return best;
    }

    @NonNull
    public static String resolveUrl(@Nullable String examName, @Nullable String boardName) {
        BoardEntry entry = findBoard(examName, boardName);
        return entry != null ? entry.officialUrl : "";
    }

    @NonNull
    public static String resolveUrlOrFallback(
            @Nullable String preferredUrl,
            @Nullable String examName,
            @Nullable String boardName) {
        if (isHttpsUrl(preferredUrl)) {
            String trimmed = preferredUrl.trim();
            if (!isPdfUrl(trimmed)) {
                return trimmed;
            }
            String curated = resolveUrl(examName, boardName);
            if (!curated.isEmpty()) {
                return curated;
            }
            return extractHttpsOriginRoot(trimmed);
        }
        return resolveUrl(examName, boardName);
    }

    public static boolean isPdfUrl(@Nullable String rawUrl) {
        if (rawUrl == null) {
            return false;
        }
        String trimmed = rawUrl.trim();
        int hashIdx = trimmed.indexOf('#');
        if (hashIdx >= 0) {
            trimmed = trimmed.substring(0, hashIdx);
        }
        int queryIdx = trimmed.indexOf('?');
        if (queryIdx >= 0) {
            trimmed = trimmed.substring(0, queryIdx);
        }
        return trimmed.toLowerCase(Locale.US).endsWith(".pdf");
    }

    @NonNull
    static String extractHttpsOriginRoot(@NonNull String rawUrl) {
        String trimmed = rawUrl.trim();
        if (!isHttpsUrl(trimmed)) {
            return "";
        }
        String rest = trimmed.substring(8);
        int slash = rest.indexOf('/');
        int q = rest.indexOf('?');
        int h = rest.indexOf('#');
        int end = rest.length();
        if (slash >= 0 && slash < end) end = slash;
        if (q >= 0 && q < end) end = q;
        if (h >= 0 && h < end) end = h;
        String host = rest.substring(0, end).trim();
        return host.isEmpty() ? "" : ("https://" + host + "/");
    }

    public static boolean isHttpsUrl(@Nullable String rawUrl) {
        if (rawUrl == null) {
            return false;
        }
        String trimmed = rawUrl.trim();
        if (trimmed.length() <= 8) {
            return false;
        }
        String lower = trimmed.toLowerCase(Locale.US);
        if (!lower.startsWith("https://")) {
            return false;
        }
        String rest = trimmed.substring(8);
        int slash = rest.indexOf('/');
        String host = slash >= 0 ? rest.substring(0, slash) : rest;
        return !host.trim().isEmpty() && host.contains(".");
    }

    @NonNull
    static String normalizeText(@Nullable String raw) {
        if (raw == null) {
            return "";
        }
        String nfc = Normalizer.normalize(raw, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
        String cleaned = nfc.replaceAll("[^\\p{L}\\p{M}\\p{N}]+", " ").replaceAll("\\s+", " ").trim();
        return cleaned;
    }

    @NonNull
    private static String padTokens(@NonNull String normalized) {
        if (normalized.isEmpty()) {
            return "";
        }
        return " " + normalized + " ";
    }
}
