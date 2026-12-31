package org.telegram.ui.eve.auth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.ui.eve.storage.EveStorage;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.AuthTokensHelper;
import org.telegram.messenger.CallReceiver;
import org.telegram.messenger.MediaDataController;
import org.telegram.tgnet.TLRPC;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.TextView;

import androidx.test.core.app.ApplicationProvider;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Automated JVM unit test suite for Mission 08 & Mission 09 (EVE Firebase Auth,
 * Credential Manager Google Sign-In 3-stage fallback, Cloudflare Worker/D1 Cloud Sync,
 * Offline Retry, Navigation Policy, and Telegram Auth Removal).
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, application = Application.class)
public class EveAuthSuiteTest {

    // -------------------------------------------------------------------------
    // 1. EMAIL / PASSWORD TESTS
    // -------------------------------------------------------------------------

    @Test
    public void emailPassword_existingLoginAndNewRegistrationValidation() {
        // Existing account login
        assertTrue(EveAuthValidator.validateLoginInput("student@eve.app", "MyPass123").valid);
        assertFalse(EveAuthValidator.validateLoginInput("", "MyPass123").valid);
        assertFalse(EveAuthValidator.validateLoginInput("student@eve.app", "").valid);

        // New account registration
        assertTrue(EveAuthValidator.validateRegistrationInput(
                "Aarav Sharma", "aarav@example.com", "SecurePass1", "SecurePass1").valid);
        assertFalse(EveAuthValidator.validateRegistrationInput(
                "A", "aarav@example.com", "SecurePass1", "SecurePass1").valid);
        assertFalse(EveAuthValidator.validateRegistrationInput(
                "Aarav Sharma", "aarav@example.com", "Pass1", "Pass1").valid);
        assertFalse(EveAuthValidator.validateRegistrationInput(
                "Aarav Sharma", "aarav@example.com", "PasswordOnly", "PasswordOnly").valid);
        EveAuthValidator.ValidationResult mismatch = EveAuthValidator.validateRegistrationInput(
                "Aarav Sharma", "aarav@example.com", "SecurePass1", "SecurePass2");
        assertFalse(mismatch.valid);
        assertEquals("Passwords do not match.", mismatch.errorMessage);
    }

    @Test
    public void emailPassword_wrongPasswordResetAndSessionRestoration() {
        // Wrong password error mapping
        assertTrue(EveAuthValidator.mapAuthErrorMessage("ERROR_WRONG_PASSWORD", null).contains("Invalid email or password"));
        assertTrue(EveAuthValidator.mapAuthErrorMessage("ERROR_INVALID_CREDENTIAL", null).contains("Invalid email or password"));
        assertTrue(EveAuthValidator.mapAuthErrorMessage("ERROR_EMAIL_ALREADY_IN_USE", null).contains("already exists"));

        // Password reset email validation
        assertTrue(EveAuthValidator.validateEmail("  eve.user+prep@domain.co.in  ").valid);
        assertFalse(EveAuthValidator.validateEmail("invalid-email").valid);
        assertFalse(EveAuthValidator.validateEmail("a..b@example.com").valid);

        // Session restoration & logout JSON round-trip
        EveUserProfile initial = new EveUserProfile(
                "uid_email_1", "", "Priya Verma", "PRIYA@Example.com",
                "", "password", true, EveUserProfile.STATUS_ACTIVE, false,
                "", "General", "", 1700000000000L, 1700000000000L, 1700000000000L, false
        );
        EveUserProfile synced = initial.withBackendSync(
                "EV-9K2M4P", "Priya Verma", "ev_9k2m4p", "UPSC", "Aspirant", false, 1700000050000L
        );
        EveUserProfile restored = EveUserProfile.fromJson(synced.toJson().toString());
        assertNotNull(restored);
        assertEquals("uid_email_1", restored.uid);
        assertEquals("EV-9K2M4P", restored.eveId);
        assertTrue(restored.syncedWithBackend);

        // Logout clears serialized profile
        assertNull(EveUserProfile.fromJson(""));
        assertNull(EveUserProfile.fromJson(null));
    }

    // -------------------------------------------------------------------------
    // 2. GOOGLE SIGN-IN & CREDENTIAL MANAGER FALLBACK TESTS
    // -------------------------------------------------------------------------

    @Test
    public void googleSignIn_threeStageCredentialManagerFallbackSequence() {
        // Stage 1: Authorized accounts only -> fallback to Stage 2: All device accounts (filter=false)
        EveAuthCoordinator.GoogleSignInStage s1 = EveAuthCoordinator.nextGoogleFallbackStage(null);
        assertEquals(EveAuthCoordinator.GoogleSignInStage.AUTHORIZED_ACCOUNTS_ONLY, s1);

        EveAuthCoordinator.GoogleSignInStage s2 = EveAuthCoordinator.nextGoogleFallbackStage(s1);
        assertEquals(EveAuthCoordinator.GoogleSignInStage.ALL_DEVICE_ACCOUNTS_ONE_TAP, s2);

        // Stage 2 -> fallback to Stage 3: Explicit Sign in with Google picker
        EveAuthCoordinator.GoogleSignInStage s3 = EveAuthCoordinator.nextGoogleFallbackStage(s2);
        assertEquals(EveAuthCoordinator.GoogleSignInStage.EXPLICIT_SIGN_IN_WITH_GOOGLE_PICKER, s3);

        // Exhausted -> null
        assertNull(EveAuthCoordinator.nextGoogleFallbackStage(s3));
    }

    @Test
    public void googleSignIn_webClientIdValidationLinkingAndErrors() {
        assertTrue(EveAuthValidator.isValidWebOAuthClientId(
                "124008784124-51pscp3r57pe5t88i59ph8ujj8frjuce.apps.googleusercontent.com"));
        assertFalse(EveAuthValidator.isValidWebOAuthClientId(""));
        assertFalse(EveAuthValidator.isValidWebOAuthClientId("com.eve.app"));

        // No credential guidance
        String noCredMsg = EveAuthValidator.mapAuthErrorMessage("ERROR_NO_GOOGLE_CREDENTIAL", null);
        assertTrue(noCredMsg.contains("Android Settings"));
        assertTrue(noCredMsg.contains("SHA-1"));

        // Account linking guidance (no duplicate user / no overwrite)
        String linkMsg = EveAuthValidator.mapAuthErrorMessage("ERROR_ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL", null);
        assertTrue(linkMsg.contains("link Google securely"));

        // SHA-1 / OAuth config mismatch mapping
        String devErr = EveAuthValidator.mapAuthErrorMessage(null, "16: DEVELOPER_ERROR 28436");
        assertTrue(devErr.contains("SHA-1"));

        // Cancellation & disabled account
        assertTrue(EveAuthValidator.mapAuthErrorMessage("ERROR_CREDENTIAL_CANCELLED", null).contains("cancelled"));
        assertTrue(EveAuthValidator.mapAuthErrorMessage("ERROR_USER_DISABLED", null).contains("disabled"));
    }

    // -------------------------------------------------------------------------
    // 3. CLOUD SYNC (CLOUDFLARE WORKER + D1) CONTRACT TESTS
    // -------------------------------------------------------------------------

