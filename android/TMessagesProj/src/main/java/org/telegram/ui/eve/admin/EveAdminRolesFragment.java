package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.text.InputType;
import android.text.TextUtils;
import android.view.View;
import android.widget.LinearLayout;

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
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Telegram Settings-style Admin Roles & Permissions directory.
 * Owner rows show Owner chip and open read-only inspection; Admin rows show Name, Email,
 * readable permission count ("All permissions" or "N of 13 permissions"), Last active, and Added by.
 */
public class EveAdminRolesFragment extends BaseFragment {

    private static final int MENU_SEARCH = 2;
    private static final int MENU_ADD = 1;

    private static final int ID_RETRY = 101;
    private static final int BASE_ADMIN_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private boolean loading = true;
    private boolean destroyed = false;
    private String errorText = "";
    private String searchQuery = "";
    private List<EveAdminModels.AdminMemberItem> admins = Collections.emptyList();
    private final List<EveAdminModels.AdminMemberItem> filteredAdmins = new ArrayList<>();
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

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

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (simpleActionBar != null && simpleActionBar.isSearchFieldVisible()) {
            if (invoked) simpleActionBar.closeSearchField();
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Admin Roles",
                "Loading...",
                true,
                true,
                this::fillItems,
                this::onClick,
                this::onLongClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == MENU_ADD) {
                            promptAddAdminEmail();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            EveAdminUiChrome.attachSearchItem(menu, MENU_SEARCH, "Search admin name, email or role", getResourceProvider(), q -> {
                searchQuery = q;
                applyFilter();
            });
            menu.addItem(MENU_ADD, R.drawable.msg_add, getResourceProvider());
        }

