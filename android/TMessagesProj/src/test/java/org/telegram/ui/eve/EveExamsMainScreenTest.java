package org.telegram.ui.eve;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;

import androidx.test.core.app.ApplicationProvider;

import org.json.JSONArray;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Cells.DialogCell;
import org.telegram.ui.eve.admin.EveAdminUiChrome;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.exams.EveExamDialogsMapper;
import org.telegram.ui.eve.exams.EveExamModels;
import org.telegram.ui.eve.exams.EveExamRepository;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Behavioral regression tests for Mission 2 (Main Screen: Chats becomes Exams).
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, application = Application.class)
public class EveExamsMainScreenTest {

    private Context appContext;

    @Before
    public void setUp() {
        appContext = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = appContext;
        ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
    }

    @Test
    public void bottomTabAndSearchStrings_matchEveExamsSpecification() {
        assertEquals("Exams", appContext.getString(R.string.MainTabsExams));
        assertEquals("Search exams", appContext.getString(R.string.SearchExams));
        assertFalse(appContext.getString(R.string.EveExamsEmptyTitle).toLowerCase().contains("telegram"));
        assertFalse(appContext.getString(R.string.EveExamsAuthTitle).toLowerCase().contains("telegram"));
    }

    @Test
    public void parseAndMapRealBackendCatalog_populatesCustomDialogAndFiltersPaused() throws Exception {
        JSONArray exams = new JSONArray("["
                + "{\"id\":\"ex-ssc\",\"examName\":\"SSC CGL Tier 1\",\"timeLimitMinutes\":60,\"category\":\"SSC\",\"questionCount\":100,\"publishMode\":\"inherit\",\"parentExamId\":\"\"},"
                + "{\"id\":\"ex-upsc\",\"examName\":\"UPSC Prelims\",\"timeLimitMinutes\":120,\"category\":\"UPSC\",\"questionCount\":100,\"publishMode\":\"live\",\"parentExamId\":\"\"},"
                + "{\"id\":\"ex-sub\",\"examName\":\"SSC Quant Drill\",\"timeLimitMinutes\":20,\"category\":\"SSC\",\"questionCount\":25,\"publishMode\":\"live\",\"parentExamId\":\"ex-ssc\"},"
                + "{\"id\":\"ex-paused\",\"examName\":\"Paused Exam\",\"timeLimitMinutes\":30,\"category\":\"Other\",\"questionCount\":20,\"publishMode\":\"paused\",\"parentExamId\":\"\"},"
                + "{\"id\":\"ex-draft\",\"examName\":\"Draft Exam\",\"timeLimitMinutes\":30,\"category\":\"Other\",\"questionCount\":20,\"publishMode\":\"draft\",\"parentExamId\":\"\"},"
                + "{\"id\":\"ex-arch\",\"examName\":\"Archived Exam\",\"timeLimitMinutes\":30,\"category\":\"Other\",\"questionCount\":20,\"publishMode\":\"archived\",\"parentExamId\":\"\"},"
                + "{\"id\":\"ex-sub-hidden-parent\",\"examName\":\"Hidden Parent Sub\",\"timeLimitMinutes\":30,\"category\":\"Other\",\"questionCount\":20,\"publishMode\":\"live\",\"parentExamId\":\"ex-draft\"}"
                + "]");
        JSONArray tests = new JSONArray("["
                + "{\"id\":\"t1\",\"examId\":\"ex-ssc\",\"examName\":\"SSC CGL Tier 1\",\"testNumber\":\"Mock 1\",\"title\":\"Full Mock 1\",\"generatedAt\":1700000000000,\"status\":\"live\",\"questionCount\":100},"
                + "{\"id\":\"t2\",\"examId\":\"ex-ssc\",\"examName\":\"SSC CGL Tier 1\",\"testNumber\":\"Mock 2\",\"title\":\"Full Mock 2\",\"generatedAt\":1700100000000,\"status\":\"published\",\"questionCount\":100},"
                + "{\"id\":\"t3\",\"examId\":\"ex-ssc\",\"examName\":\"SSC CGL Tier 1\",\"testNumber\":\"Mock 3\",\"title\":\"Draft Mock 3\",\"generatedAt\":1700200000000,\"status\":\"paused\",\"questionCount\":100}"
                + "]");

        List<EveExamModels.ExamSummary> parsed = EveExamRepository.parseExamCatalog(exams, tests);
        assertEquals(2, parsed.size());
        assertEquals("SSC CGL Tier 1", parsed.get(0).examName);
        assertEquals(2, parsed.get(0).liveTestCount);
        assertEquals("Full Mock 2", parsed.get(0).nextTestLabel);
        assertEquals(1700100000, parsed.get(0).latestTestTimestampSec);
        assertEquals("UPSC Prelims", parsed.get(1).examName);
        assertEquals(0, parsed.get(1).liveTestCount);

        DialogCell.CustomDialog dialog = EveExamDialogsMapper.toCustomDialog(parsed.get(0));
        assertEquals("SSC CGL Tier 1", dialog.name);
        assertEquals(0, dialog.unread_count);
        assertTrue(dialog.message.contains("SSC"));
        assertTrue(dialog.message.contains("60 min"));
        assertTrue(dialog.message.contains("100 Qs"));
        assertTrue(dialog.message.contains("Full Mock 2"));
        assertFalse(dialog.verified);

        List<EveExamModels.ExamSummary> filtered = EveExamDialogsMapper.filterExams(parsed, "upsc");
        assertEquals(1, filtered.size());
        assertEquals("ex-upsc", filtered.get(0).id);

        // Search strictly excludes Sub-Exams even if passed in, and excludes test label/number matches.
        List<EveExamModels.ExamSummary> allIncludingSub = EveExamRepository.parseAllExamsCatalog(
                exams, tests, Collections.emptySet());
        assertEquals(3, allIncludingSub.size());
        List<EveExamModels.ExamSummary> onlyMainSsc = EveExamDialogsMapper.filterExams(allIncludingSub, "SSC");
        assertEquals(1, onlyMainSsc.size());
        assertEquals("ex-ssc", onlyMainSsc.get(0).id);
        assertTrue(EveExamDialogsMapper.filterExams(allIncludingSub, "Quant Drill").isEmpty());
        assertTrue(EveExamDialogsMapper.filterExams(allIncludingSub, "Full Mock 2").isEmpty());
        assertTrue(EveExamDialogsMapper.filterExams(allIncludingSub, "Draft").isEmpty());
        assertTrue(EveExamDialogsMapper.filterExams(allIncludingSub, "Archived").isEmpty());

        EveExamModels.ExamSummary draftSummary = new EveExamModels.ExamSummary(
                "d1", "Draft", 30, "SSC", 20, "T1", "0", "", "draft", 0L, 0, "", 0, false);
        assertTrue(draftSummary.isHidden());
        assertTrue(draftSummary.isPaused());
    }

