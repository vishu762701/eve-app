package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BackupImageView;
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
import org.telegram.ui.eve.auth.EveBackendClient;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Edge-to-Edge Home Screen Banners Manager supporting Image/GIF/Video banners,
 * live thumbnails, active/hidden toggles, https:// links, drag-to-reorder, and creation.
 */
public class EveAdminBannersFragment extends BaseFragment {

    private static final int MENU_ADD = 1;
    private static final int MENU_SEARCH = 2;
    private static final int ID_RETRY = 101;
    private static final int BASE_BANNER_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    @Nullable private ActionBarMenuItem searchItem;

    private List<EveAdminModels.BannerItem> banners = Collections.emptyList();
    private final List<EveAdminModels.BannerItem> filteredBanners = new ArrayList<>();
    private String searchQuery = "";
    private boolean loading = true;
    private boolean destroyed = false;
    private String errorText = "";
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

        List<EveAdminModels.BannerItem> cachedBanners = repo.getCachedBanners();
        if (cachedBanners != null && !cachedBanners.isEmpty()) {
            banners = cachedBanners;
            loading = false;
        }

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Home Banners",
                "Loading...",
                false,
                false,
                this::fillItems,
                this::onClick,
                null,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == MENU_ADD) {
                            openBannerEditor();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;
        listView.setReorderLongPressEnabled(true);
        listView.listenReorder(this::handleBannerReorder);

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            searchItem = EveAdminUiChrome.attachSearchItem(menu, MENU_SEARCH, "Search caption or link", getResourceProvider(), q -> {
                searchQuery = q;
                applyFilter();
            });
            menu.addItem(MENU_ADD, R.drawable.msg_add, getResourceProvider());
        }

        applyFilter();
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

    private void openBannerEditor() {
        presentFragment(new EveAdminBannerEditorFragment(this::reload));
    }

    private void reload() {
        loading = banners.isEmpty();
        errorText = "";
        if (loading) {
            updateList();
        }

        EveAdminRepository.ResultCallback<List<EveAdminModels.BannerItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.BannerItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.BannerItem> data) {
                        if (destroyed) return;
                        loading = false;
                        errorText = "";
                        autoSync.markSynced();
                        banners = data != null ? data : Collections.emptyList();
                        applyFilter();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        autoSync.markSynced();
                        errorText = message != null ? message : "Unable to load banners.";
                        EveErrorReporter.reportAsyncFailure("EveAdminBannersFragment", "loadBanners", errorText, httpStatus);
                        if (!banners.isEmpty()) {
                            BulletinFactory.of(EveAdminBannersFragment.this).createErrorBulletin(errorText).show();
                        }
                        applyFilter();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchBanners(token)));
    }

    private void applyFilter() {
        filteredBanners.clear();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        for (EveAdminModels.BannerItem b : banners) {
            if (b == null) continue;
            if (q.isEmpty()
                    || b.linkLabel.toLowerCase(Locale.US).contains(q)
                    || b.linkUrl.toLowerCase(Locale.US).contains(q)
                    || b.mediaType.toLowerCase(Locale.US).contains(q)) {
                filteredBanners.add(b);
            }
        }
        if (searchItem != null) {
            searchItem.setVisibility(banners.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (listView != null) {
            listView.allowReorder(q.isEmpty() && filteredBanners.size() > 1);
        }
        updateSubtitle();
        updateList();
    }

    private void updateSubtitle() {
        if (simpleActionBar == null) return;
        if (!errorText.isEmpty() && banners.isEmpty()) {
            simpleActionBar.setSubtitle("Unable to load");
        } else {
            int activeCount = 0;
            for (EveAdminModels.BannerItem b : banners) {
                if (b != null && b.active) activeCount++;
            }
            simpleActionBar.setSubtitle(activeCount + " active \u2022 " + banners.size() + " total");
        }
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
        if (chrome != null) {
            if (!loading && banners.isEmpty() && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Banners", errorText, this::reload);
            } else if (!loading && banners.isEmpty()) {
                chrome.showEmptyState(
                        "No Home Banners Yet",
                        "Tap + in the top bar to upload a photo, GIF, or video banner.",
                        StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                        null,
                        null);
            } else if (!loading && filteredBanners.isEmpty() && !searchQuery.trim().isEmpty()) {
                chrome.showEmptyState(
                        "No Banners Matched",
                        "No banners matched \"" + searchQuery.trim() + "\".",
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
                    "Retry Loading Banners",
                    errorText,
                    "Retry"));
        }

        if (loading && banners.isEmpty()) {
            for (int i = 0; i < 4; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (filteredBanners.isEmpty()) {
            return;
        }

        items.add(UItem.asHeader(filteredBanners.size() > 1
                ? "Banners (" + filteredBanners.size() + " \u2022 Hold & drag to reorder)"
                : "Banners (" + filteredBanners.size() + ")"));

        boolean canDrag = searchQuery.trim().isEmpty() && filteredBanners.size() > 1;
        if (canDrag && adapter != null) {
            adapter.reorderSectionStart();
        }
        for (int i = 0; i < filteredBanners.size(); i++) {
            items.add(BannerRowCell.Factory.of(BASE_BANNER_ID + i, filteredBanners.get(i), i));
        }
        if (canDrag && adapter != null) {
            adapter.reorderSectionEnd();
        }
    }

    private void handleBannerReorder(int sectionId, ArrayList<UItem> reorderedItems) {
        if (destroyed || reorderedItems == null || reorderedItems.size() < 2) return;
        final List<EveAdminModels.BannerItem> prev = new ArrayList<>(banners);
        List<EveAdminModels.BannerItem> nextOrder = new ArrayList<>(reorderedItems.size());
        List<String> orderedIds = new ArrayList<>(reorderedItems.size());
        for (UItem u : reorderedItems) {
            if (u != null && u.object instanceof EveAdminModels.BannerItem) {
                EveAdminModels.BannerItem item = (EveAdminModels.BannerItem) u.object;
                nextOrder.add(item);
                orderedIds.add(item.id);
            }
        }
        if (orderedIds.isEmpty()) return;

        banners = nextOrder;
        filteredBanners.clear();
        filteredBanners.addAll(nextOrder);
        updateList();

        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminBannersFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Banner order saved").show();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                banners = prev;
                applyFilter();
                BulletinFactory.of(EveAdminBannersFragment.this)
                        .createErrorBulletin(message != null ? message : "Could not save banner order.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.reorderBanners(token, orderedIds);
            repo.postSuccess(cb, null);
        });
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_RETRY) {
            reload();
            return;
        }
        int idx = item.id - BASE_BANNER_ID;
        if (idx >= 0 && idx < filteredBanners.size()) {
            showBannerItemOptions(view, filteredBanners.get(idx), idx);
        }
    }

    private void showBannerItemOptions(@Nullable View anchor, EveAdminModels.BannerItem banner, int index) {
        if (anchor == null) {
            showBannerActions(banner, index);
            return;
        }
        ItemOptions options = ItemOptions.makeOptions(this, anchor);
        options.add(R.drawable.msg_edit, "Edit Link & Caption", () -> promptEditLink(banner));
        options.add(banner.active ? R.drawable.msg_archive : R.drawable.msg_select,
                banner.active ? "Hide Banner" : "Activate Banner", () -> toggleBannerStatus(banner));
        if (filteredBanners.size() > 1 && index > 0) {
            options.add(R.drawable.msg_arrow_avatar, "Move Up", () -> reorderBanner(banner, true));
        }
        if (filteredBanners.size() > 1 && index < filteredBanners.size() - 1) {
            options.add(R.drawable.msg_arrow_avatar, "Move Down", () -> reorderBanner(banner, false));
        }
        options.add(R.drawable.msg_delete, "Delete Banner", true, () -> confirmDeleteBanner(banner));
        options.show();
    }

    private void showBannerActions(EveAdminModels.BannerItem banner, int index) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        String toggleText = banner.active ? "Hide Banner from Home" : "Activate Banner on Home";
        CharSequence[] opts = new CharSequence[] {
                "Edit Optional Link & Caption",
                toggleText,
                "Move Up",
                "Move Down",
                "Delete Banner"
        };
        int[] icons = new int[] {
                R.drawable.msg_edit,
                banner.active ? R.drawable.msg_archive : R.drawable.msg_select,
                R.drawable.msg_openin,
                R.drawable.msg_download,
                R.drawable.msg_delete
        };
        boolean[] destructive = new boolean[] { false, false, false, false, true };
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Banner #" + (index + 1) + (banner.isVideo() ? " (Video)" : " (Photo)"),
                opts,
                icons,
                destructive,
                which -> {
                    if (which == 0) {
                        promptEditLink(banner);
                    } else if (which == 1) {
                        toggleBannerStatus(banner);
                    } else if (which == 2 || which == 3) {
                        reorderBanner(banner, which == 2);
                    } else {
                        confirmDeleteBanner(banner);
                    }
                });
    }

    private void toggleBannerStatus(EveAdminModels.BannerItem banner) {
        boolean nextActive = !banner.active;
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminBannersFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, nextActive ? "Banner activated." : "Banner hidden.").show();
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminBannersFragment.this)
                        .createErrorBulletin(message != null ? message : "Status update failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.setBannerActive(token, banner.id, nextActive);
            repo.postSuccess(cb, null);
        });
    }

    private void reorderBanner(EveAdminModels.BannerItem banner, boolean moveUp) {
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminBannersFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Banner reordered").show();
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminBannersFragment.this)
                        .createErrorBulletin(message != null ? message : "Reorder failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.reorderBanner(token, banner.id, moveUp);
            repo.postSuccess(cb, null);
        });
    }

    private void promptEditLink(EveAdminModels.BannerItem banner) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(12), dp(22), dp(8));

        EditTextBoldCursor urlInput = new EditTextBoldCursor(activity);
        urlInput.setHint("https://example.com (Optional)");
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setText(banner.linkUrl);
        urlInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        urlInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        urlInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        box.addView(urlInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        EditTextBoldCursor labelInput = new EditTextBoldCursor(activity);
        labelInput.setHint("Caption shown on banner pill (Optional)");
        labelInput.setInputType(InputType.TYPE_CLASS_TEXT);
        labelInput.setText(banner.linkLabel);
        labelInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        labelInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        labelInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        box.addView(labelInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog.Builder builder = new AlertDialog.Builder(activity, rp);
        builder.setTitle("Edit Optional Link & Caption");
        builder.setView(box);
        builder.setPositiveButton("Save", (d, w) -> {
            String nextUrl = urlInput.getText() != null ? urlInput.getText().toString().trim() : "";
            String nextLabel = labelInput.getText() != null ? labelInput.getText().toString().trim() : "";
            if (!EveAdminBannerEditorFragment.isValidHttpsOrEmpty(nextUrl)) {
                BulletinFactory.of(EveAdminBannersFragment.this)
                        .createErrorBulletin("Link URL must start with https:// (or leave empty).").show();
                return;
            }
            EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                @Override
                public void onSuccess(Void data) {
                    if (destroyed) return;
                    BulletinFactory.of(EveAdminBannersFragment.this)
                            .createSimpleBulletin(R.raw.contact_check, "Banner updated").show();
                    reload();
                }

                @Override
                public void onError(String message, int httpStatus) {
                    if (destroyed) return;
                    BulletinFactory.of(EveAdminBannersFragment.this)
                            .createErrorBulletin(message != null ? message : "Update failed.").show();
                }
            };
            repo.runWithAdminToken(cb, token -> {
                repo.updateBannerLink(token, banner.id, nextUrl, nextLabel);
                repo.postSuccess(cb, null);
            });
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog dialog = builder.create();
        dialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(urlInput));
        showDialog(dialog);
    }

    private void confirmDeleteBanner(EveAdminModels.BannerItem banner) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, getResourceProvider());
        builder.setTitle("Delete Banner?");
        builder.setMessage("Permanently remove this banner from Student Home and storage?");
        builder.setPositiveButton("Delete", (d, w) -> {
            final List<EveAdminModels.BannerItem> prev = new ArrayList<>(banners);
            List<EveAdminModels.BannerItem> remaining = new ArrayList<>(banners.size());
            for (EveAdminModels.BannerItem item : banners) {
                if (!banner.id.equals(item.id)) remaining.add(item);
            }
            EveAdminUiChrome.runWithUndo(
                    this,
                    "Banner deleted",
                    () -> {
                        banners = remaining;
                        applyFilter();
                    },
                    () -> {
                        if (destroyed) return;
                        banners = prev;
                        applyFilter();
                    },
                    () -> {
                        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                            @Override public void onSuccess(Void data) { if (!destroyed) reload(); }
                            @Override public void onError(String message, int httpStatus) {
                                if (destroyed) return;
                                banners = prev;
                                applyFilter();
                                BulletinFactory.of(EveAdminBannersFragment.this)
                                        .createErrorBulletin(message != null ? message : "Delete failed.").show();
                            }
                        };
                        repo.runWithAdminToken(cb, token -> {
                            repo.deleteBanner(token, banner.id);
                            repo.postSuccess(cb, null);
                        });
                    });
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        builder.makeRed(AlertDialog.BUTTON_POSITIVE);
        showDialog(builder.create());
    }

    private static final class BannerRowCell extends FrameLayout implements Theme.Colorable {

        private final Theme.ResourcesProvider rp;
        private final BackupImageView thumbView;
        private final ImageView videoBadgeIcon;
        private final TextView titleView;
        private final TextView subView;
        private final TextView badgeView;
        private boolean isVideo;
        private boolean isActive;

        BannerRowCell(Context context, Theme.ResourcesProvider rp) {
            super(context);
            this.rp = rp;

            FrameLayout thumbFrame = new FrameLayout(context);
            thumbView = new BackupImageView(context);
            thumbView.setRoundRadius(dp(10));
            thumbFrame.addView(thumbView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            videoBadgeIcon = new ImageView(context);
            videoBadgeIcon.setImageResource(R.drawable.msg_video);
            videoBadgeIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            videoBadgeIcon.setVisibility(GONE);
            thumbFrame.addView(videoBadgeIcon, LayoutHelper.createFrame(22, 22, Gravity.CENTER));

            LinearLayout col = new LinearLayout(context);
            col.setOrientation(LinearLayout.VERTICAL);

            titleView = new TextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            subView = new TextView(context);
            subView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            subView.setSingleLine(true);
            subView.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(subView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            badgeView = new TextView(context);
            badgeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            badgeView.setTypeface(AndroidUtilities.bold());
            badgeView.setPadding(dp(8), dp(3), dp(8), dp(3));

            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(thumbFrame, LayoutHelper.createLinear(68, 44, Gravity.CENTER_VERTICAL, 16, 0, 12, 0));
            row.addView(col, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));
            row.addView(badgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 0, 16, 0));

            addView(row, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 10, 0, 10));
            updateColors();
        }

        void bind(EveAdminModels.BannerItem b, int index) {
            this.isVideo = b.isVideo();
            this.isActive = b.active;

            String mediaBadge = isVideo ? "Video" : "Photo";
            String title = !TextUtils.isEmpty(b.linkLabel) ? b.linkLabel : ("Banner #" + (index + 1));
            titleView.setText(title);

            String linkTag = !TextUtils.isEmpty(b.linkUrl) ? ("Linked \u2022 " + b.linkUrl) : "Display only (no link)";
            subView.setText(mediaBadge + " \u2022 " + linkTag);

            badgeView.setText(b.active ? ("#" + (index + 1) + " \u2022 Active") : "Hidden");

            String resolvedUrl = EveBackendClient.resolveMediaUrl(b.imageUrl);
            if (!isVideo && !resolvedUrl.isEmpty()) {
                videoBadgeIcon.setVisibility(GONE);
                thumbView.setImage(ImageLocation.getForPath(resolvedUrl), "100_100", (android.graphics.drawable.Drawable) null, null);
            } else {
                videoBadgeIcon.setVisibility(isVideo ? VISIBLE : GONE);
                thumbView.setImageBitmap(null);
            }
            updateColors();
        }

        @Override
        public void updateColors() {
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
            subView.setTextColor(gray);
            thumbView.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(gray, 0.14f)));
            videoBadgeIcon.setColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));

            int badgeColor = Theme.getColor(
                    isActive ? Theme.key_windowBackgroundWhiteGreenText : Theme.key_windowBackgroundWhiteGrayText, rp);
            badgeView.setTextColor(badgeColor);
            badgeView.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(badgeColor, 0.13f)));
        }

        @Override
        public void addColorKeys(HashSet<Integer> colors) {
            colors.add(Theme.key_windowBackgroundWhiteBlackText);
            colors.add(Theme.key_windowBackgroundWhiteGrayText);
            colors.add(Theme.key_windowBackgroundWhiteGreenText);
            colors.add(Theme.key_windowBackgroundWhiteBlueText);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(
                    MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(dp(64), MeasureSpec.EXACTLY));
        }

        static final class Factory extends UItem.UItemFactory<BannerRowCell> {
            static { setup(new Factory()); }

            @Override
            public BannerRowCell createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new BannerRowCell(context, resourcesProvider);
            }

            @Override
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
                if (item.object instanceof EveAdminModels.BannerItem) {
                    ((BannerRowCell) view).bind((EveAdminModels.BannerItem) item.object, item.intValue);
                }
            }

            @Override
            public boolean equals(UItem a, UItem b) {
                if (a.object instanceof EveAdminModels.BannerItem && b.object instanceof EveAdminModels.BannerItem) {
                    return TextUtils.equals(((EveAdminModels.BannerItem) a.object).id,
                            ((EveAdminModels.BannerItem) b.object).id);
                }
                return a.id == b.id;
            }

            @Override
            public boolean contentsEquals(UItem a, UItem b) {
                if (a.object instanceof EveAdminModels.BannerItem && b.object instanceof EveAdminModels.BannerItem) {
                    EveAdminModels.BannerItem ba = (EveAdminModels.BannerItem) a.object;
                    EveAdminModels.BannerItem bb = (EveAdminModels.BannerItem) b.object;
                    return ba.active == bb.active
                            && ba.sortOrder == bb.sortOrder
                            && Objects.equals(ba.mediaType, bb.mediaType)
                            && TextUtils.equals(ba.imageUrl, bb.imageUrl)
                            && TextUtils.equals(ba.linkUrl, bb.linkUrl)
                            && TextUtils.equals(ba.linkLabel, bb.linkLabel);
                }
                return Objects.equals(a.object, b.object);
            }

            static UItem of(int id, EveAdminModels.BannerItem banner, int index) {
                UItem item = UItem.ofFactory(Factory.class);
                item.id = id;
                item.object = banner;
                item.intValue = index;
                return item;
            }
        }
    }
}
