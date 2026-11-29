package org.telegram.ui.eve.admin;

import android.content.Context;
import android.view.View;

import androidx.annotation.Nullable;

import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.RecyclerListView;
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
 * Tapping '+' or any member opens {@link EveAdminRoleEditFragment}.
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
                            presentFragment(new EveAdminRoleEditFragment(null, EveAdminRolesFragment.this::reload));
                        }
                    }
                },
                null
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            EveAdminUiChrome.attachSearchItem(menu, MENU_SEARCH, "Search admin email or role", getResourceProvider(), q -> {
                searchQuery = q;
                applyFilter();
            });
            menu.addItem(MENU_ADD, R.drawable.msg_add, getResourceProvider());
        }

        fragmentView = chrome.rootView;
        reload();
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
            listView.adapter.update(true);
        }
        if (chrome != null) {
            if (!loading && admins.isEmpty() && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Admin Roles", errorText, this::reload);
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
            items.add(UItem.asShadow(null));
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
        String permsText = a.isOwner ? "All " + EveAdminModels.ALL_RIGHTS.length + " permissions" : (a.rights.size() + " permission(s)");
        String sub = a.email + " • " + permsText;
        EveAdminUiChrome.AvatarRowCell.Payload payload = new EveAdminUiChrome.AvatarRowCell.Payload(
                a.email,
                a.customTitle,
                sub,
                "",
                a.isOwner ? "Owner" : "Admin",
                a.isOwner ? EveAdminUiChrome.AvatarRowCell.BADGE_PURPLE : EveAdminUiChrome.AvatarRowCell.BADGE_BLUE
        );
        return EveAdminUiChrome.AvatarRowCell.Factory.of(BASE_ADMIN_ID + index, a, payload);
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_RETRY) {
            reload();
            return;
        }
        if (item.id >= BASE_ADMIN_ID && item.object instanceof EveAdminModels.AdminMemberItem) {
            EveAdminModels.AdminMemberItem member = (EveAdminModels.AdminMemberItem) item.object;
            presentFragment(new EveAdminRoleEditFragment(member, this::reload));
        }
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (item == null || view == null || !(item.object instanceof EveAdminModels.AdminMemberItem)) {
            return false;
        }
        EveAdminModels.AdminMemberItem member = (EveAdminModels.AdminMemberItem) item.object;
        ItemOptions options = ItemOptions.makeOptions(this, view);
        options.add(R.drawable.msg_edit, "Edit Role & Permissions", () ->
                presentFragment(new EveAdminRoleEditFragment(member, this::reload)));
        if (!member.isOwner) {
            options.add(R.drawable.msg_delete, "Remove Admin", true, () -> confirmRemoveAdmin(member));
        }
        options.show();
        return true;
    }

    private void confirmRemoveAdmin(EveAdminModels.AdminMemberItem member) {
        if (getParentActivity() == null) return;
        new AlertDialog.Builder(getParentActivity(), getResourceProvider())
                .setTitle("Remove Admin")
                .setMessage("Revoke admin access for " + member.email + "?")
                .setPositiveButton("Remove", (d, w) -> {
                    final List<EveAdminModels.AdminMemberItem> prev = new ArrayList<>(admins);
                    List<EveAdminModels.AdminMemberItem> remaining = new ArrayList<>(admins.size());
                    for (EveAdminModels.AdminMemberItem m : admins) {
                        if (!member.email.equalsIgnoreCase(m.email)) remaining.add(m);
                    }
                    EveAdminUiChrome.runWithUndo(
                            this,
                            "Admin removed",
                            () -> {
                                admins = remaining;
                                applyFilter();
                            },
                            () -> {
                                if (destroyed) return;
                                admins = prev;
                                applyFilter();
                            },
                            () -> {
                                EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                                    @Override public void onSuccess(Void data) { if (!destroyed) reload(); }
                                    @Override public void onError(String message, int httpStatus) {
                                        if (destroyed) return;
                                        admins = prev;
                                        applyFilter();
                                        BulletinFactory.of(EveAdminRolesFragment.this)
                                                .createErrorBulletin(message != null ? message : "Remove failed.").show();
                                    }
                                };
                                repo.runWithAdminToken(cb, token -> {
                                    repo.removeAdmin(token, member.email);
                                    repo.postSuccess(cb, null);
                                });
                            });
                })
                .setNegativeButton("Cancel", null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .show();
    }
}
