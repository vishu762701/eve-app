package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBar;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.eve.exams.EveBannerCardRenderer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Telegram-native Admin Banners, Promotions & Festival Wishes manager.
 */
public class EveAdminBannersFragment extends BaseFragment {

    private static final int MENU_ADD = 1;
    private static final int ID_NEW_BANNER = 100;
    private static final int ID_KILL_BANNERS = 101;
    private static final int ID_KILL_POPUPS = 102;
    private static final int ID_LOADING_EMPTY = 103;
    private static final int BASE_BANNER_ID = 1000;

    private static final int TAB_ALL = 0;
    private static final int TAB_HOME = 1;
    private static final int TAB_POPUPS = 2;
    private static final int TAB_EXAMS = 3;
    private static final int TAB_WISHES = 4;

    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private EveAdminUiChrome.PagerTabs pagerTabs;
    private final EveAdminUiChrome.TransitionRefreshGate refreshGate = new EveAdminUiChrome.TransitionRefreshGate(this::reload);

    private List<EveAdminModels.BannerItem> banners = new ArrayList<>();
    private EveAdminModels.BannerKillSwitches killSwitches = new EveAdminModels.BannerKillSwitches(false, false);
    private long serverNowMs = 0L;
    private int activeTab = TAB_ALL;
    private boolean loading = true;
    private boolean updatingKillSwitches = false;
    private boolean destroyed = false;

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
                "Banners & Promotions",
                "Home, Popups, Exams & Festival Wishes",
                false,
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
                            openCreateBanner();
                        }
                    }
                },
                () -> {
                    if (pagerTabs != null) {
                        pagerTabs.updateColors();
                    }
                }
        );
        pagerTabs = EveAdminUiChrome.attachViewPagerTabs(
                this,
                context,
                chrome,
                simpleActionBar,
                getResourceProvider(),
                false,
                Theme.key_windowBackgroundWhite,
                new String[] { "All", "Home", "Popups", "Exams", "Wishes" },
                activeTab,
                this::fillTabItems,
                (tabIdx, item, view, pos, x, y) -> {
                    activeTab = tabIdx;
                    listView = pagerTabs.getActiveListView();
                    onClick(item, view, pos, x, y);
                },
                (tabIdx, item, view, pos, x, y) -> {
                    activeTab = tabIdx;
                    listView = pagerTabs.getActiveListView();
                    return onLongClick(item, view, pos, x, y);
                },
                tabIndex -> {
                    if (tabIndex != null && tabIndex >= TAB_ALL && tabIndex <= TAB_WISHES) {
                        activeTab = tabIndex;
                        listView = pagerTabs.getActiveListView();
                        updateSubtitle();
                        applyFilter();
                    }
                }
        );
        listView = pagerTabs.getActiveListView();
        for (int i = 0; i < pagerTabs.listViews.length; i++) {
            UniversalRecyclerView lv = pagerTabs.listViews[i];
            if (lv != null) {
                lv.setReorderLongPressEnabled(i != TAB_WISHES);
                lv.listenReorder(this::handleBannerReorder);
            }
        }

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            menu.addItem(MENU_ADD, R.drawable.msg_add);
        }

        fragmentView = chrome.rootView;
        refreshGate.scheduleAfterCreate(this);
        return fragmentView;
    }

    @Override
    public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        refreshGate.onTransitionAnimationEnd(isOpen, backward);
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        refreshGate.cancel();
        super.onFragmentDestroy();
    }

    private void openCreateBanner() {
        String defaultPlacement = EveAdminModels.BannerItem.PLACEMENT_HOME;
        String defaultKind = EveAdminModels.BannerItem.KIND_MEDIA;
        if (activeTab == TAB_POPUPS) {
            defaultPlacement = EveAdminModels.BannerItem.PLACEMENT_POPUP;
        } else if (activeTab == TAB_EXAMS) {
            defaultPlacement = EveAdminModels.BannerItem.PLACEMENT_EXAM;
        } else if (activeTab == TAB_WISHES) {
            defaultPlacement = EveAdminModels.BannerItem.PLACEMENT_POPUP;
            defaultKind = EveAdminModels.BannerItem.KIND_STICKER_WISH;
        }
        EveAdminUiChrome.safePresentFragment(
                this,
                new EveAdminBannerEditorFragment(null, false, defaultPlacement, defaultKind, this::reload)
        );
    }

    public void reload() {
        if (destroyed) return;
        loading = banners.isEmpty();
        applyFilter();
        EveAdminRepository repo = EveAdminRepository.getInstance();
        EveAdminRepository.ResultCallback<EveAdminModels.BannersManageResult> callback =
                new EveAdminRepository.ResultCallback<EveAdminModels.BannersManageResult>() {
                    @Override
                    public void onSuccess(EveAdminModels.BannersManageResult data) {
                        if (destroyed) return;
                        loading = false;
                        banners = data != null ? new ArrayList<>(data.banners) : new ArrayList<>();
                        killSwitches = data != null && data.killSwitches != null
                                ? data.killSwitches
                                : new EveAdminModels.BannerKillSwitches(false, false);
                        serverNowMs = data != null && data.serverNowMs > 0L ? data.serverNowMs : System.currentTimeMillis();
                        updateSubtitle();
                        applyFilter();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        applyFilter();
                        String errorText = message != null ? message : "Failed to load banners";
                        EveErrorReporter.reportAsyncFailure("EveAdminBannersFragment", "loadBanners", errorText, httpStatus);
                        if (getParentActivity() != null) {
                            BulletinFactory.of(EveAdminBannersFragment.this).createErrorBulletin(errorText).show();
                        }
                    }
                };
        repo.runWithAdminToken(callback, token -> {
            EveAdminModels.BannersManageResult result = repo.fetchBannersManageResult(token);
            repo.postSuccess(callback, result);
        });
    }

    private long effectiveNowMs() {
        return serverNowMs > 0L ? serverNowMs : System.currentTimeMillis();
    }

    private void updateSubtitle() {
        if (simpleActionBar == null) return;
        int total = banners.size();
        long now = effectiveNowMs();
        int liveCount = 0;
        for (EveAdminModels.BannerItem b : banners) {
            if (b != null && b.isEligibleNow(now)) {
                liveCount++;
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append(total).append(total == 1 ? " item" : " items");
        sb.append(" \u2022 ").append(liveCount).append(" live");
        if (killSwitches.bannersDisabled) {
            sb.append(" \u2022 Banners OFF");
        } else if (killSwitches.popupsDisabled) {
            sb.append(" \u2022 Popups OFF");
        }
        simpleActionBar.setSubtitle(sb.toString());
    }

    private void applyFilter() {
        if (pagerTabs == null) return;
        listView = pagerTabs.getActiveListView();
        pagerTabs.updateAll(true);
        for (int i = 0; i < pagerTabs.listViews.length; i++) {
            UniversalRecyclerView lv = pagerTabs.listViews[i];
            if (lv != null) {
                boolean allowReorder = i != TAB_WISHES && !loading && !banners.isEmpty();
                lv.allowReorder(allowReorder);
                lv.setReorderLongPressEnabled(allowReorder);
            }
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        fillTabItems(activeTab, items, adapter);
    }

    private void fillTabItems(int tabIndex, ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asSpace(dp(4)));

        items.add(UItem.asButton(ID_NEW_BANNER, R.drawable.msg_add, "Create Banner, Promo or Wish"));
        items.add(UItem.asShadow("Supports Home Carousel, Startup Popups & Wishes, Inside Exams, GIFs, Videos & Countdowns."));

        items.add(UItem.asHeader("Emergency Kill Switches (No-Store)"));
        items.add(UItem.asButtonCheck(
                ID_KILL_BANNERS,
                "Disable All Banners",
                killSwitches.bannersDisabled
                        ? "ACTIVE: All Home & Exam banners are hidden from students immediately"
                        : "Hide all Home Carousel & Inside-Exam banners instantly"
        ).setChecked(killSwitches.bannersDisabled));
        items.add(UItem.asButtonCheck(
                ID_KILL_POPUPS,
                "Disable All Popups",
                killSwitches.popupsDisabled
                        ? "ACTIVE: Startup Popups & Festival Wishes are stopped immediately"
                        : "Stop all Startup Popups & Festival Wishes without touching banner cache"
        ).setChecked(killSwitches.popupsDisabled));
        items.add(UItem.asShadow("Served with Cache-Control: no-store and audited in Recent Actions."));

        if (loading && banners.isEmpty()) {
            items.add(UItem.asHeader("Promotions"));
            items.add(UItem.asShadow("Loading banners & analytics..."));
            return;
        }

        List<EveAdminModels.BannerItem> visible = filterForTab(tabIndex);
        if (visible.isEmpty()) {
            items.add(UItem.asHeader("Promotions"));
            String emptyHint = tabIndex == TAB_WISHES
                    ? "No Festival Wishes yet. Tap + above to create a Telegram sticker or emoji wish."
                    : "No banners in this tab yet. Tap Create above to launch one.";
            items.add(UItem.asShadow(emptyHint));
            return;
        }

        if (tabIndex == TAB_WISHES) {
            items.add(UItem.asHeader("Festival Wishes (" + visible.size() + ")"));
            addBannerRows(items, visible, false);
            items.add(UItem.asShadow("Switch to Home, Popups, or Exams tab to drag-reorder priority within that placement."));
            return;
        }

        if (tabIndex == TAB_ALL) {
            addPlacementBucket(items, adapter, "Home Carousel", filterByPlacement(visible, EveAdminModels.BannerItem.PLACEMENT_HOME));
            addPlacementBucket(items, adapter, "Startup Popups & Wishes", filterByPlacement(visible, EveAdminModels.BannerItem.PLACEMENT_POPUP));
            addExamGroupedBuckets(items, adapter, filterByPlacement(visible, EveAdminModels.BannerItem.PLACEMENT_EXAM));
            items.add(UItem.asShadow("Long-press and drag within the same section to reorder priority. Tap any item for Edit, Preview, Cap Reset, Duplicate, or Delete."));
            return;
        }

        if (tabIndex == TAB_EXAMS) {
            addExamGroupedBuckets(items, adapter, visible);
        } else {
            String headerTitle = tabIndex == TAB_POPUPS
                    ? "Startup Popups & Wishes (" + visible.size() + ")"
                    : "Home Carousel (" + visible.size() + ")";
            addPlacementBucket(items, adapter, headerTitle, visible);
        }
        items.add(UItem.asShadow("Long-press and drag within the same placement group to change display priority. Tap any item for Edit, Preview as Student, Pause/Activate, Reset Cap, Duplicate, or Delete."));
    }

    private void addPlacementBucket(
            ArrayList<UItem> items,
            UniversalAdapter adapter,
            String headerTitle,
            List<EveAdminModels.BannerItem> group) {
        if (group.isEmpty()) return;
        items.add(UItem.asHeader(headerTitle));
        boolean canDrag = group.size() > 1 && adapter != null;
        if (canDrag) {
            adapter.reorderSectionStart();
        }
        addBannerRows(items, group, true);
        if (canDrag) {
            adapter.reorderSectionEnd();
        }
    }

    private void addExamGroupedBuckets(
            ArrayList<UItem> items,
            UniversalAdapter adapter,
            List<EveAdminModels.BannerItem> examBanners) {
        if (examBanners.isEmpty()) return;
        LinkedHashMap<String, List<EveAdminModels.BannerItem>> byExam = new LinkedHashMap<>();
        for (EveAdminModels.BannerItem b : examBanners) {
            String key = !TextUtils.isEmpty(b.targetExamId) ? b.targetExamId : "";
            List<EveAdminModels.BannerItem> bucket = byExam.get(key);
            if (bucket == null) {
                bucket = new ArrayList<>();
                byExam.put(key, bucket);
            }
            bucket.add(b);
        }
        for (Map.Entry<String, List<EveAdminModels.BannerItem>> entry : byExam.entrySet()) {
            String target = entry.getKey();
            String header = target.isEmpty()
                    ? "Inside Exams \u2022 All Exams"
                    : "Inside Exams \u2022 " + target;
            addPlacementBucket(items, adapter, header, entry.getValue());
        }
    }

    private void addBannerRows(ArrayList<UItem> items, List<EveAdminModels.BannerItem> group, boolean numbered) {
        long now = effectiveNowMs();
        for (int i = 0; i < group.size(); i++) {
            EveAdminModels.BannerItem b = group.get(i);
            String rawTitle = b.getEffectiveTitle();
            String title = !TextUtils.isEmpty(rawTitle)
                    ? rawTitle
                    : (b.getMediaTypeBadge() + " " + b.getPlacementBadge() + " Banner");
            if (numbered) {
                title = "#" + (i + 1) + " \u2022 " + title;
            }

            String sizeText = (b.isGif() || b.isStickerWish()) && b.customHeightDp > 0
                    ? b.customHeightDp + "dp"
                    : EveAdminModels.BannerItem.getPresetLabel(b.sizePreset);
            String targetSuffix = EveAdminModels.BannerItem.PLACEMENT_EXAM.equals(b.placement) && !TextUtils.isEmpty(b.targetExamId)
                    ? " (" + b.targetExamId + ")"
                    : "";
            EveAdminModels.BannerStats st = b.stats != null ? b.stats : EveAdminModels.BannerStats.EMPTY;
            String metrics = String.format(
                    Locale.US,
                    "Today %d/%d \u2022 7d %d/%d \u2022 All %d/%d (%.1f%%)",
                    st.todayViews, st.todayClicks,
                    st.last7Views, st.last7Clicks,
                    st.totalViews, st.totalClicks, st.ctrPercent
            );
            String subtitle = b.getMediaTypeBadge() + " \u2022 " + b.getPlacementBadge() + targetSuffix + " \u2022 " + sizeText
                    + "\n" + metrics;

            String statusLabel = b.getEffectiveStatusLabel(now);
            int badgeStyle = resolveBadgeStyle(statusLabel);

            String photoUrl = "";
            String emoji = "";
            boolean transparentVisual = false;
            if (b.isStickerWish()) {
                if (!TextUtils.isEmpty(b.stickerDescriptor)) {
                    emoji = b.stickerDescriptor;
                    transparentVisual = true;
                } else {
                    emoji = "\uD83C\uDF89";
                }
            } else if (b.isCountdown()) {
                emoji = "\u23F3";
            } else if (b.isVideo()) {
                photoUrl = !TextUtils.isEmpty(b.posterUrl) ? b.posterUrl : b.fallbackMediaUrl;
                if (TextUtils.isEmpty(photoUrl)) {
                    emoji = "\uD83C\uDFAC";
                }
            } else {
                photoUrl = b.imageUrl;
            }

            int globalIndex = Math.max(0, banners.indexOf(b));
            items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                    BASE_BANNER_ID + globalIndex,
                    b,
                    new EveAdminUiChrome.AvatarRowCell.Payload(
                            "banner_" + b.id,
                            title,
                            subtitle,
                            photoUrl,
                            emoji,
                            -1,
                            statusLabel,
                            badgeStyle,
                            transparentVisual
                    )
            ));
        }
    }

    private static int resolveBadgeStyle(String statusLabel) {
        if ("Active".equalsIgnoreCase(statusLabel)) return EveAdminUiChrome.AvatarRowCell.BADGE_GREEN;
        if ("Scheduled".equalsIgnoreCase(statusLabel)) return EveAdminUiChrome.AvatarRowCell.BADGE_BLUE;
        if ("Draft".equalsIgnoreCase(statusLabel)) return EveAdminUiChrome.AvatarRowCell.BADGE_ORANGE;
        if ("Expired".equalsIgnoreCase(statusLabel)) return EveAdminUiChrome.AvatarRowCell.BADGE_RED;
        return EveAdminUiChrome.AvatarRowCell.BADGE_NEUTRAL;
    }

    private List<EveAdminModels.BannerItem> filterForTab(int tab) {
        List<EveAdminModels.BannerItem> out = new ArrayList<>();
        for (EveAdminModels.BannerItem b : banners) {
            if (b == null || b.deletedAt > 0L) continue;
            if (tab == TAB_HOME && !EveAdminModels.BannerItem.PLACEMENT_HOME.equals(b.placement)) continue;
            if (tab == TAB_POPUPS && !EveAdminModels.BannerItem.PLACEMENT_POPUP.equals(b.placement)) continue;
            if (tab == TAB_EXAMS && !EveAdminModels.BannerItem.PLACEMENT_EXAM.equals(b.placement)) continue;
            if (tab == TAB_WISHES && !b.isStickerWish()) continue;
            out.add(b);
        }
        return out;
    }

    private static List<EveAdminModels.BannerItem> filterByPlacement(
            List<EveAdminModels.BannerItem> source, String placement) {
        List<EveAdminModels.BannerItem> out = new ArrayList<>();
        for (EveAdminModels.BannerItem b : source) {
            if (placement.equals(b.placement)) {
                out.add(b);
            }
        }
        return out;
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) return;
        if (item.id == ID_NEW_BANNER) {
            openCreateBanner();
            return;
        }
        if (item.id == ID_KILL_BANNERS) {
            toggleKillSwitch(!killSwitches.bannersDisabled, killSwitches.popupsDisabled);
            return;
        }
        if (item.id == ID_KILL_POPUPS) {
            toggleKillSwitch(killSwitches.bannersDisabled, !killSwitches.popupsDisabled);
            return;
        }
        if (item.object instanceof EveAdminModels.BannerItem) {
            openBannerOptions((EveAdminModels.BannerItem) item.object, view);
        }
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (item != null && item.object instanceof EveAdminModels.BannerItem) {
            openBannerOptions((EveAdminModels.BannerItem) item.object, view);
            return true;
        }
        return false;
    }

    private void toggleKillSwitch(boolean nextBannersDisabled, boolean nextPopupsDisabled) {
        if (updatingKillSwitches || destroyed) return;
        final EveAdminModels.BannerKillSwitches prev = killSwitches;
        killSwitches = new EveAdminModels.BannerKillSwitches(nextBannersDisabled, nextPopupsDisabled);
        updatingKillSwitches = true;
        updateSubtitle();
        applyFilter();

        EveAdminRepository repo = EveAdminRepository.getInstance();
        EveAdminRepository.ResultCallback<EveAdminModels.BannerKillSwitches> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.BannerKillSwitches>() {
                    @Override
                    public void onSuccess(EveAdminModels.BannerKillSwitches data) {
                        updatingKillSwitches = false;
                        if (destroyed) return;
                        if (data != null) {
                            killSwitches = data;
                        }
                        updateSubtitle();
                        applyFilter();
                        String msg = killSwitches.bannersDisabled || killSwitches.popupsDisabled
                                ? "Emergency kill switch updated (no-store)"
                                : "All banner & popup placements enabled";
                        BulletinFactory.of(EveAdminBannersFragment.this).createSimpleBulletin(R.raw.info, msg).show();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        updatingKillSwitches = false;
                        if (destroyed) return;
                        killSwitches = prev;
                        updateSubtitle();
                        applyFilter();
                        BulletinFactory.of(EveAdminBannersFragment.this)
                                .createErrorBulletin(message != null ? message : "Failed to update kill switch")
                                .show();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.BannerKillSwitches saved =
                    repo.updateBannerKillSwitches(token, nextBannersDisabled, nextPopupsDisabled);
            repo.postSuccess(cb, saved);
        });
    }

    private void handleBannerReorder(int sectionId, ArrayList<UItem> reorderedItems) {
        if (destroyed || reorderedItems == null || reorderedItems.size() < 2) return;
        final List<EveAdminModels.BannerItem> prev = new ArrayList<>(banners);
        List<EveAdminModels.BannerItem> nextGroup = new ArrayList<>(reorderedItems.size());
        List<String> orderedIds = new ArrayList<>(reorderedItems.size());
        String scopedPlacement = null;
        String scopedExamId = null;

        for (UItem u : reorderedItems) {
            if (u != null && u.object instanceof EveAdminModels.BannerItem) {
                EveAdminModels.BannerItem b = (EveAdminModels.BannerItem) u.object;
                if (scopedPlacement == null) {
                    scopedPlacement = b.placement;
                    scopedExamId = EveAdminModels.BannerItem.PLACEMENT_EXAM.equals(b.placement) ? b.targetExamId : null;
                } else if (!TextUtils.equals(scopedPlacement, b.placement)) {
                    applyFilter();
                    return;
                }
                nextGroup.add(b);
                orderedIds.add(b.id);
            }
        }
        if (orderedIds.size() < 2 || scopedPlacement == null) return;

        // Replace positions of those IDs within the full list deterministically
        List<Integer> slots = new ArrayList<>(nextGroup.size());
        for (int i = 0; i < banners.size(); i++) {
            EveAdminModels.BannerItem candidate = banners.get(i);
            if (orderedIds.contains(candidate.id)) {
                slots.add(i);
            }
        }
        if (slots.size() == nextGroup.size()) {
            List<EveAdminModels.BannerItem> merged = new ArrayList<>(banners);
            for (int k = 0; k < slots.size(); k++) {
                merged.set(slots.get(k), nextGroup.get(k));
            }
            banners = merged;
        }
        applyFilter();

        final String finalPlacement = scopedPlacement;
        final String finalExamId = scopedExamId;
        EveAdminRepository repo = EveAdminRepository.getInstance();
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (!destroyed) {
                    BulletinFactory.of(EveAdminBannersFragment.this)
                            .createSimpleBulletin(R.raw.contact_check, "Priority order saved")
                            .show();
                }
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                banners = prev;
                applyFilter();
                BulletinFactory.of(EveAdminBannersFragment.this)
                        .createErrorBulletin(message != null ? message : "Reorder failed.")
                        .show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.reorderBanners(token, orderedIds, finalPlacement, finalExamId);
            repo.postSuccess(cb, null);
        });
    }

    private void openBannerOptions(EveAdminModels.BannerItem banner, View anchorView) {
        if (banner == null || getParentActivity() == null) return;
        ItemOptions opts = ItemOptions.makeOptions(this, anchorView != null ? anchorView : listView);
        opts.add(R.drawable.msg_edit, "Edit", () -> openEditBanner(banner, false));
        opts.add(R.drawable.msg_openin, "Preview as Student", () -> showStudentPreviewDialog(banner));

        boolean isActiveState = EveAdminModels.BannerItem.STATUS_ACTIVE.equals(banner.status);
        opts.add(
                isActiveState ? R.drawable.msg_block : R.drawable.msg_media,
                isActiveState ? "Pause" : "Activate",
                () -> setBannerStatus(banner, isActiveState
                        ? EveAdminModels.BannerItem.STATUS_PAUSED
                        : EveAdminModels.BannerItem.STATUS_ACTIVE)
        );
        opts.add(R.drawable.msg_reset, "Reset Frequency Cap", () -> resetFrequencyCap(banner));
        opts.add(R.drawable.msg_copy, "Duplicate as Draft", () -> openEditBanner(banner, true));
        opts.addGap();
        opts.add(R.drawable.msg_delete, "Delete", true, () -> confirmDeleteBanner(banner));
        opts.show();
    }

    private void openEditBanner(EveAdminModels.BannerItem banner, boolean duplicateMode) {
        EveAdminUiChrome.safePresentFragment(
                this,
                new EveAdminBannerEditorFragment(banner, duplicateMode, banner.placement, banner.contentKind, this::reload)
        );
    }

    private void showStudentPreviewDialog(EveAdminModels.BannerItem banner) {
        Context ctx = getParentActivity();
        if (ctx == null || banner == null) return;

        int dialogWidthPx = Math.min(AndroidUtilities.displaySize.x - dp(48), dp(360));
        LinearLayout wrapper = new LinearLayout(ctx);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(dp(12), dp(8), dp(12), dp(4));

        TextView header = new TextView(ctx);
        header.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, getResourceProvider()));
        header.setTextSize(12);
        String capLabel = banner.maxImpressionsPerDevice > 0
                ? banner.maxImpressionsPerDevice + "x/" + ("daily".equals(banner.frequencyWindow) ? "day" : "device")
                : "Unlimited";
        header.setText(String.format(
                Locale.US,
                "%s \u2022 %s \u2022 Cap: %s (v%d)",
                banner.getPlacementBadge(),
                banner.getMediaTypeBadge(),
                capLabel,
                banner.capVersion
        ));
        wrapper.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        EveBannerCardRenderer.CardHandle cardHandle = EveBannerCardRenderer.createCard(ctx, getResourceProvider(), true);
        int cardWidth = Math.max(dp(220), dialogWidthPx - dp(24));
        int cardHeight = banner.computeHeightPx(cardWidth, AndroidUtilities.density);
        cardHandle.setTrackingEnabled(false);
        cardHandle.bind(banner, this, null, null, null, null);
        cardHandle.setVisibleRatio(1.0f);
        cardHandle.resume();

        FrameLayout previewBox = new FrameLayout(ctx);
        previewBox.addView(cardHandle.card, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        LinearLayout.LayoutParams cardLp = (LinearLayout.LayoutParams) new LinearLayout.LayoutParams(cardWidth, cardHeight);
        cardLp.gravity = Gravity.CENTER_HORIZONTAL;
        wrapper.addView(previewBox, cardLp);

        if (EveAdminModels.BannerItem.PLACEMENT_POPUP.equals(banner.placement) && banner.hideCloseButton) {
            TextView note = new TextView(ctx);
            note.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, getResourceProvider()));
            note.setTextSize(12);
            note.setText("Popup auto-dismisses after " + Math.max(2, Math.min(10, banner.autoDismissSeconds)) + "s (disabled under TalkBack).");
            wrapper.addView(note, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(ctx, getResourceProvider());
        builder.setTitle("Student Preview (" + banner.getEffectiveStatusLabel(effectiveNowMs()) + ")");
        builder.setView(wrapper);
        builder.setPositiveButton("Close", null);
        builder.setNeutralButton("Edit", (d, w) -> openEditBanner(banner, false));
        AlertDialog dialog = builder.create();
        dialog.setOnDismissListener(d -> cardHandle.release());
        showDialog(dialog);
    }

    private void setBannerStatus(EveAdminModels.BannerItem banner, String nextStatus) {
        if (destroyed || banner == null) return;
        EveAdminRepository repo = EveAdminRepository.getInstance();
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                reload();
                BulletinFactory.of(EveAdminBannersFragment.this)
                        .createSimpleBulletin(
                                R.raw.contact_check,
                                EveAdminModels.BannerItem.STATUS_ACTIVE.equals(nextStatus)
                                        ? "Banner activated"
                                        : "Banner paused"
                        ).show();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminBannersFragment.this)
                        .createErrorBulletin(message != null ? message : "Status update failed.")
                        .show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.setBannerStatus(token, banner.id, nextStatus);
            repo.postSuccess(cb, null);
        });
    }

    private void resetFrequencyCap(EveAdminModels.BannerItem banner) {
        if (destroyed || banner == null || getParentActivity() == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
        builder.setTitle("Reset Frequency Cap");
        builder.setMessage("Bumping cap version from v" + banner.capVersion + " to v" + (banner.capVersion + 1)
                + " lets devices that already reached the cap see this banner again.");
        builder.setPositiveButton("Reset Cap", (d, w) -> {
            EveAdminRepository repo = EveAdminRepository.getInstance();
            EveAdminRepository.ResultCallback<Integer> cb = new EveAdminRepository.ResultCallback<Integer>() {
                @Override
                public void onSuccess(Integer newVersion) {
                    if (destroyed) return;
                    reload();
                    BulletinFactory.of(EveAdminBannersFragment.this)
                            .createSimpleBulletin(R.raw.contact_check, "Cap reset to v" + (newVersion != null ? newVersion : banner.capVersion + 1))
                            .show();
                }

                @Override
                public void onError(String message, int httpStatus) {
                    if (destroyed) return;
                    BulletinFactory.of(EveAdminBannersFragment.this)
                            .createErrorBulletin(message != null ? message : "Failed to reset frequency cap")
                            .show();
                }
            };
            repo.runWithAdminToken(cb, token -> {
                int ver = repo.resetBannerCap(token, banner.id);
                repo.postSuccess(cb, ver);
            });
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(builder.create());
    }

    private void confirmDeleteBanner(EveAdminModels.BannerItem banner) {
        if (getParentActivity() == null || banner == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
        builder.setTitle("Delete Promotion");
        builder.setMessage("Soft-delete this banner? You can immediately Undo after confirming.");
        builder.setPositiveButton("Delete", (d, w) -> {
            final List<EveAdminModels.BannerItem> prev = new ArrayList<>(banners);
            List<EveAdminModels.BannerItem> remaining = new ArrayList<>();
            for (EveAdminModels.BannerItem item : banners) {
                if (!item.id.equals(banner.id)) {
                    remaining.add(item);
                }
            }
            EveAdminUiChrome.runWithUndo(
                    this,
                    "Promotion deleted",
                    () -> {
                        banners = remaining;
                        updateSubtitle();
                        applyFilter();
                    },
                    () -> {
                        if (destroyed) return;
                        banners = prev;
                        updateSubtitle();
                        applyFilter();
                    },
                    () -> {
                        EveAdminRepository repo = EveAdminRepository.getInstance();
                        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                            @Override
                            public void onSuccess(Void data) {
                                if (!destroyed) reload();
                            }

                            @Override
                            public void onError(String message, int httpStatus) {
                                if (destroyed) return;
                                banners = prev;
                                updateSubtitle();
                                applyFilter();
                                BulletinFactory.of(EveAdminBannersFragment.this)
                                        .createErrorBulletin(message != null ? message : "Delete failed.")
                                        .show();
                            }
                        };
                        repo.runWithAdminToken(cb, token -> {
                            repo.deleteBanner(token, banner.id);
                            repo.postSuccess(cb, null);
                        });
                    }
            );
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        builder.makeRed(AlertDialog.BUTTON_POSITIVE);
        showDialog(builder.create());
    }
}
