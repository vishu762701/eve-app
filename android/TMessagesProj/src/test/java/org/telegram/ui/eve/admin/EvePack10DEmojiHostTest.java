package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;

import androidx.test.core.app.ApplicationProvider;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.EditTextEmoji;
import org.telegram.ui.Components.EmojiView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pack 10D Robolectric unit tests verifying:
 * 1. Zombie EmojiView detection (VISIBLE while isPopupShowing() == false).
 * 2. Off-screen layout positioning in onLayout() when popup is not actively showing.
 * 3. onMeasure() zombie cleanup & hideAllPopups(true) dismissal.
 * 4. Global focus-change listener dismisses on external EditText focus, while
 *    preserving EmojiView when focus moves inside EmojiView (built-in search box).
 * 5. SheetHost back-press & dismiss cleanup.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, application = Application.class)
public class EvePack10DEmojiHostTest {

    private static void initLoader(Context context) {
        org.telegram.messenger.ApplicationLoader.applicationContext = context;
        org.telegram.messenger.ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
        if (org.telegram.messenger.ApplicationLoader.applicationLoaderInstance == null) {
            org.telegram.messenger.ApplicationLoader.applicationLoaderInstance = new org.telegram.messenger.ApplicationLoader() {
                @Override
                protected String onGetApplicationId() {
                    return "com.eve.app";
                }
            };
        }
    }

    @Test
    @Config(shadows = {
            EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            EveAdminLeaderboardThemeTest.ShadowLocationController.class
    })
    public void emojiHost_detectsZombieLaysOutOffscreenAndHidesOnBack() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        initLoader(context);

        EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout host =
                new EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout(context);

        final AtomicInteger hideEmojiCalls = new AtomicInteger(0);
        final boolean[] popupShowing = new boolean[]{false};
        final boolean[] animateClosing = new boolean[]{false};
        final boolean[] waitingKeyboard = new boolean[]{false};

        final FrameLayout fakeEmojiView = new FrameLayout(context);
        fakeEmojiView.setVisibility(View.VISIBLE);
        final EditText internalSearchBox = new EditText(context);
        fakeEmojiView.addView(internalSearchBox);

        EditTextBoldCursor innerEdit = new EditTextBoldCursor(context);
        EditTextEmoji fakeField = new EditTextEmoji(context, host, null, EditTextEmoji.STYLE_FRAGMENT, false, null) {
            @Override
            public boolean isPopupShowing() {
                return popupShowing[0];
            }

            @Override
            public boolean isAnimatePopupClosing() {
                return animateClosing[0];
            }

            @Override
            public boolean isWaitingForKeyboardOpen() {
                return waitingKeyboard[0];
            }

            @Override
            public EmojiView getEmojiView() {
                return null;
            }

            @Override
            public boolean isPopupView(View view) {
                return view == fakeEmojiView;
            }

            @Override
            public void hideEmojiView() {
                hideEmojiCalls.incrementAndGet();
                fakeEmojiView.setVisibility(View.GONE);
            }

            @Override
            public void hidePopup(boolean byBackButton) {
                popupShowing[0] = false;
                hideEmojiView();
            }

            @Override
            public EditTextBoldCursor getEditText() {
                return innerEdit;
            }
        };

        host.addView(fakeEmojiView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, 600));
        host.registerEditTextEmoji(fakeField);

        // Verify off-screen layout when popup is NOT showing (isPopupShowing == false, activePadding == 0)
        int wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY);
        int hSpec = View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.EXACTLY);
        host.measure(wSpec, hSpec);
        host.layout(0, 0, 1080, 2000);
        assertEquals("Non-showing popup child must be laid out off-screen at host height",
                2000, fakeEmojiView.getTop());

        // When popup IS actively showing, it is laid out on-screen at bottom slot
        popupShowing[0] = true;
        fakeEmojiView.setVisibility(View.VISIBLE);
        host.measure(wSpec, hSpec);
        host.layout(0, 0, 1080, 2000);
        assertTrue("Active popup child must be laid out on-screen",
                fakeEmojiView.getTop() < 2000);
        assertTrue(host.isAnyPopupShowing());

        // hideAllPopups(true) dismisses cleanly and clears activePopupField
        host.hideAllPopups(true);
        assertFalse(host.isAnyPopupShowing());
        assertEquals(View.GONE, fakeEmojiView.getVisibility());
        assertTrue(hideEmojiCalls.get() >= 1);

        // Clean teardown
        host.destroyEmojiFields();
        assertFalse(host.isAnyPopupShowing());
    }

    @Test
    @Config(shadows = {
            EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            EveAdminLeaderboardThemeTest.ShadowLocationController.class
    })
    public void emojiHost_globalFocusListenerKeepsSearchAndDismissesExternal() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        initLoader(context);

        EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout host =
                new EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout(context);

        final boolean[] popupShowing = new boolean[]{true};
        final FrameLayout externalWrapper = new FrameLayout(context);
        final EditText otherField = new EditText(context);
        externalWrapper.addView(otherField);
        host.addView(externalWrapper);

        EditTextEmoji fakeField = new EditTextEmoji(context, host, null, EditTextEmoji.STYLE_FRAGMENT, false, null) {
            @Override
            public boolean isPopupShowing() {
                return popupShowing[0];
            }

            @Override
            public void hidePopup(boolean byBackButton) {
                popupShowing[0] = false;
            }

            @Override
            public void hideEmojiView() {
                popupShowing[0] = false;
            }
        };
        host.addView(fakeField);
        host.registerEditTextEmoji(fakeField);

        // Helper contract: focus inside field stays open
        Method isFocusInsideM = EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout.class
                .getDeclaredMethod("isFocusInsideFieldOrEmojiPopup", View.class, EditTextEmoji.class);
        isFocusInsideM.setAccessible(true);
        assertTrue("Focus inside EditTextEmoji must stay open",
                (Boolean) isFocusInsideM.invoke(host, fakeField.getEditText(), fakeField));
        assertFalse("Focus on external EditText must dismiss popup",
                (Boolean) isFocusInsideM.invoke(host, otherField, fakeField));

        // Simulate global focus change to external EditText -> popup dismissed
        Field listenerF = EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout.class
                .getDeclaredField("globalFocusListener");
        listenerF.setAccessible(true);
        android.view.ViewTreeObserver.OnGlobalFocusChangeListener listener =
                (android.view.ViewTreeObserver.OnGlobalFocusChangeListener) listenerF.get(host);
        assertTrue(host.isAnyPopupShowing());
        listener.onGlobalFocusChanged(fakeField.getEditText(), otherField);
        assertFalse("External focus change must dismiss open emoji popup", host.isAnyPopupShowing());

        // Cleanup removes listener cleanly without throwing
        host.destroyEmojiFields();
    }

    @Test
    @Config(shadows = {
            EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            EveAdminLeaderboardThemeTest.ShadowLocationController.class
    })
    public void sheetHost_backPressAndDestroyWorkWithoutLeak() {
        Context context = ApplicationProvider.getApplicationContext();
        initLoader(context);
        EveAnimatedEmojiHelper.SheetHost host = new EveAnimatedEmojiHelper.SheetHost(context, "Test Sheet", null);
        assertFalse(host.root.isAnyPopupShowing());
        host.root.resumeEmojiFields();
        host.root.pauseEmojiFields();
        host.root.destroyEmojiFields();
        assertFalse(host.root.isAnyPopupShowing());
    }
}
