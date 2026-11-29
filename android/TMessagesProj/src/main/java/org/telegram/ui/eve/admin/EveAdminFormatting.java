package org.telegram.ui.eve.admin;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Date and action-title formatting helpers for EVE Admin Control Center screens.
 */
public final class EveAdminFormatting {

    private EveAdminFormatting() {
    }

    public static String formatDateTime(long epochMs) {
        if (epochMs <= 0L) {
            return "Never";
        }
        return new SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.US).format(new Date(epochMs));
    }

    public static String formatDate(long epochMs) {
        if (epochMs <= 0L) {
            return "-";
        }
        return new SimpleDateFormat("dd MMM yyyy", Locale.US).format(new Date(epochMs));
    }

    public static String formatActionTitle(String rawType) {
        if (rawType == null || rawType.trim().isEmpty()) {
            return "Admin Action";
        }
        String[] parts = rawType.trim().toLowerCase(Locale.US).split("_+");
        StringBuilder out = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            if (out.length() > 0) out.append(' ');
            out.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1));
        }
        return out.length() > 0 ? out.toString() : "Admin Action";
    }
}
