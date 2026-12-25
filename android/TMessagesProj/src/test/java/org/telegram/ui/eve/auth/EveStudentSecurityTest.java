package org.telegram.ui.eve.auth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;

import androidx.test.core.app.ApplicationProvider;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;

import java.util.concurrent.atomic.AtomicReference;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, application = Application.class)
public class EveStudentSecurityTest {

    @Before
    public void setUp() {
        Application app = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = app;
        app.getSharedPreferences("eve_auth_session", Context.MODE_PRIVATE).edit().clear().commit();
    }

    @Test
    public void clientVersionAndHeaders_matchV3Contract() {
        assertEquals("3", EveBackendClient.EVE_CLIENT_VERSION);
        assertEquals("X-Eve-Session-Instance", EveBackendClient.HEADER_EVE_SESSION_INSTANCE);
    }

    @Test
    public void appConfig_parsesAndSanitizesTelegramAuthFields() throws Exception {
        JSONObject raw = new JSONObject()
                .put("telegramAuthBotUsername", "@eve_verify_bot")
                .put("telegramAuthWebAppUrl", "https://eve-auth.example.com/verify");
        EveBackendClient.AppConfigResult cfg = EveBackendClient.AppConfigResult.fromJson(raw);
        assertEquals("eve_verify_bot", cfg.telegramAuthBotUsername);
        assertEquals("https://eve-auth.example.com/verify", cfg.telegramAuthWebAppUrl);

        EveBackendClient.AppConfigResult roundTrip = EveBackendClient.AppConfigResult.fromJson(cfg.toJson());
        assertEquals("eve_verify_bot", roundTrip.telegramAuthBotUsername);
        assertEquals("https://eve-auth.example.com/verify", roundTrip.telegramAuthWebAppUrl);

        // Non-HTTPS URL must be stripped fail-closed.
        JSONObject insecure = new JSONObject()
                .put("telegramAuthBotUsername", "eve_verify_bot")
                .put("telegramAuthWebAppUrl", "http://insecure.example.com/verify");
        EveBackendClient.AppConfigResult insecureCfg = EveBackendClient.AppConfigResult.fromJson(insecure);
        assertEquals("", insecureCfg.telegramAuthWebAppUrl);
    }

    @Test
    public void errorClassification_distinguishesUpgradeRequiredAndSessionConflict() {
        EveBackendClient upgradeClient = new EveBackendClient(
                "https://eve.test",
                (m, u, t, b) -> new EveBackendClient.HttpResponse(
                        426, "{\"success\":false,\"code\":\"UPGRADE_REQUIRED\",\"error\":\"Update EVE\"}", 0L));
        try {
            upgradeClient.postJsonRoot("/api/attempts/submit", "tok", new JSONObject());
            fail("Expected UPGRADE_REQUIRED");
        } catch (EveBackendClient.BackendException be) {
            assertEquals(EveBackendClient.ErrorKind.UPGRADE_REQUIRED, be.kind);
            assertEquals(426, be.httpStatus);
        }

        EveBackendClient conflictClient = new EveBackendClient(
                "https://eve.test",
                (m, u, t, b) -> new EveBackendClient.HttpResponse(
                        409, "{\"success\":false,\"code\":\"SESSION_INSTANCE_REQUIRED\",\"error\":\"Session required\"}", 0L));
        try {
            conflictClient.postJsonRootWithSessionInstance("/api/attempts/submit", "tok", "sess-1", new JSONObject());
            fail("Expected SESSION_CONFLICT");
        } catch (EveBackendClient.BackendException be) {
            assertEquals(EveBackendClient.ErrorKind.SESSION_CONFLICT, be.kind);
            assertEquals(409, be.httpStatus);
        }
    }

