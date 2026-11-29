package org.telegram.ui.eve.exams;

import androidx.annotation.Nullable;

import org.telegram.ui.ActionBar.Theme;

/**
 * Shared Telegram theme color helpers used by {@link EveAnnouncementsFragment}.
 */
public final class EveExamChannelUi {

    private EveExamChannelUi() {
    }

    public static boolean isDarkThemeSafe() {
        try {
            return Theme.isCurrentThemeDark();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static int resolveColor(int key, @Nullable Theme.ResourcesProvider rp, int fallback) {
        try {
            int color = Theme.getColor(key, rp);
            return color != 0 ? color : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    public static int resolveBubbleColor(@Nullable Theme.ResourcesProvider rp) {
        boolean dark = isDarkThemeSafe();
        int fallback = dark ? 0xFF1E2C3A : 0xFFFFFFFF;
        int chatIn = resolveColor(Theme.key_chat_inBubble, rp, 0);
        if (chatIn != 0) {
            return chatIn;
        }
        return resolveColor(Theme.key_windowBackgroundWhite, rp, fallback);
    }

    public static int resolveServicePillColor(@Nullable Theme.ResourcesProvider rp) {
        boolean dark = isDarkThemeSafe();
        int fallback = dark ? 0x7A22303C : 0x6B4B6478;
        int c = resolveColor(Theme.key_chat_serviceBackground, rp, 0);
        if (c != 0) {
            return c;
        }
        return fallback;
    }

    public static int resolveServiceTextColor(@Nullable Theme.ResourcesProvider rp) {
        int c = resolveColor(Theme.key_chat_serviceText, rp, 0);
        return c != 0 ? c : 0xFFFFFFFF;
    }
}