    @Test
    public void backendClient_fetchExamsAndTests_parsesArrayPayloadWithAuthHeader() throws Exception {
        AtomicBoolean sawBearer = new AtomicBoolean(false);
        EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) -> {
            sawBearer.set("firebase-jwt".equals(token));
            if (url.endsWith("/api/exams")) {
                return new EveBackendClient.HttpResponse(200,
                        "{\"success\":true,\"data\":[{\"id\":\"ex1\",\"examName\":\"RRB NTPC\",\"timeLimitMinutes\":90,\"category\":\"Railways\",\"questionCount\":100}]}");
            }
            return new EveBackendClient.HttpResponse(200,
                    "{\"success\":true,\"data\":[{\"id\":\"gt1\",\"examId\":\"ex1\",\"title\":\"Shift 1 Mock\",\"status\":\"live\",\"questionCount\":100,\"generatedAt\":1700000000000}]}");
        });

        JSONArray exams = client.fetchExamsJson("firebase-jwt");
        JSONArray tests = client.fetchGeneratedTestsJson("firebase-jwt", "ex1");
        assertTrue(sawBearer.get());
        assertEquals(1, exams.length());
        assertEquals(1, tests.length());
        List<EveExamModels.ExamSummary> catalog = EveExamRepository.parseExamCatalog(exams, tests);
        assertEquals(1, catalog.size());
        assertEquals("RRB NTPC", catalog.get(0).examName);
        assertEquals(1, catalog.get(0).liveTestCount);
    }

    @Test
    public void emptyStateResolution_mapsLoadStatesToEveCopyWithoutTelegramStrings() {
        EveExamDialogsMapper.EmptyStateSpec loading = EveExamDialogsMapper.resolveEmptyState(
                EveExamModels.LoadState.LOADING, "", "");
        assertNotNull(loading);
        assertTrue(loading.autoRepeat);
        assertEquals(R.string.EveExamsLoadingTitle, loading.titleRes);
        assertFalse(appContext.getString(loading.titleRes).toLowerCase().contains("telegram"));

        EveExamDialogsMapper.EmptyStateSpec auth = EveExamDialogsMapper.resolveEmptyState(
                EveExamModels.LoadState.AUTH_REQUIRED, "", "");
        assertFalse(auth.autoRepeat);
        assertEquals(R.string.EveExamsAuthTitle, auth.titleRes);
        assertFalse(appContext.getString(auth.helpRes).toLowerCase().contains("telegram"));

        EveExamDialogsMapper.EmptyStateSpec searchEmpty = EveExamDialogsMapper.resolveEmptyState(
                EveExamModels.LoadState.LOADED, "ssc", "");
        assertEquals(R.string.EveExamsSearchEmptyTitle, searchEmpty.titleRes);
        assertFalse(appContext.getString(searchEmpty.helpRes).toLowerCase().contains("telegram"));

        EveExamDialogsMapper.EmptyStateSpec empty = EveExamDialogsMapper.resolveEmptyState(
                EveExamModels.LoadState.EMPTY, "", "");
        assertEquals(R.string.EveExamsEmptyTitle, empty.titleRes);
        assertFalse(appContext.getString(empty.helpRes).toLowerCase().contains("telegram"));

        EveExamDialogsMapper.EmptyStateSpec error = EveExamDialogsMapper.resolveEmptyState(
                EveExamModels.LoadState.ERROR, "", "HTTP 503");
        assertEquals(R.string.EveExamsErrorTitle, error.titleRes);
        assertEquals("HTTP 503", error.errorPrefix);
    }

    @Test
    public void pinnedExams_sortFirstMapCustomDialogAndBindPinRoutes() throws Exception {
        JSONArray exams = new JSONArray("["
                + "{\"id\":\"ex-a\",\"examName\":\"Alpha Exam\",\"timeLimitMinutes\":60,\"category\":\"SSC\",\"questionCount\":50,\"publishMode\":\"live\",\"parentExamId\":\"\"},"
                + "{\"id\":\"ex-b\",\"examName\":\"Beta Exam\",\"timeLimitMinutes\":60,\"category\":\"UPSC\",\"questionCount\":50,\"publishMode\":\"live\",\"parentExamId\":\"\"},"
                + "{\"id\":\"ex-c\",\"examName\":\"Charlie Exam\",\"timeLimitMinutes\":60,\"category\":\"RRB\",\"questionCount\":50,\"publishMode\":\"live\",\"parentExamId\":\"\"}"
                + "]");
        JSONArray tests = new JSONArray("[]");

        List<EveExamModels.ExamSummary> parsed = EveExamRepository.parseExamCatalog(
                exams, tests, Collections.singleton("ex-c"));
        assertEquals(3, parsed.size());
        assertEquals("ex-c", parsed.get(0).id);
        assertTrue(parsed.get(0).isPinned);
        assertEquals("ex-a", parsed.get(1).id);
        assertFalse(parsed.get(1).isPinned);
        assertEquals("ex-b", parsed.get(2).id);
        assertFalse(parsed.get(2).isPinned);

        DialogCell.CustomDialog pinnedDialog = EveExamDialogsMapper.toCustomDialog(parsed.get(0));
        DialogCell.CustomDialog regularDialog = EveExamDialogsMapper.toCustomDialog(parsed.get(1));
        assertTrue(pinnedDialog.pinned);
        assertFalse(regularDialog.pinned);

        List<EveExamModels.ExamSummary> filtered = EveExamDialogsMapper.filterExams(parsed, "exam");
        assertEquals("ex-c", filtered.get(0).id);

        EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) -> {
            assertEquals("jwt-1", token);
            if ("GET".equals(method) && url.endsWith("/api/pins")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":[\"ex-c\"]}");
            }
            if ("POST".equals(method) && url.endsWith("/api/pins/ex-b/toggle")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{\"isPinned\":true}}");
            }
            return new EveBackendClient.HttpResponse(404, "{}");
        });
        JSONArray pins = client.fetchPinnedExamIdsJson("jwt-1");
        assertEquals(1, pins.length());
        assertEquals("ex-c", pins.getString(0));
        assertTrue(client.toggleExamPin("jwt-1", "ex-b"));
    }

    @Test
    public void sixUpgrades_appConfigMaintenanceChannelAndTestAvatarsWorkCleanly() throws Exception {
        final java.util.concurrent.atomic.AtomicReference<String> signaledMsg = new java.util.concurrent.atomic.AtomicReference<>();
        EveBackendClient.setMaintenanceSignalListener(signaledMsg::set);

        try {
            EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) -> {
                if (url.endsWith("/api/app-config")) {
                    return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{"
                            + "\"maintenanceMode\":true,\"maintenanceMessage\":\"Upgrading D1 clusters\","
                            + "\"minSupportedVersionCode\":5,\"defaultPublishMode\":\"live\","
                            + "\"announcementChannelName\":\"EVE Updates\","
                            + "\"announcementChannelAvatarUrl\":\"/api/announcement-channel/avatar?v=3\"}}");
                }
                if (url.endsWith("/api/exams")) {
                    return new EveBackendClient.HttpResponse(503,
                            "{\"success\":false,\"code\":\"MAINTENANCE_MODE\",\"maintenanceMessage\":\"Upgrading D1 clusters\"}");
                }
                return new EveBackendClient.HttpResponse(404, "{}");
            });

            EveBackendClient.AppConfigResult cfg = client.fetchPublicAppConfig();
            assertTrue(cfg.maintenanceMode);
            assertEquals("Upgrading D1 clusters", cfg.maintenanceMessage);
            assertEquals(5, cfg.minSupportedVersionCode);
            assertEquals("EVE Updates", cfg.announcementChannelName);
            assertEquals("/api/announcement-channel/avatar?v=3", cfg.announcementChannelAvatarUrl);

            try {
                client.fetchExamsJson("student-jwt");
                org.junit.Assert.fail("Expected 503 MAINTENANCE_MODE BackendException");
            } catch (EveBackendClient.BackendException expected) {
                assertEquals(503, expected.httpStatus);
                assertTrue(expected.maintenanceMode);
                assertEquals(EveBackendClient.ErrorKind.MAINTENANCE_MODE, expected.kind);
                assertEquals("Upgrading D1 clusters", expected.maintenanceMessage);
            }
            assertEquals("Upgrading D1 clusters", signaledMsg.get());
        } finally {
            EveBackendClient.setMaintenanceSignalListener(null);
        }

        // Mock test avatars & Announcements Channel pinned DialogCell mapping
        JSONArray tests = new JSONArray("[{"
                + "\"id\":\"gt-1\",\"examId\":\"ex-1\",\"examName\":\"SSC\",\"title\":\"Mock 1\","
                + "\"status\":\"live\",\"questionCount\":25,\"generatedAt\":1000,"
                + "\"avatarUrl\":\"/api/generated-tests/gt-1/avatar?v=2\""
                + "}]");
        List<EveExamModels.GeneratedTestSummary> parsedTests = EveExamRepository.parseGeneratedTests(tests);
        assertEquals(1, parsedTests.size());
        assertEquals("/api/generated-tests/gt-1/avatar?v=2", parsedTests.get(0).avatarUrl);

        EveExamRepository.AnnouncementChannelSummary ch = new EveExamRepository.AnnouncementChannelSummary(
                "EVE Updates",
                "/api/announcement-channel/avatar?v=3",
                "New Mock 1 live",
                1700000000,
                1700000000000L,
                3);
        DialogCell.CustomDialog channelDialog = EveExamDialogsMapper.toAnnouncementChannelDialog(ch);
        assertTrue(channelDialog.verified);
        assertTrue(channelDialog.pinned);
        assertEquals(-90002, channelDialog.id);
        assertEquals("EVE Updates", channelDialog.name);
        assertEquals("New Mock 1 live", channelDialog.message);
        assertEquals(3, channelDialog.unread_count);
        assertEquals("/api/announcement-channel/avatar?v=3", channelDialog.avatarUrl);
    }

    @Test
    public void animatedAvatarDescriptors_blankWhiteGuardAndCatalogMappingWorkCleanly() throws Exception {
        // 1. Animated emoji & sticker descriptor roundtrip -> VideoSize markup
        EveAnimatedEmojiHelper.AnimatedAvatarSpec emojiSpec =
                EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor("tg_anim:123456:FF112233,FF445566");
        assertNotNull(emojiSpec);
        assertFalse(emojiSpec.isSticker);
        assertEquals(123456L, emojiSpec.documentId);
        TLRPC.VideoSize emojiMarkup = EveAnimatedEmojiHelper.toVideoSizeMarkup(emojiSpec);
        assertTrue(emojiMarkup instanceof TLRPC.TL_videoSizeEmojiMarkup);
        assertEquals(123456L, ((TLRPC.TL_videoSizeEmojiMarkup) emojiMarkup).emoji_id);

        EveAnimatedEmojiHelper.AnimatedAvatarSpec stickerSpec =
                EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor("tg_anim_st:100:200:300:112233,445566");
        assertNotNull(stickerSpec);
        assertTrue(stickerSpec.isSticker);
        assertEquals(100L, stickerSpec.stickersetId);
        assertEquals(200L, stickerSpec.stickersetAccessHash);
        assertEquals(300L, stickerSpec.stickerId);
        TLRPC.VideoSize stickerMarkup = EveAnimatedEmojiHelper.toVideoSizeMarkup(stickerSpec);
        assertTrue(stickerMarkup instanceof TLRPC.TL_videoSizeStickerMarkup);
        assertEquals(300L, ((TLRPC.TL_videoSizeStickerMarkup) stickerMarkup).sticker_id);

        // 2. Exam & channel CustomDialog mapping preserves avatarEmoji
        JSONArray exams = new JSONArray("[{"
                + "\"id\":\"ex-anim\",\"examName\":\"Police\",\"timeLimitMinutes\":60,\"category\":\"State\","
                + "\"questionCount\":50,\"publishMode\":\"live\",\"parentExamId\":\"\","
                + "\"avatarUrl\":\"/api/exams/ex-anim/avatar?v=1\","
                + "\"avatarEmoji\":\"tg_anim:123456:FF112233,FF445566\""
                + "}]");
        List<EveExamModels.ExamSummary> parsed = EveExamRepository.parseExamCatalog(exams, new JSONArray(), Collections.emptySet());
        assertEquals(1, parsed.size());
        DialogCell.CustomDialog examDialog = EveExamDialogsMapper.toCustomDialog(parsed.get(0));
        assertEquals("tg_anim:123456:FF112233,FF445566", examDialog.avatarEmoji);

        EveExamRepository.AnnouncementChannelSummary ch = new EveExamRepository.AnnouncementChannelSummary(
                "EVE Updates", "", "Latest", 1700000000, 1700000000000L, 1,
                "tg_anim_st:100:200:300:112233,445566");
        DialogCell.CustomDialog chDialog = EveExamDialogsMapper.toAnnouncementChannelDialog(ch);
        assertEquals("tg_anim_st:100:200:300:112233,445566", chDialog.avatarEmoji);

        // 3. Blank solid-white bitmap guard for broken avatar fallback
        assertTrue(EveAdminUiChrome.isBlankWhiteBitmap(null));
        Bitmap whiteBmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888);
        whiteBmp.eraseColor(Color.WHITE);
        assertTrue(EveAdminUiChrome.isBlankWhiteBitmap(whiteBmp));
        whiteBmp.recycle();

        Bitmap coloredBmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888);
        coloredBmp.eraseColor(0xFF1E88E5);
        assertFalse(EveAdminUiChrome.isBlankWhiteBitmap(coloredBmp));
        coloredBmp.recycle();

        // 4. Sticker descriptor short_name preservation & zero-color guard
        String withShortName = EveAnimatedEmojiHelper.encodeAnimatedStickerAvatarDescriptor(
                100L, 200L, "MyPackName", 300L, new int[] { 0, 0xFF112233 }, EveAnimatedEmojiHelper.PLAYBACK_TWICE);
        assertTrue(withShortName.length() <= 128);
        assertTrue(withShortName.contains("@MyPackName"));
        assertFalse("Zero color entry must not serialize opaque black 000000", withShortName.contains(":000000"));
        assertTrue(withShortName.endsWith("|2x"));

        EveAnimatedEmojiHelper.AnimatedAvatarSpec parsedWithName =
                EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(withShortName);
        assertNotNull(parsedWithName);
        assertTrue(parsedWithName.isSticker);
        assertEquals(100L, parsedWithName.stickersetId);
        assertEquals(200L, parsedWithName.stickersetAccessHash);
        assertEquals("MyPackName", parsedWithName.stickersetShortName);
        assertEquals(300L, parsedWithName.stickerId);
        assertEquals(EveAnimatedEmojiHelper.PLAYBACK_TWICE, parsedWithName.playbackMode);

        TLRPC.VideoSize idPlusNameMarkup = EveAnimatedEmojiHelper.toVideoSizeMarkup(parsedWithName);
        assertTrue(idPlusNameMarkup instanceof TLRPC.TL_videoSizeStickerMarkup);
        TLRPC.TL_videoSizeStickerMarkup typedIdPlusName = (TLRPC.TL_videoSizeStickerMarkup) idPlusNameMarkup;
        assertTrue(typedIdPlusName.stickerset instanceof TLRPC.TL_inputStickerSetID);
        assertEquals("MyPackName", typedIdPlusName.stickerset.short_name);

        // When setId == 0 and short_name is present, markup resolves to TL_inputStickerSetShortName
        String shortOnly = EveAnimatedEmojiHelper.encodeAnimatedStickerAvatarDescriptor(
                0L, 0L, "FallbackPack", 444L, new int[] { 0xFF224466 }, null);
        EveAnimatedEmojiHelper.AnimatedAvatarSpec shortOnlySpec =
                EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(shortOnly);
        assertNotNull(shortOnlySpec);
        TLRPC.VideoSize shortOnlyMarkup = EveAnimatedEmojiHelper.toVideoSizeMarkup(shortOnlySpec);
        assertTrue(shortOnlyMarkup instanceof TLRPC.TL_videoSizeStickerMarkup);
        TLRPC.TL_videoSizeStickerMarkup typedShortOnly = (TLRPC.TL_videoSizeStickerMarkup) shortOnlyMarkup;
        assertTrue(typedShortOnly.stickerset instanceof TLRPC.TL_inputStickerSetShortName);
        assertEquals("FallbackPack", typedShortOnly.stickerset.short_name);
    }

    @Test
    public void homeExamsDialogsMapper_usesPlainTypeAndStableSearchOffsets() {
        EveExamModels.ExamSummary exam = new EveExamModels.ExamSummary(
                "ex-r1", "RAS Prelims", 180, "RPSC", 150, "Mock 1", "1/3", "", "live",
                1700000000000L, 1, "Mock 1", 1700000000, true,
                "/api/exams/ex-r1/avatar?v=1", "", 2);
        DialogCell.CustomDialog examDialog = EveExamDialogsMapper.toCustomDialog(exam);
        assertEquals("Exam row must use type=0 so DialogCell never prepends 'You: '", 0, examDialog.type);

        EveExamRepository.AnnouncementChannelSummary ch = new EveExamRepository.AnnouncementChannelSummary(
                "Announcements", "/api/announcement-channel/avatar?v=1", "New live test", 1700000100, 1700000100000L, 2);
        DialogCell.CustomDialog channelDialog = EveExamDialogsMapper.toAnnouncementChannelDialog(ch);
        assertEquals("Announcement channel must use type=0 so DialogCell never draws green Secret-Chat lock", 0, channelDialog.type);
        assertTrue(channelDialog.verified);

        EveExamModels.ExamSummary updatedExamSameAvatar = new EveExamModels.ExamSummary(
                "ex-r1", "RAS Prelims Updated", 180, "RPSC", 150, "Mock 2", "1/3", "", "live",
                1700000050000L, 2, "Mock 2", 1700000050, true,
                "/api/exams/ex-r1/avatar?v=1", "", 2);
        assertTrue(EveExamDialogsMapper.hasSameExamAvatarsAndOrder(
                Collections.singletonList(exam), Collections.singletonList(updatedExamSameAvatar)));

        assertEquals(-48f, EveExamDialogsMapper.computeHomeSearchPageOffset(1f, 48, 0f), 0.01f);
        assertEquals(0f, EveExamDialogsMapper.computeHomeSearchPageOffset(1f, 48, -48f), 0.01f);
        assertEquals(0f, EveExamDialogsMapper.computeHomeSearchPageOffset(0f, 48, 0f), 0.01f);
    }
}
