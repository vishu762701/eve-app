package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.DialogRadioCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;

/**
 * Shared Telegram dialog/sheet form builders, text extractors, and error-aware callbacks
 * used across split Admin dialog helpers.
 */
final class EveAdminDialogUi {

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

    static void showTextDialog(Activity activity, String title, String message) {
        new AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("OK", null)
                .show();
    }

    static void showAvatarPlaybackPickerDialog(
            BaseFragment fragment,
            String currentDescriptor,
            Consumer<String> onNewDescriptorSelected) {
        if (fragment == null || fragment.getParentActivity() == null) {
            return;
        }
        Activity activity = fragment.getParentActivity();
        Theme.ResourcesProvider rp = fragment.getResourceProvider();
        EveAnimatedEmojiHelper.AnimatedAvatarSpec spec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(currentDescriptor);
        String currentMode = spec != null ? spec.playbackMode : EveAnimatedEmojiHelper.PLAYBACK_LOOP;
        final String[] modes = new String[] {
                EveAnimatedEmojiHelper.PLAYBACK_LOOP,
                EveAnimatedEmojiHelper.PLAYBACK_ONCE,
                EveAnimatedEmojiHelper.PLAYBACK_TWICE,
                EveAnimatedEmojiHelper.PLAYBACK_THRICE
        };
        final String[] labels = new String[] {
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
            DialogRadioCell cell = new DialogRadioCell(activity, false, rp);
            cell.setBackground(Theme.getSelectorDrawable(false));
            cell.setText(labels[i], mode.equals(currentMode), i < modes.length - 1);
            cell.setOnClickListener(v -> {
                if (holder[0] != null) {
                    holder[0].dismiss();
                }
                String nextDescriptor = EveAnimatedEmojiHelper.withAvatarPlaybackMode(currentDescriptor, mode);
                if (!nextDescriptor.isEmpty() && onNewDescriptorSelected != null) {
                    onNewDescriptorSelected.accept(nextDescriptor);
                }
            });
            list.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
        AlertDialog dialog = new AlertDialog.Builder(activity, rp)
                .setTitle("Animation Playback")
                .setView(list)
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        holder[0] = dialog;
        fragment.showDialog(dialog);
    }

    static void showInfo(BaseFragment fragment, String msg) {
        BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, msg).show();
    }

    static void showError(BaseFragment fragment, String msg) {
        BulletinFactory.of(fragment).createErrorBulletin(msg).show();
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
