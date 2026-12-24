package org.telegram.ui.eve.exams;

import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.storage.EveStorage;

import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Session-batched banner impression & click tracker + offline per-device frequency cap helper.
 * Records at most 1 impression (after >= 50% visibility for >= 1s) and 1 click per banner per session,
 * flushing once per session with an idempotent {@code batchId}.
 */
public final class EveBannerSessionTracker {

    public static final long IMPRESSION_DWELL_MS = 1000L;
    public static final float MIN_VISIBLE_RATIO = 0.50f;
    public static final String BDAY_GUARD_KEY_PREFIX = "bday_wish_";

    private static volatile EveBannerSessionTracker instance;

    private final Object lock = new Object();
    private String sessionBatchId = UUID.randomUUID().toString();
    private final Set<String> recordedImpressions = new HashSet<>();
    private final Set<String> recordedClicks = new HashSet<>();
    private final Map<String, int[]> pendingCounts = new HashMap<>(); // [impressions, clicks]
    private boolean sessionFlushed = false;

    private EveBannerSessionTracker() {
    }

    public static EveBannerSessionTracker getInstance() {
        EveBannerSessionTracker local = instance;
        if (local == null) {
            synchronized (EveBannerSessionTracker.class) {
                local = instance;
                if (local == null) {
                    local = new EveBannerSessionTracker();
                    instance = local;
                }
            }
        }
        return local;
    }

    public static EveBannerSessionTracker createIsolatedForTest() {
        return new EveBannerSessionTracker();
    }

    @NonNull
    public String getSessionBatchId() {
        synchronized (lock) {
            return sessionBatchId;
        }
    }

    public boolean recordImpressionIfEligible(@Nullable String bannerId) {
        if (TextUtils.isEmpty(bannerId)) return false;
        String clean = bannerId.trim();
        synchronized (lock) {
            if (!recordedImpressions.add(clean)) {
                return false;
            }
            int[] counts = pendingCounts.get(clean);
            if (counts == null) {
                counts = new int[2];
                pendingCounts.put(clean, counts);
            }
            counts[0] = Math.min(1, counts[0] + 1);
            return true;
        }
    }

    public boolean recordClickIfEligible(@Nullable String bannerId) {
        if (TextUtils.isEmpty(bannerId)) return false;
        String clean = bannerId.trim();
        synchronized (lock) {
            if (!recordedClicks.add(clean)) {
                return false;
            }
            int[] counts = pendingCounts.get(clean);
            if (counts == null) {
                counts = new int[2];
                pendingCounts.put(clean, counts);
            }
            counts[1] = Math.min(1, counts[1] + 1);
            return true;
        }
    }

    @NonNull
    public JSONArray buildPendingEventsJson() {
        JSONArray arr = new JSONArray();
        synchronized (lock) {
            for (Map.Entry<String, int[]> entry : pendingCounts.entrySet()) {
                int imp = entry.getValue()[0];
                int clk = entry.getValue()[1];
                if (imp <= 0 && clk <= 0) continue;
                try {
                    JSONObject obj = new JSONObject();
                    obj.put("bannerId", entry.getKey());
                    obj.put("impressions", imp);
                    obj.put("clicks", clk);
                    arr.put(obj);
                } catch (JSONException ignored) {
                }
            }
        }
        return arr;
    }

