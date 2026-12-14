package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.DialogRadioCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;

/**
 * Shared Telegram dialog/sheet form builders, text extractors, and error-aware callbacks
 * used across split Admin dialog helpers.
 */
public final class EveAdminDialogUi {

    interface Consumer<T> {
        void accept(T value);
    }

    private EveAdminDialogUi() {
    }

    static String formatPublishModeLabel(String mode) {
        if ("live".equalsIgnoreCase(mode)) return "Live";
        if ("paused".equalsIgnoreCase(mode)) return "Paused";
        if ("draft".equalsIgnoreCase(mode)) return "Draft";
        if ("archived".equalsIgnoreCase(mode)) return "Archived";
        return "Inherit";
    }

    static String normalizePublishMode(String mode) {
        String lower = mode != null ? mode.trim().toLowerCase(java.util.Locale.US) : "";
        if ("live".equals(lower) || "paused".equals(lower) || "archived".equals(lower) || "draft".equals(lower)) {
            return lower;
        }
        return "inherit";
    }

    static LinearLayout makeFormContainer(Context ctx) {
        LinearLayout ll = new LinearLayout(ctx);
        ll.setOrientation(LinearLayout.VERTICAL);
        int pad = AndroidUtilities.dp(18);
        ll.setPadding(pad, AndroidUtilities.dp(8), pad, AndroidUtilities.dp(8));
        return ll;
    }

    static ScrollView wrapScroll(Context ctx, LinearLayout content) {
        ScrollView sv = new ScrollView(ctx);
        sv.addView(content);
        return sv;
    }

    static EditText addField(Context ctx, LinearLayout parent, String label, String initial, int inputType) {
        return addField(ctx, parent, label, initial, inputType, null);
    }

