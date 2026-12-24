package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.location.Location;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import androidx.core.graphics.ColorUtils;
import androidx.core.graphics.Insets;
import androidx.core.util.Consumer;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.test.core.app.ApplicationProvider;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ILocationServiceProvider;
import org.telegram.messenger.LiteMode;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBar;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.ViewPagerFixed;
import org.telegram.ui.Components.blur3.drawable.BlurredBackgroundDrawable;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveTelegramSessionManager;
import org.telegram.ui.eve.auth.EveUserProfile;
import org.telegram.ui.eve.exams.EveExamModels;
import org.telegram.ui.eve.exams.EveLeaderboardFragment;
import org.telegram.utils.glass.BaseFragmentSimpleGlass;
import org.telegram.utils.glass.GlassEngine;
import org.telegram.utils.glass.fade.GlassFadeBlurredDrawable;
import org.telegram.utils.glass.fade.GlassFadeRangeParams;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PACK-23A Hard-Lock test guaranteeing EveAdminUiChrome uses authentic upstream Telegram
 * GlassFadeBlurredDrawable top/bottom blur and never reintroduces fake LinearGradient fallbacks.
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
public class EveAdminGlassBlurHardLockTest {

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

    private static File resolveRepoRoot() {
        File dir = new File(System.getProperty("user.dir", ".")).getAbsoluteFile();
        for (int i = 0; i < 6 && dir != null; i++) {
            if (new File(dir, "android/TMessagesProj/src/main/java/org/telegram/ui/eve/admin/EveAdminUiChrome.java").isFile()) {
                return dir;
            }
            dir = dir.getParentFile();
        }
        throw new AssertionError("Unable to locate repo root from user.dir=" + System.getProperty("user.dir"));
    }

