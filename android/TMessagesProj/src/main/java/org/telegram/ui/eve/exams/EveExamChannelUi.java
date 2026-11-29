package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.LocaleController;
import org.telegram.ui.ActionBar.MessageDrawable;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.eve.admin.EveAdminUiChrome;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveUserProfile;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Shared Telegram Channel/Group chat UI components for {@link EveSubExamsFragment}
 * and {@link EveExamTestsFragment}, matching {@code ChatActivity} and {@link EveAnnouncementsFragment}:
 * live Telegram chat wallpaper surface, centered service/date pills, pinned Exam Details +
 * user progress bubble with inline buttons, Sub-Exam & Mock Test channel post bubbles,
 * and a Telegram Channel bottom action bar.
 */
public final class EveExamChannelUi {

    public static final int BOTTOM_BAR_HEIGHT_DP = 52;

    private EveExamChannelUi() {
    }

    public static final class UserExamOverview {
        public final String studentName;
        public final String studentCategory;
        @Nullable
        public final Double categoryCutoff;
        public final int totalAttempts;
        public final int uniqueTestsAttempted;
        public final int totalLiveTests;
        public final int bestPercent;
        public final int avgPercent;
        public final String bestScoreLabel;
        public final String userHeaderLine;
        public final String progressLine;

        public UserExamOverview(
                String studentName,
                String studentCategory,
                @Nullable Double categoryCutoff,
                int totalAttempts,
                int uniqueTestsAttempted,
                int totalLiveTests,
                int bestPercent,
                int avgPercent,
                String bestScoreLabel,
                String userHeaderLine,
                String progressLine) {
            this.studentName = studentName;
            this.studentCategory = studentCategory;
            this.categoryCutoff = categoryCutoff;
            this.totalAttempts = totalAttempts;
            this.uniqueTestsAttempted = uniqueTestsAttempted;
            this.totalLiveTests = totalLiveTests;
            this.bestPercent = bestPercent;
            this.avgPercent = avgPercent;
            this.bestScoreLabel = bestScoreLabel;
            this.userHeaderLine = userHeaderLine;
            this.progressLine = progressLine;
        }
    }

    public static final class SubExamProgress {
        public final int attemptedTests;
        public final int totalAttempts;
        public final int bestPercent;
        public final String bestScoreLabel;
        public final long latestAttemptMs;

        public SubExamProgress(int attemptedTests, int totalAttempts, int bestPercent, String bestScoreLabel, long latestAttemptMs) {
            this.attemptedTests = attemptedTests;
            this.totalAttempts = totalAttempts;
            this.bestPercent = bestPercent;
            this.bestScoreLabel = bestScoreLabel;
            this.latestAttemptMs = latestAttemptMs;
        }
    }

