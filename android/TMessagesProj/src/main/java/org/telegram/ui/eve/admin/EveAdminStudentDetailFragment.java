package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextDetailCell;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Full-screen Student Profile & Account Management screen for EVE Admin Control Center.
 * State-based Grant/Extend/Revoke Premium, Suspend with reason, Reset Attempt Lock (All or specific exam),
 * clear-unit Performance summary, inline Attempt History, and Admin Actions log.
 */
public class EveAdminStudentDetailFragment extends BaseFragment {

    private static final int ID_INFO_EMAIL = 101;
    private static final int ID_INFO_USERNAME = 103;
    private static final int ID_INFO_PHONE = 104;
    private static final int ID_INFO_CATEGORY = 105;
    private static final int ID_INFO_BIO = 106;
    private static final int ID_INFO_LAST_ACTIVE = 107;
    private static final int ID_INFO_JOINED = 108;
    private static final int ID_INFO_PREMIUM = 109;

    private static final int ID_ACT_TOGGLE_DISABLE = 201;
    private static final int ID_ACT_GRANT_PREMIUM = 202;
    private static final int ID_ACT_EXTEND_PREMIUM = 203;
    private static final int ID_ACT_REVOKE_PREMIUM = 204;
    private static final int ID_ACT_RESET_ATTEMPT_LOCK = 205;

    private static final int ID_PERF_RETRY = 301;
    private static final int ID_PERF_TOTAL = 302;
    private static final int ID_PERF_SCORE = 303;
    private static final int ID_PERF_ACCURACY = 304;
    private static final int ID_PERF_PROGRESS = 305;
    private static final int ID_VIEW_FULL_ATTEMPTS = 306;
    private static final int BASE_INLINE_ATTEMPT_ID = 400;
    private static final int BASE_ADMIN_ACTION_ID = 500;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final Runnable onStudentMutated;
    private EveAdminModels.AdminStudentItem student;
    private EveAdminModels.AdminProfile adminProfile;

