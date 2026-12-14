/*
 * Copyright (C) 2026 Eve
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 */

package org.telegram.ui.eve.rooms;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.MessageObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Cells.ChatActionCell;
import org.telegram.ui.Cells.ChatMessageCell;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.ThanosEffect;
import org.telegram.ui.PremiumPreviewFragment;

import java.util.ArrayList;
import java.util.function.Supplier;

/**
 * UI transition helpers for EVE virtual rooms inside {@link org.telegram.ui.ChatActivity}.
 */
public final class EveVirtualUiHelper {

    private EveVirtualUiHelper() {
    }

    /**
     * Returns true when {@code message} is a sticker (static/animated/video) or an emoji-only
     * message (single/multi unicode or custom emoji with no regular text).
     */
    public static boolean isStickerOrEmojiOnlyMessage(@Nullable MessageObject message) {
        if (message == null) {
            return false;
        }
        if (message.isSticker()
                || message.isAnimatedSticker()
                || message.isAnyKindOfSticker()
                || message.isAnimatedEmoji()
                || message.type == MessageObject.TYPE_STICKER
                || message.type == MessageObject.TYPE_ANIMATED_STICKER
                || message.type == MessageObject.TYPE_EMOJIS) {
            return true;
        }
        if (message.messageOwner != null
                && (message.messageOwner.media == null || message.messageOwner.media instanceof TLRPC.TL_messageMediaEmpty)) {
            if (message.emojiOnlyCount > 0) {
                return true;
            }
            return EveVirtualMessageMapper.isPureEmojiMessage(
                    message.messageOwner.message, message.messageOwner.entities);
        }
        return false;
    }

    /**
     * In Announcements, side share is hidden ONLY for stickers and emoji-only messages.
     * Non-Announcements virtual rooms keep side share hidden for all messages.
     */
    public static boolean isShareButtonBlocked(@Nullable MessageObject message) {
        if (message == null) {
            return false;
        }
        long dialogId = message.getDialogId();
        if (!EveVirtualPeerRegistry.isVirtualDialogId(dialogId)) {
            return false;
        }
        if (dialogId != EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID) {
            return true;
        }
        return isStickerOrEmojiOnlyMessage(message);
    }

    /**
     * In Announcements, forwarding is blocked ONLY for stickers and emoji-only messages.
     * All other Announcements messages (text, photos, PDFs/documents, polls) can be forwarded.
     */
    public static boolean isForwardBlockedForMessage(long dialogId, @Nullable MessageObject message) {
        long effectiveDialogId = dialogId != 0L ? dialogId : (message != null ? message.getDialogId() : 0L);
        if (!EveVirtualPeerRegistry.isVirtualDialogId(effectiveDialogId)) {
            return false;
        }
        if (effectiveDialogId != EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID) {
            return true;
        }
        return isStickerOrEmojiOnlyMessage(message);
    }

    public static boolean shouldShowAnnouncementsGiftButton(long dialogId, boolean studentAnnouncementsLock) {
        return dialogId == EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID && studentAnnouncementsLock;
    }

    public static void openAnnouncementsPremium(@Nullable BaseFragment fragment) {
        if (fragment == null) {
            return;
        }
        org.telegram.ui.eve.admin.EveAdminUiChrome.safePresentFragment(fragment, new PremiumPreviewFragment("announcements"));
    }

    /**
     * Plays Telegram's native {@link ThanosEffect} vanish animation (or an alpha-fade fallback
     * when Thanos is disabled/unsupported) over currently visible message cells before invoking
     * {@code finalizeClear}. Runs {@code finalizeClear} synchronously when no visible cells exist.
     */
    public static void animateClearHistory(
            @Nullable RecyclerListView chatListView,
            boolean supportsThanos,
            @Nullable Supplier<ThanosEffect> thanosSupplier,
            @NonNull Runnable finalizeClear) {
        if (chatListView == null || chatListView.getChildCount() == 0) {
            finalizeClear.run();
            return;
        }
        final ArrayList<View> visibleCells = new ArrayList<>();
        for (int i = 0, count = chatListView.getChildCount(); i < count; i++) {
            View child = chatListView.getChildAt(i);
            if ((child instanceof ChatMessageCell || child instanceof ChatActionCell)
                    && child.getVisibility() == View.VISIBLE) {
                visibleCells.add(child);
            }
        }
        if (visibleCells.isEmpty()) {
            finalizeClear.run();
            return;
        }

        final Runnable cleanupAndFinalize = () -> {
            for (int i = 0; i < visibleCells.size(); i++) {
                View v = visibleCells.get(i);
                v.setVisibility(View.VISIBLE);
                v.setAlpha(1f);
            }
            chatListView.setEnabled(true);
            finalizeClear.run();
        };

        if (supportsThanos && thanosSupplier != null) {
            ThanosEffect thanosEffect = thanosSupplier.get();
            if (thanosEffect != null) {
                chatListView.setEnabled(false);
                thanosEffect.animateGroup(visibleCells, cleanupAndFinalize);
                return;
            }
        }

        chatListView.setEnabled(false);
        AnimatorSet fadeOut = new AnimatorSet();
        ArrayList<Animator> animators = new ArrayList<>(visibleCells.size());
        for (int i = 0; i < visibleCells.size(); i++) {
            animators.add(ObjectAnimator.ofFloat(visibleCells.get(i), View.ALPHA, visibleCells.get(i).getAlpha(), 0f));
        }
        fadeOut.playTogether(animators);
        fadeOut.setDuration(220L);
        fadeOut.setInterpolator(CubicBezierInterpolator.EASE_OUT);
        fadeOut.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                cleanupAndFinalize.run();
            }

            @Override
            public void onAnimationCancel(Animator animation) {
                cleanupAndFinalize.run();
            }
        });
        fadeOut.start();
    }
}
