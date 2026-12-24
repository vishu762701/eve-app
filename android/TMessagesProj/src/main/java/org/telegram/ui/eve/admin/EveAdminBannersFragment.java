package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Color;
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
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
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
import org.telegram.ui.eve.exams.EveBannerCardRenderer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Telegram Settings-style Admin Banners, Promotions & Festival Wishes hub
 * and dedicated per-category list screens (All, Home, Popups, Exams, Wishes).
 */
public class EveAdminBannersFragment extends BaseFragment {

    public static final int CATEGORY_HUB = -1;
    public static final int TAB_ALL = 0;
    public static final int TAB_HOME = 1;
    public static final int TAB_POPUPS = 2;
    public static final int TAB_EXAMS = 3;
    public static final int TAB_WISHES = 4;

    private static final int MENU_ADD = 1;
    static final int ID_NEW_BANNER = 100;
    static final int ID_KILL_BANNERS = 101;
    static final int ID_KILL_POPUPS = 102;
    static final int ID_RETRY = 103;
    static final int ID_CAT_ALL = 200;
    static final int ID_CAT_HOME = 201;
    static final int ID_CAT_POPUPS = 202;
    static final int ID_CAT_EXAMS = 203;
    static final int ID_CAT_WISHES = 204;
    private static final int BASE_BANNER_ID = 1000;

    private final int categoryFilter;
    @Nullable private final Runnable onBannersChanged;
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private final EveAdminUiChrome.TransitionRefreshGate refreshGate = new EveAdminUiChrome.TransitionRefreshGate(this::reload);

    private List<EveAdminModels.BannerItem> banners = new ArrayList<>();
    private EveAdminModels.BannerKillSwitches killSwitches = new EveAdminModels.BannerKillSwitches(false, false);
    private long serverNowMs = 0L;
    private boolean loading = true;
    private boolean loadedOnce = false;
    private boolean updatingKillSwitches = false;
    private boolean destroyed = false;
    private String errorText = "";

    public EveAdminBannersFragment() {
        this(CATEGORY_HUB, null, null, null, 0L, false);
    }

    public EveAdminBannersFragment(int categoryFilter) {
        this(categoryFilter, null, null, null, 0L, false);
    }

    private EveAdminBannersFragment(
            int categoryFilter,
            @Nullable Runnable onBannersChanged,
            @Nullable List<EveAdminModels.BannerItem> initialBanners,
            @Nullable EveAdminModels.BannerKillSwitches initialKillSwitches,
            long initialServerNowMs,
            boolean initialLoadedOnce) {
        if (categoryFilter >= TAB_ALL && categoryFilter <= TAB_WISHES) {
            this.categoryFilter = categoryFilter;
        } else {
            this.categoryFilter = CATEGORY_HUB;
        }
        this.onBannersChanged = onBannersChanged;
        if (initialBanners != null) {
            this.banners = new ArrayList<>(initialBanners);
        }
        if (initialKillSwitches != null) {
            this.killSwitches = initialKillSwitches;
        }
        this.serverNowMs = initialServerNowMs;
        this.loadedOnce = initialLoadedOnce;
        this.loading = !initialLoadedOnce;
    }

    public boolean isHubMode() {
        return categoryFilter == CATEGORY_HUB;
    }

    public int getCategoryFilter() {
        return categoryFilter;
    }

