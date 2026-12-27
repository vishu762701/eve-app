package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.shapes.RoundRectShape;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;
import androidx.core.graphics.Insets;
import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.PagerSnapHelper;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.PhotoViewer;
import org.telegram.ui.Cells.BaseCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ButtonBounce;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.Components.RadioButton;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;

import org.telegram.ui.eve.auth.EveBackendClient;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Interactive server-backed MCQ player inside Telegram's BaseFragment architecture.
 * Provides a focused Telegram ActionBar with compact circular countdown timer,
 * 52dp horizontal question palette strip, full-width swipeable question pages with
 * per-question timer/bookmark/report controls, 4 spacious radio option tiles,
 * a 2x2 bottom action bar, and mid-test bilingual (EN <-> HI) switching.
 */
public class EveTestPlayerFragment extends BaseFragment {

    private static final String PREFS_DRAFTS = "eve_test_drafts";
    private static final String PREF_ELIM_HINT_PREFIX = "elim_hint_seen_";
    private static final String PAYLOAD_REFRESH = "refresh";
    private static final int ID_TOGGLE_LANG = 1;
    private static final int A11Y_ACTION_TOGGLE_ELIMINATE = View.generateViewId();
    private static final String[] OPTION_LETTERS = new String[] { "A", "B", "C", "D" };
    private static final String[] OPTION_LETTERS_OMR = new String[] { "A", "B", "C", "D", "E" };

    public static final int TIMER_AUTO_REVEAL_THRESHOLD_SECONDS = 300;
    public static final int TIMER_WARNING_FIVE_MIN_SECONDS = 300;
    public static final int TIMER_WARNING_ONE_MIN_SECONDS = 60;
    public static final int TIMER_LOW_TIME_THRESHOLD_SECONDS = 120;

    public enum TimerWarning {
        NONE,
        FIVE_MINUTES,
        ONE_MINUTE
    }

    public enum EliminationOutcome {
        IGNORED_INVALID,
        IGNORED_OPTION_E,
        IGNORED_STALE_QUESTION,
        BLOCKED_SELECTED,
        ELIMINATED,
        RESTORED
    }

    /**
     * Per-attempt countdown visibility and one-shot threshold warning state.
     * Never modifies the authoritative SessionTimerState deadline.
     */
    public static final class TimerUxState {
        private int timeLimitSeconds = 0;
        private boolean initialized = false;
        private boolean timerHidden = false;
        private boolean fiveMinWarningShown = false;
        private boolean oneMinWarningShown = false;

        public synchronized void configure(int timeLimitSeconds, int initialRemainingSeconds) {
            this.timeLimitSeconds = Math.max(0, timeLimitSeconds);
            int safeInitial = Math.max(0, initialRemainingSeconds);
            this.initialized = true;
            this.timerHidden = false;
            if (this.timeLimitSeconds <= 0) {
                this.fiveMinWarningShown = true;
                this.oneMinWarningShown = true;
            } else {
                // Short exams or restored sessions starting at/below a threshold must not emit obsolete alerts.
                this.fiveMinWarningShown = safeInitial <= TIMER_WARNING_FIVE_MIN_SECONDS;
                this.oneMinWarningShown = safeInitial <= TIMER_WARNING_ONE_MIN_SECONDS;
            }
        }

        public synchronized void restoreFromDraft(
                boolean savedHidden,
                boolean savedWarn5,
                boolean savedWarn1,
                int currentRemainingSeconds) {
            if (!initialized || timeLimitSeconds <= 0) {
                return;
            }
            this.fiveMinWarningShown |= savedWarn5;
            this.oneMinWarningShown |= savedWarn1;
            if (currentRemainingSeconds <= TIMER_WARNING_FIVE_MIN_SECONDS) {
                this.fiveMinWarningShown = true;
                this.timerHidden = false;
            } else {
                this.timerHidden = savedHidden;
            }
            if (currentRemainingSeconds <= TIMER_WARNING_ONE_MIN_SECONDS) {
                this.oneMinWarningShown = true;
            }
        }

        public synchronized boolean canHideTimer(int secondsLeft) {
            return initialized && timeLimitSeconds > 0 && secondsLeft > TIMER_AUTO_REVEAL_THRESHOLD_SECONDS;
        }

        public synchronized boolean isHidden() {
            return timerHidden;
        }

        public synchronized boolean isEffectivelyHidden(int secondsLeft) {
            return initialized && timeLimitSeconds > 0 && timerHidden && secondsLeft > TIMER_AUTO_REVEAL_THRESHOLD_SECONDS;
        }

        public synchronized boolean isFiveMinWarningShown() {
            return fiveMinWarningShown;
        }

        public synchronized boolean isOneMinWarningShown() {
            return oneMinWarningShown;
        }

        public synchronized boolean toggleHidden(int secondsLeft) {
            if (!canHideTimer(secondsLeft)) {
                timerHidden = false;
                return false;
            }
            timerHidden = !timerHidden;
            return timerHidden;
        }

        public synchronized boolean applyAutoRevealIfNeeded(int secondsLeft) {
            if (timerHidden && timeLimitSeconds > 0 && secondsLeft <= TIMER_AUTO_REVEAL_THRESHOLD_SECONDS) {
                timerHidden = false;
                return true;
            }
            return false;
        }

        @NonNull
        public synchronized TimerWarning evaluateTick(int secondsLeft, boolean isExpired) {
            if (!initialized || timeLimitSeconds <= 0 || isExpired || secondsLeft <= 0) {
                timerHidden = false;
                fiveMinWarningShown = true;
                oneMinWarningShown = true;
                return TimerWarning.NONE;
            }
            if (secondsLeft <= TIMER_AUTO_REVEAL_THRESHOLD_SECONDS) {
                timerHidden = false;
            }
            // Check 1-minute first so crossing multiple thresholds while inactive emits only the most urgent alert.
            if (!oneMinWarningShown && secondsLeft <= TIMER_WARNING_ONE_MIN_SECONDS) {
                oneMinWarningShown = true;
                fiveMinWarningShown = true;
                return TimerWarning.ONE_MINUTE;
            }
            if (!fiveMinWarningShown && secondsLeft <= TIMER_WARNING_FIVE_MIN_SECONDS) {
                fiveMinWarningShown = true;
                return TimerWarning.FIVE_MINUTES;
            }
            return TimerWarning.NONE;
        }
    }

    public static boolean isEliminableOptionLetter(@Nullable String letter) {
        if (letter == null) return false;
        String upper = letter.trim().toUpperCase(Locale.US);
        return "A".equals(upper) || "B".equals(upper) || "C".equals(upper) || "D".equals(upper);
    }

