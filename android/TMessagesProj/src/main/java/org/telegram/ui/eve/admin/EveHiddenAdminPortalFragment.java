/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.DialogsActivity;
import org.telegram.ui.MainTabsActivity;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.auth.EveAuthCoordinator;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveTelegramSessionManager;
import org.telegram.ui.eve.auth.EveUserProfile;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Secret Admin & Developer Portal unlocked from the Settings footer version tap/long-press
 * after verifying an authorized Admin or Owner Gmail account.
 */
public class EveHiddenAdminPortalFragment extends BaseFragment {

    public static final String ACCESS_DENIED_MESSAGE = "Access denied — Admin or Owner account required";

    private static final int ID_ADMIN_CONTROL_CENTER = 1;
    private static final int ID_EVE_CLOUD_ACCOUNT = 2;
    private static final int ID_TELEGRAM_CHAT_SYNC = 3;

    private UniversalRecyclerView listView;

    @NonNull
    public static List<String> getHiddenPortalItemTitles() {
        return Arrays.asList(
                "EVE Admin Control Center",
                "EVE Cloud Account",
                "Telegram Chat & Sync");
    }

    /**
     * Verifies Admin or Owner Gmail authentication and opens {@link EveAdminControlCenterActivity}
     * directly (bypassing the legacy 3-row intermediate portal). If already signed in, opens
     * Control Center immediately and silently re-verifies `/api/auth/me` with fail-closed revocation.
     */
    public static void triggerAdminPortalFlow(@Nullable BaseFragment hostFragment) {
        if (hostFragment == null) {
            return;
        }
        Activity activity = hostFragment.getParentActivity();
        if (activity == null) {
            return;
        }
        EveAuthManager auth = EveAuthManager.getInstance();
        if (auth.isGoogleSignedInGlobally() && EveAdminConfig.isAdminAvailable()) {
            EveAdminConfig.markAdminPortalUnlocked(auth.getCachedProfile());
            EveAdminRepository.getInstance().prewarmCacheAsync();
            EveAdminControlCenterActivity controlCenter = new EveAdminControlCenterActivity();
            EveAdminUiChrome.safePresentFragment(hostFragment, controlCenter);
            silentlyReverifyAdminSession(hostFragment, controlCenter, activity);
            return;
        }
        EveAdminConfig.clearAdminPortalUnlocked();
        showAdminSignInDialog(hostFragment, activity);
    }

    private static void silentlyReverifyAdminSession(
            @NonNull BaseFragment hostFragment,
            @NonNull EveAdminControlCenterActivity controlCenter,
            @NonNull Activity activity) {
        final int account = UserConfig.selectedAccount;
        EveAuthManager.getInstance().verifyCurrentAdminSessionWithServer(new EveAuthManager.AdminSessionVerifyCallback() {
            @Override
            public void onVerified(@NonNull org.telegram.ui.eve.auth.EveBackendClient.AuthMeResponse response) {
                // Admin rights confirmed by server.
            }

            @Override
            public void onRevoked(@NonNull String reason) {
                EveAdminConfig.clearAdminPortalUnlocked();
                EveAuthManager.getInstance().lockAdminSessionAndRestoreStudent(activity, account, () -> {
                    if (!controlCenter.isFragmentFinishing()) {
                        controlCenter.finishFragment();
                    }
                    if (hostFragment.getParentLayout() != null && hostFragment.getParentActivity() != null) {
                        BulletinFactory.of(hostFragment)
                                .createErrorBulletin(ACCESS_DENIED_MESSAGE).show();
                        showAdminSignInDialog(hostFragment, hostFragment.getParentActivity());
                    }
                });
            }

            @Override
            public void onTransientError(@NonNull String message) {
                // Keep session usable on temporary network errors; Control Center still fails closed per-API.
            }
        });
    }

    private static void showAdminSignInDialog(@NonNull BaseFragment hostFragment, @NonNull Activity activity) {
        EveAuthManager auth = EveAuthManager.getInstance();
        Theme.ResourcesProvider rp = hostFragment.getResourceProvider();
        String currentEmail = auth.isGoogleSignedInGlobally() && auth.getCachedProfile() != null
                ? auth.getCachedProfile().email : "";
        String msg = !TextUtils.isEmpty(currentEmail)
                ? ("Signed in as " + currentEmail + ", which does not have Admin or Owner permissions.\n\nSign in with an authorized Admin or Owner Gmail account to continue.")
                : "Sign in with an authorized Admin or Owner Gmail account to open EVE Admin Control Center.";

        AlertDialog dialog = new AlertDialog.Builder(activity, rp)
                .setTitle("Admin / Owner Sign-In")
                .setMessage(msg)
                .setPositiveButton("Sign in with Google", (d, w) -> launchAdminGoogleSignIn(hostFragment, activity))
                .setNegativeButton(org.telegram.messenger.LocaleController.getString(R.string.Cancel), null)
                .create();
        hostFragment.showDialog(dialog);
    }

