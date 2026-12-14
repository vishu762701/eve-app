package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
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
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Edge-to-Edge Premium Subscribers directory with status filters, sorting,
 * Grant Premium dialog, idempotent Extend (UUID requestId + optional reason), and Revoke + reason.
 */
public class EveAdminPremiumUsersFragment extends BaseFragment {

    private static final int MENU_SEARCH = 1;
    private static final int MENU_FILTER = 2;
    private static final int MENU_SORT = 3;
    private static final int MENU_GRANT = 4;

    private static final String FILTER_ALL = "ALL";
    private static final String FILTER_ACTIVE = "ACTIVE";
    private static final String FILTER_EXPIRING = "EXPIRING";
    private static final String FILTER_EXPIRED = "EXPIRED";
    private static final String FILTER_REVOKED = "REVOKED";

    private static final String SORT_EXPIRY = "EXPIRY";
    private static final String SORT_NEWEST = "NEWEST";
    private static final String SORT_NAME = "NAME";

    private static final int ID_RETRY = 101;
    private static final int ID_GRANT_ACTION = 102;
    private static final int ID_FILTER_BAR = 103;
    private static final int BASE_USER_ID = 1000;

    private static final long SEVEN_DAYS_MS = 7L * 86400_000L;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private ActionBarMenuItem searchItem;
    private boolean loading = true;
    private boolean destroyed = false;
    private String errorText = "";
    private String searchQuery = "";
    private String statusFilter = FILTER_ALL;
    private String sortMode = SORT_EXPIRY;
    private List<EveAdminModels.PremiumUserItem> users = Collections.emptyList();
    private final List<EveAdminModels.PremiumUserItem> filteredUsers = new ArrayList<>();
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
            if (invoked) {
                simpleActionBar.closeSearchField();
            }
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
                "Premium Subscribers",
                "Loading...",
                false,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == MENU_FILTER) {
                            showFilterPicker();
                        } else if (id == MENU_SORT) {
                            showSortPicker();
                        } else if (id == MENU_GRANT) {
                            showGrantPremiumDialog();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            searchItem = menu.addItem(MENU_SEARCH, R.drawable.outline_header_search, getResourceProvider())
                    .setIsSearchField(true)
                    .setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                        @Override
                        public void onSearchExpand() {
                            applyFilter("");
                        }

                        @Override
                        public void onSearchCollapse() {
                            applyFilter("");
                        }

                        @Override
                        public void onTextChanged(EditText editText) {
                            String next = editText.getText() != null ? editText.getText().toString() : "";
                            applyFilter(next);
                        }
                    });
            searchItem.setSearchFieldHint("Search subscriber name or email");
            menu.addItem(MENU_FILTER, R.drawable.menu_tag_filter, getResourceProvider());
            menu.addItem(MENU_SORT, R.drawable.menu_sort_date, getResourceProvider());
            menu.addItem(MENU_GRANT, R.drawable.msg_add, getResourceProvider());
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
        loading = users.isEmpty();
        errorText = "";
        if (loading) {
            updateList();
        }

        EveAdminRepository.ResultCallback<List<EveAdminModels.PremiumUserItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.PremiumUserItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.PremiumUserItem> data) {
                        if (destroyed) return;
                        loading = false;
                        errorText = "";
                        autoSync.markSynced();
                        users = data != null ? data : Collections.emptyList();
                        applyFilter(searchQuery);
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        autoSync.markSynced();
                        errorText = message != null ? message : "Unable to load subscribers.";
                        EveErrorReporter.reportAsyncFailure("EveAdminPremiumUsersFragment", "loadPremiumUsers", errorText, httpStatus);
                        if (!users.isEmpty()) {
                            BulletinFactory.of(EveAdminPremiumUsersFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateSubtitle();
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchPremiumUsers(token)));
    }

    private String classifyStatus(EveAdminModels.PremiumUserItem u, long nowMs) {
        if ("REVOKED".equalsIgnoreCase(u.status)) return FILTER_REVOKED;
        if (!u.active || "EXPIRED".equalsIgnoreCase(u.status)) return FILTER_EXPIRED;
        if (!u.isLifetime && u.expiresAt > 0L && (u.expiresAt - nowMs) <= SEVEN_DAYS_MS && u.expiresAt > nowMs) {
            return FILTER_EXPIRING;
        }
        return FILTER_ACTIVE;
    }

    private void applyFilter(String query) {
        searchQuery = query != null ? query.trim() : "";
        filteredUsers.clear();
        String q = searchQuery.toLowerCase(Locale.US);
        long now = System.currentTimeMillis();
        for (EveAdminModels.PremiumUserItem u : users) {
            String bucket = classifyStatus(u, now);
            if (!FILTER_ALL.equals(statusFilter)) {
                if (FILTER_ACTIVE.equals(statusFilter)) {
                    if (!FILTER_ACTIVE.equals(bucket) && !FILTER_EXPIRING.equals(bucket)) continue;
                } else if (!statusFilter.equals(bucket)) {
                    continue;
                }
            }
            if (q.isEmpty()
                    || u.displayName.toLowerCase(Locale.US).contains(q)
                    || u.email.toLowerCase(Locale.US).contains(q)
                    || u.planName.toLowerCase(Locale.US).contains(q)) {
                filteredUsers.add(u);
            }
        }
        Collections.sort(filteredUsers, new Comparator<EveAdminModels.PremiumUserItem>() {
            @Override
            public int compare(EveAdminModels.PremiumUserItem a, EveAdminModels.PremiumUserItem b) {
                if (SORT_NAME.equals(sortMode)) {
                    String na = !TextUtils.isEmpty(a.displayName) ? a.displayName : a.email;
                    String nb = !TextUtils.isEmpty(b.displayName) ? b.displayName : b.email;
                    return na.compareToIgnoreCase(nb);
                }
                if (SORT_NEWEST.equals(sortMode)) {
                    return Long.compare(b.activatedAt, a.activatedAt);
                }
                long ea = a.isLifetime ? Long.MAX_VALUE : (a.expiresAt > 0L ? a.expiresAt : 0L);
                long eb = b.isLifetime ? Long.MAX_VALUE : (b.expiresAt > 0L ? b.expiresAt : 0L);
                return Long.compare(ea, eb);
            }
        });
        updateSubtitle();
        updateList();
    }

    private void updateSubtitle() {
        if (simpleActionBar == null) return;
        if (!errorText.isEmpty() && users.isEmpty()) {
            simpleActionBar.setSubtitle("Unable to load");
        } else {
            simpleActionBar.setSubtitle(filteredUsers.size() + " • " + filterLabel(statusFilter) + " • " + sortLabel(sortMode));
        }
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            if (!loading && users.isEmpty() && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Subscribers", errorText, this::reload);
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
                    "Retry Loading Subscribers",
                    errorText,
                    "Retry"));
        }

        if (loading && users.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        items.add(UItem.asHeader("Actions & Filter"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_GRANT_ACTION,
                IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                R.drawable.msg_gift_premium,
                "Grant Premium",
                "Assign active or lifetime Premium by email or user ID",
                "Grant"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_FILTER_BAR,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.menu_tag_filter,
                "Filter: " + filterLabel(statusFilter),
                "Sorted by " + sortLabel(sortMode) + " • tap to switch filter",
                String.valueOf(filteredUsers.size())));
        items.add(UItem.asShadow(null));

        if (filteredUsers.isEmpty()) {
            items.add(UItem.asHeader("Subscribers"));
            items.add(UItem.asShadow(searchQuery.isEmpty()
                    ? "No subscribers match the current filter."
                    : "No matching subscribers found."));
            return;
        }

        items.add(UItem.asHeader("Subscribers (" + filteredUsers.size() + ")"));
        long now = System.currentTimeMillis();
        for (int i = 0; i < filteredUsers.size(); i++) {
            EveAdminModels.PremiumUserItem u = filteredUsers.get(i);
            String title = !TextUtils.isEmpty(u.displayName) ? u.displayName : (!TextUtils.isEmpty(u.email) ? u.email : u.userId);
            String expiryText = formatExpiryLine(u, now);
            StringBuilder sub = new StringBuilder();
            if (!TextUtils.isEmpty(u.email)) sub.append(u.email);
            if (!TextUtils.isEmpty(u.planName)) {
                if (sub.length() > 0) sub.append(" • ");
                sub.append(u.planName);
            }
            if (!expiryText.isEmpty()) {
                if (sub.length() > 0) sub.append("\n");
                sub.append(expiryText);
            }

            String bucket = classifyStatus(u, now);
            String badgeLabel;
            int badgeStyle;
            if (FILTER_REVOKED.equals(bucket)) {
                badgeLabel = "Revoked";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_RED;
            } else if (FILTER_EXPIRED.equals(bucket)) {
                badgeLabel = "Expired";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_NEUTRAL;
            } else if (FILTER_EXPIRING.equals(bucket)) {
                badgeLabel = "Expiring";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_ORANGE;
            } else {
                badgeLabel = u.isLifetime ? "Lifetime" : "Active";
                badgeStyle = EveAdminUiChrome.AvatarRowCell.BADGE_GREEN;
            }

            String seed = !TextUtils.isEmpty(u.userId) ? u.userId : u.email;
            EveAdminUiChrome.AvatarRowCell.Payload payload = new EveAdminUiChrome.AvatarRowCell.Payload(
                    seed,
                    title,
                    sub.toString(),
                    "",
                    badgeLabel,
                    badgeStyle
            );
            items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(BASE_USER_ID + i, u, payload));
        }
    }

    private static String formatExpiryLine(EveAdminModels.PremiumUserItem u, long nowMs) {
        if (u.isLifetime) return "Lifetime Access (never expires)";
        if (u.expiresAt <= 0L) return "No expiry date recorded";
        String dateStr = EveAdminUiChrome.formatDate(u.expiresAt);
        long diffMs = u.expiresAt - nowMs;
        if ("REVOKED".equalsIgnoreCase(u.status)) {
            return "Revoked • had expiry " + dateStr;
        }
        if (diffMs <= 0L) {
            return "Expired " + dateStr;
        }
        long daysLeft = Math.max(1L, (diffMs + 86399_999L) / 86400_000L);
        return "Expires " + dateStr + " (" + daysLeft + (daysLeft == 1 ? " day left)" : " days left)");
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_RETRY) {
            reload();
            return;
        }
        if (item.id == ID_GRANT_ACTION) {
            showGrantPremiumDialog();
            return;
        }
        if (item.id == ID_FILTER_BAR) {
            showFilterPicker();
            return;
        }
        if (item.id >= BASE_USER_ID && item.object instanceof EveAdminModels.PremiumUserItem) {
            showSubscriberActions((EveAdminModels.PremiumUserItem) item.object);
        }
    }

    private void showFilterPicker() {
        Activity act = getParentActivity();
        if (act == null) return;
        final CharSequence[] labels = new CharSequence[]{"All Subscribers", "Active", "Expiring Soon (<= 7d)", "Expired", "Revoked"};
        final String[] values = new String[]{FILTER_ALL, FILTER_ACTIVE, FILTER_EXPIRING, FILTER_EXPIRED, FILTER_REVOKED};
        final int[] icons = new int[]{R.drawable.msg_list, R.drawable.msg_select, R.drawable.msg_recent, R.drawable.msg_warning, R.drawable.msg_block};
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Filter Subscribers",
                labels,
                icons,
                which -> {
                    statusFilter = values[which];
                    applyFilter(searchQuery);
                });
    }

    private void showSortPicker() {
        Activity act = getParentActivity();
        if (act == null) return;
        final CharSequence[] labels = new CharSequence[]{"Expiry Soonest", "Newest Activated", "Name (A–Z)"};
        final String[] values = new String[]{SORT_EXPIRY, SORT_NEWEST, SORT_NAME};
        final int[] icons = new int[]{R.drawable.msg_calendar2, R.drawable.msg_recent, R.drawable.msg_list};
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Sort Subscribers",
                labels,
                icons,
                which -> {
                    sortMode = values[which];
                    applyFilter(searchQuery);
                });
    }

    private void showGrantPremiumDialog() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(12), AndroidUtilities.dp(24), AndroidUtilities.dp(8));

        EditTextBoldCursor targetInput = new EditTextBoldCursor(activity);
        targetInput.setHint("Student email or user ID");
        targetInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        targetInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        targetInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        targetInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        layout.addView(targetInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        EditTextBoldCursor daysInput = new EditTextBoldCursor(activity);
        daysInput.setHint("Duration in days (1 - 3650)");
        daysInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        daysInput.setText("30");
        daysInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        daysInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        daysInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        layout.addView(daysInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final AlertDialog[] grantHolder = new AlertDialog[1];
        org.telegram.ui.Cells.TextSettingsCell lifetimeRow = new org.telegram.ui.Cells.TextSettingsCell(activity, rp);
        lifetimeRow.setText("Or Grant Permanent Lifetime", false);
        lifetimeRow.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        lifetimeRow.setBackground(Theme.getSelectorDrawable(false));
        lifetimeRow.setOnClickListener(v -> {
            String target = targetInput.getText() != null ? targetInput.getText().toString().trim() : "";
            if (target.isEmpty()) {
                BulletinFactory.of(this).createErrorBulletin("Enter student email or user ID.").show();
                return;
            }
            if (grantHolder[0] != null) grantHolder[0].dismiss();
            confirmLifetimeGrant(target);
        });
        layout.addView(lifetimeRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

        AlertDialog.Builder builder = new AlertDialog.Builder(activity, rp);
        builder.setTitle("Grant Premium");
        builder.setView(layout);
        builder.setPositiveButton("Grant Days", (d, w) -> {
            String target = targetInput.getText() != null ? targetInput.getText().toString().trim() : "";
            int days = 0;
            try {
                days = Integer.parseInt(daysInput.getText().toString().trim());
            } catch (Exception ignored) {
            }
            if (target.isEmpty()) {
                BulletinFactory.of(this).createErrorBulletin("Enter student email or user ID.").show();
                return;
            }
            if (days < 1 || days > 3650) {
                BulletinFactory.of(this).createErrorBulletin("Enter valid duration (1 - 3650 days).").show();
                return;
            }
            executeGrant(target, days, false);
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog grantDialog = builder.create();
        grantHolder[0] = grantDialog;
        grantDialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(targetInput));
        showDialog(grantDialog);
    }

    private void confirmLifetimeGrant(String target) {
        Activity act = getParentActivity();
        if (act == null) return;
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Confirm Lifetime Grant")
                .setMessage("Grant permanent Lifetime Premium to " + target + "?")
                .setPositiveButton("Grant Lifetime", (d, w) -> executeGrant(target, 0, true))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void executeGrant(String target, int days, boolean lifetime) {
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override public void onSuccess(Void data) {
                if (destroyed) return;
                repo.invalidateCache();
                BulletinFactory.of(EveAdminPremiumUsersFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, lifetime ? "Granted Lifetime Premium" : ("Granted +" + days + " days")).show();
                reload();
            }

            @Override public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminPremiumUsersFragment.this)
                        .createErrorBulletin(message != null ? message : "Grant failed").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.grantPremium(token, target, "Admin Premium Access", days, lifetime);
            repo.postSuccess(cb, null);
        });
    }

    private void showSubscriberActions(EveAdminModels.PremiumUserItem user) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        String name = !TextUtils.isEmpty(user.displayName) ? user.displayName : user.email;
        String expirySummary = formatExpiryLine(user, System.currentTimeMillis());
        List<String> options = new ArrayList<>();
        List<Integer> iconList = new ArrayList<>();
        List<Boolean> destructiveList = new ArrayList<>();
        if (!user.isLifetime) {
            options.add("Extend +30 Days");
            iconList.add(R.drawable.msg_add);
            destructiveList.add(false);
            options.add("Extend Custom Days...");
            iconList.add(R.drawable.msg_calendar2);
            destructiveList.add(false);
        }
        options.add("Revoke Premium");
        iconList.add(R.drawable.msg_delete);
        destructiveList.add(true);

        int[] icons = new int[iconList.size()];
        boolean[] destructive = new boolean[destructiveList.size()];
        for (int i = 0; i < iconList.size(); i++) {
            icons[i] = iconList.get(i);
            destructive[i] = destructiveList.get(i);
        }
        EveAdminDialogUi.showIconActionSheet(
                this,
                name + " (" + expirySummary + ")",
                options.toArray(new CharSequence[0]),
                icons,
                destructive,
                which -> {
                    String opt = options.get(which);
                    if ("Extend +30 Days".equals(opt)) {
                        promptExtendDialog(user, 30, false);
                    } else if ("Extend Custom Days...".equals(opt)) {
                        promptExtendDialog(user, 30, true);
                    } else if ("Revoke Premium".equals(opt)) {
                        confirmRevokeMembership(user);
                    }
                });
    }

    private void promptExtendDialog(EveAdminModels.PremiumUserItem user, int defaultDays, boolean editableDays) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        final String requestId = UUID.randomUUID().toString();

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(12), AndroidUtilities.dp(24), AndroidUtilities.dp(8));

        TextView hint = new TextView(activity);
        hint.setText((!TextUtils.isEmpty(user.email) ? user.email : user.displayName)
                + "\nCurrent: " + formatExpiryLine(user, System.currentTimeMillis()));
        hint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        hint.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
        layout.addView(hint, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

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
        reasonInput.setHint("Optional reason (logged in audit log)");
        reasonInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        reasonInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        reasonInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        reasonInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        layout.addView(reasonInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final EditTextBoldCursor finalDaysInput = daysInput;
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, rp);
        builder.setTitle(editableDays ? "Extend Premium" : "Extend +" + defaultDays + " Days");
        builder.setView(layout);
        builder.setPositiveButton("Extend", (d, w) -> {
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
            String reason = reasonInput.getText() != null ? reasonInput.getText().toString().trim() : "";
            extendMembership(user, days, requestId, reason);
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog dialog = builder.create();
        dialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(reasonInput));
        showDialog(dialog);
    }

    private void extendMembership(EveAdminModels.PremiumUserItem user, int days, String requestId, String reason) {
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                repo.invalidateCache();
                BulletinFactory.of(EveAdminPremiumUsersFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Extended +" + days + " days").show();
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminPremiumUsersFragment.this)
                        .createErrorBulletin(message != null ? message : "Extend failed").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.extendPremium(token, user.userId, days, requestId, reason);
            repo.postSuccess(cb, null);
        });
    }

    private void confirmRevokeMembership(EveAdminModels.PremiumUserItem user) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        String label = !TextUtils.isEmpty(user.displayName) ? user.displayName : user.email;

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(12), AndroidUtilities.dp(24), AndroidUtilities.dp(8));

        TextView msg = new TextView(activity);
        msg.setText("Revoke active premium access for " + label + "?\nCurrent: " + formatExpiryLine(user, System.currentTimeMillis()));
        msg.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        msg.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        layout.addView(msg, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        EditTextBoldCursor reasonInput = new EditTextBoldCursor(activity);
        reasonInput.setHint("Optional reason (logged in audit log)");
        reasonInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        reasonInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        reasonInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        reasonInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        layout.addView(reasonInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog.Builder builder = new AlertDialog.Builder(activity, rp);
        builder.setTitle("Revoke Premium");
        builder.setView(layout);
        builder.setPositiveButton("Revoke", (d, w) -> {
            String reason = reasonInput.getText() != null ? reasonInput.getText().toString().trim() : "";
            EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                @Override
                public void onSuccess(Void data) {
                    if (destroyed) return;
                    repo.invalidateCache();
                    BulletinFactory.of(EveAdminPremiumUsersFragment.this)
                            .createSimpleBulletin(R.raw.info, "Premium access revoked").show();
                    reload();
                }

                @Override
                public void onError(String message, int httpStatus) {
                    if (destroyed) return;
                    BulletinFactory.of(EveAdminPremiumUsersFragment.this)
                            .createErrorBulletin(message != null ? message : "Revoke failed").show();
                }
            };
            repo.runWithAdminToken(cb, token -> {
                repo.revokePremium(token, user.userId, reason);
                repo.postSuccess(cb, null);
            });
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        builder.makeRed(AlertDialog.BUTTON_POSITIVE);
        AlertDialog dialog = builder.create();
        dialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(reasonInput));
        showDialog(dialog);
    }

    private static String filterLabel(String filter) {
        if (FILTER_ACTIVE.equals(filter)) return "Active";
        if (FILTER_EXPIRING.equals(filter)) return "Expiring Soon";
        if (FILTER_EXPIRED.equals(filter)) return "Expired";
        if (FILTER_REVOKED.equals(filter)) return "Revoked";
        return "All";
    }

    private static String sortLabel(String sort) {
        if (SORT_NEWEST.equals(sort)) return "Newest";
        if (SORT_NAME.equals(sort)) return "Name";
        return "Expiry";
    }
}