    public void flushSessionIfNeeded() {
        final String batchId;
        final JSONArray events;
        synchronized (lock) {
            if (sessionFlushed || pendingCounts.isEmpty()) {
                return;
            }
            events = buildPendingEventsJson();
            if (events.length() == 0) {
                return;
            }
            batchId = sessionBatchId;
            sessionFlushed = true;
            pendingCounts.clear();
        }
        EveExamRepository.getInstance().trackBannerSessionBatch(batchId, events, (ok, err) -> {
            if (ok == null || !ok) {
                // Allow retry with the exact same idempotent batchId if network failed
                synchronized (lock) {
                    sessionFlushed = false;
                    for (int i = 0; i < events.length(); i++) {
                        JSONObject o = events.optJSONObject(i);
                        if (o == null) continue;
                        String id = o.optString("bannerId", "");
                        if (id.isEmpty()) continue;
                        int[] cur = pendingCounts.get(id);
                        if (cur == null) cur = new int[2];
                        cur[0] = Math.min(1, cur[0] + o.optInt("impressions", 0));
                        cur[1] = Math.min(1, cur[1] + o.optInt("clicks", 0));
                        pendingCounts.put(id, cur);
                    }
                }
            }
        });
    }

    public void resetForNewSession() {
        synchronized (lock) {
            sessionBatchId = UUID.randomUUID().toString();
            recordedImpressions.clear();
            recordedClicks.clear();
            pendingCounts.clear();
            sessionFlushed = false;
        }
    }

    public static boolean isBannerEligibleForDevice(
            @Nullable EveAdminModels.BannerItem banner,
            long authoritativeNowMs) {
        return isBannerEligibleForDevice(banner, authoritativeNowMs, EveStorage.getInstance(UserConfig.selectedAccount));
    }

    public static boolean isBannerEligibleForDevice(
            @Nullable EveAdminModels.BannerItem banner,
            long authoritativeNowMs,
            @Nullable EveStorage storage) {
        if (banner == null || !banner.isEligibleNow(authoritativeNowMs)) {
            return false;
        }
        if (banner.maxImpressionsPerDevice > 0 && storage != null) {
            return !storage.isBannerFrequencyCapped(
                    banner.id,
                    banner.capVersion,
                    banner.maxImpressionsPerDevice,
                    banner.frequencyWindow,
                    authoritativeNowMs);
        }
        return true;
    }

    public static void markDeviceBannerShown(
            @Nullable EveAdminModels.BannerItem banner,
            long authoritativeNowMs,
            @Nullable EveStorage storage) {
        if (banner == null) return;
        EveStorage target = storage != null ? storage : EveStorage.getInstance(UserConfig.selectedAccount);
        if (banner.isBirthdayWish()) {
            markBirthdayWishShown(banner, authoritativeNowMs, target);
            return;
        }
        target.getOrCreateBannerInstallationId();
        if (banner.maxImpressionsPerDevice > 0) {
            target.recordBannerImpressionLocal(
                    banner.id,
                    banner.capVersion,
                    banner.frequencyWindow,
                    authoritativeNowMs);
        }
    }

