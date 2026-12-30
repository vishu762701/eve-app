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
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.util.Consumer;
import androidx.test.core.app.ApplicationProvider;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ILocationServiceProvider;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.auth.EveUserProfile;
import org.telegram.ui.eve.exams.EvePdfHelper;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * EVE Hotfix 00 verification suite:
 * 1. Direct 1-tap manual Pick PDF upload (Option A) in Editor & Detail with NO intermediate sheet.
 * 2. EveConfirmOfficialPdfSheet double-dp maxScroll layout bug fix across densities/screen sizes.
 * 3. Mission 1/2 contracts: reviewToken + client-bound scope, outline protection, preserve existing
 *    PDF on failed upload, inline progress/error row states, and stale callback rejection.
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
                EveAdminMission5FragmentsSmokeTest.ShadowRLottieDrawable.class,
                EveHotfix00DirectPdfUploadTest.ShadowEveAuthManager.class,
                EveHotfix00DirectPdfUploadTest.ShadowEveAdminRepository.class
        }
)
public class EveHotfix00DirectPdfUploadTest {

    @org.robolectric.annotation.Implements(EveAdminRepository.class)
    public static class ShadowEveAdminRepository {
        static String overrideToken = null;

        @org.robolectric.annotation.RealObject
        EveAdminRepository real;

        @org.robolectric.annotation.Implementation
        public void runWithAdminToken(
                EveAdminRepository.ResultCallback<?> errorTarget,
                EveAdminRepository.TokenWork work) {
            if (overrideToken != null) {
                try {
                    work.run(overrideToken);
                } catch (EveBackendClient.BackendException e) {
                    real.postError(errorTarget, e.getMessage(), e.httpStatus);
                } catch (Throwable t) {
                    real.postError(errorTarget, t.getMessage() != null ? t.getMessage() : "Error", 0);
                }
                return;
            }
            org.robolectric.shadow.api.Shadow.directlyOn(real, EveAdminRepository.class)
                    .runWithAdminToken(errorTarget, work);
        }
    }

    @org.robolectric.annotation.Implements(EveAuthManager.class)
    public static class ShadowEveAuthManager {
        static boolean overrideProfile = false;
        static EveUserProfile stubProfile = null;

        @org.robolectric.annotation.RealObject
        EveAuthManager real;

        @org.robolectric.annotation.Implementation
        public EveUserProfile getCachedProfile() {
            if (overrideProfile) {
                return stubProfile;
            }
            return org.robolectric.shadow.api.Shadow.directlyOn(real, EveAuthManager.class).getCachedProfile();
        }
    }