    @Nullable
    public static EveUserProfile safeGetCachedProfile() {
        try {
            return EveAuthManager.getInstance().getCachedProfile();
        } catch (Throwable ignored) {
            return null;
        }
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

    public static void configureChatSurface(
            @Nullable SizeNotifierFrameLayout chatRoot,
            @Nullable UniversalRecyclerView listView,
            @Nullable Theme.ResourcesProvider rp) {
        if (listView != null) {
            while (listView.getItemDecorationCount() > 0) {
                listView.removeItemDecorationAt(0);
            }
            if (listView.adapter != null) {
                listView.adapter.setApplyBackground(false);
            }
            listView.setBackgroundColor(Color.TRANSPARENT);
        }
        applyChatWallpaper(chatRoot, rp);
    }

    public static void drawTelegramIncomingBubble(
            @NonNull View target,
            @NonNull Canvas canvas,
            @NonNull MessageDrawable msgDrawable,
            @NonNull Paint fallbackPaint,
            @NonNull RectF fallbackRect) {
        int w = target.getWidth();
        int h = target.getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        try {
            msgDrawable.setTop(0, w, h, false, false);
            msgDrawable.setBounds(0, 0, w, h);
            msgDrawable.draw(canvas);
        } catch (Throwable ignored) {
            fallbackRect.set(0, 0, w, h);
            canvas.drawRoundRect(fallbackRect, dp(16), dp(16), fallbackPaint);
        }
    }

    public static void applyChatWallpaper(
            @Nullable SizeNotifierFrameLayout chatRoot,
            @Nullable Theme.ResourcesProvider rp) {
        if (chatRoot == null) {
            return;
        }
        boolean dark = isDarkThemeSafe();
        int fallbackTint = dark ? 0xFF0E1621 : 0xFFD6E2EE;
        chatRoot.setBackgroundColor(fallbackTint);

        Drawable wallpaper = null;
        try {
            wallpaper = Theme.getCachedWallpaperNonBlocking();
            if (wallpaper == null) {
                Theme.reloadWallpaper(true);
                wallpaper = Theme.getCurrentGradientWallpaper();
            }
        } catch (Throwable ignored) {
        }
        if (wallpaper != null) {
            boolean motion = false;
            try {
                motion = Theme.isWallpaperMotion();
            } catch (Throwable ignored) {
            }
            try {
                chatRoot.setBackgroundImage(wallpaper, motion);
            } catch (Throwable ignored) {
            }
        }
    }

    @NonNull
    public static String formatDayDividerLabel(long timestampMs, @NonNull String fallbackLabel) {
        if (timestampMs <= 0L) {
            return fallbackLabel;
        }
        Calendar msgCal = Calendar.getInstance();
        msgCal.setTimeInMillis(timestampMs);
        Calendar nowCal = Calendar.getInstance();
        if (msgCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR)
                && msgCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)) {
            return "Today";
        }
        nowCal.add(Calendar.DAY_OF_YEAR, -1);
        if (msgCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR)
                && msgCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)) {
            return "Yesterday";
        }
        return new SimpleDateFormat("d MMMM yyyy", Locale.getDefault()).format(new Date(timestampMs));
    }

    @NonNull
    public static String formatShortTime(long timestampMs) {
        if (timestampMs <= 0L) {
            return "";
        }
        return new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(timestampMs));
    }

    @NonNull
    public static String formatShortDateTime(long timestampMs) {
        if (timestampMs <= 0L) {
            return "";
        }
        return new SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault()).format(new Date(timestampMs));
    }

    @NonNull
    public static String formatDurationCompact(int seconds) {
        if (seconds <= 0) {
            return "0s";
        }
        int mins = seconds / 60;
        int secs = seconds % 60;
        if (mins <= 0) {
            return secs + "s";
        }
        if (secs == 0) {
            return mins + "m";
        }
        return String.format(Locale.US, "%dm %02ds", mins, secs);
    }

    @NonNull
    public static String formatScoreValue(double score) {
        if (Math.abs(score - Math.rint(score)) < 0.001) {
            return String.valueOf((long) Math.rint(score));
        }
        return String.format(Locale.US, "%.1f", score);
    }

    @NonNull
    public static String formatNegativeMarking(@Nullable String raw) {
        String neg = raw != null ? raw.trim() : "";
        if (neg.isEmpty() || "0".equals(neg) || "none".equalsIgnoreCase(neg)) {
            return "No Negative Marking";
        }
        return "Negative -" + neg;
    }

    @NonNull
    public static UserExamOverview computeUserExamOverview(
            @Nullable EveExamModels.ExamSummary exam,
            @Nullable List<EveExamModels.ExamSummary> subExams,
            @Nullable List<EveExamModels.GeneratedTestSummary> liveTests,
            @Nullable List<EveExamModels.AttemptResult> history,
            @Nullable EveUserProfile profile) {
        String studentName = profile != null && !TextUtils.isEmpty(profile.displayName)
                ? profile.displayName.trim()
                : "Student";
        String studentCategory = profile != null && !TextUtils.isEmpty(profile.category)
                ? profile.category.trim()
                : "General";
        Double cutoff = exam != null ? exam.getCutoffForCategory(studentCategory) : null;

        Set<String> scopeIds = new HashSet<>();
        if (exam != null && !TextUtils.isEmpty(exam.id)) {
            scopeIds.add(exam.id.trim());
        }
        if (subExams != null) {
            for (EveExamModels.ExamSummary sub : subExams) {
                if (sub != null && !TextUtils.isEmpty(sub.id)) {
                    scopeIds.add(sub.id.trim());
                }
            }
        }

        int totalAttempts = 0;
        Set<String> uniqueKeys = new HashSet<>();
        int bestPercent = 0;
        int sumPercent = 0;
        String bestScoreLabel = "";
        double bestScore = -Double.MAX_VALUE;

        if (history != null && !scopeIds.isEmpty()) {
            for (EveExamModels.AttemptResult item : history) {
                if (item == null || TextUtils.isEmpty(item.examId)) {
                    continue;
                }
                if (!matchesExamScope(item.examId.trim(), scopeIds)) {
                    continue;
                }
                totalAttempts++;
                uniqueKeys.add(item.examId.trim());
                int pct = item.total > 0
                        ? Math.max(0, (int) Math.round((item.score * 100.0) / item.total))
                        : Math.max(0, item.getAccuracyPercent());
                sumPercent += pct;
                if (pct > bestPercent || (pct == bestPercent && item.score > bestScore)) {
                    bestPercent = pct;
                    bestScore = item.score;
                    if (item.total > 0) {
                        bestScoreLabel = formatScoreValue(item.score) + "/" + item.total;
                    }
                }
            }
        }

        int totalLive = 0;
        if (liveTests != null && !liveTests.isEmpty()) {
            for (EveExamModels.GeneratedTestSummary t : liveTests) {
                if (t != null && t.isLive()) {
                    totalLive++;
                }
            }
        } else if (subExams != null && !subExams.isEmpty()) {
            for (EveExamModels.ExamSummary sub : subExams) {
                if (sub != null && !sub.isPaused()) {
                    totalLive += Math.max(0, sub.liveTestCount);
                }
            }
        } else if (exam != null) {
            totalLive = Math.max(0, exam.liveTestCount);
        }

        int avgPercent = totalAttempts > 0 ? Math.round(sumPercent / (float) totalAttempts) : 0;

        StringBuilder headerSb = new StringBuilder();
        headerSb.append(studentName).append(" • Category: ").append(studentCategory);
        if (cutoff != null && !Double.isNaN(cutoff) && cutoff >= 0) {
            headerSb.append(" • Cutoff: ").append(formatScoreValue(cutoff));
        }

        String progressLine;
        if (totalAttempts > 0) {
            if (totalLive > 0 && (subExams == null || subExams.isEmpty())) {
                int cappedDone = Math.min(uniqueKeys.size(), totalLive);
                progressLine = String.format(
                        Locale.US,
                        "\u2713 %d/%d tests attempted \u2022 Best %d%% \u2022 Avg %d%%",
                        cappedDone, totalLive, bestPercent, avgPercent);
            } else {
                progressLine = String.format(
                        Locale.US,
                        "\u2713 %d attempt%s (%d test%s) \u2022 Best %d%% \u2022 Avg %d%%",
                        totalAttempts, totalAttempts == 1 ? "" : "s",
                        uniqueKeys.size(), uniqueKeys.size() == 1 ? "" : "s",
                        bestPercent, avgPercent);
            }
        } else {
            progressLine = totalLive > 0
                    ? "Not attempted yet \u2022 Select an item below to begin"
                    : "Your exam channel is synced and ready";
        }

        return new UserExamOverview(
                studentName,
                studentCategory,
                cutoff,
                totalAttempts,
                uniqueKeys.size(),
                totalLive,
                bestPercent,
                avgPercent,
                bestScoreLabel,
                headerSb.toString(),
                progressLine);
    }

    @NonNull
    public static SubExamProgress computeSubExamProgress(
            @Nullable String subExamId,
            @Nullable List<EveExamModels.AttemptResult> history) {
        if (TextUtils.isEmpty(subExamId) || history == null || history.isEmpty()) {
            return new SubExamProgress(0, 0, 0, "", 0L);
        }
        Set<String> scope = Collections.singleton(subExamId.trim());
        Set<String> uniqueKeys = new HashSet<>();
        int totalAttempts = 0;
        int bestPercent = 0;
        String bestScoreLabel = "";
        long latestMs = 0L;

        for (EveExamModels.AttemptResult item : history) {
            if (item == null || TextUtils.isEmpty(item.examId)) {
                continue;
            }
            if (!matchesExamScope(item.examId.trim(), scope)) {
                continue;
            }
            totalAttempts++;
            uniqueKeys.add(item.examId.trim());
            if (item.timestampMs > latestMs) {
                latestMs = item.timestampMs;
            }
            int pct = item.total > 0
                    ? Math.max(0, (int) Math.round((item.score * 100.0) / item.total))
                    : Math.max(0, item.getAccuracyPercent());
            if (pct >= bestPercent) {
                bestPercent = pct;
                if (item.total > 0) {
                    bestScoreLabel = formatScoreValue(item.score) + "/" + item.total;
                }
            }
        }
        return new SubExamProgress(uniqueKeys.size(), totalAttempts, bestPercent, bestScoreLabel, latestMs);
    }

    private static boolean matchesExamScope(@NonNull String attemptKey, @NonNull Set<String> scopeIds) {
        int sep = attemptKey.indexOf("__");
        String baseExamId = sep > 0 ? attemptKey.substring(0, sep).trim() : attemptKey;
        return scopeIds.contains(attemptKey) || scopeIds.contains(baseExamId);
    }

    /**
     * Centered translucent Telegram chat service/date pill matching {@code ChatActivity}
     * and {@link EveAnnouncementsFragment}.
     */
    public static final class ChannelPillCell extends FrameLayout implements Theme.Colorable {
        private final Theme.ResourcesProvider rp;
        private final TextView pillView;

        public ChannelPillCell(@NonNull Context context, @Nullable Theme.ResourcesProvider rp) {
            super(context);
            this.rp = rp;
            setTag(RecyclerListView.TAG_NOT_SECTION);
            setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            setPadding(dp(16), dp(10), dp(16), dp(6));

            pillView = new TextView(context);
            pillView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            pillView.setTypeface(AndroidUtilities.bold());
            pillView.setGravity(Gravity.CENTER);
            pillView.setPadding(dp(14), dp(4), dp(14), dp(4));
            addView(pillView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
            updateColors();
        }

        public void bind(@Nullable String label) {
            pillView.setText(label != null ? label : "");
            updateColors();
        }

        @Override
        public void updateColors() {
            pillView.setTextColor(resolveServiceTextColor(rp));
            pillView.setBackground(Theme.createRoundRectDrawable(dp(14), resolveServicePillColor(rp)));
        }

        @Override
        public void addColorKeys(HashSet<Integer> colors) {
            colors.add(Theme.key_chat_serviceBackground);
            colors.add(Theme.key_chat_serviceText);
        }

        public static final class Factory extends UItem.UItemFactory<ChannelPillCell> {
            static {
                setup(new Factory());
            }

            public static UItem of(int id, @NonNull String label) {
                UItem item = UItem.ofFactory(Factory.class);
                item.id = id;
                item.text = label;
                item.selectable = false;
                return item;
            }

            @Override
            public ChannelPillCell createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new ChannelPillCell(context, resourcesProvider);
            }

            @Override
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
                ((ChannelPillCell) view).bind(item.text != null ? item.text.toString() : "");
            }

            @Override
            public boolean isClickable() {
                return false;
            }
        }
    }

    /**
     * Pinned Telegram Channel Info bubble showing the exam's official metadata,
     * the signed-in user's exam profile/category/cutoff/progress, and inline Telegram action buttons.
     */
    public static final class PinnedExamInfoBubbleCell extends FrameLayout implements Theme.Colorable {

        public interface ActionListener {
            void onLeaderboard();
            void onHistory();
            void onAnnouncements();
            void onSyllabus();
        }

        public static final class Payload {
            public final EveExamModels.ExamSummary exam;
            public final UserExamOverview overview;
            public final int childCount;
            public final boolean isSubExamsMode;
            @Nullable
            public final ActionListener listener;

            public Payload(
                    @NonNull EveExamModels.ExamSummary exam,
                    @NonNull UserExamOverview overview,
                    int childCount,
                    boolean isSubExamsMode,
                    @Nullable ActionListener listener) {
                this.exam = exam;
                this.overview = overview;
                this.childCount = childCount;
                this.isSubExamsMode = isSubExamsMode;
                this.listener = listener;
            }

            @Override
            public boolean equals(Object o) {
                if (this == o) return true;
                if (!(o instanceof Payload)) return false;
                Payload other = (Payload) o;
                return childCount == other.childCount
                        && isSubExamsMode == other.isSubExamsMode
                        && TextUtils.equals(exam.id, other.exam.id)
                        && TextUtils.equals(exam.examName, other.exam.examName)
                        && TextUtils.equals(exam.category, other.exam.category)
                        && exam.timeLimitMinutes == other.exam.timeLimitMinutes
                        && exam.questionCount == other.exam.questionCount
                        && TextUtils.equals(exam.negativeMarkingText, other.exam.negativeMarkingText)
                        && exam.hasSyllabus() == other.exam.hasSyllabus()
                        && TextUtils.equals(overview.userHeaderLine, other.overview.userHeaderLine)
                        && TextUtils.equals(overview.progressLine, other.overview.progressLine);
            }

            @Override
            public int hashCode() {
                return Objects.hash(exam.id, childCount, isSubExamsMode, overview.progressLine);
            }
        }

        private final Theme.ResourcesProvider rp;
        private final LinearLayout bubble;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final BackupImageView avatarView;
        private final AnimatedEmojiSpan.TextViewEmojis titleView;
        private final View verifiedView;
        private final TextView pinnedBadgeView;
        private final TextView specsView;
        private final LinearLayout quoteBox;
        private final View quoteStripe;
        private final TextView quoteHeaderView;
        private final TextView quoteUserView;
        private final TextView quoteProgressView;
        private final LinearLayout inlineButtonsRow;
        private final TextView leaderboardBtn;
        private final TextView historyBtn;
        private final TextView channelBtn;
        private final TextView syllabusBtn;

        private final MessageDrawable msgBubbleDrawable;
        private final Paint bubblePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bubbleRect = new RectF();
        @Nullable
        private ActionListener listener;

        public PinnedExamInfoBubbleCell(@NonNull Context context, @Nullable Theme.ResourcesProvider rp) {
            super(context);
            this.rp = rp;
            this.msgBubbleDrawable = new MessageDrawable(MessageDrawable.TYPE_TEXT, false, false, rp);
            setTag(RecyclerListView.TAG_NOT_SECTION);
            setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            setPadding(dp(10), dp(4), dp(12), dp(6));

            LinearLayout wrapper = new LinearLayout(context);
            wrapper.setOrientation(LinearLayout.VERTICAL);
            addView(wrapper, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            bubble = new LinearLayout(context) {
                @Override
                protected void dispatchDraw(Canvas canvas) {
                    drawTelegramIncomingBubble(this, canvas, msgBubbleDrawable, bubblePaint, bubbleRect);
                    super.dispatchDraw(canvas);
                }
            };
            bubble.setWillNotDraw(false);
            bubble.setOrientation(LinearLayout.VERTICAL);
            bubble.setPadding(dp(18), dp(12), dp(14), dp(12));
            wrapper.addView(bubble, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            LinearLayout headerRow = new LinearLayout(context);
            headerRow.setOrientation(LinearLayout.HORIZONTAL);
            headerRow.setGravity(Gravity.CENTER_VERTICAL);
            bubble.addView(headerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(dp(19));
            headerRow.addView(avatarView, LayoutHelper.createLinear(38, 38, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

            LinearLayout titleCol = new LinearLayout(context);
            titleCol.setOrientation(LinearLayout.VERTICAL);
            headerRow.addView(titleCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

            LinearLayout titleLine = new LinearLayout(context);
            titleLine.setOrientation(LinearLayout.HORIZONTAL);
            titleLine.setGravity(Gravity.CENTER_VERTICAL);
            titleCol.addView(titleLine, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            titleView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            titleLine.addView(titleView, new LinearLayout.LayoutParams(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0f) {
                {
                    gravity = Gravity.CENTER_VERTICAL;
                }
            });

            verifiedView = EveAdminUiChrome.createVerifiedBadgeView(context, rp);
            titleLine.addView(verifiedView, LayoutHelper.createLinear(15, 15, Gravity.CENTER_VERTICAL, 5, 1, 0, 0));

            specsView = new TextView(context);
            specsView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            specsView.setLineSpacing(dp(1.5f), 1f);
            titleCol.addView(specsView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            pinnedBadgeView = new TextView(context);
            pinnedBadgeView.setText("\uD83D\uDCCC Pinned");
            pinnedBadgeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            pinnedBadgeView.setTypeface(AndroidUtilities.bold());
            pinnedBadgeView.setPadding(dp(8), dp(3), dp(8), dp(3));
            headerRow.addView(pinnedBadgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

            quoteBox = new LinearLayout(context);
            quoteBox.setOrientation(LinearLayout.HORIZONTAL);
            quoteBox.setPadding(dp(8), dp(8), dp(10), dp(8));
            bubble.addView(quoteBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            quoteStripe = new View(context);
            quoteBox.addView(quoteStripe, LayoutHelper.createLinear(3, LayoutHelper.MATCH_PARENT, 0, 0, 9, 0));

            LinearLayout quoteTextCol = new LinearLayout(context);
            quoteTextCol.setOrientation(LinearLayout.VERTICAL);
            quoteBox.addView(quoteTextCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            quoteHeaderView = new TextView(context);
            quoteHeaderView.setText("Your Exam Details");
            quoteHeaderView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            quoteHeaderView.setTypeface(AndroidUtilities.bold());
            quoteTextCol.addView(quoteHeaderView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            quoteUserView = new TextView(context);
            quoteUserView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            quoteUserView.setTypeface(AndroidUtilities.bold());
            quoteTextCol.addView(quoteUserView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            quoteProgressView = new TextView(context);
            quoteProgressView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            quoteTextCol.addView(quoteProgressView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            inlineButtonsRow = new LinearLayout(context);
            inlineButtonsRow.setOrientation(LinearLayout.HORIZONTAL);
            wrapper.addView(inlineButtonsRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 5, 0, 0));

            leaderboardBtn = createInlineButton(context, "\uD83C\uDFC6 Ranks");
            historyBtn = createInlineButton(context, "\uD83D\uDCCA History");
            channelBtn = createInlineButton(context, "\uD83D\uDCE2 Updates");
            syllabusBtn = createInlineButton(context, "\uD83D\uDCC4 Syllabus");

            inlineButtonsRow.addView(leaderboardBtn, LayoutHelper.createLinear(0, 36, 1f, 0, 0, 4, 0));
            inlineButtonsRow.addView(historyBtn, LayoutHelper.createLinear(0, 36, 1f, 0, 0, 4, 0));
            inlineButtonsRow.addView(channelBtn, LayoutHelper.createLinear(0, 36, 1f, 0, 0, 4, 0));
            inlineButtonsRow.addView(syllabusBtn, LayoutHelper.createLinear(0, 36, 1f));

            leaderboardBtn.setOnClickListener(v -> {
                if (listener != null) listener.onLeaderboard();
            });
            historyBtn.setOnClickListener(v -> {
                if (listener != null) listener.onHistory();
            });
            channelBtn.setOnClickListener(v -> {
                if (listener != null) listener.onAnnouncements();
            });
            syllabusBtn.setOnClickListener(v -> {
                if (listener != null) listener.onSyllabus();
            });

            updateColors();
        }

        private TextView createInlineButton(Context context, String label) {
            TextView tv = new TextView(context);
            tv.setText(label);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            tv.setTypeface(AndroidUtilities.bold());
            tv.setGravity(Gravity.CENTER);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setPadding(dp(6), 0, dp(6), 0);
            return tv;
        }

        public void bind(@NonNull Payload p) {
            this.listener = p.listener;
            EveExamModels.ExamSummary exam = p.exam;

            EveAdminUiChrome.bindExamAvatar(
                    avatarView, avatarDrawable, exam.id, exam.examName,
                    exam.avatarUrl, exam.avatarEmoji, exam.avatarColor, 38, rp);
            EveAnimatedEmojiHelper.bindText(titleView, exam.examName);

            String countLabel = p.isSubExamsMode
                    ? (p.childCount + (p.childCount == 1 ? " Sub-Exam" : " Sub-Exams"))
                    : (p.childCount + (p.childCount == 1 ? " Mock Test" : " Mock Tests"));
            specsView.setText(String.format(
                    Locale.US,
                    "%s \u2022 %d min \u2022 %d Qs \u2022 %s \u2022 %s",
                    exam.category,
                    Math.max(1, exam.timeLimitMinutes),
                    Math.max(1, exam.questionCount),
                    formatNegativeMarking(exam.negativeMarkingText),
                    countLabel));

            quoteUserView.setText(p.overview.userHeaderLine);
            quoteProgressView.setText(p.overview.progressLine);

            boolean hasSyllabus = exam.hasSyllabus();
            syllabusBtn.setVisibility(hasSyllabus ? VISIBLE : GONE);
            LinearLayout.LayoutParams channelLp = (LinearLayout.LayoutParams) channelBtn.getLayoutParams();
            if (channelLp != null) {
                channelLp.rightMargin = hasSyllabus ? dp(4) : 0;
                channelBtn.setLayoutParams(channelLp);
            }
            updateColors();
        }

        @Override
        public void updateColors() {
            int bubbleBg = resolveBubbleColor(rp);
            int divider = resolveColor(Theme.key_divider, rp, 0x22000000);
            int blackText = resolveColor(Theme.key_windowBackgroundWhiteBlackText, rp, 0xFF111111);
            int grayText = resolveColor(Theme.key_windowBackgroundWhiteGrayText, rp, 0xFF6E7781);
            int accent = resolveColor(Theme.key_windowBackgroundWhiteBlueHeader, rp, 0xFF2B7CE9);
            int serviceBg = resolveServicePillColor(rp);
            int serviceFg = resolveServiceTextColor(rp);

            bubblePaint.setColor(bubbleBg);
            bubble.invalidate();

            titleView.setTextColor(accent);
            specsView.setTextColor(grayText);
            pinnedBadgeView.setTextColor(accent);
            pinnedBadgeView.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(accent, 0.12f)));

            quoteBox.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(accent, 0.08f)));
            quoteStripe.setBackground(Theme.createRoundRectDrawable(dp(2), accent));
            quoteHeaderView.setTextColor(accent);
            quoteUserView.setTextColor(blackText);
            quoteProgressView.setTextColor(grayText);

            styleInlineBtn(leaderboardBtn, serviceBg, serviceFg);
            styleInlineBtn(historyBtn, serviceBg, serviceFg);
            styleInlineBtn(channelBtn, serviceBg, serviceFg);
            styleInlineBtn(syllabusBtn, serviceBg, serviceFg);
        }

        private void styleInlineBtn(TextView btn, int bg, int fg) {
            btn.setTextColor(fg);
            btn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(11), bg, Theme.multAlpha(bg, 0.75f)));
        }

        @Override
        public void addColorKeys(HashSet<Integer> colors) {
            colors.add(Theme.key_chat_inBubble);
            colors.add(Theme.key_windowBackgroundWhite);
            colors.add(Theme.key_divider);
            colors.add(Theme.key_windowBackgroundWhiteBlackText);
            colors.add(Theme.key_windowBackgroundWhiteGrayText);
            colors.add(Theme.key_windowBackgroundWhiteBlueHeader);
            colors.add(Theme.key_chat_serviceBackground);
            colors.add(Theme.key_chat_serviceText);
        }

        public static final class Factory extends UItem.UItemFactory<PinnedExamInfoBubbleCell> {
            static {
                setup(new Factory());
            }

            public static UItem of(int id, @NonNull Payload payload) {
                UItem item = UItem.ofFactory(Factory.class);
                item.id = id;
                item.object = payload;
                item.selectable = false;
                return item;
            }

            @Override
            public PinnedExamInfoBubbleCell createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new PinnedExamInfoBubbleCell(context, resourcesProvider);
            }

            @Override
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
                if (item.object instanceof Payload) {
                    ((PinnedExamInfoBubbleCell) view).bind((Payload) item.object);
                }
            }

            @Override
            public boolean isClickable() {
                return false;
            }
        }
    }

    /**
     * Telegram Channel/Group message bubble representing a Sub-Exam inside {@link EveSubExamsFragment}.
     */
    public static final class SubExamChannelBubbleCell extends FrameLayout implements Theme.Colorable {

        public static final class Payload {
            public final EveExamModels.ExamSummary parentExam;
            public final EveExamModels.ExamSummary subExam;
            public final SubExamProgress progress;

            public Payload(
                    @NonNull EveExamModels.ExamSummary parentExam,
                    @NonNull EveExamModels.ExamSummary subExam,
                    @NonNull SubExamProgress progress) {
                this.parentExam = parentExam;
                this.subExam = subExam;
                this.progress = progress;
            }

            @Override
            public boolean equals(Object o) {
                if (this == o) return true;
                if (!(o instanceof Payload)) return false;
                Payload other = (Payload) o;
                return TextUtils.equals(subExam.id, other.subExam.id)
                        && TextUtils.equals(subExam.examName, other.subExam.examName)
                        && subExam.liveTestCount == other.subExam.liveTestCount
                        && subExam.timeLimitMinutes == other.subExam.timeLimitMinutes
                        && subExam.questionCount == other.subExam.questionCount
                        && TextUtils.equals(subExam.avatarUrl, other.subExam.avatarUrl)
                        && TextUtils.equals(subExam.avatarEmoji, other.subExam.avatarEmoji)
                        && subExam.avatarColor == other.subExam.avatarColor
                        && progress.attemptedTests == other.progress.attemptedTests
                        && progress.bestPercent == other.progress.bestPercent;
            }

            @Override
            public int hashCode() {
                return Objects.hash(subExam.id, subExam.liveTestCount, progress.attemptedTests, progress.bestPercent);
            }
        }

        private final Theme.ResourcesProvider rp;
        private final LinearLayout bubble;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final BackupImageView avatarView;
        private final AnimatedEmojiSpan.TextViewEmojis authorView;
        private final View verifiedView;
        private final TextView counterBadgeView;
        private final AnimatedEmojiSpan.TextViewEmojis titleView;
        private final TextView specsView;
        private final LinearLayout progressStrip;
        private final View progressStripe;
        private final TextView progressTextView;
        private final TextView actionHintView;
        private final TextView timeView;

        private final MessageDrawable msgBubbleDrawable;
        private final Paint bubblePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bubbleRect = new RectF();
        private boolean hasTests = false;

        public SubExamChannelBubbleCell(@NonNull Context context, @Nullable Theme.ResourcesProvider rp) {
            super(context);
            this.rp = rp;
            this.msgBubbleDrawable = new MessageDrawable(MessageDrawable.TYPE_TEXT, false, false, rp);
            setTag(RecyclerListView.TAG_NOT_SECTION);
            setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            setPadding(dp(10), dp(5), dp(12), dp(5));

            bubble = new LinearLayout(context) {
                @Override
                protected void dispatchDraw(Canvas canvas) {
                    drawTelegramIncomingBubble(this, canvas, msgBubbleDrawable, bubblePaint, bubbleRect);
                    super.dispatchDraw(canvas);
                }
            };
            bubble.setWillNotDraw(false);
            bubble.setOrientation(LinearLayout.VERTICAL);
            bubble.setPadding(dp(18), dp(12), dp(14), dp(10));
            addView(bubble, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            LinearLayout topRow = new LinearLayout(context);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);
            bubble.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(dp(21));
            topRow.addView(avatarView, LayoutHelper.createLinear(42, 42, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

            LinearLayout headerTextCol = new LinearLayout(context);
            headerTextCol.setOrientation(LinearLayout.VERTICAL);
            topRow.addView(headerTextCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

            LinearLayout authorRow = new LinearLayout(context);
            authorRow.setOrientation(LinearLayout.HORIZONTAL);
            authorRow.setGravity(Gravity.CENTER_VERTICAL);
            headerTextCol.addView(authorRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            authorView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            authorView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            authorView.setTypeface(AndroidUtilities.bold());
            authorView.setSingleLine(true);
            authorView.setEllipsize(TextUtils.TruncateAt.END);
            authorRow.addView(authorView, new LinearLayout.LayoutParams(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0f) {
                {
                    gravity = Gravity.CENTER_VERTICAL;
                }
            });

            verifiedView = EveAdminUiChrome.createVerifiedBadgeView(context, rp);
            authorRow.addView(verifiedView, LayoutHelper.createLinear(13, 13, Gravity.CENTER_VERTICAL, 4, 0, 0, 0));

            titleView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setLineSpacing(dp(1.5f), 1f);
            headerTextCol.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));

            counterBadgeView = new TextView(context);
            counterBadgeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            counterBadgeView.setTypeface(AndroidUtilities.bold());
            counterBadgeView.setGravity(Gravity.CENTER);
            counterBadgeView.setPadding(dp(9), dp(4), dp(9), dp(4));
            topRow.addView(counterBadgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));

            specsView = new TextView(context);
            specsView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            specsView.setLineSpacing(dp(2), 1f);
            bubble.addView(specsView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

            progressStrip = new LinearLayout(context);
            progressStrip.setOrientation(LinearLayout.HORIZONTAL);
            progressStrip.setPadding(dp(8), dp(6), dp(10), dp(6));
            progressStrip.setVisibility(GONE);
            bubble.addView(progressStrip, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

            progressStripe = new View(context);
            progressStrip.addView(progressStripe, LayoutHelper.createLinear(3, LayoutHelper.MATCH_PARENT, 0, 0, 8, 0));

            progressTextView = new TextView(context);
            progressTextView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            progressTextView.setTypeface(AndroidUtilities.bold());
            progressStrip.addView(progressTextView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            LinearLayout footerRow = new LinearLayout(context);
            footerRow.setOrientation(LinearLayout.HORIZONTAL);
            footerRow.setGravity(Gravity.CENTER_VERTICAL);
            bubble.addView(footerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            actionHintView = new TextView(context);
            actionHintView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            actionHintView.setTypeface(AndroidUtilities.bold());
            footerRow.addView(actionHintView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            timeView = new TextView(context);
            timeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            timeView.setGravity(Gravity.END);
            footerRow.addView(timeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            updateColors();
        }

        public void bind(@NonNull Payload p) {
            EveExamModels.ExamSummary sub = p.subExam;
            EveExamModels.ExamSummary parent = p.parentExam;
            hasTests = sub.liveTestCount > 0;

            EveAdminUiChrome.bindExamAvatar(
                    avatarView, avatarDrawable, sub.id, sub.examName,
                    sub.avatarUrl, sub.avatarEmoji, sub.avatarColor, 42, rp);

            String author = EveAnimatedEmojiHelper.stripMarkupToPlainText(parent.examName);
            if (!TextUtils.isEmpty(sub.category)) {
                author = author + " \u2022 " + sub.category;
            }
            authorView.setText(author);
            verifiedView.setVisibility(hasTests ? VISIBLE : GONE);

            EveAnimatedEmojiHelper.bindText(titleView, sub.examName);

            counterBadgeView.setText(hasTests
                    ? (sub.liveTestCount + (sub.liveTestCount == 1 ? " Test" : " Tests"))
                    : "No Tests");

            StringBuilder specs = new StringBuilder();
            specs.append(Math.max(1, sub.timeLimitMinutes)).append(" min \u2022 ");
            specs.append(Math.max(1, sub.questionCount)).append(" Qs \u2022 ");
            specs.append(formatNegativeMarking(sub.negativeMarkingText));
            if (!TextUtils.isEmpty(sub.nextTestLabel)) {
                specs.append("\nLatest: ").append(sub.nextTestLabel.trim());
            }
            CharSequence replaced = Emoji.replaceEmoji(specs.toString(), specsView.getPaint().getFontMetricsInt(), false);
            specsView.setText(replaced != null ? replaced : specs.toString());

            if (p.progress.totalAttempts > 0) {
                progressStrip.setVisibility(VISIBLE);
                String scoreBit = !TextUtils.isEmpty(p.progress.bestScoreLabel)
                        ? (" (" + p.progress.bestScoreLabel + ")")
                        : "";
                progressTextView.setText(String.format(
                        Locale.US,
                        "\u2713 %d test%s attempted \u2022 Best %d%%%s",
                        p.progress.attemptedTests,
                        p.progress.attemptedTests == 1 ? "" : "s",
                        p.progress.bestPercent,
                        scoreBit));
            } else {
                progressStrip.setVisibility(GONE);
            }

            actionHintView.setText(hasTests ? "Open Mock Tests \u2192" : "View Channel \u2192");
            long tsMs = sub.latestTestTimestampSec > 0
                    ? sub.latestTestTimestampSec * 1000L
                    : sub.lastGenerationTimeMs;
            timeView.setText(tsMs > 0L ? formatShortDateTime(tsMs) : "");

            updateColors();
        }

        @Override
        public void updateColors() {
            int bubbleBg = resolveBubbleColor(rp);
            int divider = resolveColor(Theme.key_divider, rp, 0x22000000);
            int blackText = resolveColor(Theme.key_windowBackgroundWhiteBlackText, rp, 0xFF111111);
            int grayText = resolveColor(Theme.key_windowBackgroundWhiteGrayText, rp, 0xFF6E7781);
            int timeGray = resolveColor(Theme.key_windowBackgroundWhiteGrayText3, rp, grayText);
            int accent = resolveColor(Theme.key_windowBackgroundWhiteBlueHeader, rp, 0xFF2B7CE9);
            int green = 0xFF27B434;

            bubblePaint.setColor(bubbleBg);
            bubble.invalidate();

            authorView.setTextColor(accent);
            titleView.setTextColor(blackText);
            specsView.setTextColor(grayText);
            actionHintView.setTextColor(accent);
            timeView.setTextColor(timeGray);

            if (hasTests) {
                int counterBg = resolveColor(Theme.key_chats_unreadCounter, rp, accent);
                int counterFg = resolveColor(Theme.key_chats_unreadCounterText, rp, 0xFFFFFFFF);
                counterBadgeView.setTextColor(counterFg);
                counterBadgeView.setBackground(Theme.createRoundRectDrawable(dp(11), counterBg));
            } else {
                counterBadgeView.setTextColor(grayText);
                counterBadgeView.setBackground(Theme.createRoundRectDrawable(dp(11), Theme.multAlpha(grayText, 0.12f)));
            }

            progressStrip.setBackground(Theme.createRoundRectDrawable(dp(9), Theme.multAlpha(green, 0.10f)));
            progressStripe.setBackground(Theme.createRoundRectDrawable(dp(2), green));
            progressTextView.setTextColor(green);
        }

        @Override
        public void addColorKeys(HashSet<Integer> colors) {
            colors.add(Theme.key_chat_inBubble);
            colors.add(Theme.key_windowBackgroundWhite);
            colors.add(Theme.key_divider);
            colors.add(Theme.key_windowBackgroundWhiteBlackText);
            colors.add(Theme.key_windowBackgroundWhiteGrayText);
            colors.add(Theme.key_windowBackgroundWhiteGrayText3);
            colors.add(Theme.key_windowBackgroundWhiteBlueHeader);
            colors.add(Theme.key_chats_unreadCounter);
            colors.add(Theme.key_chats_unreadCounterText);
        }

        public static final class Factory extends UItem.UItemFactory<SubExamChannelBubbleCell> {
            static {
                setup(new Factory());
            }

            public static UItem of(int id, @NonNull EveExamModels.ExamSummary subExam, @NonNull Payload payload) {
                UItem item = UItem.ofFactory(Factory.class);
                item.id = id;
                item.object = subExam;
                item.object2 = payload;
                return item;
            }

            @Override
            public SubExamChannelBubbleCell createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new SubExamChannelBubbleCell(context, resourcesProvider);
            }

            @Override
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
                if (item.object2 instanceof Payload) {
                    ((SubExamChannelBubbleCell) view).bind((Payload) item.object2);
                }
            }

            @Override
            public boolean equals(UItem a, UItem b) {
                if (a.object2 instanceof Payload && b.object2 instanceof Payload) {
                    return TextUtils.equals(((Payload) a.object2).subExam.id, ((Payload) b.object2).subExam.id) && a.id == b.id;
                }
                return a.id == b.id;
            }

            @Override
            public boolean contentsEquals(UItem a, UItem b) {
                return Objects.equals(a.object2, b.object2);
            }
        }
    }

    /**
     * Telegram Channel/Group post bubble representing a Mock Test inside {@link EveExamTestsFragment},
     * complete with attempt progress quote, cutoff evaluation, timestamp + read ticks,
     * and attached Telegram inline action buttons.
     */
    public static final class MockTestChannelBubbleCell extends FrameLayout implements Theme.Colorable {

        public interface ActionListener {
            void onStartOrRetake(@NonNull EveExamModels.GeneratedTestSummary test);
            void onViewResult(@NonNull EveExamModels.GeneratedTestSummary test, @NonNull EveExamModels.AttemptResult attempt);
            void onOpenLeaderboard(@NonNull EveExamModels.GeneratedTestSummary test);
        }

        public static final class Payload {
            public final EveExamModels.ExamSummary exam;
            public final EveExamModels.GeneratedTestSummary test;
            @Nullable
            public final EveExamModels.AttemptResult attempt;
            public final EveExamTestsFragment.SmartTestRowMeta smartMeta;
            public final String userCategory;
            @Nullable
            public final Double categoryCutoff;
            @Nullable
            public final ActionListener listener;

            public Payload(
                    @NonNull EveExamModels.ExamSummary exam,
                    @NonNull EveExamModels.GeneratedTestSummary test,
                    @Nullable EveExamModels.AttemptResult attempt,
                    @NonNull EveExamTestsFragment.SmartTestRowMeta smartMeta,
                    @Nullable String userCategory,
                    @Nullable Double categoryCutoff,
                    @Nullable ActionListener listener) {
                this.exam = exam;
                this.test = test;
                this.attempt = attempt;
                this.smartMeta = smartMeta;
                this.userCategory = userCategory != null && !userCategory.trim().isEmpty() ? userCategory.trim() : "General";
                this.categoryCutoff = categoryCutoff;
                this.listener = listener;
            }

            @Override
            public boolean equals(Object o) {
                if (this == o) return true;
                if (!(o instanceof Payload)) return false;
                Payload other = (Payload) o;
                return TextUtils.equals(test.id, other.test.id)
                        && TextUtils.equals(test.title, other.test.title)
                        && TextUtils.equals(test.status, other.test.status)
                        && test.questionCount == other.test.questionCount
                        && test.availableFromMs == other.test.availableFromMs
                        && TextUtils.equals(test.avatarUrl, other.test.avatarUrl)
                        && TextUtils.equals(smartMeta.badge, other.smartMeta.badge)
                        && TextUtils.equals(smartMeta.subtitle, other.smartMeta.subtitle)
                        && TextUtils.equals(userCategory, other.userCategory)
                        && Objects.equals(categoryCutoff, other.categoryCutoff)
                        && (attempt == null ? other.attempt == null
                            : (other.attempt != null
                                && TextUtils.equals(attempt.attemptId, other.attempt.attemptId)
                                && attempt.score == other.attempt.score
                                && attempt.timestampMs == other.attempt.timestampMs));
            }

            @Override
            public int hashCode() {
                return Objects.hash(test.id, test.status, smartMeta.badge, attempt != null ? attempt.attemptId : "");
            }
        }

        private final Theme.ResourcesProvider rp;
        private final LinearLayout bubble;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final BackupImageView avatarView;
        private final AnimatedEmojiSpan.TextViewEmojis authorView;
        private final TextView statusPillView;
        private final AnimatedEmojiSpan.TextViewEmojis titleView;
        private final TextView specsView;
        private final LinearLayout attemptQuoteBox;
        private final View attemptQuoteStripe;
        private final TextView attemptQuoteTitle;
        private final TextView attemptQuoteDetail;
        private final TextView footerHintView;
        private final TextView timeView;
        private final LinearLayout inlineRow;
        private final TextView primaryBtn;
        private final TextView resultBtn;
        private final TextView leaderboardBtn;

        private final MessageDrawable msgBubbleDrawable;
        private final Paint bubblePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bubbleRect = new RectF();
        private int badgeStyle = EveExamChatRowCell.BADGE_BLUE;
        private boolean hasAttempt = false;
        private boolean cutoffCleared = false;
        private boolean hasCutoff = false;
        @Nullable
        private Payload boundPayload;

        public MockTestChannelBubbleCell(@NonNull Context context, @Nullable Theme.ResourcesProvider rp) {
            super(context);
            this.rp = rp;
            this.msgBubbleDrawable = new MessageDrawable(MessageDrawable.TYPE_TEXT, false, false, rp);
            setTag(RecyclerListView.TAG_NOT_SECTION);
            setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            setPadding(dp(10), dp(5), dp(12), dp(5));

            LinearLayout wrapper = new LinearLayout(context);
            wrapper.setOrientation(LinearLayout.VERTICAL);
            addView(wrapper, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            bubble = new LinearLayout(context) {
                @Override
                protected void dispatchDraw(Canvas canvas) {
                    drawTelegramIncomingBubble(this, canvas, msgBubbleDrawable, bubblePaint, bubbleRect);
                    super.dispatchDraw(canvas);
                }
            };
            bubble.setWillNotDraw(false);
            bubble.setOrientation(LinearLayout.VERTICAL);
            bubble.setPadding(dp(18), dp(11), dp(14), dp(9));
            wrapper.addView(bubble, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            LinearLayout topRow = new LinearLayout(context);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);
            bubble.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(dp(20));
            topRow.addView(avatarView, LayoutHelper.createLinear(40, 40, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

            LinearLayout headerTextCol = new LinearLayout(context);
            headerTextCol.setOrientation(LinearLayout.VERTICAL);
            topRow.addView(headerTextCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

            authorView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            authorView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            authorView.setTypeface(AndroidUtilities.bold());
            authorView.setSingleLine(true);
            authorView.setEllipsize(TextUtils.TruncateAt.END);
            headerTextCol.addView(authorView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            titleView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setLineSpacing(dp(1.5f), 1f);
            headerTextCol.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));

            statusPillView = new TextView(context);
            statusPillView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            statusPillView.setTypeface(AndroidUtilities.bold());
            statusPillView.setGravity(Gravity.CENTER);
            statusPillView.setPadding(dp(9), dp(4), dp(9), dp(4));
            topRow.addView(statusPillView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

            specsView = new TextView(context);
            specsView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            specsView.setLineSpacing(dp(2), 1f);
            bubble.addView(specsView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

            attemptQuoteBox = new LinearLayout(context);
            attemptQuoteBox.setOrientation(LinearLayout.HORIZONTAL);
            attemptQuoteBox.setPadding(dp(8), dp(7), dp(10), dp(7));
            attemptQuoteBox.setVisibility(GONE);
            bubble.addView(attemptQuoteBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 7));

            attemptQuoteStripe = new View(context);
            attemptQuoteBox.addView(attemptQuoteStripe, LayoutHelper.createLinear(3, LayoutHelper.MATCH_PARENT, 0, 0, 9, 0));

            LinearLayout quoteCol = new LinearLayout(context);
            quoteCol.setOrientation(LinearLayout.VERTICAL);
            attemptQuoteBox.addView(quoteCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            attemptQuoteTitle = new TextView(context);
            attemptQuoteTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            attemptQuoteTitle.setTypeface(AndroidUtilities.bold());
            quoteCol.addView(attemptQuoteTitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            attemptQuoteDetail = new TextView(context);
            attemptQuoteDetail.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            attemptQuoteDetail.setVisibility(GONE);
            quoteCol.addView(attemptQuoteDetail, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            LinearLayout footerRow = new LinearLayout(context);
            footerRow.setOrientation(LinearLayout.HORIZONTAL);
            footerRow.setGravity(Gravity.CENTER_VERTICAL);
            bubble.addView(footerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            footerHintView = new TextView(context);
            footerHintView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            footerRow.addView(footerHintView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            timeView = new TextView(context);
            timeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            timeView.setGravity(Gravity.END);
            footerRow.addView(timeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            inlineRow = new LinearLayout(context);
            inlineRow.setOrientation(LinearLayout.HORIZONTAL);
            wrapper.addView(inlineRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 5, 0, 0));

            primaryBtn = createInlineBtn(context);
            resultBtn = createInlineBtn(context);
            resultBtn.setText("\uD83D\uDCCA Result");
            leaderboardBtn = createInlineBtn(context);
            leaderboardBtn.setText("\uD83C\uDFC6 Ranks");

            inlineRow.addView(primaryBtn, LayoutHelper.createLinear(0, 36, 1.15f, 0, 0, 4, 0));
            inlineRow.addView(resultBtn, LayoutHelper.createLinear(0, 36, 1f, 0, 0, 4, 0));
            inlineRow.addView(leaderboardBtn, LayoutHelper.createLinear(0, 36, 0.95f));

            primaryBtn.setOnClickListener(v -> {
                if (boundPayload != null && boundPayload.listener != null) {
                    boundPayload.listener.onStartOrRetake(boundPayload.test);
                }
            });
            resultBtn.setOnClickListener(v -> {
                if (boundPayload != null && boundPayload.listener != null && boundPayload.attempt != null) {
                    boundPayload.listener.onViewResult(boundPayload.test, boundPayload.attempt);
                }
            });
            leaderboardBtn.setOnClickListener(v -> {
                if (boundPayload != null && boundPayload.listener != null) {
                    boundPayload.listener.onOpenLeaderboard(boundPayload.test);
                }
            });

            updateColors();
        }

        private TextView createInlineBtn(Context context) {
            TextView tv = new TextView(context);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            tv.setTypeface(AndroidUtilities.bold());
            tv.setGravity(Gravity.CENTER);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setPadding(dp(6), 0, dp(6), 0);
            return tv;
        }

        public void bind(@NonNull Payload p) {
            this.boundPayload = p;
            this.badgeStyle = p.smartMeta.badgeStyle;
            this.hasAttempt = p.attempt != null;

            EveExamModels.ExamSummary exam = p.exam;
            EveExamModels.GeneratedTestSummary test = p.test;

            EveAdminUiChrome.bindExamAvatar(
                    avatarView, avatarDrawable, test.id, test.getDisplayTitle(),
                    test.avatarUrl, test.avatarEmoji, test.avatarColor, 40, rp);

            String authorText = EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName);
            if (!TextUtils.isEmpty(test.testNumber)) {
                authorText = authorText + " \u2022 " + test.testNumber.trim();
            }
            authorView.setText(authorText);
            EveAnimatedEmojiHelper.bindText(titleView, test.getDisplayTitle());

            String pillLabel = !TextUtils.isEmpty(p.smartMeta.badge) ? p.smartMeta.badge : "Live";
            statusPillView.setText(pillLabel);

            int qCount = test.questionCount > 0 ? test.questionCount : Math.max(1, exam.questionCount);
            int mins = Math.max(1, exam.timeLimitMinutes);
            StringBuilder specs = new StringBuilder();
            specs.append(qCount).append(" Qs \u2022 ").append(mins).append(" min \u2022 ")
                    .append(formatNegativeMarking(exam.negativeMarkingText));
            if (test.availableFromMs > System.currentTimeMillis() && !TextUtils.isEmpty(p.smartMeta.subtitle)) {
                specs.append("\n").append(p.smartMeta.subtitle);
            }
            specsView.setText(specs.toString());

            if (p.attempt != null) {
                attemptQuoteBox.setVisibility(VISIBLE);
                int pct = p.attempt.total > 0
                        ? Math.max(0, (int) Math.round((p.attempt.score * 100.0) / p.attempt.total))
                        : Math.max(0, p.attempt.getAccuracyPercent());
                String timeTaken = p.attempt.timeTakenSeconds > 0
                        ? (" \u2022 " + formatDurationCompact(p.attempt.timeTakenSeconds))
                        : "";
                attemptQuoteTitle.setText(String.format(
                        Locale.US,
                        "\u2713 Scored %s/%d (%d%%)%s",
                        formatScoreValue(p.attempt.score),
                        p.attempt.total,
                        pct,
                        timeTaken));

                EveTestResultFragment.CutoffEvaluation cutoffEval = EveTestResultFragment.evaluateCutoffStatus(
                        p.attempt.score, p.userCategory, p.categoryCutoff);
                hasCutoff = cutoffEval.hasCutoff;
                cutoffCleared = cutoffEval.cleared;
                if (cutoffEval.hasCutoff) {
                    attemptQuoteDetail.setVisibility(VISIBLE);
                    attemptQuoteDetail.setText(cutoffEval.label);
                } else if (p.attempt.timestampMs > 0L) {
                    attemptQuoteDetail.setVisibility(VISIBLE);
                    attemptQuoteDetail.setText("Completed " + formatShortDateTime(p.attempt.timestampMs));
                } else {
                    attemptQuoteDetail.setVisibility(GONE);
                }

                primaryBtn.setText("\u21BB Retake");
                resultBtn.setVisibility(VISIBLE);
                footerHintView.setText("Attempted \u2022 Tap for details");
            } else {
                attemptQuoteBox.setVisibility(GONE);
                hasCutoff = false;
                cutoffCleared = false;
                primaryBtn.setText(!test.isLive()
                        ? "\uD83D\uDCDD Draft Test"
                        : (test.availableFromMs > System.currentTimeMillis() ? "\u23F0 Preview" : "\u25B6 Start Test"));
                resultBtn.setVisibility(GONE);
                footerHintView.setText(!test.isLive() ? "Draft (Admin preview)" : "Ready to attempt");
            }

            String timeLabel = test.generatedAtMs > 0L ? formatShortTime(test.generatedAtMs) : "";
            timeView.setText(hasAttempt ? (timeLabel.isEmpty() ? "\u2713\u2713" : (timeLabel + " \u2713\u2713")) : timeLabel);

            updateColors();
        }

        @Override
        public void updateColors() {
            int bubbleBg = resolveBubbleColor(rp);
            int divider = resolveColor(Theme.key_divider, rp, 0x22000000);
            int blackText = resolveColor(Theme.key_windowBackgroundWhiteBlackText, rp, 0xFF111111);
            int grayText = resolveColor(Theme.key_windowBackgroundWhiteGrayText, rp, 0xFF6E7781);
            int timeGray = resolveColor(Theme.key_windowBackgroundWhiteGrayText3, rp, grayText);
            int accent = resolveColor(Theme.key_windowBackgroundWhiteBlueHeader, rp, 0xFF2B7CE9);
            int serviceBg = resolveServicePillColor(rp);
            int serviceFg = resolveServiceTextColor(rp);
            int green = 0xFF27B434;
            int red = resolveColor(Theme.key_text_RedRegular, rp, 0xFFD93025);

            bubblePaint.setColor(bubbleBg);
            bubble.invalidate();

            authorView.setTextColor(accent);
            titleView.setTextColor(blackText);
            specsView.setTextColor(grayText);
            footerHintView.setTextColor(grayText);
            timeView.setTextColor(hasAttempt ? green : timeGray);

            int pillColor;
            if (badgeStyle == EveExamChatRowCell.BADGE_RED) {
                pillColor = red;
            } else if (badgeStyle == EveExamChatRowCell.BADGE_GREEN) {
                pillColor = green;
            } else if (badgeStyle == EveExamChatRowCell.BADGE_BLUE) {
                pillColor = accent;
            } else {
                pillColor = grayText;
            }
            statusPillView.setTextColor(pillColor);
            statusPillView.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(pillColor, 0.13f)));

            int quoteColor = hasCutoff ? (cutoffCleared ? green : 0xFFE67E22) : green;
            attemptQuoteBox.setBackground(Theme.createRoundRectDrawable(dp(9), Theme.multAlpha(quoteColor, 0.09f)));
            attemptQuoteStripe.setBackground(Theme.createRoundRectDrawable(dp(2), quoteColor));
            attemptQuoteTitle.setTextColor(green);
            attemptQuoteDetail.setTextColor(hasCutoff ? quoteColor : grayText);

            primaryBtn.setTextColor(serviceFg);
            primaryBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(11), serviceBg, Theme.multAlpha(serviceBg, 0.75f)));
            resultBtn.setTextColor(serviceFg);
            resultBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(11), serviceBg, Theme.multAlpha(serviceBg, 0.75f)));
            leaderboardBtn.setTextColor(serviceFg);
            leaderboardBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(11), serviceBg, Theme.multAlpha(serviceBg, 0.75f)));
        }

        @Override
        public void addColorKeys(HashSet<Integer> colors) {
            colors.add(Theme.key_chat_inBubble);
            colors.add(Theme.key_windowBackgroundWhite);
            colors.add(Theme.key_divider);
            colors.add(Theme.key_windowBackgroundWhiteBlackText);
            colors.add(Theme.key_windowBackgroundWhiteGrayText);
            colors.add(Theme.key_windowBackgroundWhiteGrayText3);
            colors.add(Theme.key_windowBackgroundWhiteBlueHeader);
            colors.add(Theme.key_chat_serviceBackground);
            colors.add(Theme.key_chat_serviceText);
            colors.add(Theme.key_text_RedRegular);
        }

        public static final class Factory extends UItem.UItemFactory<MockTestChannelBubbleCell> {
            static {
                setup(new Factory());
            }

            public static UItem of(int id, @NonNull EveExamModels.GeneratedTestSummary test, @NonNull Payload payload) {
                UItem item = UItem.ofFactory(Factory.class);
                item.id = id;
                item.object = test;
                item.object2 = payload;
                return item;
            }

            @Override
            public MockTestChannelBubbleCell createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new MockTestChannelBubbleCell(context, resourcesProvider);
            }

            @Override
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
                if (item.object2 instanceof Payload) {
                    ((MockTestChannelBubbleCell) view).bind((Payload) item.object2);
                }
            }

            @Override
            public boolean equals(UItem a, UItem b) {
                if (a.object2 instanceof Payload && b.object2 instanceof Payload) {
                    return TextUtils.equals(((Payload) a.object2).test.id, ((Payload) b.object2).test.id) && a.id == b.id;
                }
                return a.id == b.id;
            }

            @Override
            public boolean contentsEquals(UItem a, UItem b) {
                return Objects.equals(a.object2, b.object2);
            }
        }
    }

    /**
     * Telegram Channel-style bottom overlay action bar matching {@code ChatActivity}'s
     * bottom channel buttons strip.
     */
    public static final class ChannelBottomActionBar extends LinearLayout {
        private final Theme.ResourcesProvider rp;
        private final View topDivider;
        private final List<TextView> buttons = new ArrayList<>();

        public ChannelBottomActionBar(@NonNull Context context, @Nullable Theme.ResourcesProvider rp) {
            super(context);
            this.rp = rp;
            setOrientation(VERTICAL);

            topDivider = new View(context);
            addView(topDivider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));
        }

        public void setActions(@NonNull List<ActionSpec> specs) {
            while (getChildCount() > 1) {
                removeViewAt(1);
            }
            buttons.clear();

            LinearLayout row = new LinearLayout(getContext());
            row.setOrientation(HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(8), dp(6), dp(8), dp(6));

            for (int i = 0; i < specs.size(); i++) {
                ActionSpec spec = specs.get(i);
                TextView btn = new TextView(getContext());
                btn.setText(spec.label);
                btn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
                btn.setTypeface(AndroidUtilities.bold());
                btn.setGravity(Gravity.CENTER);
                btn.setSingleLine(true);
                btn.setEllipsize(TextUtils.TruncateAt.END);
                btn.setPadding(dp(8), 0, dp(8), 0);
                btn.setOnClickListener(v -> {
                    if (spec.onClick != null) {
                        spec.onClick.run();
                    }
                });
                buttons.add(btn);
                int rightMargin = (i < specs.size() - 1) ? 6 : 0;
                row.addView(btn, LayoutHelper.createLinear(0, 38, 1f, 0, 0, rightMargin, 0));
            }
            addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            updateColors();
        }

        public void updateColors() {
            int panelBg = resolveColor(Theme.key_chat_messagePanelBackground, rp, 0);
            if (panelBg == 0) {
                panelBg = resolveColor(Theme.key_windowBackgroundWhite, rp, 0xFFFFFFFF);
            }
            setBackgroundColor(panelBg);
            topDivider.setBackgroundColor(resolveColor(Theme.key_divider, rp, 0x1F000000));

            int accent = resolveColor(Theme.key_windowBackgroundWhiteBlueText, rp, 0xFF2B7CE9);
            for (TextView btn : buttons) {
                btn.setTextColor(accent);
                btn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                        dp(10),
                        Theme.multAlpha(accent, 0.08f),
                        Theme.multAlpha(accent, 0.18f)));
            }
        }

        public static final class ActionSpec {
            public final String label;
            @Nullable
            public final Runnable onClick;

            public ActionSpec(@NonNull String label, @Nullable Runnable onClick) {
                this.label = label;
                this.onClick = onClick;
            }
        }
    }
}
