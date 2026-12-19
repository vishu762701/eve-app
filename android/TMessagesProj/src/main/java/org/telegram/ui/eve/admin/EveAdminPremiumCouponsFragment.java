package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.text.InputType;
import android.text.TextUtils;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;

import androidx.annotation.Nullable;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Promo coupons & offers manager with atomic ledger redemption counts.
 */
public class EveAdminPremiumCouponsFragment extends BaseFragment {

    private static final int MENU_ADD = 1;
    private static final int ID_RETRY = 101;
    private static final int ID_TOGGLE_ARCHIVED = 102;
    private static final int BASE_COUPON_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private boolean loading = true;
    private boolean destroyed = false;
    private boolean includeArchived = false;
    private String errorText = "";
    private List<EveAdminRevenueModels.AdminCouponItem> coupons = new ArrayList<>();
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

    @Override public boolean onFragmentCreate() { return EveAdminConfig.isAdminAvailable() && super.onFragmentCreate(); }
    @Override protected boolean useSimpleActionBar() { return true; }
    @Override protected boolean useFadeDrawableForActionBar() { return false; }
    @Nullable @Override protected RecyclerListView getListViewForSimpleGlass() { return listView; }
    @Override public boolean isSupportEdgeToEdge() { return true; }
    @Override public boolean drawEdgeNavigationBar() { return false; }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);
        chrome = EveAdminUiChrome.setup(
                this, context, simpleActionBar, getBaseSimpleGlass(), glassEngine, getResourceProvider(),
                "Coupons & Offers", "Atomic promo ledger", false,
                this::fillItems, this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) finishFragment();
                        else if (id == MENU_ADD) showCouponEditor(null);
                    }
                },
                null
        );
        listView = chrome.listView;
        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            menu.addItem(MENU_ADD, R.drawable.msg_add, getResourceProvider());
        }
        fragmentView = chrome.rootView;
        initialRefreshGate.scheduleAfterCreate(this);
        return chrome.rootView;
    }

    @Override public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        initialRefreshGate.onTransitionAnimationEnd(isOpen, backward);
    }

    @Override public void onFragmentDestroy() {
        destroyed = true;
        initialRefreshGate.cancel();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void reload() {
        loading = coupons.isEmpty();
        errorText = "";
        if (loading) updateList();
        EveAdminRepository.ResultCallback<List<EveAdminRevenueModels.AdminCouponItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminRevenueModels.AdminCouponItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminRevenueModels.AdminCouponItem> data) {
                        if (destroyed) return;
                        loading = false;
                        errorText = "";
                        coupons = data != null ? new ArrayList<>(data) : new ArrayList<>();
                        if (simpleActionBar != null) {
                            simpleActionBar.setSubtitle(coupons.size() + " coupons");
                        }
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        errorText = !TextUtils.isEmpty(message) ? message : "Unable to load coupons.";
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.revenue.fetchCoupons(token, includeArchived)));
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);
        items.add(UItem.asCheck(ID_TOGGLE_ARCHIVED, "Show Archived Coupons").setChecked(includeArchived));
        items.add(UItem.asShadow(null));

        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY, IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry, "Retry Loading Coupons", errorText, "Retry"));
        }
        if (loading && coupons.isEmpty()) {
            for (int i = 0; i < 4; i++) items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            return;
        }
        if (coupons.isEmpty()) {
            items.add(UItem.asShadow("No coupons yet. Tap + in the top bar to create a promo code."));
            return;
        }

        items.add(UItem.asHeader("Promo Codes"));
        for (int i = 0; i < coupons.size(); i++) {
            EveAdminRevenueModels.AdminCouponItem c = coupons.get(i);
            String discountLabel = "PERCENT".equalsIgnoreCase(c.discountType)
                    ? (c.discountValue + "% off")
                    : ("\u20B9" + (c.discountValue / 100L) + " off");
            String usedBadge = c.maxUses != null
                    ? String.format(Locale.US, "Used: %d / %d", c.usedCount, c.maxUses)
                    : String.format(Locale.US, "Used: %d", c.usedCount);
            StringBuilder sub = new StringBuilder(discountLabel);
            if (c.maxDiscountPaise != null) sub.append(" (cap \u20B9").append(c.maxDiscountPaise / 100L).append(")");
            if (c.minOrderPaise > 0) sub.append(" • min \u20B9").append(c.minOrderPaise / 100L);
            if (c.reservedCount > 0) sub.append(" • ").append(c.reservedCount).append(" held");
            sub.append(c.isArchived ? " • ARCHIVED" : (c.isActive ? " • ACTIVE" : " • PAUSED"));
            IconBackgroundColors iconColor = c.isArchived
                    ? IconBackgroundColors.GRAY
                    : (c.isActive ? IconBackgroundColors.GREEN : IconBackgroundColors.ORANGE);
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_COUPON_ID + i,
                    iconColor.top, iconColor.bottom,
                    R.drawable.msg_gift_premium,
                    c.code,
                    sub.toString(),
                    usedBadge
            ));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) return;
        if (item.id == ID_RETRY) {
            reload();
        } else if (item.id == ID_TOGGLE_ARCHIVED) {
            includeArchived = !includeArchived;
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(includeArchived);
            reload();
        } else {
            int idx = item.id - BASE_COUPON_ID;
            if (idx >= 0 && idx < coupons.size()) {
                showCouponActions(coupons.get(idx));
            }
        }
    }

    private void showCouponActions(EveAdminRevenueModels.AdminCouponItem c) {
        Activity act = getParentActivity();
        if (act == null) return;
        CharSequence[] opts = new CharSequence[]{
                "Edit Coupon",
                c.isActive ? "Pause Coupon" : "Activate Coupon",
                c.isArchived ? "Restore Coupon" : "Archive Coupon"
        };
        new AlertDialog.Builder(act, getResourceProvider())
                .setTitle(c.code)
                .setItems(opts, (d, which) -> {
                    if (which == 0) {
                        showCouponEditor(c);
                    } else if (which == 1) {
                        EveAdminRevenueModels.AdminCouponItem toggled = new EveAdminRevenueModels.AdminCouponItem(
                                c.id, c.code, c.description, c.discountType, c.discountValue, c.maxDiscountPaise,
                                c.minOrderPaise, c.planIds, c.startsAt, c.expiresAt, c.maxUses, c.perUserLimit,
                                c.usedCount, c.reservedCount, !c.isActive, c.isArchived
                        );
                        saveCoupon(toggled, true);
                    } else {
                        toggleArchive(c, !c.isArchived);
                    }
                })
                .show();
    }

    private void toggleArchive(EveAdminRevenueModels.AdminCouponItem c, boolean archive) {
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override public void onSuccess(Void data) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminPremiumCouponsFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, archive ? "Coupon archived" : "Coupon restored").show();
                reload();
            }
            @Override public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminPremiumCouponsFragment.this)
                        .createErrorBulletin(message != null ? message : "Action failed").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.revenue.archiveCoupon(token, c.id, archive);
            repo.postSuccess(cb, null);
        });
    }

    private void saveCoupon(EveAdminRevenueModels.AdminCouponItem item, boolean isEdit) {
        EveAdminRepository.ResultCallback<EveAdminRevenueModels.AdminCouponItem> cb =
                new EveAdminRepository.ResultCallback<EveAdminRevenueModels.AdminCouponItem>() {
                    @Override public void onSuccess(EveAdminRevenueModels.AdminCouponItem data) {
                        if (destroyed) return;
                        BulletinFactory.of(EveAdminPremiumCouponsFragment.this)
                                .createSimpleBulletin(R.raw.contact_check, isEdit ? "Coupon updated" : "Coupon created").show();
                        reload();
                    }
                    @Override public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        BulletinFactory.of(EveAdminPremiumCouponsFragment.this)
                                .createErrorBulletin(message != null ? message : "Save failed").show();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminRevenueModels.AdminCouponItem saved = isEdit
                    ? repo.revenue.updateCoupon(token, item)
                    : repo.revenue.createCoupon(token, item);
            repo.postSuccess(cb, saved);
        });
    }

    private void showCouponEditor(@Nullable EveAdminRevenueModels.AdminCouponItem existing) {
        Activity act = getParentActivity();
        if (act == null) return;
        LinearLayout form = EveAdminDialogUi.makeFormContainer(act);

        EditText codeEt = EveAdminDialogUi.addField(act, form, "Coupon Code (e.g. SAVE20)", existing != null ? existing.code : "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS, getResourceProvider());
        EditText descEt = EveAdminDialogUi.addField(act, form, "Description", existing != null ? existing.description : "", InputType.TYPE_CLASS_TEXT, getResourceProvider());
        TextCheckCell flatCheck = new TextCheckCell(act, getResourceProvider());
        flatCheck.setTextAndCheck("Flat ₹ Discount (off = Percent %)", existing != null && "FLAT_PAISE".equalsIgnoreCase(existing.discountType), false);
        flatCheck.setOnClickListener(v -> flatCheck.setChecked(!flatCheck.isChecked()));
        form.addView(flatCheck);

        String valInit = existing != null
                ? ("FLAT_PAISE".equalsIgnoreCase(existing.discountType) ? String.valueOf(existing.discountValue / 100L) : String.valueOf(existing.discountValue))
                : "20";
        EditText valueEt = EveAdminDialogUi.addField(act, form, "Discount Value (% or ₹)", valInit, InputType.TYPE_CLASS_NUMBER, getResourceProvider());
        EditText capEt = EveAdminDialogUi.addField(act, form, "Max Discount Cap (₹, optional)", (existing != null && existing.maxDiscountPaise != null) ? String.valueOf(existing.maxDiscountPaise / 100L) : "", InputType.TYPE_CLASS_NUMBER, getResourceProvider());
        EditText minEt = EveAdminDialogUi.addField(act, form, "Min Order Value (₹)", existing != null ? String.valueOf(existing.minOrderPaise / 100L) : "0", InputType.TYPE_CLASS_NUMBER, getResourceProvider());
        EditText maxUsesEt = EveAdminDialogUi.addField(act, form, "Global Max Uses (blank = unlimited)", (existing != null && existing.maxUses != null) ? String.valueOf(existing.maxUses) : "", InputType.TYPE_CLASS_NUMBER, getResourceProvider());
        EditText perUserEt = EveAdminDialogUi.addField(act, form, "Per-User Limit", existing != null ? String.valueOf(existing.perUserLimit) : "1", InputType.TYPE_CLASS_NUMBER, getResourceProvider());
        EditText plansEt = EveAdminDialogUi.addField(act, form, "Plan IDs (comma-separated, blank = all)", existing != null ? TextUtils.join(",", existing.planIds) : "", InputType.TYPE_CLASS_TEXT, getResourceProvider());
        EditText expiryDaysEt = EveAdminDialogUi.addField(act, form, "Valid For Days (blank = no expiry change)", "", InputType.TYPE_CLASS_NUMBER, getResourceProvider());

        TextCheckCell activeCheck = new TextCheckCell(act, getResourceProvider());
        activeCheck.setTextAndCheck("Active", existing == null || existing.isActive, false);
        activeCheck.setOnClickListener(v -> activeCheck.setChecked(!activeCheck.isChecked()));
        form.addView(activeCheck);

        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle(existing == null ? "Create Coupon" : "Edit Coupon")
                .setView(EveAdminDialogUi.wrapScroll(act, form))
                .setPositiveButton(existing == null ? "Create" : "Save", (d, w) -> {
                    String code = EveAdminDialogUi.text(codeEt).toUpperCase(Locale.US);
                    boolean isFlat = flatCheck.isChecked();
                    long rawVal = EveAdminDialogUi.parseIntBounded(valueEt, 0, 0, 1_000_000);
                    if (code.length() < 3 || rawVal <= 0 || (!isFlat && rawVal > 100)) {
                        BulletinFactory.of(EveAdminPremiumCouponsFragment.this)
                                .createErrorBulletin("Valid code (3+ chars) and discount value required.").show();
                        return;
                    }
                    Long maxDiscPaise = null;
                    String capStr = EveAdminDialogUi.text(capEt);
                    if (!capStr.isEmpty()) {
                        try {
                            long capInr = Long.parseLong(capStr);
                            if (capInr > 0) maxDiscPaise = capInr * 100L;
                        } catch (Exception ignored) {
                        }
                    }
                    long minOrderPaise = EveAdminDialogUi.parseIntBounded(minEt, 0, 0, 1_000_000) * 100L;
                    Integer maxUses = null;
                    String muStr = EveAdminDialogUi.text(maxUsesEt);
                    if (!muStr.isEmpty()) {
                        try {
                            int mu = Integer.parseInt(muStr);
                            if (mu > 0) maxUses = mu;
                        } catch (Exception ignored) {
                        }
                    }
                    int perUser = EveAdminDialogUi.parseIntBounded(perUserEt, 1, 1, 1000);
                    List<String> planIds = new ArrayList<>();
                    for (String p : EveAdminDialogUi.text(plansEt).split(",")) {
                        String clean = p.trim();
                        if (!clean.isEmpty()) planIds.add(clean);
                    }
                    Long expiresAt = existing != null ? existing.expiresAt : null;
                    String expDaysStr = EveAdminDialogUi.text(expiryDaysEt);
                    if (!expDaysStr.isEmpty()) {
                        try {
                            int days = Integer.parseInt(expDaysStr);
                            if (days > 0) expiresAt = System.currentTimeMillis() + days * 86_400_000L;
                        } catch (Exception ignored) {
                        }
                    }
                    EveAdminRevenueModels.AdminCouponItem payload = new EveAdminRevenueModels.AdminCouponItem(
                            existing != null ? existing.id : "",
                            code,
                            EveAdminDialogUi.text(descEt),
                            isFlat ? "FLAT_PAISE" : "PERCENT",
                            isFlat ? rawVal * 100L : rawVal,
                            maxDiscPaise,
                            minOrderPaise,
                            planIds,
                            existing != null ? existing.startsAt : 0L,
                            expiresAt,
                            maxUses,
                            perUser,
                            existing != null ? existing.usedCount : 0,
                            existing != null ? existing.reservedCount : 0,
                            activeCheck.isChecked(),
                            existing != null && existing.isArchived
                    );
                    saveCoupon(payload, existing != null);
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }
}
