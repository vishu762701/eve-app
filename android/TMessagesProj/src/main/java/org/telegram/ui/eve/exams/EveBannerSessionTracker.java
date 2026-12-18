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
        target.getOrCreateBannerInstallationId();
        if (banner.maxImpressionsPerDevice > 0) {
            target.recordBannerImpressionLocal(
                    banner.id,
                    banner.capVersion,
                    banner.frequencyWindow,
                    authoritativeNowMs);
        }
    }
}
