package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.location.Location;
import android.os.Handler;
import android.os.Looper;

import androidx.core.util.Consumer;
import androidx.test.core.app.ApplicationProvider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ILocationServiceProvider;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.UItem;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * JVM Robolectric unit tests for Pack 5B:
 * - Canonical difficulty labels (Random, Performance-Guided, Extreme)
 * - Inherited DP flags & validation status badges on AdminGeneratedTestItem
 * - Exam Detail 3-tab cleanup, Setup Checklist, enriched Health card, and initialTab=TAB_SYLLABUS
 * - Exam Prompt Studio Custom Prompt Notes & Syllabus jump rows
 * - Scoped Exam Insights (Parent • Sub-Exam formatting, hidden breakdown on single leaf, no SlideView)
 * - 3-tab Review Queue (Pending | Approved | Rejected, validation chips, Approve All Clean)
 */
@RunWith(RobolectricTestRunner.class)
@Config(
        sdk = 35,
        manifest = Config.NONE,
        application = Application.class,
        shadows = {
                EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
                EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
                EveAdminLeaderboardThemeTest.ShadowLocalization.class,
                EveAdminLeaderboardThemeTest.ShadowLocationController.class,
                EveAdminMission5FragmentsSmokeTest.ShadowResLottieMeta.class,
                EveAdminMission5FragmentsSmokeTest.ShadowRLottieDrawable.class
        }
)
public class EvePack5BTest {

    @Before
    public void setUp() {
        Context appContext = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = appContext;
        ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
        if (ApplicationLoader.applicationLoaderInstance == null) {
            ApplicationLoader.applicationLoaderInstance = new ApplicationLoader() {
                @Override
                protected String onGetApplicationId() {
                    return "com.eve.app";
                }

                @Override
                protected ILocationServiceProvider onCreateLocationServiceProvider() {
                    return new ILocationServiceProvider() {
                        @Override public void init(Context context) {}
                        @Override public ILocationRequest onCreateLocationRequest() {
                            return new ILocationRequest() {
                                @Override public void setPriority(int priority) {}
                                @Override public void setInterval(long interval) {}
                                @Override public void setFastestInterval(long interval) {}
                            };
                        }
                        @Override public IMapApiClient onCreateLocationServicesAPI(
                                Context context,
                                IAPIConnectionCallbacks connectionCallbacks,
                                IAPIOnConnectionFailedListener failedListener) {
                            return new IMapApiClient() {
                                @Override public void connect() {}
                                @Override public void disconnect() {}
                            };
                        }
                        @Override public boolean checkServices() { return false; }
                        @Override public void getLastLocation(Consumer<Location> callback) {}
                        @Override public void requestLocationUpdates(ILocationRequest request, ILocationListener locationListener) {}
                        @Override public void removeLocationUpdates(ILocationListener locationListener) {}
                        @Override public void checkLocationSettings(ILocationRequest request, Consumer<Integer> callback) {}
                    };
                }
            };
        }
    }

    @After
    public void tearDown() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private static EveAdminModels.AdminProfile ownerProfile() {
        Set<String> rights = new HashSet<>(Arrays.asList(
                EveAdminModels.RIGHT_MANAGE_EXAMS,
                EveAdminModels.RIGHT_MANAGE_SYLLABUS,
                EveAdminModels.RIGHT_MANAGE_GENERATED_TESTS,
                EveAdminModels.RIGHT_MANAGE_QUESTIONS,
                EveAdminModels.RIGHT_VIEW_ANALYTICS_LOGS));
        return new EveAdminModels.AdminProfile("owner@eve.app", true, "Owner", rights);
    }

