package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.Nullable;

import org.json.JSONArray;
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
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Full-screen Crash Reports, App & API Errors, and Security Alerts Monitor.
 * Presents human-readable explanations, affected screens, full stack report copying,
 * and one-tap crash resolution.
 */
public class EveAdminCrashReportsFragment extends BaseFragment {

    private static final int TAB_CRASHES = 0;
    private static final int TAB_APP_ERRORS = 1;
    private static final int TAB_SECURITY = 2;

    private static final int MENU_SEARCH = 1;
    private static final int ID_TOGGLE_RESOLVED = 101;
    private static final int ID_RETRY = 102;
    private static final int BASE_ITEM_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final EveAdminModels.AdminProfile profile;
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    @Nullable private EveAdminUiChrome.PagerTabs pagerTabs;

    private int activeTab = TAB_CRASHES;
    private boolean showResolved = false;
    private boolean loading = true;
    private boolean destroyed = false;
    private String errorText = "";
    private String searchQuery = "";

    private List<EveAdminModels.CrashSignatureItem> crashes = Collections.emptyList();
    private List<EveAdminModels.SecurityEventItem> allEvents = Collections.emptyList();
    private int securityCount = 0;
    private int appErrorCount = 0;
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

    public EveAdminCrashReportsFragment(@Nullable EveAdminModels.AdminProfile profile) {
        this.profile = profile;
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
        return null;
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
        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "System & Security Monitor",
                "Crashes, app errors & security alerts",
                true,
                true,
                this::fillItems,
                this::onClick,
                this::onLongClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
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
                true,
                Theme.key_windowBackgroundGray,
                buildTabLabels(),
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
                tabIdx -> {
                    if (tabIdx != null && tabIdx >= 0 && tabIdx <= 2) {
                        activeTab = tabIdx;
                        listView = pagerTabs.getActiveListView();
                        updateSubtitle();
                        updateEmptyStates();
                    }
                }
        );
        listView = pagerTabs.getActiveListView();
        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            EveAdminUiChrome.attachSearchItem(menu, MENU_SEARCH, "Search crashes or errors", getResourceProvider(), q -> {
                searchQuery = q;
                updateList();
            });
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
        initialRefreshGate.cancel();
        autoSync.destroy();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private String[] buildTabLabels() {
        return new String[] {
                "Crashes (" + crashes.size() + ")",
                "Errors (" + appErrorCount + ")",
                "Security (" + securityCount + ")"
        };
    }