    private static void launchAdminGoogleSignIn(@NonNull BaseFragment hostFragment, @NonNull Activity activity) {
        final int account = UserConfig.selectedAccount;
        EveAuthManager.getInstance().signInWithGoogle(activity, new EveAuthManager.AuthCallback() {
            @Override
            public void onSuccess(@NonNull EveUserProfile synced, @NonNull EveAuthCoordinator.SyncOutcome syncOutcome) {
                if (EveAdminConfig.isServerAdminProfile(synced)) {
                    EveAdminConfig.markAdminPortalUnlocked(synced);
                    EveAdminRepository.getInstance().prewarmCacheAsync();
                    BulletinFactory.of(hostFragment)
                            .createSimpleBulletin(R.raw.contact_check, "Admin verified: " + synced.email).show();
                    EveAdminUiChrome.safePresentFragment(hostFragment, new EveAdminControlCenterActivity());
                } else {
                    // Fail closed: revoke non-admin Google session and restore the silent student session.
                    EveAuthManager.getInstance().lockAdminSessionAndRestoreStudent(activity, account, null);
                    BulletinFactory.of(hostFragment)
                            .createErrorBulletin(ACCESS_DENIED_MESSAGE).show();
                }
            }

            @Override
            public void onError(@NonNull String message, boolean accountDisabled) {
                EveAdminConfig.clearAdminPortalUnlocked();
                if (EveAuthManager.getInstance().isGoogleSignedInGlobally() && !EveAdminConfig.isAdminAvailable()) {
                    EveAuthManager.getInstance().lockAdminSessionAndRestoreStudent(activity, account, null);
                } else if (!EveAuthManager.getInstance().isSignedInAccount()) {
                    EveAuthManager.getInstance().ensureStudentSessionSilently(account, null);
                }
                BulletinFactory.of(hostFragment)
                        .createErrorBulletin(!TextUtils.isEmpty(message) ? message : ACCESS_DENIED_MESSAGE).show();
            }
        });
    }

