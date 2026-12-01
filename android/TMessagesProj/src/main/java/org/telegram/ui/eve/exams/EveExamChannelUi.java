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
            if (!dark) {
                int pageBg = resolveColor(Theme.key_windowBackgroundWhite, rp, 0xFFFFFFFF);
                if (chatIn == pageBg) {
                    return 0xFFF7F9FC;
                }
            }
            return chatIn;
        }
        return fallback;
    }

    public static int resolveBubbleBorderColor(@Nullable Theme.ResourcesProvider rp) {
        return isDarkThemeSafe() ? 0x22FFFFFF : 0x18000000;
    }

    public static int resolveGlassPillColor(@Nullable Theme.ResourcesProvider rp) {
        boolean dark = isDarkThemeSafe();
        int panelBg = resolveColor(Theme.key_chat_messagePanelBackground, rp, 0);
        if (panelBg != 0) {
            return panelBg;
        }
        return dark ? 0xFF1E2A38 : 0xFFFFFFFF;
    }

    public static int resolveGlassPillBorderColor(@Nullable Theme.ResourcesProvider rp) {
        return isDarkThemeSafe() ? 0x1FFFFFFF : 0x14000000;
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
