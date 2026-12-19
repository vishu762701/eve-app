package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextCheckCell;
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
import org.telegram.ui.eve.premium.EvePremiumQrSheet;

import java.util.ArrayList;
import java.util.List;

/**
 * Telegram Settings-style Premium Plans & UPI configuration screen.
 * Single save action (top checkmark), interactive config-driven benefits (add/remove/reorder),
 * Student Checkout Preview, and explicit before/after confirm dialog.
 */
public class EveAdminPremiumConfigFragment extends BaseFragment {

    private static final int MENU_SAVE = 1;

    private static final int ID_RETRY = 101;
    private static final int ID_ENABLE_PREMIUM = 201;
    private static final int ID_PLAN_NAME = 202;
    private static final int ID_PRICE = 203;
    private static final int ID_LIFETIME = 204;
    private static final int ID_DURATION = 205;
    private static final int ID_DESCRIPTION = 206;
    private static final int ID_ADD_BENEFIT = 208;
    private static final int BASE_BENEFIT_ID = 220;

    private static final int ID_ENABLE_QR = 301;
    private static final int ID_ENABLE_UPI = 302;
    private static final int ID_MERCHANT_VPA = 303;
    private static final int ID_MERCHANT_NAME = 304;
    private static final int ID_SESSION_EXPIRY = 305;

