package org.telegram.ui.eve.exams;

import android.content.Context;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.FileLog;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.PremiumPreviewFragment;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.admin.EveAdminUiChrome;
import org.telegram.ui.eve.auth.EveTelegramSessionManager;

import java.util.List;
import java.util.Locale;

/**
 * Strict allowlisted action validator, deep-link router, and countdown formatter
 * shared by Banner Admin previews and Student banner surfaces.
 */
public final class EveBannerActionRouter {

    private EveBannerActionRouter() {
    }

    public static boolean isValidHttpsOrEmpty(@Nullable String raw) {
        String s = raw != null ? raw.trim() : "";
        if (s.isEmpty()) return true;
        if (s.length() > 2048 || !s.toLowerCase(Locale.US).startsWith("https://")) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch <= 0x20 || ch == 0x7F) {
                return false;
            }
        }
        String rest = s.substring(8);
        int slash = rest.indexOf('/');
        String host = slash >= 0 ? rest.substring(0, slash) : rest;
        return !host.isEmpty() && !host.contains("@") && host.contains(".");
    }

    public static boolean isValidAction(@Nullable String actionType, @Nullable String actionTarget) {
        String type = actionType != null ? actionType.trim().toLowerCase(Locale.US) : EveAdminModels.BannerItem.ACTION_NONE;
        String target = actionTarget != null ? actionTarget.trim() : "";
        switch (type) {
            case EveAdminModels.BannerItem.ACTION_NONE:
            case EveAdminModels.BannerItem.ACTION_PREMIUM:
            case EveAdminModels.BannerItem.ACTION_ANNOUNCEMENTS:
                return target.isEmpty() || !looksLikeUriScheme(target);
            case EveAdminModels.BannerItem.ACTION_URL:
                return !target.isEmpty() && isValidHttpsOrEmpty(target);
            case EveAdminModels.BannerItem.ACTION_EXAM:
                if (target.isEmpty() || target.length() > 128) return false;
                for (int i = 0; i < target.length(); i++) {
                    if (Character.isWhitespace(target.charAt(i))) return false;
                }
                return true;
            default:
                return false;
        }
    }

    private static boolean looksLikeUriScheme(@NonNull String s) {
        int colon = s.indexOf(':');
        if (colon <= 0) return false;
        for (int i = 0; i < colon; i++) {
            char c = s.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '+' && c != '.' && c != '-') {
                return false;
            }
        }
        return true;
    }

    public static boolean openBannerAction(
            @Nullable BaseFragment host,
            @Nullable Context context,
            @NonNull EveAdminModels.BannerItem banner) {
        if (!banner.hasAction()) {
            return false;
        }
        BaseFragment resolvedHost = host != null ? host : LaunchActivity.getSafeLastFragment();
        Context ctx = context != null ? context : (resolvedHost != null ? resolvedHost.getParentActivity() : null);
        switch (banner.actionType) {
            case EveAdminModels.BannerItem.ACTION_URL: {
                if (ctx == null || !isValidHttpsOrEmpty(banner.actionTarget) || banner.actionTarget.isEmpty()) {
                    return false;
                }
                try {
                    Browser.openUrl(ctx, banner.actionTarget);
                    return true;
                } catch (Throwable t) {
                    FileLog.e("EveBannerActionRouter: Browser.openUrl failed", t);
                    return false;
                }
            }
            case EveAdminModels.BannerItem.ACTION_EXAM: {
                if (resolvedHost == null || TextUtils.isEmpty(banner.actionTarget)) {
                    return false;
                }
                EveExamRepository repo = EveExamRepository.getInstance();
                EveExamModels.ExamSummary target = findExamById(repo, banner.actionTarget);
                if (target == null) {
                    return false;
                }
                List<EveExamModels.ExamSummary> subs = repo.getSubExamsForParent(target.id);
                if (subs != null && !subs.isEmpty()) {
                    EveAdminUiChrome.safePresentFragment(resolvedHost, new EveSubExamsFragment(target));
                } else {
                    EveAdminUiChrome.safePresentFragment(resolvedHost, new EveExamTestsFragment(target));
                }
                return true;
            }
            case EveAdminModels.BannerItem.ACTION_PREMIUM: {
                if (resolvedHost == null) return false;
                EveAdminUiChrome.safePresentFragment(resolvedHost, new org.telegram.ui.eve.premium.EveMyPremiumFragment());
                return true;
            }
            case EveAdminModels.BannerItem.ACTION_ANNOUNCEMENTS: {
                if (resolvedHost == null) return false;
                EveTelegramSessionManager.getInstance().openAnnouncementsDestination(resolvedHost);
                return true;
            }
            default:
                return false;
        }
    }

    @Nullable
    private static EveExamModels.ExamSummary findExamById(@NonNull EveExamRepository repo, @NonNull String examId) {
        String cleanId = examId.trim();
        EveExamModels.ExamCatalogResult catalog = repo.getCurrentResult();
        if (catalog != null && catalog.exams != null) {
            for (EveExamModels.ExamSummary e : catalog.exams) {
                if (e != null && cleanId.equals(e.id)) {
                    return e;
                }
                if (e != null) {
                    List<EveExamModels.ExamSummary> subs = repo.getSubExamsForParent(e.id);
                    if (subs != null) {
                        for (EveExamModels.ExamSummary sub : subs) {
                            if (sub != null && cleanId.equals(sub.id)) {
                                return sub;
                            }
                        }
                    }
                }
            }
        }
        return null;
    }

    @NonNull
    public static String formatCountdownText(
            long targetAtMs,
            long nowMs,
            @Nullable String expiredMode,
            @Nullable String expiredText) {
        if (targetAtMs <= 0L) {
            return "";
        }
        long diffMs = targetAtMs - nowMs;
        if (diffMs <= 0L) {
            String mode = expiredMode != null ? expiredMode.trim().toLowerCase(Locale.US) : "hide";
            if ("custom_text".equals(mode) && expiredText != null && !expiredText.trim().isEmpty()) {
                return expiredText.trim();
            }
            if ("show_zero".equals(mode)) {
                return "00:00:00";
            }
            return "";
        }
        long totalSec = diffMs / 1000L;
        long days = totalSec / 86400L;
        long hours = (totalSec % 86400L) / 3600L;
        long mins = (totalSec % 3600L) / 60L;
        long secs = totalSec % 60L;
        if (days > 0L) {
            return String.format(Locale.US, "%dd %02d:%02d:%02d", days, hours, mins, secs);
        }
        return String.format(Locale.US, "%02d:%02d:%02d", hours, mins, secs);
    }
}
