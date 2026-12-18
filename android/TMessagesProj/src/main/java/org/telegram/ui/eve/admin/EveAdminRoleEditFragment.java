package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.app.DatePickerDialog;
import android.content.Context;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.auth.EveAuthManager;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Full-screen Admin Role & Permissions Editor modeled on Telegram's ChatRightsEditActivity.
 * Features Snapshot Role Presets, Owner toggle, Access Expiry, 1-tap Suspend/Resume,
 * grouped permissions, risky-right extra warnings, and before-saving change diff dialog.
 */
public class EveAdminRoleEditFragment extends BaseFragment {

    private static final int MENU_SAVE = 1;
    private static final int MAX_ROLE_TITLE_CHARS = 40;

    private static final int ID_HEADER = 100;
    private static final int ID_EMAIL_INPUT = 201;
    private static final int ID_TITLE_INPUT = 202;
    private static final int ID_ACCESS_PREVIEW = 205;
    private static final int ID_PRESET_CONTENT = 210;
    private static final int ID_PRESET_COMMUNITY = 211;
    private static final int ID_PRESET_SUPPORT = 212;
    private static final int ID_PRESET_FULL = 213;
    private static final int ID_OWNER_TOGGLE = 220;
    private static final int ID_EXPIRY_PICKER = 221;
    private static final int BASE_RIGHT_ID = 1000;
    private static final int ID_SUSPEND_ADMIN = 9000;
    private static final int ID_REMOVE_ADMIN = 9001;

    private static final Set<String> RISKY_RIGHTS = new HashSet<>(Arrays.asList(
            EveAdminModels.RIGHT_MANAGE_ADMINS_RIGHTS,
            EveAdminModels.RIGHT_MANAGE_PREMIUM,
            EveAdminModels.RIGHT_MANAGE_CONFIG,
            EveAdminModels.RIGHT_EXPORT_DATA
    ));

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    @Nullable
    private final EveAdminModels.AdminMemberItem existing;
    @Nullable
    private final String prefilledEmail;
    @Nullable
    private final Runnable onSaved;

    private final Set<String> initialRights = new HashSet<>();
    private final Set<String> selectedRights = new HashSet<>();
    private final List<String> orderedRightKeys = new ArrayList<>();
    private boolean draftIsOwner;
    private final boolean initialIsOwner;
    private long draftExpiresAt;
    private final long initialExpiresAt;
    private String appliedPresetId = "";
    private UniversalRecyclerView listView;
    private LinearLayout emailRow;
    private EditTextBoldCursor emailInput;
    private LinearLayout titleRow;
    private EditTextBoldCursor titleInput;

    private boolean saving = false;
    private boolean destroyed = false;

    public EveAdminRoleEditFragment(
            @Nullable EveAdminModels.AdminMemberItem existing,
            @Nullable Runnable onSaved) {
        this(existing, null, onSaved);
    }

    public EveAdminRoleEditFragment(
            @Nullable String prefilledEmail,
            @Nullable Runnable onSaved) {
        this(null, prefilledEmail, onSaved);
    }

    private EveAdminRoleEditFragment(
            @Nullable EveAdminModels.AdminMemberItem existing,
            @Nullable String prefilledEmail,
            @Nullable Runnable onSaved) {
        this.existing = existing;
        this.prefilledEmail = prefilledEmail != null ? prefilledEmail.trim().toLowerCase(Locale.US) : null;
        this.onSaved = onSaved;
        this.initialIsOwner = existing != null && existing.isOwner;
        this.draftIsOwner = this.initialIsOwner;
        this.initialExpiresAt = existing != null ? existing.expiresAt : 0L;
        this.draftExpiresAt = this.initialExpiresAt;
        if (existing != null) {
            if (existing.isOwner) {
                for (String r : EveAdminModels.ALL_RIGHTS) {
                    selectedRights.add(r);
                    initialRights.add(r);
                }
            } else {
                selectedRights.addAll(existing.rights);
                initialRights.addAll(existing.rights);
            }
        }
        buildOrderedRightsGroups();
    }