    private UniversalRecyclerView listView;
    private StudentHeaderView headerView;
    private final List<EveAdminModels.StudentAttemptItem> attempts = new ArrayList<>();
    private final List<EveAdminModels.AuditLogEntry> adminActions = new ArrayList<>();
    private boolean loadingAttempts = true;
    private String attemptsError = "";
    private boolean destroyed = false;
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::loadStudentData);

    public EveAdminStudentDetailFragment(EveAdminModels.AdminStudentItem student, Runnable onStudentMutated) {
        this.student = student;
        this.onStudentMutated = onStudentMutated;
    }

    @Override
    public boolean onFragmentCreate() {
        if (!EveAdminConfig.isAdminAvailable() || student == null) {
            return false;
        }
        EveAdminModels.DashboardSnapshot cached = repo.getCachedSnapshot();
        if (cached != null) {
            adminProfile = cached.adminProfile;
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
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);

        headerView = new StudentHeaderView(context, getResourceProvider());
        headerView.bind(student);

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Student Profile",
                null,
                true,
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        }
                    }
                },
                () -> {
                    if (headerView != null) {
                        headerView.updateColors();
                    }
                }
        );
        listView = chrome.listView;

        fragmentView = chrome.rootView;
        if (adminProfile == null) {
            repo.loadDashboardAsync(new EveAdminRepository.ResultCallback<EveAdminModels.DashboardSnapshot>() {
                @Override
                public void onSuccess(EveAdminModels.DashboardSnapshot data) {
                    if (!destroyed && data != null) {
                        adminProfile = data.adminProfile;
                        updateList();
                    }
                }

                @Override
                public void onError(String message, int httpStatus) {
                    EveErrorReporter.reportAsyncFailure("EveAdminStudentDetailFragment", "loadDashboardPermissions", message, httpStatus);
                }
            });
        }
        loadStudentData();
        return chrome.rootView;
    }

    @Override
    public void onResume() {
        super.onResume();
        autoSync.onResume();
    }

    @Override
    public void onPause() {
        autoSync.onPause();
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        autoSync.destroy();
        super.onFragmentDestroy();
    }

    private static final class StudentDetailBundle {
        final EveAdminModels.AdminStudentItem refreshedStudent;
        final List<EveAdminModels.StudentAttemptItem> attempts;
        final List<EveAdminModels.AuditLogEntry> adminActions;

        StudentDetailBundle(
                EveAdminModels.AdminStudentItem refreshedStudent,
                List<EveAdminModels.StudentAttemptItem> attempts,
                List<EveAdminModels.AuditLogEntry> adminActions) {
            this.refreshedStudent = refreshedStudent;
            this.attempts = attempts;
            this.adminActions = adminActions;
        }
    }

    private void loadStudentData() {
        if (destroyed || student == null) {
            return;
        }
        loadingAttempts = attempts.isEmpty();
        attemptsError = "";
        if (loadingAttempts) {
            updateList();
        }
        EveAdminRepository.ResultCallback<StudentDetailBundle> cb =
                new EveAdminRepository.ResultCallback<StudentDetailBundle>() {
                    @Override
                    public void onSuccess(StudentDetailBundle bundle) {
                        if (destroyed || bundle == null) return;
                        loadingAttempts = false;
                        attemptsError = "";
                        autoSync.markSynced();
                        if (bundle.refreshedStudent != null) {
                            student = bundle.refreshedStudent;
                        }
                        attempts.clear();
                        if (bundle.attempts != null) attempts.addAll(bundle.attempts);
                        adminActions.clear();
                        if (bundle.adminActions != null) adminActions.addAll(bundle.adminActions);
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loadingAttempts = false;
                        autoSync.markSynced();
                        attemptsError = message != null ? message : "Unable to load student profile data.";
                        EveErrorReporter.reportAsyncFailure("EveAdminStudentDetailFragment", "loadStudentData", attemptsError, httpStatus);
                        BulletinFactory.of(EveAdminStudentDetailFragment.this).createErrorBulletin(attemptsError).show();
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.AdminStudentItem freshStudent = null;
            try {
                freshStudent = repo.fetchStudentById(token, student.id, student.displayName);
            } catch (Throwable ignored) {
            }
            List<EveAdminModels.StudentAttemptItem> attemptList = repo.fetchStudentAttempts(token, student.id);
            List<EveAdminModels.AuditLogEntry> auditList = Collections.emptyList();
            try {
                auditList = repo.fetchStudentAuditActions(token, student.id);
            } catch (Throwable ignored) {
            }
            repo.postSuccess(cb, new StudentDetailBundle(freshStudent, attemptList, auditList));
        });
    }

    private void updateList() {
        if (headerView != null && student != null) {
            headerView.bind(student);
        }
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private String formatPremiumStatusValue() {
        if (student.isPremium) {
            if (student.premiumIsLifetime) {
                return (!TextUtils.isEmpty(student.premiumPlanName) ? student.premiumPlanName : "EVE Premium") + " (Lifetime)";
            }
            if (student.premiumExpiresAt > 0L) {
                long daysLeft = Math.max(1L, (student.premiumExpiresAt - System.currentTimeMillis() + 86399_999L) / 86400_000L);
                return "Active • Expires " + EveAdminUiChrome.formatDate(student.premiumExpiresAt)
                        + " (" + daysLeft + (daysLeft == 1 ? " day left)" : " days left)");
            }
            return "Active";
        }
        if ("REVOKED".equalsIgnoreCase(student.premiumStatus)) {
            return "Revoked";
        }
        if ("EXPIRED".equalsIgnoreCase(student.premiumStatus) && student.premiumExpiresAt > 0L) {
            return "Expired (" + EveAdminUiChrome.formatDate(student.premiumExpiresAt) + ")";
        }
        return "Free / Not Subscribed";
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        items.add(UItem.asCustom(headerView));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Account Information"));
        items.add(TextDetailCell.Factory.of(ID_INFO_EMAIL,
                !student.email.isEmpty() ? student.email : "Not set",
                "Email (tap to copy)"));
        items.add(TextDetailCell.Factory.of(ID_INFO_USERNAME,
                !student.username.isEmpty() ? "@" + student.username : "Not set",
                student.username.isEmpty() ? "Telegram @username" : "Telegram @username (tap to copy)"));
        items.add(TextDetailCell.Factory.of(ID_INFO_PHONE,
                !student.phone.isEmpty() ? student.phone : "Not linked",
                !student.phone.isEmpty() ? "Mobile Number (tap to copy)" : "Mobile Number"));
        items.add(TextDetailCell.Factory.of(ID_INFO_CATEGORY,
                student.category,
                "Exam Category"));
        items.add(TextDetailCell.Factory.of(ID_INFO_PREMIUM,
                formatPremiumStatusValue(),
                "Premium Membership"));
        items.add(TextDetailCell.Factory.of(ID_INFO_BIO,
                !student.bio.isEmpty() ? student.bio : "Not set",
                "Bio"));
        items.add(TextDetailCell.Factory.of(ID_INFO_LAST_ACTIVE,
                EveAdminUiChrome.formatDateTime(student.lastActive),
                "Last Active"));
        if (student.createdAt > 0) {
            items.add(TextDetailCell.Factory.of(ID_INFO_JOINED,
                    EveAdminUiChrome.formatDate(student.createdAt),
                    "Joined Date"));
        }
        items.add(UItem.asShadow(null));

        boolean canManageUsers = adminProfile == null || EveAdminConfig.hasRight(adminProfile, EveAdminModels.RIGHT_MANAGE_USERS);
        boolean canManagePremium = adminProfile == null || EveAdminConfig.hasRight(adminProfile, EveAdminModels.RIGHT_MANAGE_PREMIUM);
        if (canManageUsers || canManagePremium) {
            items.add(UItem.asHeader("Account Actions"));
            if (canManageUsers) {
                IconBackgroundColors toggleBg = student.disabled ? IconBackgroundColors.GREEN : IconBackgroundColors.RED;
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_ACT_TOGGLE_DISABLE,
                        toggleBg.top, toggleBg.bottom,
                        student.disabled ? R.drawable.settings_account : R.drawable.msg_block,
                        student.disabled ? "Enable Account" : "Suspend Account",
                        student.disabled ? "Restore student login and test access" : "Block login and test access (asks reason)",
                        null));
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_ACT_RESET_ATTEMPT_LOCK,
                        IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                        R.drawable.msg_retry,
                        "Reset Attempt Lock",
                        "Unlock 3-attempt limit for all or one exam",
                        null));
            }
            if (canManagePremium) {
                if (!student.isPremium) {
                    items.add(SettingsActivity.SettingCell.Factory.of(
                            ID_ACT_GRANT_PREMIUM,
                            0xFFB659FF, 0xFF617CFF,
                            R.drawable.msg_gift_premium,
                            "Grant EVE Premium",
                            "Choose duration (days or Lifetime)",
                            "Grant"));
                } else {
                    if (!student.premiumIsLifetime) {
                        items.add(SettingsActivity.SettingCell.Factory.of(
                                ID_ACT_EXTEND_PREMIUM,
                                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                                R.drawable.msg_add,
                                "Extend Premium (+30 or Custom)",
                                "Add days to current expiry (" + formatPremiumStatusValue() + ")",
                                "Extend"));
                    }
                    items.add(SettingsActivity.SettingCell.Factory.of(
                            ID_ACT_REVOKE_PREMIUM,
                            IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                            R.drawable.msg_delete,
                            "Revoke EVE Premium",
                            "Remove active premium membership",
                            "Revoke"));
                }
            }
            items.add(UItem.asShadow(null));
        }

        items.add(UItem.asHeader("Performance & Progress"));
        if (!attemptsError.isEmpty() && attempts.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_PERF_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Performance",
                    attemptsError,
                    "Retry"));
        } else if (loadingAttempts) {
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
        } else if (attempts.isEmpty()) {
            items.add(UItem.asShadow("No test attempts recorded yet for this student."));
        } else {
            PerformanceSummary summary = PerformanceSummary.compute(attempts, student.lastActive);
            String lastTestPart = summary.latestTestTimestampMs > 0
                    ? " • Last test " + EveAdminUiChrome.formatDate(summary.latestTestTimestampMs)
                    : "";
            items.add(TextDetailCell.Factory.of(
                    ID_PERF_TOTAL,
                    summary.totalTests + (summary.totalTests == 1 ? " Test" : " Tests"),
                    "Total Tests Taken" + lastTestPart));
            items.add(TextDetailCell.Factory.of(
                    ID_PERF_SCORE,
                    String.format(Locale.US, "%.1f pts Avg  •  %.1f pts Best", summary.averageScore, summary.bestScore),
                    "Overall Average & Best Score (marks)"));
            items.add(TextDetailCell.Factory.of(
                    ID_PERF_ACCURACY,
                    String.format(Locale.US, "%.1f%% (%d / %d answered • %d total Qs)",
                            summary.accuracyPercent, summary.totalCorrect, summary.totalAttemptedQuestions, summary.totalQuestions),
                    "Accuracy across answered questions (skipped questions excluded)"));
            items.add(TextDetailCell.Factory.of(
                    ID_PERF_PROGRESS,
                    summary.progressHeadline,
                    summary.progressSubtitle));
            items.add(UItem.asShadow(null));

            items.add(UItem.asHeader("Attempt History (" + attempts.size() + ")"));
            int inlineLimit = Math.min(8, attempts.size());
            for (int i = 0; i < inlineLimit; i++) {
                EveAdminModels.StudentAttemptItem a = attempts.get(i);
                String sub = String.format(Locale.US, "%d right, %d wrong • %s",
                        a.correct, a.wrong, EveAdminUiChrome.formatDateTime(a.timestamp));
                String scoreVal = String.format(Locale.US, "%.1f pts / %d Qs", a.score, a.total);
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_INLINE_ATTEMPT_ID + i,
                        IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                        R.drawable.msg_stats,
                        EveAnimatedEmojiHelper.decode(a.examName, null),
                        sub,
                        scoreVal));
            }
            if (attempts.size() > inlineLimit) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_VIEW_FULL_ATTEMPTS,
                        IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                        R.drawable.msg_log,
                        "View All Attempt History (" + attempts.size() + ")",
                        "Inspect every attempt score, accuracy & timestamp",
                        String.valueOf(attempts.size())));
            }
            items.add(UItem.asShadow(null));
        }

        items.add(UItem.asHeader("Admin Actions on This Student"));
        if (adminActions.isEmpty()) {
            items.add(UItem.asShadow("No recorded admin actions on this student account yet."));
        } else {
            int maxActions = Math.min(10, adminActions.size());
            for (int i = 0; i < maxActions; i++) {
                EveAdminModels.AuditLogEntry entry = adminActions.get(i);
                String actor = !TextUtils.isEmpty(entry.adminEmail) ? entry.adminEmail : "Admin";
                String sub = (!TextUtils.isEmpty(entry.description) ? entry.description + "\n" : "")
                        + actor + " • " + EveAdminUiChrome.formatDateTime(entry.timestamp);
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_ADMIN_ACTION_ID + i,
                        IconBackgroundColors.GRAY.top, IconBackgroundColors.GRAY.bottom,
                        R.drawable.msg_log,
                        EveAdminUiChrome.formatActionTitle(entry.actionType),
                        sub,
                        null));
            }
            items.add(UItem.asShadow("Audit entries recorded by EVE Cloudflare Worker."));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        switch (item.id) {
            case ID_INFO_EMAIL:
                copyField("Email", student.email);
                break;
            case ID_INFO_USERNAME:
                if (!student.username.isEmpty()) {
                    copyField("Username", "@" + student.username);
                }
                break;
            case ID_INFO_PHONE:
                copyField("Phone", student.phone);
                break;
            case ID_ACT_TOGGLE_DISABLE:
                confirmToggleDisabled();
                break;
            case ID_ACT_GRANT_PREMIUM:
                showGrantDaysPicker();
                break;
            case ID_ACT_EXTEND_PREMIUM:
                showExtendChoiceDialog();
                break;
            case ID_ACT_REVOKE_PREMIUM:
                confirmRevokePremium();
                break;
            case ID_ACT_RESET_ATTEMPT_LOCK:
                confirmResetAttemptLock();
                break;
            case ID_PERF_RETRY:
                loadStudentData();
                break;
            case ID_VIEW_FULL_ATTEMPTS:
                presentFragment(new AttemptHistoryFragment(student.displayName, new ArrayList<>(attempts)));
                break;
        }
    }

    private void copyField(String label, String value) {
        if (TextUtils.isEmpty(value)) {
            return;
        }
        AndroidUtilities.addToClipboard(value);
        BulletinFactory.of(this).createCopyBulletin(label + " copied").show();
    }

    private void showGrantDaysPicker() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        final CharSequence[] options = new CharSequence[]{"7 Days", "30 Days", "90 Days", "365 Days (1 Year)", "Custom Days...", "Lifetime Access"};
        final int[] icons = new int[]{
                R.drawable.msg_calendar2, R.drawable.msg_calendar2, R.drawable.msg_calendar2,
                R.drawable.msg_calendar2, R.drawable.msg_edit, R.drawable.settings_premium
        };
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Grant EVE Premium",
                options,
                icons,
                which -> {
                    if (which == 0) grantDays(7);
                    else if (which == 1) grantDays(30);
                    else if (which == 2) grantDays(90);
                    else if (which == 3) grantDays(365);
                    else if (which == 4) promptCustomDays("Grant Premium Days", 30, this::grantDays);
                    else if (which == 5) {
                        showDialog(new AlertDialog.Builder(activity, getResourceProvider())
                                .setTitle("Confirm Lifetime Grant")
                                .setMessage("Grant permanent Lifetime Premium to " + student.displayName + "?")
                                .setPositiveButton("Grant Lifetime", (d2, w2) -> runPremiumAction(
                                        "Granting Lifetime Premium...",
                                        token -> repo.grantPremium(token, student.id, "Admin Premium Access", 0, true),
                                        "Granted Lifetime Premium."))
                                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                                .create());
                    }
                });
    }

    private void grantDays(int days) {
        runPremiumAction(
                "Granting " + days + " days EVE Premium...",
                token -> repo.grantPremium(token, student.id, "Admin Premium Access", days, false),
                "Granted " + days + " days EVE Premium.");
    }

    private void showExtendChoiceDialog() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        final CharSequence[] options = new CharSequence[]{"Extend +30 Days", "Extend Custom Days..."};
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Extend Premium (" + formatPremiumStatusValue() + ")",
                options,
                new int[]{R.drawable.msg_add, R.drawable.msg_calendar2},
                which -> {
                    if (which == 0) {
                        promptExtendWithReason(30, false);
                    } else {
                        promptExtendWithReason(30, true);
                    }
                });
    }

    private void promptExtendWithReason(int defaultDays, boolean editableDays) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        final String requestId = UUID.randomUUID().toString();

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(24), dp(12), dp(24), dp(8));

        EditTextBoldCursor daysInput = null;
        if (editableDays) {
            daysInput = new EditTextBoldCursor(activity);
            daysInput.setInputType(InputType.TYPE_CLASS_NUMBER);
            daysInput.setHint("Days to add (1 - 3650)");
            daysInput.setText(String.valueOf(defaultDays));
            daysInput.setSelection(daysInput.getText().length());
            daysInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            daysInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
            daysInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
            layout.addView(daysInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));
        }

        EditTextBoldCursor reasonInput = new EditTextBoldCursor(activity);
        reasonInput.setHint("Optional reason (audit logged)");
        reasonInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        reasonInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        reasonInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        reasonInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        layout.addView(reasonInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final EditTextBoldCursor finalDaysInput = daysInput;
        AlertDialog extendDialog = new AlertDialog.Builder(activity, rp)
                .setTitle(editableDays ? "Extend Premium" : "Extend +30 Days")
                .setView(layout)
                .setPositiveButton("Extend", (d, w) -> {
                    int days = defaultDays;
                    if (finalDaysInput != null) {
                        days = 0;
                        try {
                            days = Integer.parseInt(finalDaysInput.getText().toString().trim());
                        } catch (Exception ignored) {
                        }
                    }
                    if (days < 1 || days > 3650) {
                        BulletinFactory.of(this).createErrorBulletin("Enter a valid day count (1 - 3650).").show();
                        return;
                    }
                    final int finalDays = days;
                    final String reason = reasonInput.getText() != null ? reasonInput.getText().toString().trim() : "";
                    runPremiumAction(
                            "Extending premium...",
                            token -> repo.extendPremium(token, student.id, finalDays, requestId, reason),
                            "Extended premium by " + finalDays + " days.");
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        extendDialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(reasonInput));
        showDialog(extendDialog);
    }

    private interface IntConsumer {
        void accept(int value);
    }

    private void promptCustomDays(String title, int initialDays, IntConsumer onAccept) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(24), dp(12), dp(24), dp(8));

        EditTextBoldCursor input = new EditTextBoldCursor(activity);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setText(String.valueOf(initialDays));
        input.setSelection(input.getText().length());
        input.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        input.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        layout.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog customDaysDialog = new AlertDialog.Builder(activity, rp)
                .setTitle(title)
                .setView(layout)
                .setPositiveButton("Continue", (d, w) -> {
                    int days = 0;
                    try {
                        days = Integer.parseInt(input.getText().toString().trim());
                    } catch (Exception ignored) {
                    }
                    if (days < 1 || days > 3650) {
                        BulletinFactory.of(this).createErrorBulletin("Enter valid duration (1 - 3650 days).").show();
                        return;
                    }
                    onAccept.accept(days);
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        customDaysDialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(input));
        showDialog(customDaysDialog);
    }

    private void confirmToggleDisabled() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        final boolean nextDisabled = !student.disabled;

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(24), dp(10), dp(24), dp(8));

        TextView msgView = new TextView(activity);
        msgView.setText(nextDisabled
                ? "Suspend " + student.displayName + "? They will be blocked from signing in and taking tests."
                : "Re-enable " + student.displayName + " and restore full access?");
        msgView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        msgView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        layout.addView(msgView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, nextDisabled ? 10 : 0));

        EditTextBoldCursor reasonInput = null;
        if (nextDisabled) {
            reasonInput = new EditTextBoldCursor(activity);
            reasonInput.setHint("Reason for suspension (audit logged)");
            reasonInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            reasonInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            reasonInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
            reasonInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
            layout.addView(reasonInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        final EditTextBoldCursor finalReasonInput = reasonInput;
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, rp)
                .setTitle(nextDisabled ? "Suspend Student Account?" : "Enable Student Account?")
                .setView(layout)
                .setPositiveButton(nextDisabled ? "Suspend" : "Enable", (d, w) -> {
                    final String reason = finalReasonInput != null && finalReasonInput.getText() != null
                            ? finalReasonInput.getText().toString().trim() : "";
                    EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
                        @Override
                        public void onSuccess(String msg) {
                            if (destroyed) return;
                            student = student.withDisabled(nextDisabled);
                            repo.invalidateCache();
                            loadStudentData();
                            BulletinFactory.of(EveAdminStudentDetailFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, msg).show();
                            if (onStudentMutated != null) {
                                onStudentMutated.run();
                            }
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            BulletinFactory.of(EveAdminStudentDetailFragment.this)
                                    .createErrorBulletin(message).show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.setStudentDisabled(token, student.id, nextDisabled, reason);
                        repo.postSuccess(cb, nextDisabled ? "Student account suspended." : "Student account enabled.");
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        if (nextDisabled) {
            builder.makeRed(AlertDialog.BUTTON_POSITIVE);
        }
        AlertDialog statusDialog = builder.create();
        if (finalReasonInput != null) {
            statusDialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(finalReasonInput));
        }
        showDialog(statusDialog);
    }

    private void confirmRevokePremium() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(24), dp(10), dp(24), dp(8));

        TextView msgView = new TextView(activity);
        msgView.setText("Remove active EVE Premium access for " + student.displayName + "?\nCurrent: " + formatPremiumStatusValue());
        msgView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        msgView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        layout.addView(msgView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        EditTextBoldCursor reasonInput = new EditTextBoldCursor(activity);
        reasonInput.setHint("Optional reason (audit logged)");
        reasonInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        reasonInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        reasonInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        reasonInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        layout.addView(reasonInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog revokeDialog = new AlertDialog.Builder(activity, rp)
                .setTitle("Revoke EVE Premium?")
                .setView(layout)
                .setPositiveButton("Revoke", (d, w) -> {
                    String reason = reasonInput.getText() != null ? reasonInput.getText().toString().trim() : "";
                    runPremiumAction(
                            "Revoking premium...",
                            token -> repo.revokePremium(token, student.id, reason),
                            "Premium access revoked.");
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .create();
        revokeDialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(reasonInput));
        showDialog(revokeDialog);
    }

    private void confirmResetAttemptLock() {
        Activity activity = getParentActivity();
        if (activity == null) return;

        LinkedHashMap<String, String> examMap = new LinkedHashMap<>();
        for (EveAdminModels.StudentAttemptItem a : attempts) {
            if (!TextUtils.isEmpty(a.examId) && !examMap.containsKey(a.examId)) {
                examMap.put(a.examId, !TextUtils.isEmpty(a.examName) ? a.examName : a.examId);
            }
        }
        EveAdminModels.DashboardSnapshot cachedSnap = repo.getCachedSnapshot();
        if (cachedSnap != null && cachedSnap.exams != null) {
            for (EveAdminModels.AdminExamItem ex : cachedSnap.exams) {
                if (ex != null && !TextUtils.isEmpty(ex.id) && !examMap.containsKey(ex.id)) {
                    examMap.put(ex.id, ex.examName);
                }
            }
        }

        final List<String> labels = new ArrayList<>();
        final List<String> examIds = new ArrayList<>();
        labels.add("All Exams (Clear every attempt lock)");
        examIds.add("");
        for (Map.Entry<String, String> e : examMap.entrySet()) {
            labels.add(EveAnimatedEmojiHelper.stripMarkupToPlainText(e.getValue()) + " (" + e.getKey() + ")");
            examIds.add(e.getKey());
        }

        int[] icons = EveAdminDialogUi.uniformIcons(labels.size(), R.drawable.msg_folders);
        icons[0] = R.drawable.msg_retry;
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Select Scope for Attempt Lock Reset",
                labels.toArray(new CharSequence[0]),
                icons,
                which -> {
                    final String selectedId = examIds.get(which);
                    final String scopeLabel = which == 0 ? "all exams" : labels.get(which);
                    showDialog(new AlertDialog.Builder(activity, getResourceProvider())
                            .setTitle("Confirm Reset Attempt Lock")
                            .setMessage("Clear attempt locks and active sessions for " + student.displayName
                                    + " (" + scopeLabel + ")? Completed test history stays preserved.")
                            .setPositiveButton("Reset Lock", (d2, w2) -> executeResetAttemptLock(selectedId, scopeLabel))
                            .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                            .makeRed(AlertDialog.BUTTON_POSITIVE)
                            .create());
                });
    }

    private void executeResetAttemptLock(String examId, String scopeLabel) {
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String msg) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminStudentDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, msg).show();
                loadStudentData();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminStudentDetailFragment.this)
                        .createErrorBulletin(message != null ? message : "Lock reset failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.resetStudentAttemptLock(token, student.id, examId);
            repo.postSuccess(cb, "Attempt locks reset for " + scopeLabel + ".");
        });
    }

    private void runPremiumAction(String progressMsg, EveAdminRepository.TokenWork work, String successMsg) {
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String msg) {
                if (destroyed) return;
                repo.invalidateCache();
                loadStudentData();
                BulletinFactory.of(EveAdminStudentDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, msg).show();
                if (onStudentMutated != null) {
                    onStudentMutated.run();
                }
            }

            @Override
            public void onError(String message, int httpStatus) {
                BulletinFactory.of(EveAdminStudentDetailFragment.this)
                        .createErrorBulletin(message).show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            work.run(token);
            repo.postSuccess(cb, successMsg);
        });
    }

    private static final class StudentHeaderView extends LinearLayout implements Theme.Colorable {

        private final Theme.ResourcesProvider resourcesProvider;
        private final AvatarDrawable avatarDrawable;
        private final BackupImageView avatarView;
        private final TextView nameView;
        private final TextView usernameView;
        private final TextView badgeView;
        private boolean isDisabled;

        StudentHeaderView(Context context, Theme.ResourcesProvider resourcesProvider) {
            super(context);
            this.resourcesProvider = resourcesProvider;
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER_HORIZONTAL);
            setPadding(dp(20), dp(18), dp(20), dp(18));

            avatarDrawable = new AvatarDrawable();
            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(dp(36));
            addView(avatarView, LayoutHelper.createLinear(72, 72, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 12));

            nameView = new TextView(context);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
            nameView.setTypeface(AndroidUtilities.bold());
            nameView.setGravity(Gravity.CENTER);
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            addView(nameView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            usernameView = new TextView(context);
            usernameView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            usernameView.setGravity(Gravity.CENTER);
            usernameView.setSingleLine(true);
            usernameView.setEllipsize(TextUtils.TruncateAt.END);
            addView(usernameView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 10));

            badgeView = new TextView(context);
            badgeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            badgeView.setTypeface(AndroidUtilities.bold());
            badgeView.setPadding(dp(12), dp(4), dp(12), dp(4));
            addView(badgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));

            updateColors();
        }

        void bind(EveAdminModels.AdminStudentItem student) {
            this.isDisabled = student.disabled;
            EveAdminUiChrome.bindStudentAvatar(avatarView, avatarDrawable, student, 72);
            nameView.setText(student.displayName);
            usernameView.setText(!student.username.isEmpty() ? "@" + student.username : (!student.email.isEmpty() ? student.email : "Student"));
            badgeView.setText(student.disabled ? "Suspended" : (student.isPremium ? "Premium Student" : "Active"));
            updateColors();
        }

        @Override
        public void updateColors() {
            nameView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider));
            usernameView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, resourcesProvider));
            if (isDisabled) {
                int red = Theme.getColor(Theme.key_text_RedRegular, resourcesProvider);
                badgeView.setTextColor(red);
                badgeView.setBackground(Theme.createRoundRectDrawable(dp(12), Theme.multAlpha(red, 0.14f)));
            } else {
                int activeColor = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, resourcesProvider);
                badgeView.setTextColor(activeColor);
                badgeView.setBackground(Theme.createRoundRectDrawable(dp(12), Theme.multAlpha(activeColor, 0.14f)));
            }
        }

        @Override
        public void addColorKeys(HashSet<Integer> colors) {
            colors.add(Theme.key_windowBackgroundWhiteBlackText);
            colors.add(Theme.key_windowBackgroundWhiteGrayText);
            colors.add(Theme.key_text_RedRegular);
            colors.add(Theme.key_windowBackgroundWhiteBlueText);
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
