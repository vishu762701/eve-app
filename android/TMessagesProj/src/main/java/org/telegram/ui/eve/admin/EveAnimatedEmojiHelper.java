package org.telegram.ui.eve.admin;

import android.content.Context;
import android.graphics.Paint;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.AvatarConstructorFragment;
import org.telegram.ui.Components.EditTextEmoji;
import org.telegram.ui.Components.EmojiView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.SizeNotifierFrameLayout;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Encodes Telegram {@link AnimatedEmojiSpan} runs into portable {@code [tg_emoji:<docId>:<fallback>]}
 * markup for D1 persistence, and decodes them back into live {@link AnimatedEmojiSpan} instances
 * when Telegram MTProto is active (with clean {@link Emoji#replaceEmoji} offline fallback).
 */
public final class EveAnimatedEmojiHelper {

    public static final Pattern TAG_PATTERN = Pattern.compile("\\[tg_emoji:(-?\\d+):([^\\]]*)\\]");

    private EveAnimatedEmojiHelper() {
    }

    @NonNull
    public static String encode(@Nullable CharSequence input) {
        if (input == null || input.length() == 0) {
            return "";
        }
        if (!(input instanceof Spanned)) {
            return input.toString();
        }
        Spanned spanned = (Spanned) input;
        AnimatedEmojiSpan[] spans = spanned.getSpans(0, spanned.length(), AnimatedEmojiSpan.class);
        if (spans == null || spans.length == 0) {
            return input.toString();
        }
        Arrays.sort(spans, Comparator.comparingInt(spanned::getSpanStart));

        StringBuilder out = new StringBuilder(input.length() + spans.length * 24);
        int cursor = 0;
        for (AnimatedEmojiSpan span : spans) {
            if (span == null) {
                continue;
            }
            int start = spanned.getSpanStart(span);
            int end = spanned.getSpanEnd(span);
            if (start < cursor || end <= start || start < 0 || end > spanned.length()) {
                continue;
            }
            out.append(spanned, cursor, start);
            String rawSlice = spanned.subSequence(start, end).toString();
            String fallback = !TextUtils.isEmpty(span.emoji) ? span.emoji : rawSlice;
            fallback = sanitizeFallback(fallback);
            long docId = span.getDocumentId();
            if (docId != 0L) {
                out.append("[tg_emoji:").append(docId).append(':').append(fallback).append(']');
            } else {
                out.append(fallback);
            }
            cursor = end;
        }
        if (cursor < spanned.length()) {
            out.append(spanned, cursor, spanned.length());
        }
        return out.toString();
    }

    private static final class ParsedToken {
        @Nullable final String literal;
        final long docId;
        @Nullable final String fallback;

        ParsedToken(@NonNull String literal) {
            this.literal = literal;
            this.docId = 0L;
            this.fallback = null;
        }

        ParsedToken(long docId, @NonNull String fallback) {
            this.literal = null;
            this.docId = docId;
            this.fallback = fallback;
        }
    }

    private static final android.util.LruCache<String, ParsedToken[]> PARSED_MARKUP_CACHE =
            new android.util.LruCache<>(512);

    @NonNull
    private static ParsedToken[] getOrParseTokens(@NonNull String source) {
        ParsedToken[] cached = PARSED_MARKUP_CACHE.get(source);
        if (cached != null) {
            return cached;
        }
        ArrayList<ParsedToken> tokens = new ArrayList<>();
        Matcher matcher = TAG_PATTERN.matcher(source);
        int lastEnd = 0;
        while (matcher.find()) {
            if (matcher.start() > lastEnd) {
                tokens.add(new ParsedToken(source.substring(lastEnd, matcher.start())));
            }
            long docId = 0L;
            try {
                docId = Long.parseLong(matcher.group(1));
            } catch (Throwable ignored) {
                // Malformed emoji document ID falls back to static emoji glyph below.
            }
            String fallback = matcher.group(2);
            if (TextUtils.isEmpty(fallback)) {
                fallback = "\u2728";
            }
            tokens.add(new ParsedToken(docId, fallback));
            lastEnd = matcher.end();
        }
        if (lastEnd < source.length()) {
            tokens.add(new ParsedToken(source.substring(lastEnd)));
        }
        ParsedToken[] result = tokens.toArray(new ParsedToken[0]);
        if (source.length() <= 512) {
            PARSED_MARKUP_CACHE.put(source, result);
        }
        return result;
    }

    @NonNull
    public static SpannableStringBuilder decode(@Nullable String raw, @Nullable Paint.FontMetricsInt fontMetrics) {
        return decode(raw, fontMetrics, isMtprotoAvailable());
    }

    @NonNull
    public static SpannableStringBuilder decode(
            @Nullable String raw,
            @Nullable Paint.FontMetricsInt fontMetrics,
            boolean useAnimatedSpans) {
        String source = raw != null ? raw : "";
        SpannableStringBuilder out = new SpannableStringBuilder();
        if (source.isEmpty()) {
            return out;
        }
        if (source.indexOf("[tg_emoji:") < 0) {
            appendStandardText(out, source, fontMetrics);
            return out;
        }

        ParsedToken[] tokens = getOrParseTokens(source);
        for (ParsedToken token : tokens) {
            if (token.literal != null) {
                appendStandardText(out, token.literal, fontMetrics);
            } else if (useAnimatedSpans && token.docId != 0L) {
                int spanStart = out.length();
                out.append(token.fallback);
                int spanEnd = out.length();
                AnimatedEmojiSpan span = new AnimatedEmojiSpan(token.docId, fontMetrics);
                span.emoji = token.fallback;
                out.setSpan(span, spanStart, spanEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (token.fallback != null) {
                appendStandardText(out, token.fallback, fontMetrics);
            }
        }
        return out;
    }

    /**
     * Decodes {@code [tg_emoji:<docId>:<fallback>]} placeholders inside an already-styled {@link CharSequence}
     * (e.g. output of {@link AndroidUtilities#replaceTags(String)}) while preserving existing spans.
     */
    @NonNull
    public static SpannableStringBuilder decodePreservingSpans(
            @Nullable CharSequence raw,
            @Nullable Paint.FontMetricsInt fontMetrics) {
        if (raw == null || raw.length() == 0) {
            return new SpannableStringBuilder();
        }
        SpannableStringBuilder out = raw instanceof SpannableStringBuilder
                ? (SpannableStringBuilder) raw
                : new SpannableStringBuilder(raw);
        String rawText = out.toString();
        if (rawText.indexOf("[tg_emoji:") < 0) {
            return out;
        }
        boolean useAnimatedSpans = isMtprotoAvailable();
        java.util.List<int[]> matches = new java.util.ArrayList<>();
        java.util.List<String[]> groups = new java.util.ArrayList<>();
        Matcher matcher = TAG_PATTERN.matcher(rawText);
        while (matcher.find()) {
            matches.add(new int[] { matcher.start(), matcher.end() });
            groups.add(new String[] { matcher.group(1), matcher.group(2) });
        }
        for (int i = matches.size() - 1; i >= 0; i--) {
            int start = matches.get(i)[0];
            int end = matches.get(i)[1];
            String idStr = groups.get(i)[0];
            String fallback = groups.get(i)[1];
            if (TextUtils.isEmpty(fallback)) {
                fallback = "\u2728";
            }
            long docId = 0L;
            try {
                docId = Long.parseLong(idStr);
            } catch (Throwable ignored) {
                // Malformed emoji document ID falls back to static emoji glyph below.
            }
            SpannableStringBuilder replacement = new SpannableStringBuilder();
            if (useAnimatedSpans && docId != 0L) {
                replacement.append(fallback);
                AnimatedEmojiSpan span = new AnimatedEmojiSpan(docId, fontMetrics);
                span.emoji = fallback;
                replacement.setSpan(span, 0, replacement.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else {
                appendStandardText(replacement, fallback, fontMetrics);
            }
            out.replace(start, end, replacement);
        }
        return out;
    }

    @NonNull
    public static AnimatedEmojiSpan.TextViewEmojis createEmojiTextView(@NonNull Context context) {
        AnimatedEmojiSpan.TextViewEmojis tv = new AnimatedEmojiSpan.TextViewEmojis(context);
        tv.setCacheType(AnimatedEmojiDrawable.CACHE_TYPE_MESSAGES);
        return tv;
    }

    public static void bindText(@Nullable TextView textView, @Nullable String rawMarkup) {
        if (textView == null) {
            return;
        }
        Paint.FontMetricsInt fm = textView.getPaint() != null ? textView.getPaint().getFontMetricsInt() : null;
        try {
            textView.setText(decode(rawMarkup, fm));
        } catch (Throwable t) {
            EveErrorReporter.report("EveAnimatedEmojiHelper", "bindText emoji decode failed", t);
            textView.setText(stripMarkupToPlainText(rawMarkup));
        }
    }

    /**
     * Creates an official Telegram {@link EditTextEmoji} pre-styled for Light & Dark EVE admin editors,
     * hydrated with decoded {@link AnimatedEmojiSpan} runs from backend markup.
     */
    @NonNull
    public static EditTextEmoji createEditTextEmoji(
            @NonNull Context context,
            @NonNull SizeNotifierFrameLayout emojiParent,
            @Nullable BaseFragment fragment,
            @NonNull String hint,
            @Nullable String initialMarkup,
            boolean multiLine,
            @Nullable Theme.ResourcesProvider rp) {
        return createEditTextEmoji(context, emojiParent, fragment, hint, initialMarkup, multiLine, EditTextEmoji.STYLE_FRAGMENT, rp);
    }

    @NonNull
    public static EditTextEmoji createEditTextEmoji(
            @NonNull Context context,
            @NonNull SizeNotifierFrameLayout emojiParent,
            @Nullable BaseFragment fragment,
            @NonNull String hint,
            @Nullable String initialMarkup,
            boolean multiLine,
            int style,
            @Nullable Theme.ResourcesProvider rp) {
        EditTextEmoji field = new EditTextEmoji(
                context,
                emojiParent,
                fragment,
                style,
                true,
                rp
        );
        field.allowEmojisForNonPremium(true);
        field.setAllowSearch(true);
        if (emojiParent instanceof EmojiHostSizeNotifierFrameLayout) {
            ((EmojiHostSizeNotifierFrameLayout) emojiParent).registerEditTextEmoji(field);
        }
        if (field.getEditText() != null) {
            field.getEditText().setHint(hint);
            field.getEditText().setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
            boolean isDialog = style == EditTextEmoji.STYLE_DIALOG;
            field.getEditText().setTextColor(Theme.getColor(isDialog ? Theme.key_dialogTextBlack : Theme.key_windowBackgroundWhiteBlackText, rp));
            field.getEditText().setHintTextColor(Theme.getColor(isDialog ? Theme.key_dialogTextHint : Theme.key_windowBackgroundWhiteHintText, rp));
            field.getEditText().setSingleLine(!multiLine);
            if (multiLine) {
                field.getEditText().setMaxLines(5);
                field.getEditText().setMinLines(3);
                field.getEditText().setGravity(Gravity.TOP | Gravity.START);
                field.getEditText().setInputType(
                        InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            } else {
                field.getEditText().setMaxLines(2);
                field.getEditText().setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                field.getEditText().setInputType(
                        InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            }
            if (!TextUtils.isEmpty(initialMarkup)) {
                Paint.FontMetricsInt fm = field.getEditText().getPaint() != null
                        ? field.getEditText().getPaint().getFontMetricsInt()
                        : null;
                field.setText(decode(initialMarkup, fm));
                int selLen = field.getText() != null ? field.getText().length() : 0;
                field.setSelection(Math.max(0, Math.min(field.length(), selLen)));
            }
        }
        field.setBackground(Theme.createRoundRectDrawable(
                AndroidUtilities.dp(10),
                Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp), 0.08f)));
        field.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(4), AndroidUtilities.dp(4), AndroidUtilities.dp(4));
        return field;
    }

    public static final String ANIMATED_AVATAR_PREFIX = "tg_anim:";
    public static final String ANIMATED_STICKER_AVATAR_PREFIX = "tg_anim_st:";

    public static final String PLAYBACK_LOOP = "loop";
    public static final String PLAYBACK_OFF = "off";
    public static final String PLAYBACK_ONCE = "1x";
    public static final String PLAYBACK_TWICE = "2x";
    public static final String PLAYBACK_THRICE = "3x";

    @NonNull
    public static String normalizePlaybackMode(@Nullable String mode) {
        if (mode == null) {
            return PLAYBACK_LOOP;
        }
        String trimmed = mode.trim().toLowerCase(Locale.US);
        switch (trimmed) {
            case PLAYBACK_OFF:
                return PLAYBACK_OFF;
            case PLAYBACK_ONCE:
                return PLAYBACK_ONCE;
            case PLAYBACK_TWICE:
                return PLAYBACK_TWICE;
            case PLAYBACK_THRICE:
                return PLAYBACK_THRICE;
            default:
                return PLAYBACK_LOOP;
        }
    }

    @NonNull
    public static String getPlaybackModeLabel(@Nullable String mode) {
        switch (normalizePlaybackMode(mode)) {
            case PLAYBACK_OFF:
                return "Off (Static)";
            case PLAYBACK_ONCE:
                return "Once on Open (1x)";
            case PLAYBACK_TWICE:
                return "2 Times (2x)";
            case PLAYBACK_THRICE:
                return "3 Times (3x)";
            default:
                return "Always (Loop)";
        }
    }

    public static final class AnimatedAvatarSpec {
        public final boolean isSticker;
        public final long documentId;
        public final long stickersetId;
        public final long stickersetAccessHash;
        @NonNull
        public final String stickersetShortName;
        public final long stickerId;
        public final int[] backgroundColors;
        @NonNull
        public final String playbackMode;

        public AnimatedAvatarSpec(long documentId, int[] backgroundColors) {
            this(documentId, backgroundColors, PLAYBACK_LOOP);
        }

        public AnimatedAvatarSpec(long documentId, int[] backgroundColors, @Nullable String playbackMode) {
            this.isSticker = false;
            this.documentId = documentId;
            this.stickersetId = 0L;
            this.stickersetAccessHash = 0L;
            this.stickersetShortName = "";
            this.stickerId = 0L;
            this.backgroundColors = backgroundColors != null ? backgroundColors : new int[0];
            this.playbackMode = normalizePlaybackMode(playbackMode);
        }

        public AnimatedAvatarSpec(
                long stickersetId,
                long stickersetAccessHash,
                long stickerId,
                int[] backgroundColors) {
            this(stickersetId, stickersetAccessHash, null, stickerId, backgroundColors, PLAYBACK_LOOP);
        }

        public AnimatedAvatarSpec(
                long stickersetId,
                long stickersetAccessHash,
                long stickerId,
                int[] backgroundColors,
                @Nullable String playbackMode) {
            this(stickersetId, stickersetAccessHash, null, stickerId, backgroundColors, playbackMode);
        }

        public AnimatedAvatarSpec(
                long stickersetId,
                long stickersetAccessHash,
                @Nullable String stickersetShortName,
                long stickerId,
                int[] backgroundColors,
                @Nullable String playbackMode) {
            this.isSticker = true;
            this.documentId = stickerId;
            this.stickersetId = stickersetId;
            this.stickersetAccessHash = stickersetAccessHash;
            this.stickersetShortName = sanitizeStickerShortName(stickersetShortName);
            this.stickerId = stickerId;
            this.backgroundColors = backgroundColors != null ? backgroundColors : new int[0];
            this.playbackMode = normalizePlaybackMode(playbackMode);
        }

        public boolean isAnimationEnabled() {
            return !PLAYBACK_OFF.equals(playbackMode);
        }

        public int getRepeatCount() {
            switch (playbackMode) {
                case PLAYBACK_OFF:
                    return 0;
                case PLAYBACK_ONCE:
                    return 1;
                case PLAYBACK_TWICE:
                    return 2;
                case PLAYBACK_THRICE:
                    return 3;
                default:
                    return -1;
            }
        }
    }

    @NonNull
    public static String encodeAnimatedAvatarDescriptor(long documentId, @Nullable int[] backgroundColors) {
        return encodeAnimatedAvatarDescriptor(documentId, backgroundColors, PLAYBACK_LOOP);
    }

    @NonNull
    public static String encodeAnimatedAvatarDescriptor(
            long documentId,
            @Nullable int[] backgroundColors,
            @Nullable String playbackMode) {
        if (documentId == 0L) {
            return "";
        }
        StringBuilder sb = new StringBuilder(64);
        sb.append(ANIMATED_AVATAR_PREFIX).append(documentId).append(':');
        appendAvatarColorsHex(sb, backgroundColors, false, 4);
        return finalizeAvatarDescriptorWithPlayback(sb.toString(), playbackMode);
    }

    @NonNull
    public static String encodeAnimatedStickerAvatarDescriptor(
            long stickersetId,
            long stickersetAccessHash,
            long stickerId,
            @Nullable int[] backgroundColors) {
        return encodeAnimatedStickerAvatarDescriptor(stickersetId, stickersetAccessHash, null, stickerId, backgroundColors, PLAYBACK_LOOP);
    }

    @NonNull
    public static String encodeAnimatedStickerAvatarDescriptor(
            long stickersetId,
            long stickersetAccessHash,
            long stickerId,
            @Nullable int[] backgroundColors,
            @Nullable String playbackMode) {
        return encodeAnimatedStickerAvatarDescriptor(stickersetId, stickersetAccessHash, null, stickerId, backgroundColors, playbackMode);
    }

    @NonNull
    public static String encodeAnimatedStickerAvatarDescriptor(
            long stickersetId,
            long stickersetAccessHash,
            @Nullable String stickersetShortName,
            long stickerId,
            @Nullable int[] backgroundColors,
            @Nullable String playbackMode) {
        if (stickerId == 0L) {
            return "";
        }
        String cleanShortName = sanitizeStickerShortName(stickersetShortName);
        String prefix = ANIMATED_STICKER_AVATAR_PREFIX
                + stickersetId + ':'
                + stickersetAccessHash + ':'
                + stickerId + ':';
        String normPlayback = normalizePlaybackMode(playbackMode);
        String suffix = PLAYBACK_LOOP.equals(normPlayback) ? "" : "|" + normPlayback;
        int maxBase = 128 - suffix.length();
        if (!cleanShortName.isEmpty()) {
            int[] colorBudgets = new int[] { 4, 2, 1, 0 };
            for (int maxColors : colorBudgets) {
                StringBuilder candidate = new StringBuilder(128);
                candidate.append(prefix);
                appendAvatarColorsHex(candidate, backgroundColors, true, maxColors);
                candidate.append('@').append(cleanShortName);
                if (candidate.length() <= maxBase) {
                    return candidate.toString() + suffix;
                }
            }
        }
        StringBuilder sb = new StringBuilder(96);
        sb.append(prefix);
        // Use compact 6-hex RGB so full 64-bit ids + 4 colors stay within the 128-char backend cap.
        appendAvatarColorsHex(sb, backgroundColors, true, 4);
        return finalizeAvatarDescriptorWithPlayback(sb.toString(), normPlayback);
    }

    @NonNull
    private static String finalizeAvatarDescriptorWithPlayback(@NonNull String base, @Nullable String playbackMode) {
        String norm = normalizePlaybackMode(playbackMode);
        String suffix = PLAYBACK_LOOP.equals(norm) ? "" : "|" + norm;
        int maxBase = 128 - suffix.length();
        String trimmedBase = base.length() > maxBase ? base.substring(0, Math.max(0, maxBase)) : base;
        // Trim any partial trailing color token only if we had to chop mid-list.
        if (base.length() > maxBase && trimmedBase.lastIndexOf(',') > trimmedBase.lastIndexOf(':')) {
            int lastComma = trimmedBase.lastIndexOf(',');
            trimmedBase = trimmedBase.substring(0, lastComma);
        }
        return trimmedBase + suffix;
    }

    @NonNull
    public static String withAvatarPlaybackMode(@Nullable String rawDescriptor, @Nullable String playbackMode) {
        AnimatedAvatarSpec spec = parseAnimatedAvatarDescriptor(rawDescriptor);
        if (spec == null) {
            return "";
        }
        if (spec.isSticker) {
            return encodeAnimatedStickerAvatarDescriptor(
                    spec.stickersetId, spec.stickersetAccessHash, spec.stickersetShortName, spec.stickerId, spec.backgroundColors, playbackMode);
        }
        return encodeAnimatedAvatarDescriptor(spec.documentId, spec.backgroundColors, playbackMode);
    }

    private static void appendAvatarColorsHex(
            @NonNull StringBuilder sb,
            @Nullable int[] backgroundColors,
            boolean compactRgb,
            int maxColors) {
        if (backgroundColors == null || backgroundColors.length == 0 || maxColors <= 0) {
            return;
        }
        int count = Math.min(Math.min(4, maxColors), backgroundColors.length);
        int appended = 0;
        for (int i = 0; i < count; i++) {
            int c = backgroundColors[i];
            if (c == 0) {
                continue;
            }
            if (appended > 0) {
                sb.append(',');
            }
            if (compactRgb) {
                sb.append(String.format(Locale.US, "%06X", c & 0xFFFFFF));
            } else {
                sb.append(String.format(Locale.US, "%08X", ColorUtils.setAlphaComponent(c, 255)));
            }
            appended++;
        }
    }

    @NonNull
    private static String sanitizeStickerShortName(@Nullable String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch == ':' || ch == '@' || ch == '|' || Character.isWhitespace(ch)) {
                continue;
            }
            sb.append(ch);
        }
        return sb.toString();
    }

    @Nullable
    public static AnimatedAvatarSpec parseAnimatedAvatarDescriptor(@Nullable String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        String playbackMode = PLAYBACK_LOOP;
        int pipeIdx = trimmed.lastIndexOf('|');
        if (pipeIdx > 0) {
            playbackMode = normalizePlaybackMode(trimmed.substring(pipeIdx + 1));
            trimmed = trimmed.substring(0, pipeIdx).trim();
        }
        if (trimmed.startsWith(ANIMATED_STICKER_AVATAR_PREFIX)) {
            String body = trimmed.substring(ANIMATED_STICKER_AVATAR_PREFIX.length());
            String[] parts = body.split(":", 4);
            if (parts.length < 3) {
                return null;
            }
            long setId;
            long accessHash;
            long stickerId;
            try {
                setId = Long.parseLong(parts[0].trim());
                accessHash = Long.parseLong(parts[1].trim());
                stickerId = Long.parseLong(parts[2].trim());
            } catch (Throwable ignored) {
                // Invalid numeric descriptor tokens safely yield null animated avatar spec.
                return null;
            }
            if (stickerId == 0L) {
                return null;
            }
            String tail = parts.length >= 4 ? parts[3] : "";
            String colorsPart = tail;
            String shortName = "";
            int atIdx = tail.indexOf('@');
            if (atIdx >= 0) {
                colorsPart = tail.substring(0, atIdx);
                shortName = sanitizeStickerShortName(tail.substring(atIdx + 1));
            }
            return new AnimatedAvatarSpec(setId, accessHash, shortName, stickerId, parseAvatarColorsHex(colorsPart), playbackMode);
        }
        if (!trimmed.startsWith(ANIMATED_AVATAR_PREFIX)) {
            return null;
        }
        String body = trimmed.substring(ANIMATED_AVATAR_PREFIX.length());
        int colon = body.indexOf(':');
        String idPart = colon >= 0 ? body.substring(0, colon) : body;
        String colorsPart = colon >= 0 ? body.substring(colon + 1) : "";
        long docId;
        try {
            docId = Long.parseLong(idPart.trim());
        } catch (Throwable ignored) {
            // Invalid numeric emoji avatar ID safely yields null spec.
            return null;
        }
        if (docId == 0L) {
            return null;
        }
        return new AnimatedAvatarSpec(docId, parseAvatarColorsHex(colorsPart), playbackMode);
    }

    private static int[] parseAvatarColorsHex(@Nullable String colorsPart) {
        List<Integer> colors = new ArrayList<>(4);
        if (colorsPart != null && !colorsPart.trim().isEmpty()) {
            String[] parts = colorsPart.split(",");
            for (String p : parts) {
                if (colors.size() >= 4) break;
                String hex = p != null ? p.trim().replace("#", "") : "";
                if (hex.isEmpty()) continue;
                try {
                    long parsed = Long.parseLong(hex, 16);
                    int argb = hex.length() <= 6
                            ? ColorUtils.setAlphaComponent((int) parsed, 255)
                            : (int) parsed;
                    colors.add(argb);
                } catch (Throwable ignored) {
                    // Skip invalid hex color channel token and keep valid entries/defaults.
                }
            }
        }
        if (colors.isEmpty()) {
            colors.add(AvatarConstructorFragment.defaultColors[0][0]);
            colors.add(AvatarConstructorFragment.defaultColors[0][1]);
        }
        int[] out = new int[colors.size()];
        for (int i = 0; i < colors.size(); i++) {
            out[i] = colors.get(i);
        }
        return out;
    }

    @Nullable
    public static TLRPC.VideoSize toVideoSizeMarkup(@Nullable AnimatedAvatarSpec spec) {
        if (spec == null) {
            return null;
        }
        if (spec.isSticker) {
            if (spec.stickerId == 0L) {
                return null;
            }
            TLRPC.TL_videoSizeStickerMarkup markup = new TLRPC.TL_videoSizeStickerMarkup();
            if (spec.stickersetId == 0L && !spec.stickersetShortName.isEmpty()) {
                TLRPC.TL_inputStickerSetShortName set = new TLRPC.TL_inputStickerSetShortName();
                set.short_name = spec.stickersetShortName;
                markup.stickerset = set;
            } else {
                TLRPC.TL_inputStickerSetID set = new TLRPC.TL_inputStickerSetID();
                set.id = spec.stickersetId;
                set.access_hash = spec.stickersetAccessHash;
                if (!spec.stickersetShortName.isEmpty()) {
                    set.short_name = spec.stickersetShortName;
                }
                markup.stickerset = set;
            }
            markup.sticker_id = spec.stickerId;
            populateBackgroundColors(markup.background_colors, spec.backgroundColors);
            return markup;
        }
        if (spec.documentId == 0L) {
            return null;
        }
        TLRPC.TL_videoSizeEmojiMarkup markup = new TLRPC.TL_videoSizeEmojiMarkup();
        markup.emoji_id = spec.documentId;
        populateBackgroundColors(markup.background_colors, spec.backgroundColors);
        return markup;
    }

    private static void populateBackgroundColors(
            @NonNull ArrayList<Integer> target,
            @Nullable int[] backgroundColors) {
        if (backgroundColors != null && backgroundColors.length > 0) {
            for (int c : backgroundColors) {
                target.add(ColorUtils.setAlphaComponent(c, 255));
            }
        } else {
            target.add(AvatarConstructorFragment.defaultColors[0][0]);
            target.add(AvatarConstructorFragment.defaultColors[0][1]);
        }
    }

    /**
     * SizeNotifierFrameLayout subclass mirroring Telegram's official ChannelCreateActivity layout:
     * keeps every {@link EmojiView} popup anchored strictly at the bottom keyboard slot (never inside
     * a ScrollView or mid-screen) and coordinates multiple {@link EditTextEmoji} fields so opening
     * one field's emoji keyboard closes any sibling field's open emoji panel.
     */
    public static class EmojiHostSizeNotifierFrameLayout extends SizeNotifierFrameLayout {
        private static final long ZOMBIE_CLEANUP_DELAY_MS = 300L;
        private final List<EditTextEmoji> emojiFields = new ArrayList<>();
        @Nullable
        private EditTextEmoji activePopupField;
        @Nullable
        private View scrollContentTarget;
        private boolean ignoreLayout;
        private boolean globalFocusListenerAttached;
        @Nullable
        private Runnable zombieCleanupRunnable;
        private final android.view.ViewTreeObserver.OnGlobalFocusChangeListener globalFocusListener =
                (oldFocus, newFocus) -> {
                    if (newFocus == null || emojiFields.isEmpty()) {
                        return;
                    }
                    EditTextEmoji openField = findAnyVisiblePopupField();
                    if (openField == null) {
                        return;
                    }
                    // Preserve EmojiView's built-in emoji search box & the open field's own subtree.
                    if (isFocusInsideFieldOrEmojiPopup(newFocus, openField)) {
                        return;
                    }
                    // Focus moved to a different input (e.g., Category / Time Limit or another EditText).
                    hideAllPopups(false);
                };

        public EmojiHostSizeNotifierFrameLayout(@NonNull Context context) {
            super(context);
        }

        private void attachGlobalFocusListenerIfNeeded() {
            if (globalFocusListenerAttached || emojiFields.isEmpty()) {
                return;
            }
            try {
                android.view.ViewTreeObserver vto = getViewTreeObserver();
                if (vto != null && vto.isAlive()) {
                    vto.addOnGlobalFocusChangeListener(globalFocusListener);
                    globalFocusListenerAttached = true;
                }
            } catch (Throwable ignored) {
                // Safe guard in detached views or unit tests.
            }
        }

        private void detachGlobalFocusListener() {
            if (!globalFocusListenerAttached) {
                return;
            }
            globalFocusListenerAttached = false;
            try {
                android.view.ViewTreeObserver vto = getViewTreeObserver();
                if (vto != null && vto.isAlive()) {
                    vto.removeOnGlobalFocusChangeListener(globalFocusListener);
                }
            } catch (Throwable ignored) {
            }
        }

        private void scheduleZombieCleanup() {
            if (zombieCleanupRunnable != null) {
                return;
            }
            zombieCleanupRunnable = () -> {
                zombieCleanupRunnable = null;
                boolean cleaned = false;
                ignoreLayout = true;
                for (int i = 0; i < emojiFields.size(); i++) {
                    EditTextEmoji f = emojiFields.get(i);
                    if (f != null && !f.isPopupShowing() && !f.isAnimatePopupClosing() && isEmojiViewVisible(f)) {
                        try {
                            f.hideEmojiView();
                        } catch (Throwable ignored) {
                        }
                        cleaned = true;
                    }
                }
                ignoreLayout = false;
                if (cleaned) {
                    if (activePopupField != null && !activePopupField.isPopupShowing()) {
                        activePopupField = null;
                    }
                    requestLayout();
                }
            };
            postDelayed(zombieCleanupRunnable, ZOMBIE_CLEANUP_DELAY_MS);
        }

        private void cancelZombieCleanup() {
            if (zombieCleanupRunnable != null) {
                removeCallbacks(zombieCleanupRunnable);
                zombieCleanupRunnable = null;
            }
        }

        private static boolean isEmojiViewVisible(@Nullable EditTextEmoji f) {
            if (f == null) {
                return false;
            }
            View ev = f.getEmojiView();
            return ev != null && ev.getVisibility() == View.VISIBLE;
        }

        private static boolean isFieldPopupVisible(@Nullable EditTextEmoji f) {
            return f != null && (f.isPopupShowing() || isEmojiViewVisible(f));
        }

        @Nullable
        private EditTextEmoji findAnyVisiblePopupField() {
            if (activePopupField != null && isFieldPopupVisible(activePopupField)) {
                return activePopupField;
            }
            for (int i = 0; i < emojiFields.size(); i++) {
                EditTextEmoji f = emojiFields.get(i);
                if (isFieldPopupVisible(f)) {
                    return f;
                }
            }
            return null;
        }

        private static boolean isViewInside(@Nullable View target, @Nullable View container) {
            if (target == null || container == null) {
                return false;
            }
            View cur = target;
            while (cur != null) {
                if (cur == container) {
                    return true;
                }
                android.view.ViewParent parent = cur.getParent();
                cur = parent instanceof View ? (View) parent : null;
            }
            return false;
        }

        private static boolean isFocusInsideFieldOrEmojiPopup(@Nullable View focus, @NonNull EditTextEmoji field) {
            if (focus == null) {
                return false;
            }
            if (isViewInside(focus, field) || isViewInside(focus, field.getEditText())) {
                return true;
            }
            View emojiView = field.getEmojiView();
            return emojiView != null && isViewInside(focus, emojiView);
        }

        public void registerEditTextEmoji(@Nullable EditTextEmoji field) {
            if (field == null) {
                return;
            }
            if (!emojiFields.contains(field)) {
                emojiFields.add(field);
            }
            attachGlobalFocusListenerIfNeeded();
            if (field.getEditText() != null) {
                field.getEditText().setOnFocusChangeListener((v, hasFocus) -> {
                    if (hasFocus && activePopupField != null && activePopupField != field) {
                        hideOtherPopups(field);
                    }
                });
            }
        }

        public void setScrollContentTarget(@Nullable View target) {
            this.scrollContentTarget = target;
        }

        public void resumeEmojiFields() {
            for (int i = 0; i < emojiFields.size(); i++) {
                EditTextEmoji f = emojiFields.get(i);
                if (f != null) {
                    try {
                        f.onResume();
                    } catch (Throwable ignored) {
                    }
                }
            }
            attachGlobalFocusListenerIfNeeded();
        }

        public void pauseEmojiFields() {
            hideAllPopups(false);
            for (int i = 0; i < emojiFields.size(); i++) {
                EditTextEmoji f = emojiFields.get(i);
                if (f != null) {
                    try {
                        f.onPause();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        public boolean isAnyPopupShowing() {
            for (int i = 0; i < emojiFields.size(); i++) {
                EditTextEmoji f = emojiFields.get(i);
                if (isFieldPopupVisible(f)) {
                    return true;
                }
            }
            return false;
        }

        public void hideAllPopups(boolean byBackButton) {
            cancelZombieCleanup();
            for (int i = 0; i < emojiFields.size(); i++) {
                EditTextEmoji f = emojiFields.get(i);
                if (f == null) {
                    continue;
                }
                if (f.isPopupShowing()) {
                    f.hidePopup(byBackButton);
                } else if (isEmojiViewVisible(f) && !f.isAnimatePopupClosing()) {
                    f.hideEmojiView();
                }
            }
            activePopupField = null;
        }

        public int getActiveEmojiPadding() {
            int max = 0;
            for (int i = 0; i < emojiFields.size(); i++) {
                EditTextEmoji f = emojiFields.get(i);
                if (f != null && f.isPopupShowing()) {
                    max = Math.max(max, f.getEmojiPadding());
                }
            }
            return max;
        }

        private boolean isPopupChildActivelyShowing(@NonNull View child) {
            for (int i = 0; i < emojiFields.size(); i++) {
                EditTextEmoji f = emojiFields.get(i);
                if (f != null && (f.getEmojiView() == child || f.isPopupView(child))) {
                    return f.isPopupShowing() || f.isAnimatePopupClosing();
                }
            }
            return false;
        }

        protected boolean isActionBarChild(@NonNull View child) {
            return false;
        }

        protected boolean isPopupChild(@NonNull View child) {
            if (child instanceof EmojiView) {
                return true;
            }
            for (int i = 0; i < emojiFields.size(); i++) {
                EditTextEmoji f = emojiFields.get(i);
                if (f != null && f.isPopupView(child)) {
                    return true;
                }
            }
            return false;
        }

        private void hideOtherPopups(@Nullable EditTextEmoji keep) {
            for (int i = 0; i < emojiFields.size(); i++) {
                EditTextEmoji f = emojiFields.get(i);
                if (f != null && f != keep && isFieldPopupVisible(f)) {
                    if (f.isPopupShowing()) {
                        f.hidePopup(false);
                    }
                    if (!f.isAnimatePopupClosing()) {
                        f.hideEmojiView();
                    }
                }
            }
        }

        private void reconcileExclusivePopups() {
            EditTextEmoji newlyOpened = null;
            int showingCount = 0;
            for (int i = 0; i < emojiFields.size(); i++) {
                EditTextEmoji f = emojiFields.get(i);
                if (f != null && f.isPopupShowing()) {
                    showingCount++;
                    if (f != activePopupField) {
                        newlyOpened = f;
                    }
                }
            }
            if (showingCount > 1) {
                EditTextEmoji winner = newlyOpened != null ? newlyOpened : activePopupField;
                ignoreLayout = true;
                hideOtherPopups(winner);
                ignoreLayout = false;
                activePopupField = winner;
            } else if (showingCount == 1) {
                for (int i = 0; i < emojiFields.size(); i++) {
                    EditTextEmoji f = emojiFields.get(i);
                    if (f != null && f.isPopupShowing()) {
                        activePopupField = f;
                        break;
                    }
                }
            } else {
                activePopupField = null;
            }
        }

        private int safeMeasureKeyboardHeight() {
            try {
                if (getWindowToken() == null || getRootView() == null) {
                    return 0;
                }
                return Math.max(0, measureKeyboardHeight());
            } catch (Throwable ignored) {
                // Window attachment metrics may be absent in detached views or unit tests.
                return 0;
            }
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            if (emojiFields.isEmpty()) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
                return;
            }
            int widthSize = MeasureSpec.getSize(widthMeasureSpec);
            int heightSize = MeasureSpec.getSize(heightMeasureSpec);
            setMeasuredDimension(widthSize, heightSize);
            int usableHeight = heightSize - getPaddingTop();

            int keyboardSize = safeMeasureKeyboardHeight();
            if (keyboardSize > AndroidUtilities.dp(20)) {
                cancelZombieCleanup();
                ignoreLayout = true;
                for (int i = 0; i < emojiFields.size(); i++) {
                    EditTextEmoji f = emojiFields.get(i);
                    if (f != null) {
                        f.hideEmojiView();
                    }
                }
                activePopupField = null;
                ignoreLayout = false;
            } else {
                reconcileExclusivePopups();
                // Pack 10D: Clean up zombie EmojiView instances (VISIBLE while isPopupShowing() == false).
                boolean needsDeferredCleanup = false;
                ignoreLayout = true;
                for (int i = 0; i < emojiFields.size(); i++) {
                    EditTextEmoji f = emojiFields.get(i);
                    if (f != null && !f.isPopupShowing() && !f.isAnimatePopupClosing() && isEmojiViewVisible(f)) {
                        if (f.isWaitingForKeyboardOpen()) {
                            needsDeferredCleanup = true;
                        } else {
                            f.hideEmojiView();
                        }
                    }
                }
                ignoreLayout = false;
                if (needsDeferredCleanup) {
                    scheduleZombieCleanup();
                } else {
                    cancelZombieCleanup();
                }
            }

            int activePadding = (keyboardSize <= AndroidUtilities.dp(20)
                    && !AndroidUtilities.isInMultiwindow && !AndroidUtilities.isTablet())
                    ? getActiveEmojiPadding() : 0;

            int childCount = getChildCount();
            for (int i = 0; i < childCount; i++) {
                View child = getChildAt(i);
                if (child == null || child.getVisibility() == GONE) {
                    continue;
                }
                if (isActionBarChild(child)) {
                    measureChildWithMargins(child, widthMeasureSpec, 0, heightMeasureSpec, 0);
                } else if (isPopupChild(child)) {
                    if (AndroidUtilities.isInMultiwindow || AndroidUtilities.isTablet()) {
                        int targetH = AndroidUtilities.isTablet()
                                ? Math.min(AndroidUtilities.dp(200), Math.max(AndroidUtilities.dp(120), usableHeight - AndroidUtilities.statusBarHeight + getPaddingTop()))
                                : Math.max(AndroidUtilities.dp(160), usableHeight - AndroidUtilities.statusBarHeight + getPaddingTop());
                        child.measure(
                                MeasureSpec.makeMeasureSpec(widthSize, MeasureSpec.EXACTLY),
                                MeasureSpec.makeMeasureSpec(targetH, MeasureSpec.EXACTLY));
                    } else {
                        int lpH = child.getLayoutParams() != null && child.getLayoutParams().height > 0
                                ? child.getLayoutParams().height
                                : Math.max(AndroidUtilities.dp(220), activePadding);
                        child.measure(
                                MeasureSpec.makeMeasureSpec(widthSize, MeasureSpec.EXACTLY),
                                MeasureSpec.makeMeasureSpec(lpH, MeasureSpec.EXACTLY));
                    }
                } else {
                    int usedH = (scrollContentTarget != null && child == scrollContentTarget && activePadding > 0)
                            ? activePadding : 0;
                    measureChildWithMargins(child, widthMeasureSpec, 0, heightMeasureSpec, usedH);
                }
            }
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            if (emojiFields.isEmpty()) {
                super.onLayout(changed, l, t, r, b);
                return;
            }
            final int count = getChildCount();
            int keyboardSize = safeMeasureKeyboardHeight();
            int paddingBottom = keyboardSize <= AndroidUtilities.dp(20)
                    && !AndroidUtilities.isInMultiwindow && !AndroidUtilities.isTablet()
                    ? getActiveEmojiPadding() : 0;
            setBottomClip(scrollContentTarget != null ? 0 : paddingBottom);

            for (int i = 0; i < count; i++) {
                final View child = getChildAt(i);
                if (child == null || child.getVisibility() == GONE) {
                    continue;
                }
                final ViewGroup.LayoutParams rawLp = child.getLayoutParams();
                final int gravity;
                final int leftMargin;
                final int topMargin;
                final int rightMargin;
                final int bottomMargin;
                if (rawLp instanceof LayoutParams) {
                    LayoutParams lp = (LayoutParams) rawLp;
                    gravity = lp.gravity;
                    leftMargin = lp.leftMargin;
                    topMargin = lp.topMargin;
                    rightMargin = lp.rightMargin;
                    bottomMargin = lp.bottomMargin;
                } else if (rawLp instanceof ViewGroup.MarginLayoutParams) {
                    ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) rawLp;
                    gravity = -1;
                    leftMargin = mlp.leftMargin;
                    topMargin = mlp.topMargin;
                    rightMargin = mlp.rightMargin;
                    bottomMargin = mlp.bottomMargin;
                } else {
                    gravity = -1;
                    leftMargin = topMargin = rightMargin = bottomMargin = 0;
                }

                final int width = child.getMeasuredWidth();
                final int height = child.getMeasuredHeight();

                int childLeft;
                int childTop;

                int resolvedGravity = gravity == -1 ? (Gravity.TOP | Gravity.LEFT) : gravity;
                final int absoluteGravity = resolvedGravity & Gravity.HORIZONTAL_GRAVITY_MASK;
                final int verticalGravity = resolvedGravity & Gravity.VERTICAL_GRAVITY_MASK;

                switch (absoluteGravity & Gravity.HORIZONTAL_GRAVITY_MASK) {
                    case Gravity.CENTER_HORIZONTAL:
                        childLeft = (r - l - width) / 2 + leftMargin - rightMargin;
                        break;
                    case Gravity.RIGHT:
                        childLeft = r - l - width - rightMargin;
                        break;
                    case Gravity.LEFT:
                    default:
                        childLeft = leftMargin;
                }

                switch (verticalGravity) {
                    case Gravity.TOP:
                        childTop = topMargin + getPaddingTop();
                        break;
                    case Gravity.CENTER_VERTICAL:
                        childTop = ((b - paddingBottom) - t - height) / 2 + topMargin - bottomMargin;
                        break;
                    case Gravity.BOTTOM:
                        childTop = ((b - paddingBottom) - t) - height - bottomMargin;
                        break;
                    default:
                        childTop = topMargin;
                }

                if (isPopupChild(child)) {
                    childLeft = 0;
                    boolean activelyShowing = isPopupChildActivelyShowing(child) || paddingBottom > 0;
                    if (!activelyShowing) {
                        // Pack 10D: Never lay out a non-showing / zombie EmojiView on-screen.
                        childTop = getMeasuredHeight();
                    } else if (AndroidUtilities.isTablet()) {
                        childTop = getMeasuredHeight() - child.getMeasuredHeight();
                    } else {
                        childTop = getMeasuredHeight() + Math.max(0, keyboardSize) - child.getMeasuredHeight();
                    }
                }
                child.layout(childLeft, childTop, childLeft + width, childTop + height);
            }
            try {
                notifyHeightChanged();
            } catch (Throwable ignored) {
                // Safe guard when keyboard listener runs before view is attached to a parent window.
            }
        }

        @Override
        public void requestLayout() {
            if (ignoreLayout) {
                return;
            }
            super.requestLayout();
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            attachGlobalFocusListenerIfNeeded();
        }

        @Override
        protected void onDetachedFromWindow() {
            cancelZombieCleanup();
            detachGlobalFocusListener();
            hideAllPopups(false);
            super.onDetachedFromWindow();
        }

        public void destroyEmojiFields() {
            cancelZombieCleanup();
            detachGlobalFocusListener();
            hideAllPopups(false);
            for (int i = 0; i < emojiFields.size(); i++) {
                EditTextEmoji f = emojiFields.get(i);
                if (f != null) {
                    try {
                        f.onDestroy();
                    } catch (Throwable ignored) {
                    }
                }
            }
            emojiFields.clear();
            activePopupField = null;
        }
    }

    /**
     * Hosts a modal Telegram {@link BottomSheet} backed by a {@link EmojiHostSizeNotifierFrameLayout} so
     * {@link EditTextEmoji} popup keyboards (emoji & custom animated emoji) anchor cleanly at the bottom
     * keyboard slot of the sheet rather than floating mid-screen inside a ScrollView.
     */
    public static final class SheetHost {
        public final BottomSheet sheet;
        public final EmojiHostSizeNotifierFrameLayout root;
        public final ScrollView scrollView;
        public final LinearLayout formColumn;

        public SheetHost(@NonNull Context context, @NonNull String title, @Nullable Theme.ResourcesProvider rp) {
            sheet = new BottomSheet(context, true, rp) {
                @Override
                protected void onCreate(android.os.Bundle savedInstanceState) {
                    super.onCreate(savedInstanceState);
                    if (containerView != null) {
                        setAllowNestedScroll(false);
                    }
                }

                @Override
                public void onBackPressed() {
                    if (root != null && root.isAnyPopupShowing()) {
                        root.hideAllPopups(true);
                        return;
                    }
                    super.onBackPressed();
                }

                @Override
                public void dismiss() {
                    if (root != null) {
                        root.hideAllPopups(false);
                    }
                    super.dismiss();
                }
            };
            sheet.setApplyTopPadding(false);
            sheet.setApplyBottomPadding(false);
            sheet.setCanDismissWithSwipe(false);
            sheet.smoothKeyboardAnimationEnabled = false;

            LinearLayout wrapper = new LinearLayout(context);
            wrapper.setOrientation(LinearLayout.VERTICAL);
            wrapper.setPadding(0, AndroidUtilities.dp(14), 0, AndroidUtilities.dp(12));

            root = new EmojiHostSizeNotifierFrameLayout(context) {
                @Override
                protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                    int w = MeasureSpec.getSize(widthMeasureSpec);
                    int displayY = AndroidUtilities.displaySize != null ? AndroidUtilities.displaySize.y : 0;
                    int maxH = Math.max(AndroidUtilities.dp(460), (int) (displayY * 0.86f));
                    int targetH;
                    if (isAnyPopupShowing()) {
                        targetH = maxH;
                    } else {
                        wrapper.measure(
                                MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                                MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST));
                        targetH = Math.min(maxH, Math.max(wrapper.getMeasuredHeight(), AndroidUtilities.dp(240)));
                    }
                    super.onMeasure(
                            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(targetH, MeasureSpec.EXACTLY));
                }
            };
            root.setScrollContentTarget(wrapper);
            root.setBackgroundColor(Theme.getColor(Theme.key_dialogBackground, rp));

            TextView header = createEmojiTextView(context);
            bindText(header, title);
            header.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
            header.setTypeface(AndroidUtilities.bold());
            header.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
            header.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(2), AndroidUtilities.dp(20), AndroidUtilities.dp(10));
            wrapper.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            scrollView = new ScrollView(context);
            scrollView.setClipToPadding(false);
            formColumn = new LinearLayout(context);
            formColumn.setOrientation(LinearLayout.VERTICAL);
            formColumn.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(4), AndroidUtilities.dp(20), AndroidUtilities.dp(12));
            scrollView.addView(formColumn, LayoutHelper.createScroll(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));
            wrapper.addView(scrollView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

            root.addView(wrapper, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));
            sheet.setCustomView(root);
        }
    }

    @NonNull
    public static String stripMarkupToPlainText(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        if (raw.indexOf("[tg_emoji:") < 0) {
            return raw;
        }
        Matcher matcher = TAG_PATTERN.matcher(raw);
        StringBuffer sb = new StringBuffer();
        while (matcher.find()) {
            String fallback = matcher.group(2);
            matcher.appendReplacement(sb, Matcher.quoteReplacement(!TextUtils.isEmpty(fallback) ? fallback : "\u2728"));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    /**
     * Returns 1..3 when {@code raw} contains ONLY 1 to 3 standalone emojis
     * (standard Unicode emoji clusters or {@code [tg_emoji:...]} tags) and no other text.
     * Returns 0 otherwise.
     */
    public static int countStandaloneEmojis(@Nullable String raw) {
        if (raw == null) {
            return 0;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.indexOf('\n') >= 0 || trimmed.indexOf('\r') >= 0) {
            return 0;
        }
        int count = 0;
        int len = trimmed.length();
        int i = 0;
        while (i < len) {
            char ch = trimmed.charAt(i);
            if (Character.isWhitespace(ch)) {
                i++;
                continue;
            }
            if (ch == '[') {
                Matcher m = TAG_PATTERN.matcher(trimmed);
                if (m.find(i) && m.start() == i) {
                    count++;
                    if (count > 3) {
                        return 0;
                    }
                    i = m.end();
                    continue;
                }
                return 0;
            }
            int consumed = consumeEmojiCluster(trimmed, i, len);
            if (consumed <= 0) {
                return 0;
            }
            count++;
            if (count > 3) {
                return 0;
            }
            i += consumed;
        }
        return count;
    }

    private static int consumeEmojiCluster(@NonNull String s, int start, int len) {
        int cp = s.codePointAt(start);
        int charCount = Character.charCount(cp);
        int idx = start + charCount;

        // Regional indicator pair (flags)
        if (cp >= 0x1F1E6 && cp <= 0x1F1FF) {
            if (idx < len) {
                int nextCp = s.codePointAt(idx);
                if (nextCp >= 0x1F1E6 && nextCp <= 0x1F1FF) {
                    return (idx + Character.charCount(nextCp)) - start;
                }
            }
            return 0;
        }

        // Keycap sequence: [0-9#*] + optional FE0F + 20E3
        if ((cp >= '0' && cp <= '9') || cp == '#' || cp == '*') {
            int probe = idx;
            if (probe < len && s.charAt(probe) == '\uFE0F') {
                probe++;
            }
            if (probe < len && s.charAt(probe) == '\u20E3') {
                return (probe + 1) - start;
            }
            return 0;
        }

        if (!isEmojiBaseCodePoint(cp)) {
            return 0;
        }

        // Consume optional variation selector, skin tone modifier, and ZWJ chains
        while (idx < len) {
            int next = s.codePointAt(idx);
            if (next == 0xFE0F || next == 0xFE0E || (next >= 0x1F3FB && next <= 0x1F3FF)) {
                idx += Character.charCount(next);
            } else if (next == 0x200D) {
                int afterZwj = idx + 1;
                if (afterZwj >= len) {
                    break;
                }
                int joined = s.codePointAt(afterZwj);
                if (!isEmojiBaseCodePoint(joined) && joined != 0x2640 && joined != 0x2642 && joined != 0x2695 && joined != 0x2696 && joined != 0x2708) {
                    break;
                }
                idx = afterZwj + Character.charCount(joined);
            } else {
                break;
            }
        }
        return idx - start;
    }

    private static boolean isEmojiBaseCodePoint(int cp) {
        return (cp >= 0x1F300 && cp <= 0x1FAFF)
                || (cp >= 0x2600 && cp <= 0x27BF)
                || (cp >= 0x2300 && cp <= 0x23FF)
                || (cp >= 0x2B00 && cp <= 0x2BFF)
                || (cp >= 0x2194 && cp <= 0x21AA)
                || cp == 0x00A9 || cp == 0x00AE || cp == 0x203C || cp == 0x2049
                || cp == 0x2122 || cp == 0x2139 || cp == 0x24C2 || cp == 0x3030
                || cp == 0x303D || cp == 0x3297 || cp == 0x3299;
    }

    public static int resolveActiveMtprotoAccount() {
        try {
            int selected = UserConfig.selectedAccount;
            if (selected >= 0 && selected < UserConfig.MAX_ACCOUNT_COUNT && UserConfig.getInstance(selected).isClientActivated()) {
                return selected;
            }
            for (int i = 0; i < UserConfig.MAX_ACCOUNT_COUNT; i++) {
                if (UserConfig.getInstance(i).isClientActivated()) {
                    return i;
                }
            }
        } catch (Throwable ignored) {
            // UserConfig native globals are uninitialized in pure JVM tests.
        }
        return UserConfig.selectedAccount;
    }

    public static boolean isMtprotoAvailable() {
        try {
            int account = resolveActiveMtprotoAccount();
            return account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT && UserConfig.getInstance(account).isClientActivated();
        } catch (Throwable ignored) {
            // UserConfig native globals are uninitialized in pure JVM tests.
            return false;
        }
    }

    private static boolean isPureAscii(@NonNull String chunk) {
        int len = chunk.length();
        for (int i = 0; i < len; i++) {
            if (chunk.charAt(i) >= 0x80) {
                return false;
            }
        }
        return true;
    }

    private static void appendStandardText(
            @NonNull SpannableStringBuilder target,
            @NonNull String chunk,
            @Nullable Paint.FontMetricsInt fontMetrics) {
        if (chunk.isEmpty()) {
            return;
        }
        if (isPureAscii(chunk)) {
            target.append(chunk);
            return;
        }
        try {
            CharSequence replaced = Emoji.replaceEmoji(chunk, fontMetrics, false);
            target.append(replaced != null ? replaced : chunk);
        } catch (Throwable ignored) {
            // Emoji bitmap tables may be unavailable in headless JVM tests; append raw chunk safely.
            target.append(chunk);
        }
    }

    private static String sanitizeFallback(String s) {
        if (s == null) {
            return "";
        }
        String cleaned = s.replace("[", "").replace("]", "").replace(":", "");
        return cleaned.trim();
    }
}