    private boolean isCallerOwner() {
        try {
            return EveAdminConfig.isOwner(EveAuthManager.getInstance().getCachedProfile());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void buildOrderedRightsGroups() {
        orderedRightKeys.clear();
        for (String[] group : groupedRightKeys().values()) {
            orderedRightKeys.addAll(Arrays.asList(group));
        }
    }

    private static Map<String, String[]> groupedRightKeys() {
        LinkedHashMap<String, String[]> map = new LinkedHashMap<>();
        map.put("Content", new String[]{
                EveAdminModels.RIGHT_MANAGE_EXAMS,
                EveAdminModels.RIGHT_MANAGE_QUESTIONS,
                EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS,
                EveAdminModels.RIGHT_MANAGE_SYLLABUS,
                EveAdminModels.RIGHT_MANAGE_CONTENT
        });
        map.put("People", new String[]{
                EveAdminModels.RIGHT_MANAGE_USERS,
                EveAdminModels.RIGHT_MANAGE_ADMINS_RIGHTS
        });
        map.put("Money", new String[]{
                EveAdminModels.RIGHT_MANAGE_PREMIUM
        });
        map.put("Communication", new String[]{
                EveAdminModels.RIGHT_SEND_BROADCASTS,
                EveAdminModels.RIGHT_MODERATE_FEEDBACK
        });
        map.put("System", new String[]{
                EveAdminModels.RIGHT_MANAGE_CONFIG,
                EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS,
                EveAdminModels.RIGHT_EXPORT_DATA
        });
        return map;
    }

    @Override
    public boolean onFragmentCreate() {
        return EveAdminConfig.isAdminAvailable() && super.onFragmentCreate();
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

    private boolean isReadOnlyOwner() {
        return existing != null && existing.isOwner && !isCallerOwner();
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);
        Theme.ResourcesProvider rp = getResourceProvider();

        if (existing == null) {
            emailRow = makeLabeledFieldContainer(context, "Admin Google Email", rp);
            emailInput = makeField(context, "e.g. moderator@gmail.com",
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, 254, rp);
            if (!TextUtils.isEmpty(prefilledEmail)) {
                emailInput.setText(prefilledEmail);
            }
            emailRow.addView(emailInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        if (!isReadOnlyOwner()) {
            titleRow = makeLabeledFieldContainer(context, "Custom Role Title (max " + MAX_ROLE_TITLE_CHARS + " chars)", rp);
            titleInput = makeField(context, "e.g. Moderator",
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, MAX_ROLE_TITLE_CHARS, rp);
            titleInput.setText(existing != null ? existing.customTitle : "Moderator");
            titleRow.addView(titleInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        String screenTitle;
        String screenSub;
        if (isReadOnlyOwner()) {
            screenTitle = "Owner Permissions";
            screenSub = "Read-only owner";
        } else if (existing == null) {
            screenTitle = "Add Admin";
            screenSub = !TextUtils.isEmpty(prefilledEmail) ? prefilledEmail : "Assign role & permissions";
        } else {
            screenTitle = "Admin Rights";
            screenSub = existing.email;
        }

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                rp,
                screenTitle,
                screenSub,
                true,
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            handleBack();
                        } else if (id == MENU_SAVE) {
                            confirmAndSaveAdmin();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;

        if (simpleActionBar != null && !isReadOnlyOwner()) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            menu.addItem(MENU_SAVE, R.drawable.ic_ab_done, rp);
        }

        fragmentView = chrome.rootView;
        return chrome.rootView;
    }

    @Override
    public boolean canBeginSlide() {
        return !saving && super.canBeginSlide();
    }

    @Override
    public void onBeginSlide() {
        super.onBeginSlide();
        if (fragmentView != null) {
            AndroidUtilities.hideKeyboard(fragmentView);
        }
    }

    @Override
    public void prepareFragmentToSlide(boolean topFragment, boolean beginSlide) {
        super.prepareFragmentToSlide(topFragment, beginSlide);
        if (fragmentView != null) {
            int bg = androidx.core.graphics.ColorUtils.setAlphaComponent(
                    Theme.getColor(Theme.key_windowBackgroundGray, getResourceProvider()), 255);
            fragmentView.setBackgroundColor(bg);
            fragmentView.invalidate();
        }
        EveAdminUiChrome.safeInvalidateGlass(this, glassEngine);
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (isDirty()) {
            if (invoked) {
                handleBack();
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }

    private boolean isDirty() {
        if (isReadOnlyOwner() || saving) {
            return false;
        }
        if (draftIsOwner != initialIsOwner || draftExpiresAt != initialExpiresAt) {
            return true;
        }
        if (!selectedRights.equals(initialRights)) {
            return true;
        }
        String initialTitle = existing != null && existing.customTitle != null ? existing.customTitle.trim() : "Moderator";
        String currentTitle = titleInput != null && titleInput.getText() != null ? titleInput.getText().toString().trim() : initialTitle;
        if (!TextUtils.equals(initialTitle, currentTitle)) {
            return true;
        }
        if (existing == null && emailInput != null && emailInput.getText() != null) {
            String initialEmail = prefilledEmail != null ? prefilledEmail : "";
            String currentEmail = emailInput.getText().toString().trim().toLowerCase(Locale.US);
            return !TextUtils.equals(initialEmail, currentEmail);
        }
        return false;
    }

    private void handleBack() {
        if (saving) {
            return;
        }
        if (!isDirty()) {
            finishFragment();
            return;
        }
        EveAdminUiChrome.showDiscardChangesDialog(this, this::finishFragment);
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        super.onFragmentDestroy();
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (existing != null) {
            String displayName = !TextUtils.isEmpty(existing.name) ? existing.name : existing.customTitle;
            String hdrBadge;
            int hdrBadgeStyle;
            if (existing.isSuspended) {
                hdrBadge = "Suspended";
                hdrBadgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_RED;
            } else if (existing.isExpired) {
                hdrBadge = "Expired";
                hdrBadgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_NEUTRAL;
            } else if (draftIsOwner) {
                hdrBadge = "Owner";
                hdrBadgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_PURPLE;
            } else {
                hdrBadge = !TextUtils.isEmpty(existing.customTitle) ? existing.customTitle : "Admin";
                hdrBadgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_BLUE;
            }
            items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                    ID_HEADER,
                    existing,
                    new EveAdminUiChrome.AvatarRowCell.Payload(
                            existing.email,
                            displayName,
                            existing.email,
                            "",
                            "",
                            -1,
                            hdrBadge,
                            hdrBadgeStyle)));
            items.add(UItem.asShadow(existing.isSuspended
                    ? "This administrator is currently suspended and blocked on every server request."
                    : (existing.isExpired ? "This administrator's access window has expired." : null)));
        }

        if (isReadOnlyOwner()) {
            items.add(UItem.asShadow("Owner privileges can only be modified by an active Owner."));
        } else if (existing == null) {
            items.add(UItem.asHeader("Administrator Details"));
            items.add(UItem.asCustom(ID_EMAIL_INPUT, emailRow));
            items.add(UItem.asCustom(ID_TITLE_INPUT, titleRow));
            items.add(UItem.asShadow("Permissions start unchecked by default. Pick a preset or toggle individual rights."));
        } else {
            items.add(UItem.asHeader("Role Title"));
            items.add(UItem.asCustom(ID_TITLE_INPUT, titleRow));
            items.add(UItem.asShadow(null));
        }

        if (!isReadOnlyOwner()) {
            items.add(UItem.asHeader("Snapshot Role Presets"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_PRESET_CONTENT,
                    IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_folders,
                    "Content & Exam Manager",
                    "Exams, questions, generated tests, syllabus & content",
                    "content_exam_manager".equals(appliedPresetId) ? "Applied" : "Apply"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_PRESET_COMMUNITY,
                    IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.msg_send,
                    "Community Manager",
                    "Announcements, quizzes, moderation & content",
                    "community_manager".equals(appliedPresetId) ? "Applied" : "Apply"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_PRESET_SUPPORT,
                    IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                    R.drawable.msg_groups,
                    "Support / Moderator",
                    "Students directory, report moderation & analytics",
                    "support_moderator".equals(appliedPresetId) ? "Applied" : "Apply"));
            if (isCallerOwner()) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_PRESET_FULL,
                        IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                        R.drawable.msg_permissions,
                        "Full Admin (Owner Only)",
                        "All 13 administrative permissions",
                        "full_admin".equals(appliedPresetId) ? "Applied" : "Apply"));
            }
            items.add(UItem.asShadow("Presets snapshot permissions into the toggles below — customize freely afterwards."));

            items.add(UItem.asHeader("Access & Security"));
            if (isCallerOwner()) {
                items.add(UItem.asButtonCheck(
                        ID_OWNER_TOGGLE,
                        "Owner Role",
                        "Full immutable rights and admin management")
                        .setChecked(draftIsOwner));
            }
            if (!draftIsOwner) {
                String expiryLabel = draftExpiresAt > 0L
                        ? EveAdminUiChrome.formatDate(draftExpiresAt)
                        : "Never";
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_EXPIRY_PICKER,
                        IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                        R.drawable.msg_calendar2,
                        "Access Expiry",
                        draftExpiresAt > 0L
                                ? ("Auto-revokes on " + EveAdminUiChrome.formatDateTime(draftExpiresAt))
                                : "Permanent until revoked or suspended",
                        expiryLabel));
            }
            items.add(UItem.asShadow(null));
        }

        PermissionAccessSummary preview = buildPermissionAccessSummary(selectedRights);
        items.add(UItem.asHeader("Effective Access Matrix"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_ACCESS_PREVIEW,
                preview.sensitiveCount > 0 ? IconBackgroundColors.ORANGE.top : IconBackgroundColors.BLUE.top,
                preview.sensitiveCount > 0 ? IconBackgroundColors.ORANGE.bottom : IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_info,
                "Access Preview",
                preview.formatPreviewSubtitle(),
                "Inspect"));
        items.add(UItem.asShadow("Tap Access Preview to inspect allowed Control Center modules and restricted areas before saving."));

        int globalIndex = 0;
        for (Map.Entry<String, String[]> group : groupedRightKeys().entrySet()) {
            items.add(UItem.asHeader(group.getKey()));
            for (String right : group.getValue()) {
                boolean checked = isReadOnlyOwner() || draftIsOwner || selectedRights.contains(right);
                boolean enabled = !isReadOnlyOwner() && !draftIsOwner && !saving;
                String title = labelForRight(right);
                String desc = RISKY_RIGHTS.contains(right)
                        ? ("Sensitive permission \u2022 " + descriptionForRight(right))
                        : descriptionForRight(right);
                items.add(UItem.asButtonCheck(BASE_RIGHT_ID + globalIndex, title, desc)
                        .setChecked(checked)
                        .setEnabled(enabled));
                globalIndex++;
            }
            items.add(UItem.asShadow(null));
        }

        if (isReadOnlyOwner()) {
            items.add(UItem.asShadow("Owner privileges cannot be changed by non-owner admins."));
            return;
        }

        items.add(UItem.asShadow("Admins can only grant permissions they personally hold."));

        if (existing != null) {
            UItem suspBtn = UItem.asButton(
                    ID_SUSPEND_ADMIN,
                    existing.isSuspended ? R.drawable.msg_text_check : R.drawable.msg_block,
                    existing.isSuspended ? "Resume Admin Access" : "Suspend Admin Access");
            if (!existing.isSuspended) {
                suspBtn.red = true;
            }
            suspBtn.enabled = !saving;
            items.add(suspBtn);

            if (!existing.isOwner) {
                UItem removeBtn = UItem.asButton(ID_REMOVE_ADMIN, R.drawable.msg_delete, "Remove Admin");
                removeBtn.red = true;
                removeBtn.enabled = !saving;
                items.add(removeBtn);
            }
            items.add(UItem.asShadow(null));
        }
    }