    /**
     * Defensively removes unsupported letters, stale question bindings, and contradictory
     * elimination entries for already-selected answers without ever discarding valid selections.
     */
    public static void reconcileEliminatedOptions(
            @Nullable Map<String, String> selectedAnswers,
            @Nullable Map<String, Set<String>> eliminatedOptions,
            @Nullable Set<String> validQuestionIds) {
        if (eliminatedOptions == null || eliminatedOptions.isEmpty()) {
            return;
        }
        java.util.Iterator<Map.Entry<String, Set<String>>> it = eliminatedOptions.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Set<String>> entry = it.next();
            String qId = entry.getKey();
            Set<String> set = entry.getValue();
            if (qId == null || qId.trim().isEmpty() || set == null || set.isEmpty()
                    || (validQuestionIds != null && !validQuestionIds.contains(qId))) {
                it.remove();
                continue;
            }
            String pickedRaw = selectedAnswers != null ? selectedAnswers.get(qId) : null;
            String pickedUpper = pickedRaw != null ? pickedRaw.trim().toUpperCase(Locale.US) : "";
            Set<String> cleaned = new HashSet<>();
            for (String raw : set) {
                if (raw == null) continue;
                String upper = raw.trim().toUpperCase(Locale.US);
                if (isEliminableOptionLetter(upper) && !upper.equals(pickedUpper)) {
                    cleaned.add(upper);
                }
            }
            if (cleaned.isEmpty()) {
                it.remove();
            } else {
                entry.setValue(cleaned);
            }
        }
    }

    @NonNull
    public static EliminationOutcome applyEliminationToggle(
            @Nullable String questionId,
            @Nullable String letter,
            @Nullable Map<String, String> selectedAnswers,
            @NonNull Map<String, Set<String>> eliminatedOptions,
            @Nullable Set<String> validQuestionIds) {
        if (questionId == null || questionId.trim().isEmpty()
                || (validQuestionIds != null && !validQuestionIds.contains(questionId))) {
            return EliminationOutcome.IGNORED_STALE_QUESTION;
        }
        if (letter == null || letter.trim().isEmpty()) {
            return EliminationOutcome.IGNORED_INVALID;
        }
        String upper = letter.trim().toUpperCase(Locale.US);
        if ("E".equals(upper)) {
            return EliminationOutcome.IGNORED_OPTION_E;
        }
        if (!isEliminableOptionLetter(upper)) {
            return EliminationOutcome.IGNORED_INVALID;
        }
        String pickedRaw = selectedAnswers != null ? selectedAnswers.get(questionId) : null;
        String pickedUpper = pickedRaw != null ? pickedRaw.trim().toUpperCase(Locale.US) : "";
        if (upper.equals(pickedUpper)) {
            // Preserve the student's selected answer and scrub any contradictory legacy elimination mark.
            Set<String> existing = eliminatedOptions.get(questionId);
            if (existing != null) {
                existing.remove(upper);
                if (existing.isEmpty()) {
                    eliminatedOptions.remove(questionId);
                }
            }
            return EliminationOutcome.BLOCKED_SELECTED;
        }
        Set<String> elim = eliminatedOptions.get(questionId);
        if (elim != null && elim.contains(upper)) {
            elim.remove(upper);
            if (elim.isEmpty()) {
                eliminatedOptions.remove(questionId);
            }
            return EliminationOutcome.RESTORED;
        }
        if (elim == null) {
            elim = new HashSet<>();
            eliminatedOptions.put(questionId, elim);
        }
        elim.add(upper);
        return EliminationOutcome.ELIMINATED;
    }

    @NonNull
    public static String buildOptionStateDescription(
            boolean isPicked, boolean isEliminated, boolean isOptionE, boolean preferHindi) {
        if (isPicked) {
            return preferHindi ? "\u091a\u092f\u0928\u093f\u0924" : "Selected";
        }
        if (!isOptionE && isEliminated) {
            return preferHindi ? "\u0939\u091f\u093e\u092f\u093e \u0917\u092f\u093e" : "Eliminated";
        }
        if (isOptionE) {
            return preferHindi ? "\u0909\u092a\u0932\u092c\u094d\u0927, \u091a\u092f\u0928\u093f\u0924 \u0928\u0939\u0940\u0902" : "Available, not selected";
        }
        return preferHindi ? "\u091a\u092f\u0928\u093f\u0924 \u0928\u0939\u0940\u0902" : "Not selected";
    }

    @NonNull
    public static String buildOptionActionLabel(
            @Nullable String letter, boolean isPicked, boolean isEliminated, boolean isOptionE, boolean preferHindi) {
        if (isOptionE || isPicked || !isEliminableOptionLetter(letter)) {
            return "";
        }
        String upper = letter.trim().toUpperCase(Locale.US);
        if (isEliminated) {
            return preferHindi
                    ? ("\u0935\u093f\u0915\u0932\u094d\u092a " + upper + " \u0935\u093e\u092a\u0938 \u0932\u093e\u090f\u0902")
                    : ("Restore option " + upper);
        }
        return preferHindi
                ? ("\u0935\u093f\u0915\u0932\u094d\u092a " + upper + " \u0939\u091f\u093e\u090f\u0902")
                : ("Eliminate option " + upper);
    }

    @NonNull
    public static String buildOptionAccessibilityDescription(
            @Nullable String letter,
            @Nullable CharSequence optionText,
            boolean isPicked,
            boolean isEliminated,
            boolean isOptionE,
            boolean preferHindi) {
        String upper = letter != null ? letter.trim().toUpperCase(Locale.US) : "";
        String cleanText = optionText != null ? optionText.toString().trim() : "";
        String state = buildOptionStateDescription(isPicked, isEliminated, isOptionE, preferHindi);
        if (isOptionE) {
            return (preferHindi ? "\u0935\u093f\u0915\u0932\u094d\u092a E. " : "Option E. ")
                    + cleanText + ", " + state;
        }
        String prefix = preferHindi ? ("\u0935\u093f\u0915\u0932\u094d\u092a " + upper + ". ") : ("Option " + upper + ". ");
        String actionHint = "";
        if (!isPicked && isEliminated) {
            actionHint = preferHindi
                    ? ". \u0935\u093e\u092a\u0938 \u0932\u093e\u0928\u0947 \u0915\u0947 \u0932\u093f\u090f \u090f\u0915\u094d\u0936\u0928 \u0916\u094b\u0932\u0947\u0902 \u092f\u093e \u0932\u0902\u092c\u0947 \u0938\u092e\u092f \u0924\u0915 \u0926\u092c\u093e\u090f\u0902"
                    : ". Use actions or long-press to restore";
        }
        return prefix + cleanText + ", " + state + actionHint;
    }

    @NonNull
    public static String buildTimerAccessibilityDescription(
            int secondsLeft, boolean hidden, boolean canHide, boolean preferHindi) {
        if (hidden) {
            return preferHindi
                    ? "\u091f\u093e\u0907\u092e\u0930 \u091b\u093f\u092a\u093e \u0939\u0948\u0964 \u0936\u0947\u0937 \u0938\u092e\u092f \u0926\u0947\u0916\u0928\u0947 \u0915\u0947 \u0932\u093f\u090f \u0921\u092c\u0932 \u091f\u0948\u092a \u0915\u0930\u0947\u0902\u0964"
                    : safeLocaleString(R.string.EveTimerHideHint, "Timer hidden. Double tap to show remaining time.");
        }
        String formatted = formatCountdownTime(secondsLeft);
        if (canHide) {
            return preferHindi
                    ? ("\u0936\u0947\u0937 \u0938\u092e\u092f, " + formatted + "\u0964 \u091f\u093e\u0907\u092e\u0930 \u091b\u093f\u092a\u093e\u0928\u0947 \u0915\u0947 \u0932\u093f\u090f \u0921\u092c\u0932 \u091f\u0948\u092a \u0915\u0930\u0947\u0902\u0964")
                    : safeLocaleFormatString(R.string.EveTimerShowHint, "Time remaining, %1$s. Double tap to hide timer.", formatted);
        }
        return preferHindi
                ? ("\u0936\u0947\u0937 \u0938\u092e\u092f, " + formatted + "\u0964 \u0905\u0902\u0924\u093f\u092e 5 \u092e\u093f\u0928\u091f \u092e\u0947\u0902 \u091f\u093e\u0907\u092e\u0930 \u0926\u093f\u0916\u093e\u0908 \u0926\u0947\u0924\u093e \u0930\u0939\u0947\u0917\u093e\u0964")
                : safeLocaleFormatString(R.string.EveTimerLockedHint, "Time remaining, %1$s. Timer stays visible in the final 5 minutes.", formatted);
    }

    private static String safeLocaleString(int resId, @NonNull String fallback) {
        try {
            String s = LocaleController.getString(resId);
            if (s != null && !s.trim().isEmpty() && !s.startsWith("LOC_ERR")) {
                return s;
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private static String safeLocaleFormatString(int resId, @NonNull String fallback, Object... args) {
        try {
            String s = LocaleController.formatString(resId, args);
            if (s != null && !s.trim().isEmpty() && !s.startsWith("LOC_ERR")) {
                return s;
            }
        } catch (Throwable ignored) {
        }
        return String.format(Locale.US, fallback, args);
    }

    private static String resolveLocalizedUiText(boolean preferHindi, int enResId, @NonNull String hiText) {
        return preferHindi ? hiText : LocaleController.getString(enResId);
    }

    private static String buildElimHintPrefsKey(@Nullable String ownerUid) {
        String safe = ownerUid != null ? ownerUid.trim() : "";
        return safe.isEmpty() ? "" : (PREF_ELIM_HINT_PREFIX + safe);
    }

    public enum PaletteState {
        UNVISITED,
        ANSWERED,
        MARKED,
        ANSWERED_AND_MARKED
    }

    public enum DetailedPaletteState {
        UNATTEMPTED,
        VISITED,
        ANSWERED,
        MARKED,
        ANSWERED_AND_MARKED
    }

    public enum QuestionPrimaryBucket {
        ANSWERED_AD,
        EXPLICIT_E,
        BLANK
    }

    public enum PaletteFilter {
        ALL,
        ANSWERED_AD,
        BLANK,
        MARKED,
        ANSWERED_AND_MARKED,
        NOT_VISITED,
        EXPLICIT_E,
        BOOKMARKED,
        INVALID
    }

    /**
     * Single immutable per-question classification shared across the W2.4B submit
     * review, full recycled question palette, and inline question palette.
     */
    public static final class PaletteItemState {
        public final int globalIdx;
        public final int questionNumber;
        public final String questionId;
        public final QuestionPrimaryBucket primaryBucket;
        public final DetailedPaletteState detailedState;
        public final boolean marked;
        public final boolean visited;
        public final boolean bookmarked;
        public final boolean current;
        public final boolean invalidSelection;
        public final boolean incompatibleOptionE;

        public PaletteItemState(
                int globalIdx,
                int questionNumber,
                @Nullable String questionId,
                QuestionPrimaryBucket primaryBucket,
                DetailedPaletteState detailedState,
                boolean marked,
                boolean visited,
                boolean bookmarked,
                boolean current,
                boolean invalidSelection,
                boolean incompatibleOptionE) {
            this.globalIdx = globalIdx;
            this.questionNumber = questionNumber;
            this.questionId = questionId != null ? questionId : "";
            this.primaryBucket = primaryBucket;
            this.detailedState = detailedState;
            this.marked = marked;
            this.visited = visited;
            this.bookmarked = bookmarked;
            this.current = current;
            this.invalidSelection = invalidSelection;
            this.incompatibleOptionE = incompatibleOptionE;
        }

        public boolean matchesFilter(@NonNull PaletteFilter filter) {
            switch (filter) {
                case ALL:
                    return true;
                case ANSWERED_AD:
                    return primaryBucket == QuestionPrimaryBucket.ANSWERED_AD;
                case BLANK:
                    return primaryBucket == QuestionPrimaryBucket.BLANK;
                case MARKED:
                    return marked;
                case ANSWERED_AND_MARKED:
                    return primaryBucket == QuestionPrimaryBucket.ANSWERED_AD && marked;
                case NOT_VISITED:
                    return !visited;
                case EXPLICIT_E:
                    return primaryBucket == QuestionPrimaryBucket.EXPLICIT_E;
                case BOOKMARKED:
                    return bookmarked;
                case INVALID:
                    return invalidSelection;
                default:
                    return true;
            }
        }

        @NonNull
        public String buildContentDescription() {
            StringBuilder sb = new StringBuilder();
            sb.append("Question ").append(questionNumber);
            if (invalidSelection) {
                sb.append(incompatibleOptionE
                        ? ", invalid Option E saved"
                        : ", invalid saved selection");
            } else if (primaryBucket == QuestionPrimaryBucket.ANSWERED_AD) {
                sb.append(", answered");
            } else if (primaryBucket == QuestionPrimaryBucket.EXPLICIT_E) {
                sb.append(", Option E selected");
            } else if (visited) {
                sb.append(", blank");
            } else {
                sb.append(", not visited");
            }
            if (marked) {
                sb.append(", marked for review");
            }
            if (bookmarked) {
                sb.append(", bookmarked");
            }
            if (current) {
                sb.append(", current question");
            }
            return sb.toString();
        }
    }

    @NonNull
    public static PaletteItemState classifyQuestionForPalette(
            int globalIdx,
            int questionNumber,
            @Nullable String questionId,
            @Nullable String rawSelection,
            boolean marked,
            boolean visited,
            boolean bookmarked,
            boolean current,
            boolean omrEnabled) {
        String upper = rawSelection != null ? rawSelection.trim().toUpperCase(Locale.US) : "";
        boolean isAD = "A".equals(upper) || "B".equals(upper) || "C".equals(upper) || "D".equals(upper);
        boolean isE = "E".equals(upper);
        boolean incompatE = isE && !omrEnabled;
        boolean invalid = (!upper.isEmpty() && !isAD && !isE) || incompatE;

        QuestionPrimaryBucket bucket;
        if (isAD) {
            bucket = QuestionPrimaryBucket.ANSWERED_AD;
        } else if (isE) {
            bucket = QuestionPrimaryBucket.EXPLICIT_E;
        } else {
            bucket = QuestionPrimaryBucket.BLANK;
        }

        DetailedPaletteState detailed = resolveDetailedPaletteState(isAD, marked, visited);
        return new PaletteItemState(
                globalIdx, questionNumber, questionId, bucket, detailed,
                marked, visited, bookmarked, current, invalid, incompatE);
    }

    @NonNull
    public static List<PaletteItemState> buildPaletteItemStates(
            @Nullable List<EveExamModels.TestQuestion> questions,
            @Nullable Map<String, String> answers,
            @Nullable Set<String> markedIds,
            @Nullable Set<String> visitedQuestionIds,
            @Nullable Set<String> bookmarks,
            int activeGlobalIdx,
            boolean omrEnabled) {
        int total = questions != null ? questions.size() : 0;
        List<PaletteItemState> items = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            EveExamModels.TestQuestion q = questions.get(i);
            String qId = q != null && q.id != null ? q.id : "";
            int qNum = q != null ? q.number : (i + 1);
            String rawSel = (!qId.isEmpty() && answers != null) ? answers.get(qId) : null;
            boolean mrk = !qId.isEmpty() && markedIds != null && markedIds.contains(qId);
            boolean vis = !qId.isEmpty() && visitedQuestionIds != null && visitedQuestionIds.contains(qId);
            boolean bmk = !qId.isEmpty() && bookmarks != null && bookmarks.contains(qId);
            items.add(classifyQuestionForPalette(i, qNum, qId, rawSel, mrk, vis, bmk, i == activeGlobalIdx, omrEnabled));
        }
        return items;
    }

    @NonNull
    public static List<Integer> filterPaletteIndices(
            @Nullable List<PaletteItemState> items,
            @NonNull PaletteFilter filter) {
        List<Integer> out = new ArrayList<>();
        if (items == null || items.isEmpty()) {
            return out;
        }
        for (int i = 0; i < items.size(); i++) {
            PaletteItemState item = items.get(i);
            if (item != null && item.matchesFilter(filter)) {
                out.add(item.globalIdx);
            }
        }
        return out;
    }

    public static int computePaletteSpanCount(int availableWidthDp, int minCellDp) {
        int cell = Math.max(44, minCellDp);
        if (availableWidthDp <= 0) {
            return 5;
        }
        return Math.max(4, Math.min(10, availableWidthDp / cell));
    }

    public static PaletteState resolvePaletteState(boolean answered, boolean marked) {
        if (answered && marked) {
            return PaletteState.ANSWERED_AND_MARKED;
        }
        if (marked) {
            return PaletteState.MARKED;
        }
        if (answered) {
            return PaletteState.ANSWERED;
        }
        return PaletteState.UNVISITED;
    }

    public static DetailedPaletteState resolveDetailedPaletteState(boolean answered, boolean marked, boolean visited) {
        if (answered && marked) {
            return DetailedPaletteState.ANSWERED_AND_MARKED;
        }
        if (marked) {
            return DetailedPaletteState.MARKED;
        }
        if (answered) {
            return DetailedPaletteState.ANSWERED;
        }
        return visited ? DetailedPaletteState.VISITED : DetailedPaletteState.UNATTEMPTED;
    }

    public static boolean isLowTimeWarning(int secondsLeft, int timeLimitSeconds) {
        return timeLimitSeconds > 0 && secondsLeft <= 120;
    }

    /**
     * Resolves initial remaining seconds while strictly preserving explicit zero for timed tests
     * and untimed (timeLimitSeconds <= 0) mode. Only substitutes timeLimitSeconds when the server
     * field is genuinely absent (hasRemainingSeconds == false).
     */
    public static int resolveInitialRemainingSeconds(
            int timeLimitSeconds,
            int serverRemainingSeconds,
            boolean hasRemainingSeconds) {
        int safeLimit = Math.max(0, timeLimitSeconds);
        if (safeLimit <= 0) {
            return 0;
        }
        if (!hasRemainingSeconds) {
            return safeLimit;
        }
        return Math.max(0, Math.min(safeLimit, serverRemainingSeconds));
    }

    /**
     * Computes conservative remaining time across process death or device reboot.
     * Uses monotonic elapsedRealtime only when same-boot continuity is verified;
     * otherwise applies wall-clock delta and locks conservatively (0 remaining)
     * when a reboot or unknown boot continuity coincides with a backward wall clock.
     * Never grants extra time above savedRemaining.
     */
    public static int computeConservativeRestoredRemainingSeconds(
            int timeLimitSeconds,
            int savedRemainingSeconds,
            long savedElapsedMs,
            long nowElapsedMs,
            long savedWallMs,
            long nowWallMs) {
        return computeConservativeRestoredRemainingSeconds(
                timeLimitSeconds,
                savedRemainingSeconds,
                savedElapsedMs,
                nowElapsedMs,
                savedWallMs,
                nowWallMs,
                -1,
                -1);
    }

    public static int computeConservativeRestoredRemainingSeconds(
            int timeLimitSeconds,
            int savedRemainingSeconds,
            long savedElapsedMs,
            long nowElapsedMs,
            long savedWallMs,
            long nowWallMs,
            int savedBootCount,
            int nowBootCount) {
        int safeLimit = Math.max(0, timeLimitSeconds);
        if (safeLimit <= 0) {
            return 0;
        }
        int clampedSaved = Math.max(0, Math.min(safeLimit, savedRemainingSeconds));
        boolean hasBootCounts = savedBootCount >= 0 && nowBootCount >= 0;
        boolean confirmedSameBoot = hasBootCounts && savedBootCount == nowBootCount;
        boolean confirmedReboot = hasBootCounts && savedBootCount != nowBootCount;
        long wallDeltaSec = (savedWallMs > 0L && nowWallMs >= savedWallMs)
                ? (nowWallMs - savedWallMs) / 1000L
                : -1L;
        if (confirmedReboot) {
            // Different boot: elapsedRealtime cannot measure downtime even if nowElapsed >= savedElapsed.
            if (wallDeltaSec < 0L) {
                return 0;
            }
            return (int) Math.max(0L, clampedSaved - wallDeltaSec);
        }
        if (confirmedSameBoot && savedElapsedMs > 0L && nowElapsedMs >= savedElapsedMs) {
            long elapsedDeltaSec = (nowElapsedMs - savedElapsedMs) / 1000L;
            return (int) Math.max(0L, clampedSaved - elapsedDeltaSec);
        }
        // Boot continuity unknown: never trust elapsedRealtime alone if wall clock jumped backward
        // or moved further forward than elapsedRealtime (which could hide a reboot with higher uptime).
        if (savedWallMs > 0L && nowWallMs < savedWallMs) {
            return 0;
        }
        long elapsedDeltaSec = (savedElapsedMs > 0L && nowElapsedMs >= savedElapsedMs)
                ? (nowElapsedMs - savedElapsedMs) / 1000L
                : -1L;
        if (elapsedDeltaSec < 0L && wallDeltaSec < 0L) {
            return 0;
        }
        long conservativeDelta = Math.max(elapsedDeltaSec, wallDeltaSec);
        return (int) Math.max(0L, clampedSaved - conservativeDelta);
    }

    private static final int BOOT_COUNT_UNINITIALIZED = Integer.MIN_VALUE;
    private static volatile int cachedBootCount = BOOT_COUNT_UNINITIALIZED;

    private static int readDeviceBootCountOffMain() {
        int cached = cachedBootCount;
        if (cached != BOOT_COUNT_UNINITIALIZED) {
            return cached;
        }
        int resolved = -1;
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                resolved = android.provider.Settings.Global.getInt(
                        ctx.getContentResolver(),
                        android.provider.Settings.Global.BOOT_COUNT,
                        -1);
            }
        } catch (Throwable ignored) {
        }
        cachedBootCount = resolved;
        return resolved;
    }

    /** Test-only helper to clear cached boot count when simulating reboot tests. */
    public static void resetCachedBootCountForTest() {
        cachedBootCount = BOOT_COUNT_UNINITIALIZED;
    }

    @NonNull
    public static String formatCountdownTime(int secondsLeft) {
        int safe = Math.max(0, secondsLeft);
        int hrs = safe / 3600;
        int mins = (safe % 3600) / 60;
        int secs = safe % 60;
        if (hrs > 0) {
            return String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs);
        }
        return String.format(Locale.US, "%02d:%02d", mins, secs);
    }

    @NonNull
    public static String formatPerQuestionTime(int totalSeconds) {
        int safe = Math.max(0, totalSeconds);
        int mins = safe / 60;
        int secs = safe % 60;
        return String.format(Locale.US, "%d:%02d", mins, secs);
    }

    public static String validateStartupSession(String attemptKey, EveExamModels.StartAttemptResult res, String error) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) {
            return "Invalid mock test identifier. Please go back and try again.";
        }
        if (error != null && !error.trim().isEmpty()) {
            return error.trim();
        }
        if (res == null) {
            return "Could not initialize test session.";
        }
        if (res.alreadySubmitted) {
            if (res.completedAttemptId != null && !res.completedAttemptId.trim().isEmpty()) {
                return "ALREADY_SUBMITTED";
            }
            return "This attempt was already submitted, but the result reference is missing.";
        }
        if (res.questions == null || res.questions.isEmpty()) {
            return "No questions are available in this test yet.";
        }
        return "";
    }

    private final EveExamModels.ExamSummary exam;
    private final EveExamModels.GeneratedTestSummary test;
    private final String attemptKey;

    private final Handler timerHandler = new Handler(Looper.getMainLooper());
    private final Map<String, String> selectedAnswers = new HashMap<>();
    private final Set<String> markedForReview = new HashSet<>();
    private final Set<String> bookmarkedIds = new HashSet<>();
    private final Set<String> visitedIds = new HashSet<>();
    private final Map<String, Integer> perQuestionSeconds = new HashMap<>();
    private final Map<String, Set<String>> eliminatedOptions = new HashMap<>();
    private final Set<String> paperQuestionIds = new HashSet<>();
    private final Map<String, String> firstSelectedAnswers = new HashMap<>();
    private final Map<String, EveExamModels.TutorCheckResult> tutorResults = new HashMap<>();
    private final Set<String> tutorInFlight = new HashSet<>();
    private static final int MAX_DIAGRAM_DIMENSION_PX = 1280;
    private static final android.util.LruCache<String, Bitmap> DIAGRAM_BITMAP_CACHE =
            new android.util.LruCache<String, Bitmap>(4 * 1024 * 1024) {
                @Override
                protected int sizeOf(String key, Bitmap value) {
                    return value != null ? value.getByteCount() : 0;
                }
            };
    private static final Set<String> DIAGRAM_IN_FLIGHT = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final ExecutorService DIAGRAM_EXECUTOR = new java.util.concurrent.ThreadPoolExecutor(
            1,
            2,
            30L,
            java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.LinkedBlockingQueue<>(24),
            r -> {
                Thread t = new Thread(r, "EveDiagramLoader");
                t.setDaemon(true);
                return t;
            },
            new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());
    private final android.os.Handler draftDebounceHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean draftSaveScheduled = false;

    private List<EveExamModels.TestQuestion> allQuestions = new ArrayList<>();
    private List<Integer> filteredIndices = new ArrayList<>();
    private List<String> sections = new ArrayList<>();
    private String selectedSection = "";

    private String clientAttemptId = "";
    private String capturedOwnerUid = "";
    private int capturedAccountSlot = -1;
    private long capturedAccountGeneration = 0L;
    @Nullable private org.telegram.ui.eve.storage.EveStorage capturedStorage;
    private long startedAtWallMs = 0L;
    private int currentQuestionIdx = 0;
    private int savedFurthestGlobalIdx = 0;
    private int furthestRevealedPos = 0;
    private int pendingRevealAnimatePos = -1;
    private int timeLimitSeconds = 0;
    private int remainingSeconds = 0;
    private long questionShownElapsedMs = 0L;
    private boolean preferHindi = true;
    private boolean omrFifthOptionEnabled = false;
    private double disqualifyBlankPct = 10.0;
    private String blankPenaltyText = "0";
    private String explicitEPenaltyText = "0";
    private String wrongPenaltyText = "0";
    private double marksPerQuestion = 1.0;
    private final Set<String> incompatibleOptionEQuestionIds = new LinkedHashSet<>();
    private final Set<String> invalidSelectionQuestionIds = new LinkedHashSet<>();

    public static String formatOptionELabel(boolean preferHindi, @Nullable String explicitEPenaltyText) {
        String cleanPenalty = explicitEPenaltyText != null ? explicitEPenaltyText.trim() : "0";
        if (EveExamModels.EffectiveMarkingRules.hasNonZeroPenaltyText(cleanPenalty)) {
            return preferHindi
                    ? "E. \u092a\u094d\u0930\u0936\u094d\u0928 \u0939\u0932 \u0928\u0939\u0940\u0902 \u0915\u093f\u092f\u093e (Question Not Attempted \u2022 \u0926\u0902\u0921 \u0905\u0928\u0941\u092a\u093e\u0924: " + cleanPenalty + " Q marks)"
                    : "E. Question Not Attempted (OMR 5th Option \u2022 penalty ratio: " + cleanPenalty + " of Q marks)";
        }
        return preferHindi
                ? "E. \u092a\u094d\u0930\u0936\u094d\u0928 \u0939\u0932 \u0928\u0939\u0940\u0902 \u0915\u093f\u092f\u093e (Question Not Attempted \u2022 0 penalty)"
                : "E. Question Not Attempted (OMR 5th Option \u2022 0 penalty)";
    }

    public static int countExplicitOptionESelections(@Nullable Map<String, String> picks) {
        if (picks == null || picks.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (String v : picks.values()) {
            if (v != null && "E".equalsIgnoreCase(v.trim())) {
                count++;
            }
        }
        return count;
    }

    public static Set<String> findIncompatibleOptionEQuestionIds(
            @Nullable Map<String, String> picks,
            boolean omrEnabled) {
        Set<String> incompatible = new LinkedHashSet<>();
        if (omrEnabled || picks == null || picks.isEmpty()) {
            return incompatible;
        }
        for (Map.Entry<String, String> entry : picks.entrySet()) {
            String key = entry.getKey();
            String val = entry.getValue();
            if (key != null && !key.trim().isEmpty() && val != null && "E".equalsIgnoreCase(val.trim())) {
                incompatible.add(key.trim());
            }
        }
        return incompatible;
    }

    public static Set<String> findInvalidAnswerQuestionIds(
            @Nullable Map<String, String> picks,
            boolean omrEnabled) {
        Set<String> invalid = new LinkedHashSet<>();
        if (picks == null || picks.isEmpty()) {
            return invalid;
        }
        for (Map.Entry<String, String> entry : picks.entrySet()) {
            String key = entry.getKey();
            String val = entry.getValue();
            if (key == null || key.trim().isEmpty() || val == null) {
                continue;
            }
            String upper = val.trim().toUpperCase(Locale.US);
            if (upper.isEmpty()) {
                continue;
            }
            boolean validAD = "A".equals(upper) || "B".equals(upper) || "C".equals(upper) || "D".equals(upper);
            boolean validE = omrEnabled && "E".equals(upper);
            if (!validAD && !validE) {
                invalid.add(key.trim());
            }
        }
        return invalid;
    }

    public static Set<String> findPaperInvalidAnswerQuestionIds(
            @Nullable List<EveExamModels.TestQuestion> questions,
            @Nullable Map<String, String> picks,
            boolean omrEnabled) {
        Set<String> invalid = new LinkedHashSet<>();
        if (questions == null || questions.isEmpty() || picks == null || picks.isEmpty()) {
            return invalid;
        }
        for (int i = 0; i < questions.size(); i++) {
            EveExamModels.TestQuestion q = questions.get(i);
            String qId = q != null && q.id != null ? q.id.trim() : "";
            if (qId.isEmpty()) {
                continue;
            }
            String val = picks.get(qId);
            if (val == null) {
                continue;
            }
            String upper = val.trim().toUpperCase(Locale.US);
            if (upper.isEmpty()) {
                continue;
            }
            boolean validAD = "A".equals(upper) || "B".equals(upper) || "C".equals(upper) || "D".equals(upper);
            boolean validE = omrEnabled && "E".equals(upper);
            if (!validAD && !validE) {
                invalid.add(qId);
            }
        }
        return invalid;
    }

    public static final class SubmitReviewSummary {
        public final int totalQuestions;
        public final int answeredADCount;
        public final int explicitECount;
        public final int completelyBlankCount;
        public final int markedForReviewCount;
        public final int answeredADAndMarkedCount;
        public final int completelyBlankAndMarkedCount;
        public final int explicitEAndMarkedCount;
        public final int notVisitedCount;
        public final int bookmarkedCount;
        public final int firstBlankGlobalIdx;
        public final int firstMarkedGlobalIdx;
        public final int firstExplicitEGlobalIdx;
        public final int firstNotVisitedGlobalIdx;
        public final int firstInvalidGlobalIdx;
        public final int invalidSelectionCount;
        public final boolean blankDisqualificationExceeded;
        public final String omrWarningText;

        public SubmitReviewSummary(
                int totalQuestions,
                int answeredADCount,
                int explicitECount,
                int completelyBlankCount,
                int markedForReviewCount,
                int answeredADAndMarkedCount,
                int completelyBlankAndMarkedCount,
                int explicitEAndMarkedCount,
                int notVisitedCount,
                int firstBlankGlobalIdx,
                int firstMarkedGlobalIdx,
                int firstExplicitEGlobalIdx,
                int firstNotVisitedGlobalIdx,
                int invalidSelectionCount,
                boolean blankDisqualificationExceeded,
                @Nullable String omrWarningText) {
            this(totalQuestions, answeredADCount, explicitECount, completelyBlankCount, markedForReviewCount,
                    answeredADAndMarkedCount, completelyBlankAndMarkedCount, explicitEAndMarkedCount, notVisitedCount,
                    0, firstBlankGlobalIdx, firstMarkedGlobalIdx, firstExplicitEGlobalIdx, firstNotVisitedGlobalIdx,
                    -1, invalidSelectionCount, blankDisqualificationExceeded, omrWarningText);
        }

        public SubmitReviewSummary(
                int totalQuestions,
                int answeredADCount,
                int explicitECount,
                int completelyBlankCount,
                int markedForReviewCount,
                int answeredADAndMarkedCount,
                int completelyBlankAndMarkedCount,
                int explicitEAndMarkedCount,
                int notVisitedCount,
                int bookmarkedCount,
                int firstBlankGlobalIdx,
                int firstMarkedGlobalIdx,
                int firstExplicitEGlobalIdx,
                int firstNotVisitedGlobalIdx,
                int firstInvalidGlobalIdx,
                int invalidSelectionCount,
                boolean blankDisqualificationExceeded,
                @Nullable String omrWarningText) {
            this.totalQuestions = totalQuestions;
            this.answeredADCount = answeredADCount;
            this.explicitECount = explicitECount;
            this.completelyBlankCount = completelyBlankCount;
            this.markedForReviewCount = markedForReviewCount;
            this.answeredADAndMarkedCount = answeredADAndMarkedCount;
            this.completelyBlankAndMarkedCount = completelyBlankAndMarkedCount;
            this.explicitEAndMarkedCount = explicitEAndMarkedCount;
            this.notVisitedCount = notVisitedCount;
            this.bookmarkedCount = bookmarkedCount;
            this.firstBlankGlobalIdx = firstBlankGlobalIdx;
            this.firstMarkedGlobalIdx = firstMarkedGlobalIdx;
            this.firstExplicitEGlobalIdx = firstExplicitEGlobalIdx;
            this.firstNotVisitedGlobalIdx = firstNotVisitedGlobalIdx;
            this.firstInvalidGlobalIdx = firstInvalidGlobalIdx;
            this.invalidSelectionCount = invalidSelectionCount;
            this.blankDisqualificationExceeded = blankDisqualificationExceeded;
            this.omrWarningText = omrWarningText != null ? omrWarningText : "";
        }
    }

    public static int countForPaletteFilter(@NonNull SubmitReviewSummary summary, @NonNull PaletteFilter filter) {
        switch (filter) {
            case ALL: return summary.totalQuestions;
            case ANSWERED_AD: return summary.answeredADCount;
            case BLANK: return summary.completelyBlankCount;
            case MARKED: return summary.markedForReviewCount;
            case ANSWERED_AND_MARKED: return summary.answeredADAndMarkedCount;
            case NOT_VISITED: return summary.notVisitedCount;
            case EXPLICIT_E: return summary.explicitECount;
            case BOOKMARKED: return summary.bookmarkedCount;
            case INVALID: return summary.invalidSelectionCount;
            default: return summary.totalQuestions;
        }
    }

    /**
     * Scaled-integer blank-disqualification check matching backend examScoring.ts:
     * unmarkedCount * 10_000 > totalQuestions * round(disqualifyBlankPct * 100).
     */
    public static boolean isOmrBlankDisqualificationExceeded(
            boolean omrEnabled,
            int totalQuestions,
            int completelyBlankCount,
            double disqualifyBlankPct) {
        if (!omrEnabled || totalQuestions <= 0 || completelyBlankCount <= 0) {
            return false;
        }
        long disqScaled = Math.round(Math.max(0.0, Math.min(100.0, disqualifyBlankPct)) * 100.0);
        return ((long) completelyBlankCount) * 10_000L > ((long) totalQuestions) * disqScaled;
    }

    @NonNull
    private static String formatCompactPercent(double value) {
        String s = String.format(Locale.US, "%.2f", value);
        while (s.contains(".") && (s.endsWith("0") || s.endsWith("."))) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    @NonNull
    public static SubmitReviewSummary buildSubmitReviewSummary(
            @Nullable List<EveExamModels.TestQuestion> questions,
            @Nullable Map<String, String> answers,
            @Nullable Set<String> markedIds,
            @Nullable Set<String> visitedQuestionIds,
            boolean omrEnabled,
            double disqualifyBlankPct,
            @Nullable String blankPenaltyText,
            @Nullable String explicitEPenaltyText) {
        return buildSubmitReviewSummary(
                questions, answers, markedIds, visitedQuestionIds, null,
                omrEnabled, disqualifyBlankPct, blankPenaltyText, explicitEPenaltyText);
    }

    @NonNull
    public static SubmitReviewSummary buildSubmitReviewSummary(
            @Nullable List<EveExamModels.TestQuestion> questions,
            @Nullable Map<String, String> answers,
            @Nullable Set<String> markedIds,
            @Nullable Set<String> visitedQuestionIds,
            @Nullable Set<String> bookmarks,
            boolean omrEnabled,
            double disqualifyBlankPct,
            @Nullable String blankPenaltyText,
            @Nullable String explicitEPenaltyText) {
        int total = questions != null ? questions.size() : 0;
        int answeredAD = 0;
        int explicitE = 0;
        int completelyBlank = 0;
        int marked = 0;
        int answeredADAndMarked = 0;
        int blankAndMarked = 0;
        int explicitEAndMarked = 0;
        int notVisited = 0;
        int bookmarkedCount = 0;
        int invalidCount = 0;
        int firstBlank = -1;
        int firstMarked = -1;
        int firstE = -1;
        int firstNotVisited = -1;
        int firstInvalid = -1;

        for (int i = 0; i < total; i++) {
            EveExamModels.TestQuestion q = questions.get(i);
            String qId = q != null && q.id != null ? q.id : "";
            int qNum = q != null ? q.number : (i + 1);
            String rawSel = (!qId.isEmpty() && answers != null) ? answers.get(qId) : null;
            boolean isMarked = !qId.isEmpty() && markedIds != null && markedIds.contains(qId);
            boolean isVisited = !qId.isEmpty() && visitedQuestionIds != null && visitedQuestionIds.contains(qId);
            boolean isBookmarked = !qId.isEmpty() && bookmarks != null && bookmarks.contains(qId);
            PaletteItemState item = classifyQuestionForPalette(
                    i, qNum, qId, rawSel, isMarked, isVisited, isBookmarked, false, omrEnabled);

            if (item.primaryBucket == QuestionPrimaryBucket.ANSWERED_AD) {
                answeredAD++;
                if (isMarked) answeredADAndMarked++;
            } else if (item.primaryBucket == QuestionPrimaryBucket.EXPLICIT_E) {
                explicitE++;
                if (isMarked) explicitEAndMarked++;
                if (firstE < 0) firstE = i;
            } else {
                completelyBlank++;
                if (isMarked) blankAndMarked++;
                if (firstBlank < 0) firstBlank = i;
            }
            if (item.invalidSelection) {
                invalidCount++;
                if (firstInvalid < 0) firstInvalid = i;
            }
            if (isMarked) {
                marked++;
                if (firstMarked < 0) firstMarked = i;
            }
            if (!isVisited) {
                notVisited++;
                if (firstNotVisited < 0) firstNotVisited = i;
            }
            if (isBookmarked) {
                bookmarkedCount++;
            }
        }

        boolean exceeded = isOmrBlankDisqualificationExceeded(omrEnabled, total, completelyBlank, disqualifyBlankPct);
        String warning = buildOmrSubmitWarningText(
                omrEnabled, total, completelyBlank, explicitE, disqualifyBlankPct, blankPenaltyText, explicitEPenaltyText);
        return new SubmitReviewSummary(
                total, answeredAD, explicitE, completelyBlank, marked,
                answeredADAndMarked, blankAndMarked, explicitEAndMarked, notVisited,
                bookmarkedCount, firstBlank, firstMarked, firstE, firstNotVisited, firstInvalid,
                invalidCount, exceeded, warning);
    }

    public static String buildOmrSubmitWarningText(
            boolean omrEnabled,
            int totalQuestions,
            int completelyBlankCount,
            int explicitECount,
            double disqualifyBlankPct,
            @Nullable String blankPenaltyText,
            @Nullable String explicitEPenaltyText) {
        if (!omrEnabled || totalQuestions <= 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        String cleanBlank = blankPenaltyText != null && !blankPenaltyText.trim().isEmpty() ? blankPenaltyText.trim() : "0";
        String cleanE = explicitEPenaltyText != null && !explicitEPenaltyText.trim().isEmpty() ? explicitEPenaltyText.trim() : "0";
        boolean hasBlankPen = EveExamModels.EffectiveMarkingRules.hasNonZeroPenaltyText(cleanBlank);
        boolean hasEPen = EveExamModels.EffectiveMarkingRules.hasNonZeroPenaltyText(cleanE);

        if (explicitECount > 0) {
            if (hasEPen) {
                sb.append(String.format(Locale.US,
                        "\n\nOption E selected on %d question(s) (penalty ratio: %s of question marks).",
                        explicitECount, cleanE));
            } else {
                sb.append(String.format(Locale.US,
                        "\n\nOption E selected on %d question(s) (0 penalty).",
                        explicitECount));
            }
        }

        double unmarkedPct = (Math.max(0, completelyBlankCount) * 100.0) / totalQuestions;
        boolean exceeded = isOmrBlankDisqualificationExceeded(omrEnabled, totalQuestions, completelyBlankCount, disqualifyBlankPct);
        String pctStr = formatCompactPercent(unmarkedPct);
        String limitStr = formatCompactPercent(disqualifyBlankPct);
        if (exceeded) {
            sb.append(String.format(Locale.US,
                    "\n\n\u26A0 OMR Disqualification Warning: %d question(s) (%s%%) are completely blank (>%s%% limit). ",
                    completelyBlankCount, pctStr, limitStr));
            if (hasBlankPen) {
                sb.append(String.format(Locale.US,
                        "Blank penalty ratio (%s of question marks) applies.",
                        cleanBlank));
            } else {
                sb.append("Disqualification limit exceeded under this paper's rules.");
            }
            if (!hasEPen) {
                sb.append(" Option E currently carries 0 penalty under this paper's rules.");
            }
        } else if (completelyBlankCount > 0 && hasBlankPen) {
            sb.append(String.format(Locale.US,
                    "\n\nNote: %d completely blank question(s) incur blank penalty ratio (%s of question marks).",
                    completelyBlankCount, cleanBlank));
            if (!hasEPen) {
                sb.append(" Option E currently carries 0 penalty under this paper's rules.");
            }
        }
        return sb.toString();
    }

    public static final class ResolvedPlayerRules {
        public final boolean omrFifthOptionEnabled;
        public final double disqualifyBlankPct;
        public final String blankPenaltyText;
        public final String explicitEPenaltyText;
        public final String wrongPenaltyText;
        public final double marksPerQuestion;

        public ResolvedPlayerRules(
                boolean omrFifthOptionEnabled,
                double disqualifyBlankPct,
                String blankPenaltyText,
                String explicitEPenaltyText,
                String wrongPenaltyText,
                double marksPerQuestion) {
            this.omrFifthOptionEnabled = omrFifthOptionEnabled;
            this.disqualifyBlankPct = disqualifyBlankPct;
            this.blankPenaltyText = blankPenaltyText;
            this.explicitEPenaltyText = explicitEPenaltyText;
            this.wrongPenaltyText = wrongPenaltyText;
            this.marksPerQuestion = marksPerQuestion;
        }
    }

    /**
     * Resolves player display rules strictly honoring explicit server false/zero values
     * and falling back to exam defaults only when the server field is genuinely absent.
     */
    public static ResolvedPlayerRules resolvePlayerRules(
            @NonNull EveExamModels.StartAttemptResult res,
            @Nullable EveExamModels.ExamSummary exam) {
        boolean omr = res.hasOmrFifthOptionFlag
                ? res.omrFifthOptionEnabled
                : (exam != null && exam.omrFifthOptionEnabled);
        double dqPct = res.hasDisqualifyBlankPctFlag
                ? res.disqualifyBlankPct
                : (exam != null && exam.disqualifyBlankPct >= 1.0 && exam.disqualifyBlankPct <= 100.0
                        ? exam.disqualifyBlankPct : 10.0);
        String blankText = res.hasBlankPenaltyFlag
                ? res.blankPenaltyText
                : (exam != null && !TextUtils.isEmpty(exam.blankPenaltyText) ? exam.blankPenaltyText.trim() : "0");
        String explicitEText = res.hasExplicitEPenaltyFlag ? res.explicitEPenaltyText : "0";
        String wrongText = res.hasWrongPenaltyFlag
                ? res.wrongPenaltyText
                : (exam != null && !TextUtils.isEmpty(exam.negativeMarkingText) ? exam.negativeMarkingText.trim() : "0");
        double mpq = res.hasMarksPerQuestionFlag
                ? res.marksPerQuestion
                : (exam != null && exam.marksPerQuestion > 0.0 ? exam.marksPerQuestion : 1.0);
        return new ResolvedPlayerRules(omr, dqPct, blankText, explicitEText, wrongText, mpq);
    }

    private boolean applyAuthoritativeMarkingRules(@NonNull EveExamModels.StartAttemptResult res) {
        if (res.hasMalformedMarkingRules) {
            String msg = !TextUtils.isEmpty(res.markingRulesError)
                    ? ("Marking rules for this test are invalid: " + res.markingRulesError)
                    : "Marking rules for this test are invalid and require administrator repair.";
            showErrorCard("Invalid Marking Rules", msg, false);
            return false;
        }
        ResolvedPlayerRules resolved = resolvePlayerRules(res, exam);
        omrFifthOptionEnabled = resolved.omrFifthOptionEnabled;
        disqualifyBlankPct = resolved.disqualifyBlankPct;
        blankPenaltyText = resolved.blankPenaltyText;
        explicitEPenaltyText = resolved.explicitEPenaltyText;
        wrongPenaltyText = resolved.wrongPenaltyText;
        marksPerQuestion = resolved.marksPerQuestion;
        incompatibleOptionEQuestionIds.clear();
        invalidSelectionQuestionIds.clear();
        return true;
    }

    /**
     * Exact deadline check independent of periodic timer callback scheduling.
     * Untimed exams (timeLimitSeconds <= 0) never expire.
     */
    public static boolean isTimedExamExpired(
            int timeLimitSeconds,
            int remainingSecondsAtAnchor,
            long anchorElapsedMs,
            long nowElapsedMs) {
        if (timeLimitSeconds <= 0) {
            return false;
        }
        if (remainingSecondsAtAnchor <= 0) {
            return true;
        }
        if (anchorElapsedMs <= 0L) {
            return false;
        }
        long elapsedMs = nowElapsedMs - anchorElapsedMs;
        if (elapsedMs < 0L) {
            return false;
        }
        return elapsedMs >= ((long) remainingSecondsAtAnchor) * 1000L;
    }

    public static final class ImmutableQuestionRef {
        public final String id;
        public final int number;

        public ImmutableQuestionRef(@Nullable String id, int number) {
            this.id = id != null ? id : "";
            this.number = number;
        }
    }

    /**
     * Deeply immutable snapshot captured once at the instant of finalization so
     * asynchronous off-main JSON serialization can never observe later mutations.
     */
    public static final class FinalizationSnapshot {
        public final String attemptKey;
        public final String clientAttemptId;
        public final String examName;
        public final String category;
        public final int accountSlot;
        public final String ownerUid;
        public final long accountGeneration;
        public final long startedAtWallMs;
        public final int remainingSecondsAtFreeze;
        public final boolean autoSubmitted;
        public final boolean expiredAtFreeze;
        public final boolean omrFifthOptionEnabled;
        public final boolean hasIncompatibleOptionE;
        public final boolean hasInvalidSelection;
        public final List<ImmutableQuestionRef> questions;
        public final Map<String, String> selectedAnswers;
        public final Set<String> bookmarkedIds;
        public final Set<String> markedForReview;
        public final Map<String, Integer> perQuestionSeconds;
        public final Map<String, String> firstSelectedAnswers;
        public final Set<String> incompatibleOptionEIds;
        public final Set<String> invalidSelectionIds;

        public FinalizationSnapshot(
                String attemptKey,
                String clientAttemptId,
                String examName,
                String category,
                int accountSlot,
                String ownerUid,
                long accountGeneration,
                long startedAtWallMs,
                int remainingSecondsAtFreeze,
                boolean autoSubmitted,
                boolean expiredAtFreeze,
                boolean omrFifthOptionEnabled,
                @Nullable List<EveExamModels.TestQuestion> rawQuestions,
                @Nullable Map<String, String> rawSelected,
                @Nullable Set<String> rawBookmarks,
                @Nullable Set<String> rawReview,
                @Nullable Map<String, Integer> rawTimes,
                @Nullable Map<String, String> rawFirstPicks,
                @Nullable Set<String> rawIncompatibleEIds) {
            this.attemptKey = attemptKey != null ? attemptKey : "";
            this.clientAttemptId = clientAttemptId != null ? clientAttemptId : "";
            this.examName = examName != null ? examName : "Test";
            this.category = category != null ? category : "General";
            this.accountSlot = accountSlot;
            this.ownerUid = ownerUid != null ? ownerUid : "";
            this.accountGeneration = accountGeneration;
            this.startedAtWallMs = startedAtWallMs;
            this.remainingSecondsAtFreeze = Math.max(0, remainingSecondsAtFreeze);
            this.autoSubmitted = autoSubmitted;
            this.expiredAtFreeze = expiredAtFreeze;
            this.omrFifthOptionEnabled = omrFifthOptionEnabled;
            List<ImmutableQuestionRef> qCopy = new ArrayList<>();
            if (rawQuestions != null) {
                for (EveExamModels.TestQuestion q : rawQuestions) {
                    if (q == null) {
                        qCopy.add(new ImmutableQuestionRef("", 0));
                    } else {
                        qCopy.add(new ImmutableQuestionRef(q.id, q.number));
                    }
                }
            }
            this.questions = java.util.Collections.unmodifiableList(qCopy);
            this.selectedAnswers = rawSelected != null
                    ? java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(rawSelected))
                    : java.util.Collections.emptyMap();
            this.bookmarkedIds = rawBookmarks != null
                    ? java.util.Collections.unmodifiableSet(new LinkedHashSet<>(rawBookmarks))
                    : java.util.Collections.emptySet();
            this.markedForReview = rawReview != null
                    ? java.util.Collections.unmodifiableSet(new LinkedHashSet<>(rawReview))
                    : java.util.Collections.emptySet();
            this.perQuestionSeconds = rawTimes != null
                    ? java.util.Collections.unmodifiableMap(new HashMap<>(rawTimes))
                    : java.util.Collections.emptyMap();
            this.firstSelectedAnswers = rawFirstPicks != null
                    ? java.util.Collections.unmodifiableMap(new HashMap<>(rawFirstPicks))
                    : java.util.Collections.emptyMap();
            this.incompatibleOptionEIds = rawIncompatibleEIds != null
                    ? java.util.Collections.unmodifiableSet(new LinkedHashSet<>(rawIncompatibleEIds))
                    : java.util.Collections.emptySet();
            this.hasIncompatibleOptionE = !this.omrFifthOptionEnabled && !this.incompatibleOptionEIds.isEmpty();
            Set<String> computedInvalid = new LinkedHashSet<>();
            for (int i = 0; i < this.questions.size(); i++) {
                ImmutableQuestionRef qr = this.questions.get(i);
                if (qr == null || qr.id == null || qr.id.trim().isEmpty()) continue;
                String val = this.selectedAnswers.get(qr.id);
                if (val == null) continue;
                String upper = val.trim().toUpperCase(Locale.US);
                if (upper.isEmpty()) continue;
                boolean validAD = "A".equals(upper) || "B".equals(upper) || "C".equals(upper) || "D".equals(upper);
                boolean validE = this.omrFifthOptionEnabled && "E".equals(upper);
                if (!validAD && !validE) {
                    computedInvalid.add(qr.id.trim());
                }
            }
            if (this.hasIncompatibleOptionE) {
                computedInvalid.addAll(this.incompatibleOptionEIds);
            }
            this.invalidSelectionIds = java.util.Collections.unmodifiableSet(computedInvalid);
            this.hasInvalidSelection = this.hasIncompatibleOptionE || !this.invalidSelectionIds.isEmpty();
        }
    }

    /**
     * Pure serializer safe to invoke on the EveStorage background serial queue.
     * Reads solely from the immutable FinalizationSnapshot.
     */
    public static JSONArray serializeFinalizationSnapshot(@NonNull FinalizationSnapshot snap) throws org.json.JSONException {
        JSONArray answersArr = new JSONArray();
        for (int i = 0; i < snap.questions.size(); i++) {
            ImmutableQuestionRef q = snap.questions.get(i);
            if (q == null || q.id == null || q.id.trim().isEmpty()) {
                throw new IllegalStateException("Missing question identifier at index " + i);
            }
            JSONObject obj = new JSONObject();
            obj.put("questionId", q.id);
            obj.put("number", q.number);
            String picked = snap.selectedAnswers.get(q.id);
            obj.put("selected", picked != null ? picked : "");
            obj.put("isBookmarked", snap.bookmarkedIds.contains(q.id));
            obj.put("markedForReview", snap.markedForReview.contains(q.id));
            Integer recorded = snap.perQuestionSeconds.get(q.id);
            obj.put("timeTakenSeconds", recorded != null ? recorded : 0);
            answersArr.put(obj);
        }
        return answersArr;
    }

    /**
     * Monotonic millisecond-precision exam deadline tracker.
     * Pause/resume transitions never reset the deadline or discard sub-second elapsed time.
     * Untimed exams (timeLimitSeconds <= 0) never expire.
     */
    public static final class SessionTimerState {
        private int timeLimitSeconds = 0;
        private long deadlineElapsedMs = 0L;
        private int fallbackRemainingSeconds = 0;
        private boolean frozen = false;
        private int frozenRemainingSeconds = 0;

        public synchronized void start(int timeLimitSeconds, int initialRemainingSeconds, long nowElapsedMs) {
            this.timeLimitSeconds = Math.max(0, timeLimitSeconds);
            this.frozen = false;
            this.frozenRemainingSeconds = 0;
            int clamped = Math.max(0, initialRemainingSeconds);
            this.fallbackRemainingSeconds = clamped;
            if (this.timeLimitSeconds <= 0) {
                this.deadlineElapsedMs = 0L;
            } else if (clamped <= 0) {
                this.deadlineElapsedMs = nowElapsedMs;
            } else {
                this.deadlineElapsedMs = nowElapsedMs + ((long) clamped) * 1000L;
            }
        }

        public synchronized void clampFromRestored(int restoredRemainingSeconds, long nowElapsedMs) {
            if (timeLimitSeconds <= 0 || frozen) {
                return;
            }
            int safe = Math.max(0, restoredRemainingSeconds);
            long candidateDeadline = safe <= 0 ? nowElapsedMs : (nowElapsedMs + ((long) safe) * 1000L);
            if (deadlineElapsedMs <= 0L || candidateDeadline < deadlineElapsedMs) {
                deadlineElapsedMs = candidateDeadline;
            }
            fallbackRemainingSeconds = Math.min(fallbackRemainingSeconds, safe);
        }

        public synchronized int freeze(boolean expiredNow, long nowElapsedMs) {
            if (!frozen) {
                frozen = true;
                if (timeLimitSeconds <= 0 || expiredNow) {
                    frozenRemainingSeconds = 0;
                } else {
                    frozenRemainingSeconds = (int) (getRemainingMillis(nowElapsedMs) / 1000L);
                }
            }
            return frozenRemainingSeconds;
        }

        public synchronized int getTimeLimitSeconds() {
            return timeLimitSeconds;
        }

        public synchronized long getDeadlineElapsedMs() {
            return deadlineElapsedMs;
        }

        public synchronized long getRemainingMillis(long nowElapsedMs) {
            if (timeLimitSeconds <= 0) {
                return 0L;
            }
            if (frozen) {
                return ((long) frozenRemainingSeconds) * 1000L;
            }
            if (deadlineElapsedMs <= 0L) {
                return ((long) Math.max(0, fallbackRemainingSeconds)) * 1000L;
            }
            return Math.max(0L, deadlineElapsedMs - nowElapsedMs);
        }

        public synchronized int getRemainingSecondsForDisplay(long nowElapsedMs) {
            if (timeLimitSeconds <= 0) {
                return 0;
            }
            long remMs = getRemainingMillis(nowElapsedMs);
            if (remMs <= 0L) {
                return 0;
            }
            return (int) Math.min(Integer.MAX_VALUE, (remMs + 999L) / 1000L);
        }

        public synchronized int getConservativeRemainingSecondsForPersistence(long nowElapsedMs) {
            if (timeLimitSeconds <= 0) {
                return 0;
            }
            return (int) (getRemainingMillis(nowElapsedMs) / 1000L);
        }

        public synchronized boolean isExpired(long nowElapsedMs) {
            if (timeLimitSeconds <= 0) {
                return false;
            }
            if (frozen) {
                return frozenRemainingSeconds <= 0;
            }
            if (deadlineElapsedMs <= 0L) {
                return fallbackRemainingSeconds <= 0;
            }
            return nowElapsedMs >= deadlineElapsedMs;
        }
    }

    public enum FinalizedDraftStatus {
        NOT_FINALIZED,
        SAVING,
        SAVED_DURABLY,
        SAVE_FAILED
    }

    public interface IdentityChecker {
        boolean matches(int accountSlot, @NonNull String ownerUid, long accountGeneration);
    }

    public static final class DraftWriteResult {
        public final long writeSeq;
        public final boolean ok;
        public final boolean staleOrCleared;
        public final String errorMessage;

        public DraftWriteResult(long writeSeq, boolean ok, boolean staleOrCleared, @Nullable String errorMessage) {
            this.writeSeq = writeSeq;
            this.ok = ok;
            this.staleOrCleared = staleOrCleared;
            this.errorMessage = errorMessage != null ? errorMessage : "";
        }
    }

    /**
     * Exact-once finalization state machine shared by manual submit, timer expiry,
     * checked finalized draft persistence, retry after failure, and race-condition tests.
     */
    public static final class FinalizationCoordinator {
        private boolean finalized = false;
        private boolean serializationInFlight = false;
        private FinalizedDraftStatus draftStatus = FinalizedDraftStatus.NOT_FINALIZED;
        private long inFlightDraftWriteSeq = -1L;
        private long confirmedDraftWriteSeq = -1L;
        private String lastDraftError = "";
        @Nullable private FinalizationSnapshot snapshot;
        @Nullable private JSONArray serializedAnswers;
        private String lastError = "";

        public synchronized boolean isFinalized() {
            return finalized;
        }

        public synchronized boolean isSerializationInFlight() {
            return serializationInFlight;
        }

        public synchronized FinalizedDraftStatus getDraftStatus() {
            return draftStatus;
        }

        public synchronized String getLastDraftError() {
            return lastDraftError;
        }

        public synchronized long getConfirmedDraftWriteSeq() {
            return confirmedDraftWriteSeq;
        }

        @Nullable
        public synchronized FinalizationSnapshot getSnapshot() {
            return snapshot;
        }

        @Nullable
        public synchronized JSONArray getSerializedAnswers() {
            return serializedAnswers;
        }

        public synchronized String getLastError() {
            return lastError;
        }

        /** Freezes the snapshot exactly once; subsequent calls return the original frozen snapshot. */
        public synchronized FinalizationSnapshot freezeOnce(@NonNull FinalizationSnapshot candidate) {
            if (!finalized || snapshot == null) {
                finalized = true;
                snapshot = candidate;
            }
            return snapshot;
        }

        public synchronized boolean tryBeginDraftSave(long writeSeq) {
            if (!finalized || snapshot == null) {
                return false;
            }
            if (draftStatus == FinalizedDraftStatus.SAVED_DURABLY || draftStatus == FinalizedDraftStatus.SAVING) {
                return false;
            }
            draftStatus = FinalizedDraftStatus.SAVING;
            inFlightDraftWriteSeq = writeSeq;
            lastDraftError = "";
            return true;
        }

        public synchronized void markDraftSaveUnavailable(@Nullable String error) {
            if (!finalized || draftStatus == FinalizedDraftStatus.SAVED_DURABLY) {
                return;
            }
            inFlightDraftWriteSeq = -1L;
            draftStatus = FinalizedDraftStatus.SAVE_FAILED;
            lastDraftError = error != null && !error.trim().isEmpty() ? error.trim() : "Storage unavailable";
        }

        /**
         * Completes an in-flight finalized draft save, ignoring stale callbacks.
         * Returns true only when this completion transitioned the coordinator state.
         */
        public synchronized boolean completeDraftSave(
                long writeSeq,
                boolean ok,
                boolean staleOrCleared,
                @Nullable String error) {
            if (draftStatus != FinalizedDraftStatus.SAVING || writeSeq != inFlightDraftWriteSeq) {
                return false;
            }
            inFlightDraftWriteSeq = -1L;
            if (ok && !staleOrCleared) {
                draftStatus = FinalizedDraftStatus.SAVED_DURABLY;
                confirmedDraftWriteSeq = writeSeq;
                lastDraftError = "";
            } else {
                draftStatus = FinalizedDraftStatus.SAVE_FAILED;
                lastDraftError = staleOrCleared
                        ? "Session or account state changed before draft could be saved."
                        : (error != null && !error.trim().isEmpty() ? error.trim() : "Could not save frozen draft.");
            }
            return true;
        }

        public synchronized boolean tryBeginSerialization() {
            if (!finalized || snapshot == null || serializedAnswers != null || serializationInFlight) {
                return false;
            }
            serializationInFlight = true;
            lastError = "";
            return true;
        }

        public synchronized void markSerializationSucceeded(@NonNull JSONArray answers) {
            serializationInFlight = false;
            serializedAnswers = answers;
            lastError = "";
        }

        public synchronized void markSerializationFailed(@Nullable String error) {
            // Never reopen finalized state or discard snapshot on serialization/storage failure.
            serializationInFlight = false;
            lastError = error != null ? error : "Serialization failed";
        }
    }

    private boolean isExamExpiredNow() {
        return sessionTimer.isExpired(SystemClock.elapsedRealtime());
    }

    /**
     * Mutation boundary guard independent of periodic timer ticks.
     * Immediately freezes an expired attempt before returning false.
     */
    private boolean guardAttemptEditable() {
        if (destroyed || finishedAttempt || attemptFinalized || submitting || finalizationCoordinator.isFinalized()) {
            return false;
        }
        if (isExamExpiredNow()) {
            performSubmit(true);
            return false;
        }
        return true;
    }

    private void showIncompatibleOptionEDialog() {
        showIncompatibleOptionEDialog(isExamExpiredNow() || attemptFinalized || finalizationCoordinator.isFinalized());
    }

    private Set<String> currentPaperInvalidIds() {
        return findPaperInvalidAnswerQuestionIds(allQuestions, selectedAnswers, omrFifthOptionEnabled);
    }

    private void syncInvalidSelectionTracking() {
        incompatibleOptionEQuestionIds.clear();
        incompatibleOptionEQuestionIds.addAll(
                findIncompatibleOptionEQuestionIds(selectedAnswers, omrFifthOptionEnabled));
        invalidSelectionQuestionIds.clear();
        invalidSelectionQuestionIds.addAll(
                findPaperInvalidAnswerQuestionIds(allQuestions, selectedAnswers, omrFifthOptionEnabled));
    }

    private boolean hasAnyInvalidDraftAnswer() {
        return (!omrFifthOptionEnabled && !incompatibleOptionEQuestionIds.isEmpty())
                || !invalidSelectionQuestionIds.isEmpty();
    }

    private void showIncompatibleOptionEDialog(boolean readOnlyExpired) {
        Activity act = getParentActivity();
        if (act == null || destroyed) return;
        Set<String> allInvalid = new LinkedHashSet<>();
        if (!omrFifthOptionEnabled) {
            allInvalid.addAll(incompatibleOptionEQuestionIds);
        }
        allInvalid.addAll(invalidSelectionQuestionIds);
        if (allInvalid.isEmpty()) return;
        final boolean onlyOptionE = !omrFifthOptionEnabled
                && !incompatibleOptionEQuestionIds.isEmpty()
                && incompatibleOptionEQuestionIds.containsAll(allInvalid);
        dismissActivePaletteDialog();
        dismissActiveSubmitDialog();
        int count = allInvalid.size();
        AlertDialog.Builder dlg = new AlertDialog.Builder(act, getResourceProvider());
        if (readOnlyExpired) {
            FinalizedDraftStatus ds = finalizationCoordinator.getDraftStatus();
            String what = onlyOptionE
                    ? "have Option E selected, but Option E is disabled for this test."
                    : "contain an unsupported saved answer option for this test.";
            if (ds == FinalizedDraftStatus.SAVING) {
                dlg.setTitle("Time Up \u2014 Saving Frozen Draft");
                dlg.setMessage(count + " question(s) in your frozen draft " + what + "\n\n"
                        + "The exam has ended and all answers are locked read-only. Your frozen draft is currently being saved on this device. "
                        + "Please wait for confirmation before leaving this screen.");
                AlertDialog dialog = dlg.create();
                dialog.setCancelable(false);
                activeSubmitDialog = dialog;
                showDialog(dialog);
                return;
            }
            if (ds != FinalizedDraftStatus.SAVED_DURABLY) {
                String reason = finalizationCoordinator.getLastDraftError();
                dlg.setTitle("Time Up \u2014 Draft Not Saved");
                dlg.setMessage(count + " question(s) in your frozen draft " + what + "\n\n"
                        + "The exam has ended and all answers are locked read-only, but your frozen draft could NOT be confirmed saved on this device"
                        + (!reason.isEmpty() ? (" (" + reason + ")") : "")
                        + ". Your saved answers were NOT removed, converted to blank, or submitted.\n\n"
                        + "Do not close this screen until the draft is saved safely.");
                dlg.setPositiveButton("Retry Save", (d, w) -> {
                    FinalizationSnapshot frozen = finalizationCoordinator.getSnapshot();
                    if (frozen != null) {
                        persistFinalizedDraftChecked(frozen, true);
                    }
                });
                dlg.setNegativeButton("Stay on Screen", null);
                AlertDialog dialog = dlg.create();
                dialog.setCancelable(false);
                activeSubmitDialog = dialog;
                showDialog(dialog);
                return;
            }
            dlg.setTitle("Time Up \u2014 Reconciliation Required");
            dlg.setMessage(count + " question(s) in your frozen draft " + what + "\n\n"
                    + "The exam has ended and all answers are locked read-only. Your original draft (owner, attempt ID, question IDs, saved answers, and timing) is confirmed saved on this device. "
                    + "Nothing was removed, converted to blank, or submitted. Authoritative backend reconciliation policy is required to finalize this attempt.");
            dlg.setPositiveButton("Back (Keep Saved Draft)", (d, w) -> finishFragment());
            AlertDialog dialog = dlg.create();
            dialog.setCancelable(false);
            activeSubmitDialog = dialog;
            showDialog(dialog);
            return;
        }
        String firstId = allInvalid.iterator().next();
        int targetIdx = -1;
        for (int i = 0; i < allQuestions.size(); i++) {
            EveExamModels.TestQuestion q = allQuestions.get(i);
            if (q != null && firstId.equals(q.id)) {
                targetIdx = i;
                break;
            }
        }
        final int jumpIdx = targetIdx;
        final int accountSlot = capturedAccountSlot;
        final String ownerUid = capturedOwnerUid;
        final long accountGen = capturedAccountGeneration;
        dlg.setTitle(onlyOptionE
                ? ("Review Saved Option E Answer" + (count > 1 ? "s" : ""))
                : ("Review Invalid Saved Answer" + (count > 1 ? "s" : "")));
        dlg.setMessage(count + " question(s) in your saved draft "
                + (onlyOptionE
                ? "have Option E selected, but Option E is disabled for this test.\n\n"
                : "contain an unsupported saved answer selection.\n\n")
                + "Your saved answers have been preserved and were NOT removed or submitted. Please clear or choose a valid option before submitting.");
        if (jumpIdx >= 0) {
            dlg.setPositiveButton("Review Question", (d, w) -> {
                if (!isSameActiveAccountAndOwner(accountSlot, ownerUid, accountGen) || destroyed) {
                    return;
                }
                if (isExamExpiredNow() || attemptFinalized || finalizationCoordinator.isFinalized()) {
                    performSubmit(true);
                    return;
                }
                navigateToReviewTarget(jumpIdx, accountSlot, ownerUid, accountGen);
            });
        }
        dlg.setNegativeButton("Back", (d, w) -> finishFragment());
        activeSubmitDialog = dlg.create();
        showDialog(activeSubmitDialog);
    }

    public static boolean resolveDefaultPreferHindi(
            @Nullable EveExamModels.ExamSummary exam,
            @Nullable String attemptKey) {
        try {
            return "hindi".equals(EveExamRepository.getInstance().resolveInitialLanguageForExam(exam, attemptKey));
        } catch (Throwable ignored) {
            return exam == null || exam.isHindiOnly() || exam.isBilingual();
        }
    }

    private static volatile EveTestPlayerFragment activePlayerInstance;

    public static boolean hasActiveAttemptInProgress() {
        EveTestPlayerFragment active = activePlayerInstance;
        return active != null && !active.destroyed && !active.finishedAttempt && !active.allQuestions.isEmpty();
    }

    public boolean isAttemptFinished() {
        return destroyed || finishedAttempt;
    }

    public boolean isAttemptActive() {
        return !destroyed && !finishedAttempt && !allQuestions.isEmpty();
    }

    private final SessionTimerState sessionTimer = new SessionTimerState();
    private final TimerUxState timerUxState = new TimerUxState();
    private final FinalizationCoordinator finalizationCoordinator = new FinalizationCoordinator();
    private boolean eliminationHintDismissed = false;
    private int lastRenderedSecondsLeft = Integer.MIN_VALUE;
    private Boolean lastRenderedTimerHidden = null;
    private Boolean lastRenderedCanHide = null;
    private Boolean lastRenderedTimerLow = null;
    @Nullable private Bulletin activeTimerBulletin;
    private boolean submitting = false;
    private boolean attemptFinalized = false;
    private boolean pendingSavedDurably = false;
    private EveExamModels.PendingSubmitState submitState = EveExamModels.PendingSubmitState.IN_PROGRESS;
    @Nullable private android.app.Dialog activeSubmitDialog;
    @Nullable private TextView activeSubmitTimerView;
    @Nullable private BottomSheet activePaletteDialog;
    @Nullable private TextView activePaletteTimerView;
    private boolean pendingOfflineSubmit = false;
    private boolean mistakeDrillMode = false;
    private boolean tutorMode = false;
    private boolean offlineAttemptMode = false;
    private final java.util.concurrent.atomic.AtomicLong startRequestSeq = new java.util.concurrent.atomic.AtomicLong(0L);
    private final java.util.concurrent.atomic.AtomicLong draftWriteSeq = new java.util.concurrent.atomic.AtomicLong(0L);
    private final java.util.concurrent.atomic.AtomicLong lastCommittedDraftSeq = new java.util.concurrent.atomic.AtomicLong(0L);
    private volatile boolean draftClearedForSession = false;
    private String drillTitle = "";
    private final List<EveExamModels.MistakeDrillItem> drillItems = new ArrayList<>();
    private final Map<String, EveExamModels.MistakeDrillItem> drillItemById = new HashMap<>();
    private ImageView paletteSheetBtn;
    private boolean finishedAttempt = false;
    private volatile boolean destroyed = false;
    private int navBarHeight = 0;
    private int programmaticTargetFilteredPos = -1;

    private SizeNotifierFrameLayout rootFrame;
    private LinearLayout mainColumn;
    private RadialProgressView loadingBar;
    private TextView statusMessageView;
    private LinearLayout errorCard;
    private TextView errorTitleView;
    private TextView errorBodyView;
    private TextView errorRetryBtn;
    private TextView errorBackBtn;
    private LinearLayout contentContainer;
    private TextView offlineBanner;
    private FrameLayout paletteStripContainer;
    private RecyclerListView inlinePaletteView;
    private PaletteAdapter inlinePaletteAdapter;
    private HorizontalScrollView sectionStripScroll;
    private LinearLayout sectionStripLayout;
    private View sectionDivider;
    private RecyclerListView questionPager;
    private LinearLayoutManager questionPagerLayoutManager;
    private PagerSnapHelper questionSnapHelper;
    private QuestionPagerAdapter questionPagerAdapter;
    private View footerDivider;
    private LinearLayout footerBar;
    private TextView reviewBtn;
    private TextView clearBtn;
    private TextView prevBtn;
    private TextView nextBtn;

    private LinearLayout timerContainer;
    private CircularTimerView circularTimerView;
    private TextView timerReadoutView;
    private ImageView timerVisibilityIcon;
    private ActionBarMenuItem langMenuItem;

    private final Runnable timerRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed || finishedAttempt || attemptFinalized || finalizationCoordinator.isFinalized()) {
                return;
            }
            if (!submitting) {
                if (sessionTimer.getTimeLimitSeconds() > 0) {
                    boolean expired = isExamExpiredNow();
                    int left = computeSecondsLeft();
                    if (expired || left <= 0) {
                        timerUxState.evaluateTick(0, true);
                        updateTimerPill(0);
                        dismissActivePaletteDialog();
                        dismissActiveSubmitDialog();
                        performSubmit(true);
                        return;
                    }
                    boolean autoRevealed = timerUxState.applyAutoRevealIfNeeded(left);
                    TimerWarning warning = timerUxState.evaluateTick(left, false);
                    updateTimerPill(left);
                    if (warning != TimerWarning.NONE) {
                        presentTimeWarning(warning, autoRevealed);
                    } else if (autoRevealed) {
                        announceTimerAutoRevealed(left);
                    }
                }
                updateVisiblePageTimer();
            }
            timerHandler.postDelayed(this, 1000L);
        }
    };

    public EveTestPlayerFragment() {
        this(null, null);
    }

    public EveTestPlayerFragment(@Nullable Bundle args) {
        super(args);
        this.exam = null;
        this.test = null;
        String argExamId = args != null ? args.getString("examId", "") : "";
        String argTestId = args != null ? args.getString("testId", "") : "";
        this.attemptKey = EveExamModels.buildAttemptKey(argExamId, argTestId);
        this.preferHindi = resolveDefaultPreferHindi(null, this.attemptKey);
    }

    public EveTestPlayerFragment(@Nullable EveExamModels.ExamSummary exam, @Nullable EveExamModels.GeneratedTestSummary test) {
        this(exam, test, resolveDefaultPreferHindi(
                exam,
                EveExamModels.buildAttemptKey(
                        exam != null ? exam.id : (test != null ? test.examId : ""),
                        test != null ? test.id : "")));
    }

    public static EveTestPlayerFragment forMistakeDrill(
            @NonNull List<EveExamModels.MistakeDrillItem> items,
            @NonNull String title,
            boolean initialPreferHindi) {
        EveTestPlayerFragment frag = new EveTestPlayerFragment(null, null, initialPreferHindi);
        frag.mistakeDrillMode = true;
        frag.drillTitle = title != null ? title.trim() : "";
        int cap = Math.min(25, items.size());
        for (int i = 0; i < cap; i++) {
            EveExamModels.MistakeDrillItem it = items.get(i);
            if (it != null && it.question != null) {
                frag.drillItems.add(it);
                frag.drillItemById.put(it.question.id, it);
            }
        }
        return frag;
    }

    public EveTestPlayerFragment(
            @Nullable EveExamModels.ExamSummary exam,
            @Nullable EveExamModels.GeneratedTestSummary test,
            boolean initialPreferHindi) {
        this(exam, test, initialPreferHindi, false);
    }

    public EveTestPlayerFragment(
            @Nullable EveExamModels.ExamSummary exam,
            @Nullable EveExamModels.GeneratedTestSummary test,
            boolean initialPreferHindi,
            boolean initialTutorMode) {
        this.exam = exam;
        this.test = test;
        this.preferHindi = (exam != null && exam.isHindiOnly()) ? true : initialPreferHindi;
        this.tutorMode = initialTutorMode && test != null && (test.isTopicWise() || test.isPyq());
        this.attemptKey = EveExamModels.buildAttemptKey(
                exam != null ? exam.id : (test != null ? test.examId : ""),
                test != null ? test.id : ""
        );
    }

    @Override
    protected boolean useSimpleActionBar() {
        return false;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    public boolean drawEdgeNavigationBar() {
        return false;
    }

    @Override
    public boolean isLightStatusBar() {
        int bg = Theme.getColor(Theme.key_windowBackgroundWhite, getResourceProvider());
        return ColorUtils.calculateLuminance(bg) > 0.7f;
    }

    @Override
    public boolean isSwipeBackEnabled(MotionEvent event) {
        return finishedAttempt || allQuestions.isEmpty();
    }

    @NonNull
    public static String resolveSafeTitle(
            @Nullable EveExamModels.ExamSummary exam,
            @Nullable EveExamModels.GeneratedTestSummary test) {
        if (test != null && !TextUtils.isEmpty(test.getDisplayTitle())) {
            return test.getDisplayTitle();
        }
        if (exam != null && !TextUtils.isEmpty(exam.examName)) {
            return exam.examName;
        }
        return "Mock Test";
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);
        if (context == null) {
            return null;
        }
        try {
            return createPlayerViewInternal(context);
        } catch (Throwable err) {
            FileLog.e("EveTestPlayerFragment createView crash guarded", err);
            return createCrashFallbackView(context, err);
        }
    }

    private View createCrashFallbackView(Context context, Throwable err) {
        Theme.ResourcesProvider rp = getResourceProvider();
        LinearLayout fallback = new LinearLayout(context);
        fallback.setOrientation(LinearLayout.VERTICAL);
        fallback.setGravity(Gravity.CENTER);
        fallback.setPadding(dp(24), dp(24), dp(24), dp(24));
        fallback.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));

        TextView title = new TextView(context);
        title.setText("Unable to open mock test");
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        title.setTypeface(AndroidUtilities.bold());
        title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        title.setGravity(Gravity.CENTER);
        fallback.addView(title, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        TextView msg = new TextView(context);
        String errMsg = err != null && !TextUtils.isEmpty(err.getMessage()) ? err.getMessage() : "Unexpected startup error while preparing test view.";
        msg.setText(errMsg);
        msg.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        msg.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
        msg.setGravity(Gravity.CENTER);
        fallback.addView(msg, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 18));

        TextView retryBtn = createActionButton(context, "Retry");
        styleActionButton(retryBtn, true, false);
        retryBtn.setOnClickListener(v -> {
            if (getParentActivity() != null) {
                try {
                    View rebuilt = createPlayerViewInternal(getParentActivity());
                    if (rebuilt != null && getParentLayout() != null) {
                        org.telegram.ui.eve.admin.EveAdminUiChrome.safePresentFragment(
                                EveTestPlayerFragment.this, new EveTestPlayerFragment(exam, test, preferHindi), true);
                    }
                } catch (Throwable t) {
                    FileLog.e("EveTestPlayerFragment fallback retry failed", t);
                }
            }
        });
        fallback.addView(retryBtn, LayoutHelper.createLinear(180, 44, 0, 0, 0, 10));

        TextView backBtn = createActionButton(context, "Go Back");
        styleActionButton(backBtn, false, false);
        backBtn.setOnClickListener(v -> finishFragment());
        fallback.addView(backBtn, LayoutHelper.createLinear(180, 44));
        fragmentView = fallback;
        return fallback;
    }

    private View createPlayerViewInternal(Context context) {
        String title = resolveSafeTitle(exam, test);
        Theme.ResourcesProvider rp = getResourceProvider();

        rootFrame = new SizeNotifierFrameLayout(context) {
            @Override
            protected void dispatchDraw(Canvas canvas) {
                super.dispatchDraw(canvas);
                if (navBarHeight > 0) {
                    AndroidUtilities.drawNavigationBarProtection(
                            canvas, this, Theme.getColor(Theme.key_windowBackgroundWhite, rp), navBarHeight);
                }
            }

            @Override
            public void updateColors() {
                super.updateColors();
                applyThemeColors();
            }
        };

        mainColumn = new LinearLayout(context);
        mainColumn.setOrientation(LinearLayout.VERTICAL);
        rootFrame.addView(mainColumn, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        loadingBar = new RadialProgressView(context, rp);
        loadingBar.setSize(dp(36));
        mainColumn.addView(loadingBar, LayoutHelper.createLinear(44, 44, Gravity.CENTER_HORIZONTAL, 0, 56, 0, 12));

        statusMessageView = new TextView(context);
        statusMessageView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        statusMessageView.setGravity(Gravity.CENTER);
        statusMessageView.setPadding(dp(24), dp(8), dp(24), dp(12));
        mainColumn.addView(statusMessageView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        errorCard = new LinearLayout(context);
        errorCard.setOrientation(LinearLayout.VERTICAL);
        errorCard.setGravity(Gravity.CENTER_HORIZONTAL);
        errorCard.setPadding(dp(20), dp(22), dp(20), dp(22));
        errorCard.setVisibility(View.GONE);
        mainColumn.addView(errorCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 20, 16, 0));

        errorTitleView = new TextView(context);
        errorTitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        errorTitleView.setTypeface(AndroidUtilities.bold());
        errorTitleView.setGravity(Gravity.CENTER);
        errorCard.addView(errorTitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        errorBodyView = new TextView(context);
        errorBodyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        errorBodyView.setGravity(Gravity.CENTER);
        errorBodyView.setLineSpacing(dp(3), 1f);
        errorCard.addView(errorBodyView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 18));

        LinearLayout errorActions = new LinearLayout(context);
        errorActions.setOrientation(LinearLayout.HORIZONTAL);
        errorActions.setGravity(Gravity.CENTER);
        errorCard.addView(errorActions, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        errorRetryBtn = createActionButton(context, "Retry");
        errorRetryBtn.setOnClickListener(v -> startTestSession());
        errorActions.addView(errorRetryBtn, LayoutHelper.createLinear(0, 44, 1f, 0, 0, 8, 0));

        errorBackBtn = createActionButton(context, "Go Back");
        errorBackBtn.setOnClickListener(v -> finishFragment());
        errorActions.addView(errorBackBtn, LayoutHelper.createLinear(0, 44, 1f, 8, 0, 0, 0));

        contentContainer = new LinearLayout(context);
        contentContainer.setOrientation(LinearLayout.VERTICAL);
        contentContainer.setVisibility(View.GONE);
        mainColumn.addView(contentContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        offlineBanner = new TextView(context);
        offlineBanner.setText("Offline mode \u2022 Answers saved locally");
        offlineBanner.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        offlineBanner.setTypeface(AndroidUtilities.bold());
        offlineBanner.setGravity(Gravity.CENTER);
        offlineBanner.setPadding(dp(16), dp(8), dp(16), dp(8));
        offlineBanner.setVisibility(View.GONE);
        offlineBanner.setOnClickListener(v -> {
            if (pendingOfflineSubmit && !submitting && !finishedAttempt) {
                performSubmit(false);
            }
        });
        contentContainer.addView(offlineBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        paletteStripContainer = new FrameLayout(context);
        contentContainer.addView(paletteStripContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 52));

        inlinePaletteView = new RecyclerListView(context, rp);
        inlinePaletteView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false));
        inlinePaletteView.setItemAnimator(null);
        inlinePaletteView.setClipToPadding(false);
        inlinePaletteView.setPadding(dp(12), dp(6), dp(52), dp(6));
        inlinePaletteView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        inlinePaletteAdapter = new PaletteAdapter();
        inlinePaletteView.setAdapter(inlinePaletteAdapter);
        paletteStripContainer.addView(inlinePaletteView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.CENTER_VERTICAL));

        paletteSheetBtn = new ImageView(context);
        paletteSheetBtn.setImageResource(R.drawable.msg_list);
        paletteSheetBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        paletteSheetBtn.setContentDescription("Question Palette & Legend");
        paletteSheetBtn.setOnClickListener(v -> showFullPaletteLegendSheet());
        paletteStripContainer.addView(paletteSheetBtn, LayoutHelper.createFrame(40, 40, Gravity.END | Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

        sectionStripScroll = new HorizontalScrollView(context);
        sectionStripScroll.setHorizontalScrollBarEnabled(false);
        sectionStripScroll.setVisibility(View.GONE);
        sectionStripLayout = new LinearLayout(context);
        sectionStripLayout.setOrientation(LinearLayout.HORIZONTAL);
        sectionStripLayout.setPadding(dp(14), dp(8), dp(14), dp(8));
        sectionStripScroll.addView(sectionStripLayout);
        contentContainer.addView(sectionStripScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        sectionDivider = new View(context);
        sectionDivider.setVisibility(View.GONE);
        contentContainer.addView(sectionDivider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));

        questionPager = new RecyclerListView(context, rp) {
            @Override
            protected boolean allowSelectChildAtPosition(float x, float y) {
                return false;
            }

            @Override
            protected boolean allowSelectChildAtPosition(View child) {
                return false;
            }
        };
        questionPager.setDisableHighlightState(true);
        questionPager.setItemAnimator(null);
        questionPager.setOverScrollMode(View.OVER_SCROLL_NEVER);
        questionPagerLayoutManager = new LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false);
        questionPager.setLayoutManager(questionPagerLayoutManager);
        questionSnapHelper = new PagerSnapHelper();
        questionSnapHelper.attachToRecyclerView(questionPager);
        questionPagerAdapter = new QuestionPagerAdapter();
        questionPager.setAdapter(questionPagerAdapter);
        questionPager.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    onQuestionPagerSettled();
                }
            }
        });
        contentContainer.addView(questionPager, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        footerDivider = new View(context);
        contentContainer.addView(footerDivider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));

        footerBar = new LinearLayout(context);
        footerBar.setOrientation(LinearLayout.VERTICAL);
        footerBar.setPadding(dp(12), dp(10), dp(12), dp(10));
        contentContainer.addView(footerBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        LinearLayout row1 = new LinearLayout(context);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        footerBar.addView(row1, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        reviewBtn = createActionButton(context, "Mark Review");
        reviewBtn.setOnClickListener(v -> toggleReviewForCurrent());
        row1.addView(reviewBtn, LayoutHelper.createLinear(0, 44, 1f, 0, 0, 6, 0));

        clearBtn = createActionButton(context, LocaleController.getString(R.string.EveClearResponse));
        clearBtn.setOnClickListener(v -> clearCurrentAnswer());
        row1.addView(clearBtn, LayoutHelper.createLinear(0, 44, 1f, 6, 0, 0, 0));

        LinearLayout row2 = new LinearLayout(context);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        footerBar.addView(row2, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        prevBtn = createActionButton(context, LocaleController.getString(R.string.EvePrevious));
        prevBtn.setOnClickListener(v -> navigateRelative(-1));
        row2.addView(prevBtn, LayoutHelper.createLinear(0, 44, 1f, 0, 0, 6, 0));

        nextBtn = createActionButton(context, "Save & Next");
        nextBtn.setOnClickListener(v -> {
            if (isLastFilteredQuestion()) {
                saveDraftAnswers();
                promptSubmitConfirmation();
            } else {
                navigateRelative(1);
            }
        });
        row2.addView(nextBtn, LayoutHelper.createLinear(0, 44, 1f, 6, 0, 0, 0));

        setupActionBar(context, title, rp);

        mainColumn.setPadding(0, AndroidUtilities.statusBarHeight + ActionBar.getCurrentActionBarHeight(), 0, 0);
        ViewCompat.setOnApplyWindowInsetsListener(rootFrame, (v, insets) -> {
            final Insets sys = AndroidUtilities.getDefaultWindowInsets(insets, false);
            navBarHeight = sys.bottom;
            mainColumn.setPadding(0, sys.top + ActionBar.getCurrentActionBarHeight(), 0, sys.bottom);
            return WindowInsetsCompat.CONSUMED;
        });

        applyThemeColors();
        updateOfflineBannerVisibility();
        fragmentView = rootFrame;
        startTestSession();
        return rootFrame;
    }

    private void setupActionBar(Context context, String title, Theme.ResourcesProvider rp) {
        if (actionBar == null) {
            actionBar = createActionBar(context);
        }
        actionBar.setAddToContainer(false);
        actionBar.setCastShadows(false);
        actionBar.setOccupyStatusBar(true);
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);

        CharSequence decodedTitle;
        try {
            decodedTitle = EveAnimatedEmojiHelper.decode(title, actionBar.getTitleFontMetricsInt());
        } catch (Throwable ignored) {
            decodedTitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(title);
        }
        actionBar.setTitle(decodedTitle);
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    onBackPressed(true);
                } else if (id == ID_TOGGLE_LANG) {
                    toggleQuestionLanguage();
                }
            }
        });

        ActionBarMenu menu = actionBar.createMenu();
        menu.removeAllViews();

        timerContainer = new LinearLayout(context);
        timerContainer.setOrientation(LinearLayout.HORIZONTAL);
        timerContainer.setGravity(Gravity.CENTER_VERTICAL);
        timerContainer.setMinimumWidth(dp(48));
        timerContainer.setPadding(dp(10), dp(4), dp(10), dp(4));
        timerContainer.setVisibility(View.GONE);
        timerContainer.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        timerContainer.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_NONE);
        timerContainer.setOnClickListener(v -> toggleTimerVisibility());
        ViewCompat.setAccessibilityDelegate(timerContainer, new AccessibilityDelegateCompat() {
            @Override
            public void onInitializeAccessibilityNodeInfo(@NonNull View host, @NonNull AccessibilityNodeInfoCompat info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                int left = computeSecondsLeft();
                boolean canHide = timerUxState.canHideTimer(left);
                boolean hidden = timerUxState.isEffectivelyHidden(left);
                if (canHide) {
                    String actionLabel = hidden
                            ? resolveLocalizedUiText(preferHindi, R.string.EveTimerActionShow, "\u091f\u093e\u0907\u092e\u0930 \u0926\u093f\u0916\u093e\u090f\u0902")
                            : resolveLocalizedUiText(preferHindi, R.string.EveTimerActionHide, "\u091f\u093e\u0907\u092e\u0930 \u091b\u093f\u092a\u093e\u090f\u0902");
                    info.addAction(new AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                            AccessibilityNodeInfoCompat.ACTION_CLICK, actionLabel));
                } else {
                    info.setClickable(false);
                    info.removeAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK);
                }
            }
        });

        circularTimerView = new CircularTimerView(context, rp);
        circularTimerView.setShowCenterText(false);
        circularTimerView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        timerContainer.addView(circularTimerView, LayoutHelper.createLinear(20, 20, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));

        timerReadoutView = new TextView(context);
        timerReadoutView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        timerReadoutView.setTypeface(AndroidUtilities.bold());
        timerReadoutView.setSingleLine(true);
        timerReadoutView.setText("00:00");
        timerReadoutView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        timerContainer.addView(timerReadoutView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));

        timerVisibilityIcon = new ImageView(context);
        timerVisibilityIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        timerVisibilityIcon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        timerContainer.addView(timerVisibilityIcon, LayoutHelper.createLinear(15, 15, Gravity.CENTER_VERTICAL, 5, 0, 0, 0));

        menu.addView(timerContainer, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 36, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

        langMenuItem = menu.addItem(ID_TOGGLE_LANG, preferHindi ? "HI" : "EN");
        if (langMenuItem.getTextView() != null) {
            langMenuItem.getTextView().setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            langMenuItem.getTextView().setPadding(dp(8), 0, dp(8), 0);
        }
        langMenuItem.setContentDescription("Switch Language");
        langMenuItem.setVisibility(View.GONE);

        AndroidUtilities.removeFromParent(actionBar);
        rootFrame.addView(actionBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.FILL_HORIZONTAL | Gravity.TOP));
    }

    private void applyThemeColors() {
        Theme.ResourcesProvider rp = getResourceProvider();
        int white = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
        int divider = Theme.getColor(Theme.key_divider, rp);
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int grayText = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);
        int selector = Theme.getColor(Theme.key_listSelector, rp);

        if (rootFrame != null) rootFrame.setBackgroundColor(white);
        if (mainColumn != null) mainColumn.setBackgroundColor(white);
        if (contentContainer != null) contentContainer.setBackgroundColor(white);
        if (actionBar != null) {
            actionBar.setBackgroundColor(white);
            actionBar.setTitleColor(black);
            actionBar.setSubtitleColor(grayText);
            actionBar.setItemsColor(black, false);
            actionBar.setItemsBackgroundColor(selector, false);
        }
        if (langMenuItem != null && langMenuItem.getTextView() != null) {
            langMenuItem.getTextView().setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4, rp));
        }
        if (loadingBar != null) loadingBar.setProgressColor(accent);
        if (statusMessageView != null) statusMessageView.setTextColor(grayText);

        if (offlineBanner != null) {
            offlineBanner.setBackgroundColor(Theme.multAlpha(orange, 0.14f));
            offlineBanner.setTextColor(orange);
        }
        if (paletteStripContainer != null) paletteStripContainer.setBackgroundColor(white);
        if (paletteSheetBtn != null) {
            paletteSheetBtn.setColorFilter(accent);
            paletteSheetBtn.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(accent, 0.12f)));
        }
        if (sectionStripScroll != null) sectionStripScroll.setBackgroundColor(white);
        if (sectionDivider != null) sectionDivider.setBackgroundColor(divider);
        if (questionPager != null) questionPager.setBackgroundColor(white);
        if (footerDivider != null) footerDivider.setBackgroundColor(divider);
        if (footerBar != null) footerBar.setBackgroundColor(white);

        if (errorCard != null) {
            errorCard.setBackground(createRoundedBorderDrawable(dp(16), white, Theme.multAlpha(divider, 0.8f), Math.max(1, dp(0.8f))));
            if (errorTitleView != null) errorTitleView.setTextColor(black);
            if (errorBodyView != null) errorBodyView.setTextColor(grayText);
            if (errorRetryBtn != null) styleActionButton(errorRetryBtn, true, false);
            if (errorBackBtn != null) styleActionButton(errorBackBtn, false, false);
        }

        if (sections.size() > 1) {
            rebuildSectionPills();
        }
        if (inlinePaletteAdapter != null) {
            inlinePaletteAdapter.notifyDataSetChanged();
        }
        if (questionPagerAdapter != null && !filteredIndices.isEmpty()) {
            questionPagerAdapter.notifyItemRangeChanged(0, filteredIndices.size(), PAYLOAD_REFRESH);
        }
        updateFooterButtons();
        lastRenderedTimerHidden = null;
        lastRenderedCanHide = null;
        lastRenderedTimerLow = null;
        lastRenderedSecondsLeft = Integer.MIN_VALUE;
        updateTimerPill(computeSecondsLeft());
    }

    private void updateOfflineBannerVisibility() {
        if (offlineBanner == null) return;
        if (attemptFinalized) {
            FinalizedDraftStatus ds = finalizationCoordinator.getDraftStatus();
            if (hasAnyInvalidDraftAnswer()) {
                if (ds == FinalizedDraftStatus.SAVING) {
                    offlineBanner.setText("Time up \u2022 Saving frozen draft on this device...");
                } else if (ds == FinalizedDraftStatus.SAVED_DURABLY) {
                    offlineBanner.setText("Time up \u2022 Frozen draft saved (reconciliation required)");
                } else {
                    offlineBanner.setText("Time up \u2022 Frozen draft NOT SAVED \u2014 tap Retry Save");
                }
                offlineBanner.setVisibility(View.VISIBLE);
                return;
            }
            if (!pendingSavedDurably) {
                if (ds == FinalizedDraftStatus.SAVING) {
                    offlineBanner.setText("Answers finalized \u2022 Saving draft on this device...");
                } else if (ds == FinalizedDraftStatus.SAVED_DURABLY) {
                    offlineBanner.setText("Draft saved on device \u2022 Submission NOT queued yet");
                } else {
                    offlineBanner.setText("Answers finalized \u2014 NOT YET SAVED on this device. Tap Retry.");
                }
                offlineBanner.setVisibility(View.VISIBLE);
                return;
            }
            if (submitState == EveExamModels.PendingSubmitState.AUTH_REQUIRED) {
                offlineBanner.setText("Answers saved on this device \u2022 Sign in with the same account to submit");
            } else if (submitState == EveExamModels.PendingSubmitState.NON_RETRYABLE_REJECTED) {
                offlineBanner.setText("Submission rejected by server \u2022 Answers preserved for review");
            } else {
                offlineBanner.setText("Answers finalized & saved on this device \u2022 Waiting to submit");
            }
            offlineBanner.setVisibility(View.VISIBLE);
            return;
        }
        if (offlineAttemptMode) {
            offlineBanner.setText("Offline download \u2022 No live server session; saved locally until submitted");
            offlineBanner.setVisibility(View.VISIBLE);
            return;
        }
        offlineBanner.setText("Offline mode \u2022 Answers saved locally");
        boolean online = true;
        try {
            online = ApplicationLoader.isNetworkOnline();
        } catch (Throwable ignored) {
            FileLog.e("EveTestPlayer: network state check failed", ignored);
        }
        offlineBanner.setVisibility(online ? View.GONE : View.VISIBLE);
    }

    private int computeSecondsLeft() {
        return sessionTimer.getRemainingSecondsForDisplay(SystemClock.elapsedRealtime());
    }

    private int getLiveSecondsForQuestion(@Nullable String questionId) {
        if (TextUtils.isEmpty(questionId)) {
            return 0;
        }
        Integer saved = perQuestionSeconds.get(questionId);
        int base = saved != null ? saved : 0;
        EveExamModels.TestQuestion active = currentQuestion();
        if (active != null && questionId.equals(active.id) && !finishedAttempt && !submitting && questionShownElapsedMs > 0L) {
            int liveDelta = (int) Math.max(0L, (SystemClock.elapsedRealtime() - questionShownElapsedMs) / 1000L);
            return base + liveDelta;
        }
        return base;
    }

    private TextView createActionButton(Context context, String label) {
        TextView tv = new TextView(context);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setPadding(dp(8), 0, dp(8), 0);
        styleActionButton(tv, false, false);
        return tv;
    }

    private static int resolveMarkedReviewColor(@Nullable Theme.ResourcesProvider rp) {
        int yellow = Theme.getColor(Theme.key_color_yellow, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);
        return ColorUtils.blendARGB(yellow, orange, 0.35f);
    }

    public static int resolveRestoredFurthestRevealedPos(int savedPos, int currentPos, int maxVisitedPos, int totalCount) {
        if (totalCount <= 0) {
            return 0;
        }
        int maxIdx = Math.max(savedPos, Math.max(currentPos, maxVisitedPos));
        return Math.max(0, Math.min(totalCount - 1, maxIdx));
    }

    private void styleActionButton(TextView tv, boolean primary, boolean activeWarning) {
        Theme.ResourcesProvider rp = getResourceProvider();
        int bgColor;
        int fgColor;
        int pressedColor;
        if (activeWarning) {
            bgColor = resolveMarkedReviewColor(rp);
            fgColor = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
            pressedColor = Theme.multAlpha(fgColor, 0.18f);
        } else if (primary) {
            bgColor = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
            fgColor = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
            pressedColor = Theme.multAlpha(fgColor, 0.18f);
        } else {
            bgColor = Theme.getColor(Theme.key_windowBackgroundGray, rp);
            fgColor = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            pressedColor = Theme.getColor(Theme.key_listSelector, rp);
        }
        tv.setTextColor(fgColor);
        tv.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(22), bgColor, pressedColor));
    }

    private static Drawable createRoundedBorderDrawable(int radiusPx, int fillColor, int strokeColor, int strokeWidthPx) {
        float[] outer = new float[] { radiusPx, radiusPx, radiusPx, radiusPx, radiusPx, radiusPx, radiusPx, radiusPx };
        ShapeDrawable fill = new ShapeDrawable(new RoundRectShape(outer, null, null));
        fill.getPaint().setColor(fillColor);
        if (strokeWidthPx <= 0 || Color.alpha(strokeColor) == 0) {
            return fill;
        }
        float innerR = Math.max(0f, radiusPx - strokeWidthPx);
        float[] inner = new float[] { innerR, innerR, innerR, innerR, innerR, innerR, innerR, innerR };
        RectF inset = new RectF(strokeWidthPx, strokeWidthPx, strokeWidthPx, strokeWidthPx);
        ShapeDrawable ring = new ShapeDrawable(new RoundRectShape(outer, inset, inner));
        ring.getPaint().setColor(strokeColor);
        return new LayerDrawable(new Drawable[] { fill, ring });
    }

    private static Drawable createRoundedBorderSelectorDrawable(
            int radiusPx, int fillColor, int strokeColor, int strokeWidthPx, int rippleColor) {
        Drawable content = createRoundedBorderDrawable(radiusPx, fillColor, strokeColor, strokeWidthPx);
        float[] radii = new float[] { radiusPx, radiusPx, radiusPx, radiusPx, radiusPx, radiusPx, radiusPx, radiusPx };
        ShapeDrawable mask = new ShapeDrawable(new RoundRectShape(radii, null, null));
        mask.getPaint().setColor(Color.WHITE);
        return new BaseCell.RippleDrawableSafe(ColorStateList.valueOf(rippleColor), content, mask);
    }

    private void showErrorCard(String title, String message, boolean showRetry) {
        if (loadingBar != null) loadingBar.setVisibility(View.GONE);
        if (statusMessageView != null) statusMessageView.setVisibility(View.GONE);
        if (contentContainer != null) contentContainer.setVisibility(View.GONE);
        if (errorCard != null) {
            errorCard.setVisibility(View.VISIBLE);
            errorTitleView.setText(!TextUtils.isEmpty(title) ? title : "Unable to Load Test");
            errorBodyView.setText(!TextUtils.isEmpty(message) ? message : "Please try again or return to the test list.");
            errorRetryBtn.setVisibility(showRetry ? View.VISIBLE : View.GONE);
            // Always reset retry button label & listener so obsolete offline-save handlers never stick.
            errorRetryBtn.setText("Retry");
            errorRetryBtn.setOnClickListener(v -> startTestSession());
        }
    }

    private void startTestSession() {
        try {
            startTestSessionInternal();
        } catch (Throwable err) {
            FileLog.e("EveTestPlayerFragment startTestSession crash guarded", err);
            showErrorCard("Could Not Start Test", err.getMessage() != null ? err.getMessage() : "Unable to start test session.", true);
        }
    }

    private void startTestSessionInternal() {
        if (destroyed || getParentActivity() == null) {
            return;
        }
        if (mistakeDrillMode) {
            if (drillItems.isEmpty()) {
                showErrorCard("No Mistakes to Drill", "All caught up! No questions are queued for practice.", false);
                return;
            }
            List<EveExamModels.TestQuestion> qs = new ArrayList<>();
            for (EveExamModels.MistakeDrillItem it : drillItems) {
                qs.add(it.question);
            }
            allQuestions = qs;
            omrFifthOptionEnabled = false;
            timeLimitSeconds = 0;
            remainingSeconds = 0;
            sessionTimer.start(0, 0, 0L);
            if (timerContainer != null) timerContainer.setVisibility(View.GONE);
            if (actionBar != null) {
                actionBar.setTitle("Mistake Drill \u2022 1/" + allQuestions.size());
                if (!TextUtils.isEmpty(drillTitle)) {
                    actionBar.setSubtitle(drillTitle);
                }
            }
            buildSections();
            applySectionFilter("");
            if (questionPagerAdapter != null) {
                questionPagerAdapter.notifyDataSetChanged();
            }
            boolean anyHindi = false;
            for (EveExamModels.TestQuestion q : allQuestions) {
                if (q.hasHindiVariant()) {
                    anyHindi = true;
                    break;
                }
            }
            if (langMenuItem != null) {
                langMenuItem.setVisibility(anyHindi ? View.VISIBLE : View.GONE);
                langMenuItem.setText(preferHindi ? "HI" : "EN");
            }
            loadingBar.setVisibility(View.GONE);
            statusMessageView.setVisibility(View.GONE);
            if (errorCard != null) errorCard.setVisibility(View.GONE);
            contentContainer.setVisibility(View.VISIBLE);
            EveExamModels.TestQuestion firstQ = currentQuestion();
            if (firstQ != null) visitedIds.add(firstQ.id);
            questionShownElapsedMs = SystemClock.elapsedRealtime();
            syncPagerAndUiAfterJump(true);
            return;
        }
        if (TextUtils.isEmpty(attemptKey)) {
            showErrorCard("Test Unavailable", "Invalid mock test identifier. Please go back and try again.", false);
            return;
        }
        capturedAccountSlot = org.telegram.messenger.UserConfig.selectedAccount;
        capturedOwnerUid = EveExamRepository.getInstance().resolveOwnerUidForAccount(capturedAccountSlot);
        capturedAccountGeneration = EveExamRepository.getInstance().resolveAccountGeneration(capturedAccountSlot);
        capturedStorage = org.telegram.ui.eve.storage.EveStorage.getInstance(capturedAccountSlot);
        if (capturedAccountSlot < 0 || capturedOwnerUid == null || capturedOwnerUid.trim().isEmpty()) {
            showErrorCard("Sign In Required", "Please sign in to start or recover this test safely.", false);
            return;
        }
        final long capturedStartSeq = startRequestSeq.incrementAndGet();
        final int initSlot = capturedAccountSlot;
        final String initOwner = capturedOwnerUid;
        final long initGen = capturedAccountGeneration;
        final org.telegram.ui.eve.storage.EveStorage initStorage = capturedStorage;
        final String sourceExamId = exam != null ? exam.id : (test != null ? test.examId : "");
        final String testId = test != null ? test.id : "";
        if (errorCard != null) errorCard.setVisibility(View.GONE);
        if (contentContainer != null) contentContainer.setVisibility(View.GONE);
        loadingBar.setVisibility(View.VISIBLE);
        statusMessageView.setVisibility(View.VISIBLE);
        statusMessageView.setText("Preparing live test session...");

        // Perform ALL pending submission, draft JSON, and offline paper reads off the UI thread
        // using the existing serial EveStorage DispatchQueue.
        initStorage.runOnStorageQueue(() -> {
            final int bootCount = readDeviceBootCountOffMain();
            final org.telegram.ui.eve.storage.EveStorage.PendingReadResult pendingRead =
                    initStorage.listPendingSubmitRecordsForOwnerAndAttemptChecked(initOwner, attemptKey);
            final LoadedDraftInfo loadedDraft = loadDraftInfoOffMain(initOwner);
            final boolean loadedElimHintDismissed = loadEliminationHintDismissedOffMain(initOwner);
            EveExamModels.StartAttemptResult offlinePaperPreloaded = null;
            boolean hasOfflinePaper = false;
            try {
                hasOfflinePaper = EveExamRepository.getInstance().hasOfflineTest(attemptKey);
                if (hasOfflinePaper && (loadedDraft.offlineAttemptMode || !isNetworkOnlineSafe())) {
                    offlinePaperPreloaded = EveExamRepository.getInstance().loadOfflineStartResult(attemptKey, sourceExamId, testId);
                }
            } catch (Throwable ignored) {
            }
            final EveExamModels.StartAttemptResult finalOfflinePaper = offlinePaperPreloaded;
            final boolean finalHasOfflinePaper = hasOfflinePaper;
            org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> {
                if (destroyed || getParentActivity() == null || capturedStartSeq != startRequestSeq.get()) {
                    return;
                }
                if (initSlot != capturedAccountSlot
                        || !initOwner.equals(capturedOwnerUid)
                        || initGen != capturedAccountGeneration
                        || !EveExamRepository.getInstance().resolveOwnerUidForAccount(initSlot).equals(initOwner)
                        || EveExamRepository.getInstance().resolveAccountGeneration(initSlot) != initGen) {
                    showErrorCard("Account Changed", "Please reopen the test for the current account.", false);
                    return;
                }
                eliminationHintDismissed = loadedElimHintDismissed;
                if (!pendingRead.ok) {
                    showErrorCard(
                            "Could Not Read Saved Submissions",
                            "Device storage could not be read safely. Please free storage space and retry.",
                            true);
                    return;
                }
                if (!pendingRead.records.isEmpty()) {
                    EveExamModels.PendingSubmitRecord matched = null;
                    if (!loadedDraft.clientAttemptId.isEmpty()) {
                        for (EveExamModels.PendingSubmitRecord rec : pendingRead.records) {
                            if (loadedDraft.clientAttemptId.equals(rec.clientAttemptId)) {
                                matched = rec;
                                break;
                            }
                        }
                    }
                    if (matched == null && pendingRead.records.size() == 1) {
                        matched = pendingRead.records.get(0);
                    }
                    if (matched == null) {
                        showPendingRecordChooser(pendingRead.records);
                        return;
                    }
                    pendingOfflineSubmit = true;
                    pendingSavedDurably = true;
                    attemptFinalized = true;
                    submitState = matched.state;
                    clientAttemptId = matched.clientAttemptId;
                    if (isNetworkOnlineSafe()) {
                        attemptPendingRecoverySubmit(matched);
                        return;
                    }
                    showPendingRecoveryDialog(matched);
                    loadingBar.setVisibility(View.GONE);
                    statusMessageView.setVisibility(View.VISIBLE);
                    statusMessageView.setText("Answers finalized and saved on this device. Waiting for connection to submit.");
                    updateOfflineBannerVisibility();
                    return;
                }
                if (loadedDraft.corrupt) {
                    showErrorCard(
                            "Saved Draft Unreadable",
                            "A saved attempt draft on this device could not be read safely. It has been preserved intact so your answers are not overwritten.",
                            false);
                    return;
                }
                // R2: Proven existing offline draft ALWAYS receives recovery priority — even after reconnect!
                if (loadedDraft.exists && loadedDraft.offlineAttemptMode) {
                    resumeExistingOfflineDraft(loadedDraft, finalHasOfflinePaper, finalOfflinePaper, bootCount);
                    return;
                }
                continueStartAfterPendingCheck(
                        capturedStartSeq, sourceExamId, testId, loadedDraft, finalOfflinePaper, bootCount);
            });
        });
    }

    private static boolean isNetworkOnlineSafe() {
        try {
            return ApplicationLoader.isNetworkOnline();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private void resumeExistingOfflineDraft(
            @NonNull LoadedDraftInfo draft,
            boolean hasOfflinePaper,
            @Nullable EveExamModels.StartAttemptResult offlinePaper,
            int nowBootCount) {
        if (!hasOfflinePaper || offlinePaper == null || offlinePaper.questions == null || offlinePaper.questions.isEmpty()) {
            showErrorCard(
                    "Offline Paper Unavailable",
                    "Your saved offline draft is preserved on this device, but the downloaded test paper is missing or unreadable. Do not overwrite it with a new online attempt.",
                    false);
            return;
        }
        if (!verifyDraftMembershipInPaper(draft, offlinePaper.questions)) {
            showErrorCard(
                    "Offline Paper Changed",
                    "Your saved offline draft references questions that do not match the current downloaded paper. Your original answers remain preserved without merging.",
                    false);
            return;
        }
        offlineAttemptMode = true;
        tutorMode = false;
        EveExamModels.StartAttemptResult stableOffline = offlinePaper.withClientAttemptId(
                !draft.clientAttemptId.isEmpty() ? draft.clientAttemptId : offlinePaper.clientAttemptId);
        applyOfflineOrOnlineStart(stableOffline, true, draft, nowBootCount);
    }

    /**
     * Proves every question ID referenced in a saved draft belongs to the loaded paper before
     * restoring answers — never merges answers into a different or replaced paper.
     */
    public static boolean verifyDraftMembershipInPaper(
            @Nullable LoadedDraftInfo draft,
            @Nullable List<EveExamModels.TestQuestion> questions) {
        if (draft == null || !draft.exists || draft.root == null) return true;
        if (questions == null || questions.isEmpty()) return false;
        Set<String> paperIds = new HashSet<>();
        for (EveExamModels.TestQuestion q : questions) {
            if (q != null && q.id != null && !q.id.trim().isEmpty()) {
                paperIds.add(q.id.trim());
            }
        }
        return checkObjectKeysInSet(draft.root.optJSONObject("picks"), paperIds)
                && checkObjectKeysInSet(draft.root.optJSONObject("times"), paperIds)
                && checkObjectKeysInSet(draft.root.optJSONObject("firstPicks"), paperIds)
                && checkArrayValuesInSet(draft.root.optJSONArray("review"), paperIds)
                && checkArrayValuesInSet(draft.root.optJSONArray("bookmarks"), paperIds)
                && checkArrayValuesInSet(draft.root.optJSONArray("visited"), paperIds);
    }

    private static boolean checkObjectKeysInSet(@Nullable JSONObject obj, @NonNull Set<String> allowed) {
        if (obj == null) return true;
        JSONArray names = obj.names();
        if (names == null) return true;
        for (int i = 0; i < names.length(); i++) {
            String k = names.optString(i, "").trim();
            if (!k.isEmpty() && !allowed.contains(k)) return false;
        }
        return true;
    }

    private static boolean checkArrayValuesInSet(@Nullable JSONArray arr, @NonNull Set<String> allowed) {
        if (arr == null) return true;
        for (int i = 0; i < arr.length(); i++) {
            String v = arr.optString(i, "").trim();
            if (!v.isEmpty() && !"null".equalsIgnoreCase(v) && !allowed.contains(v)) return false;
        }
        return true;
    }

    private void showPendingRecordChooser(@NonNull List<EveExamModels.PendingSubmitRecord> records) {
        Activity act = getParentActivity();
        if (act == null) {
            return;
        }
        loadingBar.setVisibility(View.GONE);
        statusMessageView.setVisibility(View.VISIBLE);
        statusMessageView.setText("Multiple saved submissions found. Choose which attempt to recover.");
        BottomSheet.Builder builder = new BottomSheet.Builder(act, false, getResourceProvider());
        builder.setTitle("Choose Saved Submission", true);
        CharSequence[] items = new CharSequence[records.size()];
        for (int i = 0; i < records.size(); i++) {
            EveExamModels.PendingSubmitRecord rec = records.get(i);
            String shortId = rec.clientAttemptId.length() > 8
                    ? rec.clientAttemptId.substring(0, 8)
                    : rec.clientAttemptId;
            String dateStr = new java.text.SimpleDateFormat("dd MMM HH:mm", Locale.US)
                    .format(new java.util.Date(rec.updatedAtMs > 0L ? rec.updatedAtMs : rec.createdAtMs));
            items[i] = "Attempt " + shortId + " \u2022 " + dateStr + " (" + rec.state.name() + ")";
        }
        builder.setItems(items, (d, which) -> {
            if (which >= 0 && which < records.size()) {
                EveExamModels.PendingSubmitRecord chosen = records.get(which);
                pendingOfflineSubmit = true;
                pendingSavedDurably = true;
                attemptFinalized = true;
                submitState = chosen.state;
                clientAttemptId = chosen.clientAttemptId;
                boolean online = true;
                try {
                    online = ApplicationLoader.isNetworkOnline();
                } catch (Throwable ignored) {
                }
                if (online) {
                    attemptPendingRecoverySubmit(chosen);
                } else {
                    showPendingRecoveryDialog(chosen);
                }
            }
        });
        showDialog(builder.create());
    }

    private void continueStartAfterPendingCheck(
            long capturedStartSeq,
            @NonNull String sourceExamId,
            @NonNull String testId,
            @NonNull LoadedDraftInfo loadedDraft,
            @Nullable EveExamModels.StartAttemptResult preloadedOffline,
            int nowBootCount) {
        if (destroyed || getParentActivity() == null || capturedStartSeq != startRequestSeq.get()) {
            return;
        }
        final String draftAttemptId = loadedDraft.clientAttemptId;
        final int capSlot = capturedAccountSlot;
        final String capOwner = capturedOwnerUid;
        final long capGen = capturedAccountGeneration;
        if (!isNetworkOnlineSafe() && preloadedOffline != null && !preloadedOffline.questions.isEmpty()) {
            offlineAttemptMode = true;
            tutorMode = false;
            applyOfflineOrOnlineStart(preloadedOffline, true, loadedDraft, nowBootCount);
            return;
        }

        EveExamRepository.getInstance().startOrResumeAttempt(attemptKey, sourceExamId, testId, draftAttemptId, (res, err) -> {
            if (destroyed || getParentActivity() == null || capturedStartSeq != startRequestSeq.get()) {
                return;
            }
            if (capSlot != capturedAccountSlot
                    || !capOwner.equals(capturedOwnerUid)
                    || capGen != capturedAccountGeneration
                    || !EveExamRepository.getInstance().resolveOwnerUidForAccount(capSlot).equals(capOwner)
                    || EveExamRepository.getInstance().resolveAccountGeneration(capSlot) != capGen) {
                showErrorCard("Account Changed", "Please reopen the test for the current account.", false);
                return;
            }
            try {
                updateOfflineBannerVisibility();
                String guard = validateStartupSession(attemptKey, res, err);
                if ("ALREADY_SUBMITTED".equals(guard)) {
                    if (!draftAttemptId.isEmpty()) {
                        clearSavedDraftIfMatchingAsync(capOwner, attemptKey, draftAttemptId);
                    }
                    openExistingSubmittedAttempt(res.completedAttemptId);
                    return;
                }
                if (!guard.isEmpty()) {
                    if (res == null && preloadedOffline != null && !preloadedOffline.questions.isEmpty() && !loadedDraft.exists) {
                        offlineAttemptMode = true;
                        tutorMode = false;
                        applyOfflineOrOnlineStart(preloadedOffline, true, loadedDraft, nowBootCount);
                        return;
                    }
                    boolean canRetry = res == null || !res.alreadySubmitted;
                    String title = (res != null && res.questions != null && res.questions.isEmpty())
                            ? "No Questions Available"
                            : "Could Not Start Test";
                    showErrorCard(title, guard, canRetry);
                    return;
                }

                List<EveExamModels.TestQuestion> cleanQuestions = new ArrayList<>();
                for (EveExamModels.TestQuestion q : res.questions) {
                    if (q != null) {
                        cleanQuestions.add(q);
                    }
                }
                if (cleanQuestions.isEmpty()) {
                    showErrorCard("No Questions Available", "No valid questions were found for this test.", false);
                    return;
                }

                String serverCid = res.clientAttemptId != null ? res.clientAttemptId.trim() : "";
                // R2: If an unfinished local draft exists for a DIFFERENT server session ID,
                // never silently overwrite or discard it!
                if (loadedDraft.exists && !draftAttemptId.isEmpty() && !serverCid.isEmpty() && !draftAttemptId.equals(serverCid)) {
                    showSessionConflictDialog(loadedDraft, res, cleanQuestions, nowBootCount);
                    return;
                }

                if (!applyAuthoritativeMarkingRules(res)) {
                    return;
                }
                clientAttemptId = serverCid;
                startedAtWallMs = res.startedAtMs > 0L ? res.startedAtMs : System.currentTimeMillis();
                allQuestions = cleanQuestions;
                rebuildPaperQuestionIds();
                activePlayerInstance = this;
                timeLimitSeconds = Math.max(0, res.timeLimitSeconds);
                remainingSeconds = resolveInitialRemainingSeconds(
                        timeLimitSeconds, res.remainingSeconds, res.hasRemainingSeconds);
                sessionTimer.start(timeLimitSeconds, remainingSeconds, SystemClock.elapsedRealtime());
                timerUxState.configure(timeLimitSeconds, remainingSeconds);

                applyLoadedDraft(loadedDraft, nowBootCount);
                revealStartedPaper(false);
            } catch (Throwable callbackErr) {
                FileLog.e("EveTestPlayerFragment start callback crash guarded", callbackErr);
                showErrorCard("Could Not Start Test", "Malformed question data received. Please retry or go back.", true);
            }
        });
    }

    private void showSessionConflictDialog(
            @NonNull LoadedDraftInfo oldDraft,
            @NonNull EveExamModels.StartAttemptResult newServerRes,
            @NonNull List<EveExamModels.TestQuestion> cleanQuestions,
            int nowBootCount) {
        Activity act = getParentActivity();
        if (act == null || destroyed) return;
        dismissActiveSubmitDialog();
        AlertDialog.Builder dlg = new AlertDialog.Builder(act, getResourceProvider());
        dlg.setTitle("Previous Draft Preserved");
        dlg.setMessage("Your device has saved answers from an earlier session that no longer matches the live server session.\n\nYour earlier draft will NOT be merged or deleted automatically.");
        dlg.setPositiveButton("Back (Keep Draft)", (d, w) -> finishFragment());
        dlg.setNegativeButton("Archive & Start New", (d, w) -> {
            final int capSlot = capturedAccountSlot;
            final String capOwner = capturedOwnerUid;
            final long capGen = capturedAccountGeneration;
            final org.telegram.ui.eve.storage.EveStorage qStorage = capturedStorage;
            if (qStorage == null || capOwner.isEmpty()) {
                return;
            }
            qStorage.runOnStorageQueue(() -> {
                archiveConflictingDraftOffMain(capOwner, attemptKey, oldDraft);
                org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed || getParentActivity() == null
                            || capSlot != capturedAccountSlot
                            || !capOwner.equals(capturedOwnerUid)
                            || capGen != capturedAccountGeneration) {
                        return;
                    }
                    if (!applyAuthoritativeMarkingRules(newServerRes)) {
                        return;
                    }
                    clientAttemptId = newServerRes.clientAttemptId != null ? newServerRes.clientAttemptId.trim() : "";
                    startedAtWallMs = newServerRes.startedAtMs > 0L ? newServerRes.startedAtMs : System.currentTimeMillis();
                    allQuestions = cleanQuestions;
                    activePlayerInstance = this;
                    timeLimitSeconds = Math.max(0, newServerRes.timeLimitSeconds);
                    remainingSeconds = resolveInitialRemainingSeconds(
                            timeLimitSeconds, newServerRes.remainingSeconds, newServerRes.hasRemainingSeconds);
                    sessionTimer.start(timeLimitSeconds, remainingSeconds, SystemClock.elapsedRealtime());
                    revealStartedPaper(false);
                });
            });
        });
        activeSubmitDialog = dlg.create();
        showDialog(activeSubmitDialog);
    }

    private static void archiveConflictingDraftOffMain(
            @NonNull String ownerUid,
            @NonNull String attemptKey,
            @NonNull LoadedDraftInfo draft) {
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx == null || draft.rawJson == null || draft.rawJson.isEmpty()) return;
            String origKey = EveExamRepository.buildDraftPrefsKey(ownerUid, attemptKey);
            if (origKey.isEmpty()) return;
            String cidTag = !draft.clientAttemptId.isEmpty() ? draft.clientAttemptId : String.valueOf(System.currentTimeMillis());
            String archiveKey = origKey + "__archived_" + cidTag;
            ctx.getSharedPreferences(PREFS_DRAFTS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(archiveKey, draft.rawJson)
                    .remove(origKey)
                    .commit();
        } catch (Throwable t) {
            FileLog.e("EveTestPlayer: archiveConflictingDraftOffMain failed", t);
        }
    }

    private void attemptPendingRecoverySubmit(@NonNull EveExamModels.PendingSubmitRecord rec) {
        statusMessageView.setText("Recovering your saved submission...");
        loadingBar.setVisibility(View.VISIBLE);
        updateOfflineBannerVisibility();
        EveExamRepository.getInstance().recoverSinglePendingSubmit(
                capturedAccountSlot,
                rec.ownerUid,
                capturedAccountGeneration,
                capturedStorage,
                rec.attemptKey,
                rec.clientAttemptId,
                true,
                outcome -> {
                    if (destroyed || getParentActivity() == null) return;
                    loadingBar.setVisibility(View.GONE);
                    if (outcome != null && outcome.isCompleted()) {
                        pendingOfflineSubmit = false;
                        pendingSavedDurably = true;
                        submitState = EveExamModels.PendingSubmitState.COMPLETED;
                        finishedAttempt = true;
                        if (activePlayerInstance == this) {
                            activePlayerInstance = null;
                        }
                        updateOfflineBannerVisibility();
                        openResultSafely(outcome.result);
                        return;
                    }
                    EveExamRepository.RecoveryStatus status =
                            outcome != null ? outcome.status : EveExamRepository.RecoveryStatus.PENDING_STILL_PRESENT;
                    String msg = (outcome != null && !TextUtils.isEmpty(outcome.message))
                            ? outcome.message
                            : "Your submission could not be confirmed yet.";
                    if (status == EveExamRepository.RecoveryStatus.NOT_FOUND
                            || status == EveExamRepository.RecoveryStatus.STORAGE_ERROR
                            || status == EveExamRepository.RecoveryStatus.ACCOUNT_CHANGED) {
                        // Never infer completion from missing row, read error, or account switch.
                        if (status == EveExamRepository.RecoveryStatus.ACCOUNT_CHANGED) {
                            submitState = EveExamModels.PendingSubmitState.AUTH_REQUIRED;
                        }
                        updateOfflineBannerVisibility();
                        statusMessageView.setVisibility(View.VISIBLE);
                        statusMessageView.setText(msg);
                        showErrorCard(
                                status == EveExamRepository.RecoveryStatus.ACCOUNT_CHANGED
                                        ? "Account Changed"
                                        : "Could Not Verify Submission",
                                msg,
                                status != EveExamRepository.RecoveryStatus.ACCOUNT_CHANGED);
                        return;
                    }
                    EveExamModels.PendingSubmitRecord after = (outcome != null && outcome.record != null) ? outcome.record : rec;
                    if (status == EveExamRepository.RecoveryStatus.AUTH_REQUIRED) {
                        submitState = EveExamModels.PendingSubmitState.AUTH_REQUIRED;
                    } else if (status == EveExamRepository.RecoveryStatus.REJECTED) {
                        submitState = EveExamModels.PendingSubmitState.NON_RETRYABLE_REJECTED;
                    } else {
                        submitState = after.state;
                    }
                    updateOfflineBannerVisibility();
                    showPendingRecoveryDialog(after.withState(
                            submitState, after.retryCount, after.nextRetryAtMs,
                            outcome != null ? outcome.httpStatus : after.lastHttpStatus,
                            msg, after.updatedAtMs));
                });
    }

    private void showPendingRecoveryDialog(@NonNull EveExamModels.PendingSubmitRecord rec) {
        Activity act = getParentActivity();
        if (act == null || destroyed) return;
        dismissActiveSubmitDialog();
        AlertDialog.Builder dlg = new AlertDialog.Builder(act, getResourceProvider());
        if (rec.state == EveExamModels.PendingSubmitState.AUTH_REQUIRED) {
            dlg.setTitle("Sign In Required");
            dlg.setMessage("Your answers are finalized and saved on this device. Sign in again with the same account to submit.");
            dlg.setPositiveButton("Close", (d, w) -> finishFragment());
        } else if (rec.state == EveExamModels.PendingSubmitState.NON_RETRYABLE_REJECTED) {
            dlg.setTitle("Submission Rejected");
            String reason = !rec.lastError.isEmpty() ? rec.lastError : "The server rejected this submission.";
            dlg.setMessage(reason + "\n\nYour finalized answers remain preserved on this device.");
            dlg.setPositiveButton("Back", (d, w) -> finishFragment());
        } else {
            dlg.setTitle("Submission Pending");
            String reason = !rec.lastError.isEmpty() ? rec.lastError + "\n\n" : "";
            dlg.setMessage(reason + "Your answers are finalized and saved on this device. Tap Retry Submit when back online.");
            dlg.setPositiveButton("Retry Submit", (d, w) -> attemptPendingRecoverySubmit(rec));
            dlg.setNegativeButton("Close", (d, w) -> finishFragment());
        }
        activeSubmitDialog = dlg.create();
        showDialog(activeSubmitDialog);
    }

    private void dismissActiveSubmitDialog() {
        activeSubmitTimerView = null;
        if (activeSubmitDialog != null) {
            try {
                if (activeSubmitDialog.isShowing()) {
                    activeSubmitDialog.dismiss();
                }
            } catch (Throwable ignored) {
            }
            activeSubmitDialog = null;
        }
    }

    private void dismissActivePaletteDialog() {
        activePaletteTimerView = null;
        if (activePaletteDialog != null) {
            BottomSheet toDismiss = activePaletteDialog;
            activePaletteDialog = null;
            try {
                if (toDismiss.isShowing()) {
                    toDismiss.dismiss();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void openExistingSubmittedAttempt(String attemptId) {
        if (destroyed || getParentActivity() == null) return;
        statusMessageView.setText("Loading submitted test result...");
        EveExamRepository.getInstance().loadAttemptById(attemptId, (attemptResult, err) -> {
            if (destroyed || getParentActivity() == null) return;
            if (attemptResult == null) {
                String msg = !TextUtils.isEmpty(err) ? err : "Attempt already submitted, unable to load saved result.";
                showErrorCard("Already Submitted", msg, true);
                return;
            }
            finishedAttempt = true;
            if (activePlayerInstance == this) {
                activePlayerInstance = null;
            }
            openResultSafely(attemptResult);
        });
    }

    private void applyOfflineOrOnlineStart(
            @NonNull EveExamModels.StartAttemptResult res,
            boolean fromOffline,
            @Nullable LoadedDraftInfo preloadedDraft,
            int nowBootCount) {
        if (!applyAuthoritativeMarkingRules(res)) {
            return;
        }
        clientAttemptId = (res.clientAttemptId != null && !res.clientAttemptId.trim().isEmpty())
                ? res.clientAttemptId.trim()
                : java.util.UUID.randomUUID().toString();
        startedAtWallMs = res.startedAtMs > 0L ? res.startedAtMs : System.currentTimeMillis();
        allQuestions = new ArrayList<>(res.questions);
        rebuildPaperQuestionIds();
        activePlayerInstance = this;
        timeLimitSeconds = Math.max(0, res.timeLimitSeconds);
        remainingSeconds = resolveInitialRemainingSeconds(
                timeLimitSeconds, res.remainingSeconds, res.hasRemainingSeconds);
        sessionTimer.start(timeLimitSeconds, remainingSeconds, SystemClock.elapsedRealtime());
        timerUxState.configure(timeLimitSeconds, remainingSeconds);
        applyLoadedDraft(preloadedDraft, nowBootCount);
        if (fromOffline) {
            // Persist stable offline attempt ID, timer, and boot count off-main and confirm
            // durability BEFORE revealing editable questions. On failure, keep questions hidden
            // and offer Retry Save & Start with the exact same clientAttemptId and timer.
            contentContainer.setVisibility(View.GONE);
            loadingBar.setVisibility(View.VISIBLE);
            statusMessageView.setVisibility(View.VISIBLE);
            statusMessageView.setText("Saving offline test session...");
            final EveExamModels.StartAttemptResult stableRes = res;
            DraftSnapshot offlineSnap = buildDraftSnapshot(true);
            if (offlineSnap == null) {
                showOfflineSaveFailedCard(stableRes, preloadedDraft, nowBootCount);
                return;
            }
            writeDraftSnapshotOffMain(offlineSnap, true, saved -> {
                if (destroyed || getParentActivity() == null) {
                    return;
                }
                if (!Boolean.TRUE.equals(saved)) {
                    showOfflineSaveFailedCard(stableRes, preloadedDraft, nowBootCount);
                    return;
                }
                revealStartedPaper(true);
            });
            return;
        }
        revealStartedPaper(false);
    }

    private void showOfflineSaveFailedCard(
            @NonNull EveExamModels.StartAttemptResult stableRes,
            @Nullable LoadedDraftInfo preloadedDraft,
            int nowBootCount) {
        if (loadingBar != null) loadingBar.setVisibility(View.GONE);
        if (statusMessageView != null) statusMessageView.setVisibility(View.GONE);
        if (contentContainer != null) contentContainer.setVisibility(View.GONE);
        if (errorCard != null) {
            errorCard.setVisibility(View.VISIBLE);
            errorTitleView.setText("Could Not Save Offline Session");
            errorBodyView.setText("Your offline test could not be saved safely on this device. Free storage space and retry. Your timer and attempt ID are preserved.");
            errorRetryBtn.setVisibility(View.VISIBLE);
            errorRetryBtn.setText("Retry Save & Start");
            errorRetryBtn.setOnClickListener(v -> applyOfflineOrOnlineStart(stableRes, true, preloadedDraft, nowBootCount));
        }
    }

    private void revealStartedPaper(boolean fromOffline) {
        buildSections();
        applySectionFilter("");
        if (questionPagerAdapter != null) {
            questionPagerAdapter.notifyDataSetChanged();
        }
        boolean anyHindi = false;
        for (EveExamModels.TestQuestion q : allQuestions) {
            if (q != null && q.hasHindiVariant()) {
                anyHindi = true;
                break;
            }
        }
        if (langMenuItem != null) {
            langMenuItem.setVisibility(anyHindi ? View.VISIBLE : View.GONE);
            langMenuItem.setText(preferHindi ? "HI" : "EN");
        }
        loadingBar.setVisibility(View.GONE);
        statusMessageView.setVisibility(View.GONE);
        if (errorCard != null) errorCard.setVisibility(View.GONE);
        if (attemptFinalized || isExamExpiredNow()) {
            // Never reveal editable questions for an already finalized or expired attempt.
            contentContainer.setVisibility(View.GONE);
            updateOfflineBannerVisibility();
            performSubmit(true);
            return;
        }
        contentContainer.setVisibility(View.VISIBLE);
        if (fromOffline && offlineBanner != null) {
            offlineBanner.setText("Offline download \u2022 No live server session; saved locally until submitted");
            offlineBanner.setVisibility(View.VISIBLE);
        }
        EveExamModels.TestQuestion firstQ = currentQuestion();
        if (firstQ != null) visitedIds.add(firstQ.id);
        questionShownElapsedMs = SystemClock.elapsedRealtime();
        syncPagerAndUiAfterJump(true);
        updateTimerPill(remainingSeconds);
        updateOfflineBannerVisibility();
        if (timeLimitSeconds > 0 && remainingSeconds <= 0) {
            performSubmit(true);
            return;
        }
        if (timeLimitSeconds > 0) {
            timerHandler.removeCallbacks(timerRunnable);
            timerHandler.postDelayed(timerRunnable, 1000L);
        }
        if (fromOffline && BulletinFactory.canShowBulletin(this)) {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Started offline from saved download.").show();
        }
    }

    private void openResultSafely(EveExamModels.AttemptResult attemptResult) {
        if (destroyed || getParentActivity() == null || attemptResult == null) {
            return;
        }
        if (!firstSelectedAnswers.isEmpty()) {
            EveExamRepository.getInstance().saveFirstAnswerPicksForIdentity(
                    capturedAccountSlot, capturedOwnerUid, capturedAccountGeneration, capturedStorage,
                    attemptResult.attemptId, firstSelectedAnswers);
            EveExamRepository.getInstance().saveFirstAnswerPicksForIdentity(
                    capturedAccountSlot, capturedOwnerUid, capturedAccountGeneration, capturedStorage,
                    attemptKey, firstSelectedAnswers);
        }
        try {
            org.telegram.ui.eve.admin.EveAdminUiChrome.safePresentFragment(
                    this, new EveTestResultFragment(exam, test, attemptKey, attemptResult), true);
        } catch (Throwable t) {
            FileLog.e("EveTestPlayerFragment openResultSafely error", t);
            showErrorCard("Unable to Open Result", "Please reopen the test to view your saved result.", true);
        }
    }

    private static File resolveCachedDiagramFile(@NonNull Context context, @NonNull String resolvedUrl) {
        File dir = new File(context.getCacheDir(), "eve_diagrams");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return new File(dir, "diag_" + Integer.toHexString(resolvedUrl.hashCode()) + ".img");
    }

    private static @Nullable File downloadDiagramToCache(@NonNull Context context, @NonNull String resolvedUrl) {
        File out = resolveCachedDiagramFile(context, resolvedUrl);
        if (out.exists() && out.length() > 0L) {
            return out;
        }
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(resolvedUrl).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(12000);
            conn.setInstanceFollowRedirects(true);
            if (conn.getResponseCode() < 200 || conn.getResponseCode() >= 300) {
                return null;
            }
            File tmp = new File(out.getParentFile(), out.getName() + ".tmp");
            try (InputStream in = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(tmp)) {
                byte[] buf = new byte[8192];
                int r;
                while ((r = in.read(buf)) != -1) {
                    fos.write(buf, 0, r);
                }
            }
            if (tmp.renameTo(out)) {
                return out;
            }
            return tmp;
        } catch (Throwable t) {
            FileLog.e("EveTestPlayer: diagram fetch failed", t);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static void bindDiagramImage(@Nullable BaseFragment fragment, @NonNull ImageView imageView, @Nullable String rawUrl) {
        String resolved = EveBackendClient.resolveMediaUrl(rawUrl);
        if (resolved.isEmpty()) {
            imageView.setVisibility(View.GONE);
            imageView.setImageDrawable(null);
            imageView.setOnClickListener(null);
            imageView.setTag(null);
            return;
        }
        imageView.setVisibility(View.VISIBLE);
        imageView.setTag(resolved);
        imageView.setOnClickListener(v -> openDiagramInPhotoViewer(fragment, resolved));
        Bitmap cachedBmp = DIAGRAM_BITMAP_CACHE.get(resolved);
        if (cachedBmp != null && !cachedBmp.isRecycled()) {
            imageView.setImageBitmap(cachedBmp);
            return;
        }
        imageView.setImageDrawable(null);
        Context ctx = imageView.getContext();
        if (ctx == null) return;
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        final java.lang.ref.WeakReference<ImageView> viewRef = new java.lang.ref.WeakReference<>(imageView);
        if (!DIAGRAM_IN_FLIGHT.add(resolved)) {
            return;
        }
        DIAGRAM_EXECUTOR.execute(() -> {
            try {
                ImageView checkBefore = viewRef.get();
                if (checkBefore == null || !resolved.equals(checkBefore.getTag())) {
                    return;
                }
                File cached = downloadDiagramToCache(appCtx, resolved);
                if (cached == null) return;
                Bitmap bmp = decodeSampledDiagramBitmap(cached.getAbsolutePath(), MAX_DIAGRAM_DIMENSION_PX);
                if (bmp == null) return;
                DIAGRAM_BITMAP_CACHE.put(resolved, bmp);
                AndroidUtilities.runOnUIThread(() -> {
                    ImageView target = viewRef.get();
                    if (target != null && resolved.equals(target.getTag())) {
                        target.setImageBitmap(bmp);
                    }
                });
            } finally {
                DIAGRAM_IN_FLIGHT.remove(resolved);
            }
        });
    }

    @Nullable
    private static Bitmap decodeSampledDiagramBitmap(@NonNull String path, int maxDimPx) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, bounds);
        int srcW = bounds.outWidth;
        int srcH = bounds.outHeight;
        if (srcW <= 0 || srcH <= 0) {
            return null;
        }
        int sample = 1;
        while ((srcW / sample) > maxDimPx || (srcH / sample) > maxDimPx) {
            sample *= 2;
        }
        BitmapFactory.Options decodeOpts = new BitmapFactory.Options();
        decodeOpts.inSampleSize = sample;
        decodeOpts.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeFile(path, decodeOpts);
    }

    public static void openDiagramInPhotoViewer(@Nullable BaseFragment fragment, @Nullable String rawUrl) {
        if (fragment == null) return;
        Activity act = fragment.getParentActivity();
        if (act == null) return;
        String resolved = EveBackendClient.resolveMediaUrl(rawUrl);
        if (resolved.isEmpty()) return;
        DIAGRAM_EXECUTOR.execute(() -> {
            File cached = downloadDiagramToCache(act, resolved);
            AndroidUtilities.runOnUIThread(() -> {
                if (cached == null || fragment.getParentActivity() == null) {
                    if (BulletinFactory.canShowBulletin(fragment)) {
                        BulletinFactory.of(fragment).createErrorBulletin("Unable to open diagram.").show();
                    }
                    return;
                }
                try {
                    PhotoViewer.getInstance().setParentActivity(fragment);
                    PhotoViewer.getInstance().openPhoto(
                            null,
                            ImageLocation.getForPath(cached.getAbsolutePath()),
                            new PhotoViewer.EmptyPhotoViewerProvider() {
                                @Override
                                public boolean allowCaption() {
                                    return false;
                                }
                            }
                    );
                } catch (Throwable t) {
                    FileLog.e("EveTestPlayer: PhotoViewer openPhoto failed", t);
                }
            });
        });
    }

    private void buildSections() {
        Set<String> unique = new LinkedHashSet<>();
        for (EveExamModels.TestQuestion q : allQuestions) {
            if (!q.topic.isEmpty()) {
                unique.add(q.topic);
            }
        }
        sections = new ArrayList<>(unique);
        if (sections.size() > 1 && getParentActivity() != null) {
            sectionStripScroll.setVisibility(View.VISIBLE);
            if (sectionDivider != null) sectionDivider.setVisibility(View.VISIBLE);
            rebuildSectionPills();
        } else {
            sectionStripScroll.setVisibility(View.GONE);
            if (sectionDivider != null) sectionDivider.setVisibility(View.GONE);
        }
    }

    private void rebuildSectionPills() {
        Activity activity = getParentActivity();
        if (activity == null || sectionStripLayout == null) return;
        sectionStripLayout.removeAllViews();
        addSectionPill(activity, "", LocaleController.getString(R.string.EveAllSections));
        for (String sec : sections) {
            addSectionPill(activity, sec, sec);
        }
    }

    private void addSectionPill(Context context, String sectionKey, String label) {
        Theme.ResourcesProvider rp = getResourceProvider();
        TextView chip = EveAnimatedEmojiHelper.createEmojiTextView(context);
        EveAnimatedEmojiHelper.bindText(chip, label);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        chip.setTypeface(AndroidUtilities.bold());
        chip.setPadding(dp(12), dp(6), dp(12), dp(6));
        boolean active = sectionKey.equals(selectedSection);
        int bgColor = active ? Theme.getColor(Theme.key_featuredStickers_addButton, rp) : Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int pressedColor = active
                ? Theme.multAlpha(Theme.getColor(Theme.key_featuredStickers_buttonText, rp), 0.18f)
                : Theme.getColor(Theme.key_listSelector, rp);
        chip.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(14), bgColor, pressedColor));
        chip.setTextColor(active ? Theme.getColor(Theme.key_featuredStickers_buttonText, rp) : Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        chip.setOnClickListener(v -> {
            recordCurrentQuestionTime();
            applySectionFilter(sectionKey);
            EveExamModels.TestQuestion activeQ = currentQuestion();
            if (activeQ != null) {
                visitedIds.add(activeQ.id);
            }
            questionShownElapsedMs = SystemClock.elapsedRealtime();
            rebuildSectionPills();
            syncPagerAndUiAfterJump(true);
        });
        sectionStripLayout.addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
    }

    private void applySectionFilter(String sectionKey) {
        selectedSection = sectionKey != null ? sectionKey : "";
        filteredIndices = new ArrayList<>();
        for (int i = 0; i < allQuestions.size(); i++) {
            EveExamModels.TestQuestion q = allQuestions.get(i);
            if (selectedSection.isEmpty() || selectedSection.equalsIgnoreCase(q.topic)) {
                filteredIndices.add(i);
            }
        }
        if (filteredIndices.isEmpty() && !allQuestions.isEmpty()) {
            for (int i = 0; i < allQuestions.size(); i++) {
                filteredIndices.add(i);
            }
        }
        if (!filteredIndices.contains(currentQuestionIdx) && !filteredIndices.isEmpty()) {
            currentQuestionIdx = filteredIndices.get(0);
        }
        recomputeFurthestRevealedPos();
    }

    private void recomputeFurthestRevealedPos() {
        int currentPos = Math.max(0, filteredPosOf(currentQuestionIdx));
        int savedPos = 0;
        int maxVisitedPos = 0;
        for (int i = 0; i < filteredIndices.size(); i++) {
            int gIdx = filteredIndices.get(i);
            if (selectedSection.isEmpty() && gIdx <= savedFurthestGlobalIdx) {
                savedPos = Math.max(savedPos, i);
            }
            if (gIdx >= 0 && gIdx < allQuestions.size()) {
                EveExamModels.TestQuestion q = allQuestions.get(gIdx);
                if (q != null && (visitedIds.contains(q.id)
                        || !TextUtils.isEmpty(selectedAnswers.get(q.id))
                        || markedForReview.contains(q.id))) {
                    maxVisitedPos = Math.max(maxVisitedPos, i);
                }
            }
        }
        furthestRevealedPos = resolveRestoredFurthestRevealedPos(savedPos, currentPos, maxVisitedPos, filteredIndices.size());
        pendingRevealAnimatePos = -1;
    }

    private EveExamModels.TestQuestion currentQuestion() {
        if (allQuestions == null || currentQuestionIdx < 0 || currentQuestionIdx >= allQuestions.size()) {
            return null;
        }
        return allQuestions.get(currentQuestionIdx);
    }

    private void recordCurrentQuestionTime() {
        if (questionShownElapsedMs <= 0L) return;
        EveExamModels.TestQuestion q = currentQuestion();
        if (q == null) return;
        int deltaSec = (int) Math.max(0L, (SystemClock.elapsedRealtime() - questionShownElapsedMs) / 1000L);
        if (deltaSec > 0) {
            Integer existingSec = perQuestionSeconds.get(q.id);
            int prev = existingSec != null ? existingSec : 0;
            perQuestionSeconds.put(q.id, prev + deltaSec);
        }
        questionShownElapsedMs = SystemClock.elapsedRealtime();
    }

    private void syncPagerAndUiAfterJump(boolean immediateJump) {
        syncPagerAndUiAfterJump(immediateJump, -1);
    }

    private void syncPagerAndUiAfterJump(boolean immediateJump, int prevPos) {
        int fPos = filteredPosOf(currentQuestionIdx);
        if (questionPagerAdapter != null) {
            if (immediateJump) {
                questionPagerAdapter.notifyDataSetChanged();
            }
            if (fPos >= 0 && fPos < filteredIndices.size() && questionPager != null) {
                if (immediateJump || Math.abs(findCurrentPagerPosition() - fPos) > 2) {
                    programmaticTargetFilteredPos = -1;
                    questionPager.scrollToPosition(fPos);
                } else {
                    programmaticTargetFilteredPos = fPos;
                    questionPager.smoothScrollToPosition(fPos);
                }
            }
        }
        syncChromeForCurrentQuestion(prevPos, fPos);
    }

    private int findCurrentPagerPosition() {
        if (questionSnapHelper != null && questionPagerLayoutManager != null) {
            View snapped = questionSnapHelper.findSnapView(questionPagerLayoutManager);
            if (snapped != null) {
                return questionPagerLayoutManager.getPosition(snapped);
            }
        }
        return questionPagerLayoutManager != null ? questionPagerLayoutManager.findFirstVisibleItemPosition() : 0;
    }

    private void onQuestionPagerSettled() {
        if (destroyed || filteredIndices.isEmpty() || questionPagerLayoutManager == null) {
            return;
        }
        View snapped = questionSnapHelper != null ? questionSnapHelper.findSnapView(questionPagerLayoutManager) : null;
        int pos = snapped != null ? questionPagerLayoutManager.getPosition(snapped) : questionPagerLayoutManager.findFirstCompletelyVisibleItemPosition();
        if (pos < 0 || pos >= filteredIndices.size()) {
            return;
        }
        if (programmaticTargetFilteredPos >= 0) {
            int expected = programmaticTargetFilteredPos;
            programmaticTargetFilteredPos = -1;
            if (pos == expected && filteredIndices.get(pos) == currentQuestionIdx) {
                updateVisiblePageTimer();
                return;
            }
        }
        int newGlobalIdx = filteredIndices.get(pos);
        if (newGlobalIdx != currentQuestionIdx) {
            recordCurrentQuestionTime();
            int prevPos = filteredPosOf(currentQuestionIdx);
            currentQuestionIdx = newGlobalIdx;
            EveExamModels.TestQuestion newQ = currentQuestion();
            if (newQ != null) {
                visitedIds.add(newQ.id);
            }
            if (newGlobalIdx > savedFurthestGlobalIdx) {
                savedFurthestGlobalIdx = newGlobalIdx;
            }
            questionShownElapsedMs = SystemClock.elapsedRealtime();
            saveDraftAnswers();
            syncChromeForCurrentQuestion(prevPos, pos);
        }
        updateVisiblePageTimer();
    }

    private void syncChromeForCurrentQuestion() {
        int fPos = filteredPosOf(currentQuestionIdx);
        syncChromeForCurrentQuestion(-1, fPos);
    }

    private void syncChromeForCurrentQuestion(int prevPos, int targetPos) {
        updateFooterButtons();
        if (mistakeDrillMode && actionBar != null && !allQuestions.isEmpty()) {
            actionBar.setTitle("Mistake Drill \u2022 " + (currentQuestionIdx + 1) + "/" + allQuestions.size());
        }
        int fPos = targetPos >= 0 ? targetPos : filteredPosOf(currentQuestionIdx);
        if (inlinePaletteAdapter != null) {
            if (fPos > furthestRevealedPos && fPos < filteredIndices.size()) {
                int oldEnd = furthestRevealedPos;
                furthestRevealedPos = fPos;
                pendingRevealAnimatePos = fPos;
                if (prevPos >= 0 && prevPos <= oldEnd) {
                    inlinePaletteAdapter.notifyItemChanged(prevPos);
                }
                inlinePaletteAdapter.notifyItemRangeInserted(oldEnd + 1, furthestRevealedPos - oldEnd);
            } else if (prevPos >= 0 && fPos >= 0 && prevPos != fPos
                    && prevPos < inlinePaletteAdapter.getItemCount()
                    && fPos < inlinePaletteAdapter.getItemCount()) {
                inlinePaletteAdapter.notifyItemChanged(prevPos);
                inlinePaletteAdapter.notifyItemChanged(fPos);
            } else {
                inlinePaletteAdapter.notifyDataSetChanged();
            }
            if (fPos >= 0 && fPos < inlinePaletteAdapter.getItemCount() && inlinePaletteView != null) {
                try {
                    if (fPos > 0) {
                        inlinePaletteView.smoothScrollToPosition(fPos);
                    } else {
                        inlinePaletteView.scrollToPosition(fPos);
                    }
                } catch (Throwable ignored) {
                    FileLog.e("EveTestPlayer: palette scroll failed", ignored);
                }
            }
        }
        updateVisiblePageTimer();
    }

    private void updateVisiblePageTimer() {
        if (questionPager == null || allQuestions.isEmpty()) return;
        EveExamModels.TestQuestion active = currentQuestion();
        if (active == null) return;
        String formatted = formatPerQuestionTime(getLiveSecondsForQuestion(active.id));
        for (int i = 0; i < questionPager.getChildCount(); i++) {
            View child = questionPager.getChildAt(i);
            RecyclerView.ViewHolder vh = questionPager.getChildViewHolder(child);
            if (vh instanceof QuestionPagerAdapter.PageHolder) {
                QuestionPagerAdapter.PageHolder holder = (QuestionPagerAdapter.PageHolder) vh;
                if (active.id.equals(holder.boundQuestionId)) {
                    holder.perQuestionTimerView.setText(formatted);
                }
            }
        }
    }

    private void refreshVisiblePageInPlace(String questionId, boolean animateRadio) {
        if (questionPager == null || TextUtils.isEmpty(questionId)) return;
        for (int i = 0; i < questionPager.getChildCount(); i++) {
            View child = questionPager.getChildAt(i);
            RecyclerView.ViewHolder vh = questionPager.getChildViewHolder(child);
            if (vh instanceof QuestionPagerAdapter.PageHolder) {
                QuestionPagerAdapter.PageHolder holder = (QuestionPagerAdapter.PageHolder) vh;
                if (questionId.equals(holder.boundQuestionId)) {
                    holder.updateSelectionAndActions(animateRadio);
                }
            }
        }
    }

    public static String resolvePrimaryFooterLabel(boolean isLastQuestion) {
        if (!isLastQuestion) {
            return "Save & Next";
        }
        if (ApplicationLoader.applicationContext != null) {
            try {
                String label = LocaleController.getString(R.string.EveSubmitTest);
                if (!TextUtils.isEmpty(label) && !label.startsWith("LOC_ERR")) {
                    return label;
                }
            } catch (Throwable ignored) {
                FileLog.e("EveTestPlayer: label lookup failed", ignored);
            }
        }
        return "Submit";
    }

    private void updateFooterButtons() {
        EveExamModels.TestQuestion q = currentQuestion();
        int fPos = filteredPosOf(currentQuestionIdx);
        boolean marked = q != null && markedForReview.contains(q.id);
        boolean hasAnswer = q != null && !TextUtils.isEmpty(selectedAnswers.get(q.id));

        if (reviewBtn != null) {
            reviewBtn.setText(marked ? "Marked" : "Mark Review");
            styleActionButton(reviewBtn, false, marked);
        }
        if (clearBtn != null) {
            styleActionButton(clearBtn, false, false);
            clearBtn.setEnabled(hasAnswer);
            clearBtn.setAlpha(hasAnswer ? 1f : 0.45f);
        }
        if (prevBtn != null) {
            styleActionButton(prevBtn, false, false);
            boolean canPrev = fPos > 0;
            prevBtn.setEnabled(canPrev);
            prevBtn.setAlpha(canPrev ? 1f : 0.45f);
        }
        if (nextBtn != null) {
            nextBtn.setText(resolvePrimaryFooterLabel(isLastFilteredQuestion()));
            styleActionButton(nextBtn, true, false);
        }
    }

    private void toggleQuestionLanguage() {
        preferHindi = !preferHindi;
        try {
            String nextLang = preferHindi ? "hindi" : "english";
            EveExamRepository.getInstance().setAttemptLanguage(attemptKey, nextLang);
            EveExamRepository.getInstance().setPreferredTestLanguage(nextLang);
        } catch (Throwable ignored) {
            FileLog.e("EveTestPlayer: failed to persist test language", ignored);
        }
        if (langMenuItem != null) {
            langMenuItem.setText(preferHindi ? "HI" : "EN");
        }
        lastRenderedSecondsLeft = Integer.MIN_VALUE;
        updateTimerPill(computeSecondsLeft());
        if (questionPagerAdapter != null && !filteredIndices.isEmpty()) {
            questionPagerAdapter.notifyItemRangeChanged(0, filteredIndices.size(), PAYLOAD_REFRESH);
        }
        BulletinFactory.of(EveTestPlayerFragment.this)
                .createSimpleBulletin(R.raw.info, preferHindi ? "Switched to Hindi" : "Switched to English")
                .show();
    }

    private void selectOptionForQuestion(String questionId, String letter) {
        if (!guardAttemptEditable()) return;
        if (TextUtils.isEmpty(questionId) || TextUtils.isEmpty(letter)) return;
        String upper = letter.trim().toUpperCase(Locale.US);
        boolean validAD = "A".equals(upper) || "B".equals(upper) || "C".equals(upper) || "D".equals(upper);
        boolean validE = "E".equals(upper) && omrFifthOptionEnabled;
        if (!validAD && !validE) {
            return;
        }
        if (!firstSelectedAnswers.containsKey(questionId) && validAD) {
            firstSelectedAnswers.put(questionId, upper);
        }
        incompatibleOptionEQuestionIds.remove(questionId);
        invalidSelectionQuestionIds.remove(questionId);
        Set<String> elim = eliminatedOptions.get(questionId);
        if (elim != null) {
            elim.remove(upper);
            if (elim.isEmpty()) {
                eliminatedOptions.remove(questionId);
            }
        }
        selectedAnswers.put(questionId, upper);
        visitedIds.add(questionId);
        saveDraftAnswers();
        refreshVisiblePageInPlace(questionId, true);
        syncChromeForCurrentQuestion();
        if (tutorMode && !mistakeDrillMode && !offlineAttemptMode && test != null && (test.isTopicWise() || test.isPyq()) && !"E".equals(upper)) {
            triggerTutorCheck(questionId, upper);
        }
    }

    private void toggleEliminateOption(String questionId, String letter, @Nullable View view) {
        if (!guardAttemptEditable()) return;
        if (!isSameActiveAccountAndOwner(capturedAccountSlot, capturedOwnerUid, capturedAccountGeneration)) return;
        if (TextUtils.isEmpty(questionId) || TextUtils.isEmpty(letter)) return;
        String upper = letter.trim().toUpperCase(Locale.US);
        boolean hadLegacyEntry = false;
        Set<String> prevElim = eliminatedOptions.get(questionId);
        if (prevElim != null && prevElim.contains(upper)) {
            hadLegacyEntry = true;
        }
        EliminationOutcome outcome = applyEliminationToggle(
                questionId, upper, selectedAnswers, eliminatedOptions,
                paperQuestionIds.isEmpty() ? null : paperQuestionIds);
        if (outcome == EliminationOutcome.BLOCKED_SELECTED) {
            if (hadLegacyEntry) {
                saveDraftAnswers();
                refreshVisiblePageInPlace(questionId, false);
            }
            String blockedMsg = preferHindi
                    ? ("\u0935\u093f\u0915\u0932\u094d\u092a " + upper + " \u0939\u091f\u093e\u0928\u0947 \u0938\u0947 \u092a\u0939\u0932\u0947 \u0905\u092a\u0928\u093e \u091a\u092f\u0928\u093f\u0924 \u0909\u0924\u094d\u0924\u0930 \u0938\u093e\u092b \u0915\u0930\u0947\u0902\u0964")
                    : LocaleController.formatString(R.string.EveEliminateBlockedSelected, upper);
            showPlayerBulletin(R.raw.info, blockedMsg, Bulletin.DURATION_LONG, view);
            return;
        }
        if (outcome != EliminationOutcome.ELIMINATED && outcome != EliminationOutcome.RESTORED) {
            return;
        }
        if (outcome == EliminationOutcome.ELIMINATED && !eliminationHintDismissed) {
            dismissEliminationHint();
        }
        if (view != null && !isTouchExplorationEnabledSafe()) {
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        }
        saveDraftAnswers();
        refreshVisiblePageInPlace(questionId, false);
        if (view != null) {
            String announcement = outcome == EliminationOutcome.ELIMINATED
                    ? (preferHindi ? ("\u0935\u093f\u0915\u0932\u094d\u092a " + upper + " \u0939\u091f\u093e\u092f\u093e \u0917\u092f\u093e") : LocaleController.formatString(R.string.EveOptionEliminated, upper))
                    : (preferHindi ? ("\u0935\u093f\u0915\u0932\u094d\u092a " + upper + " \u0935\u093e\u092a\u0938 \u0932\u093e\u092f\u093e \u0917\u092f\u093e") : LocaleController.formatString(R.string.EveOptionRestored, upper));
            view.announceForAccessibility(announcement);
        }
    }

    private void rebuildPaperQuestionIds() {
        paperQuestionIds.clear();
        if (allQuestions == null) return;
        for (EveExamModels.TestQuestion q : allQuestions) {
            if (q != null && !TextUtils.isEmpty(q.id)) {
                paperQuestionIds.add(q.id);
            }
        }
    }

    private boolean isTouchExplorationEnabledSafe() {
        try {
            Context ctx = getParentActivity() != null ? getParentActivity() : ApplicationLoader.applicationContext;
            if (ctx == null) return false;
            AccessibilityManager am = (AccessibilityManager) ctx.getSystemService(Context.ACCESSIBILITY_SERVICE);
            return am != null && am.isEnabled() && am.isTouchExplorationEnabled();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void dismissActiveTimerBulletin() {
        if (activeTimerBulletin != null) {
            try {
                if (activeTimerBulletin.isShowing()) {
                    activeTimerBulletin.hide();
                }
            } catch (Throwable ignored) {
            }
            activeTimerBulletin = null;
        }
    }

    @Nullable
    private View resolveBulletinAnnounceTarget(@Nullable View fallback) {
        if (activePaletteDialog != null && activePaletteDialog.isShowing() && activePaletteDialog.container != null) {
            return activePaletteDialog.container;
        }
        if (activeSubmitDialog instanceof BottomSheet
                && activeSubmitDialog.isShowing()
                && ((BottomSheet) activeSubmitDialog).container != null) {
            return ((BottomSheet) activeSubmitDialog).container;
        }
        return fallback != null ? fallback : (timerContainer != null ? timerContainer : rootFrame);
    }

    private void showPlayerBulletin(int iconRawId, @NonNull String text, int duration, @Nullable View announceFallback) {
        if (destroyed || getParentActivity() == null) return;
        try {
            BulletinFactory factory = null;
            if (activePaletteDialog != null && activePaletteDialog.isShowing() && activePaletteDialog.container != null) {
                factory = BulletinFactory.of(activePaletteDialog.container, getResourceProvider());
            } else if (activeSubmitDialog instanceof BottomSheet
                    && activeSubmitDialog.isShowing()
                    && ((BottomSheet) activeSubmitDialog).container != null) {
                factory = BulletinFactory.of(((BottomSheet) activeSubmitDialog).container, getResourceProvider());
            } else if (BulletinFactory.canShowBulletin(this)) {
                factory = BulletinFactory.of(this);
            }
            if (factory != null) {
                dismissActiveTimerBulletin();
                Bulletin bulletin = factory.createSimpleBulletin(iconRawId, text, 2, duration);
                activeTimerBulletin = bulletin;
                bulletin.show();
            }
        } catch (Throwable ignored) {
        }
        View target = resolveBulletinAnnounceTarget(announceFallback);
        if (target != null) {
            target.announceForAccessibility(text);
        }
    }

    private void toggleTimerVisibility() {
        if (!guardAttemptEditable()) return;
        if (!isSameActiveAccountAndOwner(capturedAccountSlot, capturedOwnerUid, capturedAccountGeneration)) return;
        if (sessionTimer.getTimeLimitSeconds() <= 0) return;
        int left = computeSecondsLeft();
        if (!timerUxState.canHideTimer(left)) {
            String msg = resolveLocalizedUiText(
                    preferHindi,
                    R.string.EveTimerHiddenBlocked,
                    "\u0905\u0902\u0924\u093f\u092e 5 \u092e\u093f\u0928\u091f \u092e\u0947\u0902 \u091f\u093e\u0907\u092e\u0930 \u0926\u093f\u0916\u093e\u0908 \u0926\u0947\u0924\u093e \u0930\u0939\u0947\u0917\u093e\u0964");
            showPlayerBulletin(R.raw.info, msg, Bulletin.DURATION_LONG, timerContainer);
            return;
        }
        boolean hidden = timerUxState.toggleHidden(left);
        lastRenderedTimerHidden = null;
        lastRenderedCanHide = null;
        updateTimerPill(left);
        saveDraftAnswers();
        if (timerContainer != null) {
            timerContainer.announceForAccessibility(
                    buildTimerAccessibilityDescription(left, hidden, true, preferHindi));
        }
    }

    private void presentTimeWarning(@NonNull TimerWarning warning, boolean autoRevealed) {
        if (destroyed || finishedAttempt || attemptFinalized || finalizationCoordinator.isFinalized() || isExamExpiredNow()) {
            return;
        }
        String msg;
        int duration;
        if (warning == TimerWarning.ONE_MINUTE) {
            msg = resolveLocalizedUiText(
                    preferHindi,
                    R.string.EveTimerWarningOneMin,
                    "1 \u092e\u093f\u0928\u091f \u0936\u0947\u0937 \u0939\u0948\u0964 \u0938\u092e\u092f \u0938\u092e\u093e\u092a\u094d\u0924 \u0939\u094b\u0928\u0947 \u0938\u0947 \u092a\u0939\u0932\u0947 \u0905\u092a\u0928\u0947 \u0909\u0924\u094d\u0924\u0930 \u0926\u0947\u0916 \u0932\u0947\u0902\u0964");
            duration = Bulletin.DURATION_PROLONG;
        } else {
            msg = resolveLocalizedUiText(
                    preferHindi,
                    R.string.EveTimerWarningFiveMin,
                    "5 \u092e\u093f\u0928\u091f \u0936\u0947\u0937 \u0939\u0948\u0902\u0964 \u091f\u093e\u0907\u092e\u0930 \u0905\u092c \u0926\u093f\u0916\u093e\u0908 \u0926\u0947 \u0930\u0939\u093e \u0939\u0948\u0964");
            duration = Bulletin.DURATION_LONG;
        }
        if (timerContainer != null && !isTouchExplorationEnabledSafe()) {
            timerContainer.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        }
        if (autoRevealed) {
            lastRenderedTimerHidden = null;
            lastRenderedCanHide = null;
        }
        showPlayerBulletin(R.raw.timer_toast, msg, duration, timerContainer);
    }

    private void announceTimerAutoRevealed(int secondsLeft) {
        if (timerContainer != null && !destroyed) {
            timerContainer.announceForAccessibility(
                    buildTimerAccessibilityDescription(secondsLeft, false, false, preferHindi));
        }
    }

    private boolean loadEliminationHintDismissedOffMain(@NonNull String ownerUid) {
        try {
            if (ApplicationLoader.applicationContext == null) return false;
            String key = buildElimHintPrefsKey(ownerUid);
            if (key.isEmpty()) return false;
            return ApplicationLoader.applicationContext
                    .getSharedPreferences(PREFS_DRAFTS, Context.MODE_PRIVATE)
                    .getBoolean(key, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void dismissEliminationHint() {
        if (eliminationHintDismissed) return;
        if (!isSameActiveAccountAndOwner(capturedAccountSlot, capturedOwnerUid, capturedAccountGeneration)) return;
        eliminationHintDismissed = true;
        final String key = buildElimHintPrefsKey(capturedOwnerUid);
        final int slot = capturedAccountSlot;
        final String owner = capturedOwnerUid;
        final long gen = capturedAccountGeneration;
        if (!key.isEmpty() && ApplicationLoader.applicationContext != null) {
            org.telegram.ui.eve.storage.EveStorage qStorage = capturedStorage != null
                    ? capturedStorage
                    : org.telegram.ui.eve.storage.EveStorage.getInstance(Math.max(0, slot));
            qStorage.runOnStorageQueue(() -> {
                if (ApplicationLoader.applicationContext == null) return;
                if (!EveExamRepository.getInstance().resolveOwnerUidForAccount(slot).equals(owner)
                        || EveExamRepository.getInstance().resolveAccountGeneration(slot) != gen) {
                    return;
                }
                ApplicationLoader.applicationContext
                        .getSharedPreferences(PREFS_DRAFTS, Context.MODE_PRIVATE)
                        .edit()
                        .putBoolean(key, true)
                        .apply();
            });
        }
        if (questionPagerAdapter != null && !filteredIndices.isEmpty()) {
            questionPagerAdapter.notifyItemChanged(0, PAYLOAD_REFRESH);
        }
    }

    private void triggerTutorCheck(@NonNull String questionId, @NonNull String selectedLetter) {
        if (!guardAttemptEditable()) return;
        if (test == null || tutorInFlight.contains(questionId)) return;
        final String capturedAttemptId = clientAttemptId;
        final int accountSlot = capturedAccountSlot;
        final String ownerUid = capturedOwnerUid;
        final long accountGen = capturedAccountGeneration;
        tutorInFlight.add(questionId);
        refreshVisiblePageInPlace(questionId, false);
        EveExamRepository.getInstance().checkTutorAnswer(
                accountSlot, ownerUid, accountGen,
                attemptKey, test.id, capturedAttemptId, questionId, selectedLetter, (res, err) -> {
                    tutorInFlight.remove(questionId);
                    if (destroyed
                            || attemptFinalized
                            || submitting
                            || finalizationCoordinator.isFinalized()
                            || isExamExpiredNow()
                            || !TextUtils.equals(capturedAttemptId, clientAttemptId)
                            || accountSlot != capturedAccountSlot
                            || !TextUtils.equals(ownerUid, capturedOwnerUid)
                            || accountGen != capturedAccountGeneration) {
                        return;
                    }
                    if (res != null) {
                        tutorResults.put(questionId, res);
                    } else if (!TextUtils.isEmpty(err) && BulletinFactory.canShowBulletin(EveTestPlayerFragment.this)) {
                        BulletinFactory.of(EveTestPlayerFragment.this).createErrorBulletin(err).show();
                    }
                    refreshVisiblePageInPlace(questionId, false);
                });
    }

    private void toggleReviewForCurrent() {
        if (!guardAttemptEditable()) return;
        EveExamModels.TestQuestion q = currentQuestion();
        if (q == null) return;
        if (markedForReview.contains(q.id)) {
            markedForReview.remove(q.id);
        } else {
            markedForReview.add(q.id);
        }
        saveDraftAnswers();
        syncChromeForCurrentQuestion();
    }

    private void toggleBookmarkForQuestion(String questionId) {
        if (!guardAttemptEditable()) return;
        if (TextUtils.isEmpty(questionId)) return;
        boolean next;
        if (bookmarkedIds.contains(questionId)) {
            bookmarkedIds.remove(questionId);
            next = false;
        } else {
            bookmarkedIds.add(questionId);
            next = true;
        }
        saveDraftAnswers();
        refreshVisiblePageInPlace(questionId, false);
        if (inlinePaletteAdapter != null) {
            for (int i = 0; i < filteredIndices.size(); i++) {
                int gIdx = filteredIndices.get(i);
                if (gIdx >= 0 && gIdx < allQuestions.size() && questionId.equals(allQuestions.get(gIdx).id)) {
                    if (i < inlinePaletteAdapter.getItemCount()) {
                        inlinePaletteAdapter.notifyItemChanged(i);
                    }
                    break;
                }
            }
        }
        if (getParentActivity() != null) {
            BulletinFactory.of(this).createSimpleBulletin(
                    R.raw.info, next ? "Question bookmarked" : "Bookmark removed").show();
        }
    }

    private void clearCurrentAnswer() {
        if (!guardAttemptEditable()) return;
        EveExamModels.TestQuestion q = currentQuestion();
        if (q == null) return;
        selectedAnswers.remove(q.id);
        incompatibleOptionEQuestionIds.remove(q.id);
        invalidSelectionQuestionIds.remove(q.id);
        saveDraftAnswers();
        refreshVisiblePageInPlace(q.id, true);
        syncChromeForCurrentQuestion();
    }

    private int filteredPosOf(int globalIdx) {
        return filteredIndices.indexOf(globalIdx);
    }

    private boolean isLastFilteredQuestion() {
        int pos = filteredPosOf(currentQuestionIdx);
        return pos >= 0 && pos == filteredIndices.size() - 1;
    }

    private void navigateRelative(int delta) {
        int pos = filteredPosOf(currentQuestionIdx);
        if (pos < 0) return;
        int nextPos = pos + delta;
        if (nextPos >= 0 && nextPos < filteredIndices.size()) {
            recordCurrentQuestionTime();
            int nextGlobalIdx = filteredIndices.get(nextPos);
            currentQuestionIdx = nextGlobalIdx;
            EveExamModels.TestQuestion q = currentQuestion();
            if (q != null) {
                visitedIds.add(q.id);
            }
            if (nextGlobalIdx > savedFurthestGlobalIdx) {
                savedFurthestGlobalIdx = nextGlobalIdx;
            }
            questionShownElapsedMs = SystemClock.elapsedRealtime();
            saveDraftAnswers();
            syncPagerAndUiAfterJump(false, pos);
        }
    }

    private void jumpToFilteredQuestion(int globalIdx, boolean immediate) {
        if (globalIdx < 0 || globalIdx >= allQuestions.size()) return;
        int prevPos = filteredPosOf(currentQuestionIdx);
        if (globalIdx != currentQuestionIdx) {
            recordCurrentQuestionTime();
            currentQuestionIdx = globalIdx;
            EveExamModels.TestQuestion q = currentQuestion();
            if (q != null) {
                visitedIds.add(q.id);
            }
            if (globalIdx > savedFurthestGlobalIdx) {
                savedFurthestGlobalIdx = globalIdx;
            }
            questionShownElapsedMs = SystemClock.elapsedRealtime();
            saveDraftAnswers();
        }
        syncPagerAndUiAfterJump(immediate, prevPos);
    }

    private void updateTimerPill(int secondsLeft) {
        if (timerContainer == null || circularTimerView == null || timerReadoutView == null) return;
        if (timeLimitSeconds <= 0) {
            timerContainer.setVisibility(View.GONE);
            return;
        }
        Theme.ResourcesProvider rp = getResourceProvider();
        timerContainer.setVisibility(View.VISIBLE);
        boolean hidden = timerUxState.isEffectivelyHidden(secondsLeft);
        boolean canHide = timerUxState.canHideTimer(secondsLeft);
        boolean low = isLowTimeWarning(secondsLeft, timeLimitSeconds);
        boolean styleChanged = lastRenderedTimerHidden == null
                || lastRenderedCanHide == null
                || lastRenderedTimerLow == null
                || lastRenderedTimerHidden != hidden
                || lastRenderedCanHide != canHide
                || lastRenderedTimerLow != low;
        int accentOrRed = low
                ? Theme.getColor(Theme.key_text_RedRegular, rp)
                : Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int textBlack = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int grayText = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        String formatted = formatCountdownTime(secondsLeft);

        if (styleChanged) {
            timerContainer.setBackground(Theme.createRoundRectDrawable(dp(14), Theme.multAlpha(accentOrRed, 0.12f)));
            timerContainer.setClickable(canHide);
            timerContainer.setFocusable(true);
            circularTimerView.setVisibility(hidden ? View.GONE : View.VISIBLE);
            timerReadoutView.setTextColor(hidden ? accentOrRed : (low ? accentOrRed : textBlack));
            if (timerVisibilityIcon != null) {
                if (canHide) {
                    timerVisibilityIcon.setVisibility(View.VISIBLE);
                    timerVisibilityIcon.setImageResource(hidden ? R.drawable.msg_views : R.drawable.msg_archive_hide);
                    timerVisibilityIcon.setColorFilter(new PorterDuffColorFilter(hidden ? accentOrRed : grayText, PorterDuff.Mode.MULTIPLY));
                } else {
                    timerVisibilityIcon.setVisibility(View.GONE);
                }
            }
            lastRenderedTimerHidden = hidden;
            lastRenderedCanHide = canHide;
            lastRenderedTimerLow = low;
        }

        if (hidden) {
            if (styleChanged || lastRenderedSecondsLeft == Integer.MIN_VALUE) {
                timerReadoutView.setText(resolveLocalizedUiText(
                        preferHindi, R.string.EveTimerShow, "\u091f\u093e\u0907\u092e\u0930"));
                timerContainer.setContentDescription(buildTimerAccessibilityDescription(secondsLeft, true, canHide, preferHindi));
            }
        } else if (styleChanged || secondsLeft != lastRenderedSecondsLeft) {
            circularTimerView.setTime(secondsLeft, timeLimitSeconds);
            timerReadoutView.setText(formatted);
            timerContainer.setContentDescription(buildTimerAccessibilityDescription(secondsLeft, false, canHide, preferHindi));
        }

        if (activeSubmitTimerView != null && (styleChanged || secondsLeft != lastRenderedSecondsLeft)) {
            activeSubmitTimerView.setText(LocaleController.getString(R.string.EveSubmitReviewTimeLeft) + ": " + formatted);
            activeSubmitTimerView.setTextColor(low ? accentOrRed : grayText);
        }
        if (activePaletteTimerView != null && (styleChanged || secondsLeft != lastRenderedSecondsLeft)) {
            activePaletteTimerView.setText(LocaleController.getString(R.string.EveSubmitReviewTimeLeft) + ": " + formatted);
            activePaletteTimerView.setTextColor(low ? accentOrRed : grayText);
        }
        lastRenderedSecondsLeft = secondsLeft;
    }

    private void showReportQuestionDialog(@Nullable EveExamModels.TestQuestion q) {
        Activity activity = getParentActivity();
        if (activity == null || q == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        final int[] pickedIdx = { 0 };
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(4), 0, 0);

        LinearLayout reasonGroup = EveTestResultFragment.buildReportReasonGroup(
                activity,
                EveTestResultFragment.REPORT_REASONS,
                pickedIdx,
                rp
        );
        box.addView(reasonGroup, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        org.telegram.ui.Components.EditTextBoldCursor commentInput = new org.telegram.ui.Components.EditTextBoldCursor(activity);
        commentInput.setHint("Optional details (up to 500 chars)");
        commentInput.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        commentInput.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, rp));
        commentInput.setCursorColor(Theme.getColor(Theme.key_radioBackgroundChecked, rp));
        box.addView(commentInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 20, 8, 20, 4));

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(box);

        String examName = exam != null && !exam.examName.isEmpty() ? exam.examName : (test != null ? test.getDisplayTitle() : "Test");
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, rp);
        builder.setTitle(LocaleController.getString(R.string.EveReportQuestion));
        builder.setView(scroll);
        builder.setPositiveButton("Submit Report", (d, w) -> {
            String reason = EveTestResultFragment.REPORT_REASONS[pickedIdx[0]];
            String comment = commentInput.getText() != null ? commentInput.getText().toString().trim() : "";
            EveExamRepository.getInstance().submitQuestionReport(
                    q.id,
                    attemptKey,
                    examName,
                    q.getQuestionText(preferHindi),
                    reason,
                    comment,
                    (msg, err) -> {
                        if (destroyed || getParentActivity() == null) return;
                        if (!TextUtils.isEmpty(err)) {
                            BulletinFactory.of(this).createErrorBulletin(err).show();
                        } else {
                            BulletinFactory.of(this).createSuccessBulletin(msg).show();
                        }
                    }
            );
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog dialog = builder.create();
        dialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(commentInput));
        showDialog(dialog);
    }

    private boolean isSameActiveAccountAndOwner(int accountSlot, @Nullable String ownerUid, long accountGen) {
        if (accountSlot < 0 || TextUtils.isEmpty(ownerUid)
                || org.telegram.messenger.UserConfig.selectedAccount != accountSlot) {
            return false;
        }
        EveExamRepository repo = EveExamRepository.getInstance();
        String liveOwner = repo.resolveOwnerUidForAccount(accountSlot);
        return !TextUtils.isEmpty(liveOwner)
                && TextUtils.equals(ownerUid, liveOwner)
                && repo.resolveAccountGeneration(accountSlot) == accountGen;
    }

    private boolean isReviewCallbackValid(int accountSlot, @Nullable String ownerUid, long accountGen) {
        return !destroyed
                && !finishedAttempt
                && !attemptFinalized
                && !finalizationCoordinator.isFinalized()
                && !submitting
                && !isExamExpiredNow()
                && accountSlot == capturedAccountSlot
                && TextUtils.equals(ownerUid, capturedOwnerUid)
                && accountGen == capturedAccountGeneration
                && isSameActiveAccountAndOwner(accountSlot, ownerUid, accountGen);
    }

    private void navigateToReviewTarget(int globalIdx, int accountSlot, @Nullable String ownerUid, long accountGen) {
        if (!isReviewCallbackValid(accountSlot, ownerUid, accountGen)) {
            if (!destroyed && !finishedAttempt
                    && isSameActiveAccountAndOwner(accountSlot, ownerUid, accountGen)
                    && (attemptFinalized || finalizationCoordinator.isFinalized() || isExamExpiredNow())) {
                dismissActiveSubmitDialog();
                performSubmit(true);
            }
            return;
        }
        if (globalIdx < 0 || globalIdx >= allQuestions.size()) {
            return;
        }
        dismissActivePaletteDialog();
        dismissActiveSubmitDialog();
        if (!selectedSection.isEmpty() && !filteredIndices.contains(globalIdx)) {
            applySectionFilter("");
            rebuildSectionPills();
        }
        jumpToFilteredQuestion(globalIdx, true);
    }

    private LinearLayout createReviewStatCell(
            Activity activity, String label, int value, int valueColor, Theme.ResourcesProvider rp) {
        LinearLayout cell = new LinearLayout(activity);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setPadding(dp(8), dp(10), dp(8), dp(10));

        TextView valTv = new TextView(activity);
        valTv.setText(String.valueOf(value));
        valTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f);
        valTv.setTypeface(AndroidUtilities.bold());
        valTv.setTextColor(valueColor);
        cell.addView(valTv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        TextView lblTv = new TextView(activity);
        lblTv.setText(label);
        lblTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        lblTv.setGravity(Gravity.CENTER);
        lblTv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
        cell.addView(lblTv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

        cell.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        cell.setContentDescription(label + ": " + value);
        return cell;
    }

    private void addReviewJumpRow(
            LinearLayout parent,
            Activity activity,
            String label,
            int iconRes,
            int color,
            int targetGlobalIdx,
            int accountSlot,
            @Nullable String ownerUid,
            long accountGen,
            Theme.ResourcesProvider rp) {
        BottomSheet.BottomSheetCell cell = new BottomSheet.BottomSheetCell(activity, 0, rp);
        cell.setTextAndIcon(label, iconRes);
        cell.setTextColor(color);
        cell.setIconColor(color);
        cell.setContentDescription(label + ". Tap to jump to question " + (targetGlobalIdx + 1));
        cell.setOnClickListener(v -> navigateToReviewTarget(targetGlobalIdx, accountSlot, ownerUid, accountGen));
        parent.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));
    }

    private void promptSubmitConfirmation() {
        Activity activity = getParentActivity();
        if (activity == null || submitting || finishedAttempt || allQuestions.isEmpty()) return;
        if (mistakeDrillMode) {
            finishMistakeDrill();
            return;
        }
        if (attemptFinalized || finalizationCoordinator.isFinalized() || isExamExpiredNow()) {
            dismissActiveSubmitDialog();
            performSubmit(true);
            return;
        }
        recordCurrentQuestionTime();
        dismissActivePaletteDialog();
        if (hasAnyInvalidDraftAnswer()) {
            showIncompatibleOptionEDialog(false);
            return;
        }

        final SubmitReviewSummary summary = buildSubmitReviewSummary(
                allQuestions,
                selectedAnswers,
                markedForReview,
                visitedIds,
                bookmarkedIds,
                omrFifthOptionEnabled,
                disqualifyBlankPct,
                blankPenaltyText,
                explicitEPenaltyText);

        final Theme.ResourcesProvider rp = getResourceProvider();
        final int accountSlot = capturedAccountSlot;
        final String ownerUid = capturedOwnerUid;
        final long accountGen = capturedAccountGeneration;

        int grayBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int cardBg = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
        int textBlack = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int textGray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int dividerColor = Theme.getColor(Theme.key_divider, rp);
        int accentBlue = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int greenColor = Theme.getColor(Theme.key_windowBackgroundWhiteGreenText, rp);
        int orangeColor = Theme.getColor(Theme.key_color_orange, rp);
        int redColor = Theme.getColor(Theme.key_text_RedRegular, rp);
        int hairlinePx = Math.max(1, dp(0.5f));

        // Telegram 13.x BottomSheet: solid root grayBg, drag handle, ScrollView, transparent body, rounded white cards.
        LinearLayout outer = new LinearLayout(activity);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackground(Theme.createRoundRectDrawable(dp(20), dp(20), 0, 0, grayBg));

        View handle = new View(activity);
        handle.setBackground(Theme.createRoundRectDrawable(dp(2), ColorUtils.setAlphaComponent(textGray, 90)));
        outer.addView(handle, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 10, 0, 6));

        ScrollView scrollView = new ScrollView(activity);
        scrollView.setVerticalScrollBarEnabled(false);
        scrollView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, dp(4), 0, dp(12));

        // Header: title, paper identity, total questions, and live remaining timer (timed papers only)
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(20), dp(4), dp(20), dp(12));

        TextView titleTv = new TextView(activity);
        titleTv.setText(LocaleController.getString(R.string.EveSubmitConfirmTitle));
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19f);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setTextColor(textBlack);
        header.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        String paperName = test != null && !TextUtils.isEmpty(test.getDisplayTitle())
                ? test.getDisplayTitle()
                : (exam != null ? exam.examName : "Test");
        TextView subTv = new TextView(activity);
        subTv.setText(paperName + " \u2022 " + summary.totalQuestions + " " + (summary.totalQuestions == 1 ? "Question" : "Questions"));
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        subTv.setTextColor(textGray);
        header.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));

        TextView timerTv = null;
        if (sessionTimer.getTimeLimitSeconds() > 0) {
            int left = computeSecondsLeft();
            timerTv = new TextView(activity);
            timerTv.setText(LocaleController.getString(R.string.EveSubmitReviewTimeLeft) + ": " + formatCountdownTime(left));
            timerTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            timerTv.setTypeface(AndroidUtilities.bold());
            timerTv.setTextColor(isLowTimeWarning(left, timeLimitSeconds) ? redColor : textGray);
            header.addView(timerTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));
        }
        body.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Primary mutually exclusive breakdown card: Answered A–D + (Option E) + Blank == totalQuestions
        LinearLayout summaryCard = new LinearLayout(activity);
        summaryCard.setOrientation(LinearLayout.VERTICAL);
        summaryCard.setBackground(Theme.createRoundRectDrawable(dp(16), cardBg));

        final boolean showOptionE = omrFifthOptionEnabled || summary.explicitECount > 0;
        LinearLayout statRow = new LinearLayout(activity);
        statRow.setOrientation(LinearLayout.HORIZONTAL);
        statRow.addView(createReviewStatCell(activity, LocaleController.getString(R.string.EveSubmitReviewAnswered), summary.answeredADCount, greenColor, rp),
                LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        if (showOptionE) {
            View d1 = new View(activity);
            d1.setBackgroundColor(dividerColor);
            statRow.addView(d1, new LinearLayout.LayoutParams(hairlinePx, LayoutHelper.MATCH_PARENT));
            statRow.addView(createReviewStatCell(activity, LocaleController.getString(R.string.EveSubmitReviewOptionE), summary.explicitECount, accentBlue, rp),
                    LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        }
        View d2 = new View(activity);
        d2.setBackgroundColor(dividerColor);
        statRow.addView(d2, new LinearLayout.LayoutParams(hairlinePx, LayoutHelper.MATCH_PARENT));
        statRow.addView(createReviewStatCell(activity, LocaleController.getString(R.string.EveSubmitReviewBlank), summary.completelyBlankCount, summary.completelyBlankCount > 0 ? orangeColor : textGray, rp),
                LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        summaryCard.addView(statRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Progressive disclosure for overlapping supplementary categories (Marked & Not Visited)
        View expDiv = new View(activity);
        expDiv.setBackgroundColor(dividerColor);
        summaryCard.addView(expDiv, new LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, hairlinePx));

        final boolean[] detailsExpanded = new boolean[] { false };
        TextView detailsToggle = new TextView(activity);
        detailsToggle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        detailsToggle.setTypeface(AndroidUtilities.bold());
        detailsToggle.setTextColor(accentBlue);
        detailsToggle.setGravity(Gravity.CENTER_VERTICAL);
        detailsToggle.setMinimumHeight(dp(42));
        detailsToggle.setPadding(dp(14), dp(8), dp(14), dp(8));

        LinearLayout detailsBox = new LinearLayout(activity);
        detailsBox.setOrientation(LinearLayout.VERTICAL);
        detailsBox.setPadding(dp(14), 0, dp(14), dp(12));
        detailsBox.setVisibility(View.GONE);

        StringBuilder overlapSb = new StringBuilder();
        overlapSb.append("\u2022 ").append(LocaleController.getString(R.string.EveSubmitReviewMarked)).append(": ").append(summary.markedForReviewCount);
        if (summary.markedForReviewCount > 0) {
            overlapSb.append(" (").append(summary.answeredADAndMarkedCount).append(" answered, ")
                    .append(summary.completelyBlankAndMarkedCount).append(" blank");
            if (showOptionE && summary.explicitEAndMarkedCount > 0) {
                overlapSb.append(", ").append(summary.explicitEAndMarkedCount).append(" Option E");
            }
            overlapSb.append(")");
        }
        overlapSb.append("\n\u2022 ").append(LocaleController.getString(R.string.EveSubmitReviewNotVisited)).append(": ").append(summary.notVisitedCount);
        overlapSb.append("\n\u2022 ").append(LocaleController.getString(R.string.EveSubmitReviewOverlapNote));

        TextView overlapTv = new TextView(activity);
        overlapTv.setText(overlapSb.toString());
        overlapTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        overlapTv.setLineSpacing(dp(2), 1f);
        overlapTv.setTextColor(textGray);
        detailsBox.addView(overlapTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        Runnable syncDetailsToggle = () -> {
            String base = LocaleController.getString(R.string.EveSubmitReviewDetails);
            detailsToggle.setText(base + (detailsExpanded[0] ? "  \u25B4" : "  \u25BE"));
            detailsToggle.setContentDescription(base + (detailsExpanded[0] ? ", expanded. Tap to collapse." : ", collapsed. Tap to expand."));
            detailsBox.setVisibility(detailsExpanded[0] ? View.VISIBLE : View.GONE);
        };
        syncDetailsToggle.run();
        detailsToggle.setOnClickListener(v -> {
            detailsExpanded[0] = !detailsExpanded[0];
            syncDetailsToggle.run();
        });
        summaryCard.addView(detailsToggle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        summaryCard.addView(detailsBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        body.addView(summaryCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 0, 16, 4));

        if (!summary.omrWarningText.isEmpty()) {
            TextInfoPrivacyCell omrWarnCell = new TextInfoPrivacyCell(activity, 20, rp);
            omrWarnCell.setText(summary.omrWarningText.trim());
            omrWarnCell.setTextColor(summary.blankDisqualificationExceeded ? redColor : orangeColor);
            body.addView(omrWarnCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        if (summary.invalidSelectionCount > 0) {
            TextInfoPrivacyCell invCell = new TextInfoPrivacyCell(activity, 20, rp);
            invCell.setText("\u26A0 " + summary.invalidSelectionCount + " question(s) have an unrecognized saved selection and are counted as blank.");
            invCell.setTextColor(redColor);
            body.addView(invCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        // Targeted review actions (strictly shown only when count > 0)
        boolean hasAnyJump = summary.firstBlankGlobalIdx >= 0
                || summary.firstMarkedGlobalIdx >= 0
                || (showOptionE && summary.firstExplicitEGlobalIdx >= 0)
                || summary.firstNotVisitedGlobalIdx >= 0;
        if (hasAnyJump) {
            LinearLayout jumpCard = new LinearLayout(activity);
            jumpCard.setOrientation(LinearLayout.VERTICAL);
            jumpCard.setBackground(Theme.createRoundRectDrawable(dp(16), cardBg));
            if (summary.firstBlankGlobalIdx >= 0) {
                addReviewJumpRow(jumpCard, activity,
                        LocaleController.getString(R.string.EveSubmitReviewJumpBlank) + " (" + summary.completelyBlankCount + ")",
                        R.drawable.msg_help, orangeColor, summary.firstBlankGlobalIdx, accountSlot, ownerUid, accountGen, rp);
            }
            if (summary.firstMarkedGlobalIdx >= 0) {
                addReviewJumpRow(jumpCard, activity,
                        LocaleController.getString(R.string.EveSubmitReviewJumpMarked) + " (" + summary.markedForReviewCount + ")",
                        R.drawable.msg_fave, accentBlue, summary.firstMarkedGlobalIdx, accountSlot, ownerUid, accountGen, rp);
            }
            if (showOptionE && summary.firstExplicitEGlobalIdx >= 0) {
                addReviewJumpRow(jumpCard, activity,
                        LocaleController.getString(R.string.EveSubmitReviewJumpOptionE) + " (" + summary.explicitECount + ")",
                        R.drawable.msg_list, accentBlue, summary.firstExplicitEGlobalIdx, accountSlot, ownerUid, accountGen, rp);
            }
            if (summary.firstNotVisitedGlobalIdx >= 0) {
                addReviewJumpRow(jumpCard, activity,
                        LocaleController.getString(R.string.EveSubmitReviewJumpNotVisited) + " (" + summary.notVisitedCount + ")",
                        R.drawable.msg_arrow_forward, textGray, summary.firstNotVisitedGlobalIdx, accountSlot, ownerUid, accountGen, rp);
            }
            body.addView(jumpCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 6, 16, 4));
        }

        // Continue Test & deliberate Final Submit actions
        LinearLayout actionsCard = new LinearLayout(activity);
        actionsCard.setOrientation(LinearLayout.VERTICAL);
        actionsCard.setBackground(Theme.createRoundRectDrawable(dp(16), cardBg));

        final boolean[] finalSubmitTapped = new boolean[] { false };
        BottomSheet.BottomSheetCell continueCell = new BottomSheet.BottomSheetCell(activity, 0, rp);
        continueCell.setTextAndIcon(LocaleController.getString(R.string.EveSubmitReviewContinue), R.drawable.msg_arrow_back);
        continueCell.setTextColor(textBlack);
        continueCell.setIconColor(textGray);
        continueCell.setOnClickListener(v -> {
            dismissActiveSubmitDialog();
            if (!destroyed && !finishedAttempt
                    && isSameActiveAccountAndOwner(accountSlot, ownerUid, accountGen)
                    && isExamExpiredNow() && !attemptFinalized && !finalizationCoordinator.isFinalized()) {
                performSubmit(true);
            }
        });
        actionsCard.addView(continueCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));

        BottomSheet.BottomSheetCell submitCell = new BottomSheet.BottomSheetCell(activity, 0, rp);
        submitCell.setTextAndIcon(LocaleController.getString(R.string.EveSubmitReviewFinalSubmit), R.drawable.ic_ab_done);
        submitCell.setTextColor(greenColor);
        submitCell.setIconColor(greenColor);
        submitCell.setOnClickListener(v -> {
            if (finalSubmitTapped[0]) return;
            if (!isSameActiveAccountAndOwner(accountSlot, ownerUid, accountGen)
                    || accountSlot != capturedAccountSlot
                    || !TextUtils.equals(ownerUid, capturedOwnerUid)
                    || accountGen != capturedAccountGeneration
                    || destroyed || finishedAttempt || submitting) {
                dismissActiveSubmitDialog();
                return;
            }
            finalSubmitTapped[0] = true;
            dismissActiveSubmitDialog();
            if (isExamExpiredNow() || attemptFinalized || finalizationCoordinator.isFinalized()) {
                performSubmit(true);
                return;
            }
            performSubmit(false);
        });
        actionsCard.addView(submitCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));
        body.addView(actionsCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 6, 16, 0));

        scrollView.addView(body, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        outer.addView(scrollView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 1f));

        BottomSheet sheet = new BottomSheet(activity, false, rp) {
            {
                shadowDrawable = new ColorDrawable(Color.TRANSPARENT);
            }
        };
        sheet.setCustomView(outer);
        sheet.setApplyTopPadding(false);
        sheet.setApplyBottomPadding(false);
        sheet.useBackgroundTopPadding = false;
        sheet.setBackgroundColorKey(Theme.key_windowBackgroundGray);
        sheet.fixNavigationBarKey(Theme.key_windowBackgroundGray);
        sheet.setOnDismissListener(d -> {
            activeSubmitTimerView = null;
            if (activeSubmitDialog == d) {
                activeSubmitDialog = null;
            }
            if (!finalSubmitTapped[0] && !destroyed && !finishedAttempt
                    && isSameActiveAccountAndOwner(accountSlot, ownerUid, accountGen)
                    && isExamExpiredNow() && !attemptFinalized && !finalizationCoordinator.isFinalized()) {
                performSubmit(true);
            }
        });

        dismissActiveSubmitDialog();
        activeSubmitTimerView = timerTv;
        activeSubmitDialog = sheet;
        showDialog(sheet);
    }

    private void finishMistakeDrill() {
        if (finishedAttempt) return;
        finishedAttempt = true;
        timerHandler.removeCallbacks(timerRunnable);
        List<String> newlyMasteredIds = new ArrayList<>();
        int answeredCount = 0;
        for (EveExamModels.MistakeDrillItem it : drillItems) {
            String picked = selectedAnswers.get(it.question.id);
            if (!TextUtils.isEmpty(picked)) {
                answeredCount++;
                if (picked.equalsIgnoreCase(it.correctAnswer)) {
                    newlyMasteredIds.add(it.question.id);
                }
            }
        }
        final int masteredCount = newlyMasteredIds.size();
        final int totalDrill = drillItems.size();
        if (!newlyMasteredIds.isEmpty()) {
            EveExamRepository.getInstance().setMistakesMastered(newlyMasteredIds, true, "drill", null);
        }
        Activity activity = getParentActivity();
        if (activity == null) {
            finishFragment();
            return;
        }
        String summary = String.format(Locale.US,
                "Mastered %d of %d mistakes!\n\nAttempted: %d/%d\nNewly mastered questions are automatically cleared from your Mistake Notebook.",
                masteredCount, totalDrill, answeredCount, totalDrill);
        AlertDialog.Builder b = new AlertDialog.Builder(activity, getResourceProvider());
        b.setTitle("Mistake Drill Complete");
        b.setMessage(summary);
        b.setPositiveButton("Review Solutions", (d, w) -> showDrillSolutionsDialog());
        b.setNegativeButton("Done", (d, w) -> finishFragment());
        AlertDialog summaryDialog = b.create();
        summaryDialog.setCancelable(false);
        showDialog(summaryDialog);
    }

    private void showDrillSolutionsDialog() {
        Activity activity = getParentActivity();
        if (activity == null) {
            finishFragment();
            return;
        }
        Theme.ResourcesProvider rp = getResourceProvider();
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int green = Theme.getColor(Theme.key_color_green, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);
        int divider = Theme.getColor(Theme.key_divider, rp);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), dp(12));
        scroll.addView(box);

        for (int i = 0; i < drillItems.size(); i++) {
            EveExamModels.MistakeDrillItem it = drillItems.get(i);
            String picked = selectedAnswers.get(it.question.id);
            boolean skipped = TextUtils.isEmpty(picked);
            boolean right = !skipped && picked.equalsIgnoreCase(it.correctAnswer);

            TextView qTv = new TextView(activity);
            qTv.setText((i + 1) + ". " + it.question.getQuestionText(preferHindi));
            qTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            qTv.setTypeface(AndroidUtilities.bold());
            qTv.setTextColor(black);
            box.addView(qTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, i == 0 ? 0 : 12, 0, 4));

            TextView statusTv = new TextView(activity);
            String statusText = right
                    ? ("\u2713 Correct (" + it.correctAnswer + ") \u2022 Mastered")
                    : skipped
                    ? ("Skipped \u2022 Answer: " + it.correctAnswer)
                    : ("\u2717 Your pick: " + picked + " \u2022 Answer: " + it.correctAnswer);
            statusTv.setText(statusText);
            statusTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            statusTv.setTypeface(AndroidUtilities.bold());
            statusTv.setTextColor(right ? green : (skipped ? gray : red));
            box.addView(statusTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 3));

            String exp = (preferHindi && !it.explanationHi.trim().isEmpty()) ? it.explanationHi : it.explanation;
            if (it.explanationsLocked) {
                TextView lockTv = new TextView(activity);
                lockTv.setText("Explanation locked (EVE Premium)");
                lockTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                lockTv.setTextColor(gray);
                box.addView(lockTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));
            } else if (!TextUtils.isEmpty(exp)) {
                TextView expTv = new TextView(activity);
                expTv.setText(exp);
                expTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                expTv.setTextColor(gray);
                expTv.setLineSpacing(dp(2), 1f);
                box.addView(expTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));
            }

            if (i < drillItems.size() - 1) {
                View line = new View(activity);
                line.setBackgroundColor(divider);
                box.addView(line, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 0, 8, 0, 0));
            }
        }

        AlertDialog.Builder b = new AlertDialog.Builder(activity, rp);
        b.setTitle("Drill Solutions");
        b.setView(scroll);
        b.setPositiveButton("Done", (d, w) -> finishFragment());
        b.setOnDismissListener(d -> {
            if (!isFragmentFinishing() && !destroyed) {
                finishFragment();
            }
        });
        showDialog(b.create());
    }

    private String resolvePaletteFilterLabel(@NonNull PaletteFilter filter) {
        switch (filter) {
            case ALL: return LocaleController.getString(R.string.EvePaletteFilterAll);
            case ANSWERED_AD: return LocaleController.getString(R.string.EvePaletteFilterAnswered);
            case BLANK: return LocaleController.getString(R.string.EvePaletteFilterBlank);
            case MARKED: return LocaleController.getString(R.string.EvePaletteFilterMarked);
            case ANSWERED_AND_MARKED: return LocaleController.getString(R.string.EvePaletteFilterAnsweredMarked);
            case NOT_VISITED: return LocaleController.getString(R.string.EvePaletteFilterNotVisited);
            case EXPLICIT_E: return LocaleController.getString(R.string.EvePaletteFilterOptionE);
            case BOOKMARKED: return LocaleController.getString(R.string.EvePaletteFilterBookmarked);
            case INVALID: return LocaleController.getString(R.string.EvePaletteFilterInvalid);
            default: return LocaleController.getString(R.string.EvePaletteFilterAll);
        }
    }

    private void bindPaletteCellVisuals(
            @NonNull TextView numberTv,
            @NonNull TextView badgeTv,
            @NonNull View bookmarkDot,
            @NonNull PaletteItemState item,
            int cornerDp,
            int badgeSizeDp,
            @Nullable Theme.ResourcesProvider rp) {
        int green = Theme.getColor(Theme.key_color_green, rp);
        int markedColor = resolveMarkedReviewColor(rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int btnText = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
        int grayBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int divider = Theme.getColor(Theme.key_divider, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);

        int fill;
        int txtColor;
        int stroke = 0;
        int strokePx = 0;
        String badgeText = "";
        int badgeBg = 0;

        if (item.invalidSelection) {
            fill = Theme.multAlpha(red, 0.14f);
            txtColor = red;
            stroke = red;
            strokePx = Math.max(1, dp(1.5f));
            badgeText = "!";
            badgeBg = red;
        } else if (item.primaryBucket == QuestionPrimaryBucket.EXPLICIT_E) {
            fill = Theme.multAlpha(accent, 0.18f);
            txtColor = accent;
            stroke = item.marked ? markedColor : accent;
            strokePx = Math.max(1, dp(item.marked ? 2f : 1.25f));
            badgeText = item.marked ? "E\u2022" : "E";
            badgeBg = item.marked ? markedColor : accent;
        } else if (item.primaryBucket == QuestionPrimaryBucket.ANSWERED_AD && item.marked) {
            fill = markedColor;
            txtColor = btnText;
            stroke = green;
            strokePx = Math.max(2, dp(2f));
            badgeText = "\u2022";
            badgeBg = green;
        } else if (item.marked) {
            fill = markedColor;
            txtColor = btnText;
            badgeText = "\u2022";
            badgeBg = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        } else if (item.primaryBucket == QuestionPrimaryBucket.ANSWERED_AD) {
            fill = green;
            txtColor = btnText;
        } else if (item.visited) {
            fill = Theme.multAlpha(accent, 0.14f);
            txtColor = accent;
            stroke = Theme.multAlpha(accent, 0.55f);
            strokePx = Math.max(1, dp(1f));
        } else {
            fill = grayBg;
            txtColor = gray;
            stroke = Theme.multAlpha(divider, 0.7f);
            strokePx = Math.max(1, dp(1f));
        }

        if (item.current) {
            stroke = item.invalidSelection ? red : accent;
            strokePx = Math.max(2, dp(2.5f));
        }

        numberTv.setText(String.valueOf(item.questionNumber));
        numberTv.setTextColor(txtColor);
        numberTv.setTypeface((item.current || item.invalidSelection) ? AndroidUtilities.bold() : Typeface.DEFAULT);
        numberTv.setBackground(createRoundedBorderSelectorDrawable(
                dp(cornerDp), fill, stroke, strokePx, Theme.getColor(Theme.key_listSelector, rp)));

        if (!badgeText.isEmpty()) {
            badgeTv.setVisibility(View.VISIBLE);
            badgeTv.setText(badgeText);
            badgeTv.setTextColor(btnText);
            badgeTv.setBackground(Theme.createRoundRectDrawable(dp(badgeSizeDp / 2f), badgeBg));
        } else {
            badgeTv.setVisibility(View.GONE);
            badgeTv.setText("");
            badgeTv.setBackground(null);
        }

        if (item.bookmarked) {
            bookmarkDot.setVisibility(View.VISIBLE);
            bookmarkDot.setBackground(Theme.createRoundRectDrawable(dp(4), orange));
        } else {
            bookmarkDot.setVisibility(View.GONE);
            bookmarkDot.setBackground(null);
        }
    }

    private FrameLayout createPaletteBadgeCell(
            Context ctx, int numberTextSizeDp, int badgeWidthDp, int badgeHeightDp, int dotSizeDp) {
        FrameLayout wrap = new FrameLayout(ctx);

        TextView numTv = new TextView(ctx);
        numTv.setGravity(Gravity.CENTER);
        numTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, numberTextSizeDp);
        numTv.setMaxLines(1);
        numTv.setIncludeFontPadding(false);
        wrap.addView(numTv, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        TextView badgeTv = new TextView(ctx);
        badgeTv.setGravity(Gravity.CENTER);
        badgeTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 8.5f);
        badgeTv.setTypeface(AndroidUtilities.bold());
        badgeTv.setIncludeFontPadding(false);
        badgeTv.setPadding(dp(2), 0, dp(2), 0);
        badgeTv.setVisibility(View.GONE);
        wrap.addView(badgeTv, LayoutHelper.createFrame(
                badgeWidthDp, badgeHeightDp, Gravity.TOP | Gravity.END, 0, 1, 1, 0));

        View dot = new View(ctx);
        dot.setVisibility(View.GONE);
        wrap.addView(dot, LayoutHelper.createFrame(
                dotSizeDp, dotSizeDp, Gravity.TOP | Gravity.START, 2, 2, 0, 0));

        wrap.setTag(new PaletteCellViews(numTv, badgeTv, dot));
        return wrap;
    }

    private static final class PaletteCellViews {
        final TextView numberTv;
        final TextView badgeTv;
        final View bookmarkDot;

        PaletteCellViews(TextView numberTv, TextView badgeTv, View bookmarkDot) {
            this.numberTv = numberTv;
            this.badgeTv = badgeTv;
            this.bookmarkDot = bookmarkDot;
        }
    }

    private void showFullPaletteLegendSheet() {
        Activity activity = getParentActivity();
        if (activity == null || destroyed || finishedAttempt || allQuestions.isEmpty()) return;
        if (isExamExpiredNow() || attemptFinalized || finalizationCoordinator.isFinalized()) {
            dismissActivePaletteDialog();
            performSubmit(true);
            return;
        }

        final Theme.ResourcesProvider rp = getResourceProvider();
        final int accountSlot = capturedAccountSlot;
        final String ownerUid = capturedOwnerUid;
        final long accountGen = capturedAccountGeneration;

        final List<PaletteItemState> allStates = buildPaletteItemStates(
                allQuestions, selectedAnswers, markedForReview, visitedIds, bookmarkedIds,
                currentQuestionIdx, omrFifthOptionEnabled);
        final SubmitReviewSummary summary = buildSubmitReviewSummary(
                allQuestions, selectedAnswers, markedForReview, visitedIds, bookmarkedIds,
                omrFifthOptionEnabled, disqualifyBlankPct, blankPenaltyText, explicitEPenaltyText);

        int grayBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int cardBg = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int btnText = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);
        int selector = Theme.getColor(Theme.key_listSelector, rp);

        // Telegram 13.x BottomSheet with recycled RecyclerListView + GridLayoutManager.
        LinearLayout outer = new LinearLayout(activity);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackground(Theme.createRoundRectDrawable(dp(20), dp(20), 0, 0, grayBg));

        View handle = new View(activity);
        handle.setBackground(Theme.createRoundRectDrawable(dp(2), ColorUtils.setAlphaComponent(gray, 90)));
        outer.addView(handle, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 10, 0, 6));

        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(20), dp(2), dp(20), dp(6));

        TextView title = new TextView(activity);
        title.setText(LocaleController.getString(R.string.EvePaletteTitle) + " (" + allQuestions.size() + ")");
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f);
        title.setTypeface(AndroidUtilities.bold());
        title.setTextColor(black);
        header.addView(title, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView timerTv = null;
        if (sessionTimer.getTimeLimitSeconds() > 0) {
            int left = computeSecondsLeft();
            timerTv = new TextView(activity);
            timerTv.setText(LocaleController.getString(R.string.EveSubmitReviewTimeLeft) + ": " + formatCountdownTime(left));
            timerTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            timerTv.setTypeface(AndroidUtilities.bold());
            timerTv.setTextColor(isLowTimeWarning(left, timeLimitSeconds) ? red : gray);
            header.addView(timerTv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 0, 0, 0));
        }
        outer.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView legendHint = new TextView(activity);
        legendHint.setText(LocaleController.getString(R.string.EvePaletteLegendHint));
        legendHint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        legendHint.setTextColor(gray);
        legendHint.setPadding(dp(20), 0, dp(20), dp(8));
        outer.addView(legendHint, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Contextual interactive filter bar (zero state mutation on switch)
        List<PaletteFilter> availableFilters = new ArrayList<>();
        availableFilters.add(PaletteFilter.ALL);
        availableFilters.add(PaletteFilter.ANSWERED_AD);
        availableFilters.add(PaletteFilter.BLANK);
        availableFilters.add(PaletteFilter.MARKED);
        availableFilters.add(PaletteFilter.ANSWERED_AND_MARKED);
        availableFilters.add(PaletteFilter.NOT_VISITED);
        if (omrFifthOptionEnabled || summary.explicitECount > 0) {
            availableFilters.add(PaletteFilter.EXPLICIT_E);
        }
        availableFilters.add(PaletteFilter.BOOKMARKED);
        if (summary.invalidSelectionCount > 0) {
            availableFilters.add(PaletteFilter.INVALID);
        }

        final PaletteFilter[] activeFilter = new PaletteFilter[] { PaletteFilter.ALL };
        final List<PaletteItemState> currentFiltered = new ArrayList<>(allStates);
        final List<TextView> chipViews = new ArrayList<>(availableFilters.size());

        HorizontalScrollView filterScroll = new HorizontalScrollView(activity);
        filterScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout filterRow = new LinearLayout(activity);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        filterRow.setPadding(dp(16), 0, dp(16), dp(8));
        filterScroll.addView(filterRow);
        outer.addView(filterScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Grid container inside rounded card surface
        int screenWidthDp = (int) (activity.getResources().getDisplayMetrics().widthPixels / Math.max(1f, AndroidUtilities.density));
        int availableGridWidthDp = Math.max(200, screenWidthDp - 32 - 16);
        final int spanCount = computePaletteSpanCount(availableGridWidthDp, 58);
        int maxGridHeightPx = Math.min(dp(360), Math.max(dp(180), (int) (activity.getResources().getDisplayMetrics().heightPixels * 0.48f)));

        FrameLayout gridCard = new FrameLayout(activity);
        gridCard.setBackground(Theme.createRoundRectDrawable(dp(16), cardBg));
        gridCard.setPadding(dp(8), dp(8), dp(8), dp(8));

        final RecyclerListView gridView = new RecyclerListView(activity, rp);
        final GridLayoutManager glm = new GridLayoutManager(activity, spanCount);
        gridView.setLayoutManager(glm);
        gridView.setItemAnimator(null);
        gridView.setClipToPadding(false);
        gridView.setVerticalScrollBarEnabled(true);
        gridView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

        final TextView emptyView = new TextView(activity);
        emptyView.setText(LocaleController.getString(R.string.EvePaletteEmptyFilter));
        emptyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setTextColor(gray);
        emptyView.setPadding(dp(16), dp(32), dp(16), dp(32));
        emptyView.setVisibility(View.GONE);

        final FullPaletteAdapter adapter = new FullPaletteAdapter(
                currentFiltered, accountSlot, ownerUid, accountGen, rp);
        gridView.setAdapter(adapter);
        gridCard.addView(gridView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        gridCard.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        outer.addView(gridCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, maxGridHeightPx, 16, 0, 16, 12));

        Runnable refreshChips = () -> {
            for (int i = 0; i < availableFilters.size(); i++) {
                PaletteFilter f = availableFilters.get(i);
                TextView chip = chipViews.get(i);
                boolean selected = f == activeFilter[0];
                int count = countForPaletteFilter(summary, f);
                String label = resolvePaletteFilterLabel(f) + " (" + count + ")";
                chip.setText(label);
                chip.setSelected(selected);
                chip.setContentDescription(label + (selected ? ", selected" : ""));
                int bg = selected ? accent : cardBg;
                int tc = selected ? btnText : (f == PaletteFilter.INVALID && count > 0 ? red : black);
                chip.setTextColor(tc);
                chip.setBackground(createRoundedBorderSelectorDrawable(
                        dp(16), bg, selected ? 0 : Theme.getColor(Theme.key_divider, rp), selected ? 0 : Math.max(1, dp(0.75f)), selector));
            }
        };

        for (int i = 0; i < availableFilters.size(); i++) {
            final PaletteFilter f = availableFilters.get(i);
            TextView chip = new TextView(activity);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            chip.setTypeface(AndroidUtilities.bold());
            chip.setGravity(Gravity.CENTER);
            chip.setMinimumHeight(dp(34));
            chip.setPadding(dp(12), dp(6), dp(12), dp(6));
            chip.setOnClickListener(v -> {
                if (destroyed || finishedAttempt || !isSameActiveAccountAndOwner(accountSlot, ownerUid, accountGen)) {
                    dismissActivePaletteDialog();
                    return;
                }
                if (isExamExpiredNow() || attemptFinalized || finalizationCoordinator.isFinalized()) {
                    dismissActivePaletteDialog();
                    performSubmit(true);
                    return;
                }
                activeFilter[0] = f;
                currentFiltered.clear();
                for (int k = 0; k < allStates.size(); k++) {
                    PaletteItemState st = allStates.get(k);
                    if (st.matchesFilter(f)) {
                        currentFiltered.add(st);
                    }
                }
                adapter.notifyDataSetChanged();
                refreshChips.run();
                boolean empty = currentFiltered.isEmpty();
                emptyView.setVisibility(empty ? View.VISIBLE : View.GONE);
                gridView.setVisibility(empty ? View.GONE : View.VISIBLE);
                if (!empty) {
                    int scrollPos = 0;
                    for (int k = 0; k < currentFiltered.size(); k++) {
                        if (currentFiltered.get(k).current) {
                            scrollPos = k;
                            break;
                        }
                    }
                    glm.scrollToPositionWithOffset(scrollPos, dp(48));
                }
                v.announceForAccessibility(resolvePaletteFilterLabel(f) + ", " + currentFiltered.size() + " questions");
            });
            chipViews.add(chip);
            filterRow.addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
        }
        refreshChips.run();

        // Reveal current question immediately on open without unnecessary manual scrolling
        int initialPos = Math.max(0, Math.min(allStates.size() - 1, currentQuestionIdx));
        gridView.post(() -> glm.scrollToPositionWithOffset(initialPos, dp(56)));

        BottomSheet sheet = new BottomSheet(activity, false, rp) {
            {
                shadowDrawable = new ColorDrawable(Color.TRANSPARENT);
            }
        };
        sheet.setCustomView(outer);
        sheet.setApplyTopPadding(false);
        sheet.setApplyBottomPadding(false);
        sheet.useBackgroundTopPadding = false;
        sheet.setBackgroundColorKey(Theme.key_windowBackgroundGray);
        sheet.fixNavigationBarKey(Theme.key_windowBackgroundGray);
        sheet.setOnDismissListener(d -> {
            if (activePaletteDialog == d) {
                activePaletteDialog = null;
                activePaletteTimerView = null;
            }
        });

        dismissActivePaletteDialog();
        activePaletteTimerView = timerTv;
        activePaletteDialog = sheet;
        showDialog(sheet);
    }

    private final class FullPaletteAdapter extends RecyclerView.Adapter<FullPaletteAdapter.Holder> {
        private final List<PaletteItemState> items;
        private final int accountSlot;
        private final String ownerUid;
        private final long accountGen;
        private final Theme.ResourcesProvider rp;

        FullPaletteAdapter(
                List<PaletteItemState> items,
                int accountSlot,
                String ownerUid,
                long accountGen,
                Theme.ResourcesProvider rp) {
            this.items = items;
            this.accountSlot = accountSlot;
            this.ownerUid = ownerUid;
            this.accountGen = accountGen;
            this.rp = rp;
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            FrameLayout cell = createPaletteBadgeCell(parent.getContext(), 13, 20, 14, 7);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT, dp(48));
            int m = dp(4);
            lp.setMargins(m, m, m, m);
            cell.setLayoutParams(lp);
            return new Holder(cell);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            if (position < 0 || position >= items.size()) return;
            PaletteItemState item = items.get(position);
            FrameLayout wrap = (FrameLayout) holder.itemView;
            PaletteCellViews views = (PaletteCellViews) wrap.getTag();
            bindPaletteCellVisuals(views.numberTv, views.badgeTv, views.bookmarkDot, item, 10, 14, rp);
            wrap.setSelected(item.current);
            wrap.setContentDescription(item.buildContentDescription());
            final int targetGlobalIdx = item.globalIdx;
            wrap.setOnClickListener(v -> navigateToReviewTarget(targetGlobalIdx, accountSlot, ownerUid, accountGen));
        }

        @Override
        public int getItemCount() {
            return items.size();
        }

        final class Holder extends RecyclerView.ViewHolder {
            Holder(@NonNull View itemView) {
                super(itemView);
            }
        }
    }

    private void performSubmit(boolean autoSubmitted) {
        if (mistakeDrillMode) {
            finishMistakeDrill();
            return;
        }
        if (finishedAttempt) return;
        final boolean expiredNow = autoSubmitted || isExamExpiredNow();

        // Pre-expiry only: allow legitimate review/correction before finalizing.
        if (!finalizationCoordinator.isFinalized()
                && !attemptFinalized
                && !expiredNow
                && hasAnyInvalidDraftAnswer()) {
            showIncompatibleOptionEDialog(false);
            return;
        }

        // Exact-once synchronous freeze before any async work or early return.
        timerHandler.removeCallbacks(timerRunnable);
        dismissActivePaletteDialog();
        dismissActiveSubmitDialog();
        dismissActiveTimerBulletin();
        FinalizationSnapshot frozen = finalizationCoordinator.getSnapshot();
        final boolean alreadyFrozen = frozen != null;
        if (frozen == null) {
            recordCurrentQuestionTime();
            if (clientAttemptId == null || clientAttemptId.trim().isEmpty()) {
                clientAttemptId = java.util.UUID.randomUUID().toString();
            }
            int frozenRemaining = sessionTimer.freeze(expiredNow, SystemClock.elapsedRealtime());
            String frozenExamName = exam != null && !exam.examName.isEmpty()
                    ? exam.examName
                    : (test != null ? test.getDisplayTitle() : "Test");
            String frozenCategory = exam != null ? exam.category : "General";
            FinalizationSnapshot candidate = new FinalizationSnapshot(
                    attemptKey,
                    clientAttemptId,
                    frozenExamName,
                    frozenCategory,
                    capturedAccountSlot,
                    capturedOwnerUid,
                    capturedAccountGeneration,
                    startedAtWallMs,
                    frozenRemaining,
                    autoSubmitted,
                    expiredNow,
                    omrFifthOptionEnabled,
                    allQuestions,
                    selectedAnswers,
                    bookmarkedIds,
                    markedForReview,
                    perQuestionSeconds,
                    firstSelectedAnswers,
                    incompatibleOptionEQuestionIds);
            frozen = finalizationCoordinator.freezeOnce(candidate);
            remainingSeconds = frozen.remainingSecondsAtFreeze;
            attemptFinalized = true;
            pendingSavedDurably = false;
            submitState = EveExamModels.PendingSubmitState.FINALIZED_PENDING;
            if (contentContainer != null && (expiredNow || frozen.hasInvalidSelection)) {
                contentContainer.setVisibility(View.GONE);
            }
            // Checked off-main persistence from immutable frozen snapshot (never drops invalid/Option E).
            persistFinalizedDraftChecked(frozen, frozen.hasInvalidSelection);
        } else {
            attemptFinalized = true;
            remainingSeconds = frozen.remainingSecondsAtFreeze;
        }

        final boolean isIncompatibleFrozen = frozen.hasInvalidSelection;
        if (isIncompatibleFrozen) {
            submitting = false;
            submitState = EveExamModels.PendingSubmitState.FINALIZED_PENDING;
            if (alreadyFrozen) {
                updateOfflineBannerVisibility();
                if (actionBar != null) {
                    FinalizedDraftStatus ds = finalizationCoordinator.getDraftStatus();
                    if (ds == FinalizedDraftStatus.SAVED_DURABLY) {
                        actionBar.setSubtitle("Time up \u2014 reconciliation required");
                    } else if (ds == FinalizedDraftStatus.SAVING) {
                        actionBar.setSubtitle("Time up \u2014 saving frozen draft...");
                    } else {
                        actionBar.setSubtitle("Time up \u2014 draft not saved");
                    }
                }
                showIncompatibleOptionEDialog(true);
            }
            return;
        }

        if (submitting) {
            return;
        }

        // Guard missing/invalid bound identity without reopening the finalized attempt.
        if (frozen.accountSlot < 0 || frozen.ownerUid.trim().isEmpty()) {
            submitting = false;
            pendingSavedDurably = false;
            submitState = EveExamModels.PendingSubmitState.AUTH_REQUIRED;
            updateOfflineBannerVisibility();
            if (actionBar != null) {
                actionBar.setSubtitle("Sign in required \u2014 not saved");
            }
            return;
        }

        // Fast retry path when immutable snapshot was already serialized off-main.
        JSONArray alreadySerialized = finalizationCoordinator.getSerializedAnswers();
        if (alreadySerialized != null) {
            submitting = true;
            submitState = EveExamModels.PendingSubmitState.SUBMITTING;
            updateOfflineBannerVisibility();
            if (actionBar != null) {
                actionBar.setSubtitle(frozen.expiredAtFreeze ? "Time up \u2014 saving & submitting..." : "Saving & submitting answers...");
            }
            dispatchSerializedSubmit(frozen, alreadySerialized);
            return;
        }

        if (!finalizationCoordinator.tryBeginSerialization()) {
            return;
        }
        submitting = true;
        submitState = EveExamModels.PendingSubmitState.SUBMITTING;
        updateOfflineBannerVisibility();
        if (actionBar != null) {
            actionBar.setSubtitle(frozen.expiredAtFreeze ? "Time up \u2014 preparing & saving..." : "Preparing & saving answers...");
        }

        final FinalizationSnapshot snapToSerialize = frozen;
        final org.telegram.ui.eve.storage.EveStorage submitStorage = capturedStorage != null
                ? capturedStorage
                : org.telegram.ui.eve.storage.EveStorage.getInstance(Math.max(0, snapToSerialize.accountSlot));

        // Reuse existing EveStorage serial queue for off-main JSON serialization (zero UI-thread JSON work).
        submitStorage.runOnStorageQueue(() -> {
            final EveExamRepository repo = EveExamRepository.getInstance();
            final boolean identityMatches =
                    repo.resolveOwnerUidForAccount(snapToSerialize.accountSlot).equals(snapToSerialize.ownerUid)
                            && repo.resolveAccountGeneration(snapToSerialize.accountSlot) == snapToSerialize.accountGeneration;
            if (!identityMatches) {
                finalizationCoordinator.markSerializationFailed("Account changed during submission preparation.");
                AndroidUtilities.runOnUIThread(() -> {
                    submitting = false;
                    pendingSavedDurably = false;
                    submitState = EveExamModels.PendingSubmitState.AUTH_REQUIRED;
                    updateOfflineBannerVisibility();
                    if (destroyed || getParentActivity() == null) return;
                    if (actionBar != null) {
                        actionBar.setSubtitle("Account changed \u2014 draft preserved");
                    }
                    dismissActiveSubmitDialog();
                    AlertDialog.Builder dlg = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
                    dlg.setTitle("Account Changed");
                    dlg.setMessage("Your active account changed while preparing your submission. Your frozen answers remain preserved for your original account and were NOT submitted.");
                    dlg.setPositiveButton("Back", (d, w) -> finishFragment());
                    activeSubmitDialog = dlg.create();
                    showDialog(activeSubmitDialog);
                });
                return;
            }
            JSONArray serialized;
            try {
                serialized = serializeFinalizationSnapshot(snapToSerialize);
            } catch (Throwable err) {
                finalizationCoordinator.markSerializationFailed(err.getMessage());
                FileLog.e("EveTestPlayer: failed to serialize finalized answer snapshot off-main", err);
                AndroidUtilities.runOnUIThread(() -> {
                    submitting = false;
                    pendingSavedDurably = false;
                    submitState = EveExamModels.PendingSubmitState.FINALIZED_PENDING;
                    updateOfflineBannerVisibility();
                    if (destroyed || getParentActivity() == null) return;
                    if (actionBar != null) {
                        actionBar.setSubtitle("Could not prepare submission \u2014 retry");
                    }
                    dismissActiveSubmitDialog();
                    AlertDialog.Builder errDlg = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
                    errDlg.setTitle("Could Not Prepare Submission");
                    errDlg.setMessage("Your exam remains finalized and your frozen answers are preserved. Please retry submitting.");
                    errDlg.setPositiveButton("Retry Submit", (d, w) -> performSubmit(snapToSerialize.expiredAtFreeze));
                    errDlg.setNegativeButton("Close", null);
                    activeSubmitDialog = errDlg.create();
                    showDialog(activeSubmitDialog);
                });
                return;
            }

            finalizationCoordinator.markSerializationSucceeded(serialized);
            if (!snapToSerialize.firstSelectedAnswers.isEmpty()) {
                repo.saveFirstAnswerPicksForIdentity(
                        snapToSerialize.accountSlot,
                        snapToSerialize.ownerUid,
                        snapToSerialize.accountGeneration,
                        submitStorage,
                        snapToSerialize.attemptKey,
                        snapToSerialize.firstSelectedAnswers);
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed || getParentActivity() == null) {
                    submitting = false;
                    return;
                }
                if (!repo.resolveOwnerUidForAccount(snapToSerialize.accountSlot).equals(snapToSerialize.ownerUid)
                        || repo.resolveAccountGeneration(snapToSerialize.accountSlot) != snapToSerialize.accountGeneration) {
                    submitting = false;
                    pendingSavedDurably = false;
                    submitState = EveExamModels.PendingSubmitState.AUTH_REQUIRED;
                    updateOfflineBannerVisibility();
                    return;
                }
                dispatchSerializedSubmit(snapToSerialize, serialized);
            });
        });
    }

    private void dispatchSerializedSubmit(
            @NonNull FinalizationSnapshot frozen,
            @NonNull JSONArray serializedAnswers) {
        final org.telegram.ui.eve.storage.EveStorage submitStorage = capturedStorage;
        EveExamRepository.getInstance().submitAttemptWithStatus(
                frozen.accountSlot,
                frozen.ownerUid,
                frozen.accountGeneration,
                submitStorage,
                frozen.attemptKey,
                frozen.examName,
                frozen.category,
                frozen.clientAttemptId,
                serializedAnswers,
                outcome -> {
                    submitting = false;
                    if (destroyed || getParentActivity() == null) return;
                    if (outcome != null && outcome.isCompleted()) {
                        pendingOfflineSubmit = false;
                        pendingSavedDurably = true;
                        submitState = EveExamModels.PendingSubmitState.COMPLETED;
                        finishedAttempt = true;
                        if (activePlayerInstance == this) {
                            activePlayerInstance = null;
                        }
                        updateOfflineBannerVisibility();
                        clearSavedDraft();
                        openResultSafely(outcome.result);
                        org.telegram.ui.eve.auth.EveMaintenanceFragment.applyPendingMaintenanceIfNeeded(getParentLayout());
                        return;
                    }

                    boolean savedLocally = outcome != null && outcome.savedLocally;
                    submitState = outcome != null ? outcome.state : EveExamModels.PendingSubmitState.RETRYABLE_FAILURE;
                    pendingSavedDurably = savedLocally;
                    pendingOfflineSubmit = savedLocally;
                    saveDraftAnswers(true);
                    updateOfflineBannerVisibility();

                    String errMsg = (outcome != null && !TextUtils.isEmpty(outcome.errorMessage))
                            ? outcome.errorMessage
                            : "Unable to complete submission right now.";
                    Activity act = getParentActivity();
                    dismissActiveSubmitDialog();

                    if (!savedLocally) {
                        if (actionBar != null) {
                            actionBar.setSubtitle("Not saved \u2014 retry saving");
                        }
                        if (act != null) {
                            AlertDialog.Builder dlg = new AlertDialog.Builder(act, getResourceProvider());
                            dlg.setTitle("Could Not Save Answers");
                            dlg.setMessage(errMsg + "\n\nDo not close this screen until your answers are saved.");
                            dlg.setPositiveButton("Retry Save & Submit", (d, w) -> performSubmit(false));
                            dlg.setNegativeButton("Stay on Screen", null);
                            activeSubmitDialog = dlg.create();
                            showDialog(activeSubmitDialog);
                        }
                        return;
                    }

                    if (submitState == EveExamModels.PendingSubmitState.AUTH_REQUIRED) {
                        if (actionBar != null) {
                            actionBar.setSubtitle("Saved \u2014 sign in to submit");
                        }
                        if (act != null) {
                            AlertDialog.Builder dlg = new AlertDialog.Builder(act, getResourceProvider());
                            dlg.setTitle("Sign In Required");
                            dlg.setMessage(errMsg + "\n\nYour finalized answers are saved on this device for your original account.");
                            dlg.setPositiveButton("OK", null);
                            activeSubmitDialog = dlg.create();
                            showDialog(activeSubmitDialog);
                        }
                        return;
                    }

                    if (submitState == EveExamModels.PendingSubmitState.NON_RETRYABLE_REJECTED) {
                        if (actionBar != null) {
                            actionBar.setSubtitle("Submission rejected");
                        }
                        if (act != null) {
                            AlertDialog.Builder dlg = new AlertDialog.Builder(act, getResourceProvider());
                            dlg.setTitle("Submission Rejected");
                            dlg.setMessage(errMsg + "\n\nYour finalized answers remain preserved on this device.");
                            dlg.setPositiveButton("Back", (d, w) -> finishFragment());
                            dlg.setNegativeButton("Stay", null);
                            activeSubmitDialog = dlg.create();
                            showDialog(activeSubmitDialog);
                        }
                        return;
                    }

                    if (actionBar != null) {
                        actionBar.setSubtitle("Saved locally \u2014 pending submit");
                    }
                    if (act != null) {
                        AlertDialog.Builder retryDlg = new AlertDialog.Builder(act, getResourceProvider());
                        retryDlg.setTitle("Answers Saved on Device");
                        retryDlg.setMessage(errMsg + "\n\nYour answers are finalized and saved on this device. Retry when your connection stabilizes.");
                        retryDlg.setPositiveButton("Retry Submit", (d, w) -> performSubmit(false));
                        retryDlg.setNegativeButton("Stay on Test", null);
                        activeSubmitDialog = retryDlg.create();
                        showDialog(activeSubmitDialog);
                    } else {
                        BulletinFactory.of(this).createErrorBulletin("Answers Saved on Device \u2014 Retry Submit").show();
                    }
                });
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (!invoked) {
            return super.onBackPressed(false);
        }
        if (finishedAttempt || allQuestions.isEmpty() || mistakeDrillMode) {
            return super.onBackPressed(true);
        }
        if (attemptFinalized) {
            FinalizedDraftStatus ds = finalizationCoordinator.getDraftStatus();
            boolean isIncompatibleFrozen = hasAnyInvalidDraftAnswer();
            if (isIncompatibleFrozen) {
                if (ds == FinalizedDraftStatus.SAVED_DURABLY) {
                    return super.onBackPressed(true);
                }
                showIncompatibleOptionEDialog(true);
                return false;
            }
            if (pendingSavedDurably) {
                return super.onBackPressed(true);
            }
            Activity act = getParentActivity();
            if (act == null) {
                return super.onBackPressed(true);
            }
            dismissActiveSubmitDialog();
            if (ds == FinalizedDraftStatus.SAVING) {
                AlertDialog.Builder waitDlg = new AlertDialog.Builder(act, getResourceProvider());
                waitDlg.setTitle("Saving Frozen Answers");
                waitDlg.setMessage("Your finalized answers are still being saved on this device. Please wait until saving completes.");
                AlertDialog d = waitDlg.create();
                d.setCancelable(false);
                activeSubmitDialog = d;
                showDialog(d);
                return false;
            }
            AlertDialog.Builder warn = new AlertDialog.Builder(act, getResourceProvider());
            warn.setTitle("Answers Not Saved Yet");
            warn.setMessage(ds == FinalizedDraftStatus.SAVED_DURABLY
                    ? "Your draft is saved on this device, but your submission is not queued yet."
                    : "Your finalized answers have not been saved on this device yet. Do not leave until saving succeeds.");
            warn.setPositiveButton("Retry Save & Submit", (d, w) -> performSubmit(false));
            warn.setNegativeButton("Stay on Screen", null);
            AlertDialog dialog = warn.create();
            dialog.setCancelable(false);
            activeSubmitDialog = dialog;
            showDialog(dialog);
            return false;
        }
        Activity activity = getParentActivity();
        if (activity == null) {
            return super.onBackPressed(true);
        }
        Theme.ResourcesProvider rp = getResourceProvider();
        BottomSheet.Builder builder = new BottomSheet.Builder(activity, false, rp);
        builder.setTitle("Pause or Submit Test? Answers are saved locally.", true);
        CharSequence[] items = new CharSequence[] {
                "Pause & Exit",
                LocaleController.getString(R.string.EveSubmitTest),
                LocaleController.getString(R.string.Cancel)
        };
        int[] icons = new int[] {
                R.drawable.msg_archive,
                R.drawable.ic_ab_done,
                R.drawable.msg_close
        };
        builder.setItems(items, icons, (d, which) -> {
            if (which == 0) {
                if (attemptFinalized || finalizationCoordinator.isFinalized() || isExamExpiredNow()) {
                    performSubmit(true);
                    return;
                }
                recordCurrentQuestionTime();
                saveDraftAnswers();
                // R5: Offline attempts have no live server session — never pause a live session!
                if (!offlineAttemptMode) {
                    EveExamRepository.getInstance().pauseAttemptForIdentity(
                            capturedAccountSlot, capturedOwnerUid, capturedAccountGeneration, capturedStorage, attemptKey, clientAttemptId);
                }
                finishedAttempt = true;
                if (activePlayerInstance == this) {
                    activePlayerInstance = null;
                }
                finishFragment();
            } else if (which == 1) {
                if (isExamExpiredNow() || attemptFinalized || finalizationCoordinator.isFinalized()) {
                    performSubmit(true);
                } else {
                    promptSubmitConfirmation();
                }
            }
        });
        dismissActiveSubmitDialog();
        activeSubmitDialog = builder.create();
        showDialog(activeSubmitDialog);
        return false;
    }

    @Override
    public void onResume() {
        super.onResume();
        updateOfflineBannerVisibility();
        if (!destroyed && !finishedAttempt && !submitting && !allQuestions.isEmpty()) {
            if (attemptFinalized || finalizationCoordinator.isFinalized() || isExamExpiredNow()) {
                timerHandler.removeCallbacks(timerRunnable);
                performSubmit(true);
                return;
            }
            questionShownElapsedMs = SystemClock.elapsedRealtime();
            timerHandler.removeCallbacks(timerRunnable);
            timerHandler.post(timerRunnable);
        }
    }

    @Override
    public void onPause() {
        timerHandler.removeCallbacks(timerRunnable);
        if (!finishedAttempt && !allQuestions.isEmpty()) {
            if (!attemptFinalized && !finalizationCoordinator.isFinalized()) {
                if (isExamExpiredNow()) {
                    remainingSeconds = sessionTimer.freeze(true, SystemClock.elapsedRealtime());
                    recordCurrentQuestionTime();
                    questionShownElapsedMs = 0L;
                    performSubmit(true);
                    super.onPause();
                    return;
                }
                // Keep sessionTimer's monotonic deadline intact — never floor & reset on pause!
                recordCurrentQuestionTime();
                questionShownElapsedMs = 0L;
                saveDraftAnswers(true);
            } else {
                FinalizationSnapshot frozen = finalizationCoordinator.getSnapshot();
                if (frozen != null && finalizationCoordinator.getDraftStatus() != FinalizedDraftStatus.SAVED_DURABLY) {
                    persistFinalizedDraftChecked(frozen, false);
                }
            }
        }
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        org.telegram.ui.ActionBar.INavigationLayout layout = getParentLayout();
        destroyed = true;
        startRequestSeq.incrementAndGet();
        dismissActivePaletteDialog();
        dismissActiveSubmitDialog();
        dismissActiveTimerBulletin();
        if (activePlayerInstance == this) {
            activePlayerInstance = null;
        }
        timerHandler.removeCallbacks(timerRunnable);
        draftDebounceHandler.removeCallbacksAndMessages(null);
        draftSaveScheduled = false;
        if (!finishedAttempt && !allQuestions.isEmpty()) {
            if (!attemptFinalized && !finalizationCoordinator.isFinalized()) {
                boolean expiredOnDestroy = isExamExpiredNow();
                long nowElapsed = SystemClock.elapsedRealtime();
                remainingSeconds = expiredOnDestroy
                        ? sessionTimer.freeze(true, nowElapsed)
                        : sessionTimer.getConservativeRemainingSecondsForPersistence(nowElapsed);
                recordCurrentQuestionTime();
                questionShownElapsedMs = 0L;
                if (expiredOnDestroy) {
                    attemptFinalized = true;
                    submitState = EveExamModels.PendingSubmitState.FINALIZED_PENDING;
                }
                saveDraftAnswers(true);
            } else {
                FinalizationSnapshot frozen = finalizationCoordinator.getSnapshot();
                if (frozen != null && finalizationCoordinator.getDraftStatus() != FinalizedDraftStatus.SAVED_DURABLY) {
                    persistFinalizedDraftChecked(frozen, false);
                }
            }
            if (!attemptFinalized && !finalizationCoordinator.isFinalized() && !offlineAttemptMode) {
                EveExamRepository.getInstance().pauseAttemptForIdentity(
                        capturedAccountSlot, capturedOwnerUid, capturedAccountGeneration, capturedStorage, attemptKey, clientAttemptId);
            }
        }
        super.onFragmentDestroy();
        if (layout != null && !hasActiveAttemptInProgress()) {
            org.telegram.ui.eve.auth.EveMaintenanceFragment.applyPendingMaintenanceIfNeeded(layout);
        }
    }

    public static final class LoadedDraftInfo {
        public final boolean exists;
        public final boolean corrupt;
        @NonNull public final String ownerUid;
        @NonNull public final String clientAttemptId;
        public final boolean offlineAttemptMode;
        public final boolean attemptFinalized;
        @Nullable public final JSONObject root;
        @Nullable public final String rawJson;

        LoadedDraftInfo(
                boolean exists,
                boolean corrupt,
                @NonNull String ownerUid,
                @NonNull String clientAttemptId,
                boolean offlineAttemptMode,
                boolean attemptFinalized,
                @Nullable JSONObject root,
                @Nullable String rawJson) {
            this.exists = exists;
            this.corrupt = corrupt;
            this.ownerUid = ownerUid;
            this.clientAttemptId = clientAttemptId;
            this.offlineAttemptMode = offlineAttemptMode;
            this.attemptFinalized = attemptFinalized;
            this.root = root;
            this.rawJson = rawJson;
        }
    }

    @NonNull
    private LoadedDraftInfo loadDraftInfoOffMain(@NonNull String ownerUid) {
        try {
            if (ApplicationLoader.applicationContext == null) {
                return new LoadedDraftInfo(false, false, "", "", false, false, null, null);
            }
            String key = EveExamRepository.buildDraftPrefsKey(ownerUid, attemptKey);
            if (key.isEmpty()) {
                return new LoadedDraftInfo(false, false, "", "", false, false, null, null);
            }
            SharedPreferences prefs = ApplicationLoader.applicationContext.getSharedPreferences(PREFS_DRAFTS, Context.MODE_PRIVATE);
            String raw = prefs.getString(key, "");
            if (raw == null || raw.trim().isEmpty()) {
                return new LoadedDraftInfo(false, false, "", "", false, false, null, null);
            }
            JSONObject obj = new JSONObject(raw);
            String savedOwner = obj.optString("ownerUid", "").trim();
            if (!savedOwner.isEmpty() && !ownerUid.equals(savedOwner)) {
                return new LoadedDraftInfo(false, false, "", "", false, false, null, null);
            }
            String cid = obj.optString("clientAttemptId", "").trim();
            boolean isOff = obj.optBoolean("offlineAttemptMode", false);
            boolean isFin = obj.optBoolean("attemptFinalized", false);
            return new LoadedDraftInfo(true, false, savedOwner, cid, isOff, isFin, obj, raw);
        } catch (Throwable t) {
            FileLog.e("EveTestPlayer: loadDraftInfoOffMain failed (corrupt draft preserved)", t);
            return new LoadedDraftInfo(true, true, "", "", false, false, null, null);
        }
    }

    private void clearSavedDraftIfMatchingAsync(
            @NonNull String ownerUid,
            @NonNull String key,
            @NonNull String expectedCid) {
        final org.telegram.ui.eve.storage.EveStorage qStorage = capturedStorage;
        if (qStorage != null) {
            qStorage.runOnStorageQueue(() -> EveExamRepository.getInstance().clearLocalDraftIfMatching(ownerUid, key, expectedCid));
        }
    }

    public static final class DraftSnapshot {
        final long writeSeq;
        final String key;
        final String ownerUid;
        final int accountSlot;
        final long accountGeneration;
        final String clientAttemptId;
        final int currentQuestionIdx;
        final int furthestRevealedGlobalIdx;
        final int timeLimitSeconds;
        final int remainingSeconds;
        final long startedAtWallMs;
        final long savedAtElapsedMs;
        final long savedAtWallMs;
        final boolean attemptFinalized;
        final boolean pendingSavedDurably;
        final String submitStateName;
        final boolean offlineAttemptMode;
        final Map<String, String> picks;
        final List<String> review;
        final List<String> bookmarks;
        final List<String> visited;
        final Map<String, Integer> times;
        final Map<String, String> firstPicks;
        final Map<String, List<String>> eliminated;
        final boolean timerHidden;
        final boolean timerWarn5;
        final boolean timerWarn1;

        public DraftSnapshot(
                long writeSeq,
                String key,
                String ownerUid,
                int accountSlot,
                long accountGeneration,
                String clientAttemptId,
                int currentQuestionIdx,
                int furthestRevealedGlobalIdx,
                int timeLimitSeconds,
                int remainingSeconds,
                long startedAtWallMs,
                long savedAtElapsedMs,
                long savedAtWallMs,
                boolean attemptFinalized,
                boolean pendingSavedDurably,
                String submitStateName,
                boolean offlineAttemptMode,
                Map<String, String> picks,
                List<String> review,
                List<String> bookmarks,
                List<String> visited,
                Map<String, Integer> times,
                Map<String, String> firstPicks,
                Map<String, List<String>> eliminated) {
            this(writeSeq, key, ownerUid, accountSlot, accountGeneration, clientAttemptId,
                    currentQuestionIdx, furthestRevealedGlobalIdx, timeLimitSeconds, remainingSeconds,
                    startedAtWallMs, savedAtElapsedMs, savedAtWallMs, attemptFinalized,
                    pendingSavedDurably, submitStateName, offlineAttemptMode, picks, review,
                    bookmarks, visited, times, firstPicks, eliminated, false, false, false);
        }

        public DraftSnapshot(
                long writeSeq,
                String key,
                String ownerUid,
                int accountSlot,
                long accountGeneration,
                String clientAttemptId,
                int currentQuestionIdx,
                int furthestRevealedGlobalIdx,
                int timeLimitSeconds,
                int remainingSeconds,
                long startedAtWallMs,
                long savedAtElapsedMs,
                long savedAtWallMs,
                boolean attemptFinalized,
                boolean pendingSavedDurably,
                String submitStateName,
                boolean offlineAttemptMode,
                Map<String, String> picks,
                List<String> review,
                List<String> bookmarks,
                List<String> visited,
                Map<String, Integer> times,
                Map<String, String> firstPicks,
                Map<String, List<String>> eliminated,
                boolean timerHidden,
                boolean timerWarn5,
                boolean timerWarn1) {
            this.writeSeq = writeSeq;
            this.key = key;
            this.ownerUid = ownerUid;
            this.accountSlot = accountSlot;
            this.accountGeneration = accountGeneration;
            this.clientAttemptId = clientAttemptId;
            this.currentQuestionIdx = currentQuestionIdx;
            this.furthestRevealedGlobalIdx = furthestRevealedGlobalIdx;
            this.timeLimitSeconds = timeLimitSeconds;
            this.remainingSeconds = remainingSeconds;
            this.startedAtWallMs = startedAtWallMs;
            this.savedAtElapsedMs = savedAtElapsedMs;
            this.savedAtWallMs = savedAtWallMs;
            this.attemptFinalized = attemptFinalized;
            this.pendingSavedDurably = pendingSavedDurably;
            this.submitStateName = submitStateName;
            this.offlineAttemptMode = offlineAttemptMode;
            this.picks = picks;
            this.review = review;
            this.bookmarks = bookmarks;
            this.visited = visited;
            this.times = times;
            this.firstPicks = firstPicks;
            this.eliminated = eliminated;
            this.timerHidden = timerHidden;
            this.timerWarn5 = timerWarn5;
            this.timerWarn1 = timerWarn1;
        }
    }

    @Nullable
    private DraftSnapshot buildDraftSnapshot(boolean requireBoundIdentity) {
        if (mistakeDrillMode || ApplicationLoader.applicationContext == null) return null;
        if (requireBoundIdentity && (capturedAccountSlot < 0 || capturedOwnerUid == null || capturedOwnerUid.trim().isEmpty())) {
            return null;
        }
        String owner = capturedOwnerUid != null ? capturedOwnerUid.trim() : "";
        if (owner.isEmpty()) return null;
        String key = EveExamRepository.buildDraftPrefsKey(owner, attemptKey);
        if (key.isEmpty()) return null;
        long nowElapsed = SystemClock.elapsedRealtime();
        Map<String, List<String>> elimCopy = new HashMap<>();
        for (Map.Entry<String, Set<String>> entry : eliminatedOptions.entrySet()) {
            if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                elimCopy.put(entry.getKey(), new ArrayList<>(entry.getValue()));
            }
        }
        return new DraftSnapshot(
                draftWriteSeq.incrementAndGet(),
                key,
                owner,
                capturedAccountSlot,
                capturedAccountGeneration,
                clientAttemptId,
                currentQuestionIdx,
                Math.max(savedFurthestGlobalIdx, currentQuestionIdx),
                Math.max(0, timeLimitSeconds),
                timeLimitSeconds > 0
                        ? Math.max(0, attemptFinalized
                                ? remainingSeconds
                                : sessionTimer.getConservativeRemainingSecondsForPersistence(nowElapsed))
                        : 0,
                startedAtWallMs > 0L ? startedAtWallMs : System.currentTimeMillis(),
                nowElapsed,
                System.currentTimeMillis(),
                attemptFinalized,
                pendingSavedDurably,
                submitState.name(),
                offlineAttemptMode,
                new HashMap<>(selectedAnswers),
                new ArrayList<>(markedForReview),
                new ArrayList<>(bookmarkedIds),
                new ArrayList<>(visitedIds),
                new HashMap<>(perQuestionSeconds),
                new HashMap<>(firstSelectedAnswers),
                elimCopy,
                timerUxState.isEffectivelyHidden(timeLimitSeconds > 0
                        ? Math.max(0, attemptFinalized
                                ? remainingSeconds
                                : sessionTimer.getConservativeRemainingSecondsForPersistence(nowElapsed))
                        : 0),
                timerUxState.isFiveMinWarningShown(),
                timerUxState.isOneMinWarningShown());
    }

    @Nullable
    private DraftSnapshot buildDraftSnapshotFromFinalized(@NonNull FinalizationSnapshot frozen) {
        if (ApplicationLoader.applicationContext == null) return null;
        String owner = frozen.ownerUid != null ? frozen.ownerUid.trim() : "";
        if (frozen.accountSlot < 0 || owner.isEmpty()) return null;
        String key = EveExamRepository.buildDraftPrefsKey(owner, frozen.attemptKey);
        if (key.isEmpty()) return null;
        Map<String, List<String>> elimCopy = new HashMap<>();
        for (Map.Entry<String, Set<String>> entry : eliminatedOptions.entrySet()) {
            if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                elimCopy.put(entry.getKey(), new ArrayList<>(entry.getValue()));
            }
        }
        return new DraftSnapshot(
                draftWriteSeq.incrementAndGet(),
                key,
                owner,
                frozen.accountSlot,
                frozen.accountGeneration,
                frozen.clientAttemptId,
                currentQuestionIdx,
                Math.max(savedFurthestGlobalIdx, currentQuestionIdx),
                Math.max(0, timeLimitSeconds),
                timeLimitSeconds > 0 ? Math.max(0, frozen.remainingSecondsAtFreeze) : 0,
                frozen.startedAtWallMs > 0L ? frozen.startedAtWallMs : System.currentTimeMillis(),
                SystemClock.elapsedRealtime(),
                System.currentTimeMillis(),
                true,
                pendingSavedDurably,
                submitState.name(),
                offlineAttemptMode,
                new HashMap<>(frozen.selectedAnswers),
                new ArrayList<>(frozen.markedForReview),
                new ArrayList<>(frozen.bookmarkedIds),
                new ArrayList<>(visitedIds),
                new HashMap<>(frozen.perQuestionSeconds),
                new HashMap<>(frozen.firstSelectedAnswers),
                elimCopy,
                false,
                timerUxState.isFiveMinWarningShown(),
                timerUxState.isOneMinWarningShown());
    }

    /**
     * Pure storage writer safe to execute off-main on EveStorage serial queue and in unit tests.
     * Distinguishes durable commit success, commit failure/exception, and stale/cleared/wrong-account skips.
     */
    @NonNull
    public static DraftWriteResult commitDraftSnapshotToStorage(
            @Nullable Context ctx,
            @Nullable DraftSnapshot snap,
            boolean commitSync,
            @NonNull java.util.function.BooleanSupplier isDraftCleared,
            @NonNull java.util.concurrent.atomic.AtomicLong lastCommittedSeq,
            @NonNull IdentityChecker identityChecker,
            int bootCount) {
        if (snap == null) {
            return new DraftWriteResult(-1L, false, false, "Draft snapshot is unavailable.");
        }
        if (ctx == null) {
            return new DraftWriteResult(snap.writeSeq, false, false, "Device storage is unavailable.");
        }
        try {
            if (isDraftCleared.getAsBoolean()) {
                return new DraftWriteResult(snap.writeSeq, false, true, "Draft already cleared for this session.");
            }
            if (snap.writeSeq < lastCommittedSeq.get()) {
                return new DraftWriteResult(snap.writeSeq, false, true, "Superseded by a newer draft write.");
            }
            if (!identityChecker.matches(snap.accountSlot, snap.ownerUid, snap.accountGeneration)) {
                return new DraftWriteResult(snap.writeSeq, false, true, "Account changed before draft commit.");
            }
            JSONObject root = new JSONObject();
            root.put("ownerUid", snap.ownerUid);
            root.put("clientAttemptId", snap.clientAttemptId);
            root.put("currentQuestionIdx", snap.currentQuestionIdx);
            root.put("furthestRevealedGlobalIdx", snap.furthestRevealedGlobalIdx);
            root.put("timeLimitSeconds", snap.timeLimitSeconds);
            root.put("remainingSeconds", snap.remainingSeconds);
            root.put("startedAtWallMs", snap.startedAtWallMs);
            root.put("savedAtElapsedMs", snap.savedAtElapsedMs);
            root.put("savedAtWallMs", snap.savedAtWallMs);
            root.put("savedBootCount", bootCount);
            root.put("attemptFinalized", snap.attemptFinalized);
            root.put("pendingSavedDurably", snap.pendingSavedDurably);
            root.put("submitState", snap.submitStateName);
            root.put("offlineAttemptMode", snap.offlineAttemptMode);
            JSONObject picks = new JSONObject();
            for (Map.Entry<String, String> entry : snap.picks.entrySet()) {
                picks.put(entry.getKey(), entry.getValue());
            }
            root.put("picks", picks);
            JSONArray reviewArr = new JSONArray();
            for (String qId : snap.review) reviewArr.put(qId);
            root.put("review", reviewArr);
            JSONArray bookmarkArr = new JSONArray();
            for (String qId : snap.bookmarks) bookmarkArr.put(qId);
            root.put("bookmarks", bookmarkArr);
            JSONArray visitedArr = new JSONArray();
            for (String qId : snap.visited) visitedArr.put(qId);
            root.put("visited", visitedArr);
            JSONObject times = new JSONObject();
            for (Map.Entry<String, Integer> entry : snap.times.entrySet()) {
                times.put(entry.getKey(), entry.getValue());
            }
            root.put("times", times);
            JSONObject firstPicksJson = new JSONObject();
            for (Map.Entry<String, String> entry : snap.firstPicks.entrySet()) {
                firstPicksJson.put(entry.getKey(), entry.getValue());
            }
            root.put("firstPicks", firstPicksJson);
            JSONObject elimJson = new JSONObject();
            for (Map.Entry<String, List<String>> entry : snap.eliminated.entrySet()) {
                JSONArray ea = new JSONArray();
                for (String l : entry.getValue()) ea.put(l);
                elimJson.put(entry.getKey(), ea);
            }
            root.put("eliminated", elimJson);
            root.put("timerHidden", snap.timerHidden);
            root.put("timerWarn5", snap.timerWarn5);
            root.put("timerWarn1", snap.timerWarn1);

            // Final pre-commit recheck prevents resurrecting cleared drafts or mutating switched accounts.
            if (isDraftCleared.getAsBoolean()
                    || snap.writeSeq < lastCommittedSeq.get()
                    || !identityChecker.matches(snap.accountSlot, snap.ownerUid, snap.accountGeneration)) {
                return new DraftWriteResult(snap.writeSeq, false, true, "Session or account state changed before commit.");
            }
            SharedPreferences.Editor editor = ctx.getSharedPreferences(PREFS_DRAFTS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(snap.key, root.toString());
            boolean ok;
            if (commitSync) {
                ok = editor.commit();
            } else {
                editor.apply();
                ok = true;
            }
            if (ok) {
                lastCommittedSeq.accumulateAndGet(snap.writeSeq, Math::max);
                return new DraftWriteResult(snap.writeSeq, true, false, "");
            }
            return new DraftWriteResult(snap.writeSeq, false, false, "Storage commit returned false.");
        } catch (Throwable t) {
            FileLog.e("EveTestPlayer: failed to save attempt draft off-main", t);
            return new DraftWriteResult(snap.writeSeq, false, false, t.getMessage() != null ? t.getMessage() : "Draft save failed.");
        }
    }

    private void writeDraftSnapshotOffMainResult(
            @NonNull DraftSnapshot snap,
            boolean commitSync,
            @Nullable java.util.function.Consumer<DraftWriteResult> onMainDone) {
        final org.telegram.ui.eve.storage.EveStorage queueStorage = capturedStorage != null
                ? capturedStorage
                : org.telegram.ui.eve.storage.EveStorage.getInstance(Math.max(0, snap.accountSlot));
        queueStorage.runOnStorageQueue(() -> {
            DraftWriteResult result = commitDraftSnapshotToStorage(
                    ApplicationLoader.applicationContext,
                    snap,
                    commitSync,
                    () -> draftClearedForSession,
                    lastCommittedDraftSeq,
                    (slot, ownerUid, gen) ->
                            EveExamRepository.getInstance().resolveOwnerUidForAccount(slot).equals(ownerUid)
                                    && EveExamRepository.getInstance().resolveAccountGeneration(slot) == gen,
                    readDeviceBootCountOffMain());
            if (onMainDone != null) {
                org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> onMainDone.accept(result));
            }
        });
    }

    private void writeDraftSnapshotOffMain(
            @NonNull DraftSnapshot snap,
            boolean commitSync,
            @Nullable java.util.function.Consumer<Boolean> onMainDone) {
        writeDraftSnapshotOffMainResult(snap, commitSync,
                onMainDone != null ? (res -> onMainDone.accept(res.ok && !res.staleOrCleared)) : null);
    }

    private void persistFinalizedDraftChecked(@NonNull FinalizationSnapshot frozen, boolean showIncompatibleUi) {
        draftDebounceHandler.removeCallbacksAndMessages(null);
        draftSaveScheduled = false;
        FinalizedDraftStatus current = finalizationCoordinator.getDraftStatus();
        if (current == FinalizedDraftStatus.SAVED_DURABLY || current == FinalizedDraftStatus.SAVING) {
            if (showIncompatibleUi) {
                showIncompatibleOptionEDialog(true);
            }
            return;
        }
        DraftSnapshot snap = buildDraftSnapshotFromFinalized(frozen);
        if (snap == null) {
            finalizationCoordinator.markDraftSaveUnavailable("Device storage or account identity is unavailable.");
            updateOfflineBannerVisibility();
            if (actionBar != null && showIncompatibleUi) {
                actionBar.setSubtitle("Time up \u2014 draft not saved");
            }
            if (showIncompatibleUi) {
                showIncompatibleOptionEDialog(true);
            }
            return;
        }
        if (!finalizationCoordinator.tryBeginDraftSave(snap.writeSeq)) {
            if (showIncompatibleUi) {
                showIncompatibleOptionEDialog(true);
            }
            return;
        }
        updateOfflineBannerVisibility();
        if (actionBar != null && showIncompatibleUi) {
            actionBar.setSubtitle("Time up \u2014 saving frozen draft...");
        }
        if (showIncompatibleUi) {
            showIncompatibleOptionEDialog(true);
        }
        writeDraftSnapshotOffMainResult(snap, true, res -> {
            if (!finalizationCoordinator.completeDraftSave(res.writeSeq, res.ok, res.staleOrCleared, res.errorMessage)) {
                return; // Stale callback ignored.
            }
            if (destroyed || getParentActivity() == null) {
                return;
            }
            updateOfflineBannerVisibility();
            if (actionBar != null && showIncompatibleUi) {
                if (finalizationCoordinator.getDraftStatus() == FinalizedDraftStatus.SAVED_DURABLY) {
                    actionBar.setSubtitle("Time up \u2014 reconciliation required");
                } else {
                    actionBar.setSubtitle("Time up \u2014 draft not saved");
                }
            }
            if (showIncompatibleUi) {
                showIncompatibleOptionEDialog(true);
            }
        });
    }

    private void saveDraftAnswers() {
        if (draftSaveScheduled) {
            return;
        }
        draftSaveScheduled = true;
        draftDebounceHandler.postDelayed(() -> {
            draftSaveScheduled = false;
            saveDraftAnswers(false);
        }, 250L);
    }

    private boolean saveDraftAnswers(boolean commitSync) {
        if (commitSync) {
            draftDebounceHandler.removeCallbacksAndMessages(null);
            draftSaveScheduled = false;
        }
        DraftSnapshot snap = buildDraftSnapshot(true);
        if (snap == null) {
            return false;
        }
        writeDraftSnapshotOffMain(snap, commitSync, null);
        return true;
    }

    private void applyLoadedDraft(@Nullable LoadedDraftInfo info, int nowBootCount) {
        if (info == null || !info.exists || info.corrupt || info.root == null) return;
        try {
            JSONObject root = info.root;
            String savedOwner = info.ownerUid;
            if (!savedOwner.isEmpty() && !capturedOwnerUid.isEmpty() && !capturedOwnerUid.equals(savedOwner)) {
                return;
            }
            String savedAttemptId = info.clientAttemptId;
            if (!clientAttemptId.isEmpty() && !savedAttemptId.isEmpty() && !clientAttemptId.equals(savedAttemptId)) {
                return;
            }
            if (root.optBoolean("attemptFinalized", false)) {
                attemptFinalized = true;
                pendingSavedDurably = root.optBoolean("pendingSavedDurably", false);
                submitState = EveExamModels.PendingSubmitState.fromWire(root.optString("submitState", ""));
                if (submitState == EveExamModels.PendingSubmitState.IN_PROGRESS
                        || submitState == EveExamModels.PendingSubmitState.SUBMITTING) {
                    submitState = EveExamModels.PendingSubmitState.FINALIZED_PENDING;
                }
            }
            if (offlineAttemptMode && timeLimitSeconds > 0 && root.has("remainingSeconds")) {
                long nowElapsed = SystemClock.elapsedRealtime();
                int restored = computeConservativeRestoredRemainingSeconds(
                        timeLimitSeconds,
                        root.optInt("remainingSeconds", remainingSeconds),
                        root.optLong("savedAtElapsedMs", 0L),
                        nowElapsed,
                        root.optLong("savedAtWallMs", 0L),
                        System.currentTimeMillis(),
                        root.optInt("savedBootCount", -1),
                        nowBootCount);
                sessionTimer.clampFromRestored(restored, nowElapsed);
                remainingSeconds = sessionTimer.getConservativeRemainingSecondsForPersistence(nowElapsed);
            }
            JSONObject picks = root.optJSONObject("picks");
            if (picks != null && picks.names() != null) {
                JSONArray names = picks.names();
                for (int i = 0; i < names.length(); i++) {
                    String k = names.getString(i);
                    String v = picks.optString(k, "");
                    if (!TextUtils.isEmpty(v) && !"null".equalsIgnoreCase(v)) {
                        selectedAnswers.put(k, v);
                    }
                }
            }
            syncInvalidSelectionTracking();
            JSONArray reviewArr = root.optJSONArray("review");
            if (reviewArr != null) {
                for (int i = 0; i < reviewArr.length(); i++) {
                    String rid = reviewArr.optString(i, "");
                    if (!TextUtils.isEmpty(rid) && !"null".equalsIgnoreCase(rid)) {
                        markedForReview.add(rid);
                    }
                }
            }
            JSONArray bookmarkArr = root.optJSONArray("bookmarks");
            if (bookmarkArr != null) {
                for (int i = 0; i < bookmarkArr.length(); i++) {
                    String bid = bookmarkArr.optString(i, "");
                    if (!TextUtils.isEmpty(bid) && !"null".equalsIgnoreCase(bid)) {
                        bookmarkedIds.add(bid);
                    }
                }
            }
            JSONArray visitedArr = root.optJSONArray("visited");
            if (visitedArr != null) {
                for (int i = 0; i < visitedArr.length(); i++) {
                    String vid = visitedArr.optString(i, "");
                    if (!TextUtils.isEmpty(vid) && !"null".equalsIgnoreCase(vid)) {
                        visitedIds.add(vid);
                    }
                }
            }
            JSONObject times = root.optJSONObject("times");
            if (times != null && times.names() != null) {
                JSONArray names = times.names();
                for (int i = 0; i < names.length(); i++) {
                    String k = names.getString(i);
                    perQuestionSeconds.put(k, Math.max(0, times.optInt(k, 0)));
                }
            }
            JSONObject firstPicksJson = root.optJSONObject("firstPicks");
            if (firstPicksJson != null && firstPicksJson.names() != null) {
                JSONArray names = firstPicksJson.names();
                for (int i = 0; i < names.length(); i++) {
                    String k = names.getString(i);
                    String v = firstPicksJson.optString(k, "");
                    if (!TextUtils.isEmpty(v) && !"null".equalsIgnoreCase(v)) {
                        firstSelectedAnswers.put(k, v);
                    }
                }
            }
            JSONObject elimJson = root.optJSONObject("eliminated");
            if (elimJson != null && elimJson.names() != null) {
                JSONArray names = elimJson.names();
                for (int i = 0; i < names.length(); i++) {
                    String k = names.getString(i);
                    JSONArray arr = elimJson.optJSONArray(k);
                    if (arr != null) {
                        Set<String> set = new HashSet<>();
                        for (int j = 0; j < arr.length(); j++) {
                            String l = arr.optString(j, "").trim().toUpperCase(Locale.US);
                            if (isEliminableOptionLetter(l)) set.add(l);
                        }
                        if (!set.isEmpty()) eliminatedOptions.put(k, set);
                    }
                }
            }
            reconcileEliminatedOptions(
                    selectedAnswers,
                    eliminatedOptions,
                    paperQuestionIds.isEmpty() ? null : paperQuestionIds);
            int curRem = timeLimitSeconds > 0
                    ? sessionTimer.getConservativeRemainingSecondsForPersistence(SystemClock.elapsedRealtime())
                    : 0;
            timerUxState.restoreFromDraft(
                    root.optBoolean("timerHidden", false),
                    root.optBoolean("timerWarn5", false),
                    root.optBoolean("timerWarn1", false),
                    curRem);
            int idx = root.optInt("currentQuestionIdx", 0);
            if (idx >= 0 && idx < allQuestions.size()) {
                currentQuestionIdx = idx;
            }
            int savedMaxIdx = root.optInt("furthestRevealedGlobalIdx", idx);
            if (savedMaxIdx >= 0 && savedMaxIdx < allQuestions.size()) {
                savedFurthestGlobalIdx = Math.max(idx, savedMaxIdx);
            } else {
                savedFurthestGlobalIdx = Math.max(0, currentQuestionIdx);
            }
        } catch (Throwable ignored) {
            FileLog.e("EveTestPlayer: failed to restore attempt draft", ignored);
        }
    }

    private void clearSavedDraft() {
        draftClearedForSession = true;
        try {
            EveExamRepository.getInstance().clearAttemptLanguage(attemptKey);
        } catch (Throwable ignored) {
            FileLog.e("EveTestPlayer: failed to clear attempt language", ignored);
        }
        String owner = capturedOwnerUid != null ? capturedOwnerUid.trim() : "";
        if (owner.isEmpty() || clientAttemptId == null || clientAttemptId.trim().isEmpty()) {
            return;
        }
        clearSavedDraftIfMatchingAsync(owner, attemptKey, clientAttemptId);
    }

    private final class QuestionPagerAdapter extends RecyclerView.Adapter<QuestionPagerAdapter.PageHolder> {

        @NonNull
        @Override
        public PageHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            Context context = parent.getContext();
            ScrollView scrollView = new ScrollView(context);
            scrollView.setFillViewport(true);
            scrollView.setClipToPadding(false);
            scrollView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
            scrollView.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));

            LinearLayout pageContent = new LinearLayout(context);
            pageContent.setOrientation(LinearLayout.VERTICAL);
            pageContent.setPadding(dp(16), dp(12), dp(16), dp(24));
            scrollView.addView(pageContent, LayoutHelper.createScroll(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

            LinearLayout metaRow = new LinearLayout(context);
            metaRow.setOrientation(LinearLayout.HORIZONTAL);
            metaRow.setGravity(Gravity.CENTER_VERTICAL);
            pageContent.addView(metaRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

            ImageView timerIcon = new ImageView(context);
            timerIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            timerIcon.setImageResource(R.drawable.msg_mini_autodelete_timer);
            metaRow.addView(timerIcon, LayoutHelper.createLinear(16, 16, Gravity.CENTER_VERTICAL, 0, 0, 5, 0));

            TextView perQuestionTimerView = new TextView(context);
            perQuestionTimerView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            perQuestionTimerView.setTypeface(AndroidUtilities.bold());
            perQuestionTimerView.setSingleLine(true);
            perQuestionTimerView.setText("0:00");
            metaRow.addView(perQuestionTimerView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));

            TextView topicView = new TextView(context);
            topicView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            topicView.setSingleLine(true);
            topicView.setEllipsize(TextUtils.TruncateAt.END);
            metaRow.addView(topicView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 6, 0, 6, 0));

            ImageView bookmarkBtn = new ImageView(context);
            bookmarkBtn.setScaleType(ImageView.ScaleType.CENTER);
            bookmarkBtn.setImageResource(R.drawable.outline_saved_24);
            bookmarkBtn.setContentDescription(LocaleController.getString(R.string.EveBookmark));
            metaRow.addView(bookmarkBtn, LayoutHelper.createLinear(48, 48, Gravity.CENTER_VERTICAL));

            ImageView reportBtn = new ImageView(context);
            reportBtn.setScaleType(ImageView.ScaleType.CENTER);
            reportBtn.setImageResource(R.drawable.msg_report);
            reportBtn.setContentDescription(LocaleController.getString(R.string.EveReportQuestion));
            metaRow.addView(reportBtn, LayoutHelper.createLinear(48, 48, Gravity.CENTER_VERTICAL));

            TextView questionHeadingView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            questionHeadingView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17.5f);
            questionHeadingView.setTypeface(AndroidUtilities.bold());
            questionHeadingView.setLineSpacing(dp(5), 1f);
            pageContent.addView(questionHeadingView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

            ImageView questionImageView = new ImageView(context);
            questionImageView.setAdjustViewBounds(true);
            questionImageView.setMaxHeight(dp(260));
            questionImageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
            questionImageView.setVisibility(View.GONE);
            questionImageView.setContentDescription("Question diagram (tap to zoom)");
            pageContent.addView(questionImageView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 14));

            LinearLayout[] optionTiles = new LinearLayout[5];
            RadioButton[] optionRadios = new RadioButton[5];
            TextView[] optionTexts = new TextView[5];
            ButtonBounce[] optionBounces = new ButtonBounce[5];

            for (int i = 0; i < 5; i++) {
                LinearLayout tile = new LinearLayout(context);
                tile.setOrientation(LinearLayout.HORIZONTAL);
                tile.setGravity(Gravity.CENTER_VERTICAL);
                tile.setMinimumHeight(dp(56));
                tile.setPadding(dp(14), dp(14), dp(14), dp(14));
                tile.setClickable(true);
                tile.setFocusable(true);
                if (i == 4 && !omrFifthOptionEnabled) {
                    tile.setVisibility(View.GONE);
                }

                RadioButton radio = new RadioButton(context);
                radio.setSize(dp(20));
                tile.addView(radio, LayoutHelper.createLinear(24, 24, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

                TextView optText = EveAnimatedEmojiHelper.createEmojiTextView(context);
                optText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
                optText.setLineSpacing(dp(3), 1f);
                tile.addView(optText, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL));

                ButtonBounce bounce = new ButtonBounce(tile);
                bounce.setAdditionalInvalidate(() -> {
                    float s = bounce.getScale(0.015f);
                    tile.setScaleX(s);
                    tile.setScaleY(s);
                });
                tile.setOnTouchListener((v, event) -> {
                    int act = event.getActionMasked();
                    if (act == MotionEvent.ACTION_DOWN) {
                        bounce.setPressed(true);
                    } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                        bounce.setPressed(false);
                    }
                    return false;
                });

                optionTiles[i] = tile;
                optionRadios[i] = radio;
                optionTexts[i] = optText;
                optionBounces[i] = bounce;
                pageContent.addView(tile, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));
            }

            TextInfoPrivacyCell elimHintCell = new TextInfoPrivacyCell(context, 12, getResourceProvider());
            elimHintCell.setVisibility(View.GONE);
            elimHintCell.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            elimHintCell.setOnClickListener(v -> dismissEliminationHint());
            pageContent.addView(elimHintCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, -4, 0, 4));

            LinearLayout tutorBox = new LinearLayout(context);
            tutorBox.setOrientation(LinearLayout.VERTICAL);
            tutorBox.setPadding(dp(14), dp(12), dp(14), dp(12));
            tutorBox.setVisibility(View.GONE);
            TextView tutorStatusTv = new TextView(context);
            tutorStatusTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            tutorStatusTv.setTypeface(AndroidUtilities.bold());
            tutorBox.addView(tutorStatusTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));
            TextView tutorBodyTv = EveAnimatedEmojiHelper.createEmojiTextView(context);
            tutorBodyTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            tutorBodyTv.setLineSpacing(dp(3), 1f);
            tutorBox.addView(tutorBodyTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));
            ImageView tutorImageView = new ImageView(context);
            tutorImageView.setAdjustViewBounds(true);
            tutorImageView.setMaxHeight(dp(240));
            tutorImageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
            tutorImageView.setVisibility(View.GONE);
            tutorImageView.setContentDescription("Explanation diagram (tap to zoom)");
            tutorBox.addView(tutorImageView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
            pageContent.addView(tutorBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 8));

            PageHolder holder = new PageHolder(
                    scrollView, timerIcon, perQuestionTimerView, topicView,
                    bookmarkBtn, reportBtn, questionHeadingView, questionImageView,
                    optionTiles, optionRadios, optionTexts, elimHintCell,
                    tutorBox, tutorStatusTv, tutorBodyTv, tutorImageView);

            bookmarkBtn.setOnClickListener(v -> {
                EveExamModels.TestQuestion bound = holder.resolveActiveBoundQuestion();
                if (bound != null) {
                    toggleBookmarkForQuestion(bound.id);
                }
            });
            reportBtn.setOnClickListener(v -> {
                EveExamModels.TestQuestion bound = holder.resolveActiveBoundQuestion();
                if (bound != null) {
                    showReportQuestionDialog(bound);
                }
            });
            for (int i = 0; i < 5; i++) {
                final int optIdx = i;
                final String letter = OPTION_LETTERS_OMR[i];
                optionTiles[i].setOnClickListener(v -> {
                    EveExamModels.TestQuestion bound = holder.resolveActiveBoundQuestion();
                    if (bound != null) {
                        selectOptionForQuestion(bound.id, letter);
                    }
                });
                if (i < 4) {
                    optionTiles[i].setOnLongClickListener(v -> {
                        EveExamModels.TestQuestion bound = holder.resolveActiveBoundQuestion();
                        if (bound != null) {
                            toggleEliminateOption(bound.id, letter, v);
                            return true;
                        }
                        return false;
                    });
                }
                ViewCompat.setAccessibilityDelegate(optionTiles[i], new AccessibilityDelegateCompat() {
                    @Override
                    public void onInitializeAccessibilityNodeInfo(@NonNull View host, @NonNull AccessibilityNodeInfoCompat info) {
                        super.onInitializeAccessibilityNodeInfo(host, info);
                        boolean isOptionE = optIdx == 4;
                        boolean picked = holder.boundOptionPicked[optIdx];
                        boolean eliminated = !isOptionE && !picked && holder.boundOptionEliminated[optIdx];
                        info.setCheckable(true);
                        info.setChecked(picked);
                        info.setStateDescription(buildOptionStateDescription(picked, eliminated, isOptionE, preferHindi));
                        info.removeAction(new AccessibilityNodeInfoCompat.AccessibilityActionCompat(A11Y_ACTION_TOGGLE_ELIMINATE, null));
                        info.removeAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK);
                        if (!isOptionE && !picked) {
                            String actionLabel = buildOptionActionLabel(letter, false, eliminated, false, preferHindi);
                            if (!actionLabel.isEmpty()) {
                                info.addAction(new AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                                        A11Y_ACTION_TOGGLE_ELIMINATE, actionLabel));
                                info.addAction(new AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                                        AccessibilityNodeInfoCompat.ACTION_LONG_CLICK, actionLabel));
                            }
                        }
                    }

                    @Override
                    public boolean performAccessibilityAction(@NonNull View host, int action, @Nullable Bundle args) {
                        if (action == A11Y_ACTION_TOGGLE_ELIMINATE) {
                            if (optIdx >= 4) return false;
                            EveExamModels.TestQuestion bound = holder.resolveActiveBoundQuestion();
                            if (bound == null || !isReviewCallbackValid(capturedAccountSlot, capturedOwnerUid, capturedAccountGeneration)) {
                                return false;
                            }
                            toggleEliminateOption(bound.id, letter, host);
                            return true;
                        }
                        return super.performAccessibilityAction(host, action, args);
                    }
                });
            }
            return holder;
        }

        @Override
        public void onViewRecycled(@NonNull PageHolder holder) {
            super.onViewRecycled(holder);
            holder.resetAccessibilityAndBinding();
        }

        @Override
        public void onBindViewHolder(@NonNull PageHolder holder, int position) {
            holder.bind(position, true);
        }

        @Override
        public void onBindViewHolder(@NonNull PageHolder holder, int position, @NonNull List<Object> payloads) {
            if (!payloads.isEmpty()) {
                holder.bind(position, false);
            } else {
                holder.bind(position, true);
            }
        }

        @Override
        public int getItemCount() {
            return filteredIndices.size();
        }

        final class PageHolder extends RecyclerView.ViewHolder {
            final ScrollView scrollView;
            final ImageView timerIcon;
            final TextView perQuestionTimerView;
            final TextView topicView;
            final ImageView bookmarkBtn;
            final ImageView reportBtn;
            final TextView questionHeadingView;
            final ImageView questionImageView;
            final LinearLayout[] optionTiles;
            final RadioButton[] optionRadios;
            final TextView[] optionTexts;
            final TextInfoPrivacyCell elimHintCell;
            final LinearLayout tutorBox;
            final TextView tutorStatusTv;
            final TextView tutorBodyTv;
            final ImageView tutorImageView;
            final boolean[] boundOptionPicked = new boolean[5];
            final boolean[] boundOptionEliminated = new boolean[5];

            String boundQuestionId = "";
            int boundGlobalIdx = -1;

            PageHolder(
                    ScrollView scrollView,
                    ImageView timerIcon,
                    TextView perQuestionTimerView,
                    TextView topicView,
                    ImageView bookmarkBtn,
                    ImageView reportBtn,
                    TextView questionHeadingView,
                    ImageView questionImageView,
                    LinearLayout[] optionTiles,
                    RadioButton[] optionRadios,
                    TextView[] optionTexts,
                    TextInfoPrivacyCell elimHintCell,
                    LinearLayout tutorBox,
                    TextView tutorStatusTv,
                    TextView tutorBodyTv,
                    ImageView tutorImageView) {
                super(scrollView);
                this.scrollView = scrollView;
                this.timerIcon = timerIcon;
                this.perQuestionTimerView = perQuestionTimerView;
                this.topicView = topicView;
                this.bookmarkBtn = bookmarkBtn;
                this.reportBtn = reportBtn;
                this.questionHeadingView = questionHeadingView;
                this.questionImageView = questionImageView;
                this.optionTiles = optionTiles;
                this.optionRadios = optionRadios;
                this.optionTexts = optionTexts;
                this.elimHintCell = elimHintCell;
                this.tutorBox = tutorBox;
                this.tutorStatusTv = tutorStatusTv;
                this.tutorBodyTv = tutorBodyTv;
                this.tutorImageView = tutorImageView;
            }

            void resetAccessibilityAndBinding() {
                boundQuestionId = "";
                boundGlobalIdx = -1;
                for (int i = 0; i < optionTiles.length; i++) {
                    boundOptionPicked[i] = false;
                    boundOptionEliminated[i] = false;
                    optionTiles[i].setAlpha(1.0f);
                    optionTiles[i].setContentDescription(null);
                    ViewCompat.setStateDescription(optionTiles[i], null);
                    optionRadios[i].setAlpha(1.0f);
                    optionRadios[i].setChecked(false, false);
                    optionTexts[i].setPaintFlags(optionTexts[i].getPaintFlags() & ~Paint.STRIKE_THRU_TEXT_FLAG);
                }
                elimHintCell.setVisibility(View.GONE);
            }

            @Nullable
            EveExamModels.TestQuestion resolveActiveBoundQuestion() {
                int adapterPos = getAdapterPosition();
                if (adapterPos == RecyclerView.NO_POSITION || adapterPos < 0 || adapterPos >= filteredIndices.size()) {
                    return null;
                }
                int gIdx = filteredIndices.get(adapterPos);
                if (gIdx < 0 || gIdx >= allQuestions.size()) {
                    return null;
                }
                EveExamModels.TestQuestion q = allQuestions.get(gIdx);
                if (q == null || !q.id.equals(boundQuestionId)) {
                    return null;
                }
                return q;
            }

            void bind(int position, boolean resetScroll) {
                if (position < 0 || position >= filteredIndices.size()) {
                    return;
                }
                int globalIdx = filteredIndices.get(position);
                if (globalIdx < 0 || globalIdx >= allQuestions.size()) {
                    return;
                }
                EveExamModels.TestQuestion q = allQuestions.get(globalIdx);
                if (q == null) {
                    return;
                }
                boolean sameQuestion = q.id.equals(boundQuestionId);
                this.boundQuestionId = q.id;
                this.boundGlobalIdx = globalIdx;

                Theme.ResourcesProvider rp = getResourceProvider();
                int white = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
                int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
                int grayText = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
                int selector = Theme.getColor(Theme.key_listSelector, rp);

                scrollView.setBackgroundColor(white);
                timerIcon.setColorFilter(new PorterDuffColorFilter(grayText, PorterDuff.Mode.MULTIPLY));
                perQuestionTimerView.setTextColor(grayText);
                perQuestionTimerView.setText(formatPerQuestionTime(getLiveSecondsForQuestion(q.id)));

                String cleanTopic = !TextUtils.isEmpty(q.topic) ? EveAnimatedEmojiHelper.stripMarkupToPlainText(q.topic) : "";
                topicView.setTextColor(grayText);
                topicView.setText(cleanTopic.isEmpty() ? "" : ("\u2022  " + cleanTopic));

                bookmarkBtn.setBackground(Theme.createSelectorDrawable(selector, Theme.RIPPLE_MASK_CIRCLE_20DP));
                reportBtn.setBackground(Theme.createSelectorDrawable(selector, Theme.RIPPLE_MASK_CIRCLE_20DP));
                reportBtn.setColorFilter(new PorterDuffColorFilter(grayText, PorterDuff.Mode.MULTIPLY));

                questionHeadingView.setTextColor(black);
                EveAnimatedEmojiHelper.bindText(questionHeadingView, "Q" + q.number + ". " + q.getQuestionText(preferHindi));
                bindDiagramImage(EveTestPlayerFragment.this, questionImageView, q.imageUrl);

                for (int i = 0; i < 4; i++) {
                    String letter = OPTION_LETTERS[i];
                    optionTexts[i].setTextColor(black);
                    EveAnimatedEmojiHelper.bindText(optionTexts[i], letter + ". " + q.getOptionText(letter, preferHindi));
                }
                if (optionTiles.length > 4) {
                    if (omrFifthOptionEnabled) {
                        optionTiles[4].setVisibility(View.VISIBLE);
                        optionTexts[4].setTextColor(grayText);
                        optionTexts[4].setText(formatOptionELabel(preferHindi, explicitEPenaltyText));
                    } else {
                        optionTiles[4].setVisibility(View.GONE);
                    }
                }

                updateSelectionAndActions(false);
                if (resetScroll && !sameQuestion) {
                    scrollView.scrollTo(0, 0);
                }
            }

            void updateSelectionAndActions(boolean animateRadio) {
                EveExamModels.TestQuestion q = (boundGlobalIdx >= 0 && boundGlobalIdx < allQuestions.size())
                        ? allQuestions.get(boundGlobalIdx)
                        : null;
                if (q == null || !q.id.equals(boundQuestionId)) {
                    return;
                }
                Theme.ResourcesProvider rp = getResourceProvider();
                int white = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
                int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
                int grayText = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
                int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
                int selectionGreen = Theme.getColor(Theme.key_color_green, rp);
                int divider = Theme.getColor(Theme.key_divider, rp);
                int selector = Theme.getColor(Theme.key_listSelector, rp);

                boolean bookmarked = bookmarkedIds.contains(q.id);
                bookmarkBtn.setImageResource(bookmarked ? R.drawable.msg_saved : R.drawable.outline_saved_24);
                bookmarkBtn.setColorFilter(new PorterDuffColorFilter(bookmarked ? accent : grayText, PorterDuff.Mode.MULTIPLY));
                bookmarkBtn.setContentDescription(LocaleController.getString(bookmarked ? R.string.EveBookmarked : R.string.EveBookmark));

                String picked = selectedAnswers.get(q.id);
                Set<String> elimSet = eliminatedOptions.get(q.id);
                EveExamModels.TutorCheckResult tutorRes = tutorMode ? tutorResults.get(q.id) : null;
                int redCol = Theme.getColor(Theme.key_color_red, rp);
                int limit = omrFifthOptionEnabled && optionTiles.length > 4 ? 5 : 4;
                boolean showElimHint = !eliminationHintDismissed
                        && boundGlobalIdx == 0
                        && !attemptFinalized
                        && !isExamExpiredNow();
                if (showElimHint) {
                    String hintMsg = resolveLocalizedUiText(
                            preferHindi,
                            R.string.EveEliminateHint,
                            "\u0938\u0941\u091d\u093e\u0935: \u0915\u093f\u0938\u0940 \u092d\u0940 A\u2013D \u0935\u093f\u0915\u0932\u094d\u092a \u0915\u094b \u0939\u091f\u093e\u0928\u0947 \u0915\u0947 \u0932\u093f\u090f \u0932\u0902\u092c\u0947 \u0938\u092e\u092f \u0924\u0915 \u0926\u092c\u093e\u090f\u0902\u0964 \u0935\u093e\u092a\u0938 \u0932\u093e\u0928\u0947 \u0915\u0947 \u0932\u093f\u090f \u092b\u093f\u0930 \u0938\u0947 \u0926\u092c\u093e\u090f\u0902\u0964 \u0939\u091f\u093e\u0928\u0947 \u0915\u0947 \u0932\u093f\u090f \u091f\u0948\u092a \u0915\u0930\u0947\u0902\u0964");
                    elimHintCell.setText(hintMsg);
                    elimHintCell.setTextColor(grayText);
                    elimHintCell.setContentDescription(hintMsg);
                    elimHintCell.setVisibility(View.VISIBLE);
                } else {
                    elimHintCell.setVisibility(View.GONE);
                }

                for (int i = 0; i < limit; i++) {
                    String letter = OPTION_LETTERS_OMR[i];
                    boolean isOptionE = i == 4;
                    boolean isPicked = letter.equalsIgnoreCase(picked);
                    boolean isEliminated = !isOptionE && !isPicked && elimSet != null && elimSet.contains(letter);
                    boundOptionPicked[i] = isPicked;
                    boundOptionEliminated[i] = isEliminated;
                    int activeCol = isOptionE ? accent : selectionGreen;
                    boolean highlightCorrect = tutorRes != null && letter.equalsIgnoreCase(tutorRes.correctAnswer);
                    boolean highlightWrong = tutorRes != null && isPicked && !tutorRes.isCorrect;
                    if (highlightCorrect) {
                        activeCol = selectionGreen;
                    } else if (highlightWrong) {
                        activeCol = redCol;
                    }
                    boolean tinted = isPicked || highlightCorrect;
                    int fillColor = tinted ? Theme.multAlpha(activeCol, 0.12f) : white;
                    int strokeColor = tinted ? activeCol : Theme.multAlpha(divider, 0.9f);
                    int strokeWidth = tinted ? Math.max(2, dp(1.8f)) : Math.max(1, dp(1f));
                    optionTiles[i].setBackground(createRoundedBorderSelectorDrawable(
                            dp(12), fillColor, strokeColor, strokeWidth, selector));

                    optionRadios[i].setColor(grayText, activeCol);
                    optionRadios[i].setChecked(isPicked, animateRadio);
                    optionTexts[i].setTextColor(highlightWrong ? redCol : (highlightCorrect ? selectionGreen : ((isOptionE && !isPicked) ? grayText : black)));
                    int flags = optionTexts[i].getPaintFlags();
                    if (isEliminated) {
                        optionTexts[i].setPaintFlags(flags | Paint.STRIKE_THRU_TEXT_FLAG);
                        optionTiles[i].setAlpha(0.72f);
                        optionRadios[i].setAlpha(0.55f);
                    } else {
                        optionTexts[i].setPaintFlags(flags & ~Paint.STRIKE_THRU_TEXT_FLAG);
                        optionTiles[i].setAlpha(1.0f);
                        optionRadios[i].setAlpha(1.0f);
                    }
                    String plainOpt = isOptionE
                            ? formatOptionELabel(preferHindi, explicitEPenaltyText)
                            : EveAnimatedEmojiHelper.stripMarkupToPlainText(q.getOptionText(letter, preferHindi));
                    optionTiles[i].setContentDescription(buildOptionAccessibilityDescription(
                            letter, plainOpt, isPicked, isEliminated, isOptionE, preferHindi));
                    ViewCompat.setStateDescription(optionTiles[i], buildOptionStateDescription(
                            isPicked, isEliminated, isOptionE, preferHindi));
                }
                for (int i = limit; i < optionTiles.length; i++) {
                    boundOptionPicked[i] = false;
                    boundOptionEliminated[i] = false;
                    optionTiles[i].setContentDescription(null);
                    ViewCompat.setStateDescription(optionTiles[i], null);
                }
                if (tutorMode && tutorInFlight.contains(q.id)) {
                    tutorBox.setVisibility(View.VISIBLE);
                    tutorBox.setBackground(Theme.createRoundRectDrawable(dp(12), Theme.multAlpha(accent, 0.10f)));
                    tutorStatusTv.setTextColor(accent);
                    tutorStatusTv.setText("Checking answer...");
                    tutorBodyTv.setVisibility(View.GONE);
                    tutorImageView.setVisibility(View.GONE);
                } else if (tutorRes != null) {
                    int tCol = tutorRes.isCorrect ? selectionGreen : redCol;
                    tutorBox.setVisibility(View.VISIBLE);
                    tutorBox.setBackground(Theme.createRoundRectDrawable(dp(12), Theme.multAlpha(tCol, 0.10f)));
                    tutorStatusTv.setTextColor(tCol);
                    tutorStatusTv.setText(tutorRes.isCorrect
                            ? "Correct! (" + tutorRes.correctAnswer + ")"
                            : "Incorrect • Correct answer is " + tutorRes.correctAnswer);
                    tutorBodyTv.setVisibility(View.VISIBLE);
                    tutorBodyTv.setTextColor(black);
                    if (tutorRes.explanationsLocked) {
                        tutorBodyTv.setText("Detailed explanation is locked for free accounts. Upgrade to EVE Premium to unlock solutions.");
                        tutorImageView.setVisibility(View.GONE);
                    } else {
                        String exp = tutorRes.getLocalizedExplanation(preferHindi);
                        EveAnimatedEmojiHelper.bindText(tutorBodyTv, !exp.trim().isEmpty()
                                ? exp
                                : "No detailed explanation available for this question.");
                        bindDiagramImage(EveTestPlayerFragment.this, tutorImageView, tutorRes.explanationImageUrl);
                    }
                } else {
                    tutorBox.setVisibility(View.GONE);
                }
            }
        }
    }

    private final class PaletteAdapter extends RecyclerView.Adapter<PaletteAdapter.Holder> {

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            FrameLayout cell = createPaletteBadgeCell(parent.getContext(), 12, 16, 12, 6);
            int size = dp(36);
            int margin = dp(4);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(size, size);
            lp.setMargins(margin, margin, margin, margin);
            cell.setLayoutParams(lp);
            return new Holder(cell);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            if (position < 0 || position >= filteredIndices.size()) {
                return;
            }
            Theme.ResourcesProvider rp = getResourceProvider();
            int globalIdx = filteredIndices.get(position);
            if (globalIdx < 0 || globalIdx >= allQuestions.size()) {
                return;
            }
            EveExamModels.TestQuestion q = allQuestions.get(globalIdx);
            FrameLayout wrap = (FrameLayout) holder.itemView;
            PaletteCellViews views = (PaletteCellViews) wrap.getTag();
            PaletteItemState item = classifyQuestionForPalette(
                    globalIdx,
                    q.number,
                    q.id,
                    selectedAnswers.get(q.id),
                    markedForReview.contains(q.id),
                    visitedIds.contains(q.id),
                    bookmarkedIds.contains(q.id),
                    globalIdx == currentQuestionIdx,
                    omrFifthOptionEnabled);

            bindPaletteCellVisuals(views.numberTv, views.badgeTv, views.bookmarkDot, item, 18, 12, rp);
            wrap.setSelected(item.current);
            wrap.setContentDescription(item.buildContentDescription());

            wrap.animate().cancel();
            if (position == pendingRevealAnimatePos) {
                pendingRevealAnimatePos = -1;
                wrap.setAlpha(0f);
                wrap.setTranslationY(dp(4));
                wrap.setScaleX(0.92f);
                wrap.setScaleY(0.92f);
                wrap.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(320)
                        .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                        .start();
            } else {
                wrap.setAlpha(1f);
                wrap.setTranslationY(0f);
                wrap.setScaleX(1f);
                wrap.setScaleY(1f);
            }

            final int slot = capturedAccountSlot;
            final String owner = capturedOwnerUid;
            final long gen = capturedAccountGeneration;
            wrap.setOnClickListener(v -> {
                if (!isReviewCallbackValid(slot, owner, gen)) {
                    if (!destroyed && !finishedAttempt
                            && isSameActiveAccountAndOwner(slot, owner, gen)
                            && (attemptFinalized || finalizationCoordinator.isFinalized() || isExamExpiredNow())) {
                        performSubmit(true);
                    }
                    return;
                }
                jumpToFilteredQuestion(globalIdx, false);
            });
        }

        @Override
        public int getItemCount() {
            if (filteredIndices.isEmpty()) {
                return 0;
            }
            return Math.min(filteredIndices.size(), furthestRevealedPos + 1);
        }

        final class Holder extends RecyclerView.ViewHolder {
            Holder(@NonNull View itemView) {
                super(itemView);
            }
        }
    }

    private static final class CircularTimerView extends View {
        private final Theme.ResourcesProvider resourcesProvider;
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint progressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arcRect = new RectF();
        private int secondsLeft = 0;
        private int totalSeconds = 1;
        private String formattedTime = "00:00";
        private boolean showCenterText = true;
        private Boolean lastLowState = null;

        CircularTimerView(Context context, Theme.ResourcesProvider rp) {
            super(context);
            this.resourcesProvider = rp;
            trackPaint.setStyle(Paint.Style.STROKE);
            trackPaint.setStrokeWidth(dp(2.5f));
            progressPaint.setStyle(Paint.Style.STROKE);
            progressPaint.setStrokeCap(Paint.Cap.ROUND);
            progressPaint.setStrokeWidth(dp(2.5f));
            textPaint.setTypeface(AndroidUtilities.bold());
            textPaint.setTextSize(dp(10.5f));
            textPaint.setTextAlign(Paint.Align.CENTER);
            updateColors();
        }

        void setShowCenterText(boolean show) {
            this.showCenterText = show;
            invalidate();
        }

        void updateColors() {
            boolean low = isLowTimeWarning(secondsLeft, totalSeconds);
            int color = low
                    ? Theme.getColor(Theme.key_text_RedRegular, resourcesProvider)
                    : Theme.getColor(Theme.key_featuredStickers_addButton, resourcesProvider);
            progressPaint.setColor(color);
            trackPaint.setColor(Theme.multAlpha(color, 0.22f));
            textPaint.setColor(low ? color : Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider));
            lastLowState = low;
            invalidate();
        }

        void setTime(int leftSec, int totalSec) {
            this.secondsLeft = Math.max(0, leftSec);
            this.totalSeconds = Math.max(1, totalSec);
            this.formattedTime = formatCountdownTime(this.secondsLeft);
            boolean low = isLowTimeWarning(this.secondsLeft, this.totalSeconds);
            if (lastLowState == null || lastLowState != low) {
                updateColors();
            } else {
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            float pad = dp(2.5f);
            if (w <= pad * 2f || h <= pad * 2f) {
                return;
            }
            float size = Math.min(w, h);
            arcRect.set((w - size) * 0.5f + pad, (h - size) * 0.5f + pad, (w + size) * 0.5f - pad, (h + size) * 0.5f - pad);
            canvas.drawArc(arcRect, 0f, 360f, false, trackPaint);
            float sweep = Math.max(0f, Math.min(360f, (secondsLeft * 360f) / totalSeconds));
            canvas.drawArc(arcRect, -90f, sweep, false, progressPaint);
            if (showCenterText) {
                Paint.FontMetrics fm = textPaint.getFontMetrics();
                float cy = h * 0.5f - (fm.ascent + fm.descent) * 0.5f;
                canvas.drawText(formattedTime, w * 0.5f, cy, textPaint);
            }
        }
    }
}
