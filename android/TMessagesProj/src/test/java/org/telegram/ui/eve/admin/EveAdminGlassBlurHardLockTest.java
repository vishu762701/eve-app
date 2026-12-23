package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.graphics.Color;
import android.location.Location;
import android.os.Handler;
import android.os.Looper;

import androidx.core.util.Consumer;
import androidx.test.core.app.ApplicationProvider;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ILocationServiceProvider;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.utils.glass.BaseFragmentSimpleGlass;
import org.telegram.utils.glass.GlassEngine;
import org.telegram.utils.glass.fade.GlassFadeBlurredDrawable;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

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
}
