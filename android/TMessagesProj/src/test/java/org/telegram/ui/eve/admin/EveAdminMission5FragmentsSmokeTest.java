package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.location.Location;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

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
import org.telegram.messenger.LocationController;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBar;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Phase 4 Robolectric lifecycle & UI-contract smoke test across all 12 Mission 5
 * rebuilt Admin fragments. Verifies SimpleGlass overrides, createView, fillItems
 * unique IDs, UItem.asSlideView / asButtonCheck callbacks, and null-safe onClick.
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
public class EveAdminMission5FragmentsSmokeTest {

    @org.robolectric.annotation.Implements(org.telegram.messenger.ResLottieMeta.class)
    public static class ShadowResLottieMeta {
        @org.robolectric.annotation.Implementation
        public static long find(int resId) {
            return (((long) resId) << 32) | (30L << 24) | 1L;
        }
    }

    @org.robolectric.annotation.Implements(org.telegram.ui.Components.RLottieDrawable.class)
    public static class ShadowRLottieDrawable extends org.robolectric.shadows.ShadowBitmapDrawable {
        @org.robolectric.annotation.Implementation
        public void setAllowDecodeSingleFrame(boolean value) {
            // Skip background native RLottie decoding in Robolectric unit tests.
        }
    }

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

    @Test
    public void allTwelveMission5AdminFragments_lifecycleCreateFillClickDestroy_neverCrash() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();

        EveAdminModels.AdminExamItem sampleExam = new EveAdminModels.AdminExamItem(
                "ex-smoke-1", "SSC CGL Tier 1", "SSC", 60, 100, "Mock 1", "0.25", "live", "");
        EveAdminModels.AdminExamItem animatedExam = sampleExam.withAvatar(
                "", "tg_anim:5368324170671202286:FF112233|1x", 1);

        List<EveAdminModels.AdminStudentItem> students = EveAdminModels.AdminStudentItem.parseList(new JSONArray()
                .put(new JSONObject()
                        .put("id", "stu-1")
                        .put("email", "student@example.com")
                        .put("displayName", "Smoke Student")
                        .put("category", "SSC")));
        EveAdminModels.AdminStudentItem sampleStudent = students.get(0);

        List<EveAdminModels.AdminMemberItem> members = EveAdminUserModels.parseAdminMemberList(new JSONArray()
                .put(new JSONObject()
                        .put("email", "mod@example.com")
                        .put("customTitle", "Moderator")
                        .put("isOwner", false)
                        .put("rights", new JSONArray().put(EveAdminModels.RIGHT_MANAGE_EXAMS))));
        EveAdminModels.AdminMemberItem sampleMember = members.get(0);

        EveAdminModels.AdminProfile profile = new EveAdminModels.AdminProfile(
                "owner@example.com", true, "Owner", Collections.emptySet());

        List<BaseFragment> fragments = new ArrayList<>();
        fragments.add(new EveAdminStudentsFragment());
        fragments.add(new EveAdminQuestionsFragment(sampleExam));
        fragments.add(new EveAdminExamsFragment());
        fragments.add(new EveAdminGeneratedTestsReviewFragment());
        fragments.add(new EveAdminPaymentsFragment());
        fragments.add(new EveAdminBannersFragment());
        fragments.add(new EveAdminRoleEditFragment(sampleMember, null));
        fragments.add(new EveAdminExamAnalyticsFragment());
        fragments.add(new EveAdminLeaderboardThemeFragment());
        fragments.add(new EveAdminStudentDetailFragment(sampleStudent, null));
        fragments.add(new EveAdminExamDetailFragment(animatedExam, Collections.emptyList(), null));
        fragments.add(new EveAdminInsightsAndSystemFragment(profile));
        fragments.add(new EveAdminPremiumHubFragment());
        fragments.add(new EveAdminGeneratedTestsFragment(sampleExam));
        fragments.add(new EveAdminExamPromptFragment(sampleExam, Collections.singletonList(sampleExam), null));
        fragments.add(EveAdminExamEditorFragment.forCreateExam(null));
        fragments.add(EveAdminExamEditorFragment.forEditExam(sampleExam, null));
        fragments.add(EveAdminExamEditorFragment.forCreateSubExam(sampleExam, null));