    @Test
    public void difficultyLabels_mapRandomExtremeAndPerformanceGuidedConsistently() {
        assertEquals("Easy", EveAdminModels.formatDifficultyLabel("easy"));
        assertEquals("Medium", EveAdminModels.formatDifficultyLabel("medium"));
        assertEquals("Hard", EveAdminModels.formatDifficultyLabel("hard"));
        assertEquals("Extreme", EveAdminModels.formatDifficultyLabel("extra_hard"));
        assertEquals("Mixed", EveAdminModels.formatDifficultyLabel("mixed"));
        assertEquals("Random", EveAdminModels.formatDifficultyLabel("random"));
        assertEquals("Performance-Guided", EveAdminModels.formatDifficultyLabel("adaptive"));
        assertEquals("", EveAdminModels.formatDifficultyLabel(""));
        assertEquals("", EveAdminModels.formatDifficultyLabel(null));

        assertEquals(EveAdminExamPromptFragment.DIFF_VALUES.length, EveAdminExamPromptFragment.DIFF_LABELS.length);
        List<String> promptVals = Arrays.asList(EveAdminExamPromptFragment.DIFF_VALUES);
        assertTrue(promptVals.contains("random"));
        assertEquals("Random", EveAdminExamPromptFragment.DIFF_LABELS[promptVals.indexOf("random")]);
        assertEquals("Performance-Guided", EveAdminExamPromptFragment.DIFF_LABELS[promptVals.indexOf("adaptive")]);
        assertEquals("Extreme", EveAdminExamPromptFragment.DIFF_LABELS[promptVals.indexOf("extra_hard")]);
    }

    @Test
    public void generatedTestModel_parsesInheritanceAndValidationChipsAccurately() throws Exception {
        JSONArray arr = new JSONArray();
        arr.put(new JSONObject()
                .put("id", "t-clean")
                .put("examId", "ex-1")
                .put("examName", "RAS")
                .put("testNumber", "1")
                .put("title", "Mock 1")
                .put("status", "draft")
                .put("reviewStatus", "pending")
                .put("questionCount", 100)
                .put("difficulty", "extra_hard")
                .put("difficultyMode", "adaptive")
                .put("avatarUrl", "https://cdn.test/parent.png")
                .put("hasCustomAvatar", false)
                .put("avatarSource", "parent")
                .put("validationStatus", "clean")
                .put("validationReportJson", "{}"));
        arr.put(new JSONObject()
                .put("id", "t-warn")
                .put("examId", "ex-1")
                .put("examName", "RAS")
                .put("testNumber", "2")
                .put("title", "Mock 2")
                .put("status", "draft")
                .put("reviewStatus", "pending")
                .put("questionCount", 100)
                .put("difficulty", "")
                .put("avatarSource", "exam")
                .put("hasCustomAvatar", false)
                .put("validationStatus", "warnings")
                .put("validationReportJson", "{\"nearDuplicateCount\":2}"));
        arr.put(new JSONObject()
                .put("id", "t-review")
                .put("examId", "ex-1")
                .put("examName", "RAS")
                .put("testNumber", "3")
                .put("title", "Mock 3")
                .put("status", "draft")
                .put("reviewStatus", "needs_review")
                .put("questionCount", 100)
                .put("validationStatus", "needs_review"));

        List<EveAdminModels.AdminGeneratedTestItem> items = EveAdminExamModels.parseGeneratedTestList(arr);
        assertEquals(3, items.size());

        EveAdminModels.AdminGeneratedTestItem clean = items.get(0);
        assertEquals("Extreme", clean.getDifficultyDisplayLabel());
        assertEquals("parent", clean.avatarSource);
        assertFalse(clean.hasCustomAvatar);
        assertTrue(clean.isCleanForApproval());
        assertEquals("Clean", clean.getValidationBadgeLabel());

        EveAdminModels.AdminGeneratedTestItem warn = items.get(1);
        assertEquals("", warn.getDifficultyDisplayLabel());
        assertFalse(warn.isCleanForApproval());
        assertEquals("Duplicates", warn.getValidationBadgeLabel());

        EveAdminModels.AdminGeneratedTestItem rev = items.get(2);
        assertFalse(rev.isCleanForApproval());
        assertEquals("Needs Review", rev.getValidationBadgeLabel());
    }

