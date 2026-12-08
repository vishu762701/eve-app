package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.location.Location;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import androidx.core.util.Consumer;
import androidx.test.core.app.ApplicationProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ILocationServiceProvider;
import org.telegram.messenger.LocationController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.ActionBar.SimpleActionBar;
import org.telegram.utils.localization.Localization;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.eve.exams.EveExamModels;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Regression test for EveAdminLeaderboardThemeFragment (global and per-exam modes).
 * Exercises onFragmentCreate, useSimpleActionBar/glass contract, createView, fillItems,
 * onResume, and onFragmentDestroy without a ParentLayout/Activity attached.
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
                EveAdminLeaderboardThemeTest.ShadowLocationController.class
        }
)
public class EveAdminLeaderboardThemeTest {

    @Implements(ConnectionsManager.class)
    public static class ShadowConnectionsManager {
        @Implementation
        public static int native_isTestBackend(int currentAccount) {
            return 0;
        }

        @Implementation
        public static int native_getCurrentTime(int currentAccount) {
            return (int) (System.currentTimeMillis() / 1000L);
        }

        @Implementation
        public static long native_getCurrentTimeMillis(int currentAccount) {
            return System.currentTimeMillis();
        }

        @Implementation
        public static int native_getConnectionState(int currentAccount) {
            return 0;
        }

        @Implementation
        public static int native_getCurrentDatacenterId(int currentAccount) {
            return 1;
        }

        @Implementation
        public static int native_getTimeDifference(int currentAccount) {
            return 0;
        }
    }

    @Implements(MessagesStorage.class)
    public static class ShadowMessagesStorage {
        @Implementation
        public void openDatabase(int openTries) {
        }
    }

    @Implements(Localization.class)
    public static class ShadowLocalization {
        @Implementation
        public String getByResId(Context context, int resId) {
            return null;
        }
    }

    @Implements(LocationController.class)
    public static class ShadowLocationController {
        @Implementation
        protected void loadSharingLocations() {
        }
    }

    @After
    public void tearDown() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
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

    @Test
    public void globalMode_lifecycleCreateFillResumeDestroy_doesNotCrashAndEnforcesChromeContract() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        EveAdminLeaderboardThemeFragment fragment = new EveAdminLeaderboardThemeFragment();

        assertTrue(fragment.useSimpleActionBar());
        assertFalse(fragment.useFadeDrawableForActionBar());
        assertTrue(fragment.isSupportEdgeToEdge());
        assertFalse(fragment.drawEdgeNavigationBar());
        assertEquals(EveAdminConfig.isAdminAvailable(), fragment.onFragmentCreate());

        SimpleActionBar bar = fragment.createSimpleActionBar(context);
        assertNotNull(bar);

        View root = fragment.createView(context);
        assertNotNull(root);
        assertNotNull(fragment.getListViewForSimpleGlass());

        ArrayList<UItem> items = new ArrayList<>();
        Method fillItemsMethod = EveAdminLeaderboardThemeFragment.class.getDeclaredMethod(
                "fillItems", ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
        fillItemsMethod.setAccessible(true);
        fillItemsMethod.invoke(fragment, items, null);

        assertFalse(items.isEmpty());
        assertEquals(org.telegram.ui.Components.UniversalAdapter.VIEW_TYPE_SPACE, items.get(0).viewType);

        Set<Integer> uniqueItemIds = new HashSet<>();
        int customCount = 0;
        int slotFactoryCount = 0;
        for (UItem item : items) {
            if (item.id > 0) {
                assertTrue("Duplicate UItem id: " + item.id, uniqueItemIds.add(item.id));
            }
            if (item.viewType == org.telegram.ui.Components.UniversalAdapter.VIEW_TYPE_CUSTOM) {
                customCount++;
                assertTrue("Custom UItem must have non-zero unique id", item.id > 0);
            } else if (item.id >= 211 && item.id <= 214) {
                slotFactoryCount++;
            }
        }
        assertEquals(1, customCount);
        assertEquals(4, slotFactoryCount);

        fragment.onResume();
        fragment.onPause();
        fragment.onFragmentDestroy();
    }