    private int savedDisplayX;
    private int savedDisplayY;
    private float savedDensity;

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
        savedDisplayX = AndroidUtilities.displaySize.x;
        savedDisplayY = AndroidUtilities.displaySize.y;
        savedDensity = AndroidUtilities.density;
    }

    @After
    public void tearDown() {
        AndroidUtilities.displaySize.set(savedDisplayX, savedDisplayY);
        AndroidUtilities.density = savedDensity;
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    @Test
    public void computeMaxScrollHeightPx_neverDoubleMultipliesByDensityAndProtectsActionBar() {
        // Galaxy S24 portrait: 1080x2340 @ 3.0x
        int s24 = EveConfirmOfficialPdfSheet.computeMaxScrollHeightPx(2340, 3.0f);
        assertEquals(1310, s24);
        assertTrue("Must not double-multiply by density (old bug was 3930px)", s24 < 2340 - 600);

        // Compact phone portrait: 720x1280 @ 2.0x
        int compact = EveConfirmOfficialPdfSheet.computeMaxScrollHeightPx(1280, 2.0f);
        assertEquals(717, compact);
        assertTrue("Must leave >= 200dp (400px) for header + pinned action bar", compact <= 1280 - 400);

        // Very short / split-screen: 600px @ 2.0x
        int shortWin = EveConfirmOfficialPdfSheet.computeMaxScrollHeightPx(600, 2.0f);
        assertEquals(200, shortWin);
        assertTrue(shortWin < 600);

        // Zero / unknown display height falls back cleanly to 260dp
        assertEquals(780, EveConfirmOfficialPdfSheet.computeMaxScrollHeightPx(0, 3.0f));
    }

    @Test
    public void confirmOfficialPdfSheet_bottomActionButtonsAlwaysOnScreenAcrossSizes() {
        Context context = ApplicationProvider.getApplicationContext();
        BaseFragment parent = new BaseFragment() {
            @Override
            public Context getContext() {
                return context;
            }
        };
        EveBackendClient client = new EveBackendClient(
                "https://api.example.invalid",
                (method, url, bearerToken, jsonBody) ->
                        new EveBackendClient.HttpResponse(404, "{\"success\":false}"));
        EveAdminRepository repo = new EveAdminRepository(client);
        byte[] samplePdf = "%PDF-1.7\n1 0 obj\n<<>>\nendobj\ntrailer\n<<>>\n%%EOF\n"
                .getBytes(StandardCharsets.US_ASCII);

        int[][] cases = new int[][] {
                {1080, 2340, 300}, // Galaxy S24 portrait (3.0x)
                {720, 1280, 200},  // Compact phone (2.0x)
                {2340, 1080, 300}, // Landscape (3.0x)
                {1080, 900, 300},  // Soft keyboard open constrained height (3.0x)
                {1080, 500, 300},  // Extreme split-screen + keyboard (3.0x)
        };

        for (int[] c : cases) {
            int width = c[0];
            int height = c[1];
            float density = c[2] / 100f;
            AndroidUtilities.displaySize.set(width, height);
            AndroidUtilities.density = density;

            EveConfirmOfficialPdfSheet sheet = new EveConfirmOfficialPdfSheet(
                    parent, repo, samplePdf, "syllabus.pdf", "", "admin_upload",
                    "RPSC", "RAS Pre", 2026, "ex_1",
                    (staged, pdfBytes, fileName, sourceUrl, captureMethod, boardName,
                     examName, officialYear, syllabusPageRange, extractedOutline) -> { });

            View customView = getCustomView(sheet);
            assertNotNull("Sheet custom view must be present", customView);

            int maxExpectedScroll = EveConfirmOfficialPdfSheet.computeMaxScrollHeightPx(height, density);
            ScrollView scroll = findFirstOfType(customView, ScrollView.class);
            assertNotNull("ScrollView must exist inside sheet", scroll);
            assertTrue("ScrollView layout height must not be double-dp inflated",
                    scroll.getLayoutParams().height <= maxExpectedScroll);

            customView.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST));
            customView.layout(0, 0, customView.getMeasuredWidth(), customView.getMeasuredHeight());

            String label = width + "x" + height + "@" + density + "x";
            assertTrue(label + ": ScrollView measured height " + scroll.getMeasuredHeight()
                            + " must be <= " + maxExpectedScroll,
                    scroll.getMeasuredHeight() <= maxExpectedScroll);
            assertTrue(label + ": Root measured height " + customView.getMeasuredHeight()
                            + " must fit inside viewport " + height,
                    customView.getMeasuredHeight() <= height);

            TextView cancelBtn = findTextViewByText(customView, "Cancel");
            TextView confirmBtn = findTextViewByText(customView, "Confirm & Upload");
            assertNotNull(label + ": Cancel button missing", cancelBtn);
            assertNotNull(label + ": Confirm & Upload button missing", confirmBtn);
            assertTrue(label + ": Cancel must have positive height", cancelBtn.getMeasuredHeight() > 0);
            assertTrue(label + ": Confirm & Upload must have positive height", confirmBtn.getMeasuredHeight() > 0);

            int cancelBottom = getBottomRelativeTo(cancelBtn, customView);
            int confirmBottom = getBottomRelativeTo(confirmBtn, customView);
            assertTrue(label + ": Cancel bottom " + cancelBottom + " must fit <= " + height,
                    cancelBottom > 0 && cancelBottom <= height);
            assertTrue(label + ": Confirm bottom " + confirmBottom + " must fit <= " + height,
                    confirmBottom > 0 && confirmBottom <= height);
            sheet.dismiss();
        }
    }

    @Test
    public void editorDirectUpload_forwardsReviewTokenAndClientBoundScopeAndPreservesPdfOnFailure() throws Exception {
        byte[] samplePdf = "%PDF-1.7\n1 0 obj\n<<>>\nendobj\ntrailer\n<<>>\n%%EOF\n"
                .getBytes(StandardCharsets.US_ASCII);
        assertEquals("", EvePdfHelper.validateOfficialPdfBytes(samplePdf));

        assertEquals(
                "PDF content still needs review. No attachment was saved.",
                EveAdminExamEditorFragment.formatManualStageFailureMessage(
                        EveAdminModels.StagedSyllabusResult.fromJson(
                                new JSONObject("{\"staged\":false,\"pendingReview\":true}"))));
        assertEquals(
                "Custom rejection detail",
                EveAdminExamEditorFragment.formatManualStageFailureMessage(
                        EveAdminModels.StagedSyllabusResult.fromJson(
                                new JSONObject("{\"staged\":false,\"reason\":\"Custom rejection detail\"}"))));
        assertEquals(
                "Failed to upload PDF to Media Vault.",
                EveAdminExamEditorFragment.formatManualStageFailureMessage(null));

        // Verify Editor preserves existing PDF + manual outline on failure and records inline error.
        EveAdminExamEditorFragment editor = EveAdminExamEditorFragment.forCreateExam(null);
        setField(editor, "mode", 1 /* MODE_EDIT_EXAM */);
        setField(editor, "initialStoredSyllabusUrl", "/api/exams/ex_1/syllabus?k=tg%3Aold");
        setField(editor, "initialSyllabusFileName", "existing-official.pdf");
        setField(editor, "clearPendingSyllabus", false);
        setField(editor, "stagedSyllabusUrl", "/api/admin/ai/syllabus-stage/preview?k=tg%3Aprev");
        setField(editor, "stagedSyllabusFileName", "prev.pdf");
        setField(editor, "stagedReviewToken", "tok-old");
        setField(editor, "selectedPost", "School Lecturer");
        setField(editor, "selectedLevel", "Level 2");

        Method failMethod = EveAdminExamEditorFragment.class.getDeclaredMethod(
                "handleManualSyllabusUploadFailure", String.class);
        failMethod.setAccessible(true);
        failMethod.invoke(editor, "PDF exceeds 15 MB limit");

        assertFalse((Boolean) getField(editor, "stagingSyllabusBusy"));
        assertEquals("PDF exceeds 15 MB limit", getField(editor, "stagedSyllabusErrorNote"));
        assertEquals("/api/admin/ai/syllabus-stage/preview?k=tg%3Aprev", getField(editor, "stagedSyllabusUrl"));
        assertEquals("/api/exams/ex_1/syllabus?k=tg%3Aold", getField(editor, "initialStoredSyllabusUrl"));
        assertEquals("tok-old", getField(editor, "stagedReviewToken"));
        assertFalse((Boolean) getField(editor, "clearPendingSyllabus"));

        // Verify client-bound scope reconciliation strips drifted backend-inferred fields.
        JSONObject payload = new JSONObject();
        payload.put("post", "wrong_inferred_post");
        payload.put("level", "wrong_inferred_level");
        EveAdminModels.SyllabusIdentityRequest clientBound = new EveAdminModels.SyllabusIdentityRequest(
                "RPSC", "", "School Lecturer", "", "", "", "", "", "", 2026, "", false, "ex_1");
        EveAdminExamEditorHelper.applyStagedSyllabusToPayload(
                payload, "/api/admin/ai/syllabus-stage/preview?k=tg%3Anew", "new.pdf", 4096L,
                "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
                "", "signed-tok-new", clientBound);
        assertEquals("signed-tok-new", payload.optString("reviewToken"));
        assertEquals("School Lecturer", payload.optString("post"));
        assertFalse("Empty bound level must remove stale inferred level", payload.has("level"));

        // Verify outline protection: never overwrite manual outline on empty/unavailable or extracted.
        assertFalse(EveAdminExamEditorHelper.shouldAutoFillOutlineAfterStage(
                "Admin manual notes", "manual", "New extracted", "extracted"));
        assertFalse(EveAdminExamEditorHelper.shouldAutoFillOutlineAfterStage(
                "Admin manual notes", "manual", "", "unavailable"));
        assertTrue(EveAdminExamEditorHelper.shouldAutoFillOutlineAfterStage(
                "", "none", "Unit 1: History", "extracted"));
    }

    @Test
    public void detailFragment_directMultipartUploadInlineRowStatesAndStaleDiscard() throws Exception {
        EveAdminModels.AdminExamItem exam = new EveAdminModels.AdminExamItem(
                "ex_det_1", "RAS Pre", "RAS", 180, 150, "Mock 1", "1/3", "live", "")
                .withSyllabus("/api/exams/ex_det_1/syllabus?k=tg%3Acur", "current.pdf", 2048L, 1700000000000L);
        EveAdminExamDetailFragment detail = new EveAdminExamDetailFragment(
                exam, Collections.emptyList(), null);

        // 1. Busy state updates Syllabus row (ID_SYLLABUS)
        setField(detail, "syllabusUploadBusy", true);
        setField(detail, "syllabusUploadStatusText", "Uploading syllabus PDF...");
        ArrayList<UItem> busyItems = new ArrayList<>();
        busyItems.add(SettingsActivity.SettingCell.Factory.of(
                EveAdminExamDetailFragment.ID_SYLLABUS, 0, 0, 0, "Syllabus PDF", "No PDF", "Pick PDF"));
        Method applyState = EveAdminExamDetailFragment.class.getDeclaredMethod(
                "applySyllabusUploadStateToItems", ArrayList.class, boolean.class);
        applyState.setAccessible(true);
        applyState.invoke(detail, busyItems, false);
        assertEquals("Uploading syllabus PDF...", busyItems.get(0).subtext.toString());
        assertEquals("Uploading", busyItems.get(0).textValue.toString());

        // 2. Failure state preserves existing PDF name and displays Retry badge
        setField(detail, "syllabusUploadBusy", false);
        setField(detail, "syllabusUploadStatusText", "");
        setField(detail, "syllabusUploadError", "Network timeout");
        ArrayList<UItem> errItems = new ArrayList<>();
        errItems.add(SettingsActivity.SettingCell.Factory.of(
                EveAdminExamDetailFragment.ID_SYLLABUS, 0, 0, 0, "Syllabus PDF", "current.pdf", "PDF \u2713"));
        applyState.invoke(detail, errItems, false);
        String errSub = errItems.get(0).subtext.toString();
        assertTrue("Error row must include failure reason: " + errSub, errSub.contains("Network timeout"));
        assertTrue("Error row must confirm existing PDF is kept: " + errSub, errSub.contains("current.pdf"));
        assertEquals("Retry", errItems.get(0).textValue.toString());

        // 3. Stale callback rejection on destroyed / exam change / seq bump / account switch / missing session
        EveAuthManager auth = EveAuthManager.getInstance();
        int slot = org.telegram.messenger.UserConfig.selectedAccount;
        try {
            ShadowEveAuthManager.overrideProfile = true;
            ShadowEveAuthManager.stubProfile = new EveUserProfile(
                    "uid_admin_1", "EVE-1", "Admin", "admin@example.com", "", "password",
                    true, "active", true, "admin", "RAS", "", 0L, 0L, 0L, true);
            setField(detail, "syllabusUploadSeq", 5);
            EveAdminExamEditorHelper.CallbackSnapshot snap = new EveAdminExamEditorHelper.CallbackSnapshot(
                    "uid_admin_1", slot, auth.getAccountGeneration(slot), 0, 5);
            Method isStale = EveAdminExamDetailFragment.class.getDeclaredMethod(
                    "isSyllabusCallbackStale", EveAdminExamEditorHelper.CallbackSnapshot.class, String.class);
            isStale.setAccessible(true);

            assertFalse((Boolean) isStale.invoke(detail, snap, "ex_det_1"));
            assertTrue("Different examId must be rejected as stale",
                    (Boolean) isStale.invoke(detail, snap, "ex_other"));

            setField(detail, "syllabusUploadSeq", 6);
            assertTrue("Superseded uploadSeq must be rejected as stale",
                    (Boolean) isStale.invoke(detail, snap, "ex_det_1"));

            setField(detail, "syllabusUploadSeq", 5);
            setField(detail, "destroyed", true);
            assertTrue("Destroyed fragment must reject callback as stale",
                    (Boolean) isStale.invoke(detail, snap, "ex_det_1"));

            setField(detail, "destroyed", false);
            ShadowEveAuthManager.stubProfile = new EveUserProfile(
                    "uid_other_account", "EVE-2", "Other", "other@example.com", "", "password",
                    true, "active", true, "other", "RAS", "", 0L, 0L, 0L, true);
            assertTrue("Switched account UID must reject callback as stale",
                    (Boolean) isStale.invoke(detail, snap, "ex_det_1"));

            ShadowEveAuthManager.stubProfile = null;
            assertTrue("Missing admin session must fail closed and reject callback",
                    (Boolean) isStale.invoke(detail, snap, "ex_det_1"));
        } finally {
            ShadowEveAuthManager.overrideProfile = false;
            ShadowEveAuthManager.stubProfile = null;
        }

        // 4. Real loopback multipart/form-data POST via EveAdminExamsRepository
        AtomicInteger stageCalls = new AtomicInteger(0);
        AtomicReference<String> capturedBody = new AtomicReference<>("");
        String responseJson = "{\"success\":true,\"data\":{"
                + "\"staged\":true,"
                + "\"syllabusUrl\":\"/api/admin/ai/syllabus-stage/preview?k=tg%3A99\","
                + "\"syllabusFileName\":\"direct.pdf\","
                + "\"sizeBytes\":512,"
                + "\"sha256\":\"dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd\","
                + "\"verificationStatus\":\"admin_uploaded\","
                + "\"captureMethod\":\"admin_upload\","
                + "\"reviewToken\":\"signed-direct-tok\","
                + "\"post\":\"inferred_should_not_override\","
                + "\"syllabusOutline\":\"UNIT 1: Polity\","
                + "\"syllabusOutlineStatus\":\"extracted\""
                + "}}";
        byte[] responseBytes = responseJson.getBytes(StandardCharsets.UTF_8);

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(5000);
            Thread t = new Thread(() -> {
                try (Socket sock = server.accept()) {
                    InputStream is = sock.getInputStream();
                    StringBuilder headerBuf = new StringBuilder();
                    int prev = -1;
                    int cur;
                    while ((cur = is.read()) != -1) {
                        headerBuf.append((char) cur);
                        int len = headerBuf.length();
                        if (len >= 4 && headerBuf.substring(len - 4).equals("\r\n\r\n")) {
                            break;
                        }
                        prev = cur;
                    }
                    String headers = headerBuf.toString();
                    int contentLen = 0;
                    for (String line : headers.split("\r\n")) {
                        if (line.toLowerCase(java.util.Locale.US).startsWith("content-length:")) {
                            contentLen = Integer.parseInt(line.substring(15).trim());
                        }
                    }
                    ByteArrayOutputStream bodyOut = new ByteArrayOutputStream();
                    byte[] buf = new byte[1024];
                    int remaining = contentLen;
                    while (remaining > 0) {
                        int n = is.read(buf, 0, Math.min(buf.length, remaining));
                        if (n <= 0) break;
                        bodyOut.write(buf, 0, n);
                        remaining -= n;
                    }
                    stageCalls.incrementAndGet();
                    capturedBody.set(new String(bodyOut.toByteArray(), StandardCharsets.UTF_8));
                    OutputStream os = sock.getOutputStream();
                    String httpResp = "HTTP/1.1 200 OK\r\n"
                            + "Content-Type: application/json\r\n"
                            + "Content-Length: " + responseBytes.length + "\r\n"
                            + "Connection: close\r\n\r\n";
                    os.write(httpResp.getBytes(StandardCharsets.US_ASCII));
                    os.write(responseBytes);
                    os.flush();
                } catch (Throwable ignored) {
                }
            });
            t.setDaemon(true);
            t.start();

            String baseUrl = "http://127.0.0.1:" + server.getLocalPort();
            EveBackendClient client = new EveBackendClient(
                    baseUrl,
                    (method, url, bearerToken, jsonBody) ->
                            new EveBackendClient.HttpResponse(404, "{\"success\":false}"));
            EveAdminRepository fakeRepo = new EveAdminRepository(client);
            byte[] samplePdf = "%PDF-1.7\n1 0 obj\n<<>>\nendobj\ntrailer\n<<>>\n%%EOF\n"
                    .getBytes(StandardCharsets.US_ASCII);
            EveAdminModels.SyllabusIdentityRequest scope = new EveAdminModels.SyllabusIdentityRequest(
                    "RPSC", "", "", "", "", "", "", "", "", 2026, "", false, "ex_det_1");
            EveAdminModels.StagedSyllabusResult staged = fakeRepo.exams.stageOfficialSyllabusPdfMultipart(
                    "jwt-token", samplePdf, "direct.pdf", "", "admin_upload",
                    "RPSC", "RAS Pre", 2026, "", "ex_det_1", scope);
            t.join(3000);
            assertEquals(1, stageCalls.get());
            assertTrue(staged.staged);
            assertEquals("signed-direct-tok", staged.getReviewToken());
            assertTrue(capturedBody.get().contains("RAS Pre"));
            assertTrue(capturedBody.get().contains("admin_upload"));
            assertTrue(capturedBody.get().contains("ex_det_1"));
            assertTrue(capturedBody.get().contains("%PDF-1.7"));
        }
    }

    @Test
    public void readThrowableFormatter_reports15MbTooLargeInsteadOfWrongLimitOrGenericError() {
        String expectedTooLarge = EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("too_large");
        String actualOversized = EveAdminExamEditorFragment.formatPickedPdfReadThrowableMessage(
                new IllegalArgumentException("PDF exceeds 18MB limit."));
        assertEquals(expectedTooLarge, actualOversized);
        assertFalse("Must never show stale 18MB message", actualOversized.contains("18MB"));
        assertEquals("Could not read PDF file.",
                EveAdminExamEditorFragment.formatPickedPdfReadThrowableMessage(
                        new IllegalArgumentException("Unrelated error")));
        assertEquals("Could not read PDF file.",
                EveAdminExamEditorFragment.formatPickedPdfReadThrowableMessage(
                        new java.io.IOException("disk error")));
        assertEquals("Could not read PDF file.",
                EveAdminExamEditorFragment.formatPickedPdfReadThrowableMessage(null));
    }

    @Test
    public void detailStageAndCommitManualPdf_endToEndLoopbackProtectsManualOutlineAndScope() throws Exception {
        AtomicInteger stageCalls = new AtomicInteger(0);
        AtomicReference<String> capturedPutMethod = new AtomicReference<>("");
        AtomicReference<String> capturedPutUrl = new AtomicReference<>("");
        AtomicReference<String> capturedPutBody = new AtomicReference<>("");
        String stageRespJson = "{\"success\":true,\"data\":{"
                + "\"staged\":true,"
                + "\"syllabusUrl\":\"/api/admin/ai/syllabus-stage/preview?k=tg%3Ae2e\","
                + "\"syllabusFileName\":\"direct-e2e.pdf\","
                + "\"sizeBytes\":256,"
                + "\"sha256\":\"eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee\","
                + "\"verificationStatus\":\"admin_uploaded\","
                + "\"captureMethod\":\"admin_upload\","
                + "\"reviewToken\":\"signed-detail-tok\","
                + "\"post\":\"backend_inferred_post\","
                + "\"level\":\"backend_inferred_level\","
                + "\"syllabusOutline\":\"UNIT 1: Extracted should NOT overwrite manual\","
                + "\"syllabusOutlineStatus\":\"extracted\""
                + "}}";
        byte[] stageRespBytes = stageRespJson.getBytes(StandardCharsets.UTF_8);

        try (ServerSocket server = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(5000);
            Thread t = new Thread(() -> {
                try (Socket sock = server.accept()) {
                    InputStream is = sock.getInputStream();
                    StringBuilder headerBuf = new StringBuilder();
                    int cur;
                    while ((cur = is.read()) != -1) {
                        headerBuf.append((char) cur);
                        int len = headerBuf.length();
                        if (len >= 4 && headerBuf.substring(len - 4).equals("\r\n\r\n")) {
                            break;
                        }
                    }
                    String headers = headerBuf.toString();
                    int contentLen = 0;
                    for (String line : headers.split("\r\n")) {
                        if (line.toLowerCase(java.util.Locale.US).startsWith("content-length:")) {
                            contentLen = Integer.parseInt(line.substring(15).trim());
                        }
                    }
                    int remaining = contentLen;
                    byte[] buf = new byte[1024];
                    while (remaining > 0) {
                        int n = is.read(buf, 0, Math.min(buf.length, remaining));
                        if (n <= 0) break;
                        remaining -= n;
                    }
                    stageCalls.incrementAndGet();
                    OutputStream os = sock.getOutputStream();
                    String httpResp = "HTTP/1.1 200 OK\r\n"
                            + "Content-Type: application/json\r\n"
                            + "Content-Length: " + stageRespBytes.length + "\r\n"
                            + "Connection: close\r\n\r\n";
                    os.write(httpResp.getBytes(StandardCharsets.US_ASCII));
                    os.write(stageRespBytes);
                    os.flush();
                } catch (Throwable ignored) {
                }
            });
            t.setDaemon(true);
            t.start();

            String baseUrl = "http://127.0.0.1:" + server.getLocalPort();
            EveBackendClient client = new EveBackendClient(
                    baseUrl,
                    (method, url, bearerToken, jsonBody) -> {
                        if ("PUT".equalsIgnoreCase(method) && url.contains("/api/exams/ex_det_e2e")) {
                            capturedPutMethod.set(method);
                            capturedPutUrl.set(url);
                            capturedPutBody.set(jsonBody != null ? jsonBody : "");
                            return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{}}");
                        }
                        return new EveBackendClient.HttpResponse(
                                200, "{\"success\":true,\"data\":{\"exams\":[],\"generatedTests\":[]}}");
                    });
            EveAdminRepository fakeRepo = new EveAdminRepository(client);
            EveAdminModels.AdminExamItem exam = new EveAdminModels.AdminExamItem(
                    "ex_det_e2e", "RAS Pre", "RAS", 180, 150, "Mock 1", "1/3", "live", "")
                    .withSyllabus("/api/exams/ex_det_e2e/syllabus?k=tg%3Aold", "old.pdf", 1024L, 1700000000000L);
            EveAdminExamDetailFragment detail = new EveAdminExamDetailFragment(
                    exam, Collections.emptyList(), null);
            setField(detail, "repo", fakeRepo);
            setField(detail, "syllabusUploadBusy", true);
            setField(detail, "syllabusUploadSeq", 11);

            EveAuthManager auth = EveAuthManager.getInstance();
            int slot = org.telegram.messenger.UserConfig.selectedAccount;
            byte[] samplePdf = "%PDF-1.7\n1 0 obj\n<<>>\nendobj\ntrailer\n<<>>\n%%EOF\n"
                    .getBytes(StandardCharsets.US_ASCII);
            EveAdminModels.SyllabusIdentityRequest scope = new EveAdminModels.SyllabusIdentityRequest(
                    "RPSC", "", "", "", "", "", "", "", "", 2026, "", false, "ex_det_e2e");
            try {
                ShadowEveAuthManager.overrideProfile = true;
                ShadowEveAuthManager.stubProfile = new EveUserProfile(
                        "uid_admin_e2e", "EVE-9", "Admin", "admin@example.com", "", "password",
                        true, "active", true, "admin", "RAS", "", 0L, 0L, 0L, true);
                ShadowEveAdminRepository.overrideToken = "jwt-e2e-token";
                EveAdminExamEditorHelper.CallbackSnapshot snap = new EveAdminExamEditorHelper.CallbackSnapshot(
                        "uid_admin_e2e", slot, auth.getAccountGeneration(slot), 0, 11);

                Method stageAndCommit = EveAdminExamDetailFragment.class.getDeclaredMethod(
                        "stageAndCommitManualPdf",
                        EveAdminModels.AdminExamItem.class,
                        String.class,
                        String.class,
                        EveAdminModels.SyllabusIdentityRequest.class,
                        int.class,
                        byte[].class,
                        String.class,
                        EveAdminExamEditorHelper.CallbackSnapshot.class);
                stageAndCommit.setAccessible(true);
                stageAndCommit.invoke(detail, exam, "/api/exams/ex_det_e2e/syllabus?k=tg%3Aold",
                        "Admin manual syllabus notes", scope, 2026, samplePdf, "direct-e2e.pdf", snap);
                t.join(3000);
                Shadows.shadowOf(Looper.getMainLooper()).idle();
            } finally {
                ShadowEveAdminRepository.overrideToken = null;
                ShadowEveAuthManager.overrideProfile = false;
                ShadowEveAuthManager.stubProfile = null;
            }

            assertEquals(1, stageCalls.get());
            assertEquals("PUT", capturedPutMethod.get());
            assertTrue("PUT URL must target exam: " + capturedPutUrl.get(),
                    capturedPutUrl.get().endsWith("/api/exams/ex_det_e2e"));
            JSONObject putPayload = new JSONObject(capturedPutBody.get());
            assertEquals("/api/exams/ex_det_e2e/syllabus?k=tg%3Aold", putPayload.optString("expectedSyllabusUrl"));
            assertEquals("signed-detail-tok", putPayload.optString("reviewToken"));
            assertEquals("RPSC", putPayload.optString("boardName"));
            assertEquals(2026, putPayload.optInt("officialYear"));
            assertFalse("Backend-inferred post must NOT be forwarded in strict scope", putPayload.has("post"));
            assertFalse("Backend-inferred level must NOT be forwarded in strict scope", putPayload.has("level"));
            assertFalse("Manual outline must NOT be overwritten", putPayload.has("syllabusOutline"));
            assertFalse("Busy flag must clear after commit succeeds", (Boolean) getField(detail, "syllabusUploadBusy"));
            assertEquals("", getField(detail, "syllabusUploadError"));
        }
    }

    @Test
    public void editorAndDetailSources_haveNoModalConfirmSheetInvocation() throws Exception {
        java.nio.file.Path editorPath = resolveRepoRelativePath(
                "src/main/java/org/telegram/ui/eve/admin/EveAdminExamEditorFragment.java",
                "android/TMessagesProj/src/main/java/org/telegram/ui/eve/admin/EveAdminExamEditorFragment.java");
        java.nio.file.Path detailPath = resolveRepoRelativePath(
                "src/main/java/org/telegram/ui/eve/admin/EveAdminExamDetailFragment.java",
                "android/TMessagesProj/src/main/java/org/telegram/ui/eve/admin/EveAdminExamDetailFragment.java");
        assertNotNull("EveAdminExamEditorFragment.java must be found", editorPath);
        assertNotNull("EveAdminExamDetailFragment.java must be found", detailPath);

        String editorSrc = new String(java.nio.file.Files.readAllBytes(editorPath), StandardCharsets.UTF_8);
        assertFalse("Editor must not instantiate EveConfirmOfficialPdfSheet",
                editorSrc.contains("EveConfirmOfficialPdfSheet"));
        assertTrue("Editor must pre-check URI file size before streaming",
                editorSrc.contains("queryUriFileSize(appCtx, uri)"));
        assertTrue("Editor must map readUriBytes oversize errors to 15 MB too_large",
                editorSrc.contains("formatPickedPdfReadThrowableMessage(t)"));
        assertTrue("Editor must require exam name before opening picker to avoid REVIEW_TOKEN_SCOPE_MISMATCH",
                editorSrc.contains("Enter the exam name first before attaching a syllabus PDF."));

        String detailSrc = new String(java.nio.file.Files.readAllBytes(detailPath), StandardCharsets.UTF_8);
        assertFalse("Detail must not instantiate EveConfirmOfficialPdfSheet",
                detailSrc.contains("EveConfirmOfficialPdfSheet"));
        assertTrue("Detail must map readUriBytes oversize errors to 15 MB too_large",
                detailSrc.contains("formatPickedPdfReadThrowableMessage(ex)"));
        assertTrue("Detail sheet must guard Remove/Reassign while upload is busy",
                detailSrc.contains("if (hasSyllabusPdfRight() && !syllabusUploadBusy)"));
        assertTrue("Detail sheet must guard Share while upload is busy",
                detailSrc.contains("if (!childSubExams.isEmpty() && hasSyllabusPdfRight() && !syllabusUploadBusy)"));
    }

    private static java.nio.file.Path resolveRepoRelativePath(String modulePath, String repoPath) {
        java.nio.file.Path p1 = java.nio.file.Paths.get(modulePath);
        if (java.nio.file.Files.exists(p1)) return p1;
        java.nio.file.Path p2 = java.nio.file.Paths.get(repoPath);
        if (java.nio.file.Files.exists(p2)) return p2;
        return null;
    }

    private static View getCustomView(EveConfirmOfficialPdfSheet sheet) {
        try {
            Field f = org.telegram.ui.ActionBar.BottomSheet.class.getDeclaredField("customView");
            f.setAccessible(true);
            return (View) f.get(sheet);
        } catch (Exception e) {
            throw new AssertionError("Failed to read BottomSheet.customView", e);
        }
    }

    private static <T extends View> T findFirstOfType(View root, Class<T> type) {
        if (type.isInstance(root)) {
            return type.cast(root);
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                T found = findFirstOfType(vg.getChildAt(i), type);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static TextView findTextViewByText(View root, String text) {
        if (root instanceof TextView) {
            CharSequence cs = ((TextView) root).getText();
            if (cs != null && text.contentEquals(cs)) {
                return (TextView) root;
            }
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                TextView found = findTextViewByText(vg.getChildAt(i), text);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static int getBottomRelativeTo(View target, View ancestor) {
        int bottom = target.getBottom();
        View cur = target;
        while (cur != ancestor && cur.getParent() instanceof View) {
            View parent = (View) cur.getParent();
            if (parent == ancestor) {
                return bottom;
            }
            bottom += parent.getTop();
            cur = parent;
        }
        return bottom;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name + " on " + target.getClass().getName());
    }

    private static Object getField(Object target, String name) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name + " on " + target.getClass().getName());
    }
}