    @Override
    public boolean onFragmentCreate() {
        if (!EveAdminConfig.isAdminAvailable()) {
            EveAdminConfig.clearAdminPortalUnlocked();
            return false;
        }
        EveAdminConfig.markAdminPortalUnlocked(EveAuthManager.getInstance().getCachedProfile());
        EveAdminRepository.getInstance().prewarmCacheAsync();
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
        setHasOwnBackground(true);
        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Admin Portal",
                "Verified Admin & Owner Access",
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
                null);
        listView = chrome.listView;
        fragmentView = chrome.rootView;
        return chrome.rootView;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (!EveAdminConfig.isAdminAvailable()) {
            EveAdminConfig.clearAdminPortalUnlocked();
            finishFragment();
            return;
        }
        updateList();
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);
        items.add(UItem.asHeader("Admin & System Controls"));

        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_ADMIN_CONTROL_CENTER,
                IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                R.drawable.settings_devices,
                "EVE Admin Control Center",
                LocaleController.getString(R.string.EveAdminControlCenterSubtitle)));

        EveAuthManager auth = EveAuthManager.getInstance();
        EveUserProfile profile = auth.getCachedProfile();
        String cloudSubtitle = (auth.isSignedInAccount() && profile != null && !profile.email.isEmpty())
                ? profile.email
                : "Switch or refresh Admin Gmail account";
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_EVE_CLOUD_ACCOUNT,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.settings_account,
                "EVE Cloud Account",
                cloudSubtitle));

        String tgSubtitle = EveTelegramSessionManager.getInstance().getConnectionStatusSubtitle(currentAccount);
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_TELEGRAM_CHAT_SYNC,
                IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                R.drawable.settings_chat,
                "Telegram Chat & Sync",
                tgSubtitle));

        items.add(UItem.asShadow("Hidden owner portal. Switch Admin Gmail or manage MTProto session safely."));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        switch (item.id) {
            case ID_ADMIN_CONTROL_CENTER:
                if (EveAdminConfig.isAdminAvailable()) {
                    EveAdminUiChrome.safePresentFragment(this, new EveAdminControlCenterActivity());
                } else {
                    BulletinFactory.of(this).createErrorBulletin(ACCESS_DENIED_MESSAGE).show();
                }
                break;
            case ID_EVE_CLOUD_ACCOUNT:
                openAdminCloudAccountDialog();
                break;
            case ID_TELEGRAM_CHAT_SYNC:
                openTelegramChatSyncDialog();
                break;
        }
    }

    private void openAdminCloudAccountDialog() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        EveAuthManager auth = EveAuthManager.getInstance();
        EveUserProfile profile = auth.getCachedProfile();
        StringBuilder details = new StringBuilder();
        if (profile != null && !profile.email.isEmpty()) {
            details.append("Email: ").append(profile.email).append("\n");
        }
        details.append("Role: ").append(EveAdminConfig.isServerAdminProfile(profile) ? "EVE Administrator" : "Student");

        String summary = !details.isEmpty() ? details.toString().replace("\n", " • ") : "EVE Cloud Account";
        EveAdminDialogUi.showIconActionSheet(
                this,
                summary,
                new CharSequence[] {
                        "Switch Gmail",
                        "Lock Admin Session",
                        LocaleController.getString(R.string.Cancel)
                },
                new int[] {
                        R.drawable.settings_account,
                        R.drawable.msg_leave,
                        R.drawable.msg_close
                },
                new boolean[] { false, true, false },
                which -> {
                    if (which == 0) {
                        auth.signInWithGoogle(activity, new EveAuthManager.AuthCallback() {
                            @Override
                            public void onSuccess(@NonNull EveUserProfile synced, @NonNull EveAuthCoordinator.SyncOutcome syncOutcome) {
                                if (!EveAdminConfig.isServerAdminProfile(synced)) {
                                    auth.lockAdminSessionAndRestoreStudent(activity, currentAccount, () -> {
                                        BulletinFactory.of(EveHiddenAdminPortalFragment.this)
                                                .createErrorBulletin(ACCESS_DENIED_MESSAGE).show();
                                        finishFragment();
                                    });
                                    return;
                                }
                                EveAdminConfig.markAdminPortalUnlocked(synced);
                                BulletinFactory.of(EveHiddenAdminPortalFragment.this)
                                        .createSimpleBulletin(R.raw.info, "Admin session updated: " + synced.email).show();
                                updateList();
                            }

                            @Override
                            public void onError(@NonNull String message, boolean accountDisabled) {
                                BulletinFactory.of(EveHiddenAdminPortalFragment.this).createErrorBulletin(message).show();
                            }
                        });
                    } else if (which == 1) {
                        auth.lockAdminSessionAndRestoreStudent(activity, currentAccount, () -> {
                            BulletinFactory.of(EveHiddenAdminPortalFragment.this)
                                    .createSimpleBulletin(R.raw.info, "Admin session locked. Telegram session active.")
                                    .show();
                            finishFragment();
                        });
                    }
                });
    }

    private void openTelegramChatSyncDialog() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        EveTelegramSessionManager tgManager = EveTelegramSessionManager.getInstance();
        if (!tgManager.isRealMtprotoSession(currentAccount)) {
            tgManager.launchTelegramLogin(this);
            return;
        }
        String statusText = tgManager.getConnectionStatusSubtitle(currentAccount);
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Telegram Chat & Sync • " + statusText,
                new CharSequence[] {
                        "Open Chats",
                        LocaleController.getString(R.string.Cancel)
                },
                new int[] {
                        R.drawable.msg_message,
                        R.drawable.msg_close
                },
                new boolean[] { false, false },
                which -> {
                    if (which == 0) {
                        if (parentLayout != null && parentLayout.getFragmentStack() != null) {
                            for (int i = parentLayout.getFragmentStack().size() - 1; i >= 0; i--) {
                                BaseFragment f = parentLayout.getFragmentStack().get(i);
                                if (f instanceof MainTabsActivity) {
                                    ((MainTabsActivity) f).onTelegramSessionStateChanged(true);
                                    if (f != this) {
                                        finishFragment();
                                    }
                                    return;
                                }
                            }
                        }
                        Bundle args = new Bundle();
                        args.putBoolean("eve_exams_mode", false);
                        EveAdminUiChrome.safePresentFragment(this, new DialogsActivity(args));
                    }
                });
    }
}
