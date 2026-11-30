package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import androidx.test.core.app.ApplicationProvider;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.EditTextEmoji;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.auth.EveTelegramSessionManager;

import android.os.Bundle;
import java.util.concurrent.atomic.AtomicReference;

/**
 * T7 Robolectric tests verifying T4/T6 class splits and Android UI chrome helpers.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, application = Application.class)
public class EveAdminChromeT7Test {

    @Test
    public void t4AndT6SplitClassesAndFragmentsExist() throws Exception {
        ClassLoader cl = EveAdminChromeT7Test.class.getClassLoader();
        String[] requiredClasses = {
                "org.telegram.ui.eve.admin.EveAdminDialogUi",
                "org.telegram.ui.eve.admin.EveAdminExamDialogs",
                "org.telegram.ui.eve.admin.EveAdminQuestionDialogs",
                "org.telegram.ui.eve.admin.EveAdminOperationsDialogs",
                "org.telegram.ui.eve.admin.EveAdminAvatarChrome",
                "org.telegram.ui.eve.admin.EveAdminFormatting",
                "org.telegram.ui.eve.admin.EveAdminRepoCore",
                "org.telegram.ui.eve.admin.EveAdminExamsRepository",
                "org.telegram.ui.eve.admin.EveAdminStudentsRepository",
                "org.telegram.ui.eve.admin.EveAdminRevenueRepository",
                "org.telegram.ui.eve.admin.EveAdminContentRepository",
                "org.telegram.ui.eve.admin.EveAdminSystemRepository",
                "org.telegram.ui.eve.admin.EveAdminExamModels",
                "org.telegram.ui.eve.admin.EveAdminUserModels",
                "org.telegram.ui.eve.admin.EveAdminRevenueModels",
                "org.telegram.ui.eve.admin.EveAdminContentModels",
                "org.telegram.ui.eve.admin.EveAdminSystemModels",
                "org.telegram.ui.eve.admin.EveAdminGeneratedTestsReviewFragment",
                "org.telegram.ui.eve.admin.EveAdminModerationInboxFragment",
                "org.telegram.ui.eve.admin.EveAdminIncidentsBoardFragment",
                "org.telegram.ui.Components.VectorAvatarThumbDrawable"
        };
        for (String name : requiredClasses) {
            assertNotNull("Missing class " + name, Class.forName(name, false, cl));
        }
    }

    @Test
    public void t6_appendConfigDiffLine_formatsOnlyChangedValuesAndBoundsLength() {
        StringBuilder diff = new StringBuilder();
        EveAdminUiChrome.appendConfigDiffLine(diff, "Maintenance Mode", "OFF", "OFF");
        assertEquals("", diff.toString());

        EveAdminUiChrome.appendConfigDiffLine(diff, "Maintenance Mode", "OFF", "ON");
        EveAdminUiChrome.appendConfigDiffLine(diff, "Maintenance Banner", "", "Scheduled downtime");
        String veryLong = "1234567890123456789012345678901234567890123456789012345678901234567890";
        EveAdminUiChrome.appendConfigDiffLine(diff, "Master Prompt", "Old", veryLong);

        String out = diff.toString();
        assertTrue(out.contains("• Maintenance Mode: OFF -> ON"));
        assertTrue(out.contains("• Maintenance Banner: (empty) -> Scheduled downtime"));
        assertTrue(out.contains("• Master Prompt: Old -> "));
        assertTrue(out.contains("..."));
        assertFalse(out.contains(veryLong));
    }

    @Test
    public void sheetHostAndStyleDialogEditTextEmoji_instantiateWithoutException() {
        Application app = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = app;
        ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
        Activity activity = Robolectric.buildActivity(Activity.class).create().get();

        EveAnimatedEmojiHelper.SheetHost host = new EveAnimatedEmojiHelper.SheetHost(activity, "Send Broadcast Notification", null);
        assertNotNull(host.sheet);
        assertNotNull(host.root);
        assertNotNull(host.formColumn);

        EditTextEmoji titleInput = EveAnimatedEmojiHelper.createEditTextEmoji(
                activity, host.root, null, "Optional heading", "", false, EditTextEmoji.STYLE_DIALOG, null);
        EditTextEmoji msgInput = EveAnimatedEmojiHelper.createEditTextEmoji(
                activity, host.root, null, "Message, emoji, or pick a sticker", "[tg_emoji:5368324170671202286:💀]", true, EditTextEmoji.STYLE_DIALOG, null);
        msgInput.setAllowStickers(true);
        msgInput.setAllowSearch(true);

        host.formColumn.addView(titleInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        host.formColumn.addView(msgInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        host.root.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.AT_MOST));
        host.root.layout(0, 0, host.root.getMeasuredWidth(), host.root.getMeasuredHeight());
        assertTrue(host.root.hasRegisteredFields());
        assertTrue(host.root.getMeasuredHeight() > 0);
    }

    @Test
    public void sendBroadcast_animatedEmojiOnlyPayloadIncludesExplicitTypeAndAudience() throws Exception {
        AtomicReference<String> sentBody = new AtomicReference<>();
        EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) -> {
            sentBody.set(body);
            return new EveBackendClient.HttpResponse(201, "{\"success\":true,\"data\":{\"id\":\"bc-1\"}}");
        });
        EveAdminRepository repo = new EveAdminRepository(client);
        repo.sendBroadcast("jwt-1", "", "[tg_emoji:5368324170671202286:💀]", "", "", 0, "");
        JSONObject payload = new JSONObject(sentBody.get());
        assertEquals("", payload.getString("title"));
        assertEquals("[tg_emoji:5368324170671202286:💀]", payload.getString("message"));
        assertEquals("general", payload.getString("type"));
        assertEquals("All Users", payload.getString("targetCategory"));
    }

    @Test
    public void sendBroadcast_setsDispatchedToTelegramFlagWhenTrue() throws Exception {
        AtomicReference<String> sentBody = new AtomicReference<>();
        EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) -> {
            sentBody.set(body);
            return new EveBackendClient.HttpResponse(201, "{\"success\":true,\"data\":{\"id\":\"bc-2\"}}");
        });
        EveAdminRepository repo = new EveAdminRepository(client);
        repo.sendBroadcast("jwt-1", "Heading", "Hello", "", "", 0, "", 0L, true);
        JSONObject payload = new JSONObject(sentBody.get());
        assertTrue(payload.getBoolean("dispatchedToTelegram"));
    }

    @Test
    public void animatedAvatarPlaybackMode_encodesParsesAndCapsWithin128Chars() {
        String emojiBase = EveAnimatedEmojiHelper.encodeAnimatedAvatarDescriptor(
                5368324170671202286L, new int[] { 0xFF112233, 0xFF445566 });
        assertFalse(emojiBase.contains("|"));
        EveAnimatedEmojiHelper.AnimatedAvatarSpec defaultSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(emojiBase);
        assertNotNull(defaultSpec);
        assertEquals(EveAnimatedEmojiHelper.PLAYBACK_LOOP, defaultSpec.playbackMode);
        assertTrue(defaultSpec.isAnimationEnabled());
        assertEquals(-1, defaultSpec.getRepeatCount());

        String twice = EveAnimatedEmojiHelper.withAvatarPlaybackMode(emojiBase, EveAnimatedEmojiHelper.PLAYBACK_TWICE);
        assertTrue(twice.endsWith("|2x"));
        assertTrue(twice.length() <= 128);
        EveAnimatedEmojiHelper.AnimatedAvatarSpec twiceSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(twice);
        assertNotNull(twiceSpec);
        assertEquals(EveAnimatedEmojiHelper.PLAYBACK_TWICE, twiceSpec.playbackMode);
        assertEquals(5368324170671202286L, twiceSpec.documentId);
        assertEquals(2, twiceSpec.getRepeatCount());

        String stickerOff = EveAnimatedEmojiHelper.encodeAnimatedStickerAvatarDescriptor(
                9007199254740991L, 888777666555444333L, 777666555444333222L,
                new int[] { 0xFFAABBCC, 0xFF112233, 0xFF445566, 0xFF778899 },
                EveAnimatedEmojiHelper.PLAYBACK_OFF);
        assertTrue(stickerOff.length() <= 128);
        assertTrue(stickerOff.endsWith("|off"));
        EveAnimatedEmojiHelper.AnimatedAvatarSpec stSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(stickerOff);
        assertNotNull(stSpec);
        assertTrue(stSpec.isSticker);
        assertFalse(stSpec.isAnimationEnabled());
        assertEquals(0, stSpec.getRepeatCount());
        assertEquals(777666555444333222L, stSpec.stickerId);
    }

    @Test
    public void buildAnnouncementsChatArgs_setsHeaderOverrideExtras() {
        TLRPC.Chat chat = new TLRPC.TL_channel();
        chat.id = 99887766L;
        EveBackendClient.AppConfigResult cfg = new EveBackendClient.AppConfigResult(
                false, "", 1, "live", "EVE Updates [tg_emoji:5368324170671202286:✨]",
                "https://cdn.example/a.png", "tg_anim:5368324170671202286:FF112233|1x",
                "@eve_chan", "@eve_sup", "auto", "");
        Bundle args = EveTelegramSessionManager.buildAnnouncementsChatArgs(null, chat, cfg);
        assertEquals(99887766L, args.getLong("chat_id"));
        assertTrue(args.getBoolean("eve_announcements_override"));
        assertEquals("EVE Updates [tg_emoji:5368324170671202286:✨]", args.getString("eve_channel_name"));
        assertEquals("https://cdn.example/a.png", args.getString("eve_channel_avatar_url"));
        assertEquals("tg_anim:5368324170671202286:FF112233|1x", args.getString("eve_channel_avatar_emoji"));
    }
}