    public static final class PermissionAccessSummary {
        public final int moduleCount;
        public final int sensitiveCount;
        public final List<String> allowedEntries;
        public final List<String> restrictedEntries;

        public PermissionAccessSummary(
                int moduleCount,
                int sensitiveCount,
                List<String> allowedEntries,
                List<String> restrictedEntries) {
            this.moduleCount = moduleCount;
            this.sensitiveCount = sensitiveCount;
            this.allowedEntries = allowedEntries != null ? allowedEntries : new ArrayList<>();
            this.restrictedEntries = restrictedEntries != null ? restrictedEntries : new ArrayList<>();
        }

        public String formatPreviewSubtitle() {
            return "Opens " + moduleCount + (moduleCount == 1 ? " module" : " modules")
                    + " \u2022 " + sensitiveCount + (sensitiveCount == 1 ? " sensitive right" : " sensitive rights");
        }
    }

    @NonNull
    public static PermissionAccessSummary buildPermissionAccessSummary(@Nullable Set<String> rights) {
        Set<String> safe = rights != null ? rights : new HashSet<>();
        int sensitive = 0;
        for (String r : RISKY_RIGHTS) {
            if (safe.contains(r)) sensitive++;
        }

        boolean rExams = safe.contains(EveAdminModels.RIGHT_MANAGE_EXAMS);
        boolean rQuestions = safe.contains(EveAdminModels.RIGHT_MANAGE_QUESTIONS);
        boolean rGenTests = safe.contains(EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS);
        boolean rSyllabus = safe.contains(EveAdminModels.RIGHT_MANAGE_SYLLABUS);
        boolean rBanners = safe.contains(EveAdminModels.RIGHT_MANAGE_CONTENT);
        boolean rUsers = safe.contains(EveAdminModels.RIGHT_MANAGE_USERS);
        boolean rAdmins = safe.contains(EveAdminModels.RIGHT_MANAGE_ADMINS_RIGHTS);
        boolean rPremium = safe.contains(EveAdminModels.RIGHT_MANAGE_PREMIUM);
        boolean rBroadcasts = safe.contains(EveAdminModels.RIGHT_SEND_BROADCASTS);
        boolean rModerate = safe.contains(EveAdminModels.RIGHT_MODERATE_FEEDBACK);
        boolean rConfig = safe.contains(EveAdminModels.RIGHT_MANAGE_CONFIG);
        boolean rAnalytics = safe.contains(EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS);
        boolean rExport = safe.contains(EveAdminModels.RIGHT_EXPORT_DATA);

        List<String> allowed = new ArrayList<>();
        List<String> restricted = new ArrayList<>();
        int modules = 0;

        if (rExams) {
            modules++;
            allowed.add("Exams (Full CRUD, Publish/Pause, Reorder, Delete)");
        } else if (rSyllabus || rQuestions || rGenTests) {
            modules++;
            List<String> sub = new ArrayList<>();
            if (rSyllabus) sub.add("Topics & Syllabus");
            if (rQuestions) sub.add("Questions & Freshness");
            if (rGenTests) sub.add("Mock Tests");
            allowed.add("Exams (View & " + TextUtils.join(", ", sub) + ")");
            restricted.add("Exams Create / Edit / Publish / Delete");
        } else {
            restricted.add("Exams Catalog");
        }

        if (rGenTests) {
            modules++;
            allowed.add("Pending Review Queue & Generation Retry");
        } else {
            restricted.add("Pending Review Queue & Job Retry");
        }

        if (rBanners) {
            modules++;
            allowed.add("Banners & Promotions");
        } else {
            restricted.add("Banners & Promotions");
        }

        if (rBroadcasts || rModerate) {
            modules++;
            if (rBroadcasts && rModerate) {
                allowed.add("Announcements & Student Quizzes");
            } else if (rBroadcasts) {
                allowed.add("Announcements");
            } else {
                allowed.add("Student Quizzes (via Announcements)");
                restricted.add("Announcement Composer, History & Channel Settings");
            }
        } else {
            restricted.add("Announcements & Quizzes");
        }

        if (rUsers) {
            modules++;
            allowed.add("Students Directory & Lock Reset");
        } else {
            restricted.add("Students Directory");
        }

        if (rAdmins) {
            modules++;
            allowed.add("Admin Roles & Permissions [Sensitive]");
        } else {
            restricted.add("Admin Roles & Permissions");
        }

        if (rPremium) {
            modules++;
            allowed.add("Premium, Payments, Subscribers & Order Cleanup [Sensitive]");
        } else {
            restricted.add("Premium & Payments");
        }

        if (rModerate) {
            modules++;
            allowed.add("Reported Questions & Student Feedback");
        } else {
            restricted.add("Reported Questions & Feedback");
        }

        if (rAnalytics) {
            modules += 2; // Analytics & Health + Audit Log
            allowed.add("Analytics, System Health, Deployment & Timeline");
            allowed.add("Audit Log");
        } else {
            restricted.add("Analytics, System Health & Incidents");
            if (!rConfig) {
                restricted.add("Audit Log");
            }
        }

        if (rConfig) {
            modules += 2; // Maintenance/App Config + Leaderboard Appearance
            allowed.add("Maintenance & App Config & Change History [Sensitive]");
            allowed.add("Leaderboard Appearance");
        } else {
            restricted.add("Maintenance, App Config & Leaderboard Appearance");
        }

        if (rExport) {
            allowed.add("CSV & JSON Data Exports [Sensitive]");
        } else {
            restricted.add("CSV & JSON Data Exports");
        }

        return new PermissionAccessSummary(modules, sensitive, allowed, restricted);
    }