    /**
     * Parses a stored Date of Birth string into {@code { month (1..12), day (1..31) }}.
     * Supports {@code YYYY-MM-DD}, {@code YYYY/MM/DD}, {@code DD-MM-YYYY}, {@code DD/MM/YYYY},
     * {@code MM-DD}, {@code MM/DD}, and ISO date-time prefixes.
     */
    @Nullable
    public static int[] parseDobMonthDay(@Nullable String dobRaw) {
        if (dobRaw == null) return null;
        String clean = dobRaw.trim();
        if (clean.isEmpty()) return null;
        int tIdx = clean.indexOf('T');
        if (tIdx > 0) {
            clean = clean.substring(0, tIdx).trim();
        }
        int spIdx = clean.indexOf(' ');
        if (spIdx > 0) {
            clean = clean.substring(0, spIdx).trim();
        }
        String[] parts = clean.split("[-/\\.]");
        try {
            int month;
            int day;
            if (parts.length == 3) {
                int p0 = Integer.parseInt(parts[0].trim());
                int p1 = Integer.parseInt(parts[1].trim());
                int p2 = Integer.parseInt(parts[2].trim());
                if (parts[0].trim().length() == 4) {
                    // YYYY-MM-DD
                    month = p1;
                    day = p2;
                } else if (parts[2].trim().length() == 4) {
                    // DD-MM-YYYY (India standard)
                    day = p0;
                    month = p1;
                } else {
                    return null;
                }
            } else if (parts.length == 2) {
                month = Integer.parseInt(parts[0].trim());
                day = Integer.parseInt(parts[1].trim());
            } else {
                return null;
            }
            if (month < 1 || month > 12 || day < 1 || day > 31) {
                return null;
            }
            return new int[] { month, day };
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static int getLocalYear(long nowMs) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(nowMs);
        return cal.get(Calendar.YEAR);
    }

    private static boolean isLeapYear(int year) {
        return (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0);
    }

    public static boolean isDobBirthdayOn(@Nullable String dobRaw, long nowMs) {
        int[] md = parseDobMonthDay(dobRaw);
        if (md == null) return false;
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(nowMs);
        int year = cal.get(Calendar.YEAR);
        int month = cal.get(Calendar.MONTH) + 1;
        int day = cal.get(Calendar.DAY_OF_MONTH);
        if (md[0] == month && md[1] == day) {
            return true;
        }
        // Celebrate Feb 29 birthdays on Feb 28 in non-leap years.
        return md[0] == 2 && md[1] == 29 && !isLeapYear(year) && month == 2 && day == 28;
    }

    @NonNull
    public static String buildBirthdayGuardKey(@Nullable String bannerId, int year) {
        String cleanId = bannerId != null ? bannerId.trim() : "";
        return BDAY_GUARD_KEY_PREFIX + cleanId + "_" + year;
    }

    public static boolean isBirthdayWishEligibleForDevice(
            @Nullable EveAdminModels.BannerItem banner,
            @Nullable String dobRaw,
            long nowMs,
            @Nullable EveStorage storage) {
        if (banner == null || !banner.isBirthdayWish() || !banner.isEligibleNow(nowMs)) {
            return false;
        }
        if (!isDobBirthdayOn(dobRaw, nowMs)) {
            return false;
        }
        if (storage != null) {
            String key = buildBirthdayGuardKey(banner.id, getLocalYear(nowMs));
            if (!TextUtils.isEmpty(storage.loadKvCache(key))) {
                return false;
            }
        }
        return true;
    }

    public static void markBirthdayWishShown(
            @Nullable EveAdminModels.BannerItem banner,
            long nowMs,
            @Nullable EveStorage storage) {
        if (banner == null) return;
        EveStorage target = storage != null ? storage : EveStorage.getInstance(UserConfig.selectedAccount);
        String key = buildBirthdayGuardKey(banner.id, getLocalYear(nowMs));
        target.saveKvCache(key, "1", true);
    }

    @NonNull
    public static String formatPersonalizedWishText(@Nullable String template, @Nullable String displayName) {
        if (TextUtils.isEmpty(template)) {
            return "";
        }
        String firstName = "";
        if (!TextUtils.isEmpty(displayName)) {
            String trimmed = displayName.trim();
            if (!trimmed.isEmpty()) {
                int sp = trimmed.indexOf(' ');
                firstName = sp > 0 ? trimmed.substring(0, sp).trim() : trimmed;
            }
        }
        if (!firstName.isEmpty()) {
            return template.replaceAll("(?i)\\{name\\}", java.util.regex.Matcher.quoteReplacement(firstName)).trim();
        }
        // Gracefully collapse awkward punctuation/spaces when student name is empty
        String out = template
                .replaceAll("(?i),\\s*\\{name\\}", "")
                .replaceAll("(?i)\\{name\\}\\s*,\\s*", "")
                .replaceAll("(?i)\\s+\\{name\\}", "")
                .replaceAll("(?i)\\{name\\}\\s+", "")
                .replaceAll("(?i)\\{name\\}", "")
                .replaceAll("\\s{2,}", " ")
                .trim();
        if (out.endsWith(",")) {
            out = out.substring(0, out.length() - 1).trim();
        }
        return out;
    }
}