        for (BaseFragment fragment : fragments) {
            exerciseFragmentLifecycleAndFilters(context, fragment, sampleExam);
        }
    }

    private void exerciseFragmentLifecycleAndFilters(
            Context context,
            BaseFragment fragment,
            EveAdminModels.AdminExamItem sampleExam) throws Exception {
        String name = fragment.getClass().getSimpleName();

        Method useSimple = findMethod(fragment.getClass(), "useSimpleActionBar");
        useSimple.setAccessible(true);
        assertTrue(name + " must use SimpleActionBar", (Boolean) useSimple.invoke(fragment));

        Method useFade = findMethod(fragment.getClass(), "useFadeDrawableForActionBar");
        useFade.setAccessible(true);
        assertFalse(name + " must disable fade drawable", (Boolean) useFade.invoke(fragment));

        assertTrue(name + " must support edge-to-edge", fragment.isSupportEdgeToEdge());
        assertFalse(name + " must not draw edge nav bar", fragment.drawEdgeNavigationBar());

        fragment.onFragmentCreate();
        SimpleActionBar bar = fragment.createSimpleActionBar(context);
        assertNotNull(name + " SimpleActionBar null", bar);

        Method createViewMethod = findMethod(fragment.getClass(), "createView", Context.class);
        createViewMethod.setAccessible(true);
        View root = (View) createViewMethod.invoke(fragment, context);
        assertNotNull(name + " createView returned null", root);

        Method getList = findMethod(fragment.getClass(), "getListViewForSimpleGlass");
        getList.setAccessible(true);
        RecyclerListView list = (RecyclerListView) getList.invoke(fragment);
        boolean isPagerTabsFragment = fragment instanceof EveAdminStudentsFragment;
        if (isPagerTabsFragment) {
            assertNull(name + " must return null from getListViewForSimpleGlass so performCreateViewImpl keeps ViewPagerFixed capture", list);
        } else {
            assertNotNull(name + " getListViewForSimpleGlass null", list);
        }

        // Seed lists for filter/slide coverage where slide rows only appear when populated
        if (fragment instanceof EveAdminExamsFragment) {
            setField(fragment, "exams", Collections.singletonList(sampleExam));
            setField(fragment, "loading", false);
        } else if (fragment instanceof EveAdminQuestionsFragment) {
            List<EveAdminModels.AdminQuestionItem> qs = EveAdminExamModels.parseQuestionList(new JSONArray()
                    .put(new JSONObject().put("id", "q1").put("examId", sampleExam.id).put("questionText", "2+2?").put("correctAnswer", "A")));
            setField(fragment, "allQuestions", qs);
            setField(fragment, "loading", false);
        }

        ArrayList<UItem> items = new ArrayList<>();
        Method fillItems = findMethod(fragment.getClass(), "fillItems", ArrayList.class, UniversalAdapter.class);
        fillItems.setAccessible(true);
        fillItems.invoke(fragment, items, null);
        assertFalse(name + " fillItems returned empty list", items.isEmpty());

        Set<Integer> seenIds = new HashSet<>();
        for (UItem u : items) {
            if (u.id > 0) {
                assertTrue(name + " duplicate positive UItem.id=" + u.id, seenIds.add(u.id));
            }
            if (u.viewType == UniversalAdapter.VIEW_TYPE_SLIDE) {
                assertNotNull(name + " asSlideView missing intCallback", u.intCallback);
                assertNotNull(name + " asSlideView missing texts", u.texts);
                assertTrue(name + " asSlideView texts empty", u.texts.length >= 2);
                // Simulate valid filter tap + out-of-range index to verify bounds guards
                u.intCallback.run(1);
                u.intCallback.run(-1);
                u.intCallback.run(99);
            }
        }

        Method onClick = findMethod(fragment.getClass(), "onClick", UItem.class, View.class, int.class, float.class, float.class);
        onClick.setAccessible(true);
        onClick.invoke(fragment, null, null, 0, 0f, 0f);
        onClick.invoke(fragment, new UItem(UniversalAdapter.VIEW_TYPE_TEXT, false), null, 0, 0f, 0f);

        if (fragment instanceof EveAdminRoleEditFragment) {
            assertTrue("EveAdminRoleEditFragment must declare hasOwnBackground", fragment.hasOwnBackground());
            assertNotNull("EveAdminRoleEditFragment background must be non-null", root.getBackground());
            assertTrue("EveAdminRoleEditFragment background must be ColorDrawable",
                    root.getBackground() instanceof android.graphics.drawable.ColorDrawable);
            int bgColor = ((android.graphics.drawable.ColorDrawable) root.getBackground()).getColor();
            assertEquals("EveAdminRoleEditFragment background must be fully opaque", 255,
                    android.graphics.Color.alpha(bgColor));
            if (root instanceof android.view.ViewGroup) {
                assertFalse("EveAdminRoleEditFragment rootView must not clip overscan children",
                        ((android.view.ViewGroup) root).getClipChildren());
                assertFalse("EveAdminRoleEditFragment rootView must not clip to padding",
                        ((android.view.ViewGroup) root).getClipToPadding());
            }
            assertTrue(fragment.canBeginSlide());
            fragment.prepareFragmentToSlide(true, true);
            fragment.onBeginSlide();
        }

        fragment.onResume();
        fragment.onPause();
        fragment.onFragmentDestroy();
    }

    @Test
    public void eveAdminControlCenterActivity_declutteredThreeCardsFourteenRows_andGlobalSearchWorks() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        EveAdminControlCenterActivity hub = new EveAdminControlCenterActivity();
        assertTrue(hub.useSimpleActionBar());
        assertFalse(hub.useFadeDrawableForActionBar());
        assertTrue(hub.isSupportEdgeToEdge());
        assertFalse(hub.drawEdgeNavigationBar());
        assertNotNull(hub.createSimpleActionBar(context));
        assertNotNull(hub.createView(context));
        assertNotNull(hub.getListViewForSimpleGlass());

        // Fail-closed: when snapshot is null, Control Center renders NO admin module rows
        setField(hub, "loading", false);
        ArrayList<UItem> preSnapshotItems = new ArrayList<>();
        Method fillItems = EveAdminControlCenterActivity.class.getDeclaredMethod("fillItems", ArrayList.class, UniversalAdapter.class);
        fillItems.setAccessible(true);
        fillItems.invoke(hub, preSnapshotItems, null);
        assertFalse("Pre-snapshot Control Center must remain fail-closed without module cells",
                preSnapshotItems.stream().anyMatch(u -> u.id >= 1101 && u.id < 2000));

        // Once verified snapshot arrives (with draftTests == 0), render 10 consolidated home module rows
        EveAdminModels.AdminProfile ownerProfile = new EveAdminModels.AdminProfile(
                "owner@example.com", true, "Owner", Collections.emptySet());
        EveAdminModels.DashboardSnapshot baseSnapshot = new EveAdminModels.DashboardSnapshot(
                ownerProfile, 10, 2, 3, 2, 1, 5, 5, 0, 20, 20, 1, 1, 199L,
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
        setField(hub, "snapshot", baseSnapshot);
        ArrayList<UItem> homeItems = new ArrayList<>();
        fillItems.invoke(hub, homeItems, null);

        List<String> headers = new ArrayList<>();
        Set<Integer> seenIds = new HashSet<>();
        int moduleCells = 0;
        for (UItem u : homeItems) {
            if (u.id > 0) {
                assertTrue("Duplicate ControlCenter UItem id=" + u.id, seenIds.add(u.id));
            }
            if (u.viewType == UniversalAdapter.VIEW_TYPE_HEADER && u.text != null) {
                headers.add(u.text.toString());
            } else if (u.id >= 1101 && u.id < 2000) {
                moduleCells++;
            }
        }
        assertTrue(headers.contains("Content & Exams"));
        assertTrue(headers.contains("People & Revenue"));
        assertTrue(headers.contains("Quality & System"));
        assertFalse("Action Required header must hide when zero issues exist", headers.contains("Action Required"));
        assertFalse(headers.contains("Revenue"));
        assertFalse(headers.contains("Quality"));
        assertEquals("Expected 11 consolidated home module rows when pending review == 0", 11, moduleCells);
        assertFalse(homeItems.stream().anyMatch(u -> u.id == 1004 || u.id == 1005 || u.id == 1006 || u.id == 1007 || u.id == 1102 || u.id == 1103 || u.id == 1106 || u.id == 1107));

        EveAdminModels.DashboardSnapshot withPendingSnapshot = new EveAdminModels.DashboardSnapshot(
                ownerProfile, 10, 2, 3, 2, 1, 5, 3, 2, 20, 20, 1, 1, 199L,
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
        setField(hub, "snapshot", withPendingSnapshot);
        ArrayList<UItem> pendingHomeItems = new ArrayList<>();
        fillItems.invoke(hub, pendingHomeItems, null);
        assertTrue("Pending Review row (1107) must surface when pendingReviewTests > 0",
                pendingHomeItems.stream().anyMatch(u -> u.id == 1107));
        assertTrue("Smart Action Strip Pending Review (1006) must surface when pendingReviewTests > 0",
                pendingHomeItems.stream().anyMatch(u -> u.id == 1006));

        // Paused/rejected tests (draftTests=3, pendingReviewTests=0) must NOT surface Pending Review (1107)
        EveAdminModels.DashboardSnapshot pausedOnlySnapshot = new EveAdminModels.DashboardSnapshot(
                ownerProfile, 10, 2, 3, 2, 1, 0, 0, 5, 2, 0, 3, 20, 20, 1, 1, 199L, 0, 0, 0, 0.0,
                false, false, 0L, 1,
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
                false, false, Collections.emptyList(), 1000L, 5L);
        setField(hub, "snapshot", pausedOnlySnapshot);
        ArrayList<UItem> pausedHomeItems = new ArrayList<>();
        fillItems.invoke(hub, pausedHomeItems, null);
        assertFalse("Pending Review row (1107) must stay hidden when pendingReviewTests == 0",
                pausedHomeItems.stream().anyMatch(u -> u.id == 1107));

        setField(hub, "globalSearchQuery", "analytics");
        ArrayList<UItem> searchItems = new ArrayList<>();
        fillItems.invoke(hub, searchItems, null);
        assertTrue(searchItems.stream().anyMatch(u -> u.id == 1701));
        assertFalse("Retired duplicate module IDs must not appear in global search",
                searchItems.stream().anyMatch(u -> u.id == 1601 || u.id == 1602 || u.id == 1603 || u.id == 1703 || u.id == 1705));

        Method onClick = findMethod(EveAdminControlCenterActivity.class, "onClick", UItem.class, View.class, int.class, float.class, float.class);
        onClick.setAccessible(true);
        onClick.invoke(hub, null, null, 0, 0f, 0f);
        hub.onResume();
        hub.onPause();
        hub.onFragmentDestroy();
    }

    @Test
    public void chatAvatarContainer_eveAnnouncementOverrideAndLock_preserveAvatarAndBlockTouches() {
        Context context = ApplicationProvider.getApplicationContext();
        org.telegram.ui.Components.ChatAvatarContainer container =
                new org.telegram.ui.Components.ChatAvatarContainer(context, null, false);
        container.allowDrawStories = true;

        container.setEveAnnouncementAvatar("Announcements", "", "");
        assertNotNull(container.getAvatarImageView());
        assertTrue(container.getAvatarImageView().getVisibility() == View.VISIBLE);
        assertFalse(container.allowDrawStories);
        Object expectedTag = container.getAvatarImageView().getTag();
        assertNotNull(expectedTag);

        org.telegram.tgnet.TLRPC.TL_channel channel = new org.telegram.tgnet.TLRPC.TL_channel();
        channel.id = 123456L;
        channel.title = "Hidden Channel";
        container.setChatAvatar(channel);
        assertTrue(expectedTag.equals(container.getAvatarImageView().getTag()));
        assertTrue(container.getAvatarImageView().getVisibility() == View.VISIBLE);

        org.telegram.tgnet.TLRPC.TL_user user = new org.telegram.tgnet.TLRPC.TL_user();
        user.id = 654321L;
        user.first_name = "Other";
        container.setUserAvatar(user);
        assertTrue(expectedTag.equals(container.getAvatarImageView().getTag()));

        container.checkAndUpdateAvatar();
        assertTrue(expectedTag.equals(container.getAvatarImageView().getTag()));

        container.setEveHeaderLocked(true);
        assertTrue(container.ignoreTouches);
        assertFalse(container.isClickable());
        assertFalse(container.getAvatarImageView().isClickable());
        android.view.MotionEvent down = android.view.MotionEvent.obtain(
                0L, 0L, android.view.MotionEvent.ACTION_DOWN, 10f, 10f, 0);
        assertFalse(container.dispatchTouchEvent(down));
        container.ignoreTouches = false;
        assertFalse(container.dispatchTouchEvent(down));
        down.recycle();

        container.setEveHeaderLocked(false);
        assertFalse(container.ignoreTouches);
        assertTrue(container.isClickable());
        assertTrue(container.getAvatarImageView().isClickable());
    }

    @Test
    public void eveAdminUiChrome_configuresSmoothAnimatorAndEmptyErrorTransitions() {
        Context context = ApplicationProvider.getApplicationContext();
        EveAdminExamsFragment host = new EveAdminExamsFragment();
        SimpleActionBar bar = host.createSimpleActionBar(context);
        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                host,
                context,
                bar,
                null,
                null,
                null,
                "Exams",
                "Subtitle",
                true,
                true,
                (items, adapter) -> items.add(UItem.asHeader("Items")),
                null,
                null,
                null);
        assertNotNull(chrome.listView);
        androidx.recyclerview.widget.RecyclerView.ItemAnimator animator = chrome.listView.getItemAnimator();
        assertTrue("ItemAnimator must be DefaultItemAnimator", animator instanceof androidx.recyclerview.widget.DefaultItemAnimator);
        androidx.recyclerview.widget.DefaultItemAnimator defAnim = (androidx.recyclerview.widget.DefaultItemAnimator) animator;
        assertFalse("Change animations must be disabled", defAnim.getSupportsChangeAnimations());

        chrome.showEmptyState("Empty", "Nothing here", org.telegram.ui.Components.StickerEmptyView.STICKER_TYPE_NO_CONTACTS, "Action", () -> {});
        assertTrue(chrome.isEmptyStateVisible());
        assertTrue(chrome.listView.getVisibility() == View.GONE);

        chrome.showErrorState("Error", "Failed", () -> {});
        assertTrue(chrome.isEmptyStateVisible());
        assertTrue(chrome.listView.getVisibility() == View.GONE);

        chrome.hideEmptyState();
        assertFalse(chrome.isEmptyStateVisible());
        assertTrue(chrome.listView.getVisibility() == View.VISIBLE);
    }

    @Test
    public void eveAdminExamEditorFragment_validatesAndSubmitsAcrossAllModes() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        EveAdminModels.AdminExamItem sample = new EveAdminModels.AdminExamItem(
                "ex-edit-1", "SSC CGL", "SSC", 60, 100, "Mock 1", "0.25", "live", "");

        EveAdminExamEditorFragment createFrag = EveAdminExamEditorFragment.forCreateExam(null);
        assertNotNull(createFrag.createSimpleActionBar(context));
        assertNotNull(createFrag.createView(context));
        assertFalse("Empty exam name must fail validation", createFrag.saveExam());

        Field nameField = EveAdminExamEditorFragment.class.getDeclaredField("nameInput");
        nameField.setAccessible(true);
        org.telegram.ui.Components.EditTextEmoji nameEmoji =
                (org.telegram.ui.Components.EditTextEmoji) nameField.get(createFrag);
        assertNotNull(nameEmoji);
        nameEmoji.setText("UPSC CSE Prelims");
        assertFalse("Fresh create form with empty duration/count/marking must fail strict validation",
                createFrag.saveExam());
        setEditTextField(createFrag, "minutesInput", "120");
        setEditTextField(createFrag, "countInput", "100");
        setEditTextField(createFrag, "totalMarksInput", "200");
        setField(createFrag, "selectedNeg", "1/3");
        setField(createFrag, "negativeMarkUnresolved", false);
        assertTrue("Valid exam form must pass validation and start save", createFrag.saveExam());
        createFrag.onFragmentDestroy();

        EveAdminExamEditorFragment editFrag = EveAdminExamEditorFragment.forEditExam(sample, null);
        assertNotNull(editFrag.createSimpleActionBar(context));
        assertNotNull(editFrag.createView(context));
        assertTrue("Pre-filled edit exam must pass validation", editFrag.saveExam());
        editFrag.onFragmentDestroy();

        EveAdminExamEditorFragment subFrag = EveAdminExamEditorFragment.forCreateSubExam(sample, null);
        assertNotNull(subFrag.createSimpleActionBar(context));
        assertNotNull(subFrag.createView(context));
        assertFalse("Empty sub-exam name must fail validation", subFrag.saveExam());
        subFrag.onFragmentDestroy();
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) throws NoSuchMethodException {
        Class<?> cur = cls;
        while (cur != null) {
            try {
                return cur.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        throw new NoSuchMethodException(cls.getName() + "#" + name);
    }

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(fieldName);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static void setEditTextField(Object target, String fieldName, String value) throws Exception {
        Field f = target.getClass().getDeclaredField(fieldName);
        f.setAccessible(true);
        android.widget.EditText et = (android.widget.EditText) f.get(target);
        assertNotNull(fieldName + " must not be null", et);
        et.setText(value);
    }
}