        fragmentView = chrome.rootView;
        initialRefreshGate.scheduleAfterCreate(this);
        return chrome.rootView;
    }

    @Override
    public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        initialRefreshGate.onTransitionAnimationEnd(isOpen, backward);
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
        initialRefreshGate.cancel();
        autoSync.destroy();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void reload() {
        loading = admins.isEmpty();
        errorText = "";
        if (loading) {
            updateList();
        }

        EveAdminRepository.ResultCallback<List<EveAdminModels.AdminMemberItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.AdminMemberItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.AdminMemberItem> data) {
                        if (destroyed) return;
                        loading = false;
                        errorText = "";
                        autoSync.markSynced();
                        admins = data != null ? data : Collections.emptyList();
                        applyFilter();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        autoSync.markSynced();
                        errorText = message != null ? message : "Unable to load admin roles.";
                        EveErrorReporter.reportAsyncFailure("EveAdminRolesFragment", "loadAdminRoles", errorText, httpStatus);
                        if (!admins.isEmpty()) {
                            BulletinFactory.of(EveAdminRolesFragment.this).createErrorBulletin(errorText).show();
                        }
                        applyFilter();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchAdmins(token)));
    }

    private void applyFilter() {
        filteredAdmins.clear();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        for (EveAdminModels.AdminMemberItem a : admins) {
            if (a == null) continue;
            if (q.isEmpty()
                    || a.email.toLowerCase(Locale.US).contains(q)
                    || a.name.toLowerCase(Locale.US).contains(q)
                    || a.customTitle.toLowerCase(Locale.US).contains(q)) {
                filteredAdmins.add(a);
            }
        }
        updateSubtitle();
        updateList();
    }

    private void updateSubtitle() {
        if (simpleActionBar == null) return;
        if (!errorText.isEmpty() && admins.isEmpty()) {
            simpleActionBar.setSubtitle("Unable to load");
        } else {
            simpleActionBar.setSubtitle(admins.size() + " team members");
        }
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            if (!loading && admins.isEmpty() && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Admin Roles", errorText, this::reload);
            } else if (!loading && errorText.isEmpty() && filteredAdmins.isEmpty()) {
                chrome.showEmptyState(
                        "No Admins Found",
                        searchQuery.trim().isEmpty()
                                ? "No delegated admins configured."
                                : "No admins matching \"" + searchQuery.trim() + "\".",
                        StickerEmptyView.STICKER_TYPE_SEARCH,
                        null,
                        null);
            } else {
                chrome.hideEmptyState();
            }
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Roles",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        if (loading && admins.isEmpty()) {
            for (int i = 0; i < 4; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (filteredAdmins.isEmpty()) {
            items.add(UItem.asHeader("Admin Team"));
            items.add(UItem.asShadow(searchQuery.trim().isEmpty()
                    ? "No delegated admins configured."
                    : "No admins matching \"" + searchQuery.trim() + "\"."));
            return;
        }

        List<Integer> ownerIndices = new ArrayList<>();
        List<Integer> adminIndices = new ArrayList<>();
        for (int i = 0; i < filteredAdmins.size(); i++) {
            if (filteredAdmins.get(i).isOwner) {
                ownerIndices.add(i);
            } else {
                adminIndices.add(i);
            }
        }

        if (!ownerIndices.isEmpty()) {
            items.add(UItem.asHeader("Owner"));
            for (int idx : ownerIndices) {
                items.add(buildAdminRow(idx, filteredAdmins.get(idx)));
            }
            items.add(UItem.asShadow("Built-in owner accounts hold full immutable rights."));
        }

        items.add(UItem.asHeader("Administrators"));
        if (adminIndices.isEmpty()) {
            items.add(UItem.asShadow("No delegated admins added yet. Tap + above to add one."));
            return;
        }
        for (int idx : adminIndices) {
            items.add(buildAdminRow(idx, filteredAdmins.get(idx)));
        }
        items.add(UItem.asShadow("Tap any administrator to edit their role title or permissions."));
    }

    private UItem buildAdminRow(int index, EveAdminModels.AdminMemberItem a) {
        int totalRights = EveAdminModels.ALL_RIGHTS.length;
        String permsText = (a.isOwner || a.rights.size() >= totalRights)
                ? "All permissions"
                : (a.rights.size() + " of " + totalRights + " permissions");

        String titleName = !TextUtils.isEmpty(a.name) ? a.name : a.email;
        String lastActivePart = a.lastActive > 0L
                ? ("Active " + EveAdminUiChrome.formatDate(a.lastActive))
                : "Last active N/A";
        StringBuilder sub = new StringBuilder();
        sub.append(permsText).append(" • ").append(lastActivePart);
        if (a.isSuspended) {
            sub.append(" • Suspended");
        } else if (a.isExpired) {
            sub.append(" • Expired");
        } else if (!a.isOwner && a.expiresAt > 0L) {
            sub.append(" • Exp ").append(EveAdminUiChrome.formatDate(a.expiresAt));
        }

        String badgeText;
        int badgeStyle;
        if (a.isSuspended) {
            badgeText = "Suspended";
            badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_RED;
        } else if (a.isExpired) {
            badgeText = "Expired";
            badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_NEUTRAL;
        } else if (a.isOwner) {
            badgeText = "Owner";
            badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_PURPLE;
        } else {
            badgeText = !TextUtils.isEmpty(a.customTitle) ? a.customTitle : "Admin";
            badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_BLUE;
        }

        EveAdminUiChrome.AvatarRowCell.Payload payload = new EveAdminUiChrome.AvatarRowCell.Payload(
                a.email,
                titleName,
                sub.toString(),
                "",
                badgeText,
                badgeStyle
        );
        return EveAdminUiChrome.AvatarRowCell.Factory.of(BASE_ADMIN_ID + index, a, payload);
    }

    private void promptAddAdminEmail() {
        Activity act = getParentActivity();
        if (act == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout layout = new LinearLayout(act);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(24), dp(12), dp(24), dp(8));

        EditTextBoldCursor emailInput = new EditTextBoldCursor(act);
        emailInput.setHint("Google email (e.g. moderator@gmail.com)");
        emailInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        emailInput.setSingleLine(true);
        emailInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        emailInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        emailInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        layout.addView(emailInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog addDialog = new AlertDialog.Builder(act, rp)
                .setTitle("Add Administrator (Step 1 of 3)")
                .setMessage("Enter the new administrator's email. Next, choose permissions (none selected by default) and confirm.")
                .setView(layout)
                .setPositiveButton("Next: Choose Rights", (d, w) -> {
                    String email = emailInput.getText() != null ? emailInput.getText().toString().trim().toLowerCase(Locale.US) : "";
                    if (TextUtils.isEmpty(email) || !email.contains("@") || !email.contains(".")) {
                        BulletinFactory.of(this).createErrorBulletin("Enter a valid email address.").show();
                        return;
                    }
                    EveAdminUiChrome.safePresentFragment(this, new EveAdminRoleEditFragment(email, this::reload));
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        addDialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(emailInput));
        showDialog(addDialog);
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_RETRY) {
            reload();
            return;
        }
        if (item.id >= BASE_ADMIN_ID && item.object instanceof EveAdminModels.AdminMemberItem) {
            EveAdminModels.AdminMemberItem member = (EveAdminModels.AdminMemberItem) item.object;
            EveAdminUiChrome.safePresentFragment(this, new EveAdminRoleEditFragment(member, this::reload));
        }
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (item == null || view == null || !(item.object instanceof EveAdminModels.AdminMemberItem)) {
            return false;
        }
        EveAdminModels.AdminMemberItem member = (EveAdminModels.AdminMemberItem) item.object;
        ItemOptions options = EveAdminUiChrome.applyRoundedPopupScrim(
                ItemOptions.makeOptions(this, view), listView, view, getResourceProvider());
        options.add(R.drawable.msg_edit, member.isOwner ? "Inspect Owner Permissions" : "Edit Role & Permissions", () ->
                EveAdminUiChrome.safePresentFragment(this, new EveAdminRoleEditFragment(member, this::reload)));
        if (!member.isOwner) {
            options.add(
                    member.isSuspended ? R.drawable.msg_text_check : R.drawable.msg_block,
                    member.isSuspended ? "Resume Admin Access" : "Suspend Admin Access",
                    () -> toggleSuspendAdmin(member));
            options.add(R.drawable.msg_delete, "Remove Admin", true, () -> confirmRemoveAdmin(member));
        }
        options.show();
        return true;
    }

    private void toggleSuspendAdmin(EveAdminModels.AdminMemberItem member) {
        if (getParentActivity() == null || member == null || member.isOwner) return;
        final boolean targetSuspend = !member.isSuspended;
        AlertDialog.Builder suspBuilder = new AlertDialog.Builder(getParentActivity(), getResourceProvider())
                .setTitle(targetSuspend ? "Suspend Admin?" : "Resume Admin?")
                .setMessage(targetSuspend
                        ? ("Temporarily block " + member.email + " from accessing the Admin Control Center?")
                        : ("Restore admin access for " + member.email + "?"))
                .setPositiveButton(targetSuspend ? "Suspend" : "Resume", (d, w) -> {
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override public void onSuccess(Void data) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminRolesFragment.this).createSimpleBulletin(
                                    R.raw.contact_check, targetSuspend ? "Admin suspended" : "Admin resumed").show();
                            reload();
                        }

                        @Override public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminRolesFragment.this).createErrorBulletin(
                                    message != null ? message : "Action failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.setAdminSuspended(token, member.email, targetSuspend, "");
                        repo.postSuccess(cb, null);
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        if (targetSuspend) {
            suspBuilder.makeRed(AlertDialog.BUTTON_POSITIVE);
        }
        showDialog(suspBuilder.create());
    }

    private void confirmRemoveAdmin(EveAdminModels.AdminMemberItem member) {
        if (getParentActivity() == null || member.isOwner) return;
        showDialog(new AlertDialog.Builder(getParentActivity(), getResourceProvider())
                .setTitle("Remove Admin")
                .setMessage("Revoke all admin access for " + member.email + "?")
                .setPositiveButton("Remove", (d, w) -> {
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override public void onSuccess(Void data) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminRolesFragment.this).createSimpleBulletin(R.raw.ic_delete, "Admin removed").show();
                            reload();
                        }

                        @Override public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            String msg = !TextUtils.isEmpty(message) ? message : "Remove failed.";
                            if (getParentActivity() != null) {
                                showDialog(new AlertDialog.Builder(getParentActivity(), getResourceProvider())
                                        .setTitle("Cannot Remove Admin")
                                        .setMessage(msg)
                                        .setPositiveButton(LocaleController.getString(R.string.Close), null)
                                        .create());
                            } else {
                                BulletinFactory.of(EveAdminRolesFragment.this).createErrorBulletin(msg).show();
                            }
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.removeAdmin(token, member.email);
                        repo.postSuccess(cb, null);
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .create());
    }
}
