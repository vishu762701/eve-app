package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.CheckBox2;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.auth.EveUserProfile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Pack 4 Student Detail 360 Screen:
 *  - Header with real DP, online indicator, EVE ID, and tap-to-reveal audit-logged masked phone + copy
 *  - Category + PwD metadata editor, FCM Token Status (truthful), App Version, Admin Private Note (<= 300 chars)
 *  - Enable/Suspend (with reason shown to student), Grant/Extend/Revoke Premium & Reset/Grant Attempts
 *    with optional custom notification toggle
 *  - Attempts Used Per Exam, Performance & Attempt History, Premium Entitlement History & filtered Audit Log
 */
public class EveAdminStudentDetailFragment extends BaseFragment {

    private static final int MENU_MORE = 1;
    private static final int MENU_TOGGLE_STATUS = 2;
    private static final int MENU_RELOAD = 3;

    private static final int ID_HEADER_ROW = 10;
    private static final int ID_REVEAL_PHONE = 11;
    private static final int ID_EDIT_CATEGORY_PWD = 12;
    private static final int ID_ADMIN_NOTE = 13;
    private static final int ID_FCM_STATUS = 14;
    private static final int ID_SUSPENSION_REASON = 15;
    private static final int ID_GRANT_PREMIUM = 16;
    private static final int ID_EXTEND_PREMIUM = 17;
    private static final int ID_REVOKE_PREMIUM = 18;
    private static final int ID_RESET_GRANT_ATTEMPTS = 19;
    private static final int ID_TOGGLE_STATUS = 20;
    private static final int ID_VIEW_ALL_ATTEMPTS = 21;
    private static final int ID_VIEW_STUDENT_AUDIT = 22;
    private static final int BASE_ATTEMPT_USED_ID = 400;
    private static final int BASE_RECENT_ATTEMPT_ID = 800;
    private static final int BASE_ENTITLEMENT_HIST_ID = 1200;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    @Nullable
    private final Runnable onChangedCallback;
    @Nullable
    private final EveAdminStudentsFragment parentStudentsFragment;
    private EveAdminModels.AdminStudentItem student;

    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private boolean canManagePremium = false;
    private boolean loading = true;
    private boolean destroyed = false;
    private String revealedPhone = "";

    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::loadDetails);

    public EveAdminStudentDetailFragment(EveAdminModels.AdminStudentItem student, @Nullable Runnable onChangedCallback) {
        this(student, onChangedCallback, null);
    }

    public static EveAdminStudentDetailFragment forDirectory(
            EveAdminModels.AdminStudentItem student,
            @Nullable EveAdminStudentsFragment parent) {
        return new EveAdminStudentDetailFragment(student, null, parent);
    }

    private EveAdminStudentDetailFragment(
            EveAdminModels.AdminStudentItem student,
            @Nullable Runnable onChangedCallback,
            @Nullable EveAdminStudentsFragment parent) {
        this.student = student;
        this.onChangedCallback = onChangedCallback;
        this.parentStudentsFragment = parent;
    }

    @Override
    public boolean onFragmentCreate() {
        if (student == null || TextUtils.isEmpty(student.id) || !EveAdminConfig.isAdminAvailable()) {
            return false;
        }
        EveAdminModels.DashboardSnapshot cached = repo.getCachedSnapshot();
        if (cached != null && cached.adminProfile != null) {
            canManagePremium = EveAdminConfig.hasRight(cached.adminProfile, EveAdminModels.RIGHT_MANAGE_PREMIUM);
        }
        return super.onFragmentCreate();
    }

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    protected boolean useFadeDrawableForActionBar() {
        return false;
    }

    @Nullable
    @Override
    protected RecyclerListView getListViewForSimpleGlass() {
        return listView;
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
    public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        initialRefreshGate.onTransitionAnimationEnd(isOpen, backward);
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        initialRefreshGate.cancel();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            SimpleActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
            moreItem.addSubItem(MENU_RELOAD, R.drawable.msg_retry, "Refresh Student 360");
            moreItem.addSubItem(MENU_TOGGLE_STATUS, R.drawable.msg_block, student.disabled ? "Enable Student" : "Suspend Student");
        }

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Student 360",
                student.displayName,
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == MENU_RELOAD) {
                            loadDetails();
                        } else if (id == MENU_TOGGLE_STATUS) {
                            promptToggleStatus();
                        }
                    }
                },
                null
        );

        listView = chrome.listView;
        fragmentView = chrome.rootView;
        updateHeader();
        initialRefreshGate.scheduleAfterCreate(this);
        return chrome.rootView;
    }

    private void loadDetails() {
        loading = student.detailStats == null;
        updateList();

        EveAdminRepository.ResultCallback<EveAdminModels.AdminStudentItem> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AdminStudentItem>() {
                    @Override
                    public void onSuccess(EveAdminModels.AdminStudentItem fresh) {
                        if (destroyed) return;
                        loading = false;
                        if (fresh != null) {
                            student = fresh;
                        }
                        updateHeader();
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        updateList();
                        BulletinFactory.of(EveAdminStudentDetailFragment.this)
                                .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Unable to load Student 360.")
                                .show();
                    }
                };

        repo.runWithAdminToken(cb, token -> {
            if (!canManagePremium) {
                try {
                    EveAdminModels.AdminProfile me = repo.fetchAdminMe(token);
                    if (me != null) {
                        canManagePremium = EveAdminConfig.hasRight(me, EveAdminModels.RIGHT_MANAGE_PREMIUM);
                    }
                } catch (Throwable ignored) {
                }
            }
            EveAdminModels.AdminStudentItem fresh = repo.fetchStudentById(token, student.id, student.displayName);
            repo.postSuccess(cb, fresh);
        });
    }

    private void updateHeader() {
        if (simpleActionBar == null) return;
        simpleActionBar.setTitle(student.displayName);
        String onlineTxt = !student.disabled && student.isOnline
                ? "Online Now"
                : ("Last seen " + EveAdminUiChrome.formatDate(student.lastActive));
        String evePart = !TextUtils.isEmpty(student.eveId) ? (student.eveId + " • ") : "";
        simpleActionBar.setSubtitle(evePart + onlineTxt);
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        String badge = student.disabled ? "SUSPENDED"
                : (student.isPremium ? (student.premiumIsLifetime ? "LIFETIME" : "PRO") : "FREE");
        int badgeStyle = student.disabled ? EveAdminUiChrome.AvatarRowCell.BADGE_RED
                : (student.isPremium ? (student.premiumIsLifetime
                ? EveAdminUiChrome.AvatarRowCell.BADGE_PURPLE
                : EveAdminUiChrome.AvatarRowCell.BADGE_GREEN)
                : EveAdminUiChrome.AvatarRowCell.BADGE_NEUTRAL);
        String subIdentity = !TextUtils.isEmpty(student.username) ? ("@" + student.username) : student.email;
        String statusDesc = !student.disabled && student.isOnline
                ? "Online Now"
                : ("Last active " + EveAdminUiChrome.formatDate(student.lastActive));
        String headerSub = (!TextUtils.isEmpty(subIdentity) ? subIdentity + " • " : "")
                + (!TextUtils.isEmpty(student.eveId) ? student.eveId + " • " : "")
                + statusDesc;
        items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                ID_HEADER_ROW,
                student,
                new EveAdminUiChrome.AvatarRowCell.Payload(
                        student.id,
                        student.displayName,
                        headerSub,
                        student.photoUrl,
                        badge,
                        badgeStyle,
                        student.isOnline && !student.disabled,
                        false
                )));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Identity & Account Info"));
        String phoneDisplay = !TextUtils.isEmpty(revealedPhone)
                ? revealedPhone
                : (!TextUtils.isEmpty(student.maskedPhone) ? student.maskedPhone : "No phone linked");
        String phoneAction = !TextUtils.isEmpty(revealedPhone)
                ? "Copy"
                : (student.hasPhone ? "Reveal" : null);
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_REVEAL_PHONE,
                IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                R.drawable.msg_calls,
                phoneDisplay,
                !TextUtils.isEmpty(revealedPhone)
                        ? "Phone revealed (logged to Audit Log)"
                        : (student.hasPhone ? "Masked phone — tap to reveal (audit-logged)" : "Phone not set"),
                phoneAction));

        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_EDIT_CATEGORY_PWD,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_folders,
                EveUserProfile.formatCategoryWithPwd(student.category, student.pwd),
                "Reservation Category & PwD Flag (tap to edit)",
                "Edit"));

        String notePreview = !TextUtils.isEmpty(student.adminNote) ? student.adminNote : "Add internal admin note (max 300 chars)";
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_ADMIN_NOTE,
                IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                R.drawable.msg_edit,
                notePreview,
                "Admin Private Note (never visible to student)",
                "Edit"));

        String fcmText = student.fcmTokenStatus != null ? student.fcmTokenStatus.getDisplayLabel() : "Status unavailable";
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_FCM_STATUS,
                IconBackgroundColors.BLUE_LIGHT.top, IconBackgroundColors.BLUE_LIGHT.bottom,
                R.drawable.msg_notifications,
                fcmText,
                "FCM Token Status" + (!TextUtils.isEmpty(student.appVersion) ? (" • App v" + student.appVersion) : ""),
                null));

        if (student.disabled && !TextUtils.isEmpty(student.suspensionReason)) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_SUSPENSION_REASON,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_block,
                    student.suspensionReason,
                    "Suspension Reason (shown to student)",
                    null));
        }
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Account Actions"));
        if (canManagePremium) {
            if (!student.isPremium) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_GRANT_PREMIUM,
                        IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                        R.drawable.msg_gift_premium,
                        "Grant EVE Premium",
                        "Set plan duration or Lifetime + optional notification",
                        "Grant"));
            } else {
                if (!student.premiumIsLifetime) {
                    items.add(SettingsActivity.SettingCell.Factory.of(
                            ID_EXTEND_PREMIUM,
                            IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                            R.drawable.msg_calendar,
                            "Extend EVE Premium",
                            "Add days to current expiry (" + EveAdminUiChrome.formatDate(student.premiumExpiresAt) + ")",
                            "Extend"));
                }
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_REVOKE_PREMIUM,
                        IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                        R.drawable.msg_block,
                        "Revoke EVE Premium",
                        "Cancel active entitlement + optional notification",
                        "Revoke"));
            }
        }
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_RESET_GRANT_ATTEMPTS,
                IconBackgroundColors.ORANGE_DEEP.top, IconBackgroundColors.ORANGE_DEEP.bottom,
                R.drawable.msg_retry,
                "Reset / Grant Attempts",
                "Unlock 3-attempt locks or add +1..+20 bonus attempts",
                "Manage"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_TOGGLE_STATUS,
                student.disabled ? IconBackgroundColors.GREEN.top : IconBackgroundColors.RED.top,
                student.disabled ? IconBackgroundColors.GREEN.bottom : IconBackgroundColors.RED.bottom,
                student.disabled ? R.drawable.msg_online : R.drawable.msg_block,
                student.disabled ? "Enable Account" : "Suspend Account",
                student.disabled ? "Restore student login access" : "Suspend login with reason shown to student",
                null));
        items.add(UItem.asShadow(null));

        if (loading && student.detailStats == null) {
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            return;
        }

        if (!student.attemptsUsedByExam.isEmpty()) {
            items.add(UItem.asHeader("Attempts Used Per Exam"));
            int limit = Math.min(10, student.attemptsUsedByExam.size());
            for (int i = 0; i < limit; i++) {
                EveAdminModels.ExamAttemptsUsedItem ex = student.attemptsUsedByExam.get(i);
                String statusTag = ex.locked ? "Locked" : (ex.bonusRemaining > 0 ? ("+" + ex.bonusRemaining + " bonus") : "OK");
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_ATTEMPT_USED_ID + i,
                        IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                        R.drawable.msg_list,
                        EveAnimatedEmojiHelper.decode(ex.examName, null),
                        ex.usedSinceReset + " used since reset • " + ex.totalUsed + " lifetime",
                        statusTag));
            }
            items.add(UItem.asShadow(null));
        }

        PerformanceSummary perf = PerformanceSummary.compute(student.detailAttempts, student.lastActive);
        items.add(UItem.asHeader("Performance & Recent Attempts"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_VIEW_ALL_ATTEMPTS,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_stats,
                perf.progressHeadline,
                String.format(Locale.US, "%d tests • Avg %.1f pts • Best %.1f • Acc %.0f%%",
                        perf.totalTests, perf.averageScore, perf.bestScore, perf.accuracyPercent),
                "View All (" + perf.totalTests + ")"));
        int recentLimit = Math.min(5, student.detailAttempts.size());
        for (int i = 0; i < recentLimit; i++) {
            EveAdminModels.StudentAttemptItem a = student.detailAttempts.get(i);
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_RECENT_ATTEMPT_ID + i,
                    IconBackgroundColors.BLUE_LIGHT.top, IconBackgroundColors.BLUE_LIGHT.bottom,
                    R.drawable.msg_info,
                    EveAnimatedEmojiHelper.decode(a.examName, null),
                    a.correct + " right • " + a.wrong + " wrong • " + EveAdminUiChrome.formatDateTime(a.timestamp),
                    String.format(Locale.US, "%.1f/%d", a.score, a.total)));
        }
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Premium Entitlement History & Audit"));
        if (student.entitlementHistory.isEmpty()) {
            items.add(UItem.asShadow("No premium entitlement ledger events recorded yet."));
        } else {
            int histLimit = Math.min(8, student.entitlementHistory.size());
            for (int i = 0; i < histLimit; i++) {
                EveAdminModels.EntitlementHistoryItem h = student.entitlementHistory.get(i);
                String title = h.action.toUpperCase(Locale.US) + " • " + h.planName;
                String sub = (!TextUtils.isEmpty(h.reason) ? h.reason + " • " : "")
                        + EveAdminUiChrome.formatDateTime(h.createdAt);
                String right = h.isLifetime ? "Lifetime" : (h.newExpiresAt > 0L ? EveAdminUiChrome.formatDate(h.newExpiresAt) : "");
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_ENTITLEMENT_HIST_ID + i,
                        IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                        R.drawable.msg_gift_premium,
                        title,
                        sub,
                        right));
            }
        }
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_VIEW_STUDENT_AUDIT,
                IconBackgroundColors.GRAY.top, IconBackgroundColors.GRAY.bottom,
                R.drawable.msg_log,
                "View Student Audit Log",
                "Open filtered audit trail for " + student.displayName,
                "Open"));
        items.add(UItem.asShadow(null));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) return;
        switch (item.id) {
            case ID_REVEAL_PHONE:
                handlePhoneTap();
                break;
            case ID_EDIT_CATEGORY_PWD:
                promptEditCategoryAndPwd();
                break;
            case ID_ADMIN_NOTE:
                promptEditAdminNote();
                break;
            case ID_GRANT_PREMIUM:
                promptGrantPremium();
                break;
            case ID_EXTEND_PREMIUM:
                promptExtendPremium();
                break;
            case ID_REVOKE_PREMIUM:
                promptRevokePremium();
                break;
            case ID_RESET_GRANT_ATTEMPTS:
                promptResetOrGrantAttempts();
                break;
            case ID_TOGGLE_STATUS:
                promptToggleStatus();
                break;
            case ID_VIEW_ALL_ATTEMPTS:
                EveAdminUiChrome.safePresentFragment(this, new AttemptHistoryFragment(student.displayName, student.detailAttempts));
                break;
            case ID_VIEW_STUDENT_AUDIT:
                EveAdminUiChrome.safePresentFragment(this, new EveAdminAuditLogFragment(student.id, student.displayName));
                break;
        }
    }

    private void handlePhoneTap() {
        if (!TextUtils.isEmpty(revealedPhone)) {
            Activity activity = getParentActivity();
            if (activity != null) {
                ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("Phone", revealedPhone));
                    BulletinFactory.of(this).createSimpleBulletin(R.raw.copy, "Copied phone number").show();
                }
            }
            return;
        }
        if (!student.hasPhone) return;
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String fullPhone) {
                if (destroyed) return;
                revealedPhone = fullPhone != null ? fullPhone : "";
                updateList();
                BulletinFactory.of(EveAdminStudentDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Phone revealed (audit-logged). Tap again to copy.")
                        .show();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminStudentDetailFragment.this)
                        .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Could not reveal phone.")
                        .show();
            }
        };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.revealStudentPhone(token, student.id)));
    }

    private void promptEditCategoryAndPwd() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        final String[] draftCat = new String[] { EveUserProfile.normalizeCategory(student.category) };
        final Boolean[] draftPwd = new Boolean[] { student.pwd };

        LinearLayout form = EveAdminDialogUi.makeFormContainer(activity);
        List<CheckBox2> catBoxes = new ArrayList<>();
        for (int i = 0; i < EveUserProfile.CANONICAL_CATEGORIES.length; i++) {
            final String cat = EveUserProfile.CANONICAL_CATEGORIES[i];
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(8), AndroidUtilities.dp(8), AndroidUtilities.dp(8));
            row.setBackground(Theme.getSelectorDrawable(false));
            CheckBox2 radio = new CheckBox2(activity, 20, rp);
            radio.setDrawUnchecked(true);
            radio.setDrawBackgroundAsArc(10);
            radio.setColor(Theme.key_radioBackgroundChecked, Theme.key_radioBackground, Theme.key_checkboxCheck);
            radio.setChecked(cat.equalsIgnoreCase(draftCat[0]), false);
            catBoxes.add(radio);
            row.addView(radio, LayoutHelper.createLinear(24, 24, 0, 0, 12, 0));
            TextView label = new TextView(activity);
            label.setText(cat);
            label.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            label.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
            row.addView(label, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            final int idx = i;
            row.setOnClickListener(v -> {
                draftCat[0] = cat;
                for (int j = 0; j < catBoxes.size(); j++) catBoxes.get(j).setChecked(j == idx, true);
            });
            form.addView(row);
        }

        TextCheckCell pwdCell = new TextCheckCell(activity, rp);
        String pwdTitle = draftPwd[0] == null ? "PwD Status: Not set (tap to cycle)"
                : (Boolean.TRUE.equals(draftPwd[0]) ? "PwD Status: Yes" : "PwD Status: No");
        pwdCell.setTextAndCheck(pwdTitle, Boolean.TRUE.equals(draftPwd[0]), false);
        pwdCell.setOnClickListener(v -> {
            Boolean next = draftPwd[0] == null ? Boolean.TRUE : (Boolean.TRUE.equals(draftPwd[0]) ? Boolean.FALSE : null);
            draftPwd[0] = next;
            pwdCell.setTextAndCheck(
                    next == null ? "PwD Status: Not set" : (Boolean.TRUE.equals(next) ? "PwD Status: Yes" : "PwD Status: No"),
                    Boolean.TRUE.equals(next), false);
        });
        form.addView(pwdCell);

        showDialog(new AlertDialog.Builder(activity, rp)
                .setTitle("Edit Category & PwD")
                .setView(EveAdminDialogUi.wrapScroll(activity, form))
                .setPositiveButton("Save", (d, w) -> {
                    EveAdminRepository.ResultCallback<EveAdminModels.AdminStudentItem> cb =
                            new EveAdminRepository.ResultCallback<EveAdminModels.AdminStudentItem>() {
                                @Override
                                public void onSuccess(EveAdminModels.AdminStudentItem res) {
                                    if (destroyed) return;
                                    student = student.withAdminMeta(draftCat[0], draftPwd[0], student.adminNote);
                                    if (parentStudentsFragment != null) parentStudentsFragment.onStudentMutated(student);
                                    if (onChangedCallback != null) onChangedCallback.run();
                                    updateList();
                                    BulletinFactory.of(EveAdminStudentDetailFragment.this)
                                            .createSimpleBulletin(R.raw.contact_check, "Category & PwD updated").show();
                                }

                                @Override
                                public void onError(String message, int httpStatus) {
                                    if (destroyed) return;
                                    BulletinFactory.of(EveAdminStudentDetailFragment.this)
                                            .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Update failed").show();
                                }
                            };
                    repo.runWithAdminToken(cb, token -> repo.postSuccess(cb,
                            repo.updateStudentAdminMeta(token, student.id, draftCat[0], draftPwd[0], true, null, false)));
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void promptEditAdminNote() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout form = EveAdminDialogUi.makeFormContainer(activity);
        TextView hint = new TextView(activity);
        hint.setText("Privacy notice: Visible only to admins (never sent to student). Avoid storing Aadhaar, medical, or sensitive personal document numbers.");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        hint.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, rp));
        hint.setPadding(0, 0, 0, AndroidUtilities.dp(8));
        form.addView(hint);

        EditText noteInput = EveAdminDialogUi.addField(activity, form, "Admin Private Note (max 300 chars)", student.adminNote,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE, rp);
        noteInput.setFilters(new InputFilter[] { new InputFilter.LengthFilter(300) });

        showDialog(new AlertDialog.Builder(activity, rp)
                .setTitle("Admin Private Note")
                .setView(EveAdminDialogUi.wrapScroll(activity, form))
                .setPositiveButton("Save", (d, w) -> {
                    String note = EveAdminDialogUi.text(noteInput);
                    if (note.length() > 300) {
                        BulletinFactory.of(this).createErrorBulletin("Admin note must be <= 300 characters.").show();
                        return;
                    }
                    EveAdminRepository.ResultCallback<EveAdminModels.AdminStudentItem> cb =
                            new EveAdminRepository.ResultCallback<EveAdminModels.AdminStudentItem>() {
                                @Override
                                public void onSuccess(EveAdminModels.AdminStudentItem res) {
                                    if (destroyed) return;
                                    student = student.withAdminMeta(student.category, student.pwd, note);
                                    updateList();
                                    BulletinFactory.of(EveAdminStudentDetailFragment.this)
                                            .createSimpleBulletin(R.raw.contact_check, "Admin note saved").show();
                                }

                                @Override
                                public void onError(String message, int httpStatus) {
                                    if (destroyed) return;
                                    BulletinFactory.of(EveAdminStudentDetailFragment.this)
                                            .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Could not save note").show();
                                }
                            };
                    repo.runWithAdminToken(cb, token -> repo.postSuccess(cb,
                            repo.updateStudentAdminMeta(token, student.id, null, null, false, note, true)));
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void promptGrantPremium() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout form = EveAdminDialogUi.makeFormContainer(activity);
        EditText planInput = EveAdminDialogUi.addField(activity, form, "Plan Name", "Admin Premium Access", InputType.TYPE_CLASS_TEXT, rp);
        EditText daysInput = EveAdminDialogUi.addField(activity, form, "Duration Days (ignored if Lifetime)", "30", InputType.TYPE_CLASS_NUMBER, rp);
        final boolean[] isLifetime = new boolean[] { false };
        TextCheckCell lifeCheck = new TextCheckCell(activity, rp);
        lifeCheck.setTextAndCheck("Lifetime Access", false, false);
        lifeCheck.setOnClickListener(v -> {
            isLifetime[0] = !isLifetime[0];
            lifeCheck.setChecked(isLifetime[0]);
            daysInput.setEnabled(!isLifetime[0]);
        });
        form.addView(lifeCheck);

        final boolean[] notifyFlag = new boolean[] { true };
        TextCheckCell notifyCheck = new TextCheckCell(activity, rp);
        notifyCheck.setTextAndCheck("Send Custom Notification", true, false);
        notifyCheck.setOnClickListener(v -> {
            notifyFlag[0] = !notifyFlag[0];
            notifyCheck.setChecked(notifyFlag[0]);
        });
        form.addView(notifyCheck);
        EditText nTitle = EveAdminDialogUi.addField(activity, form, "Notification Title", "Premium Unlocked", InputType.TYPE_CLASS_TEXT, rp);
        EditText nMsg = EveAdminDialogUi.addField(activity, form, "Notification Message", "Your EVE Premium access is now active.", InputType.TYPE_CLASS_TEXT, rp);

        showDialog(new AlertDialog.Builder(activity, rp)
                .setTitle("Grant EVE Premium")
                .setView(EveAdminDialogUi.wrapScroll(activity, form))
                .setPositiveButton("Grant", (d, w) -> {
                    String plan = EveAdminDialogUi.text(planInput);
                    if (plan.isEmpty()) plan = "Admin Premium Access";
                    int days = 0;
                    if (!isLifetime[0]) {
                        try {
                            days = Integer.parseInt(EveAdminDialogUi.text(daysInput));
                            if (days < 1 || days > 3650) throw new IllegalArgumentException();
                        } catch (Exception ex) {
                            BulletinFactory.of(this).createErrorBulletin("Duration must be 1–3650 days.").show();
                            return;
                        }
                    }
                    final String finalPlan = plan;
                    final int finalDays = days;
                    final boolean finalLife = isLifetime[0];
                    final boolean finalNotify = notifyFlag[0];
                    final String finalTitle = EveAdminDialogUi.text(nTitle);
                    final String finalMsg = EveAdminDialogUi.text(nMsg);
                    runPremiumAction(
                            "Granting Premium...",
                            token -> repo.grantPremium(token, student.id, finalPlan, finalDays, finalLife, finalNotify, finalTitle, finalMsg),
                            finalLife ? "Granted Lifetime Premium." : ("Granted " + finalDays + " days Premium."));
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void promptExtendPremium() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout form = EveAdminDialogUi.makeFormContainer(activity);
        EditText daysInput = EveAdminDialogUi.addField(activity, form, "Additional Days (1–3650)", "30", InputType.TYPE_CLASS_NUMBER, rp);
        EditText reasonInput = EveAdminDialogUi.addField(activity, form, "Reason (optional)", "", InputType.TYPE_CLASS_TEXT, rp);
        final boolean[] notifyFlag = new boolean[] { true };
        TextCheckCell notifyCheck = new TextCheckCell(activity, rp);
        notifyCheck.setTextAndCheck("Send Custom Notification", true, false);
        notifyCheck.setOnClickListener(v -> {
            notifyFlag[0] = !notifyFlag[0];
            notifyCheck.setChecked(notifyFlag[0]);
        });
        form.addView(notifyCheck);
        EditText nTitle = EveAdminDialogUi.addField(activity, form, "Notification Title", "Premium Extended", InputType.TYPE_CLASS_TEXT, rp);
        EditText nMsg = EveAdminDialogUi.addField(activity, form, "Notification Message", "Your Premium subscription has been extended.", InputType.TYPE_CLASS_TEXT, rp);

        final String requestId = UUID.randomUUID().toString();
        showDialog(new AlertDialog.Builder(activity, rp)
                .setTitle("Extend EVE Premium")
                .setView(EveAdminDialogUi.wrapScroll(activity, form))
                .setPositiveButton("Extend", (d, w) -> {
                    int days;
                    try {
                        days = Integer.parseInt(EveAdminDialogUi.text(daysInput));
                        if (days < 1 || days > 3650) throw new IllegalArgumentException();
                    } catch (Exception ex) {
                        BulletinFactory.of(this).createErrorBulletin("Enter valid day count (1–3650).").show();
                        return;
                    }
                    final int finalDays = days;
                    final String reason = EveAdminDialogUi.text(reasonInput);
                    final boolean finalNotify = notifyFlag[0];
                    final String finalTitle = EveAdminDialogUi.text(nTitle);
                    final String finalMsg = EveAdminDialogUi.text(nMsg);
                    runPremiumAction(
                            "Extending premium...",
                            token -> repo.extendPremium(token, student.id, finalDays, requestId, reason, finalNotify, finalTitle, finalMsg),
                            "Extended premium by " + finalDays + " days.");
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void promptRevokePremium() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout form = EveAdminDialogUi.makeFormContainer(activity);
        EditText reasonInput = EveAdminDialogUi.addField(activity, form, "Revoke Reason (optional)", "", InputType.TYPE_CLASS_TEXT, rp);
        final boolean[] notifyFlag = new boolean[] { false };
        TextCheckCell notifyCheck = new TextCheckCell(activity, rp);
        notifyCheck.setTextAndCheck("Send Custom Notification", false, false);
        notifyCheck.setOnClickListener(v -> {
            notifyFlag[0] = !notifyFlag[0];
            notifyCheck.setChecked(notifyFlag[0]);
        });
        form.addView(notifyCheck);
        EditText nTitle = EveAdminDialogUi.addField(activity, form, "Notification Title", "Premium Access Updated", InputType.TYPE_CLASS_TEXT, rp);
        EditText nMsg = EveAdminDialogUi.addField(activity, form, "Notification Message", "Your Premium subscription was revoked.", InputType.TYPE_CLASS_TEXT, rp);

        showDialog(new AlertDialog.Builder(activity, rp)
                .setTitle("Revoke EVE Premium?")
                .setView(EveAdminDialogUi.wrapScroll(activity, form))
                .setPositiveButton("Revoke", (d, w) -> {
                    String reason = EveAdminDialogUi.text(reasonInput);
                    final boolean finalNotify = notifyFlag[0];
                    final String finalTitle = EveAdminDialogUi.text(nTitle);
                    final String finalMsg = EveAdminDialogUi.text(nMsg);
                    runPremiumAction(
                            "Revoking premium...",
                            token -> repo.revokePremium(token, student.id, reason, finalNotify, finalTitle, finalMsg),
                            "Premium access revoked.");
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void promptResetOrGrantAttempts() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout form = EveAdminDialogUi.makeFormContainer(activity);
        EditText examIdInput = EveAdminDialogUi.addField(activity, form, "Exam ID (blank = All Exams)", "", InputType.TYPE_CLASS_TEXT, rp);
        EditText bonusInput = EveAdminDialogUi.addField(activity, form, "Bonus Attempts to Add (0 = Unlock Only, 1–20)", "0", InputType.TYPE_CLASS_NUMBER, rp);
        final boolean[] notifyFlag = new boolean[] { true };
        TextCheckCell notifyCheck = new TextCheckCell(activity, rp);
        notifyCheck.setTextAndCheck("Send Custom Notification", true, false);
        notifyCheck.setOnClickListener(v -> {
            notifyFlag[0] = !notifyFlag[0];
            notifyCheck.setChecked(notifyFlag[0]);
        });
        form.addView(notifyCheck);
        EditText nTitle = EveAdminDialogUi.addField(activity, form, "Notification Title", "Attempts Updated", InputType.TYPE_CLASS_TEXT, rp);
        EditText nMsg = EveAdminDialogUi.addField(activity, form, "Notification Message", "Your test attempt allowance has been updated.", InputType.TYPE_CLASS_TEXT, rp);

        showDialog(new AlertDialog.Builder(activity, rp)
                .setTitle("Reset / Grant Attempts")
                .setView(EveAdminDialogUi.wrapScroll(activity, form))
                .setPositiveButton("Apply", (d, w) -> {
                    int bonus = 0;
                    try {
                        String rawB = EveAdminDialogUi.text(bonusInput);
                        bonus = rawB.isEmpty() ? 0 : Integer.parseInt(rawB);
                        if (bonus < 0 || bonus > 20) throw new IllegalArgumentException();
                    } catch (Exception ex) {
                        BulletinFactory.of(this).createErrorBulletin("Bonus attempts must be 0–20.").show();
                        return;
                    }
                    final String examId = EveAdminDialogUi.text(examIdInput);
                    final int finalBonus = bonus;
                    final boolean finalNotify = notifyFlag[0];
                    final String finalTitle = EveAdminDialogUi.text(nTitle);
                    final String finalMsg = EveAdminDialogUi.text(nMsg);

                    EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
                        @Override
                        public void onSuccess(String msg) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminStudentDetailFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, msg).show();
                            loadDetails();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminStudentDetailFragment.this)
                                    .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Attempt update failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.resetOrGrantAttempts(token, student.id, examId, finalBonus, finalNotify, finalTitle, finalMsg);
                        repo.postSuccess(cb, finalBonus > 0 ? ("Granted +" + finalBonus + " bonus attempt(s).") : "Attempt lock reset.");
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void promptToggleStatus() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        final boolean targetDisabled = !student.disabled;

        LinearLayout form = EveAdminDialogUi.makeFormContainer(activity);
        EditText reasonInput = targetDisabled
                ? EveAdminDialogUi.addField(activity, form, "Suspension Reason (shown to student)", "", InputType.TYPE_CLASS_TEXT, rp)
                : null;
        final boolean[] notifyFlag = new boolean[] { false };
        TextCheckCell notifyCheck = new TextCheckCell(activity, rp);
        notifyCheck.setTextAndCheck("Send Custom Notification", false, false);
        notifyCheck.setOnClickListener(v -> {
            notifyFlag[0] = !notifyFlag[0];
            notifyCheck.setChecked(notifyFlag[0]);
        });
        form.addView(notifyCheck);
        EditText nTitle = EveAdminDialogUi.addField(activity, form, "Notification Title",
                targetDisabled ? "Account Suspended" : "Account Re-enabled", InputType.TYPE_CLASS_TEXT, rp);
        EditText nMsg = EveAdminDialogUi.addField(activity, form, "Notification Message",
                targetDisabled ? "Your account has been suspended." : "Your account is active again.", InputType.TYPE_CLASS_TEXT, rp);

        showDialog(new AlertDialog.Builder(activity, rp)
                .setTitle(targetDisabled ? ("Suspend " + student.displayName + "?") : ("Enable " + student.displayName + "?"))
                .setView(EveAdminDialogUi.wrapScroll(activity, form))
                .setPositiveButton(targetDisabled ? "Suspend" : "Enable", (d, w) -> {
                    String reason = reasonInput != null ? EveAdminDialogUi.text(reasonInput) : "";
                    if (targetDisabled && reason.length() < 3) {
                        BulletinFactory.of(this).createErrorBulletin("Provide a suspension reason (min 3 chars).").show();
                        return;
                    }
                    final boolean finalNotify = notifyFlag[0];
                    final String finalTitle = EveAdminDialogUi.text(nTitle);
                    final String finalMsg = EveAdminDialogUi.text(nMsg);

                    EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
                        @Override
                        public void onSuccess(String msg) {
                            if (destroyed) return;
                            student = student.withDisabled(targetDisabled, reason);
                            if (parentStudentsFragment != null) {
                                parentStudentsFragment.onStudentMutated(student);
                            }
                            if (onChangedCallback != null) {
                                onChangedCallback.run();
                            }
                            updateHeader();
                            updateList();
                            BulletinFactory.of(EveAdminStudentDetailFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, msg).show();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminStudentDetailFragment.this)
                                    .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Status update failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.setStudentDisabledWithNotify(token, student.id, targetDisabled, reason, finalNotify, finalTitle, finalMsg);
                        repo.postSuccess(cb, targetDisabled ? "Account suspended." : "Account enabled.");
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void runPremiumAction(String progressMsg, EveAdminRepository.TokenWork work, String successMsg) {
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String msg) {
                if (destroyed || isFragmentFinishing() || getParentActivity() == null) return;
                repo.invalidateCache();
                if (parentStudentsFragment != null) parentStudentsFragment.onStudentMutated(student);
                if (onChangedCallback != null) onChangedCallback.run();
                BulletinFactory.of(EveAdminStudentDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, msg).show();
                loadDetails();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed || isFragmentFinishing() || getParentActivity() == null) return;
                BulletinFactory.of(EveAdminStudentDetailFragment.this)
                        .createErrorBulletin(message).show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            work.run(token);
            repo.postSuccess(cb, successMsg);
        });
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    public static final class PerformanceSummary {
        public final int totalTests;
        public final double averageScore;
        public final double bestScore;
        public final int totalCorrect;
        public final int totalAttemptedQuestions;
        public final int totalQuestions;
        public final double accuracyPercent;
        public final long latestTestTimestampMs;
        public final String progressHeadline;
        public final String progressSubtitle;

        private PerformanceSummary(
                int totalTests,
                double averageScore,
                double bestScore,
                int totalCorrect,
                int totalAttemptedQuestions,
                int totalQuestions,
                double accuracyPercent,
                long latestTestTimestampMs,
                String progressHeadline,
                String progressSubtitle) {
            this.totalTests = totalTests;
            this.averageScore = averageScore;
            this.bestScore = bestScore;
            this.totalCorrect = totalCorrect;
            this.totalAttemptedQuestions = totalAttemptedQuestions;
            this.totalQuestions = totalQuestions;
            this.accuracyPercent = accuracyPercent;
            this.latestTestTimestampMs = latestTestTimestampMs;
            this.progressHeadline = progressHeadline;
            this.progressSubtitle = progressSubtitle;
        }

        public static PerformanceSummary compute(List<EveAdminModels.StudentAttemptItem> attempts, long studentLastActiveMs) {
            if (attempts == null || attempts.isEmpty()) {
                return new PerformanceSummary(0, 0.0, 0.0, 0, 0, 0, 0.0, 0L,
                        "No attempts yet",
                        "Last active " + EveAdminUiChrome.formatDate(studentLastActiveMs));
            }
            List<EveAdminModels.StudentAttemptItem> chronological = new ArrayList<>();
            for (EveAdminModels.StudentAttemptItem item : attempts) {
                if (item != null) chronological.add(item);
            }
            if (chronological.isEmpty()) {
                return new PerformanceSummary(0, 0.0, 0.0, 0, 0, 0, 0.0, 0L,
                        "No attempts yet",
                        "Last active " + EveAdminUiChrome.formatDate(studentLastActiveMs));
            }
            Collections.sort(chronological, new Comparator<EveAdminModels.StudentAttemptItem>() {
                @Override
                public int compare(EveAdminModels.StudentAttemptItem a, EveAdminModels.StudentAttemptItem b) {
                    return Long.compare(a.timestamp, b.timestamp);
                }
            });

            int n = chronological.size();
            double sumScore = 0.0;
            double maxScore = -Double.MAX_VALUE;
            int sumCorrect = 0;
            int sumAttempted = 0;
            int sumTotalQs = 0;
            long latestTs = 0L;

            for (EveAdminModels.StudentAttemptItem a : chronological) {
                sumScore += a.score;
                if (a.score > maxScore) maxScore = a.score;
                sumCorrect += Math.max(0, a.correct);
                sumAttempted += Math.max(0, a.correct) + Math.max(0, a.wrong);
                sumTotalQs += Math.max(0, a.total);
                if (a.timestamp > latestTs) latestTs = a.timestamp;
            }
            if (maxScore == -Double.MAX_VALUE) maxScore = 0.0;

            double avg = sumScore / n;
            int denom = sumAttempted > 0 ? sumAttempted : sumTotalQs;
            int displayTotalQs = Math.max(denom, sumTotalQs);
            double acc = denom > 0 ? (sumCorrect * 100.0) / denom : 0.0;

            long effectiveActiveMs = Math.max(studentLastActiveMs, latestTs);
            String activeLabel = EveAdminUiChrome.formatDate(effectiveActiveMs);

            String headline;
            String subtitle;
            if (n == 1) {
                headline = "Baseline Set";
                subtitle = "1 test completed • Last active " + activeLabel;
            } else {
                int recentCount = n > 5 ? 5 : Math.max(1, (n + 1) / 2);
                int earlierCount = n - recentCount;
                double earlierSum = 0.0;
                double recentSum = 0.0;
                for (int i = 0; i < earlierCount; i++) {
                    earlierSum += chronological.get(i).score;
                }
                for (int i = earlierCount; i < n; i++) {
                    recentSum += chronological.get(i).score;
                }
                double earlierAvg = earlierCount > 0 ? earlierSum / earlierCount : avg;
                double recentAvg = recentCount > 0 ? recentSum / recentCount : avg;
                double delta = recentAvg - earlierAvg;

                if (delta >= 2.0) {
                    headline = String.format(Locale.US, "Improving (+%.1f pts)", delta);
                } else if (delta > 0.05) {
                    headline = String.format(Locale.US, "Slight Gain (+%.1f pts)", delta);
                } else if (delta <= -2.0) {
                    headline = String.format(Locale.US, "Needs Focus (%.1f pts)", delta);
                } else if (delta < -0.05) {
                    headline = String.format(Locale.US, "Slight Dip (%.1f pts)", delta);
                } else {
                    headline = "Steady (0.0 pts)";
                }
                subtitle = String.format(Locale.US, "Recent %d avg %.1f pts vs earlier %.1f pts • Active %s",
                        recentCount, recentAvg, earlierAvg, activeLabel);
            }

            return new PerformanceSummary(
                    n, avg, maxScore, sumCorrect, denom, displayTotalQs, acc, latestTs, headline, subtitle);
        }
    }

    /**
     * Secondary screen opened on tap of "View All Attempt History (N)".
     */
    public static final class AttemptHistoryFragment extends BaseFragment {
        private final String studentName;
        private final List<EveAdminModels.StudentAttemptItem> attemptItems;
        private UniversalRecyclerView listView;

        public AttemptHistoryFragment(String studentName, List<EveAdminModels.StudentAttemptItem> attemptItems) {
            this.studentName = !TextUtils.isEmpty(studentName) ? studentName : "Student";
            this.attemptItems = attemptItems != null ? attemptItems : Collections.emptyList();
        }

        @Override
        protected boolean useSimpleActionBar() {
            return true;
        }

        @Override
        protected boolean useFadeDrawableForActionBar() {
            return false;
        }

        @Nullable
        @Override
        protected RecyclerListView getListViewForSimpleGlass() {
            return listView;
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
        public View createView(Context context) {
            setHasOwnBackground(true);
            EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                    this,
                    context,
                    simpleActionBar,
                    getBaseSimpleGlass(),
                    glassEngine,
                    getResourceProvider(),
                    "Attempt History",
                    studentName + " • " + attemptItems.size() + " tests",
                    false,
                    (items, adapter) -> {
                        EveAdminUiChrome.addTopSpace(items);
                        if (attemptItems.isEmpty()) {
                            items.add(UItem.asShadow("No test attempts recorded."));
                            return;
                        }
                        for (int i = 0; i < attemptItems.size(); i++) {
                            EveAdminModels.StudentAttemptItem a = attemptItems.get(i);
                            String sub = String.format(Locale.US, "%d right • %d wrong • %s",
                                    a.correct, a.wrong, EveAdminUiChrome.formatDateTime(a.timestamp));
                            String scoreVal = String.format(Locale.US, "%.1f pts / %d Qs", a.score, a.total);
                            items.add(SettingsActivity.SettingCell.Factory.of(
                                    1000 + i,
                                    IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                                    R.drawable.msg_stats,
                                    EveAnimatedEmojiHelper.decode(a.examName, null),
                                    sub,
                                    scoreVal));
                        }
                    },
                    (item, view, position, x, y) -> {},
                    new ActionBar.ActionBarMenuOnItemClick() {
                        @Override
                        public void onItemClick(int id) {
                            if (id == -1) {
                                finishFragment();
                            }
                        }
                    },
                    null
            );
            listView = chrome.listView;
            fragmentView = chrome.rootView;
            return chrome.rootView;
        }
    }
}