    private static final int ID_PREVIEW_CHECKOUT = 400;
    private static final int ID_PREVIEW_QR = 401;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private boolean loading = true;
    private boolean hasLoadedOnce = false;
    private boolean saving = false;
    private boolean dirty = false;
    private boolean destroyed = false;
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);
    private String errorText = "";

    private boolean isEnabled = true;
    private String planName = "Eve Premium";
    private int priceInr = 199;
    private int durationDays = 30;
    private boolean isLifetime = false;
    private String description = "";
    private List<String> benefits = new ArrayList<>();
    private boolean qrEnabled = true;
    private boolean upiEnabled = true;
    private int sessionExpiryMinutes = 10;
    private String merchantVpa = "evemocktest@upi";
    private String merchantName = "Eve Mock Test";
    private EveAdminModels.PremiumConfigModel loadedModel;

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
        if (invoked && dirty) {
            EveAdminUiChrome.showDiscardChangesDialog(this, this::finishFragment);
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
                "Premium Plans & UPI",
                "Pricing & checkout",
                true,
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            if (dirty) {
                                EveAdminUiChrome.showDiscardChangesDialog(EveAdminPremiumConfigFragment.this, EveAdminPremiumConfigFragment.this::finishFragment);
                            } else {
                                finishFragment();
                            }
                        } else if (id == MENU_SAVE) {
                            saveChanges();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            menu.addItem(MENU_SAVE, R.drawable.ic_ab_done, getResourceProvider());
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
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void reload() {
        loading = true;
        errorText = "";
        updateList();

        EveAdminRepository.ResultCallback<EveAdminModels.PremiumConfigModel> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.PremiumConfigModel>() {
                    @Override
                    public void onSuccess(EveAdminModels.PremiumConfigModel cfg) {
                        if (destroyed) return;
                        loading = false;
                        hasLoadedOnce = true;
                        errorText = "";
                        applyModel(cfg);
                        dirty = false;
                        updateSubtitle();
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        errorText = message != null ? message : "Unable to load premium configuration.";
                        EveErrorReporter.reportAsyncFailure("EveAdminPremiumConfigFragment", "loadPremiumConfig", errorText, httpStatus);
                        if (hasLoadedOnce) {
                            BulletinFactory.of(EveAdminPremiumConfigFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchPremiumConfig(token)));
    }

    private void applyModel(EveAdminModels.PremiumConfigModel cfg) {
        if (cfg == null) return;
        loadedModel = cfg;
        isEnabled = cfg.isEnabled;
        planName = cfg.planName;
        priceInr = cfg.priceInr;
        durationDays = cfg.durationDays;
        isLifetime = cfg.isLifetime;
        description = cfg.description;
        benefits = new ArrayList<>(cfg.benefits);
        qrEnabled = cfg.qrEnabled;
        upiEnabled = cfg.upiEnabled;
        sessionExpiryMinutes = cfg.sessionExpiryMinutes;
        merchantVpa = cfg.merchantVpa;
        merchantName = cfg.merchantName;
    }

    private EveAdminModels.PremiumConfigModel toModel() {
        return new EveAdminModels.PremiumConfigModel(
                isEnabled,
                planName,
                priceInr,
                "INR",
                durationDays,
                isLifetime,
                description,
                benefits,
                qrEnabled,
                upiEnabled,
                sessionExpiryMinutes,
                merchantVpa,
                merchantName
        );
    }

    private void updateSubtitle() {
        if (simpleActionBar == null) return;
        if (saving) {
            simpleActionBar.setSubtitle("Saving...");
        } else if (dirty) {
            simpleActionBar.setSubtitle("Unsaved changes");
        } else {
            simpleActionBar.setSubtitle("Pricing & checkout");
        }
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            if (!loading && !hasLoadedOnce && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Premium Config", errorText, this::reload);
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
                    "Retry Loading Configuration",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        if (loading && TextUtils.isEmpty(errorText) && !dirty) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        items.add(UItem.asHeader("Plan Details"));
        items.add(UItem.asCheck(ID_ENABLE_PREMIUM, "Enable EVE Premium").setChecked(isEnabled));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_PLAN_NAME,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.settings_premium,
                "Plan Name",
                !TextUtils.isEmpty(planName) ? planName : "Tap to set plan name",
                null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_PRICE,
                IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                R.drawable.msg_payment_card,
                "Price (INR)",
                "₹" + priceInr,
                null));
        items.add(UItem.asCheck(ID_LIFETIME, "Lifetime Validity").setChecked(isLifetime));
        if (!isLifetime) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_DURATION,
                    IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                    R.drawable.msg_calendar2,
                    "Duration",
                    durationDays + " days",
                    null));
        }
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_DESCRIPTION,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_info,
                "Description",
                !TextUtils.isEmpty(description) ? description : "Tap to write student plan description",
                null));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Plan Benefits (" + benefits.size() + ")"));
        for (int i = 0; i < benefits.size(); i++) {
            String perk = benefits.get(i);
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_BENEFIT_ID + i,
                    IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                    R.drawable.msg_list,
                    (i + 1) + ". " + perk,
                    "Tap to edit, reorder, or remove",
                    null));
        }
        items.add(UItem.asButton(ID_ADD_BENEFIT, R.drawable.msg_add, "Add Benefit").accent());
        items.add(UItem.asShadow("Benefits shown on student checkout come strictly from this list."));

        items.add(UItem.asHeader("UPI & QR Checkout"));
        org.telegram.ui.eve.premium.EvePremiumRepository.PremiumSnapshot snap =
                org.telegram.ui.eve.premium.EvePremiumRepository.getInstance().getCachedSnapshot();
        String mode = (snap != null && snap.plan != null) ? snap.plan.checkoutMode : "play_billing";
        boolean isOwnerAccount = EveAdminConfig.isOwner(org.telegram.ui.eve.auth.EveAuthManager.getInstance().getCachedProfile());
        items.add(SettingsActivity.SettingCell.Factory.of(
                901,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_info,
                "Active Checkout Mode: " + mode,
                "play_billing".equalsIgnoreCase(mode)
                        ? "Google Play Billing is enforced for students. Legacy UPI/QR buttons stay hidden."
                        : "Legacy UPI mode is active. Set PREMIUM_CHECKOUT_MODE=play_billing on Worker for Play Store.",
                "play_billing".equalsIgnoreCase(mode) ? "Play" : "UPI"));
        items.add(UItem.asCheck(ID_ENABLE_QR, "Enable QR Code Payment").setChecked(qrEnabled));
        items.add(UItem.asCheck(ID_ENABLE_UPI, "Enable Direct UPI Intent").setChecked(upiEnabled));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_MERCHANT_VPA,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.settings_account,
                "Merchant UPI VPA (Owner-only)",
                merchantVpa + (isOwnerAccount ? "" : " • Read-only for non-Owner admins"),
                isOwnerAccount ? "Owner" : "Locked"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_MERCHANT_NAME,
                IconBackgroundColors.BLUE_ALT.top, IconBackgroundColors.BLUE_ALT.bottom,
                R.drawable.msg_edit,
                "Merchant Display Name",
                merchantName,
                null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_SESSION_EXPIRY,
                IconBackgroundColors.ORANGE_DEEP.top, IconBackgroundColors.ORANGE_DEEP.bottom,
                R.drawable.msg_recent,
                "Payment Session Expiry",
                sessionExpiryMinutes + " minutes",
                null));
        items.add(UItem.asShadow("Tap the top-right checkmark to save changes."));

        items.add(UItem.asHeader("Previews"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_PREVIEW_CHECKOUT,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_openin,
                "Student Checkout Preview",
                "Inspect how the plan card & perks look to students",
                "Preview"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_PREVIEW_QR,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_qrcode,
                "Preview Payment QR",
                "Inspect generated UPI QR code",
                "QR"));
        items.add(UItem.asShadow(null));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id >= BASE_BENEFIT_ID && item.id < BASE_BENEFIT_ID + benefits.size()) {
            showBenefitActions(item.id - BASE_BENEFIT_ID);
            return;
        }
        switch (item.id) {
            case ID_RETRY:
                reload();
                break;
            case ID_ENABLE_PREMIUM:
                isEnabled = !isEnabled;
                markDirtyAndRefreshRow(view, isEnabled);
                break;
            case ID_LIFETIME:
                isLifetime = !isLifetime;
                dirty = true;
                updateSubtitle();
                updateList();
                break;
            case ID_ENABLE_QR:
                qrEnabled = !qrEnabled;
                markDirtyAndRefreshRow(view, qrEnabled);
                break;
            case ID_ENABLE_UPI:
                upiEnabled = !upiEnabled;
                markDirtyAndRefreshRow(view, upiEnabled);
                break;
            case ID_PLAN_NAME:
                promptEditText("Plan Name", planName, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, false, val -> {
                    if (!val.isEmpty()) planName = val;
                });
                break;
            case ID_PRICE:
                promptEditText("Price (INR)", String.valueOf(priceInr), InputType.TYPE_CLASS_NUMBER, false, val -> {
                    int parsed = parsePositiveInt(val, priceInr);
                    priceInr = Math.max(1, Math.min(1000000, parsed));
                });
                break;
            case ID_DURATION:
                promptEditText("Duration (Days)", String.valueOf(durationDays), InputType.TYPE_CLASS_NUMBER, false, val -> {
                    int parsed = parsePositiveInt(val, durationDays);
                    durationDays = Math.max(1, Math.min(3650, parsed));
                });
                break;
            case ID_DESCRIPTION:
                promptEditText("Plan Description", description, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, true, val -> {
                    description = val;
                });
                break;
            case ID_ADD_BENEFIT:
                if (benefits.size() >= 20) {
                    BulletinFactory.of(this).createErrorBulletin("Maximum 20 benefits allowed.").show();
                    return;
                }
                promptEditText("Add Benefit", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, false, val -> {
                    if (!val.isEmpty()) {
                        benefits.add(val);
                    }
                });
                break;
            case ID_MERCHANT_VPA:
                if (!EveAdminConfig.isOwner(org.telegram.ui.eve.auth.EveAuthManager.getInstance().getCachedProfile())) {
                    BulletinFactory.of(this).createErrorBulletin("Only the Owner can change the Merchant UPI VPA.").show();
                    break;
                }
                promptEditText("Merchant UPI VPA", merchantVpa, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, false, val -> {
                    if (!val.isEmpty()) merchantVpa = val;
                });
                break;
            case ID_MERCHANT_NAME:
                promptEditText("Merchant Name", merchantName, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, false, val -> {
                    if (!val.isEmpty()) merchantName = val;
                });
                break;
            case ID_SESSION_EXPIRY:
                promptEditText("Session Expiry (Minutes)", String.valueOf(sessionExpiryMinutes), InputType.TYPE_CLASS_NUMBER, false, val -> {
                    int parsed = parsePositiveInt(val, sessionExpiryMinutes);
                    sessionExpiryMinutes = Math.max(1, Math.min(1440, parsed));
                });
                break;
            case ID_PREVIEW_CHECKOUT:
                showStudentCheckoutPreview();
                break;
            case ID_PREVIEW_QR:
                showQrPreviewDialog();
                break;
        }
    }

    private void showBenefitActions(int index) {
        Activity activity = getParentActivity();
        if (activity == null || index < 0 || index >= benefits.size()) return;
        String current = benefits.get(index);
        List<String> actions = new ArrayList<>();
        List<Integer> iconList = new ArrayList<>();
        List<Boolean> destructiveList = new ArrayList<>();
        actions.add("Edit Benefit");
        iconList.add(R.drawable.msg_edit);
        destructiveList.add(false);
        if (index > 0) {
            actions.add("Move Up");
            iconList.add(R.drawable.msg_openin);
            destructiveList.add(false);
        }
        if (index < benefits.size() - 1) {
            actions.add("Move Down");
            iconList.add(R.drawable.msg_download);
            destructiveList.add(false);
        }
        actions.add("Remove Benefit");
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
                current,
                actions.toArray(new CharSequence[0]),
                icons,
                destructive,
                which -> {
                    String chosen = actions.get(which);
                    if ("Edit Benefit".equals(chosen)) {
                        promptEditText("Edit Benefit", current, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, false, val -> {
                            if (!val.isEmpty()) benefits.set(index, val);
                        });
                    } else if ("Move Up".equals(chosen) && index > 0) {
                        benefits.remove(index);
                        benefits.add(index - 1, current);
                        dirty = true;
                        updateSubtitle();
                        updateList();
                    } else if ("Move Down".equals(chosen) && index < benefits.size() - 1) {
                        benefits.remove(index);
                        benefits.add(index + 1, current);
                        dirty = true;
                        updateSubtitle();
                        updateList();
                    } else if ("Remove Benefit".equals(chosen)) {
                        benefits.remove(index);
                        dirty = true;
                        updateSubtitle();
                        updateList();
                    }
                });
    }

    private void showStudentCheckoutPreview() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(22), dp(14), dp(22), dp(8));

        TextView planHeading = new TextView(activity);
        planHeading.setText(planName + (isEnabled ? "" : " (Hidden — Disabled)"));
        planHeading.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        planHeading.setTypeface(org.telegram.messenger.AndroidUtilities.bold());
        planHeading.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        container.addView(planHeading);

        TextView priceLine = new TextView(activity);
        String validity = isLifetime ? "Lifetime access" : (durationDays + " days validity");
        priceLine.setText("₹" + priceInr + " • " + validity);
        priceLine.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        priceLine.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        container.addView(priceLine, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 8));

        if (!TextUtils.isEmpty(description)) {
            TextView descView = new TextView(activity);
            descView.setText(description);
            descView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            descView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
            container.addView(descView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));
        }

        if (benefits.isEmpty()) {
            TextView noneView = new TextView(activity);
            noneView.setText("No benefits configured yet.");
            noneView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            noneView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
            container.addView(noneView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));
        } else {
            for (String perk : benefits) {
                TextView itemView = new TextView(activity);
                itemView.setText("• " + perk);
                itemView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
                itemView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
                container.addView(itemView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 2));
            }
        }

        TextView methodsView = new TextView(activity);
        List<String> enabledMethods = new ArrayList<>();
        if (qrEnabled) enabledMethods.add("UPI QR");
        if (upiEnabled) enabledMethods.add("UPI Intent");
        String methodSummary = enabledMethods.isEmpty() ? "No checkout methods enabled" : TextUtils.join(" & ", enabledMethods);
        methodsView.setText("\nCheckout: " + methodSummary + "\nSession expires in " + sessionExpiryMinutes + " min • " + merchantVpa);
        methodsView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        methodsView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
        container.addView(methodsView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

        showDialog(new AlertDialog.Builder(activity, rp)
                .setTitle("Student Checkout Preview")
                .setView(container)
                .setPositiveButton(LocaleController.getString(R.string.Close), null)
                .create());
    }

    private void markDirtyAndRefreshRow(View view, boolean checked) {
        dirty = true;
        if (view instanceof TextCheckCell) {
            ((TextCheckCell) view).setChecked(checked);
        }
        updateSubtitle();
        updateList();
    }

    private interface StringConsumer {
        void accept(String value);
    }

    private void promptEditText(String title, String initial, int inputType, boolean multiline, StringConsumer onApply) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(24), dp(12), dp(24), dp(8));

        EditTextBoldCursor input = new EditTextBoldCursor(activity);
        input.setInputType(inputType);
        if (multiline) {
            input.setSingleLine(false);
            input.setMinLines(4);
            input.setGravity(Gravity.TOP | Gravity.START);
        }
        input.setText(initial != null ? initial : "");
        input.setSelection(input.getText().length());
        input.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        input.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        input.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        layout.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog.Builder builder = new AlertDialog.Builder(activity, rp);
        builder.setTitle(title);
        builder.setView(layout);
        builder.setPositiveButton("Apply", (d, w) -> {
            String next = input.getText() != null ? input.getText().toString().trim() : "";
            onApply.accept(next);
            dirty = true;
            updateSubtitle();
            updateList();
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        AlertDialog dialog = builder.create();
        dialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(input));
        showDialog(dialog);
    }

    private void showQrPreviewDialog() {
        Activity activity = getParentActivity();
        if (activity == null) return;

        String uri = "upi://pay?pa=" + Uri.encode(merchantVpa)
                + "&pn=" + Uri.encode(merchantName)
                + "&am=" + priceInr
                + "&cu=INR&tn=" + Uri.encode(planName);

        EvePremiumQrSheet.showAdminPreview(this, uri, merchantVpa, planName, priceInr);
    }

    private void saveChanges() {
        if (saving) return;
        if (TextUtils.isEmpty(planName) || TextUtils.isEmpty(description) || TextUtils.isEmpty(merchantVpa) || TextUtils.isEmpty(merchantName)) {
            BulletinFactory.of(this).createErrorBulletin("Plan name, description, UPI VPA, and merchant name are required.").show();
            return;
        }
        final EveAdminModels.PremiumConfigModel model = toModel();
        StringBuilder diff = new StringBuilder();
        if (loadedModel != null) {
            EveAdminUiChrome.appendConfigDiffLine(diff, "Premium Enabled", loadedModel.isEnabled, model.isEnabled);
            EveAdminUiChrome.appendConfigDiffLine(diff, "Plan Name", loadedModel.planName, model.planName);
            EveAdminUiChrome.appendConfigDiffLine(diff, "Price (INR)", loadedModel.priceInr, model.priceInr);
            EveAdminUiChrome.appendConfigDiffLine(diff, "Lifetime", loadedModel.isLifetime, model.isLifetime);
            if (!model.isLifetime) {
                EveAdminUiChrome.appendConfigDiffLine(diff, "Duration Days", loadedModel.durationDays, model.durationDays);
            }
            EveAdminUiChrome.appendConfigDiffLine(diff, "Benefits Count", loadedModel.benefits.size(), model.benefits.size());
            EveAdminUiChrome.appendConfigDiffLine(diff, "QR Payment", loadedModel.qrEnabled, model.qrEnabled);
            EveAdminUiChrome.appendConfigDiffLine(diff, "UPI Intent", loadedModel.upiEnabled, model.upiEnabled);
            EveAdminUiChrome.appendConfigDiffLine(diff, "Merchant VPA", loadedModel.merchantVpa, model.merchantVpa);
            EveAdminUiChrome.appendConfigDiffLine(diff, "Merchant Name", loadedModel.merchantName, model.merchantName);
            EveAdminUiChrome.appendConfigDiffLine(diff, "Expiry Minutes", loadedModel.sessionExpiryMinutes, model.sessionExpiryMinutes);
        }

        EveAdminUiChrome.showConfigSafetyConfirmDialog(
                this,
                "Confirm Premium & UPI Changes",
                diff.toString(),
                "Save Settings",
                () -> {
                    saving = true;
                    updateSubtitle();
                    updateList();

                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override
                        public void onSuccess(Void data) {
                            if (destroyed) return;
                            saving = false;
                            dirty = false;
                            loadedModel = model;
                            repo.invalidateCache();
                            org.telegram.ui.eve.premium.EvePremiumRepository.getInstance().cachePlanFromAdminConfig(model);
                            updateSubtitle();
                            updateList();
                            BulletinFactory.of(EveAdminPremiumConfigFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, "Premium & UPI settings saved").show();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            saving = false;
                            updateSubtitle();
                            updateList();
                            BulletinFactory.of(EveAdminPremiumConfigFragment.this)
                                    .createErrorBulletin(message != null ? message : "Save failed").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.updatePremiumConfig(token, model);
                        repo.postSuccess(cb, null);
                    });
                });
    }

    private static int parsePositiveInt(String val, int fallback) {
        try {
            int parsed = Integer.parseInt(val.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }
}