    @Test
    public void emojiAndConstructorPickers_nullSafeDeferredAndSlotApplyDoNotCrash() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();

        // Path B: AvatarConstructorFragment.startFrom deferred when previewView == null + empty colors + sticker markup
        org.telegram.ui.Components.AvatarConstructorFragment ctor =
                new org.telegram.ui.Components.AvatarConstructorFragment(null, null);
        org.telegram.tgnet.TLRPC.TL_videoSizeEmojiMarkup emojiMarkup =
                new org.telegram.tgnet.TLRPC.TL_videoSizeEmojiMarkup();
        emojiMarkup.emoji_id = 5368324170671202286L;
        ctor.startFrom(emojiMarkup);
        org.telegram.tgnet.TLRPC.TL_videoSizeStickerMarkup stickerMarkup =
                new org.telegram.tgnet.TLRPC.TL_videoSizeStickerMarkup();
        stickerMarkup.sticker_id = 99L;
        ctor.startFrom(stickerMarkup);
        ctor.startFrom((org.telegram.tgnet.TLRPC.VideoSize) null);

        // Path A & C: openEmojiTextPickerDialog + applySlotDescriptor without ParentActivity/Window crashes
        EveAdminLeaderboardThemeFragment fragment = new EveAdminLeaderboardThemeFragment();
        fragment.createView(context);
        Method applySlot = EveAdminLeaderboardThemeFragment.class.getDeclaredMethod(
                "applySlotDescriptor", int.class, String.class);
        applySlot.setAccessible(true);
        applySlot.invoke(fragment, 0, "[tg_emoji:5368324170671202286:\uD83D\uDD25]");
        applySlot.invoke(fragment, 1, "tg_anim:5368324170671202286:ff5a8fbb,ff3e709c");
        applySlot.invoke(fragment, 2, "tg_anim_st:123:456:789:ff5a8fbb,ff3e709c");
        applySlot.invoke(fragment, 3, "\uD83E\uDD49");

        Method openEmoji = EveAdminLeaderboardThemeFragment.class.getDeclaredMethod(
                "openEmojiTextPickerDialog", int.class, String.class);
        openEmoji.setAccessible(true);
        openEmoji.invoke(fragment, 0, "\uD83C\uDFC6");

