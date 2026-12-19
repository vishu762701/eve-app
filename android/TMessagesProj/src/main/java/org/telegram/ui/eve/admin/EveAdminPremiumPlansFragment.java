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
import org.telegram.ui.eve.premium.EveMyPremiumFragment;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Multi-tier Premium Plans manager supporting GLOBAL & EXAM scopes,
 * compare-at discount %, Google Play SKU mapping, reorder, archive/restore,
 * and live Student Checkout Preview.
 */
public class EveAdminPremiumPlansFragment extends BaseFragment {

    private static final int MENU_ADD = 1;
    private static final int MENU_PREVIEW = 2;

    private static final int ID_RETRY = 101;
    private static final int ID_TOGGLE_ARCHIVED = 102;
    private static final int ID_PREVIEW_STUDENT = 103;
    private static final int BASE_PLAN_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private boolean loading = true;
    private boolean destroyed = false;
    private boolean includeArchived = false;
    private String errorText = "";
    private List<EveAdminRevenueModels.AdminPlanItem> plans = new ArrayList<>();
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

    @Override
    public boolean onFragmentCreate() {
        return EveAdminConfig.isAdminAvailable() && super.onFragmentCreate();
    }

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
                "Plans & Pricing", "Global & exam tiers", false,
                this::fillItems, this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) finishFragment();
                        else if (id == MENU_ADD) showPlanEditor(null);
                        else if (id == MENU_PREVIEW) EveAdminUiChrome.safePresentFragment(EveAdminPremiumPlansFragment.this, new EveMyPremiumFragment());
                    }
                },
                null
        );
        listView = chrome.listView;
        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            menu.addItem(MENU_PREVIEW, R.drawable.msg_view_file, getResourceProvider());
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
        loading = plans.isEmpty();
        errorText = "";
        if (loading) updateList();
        EveAdminRepository.ResultCallback<List<EveAdminRevenueModels.AdminPlanItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminRevenueModels.AdminPlanItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminRevenueModels.AdminPlanItem> data) {
                        if (destroyed) return;
                        loading = false;
                        errorText = "";
                        plans = data != null ? new ArrayList<>(data) : new ArrayList<>();
                        if (simpleActionBar != null) {
                            int active = 0;
                            for (EveAdminRevenueModels.AdminPlanItem p : plans) {
                                if (p.isActive && !p.isArchived) active++;
                            }
                            simpleActionBar.setSubtitle(active + " active • " + plans.size() + " shown");
                        }
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        errorText = !TextUtils.isEmpty(message) ? message : "Unable to load plans.";
                        EveErrorReporter.reportAsyncFailure("EveAdminPremiumPlansFragment", "reload", errorText, httpStatus);
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.revenue.fetchPlans(token, includeArchived)));
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        items.add(UItem.asCheck(ID_TOGGLE_ARCHIVED, "Show Archived Plans").setChecked(includeArchived));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_PREVIEW_STUDENT,
                IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                R.drawable.settings_premium,
                "Preview Student Checkout",
                "Open My Premium paywall view exactly as students see it",
                "Preview"
        ));
        items.add(UItem.asShadow(null));

        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Plans",
                    errorText,
                    "Retry"
            ));
        }

        if (loading && plans.isEmpty()) {
            for (int i = 0; i < 4; i++) items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            return;
        }

        items.add(UItem.asHeader("Plans Catalog (" + plans.size() + ")"));
        for (int i = 0; i < plans.size(); i++) {
            EveAdminRevenueModels.AdminPlanItem p = plans.get(i);
            String scopeLabel = "EXAM".equalsIgnoreCase(p.scopeType) ? ("EXAM:" + p.scopeExamId) : "GLOBAL";
            String validity = p.isLifetime ? "Lifetime" : (p.durationDays > 0 ? p.durationDays + "d" : "Fixed date");
            String statusBadge = p.isArchived ? "ARCHIVED" : (p.isActive ? "ACTIVE" : "HIDDEN");
            StringBuilder sub = new StringBuilder();
            sub.append(scopeLabel).append(" • ").append(validity).append(" • ").append(statusBadge);
            if (!p.googlePlayProductId.isEmpty()) {
                sub.append(" • SKU: ").append(p.googlePlayProductId);
            }
            if (p.discountPct > 0) {
                sub.append(" • ").append(p.discountPct).append("% off");
            }
            IconBackgroundColors iconColor = p.isArchived
                    ? IconBackgroundColors.GRAY
                    : (p.isActive ? IconBackgroundColors.BLUE : IconBackgroundColors.ORANGE);
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_PLAN_ID + i,
                    iconColor.top, iconColor.bottom,
                    R.drawable.settings_premium,
                    p.name + (p.badgeText.isEmpty() ? "" : " [" + p.badgeText + "]"),
                    sub.toString(),
                    String.format(Locale.US, "\u20B9%d", p.priceInr)
            ));
        }
        items.add(UItem.asShadow("Tap any plan to edit, move up/down (reorder), toggle active, or archive/restore. Archived plans are blocked from checkout with PLAN_INACTIVE."));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) return;
        if (item.id == ID_RETRY) {
            reload();
        } else if (item.id == ID_TOGGLE_ARCHIVED) {
            includeArchived = !includeArchived;
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(includeArchived);
            reload();
        } else if (item.id == ID_PREVIEW_STUDENT) {
            EveAdminUiChrome.safePresentFragment(this, new EveMyPremiumFragment());
        } else {
            int idx = item.id - BASE_PLAN_ID;
            if (idx >= 0 && idx < plans.size()) {
                showPlanActions(idx);
            }
        }
    }

    private void showPlanActions(int idx) {
        EveAdminRevenueModels.AdminPlanItem plan = plans.get(idx);
        ArrayList<String> labels = new ArrayList<>();
        ArrayList<Runnable> actions = new ArrayList<>();

        labels.add("Edit Plan");
        actions.add(() -> showPlanEditor(plan));

        if (!plan.isArchived && idx > 0) {
            labels.add("Move Up");
            actions.add(() -> swapOrder(idx, idx - 1));
        }
        if (!plan.isArchived && idx < plans.size() - 1 && !plans.get(idx + 1).isArchived) {
            labels.add("Move Down");
            actions.add(() -> swapOrder(idx, idx + 1));
        }

        labels.add(plan.isArchived ? "Restore Plan" : "Archive Plan");
        actions.add(() -> toggleArchive(plan, !plan.isArchived));

        Activity act = getParentActivity();
        if (act == null) return;
        new AlertDialog.Builder(act, getResourceProvider())
                .setTitle(plan.name)
                .setItems(labels.toArray(new CharSequence[0]), (d, which) -> actions.get(which).run())
                .show();
    }

    private void swapOrder(int from, int to) {
        Collections.swap(plans, from, to);
        List<String> ids = new ArrayList<>();
        for (EveAdminRevenueModels.AdminPlanItem p : plans) {
            if (!p.isArchived) ids.add(p.id);
        }
        updateList();
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override public void onSuccess(Void data) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminPremiumPlansFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Plan order saved").show();
                reload();
            }
            @Override public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminPremiumPlansFragment.this)
                        .createErrorBulletin(message != null ? message : "Reorder failed").show();
                reload();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.revenue.reorderPlans(token, ids);
            repo.postSuccess(cb, null);
        });
    }

    private void toggleArchive(EveAdminRevenueModels.AdminPlanItem plan, boolean archive) {
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override public void onSuccess(Void data) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminPremiumPlansFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, archive ? "Plan archived" : "Plan restored").show();
                reload();
            }
            @Override public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminPremiumPlansFragment.this)
                        .createErrorBulletin(message != null ? message : "Update failed").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.revenue.archivePlan(token, plan.id, archive);
            repo.postSuccess(cb, null);
        });
    }

    private void showPlanEditor(@Nullable EveAdminRevenueModels.AdminPlanItem existing) {
        Activity act = getParentActivity();
        if (act == null) return;
        LinearLayout form = EveAdminDialogUi.makeFormContainer(act);

        EditText nameEt = EveAdminDialogUi.addField(act, form, "Plan Name", existing != null ? existing.name : "", InputType.TYPE_CLASS_TEXT, getResourceProvider());
        EditText slugEt = EveAdminDialogUi.addField(act, form, "Slug (lowercase, unique)", existing != null ? existing.slug : "", InputType.TYPE_CLASS_TEXT, getResourceProvider());
        EditText descEt = EveAdminDialogUi.addField(act, form, "Description", existing != null ? existing.description : "", InputType.TYPE_CLASS_TEXT, getResourceProvider());
        EditText priceEt = EveAdminDialogUi.addField(act, form, "Price (INR)", existing != null ? String.valueOf(existing.priceInr) : "199", InputType.TYPE_CLASS_NUMBER, getResourceProvider());
        String compareInit = (existing != null && existing.compareAtPricePaise != null) ? String.valueOf(existing.compareAtPricePaise / 100L) : "";
        EditText compareEt = EveAdminDialogUi.addField(act, form, "Compare-At Price (INR, optional)", compareInit, InputType.TYPE_CLASS_NUMBER, getResourceProvider());
        EditText durationEt = EveAdminDialogUi.addField(act, form, "Duration Days (0 if Lifetime)", existing != null ? String.valueOf(existing.durationDays) : "30", InputType.TYPE_CLASS_NUMBER, getResourceProvider());
        EditText scopeEt = EveAdminDialogUi.addField(act, form, "Scope (GLOBAL or EXAM)", existing != null ? existing.scopeType : "GLOBAL", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS, getResourceProvider());
        EditText examIdEt = EveAdminDialogUi.addField(act, form, "Scope Exam ID (if EXAM)", existing != null ? existing.scopeExamId : "", InputType.TYPE_CLASS_TEXT, getResourceProvider());
        EditText playSkuEt = EveAdminDialogUi.addField(act, form, "Google Play Product ID", existing != null ? existing.googlePlayProductId : "", InputType.TYPE_CLASS_TEXT, getResourceProvider());
        EditText playBaseEt = EveAdminDialogUi.addField(act, form, "Google Play Base Plan ID (optional for subs)", existing != null ? existing.googlePlayBasePlanId : "", InputType.TYPE_CLASS_TEXT, getResourceProvider());
        EditText badgeEt = EveAdminDialogUi.addField(act, form, "Badge Text (e.g. Best Value)", existing != null ? existing.badgeText : "", InputType.TYPE_CLASS_TEXT, getResourceProvider());
        StringBuilder benefitsInit = new StringBuilder();
        if (existing != null) {
            for (int i = 0; i < existing.benefits.size(); i++) {
                if (i > 0) benefitsInit.append("\n");
                benefitsInit.append(existing.benefits.get(i));
            }
        }
        EditText benefitsEt = EveAdminDialogUi.addField(act, form, "Benefits (one per line)", benefitsInit.toString(), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE, getResourceProvider());

        TextCheckCell lifetimeCheck = new TextCheckCell(act, getResourceProvider());
        lifetimeCheck.setTextAndCheck("Lifetime Access", existing != null && existing.isLifetime, false);
        lifetimeCheck.setOnClickListener(v -> lifetimeCheck.setChecked(!lifetimeCheck.isChecked()));
        form.addView(lifetimeCheck);

        TextCheckCell activeCheck = new TextCheckCell(act, getResourceProvider());
        activeCheck.setTextAndCheck("Active (Visible in Store)", existing == null || existing.isActive, false);
        activeCheck.setOnClickListener(v -> activeCheck.setChecked(!activeCheck.isChecked()));
        form.addView(activeCheck);

        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle(existing == null ? "Create Plan" : "Edit Plan")
                .setView(EveAdminDialogUi.wrapScroll(act, form))
                .setPositiveButton(existing == null ? "Create" : "Save", (d, w) -> {
                    String name = EveAdminDialogUi.text(nameEt);
                    String slug = EveAdminDialogUi.text(slugEt).toLowerCase(Locale.US);
                    int priceInr = EveAdminDialogUi.parseIntBounded(priceEt, 0, 0, 1_000_000);
                    if (name.isEmpty() || slug.isEmpty() || priceInr < 1) {
                        BulletinFactory.of(EveAdminPremiumPlansFragment.this)
                                .createErrorBulletin("Name, slug, and price >= ₹1 are required.").show();
                        return;
                    }
                    Long compareAtPaise = null;
                    String cmpStr = EveAdminDialogUi.text(compareEt);
                    if (!cmpStr.isEmpty()) {
                        try {
                            long cmpInr = Long.parseLong(cmpStr);
                            if (cmpInr > priceInr) compareAtPaise = cmpInr * 100L;
                        } catch (Exception ignored) {
                        }
                    }
                    boolean isLifetime = lifetimeCheck.isChecked();
                    int duration = isLifetime ? 0 : EveAdminDialogUi.parseIntBounded(durationEt, 30, 1, 3650);
                    String scope = "EXAM".equalsIgnoreCase(EveAdminDialogUi.text(scopeEt)) ? "EXAM" : "GLOBAL";
                    String examId = "EXAM".equals(scope) ? EveAdminDialogUi.text(examIdEt) : "";
                    if ("EXAM".equals(scope) && examId.isEmpty()) {
                        BulletinFactory.of(EveAdminPremiumPlansFragment.this)
                                .createErrorBulletin("Scope Exam ID is required for EXAM plans.").show();
                        return;
                    }
                    List<String> benefits = new ArrayList<>();
                    for (String line : EveAdminDialogUi.text(benefitsEt).split("\n")) {
                        String clean = line.trim();
                        if (!clean.isEmpty()) benefits.add(clean);
                    }
                    EveAdminRevenueModels.AdminPlanItem payload = new EveAdminRevenueModels.AdminPlanItem(
                            existing != null ? existing.id : "",
                            slug,
                            name,
                            EveAdminDialogUi.text(descEt),
                            priceInr * 100L,
                            compareAtPaise,
                            priceInr,
                            0,
                            "INR",
                            duration,
                            isLifetime,
                            existing != null ? existing.validUntil : null,
                            scope,
                            examId,
                            EveAdminDialogUi.text(playSkuEt),
                            EveAdminDialogUi.text(playBaseEt),
                            EveAdminDialogUi.text(badgeEt),
                            benefits,
                            existing != null ? existing.sortOrder : plans.size(),
                            activeCheck.isChecked(),
                            existing != null && existing.isArchived
                    );
                    EveAdminRepository.ResultCallback<EveAdminRevenueModels.AdminPlanItem> cb =
                            new EveAdminRepository.ResultCallback<EveAdminRevenueModels.AdminPlanItem>() {
                                @Override
                                public void onSuccess(EveAdminRevenueModels.AdminPlanItem data) {
                                    if (destroyed) return;
                                    BulletinFactory.of(EveAdminPremiumPlansFragment.this)
                                            .createSimpleBulletin(R.raw.contact_check, existing == null ? "Plan created" : "Plan updated").show();
                                    reload();
                                }

                                @Override
                                public void onError(String message, int httpStatus) {
                                    if (destroyed) return;
                                    BulletinFactory.of(EveAdminPremiumPlansFragment.this)
                                            .createErrorBulletin(message != null ? message : "Save failed").show();
                                }
                            };
                    repo.runWithAdminToken(cb, token -> {
                        EveAdminRevenueModels.AdminPlanItem saved = existing == null
                                ? repo.revenue.createPlan(token, payload)
                                : repo.revenue.updatePlan(token, payload);
                        repo.postSuccess(cb, saved);
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }
}
