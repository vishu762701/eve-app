/*
 * Copyright (C) 2026 Eve
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 */

package org.telegram.ui.eve.notifications;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.admin.EveAdminUiChrome;
import org.telegram.ui.eve.admin.EveErrorReporter;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveBackendClient;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Pure-Telegram Student Notification Inbox wired to Pack 7B's:
 * - GET /api/student/notifications?limit=30[&cursor=<ts>]
 * - POST /api/student/notifications/read ({ id } | { markAll: true })
 *
 * Displays saved "Question Fixed / Reviewed", exam, and result notifications
 * when FCM push delivery was missed or disabled.
 */
public class EveStudentNotificationsFragment extends BaseFragment {

    private static final String TAG = "EveStudentNotifications";
    private static final int PAGE_LIMIT = 30;
    private static final int MENU_MARK_ALL_READ = 1;
    private static final int MENU_REFRESH = 2;

    private static final int ID_RETRY = 100;
    private static final int ID_LOAD_MORE = 101;
    private static final int BASE_ITEM_ID = 1000;

    private static final TimeZone IST = TimeZone.getTimeZone("Asia/Kolkata");
    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "EveStudentNotifInbox");
        t.setDaemon(true);
        return t;
    });

    public static final class NotificationItem {
        public final String id;
        public final String kind;
        public final String title;
        public final String body;
        public final String examId;
        public final String questionId;
        public final String reportGroupKey;
        public boolean isRead;
        public final long readAt;
        public final long createdAt;

        public NotificationItem(
                @NonNull String id,
                @NonNull String kind,
                @NonNull String title,
                @NonNull String body,
                @Nullable String examId,
                @Nullable String questionId,
                @Nullable String reportGroupKey,
                boolean isRead,
                long readAt,
                long createdAt) {
            this.id = id;
            this.kind = kind;
            this.title = title;
            this.body = body;
            this.examId = examId != null ? examId : "";
            this.questionId = questionId != null ? questionId : "";
            this.reportGroupKey = reportGroupKey != null ? reportGroupKey : "";
            this.isRead = isRead;
            this.readAt = readAt;
            this.createdAt = createdAt;
        }
    }

    public static final class PageResult {
        public final List<NotificationItem> items;
        public final int unreadCount;
        public final String nextCursor;
        public final boolean hasMore;

        public PageResult(
                @NonNull List<NotificationItem> items,
                int unreadCount,
                @Nullable String nextCursor,
                boolean hasMore) {
            this.items = items;
            this.unreadCount = Math.max(0, unreadCount);
            this.nextCursor = nextCursor != null ? nextCursor : "";
            this.hasMore = hasMore;
        }
    }

    private EveAdminUiChrome.Chrome chrome;
    private UniversalRecyclerView listView;
    @Nullable private SimpleActionBarMenuItem markAllMenuItem;

    private final List<NotificationItem> notifications = new ArrayList<>();
    private int unreadCount = 0;
    private String nextCursor = "";
    private boolean hasMore = false;
    private boolean loading = true;
    private boolean loadingMore = false;
    private boolean markingAll = false;
    private boolean destroyed = false;
    private String errorText = "";

    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::loadFirstPage);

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

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Notifications Inbox",
                "Updates & report resolutions",
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == MENU_MARK_ALL_READ) {
                            markAllRead();
                        } else if (id == MENU_REFRESH) {
                            loadFirstPage();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            markAllMenuItem = menu.addItem(MENU_MARK_ALL_READ, R.drawable.msg_markread, getResourceProvider());
            markAllMenuItem.setContentDescription("Mark all as read");
            markAllMenuItem.setVisibility(View.GONE);
            SimpleActionBarMenuItem refreshItem = menu.addItem(MENU_REFRESH, R.drawable.msg_retry, getResourceProvider());
            refreshItem.setContentDescription("Refresh notifications");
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
    public void onFragmentDestroy() {
        destroyed = true;
        initialRefreshGate.cancel();
        super.onFragmentDestroy();
    }

    private void loadFirstPage() {
        if (destroyed) {
            return;
        }
        loading = true;
        loadingMore = false;
        errorText = "";
        nextCursor = "";
        hasMore = false;
        if (chrome != null) {
            chrome.hideEmptyState();
        }
        updateList();
        fetchPage("", false);
    }

    private void loadNextPage() {
        if (destroyed || loading || loadingMore || !hasMore || nextCursor.isEmpty()) {
            return;
        }
        loadingMore = true;
        updateList();
        fetchPage(nextCursor, true);
    }

    private void fetchPage(@NonNull String cursor, boolean append) {
        EveAuthManager.getInstance().ensureStudentToken(
                UserConfig.selectedAccount,
                false,
                (idToken, tokenError) -> {
                    if (destroyed) {
                        return;
                    }
                    if (TextUtils.isEmpty(idToken)) {
                        String msg = !TextUtils.isEmpty(tokenError)
                                ? tokenError
                                : "Sign in to view your notifications.";
                        loading = false;
                        loadingMore = false;
                        errorText = msg;
                        syncChromeState();
                        updateList();
                        return;
                    }
                    IO_EXECUTOR.execute(() -> {
                        try {
                            String path = "/api/student/notifications?limit=" + PAGE_LIMIT;
                            if (!cursor.isEmpty()) {
                                path += "&cursor=" + cursor;
                            }
                            JSONObject root = new EveBackendClient().getJsonRoot(path, idToken);
                            PageResult page = parsePageResponse(root);
                            AndroidUtilities.runOnUIThread(() -> {
                                if (destroyed) {
                                    return;
                                }
                                loading = false;
                                loadingMore = false;
                                errorText = "";
                                if (!append) {
                                    notifications.clear();
                                }
                                for (NotificationItem incoming : page.items) {
                                    if (!containsNotificationId(incoming.id)) {
                                        notifications.add(incoming);
                                    }
                                }
                                unreadCount = page.unreadCount;
                                nextCursor = page.nextCursor;
                                hasMore = page.hasMore;
                                syncChromeState();
                                updateList();
                            });
                        } catch (Throwable t) {
                            int status = (t instanceof EveBackendClient.BackendException)
                                    ? ((EveBackendClient.BackendException) t).httpStatus
                                    : 0;
                            String msg = t.getMessage() != null && !t.getMessage().trim().isEmpty()
                                    ? t.getMessage().trim()
                                    : "Unable to load notifications.";
                            EveErrorReporter.reportAsyncFailure(TAG, "fetchNotifications", msg, status);
                            AndroidUtilities.runOnUIThread(() -> {
                                if (destroyed) {
                                    return;
                                }
                                loading = false;
                                loadingMore = false;
                                if (!append && notifications.isEmpty()) {
                                    errorText = msg;
                                } else if (BulletinFactory.canShowBulletin(EveStudentNotificationsFragment.this)) {
                                    BulletinFactory.of(EveStudentNotificationsFragment.this)
                                            .createErrorBulletin(msg)
                                            .show();
                                }
                                syncChromeState();
                                updateList();
                            });
                        }
                    });
                }
        );
    }

    private void markSingleRead(@NonNull NotificationItem item) {
        if (item.isRead || TextUtils.isEmpty(item.id)) {
            return;
        }
        item.isRead = true;
        if (unreadCount > 0) {
            unreadCount--;
        }
        syncChromeState();
        updateList();

        EveAuthManager.getInstance().ensureStudentToken(
                UserConfig.selectedAccount,
                false,
                (idToken, tokenError) -> {
                    if (TextUtils.isEmpty(idToken)) {
                        FileLog.e(TAG + ": missing token while marking notification read: " + tokenError);
                        return;
                    }
                    IO_EXECUTOR.execute(() -> {
                        try {
                            JSONObject payload = new JSONObject();
                            payload.put("id", item.id);
                            JSONObject root = new EveBackendClient()
                                    .postJsonRoot("/api/student/notifications/read", idToken, payload);
                            int serverUnread = root != null ? root.optInt("unreadCount", unreadCount) : unreadCount;
                            AndroidUtilities.runOnUIThread(() -> {
                                if (destroyed) {
                                    return;
                                }
                                unreadCount = Math.max(0, serverUnread);
                                syncChromeState();
                                updateList();
                            });
                        } catch (Throwable t) {
                            FileLog.e(TAG + ": markSingleRead failed for id=" + item.id, t);
                        }
                    });
                }
        );
    }

    private void markAllRead() {
        if (destroyed || markingAll || unreadCount <= 0) {
            return;
        }
        markingAll = true;
        EveAuthManager.getInstance().ensureStudentToken(
                UserConfig.selectedAccount,
                false,
                (idToken, tokenError) -> {
                    if (destroyed) {
                        markingAll = false;
                        return;
                    }
                    if (TextUtils.isEmpty(idToken)) {
                        markingAll = false;
                        if (BulletinFactory.canShowBulletin(EveStudentNotificationsFragment.this)) {
                            BulletinFactory.of(EveStudentNotificationsFragment.this)
                                    .createErrorBulletin(!TextUtils.isEmpty(tokenError) ? tokenError : "Please sign in first.")
                                    .show();
                        }
                        return;
                    }
                    IO_EXECUTOR.execute(() -> {
                        try {
                            JSONObject payload = new JSONObject();
                            payload.put("markAll", true);
                            new EveBackendClient().postJsonRoot("/api/student/notifications/read", idToken, payload);
                            AndroidUtilities.runOnUIThread(() -> {
                                markingAll = false;
                                if (destroyed) {
                                    return;
                                }
                                for (NotificationItem item : notifications) {
                                    item.isRead = true;
                                }
                                unreadCount = 0;
                                syncChromeState();
                                updateList();
                                if (BulletinFactory.canShowBulletin(EveStudentNotificationsFragment.this)) {
                                    BulletinFactory.of(EveStudentNotificationsFragment.this)
                                            .createSimpleBulletin(R.raw.contact_check, "All notifications marked as read")
                                            .show();
                                }
                            });
                        } catch (Throwable t) {
                            int status = (t instanceof EveBackendClient.BackendException)
                                    ? ((EveBackendClient.BackendException) t).httpStatus
                                    : 0;
                            String msg = t.getMessage() != null && !t.getMessage().trim().isEmpty()
                                    ? t.getMessage().trim()
                                    : "Failed to mark all as read.";
                            EveErrorReporter.reportAsyncFailure(TAG, "markAllRead", msg, status);
                            AndroidUtilities.runOnUIThread(() -> {
                                markingAll = false;
                                if (!destroyed && BulletinFactory.canShowBulletin(EveStudentNotificationsFragment.this)) {
                                    BulletinFactory.of(EveStudentNotificationsFragment.this)
                                            .createErrorBulletin(msg)
                                            .show();
                                }
                            });
                        }
                    });
                }
        );
    }

    private boolean containsNotificationId(@NonNull String id) {
        if (id.isEmpty()) {
            return false;
        }
        for (NotificationItem existing : notifications) {
            if (id.equals(existing.id)) {
                return true;
            }
        }
        return false;
    }

    private void syncChromeState() {
        if (simpleActionBar != null) {
            if (loading && notifications.isEmpty()) {
                simpleActionBar.setSubtitle("Loading updates...");
            } else if (!errorText.isEmpty() && notifications.isEmpty()) {
                simpleActionBar.setSubtitle("Unable to sync");
            } else if (unreadCount > 0) {
                simpleActionBar.setSubtitle(unreadCount + (unreadCount == 1 ? " unread update" : " unread updates"));
            } else if (notifications.isEmpty()) {
                simpleActionBar.setSubtitle("No updates yet");
            } else {
                simpleActionBar.setSubtitle("All caught up");
            }
        }
        if (markAllMenuItem != null) {
            markAllMenuItem.setVisibility(unreadCount > 0 ? View.VISIBLE : View.GONE);
        }
        if (chrome == null) {
            return;
        }
        if (!loading && notifications.isEmpty()) {
            if (!errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Notifications", errorText, this::loadFirstPage);
            } else {
                chrome.showEmptyState(
                        "No Notifications Yet",
                        "Updates about your reported questions, exam alerts, and results will appear here.",
                        StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                        "Refresh",
                        this::loadFirstPage
                );
            }
        } else {
            chrome.hideEmptyState();
        }
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (loading && notifications.isEmpty()) {
            for (int i = 0; i < 4; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (!errorText.isEmpty() && notifications.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top,
                    IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Notifications",
                    errorText,
                    "Retry"
            ));
            return;
        }

        if (notifications.isEmpty()) {
            return;
        }

        items.add(UItem.asHeader(unreadCount > 0 ? ("Updates \u2022 " + unreadCount + " Unread") : "Updates"));
        for (int i = 0; i < notifications.size(); i++) {
            NotificationItem item = notifications.get(i);
            String title = !item.title.isEmpty() ? item.title : "EVE Update";
            String ts = formatIstTimestamp(item.createdAt);
            StringBuilder sub = new StringBuilder();
            if (!item.body.isEmpty()) {
                sub.append(item.body);
            }
            if (!ts.isEmpty()) {
                if (sub.length() > 0) {
                    sub.append("\n");
                }
                sub.append(ts);
            }
            boolean unread = !item.isRead;
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_ITEM_ID + i,
                    unread ? IconBackgroundColors.BLUE.top : IconBackgroundColors.GRAY.top,
                    unread ? IconBackgroundColors.BLUE.bottom : IconBackgroundColors.GRAY.bottom,
                    R.drawable.msg_notifications,
                    title,
                    sub.toString(),
                    unread ? "NEW" : null
            ));
        }

        if (hasMore && !nextCursor.isEmpty()) {
            items.add(UItem.asShadow(null));
            items.add(UItem.asButton(
                    ID_LOAD_MORE,
                    R.drawable.msg_retry,
                    loadingMore ? "Loading older updates..." : "Load Older Notifications"
            ).accent());
        } else {
            items.add(UItem.asShadow("Saved question-resolution and exam updates appear here even if push alerts were missed."));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) {
            return;
        }
        if (item.id == ID_RETRY) {
            loadFirstPage();
            return;
        }
        if (item.id == ID_LOAD_MORE) {
            loadNextPage();
            return;
        }
        int idx = item.id - BASE_ITEM_ID;
        if (idx >= 0 && idx < notifications.size()) {
            NotificationItem n = notifications.get(idx);
            if (!n.isRead) {
                markSingleRead(n);
            }
            showNotificationDetailDialog(n);
        }
    }

    private void showNotificationDetailDialog(@NonNull NotificationItem item) {
        Activity act = getParentActivity();
        if (act == null) {
            return;
        }
        Theme.ResourcesProvider rp = getResourceProvider();
        String title = !item.title.isEmpty() ? item.title : "EVE Update";
        StringBuilder msg = new StringBuilder();
        if (!item.body.isEmpty()) {
            msg.append(item.body);
        } else {
            msg.append("No additional details.");
        }
        String ts = formatIstAbsolute(item.createdAt);
        if (!ts.isEmpty()) {
            msg.append("\n\n").append(ts);
        }
        new AlertDialog.Builder(act, rp)
                .setTitle(title)
                .setMessage(msg.toString())
                .setPositiveButton("Close", null)
                .show();
    }

    @NonNull
    public static PageResult parsePageResponse(@Nullable JSONObject root) {
        List<NotificationItem> list = new ArrayList<>();
        if (root == null) {
            return new PageResult(list, 0, "", false);
        }
        JSONArray arr = root.optJSONArray("data");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                String id = o.optString("id", "").trim();
                String kind = o.optString("kind", o.optString("type", "system")).trim();
                String title = o.optString("title", "").trim();
                String body = o.optString("body", "").trim();
                if (body.isEmpty()) {
                    body = o.optString("message", "").trim();
                }
                String examId = o.isNull("examId") ? "" : o.optString("examId", "").trim();
                String questionId = o.isNull("questionId") ? "" : o.optString("questionId", "").trim();
                String reportGroupKey = o.isNull("reportGroupKey") ? "" : o.optString("reportGroupKey", "").trim();
                boolean isRead = o.optBoolean("isRead", o.optInt("is_read", 0) != 0);
                long readAt = o.isNull("readAt") ? 0L : o.optLong("readAt", 0L);
                long createdAt = o.optLong("createdAt", o.optLong("created_at", 0L));
                list.add(new NotificationItem(
                        id, kind, title, body, examId, questionId, reportGroupKey, isRead, readAt, createdAt
                ));
            }
        }
        int unread = root.optInt("unreadCount", 0);
        String cursor = root.isNull("nextCursor") ? "" : root.optString("nextCursor", "").trim();
        boolean more = root.optBoolean("hasMore", !cursor.isEmpty());
        return new PageResult(list, unread, cursor, more);
    }

    @NonNull
    public static String formatIstTimestamp(long epochMs) {
        if (epochMs <= 0L) {
            return "";
        }
        long diffMs = System.currentTimeMillis() - epochMs;
        if (diffMs >= 0L && diffMs < 60_000L) {
            return "Just now";
        }
        if (diffMs >= 0L && diffMs < 3_600_000L) {
            long mins = Math.max(1L, diffMs / 60_000L);
            return mins + "m ago";
        }
        if (diffMs >= 0L && diffMs < 86_400_000L) {
            long hrs = Math.max(1L, diffMs / 3_600_000L);
            return hrs + "h ago";
        }
        return formatIstAbsolute(epochMs);
    }

    @NonNull
    private static String formatIstAbsolute(long epochMs) {
        if (epochMs <= 0L) {
            return "";
        }
        SimpleDateFormat sdf = new SimpleDateFormat("dd MMM yyyy, hh:mm a 'IST'", Locale.US);
        sdf.setTimeZone(IST);
        return sdf.format(new Date(epochMs));
    }
}
