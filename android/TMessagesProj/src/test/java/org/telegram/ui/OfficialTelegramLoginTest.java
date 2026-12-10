package org.telegram.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import androidx.test.core.app.ApplicationProvider;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.EveInspectionMode;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.eve.auth.EveAuthCoordinator;
import org.telegram.ui.eve.auth.EveAuthValidator;
import org.telegram.ui.eve.auth.EveUserProfile;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;

/**
 * Behavioral JVM regression suite for Mission T0 (Official Telegram Login restoration).
 * Exercises real routing, SharedPreferences login state, UserConfig activation state,
 * inspection-mode isolation, network gate state, and preserved EVE Firebase/backend classes.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, application = Application.class)
public class OfficialTelegramLoginTest {

    private Context appContext;

    @Before
    public void setUp() {
        appContext = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = appContext;
        ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig.getInstance(a).clearConfig();
            String suffix = a == 0 ? "" : "_" + a;
            appContext.getSharedPreferences("logininfo2" + suffix, Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .commit();
        }
        appContext.getSharedPreferences("logininfo2", Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit();
    }

    @Test
    public void freshUnauthenticatedLaunch_opensOriginalTelegramIntroActivity() {
        assertFalse(UserConfig.getInstance(0).isClientActivated());
        BaseFragment startup = LaunchActivity.createClientNotActivatedFragment(0);
        assertNotNull(startup);
        assertEquals(IntroActivity.class, startup.getClass());
    }

    @Test
    public void savedIncompleteLoginState_neverPromptsTelegramLoginAndOpensIntro() {
        SharedPreferences prefs = appContext.getSharedPreferences("logininfo2", Context.MODE_PRIVATE);
        prefs.edit().putInt("currentViewNum", 2).commit();

        BaseFragment startup = LaunchActivity.createClientNotActivatedFragment(0);
        assertNotNull(startup);
        assertEquals(IntroActivity.class, startup.getClass());
    }

    @Test
    public void logout_returnsToOriginalTelegramIntroActivityWithOnLogoutFlag() throws Exception {
        IntroActivity logoutIntro = LaunchActivity.createLogoutIntroFragment();
        assertNotNull(logoutIntro);
        assertEquals(IntroActivity.class, logoutIntro.getClass());

        Field isOnLogoutField = IntroActivity.class.getDeclaredField("isOnLogout");
        isOnLogoutField.setAccessible(true);
        assertTrue(isOnLogoutField.getBoolean(logoutIntro));
    }

    @Test
    public void addAccount_opensOriginalLoginActivityForSelectedAccountSlot() throws Exception {
        int slot = 2;
        LoginActivity addAccountFragment = MainTabsActivity.createAddAccountLoginFragment(slot);
        assertNotNull(addAccountFragment);
        assertEquals(LoginActivity.class, addAccountFragment.getClass());
        assertEquals(slot, addAccountFragment.getCurrentAccount());

        Field newAccountField = LoginActivity.class.getDeclaredField("newAccount");
        newAccountField.setAccessible(true);
        assertTrue(newAccountField.getBoolean(addAccountFragment));
    }

    @Test
    public void debugMode_doesNotBypassTelegramAuthentication() {
        assertTrue(EveInspectionMode.isEnabledForBuild(true));
        assertFalse(EveInspectionMode.isEnabledForBuild(false));
        assertFalse(EveInspectionMode.isActive(0));

        BaseFragment startup = LaunchActivity.createClientNotActivatedFragment(0);
        assertEquals(IntroActivity.class, startup.getClass());
    }

    @Test
    public void syntheticLocalAccount_neverCreatedOrTreatedAsAuthenticated() {
        assertNull(EveInspectionMode.ensureLocalInspectionUser(0));
        assertFalse(UserConfig.getInstance(0).isClientActivated());
        assertEquals(0L, UserConfig.getInstance(0).getClientUserId());
        assertNull(UserConfig.getInstance(0).getCurrentUser());
        assertEquals(0, UserConfig.getActivatedAccountsCount());
    }

    @Test
    public void mtprotoRequests_notRejectedByInspectionModeNetworkGate() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            assertFalse(ConnectionsManager.isInspectionNetworkGateActive(a));
            assertFalse(EveInspectionMode.isActive(a));
        }
    }

    @Test
    public void eveFirebaseBackendAndCredentialInjection_remainIntact() {
        assertEquals(BuildConfig.TELEGRAM_APP_ID, BuildVars.APP_ID);
        assertEquals(BuildConfig.HAS_CUSTOM_TELEGRAM_API_CREDENTIALS, BuildVars.HAS_CUSTOM_TELEGRAM_API_CREDENTIALS);
        assertTrue(BuildVars.APP_ID != 4);

        assertEquals(EveAuthCoordinator.NavDestination.EVE_LOGIN,
                EveAuthCoordinator.resolveStartupDestination(false));
        assertEquals(EveAuthCoordinator.NavDestination.EVE_HOME,
                EveAuthCoordinator.resolvePostAuthDestination(true, EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED));
        assertTrue(EveAuthValidator.validateEmail("student@eve.app").valid);

        for (String obsoleteClass : new String[] {
                "org.telegram.ui.eve.auth.EveSignInFragment",
                "org.telegram.ui.eve.auth.EveTelegramChatOnboardingFragment"
        }) {
            boolean exists = false;
            try {
                Class.forName(obsoleteClass);
                exists = true;
            } catch (ClassNotFoundException expected) {
                exists = false;
            }
            assertFalse("Obsolete class should remain deleted: " + obsoleteClass, exists);
        }

        EveUserProfile profile = new EveUserProfile(
                "uid_t0", "EV-11AA22", "Student", "student@eve.app", "", "password",
                true, EveUserProfile.STATUS_ACTIVE, false, "", "General", "",
                1L, 1L, 1L, true);
        assertEquals("EV-11AA22", profile.eveId);
    }

    private void loadCountriesFromAssets(
            ArrayList<CountrySelectActivity.Country> countries,
            HashMap<String, String> languageMap) throws Exception {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(appContext.getAssets().open("countries.txt")))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] args = line.split(";");
                CountrySelectActivity.Country country = new CountrySelectActivity.Country();
                country.code = args[0];
                country.shortname = args[1];
                country.name = args[2];
                countries.add(country);
                languageMap.put(args[1], args[2]);
            }
        }
    }

    @Test
    public void defaultCountryFallback_deterministicallySelectsIndia91AndPreservesOnRefresh() throws Exception {
        ArrayList<CountrySelectActivity.Country> countries = new ArrayList<>();
        HashMap<String, String> languageMap = new HashMap<>();
        loadCountriesFromAssets(countries, languageMap);

        assertEquals("IN", LoginActivity.resolveInitialCountryIso());

        CountrySelectActivity.Country india = LoginActivity.findCountryByIso(countries, languageMap, LoginActivity.resolveInitialCountryIso());
        assertNotNull(india);
        assertEquals("91", india.code);
        assertEquals("IN", india.shortname);
        assertEquals("India", india.name);

        // Localized country name must still resolve by ISO shortname/defaultName.
        india.defaultName = india.name;
        india.name = "\u092d\u093e\u0930\u0924";
        CountrySelectActivity.Country localizedIndia = LoginActivity.findCountryByIso(countries, languageMap, "IN");
        assertNotNull(localizedIndia);
        assertEquals("91", localizedIndia.code);

        // Async country list reload must preserve India (+91) without reverting or clearing.
        CountrySelectActivity.Country refreshedIndia = LoginActivity.resolvePostRefreshCountry(countries, india, "91");
        assertNotNull(refreshedIndia);
        assertEquals("IN", refreshedIndia.shortname);
        assertEquals("91", refreshedIndia.code);

        // Failed/empty async reload must return null so existing India default remains untouched.
        assertNull(LoginActivity.resolvePostRefreshCountry(new ArrayList<>(), india, "91"));
    }

    @Test
    public void manualCountrySwitching_overridesIndiaDefaultAndSurvivesRefresh() throws Exception {
        ArrayList<CountrySelectActivity.Country> countries = new ArrayList<>();
        HashMap<String, String> languageMap = new HashMap<>();
        loadCountriesFromAssets(countries, languageMap);

        CountrySelectActivity.Country uk = LoginActivity.findCountryByIso(countries, languageMap, "GB");
        assertNotNull(uk);
        assertEquals("44", uk.code);
        assertEquals("GB", uk.shortname);

        CountrySelectActivity.Country preservedUk = LoginActivity.resolvePostRefreshCountry(countries, uk, "44");
        assertNotNull(preservedUk);
        assertEquals("GB", preservedUk.shortname);
        assertEquals("44", preservedUk.code);

        // If user edited codeField manually to another code, async refresh must not force-overwrite it.
        assertNull(LoginActivity.resolvePostRefreshCountry(countries, uk, "1"));
    }

    @Test
    public void telegramApiCredentialGuard_rejectsUnconfiguredCredentialsAndAcceptsValidOnes() {
        int originalAppId = BuildVars.APP_ID;
        String originalAppHash = BuildVars.APP_HASH;
        try {
            BuildVars.APP_ID = 0;
            BuildVars.APP_HASH = "";
            assertFalse(LoginActivity.hasConfiguredTelegramApiCredentials());

            BuildVars.APP_ID = 123456;
            BuildVars.APP_HASH = "";
            assertFalse(LoginActivity.hasConfiguredTelegramApiCredentials());

            BuildVars.APP_ID = 123456;
            BuildVars.APP_HASH = "configured_test_hash_value";
            assertTrue(LoginActivity.hasConfiguredTelegramApiCredentials());
        } finally {
            BuildVars.APP_ID = originalAppId;
            BuildVars.APP_HASH = originalAppHash;
        }
    }
}