        fragment.onFragmentDestroy();
        // Post-destroy callback invocation must remain a safe no-op
        applySlot.invoke(fragment, 0, "\uD83D\uDD25");
    }

    @Test
    public void perExamMode_inheritsEmptyOverrideInsteadOfGlobalThemeAndLifecyclePasses() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();

        EveAdminModels.AdminExamItem examNoOverride = new EveAdminModels.AdminExamItem(
                "ex-no-override", "SSC CGL", "SSC", 60, 100, "Test 1", "0", "live", "");
        assertNotNull(examNoOverride);

        EveAdminLeaderboardThemeFragment noOverrideFragment =
                new EveAdminLeaderboardThemeFragment(examNoOverride, null);
        assertTrue(noOverrideFragment.onBackPressed(true));
        // Clean exam with no override must not inherit global cache as its own dirty override.
        assertFalse(noOverrideFragment.isCustomOverrideActive());

        View root1 = noOverrideFragment.createView(context);
        assertNotNull(root1);
        assertNotNull(noOverrideFragment.getListViewForSimpleGlass());
        noOverrideFragment.onResume();
        noOverrideFragment.onFragmentDestroy();

        EveAdminModels.AdminExamItem examWithOverride = new EveAdminModels.AdminExamItem(
                "ex-custom", "UPSC Prelims", "UPSC", 120, 100, "Test 1", "0", "live", "")
                .withLeaderboardTheme(new EveExamModels.LeaderboardTheme("H", "R1", "", ""));
        assertNotNull(examWithOverride);

        EveAdminLeaderboardThemeFragment overrideFragment =
                new EveAdminLeaderboardThemeFragment(examWithOverride, null);
        assertTrue(overrideFragment.isCustomOverrideActive());
        View root2 = overrideFragment.createView(context);
        assertNotNull(root2);
        overrideFragment.onResume();
        overrideFragment.onFragmentDestroy();
    }

    @Test
    public void animatedStickerSelectionAndSave_doesNotCrashAcrossAllApplyScopes() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        EveAdminModels.AdminExamItem targetExam = new EveAdminModels.AdminExamItem(
                "ex-st-1", "[tg_emoji:5368324170671202286:\uD83D\uDCDA] REET", "Teaching",
                60, 100, "Test 1", "0.33", "live", "");
        EveAdminLeaderboardThemeFragment fragment = new EveAdminLeaderboardThemeFragment(targetExam, null);
        fragment.createSimpleActionBar(context);
        assertNotNull(fragment.createView(context));

        Method applySlot = EveAdminLeaderboardThemeFragment.class.getDeclaredMethod(
                "applySlotDescriptor", int.class, String.class);
        applySlot.setAccessible(true);
        String stickerDescriptor = "tg_anim_st:123456:789012:345678:ff5a8fbb,ff3e709c";
        applySlot.invoke(fragment, 0, stickerDescriptor);
        assertTrue(fragment.isCustomOverrideActive());

        Field draftField = EveAdminLeaderboardThemeFragment.class.getDeclaredField("draftTheme");
        draftField.setAccessible(true);
        EveExamModels.LeaderboardTheme draft = (EveExamModels.LeaderboardTheme) draftField.get(fragment);
        assertEquals(stickerDescriptor, draft.heroIcon);

        Method fillItems = EveAdminLeaderboardThemeFragment.class.getDeclaredMethod(
                "fillItems", ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
        fillItems.setAccessible(true);
        Method onClick = EveAdminLeaderboardThemeFragment.class.getDeclaredMethod(
                "onClick", UItem.class, View.class, int.class, float.class, float.class);
        onClick.setAccessible(true);

        // Verify all 3 scope radio items exist and switching to Selected Exams reveals ID_PICK_EXAMS (205)
        ArrayList<UItem> itemsDefault = new ArrayList<>();
        fillItems.invoke(fragment, itemsDefault, null);
        UItem selectedScopeItem = null;
        for (UItem u : itemsDefault) {
            if (u.id == 204) {
                selectedScopeItem = u;
            }
            assertTrue("Choose Exams row should be hidden until Selected Exams scope is active", u.id != 205);
        }
        assertNotNull(selectedScopeItem);

        // Switch to SCOPE_SELECTED_EXAMS (without window/dialog crash) and invoke saveTheme
        onClick.invoke(fragment, selectedScopeItem, null, 0, 0f, 0f);
        ArrayList<UItem> itemsSelected = new ArrayList<>();
        fillItems.invoke(fragment, itemsSelected, null);
        boolean hasPickRow = false;
        for (UItem u : itemsSelected) {
            if (u.id == 205) {
                hasPickRow = true;
                break;
            }
        }
        assertTrue("Selected Exams scope must show Choose Exams row (id=205)", hasPickRow);

        Method saveMethod = EveAdminLeaderboardThemeFragment.class.getDeclaredMethod("saveTheme");
        saveMethod.setAccessible(true);
        saveMethod.invoke(fragment);

        fragment.onFragmentDestroy();
    }

    @Test
    public void examDetailCompactLayout_subExamsAtTopAndAutoGenConditionalRows() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        EveAdminModels.AdminExamItem autoOffExam = new EveAdminModels.AdminExamItem(
                "ex-compact", "1st Grade", "Teaching", 90, 150, "Test 1", "0.33", "live", "",
                "", "", "", "", "", "", -1, "", "english", "mixed",
                Collections.emptyMap(), false, "06:00", "", "idle", "", 0L, 0L, 0L, 0, 1,
                EveExamModels.LeaderboardTheme.EMPTY, 42);

        EveAdminExamDetailFragment offFragment = new EveAdminExamDetailFragment(
                autoOffExam, Collections.emptyList(), null);
        offFragment.createSimpleActionBar(context);
        assertNotNull(offFragment.createView(context));

        Method fillItems = EveAdminExamDetailFragment.class.getDeclaredMethod(
                "fillItems", ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
        fillItems.setAccessible(true);
        ArrayList<UItem> offItems = new ArrayList<>();
        fillItems.invoke(offFragment, offItems, null);

        int subExamIdx = -1;
        int contentIdx = -1;
        boolean hasPickTime = false;
        boolean hasTestsPerRun = false;
        boolean hasCapitalizedSettings = false;
        for (int i = 0; i < offItems.size(); i++) {
            UItem u = offItems.get(i);
            String txt = u.text != null ? u.text.toString() : "";
            if (subExamIdx < 0 && txt.startsWith("Sub-Exams")) {
                subExamIdx = i;
            }
            if (contentIdx < 0 && "Exam Content".equals(txt)) {
                contentIdx = i;
            }
            if (u.id == 209) hasPickTime = true;
            if (u.id == 212) hasTestsPerRun = true;
            if (u.id == 201) hasCapitalizedSettings = true;
        }
        assertTrue("Sub-Exams header must appear before Exam Content", subExamIdx >= 0 && contentIdx > subExamIdx);
        assertTrue("Exam Settings row (id=201) must exist", hasCapitalizedSettings);
        assertFalse("Next Daily Run Time must hide when autoGen is OFF", hasPickTime);
        assertFalse("Tests per Run must hide when autoGen is OFF", hasTestsPerRun);
        offFragment.onFragmentDestroy();

        EveAdminModels.AdminExamItem autoOnExam = autoOffExam.withExtendedSettings(
                autoOffExam.examName, autoOffExam.category, autoOffExam.timeLimitMinutes,
                autoOffExam.questionCount, autoOffExam.negativeMarkingText, autoOffExam.publishMode,
                autoOffExam.cutoffs, true, "07:30");
        EveAdminExamDetailFragment onFragment = new EveAdminExamDetailFragment(
                autoOnExam, Collections.emptyList(), null);
        onFragment.createSimpleActionBar(context);
        assertNotNull(onFragment.createView(context));
        ArrayList<UItem> onItems = new ArrayList<>();
        fillItems.invoke(onFragment, onItems, null);
        boolean onPickTime = false;
        boolean onTestsPerRun = false;
        for (UItem u : onItems) {
            if (u.id == 209) onPickTime = true;
            if (u.id == 212) onTestsPerRun = true;
        }
        assertTrue("Next Daily Run Time must show when autoGen is ON", onPickTime);
        assertTrue("Tests per Run must show when autoGen is ON", onTestsPerRun);
        onFragment.onFragmentDestroy();
    }

    @Test
    public void bulkApplyAnimatedStickerWithEmptyBytes_dispatchesWithoutEarlyReturn() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        EveAdminModels.AdminExamItem exam = new EveAdminModels.AdminExamItem(
                "ex-bulk-st", "REET", "Teaching", 60, 100, "Test 1", "0", "live", "");
        EveAdminExamDetailFragment detail = new EveAdminExamDetailFragment(exam, Collections.emptyList(), null);
        detail.createSimpleActionBar(context);
        assertNotNull(detail.createView(context));

        // Invoking applyCustomDpToAllTests with empty bytes and animated sticker descriptor must not crash
        Method applyAll = EveAdminExamDetailFragment.class.getDeclaredMethod(
                "applyCustomDpToAllTests", byte[].class, String.class, String.class);
        applyAll.setAccessible(true);
        applyAll.invoke(detail, new byte[0], "image/png", "tg_anim_st:123:456:789:ff5a8fbb");
        applyAll.invoke(detail, null, "image/png", "tg_anim:5368324170671202286:ff5a8fbb");
        detail.onFragmentDestroy();
    }
}