    static void addFieldLabel(Context ctx, LinearLayout parent, String label, Theme.ResourcesProvider rp) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(12);
        tv.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, rp));
        tv.setPadding(0, AndroidUtilities.dp(8), 0, AndroidUtilities.dp(2));
        parent.addView(tv);
    }

    static EditText addField(Context ctx, LinearLayout parent, String label, String initial, int inputType, Theme.ResourcesProvider rp) {
        addFieldLabel(ctx, parent, label, rp);

        EditTextBoldCursor et = new EditTextBoldCursor(ctx);
        et.setInputType(inputType);
        et.setText(initial != null ? initial : "");
        et.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        et.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, rp));
        et.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        parent.addView(et);
        return et;
    }

    static String text(EditText et) {
        return et.getText() != null ? et.getText().toString().trim() : "";
    }

    static String textOr(EditText et, String fallback) {
        String val = text(et);
        return val.isEmpty() ? fallback : val;
    }

    static int parseIntBounded(EditText et, int fallback, int min, int max) {
        try {
            int val = Integer.parseInt(text(et));
            return Math.max(min, Math.min(max, val));
        } catch (Exception ignored) {
            // Non-numeric EditText input safely falls back to the provided default value.
            return fallback;
        }
    }

    static TextView makeSheetButton(Context context, String label, boolean primary, Theme.ResourcesProvider rp) {
        return makeSheetButton(context, label, primary, false, rp);
    }

    static TextView makeSheetButton(Context context, String label, boolean primary, boolean destructive, Theme.ResourcesProvider rp) {
        TextView tv = new TextView(context);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        tv.setTypeface(AndroidUtilities.bold());
        if (primary) {
            int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
            tv.setBackground(Theme.AdaptiveRipple.filledRect(accent, 8));
            tv.setTextColor(Theme.getColor(Theme.key_featuredStickers_buttonText, rp));
        } else {
            int tint = Theme.getColor(destructive ? Theme.key_text_RedRegular : Theme.key_windowBackgroundWhiteGrayText, rp);
            int bg = Theme.multAlpha(tint, 0.12f);
            tv.setBackground(Theme.AdaptiveRipple.filledRect(bg, 8));
            tv.setTextColor(Theme.getColor(destructive ? Theme.key_text_RedRegular : Theme.key_dialogTextBlack, rp));
        }
        return tv;
    }

    static TextView makeTintedSheetButton(Context context, String label, int accentColor) {
        TextView tv = new TextView(context);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setBackground(Theme.AdaptiveRipple.filledRect(Theme.multAlpha(accentColor, 0.12f), 8));
        tv.setTextColor(accentColor);
        return tv;
    }

    static void showTextDialog(BaseFragment fragment, String title, String message) {
        if (fragment == null || fragment.getParentActivity() == null) {
            return;
        }
        AlertDialog dialog = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider())
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(LocaleController.getString(R.string.OK), null)
                .create();
        fragment.showDialog(dialog);
    }

    static void showAvatarPlaybackPickerDialog(
            BaseFragment fragment,
            String currentDescriptor,
            Consumer<String> onNewDescriptorSelected) {
        EveAnimatedEmojiHelper.AnimatedAvatarSpec spec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(currentDescriptor);
        String currentMode = spec != null ? spec.playbackMode : EveAnimatedEmojiHelper.PLAYBACK_LOOP;
        showPlaybackModeDialog(fragment, "Animation Playback", currentMode, false, mode -> {
            String nextDescriptor = EveAnimatedEmojiHelper.withAvatarPlaybackMode(currentDescriptor, mode);
            if (!nextDescriptor.isEmpty() && onNewDescriptorSelected != null) {
                onNewDescriptorSelected.accept(nextDescriptor);
            }
        });
    }

    private static void showPlaybackModeDialog(
            BaseFragment fragment,
            String title,
            String selectedMode,
            boolean includeOffOption,
            Consumer<String> onModeSelected) {
        if (fragment == null || fragment.getParentActivity() == null) {
            return;
        }
        Activity activity = fragment.getParentActivity();
        Theme.ResourcesProvider rp = fragment.getResourceProvider();
        final String[] modes = includeOffOption
                ? new String[] {
                        EveAnimatedEmojiHelper.PLAYBACK_LOOP,
                        EveAnimatedEmojiHelper.PLAYBACK_ONCE,
                        EveAnimatedEmojiHelper.PLAYBACK_TWICE,
                        EveAnimatedEmojiHelper.PLAYBACK_THRICE,
                        EveAnimatedEmojiHelper.PLAYBACK_OFF
                }
                : new String[] {
                        EveAnimatedEmojiHelper.PLAYBACK_LOOP,
                        EveAnimatedEmojiHelper.PLAYBACK_ONCE,
                        EveAnimatedEmojiHelper.PLAYBACK_TWICE,
                        EveAnimatedEmojiHelper.PLAYBACK_THRICE
                };
        final String[] labels = includeOffOption
                ? new String[] {
                        "Always (Loop)",
                        "Once on Open (1x)",
                        "2 Times on Open (2x)",
                        "3 Times on Open (3x)",
                        "Off (Static)"
                }
                : new String[] {
                        "Always (Loop)",
                        "Once on Open (1x)",
                        "2 Times (2x)",
                        "3 Times (3x)"
                };

        LinearLayout list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        AlertDialog[] holder = new AlertDialog[1];
        for (int i = 0; i < modes.length; i++) {
            final String mode = modes[i];
            DialogRadioCell cell = new DialogRadioCell(activity, true);
            cell.setBackground(Theme.getSelectorDrawable(false));
            cell.setText(labels[i], mode.equals(selectedMode), false);
            cell.setOnClickListener(v -> {
                if (holder[0] != null) {
                    holder[0].dismiss();
                }
                if (onModeSelected != null) {
                    onModeSelected.accept(mode);
                }
            });
            list.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
        AlertDialog dialog = new AlertDialog.Builder(activity, rp)
                .setTitle(title)
                .setView(list)
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        holder[0] = dialog;
        fragment.showDialog(dialog);
    }

    static void showBulkMockTestsPlaybackDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem exam,
            int animatedTestCount,
            Runnable onUpdated) {
        if (fragment == null || repo == null || exam == null) {
            return;
        }
        String scopeLabel = animatedTestCount > 0
                ? (animatedTestCount + " animated mock test" + (animatedTestCount == 1 ? "" : "s"))
                : "all animated mock tests of '" + EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName) + "'";
        showPlaybackModeDialog(fragment, "DP Animation for All Tests", null, true, mode -> {
            String modeLabel = EveAnimatedEmojiHelper.getPlaybackModeLabel(mode);
            confirmAndRunBulkDpApply(
                    fragment,
                    "Set DP animation playback to '" + modeLabel + "' for " + scopeLabel + "?",
                    cb -> repo.runWithAdminToken(cb, token ->
                            repo.postSuccess(cb, repo.bulkSetExamTestsAvatarPlayback(token, exam.id, mode))),
                    repo,
                    onUpdated);
        });
    }

    public static boolean isNotificationsSwitchTap(View rowView, float x) {
        if (rowView == null) {
            return false;
        }
        int width = rowView.getMeasuredWidth();
        if (width <= 0) {
            width = rowView.getWidth();
        }
        if (width <= 0) {
            return false;
        }
        return LocaleController.isRTL
                ? x <= AndroidUtilities.dp(76)
                : x >= width - AndroidUtilities.dp(76);
    }

    public static String formatAnimateDpRowSubtitle(EveAnimatedEmojiHelper.AnimatedAvatarSpec spec) {
        if (spec != null && spec.isAnimationEnabled()) {
            return EveAnimatedEmojiHelper.getPlaybackModeLabel(spec.playbackMode);
        }
        return "Off (Static) • Tap switch to enable";
    }

    static void handleAnimateDpSplitRowClick(
            BaseFragment fragment,
            String currentDescriptor,
            View rowView,
            float x,
            Consumer<String> onSaveDescriptor) {
        if (fragment == null) {
            return;
        }
        EveAnimatedEmojiHelper.AnimatedAvatarSpec spec =
                EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(currentDescriptor);
        if (spec == null) {
            return;
        }
        if (isNotificationsSwitchTap(rowView, x)) {
            String nextMode = spec.isAnimationEnabled()
                    ? EveAnimatedEmojiHelper.PLAYBACK_OFF
                    : EveAnimatedEmojiHelper.PLAYBACK_LOOP;
            String nextDescriptor = EveAnimatedEmojiHelper.withAvatarPlaybackMode(currentDescriptor, nextMode);
            if (!nextDescriptor.isEmpty() && onSaveDescriptor != null) {
                onSaveDescriptor.accept(nextDescriptor);
            }
            return;
        }
        if (spec.isAnimationEnabled()) {
            showAvatarPlaybackPickerDialog(fragment, currentDescriptor, onSaveDescriptor);
        } else {
            showInfo(fragment, "Tap the switch on the right to enable DP animation.");
        }
    }

    public interface ActionIndexListener {
        void onSelect(int which);
    }

    public static void showIconActionSheet(
            @Nullable BaseFragment fragment,
            @Nullable CharSequence title,
            @NonNull CharSequence[] labels,
            @NonNull int[] icons,
            @NonNull ActionIndexListener onSelected) {
        showIconActionSheet(fragment, title, labels, icons, null, onSelected);
    }

    public static void showIconActionSheet(
            @Nullable BaseFragment fragment,
            @Nullable CharSequence title,
            @NonNull CharSequence[] labels,
            @NonNull int[] icons,
            @Nullable boolean[] destructiveFlags,
            @NonNull ActionIndexListener onSelected) {
        if (fragment == null || labels.length == 0) {
            return;
        }
        Activity activity = fragment.getParentActivity();
        if (activity == null) {
            return;
        }
        Theme.ResourcesProvider rp = fragment.getResourceProvider();
        BottomSheet.Builder builder = new BottomSheet.Builder(activity, false, rp);
        if (!TextUtils.isEmpty(title)) {
            builder.setTitle(title, true);
        }
        builder.setItems(labels, icons, (d, which) -> {
            if (which >= 0 && which < labels.length) {
                onSelected.onSelect(which);
            }
        });
        BottomSheet sheet = builder.create();
        fragment.showDialog(sheet);
        if (destructiveFlags != null) {
            int red = Theme.getColor(Theme.key_text_RedRegular, rp);
            for (int i = 0; i < Math.min(destructiveFlags.length, labels.length); i++) {
                if (destructiveFlags[i]) {
                    sheet.setItemColor(i, red, red);
                }
            }
        }
    }

    public static int[] uniformIcons(int count, int iconResId) {
        int[] icons = new int[Math.max(0, count)];
        java.util.Arrays.fill(icons, iconResId);
        return icons;
    }

    static void showInfo(BaseFragment fragment, String msg) {
        BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, msg).show();
    }

    static void showError(BaseFragment fragment, String msg) {
        BulletinFactory.of(fragment).createErrorBulletin(msg).show();
    }

    static void showBulkApplyDpChooserDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem exam,
            int testCount,
            Runnable onPickCustom,
            Runnable onUpdated) {
        if (fragment == null || exam == null) {
            return;
        }
        Activity activity = fragment.getParentActivity();
        if (activity == null) {
            return;
        }
        String countLabel = testCount > 0
                ? (testCount + " mock test" + (testCount == 1 ? "" : "s"))
                : "all mock tests of this exam";
        java.util.ArrayList<String> options = new java.util.ArrayList<>();
        java.util.ArrayList<Integer> iconList = new java.util.ArrayList<>();
        boolean canCopy = exam.hasCustomAvatar();
        if (canCopy) {
            options.add("Use This Exam's Current DP");
            iconList.add(R.drawable.msg_copy);
        }
        options.add("Pick New Photo / Animated Emoji / Sticker");
        iconList.add(R.drawable.msg_photos);
        options.add("Set DP Animation Playback (All Tests)");
        iconList.add(R.drawable.msg_gif);

        int[] icons = new int[iconList.size()];
        for (int i = 0; i < iconList.size(); i++) icons[i] = iconList.get(i);
        showIconActionSheet(
                fragment,
                "Apply DP to Mock Tests",
                options.toArray(new CharSequence[0]),
                icons,
                which -> {
                    String picked = which >= 0 && which < options.size() ? options.get(which) : "";
                    if ("Use This Exam's Current DP".equals(picked)) {
                        confirmAndRunBulkDpApply(
                                fragment,
                                "Apply this exam's current DP to " + countLabel + "?",
                                cb -> repo.runWithAdminToken(cb, token ->
                                        repo.postSuccess(cb, repo.bulkCopyExamAvatarToTests(token, exam.id))),
                                repo,
                                onUpdated);
                    } else if ("Set DP Animation Playback (All Tests)".equals(picked)) {
                        showBulkMockTestsPlaybackDialog(fragment, repo, exam, -1, onUpdated);
                    } else if (onPickCustom != null) {
                        onPickCustom.run();
                    }
                });
    }

    static void confirmAndUploadBulkMockTestDp(
            BaseFragment fragment,
            EveAdminRepository repo,
            String examId,
            int testCount,
            byte[] imageBytes,
            String mimeType,
            String avatarEmojiDescriptor,
            Runnable onUpdated) {
        boolean hasBytes = imageBytes != null && imageBytes.length > 0;
        boolean hasDescriptor = avatarEmojiDescriptor != null && !avatarEmojiDescriptor.trim().isEmpty();
        if (fragment == null || repo == null || examId == null || examId.trim().isEmpty()
                || (!hasBytes && !hasDescriptor)) {
            return;
        }
        String countLabel = testCount > 0
                ? ("all " + testCount + " mock test" + (testCount == 1 ? "" : "s"))
                : "all mock tests of this exam";
        confirmAndRunBulkDpApply(
                fragment,
                "Apply selected DP to " + countLabel + "?",
                cb -> repo.runWithAdminToken(cb, token -> repo.postSuccess(cb,
                        hasBytes
                                ? repo.bulkUploadExamTestsAvatarImage(token, examId, imageBytes, mimeType, avatarEmojiDescriptor)
                                : repo.bulkSetExamTestsAvatarEmoji(token, examId, avatarEmojiDescriptor, null, true))),
                repo,
                onUpdated);
    }

    private static void confirmAndRunBulkDpApply(
            BaseFragment fragment,
            String message,
            Consumer<EveAdminRepository.ResultCallback<org.json.JSONObject>> runner,
            EveAdminRepository repo,
            Runnable onUpdated) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, fragment.getResourceProvider());
        builder.setTitle("Confirm Bulk DP Update");
        builder.setMessage(message);
        builder.setPositiveButton("Apply", (d, w) -> {
            EveAdminRepository.ResultCallback<org.json.JSONObject> cb =
                    new EveAdminRepository.ResultCallback<org.json.JSONObject>() {
                        @Override
                        public void onSuccess(org.json.JSONObject data) {
                            repo.invalidateCache();
                            int updated = data != null ? data.optInt("updatedCount", 0) : 0;
                            String playbackMode = data != null ? data.optString("playbackMode", "") : "";
                            if (!playbackMode.isEmpty() && !data.has("avatarUrl")) {
                                String label = EveAnimatedEmojiHelper.getPlaybackModeLabel(playbackMode);
                                showInfo(fragment, updated > 0
                                        ? ("Updated DP animation (" + label + ") on " + updated + " mock test" + (updated == 1 ? "" : "s") + ".")
                                        : "No animated DP mock tests found to update.");
                            } else {
                                showInfo(fragment, "Applied DP to " + updated + " mock test" + (updated == 1 ? "" : "s") + ".");
                            }
                            if (onUpdated != null) {
                                onUpdated.run();
                            }
                        }

                        @Override
                        public void onError(String errMsg, int httpStatus) {
                            String safeMsg = errMsg != null && !errMsg.trim().isEmpty()
                                    ? errMsg
                                    : "Failed to apply DP to mock tests.";
                            EveErrorReporter.reportAsyncFailure("EveAdminDialogs", "bulkApplyDp", safeMsg, httpStatus);
                            showError(fragment, safeMsg);
                        }
                    };
            runner.accept(cb);
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        fragment.showDialog(builder.create());
    }

    public static void showGenerationJobsSheet(
            @Nullable BaseFragment fragment,
            @Nullable EveAdminRepository repo,
            @Nullable java.util.List<EveAdminModels.GenerationJobItem> generationJobs,
            @Nullable Runnable onRetried) {
        if (fragment == null || repo == null) return;
        Activity act = fragment.getParentActivity();
        if (act == null) return;
        if (generationJobs == null || generationJobs.isEmpty()) {
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.info, "No recent generation jobs.").show();
            return;
        }
        final boolean canRetryJobs = EveAdminUiChrome.hasCachedAdminRight(EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS);
        CharSequence[] labels = new CharSequence[generationJobs.size()];
        int[] icons = new int[generationJobs.size()];
        for (int i = 0; i < generationJobs.size(); i++) {
            EveAdminModels.GenerationJobItem j = generationJobs.get(i);
            boolean showRetry = j.retryable && canRetryJobs;
            labels[i] = "[" + j.status + "] " + j.examId + (showRetry ? " (Tap to Retry)" : "");
            icons[i] = showRetry ? R.drawable.msg_retry : R.drawable.msg_info;
        }
        showIconActionSheet(
                fragment,
                "Generation Jobs",
                labels,
                icons,
                idx -> {
                    EveAdminModels.GenerationJobItem j = generationJobs.get(idx);
                    if (!j.retryable || !canRetryJobs) {
                        showTextDialog(fragment, "Job " + j.id, "Status: " + j.status + "\nCategory: " + j.errorCategory);
                        return;
                    }
                    EveAdminRepository.ResultCallback<Void> cb = callback(fragment, ignored -> {
                        BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, "Job retried.").show();
                        if (onRetried != null) onRetried.run();
                    });
                    repo.runWithAdminToken(cb, token -> {
                        repo.retryGenerationJob(token, j.id);
                        repo.postSuccess(cb, null);
                    });
                });
    }

    static <T> EveAdminRepository.ResultCallback<T> callback(BaseFragment fragment, Consumer<T> onSuccess) {
        return new EveAdminRepository.ResultCallback<T>() {
            @Override
            public void onSuccess(T data) {
                onSuccess.accept(data);
            }

            @Override
            public void onError(String message, int httpStatus) {
                String safeMsg = message != null && !message.trim().isEmpty() ? message : "Admin operation failed.";
                EveErrorReporter.reportAsyncFailure("EveAdminDialogs", "dialogAction", safeMsg, httpStatus);
                showError(fragment, safeMsg);
            }
        };
    }
}
