package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;

import androidx.annotation.Nullable;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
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

/**
 * Full-screen Telegram Card Mode Content Editor for About EVE, Privacy Policy,
 * Terms of Service, and Floating Community Link.
 */
public class EveAdminContentEditorFragment extends BaseFragment {

    public static final String MODE_ABOUT = "about";
    public static final String MODE_PRIVACY = "privacy";
    public static final String MODE_TERMS = "terms";
    public static final String MODE_FLOATING_LINK = "floating_link";

    private static final int MENU_SAVE = 1;

    private static final int ID_RETRY = 101;
    private static final int ID_TITLE_INPUT = 201;
    private static final int ID_BODY_INPUT = 202;
    private static final int ID_LINK_INPUT = 203;
    private static final int ID_PREVIEW_ROW = 301;
    private static final int ID_PUBLIC_URL_COPY = 302;
    private static final int ID_PUBLIC_URL_OPEN = 303;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final String mode;
    private final String screenLabel;

    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private EditTextBoldCursor titleInput;
    private EditTextBoldCursor bodyInput;
    private EditTextBoldCursor linkInput;
    private LinearLayout titleContainer;
    private LinearLayout bodyContainer;
    private LinearLayout linkContainer;

    private boolean loading = true;
    private boolean hasLoadedOnce = false;
    private boolean saving = false;
    private boolean destroyed = false;
    private String errorText = "";
    private String initialTitle = "";
    private String initialBody = "";
    private String initialLink = "";
    private long updatedAtMs = 0L;

