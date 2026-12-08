/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;
import androidx.recyclerview.widget.RecyclerView;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.admin.EveAdminAvatarChrome;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.admin.EveAdminRepository;
import org.telegram.ui.eve.admin.EveAdminStudentDetailFragment;
import org.telegram.ui.eve.admin.EveAdminUiChrome;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Edge-to-Edge Telegram-native Leaderboard with HD animated Hero & Top-3 Podium,
 * non-interactive student mode cards (zero click/ripple feedback on visuals),
 * Your Rank summary, silent foreground auto-sync, and Admin-only inspection.
 */
public class EveLeaderboardFragment extends BaseFragment {

    private static final int ID_RETRY = 100;
    private static final int ID_HERO_PODIUM = 150;
    private static final int ID_RANK_SUMMARY = 200;
    private static final int BASE_ENTRY_ID = 1000;

    private final String examIdOrOverall;
    private final String titleText;
    private final boolean adminInspectionMode;
    private UniversalRecyclerView listView;
    private EveExamModels.LeaderboardBundle bundle;
    private boolean loading = true;
    private boolean openingStudent = false;
    private boolean destroyed = false;
    private String errorMessage = "";
    private String currentUid = "";
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::loadData);

    public EveLeaderboardFragment(String examIdOrOverall, String titleText) {
        this(examIdOrOverall, titleText, false);
    }

    public EveLeaderboardFragment(String examIdOrOverall, String titleText, boolean adminInspectionMode) {
        this.examIdOrOverall = examIdOrOverall != null && !examIdOrOverall.trim().isEmpty()
                ? examIdOrOverall.trim()
                : "overall";
        this.titleText = titleText != null && !titleText.trim().isEmpty()
                ? titleText.trim()
                : LocaleController.getString(R.string.EveLeaderboard);
        this.adminInspectionMode = isInspectionInteractive(adminInspectionMode, EveAdminConfig.isAdminAvailable());
        try {
            FirebaseUser u = FirebaseAuth.getInstance().getCurrentUser();
            if (u != null && u.getUid() != null) {
                currentUid = u.getUid();
            }
        } catch (Throwable ignored) {
        }
    }

    public static boolean isInspectionInteractive(boolean adminInspectionMode, boolean adminAvailable) {
        return adminInspectionMode && adminAvailable;
    }

    public static boolean areVisualCardsClickable() {
        return false;
    }

    public boolean isAdminInspectionMode() {
        return adminInspectionMode;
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

        EveExamModels.LeaderboardBundle cached = EveExamRepository.getInstance().getCachedLeaderboard(examIdOrOverall);
        if (cached != null) {
            bundle = cached;
            loading = false;
        }

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                LocaleController.getString(R.string.EveLeaderboard),
                titleText,
                false,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        }
                    }
                },
                this::onThemeColorsUpdated
        );
        listView = chrome.listView;
        fragmentView = chrome.rootView;
        loadData();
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

    private void onThemeColorsUpdated() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.notifyDataSetChanged();
        }
    }

    private void loadData() {
        loading = bundle == null;
        errorMessage = "";
        if (loading) {
            updateList();
        }
        EveExamRepository.getInstance().loadLeaderboard(examIdOrOverall, (loaded, err) -> {
            if (destroyed) return;
            boolean wasNull = bundle == null;
            loading = false;
            autoSync.markSynced();
            if (loaded != null) {
                boolean changed = wasNull || !leaderboardEquals(bundle, loaded);
                bundle = loaded;
                errorMessage = "";
                if (changed) {
                    updateList();
                }
            } else {
                errorMessage = err != null ? err : "Unable to load leaderboard.";
                if (wasNull) {
                    updateList();
                }
            }
        });
    }

    private static boolean leaderboardEquals(EveExamModels.LeaderboardBundle a, EveExamModels.LeaderboardBundle b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a.entries.size() != b.entries.size()) return false;
        for (int i = 0; i < a.entries.size(); i++) {
            EveExamModels.LeaderboardEntry ea = a.entries.get(i);
            EveExamModels.LeaderboardEntry eb = b.entries.get(i);
            if (!TextUtils.equals(ea.userId, eb.userId)
                    || Double.compare(ea.score, eb.score) != 0
                    || ea.timeTakenSeconds != eb.timeTakenSeconds) {
                return false;
            }
        }
        if (!Objects.equals(a.theme, b.theme)) {
            return false;
        }
        if (a.stats == null && b.stats == null) return true;
        if (a.stats == null || b.stats == null) return false;
        return a.stats.participants == b.stats.participants
                && Objects.equals(a.stats.myRank, b.stats.myRank)
                && Objects.equals(a.stats.myScore, b.stats.myScore);
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (loading && bundle == null) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }
        if (!errorMessage.isEmpty() && bundle == null) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Leaderboard",
                    errorMessage,
                    "Retry"));
            return;
        }

        EveExamModels.LeaderboardTheme activeTheme = bundle != null && bundle.theme != null
                ? bundle.theme
                : EveExamRepository.getInstance().getCachedGlobalLeaderboardTheme();
        List<EveExamModels.LeaderboardEntry> allEntries = bundle != null ? bundle.entries : Collections.emptyList();
        boolean canInspect = isInspectionInteractive(adminInspectionMode, EveAdminConfig.isAdminAvailable());
        PodiumTapHandler podiumTapHandler = canInspect ? this::openAdminStudentProfile : null;
        items.add(HeroPodiumFactory.of(
                ID_HERO_PODIUM,
                examIdOrOverall,
                titleText,
                activeTheme,
                allEntries,
                adminInspectionMode ? "" : currentUid,
                bundle != null ? bundle.stats : null,
                podiumTapHandler));

        if (bundle != null && bundle.stats != null) {
            items.add(RankSummaryFactory.of(ID_RANK_SUMMARY, bundle.stats, canInspect));
        }

        if (allEntries.isEmpty()) {
            items.add(UItem.asShadow(LocaleController.getString(R.string.EveNoLeaderboard)));
            return;
        }

        if (allEntries.size() > 3) {
            items.add(UItem.asHeader("Rankings"));
            for (int i = 3; i < allEntries.size(); i++) {
                EveExamModels.LeaderboardEntry entry = allEntries.get(i);
                boolean isSelf = !adminInspectionMode && !currentUid.isEmpty() && TextUtils.equals(currentUid, entry.userId);
                items.add(canInspect
                        ? InspectableRankRowFactory.of(BASE_ENTRY_ID + i, i + 1, entry, isSelf)
                        : StaticRankRowFactory.of(BASE_ENTRY_ID + i, i + 1, entry, isSelf));
            }
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) {
            return;
        }
        if (item.id == ID_RETRY) {
            loadData();
            return;
        }
        if (!isInspectionInteractive(adminInspectionMode, EveAdminConfig.isAdminAvailable())) {
            return;
        }
        int idx = item.id - BASE_ENTRY_ID;
        if (bundle != null && idx >= 0 && idx < bundle.entries.size()) {
            openAdminStudentProfile(bundle.entries.get(idx));
        }
    }

    private void openAdminStudentProfile(EveExamModels.LeaderboardEntry entry) {
        if (openingStudent || destroyed || entry == null || TextUtils.isEmpty(entry.userId)) {
            return;
        }
        if (!EveAdminConfig.isAdminAvailable()) {
            return;
        }
        openingStudent = true;
        EveAdminRepository repo = EveAdminRepository.getInstance();
        EveAdminRepository.ResultCallback<EveAdminModels.AdminStudentItem> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AdminStudentItem>() {
                    @Override
                    public void onSuccess(EveAdminModels.AdminStudentItem student) {
                        openingStudent = false;
                        if (destroyed) return;
                        if (student == null) {
                            BulletinFactory.of(EveLeaderboardFragment.this)
                                    .createErrorBulletin("Student profile not found.").show();
                            return;
                        }
                        presentFragment(new EveAdminStudentDetailFragment(student, EveLeaderboardFragment.this::loadData));
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        openingStudent = false;
                        if (!destroyed) {
                            BulletinFactory.of(EveLeaderboardFragment.this)
                                    .createErrorBulletin(message != null ? message : "Unable to load student profile.").show();
                        }
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchStudentById(token, entry.userId, entry.displayName)));
    }

    public static String formatScore(double score) {
        if (Math.abs(score - Math.rint(score)) < 0.001) {
            return String.valueOf((long) Math.rint(score));
        }
        return String.format(Locale.US, "%.1f", score);
    }

    public static String formatRankBadge(int rank) {
        if (rank == 1) return "1st";
        if (rank == 2) return "2nd";
        if (rank == 3) return "3rd";
        return "#" + Math.max(1, rank);
    }

    private static void disableTouchFeedback(View v) {
        if (v == null) return;
        v.setClickable(false);
        v.setFocusable(false);
        v.setLongClickable(false);
        v.setSoundEffectsEnabled(false);
    }

    private static int resolveMedalColor(int rankIndexZeroBased, Theme.ResourcesProvider rp) {
        int yellow = Theme.getColor(Theme.key_color_yellow, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int lightBlue = Theme.getColor(Theme.key_color_lightblue, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);
        if (rankIndexZeroBased == 0) {
            return ColorUtils.blendARGB(yellow, orange, 0.35f);
        }
        if (rankIndexZeroBased == 1) {
            return ColorUtils.blendARGB(gray, lightBlue, 0.25f);
        }
        return ColorUtils.blendARGB(orange, red, 0.30f);
    }

    private interface PodiumTapHandler {
        void onPodiumEntryTap(EveExamModels.LeaderboardEntry entry);
    }

    private static final class PodiumPayload {
        final String examId;
        final String titleText;
        final EveExamModels.LeaderboardTheme theme;
        final List<EveExamModels.LeaderboardEntry> entries;
        final String selfUid;
        final EveExamModels.LeaderboardStats stats;
        final PodiumTapHandler tapHandler;

        PodiumPayload(
                String examId,
                String titleText,
                EveExamModels.LeaderboardTheme theme,
                List<EveExamModels.LeaderboardEntry> entries,
                String selfUid,
                EveExamModels.LeaderboardStats stats,
                PodiumTapHandler tapHandler) {
            this.examId = examId != null ? examId : "overall";
            this.titleText = titleText != null ? titleText : "";
            this.theme = theme != null ? theme : EveExamModels.LeaderboardTheme.EMPTY;
            this.entries = entries != null ? entries : Collections.emptyList();
            this.selfUid = selfUid != null ? selfUid : "";
            this.stats = stats;
            this.tapHandler = tapHandler;
        }
    }

    private static final class PodiumViews {
        final Theme.ResourcesProvider rp;
        final BackupImageView heroAnimView;
        final AnimatedEmojiSpan.TextViewEmojis heroEmojiView;
        final TextView heroTitleView;
        final TextView heroSubtitleView;
        final LinearLayout podiumRow;
        final LinearLayout[] slotCards = new LinearLayout[3];
        final FrameLayout[] avatarRings = new FrameLayout[3];
        final BackupImageView[] userAvatars = new BackupImageView[3];
        final AvatarDrawable[] avatarDrawables = new AvatarDrawable[3];
        final BackupImageView[] badgeAnimViews = new BackupImageView[3];
        final AnimatedEmojiSpan.TextViewEmojis[] badgeEmojiViews = new AnimatedEmojiSpan.TextViewEmojis[3];
        final TextView[] nameViews = new TextView[3];
        final TextView[] scoreViews = new TextView[3];
        final TextView[] metaViews = new TextView[3];

        PodiumViews(
                Theme.ResourcesProvider rp,
                BackupImageView heroAnimView,
                AnimatedEmojiSpan.TextViewEmojis heroEmojiView,
                TextView heroTitleView,
                TextView heroSubtitleView,
                LinearLayout podiumRow) {
            this.rp = rp;
            this.heroAnimView = heroAnimView;
            this.heroEmojiView = heroEmojiView;
            this.heroTitleView = heroTitleView;
            this.heroSubtitleView = heroSubtitleView;
            this.podiumRow = podiumRow;
        }
    }

    private static final class HeroPodiumFactory extends UItem.UItemFactory<LinearLayout> {
        static {
            setup(new HeroPodiumFactory());
        }

        @Override
        public boolean isClickable() {
            return areVisualCardsClickable();
        }

        @Override
        public LinearLayout createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider rp) {
            LinearLayout root = new LinearLayout(context);
            root.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.setTag(RecyclerListView.TAG_NOT_SECTION);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setGravity(Gravity.CENTER_HORIZONTAL);
            root.setPadding(dp(14), dp(14), dp(14), dp(10));
            disableTouchFeedback(root);

            FrameLayout heroBox = new FrameLayout(context);
            disableTouchFeedback(heroBox);
            BackupImageView heroAnimView = new BackupImageView(context);
            heroAnimView.setRoundRadius(dp(44));
            disableTouchFeedback(heroAnimView);
            heroBox.addView(heroAnimView, LayoutHelper.createFrame(88, 88, Gravity.CENTER));

            AnimatedEmojiSpan.TextViewEmojis heroEmojiView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            heroEmojiView.setGravity(Gravity.CENTER);
            disableTouchFeedback(heroEmojiView);
            heroBox.addView(heroEmojiView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
            root.addView(heroBox, LayoutHelper.createLinear(92, 92, 0, 0, 0, 6));

            TextView heroTitleView = new TextView(context);
            heroTitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
            heroTitleView.setTypeface(AndroidUtilities.bold());
            heroTitleView.setGravity(Gravity.CENTER);
            heroTitleView.setSingleLine(true);
            heroTitleView.setEllipsize(TextUtils.TruncateAt.END);
            disableTouchFeedback(heroTitleView);
            root.addView(heroTitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 0, 12, 2));

            TextView heroSubtitleView = new TextView(context);
            heroSubtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            heroSubtitleView.setGravity(Gravity.CENTER);
            disableTouchFeedback(heroSubtitleView);
            root.addView(heroSubtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 0, 12, 14));

            LinearLayout podiumRow = new LinearLayout(context);
            podiumRow.setOrientation(LinearLayout.HORIZONTAL);
            podiumRow.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            podiumRow.setBaselineAligned(false);
            disableTouchFeedback(podiumRow);

            PodiumViews views = new PodiumViews(rp, heroAnimView, heroEmojiView, heroTitleView, heroSubtitleView, podiumRow);
            heroBox.setTag(views);

            int[] displayOrder = new int[] { 1, 0, 2 }; // 2nd left, 1st elevated center, 3rd right
            for (int pos = 0; pos < 3; pos++) {
                int idx = displayOrder[pos];
                boolean isFirst = idx == 0;
                LinearLayout card = new LinearLayout(context);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setGravity(Gravity.CENTER_HORIZONTAL);
                card.setPadding(dp(6), dp(isFirst ? 12 : 10), dp(6), dp(10));
                disableTouchFeedback(card);

                FrameLayout badgeBox = new FrameLayout(context);
                disableTouchFeedback(badgeBox);
                int badgeSizeDp = isFirst ? 36 : 30;
                BackupImageView bAnim = new BackupImageView(context);
                bAnim.setRoundRadius(dp(badgeSizeDp / 2f));
                disableTouchFeedback(bAnim);
                badgeBox.addView(bAnim, LayoutHelper.createFrame(badgeSizeDp, badgeSizeDp, Gravity.CENTER));
                AnimatedEmojiSpan.TextViewEmojis bEmoji = EveAnimatedEmojiHelper.createEmojiTextView(context);
                bEmoji.setGravity(Gravity.CENTER);
                disableTouchFeedback(bEmoji);
                badgeBox.addView(bEmoji, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
                views.badgeAnimViews[idx] = bAnim;
                views.badgeEmojiViews[idx] = bEmoji;
                card.addView(badgeBox, LayoutHelper.createLinear(badgeSizeDp + 4, badgeSizeDp + 4, 0, 0, 0, 6));

                int avatarDp = isFirst ? 60 : 48;
                FrameLayout ring = new FrameLayout(context);
                ring.setPadding(dp(3), dp(3), dp(3), dp(3));
                disableTouchFeedback(ring);
                BackupImageView uAvatar = new BackupImageView(context);
                uAvatar.setRoundRadius(dp(avatarDp / 2f));
                disableTouchFeedback(uAvatar);
                ring.addView(uAvatar, LayoutHelper.createFrame(avatarDp, avatarDp, Gravity.CENTER));
                views.avatarRings[idx] = ring;
                views.userAvatars[idx] = uAvatar;
                views.avatarDrawables[idx] = new AvatarDrawable();
                card.addView(ring, LayoutHelper.createLinear(avatarDp + 6, avatarDp + 6, 0, 0, 0, 8));

                TextView nameTv = new TextView(context);
                nameTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, isFirst ? 13.5f : 12.5f);
                nameTv.setTypeface(AndroidUtilities.bold());
                nameTv.setGravity(Gravity.CENTER);
                nameTv.setSingleLine(true);
                nameTv.setEllipsize(TextUtils.TruncateAt.END);
                disableTouchFeedback(nameTv);
                views.nameViews[idx] = nameTv;
                card.addView(nameTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 2, 0, 2, 4));

                TextView scoreTv = new TextView(context);
                scoreTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
                scoreTv.setTypeface(AndroidUtilities.bold());
                scoreTv.setGravity(Gravity.CENTER);
                scoreTv.setPadding(dp(8), dp(3), dp(8), dp(3));
                disableTouchFeedback(scoreTv);
                views.scoreViews[idx] = scoreTv;
                card.addView(scoreTv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 3));

                TextView metaTv = new TextView(context);
                metaTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
                metaTv.setGravity(Gravity.CENTER);
                metaTv.setSingleLine(true);
                disableTouchFeedback(metaTv);
                views.metaViews[idx] = metaTv;
                card.addView(metaTv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

                views.slotCards[idx] = card;
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LayoutHelper.WRAP_CONTENT, isFirst ? 1.12f : 0.94f);
                lp.leftMargin = dp(4);
                lp.rightMargin = dp(4);
                lp.topMargin = isFirst ? 0 : dp(20);
                podiumRow.addView(card, lp);
            }
            root.addView(podiumRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            return root;
        }

        @Override
        public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
            if (!(view instanceof LinearLayout) || !(item.object instanceof PodiumPayload)) {
                return;
            }
            LinearLayout root = (LinearLayout) view;
            if (root.getChildCount() == 0 || !(root.getChildAt(0).getTag() instanceof PodiumViews)) {
                return;
            }
            PodiumViews views = (PodiumViews) root.getChildAt(0).getTag();
            PodiumPayload payload = (PodiumPayload) item.object;
            Theme.ResourcesProvider rp = views.rp;

            views.heroTitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            views.heroSubtitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));

            EveExamModels.LeaderboardTheme theme = payload.theme != null ? payload.theme : EveExamModels.LeaderboardTheme.EMPTY;
            String seedBase = !TextUtils.isEmpty(payload.examId) ? payload.examId : "overall";
            EveAdminAvatarChrome.bindLeaderboardSlotIcon(
                    views.heroAnimView, views.heroEmojiView, "lb_hero_" + seedBase, theme.heroIcon, "\uD83C\uDFC6", 88, 60);

            String cleanTitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(payload.titleText);
            views.heroTitleView.setText(!TextUtils.isEmpty(cleanTitle) ? cleanTitle : LocaleController.getString(R.string.EveLeaderboard));

            int participantCount = payload.stats != null && payload.stats.participants > 0
                    ? payload.stats.participants
                    : payload.entries.size();
            views.heroSubtitleView.setText(participantCount > 0
                    ? (participantCount + " Ranked Participant" + (participantCount == 1 ? "" : "s"))
                    : "Top Performers");

            if (payload.entries.isEmpty()) {
                views.podiumRow.setVisibility(View.GONE);
                return;
            }

            views.podiumRow.setVisibility(View.VISIBLE);
            String[] slotIcons = new String[] { theme.rank1Icon, theme.rank2Icon, theme.rank3Icon };
            String[] fallbacks = new String[] { "\uD83E\uDD47", "\uD83E\uDD48", "\uD83E\uDD49" };
            int[] avatarSizes = new int[] { 60, 48, 48 };
            int[] badgeSizes = new int[] { 36, 30, 30 };
            int[] emojiTextSizes = new int[] { 24, 21, 21 };

            int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
            int whiteBg = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
            int blackText = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            int grayText = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
            int selector = Theme.getColor(Theme.key_listSelector, rp);
            boolean isDark = Theme.isCurrentThemeDark();

            for (int i = 0; i < 3; i++) {
                LinearLayout card = views.slotCards[i];
                if (i >= payload.entries.size()) {
                    card.setVisibility(View.INVISIBLE);
                    card.setOnClickListener(null);
                    disableTouchFeedback(card);
                    continue;
                }
                final EveExamModels.LeaderboardEntry entry = payload.entries.get(i);
                boolean isSelf = !TextUtils.isEmpty(payload.selfUid) && TextUtils.equals(payload.selfUid, entry.userId);
                card.setVisibility(View.VISIBLE);

                EveAdminAvatarChrome.bindLeaderboardSlotIcon(
                        views.badgeAnimViews[i], views.badgeEmojiViews[i],
                        "lb_r" + (i + 1) + "_" + seedBase,
                        slotIcons[i], fallbacks[i],
                        badgeSizes[i], emojiTextSizes[i]);

                String userSeed = !TextUtils.isEmpty(entry.userId) ? entry.userId : entry.displayName;
                EveAdminUiChrome.bindAvatar(views.userAvatars[i], views.avatarDrawables[i], userSeed, entry.displayName, "", avatarSizes[i]);

                views.nameViews[i].setText(isSelf ? (entry.displayName + " (You)") : entry.displayName);
                views.nameViews[i].setTextColor(blackText);

                views.scoreViews[i].setText(entry.total > 0
                        ? (formatScore(entry.score) + " / " + entry.total)
                        : (formatScore(entry.score) + " pts"));

                StringBuilder meta = new StringBuilder();
                if (entry.accuracy > 0) {
                    meta.append(entry.accuracy).append("%");
                }
                if (entry.timeTakenSeconds > 0) {
                    if (meta.length() > 0) meta.append(" \u2022 ");
                    meta.append(entry.timeTakenSeconds / 60).append("m ").append(entry.timeTakenSeconds % 60).append("s");
                }
                views.metaViews[i].setText(meta.toString());
                views.metaViews[i].setTextColor(grayText);
                views.metaViews[i].setVisibility(meta.length() > 0 ? View.VISIBLE : View.GONE);

                int ringColor = resolveMedalColor(i, rp);
                int baseTint = isSelf ? accent : ringColor;
                float fillAlpha = isSelf ? (isDark ? 0.24f : 0.14f) : (isDark ? 0.14f : 0.08f);
                int fillColor = Theme.multAlpha(baseTint, fillAlpha);
                int strokeColor = Theme.multAlpha(baseTint, isDark ? 0.45f : 0.35f);
                int strokeW = Math.max(1, dp(isSelf ? 1.6f : 1f));

                if (payload.tapHandler != null) {
                    card.setBackground(EveResultDetailFragment.createRoundedBorderSelectorDrawable(
                            dp(16), fillColor, strokeColor, strokeW, selector));
                    card.setClickable(true);
                    card.setFocusable(true);
                    card.setSoundEffectsEnabled(true);
                    card.setOnClickListener(v -> payload.tapHandler.onPodiumEntryTap(entry));
                } else {
                    card.setBackground(EveResultDetailFragment.createRoundedBorderDrawable(
                            dp(16), fillColor, strokeColor, strokeW));
                    card.setOnClickListener(null);
                    disableTouchFeedback(card);
                }

                views.avatarRings[i].setBackground(EveResultDetailFragment.createRoundedBorderDrawable(
                        dp(36), whiteBg, ringColor, Math.max(2, dp(i == 0 ? 2.5f : 2f))));

                int pillColor = i == 0 ? ringColor : accent;
                views.scoreViews[i].setTextColor(pillColor);
                views.scoreViews[i].setBackground(Theme.createRoundRectDrawable(dp(9), Theme.multAlpha(pillColor, 0.14f)));
            }
        }

        @Override
        public boolean equals(UItem a, UItem b) {
            return a.id == b.id;
        }

        static UItem of(
                int id,
                String examId,
                String titleText,
                EveExamModels.LeaderboardTheme theme,
                List<EveExamModels.LeaderboardEntry> entries,
                String selfUid,
                EveExamModels.LeaderboardStats stats,
                PodiumTapHandler tapHandler) {
            UItem item = UItem.ofFactory(HeroPodiumFactory.class);
            item.id = id;
            item.enabled = false;
            item.object = new PodiumPayload(examId, titleText, theme, entries, selfUid, stats, tapHandler);
            return item;
        }
    }

    private static final class SummaryViews {
        final Theme.ResourcesProvider rp;
        final LinearLayout card;
        final TextView eyebrow;
        final TextView rankTitle;
        final TextView rankDetail;
        final TextView rightMetric;

        SummaryViews(
                Theme.ResourcesProvider rp,
                LinearLayout card,
                TextView eyebrow,
                TextView rankTitle,
                TextView rankDetail,
                TextView rightMetric) {
            this.rp = rp;
            this.card = card;
            this.eyebrow = eyebrow;
            this.rankTitle = rankTitle;
            this.rankDetail = rankDetail;
            this.rightMetric = rightMetric;
        }
    }

    private static final class RankSummaryFactory extends UItem.UItemFactory<FrameLayout> {
        static {
            setup(new RankSummaryFactory());
        }

        @Override
        public boolean isClickable() {
            return areVisualCardsClickable();
        }

        @Override
        public FrameLayout createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider rp) {
            FrameLayout root = new FrameLayout(context);
            root.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.setTag(RecyclerListView.TAG_NOT_SECTION);
            root.setPadding(dp(16), dp(8), dp(16), dp(10));
            disableTouchFeedback(root);

            LinearLayout card = new LinearLayout(context);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(dp(14), dp(12), dp(14), dp(12));
            disableTouchFeedback(card);
            root.addView(card, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            LinearLayout col = new LinearLayout(context);
            col.setOrientation(LinearLayout.VERTICAL);
            disableTouchFeedback(col);

            TextView eyebrow = new TextView(context);
            eyebrow.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
            eyebrow.setTypeface(AndroidUtilities.bold());
            disableTouchFeedback(eyebrow);
            col.addView(eyebrow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 2));

            TextView rankTitle = new TextView(context);
            rankTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f);
            rankTitle.setTypeface(AndroidUtilities.bold());
            disableTouchFeedback(rankTitle);
            col.addView(rankTitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            TextView rankDetail = new TextView(context);
            rankDetail.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            disableTouchFeedback(rankDetail);
            col.addView(rankDetail, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));
            card.addView(col, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            TextView rightMetric = new TextView(context);
            rightMetric.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            rightMetric.setTypeface(AndroidUtilities.bold());
            rightMetric.setPadding(dp(10), dp(5), dp(10), dp(5));
            disableTouchFeedback(rightMetric);
            card.addView(rightMetric, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 8, 0, 0, 0));

            card.setTag(new SummaryViews(rp, card, eyebrow, rankTitle, rankDetail, rightMetric));
            return root;
        }

        @Override
        public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
            if (!(view instanceof FrameLayout) || !(item.object instanceof EveExamModels.LeaderboardStats)) {
                return;
            }
            FrameLayout root = (FrameLayout) view;
            if (root.getChildCount() == 0 || !(root.getChildAt(0).getTag() instanceof SummaryViews)) {
                return;
            }
            SummaryViews views = (SummaryViews) root.getChildAt(0).getTag();
            EveExamModels.LeaderboardStats stats = (EveExamModels.LeaderboardStats) item.object;
            boolean adminMode = item.checked;
            Theme.ResourcesProvider rp = views.rp;

            int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);

            views.card.setBackground(EveResultDetailFragment.createRoundedBorderDrawable(
                    dp(14),
                    Theme.multAlpha(accent, 0.09f),
                    Theme.multAlpha(accent, 0.25f),
                    Math.max(1, dp(1))));

            views.eyebrow.setTextColor(accent);
            views.rankTitle.setTextColor(black);
            views.rankDetail.setTextColor(gray);
            views.rightMetric.setTextColor(accent);
            views.rightMetric.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(accent, 0.14f)));

            if (adminMode) {
                views.eyebrow.setText("LEADERBOARD OVERVIEW");
                views.rankTitle.setText(stats.participants + " Ranked Student" + (stats.participants == 1 ? "" : "s"));
                StringBuilder det = new StringBuilder();
                det.append("Topper: ").append(formatScore(stats.topperScore));
                if (stats.averageScore > 0) {
                    det.append(" \u2022 Avg: ").append(formatScore(stats.averageScore));
                }
                appendDynamicCutoffsSummary(det, stats);
                views.rankDetail.setText(det.toString());
                views.rightMetric.setVisibility(View.VISIBLE);
                views.rightMetric.setText("Tap row to inspect");
            } else {
                views.eyebrow.setText("YOUR RANK");
                String rankStr = stats.myRank != null
                        ? ("#" + stats.myRank + " / " + stats.participants)
                        : ("Unranked \u2022 " + stats.participants + " participants");
                views.rankTitle.setText(rankStr);
                StringBuilder det = new StringBuilder();
                if (stats.myScore != null) {
                    det.append("Score: ").append(formatScore(stats.myScore)).append(" \u2022 ");
                }
                det.append("Topper: ").append(formatScore(stats.topperScore));
                if (stats.averageScore > 0) {
                    det.append(" \u2022 Avg: ").append(formatScore(stats.averageScore));
                }
                appendDynamicCutoffsSummary(det, stats);
                views.rankDetail.setText(det.toString());
                if (stats.myPercentile != null) {
                    views.rightMetric.setVisibility(View.VISIBLE);
                    views.rightMetric.setText(String.format(Locale.US, "%.1f%%ile", stats.myPercentile));
                } else {
                    views.rightMetric.setVisibility(View.GONE);
                }
            }
        }

        private static void appendDynamicCutoffsSummary(StringBuilder sb, EveExamModels.LeaderboardStats stats) {
            if (stats == null) {
                return;
            }
            if (stats.dynamicCutoffs == null || stats.dynamicCutoffs.isEmpty()) {
                if (stats.calibrating) {
                    sb.append("\nAuto Cutoff: Calibrating (needs 3+ attempts)");
                }
                return;
            }
            String[] cats = new String[] { "General", "OBC", "EWS", "SC", "ST" };
            String[] shortNames = new String[] { "Gen", "OBC", "EWS", "SC", "ST" };
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < cats.length; i++) {
                Double val = stats.dynamicCutoffs.get(cats[i]);
                if (val == null) continue;
                if (line.length() > 0) line.append(" \u2022 ");
                line.append(shortNames[i]).append(" ").append(formatScore(val));
            }
            if (line.length() > 0) {
                String label = "manual".equalsIgnoreCase(stats.cutoffSource) ? "Target Cutoff" : "Auto Cutoff";
                sb.append("\n").append(label).append(": ").append(line);
            } else if (stats.dynamicCutoffs.containsKey("overall")) {
                sb.append("\nAuto Cutoff: Overall ").append(formatScore(stats.dynamicCutoffs.get("overall")));
            }
        }

        @Override
        public boolean equals(UItem a, UItem b) {
            return a.id == b.id && a.checked == b.checked;
        }

        static UItem of(int id, EveExamModels.LeaderboardStats stats, boolean adminMode) {
            UItem item = UItem.ofFactory(RankSummaryFactory.class);
            item.id = id;
            item.object = stats;
            item.checked = adminMode;
            item.enabled = false;
            return item;
        }
    }

    private static final class RankRowPayload {
        final int rank;
        final EveExamModels.LeaderboardEntry entry;
        final boolean isSelf;

        RankRowPayload(int rank, EveExamModels.LeaderboardEntry entry, boolean isSelf) {
            this.rank = rank;
            this.entry = entry;
            this.isSelf = isSelf;
        }
    }

    private static final class RowViews {
        final Theme.ResourcesProvider rp;
        final TextView rankBadge;
        final AvatarDrawable avatarDrawable;
        final BackupImageView avatarView;
        final TextView nameView;
        final TextView selfChip;
        final TextView subView;
        final TextView scorePill;

        RowViews(
                Theme.ResourcesProvider rp,
                TextView rankBadge,
                AvatarDrawable avatarDrawable,
                BackupImageView avatarView,
                TextView nameView,
                TextView selfChip,
                TextView subView,
                TextView scorePill) {
            this.rp = rp;
            this.rankBadge = rankBadge;
            this.avatarDrawable = avatarDrawable;
            this.avatarView = avatarView;
            this.nameView = nameView;
            this.selfChip = selfChip;
            this.subView = subView;
            this.scorePill = scorePill;
        }
    }

    private static FrameLayout createRankRowView(Context context, Theme.ResourcesProvider rp, boolean inspectable) {
        FrameLayout root = new FrameLayout(context);
        root.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.setMinimumHeight(dp(64));
        if (!inspectable) {
            disableTouchFeedback(root);
        }

        TextView rankBadge = new TextView(context);
        rankBadge.setGravity(Gravity.CENTER);
        rankBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        rankBadge.setTypeface(AndroidUtilities.bold());
        disableTouchFeedback(rankBadge);

        AvatarDrawable avatarDrawable = new AvatarDrawable();
        BackupImageView avatarView = new BackupImageView(context);
        avatarView.setRoundRadius(dp(21));
        disableTouchFeedback(avatarView);

        LinearLayout col = new LinearLayout(context);
        col.setOrientation(LinearLayout.VERTICAL);
        disableTouchFeedback(col);

        LinearLayout nameRow = new LinearLayout(context);
        nameRow.setOrientation(LinearLayout.HORIZONTAL);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);
        disableTouchFeedback(nameRow);

        TextView nameView = new TextView(context);
        nameView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        nameView.setTypeface(AndroidUtilities.bold());
        nameView.setSingleLine(true);
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        disableTouchFeedback(nameView);
        nameRow.addView(nameView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView selfChip = new TextView(context);
        selfChip.setText("YOU");
        selfChip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f);
        selfChip.setTypeface(AndroidUtilities.bold());
        selfChip.setPadding(dp(6), dp(2), dp(6), dp(2));
        selfChip.setVisibility(View.GONE);
        disableTouchFeedback(selfChip);
        nameRow.addView(selfChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 6, 0, 0, 0));

        col.addView(nameRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView subView = new TextView(context);
        subView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        subView.setSingleLine(true);
        subView.setEllipsize(TextUtils.TruncateAt.END);
        disableTouchFeedback(subView);
        col.addView(subView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

        TextView scorePill = new TextView(context);
        scorePill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        scorePill.setTypeface(AndroidUtilities.bold());
        scorePill.setPadding(dp(10), dp(5), dp(10), dp(5));
        disableTouchFeedback(scorePill);

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        disableTouchFeedback(row);
        row.addView(rankBadge, LayoutHelper.createLinear(36, 28, Gravity.CENTER_VERTICAL, 14, 0, 10, 0));
        row.addView(avatarView, LayoutHelper.createLinear(42, 42, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));
        row.addView(col, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));
        row.addView(scorePill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 0, 14, 0));

        row.setTag(new RowViews(rp, rankBadge, avatarDrawable, avatarView, nameView, selfChip, subView, scorePill));
        root.addView(row, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 11, 0, 11));
        return root;
    }

    private static void bindRankRowView(View view, UItem item) {
        if (!(view instanceof FrameLayout) || !(item.object instanceof RankRowPayload)) {
            return;
        }
        FrameLayout root = (FrameLayout) view;
        if (root.getChildCount() == 0 || !(root.getChildAt(0).getTag() instanceof RowViews)) {
            return;
        }
        RowViews views = (RowViews) root.getChildAt(0).getTag();
        RankRowPayload p = (RankRowPayload) item.object;
        EveExamModels.LeaderboardEntry entry = p.entry;
        int rank = p.rank;
        boolean isSelf = p.isSelf;
        Theme.ResourcesProvider rp = views.rp;

        views.rankBadge.setText(formatRankBadge(rank));
        String seed = !TextUtils.isEmpty(entry.userId) ? entry.userId : entry.displayName;
        EveAdminUiChrome.bindAvatar(views.avatarView, views.avatarDrawable, seed, entry.displayName, "", 42);
        views.nameView.setText(entry.displayName);

        StringBuilder sub = new StringBuilder();
        if (!TextUtils.isEmpty(entry.examName)) {
            sub.append(EveAnimatedEmojiHelper.stripMarkupToPlainText(entry.examName));
        }
        if (entry.accuracy >= 60) {
            if (sub.length() > 0) sub.append(" \u2022 ");
            sub.append(entry.accuracy).append("% accuracy");
        }
        if (entry.timeTakenSeconds > 0) {
            if (sub.length() > 0) sub.append(" \u2022 ");
            sub.append(entry.timeTakenSeconds / 60).append("m ").append(entry.timeTakenSeconds % 60).append("s");
        }
        views.subView.setText(sub.toString());
        views.subView.setVisibility(sub.length() == 0 ? View.GONE : View.VISIBLE);
        views.scorePill.setText(entry.total > 0 ? (formatScore(entry.score) + " / " + entry.total) : (formatScore(entry.score) + " pts"));

        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int medalColor = rank <= 3 ? resolveMedalColor(rank - 1, rp) : gray;

        if (isSelf) {
            root.setBackgroundColor(Theme.multAlpha(accent, 0.08f));
            views.selfChip.setVisibility(View.VISIBLE);
            views.selfChip.setTextColor(accent);
            views.selfChip.setBackground(Theme.createRoundRectDrawable(dp(6), Theme.multAlpha(accent, 0.14f)));
        } else if (rank <= 3) {
            root.setBackgroundColor(Theme.multAlpha(medalColor, 0.05f));
            views.selfChip.setVisibility(View.GONE);
        } else {
            root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
            views.selfChip.setVisibility(View.GONE);
        }

        views.rankBadge.setTextColor(rank <= 3 ? medalColor : gray);
        views.rankBadge.setBackground(Theme.createRoundRectDrawable(dp(9), Theme.multAlpha(medalColor, rank <= 3 ? 0.18f : 0.08f)));

        views.nameView.setTextColor(black);
        views.subView.setTextColor(gray);
        int pillColor = rank == 1 ? medalColor : accent;
        views.scorePill.setTextColor(pillColor);
        views.scorePill.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(pillColor, 0.12f)));
    }

    private static boolean rankPayloadsEqual(UItem a, UItem b) {
        if (!(a.object instanceof RankRowPayload) || !(b.object instanceof RankRowPayload)) {
            return Objects.equals(a.object, b.object);
        }
        RankRowPayload pa = (RankRowPayload) a.object;
        RankRowPayload pb = (RankRowPayload) b.object;
        return pa.rank == pb.rank && pa.isSelf == pb.isSelf
                && TextUtils.equals(pa.entry.userId, pb.entry.userId)
                && pa.entry.score == pb.entry.score;
    }

    private static final class StaticRankRowFactory extends UItem.UItemFactory<FrameLayout> {
        static {
            setup(new StaticRankRowFactory());
        }

        @Override
        public boolean isClickable() {
            return false;
        }

        @Override
        public FrameLayout createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider rp) {
            return createRankRowView(context, rp, false);
        }

        @Override
        public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
            bindRankRowView(view, item);
        }

        @Override
        public boolean equals(UItem a, UItem b) {
            return a.id == b.id;
        }

        @Override
        public boolean contentsEquals(UItem a, UItem b) {
            return rankPayloadsEqual(a, b);
        }

        static UItem of(int id, int rank, EveExamModels.LeaderboardEntry entry, boolean isSelf) {
            UItem item = UItem.ofFactory(StaticRankRowFactory.class);
            item.id = id;
            item.enabled = false;
            item.object = new RankRowPayload(rank, entry, isSelf);
            return item;
        }
    }

    private static final class InspectableRankRowFactory extends UItem.UItemFactory<FrameLayout> {
        static {
            setup(new InspectableRankRowFactory());
        }

        @Override
        public boolean isClickable() {
            return true;
        }

        @Override
        public FrameLayout createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider rp) {
            return createRankRowView(context, rp, true);
        }

        @Override
        public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
            bindRankRowView(view, item);
        }

        @Override
        public boolean equals(UItem a, UItem b) {
            return a.id == b.id;
        }

        @Override
        public boolean contentsEquals(UItem a, UItem b) {
            return rankPayloadsEqual(a, b);
        }

        static UItem of(int id, int rank, EveExamModels.LeaderboardEntry entry, boolean isSelf) {
            UItem item = UItem.ofFactory(InspectableRankRowFactory.class);
            item.id = id;
            item.enabled = true;
            item.object = new RankRowPayload(rank, entry, isSelf);
            return item;
        }
    }
}