    @Test
    public void cloudSync_validTokenIdempotentD1UpsertAndProfileUpdate() {
        Map<String, String> d1Users = new HashMap<>();
        AtomicReference<String> capturedToken = new AtomicReference<>();

        EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) -> {
            capturedToken.set(token);
            if ("POST".equals(method) && url.endsWith("/api/users/sync")) {
                String name;
                try {
                    name = new JSONObject(body).getString("displayName");
                } catch (JSONException je) {
                    throw new IOException(je);
                }
                d1Users.putIfAbsent("uid_1", "EV-4R7T2N");
                d1Users.put("uid_1_name", name);
                return new EveBackendClient.HttpResponse(200,
                        "{\"success\":true,\"data\":{\"eveId\":\"" + d1Users.get("uid_1") + "\"}}");
            }
            if ("GET".equals(method) && url.endsWith("/api/users/profile")) {
                return new EveBackendClient.HttpResponse(200,
                        "{\"success\":true,\"data\":{\"id\":\"uid_1\",\"eveId\":\"EV-4R7T2N\",\"email\":\"student@eve.app\",\"displayName\":\""
                                + d1Users.get("uid_1_name") + "\",\"dob\":null,\"category\":\"SSC\",\"username\":\"ev_4r7t2n\",\"bio\":\"\",\"isOnline\":true}}");
            }
            if ("GET".equals(method) && url.endsWith("/api/auth/me")) {
                return new EveBackendClient.HttpResponse(200,
                        "{\"success\":true,\"data\":{\"uid\":\"uid_1\",\"email\":\"student@eve.app\",\"displayName\":\"Rohan\",\"emailVerified\":true,\"isAdmin\":false}}");
            }
            return new EveBackendClient.HttpResponse(404, "{\"success\":false,\"error\":\"Not found\"}");
        });

        EveUserProfile base = new EveUserProfile(
                "uid_1", "", "Rohan", "student@eve.app", "", "password", true,
                EveUserProfile.STATUS_ACTIVE, false, "", "General", "", 1L, 1L, 1L, false);

        // First sync: creates D1 row and returns server-confirmed EVE ID
        EveAuthCoordinator.SyncOutcome first = EveAuthCoordinator.executeCloudSync(client, base, "fresh.firebase.jwt");
        assertEquals(EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED, first.state);
        assertEquals(200, first.httpStatus);
        assertEquals("EV-4R7T2N", first.profile.eveId);
        assertTrue(first.profile.syncedWithBackend);
        assertEquals("fresh.firebase.jwt", capturedToken.get());

        // Second sync with updated displayName: prevents duplicate user, preserves EVE ID
        EveUserProfile renamed = new EveUserProfile(
                "uid_1", "", "Rohan Kumar", "student@eve.app", "", "password", true,
                EveUserProfile.STATUS_ACTIVE, false, "", "General", "", 1L, 2L, 2L, false);
        EveAuthCoordinator.SyncOutcome second = EveAuthCoordinator.executeCloudSync(client, renamed, "fresh.firebase.jwt");
        assertEquals(EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED, second.state);
        assertEquals("EV-4R7T2N", second.profile.eveId);
        assertEquals("Rohan Kumar", second.profile.displayName);
    }

    @Test
    public void cloudSync_preservesConfirmedEveIdEvenIfEnrichmentFails() {
        EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) -> {
            if ("POST".equals(method) && url.endsWith("/api/users/sync")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{\"eveId\":\"EV-8Z3P1Q\"}}");
            }
            // Simulate transient 503 on enrichment endpoints
            return new EveBackendClient.HttpResponse(503, "{\"success\":false,\"error\":\"Temporary D1 timeout\"}");
        });

        EveUserProfile base = new EveUserProfile(
                "uid_2", "", "Meera", "meera@eve.app", "", "google.com", true,
                EveUserProfile.STATUS_ACTIVE, false, "", "General", "", 1L, 1L, 1L, false);

        EveAuthCoordinator.SyncOutcome outcome = EveAuthCoordinator.executeCloudSync(client, base, "valid.jwt");
        assertEquals(EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED, outcome.state);
        assertEquals("EV-8Z3P1Q", outcome.profile.eveId);
        assertTrue(outcome.profile.syncedWithBackend);
    }

    @Test
    public void cloudSync_handlesInvalidExpiredTokenD1ErrorDisabledAndOfflineRetry() {
        EveUserProfile base = new EveUserProfile(
                "uid_3", "", "Vikram", "vikram@eve.app", "", "password", true,
                EveUserProfile.STATUS_ACTIVE, false, "", "General", "", 1L, 1L, 1L, false);

        // 1. Missing/empty token -> AUTH_EXPIRED
        EveBackendClient dummy = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev",
                (m, u, t, b) -> new EveBackendClient.HttpResponse(401, "{\"success\":false,\"error\":\"Invalid or expired authentication.\",\"code\":\"AUTH_REQUIRED\"}"));
        EveAuthCoordinator.SyncOutcome missing = EveAuthCoordinator.executeCloudSync(dummy, base, "");
        assertEquals(EveAuthCoordinator.SyncState.AUTH_EXPIRED, missing.state);
        assertFalse(missing.profile.syncedWithBackend);

        // 2. Expired/invalid token -> 401 AUTH_EXPIRED
        EveAuthCoordinator.SyncOutcome expired = EveAuthCoordinator.executeCloudSync(dummy, base, "expired.jwt");
        assertEquals(EveAuthCoordinator.SyncState.AUTH_EXPIRED, expired.state);
        assertEquals(401, expired.httpStatus);
        assertTrue(expired.message.contains("HTTP 401"));

        // 3. Disabled account -> 403 ACCOUNT_DISABLED + shouldSignOut=true
        EveBackendClient disabledClient = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev",
                (m, u, t, b) -> new EveBackendClient.HttpResponse(403, "{\"success\":false,\"error\":\"This account is disabled. Contact an administrator.\"}"));
        EveAuthCoordinator.SyncOutcome disabled = EveAuthCoordinator.executeCloudSync(disabledClient, base, "valid.jwt");
        assertEquals(EveAuthCoordinator.SyncState.ACCOUNT_DISABLED, disabled.state);
        assertTrue(disabled.shouldSignOut);

        // 4. D1 / Worker 500 error -> OFFLINE_RETRY_REQUIRED with exact HTTP 500 diagnostic, never fake eveId
        EveBackendClient d1ErrClient = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev",
                (m, u, t, b) -> new EveBackendClient.HttpResponse(500, "{\"success\":false,\"error\":\"D1 write failed\",\"code\":\"INTERNAL_ERROR\"}"));
        EveAuthCoordinator.SyncOutcome d1Err = EveAuthCoordinator.executeCloudSync(d1ErrClient, base, "valid.jwt");
        assertEquals(EveAuthCoordinator.SyncState.OFFLINE_RETRY_REQUIRED, d1Err.state);
        assertTrue(d1Err.shouldQueueOfflineRetry);
        assertEquals("", d1Err.profile.eveId);
        assertFalse(d1Err.profile.syncedWithBackend);
        assertTrue(d1Err.message.contains("HTTP 500"));

        // 5. Offline -> queued retry -> succeeds when connectivity returns
        AtomicBoolean online = new AtomicBoolean(false);
        EveBackendClient flakyClient = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (m, u, t, b) -> {
            if (!online.get()) {
                throw new UnknownHostException("eve-backend.anyqueairdrop.workers.dev");
            }
            if (u.endsWith("/api/users/sync")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{\"eveId\":\"EV-RETRY1\"}}");
            }
            return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{\"eveId\":\"EV-RETRY1\",\"displayName\":\"Vikram\"}}");
        });

        EveAuthCoordinator.SyncOutcome offline = EveAuthCoordinator.executeCloudSync(flakyClient, base, "valid.jwt");
        assertEquals(EveAuthCoordinator.SyncState.OFFLINE_RETRY_REQUIRED, offline.state);
        assertTrue(offline.shouldQueueOfflineRetry);
        assertFalse(offline.profile.syncedWithBackend);

        // Connectivity returns -> retry succeeds
        online.set(true);
        EveAuthCoordinator.SyncOutcome retried = EveAuthCoordinator.executeCloudSync(flakyClient, offline.profile, "valid.jwt");
        assertEquals(EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED, retried.state);
        assertEquals("EV-RETRY1", retried.profile.eveId);
        assertTrue(retried.profile.syncedWithBackend);
        assertFalse(retried.shouldQueueOfflineRetry);
    }

    @Test
    public void cloudSync_timeoutErrorClassifiedSeparately() {
        EveBackendClient timeoutClient = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev",
                (m, u, t, b) -> { throw new SocketTimeoutException("Read timed out"); });
        try {
            timeoutClient.syncUserProfile("tok", "Test");
            fail("Expected timeout exception");
        } catch (EveBackendClient.BackendException e) {
            assertEquals(EveBackendClient.ErrorKind.NETWORK_TIMEOUT, e.kind);
            assertTrue(e.networkError);
            assertTrue(e.toSafeDiagnosticSummary().contains("SOCKET_TIMEOUT"));
        }
    }

    // -------------------------------------------------------------------------
    // 4. NAVIGATION POLICY TESTS
    // -------------------------------------------------------------------------

    @Test
    public void navigation_emailGoogleOfflineLogoutAndRestartRouting() {
        // Successful Email/Password or Google login with synced cloud -> EVE_HOME
        assertEquals(EveAuthCoordinator.NavDestination.EVE_HOME,
                EveAuthCoordinator.resolvePostAuthDestination(true, EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED));

        // Offline cloud sync does NOT create a dead end -> still reaches EVE_HOME
        assertEquals(EveAuthCoordinator.NavDestination.EVE_HOME,
                EveAuthCoordinator.resolvePostAuthDestination(true, EveAuthCoordinator.SyncState.OFFLINE_RETRY_REQUIRED));
        assertEquals(EveAuthCoordinator.NavDestination.EVE_HOME,
                EveAuthCoordinator.resolvePostAuthDestination(true, EveAuthCoordinator.SyncState.SYNCING));

        // Disabled account or expired auth -> EVE_LOGIN
        assertEquals(EveAuthCoordinator.NavDestination.EVE_LOGIN,
                EveAuthCoordinator.resolvePostAuthDestination(true, EveAuthCoordinator.SyncState.ACCOUNT_DISABLED));
        assertEquals(EveAuthCoordinator.NavDestination.EVE_LOGIN,
                EveAuthCoordinator.resolvePostAuthDestination(false, EveAuthCoordinator.SyncState.SIGNED_IN));

        // Restart restores valid session; logout returns to EVE_LOGIN
        assertEquals(EveAuthCoordinator.NavDestination.EVE_HOME,
                EveAuthCoordinator.resolveStartupDestination(true));
        assertEquals(EveAuthCoordinator.NavDestination.EVE_LOGIN,
                EveAuthCoordinator.resolveStartupDestination(false));
    }

    // -------------------------------------------------------------------------
    // 5. FIREBASE JWT CLAIMS CONTRACT & TELEGRAM REMOVAL TESTS
    // -------------------------------------------------------------------------

    @Test
    public void firebaseJwtContract_validatesAlgAudIssExpAndSub() throws Exception {
        long now = System.currentTimeMillis() / 1000L;
        assertTrue(verifyJwtClaimsContract(buildUnsignedJwt("RS256", "kid-1", "eve-mock-test", "https://securetoken.google.com/eve-mock-test", "uid_1", now + 3600), now));
        assertFalse(verifyJwtClaimsContract(buildUnsignedJwt("RS256", "kid-1", "eve-mock-test", "https://securetoken.google.com/eve-mock-test", "uid_1", now - 120), now));
        assertFalse(verifyJwtClaimsContract(buildUnsignedJwt("HS256", "kid-1", "eve-mock-test", "https://securetoken.google.com/eve-mock-test", "uid_1", now + 3600), now));
        assertFalse(verifyJwtClaimsContract(buildUnsignedJwt("RS256", "kid-1", "other-project", "https://securetoken.google.com/eve-mock-test", "uid_1", now + 3600), now));
        assertFalse(verifyJwtClaimsContract(buildUnsignedJwt("RS256", "kid-1", "eve-mock-test", "https://evil.example.com/eve-mock-test", "uid_1", now + 3600), now));
        assertFalse(verifyJwtClaimsContract("not-a-jwt", now));
    }

    private static String buildUnsignedJwt(String alg, String kid, String aud, String iss, String sub, long exp) throws Exception {
        JSONObject header = new JSONObject().put("alg", alg).put("kid", kid);
        JSONObject payload = new JSONObject().put("aud", aud).put("iss", iss).put("sub", sub).put("exp", exp);
        Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
        return enc.encodeToString(header.toString().getBytes(StandardCharsets.UTF_8)) + "."
                + enc.encodeToString(payload.toString().getBytes(StandardCharsets.UTF_8)) + ".sig";
    }

    private static boolean verifyJwtClaimsContract(String jwt, long nowSeconds) {
        try {
            String[] parts = jwt.split("\\.");
            if (parts.length != 3) return false;
            Base64.Decoder dec = Base64.getUrlDecoder();
            JSONObject header = new JSONObject(new String(dec.decode(parts[0]), StandardCharsets.UTF_8));
            JSONObject payload = new JSONObject(new String(dec.decode(parts[1]), StandardCharsets.UTF_8));
            if (!"RS256".equals(header.optString("alg"))) return false;
            if (header.optString("kid").isEmpty()) return false;
            if (payload.optLong("exp", 0) < nowSeconds - 60) return false;
            String aud = payload.optString("aud");
            if (!"eve-mock-test".equals(aud) && !"124008784124".equals(aud)) return false;
            String iss = payload.optString("iss");
            if (!"https://securetoken.google.com/eve-mock-test".equals(iss)
                    && !"https://securetoken.google.com/124008784124".equals(iss)) return false;
            return !payload.optString("sub").isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    public void officialTelegramLoginComponentsAndHelpersOperateInRuntime() throws Exception {
        ApplicationLoader.applicationContext = ApplicationProvider.getApplicationContext();

        Class.forName("org.telegram.ui.LoginActivity");
        Class.forName("org.telegram.ui.IntroActivity");
        Class.forName("org.telegram.messenger.SmsReceiver");
        Class.forName("org.telegram.messenger.FirebasePhoneNumberVerificationHelper");

        CallReceiver.clearLastCall();
        assertNull(CallReceiver.getLastReceivedCall());

        AuthTokensHelper.clearLogInTokens();
        assertNull(AuthTokensHelper.getSavedLogInTokens());
        assertNull(AuthTokensHelper.getSavedLogOutTokens());
    }

    @Test
    public void eveProfile_preservesDobPhoneAndCloudUpdateSerializationWithoutTelegramLogin() {
        EveUserProfile initial = new EveUserProfile(
                "uid_google_1", "EV-5T9X1B", "Ananya Rao", "ananya@eve.app",
                "", "google.com", true, EveUserProfile.STATUS_ACTIVE, false,
                "ananya_ssc", "SSC", "Preparing for CGL", "2002-05-14", "+919876543210",
                1700000000000L, 1700000000000L, 1700000000000L, true);
        EveUserProfile roundTrip = EveUserProfile.fromJson(initial.toJson().toString());
        assertNotNull(roundTrip);
        assertEquals("2002-05-14", roundTrip.dob);
        assertEquals("+919876543210", roundTrip.phone);
        assertEquals("EV-5T9X1B", roundTrip.eveId);
        assertFalse(org.telegram.messenger.UserConfig.getInstance(0).isClientActivated());
        assertFalse(org.telegram.ui.eve.auth.EveTelegramSessionManager.getInstance().isRealMtprotoSession(0));
        assertFalse(EveAuthManager.getInstance().isSignedInAccount());
        assertFalse(org.telegram.ui.eve.admin.EveAdminConfig.isAdminAvailable());

        // Obsolete dual-auth screens must remain deleted
        for (String deletedClass : new String[] {
                "org.telegram.ui.eve.auth.EveSignInFragment",
                "org.telegram.ui.eve.auth.EveTelegramChatOnboardingFragment"
        }) {
            boolean found = false;
            try {
                Class.forName(deletedClass);
                found = true;
            } catch (ClassNotFoundException expected) {
                found = false;
            }
            assertFalse("Deleted class must not exist: " + deletedClass, found);
        }
    }

    @Test
    public void anonymousStudentSession_failsClosedForAdminAndSyncsTelegramIdentity() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = context;
        ApplicationLoader.applicationHandler = new android.os.Handler(android.os.Looper.getMainLooper());

        // Even if isAdmin=true were somehow spoofed on an anonymous or unverified profile, Admin MUST fail closed.
        EveUserProfile spoofedAnon = new EveUserProfile(
                "anon_1", "EV-STU11", "Telegram Student", "", "", "anonymous",
                false, EveUserProfile.STATUS_UNVERIFIED, true, "tg_student", "General", "", 1L, 1L, 1L, true);
        assertFalse(org.telegram.ui.eve.admin.EveAdminConfig.isServerAdminProfile(spoofedAnon));
        assertFalse(org.telegram.ui.eve.admin.EveAdminConfig.isAdminPortalUnlockedForAccount(
                spoofedAnon, true, "anon_1"));
        assertFalse(org.telegram.ui.eve.admin.EveAdminConfig.isAdminAvailable());

        // Anonymous student session syncs Telegram identity seamlessly without Google email.
        EveBackendClient client = new EveBackendClient("https://example.workers.dev", (m, url, tok, body) -> {
            if (url.endsWith("/api/users/sync")) {
                return new EveBackendClient.HttpResponse(200,
                        "{\"success\":true,\"data\":{\"eveId\":\"EV-ANON1\",\"telegramUserId\":\"777001\",\"telegramUsername\":\"tg_stu\"}}");
            }
            if (url.endsWith("/api/users/profile")) {
                return new EveBackendClient.HttpResponse(200,
                        "{\"success\":true,\"data\":{\"id\":\"anon_1\",\"eveId\":\"EV-ANON1\",\"displayName\":\"Telegram Student\"}}");
            }
            if (url.endsWith("/api/auth/me")) {
                return new EveBackendClient.HttpResponse(200,
                        "{\"success\":true,\"data\":{\"uid\":\"anon_1\",\"email\":\"\",\"displayName\":\"Telegram Student\",\"isAdmin\":false,\"isOwner\":false}}");
            }
            return new EveBackendClient.HttpResponse(404, "{\"success\":false}");
        });

        EveUserProfile baseAnon = new EveUserProfile(
                "anon_1", "", "Telegram Student", "", "", "anonymous",
                false, EveUserProfile.STATUS_UNVERIFIED, false, "", "General", "", 1L, 1L, 1L, false);
        EveAuthCoordinator.SyncOutcome outcome = EveAuthCoordinator.executeCloudSync(
                client, baseAnon, "anon-jwt", "777001", "tg_stu", "+919999999999", "Telegram Student", "");
        assertEquals(EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED, outcome.state);
        assertNotNull(outcome.profile);
        assertEquals("EV-ANON1", outcome.profile.eveId);
        assertFalse(outcome.profile.isAdmin);
        assertFalse(org.telegram.ui.eve.admin.EveAdminConfig.isServerAdminProfile(outcome.profile));
    }

    @Test
    @Config(shadows = {
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowLocationController.class,
            EveSecureSessionStoreTest.ShadowMediaDataControllerNoPromo.class
    })
    public void hiddenAdminPortalUnlockAndLock_preservesActiveTelegramSession() {
        Context context = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = context;
        ApplicationLoader.applicationHandler = new android.os.Handler(android.os.Looper.getMainLooper());

        org.telegram.tgnet.TLRPC.TL_user tgUser = new org.telegram.tgnet.TLRPC.TL_user();
        tgUser.id = 888002L;
        tgUser.first_name = "Rohan";
        tgUser.last_name = "Admin";
        tgUser.username = "rohan_tg";
        org.telegram.messenger.UserConfig uc = org.telegram.messenger.UserConfig.getInstance(0);
        uc.setCurrentUser(tgUser);

        try {
            assertTrue(org.telegram.ui.eve.auth.EveTelegramSessionManager.getInstance().isRealMtprotoSession(0));

            EveUserProfile verifiedAdmin = new EveUserProfile(
                    "adm_uid", "EV-ADM02", "Rohan Admin", "owner@eve.app", "", "google.com",
                    true, EveUserProfile.STATUS_ACTIVE, true, true, "rohan_tg", "General", "", "", "",
                    1L, 1L, 1L, true);
            assertTrue(org.telegram.ui.eve.admin.EveAdminConfig.isServerAdminProfile(verifiedAdmin));
            org.telegram.ui.eve.admin.EveAdminConfig.markAdminPortalUnlocked(verifiedAdmin);
            assertTrue(org.telegram.ui.eve.admin.EveAdminConfig.isAdminPortalUnlockedForAccount(
                    verifiedAdmin, true, "owner@eve.app"));

            // Locking Admin Portal clears admin unlock state without disturbing Telegram MTProto session.
            org.telegram.ui.eve.admin.EveAdminConfig.clearAdminPortalUnlocked();
            assertFalse(org.telegram.ui.eve.admin.EveAdminConfig.isAdminPortalUnlocked());
            assertTrue(uc.isClientActivated());
            assertTrue(org.telegram.ui.eve.auth.EveTelegramSessionManager.getInstance().isRealMtprotoSession(0));
            assertEquals(888002L, uc.getClientUserId());
        } finally {
            org.telegram.ui.eve.admin.EveAdminConfig.clearAdminPortalUnlocked();
            uc.clearConfig();
        }
    }

    @Test
    public void appConfigResult_roundTripsMaintenanceVisualFields() throws Exception {
        JSONObject snakeJson = new JSONObject()
                .put("maintenance_mode", true)
                .put("maintenance_message", "Upgrading DB")
                .put("maintenance_eta", "9:00 PM IST")
                .put("maintenance_banner_type", "warning")
                .put("maintenance_avatar_url", "/api/maintenance/avatar?k=maintenance-avatars/pic.png")
                .put("maintenance_avatar_emoji", "tg_anim:5368324170671202286:ff5a8fbb,ff3e709c");

        EveBackendClient.AppConfigResult parsed = EveBackendClient.AppConfigResult.fromJson(snakeJson);
        assertTrue(parsed.maintenanceMode);
        assertEquals("Upgrading DB", parsed.maintenanceMessage);
        assertEquals("9:00 PM IST", parsed.maintenanceEta);
        assertEquals("warning", parsed.maintenanceBannerType);
        assertEquals("/api/maintenance/avatar?k=maintenance-avatars/pic.png", parsed.maintenanceAvatarUrl);
        assertEquals("tg_anim:5368324170671202286:ff5a8fbb,ff3e709c", parsed.maintenanceAvatarEmoji);

        EveBackendClient.AppConfigResult roundTrip = EveBackendClient.AppConfigResult.fromJson(parsed.toJson());
        assertEquals(parsed.maintenanceAvatarUrl, roundTrip.maintenanceAvatarUrl);
        assertEquals(parsed.maintenanceAvatarEmoji, roundTrip.maintenanceAvatarEmoji);
    }

    @Test
    @Config(shadows = {
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowLocationController.class,
            EveSecureSessionStoreTest.ShadowMediaDataControllerNoPromo.class
    })
    public void eveMaintenanceFragment_customVisualAndSwitchAccountRenderWithoutGradientDrawable() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = context;
        ApplicationLoader.applicationHandler = new android.os.Handler(android.os.Looper.getMainLooper());
        if (ApplicationLoader.applicationLoaderInstance == null) {
            ApplicationLoader.applicationLoaderInstance = new ApplicationLoader() {
                @Override
                protected String onGetApplicationId() {
                    return "com.eve.app";
                }
            };
        }

        EveMaintenanceFragment fragment = new EveMaintenanceFragment(
                "Scheduled upgrade in progress",
                "10:00 PM IST",
                "warning",
                "/api/maintenance/avatar?k=maintenance-avatars/custom.png",
                "tg_anim:5368324170671202286:ff5a8fbb,ff3e709c",
                null);
        assertTrue(fragment.onFragmentCreate());
        assertFalse(fragment.onBackPressed(true));
        assertFalse(fragment.isSwipeBackEnabled(null));

        View root = fragment.createView(context);
        assertNotNull(root);

        // Verify Check Again button is completely removed
        boolean hasCheckButtonField = false;
        for (java.lang.reflect.Field f : EveMaintenanceFragment.class.getDeclaredFields()) {
            if ("checkButton".equals(f.getName())) {
                hasCheckButtonField = true;
                break;
            }
        }
        assertFalse("checkButton field must be removed from EveMaintenanceFragment", hasCheckButtonField);
        assertFalse("No 'Check Again' view may appear on Maintenance screen", hasTextViewWithText(root, "Check Again"));

        // Verify Switch Account is hidden (View.GONE) on regular student devices
        java.lang.reflect.Field switchBtnField = EveMaintenanceFragment.class.getDeclaredField("switchAccountButton");
        switchBtnField.setAccessible(true);
        TextView switchBtn = (TextView) switchBtnField.get(fragment);
        assertNotNull(switchBtn);
        assertEquals("Switch Account", switchBtn.getText().toString());
        assertFalse(EveMaintenanceFragment.shouldShowSwitchAccountButton());
        assertEquals(View.GONE, switchBtn.getVisibility());

        // Verify Switch Account discovers an existing verified Admin profile strictly off-thread (never blocks UI thread)
        EveUserProfile cachedAdmin = new EveUserProfile(
                "adm-maint", "EV-ADM9", "Admin Maint", "admin@eve.app", "", "google.com",
                true, EveUserProfile.STATUS_ACTIVE, true, true, "admin9", "General", "", "", "",
                1L, 1L, 1L, true);
        EveAuthManager authManager = EveAuthManager.getInstance();
        authManager.resetDeviceAdminScanForTest();
        context.getSharedPreferences("eve_auth_session", Context.MODE_PRIVATE)
                .edit()
                .putString("account_profile_json_tg_999001", cachedAdmin.toJson().toString())
                .commit();
        java.util.concurrent.CountDownLatch scanEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseScan = new java.util.concurrent.CountDownLatch(1);
        authManager.setDeviceAdminScanHookForTest(() -> {
            scanEntered.countDown();
            try {
                assertTrue("Timed out waiting to release maintenance admin scan",
                        releaseScan.await(5, java.util.concurrent.TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        });
        try {
            assertFalse("Cold main-thread check must stay memory-only before background scan finishes",
                    EveMaintenanceFragment.shouldShowSwitchAccountButton());
            assertTrue("Background scan must enter hook", scanEntered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse("Repeated cold check while scan is in flight must remain memory-only",
                    EveMaintenanceFragment.shouldShowSwitchAccountButton());
            releaseScan.countDown();
            authManager.drainIoExecutorForTest();
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            assertEquals("Background scan must run exactly once", 1, authManager.getDeviceAdminScanCountForTest());
            assertTrue(EveMaintenanceFragment.shouldShowSwitchAccountButton());
            assertEquals("DeviceAdminStateListener must reveal Switch Account automatically after background scan",
                    View.VISIBLE, switchBtn.getVisibility());
            fragment.onResume();
            assertEquals(View.VISIBLE, switchBtn.getVisibility());
            java.lang.reflect.Field pollScheduledField = EveMaintenanceFragment.class.getDeclaredField("pollScheduled");
            pollScheduledField.setAccessible(true);
            assertTrue("onResume must schedule real-time maintenance polling", pollScheduledField.getBoolean(fragment));
            fragment.onPause();
            assertFalse("onPause must cancel real-time maintenance polling", pollScheduledField.getBoolean(fragment));
        } finally {
            releaseScan.countDown();
            context.getSharedPreferences("eve_auth_session", Context.MODE_PRIVATE)
                    .edit()
                    .remove("account_profile_json_tg_999001")
                    .commit();
            authManager.resetDeviceAdminScanForTest();
        }

        java.lang.reflect.Field visualContainerField = EveMaintenanceFragment.class.getDeclaredField("visualContainer");
        visualContainerField.setAccessible(true);
        View visualContainer = (View) visualContainerField.get(fragment);
        assertNotNull(visualContainer);
        assertTrue("Maintenance visual must attach tap listener for replay/premium effect", visualContainer.hasOnClickListeners());
        visualContainer.performClick();

        java.lang.reflect.Field overlayField = EveMaintenanceFragment.class.getDeclaredField("premiumEffectOverlay");
        overlayField.setAccessible(true);
        View effectOverlay = (View) overlayField.get(fragment);
        assertNotNull(effectOverlay);
        assertEquals(View.GONE, effectOverlay.getVisibility());

        // Verify premium sticker tap effect preloads immediately on document bind before any tap
        org.telegram.tgnet.TLRPC.TL_document stickerDoc = new org.telegram.tgnet.TLRPC.TL_document();
        stickerDoc.id = 778899L;
        stickerDoc.thumbs = new java.util.ArrayList<>();
        stickerDoc.video_thumbs = new java.util.ArrayList<>();
        org.telegram.tgnet.TLRPC.TL_videoSize effectVideo = new org.telegram.tgnet.TLRPC.TL_videoSize();
        effectVideo.type = "f";
        effectVideo.w = 512;
        effectVideo.h = 512;
        stickerDoc.video_thumbs.add(effectVideo);
        java.lang.reflect.Method preloadDocMethod = EveMaintenanceFragment.class.getDeclaredMethod(
                "preloadTapEffectForDocument", org.telegram.tgnet.TLRPC.Document.class);
        preloadDocMethod.setAccessible(true);
        preloadDocMethod.invoke(fragment, stickerDoc);
        java.lang.reflect.Field preloadedDocField = EveMaintenanceFragment.class.getDeclaredField("preloadedEffectDoc");
        preloadedDocField.setAccessible(true);
        java.lang.reflect.Field preloadedVideoField = EveMaintenanceFragment.class.getDeclaredField("preloadedEffectVideoSize");
        preloadedVideoField.setAccessible(true);
        assertEquals(stickerDoc, preloadedDocField.get(fragment));
        assertEquals(effectVideo, preloadedVideoField.get(fragment));

        fragment.onFragmentDestroy();

        // Live ETA countdown formatting + AnimatedTextView binding
        assertEquals("01:01:01", EveMaintenanceFragment.formatCountdown(3_661_000L));
        assertEquals("01:00:00", EveMaintenanceFragment.formatCountdown(3_600_000L));
        assertEquals("59:59", EveMaintenanceFragment.formatCountdown(3_599_000L));
        assertEquals("01:05", EveMaintenanceFragment.formatCountdown(65_000L));
        assertEquals("00:00", EveMaintenanceFragment.formatCountdown(0L));

        long now = 1_700_000_000_000L;
        org.json.JSONObject cfgJson = new org.json.JSONObject()
                .put("maintenanceMode", true)
                .put("maintenanceMessage", "Upgrading")
                .put("maintenanceEndAt", now + 45_000L)
                .put("serverTime", now)
                .put("officialTelegramSupportUsername", "@Any9ue");
        EveBackendClient.AppConfigResult parsedCfg = EveBackendClient.AppConfigResult.fromJson(cfgJson);
        assertEquals(now, parsedCfg.serverTime);
        assertEquals(now + 45_000L, parsedCfg.maintenanceEndAt);
        assertEquals("@Any9ue", parsedCfg.officialTelegramSupportUsername);

        EveMaintenanceFragment timedFragment = new EveMaintenanceFragment(
                parsedCfg.maintenanceMessage, "", "info", "", "",
                parsedCfg.maintenanceEndAt, parsedCfg.serverTime, null);
        assertTrue(timedFragment.onFragmentCreate());
        View timedRoot = timedFragment.createView(context);
        assertNotNull(timedRoot);
        java.lang.reflect.Field countdownField = EveMaintenanceFragment.class.getDeclaredField("etaCountdownView");
        countdownField.setAccessible(true);
        org.telegram.ui.Components.AnimatedTextView countdownView =
                (org.telegram.ui.Components.AnimatedTextView) countdownField.get(timedFragment);
        assertNotNull(countdownView);
        assertEquals("00:45", countdownView.getText().toString());
        timedFragment.onFragmentDestroy();

        // Workstream 3: 5 timer styles + digital units + split columns + normalization
        assertEquals("minimal_bold", EveBackendClient.normalizeMaintenanceTimerStyle(null));
        assertEquals("minimal_bold", EveBackendClient.normalizeMaintenanceTimerStyle("unknown"));
        assertEquals("01h  23m  32s", EveMaintenanceFragment.formatDigitalUnits(5012_000L));
        assertEquals("23m  32s", EveMaintenanceFragment.formatDigitalUnits(1412_000L));
        assertEquals("00m  00s", EveMaintenanceFragment.formatDigitalUnits(0L));
        long[] split = EveMaintenanceFragment.splitCountdownParts(5012_000L);
        assertEquals(1L, split[0]);
        assertEquals(23L, split[1]);
        assertEquals(32L, split[2]);

        for (String style : new String[] { "minimal_bold", "digital_units", "split_columns", "compact_inline", "soft_pill" }) {
            JSONObject styleJson = new JSONObject()
                    .put("maintenanceMode", true)
                    .put("maintenanceEndAt", now + 5012_000L)
                    .put("serverTime", now)
                    .put("maintenance_timer_style", style);
            EveBackendClient.AppConfigResult styleCfg = EveBackendClient.AppConfigResult.fromJson(styleJson);
            assertEquals(style, styleCfg.maintenanceTimerStyle);
            assertEquals(style, EveBackendClient.AppConfigResult.fromJson(styleCfg.toJson()).maintenanceTimerStyle);

            EveMaintenanceFragment styledFrag = new EveMaintenanceFragment(
                    "Upgrading", "", "info", "", "",
                    styleCfg.maintenanceEndAt, styleCfg.serverTime, styleCfg.maintenanceTimerStyle, null);
            assertNotNull(styledFrag.createView(context));
            styledFrag.onFragmentDestroy();
        }
    }

    @Test
    @Config(shadows = {
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowLocationController.class
    })
    public void updateEveProfileFields_withNullCallback_doesNotThrowNpe() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = context;
        ApplicationLoader.applicationHandler = new android.os.Handler(android.os.Looper.getMainLooper());

        JSONObject updates = new JSONObject()
                .put("displayName", "Aarav Sharma")
                .put("bio", "Preparing for SSC CGL")
                .put("dob", "2002-05-14");
        EveAuthManager.getInstance().updateEveProfileFields(updates, null);
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
    }

    @org.robolectric.annotation.Implements(MediaDataController.class)
    public static class ShadowMediaDataController {
        @org.robolectric.annotation.Implementation
        public static MediaDataController getInstance(int num) {
            return null;
        }
    }

    @Test
    @Config(shadows = {
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowLocationController.class,
            ShadowMediaDataController.class
    })
    public void vectorAvatarThumbDrawable_unresolvableStickerFiresOnLoadFailedAndShowsFallback() {
        Context context = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = context;
        ApplicationLoader.applicationHandler = new android.os.Handler(android.os.Looper.getMainLooper());
        if (ApplicationLoader.applicationLoaderInstance == null) {
            ApplicationLoader.applicationLoaderInstance = new ApplicationLoader() {
                @Override
                protected String onGetApplicationId() {
                    return "com.eve.app";
                }
            };
        }

        TLRPC.TL_videoSizeStickerMarkup emptySetMarkup = new TLRPC.TL_videoSizeStickerMarkup();
        emptySetMarkup.sticker_id = 987654321L;
        emptySetMarkup.stickerset = new TLRPC.TL_inputStickerSetEmpty();

        org.telegram.ui.Components.VectorAvatarThumbDrawable drawable =
                new org.telegram.ui.Components.VectorAvatarThumbDrawable(
                        emptySetMarkup, true, org.telegram.ui.Components.VectorAvatarThumbDrawable.TYPE_PROFILE);
        AtomicBoolean loadFailed = new AtomicBoolean(false);
        drawable.setOnLoadFailed(() -> loadFailed.set(true));

        org.telegram.ui.Components.AvatarDrawable fallback = new org.telegram.ui.Components.AvatarDrawable();
        fallback.setInfo(101L, "Announcements", "");
        drawable.setFallbackVisual(fallback, null);

        assertFalse(drawable.hasRenderedVisualFrame());
        assertNull(drawable.getResolvedStickerDocument());
        assertFalse("Empty background_colors must not fall back to solid black",
                drawable.gradientTools.paint.getColor() == android.graphics.Color.BLACK
                        && drawable.gradientTools.paint.getShader() == null);

        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertTrue("Sticker with unresolvable set must fire onLoadFailed instead of hanging", loadFailed.get());
    }

    @Test
    @Config(shadows = {
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest.ShadowLocationController.class,
            EveSecureSessionStoreTest.ShadowMediaDataControllerNoPromo.class
    })
    public void workerStudentSession_authenticatesUpdatesProfileAndPreservesAccountAndPublicCaches() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = context;
        ApplicationLoader.applicationHandler = new android.os.Handler(android.os.Looper.getMainLooper());

        int prevSelected = org.telegram.messenger.UserConfig.selectedAccount;
        org.telegram.messenger.UserConfig uc0 = org.telegram.messenger.UserConfig.getInstance(0);
        org.telegram.messenger.UserConfig uc1 = org.telegram.messenger.UserConfig.getInstance(1);
        EveAuthManager auth = EveAuthManager.getInstance();
        java.lang.reflect.Field backendField = EveAuthManager.class.getDeclaredField("backendClient");
        backendField.setAccessible(true);
        EveBackendClient originalClient = (EveBackendClient) backendField.get(auth);

        try {
            auth.setTelegramProofProviderForTest((acct, expectedTgId) ->
                    "auth_date=1700000000&user=%7B%22id%22%3A" + expectedTgId + "%7D&hash=test_hmac");
            auth.resetAuthCooldownForTest("tg_900101");
            auth.resetAuthCooldownForTest("tg_900202");
            org.telegram.tgnet.TLRPC.TL_user adminTgUser = new org.telegram.tgnet.TLRPC.TL_user();
            adminTgUser.id = 900101L;
            adminTgUser.first_name = "Admin";
            adminTgUser.last_name = "One";
            adminTgUser.username = "admin_one";
            uc0.setCurrentUser(adminTgUser);

            org.telegram.tgnet.TLRPC.TL_user studentTgUser = new org.telegram.tgnet.TLRPC.TL_user();
            studentTgUser.id = 900202L;
            studentTgUser.first_name = "Priya";
            studentTgUser.last_name = "Student";
            studentTgUser.username = "priya_stu";
            uc1.setCurrentUser(studentTgUser);

            EveBackendClient mockBackend = new EveBackendClient("https://example.workers.dev", (m, url, tok, body) -> {
                if (url.endsWith("/api/auth/telegram-student-session")) {
                    String tgId;
                    try {
                        JSONObject req = new JSONObject(body);
                        String proof = req.optString("telegramInitData", "");
                        assertFalse("telegramInitData must be sent", proof.trim().isEmpty());
                        tgId = req.getString("telegramUserId");
                    } catch (JSONException je) {
                        throw new IOException(je);
                    }
                    return new EveBackendClient.HttpResponse(200,
                            "{\"success\":true,\"data\":{\"token\":\"hdr." + tgId + ".sig\",\"uid\":\"tg:" + tgId
                                    + "\",\"telegramUserId\":\"" + tgId + "\",\"displayName\":\"Priya Student\",\"expiresAt\":"
                                    + (System.currentTimeMillis() + 3600_000L) + ",\"expiresInSeconds\":3600}}");
                }
                if (url.endsWith("/api/users/sync")) {
                    return new EveBackendClient.HttpResponse(200,
                            "{\"success\":true,\"data\":{\"eveId\":\"EV-STU202\",\"telegramUserId\":\"900202\",\"telegramUsername\":\"priya_stu\",\"displayName\":\"Priya Student\"}}");
                }
                if (url.endsWith("/api/users/profile") && "GET".equals(m)) {
                    return new EveBackendClient.HttpResponse(200,
                            "{\"success\":true,\"data\":{\"id\":\"tg:900202\",\"eveId\":\"EV-STU202\",\"displayName\":\"Priya Student\",\"bio\":\"\",\"category\":\"General\"}}");
                }
                if (url.endsWith("/api/users/profile") && "PUT".equals(m)) {
                    assertNotNull("Student Bearer token required", tok);
                    assertTrue(tok.contains("900202"));
                    return new EveBackendClient.HttpResponse(200, "{\"success\":true}");
                }
                if (url.endsWith("/api/auth/me")) {
                    return new EveBackendClient.HttpResponse(200,
                            "{\"success\":true,\"data\":{\"uid\":\"tg:900202\",\"email\":\"\",\"displayName\":\"Priya Student\",\"emailVerified\":false,\"isAdmin\":false,\"isOwner\":false}}");
                }
                return new EveBackendClient.HttpResponse(404, "{\"success\":false}");
            });
            auth.setBackendClientForTest(mockBackend);

            // Seed public caches (Announcements avatar & home banners) and Admin Account 0 portal unlock
            EveStorage studentStorage = EveStorage.getInstance(1);
            studentStorage.saveKvCache(EveStorage.KV_APP_CONFIG,
                    "{\"announcementChannelName\":\"Official Announcements\",\"announcementChannelAvatarUrl\":\"/api/announcement-channel/avatar?k=abc\"}",
                    false);
            studentStorage.saveBanners(new JSONArray().put(new JSONObject()
                    .put("id", "b1")
                    .put("imageUrl", "https://eve.app/b1.png")));

            EveTelegramSessionManager.getInstance().bindEmailToAccountIfReal(0, "owner@eve.app");
            EveUserProfile adminProfile = new EveUserProfile(
                    "adm_uid", "EV-ADM01", "Admin One", "owner@eve.app", "", "google.com",
                    true, EveUserProfile.STATUS_ACTIVE, true, true, "admin_one", "General", "", "", "",
                    1L, 1L, 1L, true);
            org.telegram.ui.eve.admin.EveAdminConfig.markAdminPortalUnlocked(adminProfile);

            // Switch to Student Account 1 without signing out Firebase or wiping Admin portal / public cache
            org.telegram.messenger.UserConfig.selectedAccount = 1;
            auth.onActiveTelegramAccountChanged(1);

            java.util.concurrent.CountDownLatch sessionLatch = new java.util.concurrent.CountDownLatch(1);
            AtomicReference<EveUserProfile> syncedProfile = new AtomicReference<>();
            AtomicReference<String> sessionErr = new AtomicReference<>();
            auth.ensureStudentSessionSilently(1, new EveAuthManager.AuthCallback() {
                @Override
                public void onSuccess(EveUserProfile profile, EveAuthCoordinator.SyncOutcome syncOutcome) {
                    syncedProfile.set(profile);
                    sessionLatch.countDown();
                }

                @Override
                public void onError(String message, boolean accountDisabled) {
                    sessionErr.set(message);
                    sessionLatch.countDown();
                }
            });
            long deadline = System.currentTimeMillis() + 5000L;
            while (sessionLatch.getCount() > 0 && System.currentTimeMillis() < deadline) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
                Thread.sleep(10L);
            }
            assertEquals(0L, sessionLatch.getCount());
            assertNull("Unexpected student session error: " + sessionErr.get(), sessionErr.get());
            assertNotNull(syncedProfile.get());
            assertEquals("tg:900202", syncedProfile.get().uid);
            assertEquals("EV-STU202", syncedProfile.get().eveId);
            assertFalse(org.telegram.ui.eve.admin.EveAdminConfig.isAdminAvailable());
            assertFalse(org.telegram.ui.eve.admin.EveAdminConfig.isAdminPortalUnlocked());
            assertTrue(auth.isSignedInAccount());

            // Saving Student bio/category succeeds via Worker student JWT (no "Authentication failed. Please try again.")
            java.util.concurrent.CountDownLatch updateLatch = new java.util.concurrent.CountDownLatch(1);
            AtomicReference<String> updateOk = new AtomicReference<>();
            AtomicReference<String> updateErr = new AtomicReference<>();
            auth.updateEveProfileFields(new JSONObject().put("bio", "Target CGL").put("category", "SSC"),
                    new EveAuthManager.SimpleCallback() {
                        @Override
                        public void onSuccess(String message) {
                            updateOk.set(message);
                            updateLatch.countDown();
                        }

                        @Override
                        public void onError(String message) {
                            updateErr.set(message);
                            updateLatch.countDown();
                        }
                    });
            long updateDeadline = System.currentTimeMillis() + 5000L;
            while (updateLatch.getCount() > 0 && System.currentTimeMillis() < updateDeadline) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
                Thread.sleep(10L);
            }
            assertEquals(0L, updateLatch.getCount());
            assertNull("Unexpected bio save error: " + updateErr.get(), updateErr.get());
            assertNotNull(updateOk.get());

            // Verify shared public caches survived switching to Student Account 1 & user-scoped cache clear
            EveStorage.getInstance(1).clearUserData();
            assertTrue(EveStorage.getInstance(1).loadKvCache(EveStorage.KV_APP_CONFIG).contains("Official Announcements"));
            assertTrue(EveStorage.getInstance(1).loadBannersJson().toString().contains("b1"));

            // Verify Admin Account 0's portal unlock and email binding remained intact after switching to B & back to A
            org.telegram.messenger.UserConfig.selectedAccount = 0;
            auth.onActiveTelegramAccountChanged(0);
            SharedPreferences adminPrefs = context.getSharedPreferences("eve_debug_admin_config", Context.MODE_PRIVATE);
            assertTrue("Account 0 Admin portal unlock must persist across student account switch",
                    org.telegram.ui.eve.admin.EveAdminConfig.isAdminPortalUnlockedForAccount(
                            adminProfile,
                            adminPrefs.getBoolean("eve_admin_portal_unlocked", false),
                            adminPrefs.getString("eve_admin_portal_unlocked_account", "")));
            assertEquals("owner@eve.app", EveTelegramSessionManager.getInstance().getBoundEmailForAccount(0));
        } finally {
            org.telegram.messenger.UserConfig.selectedAccount = prevSelected;
            auth.setBackendClientForTest(originalClient);
            auth.setTelegramProofProviderForTest(null);
            auth.resetAuthCooldownForTest("tg_900101");
            auth.resetAuthCooldownForTest("tg_900202");
            org.telegram.ui.eve.admin.EveAdminConfig.clearAdminPortalUnlocked();
            EveTelegramSessionManager.getInstance().clearTelegramSessionState(0);
            EveTelegramSessionManager.getInstance().clearTelegramSessionState(1);
            uc0.clearConfig();
            uc1.clearConfig();
        }
    }

    @Test
    public void studentMainMiniApp_buildsOfficialMainWebViewRequestAndValidatesProofStrictly() throws Exception {
        TLRPC.TL_inputUser inputBot = new TLRPC.TL_inputUser();
        inputBot.user_id = 123456789L;
        inputBot.access_hash = 987654321L;

        TLRPC.TL_messages_requestMainWebView req = EveAuthManager.buildMainWebViewRequest(inputBot);
        assertEquals(0, req.flags);
        assertFalse(req.compact);
        assertFalse(req.fullscreen);
        assertTrue(req.peer instanceof TLRPC.TL_inputPeerEmpty);
        assertEquals(inputBot, req.bot);
        assertEquals("android", req.platform);

        String validHash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String validInitData = "auth_date=1700000000&user=%7B%22id%22%3A900202%2C%22first_name%22%3A%22Priya%22%7D&hash=" + validHash;
        String fragmentUrl = "https://eve-backend.anyqueairdrop.workers.dev/student-auth#tgWebAppData="
                + java.net.URLEncoder.encode(validInitData, "UTF-8")
                + "&tgWebAppVersion=8.0";

        String extracted = EveAuthManager.extractTgWebAppDataFromUrl(fragmentUrl);
        assertEquals(validInitData, extracted);
        assertEquals("", EveAuthManager.validateTelegramInitDataProof(extracted, "900202"));

        // Reject query-string-only transport and duplicate tgWebAppData keys
        String queryOnlyUrl = "https://eve-backend.anyqueairdrop.workers.dev/student-auth?tgWebAppData="
                + java.net.URLEncoder.encode(validInitData, "UTF-8");
        assertEquals("", EveAuthManager.extractTgWebAppDataFromUrl(queryOnlyUrl));
        String duplicateKeyUrl = "https://eve-backend.anyqueairdrop.workers.dev/student-auth#tgWebAppData="
                + java.net.URLEncoder.encode(validInitData, "UTF-8")
                + "&tgWebAppData=" + java.net.URLEncoder.encode(validInitData, "UTF-8");
        assertEquals("", EveAuthManager.extractTgWebAppDataFromUrl(duplicateKeyUrl));

        // Reject empty, malformed, missing-user, duplicate-inner-key, and wrong-account proofs
        assertEquals("EMPTY_PROOF", EveAuthManager.validateTelegramInitDataProof("", "900202"));
        assertEquals("EMPTY_PROOF", EveAuthManager.validateTelegramInitDataProof(null, "900202"));
        assertEquals("MALFORMED_PROOF", EveAuthManager.validateTelegramInitDataProof("auth_date=1700000000&user=%7B%22id%22%3A900202%7D&hash=short", "900202"));
        assertEquals("MALFORMED_PROOF", EveAuthManager.validateTelegramInitDataProof("auth_date=0&user=%7B%22id%22%3A900202%7D&hash=" + validHash, "900202"));
        assertEquals("MALFORMED_PROOF", EveAuthManager.validateTelegramInitDataProof("auth_date=1700000000&hash=" + validHash, "900202"));
        assertEquals("MALFORMED_PROOF", EveAuthManager.validateTelegramInitDataProof(validInitData + "&auth_date=1700000001", "900202"));
        assertEquals("IDENTITY_MISMATCH", EveAuthManager.validateTelegramInitDataProof(validInitData, "900101"));
        assertEquals("IDENTITY_MISMATCH", EveAuthManager.validateTelegramInitDataProof(validInitData, ""));

        // Public config validation requires valid bot username and https:// URL
        assertEquals("", EveAuthManager.resolveStudentAuthConfigError(
                "@eve_media_vault_bot",
                "https://eve-backend.anyqueairdrop.workers.dev/student-auth"));
        assertEquals("TELEGRAM_AUTH_NOT_CONFIGURED", EveAuthManager.resolveStudentAuthConfigError(
                "", "https://eve-backend.anyqueairdrop.workers.dev/student-auth"));
        assertEquals("TELEGRAM_AUTH_NOT_CONFIGURED", EveAuthManager.resolveStudentAuthConfigError(
                "eve_media_vault_bot", "http://insecure.example.com/student-auth"));
        assertEquals("TELEGRAM_AUTH_NOT_CONFIGURED", EveAuthManager.resolveStudentAuthConfigError(
                "bad", "https://eve-backend.anyqueairdrop.workers.dev/student-auth"));

        // Confirm obsolete requestSimpleWebView is no longer used in EveAuthManager source
        java.io.File mgrFile = new java.io.File("src/main/java/org/telegram/ui/eve/auth/EveAuthManager.java");
        if (mgrFile.exists()) {
            String src = new String(java.nio.file.Files.readAllBytes(mgrFile.toPath()), StandardCharsets.UTF_8);
            assertFalse("EveAuthManager must not use obsolete TL_messages_requestSimpleWebView",
                    src.contains("TL_messages_requestSimpleWebView"));
            assertTrue("EveAuthManager must check bot_has_main_app before requesting Main Mini App",
                    src.contains("bot_has_main_app"));
        }
    }

    private static boolean hasTextViewWithText(View view, String needle) {
        if (view instanceof TextView) {
            CharSequence text = ((TextView) view).getText();
            if (text != null && needle.equals(text.toString())) {
                return true;
            }
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (hasTextViewWithText(vg.getChildAt(i), needle)) {
                    return true;
                }
            }
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // W1.1 PREMIUM ACCOUNT ISOLATION, CACHE SEPARATION & CONCURRENCY TESTS
    // -------------------------------------------------------------------------

    private static final class ManualQueueStorage implements org.telegram.ui.eve.premium.EvePremiumRepository.StoragePort {
        final java.util.concurrent.ConcurrentHashMap<String, String> kv = new java.util.concurrent.ConcurrentHashMap<>();
        final java.util.List<Runnable> pendingTasks = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        final java.util.concurrent.atomic.AtomicInteger syncCallsOnMain = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicInteger loadCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicInteger saveCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicInteger deleteCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        volatile boolean deferQueue = false;
        volatile boolean failReads = false;
        volatile boolean failWrites = false;
        volatile Thread mainThread;

        private String k(int account, String key) {
            return account + "::" + key;
        }

        private void recordCaller() {
            if (mainThread != null && Thread.currentThread() == mainThread) {
                syncCallsOnMain.incrementAndGet();
            }
        }

        @Override
        public void runAsync(int account, @androidx.annotation.NonNull Runnable task) {
            if (deferQueue) {
                pendingTasks.add(task);
            } else {
                task.run();
            }
        }

        void drainAll() {
            while (true) {
                Runnable next;
                synchronized (pendingTasks) {
                    if (pendingTasks.isEmpty()) break;
                    next = pendingTasks.remove(0);
                }
                next.run();
            }
        }

        @androidx.annotation.NonNull
        @Override
        public String loadKv(int account, @androidx.annotation.NonNull String key) {
            recordCaller();
            loadCalls.incrementAndGet();
            if (failReads) throw new RuntimeException("simulated storage read failure");
            String v = kv.get(k(account, key));
            return v != null ? v : "";
        }

        @Override
        public boolean saveKvChecked(int account, @androidx.annotation.NonNull String key, @androidx.annotation.NonNull String value, boolean userScoped) {
            recordCaller();
            saveCalls.incrementAndGet();
            if (failWrites) return false;
            kv.put(k(account, key), value);
            return true;
        }

        @Override
        public void deleteKv(int account, @androidx.annotation.NonNull String key) {
            recordCaller();
            deleteCalls.incrementAndGet();
            kv.remove(k(account, key));
        }
    }

    private static java.util.concurrent.ExecutorService directExecutor() {
        return new java.util.concurrent.AbstractExecutorService() {
            private volatile boolean shutdown = false;
            @Override public void shutdown() { shutdown = true; }
            @Override public java.util.List<Runnable> shutdownNow() { shutdown = true; return java.util.Collections.emptyList(); }
            @Override public boolean isShutdown() { return shutdown; }
            @Override public boolean isTerminated() { return shutdown; }
            @Override public boolean awaitTermination(long timeout, java.util.concurrent.TimeUnit unit) { return true; }
            @Override public void execute(Runnable command) { command.run(); }
        };
    }

    private static JSONObject makePlanJson(String planName, String checkoutMode) throws JSONException {
        JSONObject data = new JSONObject();
        data.put("isEnabled", true);
        data.put("planId", "pro");
        data.put("planName", planName);
        data.put("priceInr", 199);
        data.put("currency", "INR");
        data.put("durationDays", 30);
        data.put("isLifetime", false);
        data.put("checkoutMode", checkoutMode);
        data.put("plans", new JSONArray());
        JSONObject root = new JSONObject();
        root.put("success", true);
        root.put("data", data);
        return root;
    }

    private static JSONObject makeStatusJson(boolean isPremium, String status, String planName, Long expiresAt, boolean isLifetime, String source) throws JSONException {
        JSONObject data = new JSONObject();
        data.put("isPremium", isPremium);
        data.put("globalActive", isPremium);
        data.put("status", status);
        data.put("planName", planName);
        data.put("activatedAt", isPremium ? 1700000000000L : 0L);
        data.put("expiresAt", expiresAt != null ? expiresAt : JSONObject.NULL);
        data.put("isLifetime", isLifetime);
        data.put("source", source);
        data.put("grants", new JSONArray());
        JSONObject root = new JSONObject();
        root.put("success", true);
        root.put("data", data);
        return root;
    }

    private static org.telegram.ui.eve.premium.EvePremiumRepository.IdentitySource mutableIdentity(
            final AtomicReference<org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity> ref) {
        return new org.telegram.ui.eve.premium.EvePremiumRepository.IdentitySource() {
            @androidx.annotation.NonNull
            @Override
            public org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity captureCurrent() {
                return ref.get();
            }

            @androidx.annotation.NonNull
            @Override
            public org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity captureForAccount(int account) {
                org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity cur = ref.get();
                return cur.account == account ? cur : org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity.empty(account, 0L);
            }
        };
    }

    @Test
    public void w1_1_accountSwitchOwnerSwitchGenerationAndSlotReuseIsolation() throws Exception {
        final long nowMs = 1_800_000_000_000L;
        final long futureMs = nowMs + 86_400_000L * 30L;
        org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity idA =
                new org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity(0, "tg_1001", "tg:1001", 1L, false);
        org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity idB =
                new org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity(1, "tg_2002", "tg:2002", 2L, false);
        org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity idA2 =
                new org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity(0, "tg_1001", "tg:1001", 3L, false);
        org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity slotReused =
                new org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity(0, "tg_3003", "tg:3003", 4L, false);

        AtomicReference<org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity> currentRef = new AtomicReference<>(idA);
        ManualQueueStorage storage = new ManualQueueStorage();
        java.util.List<Runnable> deferredNet = new java.util.ArrayList<>();

        org.telegram.ui.eve.premium.EvePremiumRepository.NetworkPort net = new org.telegram.ui.eve.premium.EvePremiumRepository.NetworkPort() {
            @androidx.annotation.NonNull @Override
            public JSONObject getJsonRoot(@androidx.annotation.NonNull String path, @androidx.annotation.NonNull String token) throws Exception {
                if ("/api/premium/plan".equals(path)) return makePlanJson("Pro Plan", "play_billing");
                if ("tok_a".equals(token)) return makeStatusJson(true, "ACTIVE", "Pro Plan", futureMs, false, "PLAY");
                return makeStatusJson(false, "NONE", "", null, false, "");
            }
            @androidx.annotation.NonNull @Override
            public JSONObject postJsonRoot(@androidx.annotation.NonNull String path, @androidx.annotation.NonNull String token, @androidx.annotation.NonNull JSONObject body) {
                return new JSONObject();
            }
        };

        org.telegram.ui.eve.premium.EvePremiumRepository.TokenProvider tokens = (account, force, cb) -> {
            String tok = account == 0 ? "tok_a" : "tok_b";
            if (!deferredNet.isEmpty() || currentRef.get() == idA2) {
                cb.onToken(tok, null);
            } else {
                deferredNet.add(() -> cb.onToken(tok, null));
            }
        };

        org.telegram.ui.eve.premium.EvePremiumRepository repo = org.telegram.ui.eve.premium.EvePremiumRepository.createForTest(
                mutableIdentity(currentRef), storage, net, tokens, directExecutor(), () -> nowMs, Runnable::run);

        // 1. Account A loads premium
        AtomicReference<org.telegram.ui.eve.premium.EvePremiumRepository.PremiumSnapshot> snapA = new AtomicReference<>();
        repo.loadSnapshot(idA, (d, e) -> snapA.set(d));
        deferredNet.remove(0).run();
        assertNotNull(snapA.get());
        assertTrue(snapA.get().status.isPremium);
        assertTrue(repo.getCachedSnapshot().status.isPremium);

        // Switch to free Account B -> MUST NOT see A's premium
        currentRef.set(idB);
        repo.onAccountChanged();
        assertNull(repo.getCachedSnapshot());

        // 2. Owner A switches to ordinary student B -> Owner override never leaks or persists
        org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity ownerA =
                new org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity(0, "tg_9001", "admin:9001", 10L, true);
        currentRef.set(ownerA);
        repo.onAccountChanged();
        org.telegram.ui.eve.premium.EvePremiumRepository.NetworkPort ownerFreeServer = new org.telegram.ui.eve.premium.EvePremiumRepository.NetworkPort() {
            @androidx.annotation.NonNull @Override
            public JSONObject getJsonRoot(@androidx.annotation.NonNull String path, @androidx.annotation.NonNull String token) throws Exception {
                if ("/api/premium/plan".equals(path)) return makePlanJson("Pro Plan", "play_billing");
                return makeStatusJson(false, "NONE", "", null, false, "");
            }
            @androidx.annotation.NonNull @Override
            public JSONObject postJsonRoot(@androidx.annotation.NonNull String path, @androidx.annotation.NonNull String token, @androidx.annotation.NonNull JSONObject body) {
                return new JSONObject();
            }
        };
        org.telegram.ui.eve.premium.EvePremiumRepository ownerRepo = org.telegram.ui.eve.premium.EvePremiumRepository.createForTest(
                mutableIdentity(currentRef), storage, ownerFreeServer, (acc, f, cb) -> cb.onToken("tok_owner", null), directExecutor(), () -> nowMs, Runnable::run);
        AtomicReference<org.telegram.ui.eve.premium.EvePremiumRepository.PremiumSnapshot> ownerSnap = new AtomicReference<>();
        ownerRepo.loadSnapshot(ownerA, (d, e) -> ownerSnap.set(d));
        assertNotNull(ownerSnap.get());
        assertEquals("OWNER", ownerSnap.get().status.source);
        // Verify raw disk cache never persisted synthetic OWNER
        for (String val : storage.kv.values()) {
            assertFalse("Disk cache must never persist OWNER privilege", val.contains("\"OWNER\""));
        }
        // Admin lock removes owner access immediately
        org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity studentAfterLock =
                new org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity(0, "tg_9001", "admin:9001", 11L, false);
        currentRef.set(studentAfterLock);
        ownerRepo.onAccountChanged();
        org.telegram.ui.eve.premium.EvePremiumRepository.PremiumSnapshot afterLockSnap = ownerRepo.getCachedSnapshot();
        assertTrue(afterLockSnap == null || !afterLockSnap.status.isPremium);

        // 3. A -> B -> A rejects old-generation (gen=1) callback
        currentRef.set(idA);
        AtomicReference<org.telegram.ui.eve.premium.EvePremiumRepository.PremiumSnapshot> staleCallback = new AtomicReference<>();
        repo.loadSnapshot(idA, (d, e) -> staleCallback.set(d));
        assertEquals(1, deferredNet.size());
        currentRef.set(idB);
        repo.onAccountChanged();
        currentRef.set(idA2);
        repo.onAccountChanged();
        deferredNet.remove(0).run(); // delayed gen=1 token callback arrives on gen=3
        assertNull("Old-generation callback must be discarded after A->B->A", staleCallback.get());

        // 4. Slot 0 reused by tg:3003 -> must never read tg:1001's cached entitlement
        currentRef.set(slotReused);
        repo.onAccountChanged();
        org.telegram.ui.eve.premium.EvePremiumRepository.PremiumSnapshot reusedSnap = repo.getCachedSnapshot();
        assertTrue(reusedSnap == null || !reusedSnap.status.isPremium);
    }

    @Test
    public void w1_1_coldRestartLegacyUnboundExpiryRevokedAndStorageFailure() throws Exception {
        final long nowMs = 1_800_000_000_000L;
        final long futureMs = nowMs + 86_400_000L * 10L;
        final long pastMs = nowMs - 86_400_000L;
        org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity idA =
                new org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity(0, "tg_5001", "tg:5001", 1L, false);
        org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity idB =
                new org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity(0, "tg_5002", "tg:5002", 2L, false);

        ManualQueueStorage storage = new ManualQueueStorage();
        // Seed legacy unbound snapshot -> MUST NOT grant access and MUST be deleted
        storage.kv.put("0::eve_premium_snapshot_v1",
                new JSONObject().put("plan", makePlanJson("Old", "play_billing").getJSONObject("data"))
                        .put("status", makeStatusJson(true, "ACTIVE", "Legacy Free Leak", futureMs, true, "PLAY").getJSONObject("data"))
                        .toString());

        AtomicReference<org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity> currentRef = new AtomicReference<>(idB);
        org.telegram.ui.eve.premium.EvePremiumRepository.NetworkPort net = new org.telegram.ui.eve.premium.EvePremiumRepository.NetworkPort() {
            @androidx.annotation.NonNull @Override
            public JSONObject getJsonRoot(@androidx.annotation.NonNull String path, @androidx.annotation.NonNull String token) throws Exception {
                if ("/api/premium/plan".equals(path)) return makePlanJson("Pro Plan", "play_billing");
                return makeStatusJson(true, "ACTIVE", "Lifetime Pro", null, true, "PLAY");
            }
            @androidx.annotation.NonNull @Override
            public JSONObject postJsonRoot(@androidx.annotation.NonNull String path, @androidx.annotation.NonNull String token, @androidx.annotation.NonNull JSONObject body) {
                return new JSONObject();
            }
        };

        // Main-thread zero DB/JSON check
        storage.mainThread = Thread.currentThread();
        org.telegram.ui.eve.premium.EvePremiumRepository coldRepo = org.telegram.ui.eve.premium.EvePremiumRepository.createForTest(
                mutableIdentity(currentRef), storage, net, (a, f, cb) -> cb.onToken("tok", null), directExecutor(), () -> nowMs, Runnable::run);
        storage.deferQueue = true;
        assertNull(coldRepo.getCachedSnapshot());
        assertEquals("Main-thread constructor + getCachedSnapshot must perform ZERO sync DB work", 0, storage.syncCallsOnMain.get());

        // Drain hydration -> legacy key deleted and NEVER granted to B
        storage.mainThread = null;
        storage.deferQueue = false;
        storage.drainAll();
        assertFalse("Legacy unbound key must be removed", storage.kv.containsKey("0::eve_premium_snapshot_v1"));
        assertNull(coldRepo.getCachedSnapshot());

        // Valid owner A persists lifetime grant; cold restart restores ONLY for A, NOT for B
        currentRef.set(idA);
        coldRepo.onAccountChanged();
        AtomicReference<org.telegram.ui.eve.premium.EvePremiumRepository.PremiumSnapshot> loadedA = new AtomicReference<>();
        coldRepo.loadSnapshot(idA, (d, e) -> loadedA.set(d));
        assertNotNull(loadedA.get());
        assertTrue(loadedA.get().status.isPremium);
        assertTrue(loadedA.get().status.isLifetime);

        org.telegram.ui.eve.premium.EvePremiumRepository restartedA = org.telegram.ui.eve.premium.EvePremiumRepository.createForTest(
                mutableIdentity(currentRef), storage, net, (a, f, cb) -> cb.onToken("tok", null), directExecutor(), () -> nowMs, Runnable::run);
        restartedA.getCachedSnapshot(); // triggers off-main hydration
        storage.drainAll();
        org.telegram.ui.eve.premium.EvePremiumRepository.PremiumSnapshot restored = restartedA.getCachedSnapshot();
        assertNotNull(restored);
        assertTrue(restored.status.isPremium);
        assertTrue(restored.status.isLifetime);

        // Same owner with mismatched/missing UID fails closed
        currentRef.set(org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity.empty(0, 9L));
        org.telegram.ui.eve.premium.EvePremiumRepository.PremiumSnapshot emptySnap = restartedA.getCachedSnapshot();
        assertTrue(emptySnap == null || !emptySnap.status.isPremium);

        // Expired timed grant downgraded to EXPIRED; revoked grant stays inactive
        org.telegram.ui.eve.premium.EvePremiumRepository.EntitlementStatus expired =
                org.telegram.ui.eve.premium.EvePremiumRepository.sanitizeEntitlementForNow(
                        new org.telegram.ui.eve.premium.EvePremiumRepository.EntitlementStatus(
                                true, "ACTIVE", "Monthly", 1L, pastMs, false, "PLAY", true, java.util.Collections.emptyList()),
                        nowMs);
        assertFalse(expired.isPremium);
        assertEquals("EXPIRED", expired.status);

        org.telegram.ui.eve.premium.EvePremiumRepository.EntitlementStatus revoked =
                org.telegram.ui.eve.premium.EvePremiumRepository.sanitizeEntitlementForNow(
                        new org.telegram.ui.eve.premium.EvePremiumRepository.EntitlementStatus(
                                true, "REVOKED", "Monthly", 1L, futureMs, false, "PLAY", true, java.util.Collections.emptyList()),
                        nowMs);
        assertFalse(revoked.isPremium);
        assertEquals("REVOKED", revoked.status);

        // Storage failure does not publish false ownership or crash
        ManualQueueStorage failingStorage = new ManualQueueStorage();
        failingStorage.failReads = true;
        failingStorage.failWrites = true;
        currentRef.set(idA);
        org.telegram.ui.eve.premium.EvePremiumRepository failRepo = org.telegram.ui.eve.premium.EvePremiumRepository.createForTest(
                mutableIdentity(currentRef), failingStorage, net, (a, f, cb) -> cb.onToken("", "no token"), directExecutor(), () -> nowMs, Runnable::run);
        assertNull(failRepo.getCachedSnapshot());
        AtomicReference<org.telegram.ui.eve.premium.EvePremiumRepository.PremiumSnapshot> noTokenSnap = new AtomicReference<>();
        failRepo.loadSnapshot(idA, (d, e) -> noTokenSnap.set(d));
        assertNotNull(noTokenSnap.get());
        assertFalse(noTokenSnap.get().status.isPremium);
        assertEquals("SIGNED_OUT", noTokenSnap.get().status.status);
    }

    @Test
    public void w1_1_delayedHydrationLogoutWriteAndDeletionBarriers() throws Exception {
        final long nowMs = 1_800_000_000_000L;
        final long futureMs = nowMs + 86_400_000L * 7L;
        org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity idA =
                new org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity(0, "tg_7001", "tg:7001", 1L, false);
        AtomicReference<org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity> currentRef = new AtomicReference<>(idA);
        ManualQueueStorage storage = new ManualQueueStorage();
        String diskKey = "eve_premium_entitlement_v2_" + EveStorage.buildOwnerScopeToken("tg_7001|tg:7001");
        storage.kv.put("0::" + diskKey,
                new JSONObject().put("schema", 2).put("scopeKey", "tg_7001").put("uid", "tg:7001").put("savedAtMs", nowMs)
                        .put("status", makeStatusJson(false, "NONE", "", null, false, "").getJSONObject("data"))
                        .toString());

        org.telegram.ui.eve.premium.EvePremiumRepository.NetworkPort net = new org.telegram.ui.eve.premium.EvePremiumRepository.NetworkPort() {
            @androidx.annotation.NonNull @Override
            public JSONObject getJsonRoot(@androidx.annotation.NonNull String path, @androidx.annotation.NonNull String token) throws Exception {
                if ("/api/premium/plan".equals(path)) return makePlanJson("Pro", "play_billing");
                return makeStatusJson(true, "ACTIVE", "Pro", futureMs, false, "PLAY");
            }
            @androidx.annotation.NonNull @Override
            public JSONObject postJsonRoot(@androidx.annotation.NonNull String path, @androidx.annotation.NonNull String token, @androidx.annotation.NonNull JSONObject body) {
                return new JSONObject();
            }
        };

        // 7. Hold disk hydration (public plan + entitlement), complete fresh network load, then release delayed disk reads
        storage.deferQueue = true;
        org.telegram.ui.eve.premium.EvePremiumRepository repo = org.telegram.ui.eve.premium.EvePremiumRepository.createForTest(
                mutableIdentity(currentRef), storage, net, (a, f, cb) -> cb.onToken("tok_a", null), directExecutor(), () -> nowMs, Runnable::run);
        assertNull(repo.getCachedSnapshot());
        assertEquals(2, storage.pendingTasks.size());
        java.util.List<Runnable> delayedHydrations = new java.util.ArrayList<>(storage.pendingTasks);
        storage.pendingTasks.clear();

        repo.loadSnapshot(idA, (d, e) -> {}); // fresh authoritative network response sets isPremium=true and enqueues write
        assertTrue(repo.getCachedSnapshot().status.isPremium);
        for (Runnable delayed : delayedHydrations) {
            delayed.run(); // MUST NOT overwrite fresh server data with old NONE
        }
        assertTrue("Delayed disk hydration must never overwrite newer server data", repo.getCachedSnapshot().status.isPremium);

        // 8. Logout during queued cache persistence -> queued write MUST NOT resurrect disk cache
        storage.kv.clear();
        repo.clearOnSignOut();
        storage.drainAll(); // flush previously queued write + delete
        assertFalse("Queued write after logout must not resurrect private cache", storage.kv.containsKey("0::" + diskKey));

        // 10. Account deletion cannot resurrect private cache
        repo.loadSnapshot(idA, (d, e) -> {});
        repo.clearForDeletedOwner(0, "tg_7001", "tg:7001");
        storage.drainAll();
        assertFalse("Queued write after deletion must not resurrect deleted owner cache", storage.kv.containsKey("0::" + diskKey));
        assertNull(repo.getCachedSnapshot());
    }

    @Test
    public void w1_1_billingCallbackAfterAccountSwitchAndFragmentDestroySafety() throws Exception {
        final long nowMs = 1_800_000_000_000L;
        final long futureMs = nowMs + 86_400_000L * 30L;
        org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity idA =
                new org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity(0, "tg_8001", "tg:8001", 1L, false);
        org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity idB =
                new org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity(1, "tg_8002", "tg:8002", 2L, false);
        AtomicReference<org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity> currentRef = new AtomicReference<>(idA);
        ManualQueueStorage storage = new ManualQueueStorage();
        java.util.concurrent.atomic.AtomicInteger verifyCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        AtomicReference<String> lastVerifyToken = new AtomicReference<>("");

        org.telegram.ui.eve.premium.EvePremiumRepository.NetworkPort net = new org.telegram.ui.eve.premium.EvePremiumRepository.NetworkPort() {
            @androidx.annotation.NonNull @Override
            public JSONObject getJsonRoot(@androidx.annotation.NonNull String path, @androidx.annotation.NonNull String token) throws Exception {
                return makePlanJson("Pro", "play_billing");
            }
            @androidx.annotation.NonNull @Override
            public JSONObject postJsonRoot(@androidx.annotation.NonNull String path, @androidx.annotation.NonNull String token, @androidx.annotation.NonNull JSONObject body) throws Exception {
                verifyCalls.incrementAndGet();
                lastVerifyToken.set(token);
                JSONObject data = new JSONObject();
                data.put("orderId", "ord_1");
                data.put("deduplicated", false);
                data.put("entitlementActivated", true);
                data.put("status", makeStatusJson(true, "ACTIVE", "Pro", futureMs, false, "PLAY").getJSONObject("data"));
                return new JSONObject().put("success", true).put("data", data);
            }
        };

        org.telegram.ui.eve.premium.EvePremiumRepository repo = org.telegram.ui.eve.premium.EvePremiumRepository.createForTest(
                mutableIdentity(currentRef), storage, net,
                (acc, f, cb) -> cb.onToken(acc == 0 ? "tok_a" : "tok_b", null),
                directExecutor(), () -> nowMs, Runnable::run);

        java.util.concurrent.atomic.AtomicInteger verifiedUiCallbacks = new java.util.concurrent.atomic.AtomicInteger(0);
        org.telegram.ui.eve.premium.EvePlayBillingClient.Listener listener = new org.telegram.ui.eve.premium.EvePlayBillingClient.Listener() {
            @Override public void onProductsLoaded(Map<String, String> prices) {}
            @Override public void onVerificationStarted(String productId) {}
            @Override public void onPurchaseVerified(org.telegram.ui.eve.premium.EvePremiumRepository.PlayVerifyResult result) {
                verifiedUiCallbacks.incrementAndGet();
            }
            @Override public void onBillingPending(String message) {}
            @Override public void onBillingError(String message) {}
        };

        android.content.Context ctx = ApplicationProvider.getApplicationContext();
        org.telegram.ui.eve.premium.EvePlayBillingClient billing =
                new org.telegram.ui.eve.premium.EvePlayBillingClient(ctx, listener, repo, false);

        com.android.billingclient.api.BillingResult okResult = com.android.billingclient.api.BillingResult.newBuilder()
                .setResponseCode(com.android.billingclient.api.BillingClient.BillingResponseCode.OK).build();
        com.android.billingclient.api.Purchase purchaseA = new com.android.billingclient.api.Purchase(
                new JSONObject()
                        .put("orderId", "GPA.100")
                        .put("packageName", "com.eve.app")
                        .put("productIds", new JSONArray().put("pro_monthly"))
                        .put("purchaseTime", nowMs)
                        .put("purchaseState", 0)
                        .put("purchaseToken", "synth_tok_for_unit_test_only")
                        .put("obfuscatedAccountId", "tg:8001")
                        .put("acknowledged", false)
                        .toString(),
                "sig");

        // Switch from A -> B before purchase callback arrives -> MUST NOT verify under B
        currentRef.set(idB);
        repo.onAccountChanged();
        billing.onPurchasesUpdated(okResult, java.util.Collections.singletonList(purchaseA));
        assertEquals(0, verifyCalls.get());
        assertEquals(0, verifiedUiCallbacks.get());

        // Rebind to B, deliver A's purchase -> obfuscatedAccountId mismatch blocks cross-account verify
        billing.updateIdentity(idB);
        billing.onPurchasesUpdated(okResult, java.util.Collections.singletonList(purchaseA));
        assertEquals(0, verifyCalls.get());
        assertEquals(0, verifiedUiCallbacks.get());

        // Rebind to matching owner A -> verifies cleanly with A's token
        currentRef.set(idA);
        billing.updateIdentity(idA);
        billing.onPurchasesUpdated(okResult, java.util.Collections.singletonList(purchaseA));
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals(1, verifyCalls.get());
        assertEquals("tok_a", lastVerifyToken.get());
        assertEquals(1, verifiedUiCallbacks.get());

        // 13. Fragment destruction ignores late billing/session callbacks safely without throwing.
        // BaseFragment.super.onFragmentDestroy() touches Telegram's ConnectionsManager, which requires
        // ApplicationLoader.applicationLoaderInstance (absent in Robolectric Application.class harness);
        // EveMyPremiumFragment sets destroyed=true and clears activeIdentity/snapshot BEFORE calling super.
        org.telegram.ui.eve.premium.EveMyPremiumFragment fragment = new org.telegram.ui.eve.premium.EveMyPremiumFragment();
        try {
            fragment.onFragmentDestroy();
        } catch (NullPointerException robolectricBaseFragmentTearDown) {
            assertTrue("Unexpected NPE during fragment destroy: " + robolectricBaseFragmentTearDown.getMessage(),
                    String.valueOf(robolectricBaseFragmentTearDown.getMessage()).contains("applicationLoaderInstance"));
        }
        fragment.onProductsLoaded(java.util.Collections.singletonMap("pro_monthly", "₹199"));
        fragment.onVerificationStarted("pro_monthly");
        fragment.onBillingPending("pending");
        fragment.onBillingError("err");
        fragment.onPurchaseVerified(new org.telegram.ui.eve.premium.EvePremiumRepository.PlayVerifyResult(
                "ord_1", false, true,
                new org.telegram.ui.eve.premium.EvePremiumRepository.EntitlementStatus(true, "ACTIVE", "Pro", nowMs, futureMs, false, "PLAY")));
        fragment.onSessionChanged(false, null, EveAuthCoordinator.SyncState.SIGNED_IN, "");

        // Non-destroyed fragment with uninitialized/stale identity also ignores billing callbacks without UI side effects
        org.telegram.ui.eve.premium.EveMyPremiumFragment unboundFragment = new org.telegram.ui.eve.premium.EveMyPremiumFragment();
        unboundFragment.onProductsLoaded(java.util.Collections.singletonMap("pro_monthly", "₹199"));
        unboundFragment.onVerificationStarted("pro_monthly");
        unboundFragment.onBillingPending("pending");
        unboundFragment.onBillingError("err");
        unboundFragment.onPurchaseVerified(new org.telegram.ui.eve.premium.EvePremiumRepository.PlayVerifyResult(
                "ord_1", false, true,
                new org.telegram.ui.eve.premium.EvePremiumRepository.EntitlementStatus(true, "ACTIVE", "Pro", nowMs, futureMs, false, "PLAY")));
    }

    @Test
    public void w1_2_playBillingRecoveryAcknowledgedPendingDedupeRetryAndDispose() throws Exception {
        final long nowMs = 1_800_000_000_000L;
        final long futureMs = nowMs + 86_400_000L * 30L;
        org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity idA =
                new org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity(0, "tg_9101", "tg:9101", 1L, false);
        org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity idB =
                new org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity(1, "tg_9102", "tg:9102", 2L, false);
        AtomicReference<org.telegram.ui.eve.premium.EvePremiumRepository.PremiumIdentity> currentRef = new AtomicReference<>(idA);
        ManualQueueStorage storage = new ManualQueueStorage();
        java.util.List<Runnable> deferredTokenCallbacks = new java.util.ArrayList<>();
        java.util.concurrent.atomic.AtomicInteger tokenRequests = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger verifyPostCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicBoolean failNextVerify = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicInteger verifiedCount = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger errorCount = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger pendingCount = new java.util.concurrent.atomic.AtomicInteger(0);

        org.telegram.ui.eve.premium.EvePremiumRepository.NetworkPort net = new org.telegram.ui.eve.premium.EvePremiumRepository.NetworkPort() {
            @androidx.annotation.NonNull @Override
            public JSONObject getJsonRoot(@androidx.annotation.NonNull String path, @androidx.annotation.NonNull String token) throws Exception {
                return makePlanJson("Pro", "play_billing");
            }
            @androidx.annotation.NonNull @Override
            public JSONObject postJsonRoot(@androidx.annotation.NonNull String path, @androidx.annotation.NonNull String token, @androidx.annotation.NonNull JSONObject body) throws Exception {
                verifyPostCalls.incrementAndGet();
                if (failNextVerify.get()) {
                    throw new IOException("PLAY_ACKNOWLEDGE_PENDING");
                }
                JSONObject data = new JSONObject();
                data.put("orderId", "ord_w12");
                data.put("deduplicated", false);
                data.put("entitlementActivated", true);
                data.put("status", makeStatusJson(true, "ACTIVE", "Pro", futureMs, false, "PLAY").getJSONObject("data"));
                return new JSONObject().put("success", true).put("data", data);
            }
        };

        org.telegram.ui.eve.premium.EvePremiumRepository.TokenProvider tokens = (acc, force, cb) -> {
            tokenRequests.incrementAndGet();
            deferredTokenCallbacks.add(() -> cb.onToken(acc == 0 ? "tok_a" : "tok_b", null));
        };

        org.telegram.ui.eve.premium.EvePremiumRepository repo = org.telegram.ui.eve.premium.EvePremiumRepository.createForTest(
                mutableIdentity(currentRef), storage, net, tokens, directExecutor(), () -> nowMs, Runnable::run);

        org.telegram.ui.eve.premium.EvePlayBillingClient.Listener listener = new org.telegram.ui.eve.premium.EvePlayBillingClient.Listener() {
            @Override public void onProductsLoaded(Map<String, String> prices) {}
            @Override public void onVerificationStarted(String productId) {}
            @Override public void onPurchaseVerified(org.telegram.ui.eve.premium.EvePremiumRepository.PlayVerifyResult result) {
                verifiedCount.incrementAndGet();
            }
            @Override public void onBillingPending(String message) {
                pendingCount.incrementAndGet();
            }
            @Override public void onBillingError(String message) {
                errorCount.incrementAndGet();
            }
        };

        android.content.Context ctx = ApplicationProvider.getApplicationContext();
        org.telegram.ui.eve.premium.EvePlayBillingClient billing =
                new org.telegram.ui.eve.premium.EvePlayBillingClient(ctx, listener, repo, false);

        com.android.billingclient.api.BillingResult okResult = com.android.billingclient.api.BillingResult.newBuilder()
                .setResponseCode(com.android.billingclient.api.BillingClient.BillingResponseCode.OK).build();

        com.android.billingclient.api.Purchase ackedPurchase = new com.android.billingclient.api.Purchase(
                new JSONObject()
                        .put("orderId", "GPA.ACKED")
                        .put("packageName", "com.eve.app")
                        .put("productIds", new JSONArray().put("pro_monthly"))
                        .put("purchaseTime", nowMs)
                        .put("purchaseState", 0)
                        .put("purchaseToken", "synth_acked_tok_w12")
                        .put("obfuscatedAccountId", "tg:9101")
                        .put("acknowledged", true)
                        .toString(),
                "sig");

        com.android.billingclient.api.Purchase unackedPurchase = new com.android.billingclient.api.Purchase(
                new JSONObject()
                        .put("orderId", "GPA.UNACKED")
                        .put("packageName", "com.eve.app")
                        .put("productIds", new JSONArray().put("pro_monthly"))
                        .put("purchaseTime", nowMs)
                        .put("purchaseState", 0)
                        .put("purchaseToken", "synth_unacked_tok_w12")
                        .put("obfuscatedAccountId", "tg:9101")
                        .put("acknowledged", false)
                        .toString(),
                "sig");

        com.android.billingclient.api.Purchase pendingPurchase = new com.android.billingclient.api.Purchase(
                new JSONObject()
                        .put("orderId", "GPA.PENDING")
                        .put("packageName", "com.eve.app")
                        .put("productIds", new JSONArray().put("pro_monthly"))
                        .put("purchaseTime", nowMs)
                        .put("purchaseState", 4)
                        .put("purchaseToken", "synth_pending_tok_w12")
                        .put("obfuscatedAccountId", "tg:9101")
                        .put("acknowledged", false)
                        .toString(),
                "sig");

        // 13, 14, 15, 16: Acknowledged + Unacknowledged PURCHASED reach verify; duplicate callbacks dedupe; PENDING ignored
        billing.handleQueryPurchasesResponse(
                okResult,
                java.util.Arrays.asList(ackedPurchase, ackedPurchase, unackedPurchase, pendingPurchase),
                com.android.billingclient.api.BillingClient.ProductType.INAPP,
                idA,
                billing.getBillingScopeEpoch());
        billing.onPurchasesUpdated(okResult, java.util.Collections.singletonList(pendingPurchase));
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();

        assertEquals("Acknowledged + unacknowledged should each trigger exactly 1 in-flight verify (deduped)", 2, tokenRequests.get());
        assertEquals(1, pendingCount.get());
        assertNull("PENDING purchase must never grant local premium", repo.getCachedSnapshot());

        // 17. Failed verification releases dedupe key and remains retryable
        failNextVerify.set(true);
        deferredTokenCallbacks.remove(0).run(); // acked fails
        deferredTokenCallbacks.remove(0).run(); // unacked fails
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals(2, verifyPostCalls.get());
        assertEquals(2, errorCount.get());
        assertEquals(0, verifiedCount.get());

        // Retry succeeds cleanly
        failNextVerify.set(false);
        billing.handleQueryPurchasesResponse(
                okResult,
                java.util.Collections.singletonList(ackedPurchase),
                com.android.billingclient.api.BillingClient.ProductType.INAPP,
                idA,
                billing.getBillingScopeEpoch());
        assertEquals(3, tokenRequests.get());
        deferredTokenCallbacks.remove(0).run();
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals(3, verifyPostCalls.get());
        assertEquals(1, verifiedCount.get());

        // 18. Account switch during recovery suppresses stale work
        billing.handleQueryPurchasesResponse(
                okResult,
                java.util.Collections.singletonList(unackedPurchase),
                com.android.billingclient.api.BillingClient.ProductType.INAPP,
                idA,
                billing.getBillingScopeEpoch());
        currentRef.set(idB);
        repo.onAccountChanged();
        billing.updateIdentity(idB);
        deferredTokenCallbacks.remove(0).run();
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals(3, verifyPostCalls.get());
        assertEquals(1, verifiedCount.get());

        // 19. Destroyed billing client ignores delayed callbacks
        currentRef.set(idA);
        billing.updateIdentity(idA);
        billing.handleQueryPurchasesResponse(
                okResult,
                java.util.Collections.singletonList(unackedPurchase),
                com.android.billingclient.api.BillingClient.ProductType.INAPP,
                idA,
                billing.getBillingScopeEpoch());
        billing.dispose();
        deferredTokenCallbacks.remove(0).run();
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals("Disposed billing client must ignore delayed verified callback", 1, verifiedCount.get());
        assertEquals("Disposed billing client must ignore delayed error callback", 2, errorCount.get());
    }
}