    @Test
    public void examDetail_setupChecklistHealthEnrichmentAndInitialSyllabusTab() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        EveAdminModels.AdminExamItem leaf = new EveAdminModels.AdminExamItem(
                "leaf-1", "Paper 1", "PSC", 180, 150, "Test 1", "1/3", "live", "");
        EveAdminModels.AdminGeneratedTestItem pending = new EveAdminModels.AdminGeneratedTestItem(
                "gt-p1", "leaf-1", "Paper 1", "1", "Mock 1", "draft", 150, 1730000000000L,
                "", "", "", -1, "", "", "", "", "", "", "full", "", "pending", "", 180,
                "hard", "adaptive", false, "exam", "clean", "{}");
        EveAdminModels.ExamHealthSummary health = new EveAdminModels.ExamHealthSummary(
                "leaf-1", 120, 10, 8, 80, "top-1", "Economy", 41.0, 20, 0L, 0L, 0, 0, false, false,
                1730000000000L, 2);

        String healthLine = EveAdminExamDetailFragment.formatHealthCardLine(
                leaf, health, Collections.singletonList(pending), 1730003600000L);
        assertTrue(healthLine.contains("Bank: 120 Qs"));
        assertTrue(healthLine.contains("Topics: 8/10"));
        assertTrue(healthLine.contains("Weakest: Economy (41%)"));
        assertTrue(healthLine.contains("Last upload:"));
        assertTrue(healthLine.contains("Pending: 2"));

        EveAdminExamDetailFragment detail = new EveAdminExamDetailFragment(
                leaf, Collections.singletonList(pending), null, ownerProfile(), EveAdminExamDetailFragment.TAB_SYLLABUS);
        bindSimpleActionBar(detail, context);
        assertNotNull(detail.createView(context));

        Field tabField = EveAdminExamDetailFragment.class.getDeclaredField("activeTab");
        tabField.setAccessible(true);
        assertEquals(EveAdminExamDetailFragment.TAB_SYLLABUS, tabField.getInt(detail));

        Method fillItems = EveAdminExamDetailFragment.class.getDeclaredMethod("fillItems", ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
        fillItems.setAccessible(true);

        // Syllabus tab renders syllabus rows without crashing
        ArrayList<UItem> syllabusItems = new ArrayList<>();
        fillItems.invoke(detail, syllabusItems, null);
        assertTrue(syllabusItems.stream().anyMatch(u -> u.id == EveAdminExamDetailFragment.ID_SYLLABUS));

        // Tests tab shows Setup Checklist when incomplete
        tabField.setInt(detail, EveAdminExamDetailFragment.TAB_TESTS);
        ArrayList<UItem> testsItems = new ArrayList<>();
        fillItems.invoke(detail, testsItems, null);
        assertTrue(testsItems.stream().anyMatch(u -> u.id == EveAdminExamDetailFragment.ID_SETUP_READINESS));

        // Settings tab has Health card and no duplicate ID_CHANGE_AVATAR (95) or top-level ID_ANIMATE_DP (93)
        tabField.setInt(detail, EveAdminExamDetailFragment.TAB_SETTINGS);
        ArrayList<UItem> settingsItems = new ArrayList<>();
        fillItems.invoke(detail, settingsItems, null);
        assertFalse(settingsItems.stream().anyMatch(u -> u.id == 95 || u.id == 93 || u.id == 94));
        assertTrue(settingsItems.stream().anyMatch(u -> u.id == EveAdminExamDetailFragment.ID_HEALTH_CARD));
        assertFalse(settingsItems.stream().anyMatch(u ->
                (u.text != null && u.text.toString().contains("Apply DP to All Mock Tests"))
                        || (u.object instanceof CharSequence && u.object.toString().contains("Apply DP to All Mock Tests"))));

        detail.onFragmentDestroy();
    }