    private void reload() {
        if (destroyed) return;
        loading = crashes.isEmpty() && allEvents.isEmpty();
        errorText = "";
        if (loading) {
            updateList();
        }
        final String crashStatus = showResolved ? "resolved" : "open";
        EveAdminRepository.ResultCallback<Object> cb = new EveAdminRepository.ResultCallback<Object>() {
            @Override
            public void onSuccess(Object ignored) {}

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                loading = false;
                autoSync.markSynced();
                errorText = message != null ? message : "Unable to load monitoring telemetry.";
                EveErrorReporter.reportAsyncFailure("EveAdminCrashReportsFragment", "loadMonitoringTelemetry", errorText, httpStatus);
                if (!crashes.isEmpty() || !allEvents.isEmpty()) {
                    BulletinFactory.of(EveAdminCrashReportsFragment.this).createErrorBulletin(errorText).show();
                }
                updateSubtitle();
                updateList();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            List<EveAdminModels.CrashSignatureItem> fetchedCrashes = repo.fetchCrashSignatures(token, crashStatus);
            EveAdminModels.SecurityEventsBundle bundle = repo.fetchSecurityEvents(token);
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed) return;
                loading = false;
                errorText = "";
                autoSync.markSynced();
                crashes = fetchedCrashes != null ? fetchedCrashes : Collections.emptyList();
                if (bundle != null) {
                    allEvents = bundle.events;
                    securityCount = bundle.securityCount;
                    appErrorCount = bundle.errorCount;
                }
                updateTabLabels();
                updateSubtitle();
                updateList();
            });
        });
    }

    private void updateTabLabels() {
        if (pagerTabs != null) {
            pagerTabs.setTabs(buildTabLabels(), activeTab);
        }
    }

    private void updateSubtitle() {
        if (simpleActionBar == null) return;
        if (!errorText.isEmpty() && crashes.isEmpty() && allEvents.isEmpty()) {
            simpleActionBar.setSubtitle("Unable to load");
            return;
        }
        if (activeTab == TAB_CRASHES) {
            simpleActionBar.setSubtitle(crashes.size() + (showResolved ? " resolved crash(es)" : " open crash(es)"));
        } else if (activeTab == TAB_APP_ERRORS) {
            simpleActionBar.setSubtitle(appErrorCount + " backend/app error(s)");
        } else {
            simpleActionBar.setSubtitle(securityCount + " security alert(s)");
        }
    }

    private void updateList() {
        if (pagerTabs != null) {
            listView = pagerTabs.getActiveListView();
            pagerTabs.updateAll(EveAdminUiChrome.shouldAnimateListUpdates(this));
            updateEmptyStates();
        }
    }

    private void updateEmptyStates() {
        if (pagerTabs == null) return;
        for (int tab = 0; tab < 3; tab++) {
            if (!loading && crashes.isEmpty() && allEvents.isEmpty() && !errorText.isEmpty()) {
                pagerTabs.showEmptyState(tab, "Couldn't Load Monitoring Data", errorText,
                        org.telegram.ui.Components.StickerEmptyView.STICKER_TYPE_NO_CONTACTS, "Retry", this::reload);
                continue;
            }
            if (loading && crashes.isEmpty() && allEvents.isEmpty()) {
                pagerTabs.hideEmptyState(tab);
                continue;
            }
            if (tab == TAB_CRASHES) {
                List<EveAdminModels.CrashSignatureItem> vis = getFilteredCrashes();
                if (vis.isEmpty()) {
                    pagerTabs.showEmptyState(
                            tab,
                            showResolved ? "No Resolved Crashes" : "Zero Active Crashes",
                            !searchQuery.trim().isEmpty()
                                    ? "No crash signatures match \"" + searchQuery.trim() + "\"."
                                    : (showResolved
                                            ? "No resolved crash signatures recorded."
                                            : "All reported crash signatures are resolved."),
                            org.telegram.ui.Components.StickerEmptyView.STICKER_TYPE_SEARCH,
                            showResolved ? "Show Open Crashes" : "Show Resolved Crashes",
                            () -> {
                                showResolved = !showResolved;
                                reload();
                            });
                } else {
                    pagerTabs.hideEmptyState(tab);
                }
            } else {
                List<EveAdminModels.SecurityEventItem> evs = getTabEvents(tab);
                if (evs.isEmpty()) {
                    pagerTabs.showEmptyState(
                            tab,
                            tab == TAB_SECURITY ? "No Security Alerts" : "No App or API Errors",
                            tab == TAB_SECURITY
                                    ? "No unauthorized admin probes or rate-limit alerts recorded."
                                    : "No failed submissions or generation errors recorded.",
                            org.telegram.ui.Components.StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                            null,
                            null);
                } else {
                    pagerTabs.hideEmptyState(tab);
                }
            }
        }
    }

    private List<EveAdminModels.CrashSignatureItem> getFilteredCrashes() {
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        if (q.isEmpty()) return crashes;
        List<EveAdminModels.CrashSignatureItem> out = new ArrayList<>();
        for (EveAdminModels.CrashSignatureItem c : crashes) {
            if (c.plainEnglishSummary.toLowerCase(Locale.US).contains(q)
                    || c.exceptionClass.toLowerCase(Locale.US).contains(q)
                    || c.topFrame.toLowerCase(Locale.US).contains(q)
                    || c.whereItHappened.toLowerCase(Locale.US).contains(q)) {
                out.add(c);
            }
        }
        return out;
    }

    private List<EveAdminModels.SecurityEventItem> getTabEvents() {
        return getTabEvents(activeTab);
    }

    private List<EveAdminModels.SecurityEventItem> getTabEvents(int tabIndex) {
        List<EveAdminModels.SecurityEventItem> out = new ArrayList<>();
        boolean wantSecurity = tabIndex == TAB_SECURITY;
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        for (EveAdminModels.SecurityEventItem e : allEvents) {
            if (e.isSecurityAlert() == wantSecurity) {
                if (q.isEmpty()
                        || e.plainEnglishTitle.toLowerCase(Locale.US).contains(q)
                        || e.plainEnglishDetail.toLowerCase(Locale.US).contains(q)
                        || e.category.toLowerCase(Locale.US).contains(q)) {
                    out.add(e);
                }
            }
        }
        return out;
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        fillTabItems(activeTab, items, adapter);
    }

    private void fillTabItems(int tabIndex, ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asSpace(dp(8)));

        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.eve_ic_fluent_retake,
                    "Retry Loading Telemetry",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        if (loading && crashes.isEmpty() && allEvents.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (tabIndex == TAB_CRASHES) {
            UItem resolvedToggle = UItem.asCheck(ID_TOGGLE_RESOLVED, "Show Resolved Crashes");
            resolvedToggle.checked = showResolved;
            items.add(resolvedToggle);
            items.add(UItem.asShadow(null));

            List<EveAdminModels.CrashSignatureItem> visibleCrashes = getFilteredCrashes();
            if (visibleCrashes.isEmpty()) {
                return;
            }
            items.add(UItem.asHeader(showResolved ? "Resolved Crash Signatures" : "Active Crash Queue"));
            for (int i = 0; i < visibleCrashes.size(); i++) {
                EveAdminModels.CrashSignatureItem c = visibleCrashes.get(i);
                String title = !TextUtils.isEmpty(c.plainEnglishSummary)
                        ? c.plainEnglishSummary
                        : buildFallbackCrashTitle(c);
                String where = !TextUtils.isEmpty(c.whereItHappened) ? c.whereItHappened : c.topFrame;
                String sub = where + " • Last seen " + EveAdminUiChrome.formatDateTime(c.lastSeen);
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_ITEM_ID + i,
                        c.isResolved() ? IconBackgroundColors.GREEN.top : IconBackgroundColors.RED.top,
                        c.isResolved() ? IconBackgroundColors.GREEN.bottom : IconBackgroundColors.RED.bottom,
                        c.isResolved() ? R.drawable.eve_ic_fluent_review : R.drawable.eve_ic_fluent_flag,
                        title,
                        sub,
                        c.occurrenceCount + "x"));
            }
            items.add(UItem.asShadow("Tap any crash to view device details, copy full report, or mark it fixed."));
            return;
        }

        List<EveAdminModels.SecurityEventItem> tabEvents = getTabEvents(tabIndex);
        if (tabEvents.isEmpty()) {
            return;
        }
        items.add(UItem.asHeader(tabIndex == TAB_SECURITY ? "Security & Access Alerts" : "App & Backend API Errors"));
        for (int i = 0; i < tabEvents.size(); i++) {
            EveAdminModels.SecurityEventItem ev = tabEvents.get(i);
            IconBackgroundColors bg;
            int iconRes;
            if ("high".equalsIgnoreCase(ev.severity)) {
                bg = IconBackgroundColors.RED;
                iconRes = R.drawable.msg_warning;
            } else if ("medium".equalsIgnoreCase(ev.severity)) {
                bg = IconBackgroundColors.ORANGE;
                iconRes = R.drawable.msg_report;
            } else {
                bg = IconBackgroundColors.BLUE;
                iconRes = R.drawable.msg_info;
            }
            String sub = ev.plainEnglishDetail + " • " + EveAdminUiChrome.formatDateTime(ev.timestamp);
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_ITEM_ID + i,
                    bg.top, bg.bottom,
                    iconRes,
                    !ev.plainEnglishTitle.isEmpty() ? ev.plainEnglishTitle : EveAdminUiChrome.formatActionTitle(ev.category),
                    sub,
                    "HTTP " + ev.status));
        }
        items.add(UItem.asShadow("Telemetry is sourced live from D1 operation & auth protection logs."));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_RETRY) {
            reload();
            return;
        }
        if (item.id == ID_TOGGLE_RESOLVED) {
            showResolved = !showResolved;
            crashes = Collections.emptyList();
            reload();
            return;
        }
        int idx = item.id - BASE_ITEM_ID;
        if (activeTab == TAB_CRASHES) {
            List<EveAdminModels.CrashSignatureItem> visible = getFilteredCrashes();
            if (idx >= 0 && idx < visible.size()) {
                openCrashDetail(visible.get(idx));
            }
        } else {
            List<EveAdminModels.SecurityEventItem> tabEvents = getTabEvents();
            if (idx >= 0 && idx < tabEvents.size()) {
                openSecurityEventDetail(tabEvents.get(idx));
            }
        }
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (item == null || view == null || item.id < BASE_ITEM_ID) return false;
        int idx = item.id - BASE_ITEM_ID;
        if (activeTab == TAB_CRASHES) {
            List<EveAdminModels.CrashSignatureItem> visible = getFilteredCrashes();
            if (idx < 0 || idx >= visible.size()) return false;
            EveAdminModels.CrashSignatureItem crash = visible.get(idx);
            ItemOptions options = EveAdminUiChrome.applyRoundedPopupScrim(
                    ItemOptions.makeOptions(this, view), listView, view, getResourceProvider());
            options.add(R.drawable.msg_openin, "Open Details", () -> openCrashDetail(crash));
            options.add(R.drawable.msg_copy, "Copy Summary", () -> {
                AndroidUtilities.addToClipboard(crash.exceptionClass + " @ " + crash.topFrame + "\n" + crash.sanitizedMessage);
                BulletinFactory.of(this).createCopyBulletin("Crash summary copied").show();
            });
            options.show();
            return true;
        }
        return false;
    }

    private void openCrashDetail(EveAdminModels.CrashSignatureItem crash) {
        Activity act = getParentActivity();
        if (act == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(16), dp(20), dp(16));

        String causeText = !TextUtils.isEmpty(crash.plainEnglishSummary)
                ? crash.plainEnglishSummary
                : buildFallbackCrashTitle(crash);
        String whereText = !TextUtils.isEmpty(crash.whereItHappened) ? crash.whereItHappened : crash.topFrame;

        addSectionText(act, root, "What Went Wrong", causeText, true, rp);
        addSectionText(act, root, "Where It Happened", whereText, false, rp);
        final TextView deviceInfoView = addSectionText(act, root, "Impact & Device Info",
                crash.occurrenceCount + " occurrences • Last seen " + EveAdminUiChrome.formatDateTime(crash.lastSeen) + "\nLoading device & version details...", false, rp);

        final TextView stackHeader = new TextView(act);
        stackHeader.setText("Show Technical Stack Trace ▾");
        stackHeader.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        stackHeader.setTypeface(AndroidUtilities.bold());
        stackHeader.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        stackHeader.setPadding(0, dp(10), 0, dp(6));
        root.addView(stackHeader);

        final TextView stackView = new TextView(act);
        stackView.setText(crash.exceptionClass + "\n" + crash.topFrame + (crash.sanitizedMessage.isEmpty() ? "" : "\n" + crash.sanitizedMessage));
        stackView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        stackView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
        stackView.setVisibility(View.GONE);
        stackView.setPadding(dp(10), dp(8), dp(10), dp(8));
        stackView.setBackground(Theme.createRoundRectDrawable(dp(8),
                Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp), 0.10f)));
        root.addView(stackView);

        stackHeader.setOnClickListener(v -> {
            boolean show = stackView.getVisibility() != View.VISIBLE;
            stackView.setVisibility(show ? View.VISIBLE : View.GONE);
            stackHeader.setText(show ? "Hide Technical Stack Trace ▴" : "Show Technical Stack Trace ▾");
        });

        final String[] fullReportHolder = new String[] {
                buildFullCrashClipboardReport(crash, causeText, whereText, null)
        };

        LinearLayout buttonsRow = new LinearLayout(act);
        buttonsRow.setOrientation(LinearLayout.HORIZONTAL);
        buttonsRow.setPadding(0, dp(16), 0, 0);

        TextView copyBtn = EveAdminDialogUi.makeTintedSheetButton(act, "Copy Full Report",
                Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        buttonsRow.addView(copyBtn, LayoutHelper.createLinear(0, 48, 1f, 0, 0, 6, 0));

        BottomSheet sheet = new BottomSheet(act, false, rp);
        copyBtn.setOnClickListener(v -> {
            AndroidUtilities.addToClipboard(fullReportHolder[0]);
            BulletinFactory.of(EveAdminCrashReportsFragment.this).createCopyBulletin("Crash report copied").show();
        });

        if (!crash.isResolved()) {
            TextView resolveBtn = EveAdminDialogUi.makeTintedSheetButton(act, "Mark Fixed", Theme.getColor(Theme.key_windowBackgroundWhiteGreenText, rp));
            resolveBtn.setOnClickListener(v -> {
                sheet.dismiss();
                markCrashResolved(crash);
            });
            buttonsRow.addView(resolveBtn, LayoutHelper.createLinear(0, 48, 1f, 6, 0, 0, 0));
        } else if (profile != null && profile.isOwner) {
            TextView deleteBtn = EveAdminDialogUi.makeTintedSheetButton(act, "Delete", Theme.getColor(Theme.key_text_RedRegular, rp));
            deleteBtn.setOnClickListener(v -> {
                sheet.dismiss();
                deleteCrashSignature(crash);
            });
            buttonsRow.addView(deleteBtn, LayoutHelper.createLinear(0, 48, 1f, 6, 0, 0, 0));
        }

        root.addView(buttonsRow);

        ScrollView scroll = new ScrollView(act);
        scroll.addView(root);
        sheet.setCustomView(scroll);
        showDialog(sheet);

        EveAdminRepository.ResultCallback<EveAdminModels.CrashDetailBundle> detailCb =
                new EveAdminRepository.ResultCallback<EveAdminModels.CrashDetailBundle>() {
                    @Override
                    public void onSuccess(EveAdminModels.CrashDetailBundle bundle) {
                        if (destroyed || bundle == null) return;
                        StringBuilder info = new StringBuilder();
                        info.append(crash.occurrenceCount).append(" occurrences • Last seen ")
                                .append(EveAdminUiChrome.formatDateTime(crash.lastSeen));
                        if (!bundle.incidents.isEmpty()) {
                            EveAdminModels.CrashIncidentItem latest = bundle.incidents.get(0);
                            info.append("\nLatest: v").append(latest.appVersionName.isEmpty() ? "?" : latest.appVersionName)
                                    .append(" (").append(latest.appVersionCode).append(")")
                                    .append(" • ").append(latest.deviceModel.isEmpty() ? "Android" : latest.deviceModel)
                                    .append(" (API ").append(latest.androidSdk).append(")");
                            String framesText = formatFramesJson(latest.sanitizedFramesJson);
                            if (!framesText.isEmpty()) {
                                stackView.setText(crash.exceptionClass
                                        + (crash.sanitizedMessage.isEmpty() ? "" : ": " + crash.sanitizedMessage)
                                        + "\n\n" + framesText);
                            }
                        }
                        deviceInfoView.setText(info.toString());
                        fullReportHolder[0] = buildFullCrashClipboardReport(crash, causeText, whereText, bundle);
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        EveErrorReporter.reportAsyncFailure("EveAdminCrashReportsFragment", "fetchCrashDetail", message, httpStatus);
                        if (!destroyed) {
                            deviceInfoView.setText(crash.occurrenceCount + " occurrences • Last seen "
                                    + EveAdminUiChrome.formatDateTime(crash.lastSeen)
                                    + "\nDetail load failed: " + (message != null ? message : "Unknown error"));
                        }
                    }
                };
        repo.runWithAdminToken(detailCb, token -> repo.postSuccess(detailCb, repo.fetchCrashDetail(token, crash.signature)));
    }

    private void markCrashResolved(EveAdminModels.CrashSignatureItem crash) {
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void ignored) {
                if (destroyed) return;
                List<EveAdminModels.CrashSignatureItem> next = new ArrayList<>();
                for (EveAdminModels.CrashSignatureItem item : crashes) {
                    if (!TextUtils.equals(item.signature, crash.signature)) {
                        next.add(item);
                    }
                }
                crashes = next;
                updateTabLabels();
                updateSubtitle();
                updateList();
                BulletinFactory.of(EveAdminCrashReportsFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Marked fixed and cleared from active queue.").show();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (!destroyed) {
                    BulletinFactory.of(EveAdminCrashReportsFragment.this).createErrorBulletin(message).show();
                }
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.resolveCrashSignature(token, crash.signature);
            repo.postSuccess(cb, null);
        });
    }

    private void deleteCrashSignature(EveAdminModels.CrashSignatureItem crash) {
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void ignored) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminCrashReportsFragment.this)
                        .createSimpleBulletin(R.raw.ic_delete, "Crash signature deleted.").show();
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (!destroyed) {
                    BulletinFactory.of(EveAdminCrashReportsFragment.this).createErrorBulletin(message).show();
                }
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.deleteCrashSignature(token, crash.signature);
            repo.postSuccess(cb, null);
        });
    }

    private void openSecurityEventDetail(EveAdminModels.SecurityEventItem ev) {
        Activity act = getParentActivity();
        if (act == null) return;
        String report = "Title: " + ev.plainEnglishTitle
                + "\nCategory: " + ev.category
                + "\nSeverity: " + ev.severity.toUpperCase(Locale.US)
                + "\nHTTP Status: " + ev.status
                + "\nOperation: " + ev.operation
                + "\nTime: " + EveAdminUiChrome.formatDateTime(ev.timestamp)
                + (ev.correlationId.isEmpty() ? "" : "\nContext: " + ev.correlationId)
                + "\n\nSummary:\n" + ev.plainEnglishDetail;
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle(ev.isSecurityAlert() ? "Security Alert" : "App / API Error")
                .setMessage(report)
                .setPositiveButton("Copy Report", (d, w) -> {
                    AndroidUtilities.addToClipboard(report);
                    BulletinFactory.of(this).createCopyBulletin("Report copied").show();
                })
                .setNegativeButton(LocaleController.getString(R.string.Close), null)
                .create());
    }

    private static TextView addSectionText(Context ctx, LinearLayout parent, String label, String value, boolean boldValue, Theme.ResourcesProvider rp) {
        TextView lbl = new TextView(ctx);
        lbl.setText(label);
        lbl.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        lbl.setTypeface(AndroidUtilities.bold());
        lbl.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
        lbl.setPadding(0, dp(8), 0, dp(2));
        parent.addView(lbl);

        TextView val = new TextView(ctx);
        val.setText(value);
        val.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        if (boldValue) {
            val.setTypeface(AndroidUtilities.bold());
        }
        val.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        parent.addView(val);
        return val;
    }

    private static String buildFallbackCrashTitle(EveAdminModels.CrashSignatureItem c) {
        String ex = c.exceptionClass;
        if (ex.contains("NullPointerException")) return "Missing null value accessed in app";
        if (ex.contains("OutOfMemoryError")) return "Device ran out of memory";
        if (ex.contains("IllegalStateException")) return "Screen lifecycle state error";
        int dot = ex.lastIndexOf('.');
        String shortName = dot >= 0 && dot + 1 < ex.length() ? ex.substring(dot + 1) : ex;
        return shortName.isEmpty() ? "Unexpected app crash" : shortName;
    }

    private static String formatFramesJson(String json) {
        if (json == null || json.trim().isEmpty()) return "";
        try {
            JSONArray arr = new JSONArray(json);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                if (i > 0) sb.append('\n');
                sb.append("at ").append(arr.optString(i, ""));
            }
            return sb.toString();
        } catch (Throwable ignored) {
            // Raw text stacktrace fallback is expected when stored frames are not a JSON array.
            return json;
        }
    }

    private static String buildFullCrashClipboardReport(
            EveAdminModels.CrashSignatureItem crash,
            String causeText,
            String whereText,
            @Nullable EveAdminModels.CrashDetailBundle bundle) {
        StringBuilder sb = new StringBuilder();
        sb.append("EVE Crash Report\n");
        sb.append("Cause: ").append(causeText).append('\n');
        sb.append("Where: ").append(whereText).append('\n');
        sb.append("Occurrences: ").append(crash.occurrenceCount).append('\n');
        sb.append("Last Seen: ").append(EveAdminUiChrome.formatDateTime(crash.lastSeen)).append('\n');
        sb.append("Signature: ").append(crash.signature).append('\n');
        sb.append("Exception: ").append(crash.exceptionClass).append('\n');
        if (!crash.sanitizedMessage.isEmpty()) {
            sb.append("Message: ").append(crash.sanitizedMessage).append('\n');
        }
        sb.append("Top Frame: ").append(crash.topFrame).append('\n');
        if (bundle != null && !bundle.incidents.isEmpty()) {
            EveAdminModels.CrashIncidentItem latest = bundle.incidents.get(0);
            sb.append("Version: ").append(latest.appVersionName).append(" (").append(latest.appVersionCode).append(")\n");
            sb.append("Device: ").append(latest.deviceModel).append(" (API ").append(latest.androidSdk).append(")\n");
            String frames = formatFramesJson(latest.sanitizedFramesJson);
            if (!frames.isEmpty()) {
                sb.append("\nStack Trace:\n").append(frames);
            }
        }
        return sb.toString();
    }
}
