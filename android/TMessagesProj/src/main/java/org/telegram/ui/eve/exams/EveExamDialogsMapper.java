package org.telegram.ui.eve.exams;

import android.animation.AnimatorSet;
import android.animation.ValueAnimator;
import android.text.TextUtils;
import android.view.View;

import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.ui.Cells.DialogCell;
import org.telegram.ui.Components.CubicBezierInterpolator;

import me.vkryl.android.animator.BoolAnimator;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java data adapter mapping authoritative EVE backend ExamSummary objects
 * to original Telegram DialogCell.CustomDialog rows and search filtering.
 */
public final class EveExamDialogsMapper {

    private EveExamDialogsMapper() {
    }

    public static List<EveExamModels.ExamSummary> sortExamsByPin(List<EveExamModels.ExamSummary> source) {
        List<EveExamModels.ExamSummary> out = new ArrayList<>();
        if (source == null || source.isEmpty()) {
            return out;
        }
        for (EveExamModels.ExamSummary exam : source) {
            if (exam != null && exam.isPinned) {
                out.add(exam);
            }
        }
        for (EveExamModels.ExamSummary exam : source) {
            if (exam != null && !exam.isPinned) {
                out.add(exam);
            }
        }
        return out;
    }

    public static List<EveExamModels.ExamSummary> filterExams(
            List<EveExamModels.ExamSummary> source,
            String query) {
        if (source == null || source.isEmpty()) {
            return new ArrayList<>();
        }
        String normalized = query == null ? "" : query.trim().toLowerCase(Locale.US);
        List<EveExamModels.ExamSummary> matched = new ArrayList<>();
        for (EveExamModels.ExamSummary exam : source) {
            if (exam == null || exam.isPaused() || !exam.isMainExam()) {
                continue;
            }
            if (normalized.isEmpty()) {
                matched.add(exam);
                continue;
            }
            if (containsIgnoreCase(exam.examName, normalized)
                    || containsIgnoreCase(org.telegram.ui.eve.admin.EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName), normalized)
                    || containsIgnoreCase(exam.category, normalized)) {
                matched.add(exam);
            }
        }
        return sortExamsByPin(matched);
    }

    private static boolean containsIgnoreCase(String value, String needleLower) {
        return value != null && value.toLowerCase(Locale.US).contains(needleLower);
    }

    public static String buildExamSubtitle(EveExamModels.ExamSummary exam) {
        if (exam == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(exam.category);
        if (exam.timeLimitMinutes > 0) {
            sb.append(" • ").append(exam.timeLimitMinutes).append(" min");
        }
        if (exam.questionCount > 0) {
            sb.append(" • ").append(exam.questionCount).append(" Qs");
        }
        if (!exam.nextTestLabel.trim().isEmpty()) {
            sb.append(" • ").append(exam.nextTestLabel.trim());
        } else if (exam.liveTestCount > 0) {
            sb.append(" • ").append(exam.liveTestCount).append(exam.liveTestCount == 1 ? " test" : " tests");
        } else if (!exam.testNumber.trim().isEmpty()) {
            sb.append(" • ").append(exam.testNumber.trim());
        }
        if ("premium".equalsIgnoreCase(exam.accessRule)) {
            sb.append(" • Premium");
        } else if ("first_n_free".equalsIgnoreCase(exam.accessRule)) {
            sb.append(" • ").append(Math.max(1, exam.freeMockLimit)).append(" Free");
        }
        if (!exam.targetExamDate.trim().isEmpty()) {
            sb.append(" • ").append(exam.targetExamDate.trim());
        }
        return sb.toString();
    }

    public static int stableDialogIdForExam(String examId) {
        if (examId == null || examId.trim().isEmpty()) {
            return 1001;
        }
        int hash = examId.hashCode();
        if (hash == 0 || hash == Integer.MIN_VALUE) {
            return 1001;
        }
        return Math.abs(hash);
    }

    public static DialogCell.CustomDialog toCustomDialog(EveExamModels.ExamSummary exam) {
        DialogCell.CustomDialog custom = new DialogCell.CustomDialog();
        custom.id = stableDialogIdForExam(exam.id);
        String plainName = org.telegram.ui.eve.admin.EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName).trim();
        custom.name = plainName.isEmpty() ? "Untitled Exam" : exam.examName.trim();
        custom.message = buildExamSubtitle(exam);
        custom.unread_count = 0;
        custom.date = exam.latestTestTimestampSec;
        custom.type = 0;
        custom.verified = false;
        custom.pinned = exam.isPinned;
        custom.muted = false;
        custom.isMedia = false;
        custom.sent = -1;
        custom.avatarUrl = exam.avatarUrl;
        custom.avatarEmoji = exam.avatarEmoji;
        custom.avatarColor = exam.avatarColor;
        return custom;
    }

    public static DialogCell.CustomDialog toAnnouncementChannelDialog(
            EveExamRepository.AnnouncementChannelSummary summary) {
        DialogCell.CustomDialog custom = new DialogCell.CustomDialog();
        String rawName = summary != null && !summary.channelName.trim().isEmpty() ? summary.channelName.trim() : "Announcements";
        String plainName = org.telegram.ui.eve.admin.EveAnimatedEmojiHelper.stripMarkupToPlainText(rawName).trim();
        String name = plainName.isEmpty() ? "Announcements" : rawName;
        String rawPreview = summary != null && !summary.latestPreview.trim().isEmpty() ? summary.latestPreview.trim() : "Broadcasts & live quizzes";
        String plainPreview = org.telegram.ui.eve.admin.EveAnimatedEmojiHelper.stripMarkupToPlainText(rawPreview).trim();
        String preview = plainPreview.isEmpty() ? "Broadcasts & live quizzes" : rawPreview;
        custom.id = -90002;
        custom.name = name;
        custom.message = preview;
        custom.unread_count = summary != null ? Math.max(0, summary.unreadCount) : 0;
        custom.date = summary != null ? summary.latestTimestampSec : 0;
        custom.type = 0;
        custom.verified = true;
        custom.pinned = true;
        custom.muted = false;
        custom.isMedia = false;
        custom.sent = -1;
        custom.avatarUrl = summary != null ? summary.channelAvatarUrl : "";
        custom.avatarEmoji = summary != null ? summary.channelAvatarEmoji : "";
        custom.avatarColor = 4;
        return custom;
    }

    public static boolean hasCachedAvatarRef(DialogCell.CustomDialog dialog) {
        if (dialog == null) {
            return false;
        }
        String url = dialog.avatarUrl != null ? dialog.avatarUrl.trim() : "";
        String emoji = dialog.avatarEmoji != null ? dialog.avatarEmoji.trim() : "";
        return !url.isEmpty() || !emoji.isEmpty();
    }

    public static final class EmptyStateSpec {
        public final int iconRes;
        public final int titleRes;
        public final int helpRes;
        public final boolean autoRepeat;
        public final String errorPrefix;

        public EmptyStateSpec(int iconRes, int titleRes, int helpRes, boolean autoRepeat, String errorPrefix) {
            this.iconRes = iconRes;
            this.titleRes = titleRes;
            this.helpRes = helpRes;
            this.autoRepeat = autoRepeat;
            this.errorPrefix = errorPrefix == null ? "" : errorPrefix;
        }
    }

    public static EmptyStateSpec resolveEmptyState(
            EveExamModels.LoadState state,
            String searchQuery,
            String errorMessage) {
        boolean hasQuery = searchQuery != null && !searchQuery.trim().isEmpty();
        if (hasQuery) {
            return new EmptyStateSpec(
                    R.raw.filter_no_chats,
                    R.string.EveExamsSearchEmptyTitle,
                    R.string.EveExamsSearchEmptyHelp,
                    false,
                    "");
        }
        if (state == EveExamModels.LoadState.LOADING) {
            return new EmptyStateSpec(
                    R.raw.utyan_newborn,
                    R.string.EveExamsLoadingTitle,
                    R.string.EveExamsLoadingHelp,
                    true,
                    "");
        }
        if (state == EveExamModels.LoadState.AUTH_REQUIRED) {
            return new EmptyStateSpec(
                    R.raw.utyan_newborn,
                    R.string.EveExamsAuthTitle,
                    R.string.EveExamsAuthHelp,
                    false,
                    "");
        }
        if (state == EveExamModels.LoadState.ERROR) {
            String prefix = (errorMessage != null && !errorMessage.trim().isEmpty())
                    ? errorMessage.trim()
                    : "";
            return new EmptyStateSpec(
                    R.raw.filter_no_chats,
                    R.string.EveExamsErrorTitle,
                    R.string.EveExamsErrorHelp,
                    false,
                    prefix);
        }
        return new EmptyStateSpec(
                R.raw.filter_no_chats,
                R.string.EveExamsEmptyTitle,
                R.string.EveExamsEmptyHelp,
                false,
                "");
    }

    public interface FloatSupplier {
        float getAsFloat();
    }

    public interface IntSupplier {
        int getAsInt();
    }

    public static boolean hasSameExamAvatarsAndOrder(
            List<EveExamModels.ExamSummary> a,
            List<EveExamModels.ExamSummary> b) {
        if (a == b) return true;
        if (a == null || b == null || a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            EveExamModels.ExamSummary ea = a.get(i);
            EveExamModels.ExamSummary eb = b.get(i);
            if (ea == eb) continue;
            if (ea == null || eb == null
                    || ea.avatarColor != eb.avatarColor
                    || !TextUtils.equals(ea.id, eb.id)
                    || !TextUtils.equals(ea.avatarUrl, eb.avatarUrl)
                    || !TextUtils.equals(ea.avatarEmoji, eb.avatarEmoji)) {
                return false;
            }
        }
        return true;
    }

    public static float computeHomeSearchPageOffset(float progress, int searchFieldHeightPx, float scrollYOffset) {
        float clampedProgress = Math.max(0f, Math.min(1f, progress));
        float gap = Math.max(0f, searchFieldHeightPx + scrollYOffset);
        return -gap * clampedProgress;
    }

    public static AnimatorSet applyHomeSearchTransition(
            AnimatorSet existingAnimator,
            BoolAnimator animatorSearchVisible,
            boolean show,
            boolean animated,
            float currentProgress,
            View pageView,
            IntSupplier searchFieldHeightPx,
            FloatSupplier scrollYOffsetSupplier,
            Utilities.Callback<Float> onProgress) {
        if (existingAnimator != null) {
            existingAnimator.cancel();
        }
        if (animatorSearchVisible != null) {
            animatorSearchVisible.setValue(show, animated);
        }
        float target = show ? 1f : 0f;
        final Utilities.Callback<Float> applyProgress = p -> {
            float val = p != null ? p : 0f;
            if (onProgress != null) {
                onProgress.run(val);
            }
            if (pageView != null && searchFieldHeightPx != null && scrollYOffsetSupplier != null) {
                pageView.setTranslationY(computeHomeSearchPageOffset(
                        val, searchFieldHeightPx.getAsInt(), scrollYOffsetSupplier.getAsFloat()));
            }
        };
        if (!animated || Math.abs(currentProgress - target) < 0.001f) {
            applyProgress.run(target);
            return null;
        }
        ValueAnimator valueAnimator = ValueAnimator.ofFloat(currentProgress, target);
        valueAnimator.addUpdateListener(anim -> applyProgress.run((Float) anim.getAnimatedValue()));
        AnimatorSet set = new AnimatorSet();
        set.playTogether(valueAnimator);
        set.setDuration(show ? 200 : 180);
        set.setInterpolator(CubicBezierInterpolator.EASE_OUT);
        set.start();
        return set;
    }
}