    @NonNull
    public static String getCategoryTitle(int categoryFilter) {
        switch (categoryFilter) {
            case TAB_ALL: return "All";
            case TAB_HOME: return "Home";
            case TAB_POPUPS: return "Popups";
            case TAB_EXAMS: return "Exams";
            case TAB_WISHES: return "Wishes";
            default: return "Banners & Promotions";
        }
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

        final boolean hubMode = isHubMode();
        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                getCategoryTitle(categoryFilter),
                hubMode ? "Home, Popups, Exams & Festival Wishes" : (loading ? "Loading..." : null),
                true,
                false,
                this::fillItems,
                this::onClick,
                hubMode ? null : this::onLongClick,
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
                null
        );
        listView = chrome.listView;
        if (!hubMode && categoryFilter != TAB_WISHES) {
            listView.listenReorder(this::handleBannerReorder);
        }

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            menu.addItem(MENU_ADD, R.drawable.msg_add);
        }

        if (loadedOnce) {
            updateSubtitle();
        }
        syncReorderState();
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
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void notifyBannersChanged() {
        if (onBannersChanged != null) {
            onBannersChanged.run();
        }
    }

    private void openCategory(int targetCategory) {
        EveAdminUiChrome.safePresentFragment(
                this,
                new EveAdminBannersFragment(
                        targetCategory,
                        this::reload,
                        banners,
                        killSwitches,
                        serverNowMs,
                        loadedOnce));
    }

    private void openCreateBanner() {
        Context ctx = getParentActivity();
        if (ctx == null) {
            return;
        }
        String promoPlacement = EveAdminModels.BannerItem.PLACEMENT_HOME;
        if (categoryFilter == TAB_POPUPS) {
            promoPlacement = EveAdminModels.BannerItem.PLACEMENT_POPUP;
        } else if (categoryFilter == TAB_EXAMS) {
            promoPlacement = EveAdminModels.BannerItem.PLACEMENT_EXAM;
        }
        final String finalPromoPlacement = promoPlacement;
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout container = new LinearLayout(ctx);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(0, dp(12), 0, dp(8));

        TextView title = new TextView(ctx);
        title.setText("Create");
        title.setTextSize(17);
        title.setTypeface(AndroidUtilities.bold());
        title.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        title.setPadding(dp(20), dp(4), dp(20), dp(8));
        container.addView(title, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        BottomSheet sheet = new BottomSheet.Builder(ctx, false, rp)
                .setApplyTopPadding(false)
                .setCustomView(container)
                .create();

        BottomSheet.BottomSheetCell promoCell = new BottomSheet.BottomSheetCell(ctx, 0, rp);
        promoCell.setTextAndIcon("Promotion Banner", R.drawable.msg_photos);
        promoCell.setOnClickListener(v -> {
            sheet.dismiss();
            EveAdminUiChrome.safePresentFragment(
                    this,
                    new EveAdminBannerEditorFragment(null, false, finalPromoPlacement, EveAdminModels.BannerItem.KIND_MEDIA, this::reloadAndNotify));
        });
        container.addView(promoCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 50));

        BottomSheet.BottomSheetCell wishCell = new BottomSheet.BottomSheetCell(ctx, 0, rp);
        wishCell.setTextAndIcon("Celebration Wish", R.drawable.msg_sticker);
        wishCell.setOnClickListener(v -> {
            sheet.dismiss();
            EveAdminUiChrome.safePresentFragment(
                    this,
                    new EveAdminBannerEditorFragment(null, false, EveAdminModels.BannerItem.PLACEMENT_POPUP, EveAdminModels.BannerItem.KIND_STICKER_WISH, this::reloadAndNotify));
        });
        container.addView(wishCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 50));

        showDialog(sheet);
    }

    private void reloadAndNotify() {
        reload();
        notifyBannersChanged();
    }

    public void reload() {
        if (destroyed) return;
        loading = !loadedOnce && banners.isEmpty();
        errorText = "";
        updateList();
        EveAdminRepository repo = EveAdminRepository.getInstance();
        EveAdminRepository.ResultCallback<EveAdminModels.BannersManageResult> callback =
                new EveAdminRepository.ResultCallback<EveAdminModels.BannersManageResult>() {
                    @Override
                    public void onSuccess(EveAdminModels.BannersManageResult data) {
                        if (destroyed) return;
                        loading = false;
                        loadedOnce = true;
                        errorText = "";
                        banners = data != null ? new ArrayList<>(data.banners) : new ArrayList<>();
                        killSwitches = data != null && data.killSwitches != null
                                ? data.killSwitches
                                : new EveAdminModels.BannerKillSwitches(false, false);
                        serverNowMs = data != null && data.serverNowMs > 0L ? data.serverNowMs : System.currentTimeMillis();
                        updateSubtitle();
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        errorText = message != null ? message : "Failed to load banners";
                        EveErrorReporter.reportAsyncFailure("EveAdminBannersFragment", "loadBanners", errorText, httpStatus);
                        updateSubtitle();
                        updateList();
                        if (getParentActivity() != null && (loadedOnce || !banners.isEmpty())) {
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
        if (!errorText.isEmpty() && !loadedOnce && banners.isEmpty()) {
            simpleActionBar.setSubtitle("Unable to load");
            return;
        }
        if (isHubMode()) {
            StringBuilder sb = new StringBuilder("Home, Popups, Exams & Festival Wishes");
            if (killSwitches.bannersDisabled) {
                sb.append(" \u2022 Banners OFF");
            } else if (killSwitches.popupsDisabled) {
                sb.append(" \u2022 Popups OFF");
            }
            simpleActionBar.setSubtitle(sb.toString());
            return;
        }
        List<EveAdminModels.BannerItem> visible = filterForCategory(categoryFilter);
        long now = effectiveNowMs();
        int liveCount = 0;
        for (EveAdminModels.BannerItem b : visible) {
            if (b != null && b.isEligibleNow(now)) {
                liveCount++;
            }
        }
        simpleActionBar.setSubtitle(visible.size() + (visible.size() == 1 ? " item" : " items") + " \u2022 " + liveCount + " live");
    }

    private void syncReorderState() {
        if (listView == null) return;
        boolean allowReorder = !isHubMode()
                && categoryFilter != TAB_WISHES
                && !loading
                && !filterForCategory(categoryFilter).isEmpty();
        listView.allowReorder(allowReorder);
        listView.setReorderLongPressEnabled(allowReorder);
    }

    private void updateList() {
        syncReorderState();
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome == null) return;
        if (isHubMode()) {
            chrome.hideEmptyState();
            return;
        }
        if (!loading && banners.isEmpty() && !errorText.isEmpty()) {
            chrome.showEmptyState(
                    "Couldn't Load Banners",
                    errorText,
                    StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                    "Retry",
                    this::reload);
            return;
        }
        if (loading && banners.isEmpty()) {
            chrome.hideEmptyState();
            return;
        }
        List<EveAdminModels.BannerItem> visible = filterForCategory(categoryFilter);
        if (visible.isEmpty()) {
            String title = categoryFilter == TAB_WISHES
                    ? "No Festival Wishes"
                    : ("No " + getCategoryTitle(categoryFilter) + " Banners");
            String sub = categoryFilter == TAB_WISHES
                    ? "Tap + to create a Telegram sticker or emoji wish."
                    : "Tap + to create a banner or promotion.";
            chrome.showEmptyState(
                    title,
                    sub,
                    StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                    "Create",
                    this::openCreateBanner);
        } else {
            chrome.hideEmptyState();
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        if (isHubMode()) {
            fillHubItems(items);
        } else {
            fillCategoryListItems(items, adapter);
        }
    }

    private void fillHubItems(ArrayList<UItem> items) {
        EveAdminUiChrome.addTopSpace(items, simpleActionBar);

        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.eve_ic_fluent_retake,
                    "Retry Loading Banners",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_CAT_ALL,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.settings_folders,
                "All",
                null,
                null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_CAT_HOME,
                IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                R.drawable.eve_ic_fluent_home,
                "Home",
                null,
                null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_CAT_POPUPS,
                IconBackgroundColors.ORANGE_DEEP.top, IconBackgroundColors.ORANGE_DEEP.bottom,
                R.drawable.eve_ic_fluent_popup,
                "Popups",
                null,
                null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_CAT_EXAMS,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.eve_ic_fluent_full_mocks,
                "Exams",
                null,
                null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_CAT_WISHES,
                IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                R.drawable.settings_gift,
                "Wishes",
                null,
                null));
        items.add(UItem.asShadow(null));

        items.add(UItem.asButton(ID_NEW_BANNER, R.drawable.msg_add, "Create Banner, Promo or Wish"));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Emergency Kill Switches"));
        items.add(UItem.asCheck(ID_KILL_BANNERS, "Disable All Banners")
                .setChecked(killSwitches.bannersDisabled));
        items.add(UItem.asCheck(ID_KILL_POPUPS, "Disable All Popups")
                .setChecked(killSwitches.popupsDisabled));
    }

    private void fillCategoryListItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items, simpleActionBar);

        if (!errorText.isEmpty() && !banners.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.eve_ic_fluent_retake,
                    "Retry Loading Banners",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        if (loading && banners.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        List<EveAdminModels.BannerItem> visible = filterForCategory(categoryFilter);
        if (visible.isEmpty()) {
            return;
        }

        if (categoryFilter == TAB_WISHES) {
            items.add(UItem.asHeader("Festival Wishes (" + visible.size() + ")"));
            addBannerRows(items, visible, false);
            return;
        }

        if (categoryFilter == TAB_ALL) {
            addPlacementBucket(items, adapter, "Home Carousel", filterByPlacement(visible, EveAdminModels.BannerItem.PLACEMENT_HOME));
            addPlacementBucket(items, adapter, "Startup Popups & Wishes", filterByPlacement(visible, EveAdminModels.BannerItem.PLACEMENT_POPUP));
            addExamGroupedBuckets(items, adapter, filterByPlacement(visible, EveAdminModels.BannerItem.PLACEMENT_EXAM));
            return;
        }

        if (categoryFilter == TAB_EXAMS) {
            addExamGroupedBuckets(items, adapter, visible);
        } else {
            String headerTitle = categoryFilter == TAB_POPUPS
                    ? "Startup Popups & Wishes (" + visible.size() + ")"
                    : "Home Carousel (" + visible.size() + ")";
            addPlacementBucket(items, adapter, headerTitle, visible);
        }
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

            EveAdminModels.BannerStats st = b.stats != null ? b.stats : EveAdminModels.BannerStats.EMPTY;
            String metrics = String.format(
                    Locale.US,
                    "Today %d/%d \u2022 7d %d/%d \u2022 All %d/%d (%.1f%%)",
                    st.todayViews, st.todayClicks,
                    st.last7Views, st.last7Clicks,
                    st.totalViews, st.totalClicks, st.ctrPercent
            );
            String subtitle;
            if (b.isBirthdayWish()) {
                String effect = b.getWishEffect();
                String effectSuffix = !EveAdminModels.BannerItem.WISH_EFFECT_NONE.equals(effect)
                        ? (" \u2022 " + EveAdminModels.BannerItem.formatWishEffectLabel(effect))
                        : "";
                subtitle = "Auto Birthday" + effectSuffix + "\n" + metrics;
            } else if (b.isStickerWish()) {
                String effect = b.getWishEffect();
                String effectSuffix = !EveAdminModels.BannerItem.WISH_EFFECT_NONE.equals(effect)
                        ? (" \u2022 " + EveAdminModels.BannerItem.formatWishEffectLabel(effect))
                        : "";
                subtitle = "Festival Wish" + effectSuffix + " \u2022 " + b.getPlacementBadge() + "\n" + metrics;
            } else {
                String targetSuffix = EveAdminModels.BannerItem.PLACEMENT_EXAM.equals(b.placement) && !TextUtils.isEmpty(b.targetExamId)
                        ? " (" + b.targetExamId + ")"
                        : "";
                subtitle = b.getMediaTypeBadge() + " \u2022 " + b.getPlacementBadge() + targetSuffix + "\n" + metrics;
            }

            String statusLabel = b.getEffectiveStatusLabel(now);
            int badgeStyle = resolveBadgeStyle(statusLabel);

            String photoUrl = "";
            String emoji = "";
            boolean transparentVisual = false;
            if (b.isStickerWish()) {
                if (!TextUtils.isEmpty(b.stickerDescriptor)) {
                    emoji = b.stickerDescriptor;
                    transparentVisual = true;
                }
            } else if (b.isVideo()) {
                photoUrl = !TextUtils.isEmpty(b.posterUrl) ? b.posterUrl : b.fallbackMediaUrl;
            } else if (!b.isCountdown()) {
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

    private List<EveAdminModels.BannerItem> filterForCategory(int category) {
        List<EveAdminModels.BannerItem> out = new ArrayList<>();
        for (EveAdminModels.BannerItem b : banners) {
            if (b == null || b.deletedAt > 0L) continue;
            if (category == TAB_HOME && !EveAdminModels.BannerItem.PLACEMENT_HOME.equals(b.placement)) continue;
            if (category == TAB_POPUPS && !EveAdminModels.BannerItem.PLACEMENT_POPUP.equals(b.placement)) continue;
            if (category == TAB_EXAMS && !EveAdminModels.BannerItem.PLACEMENT_EXAM.equals(b.placement)) continue;
            if (category == TAB_WISHES && !b.isStickerWish()) continue;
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
        if (item.id == ID_RETRY) {
            reload();
            return;
        }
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
        if (isHubMode()) {
            if (item.id == ID_CAT_ALL) openCategory(TAB_ALL);
            else if (item.id == ID_CAT_HOME) openCategory(TAB_HOME);
            else if (item.id == ID_CAT_POPUPS) openCategory(TAB_POPUPS);
            else if (item.id == ID_CAT_EXAMS) openCategory(TAB_EXAMS);
            else if (item.id == ID_CAT_WISHES) openCategory(TAB_WISHES);
            return;
        }
        if (item.object instanceof EveAdminModels.BannerItem) {
            openBannerOptions((EveAdminModels.BannerItem) item.object, view);
        }
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (!isHubMode() && item != null && item.object instanceof EveAdminModels.BannerItem) {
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
        updateList();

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
                        updateList();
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
                        updateList();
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
        if (destroyed || isHubMode() || reorderedItems == null || reorderedItems.size() < 2) return;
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
                    updateList();
                    return;
                }
                nextGroup.add(b);
                orderedIds.add(b.id);
            }
        }
        if (orderedIds.size() < 2 || scopedPlacement == null) return;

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
        updateList();

        final String finalPlacement = scopedPlacement;
        final String finalExamId = scopedExamId;
        EveAdminRepository repo = EveAdminRepository.getInstance();
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (!destroyed) {
                    notifyBannersChanged();
                    BulletinFactory.of(EveAdminBannersFragment.this)
                            .createSimpleBulletin(R.raw.contact_check, "Priority order saved")
                            .show();
                }
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                banners = prev;
                updateList();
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
        View targetAnchor = anchorView != null ? anchorView : listView;
        ItemOptions opts = EveAdminUiChrome.applyRoundedPopupScrim(
                ItemOptions.makeOptions(this, targetAnchor), listView, targetAnchor, getResourceProvider());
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
                new EveAdminBannerEditorFragment(banner, duplicateMode, banner.placement, banner.contentKind, this::reloadAndNotify)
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
        int cardHeight = banner.isStickerWish()
                ? dp(228)
                : banner.computeHeightPx(cardWidth, AndroidUtilities.density);
        cardHandle.setTrackingEnabled(false);
        cardHandle.bind(banner, this, null, null, null, null);
        cardHandle.setVisibleRatio(1.0f);
        cardHandle.resume();

        FrameLayout previewBox = new FrameLayout(ctx);
        if (banner.isStickerWish()) {
            previewBox.setBackground(Theme.createRoundRectDrawable(dp(16), Color.argb(165, 0, 0, 0)));
            previewBox.setPadding(dp(8), dp(8), dp(8), dp(8));
        }
        previewBox.addView(cardHandle.card, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(cardWidth, cardHeight);
        cardLp.gravity = Gravity.CENTER_HORIZONTAL;
        wrapper.addView(previewBox, cardLp);

        if (banner.isStickerWish() && banner.autoDismissSeconds > 0) {
            TextView note = new TextView(ctx);
            note.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, getResourceProvider()));
            note.setTextSize(12);
            note.setText("Wish auto-dismisses after " + Math.max(2, Math.min(10, banner.autoDismissSeconds)) + "s (disabled under TalkBack).");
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
                reloadAndNotify();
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
                    reloadAndNotify();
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
                        updateList();
                    },
                    () -> {
                        if (destroyed) return;
                        banners = prev;
                        updateSubtitle();
                        updateList();
                    },
                    () -> {
                        EveAdminRepository repo = EveAdminRepository.getInstance();
                        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                            @Override
                            public void onSuccess(Void data) {
                                if (!destroyed) reloadAndNotify();
                            }

                            @Override
                            public void onError(String message, int httpStatus) {
                                if (destroyed) return;
                                banners = prev;
                                updateSubtitle();
                                updateList();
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