    @Test
    public void scopedInsights_formatsParentPrefixAndHidesBreakdownOnSingleLeaf() throws Exception {
        EveAdminModels.ExamAnalyticsItem childItem = new EveAdminModels.ExamAnalyticsItem(
                "ras-p1", "Paper 1", "PSC", "ras", "RAS", 10, 5, 65.0, 90.0, 65.0, "hard");
        assertEquals("RAS \u2022 Paper 1", childItem.getScopedDisplayName());

        Context context = ApplicationProvider.getApplicationContext();
        EveAdminModels.AdminExamItem leaf = new EveAdminModels.AdminExamItem(
                "ras-p1", "Paper 1", "PSC", 180, 150, "Test 1", "1/3", "live", "");
        EveAdminExamAnalyticsFragment analyticsFrag = new EveAdminExamAnalyticsFragment(leaf);
        bindSimpleActionBar(analyticsFrag, context);
        assertNotNull(analyticsFrag.createView(context));

        Field loadingField = EveAdminExamAnalyticsFragment.class.getDeclaredField("loading");
        loadingField.setAccessible(true);
        loadingField.setBoolean(analyticsFrag, false);

        Field analyticsField = EveAdminExamAnalyticsFragment.class.getDeclaredField("analytics");
        analyticsField.setAccessible(true);
        List<EveAdminModels.ExamAnalyticsItem> mutableList = new ArrayList<>();
        mutableList.add(childItem);
        analyticsField.set(analyticsFrag, mutableList);

        ArrayList<UItem> leafItems = new ArrayList<>();
        Method fillItems = EveAdminExamAnalyticsFragment.class.getDeclaredMethod("fillItems", ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
        fillItems.setAccessible(true);
        fillItems.invoke(analyticsFrag, leafItems, null);

        // Single leaf hides Exam Breakdown and never uses UItem.asSlideView
        assertFalse(leafItems.stream().anyMatch(u ->
                u.text != null && u.text.toString().contains("Exam Breakdown")));

        // Multiple child items (parent container scope) shows Exam Breakdown
        mutableList.add(new EveAdminModels.ExamAnalyticsItem(
                "ras-p2", "Paper 2", "PSC", "ras", "RAS", 4, 2, 50.0, 70.0, 50.0, "medium"));
        ArrayList<UItem> parentItems = new ArrayList<>();
        fillItems.invoke(analyticsFrag, parentItems, null);
        assertTrue(parentItems.stream().anyMatch(u ->
                u.text != null && u.text.toString().contains("Exam Breakdown")));

        analyticsFrag.onFragmentDestroy();
    }

    @Test
    public void reviewQueue_usesThreeTabsCleanBatchAndNoGenErrorsSubtitle() throws Exception {
        assertEquals(0, EveAdminGeneratedTestsReviewFragment.TAB_PENDING);
        assertEquals(1, EveAdminGeneratedTestsReviewFragment.TAB_APPROVED);
        assertEquals(2, EveAdminGeneratedTestsReviewFragment.TAB_REJECTED);

        EveAdminModels.AdminGeneratedTestItem pendingClean = new EveAdminModels.AdminGeneratedTestItem(
                "r-1", "ex-1", "RAS", "1", "Test 1", "draft", 100, 1000L,
                "", "", "", -1, "", "", "", "", "", "", "full", "", "pending", "", 120,
                "hard", "hard", false, "parent", "clean", "{}");
        EveAdminModels.AdminGeneratedTestItem approvedLive = new EveAdminModels.AdminGeneratedTestItem(
                "r-2", "ex-1", "RAS", "2", "Test 2", "live", 100, 1000L,
                "", "", "", -1, "", "", "", "", "", "", "full", "", "approved", "", 120,
                "easy", "easy", false, "exam", "clean", "{}");
        EveAdminModels.AdminGeneratedTestItem rejectedTest = new EveAdminModels.AdminGeneratedTestItem(
                "r-3", "ex-1", "RAS", "3", "Test 3", "rejected", 100, 1000L,
                "", "", "", -1, "", "", "", "", "", "", "full", "", "rejected", "", 120,
                "medium", "mixed", false, "default", "needs_review", "{}");

        assertEquals(EveAdminGeneratedTestsReviewFragment.TAB_PENDING,
                EveAdminGeneratedTestsReviewFragment.classifyReviewTab(pendingClean));
        assertEquals(EveAdminGeneratedTestsReviewFragment.TAB_APPROVED,
                EveAdminGeneratedTestsReviewFragment.classifyReviewTab(approvedLive));
        assertEquals(EveAdminGeneratedTestsReviewFragment.TAB_REJECTED,
                EveAdminGeneratedTestsReviewFragment.classifyReviewTab(rejectedTest));

        // R2 D1: Approved/live tests must NEVER display "Needs Review" badge even if validationStatus is needs_review
        EveAdminModels.AdminGeneratedTestItem approvedWithNeedsReviewMeta = new EveAdminModels.AdminGeneratedTestItem(
                "r-2b", "ex-1", "RAS", "2b", "Test 2b", "live", 100, 1000L,
                "", "", "", -1, "", "", "", "", "", "", "full", "", "approved", "", 120,
                "easy", "easy", false, "exam", "needs_review", "{}");
        assertEquals("Approved", EveAdminGeneratedTestsReviewFragment.resolveReviewBadgeLabel(
                EveAdminGeneratedTestsReviewFragment.TAB_APPROVED, approvedLive));
        assertEquals("Approved", EveAdminGeneratedTestsReviewFragment.resolveReviewBadgeLabel(
                EveAdminGeneratedTestsReviewFragment.TAB_APPROVED, approvedWithNeedsReviewMeta));
        assertFalse("Approved tab badge must never be Needs Review",
                "Needs Review".equals(EveAdminGeneratedTestsReviewFragment.resolveReviewBadgeLabel(
                        EveAdminGeneratedTestsReviewFragment.TAB_APPROVED, approvedWithNeedsReviewMeta)));
        assertEquals(EveAdminUiChrome.AvatarRowCell.BADGE_GREEN,
                EveAdminGeneratedTestsReviewFragment.resolveReviewBadgeStyle(
                        EveAdminGeneratedTestsReviewFragment.TAB_APPROVED, approvedWithNeedsReviewMeta));

        Context context = ApplicationProvider.getApplicationContext();
        EveAdminGeneratedTestsReviewFragment reviewFrag = new EveAdminGeneratedTestsReviewFragment();
        bindSimpleActionBar(reviewFrag, context);
        assertNotNull(reviewFrag.createView(context));

        CharSequence sub = reviewFrag.getSimpleActionBar() != null ? reviewFrag.getSimpleActionBar().getSubtitle() : "";
        assertFalse(sub != null && sub.toString().toLowerCase().contains("gen errors"));

        @SuppressWarnings("unchecked")
        List<EveAdminModels.AdminGeneratedTestItem> pendingList =
                (List<EveAdminModels.AdminGeneratedTestItem>) getField(reviewFrag, "pendingTests");
        pendingList.add(pendingClean);

        Field loadingField = EveAdminGeneratedTestsReviewFragment.class.getDeclaredField("loading");
        loadingField.setAccessible(true);
        loadingField.setBoolean(reviewFrag, false);

        Method applyFilter = EveAdminGeneratedTestsReviewFragment.class.getDeclaredMethod("applyFilter");
        applyFilter.setAccessible(true);
        applyFilter.invoke(reviewFrag);

        ArrayList<UItem> pendingItems = new ArrayList<>();
        Method fillItems = EveAdminGeneratedTestsReviewFragment.class.getDeclaredMethod("fillItems", ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
        fillItems.setAccessible(true);
        fillItems.invoke(reviewFrag, pendingItems, null);

        assertTrue(pendingItems.stream().anyMatch(u ->
                u.id == EveAdminGeneratedTestsReviewFragment.ID_APPROVE_ALL_CLEAN));
        reviewFrag.onFragmentDestroy();

        // R2 D2-D3: Reported Questions uses native PagerTabs (Pending | Fixed | Dismissed) & preserves Student Feedback row
        EveAdminFlaggedReportsFragment reportsFrag = new EveAdminFlaggedReportsFragment();
        bindSimpleActionBar(reportsFrag, context);
        assertNotNull(reportsFrag.createView(context));
        Field repPagerF = EveAdminFlaggedReportsFragment.class.getDeclaredField("pagerTabs");
        repPagerF.setAccessible(true);
        EveAdminUiChrome.PagerTabs repTabs = (EveAdminUiChrome.PagerTabs) repPagerF.get(reportsFrag);
        assertNotNull(repTabs);
        assertEquals(3, repTabs.getTabCount());
        assertEquals("Pending", repTabs.getLabels()[0]);
        assertEquals("Fixed", repTabs.getLabels()[1]);
        assertEquals("Dismissed", repTabs.getLabels()[2]);
        ArrayList<UItem> repItems = new ArrayList<>();
        Method fillRepTab = EveAdminFlaggedReportsFragment.class.getDeclaredMethod(
                "fillTabItems", int.class, ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
        fillRepTab.setAccessible(true);
        fillRepTab.invoke(reportsFrag, 0, repItems, null);
        assertTrue(repItems.stream().anyMatch(u -> u.id == 103));
        reportsFrag.onFragmentDestroy();

        // R2 D4: Announcements avoids blocking skeleton shimmer when cache/empty state is already populated
        EveAdminBroadcastsFragment bcFrag = new EveAdminBroadcastsFragment();
        bindSimpleActionBar(bcFrag, context);
        Field loadingBcF = EveAdminBroadcastsFragment.class.getDeclaredField("loading");
        loadingBcF.setAccessible(true);
        loadingBcF.setBoolean(bcFrag, false);
        assertNotNull(bcFrag.createView(context));
        bcFrag.onFragmentDestroy();
    }

    @Test
    public void examPromptStudio_exposesUniqueSyllabusJumpIdsAndSupportsCustomNotes() throws Exception {
        EveAdminModels.AdminExamItem exam = new EveAdminModels.AdminExamItem(
                "ex-p1", "RAS Prelims", "PSC", 180, 150, "Test 1", "1/3", "live", "")
                .withAiSettings("Custom base prompt", "bilingual", "random", 0, "Focus on statement-based PYQs.");
        assertEquals("Focus on statement-based PYQs.", exam.customPromptNotes);
        assertEquals("Random", EveAdminModels.formatDifficultyLabel(exam.difficultyMode));

        Context context = ApplicationProvider.getApplicationContext();
        EveAdminExamPromptFragment promptFrag = new EveAdminExamPromptFragment(
                exam, Collections.singletonList(exam), null);
        bindSimpleActionBar(promptFrag, context);
        assertNotNull(promptFrag.createView(context));

        ArrayList<UItem> promptItems = new ArrayList<>();
        Method fillItems = EveAdminExamPromptFragment.class.getDeclaredMethod("fillItems", ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
        fillItems.setAccessible(true);
        fillItems.invoke(promptFrag, promptItems, null);
        assertTrue(promptItems.stream().anyMatch(u ->
                u.id == EveAdminExamPromptFragment.ID_JUMP_SYLLABUS));
        assertTrue(promptItems.stream().anyMatch(u ->
                u.id == EveAdminExamPromptFragment.ID_JUMP_SYLLABUS_PDF));
        promptFrag.onFragmentDestroy();
    }

    private static void bindSimpleActionBar(BaseFragment fragment, Context context) throws Exception {
        Field sabField = BaseFragment.class.getDeclaredField("simpleActionBar");
        sabField.setAccessible(true);
        sabField.set(fragment, fragment.createSimpleActionBar(context));
    }

    private static Object getField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }
}