    @Test
    public void studentSessionRequest_rejectsEmptyProofAndSendsSignedInitDataAndSessionHeader() {
        AtomicReference<String> capturedBody = new AtomicReference<>("");
        EveBackendClient client = new EveBackendClient(
                "https://eve.test",
                (m, u, t, b) -> {
                    capturedBody.set(b != null ? b : "");
                    return new EveBackendClient.HttpResponse(
                            200,
                            "{\"success\":true,\"data\":{\"token\":\"v2.jwt.tok\",\"uid\":\"tg:12345\",\"telegramUserId\":\"12345\",\"displayName\":\"Aarav\",\"expiresAt\":9999999999999}}",
                            0L);
                });

        try {
            client.fetchTelegramStudentSession("", "12345", "Aarav", null, null, null, null, null, "3.0");
            fail("Expected empty proof rejection");
        } catch (EveBackendClient.BackendException be) {
            assertEquals("TELEGRAM_PROOF_REQUIRED", be.serverCode);
            assertEquals(401, be.httpStatus);
        }

        try {
            EveBackendClient.StudentSessionResponse resp = client.fetchTelegramStudentSession(
                    "auth_date=123&user=%7B%22id%22%3A12345%7D&hash=abc",
                    "12345", "Aarav", "aarav_u", null, null, null, null, "3.0");
            assertEquals("tg:12345", resp.uid);
            assertTrue(capturedBody.get().contains("telegramInitData"));
        } catch (EveBackendClient.BackendException be) {
            fail("Unexpected failure: " + be.getMessage());
        }

        try {
            client.fetchTelegramStudentSession(
                    "auth_date=123&user=%7B%22id%22%3A99999%7D&hash=abc",
                    "99999", "Other", null, null, null, null, null, "3.0");
            fail("Expected identity mismatch rejection");
        } catch (EveBackendClient.BackendException be) {
            assertEquals("IDENTITY_MISMATCH", be.serverCode);
            assertEquals(403, be.httpStatus);
        }

        // Confirm X-Eve-Session-Instance reaches transport overload.
        AtomicReference<String> seenHeader = new AtomicReference<>("");
        EveBackendClient headerClient = new EveBackendClient("https://eve.test", new EveBackendClient.HttpTransport() {
            @Override
            public EveBackendClient.HttpResponse execute(String method, String url, String bearerToken, String jsonBody) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{}}", 0L);
            }

            @Override
            public EveBackendClient.HttpResponse execute(String method, String url, String bearerToken, String jsonBody, String sessionInstanceId) {
                seenHeader.set(sessionInstanceId);
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{}}", 0L);
            }
        });
        try {
            headerClient.postJsonRootWithSessionInstance("/api/attempts/pause", "tok", "inst-abc-123", new JSONObject());
            assertEquals("inst-abc-123", seenHeader.get());
        } catch (EveBackendClient.BackendException be) {
            fail("Unexpected failure: " + be.getMessage());
        }
    }

    @Test
    public void extractTgWebAppDataFromUrl_parsesFragmentSafely() {
        String encoded = "auth_date%3D1700000000%26user%3D%7B%22id%22%3A42%7D%26hash%3Ddeadbeef";
        String url = "https://eve-auth.example.com/verify#tgWebAppData=" + encoded + "&tgWebAppPlatform=android";
        assertEquals("auth_date=1700000000&user={\"id\":42}&hash=deadbeef", EveAuthManager.extractTgWebAppDataFromUrl(url));
        assertEquals("", EveAuthManager.extractTgWebAppDataFromUrl("https://eve-auth.example.com/verify"));
        assertEquals("", EveAuthManager.extractTgWebAppDataFromUrl(null));
    }

    @Test
    public void v2CacheMigration_clearsLegacyV1KeysWithoutErasingProfileOrPendingData() {
        Context ctx = ApplicationProvider.getApplicationContext();
        SharedPreferences prefs = ctx.getSharedPreferences("eve_auth_session", Context.MODE_PRIVATE);
        String scope = "slot0_12345";
        prefs.edit()
                .putString("student_jwt_v1_" + scope, "legacy.v1.token")
                .putLong("student_jwt_exp_v1_" + scope, Long.MAX_VALUE)
                .putString("student_jwt_uid_v1_" + scope, "tg:12345")
                .putString("account_profile_json_" + scope, "{\"uid\":\"tg:12345\"}")
                .commit();

        EveAuthManager mgr = EveAuthManager.getInstance();
        mgr.evictMemoryTokenCacheForTest(scope);
        String token = mgr.readValidStudentTokenForIdentity(0, scope, "12345", 0L);
        assertNull("Legacy v1 token must not be reused", token);
        assertFalse("Legacy v1 key must be cleared", prefs.contains("student_jwt_v1_" + scope));
        assertFalse("Legacy v1 exp must be cleared", prefs.contains("student_jwt_exp_v1_" + scope));
        assertFalse("Legacy v1 uid must be cleared", prefs.contains("student_jwt_uid_v1_" + scope));
        assertNotNull("Student profile metadata must survive token migration", prefs.getString("account_profile_json_" + scope, null));
    }
}
