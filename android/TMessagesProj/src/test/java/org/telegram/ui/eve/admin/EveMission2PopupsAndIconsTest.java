package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.location.Location;
import android.os.Handler;
import android.os.Looper;

import androidx.core.content.ContextCompat;
import androidx.core.util.Consumer;
import androidx.test.core.app.ApplicationProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ILocationServiceProvider;
import org.telegram.messenger.R;

/**
 * Behavioral & resource regression tests for Mission 2:
 * popup/dialog helper lifecycle guards, icon array builders, and glyph/asset cleanup.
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
public class EveMission2PopupsAndIconsTest {

    private Context appContext;

    @Before
    public void setUp() {
        appContext = ApplicationProvider.getApplicationContext();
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
    public void dialogHelpers_nullAndDetachedGuardsAndUniformIcons_workSafely() {
        EveAdminDialogUi.showTextDialog(null, "Title", "Message");
        EveAdminDialogUi.showTextDialog(new EveAdminLeaderboardThemeFragment(), "Title", "Message");

        EveAdminDialogUi.showIconActionSheet(
                null,
                "Actions",
                new CharSequence[] { "Edit" },
                new int[] { R.drawable.msg_edit },
                which -> {});
        EveAdminDialogUi.showIconActionSheet(
                new EveAdminLeaderboardThemeFragment(),
                "Empty",
                new CharSequence[0],
                new int[0],
                which -> {});

        assertArrayEquals(
                new int[] { R.drawable.msg_delete, R.drawable.msg_delete, R.drawable.msg_delete },
                EveAdminDialogUi.uniformIcons(3, R.drawable.msg_delete));
        assertEquals(0, EveAdminDialogUi.uniformIcons(-2, R.drawable.msg_info).length);

        boolean[] discarded = new boolean[] { false };
        EveAdminUiChrome.showDiscardChangesDialog(
                new EveAdminLeaderboardThemeFragment(),
                () -> discarded[0] = true);
        assertTrue(discarded[0]);
    }

    @Test
    public void iconDrawablesAndTextCleanup_resolveNonNullAndContainNoFakeGlyphs() {
        String dpSubtitle = EveAdminDialogUi.formatAnimateDpRowSubtitle(null);
        assertFalse(dpSubtitle.contains("\u2713"));
        assertFalse(dpSubtitle.contains("\u2717"));
        assertFalse(dpSubtitle.contains("\u2605"));
        assertEquals("Off (Static) \u2022 Tap switch to enable", dpSubtitle);

        assertEquals("Manage Admins", EveAdminUiChrome.formatActionTitle("manage_admins"));

        int[] requiredIcons = new int[] {
                R.drawable.msg_openin,
                R.drawable.msg_archive,
                R.drawable.msg_leave,
                R.drawable.msg_message,
                R.drawable.ic_ab_done,
                R.drawable.msg_close,
                R.drawable.msg_delete,
                R.drawable.msg_share,
                R.drawable.notification,
                R.drawable.ic_launcher_dr
        };
        for (int resId : requiredIcons) {
            assertNotNull("Expected drawable resource to resolve: " + resId, ContextCompat.getDrawable(appContext, resId));
        }
    }
}
