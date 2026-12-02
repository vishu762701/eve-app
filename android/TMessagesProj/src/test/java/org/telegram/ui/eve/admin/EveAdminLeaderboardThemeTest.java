package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import androidx.test.core.app.ApplicationProvider;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.ActionBar.SimpleActionBar;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.eve.exams.EveExamModels;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

/**
 * Regression test for EveAdminLeaderboardThemeFragment (global and per-exam modes).
 * Exercises onFragmentCreate, useSimpleActionBar/glass contract, createView, fillItems,
 * onResume, and onFragmentDestroy without a ParentLayout/Activity attached.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, application = Application.class)
public class EveAdminLeaderboardThemeTest {

    @Before
    public void setUp() {
        Context appContext = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = appContext;
        ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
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

        Set<Integer> customIds = new HashSet<>();
        int customCount = 0;
        for (UItem item : items) {
            if (item.viewType == org.telegram.ui.Components.UniversalAdapter.VIEW_TYPE_CUSTOM) {
                customCount++;
                assertTrue("Custom UItem must have non-zero unique id", item.id > 0);
                assertTrue("Duplicate custom UItem id: " + item.id, customIds.add(item.id));
            }
        }
        assertEquals(5, customCount);

        fragment.onResume();
        fragment.onPause();
        fragment.onFragmentDestroy();
    }

    @Test
    public void perExamMode_inheritsEmptyOverrideInsteadOfGlobalThemeAndLifecyclePasses() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();

        JSONObject examNoOverrideJson = new JSONObject()
                .put("id", "ex-no-override")
                .put("examName", "SSC CGL")
                .put("category", "SSC")
                .put("timeLimitMinutes", 60)
                .put("questionCount", 100)
                .put("publishMode", "live");
        EveAdminModels.AdminExamItem examNoOverride = EveAdminModels.AdminExamItem.fromJson(examNoOverrideJson);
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

        JSONObject examWithOverrideJson = new JSONObject()
                .put("id", "ex-custom")
                .put("examName", "UPSC Prelims")
                .put("category", "UPSC")
                .put("timeLimitMinutes", 120)
                .put("questionCount", 100)
                .put("publishMode", "live")
                .put("leaderboardTheme", new EveExamModels.LeaderboardTheme("H", "R1", "", "").toJson());
        EveAdminModels.AdminExamItem examWithOverride = EveAdminModels.AdminExamItem.fromJson(examWithOverrideJson);
        assertNotNull(examWithOverride);

        EveAdminLeaderboardThemeFragment overrideFragment =
                new EveAdminLeaderboardThemeFragment(examWithOverride, null);
        assertTrue(overrideFragment.isCustomOverrideActive());
        View root2 = overrideFragment.createView(context);
        assertNotNull(root2);
        overrideFragment.onResume();
        overrideFragment.onFragmentDestroy();
    }
}
