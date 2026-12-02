/*
 * Copyright (C) 2026 Eve
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 */

package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.ChatActivity;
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
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.rooms.EveVirtualPeerRegistry;

import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Telegram Admin Rooms & Groups Manager (channels, study groups, DMs, slow mode,
 * permissions, timed mutes, invite links, and recent admin log). Zero UI debt added.
 */
public class EveAdminRoomsFragment extends BaseFragment {

    private static final int MENU_CREATE = 1;
    private static final int MENU_SEARCH = 2;

    private static final int ID_CREATE_ROOM = 101;
    private static final int ID_RETRY = 102;
    private static final int BASE_ROOM_ID = 1000;

    private static final int[] SLOW_MODE_VALUES = {0, 10, 30, 60, 300, 900, 3600};
    private static final String[] SLOW_MODE_LABELS = {"Off", "10s", "30s", "1m", "5m", "15m", "1h"};

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final EveBackendClient api = new EveBackendClient();
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);

    private EveAdminUiChrome.Chrome chrome;
    private UniversalRecyclerView listView;
    private List<EveVirtualPeerRegistry.RoomDescriptor> rooms = Collections.emptyList();
    private final List<EveVirtualPeerRegistry.RoomDescriptor> filteredRooms = new ArrayList<>();
    private String searchQuery = "";
    private boolean loading = true;
    private boolean destroyed = false;
    private String errorText = "";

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
        Theme.ResourcesProvider rp = getResourceProvider();

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                rp,
                "Rooms & Groups",
                "Channels, study groups, permissions & invites",
                true,
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == MENU_CREATE) {
                            openCreateRoomDialog();
                        }
                    }
                },
                null);
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            menu.addItem(MENU_CREATE, R.drawable.msg_add, rp);
            EveAdminUiChrome.attachSearchItem(
                    simpleActionBar,
                    menu,
                    MENU_SEARCH,
                    "Search rooms & groups",
                    rp,
                    new EveAdminUiChrome.SearchQueryListener() {
                        @Override
                        public void onQueryChanged(@NonNull String query) {
                            searchQuery = query;
                            refreshList();
                        }

                        @Override
                        public void onSearchClosed() {
                            searchQuery = "";
                            refreshList();
                        }
                    });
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
        autoSync.onDestroy();
        super.onFragmentDestroy();
    }

    private void reload() {
        if (destroyed) return;
        loading = rooms.isEmpty();
        errorText = "";
        refreshList();
        EveAdminRepository.ResultCallback<List<EveVirtualPeerRegistry.RoomDescriptor>> cb =
                new EveAdminRepository.ResultCallback<List<EveVirtualPeerRegistry.RoomDescriptor>>() {
                    @Override
                    public void onSuccess(List<EveVirtualPeerRegistry.RoomDescriptor> data) {
                        if (destroyed) return;
                        loading = false;
                        rooms = data != null ? data : Collections.emptyList();
                        for (EveVirtualPeerRegistry.RoomDescriptor r : rooms) {
                            EveVirtualPeerRegistry.registerVirtualRoom(currentAccount, r);
                        }
                        refreshList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        errorText = message != null ? message : "Failed to load rooms";
                        EveErrorReporter.reportAsyncFailure("EveAdminRoomsFragment", "reload", errorText, httpStatus);
                        refreshList();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            JSONObject root = api.getJsonRoot("/api/rooms", token);
            JSONArray arr = root.optJSONArray("data");
            List<EveVirtualPeerRegistry.RoomDescriptor> parsed = new ArrayList<>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject obj = arr.optJSONObject(i);
                    if (obj != null) {
                        parsed.add(EveVirtualPeerRegistry.RoomDescriptor.fromJson(obj));
                    }
                }
            }
            repo.postSuccess(cb, parsed);
        });
    }

    private void refreshList() {
        if (destroyed || listView == null || listView.adapter == null) return;
        if (!loading && !errorText.isEmpty() && rooms.isEmpty() && chrome != null) {
            chrome.showErrorState("Couldn't Load Rooms", errorText, this::reload);
            return;
        }
        if (chrome != null) {
            chrome.hideEmptyState();
        }
        filteredRooms.clear();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        for (EveVirtualPeerRegistry.RoomDescriptor r : rooms) {
            if (q.isEmpty()
                    || r.title.toLowerCase(Locale.US).contains(q)
                    || r.roomType.toLowerCase(Locale.US).contains(q)
                    || r.id.toLowerCase(Locale.US).contains(q)) {
                filteredRooms.add(r);
            }
        }
        listView.adapter.update(true);
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        items.add(UItem.asHeader("Actions"));
        items.add(UItem.asButton(ID_CREATE_ROOM, R.drawable.msg_add, "Create Group / Channel / Direct Room"));
        items.add(UItem.asShadow("Channels are admin-broadcast feeds with optional comments. Groups allow member chat, permissions, slow mode & invite links."));

        items.add(UItem.asHeader("Rooms (" + filteredRooms.size() + ")"));
        if (loading) {
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            items.add(UItem.asShadow(null));
            return;
        }
        if (filteredRooms.isEmpty()) {
            if (!errorText.isEmpty()) {
                items.add(UItem.asButton(ID_RETRY, R.drawable.msg_retry, "Retry Loading Rooms"));
            }
            items.add(UItem.asShadow(searchQuery.isEmpty()
                    ? "No rooms found yet."
                    : "No rooms matching \"" + searchQuery + "\"."));
            return;
        }

        for (int i = 0; i < filteredRooms.size(); i++) {
            EveVirtualPeerRegistry.RoomDescriptor r = filteredRooms.get(i);
            IconBackgroundColors iconBg = "channel".equals(r.roomType)
                    ? IconBackgroundColors.BLUE
                    : ("direct".equals(r.roomType) ? IconBackgroundColors.PURPLE : IconBackgroundColors.GREEN);
            int iconRes = "channel".equals(r.roomType)
                    ? R.drawable.msg_channel
                    : ("direct".equals(r.roomType) ? R.drawable.msg_secret : R.drawable.msg_groups);
            StringBuilder sub = new StringBuilder();
            sub.append(formatRoomType(r.roomType));
            sub.append(" \u2022 ").append(r.memberCount).append(" members");
            if (r.slowModeSeconds > 0) {
                sub.append(" \u2022 Slow ").append(formatSlowMode(r.slowModeSeconds));
            }
            if (r.commentsEnabled) {
                sub.append(" \u2022 Comments ON");
            }
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_ROOM_ID + i,
                    iconBg.top, iconBg.bottom,
                    iconRes,
                    r.title,
                    sub.toString(),
                    r.pinnedMsgId > 0 ? "Pinned" : null));
        }
        items.add(UItem.asShadow("Tap any room to open it in Telegram Chat, edit permissions, manage members, mute users, or generate invite links."));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_CREATE_ROOM) {
            openCreateRoomDialog();
            return;
        }
        if (item.id == ID_RETRY) {
            reload();
            return;
        }
        int idx = item.id - BASE_ROOM_ID;
        if (idx >= 0 && idx < filteredRooms.size()) {
            openRoomActions(filteredRooms.get(idx));
        }
    }

    private void openRoomActions(@NonNull EveVirtualPeerRegistry.RoomDescriptor room) {
        boolean isDefaultAnnouncements = EveVirtualPeerRegistry.ANNOUNCEMENTS_ROOM_ID.equals(room.id);
        ArrayList<CharSequence> labels = new ArrayList<>();
        ArrayList<Integer> icons = new ArrayList<>();
        labels.add("Open in Chat");
        icons.add(R.drawable.msg_openin);
        labels.add("Edit Info, Slow Mode & Comments");
        icons.add(R.drawable.msg_edit);
        labels.add("Default Permissions");
        icons.add(R.drawable.msg_permissions);
        labels.add("Members, Roles & Mute");
        icons.add(R.drawable.msg_groups);
        labels.add("Invite Links");
        icons.add(R.drawable.msg_link2);
        labels.add("Recent Actions (Admin Log)");
        icons.add(R.drawable.msg_log);
        if (!isDefaultAnnouncements) {
            labels.add("Delete Room");
            icons.add(R.drawable.msg_delete);
        }

        int[] iconArr = new int[icons.size()];
        boolean[] destructive = new boolean[icons.size()];
        for (int i = 0; i < icons.size(); i++) {
            iconArr[i] = icons.get(i);
            destructive[i] = !isDefaultAnnouncements && i == icons.size() - 1;
        }

        EveAdminDialogUi.showIconActionSheet(
                this,
                room.title + " (" + formatRoomType(room.roomType) + ")",
                labels.toArray(new CharSequence[0]),
                iconArr,
                destructive,
                which -> {
                    switch (which) {
                        case 0:
                            openRoomInChat(room);
                            break;
                        case 1:
                            openEditRoomDialog(room);
                            break;
                        case 2:
                            openPermissionsDialog(room);
                            break;
                        case 3:
                            loadAndShowMembers(room);
                            break;
                        case 4:
                            loadAndShowInvites(room);
                            break;
                        case 5:
                            loadAndShowAdminLog(room);
                            break;
                        case 6:
                            if (!isDefaultAnnouncements) {
                                confirmDeleteRoom(room);
                            }
                            break;
                        default:
                            break;
                    }
                });
    }

    private void openRoomInChat(@NonNull EveVirtualPeerRegistry.RoomDescriptor room) {
        if (destroyed || getParentActivity() == null) return;
        EveVirtualPeerRegistry.registerVirtualRoom(currentAccount, room);
        presentFragment(new ChatActivity(EveVirtualPeerRegistry.buildVirtualRoomChatArgs(room)));
    }

    private void openCreateRoomDialog() {
        if (destroyed || getParentActivity() == null) return;
        Context ctx = getParentActivity();
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout container = new LinearLayout(ctx);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(20), dp(10), dp(20), dp(8));

        EditTextBoldCursor titleInput = createDialogInput(ctx, "Room Title (e.g. SSC CGL Study Group)", "", rp);
        container.addView(titleInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 42, 0, 0, 0, 10));

        EditTextBoldCursor descInput = createDialogInput(ctx, "Description (optional)", "", rp);
        container.addView(descInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 42, 0, 0, 0, 10));

        EditTextBoldCursor memberUidsInput = createDialogInput(ctx, "Direct / Initial Member UIDs (comma separated, optional)", "", rp);
        container.addView(memberUidsInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 42, 0, 0, 0, 12));

        final String[] selectedType = {"group"};
        final int[] slowModeIdx = {0};
        final boolean[] commentsEnabled = {true};

        TextCheckCell typeCycleCell = new TextCheckCell(ctx, rp);
        typeCycleCell.setTextAndValueAndCheck("Room Type: Group", "Tap to cycle: Group / Channel / Direct", true, true, true);
        typeCycleCell.setOnClickListener(v -> {
            if ("group".equals(selectedType[0])) {
                selectedType[0] = "channel";
                typeCycleCell.setTextAndValueAndCheck("Room Type: Channel", "Admin broadcast feed", false, true, true);
            } else if ("channel".equals(selectedType[0])) {
                selectedType[0] = "direct";
                typeCycleCell.setTextAndValueAndCheck("Room Type: Direct", "Private member-only room", false, true, true);
            } else {
                selectedType[0] = "group";
                typeCycleCell.setTextAndValueAndCheck("Room Type: Group", "Tap to cycle: Group / Channel / Direct", true, true, true);
            }
        });
        container.addView(typeCycleCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextCheckCell slowCycleCell = new TextCheckCell(ctx, rp);
        slowCycleCell.setTextAndValueAndCheck("Slow Mode: Off", "Tap to cycle interval", false, true, true);
        slowCycleCell.setOnClickListener(v -> {
            slowModeIdx[0] = (slowModeIdx[0] + 1) % SLOW_MODE_VALUES.length;
            slowCycleCell.setTextAndValueAndCheck(
                    "Slow Mode: " + SLOW_MODE_LABELS[slowModeIdx[0]],
                    "Tap to cycle interval",
                    SLOW_MODE_VALUES[slowModeIdx[0]] > 0,
                    true,
                    true);
        });
        container.addView(slowCycleCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextCheckCell commentsCell = new TextCheckCell(ctx, rp);
        commentsCell.setTextAndCheck("Enable Comments on Posts", true, false);
        commentsCell.setOnClickListener(v -> {
            commentsEnabled[0] = !commentsEnabled[0];
            commentsCell.setChecked(commentsEnabled[0]);
        });
        container.addView(commentsCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(ctx);
        scroll.addView(container);

        AlertDialog dialog = new AlertDialog.Builder(ctx, rp)
                .setTitle("Create Room")
                .setView(scroll)
                .setPositiveButton("Create", (d, w) -> {
                    String title = titleInput.getText().toString().trim();
                    if (title.isEmpty()) {
                        showBulletinError("Room title is required");
                        return;
                    }
                    String desc = descInput.getText().toString().trim();
                    String rawUids = memberUidsInput.getText().toString().trim();
                    createRoomRequest(title, desc, selectedType[0], SLOW_MODE_VALUES[slowModeIdx[0]], commentsEnabled[0], rawUids);
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        showDialog(dialog);
    }

    private void createRoomRequest(
            @NonNull String title,
            @NonNull String description,
            @NonNull String roomType,
            int slowModeSeconds,
            boolean commentsEnabled,
            @NonNull String rawMemberUids) {
        EveAdminRepository.ResultCallback<EveVirtualPeerRegistry.RoomDescriptor> cb =
                new EveAdminRepository.ResultCallback<EveVirtualPeerRegistry.RoomDescriptor>() {
                    @Override
                    public void onSuccess(EveVirtualPeerRegistry.RoomDescriptor created) {
                        if (destroyed) return;
                        showBulletinSuccess("Room created: " + created.title);
                        reload();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        showBulletinError(message != null ? message : "Failed to create room");
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            try {
                JSONObject body = new JSONObject();
                body.put("roomType", roomType);
                body.put("title", title);
                body.put("description", description);
                body.put("slowModeSeconds", slowModeSeconds);
                body.put("commentsEnabled", commentsEnabled);
                if (!rawMemberUids.isEmpty()) {
                    JSONArray arr = new JSONArray();
                    for (String part : rawMemberUids.split(",")) {
                        String u = part.trim();
                        if (!u.isEmpty()) arr.put(u);
                    }
                    if (arr.length() > 0) {
                        body.put("memberUserIds", arr);
                    }
                }
                JSONObject res = api.postJsonRoot("/api/rooms", token, body);
                JSONObject data = res.optJSONObject("data");
                repo.postSuccess(cb, data != null ? EveVirtualPeerRegistry.RoomDescriptor.fromJson(data) : null);
            } catch (EveBackendClient.BackendException be) {
                throw be;
            } catch (Exception e) {
                throw new EveBackendClient.BackendException(0, "/api/rooms", "", EveBackendClient.ErrorKind.INVALID_RESPONSE, e.getMessage());
            }
        });
    }

    private void openEditRoomDialog(@NonNull EveVirtualPeerRegistry.RoomDescriptor room) {
        if (destroyed || getParentActivity() == null) return;
        Context ctx = getParentActivity();
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout container = new LinearLayout(ctx);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(20), dp(10), dp(20), dp(8));

        EditTextBoldCursor titleInput = createDialogInput(ctx, "Room Title", room.title, rp);
        container.addView(titleInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 42, 0, 0, 0, 10));

        EditTextBoldCursor descInput = createDialogInput(ctx, "Description", room.description, rp);
        container.addView(descInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 42, 0, 0, 0, 12));

        final int[] slowIdx = {0};
        for (int i = 0; i < SLOW_MODE_VALUES.length; i++) {
            if (SLOW_MODE_VALUES[i] == room.slowModeSeconds) {
                slowIdx[0] = i;
                break;
            }
        }
        final boolean[] comments = {room.commentsEnabled};

        TextCheckCell slowCell = new TextCheckCell(ctx, rp);
        slowCell.setTextAndValueAndCheck(
                "Slow Mode: " + SLOW_MODE_LABELS[slowIdx[0]],
                "Tap to cycle cooldown",
                SLOW_MODE_VALUES[slowIdx[0]] > 0,
                true,
                true);
        slowCell.setOnClickListener(v -> {
            slowIdx[0] = (slowIdx[0] + 1) % SLOW_MODE_VALUES.length;
            slowCell.setTextAndValueAndCheck(
                    "Slow Mode: " + SLOW_MODE_LABELS[slowIdx[0]],
                    "Tap to cycle cooldown",
                    SLOW_MODE_VALUES[slowIdx[0]] > 0,
                    true,
                    true);
        });
        container.addView(slowCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextCheckCell commentsCell = new TextCheckCell(ctx, rp);
        commentsCell.setTextAndCheck("Enable Comments Thread", comments[0], false);
        commentsCell.setOnClickListener(v -> {
            comments[0] = !comments[0];
            commentsCell.setChecked(comments[0]);
        });
        container.addView(commentsCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog dialog = new AlertDialog.Builder(ctx, rp)
                .setTitle("Edit " + room.title)
                .setView(container)
                .setPositiveButton("Save", (d, w) -> {
                    String nextTitle = titleInput.getText().toString().trim();
                    if (nextTitle.isEmpty()) nextTitle = room.title;
                    String nextDesc = descInput.getText().toString().trim();
                    updateRoomFields(room.id, nextTitle, nextDesc, SLOW_MODE_VALUES[slowIdx[0]], comments[0], null);
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        showDialog(dialog);
    }

    private void openPermissionsDialog(@NonNull EveVirtualPeerRegistry.RoomDescriptor room) {
        if (destroyed || getParentActivity() == null) return;
        Context ctx = getParentActivity();
        Theme.ResourcesProvider rp = getResourceProvider();

        final boolean[] flags = new boolean[]{
                room.permissions.canSendMessages,
                room.permissions.canSendMedia,
                room.permissions.canSendPolls,
                room.permissions.canPinMessages,
                room.permissions.canInviteUsers
        };
        String[] labels = {
                "Can Send Messages",
                "Can Send Media & Stickers",
                "Can Send Polls",
                "Can Pin Messages",
                "Can Invite Users"
        };

        LinearLayout container = new LinearLayout(ctx);
        container.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextCheckCell cell = new TextCheckCell(ctx, rp);
            cell.setTextAndCheck(labels[i], flags[i], i < labels.length - 1);
            cell.setOnClickListener(v -> {
                flags[idx] = !flags[idx];
                cell.setChecked(flags[idx]);
            });
            container.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        AlertDialog dialog = new AlertDialog.Builder(ctx, rp)
                .setTitle("Default Member Permissions")
                .setView(container)
                .setPositiveButton("Apply", (d, w) -> {
                    try {
                        JSONObject perms = new JSONObject();
                        perms.put("canSendMessages", flags[0]);
                        perms.put("canSendMedia", flags[1]);
                        perms.put("canSendPolls", flags[2]);
                        perms.put("canPinMessages", flags[3]);
                        perms.put("canInviteUsers", flags[4]);
                        updateRoomFields(room.id, null, null, null, null, perms);
                    } catch (Exception ignored) {
                    }
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        showDialog(dialog);
    }

    private void updateRoomFields(
            @NonNull String roomId,
            @Nullable String title,
            @Nullable String description,
            @Nullable Integer slowModeSeconds,
            @Nullable Boolean commentsEnabled,
            @Nullable JSONObject defaultPermissions) {
        EveAdminRepository.ResultCallback<EveVirtualPeerRegistry.RoomDescriptor> cb =
                new EveAdminRepository.ResultCallback<EveVirtualPeerRegistry.RoomDescriptor>() {
                    @Override
                    public void onSuccess(EveVirtualPeerRegistry.RoomDescriptor data) {
                        if (destroyed) return;
                        showBulletinSuccess("Room updated");
                        reload();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        showBulletinError(message != null ? message : "Update failed");
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            try {
                JSONObject body = new JSONObject();
                if (title != null) body.put("title", title);
                if (description != null) body.put("description", description);
                if (slowModeSeconds != null) body.put("slowModeSeconds", slowModeSeconds);
                if (commentsEnabled != null) body.put("commentsEnabled", commentsEnabled);
                if (defaultPermissions != null) body.put("defaultPermissions", defaultPermissions);
                JSONObject res = api.putJsonRoot("/api/rooms/" + encode(roomId), token, body);
                JSONObject data = res.optJSONObject("data");
                repo.postSuccess(cb, data != null ? EveVirtualPeerRegistry.RoomDescriptor.fromJson(data) : null);
            } catch (EveBackendClient.BackendException be) {
                throw be;
            } catch (Exception e) {
                throw new EveBackendClient.BackendException(0, "/api/rooms", "", EveBackendClient.ErrorKind.INVALID_RESPONSE, e.getMessage());
            }
        });
    }

    private void loadAndShowMembers(@NonNull EveVirtualPeerRegistry.RoomDescriptor room) {
        EveAdminRepository.ResultCallback<JSONArray> cb = new EveAdminRepository.ResultCallback<JSONArray>() {
            @Override
            public void onSuccess(JSONArray members) {
                if (destroyed || getParentActivity() == null) return;
                if (members == null || members.length() == 0) {
                    EveAdminDialogUi.showTextDialog(EveAdminRoomsFragment.this, "Members", "No explicit member overrides recorded yet. Users join via invite links or posting in open groups.");
                    return;
                }
                List<String> uids = new ArrayList<>();
                List<String> names = new ArrayList<>();
                List<CharSequence> labels = new ArrayList<>();
                int[] icons = new int[members.length()];
                for (int i = 0; i < members.length(); i++) {
                    JSONObject m = members.optJSONObject(i);
                    if (m == null) continue;
                    String uid = m.optString("userId", "");
                    String name = m.optString("displayName", uid);
                    String role = m.optString("role", "member");
                    long mutedUntil = m.optLong("mutedUntil", 0L);
                    String statusSuffix = mutedUntil > System.currentTimeMillis() ? " [Muted]" : "";
                    uids.add(uid);
                    names.add(name);
                    labels.add(name + " (" + role + ")" + statusSuffix);
                    icons[uids.size() - 1] = "banned".equals(role) ? R.drawable.msg_block : R.drawable.msg_contact;
                }
                int count = uids.size();
                if (count == 0) return;
                int[] trimmedIcons = new int[count];
                System.arraycopy(icons, 0, trimmedIcons, 0, count);
                EveAdminDialogUi.showIconActionSheet(
                        EveAdminRoomsFragment.this,
                        "Members (" + count + ")",
                        labels.toArray(new CharSequence[0]),
                        trimmedIcons,
                        which -> {
                            if (which >= 0 && which < uids.size()) {
                                openMemberModerationSheet(room, uids.get(which), names.get(which));
                            }
                        });
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (!destroyed) showBulletinError(message != null ? message : "Could not load members");
            }
        };
        repo.runWithAdminToken(cb, token -> {
            JSONObject root = api.getJsonRoot("/api/rooms/" + encode(room.id) + "/members", token);
            repo.postSuccess(cb, root.optJSONArray("data"));
        });
    }

    private void openMemberModerationSheet(
            @NonNull EveVirtualPeerRegistry.RoomDescriptor room,
            @NonNull String targetUid,
            @NonNull String displayName) {
        CharSequence[] actions = {
                "Promote to Room Admin",
                "Demote to Member",
                "Mute for 1 Hour",
                "Mute for 24 Hours",
                "Unmute Member",
                "Ban from Room",
                "Remove Member"
        };
        int[] icons = {
                R.drawable.msg_admins,
                R.drawable.msg_contact,
                R.drawable.msg_mute,
                R.drawable.msg_mute,
                R.drawable.msg_unmute,
                R.drawable.msg_block,
                R.drawable.msg_delete
        };
        boolean[] destructive = {false, false, false, false, false, true, true};
        EveAdminDialogUi.showIconActionSheet(
                this,
                displayName,
                actions,
                icons,
                destructive,
                which -> {
                    switch (which) {
                        case 0:
                            updateMemberRole(room.id, targetUid, "admin");
                            break;
                        case 1:
                            updateMemberRole(room.id, targetUid, "member");
                            break;
                        case 2:
                            muteMember(room.id, targetUid, 3600);
                            break;
                        case 3:
                            muteMember(room.id, targetUid, 86400);
                            break;
                        case 4:
                            muteMember(room.id, targetUid, 0);
                            break;
                        case 5:
                            updateMemberRole(room.id, targetUid, "banned");
                            break;
                        case 6:
                            removeMember(room.id, targetUid);
                            break;
                        default:
                            break;
                    }
                });
    }

    private void updateMemberRole(@NonNull String roomId, @NonNull String targetUid, @NonNull String role) {
        EveAdminRepository.ResultCallback<Boolean> cb = simpleToastCallback("Member updated: " + role);
        repo.runWithAdminToken(cb, token -> {
            try {
                JSONObject body = new JSONObject().put("role", role);
                api.putJsonRoot("/api/rooms/" + encode(roomId) + "/members/" + encode(targetUid), token, body);
                repo.postSuccess(cb, true);
            } catch (EveBackendClient.BackendException be) {
                throw be;
            } catch (Exception e) {
                throw new EveBackendClient.BackendException(0, "/members", "", EveBackendClient.ErrorKind.INVALID_RESPONSE, e.getMessage());
            }
        });
    }

    private void muteMember(@NonNull String roomId, @NonNull String targetUid, int durationSeconds) {
        EveAdminRepository.ResultCallback<Boolean> cb = simpleToastCallback(
                durationSeconds > 0 ? "Member muted" : "Member unmuted");
        repo.runWithAdminToken(cb, token -> {
            try {
                JSONObject body = new JSONObject().put("durationSeconds", durationSeconds);
                api.postJsonRoot("/api/rooms/" + encode(roomId) + "/members/" + encode(targetUid) + "/mute", token, body);
                repo.postSuccess(cb, true);
            } catch (EveBackendClient.BackendException be) {
                throw be;
            } catch (Exception e) {
                throw new EveBackendClient.BackendException(0, "/mute", "", EveBackendClient.ErrorKind.INVALID_RESPONSE, e.getMessage());
            }
        });
    }

    private void removeMember(@NonNull String roomId, @NonNull String targetUid) {
        EveAdminRepository.ResultCallback<Boolean> cb = simpleToastCallback("Member removed");
        repo.runWithAdminToken(cb, token -> {
            api.deleteJsonRoot("/api/rooms/" + encode(roomId) + "/members/" + encode(targetUid), token);
            repo.postSuccess(cb, true);
        });
    }

    private void loadAndShowInvites(@NonNull EveVirtualPeerRegistry.RoomDescriptor room) {
        EveAdminRepository.ResultCallback<JSONArray> cb = new EveAdminRepository.ResultCallback<JSONArray>() {
            @Override
            public void onSuccess(JSONArray invites) {
                if (destroyed || getParentActivity() == null) return;
                List<String> codes = new ArrayList<>();
                ArrayList<CharSequence> labels = new ArrayList<>();
                ArrayList<Integer> icons = new ArrayList<>();
                labels.add("+ Create New Invite Link");
                icons.add(R.drawable.msg_add);
                codes.add("");

                if (invites != null) {
                    for (int i = 0; i < invites.length(); i++) {
                        JSONObject inv = invites.optJSONObject(i);
                        if (inv == null) continue;
                        String code = inv.optString("code", "");
                        boolean revoked = inv.optBoolean("revoked", false);
                        int used = inv.optInt("usageCount", 0);
                        int lim = inv.optInt("usageLimit", 0);
                        String stat = revoked ? "Revoked" : (lim > 0 ? (used + "/" + lim + " used") : (used + " used"));
                        codes.add(code);
                        labels.add(code + " (" + stat + ")");
                        icons.add(revoked ? R.drawable.msg_block : R.drawable.msg_link2);
                    }
                }
                int[] iconArr = new int[icons.size()];
                for (int i = 0; i < icons.size(); i++) iconArr[i] = icons.get(i);
                EveAdminDialogUi.showIconActionSheet(
                        EveAdminRoomsFragment.this,
                        "Invite Links",
                        labels.toArray(new CharSequence[0]),
                        iconArr,
                        which -> {
                            if (which == 0) {
                                createInviteCode(room.id);
                            } else if (which > 0 && which < codes.size()) {
                                String code = codes.get(which);
                                openInviteOptions(room.id, code);
                            }
                        });
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (!destroyed) showBulletinError(message != null ? message : "Could not load invites");
            }
        };
        repo.runWithAdminToken(cb, token -> {
            JSONObject root = api.getJsonRoot("/api/rooms/" + encode(room.id) + "/invites", token);
            repo.postSuccess(cb, root.optJSONArray("data"));
        });
    }

    private void createInviteCode(@NonNull String roomId) {
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String code) {
                if (destroyed) return;
                if (!TextUtils.isEmpty(code)) {
                    AndroidUtilities.addToClipboard(code);
                    showBulletinSuccess("Invite code copied: " + code);
                }
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (!destroyed) showBulletinError(message != null ? message : "Could not create invite");
            }
        };
        repo.runWithAdminToken(cb, token -> {
            JSONObject res = api.postJsonRoot("/api/rooms/" + encode(roomId) + "/invites", token, new JSONObject());
            JSONObject data = res.optJSONObject("data");
            repo.postSuccess(cb, data != null ? data.optString("code", "") : "");
        });
    }

    private void openInviteOptions(@NonNull String roomId, @NonNull String code) {
        EveAdminDialogUi.showIconActionSheet(
                this,
                code,
                new CharSequence[]{"Copy Invite Code", "Revoke Invite Link"},
                new int[]{R.drawable.msg_copy, R.drawable.msg_delete},
                new boolean[]{false, true},
                which -> {
                    if (which == 0) {
                        AndroidUtilities.addToClipboard(code);
                        showBulletinSuccess("Copied " + code);
                    } else if (which == 1) {
                        EveAdminRepository.ResultCallback<Boolean> cb = simpleToastCallback("Invite revoked");
                        repo.runWithAdminToken(cb, token -> {
                            api.deleteJsonRoot("/api/rooms/" + encode(roomId) + "/invites/" + encode(code), token);
                            repo.postSuccess(cb, true);
                        });
                    }
                });
    }

    private void loadAndShowAdminLog(@NonNull EveVirtualPeerRegistry.RoomDescriptor room) {
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String formatted) {
                if (!destroyed) {
                    EveAdminDialogUi.showTextDialog(EveAdminRoomsFragment.this, "Recent Actions (" + room.title + ")", formatted);
                }
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (!destroyed) showBulletinError(message != null ? message : "Could not load admin log");
            }
        };
        repo.runWithAdminToken(cb, token -> {
            JSONObject root = api.getJsonRoot("/api/rooms/" + encode(room.id) + "/admin-log?limit=40", token);
            JSONArray arr = root.optJSONArray("data");
            if (arr == null || arr.length() == 0) {
                repo.postSuccess(cb, "No admin actions logged in this room yet.");
                return;
            }
            SimpleDateFormat fmt = new SimpleDateFormat("MMM d, HH:mm", Locale.US);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject e = arr.optJSONObject(i);
                if (e == null) continue;
                String ts = fmt.format(new Date(e.optLong("createdAt", System.currentTimeMillis())));
                sb.append("[").append(ts).append("] ")
                        .append(e.optString("actorName", "Admin")).append(": ")
                        .append(e.optString("action", ""));
                String targetUid = e.optString("targetUserId", "");
                int targetMsg = e.optInt("targetMsgId", 0);
                if (!targetUid.isEmpty()) sb.append(" -> ").append(targetUid);
                if (targetMsg > 0) sb.append(" #").append(targetMsg);
                sb.append("\n");
            }
            repo.postSuccess(cb, sb.toString().trim());
        });
    }

    private void confirmDeleteRoom(@NonNull EveVirtualPeerRegistry.RoomDescriptor room) {
        if (destroyed || getParentActivity() == null) return;
        AlertDialog dialog = new AlertDialog.Builder(getParentActivity(), getResourceProvider())
                .setTitle("Delete Room?")
                .setMessage("Delete \"" + room.title + "\" and all its messages permanently?")
                .setPositiveButton("Delete", (d, w) -> {
                    EveAdminRepository.ResultCallback<Boolean> cb = simpleToastCallback("Room deleted");
                    repo.runWithAdminToken(cb, token -> {
                        api.deleteJsonRoot("/api/rooms/" + encode(room.id), token);
                        repo.postSuccess(cb, true);
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        showDialog(dialog);
        dialog.makeRed(AlertDialog.BUTTON_POSITIVE);
    }

    private EveAdminRepository.ResultCallback<Boolean> simpleToastCallback(@NonNull String successMsg) {
        return new EveAdminRepository.ResultCallback<Boolean>() {
            @Override
            public void onSuccess(Boolean data) {
                if (destroyed) return;
                showBulletinSuccess(successMsg);
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                showBulletinError(message != null ? message : "Operation failed");
            }
        };
    }

    private void showBulletinSuccess(@NonNull String msg) {
        if (!destroyed && getParentActivity() != null && getFragmentView() != null) {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, msg).show();
        }
    }

    private void showBulletinError(@NonNull String msg) {
        if (!destroyed && getParentActivity() != null && getFragmentView() != null) {
            BulletinFactory.of(this).createErrorBulletin(msg).show();
        }
    }

    private static EditTextBoldCursor createDialogInput(
            @NonNull Context context,
            @NonNull String hint,
            @NonNull String initial,
            @Nullable Theme.ResourcesProvider rp) {
        EditTextBoldCursor et = new EditTextBoldCursor(context);
        et.setHint(hint);
        et.setText(initial);
        et.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        et.setSingleLine(true);
        et.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        et.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        et.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, rp));
        et.setLineColors(
                Theme.getColor(Theme.key_windowBackgroundWhiteInputField, rp),
                Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated, rp),
                Theme.getColor(Theme.key_text_RedRegular, rp));
        return et;
    }

    @NonNull
    private static String formatRoomType(@NonNull String type) {
        if ("channel".equals(type)) return "Channel";
        if ("direct".equals(type)) return "Direct";
        return "Group";
    }

    @NonNull
    private static String formatSlowMode(int seconds) {
        for (int i = 0; i < SLOW_MODE_VALUES.length; i++) {
            if (SLOW_MODE_VALUES[i] == seconds) {
                return SLOW_MODE_LABELS[i];
            }
        }
        return seconds + "s";
    }

    @NonNull
    private static String encode(@NonNull String raw) {
        try {
            return URLEncoder.encode(raw, "UTF-8");
        } catch (Exception e) {
            return raw;
        }
    }
}
