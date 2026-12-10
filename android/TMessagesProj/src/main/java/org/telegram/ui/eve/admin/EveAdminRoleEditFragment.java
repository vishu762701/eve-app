package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.text.InputFilter;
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
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Full-screen Admin Role & Permissions Editor modeled on Telegram's ChatRightsEditActivity.
 * Features grouped permissions (Content, People, Money, Communication, System), multi-line descriptions,
 * risky-right extra warnings, before-saving change diff dialog, and immutable Owner protection.
 */
public class EveAdminRoleEditFragment extends BaseFragment {

    private static final int MENU_SAVE = 1;
    private static final int MAX_ROLE_TITLE_CHARS = 40;

    private static final int ID_HEADER = 100;
    private static final int ID_EMAIL_INPUT = 201;
    private static final int ID_TITLE_INPUT = 202;
    private static final int BASE_RIGHT_ID = 1000;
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
        return existing != null && existing.isOwner;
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
        if (glassEngine != null && !isFragmentFinishing()) {
            glassEngine.invalidate();
        }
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
                            existing.isOwner ? "Owner" : "Admin",
                            existing.isOwner ? EveAdminUiChrome.AvatarRowCell.BADGE_PURPLE : EveAdminUiChrome.AvatarRowCell.BADGE_BLUE)));
            items.add(UItem.asShadow(null));
        }

        if (isReadOnlyOwner()) {
            items.add(UItem.asShadow("Built-in owner, cannot be changed or removed."));
        } else if (existing == null) {
            items.add(UItem.asHeader("Administrator Details"));
            items.add(UItem.asCustom(ID_EMAIL_INPUT, emailRow));
            items.add(UItem.asCustom(ID_TITLE_INPUT, titleRow));
            items.add(UItem.asShadow("Permissions start unchecked by default. Enable only what this admin needs."));
        } else {
            items.add(UItem.asHeader("Role Title"));
            items.add(UItem.asCustom(ID_TITLE_INPUT, titleRow));
            items.add(UItem.asShadow(null));
        }

        int globalIndex = 0;
        for (Map.Entry<String, String[]> group : groupedRightKeys().entrySet()) {
            items.add(UItem.asHeader(group.getKey()));
            for (String right : group.getValue()) {
                boolean checked = isReadOnlyOwner() || selectedRights.contains(right);
                boolean enabled = !isReadOnlyOwner() && !saving;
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
            items.add(UItem.asShadow("Built-in owner, cannot be changed or removed."));
            return;
        }

        items.add(UItem.asShadow("Admins can only grant permissions they personally hold."));

        if (existing != null) {
            UItem removeBtn = UItem.asButton(ID_REMOVE_ADMIN, R.drawable.msg_delete, "Remove Admin");
            removeBtn.red = true;
            removeBtn.enabled = !saving;
            items.add(removeBtn);
            items.add(UItem.asShadow(null));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null || saving || isReadOnlyOwner()) {
            return;
        }
        if (item.id == ID_REMOVE_ADMIN && existing != null) {
            confirmRemoveAdmin();
            return;
        }
        int idx = item.id - BASE_RIGHT_ID;
        if (idx >= 0 && idx < orderedRightKeys.size()) {
            final String right = orderedRightKeys.get(idx);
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
        repo.runWithAdminToken(cb, token -> {
            if (existing == null) {
                repo.addAdmin(token, email, rightsToSave, finalTitle);
            } else {
                repo.updateAdminRights(token, email, rightsToSave, finalTitle);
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