    private static void collectJavaFiles(File dir, List<File> out) {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                collectJavaFiles(child, out);
            } else if (child.getName().endsWith(".java")) {
                out.add(child);
            }
        }
    }

    @Test
    public void sourceTree_neverContainsFakeTopFadeFallbackOrLinearGradientInChrome() throws Exception {
        File repoRoot = resolveRepoRoot();
        File srcMain = new File(repoRoot, "android/TMessagesProj/src/main");
        List<File> javaFiles = new ArrayList<>();
        collectJavaFiles(srcMain, javaFiles);
        assertFalse("Expected Java sources under src/main", javaFiles.isEmpty());

        for (File f : javaFiles) {
            String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            assertFalse("Forbidden createSoftTopFadeFallbackDrawable found in " + f.getAbsolutePath(),
                    text.contains("createSoftTopFadeFallbackDrawable"));
        }

        File chromeFile = new File(repoRoot,
                "android/TMessagesProj/src/main/java/org/telegram/ui/eve/admin/EveAdminUiChrome.java");
        String chromeSource = new String(Files.readAllBytes(chromeFile.toPath()), StandardCharsets.UTF_8);
        assertFalse("EveAdminUiChrome.java must not use a custom LinearGradient action bar fade",
                chromeSource.contains("LinearGradient"));
        assertTrue("EveAdminUiChrome.java must wire simpleGlass.createActionBarFadeDrawable",
                chromeSource.contains("simpleGlass.createActionBarFadeDrawable(actionBarFadeView)"));
        assertTrue("EveAdminUiChrome.java must wire simpleGlass.createNavigationBarFadeDrawable",
                chromeSource.contains("simpleGlass.createNavigationBarFadeDrawable(navigationBarFadeView)"));
        assertFalse("EveAdminUiChrome.java must not double-draw drawNavigationBarProtection over navigationBarFadeView",
                chromeSource.contains("drawNavigationBarProtection"));
    }

    @Test
    public void chromeSetup_wiresGlassFadeBlurredDrawableAndHandlesNullSimpleGlass() {
        Context context = ApplicationProvider.getApplicationContext();

        BaseFragment withGlassFrag = new BaseFragment() {
        };
        GlassEngine engine = new GlassEngine();
        BaseFragmentSimpleGlass simpleGlass = new BaseFragmentSimpleGlass(engine, () -> Color.WHITE);
        EveAdminUiChrome.Chrome withGlassChrome = EveAdminUiChrome.setup(
                withGlassFrag,
                context,
                null,
                simpleGlass,
                engine,
                null,
                "Test",
                null,
                true,
                (items, adapter) -> {
                },
                null,
                null,
                null);
        assertNotNull(withGlassChrome.actionBarFadeView);
        assertNotNull(withGlassChrome.navigationBarFadeView);
        assertTrue("actionBarFadeView must use upstream GlassFadeBlurredDrawable",
                withGlassChrome.actionBarFadeView.getBackground() instanceof GlassFadeBlurredDrawable);
        assertTrue("navigationBarFadeView must use upstream GlassFadeBlurredDrawable",
                withGlassChrome.navigationBarFadeView.getBackground() instanceof GlassFadeBlurredDrawable);

        BaseFragment nullGlassFrag = new BaseFragment() {
        };
        EveAdminUiChrome.Chrome nullGlassChrome = EveAdminUiChrome.setup(
                nullGlassFrag,
                context,
                null,
                null,
                null,
                null,
                "Test",
                null,
                false,
                (items, adapter) -> {
                },
                null,
                null,
                null);
        assertNull("actionBarFadeView background must remain null safely when simpleGlass is null",
                nullGlassChrome.actionBarFadeView.getBackground());
        assertNull("navigationBarFadeView background must remain null safely when simpleGlass is null",
                nullGlassChrome.navigationBarFadeView.getBackground());
    }

    @Test
    public void plainChrome_preservesOverscanMarginsClippingZOrderAndWindowInsets() {
        Context context = ApplicationProvider.getApplicationContext();
        BaseFragment frag = new BaseFragment() {
        };
        SimpleActionBar bar = frag.createSimpleActionBar(context);
        GlassEngine engine = new GlassEngine();
        BaseFragmentSimpleGlass simpleGlass = new BaseFragmentSimpleGlass(engine, () -> Color.WHITE);

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                frag,
                context,
                bar,
                simpleGlass,
                engine,
                null,
                "Plain Test",
                null,
                true,
                (items, adapter) -> {
                },
                null,
                null,
                null);

        assertFalse("rootView must not clip overscan children", chrome.rootView.getClipChildren());
        assertFalse("rootView must not clip to padding", chrome.rootView.getClipToPadding());
        assertFalse("listView must keep clipToPadding=false", chrome.listView.getClipToPadding());
        assertTrue("rootView must hold opaque background",
                chrome.rootView.getBackground() instanceof ColorDrawable
                        && Color.alpha(((ColorDrawable) chrome.rootView.getBackground()).getColor()) == 255);

        ViewGroup.MarginLayoutParams listLp = (ViewGroup.MarginLayoutParams) chrome.listView.getLayoutParams();
        assertTrue("plain listView topMargin must be negative overscan immediately after setup()",
                listLp.topMargin < 0);
        assertTrue("plain listView bottomMargin must be negative overscan immediately after setup()",
                listLp.bottomMargin < 0);

        int listIdx = chrome.rootView.indexOfChild(chrome.listView);
        int topFadeIdx = chrome.rootView.indexOfChild(chrome.actionBarFadeView);
        int navFadeIdx = chrome.rootView.indexOfChild(chrome.navigationBarFadeView);
        int barIdx = chrome.rootView.indexOfChild(bar);
        assertTrue("Z-order: listView < actionBarFadeView < navigationBarFadeView < simpleActionBar",
                listIdx >= 0 && listIdx < topFadeIdx && topFadeIdx < navFadeIdx && navFadeIdx < barIdx);

        assertTrue("actionBarFadeView must use GlassFadeBlurredDrawable",
                chrome.actionBarFadeView.getBackground() instanceof GlassFadeBlurredDrawable);
        assertTrue("navigationBarFadeView must use GlassFadeBlurredDrawable",
                chrome.navigationBarFadeView.getBackground() instanceof GlassFadeBlurredDrawable);

        int insetTop = 72;
        int insetBottom = 48;
        WindowInsetsCompat insets = new WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, insetTop, 0, insetBottom))
                .build();
        ViewCompat.dispatchApplyWindowInsets(chrome.rootView, insets);

        ViewGroup.MarginLayoutParams afterInsetsLp = (ViewGroup.MarginLayoutParams) chrome.listView.getLayoutParams();
        assertEquals("plain listView topMargin must match -getOverscan(insetTop)",
                -BaseFragmentSimpleGlass.getOverscan(insetTop), afterInsetsLp.topMargin);
        assertEquals("plain listView bottomMargin must match -getOverscan(insetBottom)",
                -BaseFragmentSimpleGlass.getOverscan(insetBottom), afterInsetsLp.bottomMargin);
        assertEquals("navigationBarFadeView height must match bottom inset",
                insetBottom, chrome.navigationBarFadeView.getLayoutParams().height);

        int shrunkTop = 24;
        int shrunkBottom = 0;
        WindowInsetsCompat shrunkInsets = new WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, shrunkTop, 0, shrunkBottom))
                .build();
        ViewCompat.dispatchApplyWindowInsets(chrome.rootView, shrunkInsets);

        ViewGroup.MarginLayoutParams afterShrinkLp = (ViewGroup.MarginLayoutParams) chrome.listView.getLayoutParams();
        assertEquals("plain listView topMargin must shrink without monotonic latch",
                -BaseFragmentSimpleGlass.getOverscan(shrunkTop), afterShrinkLp.topMargin);
        assertEquals("plain listView bottomMargin must shrink without monotonic latch",
                -BaseFragmentSimpleGlass.getOverscan(shrunkBottom), afterShrinkLp.bottomMargin);
        assertEquals("navigationBarFadeView height must shrink to 0",
                shrunkBottom, chrome.navigationBarFadeView.getLayoutParams().height);
    }

    @Test
    public void tabbedChrome_preservesOverscanMarginsTransparentPagesClippingAndZOrder() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        BaseFragment frag = new BaseFragment() {
        };
        SimpleActionBar bar = frag.createSimpleActionBar(context);
        GlassEngine engine = new GlassEngine();
        BaseFragmentSimpleGlass simpleGlass = new BaseFragmentSimpleGlass(engine, () -> Color.WHITE);

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                frag,
                context,
                bar,
                simpleGlass,
                engine,
                null,
                "Tabbed Test",
                null,
                false,
                (items, adapter) -> {
                },
                null,
                null,
                null);

        EveAdminUiChrome.PagerTabs pagerTabs = EveAdminUiChrome.attachViewPagerTabs(
                frag,
                context,
                chrome,
                bar,
                null,
                true,
                Theme.key_windowBackgroundGray,
                new String[] { "Tab A", "Tab B" },
                0,
                (tabIdx, items, adapter) -> {
                },
                null,
                null,
                idx -> {
                });

        assertFalse("tabbed rootView must not clip overscan children", chrome.rootView.getClipChildren());
        assertFalse("tabbed rootView must not clip to padding", chrome.rootView.getClipToPadding());
        assertFalse("viewPager must not clip overscan children", pagerTabs.viewPager.getClipChildren());
        assertFalse("viewPager must not clip to padding", pagerTabs.viewPager.getClipToPadding());
        assertTrue("rootView must hold opaque background",
                chrome.rootView.getBackground() instanceof ColorDrawable
                        && Color.alpha(((ColorDrawable) chrome.rootView.getBackground()).getColor()) == 255);

        int pagerIdx = chrome.rootView.indexOfChild(pagerTabs.viewPager);
        int topFadeIdx = chrome.rootView.indexOfChild(chrome.actionBarFadeView);
        int tabsIdx = chrome.rootView.indexOfChild(pagerTabs.tabsContainer);
        int navFadeIdx = chrome.rootView.indexOfChild(chrome.navigationBarFadeView);
        int barIdx = chrome.rootView.indexOfChild(bar);
        assertTrue("Z-order: viewPager < actionBarFadeView < tabsContainer < navigationBarFadeView < simpleActionBar",
                pagerIdx >= 0 && pagerIdx < topFadeIdx && topFadeIdx < tabsIdx && tabsIdx < navFadeIdx && navFadeIdx < barIdx);

        assertTrue("actionBarFadeView must use GlassFadeBlurredDrawable",
                chrome.actionBarFadeView.getBackground() instanceof GlassFadeBlurredDrawable);
        assertTrue("navigationBarFadeView must use GlassFadeBlurredDrawable",
                chrome.navigationBarFadeView.getBackground() instanceof GlassFadeBlurredDrawable);

        for (int i = 0; i < pagerTabs.listViews.length; i++) {
            assertFalse("page container must not clip overscan children", pagerTabs.pageContainers[i].getClipChildren());
            assertFalse("page container must not clip to padding", pagerTabs.pageContainers[i].getClipToPadding());
            assertNull("page container background must be null (root owns background)", pagerTabs.pageContainers[i].getBackground());
            assertNull("pageList background must be null for clean blur capture", pagerTabs.listViews[i].getBackground());
            assertFalse("pageList must keep clipToPadding=false", pagerTabs.listViews[i].getClipToPadding());

            ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) pagerTabs.listViews[i].getLayoutParams();
            assertTrue("pageList topMargin must be negative overscan after attachViewPagerTabs()", lp.topMargin < 0);
            assertTrue("pageList bottomMargin must be negative overscan after attachViewPagerTabs()", lp.bottomMargin < 0);
        }

        pagerTabs.applyBottomInset(48);
        pagerTabs.updateColors();
        assertEquals("navigationBarFadeView height must track bottom inset on tabbed screens",
                48, chrome.navigationBarFadeView.getLayoutParams().height);
        for (int i = 0; i < pagerTabs.listViews.length; i++) {
            assertNull("page container background must stay null after updateColors()", pagerTabs.pageContainers[i].getBackground());
            assertNull("pageList background must stay null after updateColors()", pagerTabs.listViews[i].getBackground());
            ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) pagerTabs.listViews[i].getLayoutParams();
            assertEquals("pageList bottomMargin must match -getOverscan(48)",
                    -BaseFragmentSimpleGlass.getOverscan(48), lp.bottomMargin);
        }

        WindowInsetsCompat grow = new WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 72, 0, 48))
                .build();
        ViewCompat.dispatchApplyWindowInsets(chrome.rootView, grow);
        WindowInsetsCompat shrink = new WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 24, 0, 0))
                .build();
        ViewCompat.dispatchApplyWindowInsets(chrome.rootView, shrink);
        assertEquals("tabbed navigationBarFadeView height must shrink to 0",
                0, chrome.navigationBarFadeView.getLayoutParams().height);
        for (int i = 0; i < pagerTabs.listViews.length; i++) {
            ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) pagerTabs.listViews[i].getLayoutParams();
            assertEquals("tabbed pageList topMargin must shrink to -getOverscan(24)",
                    -BaseFragmentSimpleGlass.getOverscan(24), lp.topMargin);
            assertEquals("tabbed pageList bottomMargin must shrink to -getOverscan(0)",
                    -BaseFragmentSimpleGlass.getOverscan(0), lp.bottomMargin);
        }

        Field clipViewField = BaseFragmentSimpleGlass.class.getDeclaredField("clipView");
        clipViewField.setAccessible(true);
        assertNull("tabbed simpleGlass clipView must be null", clipViewField.get(simpleGlass));

        GlassFadeBlurredDrawable topFade = (GlassFadeBlurredDrawable) chrome.actionBarFadeView.getBackground();
        assertTopFadeUsesUpstreamRanges(topFade);
    }

    private static void assertTopFadeUsesUpstreamRanges(GlassFadeBlurredDrawable topFade) throws Exception {
        String[] fieldNames = new String[] { "maskRange", "overlayRange", "overlayOnlyRange" };
        int[] expectedHeights = new int[] {
                AndroidUtilities.dp(32),
                AndroidUtilities.dp(56),
                AndroidUtilities.dp(48)
        };
        for (int i = 0; i < fieldNames.length; i++) {
            Field f = GlassFadeBlurredDrawable.class.getDeclaredField(fieldNames[i]);
            f.setAccessible(true);
            GlassFadeRangeParams range = (GlassFadeRangeParams) f.get(topFade);
            assertEquals(fieldNames[i] + " must match upstream createActionBarFadeDrawable() range",
                    expectedHeights[i], range.height);
        }
    }

    @Test
    public void liteMode_enablesLiquidGlassByDefaultOnApi33HighAndRespectsUpgradePowerSaverAndUserToggle() throws Exception {
        SharedPreferences prefs = MessagesController.getGlobalMainSettings();
        boolean hadLiteMode6 = prefs.contains("lite_mode6");
        int prevLiteMode6 = prefs.getInt("lite_mode6", 0);
        boolean hadDefaultFlag = prefs.contains("eve_liquid_glass_default_v1");
        boolean prevDefaultFlag = prefs.getBoolean("eve_liquid_glass_default_v1", false);

        Field overridePerfF = SharedConfig.class.getDeclaredField("overrideDevicePerformanceClass");
        overridePerfF.setAccessible(true);
        int prevOverridePerf = overridePerfF.getInt(null);

        Field loadedF = LiteMode.class.getDeclaredField("loaded");
        loadedF.setAccessible(true);
        boolean prevLoaded = loadedF.getBoolean(null);

        Field valueF = LiteMode.class.getDeclaredField("value");
        valueF.setAccessible(true);
        int prevValue = valueF.getInt(null);

        Field powerSaverF = LiteMode.class.getDeclaredField("powerSaverLevel");
        powerSaverF.setAccessible(true);
        int prevPowerSaver = powerSaverF.getInt(null);

        Field lastPowerSaverF = LiteMode.class.getDeclaredField("lastPowerSaverApplied");
        lastPowerSaverF.setAccessible(true);
        boolean prevLastPowerSaver = lastPowerSaverF.getBoolean(null);

        Field lastBatteryF = LiteMode.class.getDeclaredField("lastBatteryLevel");
        lastBatteryF.setAccessible(true);
        int prevLastBattery = lastBatteryF.getInt(null);

        try {
            overridePerfF.setInt(null, SharedConfig.PERFORMANCE_CLASS_HIGH);
            powerSaverF.setInt(null, 0);
            lastPowerSaverF.setBoolean(null, false);
            lastBatteryF.setInt(null, 100);

            // 1. Fresh install on API 35 (>= 33) + HIGH performance class enables FLAG_LIQUID_GLASS
            prefs.edit().remove("lite_mode6").remove("eve_liquid_glass_default_v1").commit();
            loadedF.setBoolean(null, false);
            LiteMode.loadPreference();
            assertTrue("Fresh install on API 33+ HIGH must enable FLAG_LIQUID_GLASS",
                    LiteMode.isEnabled(LiteMode.FLAG_LIQUID_GLASS));
            assertTrue("One-time migration flag must be persisted",
                    prefs.getBoolean("eve_liquid_glass_default_v1", false));

            // 2. Subsequent user toggle OFF must be respected across reload
            LiteMode.toggleFlag(LiteMode.FLAG_LIQUID_GLASS, false);
            loadedF.setBoolean(null, false);
            LiteMode.loadPreference();
            assertFalse("User toggle OFF must not be overwritten on reload",
                    LiteMode.isEnabled(LiteMode.FLAG_LIQUID_GLASS));

            // 3. Upgrade from lite_mode6 without FLAG_LIQUID_GLASS enables it once
            prefs.edit()
                    .putInt("lite_mode6", LiteMode.PRESET_HIGH & ~LiteMode.FLAG_LIQUID_GLASS)
                    .remove("eve_liquid_glass_default_v1")
                    .commit();
            loadedF.setBoolean(null, false);
            LiteMode.loadPreference();
            assertTrue("Upgrade from lite_mode6 on API 33+ HIGH must enable FLAG_LIQUID_GLASS",
                    LiteMode.isEnabled(LiteMode.FLAG_LIQUID_GLASS));

            // 4. Persisted PRESET_POWER_SAVER (0) must NOT be flipped on by migration
            prefs.edit()
                    .putInt("lite_mode6", LiteMode.PRESET_POWER_SAVER)
                    .remove("eve_liquid_glass_default_v1")
                    .commit();
            loadedF.setBoolean(null, false);
            LiteMode.loadPreference();
            assertFalse("Migration must respect persisted PRESET_POWER_SAVER",
                    LiteMode.isEnabled(LiteMode.FLAG_LIQUID_GLASS));

            // 5. Runtime power saver still suppresses FLAG_LIQUID_GLASS while preserving setting
            prefs.edit()
                    .putInt("lite_mode6", LiteMode.PRESET_HIGH | LiteMode.FLAG_LIQUID_GLASS)
                    .putBoolean("eve_liquid_glass_default_v1", true)
                    .commit();
            loadedF.setBoolean(null, false);
            LiteMode.loadPreference();
            assertTrue(LiteMode.isEnabledSetting(LiteMode.FLAG_LIQUID_GLASS));
            powerSaverF.setInt(null, 100);
            assertFalse("Active power saver must disable FLAG_LIQUID_GLASS at runtime",
                    LiteMode.isEnabled(LiteMode.FLAG_LIQUID_GLASS));
            assertTrue("Active power saver must preserve user setting",
                    LiteMode.isEnabledSetting(LiteMode.FLAG_LIQUID_GLASS));
            powerSaverF.setInt(null, 0);

            // 6. Non-HIGH performance class keeps FLAG_LIQUID_GLASS OFF by default
            overridePerfF.setInt(null, SharedConfig.PERFORMANCE_CLASS_AVERAGE);
            prefs.edit().remove("lite_mode6").remove("eve_liquid_glass_default_v1").commit();
            loadedF.setBoolean(null, false);
            LiteMode.loadPreference();
            assertFalse("Non-HIGH performance class must keep FLAG_LIQUID_GLASS OFF by default",
                    LiteMode.isEnabled(LiteMode.FLAG_LIQUID_GLASS));
        } finally {
            SharedPreferences.Editor editor = prefs.edit();
            if (hadLiteMode6) {
                editor.putInt("lite_mode6", prevLiteMode6);
            } else {
                editor.remove("lite_mode6");
            }
            if (hadDefaultFlag) {
                editor.putBoolean("eve_liquid_glass_default_v1", prevDefaultFlag);
            } else {
                editor.remove("eve_liquid_glass_default_v1");
            }
            editor.commit();
            overridePerfF.setInt(null, prevOverridePerf);
            loadedF.setBoolean(null, prevLoaded);
            valueF.setInt(null, prevValue);
            powerSaverF.setInt(null, prevPowerSaver);
            lastPowerSaverF.setBoolean(null, prevLastPowerSaver);
            lastBatteryF.setInt(null, prevLastBattery);
        }
    }

    @Test
    public void topFadeRanges_useUpstream32_56_48DpOnPlainAndTabbedChrome() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();

        BaseFragment plainFrag = new BaseFragment() {
        };
        GlassEngine plainEngine = new GlassEngine();
        BaseFragmentSimpleGlass plainGlass = new BaseFragmentSimpleGlass(plainEngine, () -> Color.WHITE);
        EveAdminUiChrome.Chrome plainChrome = EveAdminUiChrome.setup(
                plainFrag, context, plainFrag.createSimpleActionBar(context), plainGlass, plainEngine, null,
                "Plain Fade", null, true, (items, adapter) -> { }, null, null, null);
        assertTopFadeUsesUpstreamRanges((GlassFadeBlurredDrawable) plainChrome.actionBarFadeView.getBackground());
        plainChrome.syncHeaderBackdropAppearance();
        assertTopFadeUsesUpstreamRanges((GlassFadeBlurredDrawable) plainChrome.actionBarFadeView.getBackground());

        BaseFragment tabbedFrag = new BaseFragment() {
        };
        SimpleActionBar tabbedBar = tabbedFrag.createSimpleActionBar(context);
        GlassEngine tabbedEngine = new GlassEngine();
        BaseFragmentSimpleGlass tabbedGlass = new BaseFragmentSimpleGlass(tabbedEngine, () -> Color.WHITE);
        EveAdminUiChrome.Chrome tabbedChrome = EveAdminUiChrome.setup(
                tabbedFrag, context, tabbedBar, tabbedGlass, tabbedEngine, null,
                "Tabbed Fade", null, false, (items, adapter) -> { }, null, null, null);
        EveAdminUiChrome.PagerTabs pagerTabs = EveAdminUiChrome.attachViewPagerTabs(
                tabbedFrag, context, tabbedChrome, tabbedBar, null, true,
                Theme.key_windowBackgroundGray, new String[] { "A", "B" }, 0,
                (idx, items, adapter) -> { }, null, null, idx -> { });
        assertTopFadeUsesUpstreamRanges((GlassFadeBlurredDrawable) tabbedChrome.actionBarFadeView.getBackground());
        pagerTabs.updateColors();
        assertTopFadeUsesUpstreamRanges((GlassFadeBlurredDrawable) tabbedChrome.actionBarFadeView.getBackground());
    }

    @Test
    public void navigationBarFadeView_matchesUpstream40DpVisibilityThreshold() {
        Context context = ApplicationProvider.getApplicationContext();
        int threshold = AndroidUtilities.dp(40);

        BaseFragment plainFrag = new BaseFragment() {
        };
        SimpleActionBar bar = plainFrag.createSimpleActionBar(context);
        GlassEngine engine = new GlassEngine();
        BaseFragmentSimpleGlass simpleGlass = new BaseFragmentSimpleGlass(engine, () -> Color.WHITE);
        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                plainFrag, context, bar, simpleGlass, engine, null,
                "Nav Fade", null, true, (items, adapter) -> { }, null, null, null);

        assertEquals("Initial nav fade must be GONE when nav height is 0",
                View.GONE, chrome.navigationBarFadeView.getVisibility());

        WindowInsetsCompat belowThreshold = new WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 60, 0, threshold - 1))
                .build();
        ViewCompat.dispatchApplyWindowInsets(chrome.rootView, belowThreshold);
        assertEquals("Nav fade must be GONE when nav height < dp(40)",
                View.GONE, chrome.navigationBarFadeView.getVisibility());

        WindowInsetsCompat atThreshold = new WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 60, 0, threshold))
                .build();
        ViewCompat.dispatchApplyWindowInsets(chrome.rootView, atThreshold);
        assertEquals("Nav fade must be VISIBLE when nav height >= dp(40)",
                View.VISIBLE, chrome.navigationBarFadeView.getVisibility());

        chrome.setHideNavigationBarFade(true);
        assertEquals("Nav fade must respect hideNavigationBarFade=true",
                View.GONE, chrome.navigationBarFadeView.getVisibility());
        chrome.setHideNavigationBarFade(false);
        assertEquals("Nav fade must become VISIBLE again when unhidden at >= dp(40)",
                View.VISIBLE, chrome.navigationBarFadeView.getVisibility());

        EveAdminUiChrome.PagerTabs pagerTabs = EveAdminUiChrome.attachViewPagerTabs(
                plainFrag, context, chrome, bar, null, true,
                Theme.key_windowBackgroundGray, new String[] { "One", "Two" }, 0,
                (idx, items, adapter) -> { }, null, null, idx -> { });
        pagerTabs.applyBottomInset(threshold - 1);
        assertEquals("Tabbed nav fade must be GONE at < dp(40)",
                View.GONE, chrome.navigationBarFadeView.getVisibility());
        pagerTabs.applyBottomInset(threshold);
        assertEquals("Tabbed nav fade must be VISIBLE at >= dp(40)",
                View.VISIBLE, chrome.navigationBarFadeView.getVisibility());
        pagerTabs.applyBottomInset(0);
        assertEquals("Tabbed nav fade must be GONE at 0",
                View.GONE, chrome.navigationBarFadeView.getVisibility());
    }

    @Test
    public void pagerTabs_usesFloatingMainTabsGlassPillRegisteredWithGlassEngine() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        BaseFragment frag = new BaseFragment() {
        };
        SimpleActionBar bar = frag.createSimpleActionBar(context);
        GlassEngine engine = new GlassEngine();
        BaseFragmentSimpleGlass simpleGlass = new BaseFragmentSimpleGlass(engine, () -> Color.WHITE);

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                frag, context, bar, simpleGlass, engine, null,
                "Glass Pill", null, false, (items, adapter) -> { }, null, null, null);
        EveAdminUiChrome.PagerTabs pagerTabs = EveAdminUiChrome.attachViewPagerTabs(
                frag, context, chrome, bar, null, true,
                Theme.key_windowBackgroundGray, new String[] { "All", "Active", "Done" }, 0,
                (idx, items, adapter) -> { }, null, null, idx -> { });

        assertTrue("tabsContainer must keep transparent ColorDrawable",
                pagerTabs.tabsContainer.getBackground() instanceof ColorDrawable
                        && ((ColorDrawable) pagerTabs.tabsContainer.getBackground()).getColor() == Color.TRANSPARENT);
        assertFalse("tabsContainer must not clip pill shadow", pagerTabs.tabsContainer.getClipChildren());
        assertFalse("tabsContainer must not clip to padding", pagerTabs.tabsContainer.getClipToPadding());

        assertTrue("tabsView must use BlurredBackgroundDrawable floating glass pill",
                pagerTabs.tabsView.getBackground() instanceof BlurredBackgroundDrawable);
        BlurredBackgroundDrawable pill = (BlurredBackgroundDrawable) pagerTabs.tabsView.getBackground();

        Field tabsBgF = ViewPagerFixed.TabsView.class.getDeclaredField("blurredBackgroundDrawable");
        tabsBgF.setAccessible(true);
        assertEquals("tabsView must register pill via setBlurredBackground for theme updates",
                pill, tabsBgF.get(pagerTabs.tabsView));

        Field boundPropsF = BlurredBackgroundDrawable.class.getDeclaredField("boundProps");
        boundPropsF.setAccessible(true);
        Object boundProps = boundPropsF.get(pill);
        Field radiiF = boundProps.getClass().getDeclaredField("radii");
        radiiF.setAccessible(true);
        float[] radii = (float[]) radiiF.get(boundProps);
        assertEquals("floating pill radius must be dp(28)", AndroidUtilities.dp(28.0f), radii[0], 0.01f);

        Field colorProviderF = BlurredBackgroundDrawable.class.getDeclaredField("colorProvider");
        colorProviderF.setAccessible(true);
        assertNotNull("floating pill must use BlurredBackgroundProviderImpl.mainTabs color provider",
                colorProviderF.get(pill));

        Field statesF = GlassEngine.class.getDeclaredField("viewPositionStates");
        statesF.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<Object> states = (List<Object>) statesF.get(engine);
        boolean registered = false;
        for (Object state : states) {
            Field viewF = state.getClass().getDeclaredField("view");
            Field drawableF = state.getClass().getDeclaredField("drawable");
            viewF.setAccessible(true);
            drawableF.setAccessible(true);
            if (viewF.get(state) == pagerTabs.tabsView && drawableF.get(state) == pill) {
                registered = true;
                break;
            }
        }
        assertTrue("floating pill drawable must be registered with GlassEngine", registered);

        ViewGroup.MarginLayoutParams tabsViewLp = (ViewGroup.MarginLayoutParams) pagerTabs.tabsView.getLayoutParams();
        assertEquals("tabsView must inset horizontally by dp(8)", AndroidUtilities.dp(8), tabsViewLp.leftMargin);
        assertEquals("tabsView must inset horizontally by dp(8)", AndroidUtilities.dp(8), tabsViewLp.rightMargin);

        pagerTabs.updateColors();
        assertEquals("updateColors must keep floating pill drawable attached",
                pill, pagerTabs.tabsView.getBackground());
    }

    @Test
    public void glassColorSource_matchesRootBackgroundKeyForWhiteAndGrayScreens() {
        Context context = ApplicationProvider.getApplicationContext();
        int expectedWhite = ColorUtils.setAlphaComponent(Theme.getColor(Theme.key_windowBackgroundWhite), 255);
        int expectedGray = ColorUtils.setAlphaComponent(Theme.getColor(Theme.key_windowBackgroundGray), 255);

        BaseFragment whiteFrag = new BaseFragment() {
        };
        GlassEngine whiteEngine = new GlassEngine();
        BaseFragmentSimpleGlass whiteGlass = new BaseFragmentSimpleGlass(whiteEngine, () -> Color.DKGRAY);
        EveAdminUiChrome.setup(
                whiteFrag, context, whiteFrag.createSimpleActionBar(context), whiteGlass, whiteEngine, null,
                "White", null, false, (items, adapter) -> { }, null, null, null);
        assertEquals("white screen glass tint must match windowBackgroundWhite", expectedWhite, whiteGlass.getBackgroundColor());

        BaseFragment grayFrag = new BaseFragment() {
        };
        GlassEngine grayEngine = new GlassEngine();
        BaseFragmentSimpleGlass grayGlass = new BaseFragmentSimpleGlass(grayEngine, () -> Color.DKGRAY);
        EveAdminUiChrome.setup(
                grayFrag, context, grayFrag.createSimpleActionBar(context), grayGlass, grayEngine, null,
                "Gray", null, true, (items, adapter) -> { }, null, null, null);
        assertEquals("gray screen glass tint must match windowBackgroundGray", expectedGray, grayGlass.getBackgroundColor());
    }

    @Test
    public void baseFragment_doesNotOverwriteEveAdminUiChromeListParams() {
        Context context = ApplicationProvider.getApplicationContext();
        final EveAdminUiChrome.Chrome[] holder = new EveAdminUiChrome.Chrome[1];
        BaseFragment frag = new BaseFragment() {
            @Override public boolean useFadeDrawableForActionBar() { return false; }
            @Override public boolean drawEdgeNavigationBar() { return false; }
            @Override public boolean isSupportEdgeToEdge() { return true; }
            @Override protected RecyclerListView getListViewForSimpleGlass() {
                return holder[0] != null ? holder[0].listView : null;
            }
            @Override public View createView(Context ctx) {
                SimpleActionBar bar = createSimpleActionBar(ctx);
                holder[0] = EveAdminUiChrome.setup(
                        this, ctx, bar, getBaseSimpleGlass(), glassEngine, null,
                        "Managed", null, false, (items, adapter) -> { }, null, null, null);
                return holder[0].rootView;
            }
        };

        View root = frag.performCreateView(context);
        assertNotNull(root);
        assertNotNull(holder[0]);
        WindowInsetsCompat insets = new WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 60, 0, 32))
                .build();
        ViewCompat.dispatchApplyWindowInsets(holder[0].rootView, insets);
        int expectedTopPad = 60 + holder[0].getEffectiveListTopPadPx() + BaseFragmentSimpleGlass.getOverscan(60);
        int wrongDefaultPad = 60 + ActionBar.getCurrentActionBarHeight() + BaseFragmentSimpleGlass.getOverscan(60);
        assertEquals("chrome listView top padding before onInsetsInternal", expectedTopPad, holder[0].listView.getPaddingTop());

        frag.onInsetsInternal(holder[0].rootView, insets);
        assertEquals("BaseFragment.onInsetsInternal must not clobber EveAdminUiChrome padding",
                expectedTopPad, holder[0].listView.getPaddingTop());
        assertTrue("padding must not equal BaseFragment default actionBarHeight padding",
                holder[0].listView.getPaddingTop() != wrongDefaultPad);
    }

    @Test
    public void sourceTree_allAttachViewPagerTabsCallersReturnNullForSimpleGlass() throws Exception {
        File repoRoot = resolveRepoRoot();
        File eveDir = new File(repoRoot, "android/TMessagesProj/src/main/java/org/telegram/ui/eve");
        List<File> javaFiles = new ArrayList<>();
        collectJavaFiles(eveDir, javaFiles);

        int callerCount = 0;
        Pattern methodPat = Pattern.compile("RecyclerListView\\s+getListViewForSimpleGlass\\s*\\(\\s*\\)\\s*\\{([^}]*)\\}");
        for (File f : javaFiles) {
            if ("EveAdminUiChrome.java".equals(f.getName())) {
                continue;
            }
            String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            if (!text.contains("EveAdminUiChrome.attachViewPagerTabs(")) {
                continue;
            }
            callerCount++;
            Matcher m = methodPat.matcher(text);
            assertTrue("Missing getListViewForSimpleGlass() override in " + f.getName(), m.find());
            String body = m.group(1).replaceAll("//.*", "").replaceAll("/\\*.*?\\*/", "").replaceAll("\\s+", " ").trim();
            assertEquals("getListViewForSimpleGlass() must return null in " + f.getName(), "return null;", body);
        }
        assertEquals("Expected all 4 attachViewPagerTabs callers", 4, callerCount);

        String[] hubConverted = new String[] {
                "android/TMessagesProj/src/main/java/org/telegram/ui/eve/admin/EveAdminGeneratedTestsReviewFragment.java",
                "android/TMessagesProj/src/main/java/org/telegram/ui/eve/admin/EveAdminBannersFragment.java",
                "android/TMessagesProj/src/main/java/org/telegram/ui/eve/admin/EveAdminBroadcastsFragment.java",
                "android/TMessagesProj/src/main/java/org/telegram/ui/eve/exams/EveTestResultFragment.java"
        };
        for (String rel : hubConverted) {
            String src = new String(Files.readAllBytes(new File(repoRoot, rel).toPath()), StandardCharsets.UTF_8);
            assertFalse(rel + " must not call attachViewPagerTabs()", src.contains("EveAdminUiChrome.attachViewPagerTabs("));
            Matcher m = methodPat.matcher(src);
            assertTrue("Missing getListViewForSimpleGlass() override in " + rel, m.find());
            String body = m.group(1).replaceAll("//.*", "").replaceAll("/\\*.*?\\*/", "").replaceAll("\\s+", " ").trim();
            assertEquals("getListViewForSimpleGlass() must return listView in " + rel, "return listView;", body);
        }
    }

    @Test
    public void controlCenter_adminAccountDialog_usesCenteredAlertDialogWithTwoItemsAndIcons() throws Exception {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        EveAdminControlCenterActivity fragment = new EveAdminControlCenterActivity();
        AlertDialog dialog = fragment.buildAdminAccountDialog(activity);
        assertNotNull(dialog);

        Field titleF = AlertDialog.class.getDeclaredField("title");
        titleF.setAccessible(true);
        assertEquals("Admin", String.valueOf(titleF.get(dialog)));

        Field itemsF = AlertDialog.class.getDeclaredField("items");
        itemsF.setAccessible(true);
        CharSequence[] items = (CharSequence[]) itemsF.get(dialog);
        assertNotNull(items);
        assertEquals(2, items.length);
        assertEquals("Switch Gmail", items[0].toString());
        assertEquals("Log Out", items[1].toString());

        Field iconsF = AlertDialog.class.getDeclaredField("itemIcons");
        iconsF.setAccessible(true);
        int[] icons = (int[]) iconsF.get(dialog);
        assertNotNull(icons);
        assertEquals(R.drawable.settings_account, icons[0]);
        assertEquals(R.drawable.msg_leave, icons[1]);
    }

    @Test
    public void leaderboardStickyBar_usesGlassFadeNavPaddingAndPreservesListBottomPad() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();

        // 1. Admin Live Preview mode
        EveLeaderboardFragment preview = EveLeaderboardFragment.createSyntheticPreview(
                EveExamModels.LeaderboardTheme.EMPTY, true, "Preview");
        preview.createSimpleActionBar(context);
        View previewRoot = preview.createView(context);
        assertNotNull(previewRoot);

        Field stickyWrapperF = EveLeaderboardFragment.class.getDeclaredField("stickyYourRankWrapper");
        stickyWrapperF.setAccessible(true);
        View previewWrapper = (View) stickyWrapperF.get(preview);
        Field stickyF = EveLeaderboardFragment.class.getDeclaredField("stickyYourRankBar");
        stickyF.setAccessible(true);
        LinearLayout previewBar = (LinearLayout) stickyF.get(preview);
        Field chromeF = EveLeaderboardFragment.class.getDeclaredField("chrome");
        chromeF.setAccessible(true);
        EveAdminUiChrome.Chrome previewChrome = (EveAdminUiChrome.Chrome) chromeF.get(preview);
        Field listF = EveLeaderboardFragment.class.getDeclaredField("listView");
        listF.setAccessible(true);
        RecyclerListView previewList = (RecyclerListView) listF.get(preview);

        assertEquals(View.VISIBLE, previewWrapper.getVisibility());
        assertEquals(View.VISIBLE, previewBar.getVisibility());
        assertTrue("stickyYourRankBar must use Home-style BlurredBackgroundDrawable Liquid Glass pill",
                previewBar.getBackground() instanceof BlurredBackgroundDrawable);
        assertFalse("stickyYourRankBar must not use opaque ColorDrawable",
                previewBar.getBackground() instanceof ColorDrawable);
        assertFalse("stickyYourRankBar must not revert to full-width GlassFadeBlurredDrawable strip",
                previewBar.getBackground() instanceof GlassFadeBlurredDrawable);
        assertEquals("no hard 1px divider child above inner content", 1, previewBar.getChildCount());
        assertFalse("listView must disable clipToPadding so rows scroll under floating pill",
                previewList.getClipToPadding());
        assertEquals("hide chrome navigationBarFadeView when sticky pill is visible",
                View.GONE, previewChrome.navigationBarFadeView.getVisibility());

        int navBottom = 48;
        WindowInsetsCompat insets = new WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 60, 0, navBottom))
                .build();
        ViewCompat.dispatchApplyWindowInsets(previewChrome.rootView, insets);
        assertEquals("stickyYourRankWrapper bottom padding must track nav inset",
                navBottom, previewWrapper.getPaddingBottom());
        assertTrue("listView bottom padding must exceed floating pill + nav inset",
                previewList.getPaddingBottom() >= navBottom + BaseFragmentSimpleGlass.getOverscan(navBottom) + previewBar.getHeight());

        // R4: Hero sticker tap behavior matches EveMaintenanceFragment (never restart base animation)
        assertFalse("Normal sticker without effectDoc must NOT trigger tap effect or restart",
                EveLeaderboardFragment.shouldTriggerHeroTapEffect(null));
        assertTrue("Sticker with resolved effectDoc triggers separate premium/interactive effect",
                EveLeaderboardFragment.shouldTriggerHeroTapEffect(new TLRPC.TL_document()));
        File lbSource = new File(resolveRepoRoot(),
                "android/TMessagesProj/src/main/java/org/telegram/ui/eve/exams/EveLeaderboardFragment.java");
        String lbCode = new String(Files.readAllBytes(lbSource.toPath()), StandardCharsets.UTF_8);
        assertFalse("EveLeaderboardFragment must NOT call replayAnimatedVisual on tap",
                lbCode.contains("replayAnimatedVisual("));
        assertTrue("EveLeaderboardFragment must check MessageObject.getPremiumStickerAnimation",
                lbCode.contains("MessageObject.getPremiumStickerAnimation("));
        assertTrue("EveLeaderboardFragment must check findInteractiveEmojiEffectDocument",
                lbCode.contains("findInteractiveEmojiEffectDocument("));
        Field overlayF = EveLeaderboardFragment.class.getDeclaredField("premiumEffectOverlay");
        overlayF.setAccessible(true);
        View previewOverlay = (View) overlayF.get(preview);
        assertNotNull(previewOverlay);
        assertEquals(View.GONE, previewOverlay.getVisibility());

        // 2. Student mode (reusing synthetic bundle)
        Field bundleF = EveLeaderboardFragment.class.getDeclaredField("bundle");
        bundleF.setAccessible(true);
        EveExamModels.LeaderboardBundle sampleBundle = (EveExamModels.LeaderboardBundle) bundleF.get(preview);

        EveLeaderboardFragment student = new EveLeaderboardFragment("overall", "Leaderboard", false);
        student.createSimpleActionBar(context);
        student.createView(context);
        bundleF.set(student, sampleBundle);
        java.lang.reflect.Method updateSticky = EveLeaderboardFragment.class.getDeclaredMethod("updateStickyYourRankBar");
        updateSticky.setAccessible(true);
        updateSticky.invoke(student);
        View studentWrapper = (View) stickyWrapperF.get(student);
        LinearLayout studentBar = (LinearLayout) stickyF.get(student);
        EveAdminUiChrome.Chrome studentChrome = (EveAdminUiChrome.Chrome) chromeF.get(student);
        RecyclerListView studentList = (RecyclerListView) listF.get(student);
        ViewCompat.dispatchApplyWindowInsets(studentChrome.rootView, insets);
        assertEquals(View.VISIBLE, studentWrapper.getVisibility());
        assertEquals(View.VISIBLE, studentBar.getVisibility());
        assertTrue(studentBar.getBackground() instanceof BlurredBackgroundDrawable);
        assertEquals(navBottom, studentWrapper.getPaddingBottom());
        assertTrue(studentList.getPaddingBottom() >= navBottom + BaseFragmentSimpleGlass.getOverscan(navBottom) + studentBar.getHeight());

        // 3. Admin Inspection mode keeps sticky bar GONE and restores chrome nav fade
        EveAuthManager authManager = EveAuthManager.getInstance();
        Field cachedProfileF = EveAuthManager.class.getDeclaredField("cachedProfile");
        cachedProfileF.setAccessible(true);
        Field initializedF = EveAuthManager.class.getDeclaredField("initialized");
        initializedF.setAccessible(true);
        Field cachedProfileLoadedF = EveAuthManager.class.getDeclaredField("cachedProfileLoaded");
        cachedProfileLoadedF.setAccessible(true);
        Field accountCacheF = EveAuthManager.class.getDeclaredField("accountProfileCache");
        accountCacheF.setAccessible(true);
        Object prevProfile = cachedProfileF.get(authManager);
        boolean prevInitialized = initializedF.getBoolean(authManager);
        boolean prevLoaded = cachedProfileLoadedF.getBoolean(authManager);
        @SuppressWarnings("unchecked")
        Map<String, EveUserProfile> accountCache = (Map<String, EveUserProfile>) accountCacheF.get(authManager);
        int prevSelected = UserConfig.selectedAccount;
        UserConfig uc = UserConfig.getInstance(0);
        TLRPC.TL_user tgUser = new TLRPC.TL_user();
        tgUser.id = 880099L;
        tgUser.first_name = "Admin";
        String accountKey = "tg_880099";
        EveUserProfile adminProfile = new EveUserProfile(
                "uid-admin-test", "EVE0001", "Admin", "admin@example.com", "", "google.com",
                true, EveUserProfile.STATUS_ACTIVE, true, "admin", "General", "", 1L, 1L, 1L, true);
        try {
            UserConfig.selectedAccount = 0;
            uc.setCurrentUser(tgUser);
            EveTelegramSessionManager.getInstance().bindEmailToAccountIfReal(0, adminProfile.email);
            context.getSharedPreferences("eve_auth_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putString("account_profile_json_" + accountKey, adminProfile.toJson().toString())
                    .commit();
            accountCache.put(accountKey, adminProfile);
            initializedF.setBoolean(authManager, false);
            cachedProfileLoadedF.setBoolean(authManager, true);
            cachedProfileF.set(authManager, adminProfile);

            EveLeaderboardFragment inspect = new EveLeaderboardFragment("overall", "Leaderboard", true);
            assertTrue("inspect must run in Admin Inspection mode", inspect.isAdminInspectionMode());
            inspect.createSimpleActionBar(context);
            inspect.createView(context);
            bundleF.set(inspect, sampleBundle);
            updateSticky.invoke(inspect);
            LinearLayout inspectBar = (LinearLayout) stickyF.get(inspect);
            EveAdminUiChrome.Chrome inspectChrome = (EveAdminUiChrome.Chrome) chromeF.get(inspect);
            assertEquals(View.GONE, inspectBar.getVisibility());
            assertEquals("nav fade must stay GONE when nav inset is 0 (< dp(40))",
                    View.GONE, inspectChrome.navigationBarFadeView.getVisibility());
            ViewCompat.dispatchApplyWindowInsets(inspectChrome.rootView, insets);
            assertEquals("nav fade must be VISIBLE in Admin Inspection mode when nav inset >= dp(40)",
                    View.VISIBLE, inspectChrome.navigationBarFadeView.getVisibility());
        } finally {
            EveTelegramSessionManager.getInstance().clearBoundEmailForAccount(0);
            context.getSharedPreferences("eve_auth_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .remove("account_profile_json_" + accountKey)
                    .commit();
            accountCache.remove(accountKey);
            initializedF.setBoolean(authManager, prevInitialized);
            cachedProfileLoadedF.setBoolean(authManager, prevLoaded);
            cachedProfileF.set(authManager, prevProfile);
            UserConfig.selectedAccount = prevSelected;
            uc.clearConfig();
        }
    }

    @Test
    public void studentExamTestsHub_usesSingleListGlassAndNoLegacyTabs() throws Exception {
        File examTestsSource = new File(resolveRepoRoot(),
                "android/TMessagesProj/src/main/java/org/telegram/ui/eve/exams/EveExamTestsFragment.java");
        String code = new String(Files.readAllBytes(examTestsSource.toPath()), StandardCharsets.UTF_8);
        assertFalse("EveExamTestsFragment must remove tabsStackContainer", code.contains("tabsStackContainer"));
        assertFalse("EveExamTestsFragment must remove ViewPagerFixed", code.contains("ViewPagerFixed"));
        assertFalse("EveExamTestsFragment must remove setClipListBelowHeader(true)", code.contains("setClipListBelowHeader(true)"));
        assertFalse("EveExamTestsFragment must remove applyFloatingTabbedBackdrop", code.contains("applyFloatingTabbedBackdrop"));
        assertFalse("EveExamTestsFragment must not set opaque listView background", code.contains("listView.setBackgroundColor("));
        assertFalse("EveExamTestsFragment must not set opaque pageList background", code.contains("pageList.setBackgroundColor("));
    }

    @Test
    public void studentTestResultHub_usesSingleListGlassAndNoLegacyTabs() throws Exception {
        File resultSource = new File(resolveRepoRoot(),
                "android/TMessagesProj/src/main/java/org/telegram/ui/eve/exams/EveTestResultFragment.java");
        String code = new String(Files.readAllBytes(resultSource.toPath()), StandardCharsets.UTF_8);
        assertFalse("EveTestResultFragment must remove pagerTabs", code.contains("pagerTabs"));
        assertFalse("EveTestResultFragment must remove ViewPagerFixed", code.contains("ViewPagerFixed"));
        assertFalse("EveTestResultFragment must remove TABS_BAR_HEIGHT_DP", code.contains("TABS_BAR_HEIGHT_DP"));
        assertFalse("EveTestResultFragment must remove attachViewPagerTabs", code.contains("attachViewPagerTabs("));
        assertFalse("EveTestResultFragment must not set opaque listView background", code.contains("listView.setBackgroundColor("));
        assertFalse("EveTestResultFragment must remove inline leaderboard actions card", code.contains("ID_LB_ACTIONS"));
        assertFalse("EveTestResultFragment must remove bindLeaderboardActionsCard", code.contains("bindLeaderboardActionsCard"));
        assertFalse("EveTestResultFragment must remove intermediate MODE_LEADERBOARD", code.contains("MODE_LEADERBOARD"));
        assertFalse("EveTestResultFragment must remove SUB_VIEW_FULL_LEADERBOARD", code.contains("SUB_VIEW_FULL_LEADERBOARD"));
        assertFalse("EveTestResultFragment must remove fillLeaderboardTab", code.contains("fillLeaderboardTab"));
        assertFalse("EveTestResultFragment must remove bindLeaderboardSummaryHero", code.contains("bindLeaderboardSummaryHero"));
        assertFalse("EveTestResultFragment must not flash Loading... rankText on Hub", code.contains("Loading rank & percentile"));
        assertTrue("EveTestResultFragment ResultCardFactory must set MATCH_PARENT width",
                code.contains("ViewGroup.LayoutParams.MATCH_PARENT"));
        assertTrue("EveTestResultFragment must hydrate cached leaderboard synchronously",
                code.contains("getCachedLeaderboard("));
        assertTrue("EveTestResultFragment Hub Leaderboard row must call openLeaderboard()",
                code.contains("openLeaderboard();"));
        assertFalse("EveTestResultFragment PaletteAdapter must not use harsh black stroke on focused pill",
                code.contains("isFocused ? black"));

        File examTestsSource = new File(resolveRepoRoot(),
                "android/TMessagesProj/src/main/java/org/telegram/ui/eve/exams/EveExamTestsFragment.java");
        String examCode = new String(Files.readAllBytes(examTestsSource.toPath()), StandardCharsets.UTF_8);
        assertFalse("EveExamTestsFragment must remove LeaderboardPreviewFactory from category screens",
                examCode.contains("LeaderboardPreviewFactory"));
        assertFalse("EveExamTestsFragment must remove ID_LEADERBOARD_PREVIEW",
                examCode.contains("ID_LEADERBOARD_PREVIEW"));
        assertTrue("EveExamTestsFragment must place Syllabus inside Card 3 via ID_HUB_SYLLABUS",
                examCode.contains("ID_HUB_SYLLABUS"));
        assertFalse("EveExamTestsFragment must remove MENU_MORE overflow menu",
                examCode.contains("MENU_MORE"));
        assertFalse("EveExamTestsFragment Exam Info must use msg_info instead of settings_faq",
                examCode.contains("settings_faq"));
        assertTrue("EveTestResultFragment must restrict initialRefreshGate to MODE_OVERVIEW",
                code.contains("if (result != null && mode == MODE_OVERVIEW)"));
        assertTrue("EveTestResultFragment loadRankBanner must restrict fetches to MODE_OVERVIEW",
                code.contains("mode != MODE_OVERVIEW"));
    }
}