    public EveAdminContentEditorFragment(String mode, String screenLabel) {
        this.mode = mode != null ? mode : MODE_ABOUT;
        this.screenLabel = screenLabel != null && !screenLabel.isEmpty() ? screenLabel : "Edit Content";
    }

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
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);
        Theme.ResourcesProvider rp = getResourceProvider();

        if (isFloatingLinkMode()) {
            linkContainer = buildFieldContainer(context);
            linkInput = buildInput(context, rp, "https://... (leave empty to hide)", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, false);
            linkContainer.addView(linkInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        } else {
            titleContainer = buildFieldContainer(context);
            titleInput = buildInput(context, rp, "Page Title", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, false);
            titleInput.setText(screenLabel);
            titleContainer.addView(titleInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            bodyContainer = buildFieldContainer(context);
            bodyInput = buildInput(context, rp, "Markdown or plain text content...", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, true);
            bodyContainer.addView(bodyInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                rp,
                screenLabel,
                isFloatingLinkMode() ? "Home floating shortcut" : "Hosted page copy",
                true,
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            handleBackPress();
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
            menu.addItem(MENU_SAVE, R.drawable.ic_ab_done, rp);
        }

        fragmentView = chrome.rootView;
        reload();
        return chrome.rootView;
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (invoked && hasUnsavedChanges()) {
            EveAdminUiChrome.showDiscardChangesDialog(this, this::finishFragment);
            return false;
        }
        return super.onBackPressed(invoked);
    }

    private void handleBackPress() {
        if (hasUnsavedChanges()) {
            EveAdminUiChrome.showDiscardChangesDialog(this, this::finishFragment);
        } else {
            finishFragment();
        }
    }

    private boolean hasUnsavedChanges() {
        if (!hasLoadedOnce) return false;
        if (isFloatingLinkMode()) {
            String cur = linkInput != null && linkInput.getText() != null ? linkInput.getText().toString().trim() : "";
            return !cur.equals(initialLink);
        }
        String curTitle = titleInput != null && titleInput.getText() != null ? titleInput.getText().toString().trim() : "";
        String curBody = bodyInput != null && bodyInput.getText() != null ? bodyInput.getText().toString() : "";
        return !curTitle.equals(initialTitle) || !curBody.equals(initialBody);
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        super.onFragmentDestroy();
    }

    private boolean isFloatingLinkMode() {
        return MODE_FLOATING_LINK.equals(mode);
    }

    private LinearLayout buildFieldContainer(Context context) {
        LinearLayout ll = new LinearLayout(context);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setPadding(dp(18), dp(10), dp(18), dp(12));
        return ll;
    }

    private EditTextBoldCursor buildInput(Context context, Theme.ResourcesProvider rp, String hint, int inputType, boolean multiline) {
        EditTextBoldCursor et = new EditTextBoldCursor(context);
        et.setHint(hint);
        et.setInputType(inputType);
        et.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        et.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        et.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        et.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        et.setBackground(null);
        if (multiline) {
            et.setSingleLine(false);
            et.setMinLines(8);
            et.setGravity(Gravity.TOP | Gravity.START);
            et.setLineSpacing(dp(3), 1f);
        }
        return et;
    }

    private void reload() {
        loading = true;
        errorText = "";
        updateList();

        if (isFloatingLinkMode()) {
            EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
                @Override
                public void onSuccess(String urlText) {
                    if (destroyed) return;
                    loading = false;
                    hasLoadedOnce = true;
                    errorText = "";
                    initialLink = urlText != null ? urlText.trim() : "";
                    if (linkInput != null) {
                        linkInput.setText(initialLink);
                    }
                    updateList();
                }

                @Override
                public void onError(String message, int httpStatus) {
                    if (destroyed) return;
                    loading = false;
                    errorText = message != null ? message : "Unable to load floating link.";
                    EveErrorReporter.reportAsyncFailure("EveAdminContentEditorFragment", "loadFloatingLink", errorText, httpStatus);
                    if (hasLoadedOnce) {
                        BulletinFactory.of(EveAdminContentEditorFragment.this).createErrorBulletin(errorText).show();
                    }
                    updateList();
                }
            };
            repo.runWithAdminToken(cb, token -> {
                JSONObject obj = repo.fetchFloatingLink(token);
                JSONObject dataObj = obj != null ? obj.optJSONObject("data") : null;
                String currentUrl = dataObj != null
                        ? dataObj.optString("url", obj.optString("url", ""))
                        : (obj != null ? obj.optString("url", "") : "");
                repo.postSuccess(cb, currentUrl);
            });
        } else {
            EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
                @Override
                public void onSuccess(JSONObject obj) {
                    if (destroyed) return;
                    loading = false;
                    hasLoadedOnce = true;
                    errorText = "";
                    initialTitle = obj != null ? obj.optString("title", screenLabel).trim() : screenLabel;
                    initialBody = obj != null ? obj.optString("body", "") : "";
                    updatedAtMs = obj != null ? Math.max(0L, obj.optLong("updated_at", obj.optLong("updatedAt", 0L))) : 0L;
                    if (titleInput != null) {
                        titleInput.setText(initialTitle);
                    }
                    if (bodyInput != null) {
                        bodyInput.setText(initialBody);
                    }
                    updateHeaderSubtitle();
                    updateList();
                }

                @Override
                public void onError(String message, int httpStatus) {
                    if (destroyed) return;
                    loading = false;
                    errorText = message != null ? message : "Unable to load content.";
                    EveErrorReporter.reportAsyncFailure("EveAdminContentEditorFragment", "loadAppContent", errorText, httpStatus);
                    if (hasLoadedOnce) {
                        BulletinFactory.of(EveAdminContentEditorFragment.this).createErrorBulletin(errorText).show();
                    }
                    updateList();
                }
            };
            repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchAppContent(token, mode)));
        }
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
        if (chrome != null) {
            if (!loading && !hasLoadedOnce && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Content", errorText, this::reload);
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
                    "Retry Loading Content",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        if (loading && TextUtils.isEmpty(errorText)) {
            for (int i = 0; i < 4; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (isFloatingLinkMode()) {
            items.add(UItem.asHeader("Community URL"));
            items.add(UItem.asCustom(ID_LINK_INPUT, linkContainer));
            items.add(UItem.asShadow("Must start with http:// or https://, or leave empty to hide the home shortcut. Tap the top-right checkmark to save."));
        } else {
            items.add(UItem.asHeader("Page Title"));
            items.add(UItem.asCustom(ID_TITLE_INPUT, titleContainer));
            items.add(UItem.asShadow(null));

            items.add(UItem.asHeader("Page Content"));
            items.add(UItem.asCustom(ID_BODY_INPUT, bodyContainer));
            items.add(UItem.asShadow("Supports plain text or basic Markdown headings and links. Tap the top-right checkmark to publish."));

            items.add(UItem.asHeader("Preview & Public Link"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_PREVIEW_ROW,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_openin,
                    "Preview Page",
                    "Inspect rendered title and body before publishing",
                    "Preview"));
            String publicUrl = getPublicLegalUrl();
            if (!publicUrl.isEmpty()) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_PUBLIC_URL_OPEN,
                        IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                        R.drawable.msg_link,
                        "Open Public Worker Page",
                        publicUrl,
                        "Open"));
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_PUBLIC_URL_COPY,
                        IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                        R.drawable.msg_copy,
                        "Copy Public URL",
                        "Play Console & web legal page link",
                        "Copy"));
            }
            items.add(UItem.asShadow(updatedAtMs > 0L
                    ? "Last updated: " + EveAdminUiChrome.formatDateTime(updatedAtMs)
                    : "Not published yet — save changes to generate the public hosted page."));
        }
    }

    private String getPublicLegalUrl() {
        if (MODE_ABOUT.equals(mode)) {
            return org.telegram.ui.eve.auth.EveBackendClient.DEFAULT_WORKER_BASE_URL + "/legal/about";
        }
        if (MODE_PRIVACY.equals(mode)) {
            return org.telegram.ui.eve.auth.EveBackendClient.DEFAULT_WORKER_BASE_URL + "/legal/privacy";
        }
        if (MODE_TERMS.equals(mode)) {
            return org.telegram.ui.eve.auth.EveBackendClient.DEFAULT_WORKER_BASE_URL + "/legal/terms";
        }
        return "";
    }

    private void updateHeaderSubtitle() {
        if (simpleActionBar == null || isFloatingLinkMode()) return;
        if (updatedAtMs > 0L) {
            simpleActionBar.setSubtitle("Updated " + EveAdminUiChrome.formatDateTime(updatedAtMs));
        } else {
            simpleActionBar.setSubtitle("Hosted page copy");
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_RETRY) {
            reload();
        } else if (item.id == ID_PREVIEW_ROW) {
            showPagePreviewDialog();
        } else if (item.id == ID_PUBLIC_URL_COPY) {
            String url = getPublicLegalUrl();
            if (!url.isEmpty() && AndroidUtilities.addToClipboard(url)) {
                BulletinFactory.of(this).createCopyBulletin("Public URL copied").show();
            }
        } else if (item.id == ID_PUBLIC_URL_OPEN) {
            String url = getPublicLegalUrl();
            if (!url.isEmpty() && getParentActivity() != null) {
                org.telegram.messenger.browser.Browser.openUrl(getParentActivity(), url);
            }
        }
    }

    private void showPagePreviewDialog() {
        if (getParentActivity() == null) return;
        String title = titleInput != null && titleInput.getText() != null ? titleInput.getText().toString().trim() : screenLabel;
        String body = bodyInput != null && bodyInput.getText() != null ? bodyInput.getText().toString().trim() : "";
        String url = getPublicLegalUrl();
        String msg = (body.isEmpty() ? "(No content entered yet)" : body)
                + (!url.isEmpty() ? "\n\nPublic URL:\n" + url : "");
        new org.telegram.ui.ActionBar.AlertDialog.Builder(getParentActivity(), getResourceProvider())
                .setTitle(title.isEmpty() ? screenLabel : title)
                .setMessage(msg)
                .setPositiveButton(org.telegram.messenger.LocaleController.getString(R.string.Close), null)
                .show();
    }

    private void saveChanges() {
        if (saving) return;

        if (isFloatingLinkMode()) {
            String url = linkInput != null && linkInput.getText() != null ? linkInput.getText().toString().trim() : "";
            if (!url.isEmpty() && !(url.startsWith("https://") || url.startsWith("http://"))) {
                BulletinFactory.of(this).createErrorBulletin("URL must start with https:// or http:// (or leave empty).").show();
                return;
            }
            saving = true;
            updateList();
            EveAdminRepository.ResultCallback<Void> cb = saveCallback("Floating community link saved");
            repo.runWithAdminToken(cb, token -> {
                repo.updateFloatingLink(token, url);
                repo.postSuccess(cb, null);
            });
        } else {
            String title = titleInput != null && titleInput.getText() != null ? titleInput.getText().toString().trim() : "";
            String body = bodyInput != null && bodyInput.getText() != null ? bodyInput.getText().toString() : "";
            if (title.isEmpty()) {
                BulletinFactory.of(this).createErrorBulletin("Title cannot be empty.").show();
                return;
            }
            saving = true;
            updateList();
            EveAdminRepository.ResultCallback<Void> cb = saveCallback(screenLabel + " saved");
            repo.runWithAdminToken(cb, token -> {
                repo.updateAppContent(token, mode, title, body);
                repo.postSuccess(cb, null);
            });
        }
    }

    private EveAdminRepository.ResultCallback<Void> saveCallback(String okMsg) {
        return new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                saving = false;
                if (isFloatingLinkMode()) {
                    initialLink = linkInput != null && linkInput.getText() != null ? linkInput.getText().toString().trim() : "";
                } else {
                    initialTitle = titleInput != null && titleInput.getText() != null ? titleInput.getText().toString().trim() : "";
                    initialBody = bodyInput != null && bodyInput.getText() != null ? bodyInput.getText().toString() : "";
                    updatedAtMs = System.currentTimeMillis();
                    updateHeaderSubtitle();
                }
                AndroidUtilities.hideKeyboard(fragmentView);
                updateList();
                BulletinFactory.of(EveAdminContentEditorFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, okMsg).show();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                saving = false;
                updateList();
                BulletinFactory.of(EveAdminContentEditorFragment.this)
                        .createErrorBulletin(message != null ? message : "Save failed.").show();
            }
        };
    }
}