    private void showAccessPreviewSheet() {
        Activity act = getParentActivity();
        if (act == null || destroyed) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        PermissionAccessSummary summary = buildPermissionAccessSummary(selectedRights);

        ScrollView scroll = new ScrollView(act);
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(14), dp(20), dp(18));
        scroll.addView(root, LayoutHelper.createScroll(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

        TextView titleTv = new TextView(act);
        titleTv.setText("Permission Matrix Preview");
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        root.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView subTv = new TextView(act);
        subTv.setText(summary.formatPreviewSubtitle());
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        subTv.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, rp));
        subTv.setPadding(0, dp(2), 0, dp(12));
        root.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView allowedHeader = new TextView(act);
        allowedHeader.setText("Allowed Modules & Actions (" + summary.allowedEntries.size() + ")");
        allowedHeader.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        allowedHeader.setTypeface(AndroidUtilities.bold());
        allowedHeader.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4, rp));
        allowedHeader.setPadding(0, dp(4), 0, dp(6));
        root.addView(allowedHeader, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (summary.allowedEntries.isEmpty()) {
            TextView emptyAllowed = new TextView(act);
            emptyAllowed.setText("\u2022 None — Control Center will show empty module list");
            emptyAllowed.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            emptyAllowed.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, rp));
            root.addView(emptyAllowed, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        } else {
            for (String item : summary.allowedEntries) {
                TextView rowTv = new TextView(act);
                rowTv.setText("\u2713 " + item);
                rowTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
                rowTv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
                rowTv.setPadding(0, dp(3), 0, dp(3));
                root.addView(rowTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            }
        }

        TextView deniedHeader = new TextView(act);
        deniedHeader.setText("Restricted (" + summary.restrictedEntries.size() + ")");
        deniedHeader.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        deniedHeader.setTypeface(AndroidUtilities.bold());
        deniedHeader.setTextColor(Theme.getColor(Theme.key_text_RedBold, rp));
        deniedHeader.setPadding(0, dp(12), 0, dp(6));
        root.addView(deniedHeader, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (summary.restrictedEntries.isEmpty()) {
            TextView noneDenied = new TextView(act);
            noneDenied.setText("\u2022 Full administrative access granted");
            noneDenied.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            noneDenied.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, rp));
            root.addView(noneDenied, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        } else {
            for (String item : summary.restrictedEntries) {
                TextView rowTv = new TextView(act);
                rowTv.setText("\u2715 " + item);
                rowTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
                rowTv.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, rp));
                rowTv.setPadding(0, dp(2), 0, dp(2));
                root.addView(rowTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            }
        }

        BottomSheet.Builder builder = new BottomSheet.Builder(act, false, rp);
        builder.setCustomView(scroll);
        showDialog(builder.create());
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null || saving) {
            return;
        }
        if (item.id == ID_ACCESS_PREVIEW) {
            showAccessPreviewSheet();
            return;
        }
        if (isReadOnlyOwner()) {
            return;
        }
        if (item.id == ID_PRESET_CONTENT) {
            applyPresetSnapshot("content_exam_manager", "Content & Exam Manager",
                    EveAdminModels.RIGHT_MANAGE_EXAMS, EveAdminModels.RIGHT_MANAGE_QUESTIONS,
                    EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS, EveAdminModels.RIGHT_MANAGE_SYLLABUS,
                    EveAdminModels.RIGHT_MANAGE_CONTENT);
            return;
        }
        if (item.id == ID_PRESET_COMMUNITY) {
            applyPresetSnapshot("community_manager", "Community Manager",
                    EveAdminModels.RIGHT_SEND_BROADCASTS, EveAdminModels.RIGHT_MODERATE_FEEDBACK,
                    EveAdminModels.RIGHT_MANAGE_CONTENT);
            return;
        }
        if (item.id == ID_PRESET_SUPPORT) {
            applyPresetSnapshot("support_moderator", "Support / Moderator",
                    EveAdminModels.RIGHT_MANAGE_USERS, EveAdminModels.RIGHT_MODERATE_FEEDBACK,
                    EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS);
            return;
        }
        if (item.id == ID_PRESET_FULL) {
            if (!isCallerOwner()) {
                BulletinFactory.of(this).createErrorBulletin("Only an Owner can assign Full Admin.").show();
                return;
            }
            applyPresetSnapshot("full_admin", "Full Admin", EveAdminModels.ALL_RIGHTS);
            return;
        }
        if (item.id == ID_OWNER_TOGGLE && isCallerOwner()) {
            if (!draftIsOwner) {
                confirmGrantOwnerRole();
            } else {
                draftIsOwner = false;
                updateList();
            }
            return;
        }
        if (item.id == ID_EXPIRY_PICKER && view != null) {
            showExpiryPickerMenu(view);
            return;
        }
        if (item.id == ID_SUSPEND_ADMIN && existing != null) {
            confirmToggleSuspendAdmin();
            return;
        }
        if (item.id == ID_REMOVE_ADMIN && existing != null) {
            confirmRemoveAdmin();
            return;
        }
        if (draftIsOwner) {
            return;
        }
        int idx = item.id - BASE_RIGHT_ID;
        if (idx >= 0 && idx < orderedRightKeys.size()) {
            final String right = orderedRightKeys.get(idx);
            appliedPresetId = "";
            if (selectedRights.contains(right)) {
                selectedRights.remove(right);
                updateList();
            } else if (RISKY_RIGHTS.contains(right)) {
                confirmEnableRiskyRight(right);
            } else {
                selectedRights.add(right);
                updateList();
            }
        }
    }

    private void applyPresetSnapshot(String presetId, String presetTitle, String... rights) {
        selectedRights.clear();
        if (rights != null) {
            for (String r : rights) {
                if (!TextUtils.isEmpty(r)) selectedRights.add(r);
            }
        }
        draftIsOwner = false;
        appliedPresetId = presetId != null ? presetId : "";
        if (titleInput != null) {
            titleInput.setText(presetTitle);
        }
        BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Preset applied: " + presetTitle).show();
        updateList();
    }

    private void confirmGrantOwnerRole() {
        Activity act = getParentActivity();
        if (act == null) {
            draftIsOwner = true;
            selectedRights.addAll(Arrays.asList(EveAdminModels.ALL_RIGHTS));
            draftExpiresAt = 0L;
            updateList();
            return;
        }
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Grant Owner Role?")
                .setMessage("Owners receive full immutable rights, never expire, and can manage all administrators.")
                .setPositiveButton("Make Owner", (d, w) -> {
                    draftIsOwner = true;
                    draftExpiresAt = 0L;
                    selectedRights.addAll(Arrays.asList(EveAdminModels.ALL_RIGHTS));
                    if (titleInput != null) titleInput.setText("Owner");
                    updateList();
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .create());
    }

    private void showExpiryPickerMenu(View anchor) {
        org.telegram.ui.Components.ItemOptions opts = org.telegram.ui.Components.ItemOptions.makeOptions(this, anchor);
        opts.add(R.drawable.msg_block, "Never Expires", () -> {
            draftExpiresAt = 0L;
            updateList();
        });
        opts.add(R.drawable.msg_recent, "7 Days from Now", () -> {
            draftExpiresAt = System.currentTimeMillis() + 7L * 86_400_000L;
            updateList();
        });
        opts.add(R.drawable.msg_calendar2, "30 Days from Now", () -> {
            draftExpiresAt = System.currentTimeMillis() + 30L * 86_400_000L;
            updateList();
        });
        opts.add(R.drawable.msg_calendar2, "Custom Date...", this::openCustomExpiryDatePicker);
        opts.show();
    }

    private void openCustomExpiryDatePicker() {
        Activity act = getParentActivity();
        if (act == null) return;
        Calendar cal = Calendar.getInstance();
        if (draftExpiresAt > System.currentTimeMillis()) {
            cal.setTimeInMillis(draftExpiresAt);
        } else {
            cal.add(Calendar.DAY_OF_MONTH, 7);
        }
        DatePickerDialog dlg = new DatePickerDialog(
                act,
                (picker, year, month, dayOfMonth) -> {
                    Calendar target = Calendar.getInstance();
                    target.set(year, month, dayOfMonth, 23, 59, 59);
                    long ts = target.getTimeInMillis();
                    if (ts <= System.currentTimeMillis()) {
                        BulletinFactory.of(EveAdminRoleEditFragment.this).createErrorBulletin("Select a future date.").show();
                        return;
                    }
                    draftExpiresAt = ts;
                    updateList();
                },
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH),
                cal.get(Calendar.DAY_OF_MONTH));
        dlg.getDatePicker().setMinDate(System.currentTimeMillis() + 3_600_000L);
        showDialog(dlg);
    }

    private void confirmToggleSuspendAdmin() {
        Activity act = getParentActivity();
        if (act == null || existing == null) return;
        final boolean targetSuspend = !existing.isSuspended;
        AlertDialog.Builder suspBuilder = new AlertDialog.Builder(act, getResourceProvider())
                .setTitle(targetSuspend ? "Suspend Admin?" : "Resume Admin?")
                .setMessage(targetSuspend
                        ? ("Immediately suspend " + existing.email + "? Every server request will fail until resumed.")
                        : ("Restore admin privileges for " + existing.email + "?"))
                .setPositiveButton(targetSuspend ? "Suspend" : "Resume", (d, w) -> {
                    saving = true;
                    updateList();
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override public void onSuccess(Void unused) {
                            if (destroyed) return;
                            saving = false;
                            repo.invalidateCache();
                            BulletinFactory.of(EveAdminRoleEditFragment.this).createSimpleBulletin(
                                    R.raw.contact_check, targetSuspend ? "Admin suspended" : "Admin resumed").show();
                            if (onSaved != null) onSaved.run();
                            finishFragment();
                        }

                        @Override public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            saving = false;
                            updateList();
                            BulletinFactory.of(EveAdminRoleEditFragment.this).createErrorBulletin(
                                    message != null ? message : "Suspend/resume failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.setAdminSuspended(token, existing.email, targetSuspend, "");
                        repo.postSuccess(cb, null);
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        if (targetSuspend) {
            suspBuilder.makeRed(AlertDialog.BUTTON_POSITIVE);
        }
        showDialog(suspBuilder.create());
    }

    private void confirmEnableRiskyRight(String right) {
        Activity act = getParentActivity();
        if (act == null) {
            selectedRights.add(right);
            updateList();
            return;
        }
        String label = labelForRight(right);
        String riskNote;
        if (EveAdminModels.RIGHT_MANAGE_ADMINS_RIGHTS.equals(right)) {
            riskNote = "This lets the admin add/remove other admins and change their permissions.";
        } else if (EveAdminModels.RIGHT_MANAGE_PREMIUM.equals(right)) {
            riskNote = "This lets the admin alter pricing, UPI VPA, and grant/revoke Premium.";
        } else if (EveAdminModels.RIGHT_MANAGE_CONFIG.equals(right)) {
            riskNote = "This lets the admin toggle Maintenance Mode and minimum supported version.";
        } else {
            riskNote = "This lets the admin export full exam & question backups.";
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Enable High-Risk Permission?")
                .setMessage(label + "\n\n" + riskNote)
                .setPositiveButton("Enable Permission", (d, w) -> {
                    selectedRights.add(right);
                    updateList();
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE);
        showDialog(builder.create());
    }

    private void confirmAndSaveAdmin() {
        if (saving || destroyed || isReadOnlyOwner()) {
            return;
        }
        final String email = existing != null
                ? existing.email
                : (emailInput != null && emailInput.getText() != null ? emailInput.getText().toString().trim().toLowerCase(Locale.US) : "");
        if (TextUtils.isEmpty(email) || !email.contains("@") || !email.contains(".")) {
            BulletinFactory.of(this).createErrorBulletin("Enter a valid Google email address.").show();
            return;
        }
        String customTitle = titleInput != null && titleInput.getText() != null
                ? titleInput.getText().toString().trim()
                : "";
        if (customTitle.length() < 2 || customTitle.length() > MAX_ROLE_TITLE_CHARS) {
            BulletinFactory.of(this).createErrorBulletin("Role title must be 2 to " + MAX_ROLE_TITLE_CHARS + " characters.").show();
            return;
        }

        final ArrayList<String> added = new ArrayList<>();
        final ArrayList<String> removed = new ArrayList<>();
        final ArrayList<String> rightsToSave = new ArrayList<>();
        for (String r : EveAdminModels.ALL_RIGHTS) {
            boolean nowHas = selectedRights.contains(r);
            boolean had = initialRights.contains(r);
            if (nowHas) rightsToSave.add(r);
            if (nowHas && !had) added.add(labelForRight(r));
            if (!nowHas && had) removed.add(labelForRight(r));
        }

        StringBuilder summary = new StringBuilder();
        summary.append(existing == null ? "Adding Admin: " : "Updating Admin: ").append(email).append("\n");
        summary.append("Role Title: ").append(customTitle).append("\n");
        if (existing == null) {
            summary.append("\nSelected Rights (").append(rightsToSave.size()).append("):\n");
            if (added.isEmpty()) {
                summary.append("• None (read/dashboard only)");
            } else {
                for (String a : added) summary.append("• + ").append(a).append("\n");
            }
        } else {
            if (!added.isEmpty()) {
                summary.append("\nRights Added:\n");
                for (String a : added) summary.append("• + ").append(a).append("\n");
            }
            if (!removed.isEmpty()) {
                summary.append("\nRights Removed:\n");
                for (String r : removed) summary.append("• - ").append(r).append("\n");
            }
            if (added.isEmpty() && removed.isEmpty()) {
                summary.append("\nNo permission toggles changed (title update only).");
            }
        }

        Activity act = getParentActivity();
        if (act == null) {
            executeSaveAdmin(email, rightsToSave, customTitle);
            return;
        }
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle(existing == null ? "Confirm New Admin" : "Confirm Permission Changes")
                .setMessage(summary.toString().trim())
                .setPositiveButton(existing == null ? "Add Admin" : "Save Changes", (d, w) ->
                        executeSaveAdmin(email, rightsToSave, customTitle))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void executeSaveAdmin(String email, ArrayList<String> rightsToSave, String finalTitle) {
        saving = true;
        updateList();
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                saving = false;
                repo.invalidateCache();
                BulletinFactory.of(EveAdminRoleEditFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, existing == null ? "Admin added." : "Admin rights saved.").show();
                if (onSaved != null) {
                    onSaved.run();
                }
                finishFragment();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                saving = false;
                updateList();
                String err = !TextUtils.isEmpty(message) ? message : "Unable to save admin rights.";
                if (getParentActivity() != null) {
                    showDialog(new AlertDialog.Builder(getParentActivity(), getResourceProvider())
                            .setTitle("Admin Update Rejected")
                            .setMessage(err)
                            .setPositiveButton(LocaleController.getString(R.string.Close), null)
                            .create());
                } else {
                    BulletinFactory.of(EveAdminRoleEditFragment.this).createErrorBulletin(err).show();
                }
            }
        };
        final Boolean finalIsOwner = isCallerOwner() ? Boolean.valueOf(draftIsOwner) : null;
        final long finalExpires = draftIsOwner ? 0L : draftExpiresAt;
        final String finalPresetId = appliedPresetId;
        repo.runWithAdminToken(cb, token -> {
            if (existing == null) {
                repo.addAdmin(token, email, rightsToSave, finalTitle,
                        finalIsOwner != null && finalIsOwner.booleanValue(), finalExpires, finalPresetId);
            } else {
                repo.updateAdminRights(token, email, rightsToSave, finalTitle,
                        finalIsOwner, Long.valueOf(finalExpires), finalPresetId);
            }
            repo.postSuccess(cb, null);
        });
    }

    private void confirmRemoveAdmin() {
        Activity act = getParentActivity();
        if (act == null || existing == null || existing.isOwner) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Remove Admin?")
                .setMessage("Remove all admin permissions from " + existing.email + "? They will revert to standard student access.")
                .setPositiveButton("Remove", (d, w) -> executeRemoveAdmin())
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE);
        showDialog(builder.create());
    }

    private void executeRemoveAdmin() {
        if (saving || destroyed || existing == null) return;
        saving = true;
        updateList();
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                saving = false;
                repo.invalidateCache();
                BulletinFactory.of(EveAdminRoleEditFragment.this)
                        .createSimpleBulletin(R.raw.ic_delete, "Admin removed.").show();
                if (onSaved != null) {
                    onSaved.run();
                }
                finishFragment();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                saving = false;
                updateList();
                String err = !TextUtils.isEmpty(message) ? message : "Remove failed.";
                if (getParentActivity() != null) {
                    showDialog(new AlertDialog.Builder(getParentActivity(), getResourceProvider())
                            .setTitle("Cannot Remove Admin")
                            .setMessage(err)
                            .setPositiveButton(LocaleController.getString(R.string.Close), null)
                            .create());
                } else {
                    BulletinFactory.of(EveAdminRoleEditFragment.this).createErrorBulletin(err).show();
                }
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.removeAdmin(token, existing.email);
            repo.postSuccess(cb, null);
        });
    }

    private static LinearLayout makeLabeledFieldContainer(Context context, String label, Theme.ResourcesProvider rp) {
        LinearLayout ll = new LinearLayout(context);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setPadding(dp(20), dp(10), dp(20), dp(10));
        TextView tv = new TextView(context);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
        ll.addView(tv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));
        return ll;
    }

    private static EditTextBoldCursor makeField(Context context, String hint, int inputType, int maxLen, Theme.ResourcesProvider rp) {
        EditTextBoldCursor et = new EditTextBoldCursor(context);
        et.setHint(hint);
        et.setInputType(inputType);
        et.setSingleLine(true);
        et.setFilters(new InputFilter[]{new InputFilter.LengthFilter(maxLen)});
        et.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        et.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        et.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        et.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        et.setBackground(null);
        return et;
    }

    public static String labelForRight(String right) {
        if (right == null) return "Permission";
        switch (right) {
            case EveAdminModels.RIGHT_MANAGE_EXAMS: return "Manage Exams";
            case EveAdminModels.RIGHT_MANAGE_QUESTIONS: return "Manage Question Bank";
            case EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS: return "Manage Mock Tests";
            case EveAdminModels.RIGHT_MANAGE_SYLLABUS: return "Manage Syllabus PDFs";
            case EveAdminModels.RIGHT_MANAGE_USERS: return "Manage Students";
            case EveAdminModels.RIGHT_MANAGE_ADMINS_RIGHTS: return "Manage Admin Team";
            case EveAdminModels.RIGHT_MANAGE_PREMIUM: return "Manage Premium & Orders";
            case EveAdminModels.RIGHT_SEND_BROADCASTS: return "Send Broadcasts";
            case EveAdminModels.RIGHT_MODERATE_FEEDBACK: return "Moderate Reports & Polls";
            case EveAdminModels.RIGHT_MANAGE_CONFIG: return "App Config & Maintenance";
            case EveAdminModels.RIGHT_MANAGE_CONTENT: return "Manage Home & Legal Copy";
            case EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS: return "View Analytics & Logs";
            case EveAdminModels.RIGHT_EXPORT_DATA: return "Export Exam Data";
            default: return EveAdminUiChrome.formatActionTitle(right);
        }
    }

    public static String descriptionForRight(String right) {
        if (right == null) return "";
        switch (right) {
            case EveAdminModels.RIGHT_MANAGE_EXAMS: return "Create, edit, publish, pause and delete exams";
            case EveAdminModels.RIGHT_MANAGE_QUESTIONS: return "Add, edit, bulk import and AI-format questions";
            case EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS: return "Generate, schedule, publish and delete mock tests";
            case EveAdminModels.RIGHT_MANAGE_SYLLABUS: return "Attach, reassign and remove exam syllabi";
            case EveAdminModels.RIGHT_MANAGE_USERS: return "Inspect student profiles, attempts, lock resets and suspensions";
            case EveAdminModels.RIGHT_MANAGE_ADMINS_RIGHTS: return "Add administrators and edit delegated rights";
            case EveAdminModels.RIGHT_MANAGE_PREMIUM: return "Configure pricing, UPI QR and grant/extend/revoke memberships";
            case EveAdminModels.RIGHT_SEND_BROADCASTS: return "Deliver student broadcasts and push announcements";
            case EveAdminModels.RIGHT_MODERATE_FEEDBACK: return "Manage student polls, flagged questions and feedback";
            case EveAdminModels.RIGHT_MANAGE_CONFIG: return "Toggle maintenance mode, app updates and AI config";
            case EveAdminModels.RIGHT_MANAGE_CONTENT: return "Edit home banners and About / legal pages";
            case EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS: return "Inspect exam analytics, crashes, health and audit logs";
            case EveAdminModels.RIGHT_EXPORT_DATA: return "Export exam and question JSON backups";
            default: return "";
        }
    }
}
