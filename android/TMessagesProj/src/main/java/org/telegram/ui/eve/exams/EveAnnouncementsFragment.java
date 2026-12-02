package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.animation.LayoutTransition;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.util.Linkify;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DocumentObject;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.MessageDrawable;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextEmoji;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RLottieImageView;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.ThanosEffect;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.admin.EveAdminBroadcastsFragment;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.admin.EveAdminPollCreateFragment;
import org.telegram.ui.eve.admin.EveAdminRepository;
import org.telegram.ui.eve.admin.EveAdminUiChrome;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.polls.EvePollModel;
import org.telegram.ui.eve.polls.EveTelegramPollCardView;
import org.telegram.utils.glass.BaseFragmentSimpleGlass;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Official EVE Announcements Channel feed modeled after a Telegram Channel chat:
 * ActionBar with editable channel avatar + verified badge, chat-tinted wallpaper surface,
 * centered pill date dividers, Telegram message bubbles for Broadcasts, and inline interactive Polls.
 */
public class EveAnnouncementsFragment extends BaseFragment {

    private static final int ID_RETRY = 101;
    private static final int BASE_FEED_ID = 1000;
    private static final int REQ_PICK_PHOTO = 2401;
    private static final int MAX_PHOTO_BYTES = 5 * 1024 * 1024;
    private static final int FIXED_STICKER_SIZE_DP = 160;
    private static final String[] QUICK_REACTIONS = new String[] {
            "\u2764\uFE0F", "\uD83D\uDC4D", "\uD83D\uDC4E", "\uD83D\uDD25", "\uD83E\uDD70", "\uD83D\uDC4F", "\uD83D\uDE00"
    };

    @NonNull
    public static List<String> getQuickReactionEmojis() {
        return Collections.unmodifiableList(Arrays.asList(QUICK_REACTIONS));
    }

    public static int resolveFloatingEmojiDipSize(int emojiCount) {
        return emojiCount == 1 ? 96 : 64;
    }

    public static int getFixedStickerSizeDp() {
        return FIXED_STICKER_SIZE_DP;
    }

    private final EveExamRepository repo = EveExamRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout chatRoot;
    @Nullable
    private View actionBarFadeViewRef;
    @Nullable
    private EveAdminUiChrome.AvatarHeaderHandle avatarHeader;
    @Nullable
    private LinearLayout pinnedBar;
    @Nullable
    private View pinnedAccentBar;
    @Nullable
    private TextView pinnedLabelView;
    @Nullable
    private TextView pinnedSnippetView;
    @Nullable
    private ImageView pinnedUnpinBtn;
    @Nullable
    private String pinnedBroadcastId;
    @Nullable
    private LinearLayout composerBar;
    @Nullable
    private LinearLayout composerRow;
    @Nullable
    private LinearLayout editingBar;
    @Nullable
    private ImageView editingIconView;
    @Nullable
    private TextView editingTitleView;
    @Nullable
    private TextView editingPreviewView;
    @Nullable
    private ImageView editingCancelBtn;
    @Nullable
    private EveExamModels.BroadcastItem editingBroadcast;
    @Nullable
    private LinearLayout pendingPhotoBar;
    @Nullable
    private ImageView pendingPhotoThumb;
    @Nullable
    private TextView pendingPhotoLabel;
    @Nullable
    private ImageView pendingPhotoClearBtn;
    @Nullable
    private LinearLayout composerPill;
    @Nullable
    private EditTextEmoji composerInput;
    @Nullable
    private ImageView photoAttachBtn;
    @Nullable
    private ImageView quizBtn;
    @Nullable
    private ImageView sendBtn;
    @Nullable
    private ThanosEffect activeThanosEffect;
    @Nullable
    private byte[] pendingPhotoBytes;
    @Nullable
    private String pendingPhotoMime;
    @Nullable
    private String pendingPhotoName;
    private int topInsetPx = 0;
    private int bottomInsetPx = 0;
    private int lastObservedKeyboardHeight = 0;
    private boolean sendReadyVisual = false;
    private boolean sendingPost = false;

    private String channelName = "Announcements";
    private String channelAvatarUrl = "";
    private String channelAvatarEmoji = "";
    private List<EveExamModels.BroadcastItem> broadcasts = Collections.emptyList();
    private List<EvePollModel> polls = Collections.emptyList();
    private final List<FeedEntry> feedEntries = new ArrayList<>();
    private final java.util.Map<Integer, FeedEntry> entryByItemId = new java.util.HashMap<>();

    private String votingPollId = "";
    private int votingOptionIdx = -1;
    private boolean loading = true;
    private boolean destroyed = false;
    private boolean scrolledInitial = false;
    private String errorMessage = "";
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);

    private static final class FeedEntry {
        final long timestampMs;
        final EveExamModels.BroadcastItem broadcast;
        final EvePollModel poll;

        FeedEntry(EveExamModels.BroadcastItem broadcast) {
            this.timestampMs = broadcast.sentAtMs;
            this.broadcast = broadcast;
            this.poll = null;
        }

        FeedEntry(EvePollModel poll) {
            this.timestampMs = poll.createdAt;
            this.broadcast = null;
            this.poll = poll;
        }
    }

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    protected boolean useFadeDrawableForActionBar() {
        return false;
    }

    @Nullable
    @Override
    protected RecyclerListView getListViewForSimpleGlass() {
        return listView;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    public boolean drawEdgeNavigationBar() {
        return false;
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (composerInput != null && composerInput.isPopupShowing()) {
            if (invoked) {
                composerInput.hidePopup(true);
            }
            return false;
        }
        if (editingBroadcast != null) {
            if (invoked) {
                cancelEditingBroadcast();
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }

    private boolean isChannelAdmin() {
        return EveAdminUiChrome.hasCachedAdminRight(EveAdminModels.RIGHT_SEND_BROADCASTS);
    }

    private boolean canManageQuizzes() {
        return EveAdminUiChrome.hasCachedAdminRight(EveAdminModels.RIGHT_MODERATE_FEEDBACK)
                || isChannelAdmin();
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);

        hydrateCachedChannelData();

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                EveAnimatedEmojiHelper.decode(channelName, null),
                null,
                false,
                false,
                this::fillItems,
                this::onClick,
                this::onLongClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        }
                    }
                },
                this::applyChatTheme
        );
        listView = chrome.listView;
        chatRoot = (EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) chrome.rootView;
        actionBarFadeViewRef = chrome.actionBarFadeView;
        if (chatRoot != null && listView != null) {
            chatRoot.setScrollContentTarget(listView);
            chatRoot.setDelegate((keyboardHeight, isWidthGreater) -> {
                int effectiveH = Math.max(keyboardHeight, chatRoot.getActiveEmojiPadding());
                if (effectiveH > lastObservedKeyboardHeight && effectiveH > dp(40)) {
                    scrollToBottomIfNearEnd();
                }
                lastObservedKeyboardHeight = effectiveH;
            });
        }

        avatarHeader = EveAdminUiChrome.attachAvatarActionBarHeader(
                context,
                simpleActionBar,
                16,
                getResourceProvider());
        if (avatarHeader != null) {
            avatarHeader.setVerified(true);
        }

        attachPinnedBanner(context);

        if (isChannelAdmin()) {
            attachChannelComposer(context);
        } else {
            attachBaseInsetsListener();
        }

        if (EveAdminConfig.isAdminAvailable() && EveAdminRepository.getInstance().getCachedSnapshot() == null) {
            EveAdminRepository.getInstance().loadDashboardAsync(new EveAdminRepository.ResultCallback<EveAdminModels.DashboardSnapshot>() {
                @Override
                public void onSuccess(EveAdminModels.DashboardSnapshot data) {
                    if (!destroyed && composerBar == null && isChannelAdmin() && getParentActivity() != null) {
                        attachChannelComposer(getParentActivity());
                        updateHeader();
                        applyListPaddingForComposer();
                    }
                }

                @Override
                public void onError(String message, int httpStatus) {
                }
            });
        }

        updateHeader();

        applyChatTheme();
        rebuildFeedEntries();
        markVisibleAsSeen();

        fragmentView = chrome.rootView;
        reload();
        return chrome.rootView;
    }

    private void attachPinnedBanner(@NonNull Context context) {
        if (chatRoot == null || pinnedBar != null) {
            return;
        }
        pinnedBar = new LinearLayout(context);
        pinnedBar.setOrientation(LinearLayout.HORIZONTAL);
        pinnedBar.setGravity(Gravity.CENTER_VERTICAL);
        pinnedBar.setPadding(dp(12), dp(6), dp(8), dp(6));
        pinnedBar.setVisibility(View.GONE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            pinnedBar.setElevation(dp(3));
        }

        pinnedAccentBar = new View(context);
        pinnedBar.addView(pinnedAccentBar, LayoutHelper.createLinear(3, 28, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

        LinearLayout textCol = new LinearLayout(context);
        textCol.setOrientation(LinearLayout.VERTICAL);

        pinnedLabelView = new TextView(context);
        pinnedLabelView.setText("Pinned Message");
        pinnedLabelView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        pinnedLabelView.setTypeface(AndroidUtilities.bold());
        pinnedLabelView.setSingleLine(true);
        textCol.addView(pinnedLabelView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        pinnedSnippetView = EveAnimatedEmojiHelper.createEmojiTextView(context);
        pinnedSnippetView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        pinnedSnippetView.setSingleLine(true);
        pinnedSnippetView.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(pinnedSnippetView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        pinnedBar.addView(textCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL));

        pinnedUnpinBtn = new ImageView(context);
        pinnedUnpinBtn.setScaleType(ImageView.ScaleType.CENTER);
        pinnedUnpinBtn.setImageResource(R.drawable.msg_close);
        pinnedUnpinBtn.setContentDescription("Unpin Message");
        pinnedUnpinBtn.setOnClickListener(v -> {
            EveExamModels.BroadcastItem pinned = findPinnedBroadcast();
            if (pinned != null) {
                togglePinBroadcast(pinned);
            }
        });
        pinnedBar.addView(pinnedUnpinBtn, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL));

        pinnedBar.setOnClickListener(v -> scrollToBroadcastById(pinnedBroadcastId));
        chatRoot.addView(pinnedBar, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, 46, Gravity.TOP, 10, topInsetPx + ActionBar.getCurrentActionBarHeight() + dp(4), 10, 0));
    }

    private void attachBaseInsetsListener() {
        if (chatRoot == null) {
            return;
        }
        ViewCompat.setOnApplyWindowInsetsListener(chatRoot, (v, insets) -> {
            final Insets systemInsets = AndroidUtilities.getDefaultWindowInsets(insets, false);
            final Insets imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime());
            topInsetPx = systemInsets.top;
            int prevBottom = bottomInsetPx;
            bottomInsetPx = Math.max(systemInsets.bottom, imeInsets.bottom);
            EveAdminUiChrome.updateActionBarFadeHeight(actionBarFadeViewRef, topInsetPx);
            updatePinnedBannerLayout();
            if (composerBar != null) {
                composerBar.setPadding(dp(10), dp(4), dp(10), bottomInsetPx + dp(8));
            }
            applyListPaddingForComposer();
            if (bottomInsetPx > prevBottom + dp(40)) {
                scrollToBottomIfNearEnd();
            }
            return WindowInsetsCompat.CONSUMED;
        });
    }

    private void updatePinnedBannerLayout() {
        if (pinnedBar == null) return;
        ViewGroup.LayoutParams rawLp = pinnedBar.getLayoutParams();
        if (rawLp instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) rawLp;
            int expectedTop = topInsetPx + ActionBar.getCurrentActionBarHeight() + dp(4);
            if (lp.topMargin != expectedTop) {
                lp.topMargin = expectedTop;
                pinnedBar.setLayoutParams(lp);
            }
        }
    }

    private void scrollToBottomIfNearEnd() {
        if (destroyed || listView == null || listView.adapter == null || listView.layoutManager == null) {
            return;
        }
        int total = listView.adapter.getItemCount();
        if (total <= 0) return;
        int lastVisible = listView.layoutManager.findLastVisibleItemPosition();
        if (lastVisible == RecyclerView.NO_POSITION || lastVisible >= total - 4) {
            listView.post(() -> {
                if (!destroyed && listView != null && listView.adapter != null && listView.adapter.getItemCount() > 0) {
                    listView.smoothScrollToPosition(listView.adapter.getItemCount() - 1);
                }
            });
        }
    }

    private void attachChannelComposer(@NonNull Context context) {
        if (chatRoot == null || composerBar != null) {
            return;
        }
        Theme.ResourcesProvider rp = getResourceProvider();
        composerBar = new LinearLayout(context);
        composerBar.setOrientation(LinearLayout.VERTICAL);
        composerBar.setClipToPadding(false);
        composerBar.setClipChildren(false);
        composerBar.setLayoutTransition(new LayoutTransition());
        composerBar.setPadding(dp(10), dp(4), dp(10), bottomInsetPx + dp(8));

        editingBar = new LinearLayout(context);
        editingBar.setOrientation(LinearLayout.HORIZONTAL);
        editingBar.setGravity(Gravity.CENTER_VERTICAL);
        editingBar.setPadding(dp(12), dp(7), dp(8), dp(7));
        editingBar.setVisibility(View.GONE);

        editingIconView = new ImageView(context);
        editingIconView.setScaleType(ImageView.ScaleType.CENTER);
        editingIconView.setImageResource(R.drawable.msg_edit);
        editingBar.addView(editingIconView, LayoutHelper.createLinear(24, 24, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

        LinearLayout editTextCol = new LinearLayout(context);
        editTextCol.setOrientation(LinearLayout.VERTICAL);
        editingTitleView = new TextView(context);
        editingTitleView.setText("Edit Message");
        editingTitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        editingTitleView.setTypeface(AndroidUtilities.bold());
        editTextCol.addView(editingTitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        editingPreviewView = EveAnimatedEmojiHelper.createEmojiTextView(context);
        editingPreviewView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        editingPreviewView.setSingleLine(true);
        editingPreviewView.setEllipsize(TextUtils.TruncateAt.END);
        editTextCol.addView(editingPreviewView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        editingBar.addView(editTextCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL));

        editingCancelBtn = new ImageView(context);
        editingCancelBtn.setScaleType(ImageView.ScaleType.CENTER);
        editingCancelBtn.setImageResource(R.drawable.msg_close);
        editingCancelBtn.setContentDescription("Cancel Edit");
        editingCancelBtn.setOnClickListener(v -> cancelEditingBroadcast());
        editingBar.addView(editingCancelBtn, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL));

        composerBar.addView(editingBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        pendingPhotoBar = new LinearLayout(context);
        pendingPhotoBar.setOrientation(LinearLayout.HORIZONTAL);
        pendingPhotoBar.setGravity(Gravity.CENTER_VERTICAL);
        pendingPhotoBar.setPadding(dp(10), dp(6), dp(8), dp(6));
        pendingPhotoBar.setVisibility(View.GONE);

        pendingPhotoThumb = new ImageView(context);
        pendingPhotoThumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        pendingPhotoThumb.setClipToOutline(true);
        pendingPhotoThumb.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override
            public void getOutline(View view, android.graphics.Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(8));
            }
        });
        pendingPhotoBar.addView(pendingPhotoThumb, LayoutHelper.createLinear(38, 38, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

        pendingPhotoLabel = new TextView(context);
        pendingPhotoLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        pendingPhotoLabel.setSingleLine(true);
        pendingPhotoLabel.setEllipsize(TextUtils.TruncateAt.END);
        pendingPhotoBar.addView(pendingPhotoLabel, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL));

        pendingPhotoClearBtn = new ImageView(context);
        pendingPhotoClearBtn.setScaleType(ImageView.ScaleType.CENTER);
        pendingPhotoClearBtn.setImageResource(R.drawable.msg_close);
        pendingPhotoClearBtn.setContentDescription("Remove Photo");
        pendingPhotoClearBtn.setOnClickListener(v -> clearPendingPhoto());
        pendingPhotoBar.addView(pendingPhotoClearBtn, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL));

        composerBar.addView(pendingPhotoBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        composerRow = new LinearLayout(context);
        composerRow.setOrientation(LinearLayout.HORIZONTAL);
        composerRow.setGravity(Gravity.BOTTOM);
        composerRow.setClipToPadding(false);
        composerRow.setClipChildren(false);

        composerPill = new LinearLayout(context);
        composerPill.setOrientation(LinearLayout.HORIZONTAL);
        composerPill.setGravity(Gravity.CENTER_VERTICAL);
        composerPill.setMinimumHeight(dp(48));
        composerPill.setLayoutTransition(new LayoutTransition());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            composerPill.setElevation(dp(4));
        }

        composerInput = EveAnimatedEmojiHelper.createEditTextEmoji(
                context, chatRoot, this, "Broadcast", "", true, EditTextEmoji.STYLE_FRAGMENT, rp);
        composerInput.setEmojiButtonOnLeft(true);
        composerInput.setAllowStickers(true);
        composerInput.setAllowSearch(true);
        composerInput.setStickerSelectedListener((sticker, query) -> sendStickerPost(sticker));
        if (composerInput.getEditText() != null) {
            composerInput.getEditText().setMaxLines(4);
            composerInput.getEditText().setMinLines(1);
            composerInput.getEditText().setHideLine(true);
            composerInput.getEditText().setBackground(null);
            composerInput.getEditText().setPadding(dp(4), dp(8), dp(4), dp(8));
            composerInput.getEditText().addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {
                }

                @Override
                public void onTextChanged(CharSequence s, int start, int before, int count) {
                }

                @Override
                public void afterTextChanged(Editable s) {
                    updateSendButtonSpringState(true);
                }
            });
        }
        composerInput.setBackground(null);
        composerInput.setPadding(dp(4), 0, 0, 0);
        composerPill.addView(composerInput, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL));

        photoAttachBtn = new ImageView(context);
        photoAttachBtn.setScaleType(ImageView.ScaleType.CENTER);
        photoAttachBtn.setImageResource(R.drawable.msg_photos);
        photoAttachBtn.setContentDescription("Attach Photo");
        photoAttachBtn.setOnClickListener(v -> launchPhotoPicker());
        composerPill.addView(photoAttachBtn, LayoutHelper.createLinear(38, 40, Gravity.BOTTOM | Gravity.RIGHT, 0, 0, 0, 4));

        quizBtn = new ImageView(context);
        quizBtn.setScaleType(ImageView.ScaleType.CENTER);
        quizBtn.setImageResource(R.drawable.msg_stats);
        quizBtn.setContentDescription("Create Quiz");
        quizBtn.setOnClickListener(v -> EveAdminUiChrome.safePresentFragment(this, new EveAdminPollCreateFragment(this::reload)));
        composerPill.addView(quizBtn, LayoutHelper.createLinear(38, 40, Gravity.BOTTOM | Gravity.RIGHT, 0, 0, 6, 4));

        composerRow.addView(composerPill, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.BOTTOM));

        sendBtn = new ImageView(context);
        sendBtn.setScaleType(ImageView.ScaleType.CENTER);
        sendBtn.setImageResource(R.drawable.ic_send);
        sendBtn.setContentDescription("Send");
        sendBtn.setOnClickListener(v -> sendComposerPost());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            sendBtn.setElevation(dp(4));
        }
        composerRow.addView(sendBtn, LayoutHelper.createLinear(48, 48, Gravity.BOTTOM, 8, 0, 0, 0));

        composerBar.addView(composerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        chatRoot.addView(composerBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM));
        attachBaseInsetsListener();
        applyComposerThemeColors();
        updateSendButtonSpringState(false);
        applyListPaddingForComposer();
    }

    private void updateSendButtonSpringState(boolean animate) {
        if (sendBtn == null) return;
        boolean hasText = composerInput != null && composerInput.getText() != null
                && !composerInput.getText().toString().trim().isEmpty();
        boolean ready = hasText || (pendingPhotoBytes != null && pendingPhotoBytes.length > 0) || editingBroadcast != null;
        if (animate && ready != sendReadyVisual) {
            sendReadyVisual = ready;
            sendBtn.animate().cancel();
            sendBtn.setScaleX(0.84f);
            sendBtn.setScaleY(0.84f);
            sendBtn.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(200)
                    .setInterpolator(new OvershootInterpolator(1.4f))
                    .start();
        } else {
            sendReadyVisual = ready;
        }
    }

    private void applyListPaddingForComposer() {
        if (listView == null) return;
        int extraTop = (pinnedBar != null && pinnedBar.getVisibility() == View.VISIBLE) ? dp(52) : 0;
        int extraBottom = 0;
        if (composerBar != null) {
            boolean hasTopStrip = (pendingPhotoBytes != null) || (editingBroadcast != null);
            extraBottom = dp(hasTopStrip ? 118 : 66);
        }
        BaseFragmentSimpleGlass.setListViewParams(listView, topInsetPx + extraTop, bottomInsetPx + extraBottom, 0, 0);
    }

    private void launchPhotoPicker() {
        if (sendingPost) return;
        try {
            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.setType("image/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {
                    "image/jpeg", "image/png", "image/webp", "image/gif"
            });
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(Intent.createChooser(intent, "Attach Photo"), REQ_PICK_PHOTO);
        } catch (Throwable t) {
            BulletinFactory.of(this).createErrorBulletin("Unable to open gallery picker.").show();
        }
    }

    private void clearPendingPhoto() {
        pendingPhotoBytes = null;
        pendingPhotoMime = null;
        pendingPhotoName = null;
        if (pendingPhotoThumb != null) {
            pendingPhotoThumb.setImageBitmap(null);
        }
        if (pendingPhotoBar != null) {
            pendingPhotoBar.setVisibility(View.GONE);
        }
        updateSendButtonSpringState(true);
        applyListPaddingForComposer();
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        super.onActivityResultFragment(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_PHOTO || resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Context ctx = getParentActivity();
        if (ctx == null) return;
        final Uri uri = data.getData();
        org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
            try (InputStream is = ctx.getContentResolver().openInputStream(uri);
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                if (is == null) throw new IllegalStateException("Cannot read selected image.");
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) {
                    bos.write(buf, 0, n);
                    if (bos.size() > MAX_PHOTO_BYTES * 2) {
                        throw new IllegalArgumentException("Image exceeds maximum upload size.");
                    }
                }
                byte[] bytes = bos.toByteArray();
                String mime = ctx.getContentResolver().getType(uri);
                String lower = uri.toString().toLowerCase(Locale.US);
                if (mime == null || mime.isEmpty() || "application/octet-stream".equals(mime)) {
                    if (lower.endsWith(".png")) mime = "image/png";
                    else if (lower.endsWith(".webp")) mime = "image/webp";
                    else if (lower.endsWith(".gif")) mime = "image/gif";
                    else mime = "image/jpeg";
                }
                boolean isGifOrWebp = "image/gif".equalsIgnoreCase(mime) || "image/webp".equalsIgnoreCase(mime);
                if (!isGifOrWebp && bytes.length > 1500 * 1024) {
                    Bitmap decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                    if (decoded != null) {
                        int maxDim = 1600;
                        int w = decoded.getWidth();
                        int h = decoded.getHeight();
                        if (w > maxDim || h > maxDim) {
                            float scale = Math.min((float) maxDim / w, (float) maxDim / h);
                            Bitmap scaled = Bitmap.createScaledBitmap(decoded, Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)), true);
                            if (scaled != decoded) decoded.recycle();
                            decoded = scaled;
                        }
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        decoded.compress(Bitmap.CompressFormat.JPEG, 86, out);
                        decoded.recycle();
                        bytes = out.toByteArray();
                        mime = "image/jpeg";
                    }
                }
                if (bytes.length > MAX_PHOTO_BYTES) {
                    throw new IllegalArgumentException("Image must be 5MB or smaller.");
                }
                final byte[] finalBytes = bytes;
                final String finalMime = mime;
                final Bitmap previewBmp = BitmapFactory.decodeByteArray(finalBytes, 0, finalBytes.length);
                final String displayName = uri.getLastPathSegment() != null ? uri.getLastPathSegment() : "Photo attached";
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed) {
                        if (previewBmp != null) previewBmp.recycle();
                        return;
                    }
                    pendingPhotoBytes = finalBytes;
                    pendingPhotoMime = finalMime;
                    pendingPhotoName = displayName;
                    if (pendingPhotoThumb != null && previewBmp != null) {
                        pendingPhotoThumb.setImageBitmap(previewBmp);
                    }
                    if (pendingPhotoLabel != null) {
                        pendingPhotoLabel.setText("Photo ready • " + Math.max(1, finalBytes.length / 1024) + " KB");
                    }
                    if (pendingPhotoBar != null) {
                        pendingPhotoBar.setVisibility(View.VISIBLE);
                    }
                    updateSendButtonSpringState(true);
                    applyListPaddingForComposer();
                });
            } catch (Throwable t) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (!destroyed) {
                        BulletinFactory.of(EveAnnouncementsFragment.this)
                                .createErrorBulletin(t.getMessage() != null ? t.getMessage() : "Could not attach photo.").show();
                    }
                });
            }
        });
    }

    private void applyComposerThemeColors() {
        Theme.ResourcesProvider rp = getResourceProvider();
        if (pinnedBar != null) {
            int panelBg = EveExamChannelUi.resolveGlassPillColor(rp);
            GradientDrawable pinBg = new GradientDrawable();
            pinBg.setCornerRadius(dp(16));
            pinBg.setColor(panelBg);
            pinBg.setStroke(Math.max(1, dp(0.5f)), EveExamChannelUi.resolveGlassPillBorderColor(rp));
            pinnedBar.setBackground(pinBg);
        }
        int accentBlue = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        if (pinnedAccentBar != null) {
            pinnedAccentBar.setBackground(Theme.createRoundRectDrawable(dp(2), accentBlue));
        }
        if (pinnedLabelView != null) {
            pinnedLabelView.setTextColor(accentBlue);
        }
        if (pinnedSnippetView != null) {
            pinnedSnippetView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        }
        if (pinnedUnpinBtn != null) {
            pinnedUnpinBtn.setColorFilter(new PorterDuffColorFilter(
                    Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp), PorterDuff.Mode.MULTIPLY));
        }
        if (composerBar != null) {
            composerBar.setBackgroundColor(Color.TRANSPARENT);
        }
        if (composerInput != null && composerInput.getEditText() != null) {
            composerInput.getEditText().setHideLine(true);
            composerInput.getEditText().setBackground(null);
        }
        if (editingBar != null) {
            int panelBg = EveExamChannelUi.resolveGlassPillColor(rp);
            GradientDrawable editBg = new GradientDrawable();
            editBg.setCornerRadius(dp(16));
            editBg.setColor(panelBg);
            editBg.setStroke(Math.max(1, dp(0.5f)), EveExamChannelUi.resolveGlassPillBorderColor(rp));
            editingBar.setBackground(editBg);
        }
        if (editingIconView != null) {
            editingIconView.setColorFilter(new PorterDuffColorFilter(accentBlue, PorterDuff.Mode.MULTIPLY));
        }
        if (editingTitleView != null) {
            editingTitleView.setTextColor(accentBlue);
        }
        if (editingPreviewView != null) {
            editingPreviewView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
        }
        if (editingCancelBtn != null) {
            editingCancelBtn.setColorFilter(new PorterDuffColorFilter(
                    Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp), PorterDuff.Mode.MULTIPLY));
        }
        if (pendingPhotoBar != null) {
            int panelBg = EveExamChannelUi.resolveGlassPillColor(rp);
            GradientDrawable previewBg = new GradientDrawable();
            previewBg.setCornerRadius(dp(16));
            previewBg.setColor(panelBg);
            previewBg.setStroke(Math.max(1, dp(0.5f)), EveExamChannelUi.resolveGlassPillBorderColor(rp));
            pendingPhotoBar.setBackground(previewBg);
        }
        if (pendingPhotoLabel != null) {
            pendingPhotoLabel.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        }
        if (pendingPhotoClearBtn != null) {
            pendingPhotoClearBtn.setColorFilter(new PorterDuffColorFilter(
                    Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp), PorterDuff.Mode.MULTIPLY));
        }
        if (composerPill != null) {
            int panelBg = EveExamChannelUi.resolveGlassPillColor(rp);
            GradientDrawable pillBg = new GradientDrawable();
            pillBg.setCornerRadius(dp(24));
            pillBg.setColor(panelBg);
            pillBg.setStroke(Math.max(1, dp(0.5f)), EveExamChannelUi.resolveGlassPillBorderColor(rp));
            composerPill.setBackground(pillBg);
        }
        int iconTint = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int iconRipple = Theme.multAlpha(iconTint, 0.14f);
        if (photoAttachBtn != null) {
            photoAttachBtn.setColorFilter(new PorterDuffColorFilter(iconTint, PorterDuff.Mode.MULTIPLY));
            photoAttachBtn.setBackground(Theme.createSelectorDrawable(iconRipple, 1));
        }
        if (quizBtn != null) {
            quizBtn.setColorFilter(new PorterDuffColorFilter(iconTint, PorterDuff.Mode.MULTIPLY));
            quizBtn.setBackground(Theme.createSelectorDrawable(iconRipple, 1));
        }
        if (sendBtn != null) {
            int blue = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
            int white = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
            sendBtn.setBackground(Theme.createSimpleSelectorCircleDrawable(dp(48), blue, Theme.multAlpha(blue, 0.85f)));
            sendBtn.setColorFilter(new PorterDuffColorFilter(white, PorterDuff.Mode.MULTIPLY));
        }
    }

    private void sendComposerPost() {
        if (sendingPost || composerInput == null) {
            return;
        }
        String encoded = EveAnimatedEmojiHelper.encode(composerInput.getText()).trim();
        if (editingBroadcast != null) {
            if (encoded.isEmpty() && TextUtils.isEmpty(editingBroadcast.title)) {
                BulletinFactory.of(this).createErrorBulletin("Message cannot be empty.").show();
                return;
            }
            saveEditedBroadcast(editingBroadcast, editingBroadcast.title, encoded);
            return;
        }
        if (pendingPhotoBytes != null && pendingPhotoBytes.length > 0) {
            dispatchChannelImageBroadcast(encoded, pendingPhotoBytes, pendingPhotoMime);
            return;
        }
        if (encoded.isEmpty()) {
            BulletinFactory.of(this).createErrorBulletin("Type a message, attach a photo, or pick a sticker.").show();
            return;
        }
        dispatchChannelBroadcast(encoded, "", "", 0, "", "", "", "", null, true);
    }

    private void startEditingBroadcast(@NonNull EveExamModels.BroadcastItem b) {
        if (!isChannelAdmin() || composerInput == null) return;
        clearPendingPhoto();
        editingBroadcast = b;
        if (editingPreviewView != null) {
            String preview = !TextUtils.isEmpty(b.message) ? b.message : b.title;
            EveAnimatedEmojiHelper.bindText(editingPreviewView, preview);
        }
        if (editingBar != null) {
            editingBar.setVisibility(View.VISIBLE);
        }
        if (photoAttachBtn != null) photoAttachBtn.setVisibility(View.GONE);
        if (quizBtn != null) quizBtn.setVisibility(View.GONE);
        if (sendBtn != null) sendBtn.setImageResource(R.drawable.msg_select);
        if (composerInput.getEditText() != null) {
            String initial = !TextUtils.isEmpty(b.message) ? b.message : b.title;
            EveAnimatedEmojiHelper.bindText(composerInput.getEditText(), initial);
            composerInput.getEditText().setSelection(composerInput.getEditText().length());
            composerInput.getEditText().requestFocus();
            AndroidUtilities.showKeyboard(composerInput.getEditText());
        }
        updateSendButtonSpringState(true);
        applyListPaddingForComposer();
    }

    private void cancelEditingBroadcast() {
        editingBroadcast = null;
        if (editingBar != null) {
            editingBar.setVisibility(View.GONE);
        }
        if (photoAttachBtn != null) photoAttachBtn.setVisibility(View.VISIBLE);
        if (quizBtn != null) quizBtn.setVisibility(View.VISIBLE);
        if (sendBtn != null) sendBtn.setImageResource(R.drawable.ic_send);
        if (composerInput != null) {
            composerInput.setText("");
            composerInput.hidePopup(true);
        }
        updateSendButtonSpringState(false);
        applyListPaddingForComposer();
    }

    private void saveEditedBroadcast(
            @NonNull EveExamModels.BroadcastItem target,
            @NonNull String title,
            @NonNull String message) {
        if (sendingPost) return;
        sendingPost = true;
        if (sendBtn != null) sendBtn.setAlpha(0.5f);
        EveAdminRepository adminRepo = EveAdminRepository.getInstance();
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                sendingPost = false;
                if (destroyed) return;
                if (sendBtn != null) sendBtn.setAlpha(1f);
                List<EveExamModels.BroadcastItem> updated = new ArrayList<>(broadcasts.size());
                for (EveExamModels.BroadcastItem item : broadcasts) {
                    if (item != null && target.id.equals(item.id)) {
                        updated.add(item.withEditedContent(title, message));
                    } else {
                        updated.add(item);
                    }
                }
                broadcasts = updated;
                cancelEditingBroadcast();
                rebuildFeedEntries();
                updatePinnedBannerState();
                updateList();
                BulletinFactory.of(EveAnnouncementsFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Post updated").show();
                reload();
            }

            @Override
            public void onError(String errMsg, int httpStatus) {
                sendingPost = false;
                if (destroyed) return;
                if (sendBtn != null) sendBtn.setAlpha(1f);
                BulletinFactory.of(EveAnnouncementsFragment.this)
                        .createErrorBulletin(errMsg != null ? errMsg : "Failed to update post.").show();
            }
        };
        adminRepo.runWithAdminToken(cb, token -> {
            adminRepo.editBroadcast(token, target.id, title, message);
            adminRepo.postSuccess(cb, null);
        });
    }

    private void dispatchChannelImageBroadcast(
            @NonNull String caption,
            @NonNull byte[] photoBytes,
            @Nullable String photoMime) {
        if (sendingPost) {
            return;
        }
        sendingPost = true;
        if (sendBtn != null) sendBtn.setAlpha(0.5f);
        EveAdminRepository adminRepo = EveAdminRepository.getInstance();
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                sendingPost = false;
                if (destroyed) return;
                if (sendBtn != null) sendBtn.setAlpha(1f);
                clearPendingPhoto();
                if (composerInput != null) {
                    composerInput.setText("");
                    composerInput.hidePopup(true);
                }
                scrolledInitial = false;
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                sendingPost = false;
                if (destroyed) return;
                if (sendBtn != null) sendBtn.setAlpha(1f);
                BulletinFactory.of(EveAnnouncementsFragment.this)
                        .createErrorBulletin(message != null ? message : "Failed to upload photo announcement.").show();
            }
        };
        adminRepo.runWithAdminToken(cb, token -> {
            adminRepo.sendBroadcastWithImage(token, "", caption, photoBytes, photoMime, false);
            adminRepo.postSuccess(cb, null);
        });
    }

    private void sendStickerPost(@NonNull TLRPC.Document sticker) {
        if (sendingPost || destroyed) {
            return;
        }
        String docId = String.valueOf(sticker.id);
        String accessHash = String.valueOf(sticker.access_hash);
        int dcId = Math.max(0, sticker.dc_id);
        String stEmoji = MessageObject.findAnimatedEmojiEmoticon(sticker, "");
        if (TextUtils.isEmpty(stEmoji) && sticker.attributes != null) {
            for (int i = 0; i < sticker.attributes.size(); i++) {
                TLRPC.DocumentAttribute attr = sticker.attributes.get(i);
                if (attr instanceof TLRPC.TL_documentAttributeSticker && !TextUtils.isEmpty(attr.alt)) {
                    stEmoji = attr.alt.trim();
                    break;
                }
            }
        }
        String setId = "";
        String setAccessHash = "";
        TLRPC.InputStickerSet inputSet = MessageObject.getInputStickerSet(sticker);
        if (inputSet instanceof TLRPC.TL_inputStickerSetID) {
            setId = String.valueOf(inputSet.id);
            setAccessHash = String.valueOf(inputSet.access_hash);
        }
        String mimeType = sticker.mime_type != null ? sticker.mime_type.trim() : "";
        dispatchChannelBroadcast("", docId, accessHash, dcId, stEmoji, setId, setAccessHash, mimeType, sticker, false);
    }

    private void dispatchChannelBroadcast(
            @NonNull String message,
            @NonNull String stickerDocId,
            @NonNull String stickerAccessHash,
            int stickerDcId,
            @NonNull String stickerEmoji,
            @NonNull String stickerSetId,
            @NonNull String stickerSetAccessHash,
            @NonNull String stickerMimeType,
            @Nullable TLRPC.Document stickerDocument,
            boolean clearTextOnSuccess) {
        if (sendingPost) {
            return;
        }
        sendingPost = true;
        if (sendBtn != null) sendBtn.setAlpha(0.5f);
        EveAdminRepository adminRepo = EveAdminRepository.getInstance();
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                sendingPost = false;
                if (destroyed) return;
                if (sendBtn != null) sendBtn.setAlpha(1f);
                if (composerInput != null) {
                    if (clearTextOnSuccess) {
                        composerInput.setText("");
                    }
                    composerInput.hidePopup(true);
                }
                scrolledInitial = false;
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                sendingPost = false;
                if (destroyed) return;
                if (sendBtn != null) sendBtn.setAlpha(1f);
                BulletinFactory.of(EveAnnouncementsFragment.this)
                        .createErrorBulletin(message != null ? message : "Failed to post announcement.").show();
            }
        };
        org.telegram.ui.eve.auth.EveTelegramSessionManager.getInstance().dispatchOfficialChannelBroadcastIfConnected(
                "", message, stickerDocument, stickerEmoji,
                dispatchedToTelegram -> adminRepo.runWithAdminToken(cb, token -> {
                    adminRepo.sendBroadcast(token, "", message, stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji, stickerSetId, stickerSetAccessHash, stickerMimeType, 0L, dispatchedToTelegram);
                    adminRepo.postSuccess(cb, null);
                }));
    }

    private void hydrateCachedChannelData() {
        EveBackendClient.AppConfigResult cfg = repo.getCachedAppConfig();
        EveExamRepository.AnnouncementChannelSummary cachedSum = repo.getCachedAnnouncementChannelSummary();
        if (cfg != null) {
            if (!TextUtils.isEmpty(cfg.announcementChannelName)) {
                channelName = cfg.announcementChannelName;
            }
            if (!TextUtils.isEmpty(cfg.announcementChannelAvatarUrl)) {
                channelAvatarUrl = cfg.announcementChannelAvatarUrl;
            }
            if (!TextUtils.isEmpty(cfg.announcementChannelAvatarEmoji)) {
                channelAvatarEmoji = cfg.announcementChannelAvatarEmoji;
            }
        } else if (cachedSum != null) {
            if (!TextUtils.isEmpty(cachedSum.channelName)) channelName = cachedSum.channelName;
            if (!TextUtils.isEmpty(cachedSum.channelAvatarUrl)) channelAvatarUrl = cachedSum.channelAvatarUrl;
            if (!TextUtils.isEmpty(cachedSum.channelAvatarEmoji)) channelAvatarEmoji = cachedSum.channelAvatarEmoji;
        }
        List<EveExamModels.BroadcastItem> bc = repo.getCachedBroadcasts();
        List<EvePollModel> pl = repo.getCachedActivePolls();
        if (bc != null) broadcasts = bc;
        if (pl != null) polls = pl;
        loading = broadcasts.isEmpty() && polls.isEmpty();
    }

    private void applyChatTheme() {
        if (chatRoot == null && listView == null) {
            return;
        }
        int bgColor = Theme.getColor(Theme.key_windowBackgroundWhite, getResourceProvider());
        if (chatRoot != null) {
            chatRoot.setBackgroundColor(bgColor);
        }
        if (listView != null) {
            listView.setBackgroundColor(bgColor);
        }
        if (avatarHeader != null) {
            avatarHeader.updateColors();
        }
        applyComposerThemeColors();
    }

    @Override
    public void onResume() {
        super.onResume();
        applyChatTheme();
        if (composerInput != null) {
            composerInput.onResume();
        }
        markVisibleAsSeen();
        autoSync.onResume();
    }

    @Override
    public void onPause() {
        if (composerInput != null) {
            composerInput.onPause();
        }
        autoSync.onPause();
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        autoSync.destroy();
        if (activeThanosEffect != null) {
            try {
                activeThanosEffect.kill();
            } catch (Throwable ignored) {
            }
            AndroidUtilities.removeFromParent(activeThanosEffect);
            activeThanosEffect = null;
        }
        if (composerInput != null) {
            composerInput.onDestroy();
            composerInput = null;
        }
        super.onFragmentDestroy();
    }

    private void reload() {
        if (destroyed) return;
        loading = feedEntries.isEmpty();
        errorMessage = "";
        if (loading) {
            updateList();
        }

        final AtomicInteger remaining = new AtomicInteger(3);
        final String[] firstError = new String[] { "" };

        Runnable onBatchStepDone = () -> {
            if (destroyed) return;
            if (remaining.decrementAndGet() > 0) {
                rebuildFeedEntries();
                updateHeader();
                updateList();
                return;
            }
            loading = false;
            autoSync.markSynced();
            errorMessage = (feedEntries.isEmpty() && !firstError[0].isEmpty()) ? firstError[0] : "";
            rebuildFeedEntries();
            updateHeader();
            updatePinnedBannerState();
            markVisibleAsSeen();
            updateList();
            if (!scrolledInitial && listView != null && listView.adapter != null && listView.adapter.getItemCount() > 0) {
                scrolledInitial = true;
                listView.post(() -> {
                    if (!destroyed && listView != null && listView.adapter != null && listView.adapter.getItemCount() > 0) {
                        listView.scrollToPosition(listView.adapter.getItemCount() - 1);
                    }
                });
            }
        };

        repo.fetchAppConfig((cfg, err) -> {
            if (!destroyed && cfg != null) {
                if (!TextUtils.isEmpty(cfg.announcementChannelName)) {
                    channelName = cfg.announcementChannelName;
                }
                channelAvatarUrl = cfg.announcementChannelAvatarUrl != null ? cfg.announcementChannelAvatarUrl : "";
                channelAvatarEmoji = cfg.announcementChannelAvatarEmoji != null ? cfg.announcementChannelAvatarEmoji : "";
            }
            onBatchStepDone.run();
        });

        repo.loadBroadcasts((loaded, err) -> {
            if (!destroyed) {
                if (loaded != null) {
                    broadcasts = loaded;
                } else if (err != null && !err.isEmpty() && firstError[0].isEmpty()) {
                    firstError[0] = err;
                }
            }
            onBatchStepDone.run();
        });

        repo.loadActivePolls((loaded, err) -> {
            if (!destroyed) {
                if (loaded != null) {
                    polls = loaded;
                } else if (err != null && !err.isEmpty() && firstError[0].isEmpty()) {
                    firstError[0] = err;
                }
            }
            onBatchStepDone.run();
        });
    }

    private void updateHeader() {
        if (avatarHeader != null) {
            avatarHeader.update(
                    "eve_announcements_channel",
                    channelName,
                    null,
                    channelAvatarUrl,
                    channelAvatarEmoji,
                    -1);
            if (isChannelAdmin()) {
                avatarHeader.setOnClickListener(v -> presentFragment(new EveAdminBroadcastsFragment()));
            } else {
                avatarHeader.setOnClickListener(null);
            }
        } else if (simpleActionBar != null) {
            simpleActionBar.setTitle(EveAnimatedEmojiHelper.decode(channelName, null));
            simpleActionBar.setSubtitle(null);
        }
    }

    @Nullable
    private EveExamModels.BroadcastItem findPinnedBroadcast() {
        if (broadcasts == null) return null;
        for (EveExamModels.BroadcastItem b : broadcasts) {
            if (b != null && b.isPinned) {
                return b;
            }
        }
        return null;
    }

    private void updatePinnedBannerState() {
        if (pinnedBar == null) return;
        EveExamModels.BroadcastItem pinned = findPinnedBroadcast();
        if (pinned == null) {
            pinnedBroadcastId = null;
            pinnedBar.setVisibility(View.GONE);
            applyListPaddingForComposer();
            return;
        }
        pinnedBroadcastId = pinned.id;
        String snippet = !TextUtils.isEmpty(pinned.message)
                ? pinned.message
                : (!TextUtils.isEmpty(pinned.title)
                    ? pinned.title
                    : (pinned.hasImage() ? "Photo" : (pinned.hasSticker() ? "Sticker" : "Announcement")));
        if (pinnedSnippetView != null) {
            EveAnimatedEmojiHelper.bindText(pinnedSnippetView, snippet);
        }
        if (pinnedUnpinBtn != null) {
            pinnedUnpinBtn.setVisibility(isChannelAdmin() ? View.VISIBLE : View.GONE);
        }
        pinnedBar.setVisibility(View.VISIBLE);
        updatePinnedBannerLayout();
        applyListPaddingForComposer();
    }

    private void scrollToBroadcastById(@Nullable String targetId) {
        if (destroyed || TextUtils.isEmpty(targetId) || listView == null || listView.adapter == null) {
            return;
        }
        for (int i = 0; i < listView.adapter.getItemCount(); i++) {
            UItem item = listView.adapter.getItem(i);
            if (item == null || item.id < BASE_FEED_ID) continue;
            FeedEntry entry = entryByItemId.get(item.id);
            if (entry != null && entry.broadcast != null && targetId.equals(entry.broadcast.id)) {
                listView.smoothScrollToPosition(i);
                return;
            }
        }
    }

    private void rebuildFeedEntries() {
        feedEntries.clear();
        if (broadcasts != null) {
            for (EveExamModels.BroadcastItem b : broadcasts) {
                if (b != null) feedEntries.add(new FeedEntry(b));
            }
        }
        if (polls != null) {
            for (EvePollModel p : polls) {
                if (p != null) feedEntries.add(new FeedEntry(p));
            }
        }
        Collections.sort(feedEntries, new Comparator<FeedEntry>() {
            @Override
            public int compare(FeedEntry a, FeedEntry b) {
                return Long.compare(a.timestampMs, b.timestampMs);
            }
        });
    }

    private void markVisibleAsSeen() {
        long latest = 0L;
        for (FeedEntry entry : feedEntries) {
            if (entry.timestampMs > latest) {
                latest = entry.timestampMs;
            }
        }
        if (latest > 0L || !loading) {
            repo.markAllAnnouncementsSeen(latest);
        }
    }

    private void updateList() {
        if (listView != null && listView.layoutManager != null) {
            boolean stackFromEnd = !feedEntries.isEmpty();
            if (listView.layoutManager.getStackFromEnd() != stackFromEnd) {
                listView.layoutManager.setStackFromEnd(stackFromEnd);
            }
        }
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (loading && feedEntries.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (!errorMessage.isEmpty() && feedEntries.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Channel",
                    errorMessage,
                    "Retry"));
            return;
        }

        if (feedEntries.isEmpty()) {
            items.add(ChannelEmptyCardView.Factory.of(900));
            return;
        }

        entryByItemId.clear();
        String lastDayKey = "";
        int itemIdCounter = BASE_FEED_ID;
        for (int i = 0; i < feedEntries.size(); i++) {
            FeedEntry entry = feedEntries.get(i);
            String dayKey = formatDayDividerLabel(entry.timestampMs);
            if (!dayKey.equals(lastDayKey)) {
                lastDayKey = dayKey;
                items.add(ChannelDatePillCell.Factory.of(500 + i, dayKey));
            }
            int rowId = itemIdCounter++;
            entryByItemId.put(rowId, entry);
            if (entry.broadcast != null) {
                items.add(ChannelPostBubbleView.Factory.of(
                        rowId,
                        new ChannelPostBubbleView.Payload(
                                channelName,
                                entry.broadcast,
                                isChannelAdmin(),
                                this::openBroadcastOptionsMenu,
                                this::toggleBroadcastReaction)));
            } else if (entry.poll != null) {
                int subIdx = entry.poll.id.equals(votingPollId) ? votingOptionIdx : -1;
                items.add(EveTelegramPollCardView.Factory.of(
                        rowId,
                        new EveTelegramPollCardView.Payload(
                                entry.poll,
                                false,
                                subIdx,
                                true,
                                this::handlePollVote,
                                null,
                                (cardView, pollModel) -> openPollOptionsMenu(cardView, cardView, pollModel))));
            }
        }
        items.add(UItem.asSpace(dp(12)));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_RETRY) {
            reload();
        }
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (item == null || item.id < BASE_FEED_ID) {
            return false;
        }
        FeedEntry entry = entryByItemId.get(item.id);
        if (entry == null) {
            return false;
        }
        if (entry.broadcast != null) {
            View scrim = view instanceof ChannelPostBubbleView ? ((ChannelPostBubbleView) view).getScrimTargetView() : view;
            openBroadcastOptionsMenu(scrim, view, entry.broadcast);
            return true;
        }
        if (entry.poll != null) {
            openPollOptionsMenu(view, view, entry.poll);
            return true;
        }
        return false;
    }

    private void openBroadcastOptionsMenu(
            @NonNull View anchorView,
            @NonNull View rowRootView,
            @NonNull EveExamModels.BroadcastItem b) {
        Activity activity = getParentActivity();
        if (activity == null || destroyed) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        ItemOptions options = ItemOptions.makeOptions(this, anchorView)
                .setBlur(true)
                .setRoundRadius(dp(16))
                .setGravity(isChannelAdmin() ? Gravity.RIGHT : Gravity.LEFT);

        options.addView(buildQuickReactionsStrip(activity, rp, b, options));
        options.addGap();

        String copyText = buildCopyablePostText(b);
        if (!TextUtils.isEmpty(copyText)) {
            options.add(R.drawable.msg_copy, "Copy", () -> copyTextToClipboard(copyText));
        }

        if (isChannelAdmin()) {
            if (!b.hasSticker() && !b.hasImage()) {
                options.add(R.drawable.msg_edit, "Edit", () -> startEditingBroadcast(b));
            }
            options.add(
                    b.isPinned ? R.drawable.msg_unpin : R.drawable.msg_pin,
                    b.isPinned ? "Unpin" : "Pin",
                    () -> togglePinBroadcast(b));
            options.add(R.drawable.msg_delete, "Delete", true, () -> confirmDeleteBroadcast(b, rowRootView));
        } else {
            options.add(R.drawable.msg_share, "Share", () -> shareBroadcastPost(b, copyText));
        }
        options.show();
    }

    private View buildQuickReactionsStrip(
            @NonNull Context context,
            @Nullable Theme.ResourcesProvider rp,
            @NonNull EveExamModels.BroadcastItem b,
            @NonNull ItemOptions options) {
        LinearLayout strip = new LinearLayout(context);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        strip.setGravity(Gravity.CENTER_VERTICAL);
        strip.setPadding(dp(8), dp(6), dp(8), dp(6));
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int textColor = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        for (int i = 0; i < QUICK_REACTIONS.length; i++) {
            final String emoji = QUICK_REACTIONS[i];
            boolean selected = emoji.equals(b.myReaction);
            TextView pill = new TextView(context);
            pill.setText(emoji);
            pill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 21f);
            pill.setGravity(Gravity.CENTER);
            if (selected) {
                pill.setBackground(Theme.createCircleDrawable(dp(34), Theme.multAlpha(accent, 0.22f)));
            } else {
                pill.setBackground(Theme.createSelectorDrawable(Theme.multAlpha(textColor, 0.12f), 1));
            }
            pill.setOnClickListener(v -> {
                options.dismiss();
                toggleBroadcastReaction(b, emoji);
            });
            strip.addView(pill, LayoutHelper.createLinear(36, 36, Gravity.CENTER_VERTICAL, i == 0 ? 0 : 2, 0, 0, 0));
        }
        return strip;
    }

    @NonNull
    private static String buildCopyablePostText(@NonNull EveExamModels.BroadcastItem b) {
        String title = EveAnimatedEmojiHelper.stripMarkupToPlainText(b.title).trim();
        String msg = EveAnimatedEmojiHelper.stripMarkupToPlainText(b.message).trim();
        if (!title.isEmpty() && !msg.isEmpty()) {
            return title + "\n" + msg;
        }
        return !msg.isEmpty() ? msg : title;
    }

    private void copyTextToClipboard(@NonNull String text) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        try {
            ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Announcement", text));
                BulletinFactory.of(this).createCopyBulletin("Copied to clipboard", getResourceProvider()).show();
            }
        } catch (Throwable ignored) {
        }
    }

    private void shareBroadcastPost(@NonNull EveExamModels.BroadcastItem b, @NonNull String copyText) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        String shareText = !TextUtils.isEmpty(copyText)
                ? copyText
                : (!TextUtils.isEmpty(b.stickerEmoji) ? b.stickerEmoji : channelName);
        try {
            Intent sendIntent = new Intent(Intent.ACTION_SEND);
            sendIntent.setType("text/plain");
            sendIntent.putExtra(Intent.EXTRA_TEXT, shareText);
            startActivityForResult(Intent.createChooser(sendIntent, "Share Announcement"), 0);
        } catch (Throwable ignored) {
        }
    }

    private void toggleBroadcastReaction(@NonNull EveExamModels.BroadcastItem target, @NonNull String emoji) {
        if (destroyed || TextUtils.isEmpty(target.id) || TextUtils.isEmpty(emoji)) return;
        final List<EveExamModels.BroadcastItem> prevList = new ArrayList<>(broadcasts);
        Map<String, Integer> optimisticMap = new LinkedHashMap<>(target.reactions);
        String prevMine = target.myReaction;
        String nextMine;
        if (emoji.equals(prevMine)) {
            int cur = optimisticMap.containsKey(emoji) ? optimisticMap.get(emoji) : 1;
            if (cur <= 1) optimisticMap.remove(emoji);
            else optimisticMap.put(emoji, cur - 1);
            nextMine = "";
        } else {
            if (!TextUtils.isEmpty(prevMine)) {
                int oldCur = optimisticMap.containsKey(prevMine) ? optimisticMap.get(prevMine) : 1;
                if (oldCur <= 1) optimisticMap.remove(prevMine);
                else optimisticMap.put(prevMine, oldCur - 1);
            }
            int newCur = optimisticMap.containsKey(emoji) ? optimisticMap.get(emoji) : 0;
            optimisticMap.put(emoji, newCur + 1);
            nextMine = emoji;
        }
        applyBroadcastItemReplacement(target.id, target.withReactionUpdate(optimisticMap, nextMine));

        repo.reactToBroadcast(target.id, emoji, (outcome, err) -> {
            if (destroyed) return;
            if (outcome != null) {
                for (EveExamModels.BroadcastItem item : broadcasts) {
                    if (item != null && target.id.equals(item.id)) {
                        applyBroadcastItemReplacement(target.id, item.withReactionUpdate(outcome.reactions, outcome.myReaction));
                        break;
                    }
                }
            } else {
                broadcasts = prevList;
                rebuildFeedEntries();
                updateList();
                if (!TextUtils.isEmpty(err)) {
                    BulletinFactory.of(this).createErrorBulletin(err).show();
                }
            }
        });
    }

    private void togglePinBroadcast(@NonNull EveExamModels.BroadcastItem target) {
        if (!isChannelAdmin() || destroyed) return;
        final boolean nextPinned = !target.isPinned;
        EveAdminRepository adminRepo = EveAdminRepository.getInstance();
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                List<EveExamModels.BroadcastItem> updated = new ArrayList<>(broadcasts.size());
                for (EveExamModels.BroadcastItem item : broadcasts) {
                    if (item == null) continue;
                    if (target.id.equals(item.id)) {
                        updated.add(item.withPinned(nextPinned));
                    } else if (nextPinned && item.isPinned) {
                        updated.add(item.withPinned(false));
                    } else {
                        updated.add(item);
                    }
                }
                broadcasts = updated;
                rebuildFeedEntries();
                updatePinnedBannerState();
                updateList();
                BulletinFactory.of(EveAnnouncementsFragment.this).createSimpleBulletin(
                        R.raw.contact_check, nextPinned ? "Message pinned" : "Message unpinned").show();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAnnouncementsFragment.this)
                        .createErrorBulletin(message != null ? message : "Pin update failed.").show();
            }
        };
        adminRepo.runWithAdminToken(cb, token -> {
            adminRepo.pinBroadcast(token, target.id, nextPinned);
            adminRepo.postSuccess(cb, null);
        });
    }

    private void applyBroadcastItemReplacement(@NonNull String id, @NonNull EveExamModels.BroadcastItem replacement) {
        List<EveExamModels.BroadcastItem> next = new ArrayList<>(broadcasts.size());
        for (EveExamModels.BroadcastItem item : broadcasts) {
            if (item != null && id.equals(item.id)) {
                next.add(replacement);
            } else {
                next.add(item);
            }
        }
        broadcasts = next;
        rebuildFeedEntries();
        updatePinnedBannerState();
        updateList();
    }

    private void openPollOptionsMenu(
            @NonNull View anchorView,
            @NonNull View rowRootView,
            @NonNull EvePollModel poll) {
        Activity activity = getParentActivity();
        if (activity == null || destroyed) return;
        ItemOptions options = ItemOptions.makeOptions(this, anchorView)
                .setBlur(true)
                .setRoundRadius(dp(16));
        if (canManageQuizzes()) {
            options.add(
                    R.drawable.msg_archive,
                    poll.active ? "Close Quiz" : "Reopen Quiz",
                    () -> toggleChannelPoll(poll));
            options.add(
                    R.drawable.msg_delete,
                    "Delete Quiz",
                    true,
                    () -> confirmDeleteChannelPoll(poll, rowRootView));
        } else {
            options.add(R.drawable.msg_share, "Share", () -> {
                try {
                    Intent sendIntent = new Intent(Intent.ACTION_SEND);
                    sendIntent.setType("text/plain");
                    sendIntent.putExtra(Intent.EXTRA_TEXT, EveAnimatedEmojiHelper.stripMarkupToPlainText(poll.question));
                    startActivityForResult(Intent.createChooser(sendIntent, "Share Quiz"), 0);
                } catch (Throwable ignored) {
                }
            });
        }
        options.show();
    }

    private void runThanosDeleteAnimation(@Nullable View targetRowView, @NonNull Runnable onFinished) {
        Context ctx = getParentActivity();
        if (destroyed || ctx == null || chatRoot == null || targetRowView == null
                || !targetRowView.isAttachedToWindow() || !ThanosEffect.supports()) {
            onFinished.run();
            return;
        }
        try {
            if (activeThanosEffect != null) {
                try {
                    activeThanosEffect.kill();
                } catch (Throwable ignored) {
                }
                AndroidUtilities.removeFromParent(activeThanosEffect);
                activeThanosEffect = null;
            }
            final ThanosEffect[] holder = new ThanosEffect[1];
            final boolean[] completed = new boolean[] { false };
            Runnable completeOnce = () -> {
                if (completed[0]) return;
                completed[0] = true;
                if (holder[0] != null) {
                    if (activeThanosEffect == holder[0]) {
                        activeThanosEffect = null;
                    }
                    AndroidUtilities.removeFromParent(holder[0]);
                    holder[0] = null;
                }
                if (!destroyed) {
                    onFinished.run();
                }
            };
            ThanosEffect effect = new ThanosEffect(ctx, completeOnce);
            holder[0] = activeThanosEffect = effect;
            int listIdx = listView != null ? chatRoot.indexOfChild(listView) : -1;
            if (listIdx >= 0) {
                chatRoot.addView(effect, listIdx + 1, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            } else {
                chatRoot.addView(effect, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            }
            effect.animate(targetRowView, completeOnce);
        } catch (Throwable ignored) {
            onFinished.run();
        }
    }

    private void confirmDeleteBroadcast(EveExamModels.BroadcastItem b, @Nullable View targetRowView) {
        Activity activity = getParentActivity();
        if (activity == null || b == null) return;
        AlertDialog dialog = new AlertDialog.Builder(activity, getResourceProvider())
                .setTitle("Delete Announcement Post")
                .setMessage("Remove this post from EVE Announcements?")
                .setPositiveButton(LocaleController.getString(R.string.Delete), (d, w) -> {
                    runThanosDeleteAnimation(targetRowView, () -> {
                        List<EveExamModels.BroadcastItem> remaining = new ArrayList<>(broadcasts.size());
                        for (EveExamModels.BroadcastItem item : broadcasts) {
                            if (item != null && !b.id.equals(item.id)) {
                                remaining.add(item);
                            }
                        }
                        broadcasts = remaining;
                        rebuildFeedEntries();
                        updatePinnedBannerState();
                        updateList();

                        EveAdminRepository adminRepo = EveAdminRepository.getInstance();
                        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                            @Override
                            public void onSuccess(Void data) {
                                if (destroyed) return;
                                BulletinFactory.of(EveAnnouncementsFragment.this)
                                        .createSimpleBulletin(R.raw.ic_delete, "Post deleted").show();
                                reload();
                            }

                            @Override
                            public void onError(String message, int httpStatus) {
                                if (destroyed) return;
                                BulletinFactory.of(EveAnnouncementsFragment.this)
                                        .createErrorBulletin(message != null ? message : "Delete failed.").show();
                                reload();
                            }
                        };
                        adminRepo.runWithAdminToken(cb, token -> {
                            adminRepo.deleteBroadcast(token, b.id);
                            adminRepo.postSuccess(cb, null);
                        });
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        showDialog(dialog);
        dialog.makeRed(AlertDialog.BUTTON_POSITIVE);
    }

    private void toggleChannelPoll(EvePollModel poll) {
        if (poll == null) return;
        EveAdminRepository adminRepo = EveAdminRepository.getInstance();
        boolean targetActive = !poll.active;
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                BulletinFactory.of(EveAnnouncementsFragment.this).createSimpleBulletin(
                        R.raw.contact_check, targetActive ? "Quiz reopened" : "Quiz closed").show();
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAnnouncementsFragment.this)
                        .createErrorBulletin(message != null ? message : "Status update failed.").show();
            }
        };
        adminRepo.runWithAdminToken(cb, token -> {
            adminRepo.setPollActive(token, poll.id, targetActive);
            adminRepo.postSuccess(cb, null);
        });
    }

    private void confirmDeleteChannelPoll(EvePollModel poll, @Nullable View targetRowView) {
        Activity activity = getParentActivity();
        if (activity == null || poll == null) return;
        AlertDialog dialog = new AlertDialog.Builder(activity, getResourceProvider())
                .setTitle("Delete Quiz")
                .setMessage("Delete \"" + EveAnimatedEmojiHelper.stripMarkupToPlainText(poll.question) + "\" and all recorded votes?")
                .setPositiveButton(LocaleController.getString(R.string.Delete), (d, w) -> {
                    runThanosDeleteAnimation(targetRowView, () -> {
                        List<EvePollModel> remaining = new ArrayList<>(polls.size());
                        for (EvePollModel p : polls) {
                            if (p != null && !poll.id.equals(p.id)) {
                                remaining.add(p);
                            }
                        }
                        polls = remaining;
                        rebuildFeedEntries();
                        updateList();

                        EveAdminRepository adminRepo = EveAdminRepository.getInstance();
                        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                            @Override
                            public void onSuccess(Void data) {
                                if (destroyed) return;
                                BulletinFactory.of(EveAnnouncementsFragment.this)
                                        .createSimpleBulletin(R.raw.ic_delete, "Quiz deleted").show();
                                reload();
                            }

                            @Override
                            public void onError(String message, int httpStatus) {
                                if (destroyed) return;
                                BulletinFactory.of(EveAnnouncementsFragment.this)
                                        .createErrorBulletin(message != null ? message : "Delete failed.").show();
                                reload();
                            }
                        };
                        adminRepo.runWithAdminToken(cb, token -> {
                            adminRepo.deletePoll(token, poll.id);
                            adminRepo.postSuccess(cb, null);
                        });
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        showDialog(dialog);
        dialog.makeRed(AlertDialog.BUTTON_POSITIVE);
    }

    private void handlePollVote(EvePollModel poll, int optionIndex) {
        if (poll == null || !TextUtils.isEmpty(votingPollId)) {
            return;
        }
        final List<EvePollModel> previousPolls = new ArrayList<>(polls);
        votingPollId = poll.id;
        votingOptionIdx = optionIndex;

        List<EvePollModel> optimistic = new ArrayList<>(polls.size());
        for (EvePollModel p : polls) {
            if (p != null && poll.id.equals(p.id)) {
                optimistic.add(p.withRecordedVote(optionIndex));
            } else {
                optimistic.add(p);
            }
        }
        polls = optimistic;
        rebuildFeedEntries();
        updateList();

        repo.submitQuizVote(poll.id, optionIndex, (outcome, err) -> {
            if (destroyed) return;
            votingPollId = "";
            votingOptionIdx = -1;
            if (outcome != null) {
                List<EvePollModel> revealed = new ArrayList<>(polls.size());
                for (EvePollModel p : polls) {
                    if (p != null && poll.id.equals(p.id)) {
                        revealed.add(p.withRecordedVote(
                                optionIndex,
                                outcome.correctOptionIndex,
                                outcome.isCorrect,
                                outcome.explanation));
                    } else {
                        revealed.add(p);
                    }
                }
                polls = revealed;
                rebuildFeedEntries();
                String notice = outcome.isCorrect != null
                        ? (outcome.isCorrect ? "Correct answer!" : "Answer recorded")
                        : "Answer recorded!";
                BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, notice).show();
                updateList();
            } else {
                polls = previousPolls;
                rebuildFeedEntries();
                updateList();
                BulletinFactory.of(this).createErrorBulletin(
                        !TextUtils.isEmpty(err) ? err : "Could not record answer.").show();
            }
        });
    }

    private static String formatDayDividerLabel(long timestampMs) {
        if (timestampMs <= 0L) return "Pinned";
        Calendar msgCal = Calendar.getInstance();
        msgCal.setTimeInMillis(timestampMs);
        Calendar nowCal = Calendar.getInstance();
        if (msgCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR)
                && msgCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)) {
            return "Today";
        }
        nowCal.add(Calendar.DAY_OF_YEAR, -1);
        if (msgCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR)
                && msgCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)) {
            return "Yesterday";
        }
        return new SimpleDateFormat("d MMMM yyyy", Locale.getDefault()).format(new Date(timestampMs));
    }

    private static final class ChannelDatePillCell extends FrameLayout implements Theme.Colorable {
        private final Theme.ResourcesProvider rp;
        private final TextView pillView;

        ChannelDatePillCell(Context context, Theme.ResourcesProvider rp) {
            super(context);
            this.rp = rp;
            setTag(RecyclerListView.TAG_NOT_SECTION);
            setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            setPadding(dp(16), dp(10), dp(16), dp(6));

            pillView = new TextView(context);
            pillView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            pillView.setTypeface(AndroidUtilities.bold());
            pillView.setGravity(Gravity.CENTER);
            pillView.setPadding(dp(14), dp(4), dp(14), dp(4));
            addView(pillView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
            updateColors();
        }

        void bind(String label) {
            pillView.setText(label);
            updateColors();
        }

        @Override
        public void updateColors() {
            pillView.setTextColor(EveExamChannelUi.resolveServiceTextColor(rp));
            pillView.setBackground(Theme.createRoundRectDrawable(
                    dp(14), EveExamChannelUi.resolveServicePillColor(rp)));
        }

        @Override
        public void addColorKeys(HashSet<Integer> colors) {
            colors.add(Theme.key_chat_serviceBackground);
            colors.add(Theme.key_chat_serviceText);
        }

        static class Factory extends UItem.UItemFactory<ChannelDatePillCell> {
            static {
                setup(new Factory());
            }

            static UItem of(int id, String label) {
                UItem item = UItem.ofFactory(Factory.class);
                item.id = id;
                item.text = label;
                item.selectable = false;
                return item;
            }

            @Override
            public ChannelDatePillCell createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new ChannelDatePillCell(context, resourcesProvider);
            }

            @Override
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
                ((ChannelDatePillCell) view).bind(item.text != null ? item.text.toString() : "");
            }

            @Override
            public boolean isClickable() {
                return false;
            }
        }
    }

    private static final class ChannelPostBubbleView extends FrameLayout implements Theme.Colorable {
        interface PostTapListener {
            void onTap(@NonNull View anchorView, @NonNull View rowRootView, @NonNull EveExamModels.BroadcastItem broadcast);
        }

        interface ReactionTapListener {
            void onReact(@NonNull EveExamModels.BroadcastItem broadcast, @NonNull String emoji);
        }

        static final class Payload {
            final String channelName;
            final EveExamModels.BroadcastItem broadcast;
            final boolean isOutgoing;
            @Nullable final PostTapListener tapListener;
            @Nullable final ReactionTapListener reactionTapListener;

            Payload(
                    String channelName,
                    EveExamModels.BroadcastItem broadcast,
                    boolean isOutgoing,
                    @Nullable PostTapListener tapListener,
                    @Nullable ReactionTapListener reactionTapListener) {
                this.channelName = channelName != null ? channelName : "Announcements";
                this.broadcast = broadcast;
                this.isOutgoing = isOutgoing;
                this.tapListener = tapListener;
                this.reactionTapListener = reactionTapListener;
            }

            @Override
            public boolean equals(Object o) {
                if (this == o) return true;
                if (!(o instanceof Payload)) return false;
                Payload other = (Payload) o;
                return isOutgoing == other.isOutgoing
                        && TextUtils.equals(channelName, other.channelName)
                        && TextUtils.equals(broadcast.id, other.broadcast.id)
                        && TextUtils.equals(broadcast.title, other.broadcast.title)
                        && TextUtils.equals(broadcast.message, other.broadcast.message)
                        && TextUtils.equals(broadcast.imageUrl, other.broadcast.imageUrl)
                        && TextUtils.equals(broadcast.stickerDocId, other.broadcast.stickerDocId)
                        && broadcast.sentAtMs == other.broadcast.sentAtMs
                        && broadcast.isPinned == other.broadcast.isPinned
                        && TextUtils.equals(broadcast.myReaction, other.broadcast.myReaction)
                        && broadcast.reactions.equals(other.broadcast.reactions);
            }

            @Override
            public int hashCode() {
                return (channelName + "|" + broadcast.id + "|" + isOutgoing).hashCode();
            }
        }

        private final Theme.ResourcesProvider rp;
        private final LinearLayout postColumn;
        private final LinearLayout bubble;
        private final MessageDrawable outBubbleDrawable;
        private final MessageDrawable inBubbleDrawable;
        private final FrameLayout floatingStickerBox;
        private final BackupImageView floatingStickerView;
        private final TextView floatingStickerFallbackView;
        private final TextView floatingTimePill;
        private final FrameLayout floatingEmojiBox;
        private final AnimatedEmojiSpan.TextViewEmojis bigEmojiView;
        private final TextView bigEmojiTimePill;
        private final BackupImageView stickerView;
        private final TextView stickerFallbackEmojiView;
        private final BackupImageView photoView;
        private final TextView authorView;
        private final TextView titleView;
        private final TextView bodyView;
        private final TextView timeView;
        private final LinearLayout reactionsRow;
        private String boundStickerId = "";
        private boolean isOutgoing = false;
        private EveExamModels.BroadcastItem currentBroadcast;
        @Nullable
        private PostTapListener currentTapListener;
        @Nullable
        private ReactionTapListener currentReactionTapListener;

        ChannelPostBubbleView(Context context, Theme.ResourcesProvider rp) {
            super(context);
            this.rp = rp;
            setTag(RecyclerListView.TAG_NOT_SECTION);
            setClipChildren(false);
            setClipToPadding(false);
            setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            setPadding(dp(8), dp(4), dp(8), dp(4));

            outBubbleDrawable = new MessageDrawable(MessageDrawable.TYPE_TEXT, true, false, rp);
            inBubbleDrawable = new MessageDrawable(MessageDrawable.TYPE_TEXT, false, false, rp);

            postColumn = new LinearLayout(context);
            postColumn.setOrientation(LinearLayout.VERTICAL);
            postColumn.setClipChildren(false);
            postColumn.setClipToPadding(false);
            addView(postColumn, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.START));

            bubble = new LinearLayout(context) {
                @Override
                protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                    int avail = MeasureSpec.getSize(widthMeasureSpec);
                    int mode = MeasureSpec.getMode(widthMeasureSpec);
                    if (avail > 0 && mode != MeasureSpec.UNSPECIFIED) {
                        int maxBubbleW = Math.max(dp(180), Math.round(avail * 0.86f));
                        widthMeasureSpec = MeasureSpec.makeMeasureSpec(maxBubbleW, MeasureSpec.AT_MOST);
                    }
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec);
                }

                @Override
                protected void dispatchDraw(Canvas canvas) {
                    int bw = getWidth();
                    int bh = getHeight();
                    if (bw > 0 && bh > 0) {
                        MessageDrawable drawable = isOutgoing ? outBubbleDrawable : inBubbleDrawable;
                        drawable.setBounds(0, 0, bw, bh);
                        drawable.setTop(0, bw, bh, false, false);
                        drawable.draw(canvas);
                    }
                    super.dispatchDraw(canvas);
                }
            };
            bubble.setWillNotDraw(false);
            bubble.setOrientation(LinearLayout.VERTICAL);
            bubble.setPadding(dp(19), dp(10), dp(14), dp(10));
            bubble.setOnClickListener(v -> {
                if (currentBroadcast != null && currentTapListener != null) {
                    currentTapListener.onTap(bubble, ChannelPostBubbleView.this, currentBroadcast);
                }
            });
            postColumn.addView(bubble, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.START));

            floatingStickerBox = new FrameLayout(context);
            floatingStickerBox.setVisibility(GONE);
            floatingStickerBox.setOnClickListener(v -> {
                if (currentBroadcast != null && currentTapListener != null) {
                    currentTapListener.onTap(floatingStickerBox, ChannelPostBubbleView.this, currentBroadcast);
                }
            });
            postColumn.addView(floatingStickerBox, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.START, 4, 2, 4, 2));

            floatingStickerView = new BackupImageView(context);
            floatingStickerView.setAspectFit(true);
            floatingStickerBox.addView(floatingStickerView, LayoutHelper.createFrame(FIXED_STICKER_SIZE_DP, FIXED_STICKER_SIZE_DP, Gravity.CENTER));

            floatingStickerFallbackView = new TextView(context);
            floatingStickerFallbackView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 64);
            floatingStickerFallbackView.setGravity(Gravity.CENTER);
            floatingStickerFallbackView.setVisibility(GONE);
            floatingStickerBox.addView(floatingStickerFallbackView, LayoutHelper.createFrame(120, 120, Gravity.CENTER));

            floatingTimePill = new TextView(context);
            floatingTimePill.setVisibility(GONE);
            floatingStickerBox.addView(floatingTimePill, LayoutHelper.createFrame(0, 0));

            floatingEmojiBox = new FrameLayout(context);
            floatingEmojiBox.setVisibility(GONE);
            floatingEmojiBox.setOnClickListener(v -> {
                if (currentBroadcast != null && currentTapListener != null) {
                    currentTapListener.onTap(floatingEmojiBox, ChannelPostBubbleView.this, currentBroadcast);
                }
            });
            postColumn.addView(floatingEmojiBox, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.START, 4, 2, 4, 2));

            bigEmojiView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            bigEmojiView.setCacheType(AnimatedEmojiDrawable.CACHE_TYPE_MESSAGES_LARGE);
            bigEmojiView.setPadding(dp(2), dp(2), dp(2), dp(2));
            floatingEmojiBox.addView(bigEmojiView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));

            bigEmojiTimePill = new TextView(context);
            bigEmojiTimePill.setVisibility(GONE);
            floatingEmojiBox.addView(bigEmojiTimePill, LayoutHelper.createFrame(0, 0));

            stickerView = new BackupImageView(context);
            stickerView.setAspectFit(true);
            stickerView.setVisibility(GONE);
            bubble.addView(stickerView, LayoutHelper.createLinear(FIXED_STICKER_SIZE_DP, FIXED_STICKER_SIZE_DP, Gravity.START, 0, 2, 0, 8));

            stickerFallbackEmojiView = new TextView(context);
            stickerFallbackEmojiView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 48);
            stickerFallbackEmojiView.setVisibility(GONE);
            bubble.addView(stickerFallbackEmojiView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.START, 0, 2, 0, 8));

            photoView = new BackupImageView(context);
            photoView.setRoundRadius(dp(12));
            photoView.setAspectFit(true);
            photoView.setVisibility(GONE);
            bubble.addView(photoView, LayoutHelper.createLinear(248, 176, Gravity.START, 0, 4, 0, 8));

            authorView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            authorView.setVisibility(GONE);
            bubble.addView(authorView, LayoutHelper.createLinear(0, 0));

            titleView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setLineSpacing(dp(2), 1f);
            bubble.addView(titleView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

            bodyView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            bodyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            bodyView.setLineSpacing(dp(2.5f), 1f);
            bodyView.setAutoLinkMask(Linkify.WEB_URLS);
            bubble.addView(bodyView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            timeView = new TextView(context);
            timeView.setVisibility(GONE);
            bubble.addView(timeView, LayoutHelper.createLinear(0, 0));

            reactionsRow = new LinearLayout(context);
            reactionsRow.setOrientation(LinearLayout.HORIZONTAL);
            reactionsRow.setGravity(Gravity.CENTER_VERTICAL);
            reactionsRow.setVisibility(GONE);
            postColumn.addView(reactionsRow, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.START, 6, 4, 6, 0));

            updateColors();
        }

        @NonNull
        View getScrimTargetView() {
            if (floatingStickerBox.getVisibility() == VISIBLE) return floatingStickerBox;
            if (floatingEmojiBox.getVisibility() == VISIBLE) return floatingEmojiBox;
            return bubble;
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (floatingStickerView.getVisibility() == VISIBLE) {
                floatingStickerView.invalidate();
            }
            if (stickerView.getVisibility() == VISIBLE) {
                stickerView.invalidate();
            }
            if (floatingEmojiBox.getVisibility() == VISIBLE) {
                bigEmojiView.invalidate();
            }
        }

        void bind(Payload payload) {
            EveExamModels.BroadcastItem b = payload.broadcast;
            this.currentBroadcast = b;
            this.isOutgoing = payload.isOutgoing;
            this.currentTapListener = payload.tapListener;
            this.currentReactionTapListener = payload.reactionTapListener;

            int alignGravity = isOutgoing ? Gravity.END : Gravity.START;
            setHorizontalGravity(postColumn, alignGravity);
            setHorizontalGravity(bubble, alignGravity);
            setHorizontalGravity(floatingStickerBox, alignGravity);
            setHorizontalGravity(floatingEmojiBox, alignGravity);
            setHorizontalGravity(reactionsRow, alignGravity);
            if (isOutgoing) {
                bubble.setPadding(dp(14), dp(10), dp(19), dp(10));
            } else {
                bubble.setPadding(dp(19), dp(10), dp(14), dp(10));
            }

            authorView.setVisibility(GONE);
            timeView.setVisibility(GONE);
            floatingTimePill.setVisibility(GONE);
            bigEmojiTimePill.setVisibility(GONE);

            boolean stickerOnly = b != null && b.hasSticker()
                    && !b.hasImage()
                    && TextUtils.isEmpty(b.title)
                    && TextUtils.isEmpty(b.message);
            int bigEmojiCount = (!stickerOnly && b != null && !b.hasSticker() && !b.hasImage() && TextUtils.isEmpty(b.title))
                    ? EveAnimatedEmojiHelper.countStandaloneEmojis(b.message)
                    : 0;

            if (stickerOnly) {
                bubble.setVisibility(GONE);
                photoView.setVisibility(GONE);
                floatingEmojiBox.setVisibility(GONE);
                floatingStickerBox.setVisibility(VISIBLE);
                bindStickerTarget(b, floatingStickerView, floatingStickerFallbackView, "160_160");
                bindReactionsRow(b);
                updateColors();
                return;
            }

            if (bigEmojiCount >= 1 && bigEmojiCount <= 3) {
                bubble.setVisibility(GONE);
                photoView.setVisibility(GONE);
                floatingStickerBox.setVisibility(GONE);
                floatingEmojiBox.setVisibility(VISIBLE);
                bigEmojiView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, resolveFloatingEmojiDipSize(bigEmojiCount));
                EveAnimatedEmojiHelper.bindText(bigEmojiView, b.message.trim());
                bindReactionsRow(b);
                updateColors();
                return;
            }

            floatingStickerBox.setVisibility(GONE);
            floatingEmojiBox.setVisibility(GONE);
            bubble.setVisibility(VISIBLE);
            bindStickerTarget(b, stickerView, stickerFallbackEmojiView, "160_160");
            if (b != null && b.hasImage()) {
                photoView.setVisibility(VISIBLE);
                String mediaUrl = EveBackendClient.resolveMediaUrl(b.imageUrl);
                photoView.setImage(mediaUrl, null, null);
            } else {
                photoView.setVisibility(GONE);
                photoView.setImageBitmap(null);
            }
            if (b != null && !TextUtils.isEmpty(b.title)) {
                titleView.setVisibility(VISIBLE);
                EveAnimatedEmojiHelper.bindText(titleView, b.title);
            } else {
                titleView.setVisibility(GONE);
            }
            if (b != null && !TextUtils.isEmpty(b.message)) {
                bodyView.setVisibility(VISIBLE);
                EveAnimatedEmojiHelper.bindText(bodyView, b.message);
            } else {
                bodyView.setVisibility(GONE);
                bodyView.setText("");
            }
            bindReactionsRow(b);
            updateColors();
        }

        private static void setHorizontalGravity(@NonNull View view, int gravity) {
            ViewGroup.LayoutParams rawLp = view.getLayoutParams();
            if (rawLp instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) rawLp;
                if (lp.gravity != gravity) {
                    lp.gravity = gravity;
                    view.setLayoutParams(lp);
                }
            } else if (rawLp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) rawLp;
                if (lp.gravity != gravity) {
                    lp.gravity = gravity;
                    view.setLayoutParams(lp);
                }
            }
        }

        private void bindReactionsRow(@Nullable EveExamModels.BroadcastItem b) {
            reactionsRow.removeAllViews();
            if (b == null || b.reactions == null || b.reactions.isEmpty()) {
                reactionsRow.setVisibility(GONE);
                return;
            }
            reactionsRow.setVisibility(VISIBLE);
            Context ctx = getContext();
            int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
            int neutralBg = EveExamChannelUi.isDarkThemeSafe() ? 0x26FFFFFF : 0x14000000;
            int neutralFg = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            int idx = 0;
            for (Map.Entry<String, Integer> entry : b.reactions.entrySet()) {
                final String emoji = entry.getKey();
                int count = entry.getValue() != null ? entry.getValue() : 0;
                if (TextUtils.isEmpty(emoji) || count <= 0) continue;
                boolean mine = emoji.equals(b.myReaction);
                TextView chip = new TextView(ctx);
                chip.setText(emoji + " " + count);
                chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                chip.setTypeface(AndroidUtilities.bold());
                chip.setPadding(dp(9), dp(4), dp(9), dp(4));
                chip.setTextColor(mine ? accent : neutralFg);
                chip.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                        dp(13),
                        mine ? Theme.multAlpha(accent, 0.18f) : neutralBg,
                        Theme.multAlpha(accent, 0.25f)));
                chip.setOnClickListener(v -> {
                    if (currentReactionTapListener != null) {
                        currentReactionTapListener.onReact(b, emoji);
                    }
                });
                reactionsRow.addView(chip, LayoutHelper.createLinear(
                        LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, idx == 0 ? 0 : 6, 0, 0, 0));
                idx++;
            }
            if (idx == 0) {
                reactionsRow.setVisibility(GONE);
            }
        }

        private void bindStickerTarget(
                @Nullable EveExamModels.BroadcastItem b,
                @NonNull BackupImageView targetImageView,
                @NonNull TextView targetFallbackView,
                @NonNull String filter) {
            if (b == null || !b.hasSticker()) {
                boundStickerId = "";
                targetImageView.setVisibility(GONE);
                targetFallbackView.setVisibility(GONE);
                return;
            }
            boundStickerId = b.stickerDocId;
            final String targetId = b.stickerDocId;
            long docId = 0L;
            long accessHash = 0L;
            try {
                docId = Long.parseLong(b.stickerDocId);
            } catch (Throwable ignored) {
            }
            try {
                if (!TextUtils.isEmpty(b.stickerAccessHash)) {
                    accessHash = Long.parseLong(b.stickerAccessHash);
                }
            } catch (Throwable ignored) {
            }
            final String fallbackGlyph = !TextUtils.isEmpty(b.stickerEmoji) ? b.stickerEmoji : "\u2728";

            if (!EveAnimatedEmojiHelper.isMtprotoAvailable() || docId == 0L) {
                targetImageView.setVisibility(GONE);
                targetFallbackView.setText(fallbackGlyph);
                targetFallbackView.setVisibility(VISIBLE);
                return;
            }

            final int activeAccount = EveAnimatedEmojiHelper.resolveActiveMtprotoAccount();
            targetImageView.getImageReceiver().setCurrentAccount(activeAccount);
            targetImageView.getImageReceiver().setAllowStartAnimation(true);
            targetImageView.getImageReceiver().setAllowStartLottieAnimation(true);
            targetImageView.getImageReceiver().setAutoRepeat(1);
            targetImageView.getImageReceiver().setAllowLoadingOnAttachedOnly(false);
            targetImageView.getImageReceiver().setDelegate(new ImageReceiver.ImageReceiverDelegate() {
                @Override
                public void didSetImage(ImageReceiver imageReceiver1, boolean set, boolean thumb, boolean memCache) {
                    if (!targetId.equals(boundStickerId)) {
                        return;
                    }
                    boolean hasVisual = set && (imageReceiver1.hasBitmapImage()
                            || imageReceiver1.getLottieAnimation() != null
                            || imageReceiver1.getAnimation() != null);
                    if (hasVisual) {
                        targetFallbackView.setVisibility(GONE);
                        targetImageView.setVisibility(VISIBLE);
                        targetImageView.invalidate();
                    } else if (!set && !thumb) {
                        targetImageView.setVisibility(GONE);
                        targetFallbackView.setText(fallbackGlyph);
                        targetFallbackView.setVisibility(VISIBLE);
                    }
                }

                @Override
                public void onAnimationReady(ImageReceiver imageReceiver1) {
                    if (!targetId.equals(boundStickerId)) {
                        return;
                    }
                    targetFallbackView.setVisibility(GONE);
                    targetImageView.setVisibility(VISIBLE);
                    targetImageView.invalidate();
                }
            });

            TLRPC.Document resolvedDoc = findInstalledStickerDocument(activeAccount, docId);
            if (resolvedDoc != null) {
                targetFallbackView.setVisibility(GONE);
                targetImageView.setVisibility(VISIBLE);
                applyStickerDocumentToView(targetImageView, resolvedDoc, filter);
                return;
            }

            // Show crisp emoji fallback while async Telegram fetch runs so sticker post is never blank.
            targetFallbackView.setText(fallbackGlyph);
            targetFallbackView.setVisibility(VISIBLE);
            targetImageView.setVisibility(VISIBLE);

            if (accessHash != 0L && b.stickerDcId > 0) {
                TLRPC.TL_document synthetic = new TLRPC.TL_document();
                synthetic.id = docId;
                synthetic.access_hash = accessHash;
                synthetic.dc_id = b.stickerDcId;
                synthetic.mime_type = !TextUtils.isEmpty(b.stickerMimeType) ? b.stickerMimeType : "application/x-tgsticker";
                synthetic.attributes.add(new TLRPC.TL_documentAttributeSticker());
                applyStickerDocumentToView(targetImageView, synthetic, filter);
            }

            if (!TextUtils.isEmpty(b.stickerSetId)) {
                try {
                    long setId = Long.parseLong(b.stickerSetId.trim());
                    long setHash = !TextUtils.isEmpty(b.stickerSetAccessHash) ? Long.parseLong(b.stickerSetAccessHash.trim()) : 0L;
                    if (setId != 0L) {
                        TLRPC.TL_inputStickerSetID inputSet = new TLRPC.TL_inputStickerSetID();
                        inputSet.id = setId;
                        inputSet.access_hash = setHash;
                        final long targetDocId = docId;
                        MediaDataController.getInstance(activeAccount).getStickerSet(inputSet, null, false, set -> {
                            if (set == null || set.documents == null) {
                                return;
                            }
                            for (int i = 0; i < set.documents.size(); i++) {
                                TLRPC.Document d = set.documents.get(i);
                                if (d != null && d.id == targetDocId) {
                                    AndroidUtilities.runOnUIThread(() -> {
                                        if (targetId.equals(boundStickerId)) {
                                            targetFallbackView.setVisibility(GONE);
                                            targetImageView.setVisibility(VISIBLE);
                                            applyStickerDocumentToView(targetImageView, d, filter);
                                        }
                                    });
                                    break;
                                }
                            }
                        });
                    }
                } catch (Throwable ignored) {
                }
            }

            try {
                AnimatedEmojiDrawable.getDocumentFetcher(activeAccount).fetchDocument(docId, fetched -> {
                    if (fetched != null && targetId.equals(boundStickerId)) {
                        AndroidUtilities.runOnUIThread(() -> {
                            if (targetId.equals(boundStickerId)) {
                                targetFallbackView.setVisibility(GONE);
                                targetImageView.setVisibility(VISIBLE);
                                applyStickerDocumentToView(targetImageView, fetched, filter);
                            }
                        });
                    }
                });
            } catch (Throwable ignored) {
            }
        }

        private static void applyStickerDocumentToView(
                @NonNull BackupImageView targetImageView,
                @NonNull TLRPC.Document doc,
                @NonNull String filter) {
            try {
                targetImageView.setImage(
                        ImageLocation.getForDocument(doc),
                        filter,
                        DocumentObject.getSvgThumb(doc, Theme.key_windowBackgroundGray, 0.25f),
                        doc);
                targetImageView.invalidate();
            } catch (Throwable ignored) {
            }
        }

        @Nullable
        private static TLRPC.Document findInstalledStickerDocument(int account, long docId) {
            if (docId == 0L) return null;
            try {
                MediaDataController mdc = MediaDataController.getInstance(account);
                int[] types = new int[] {
                        MediaDataController.TYPE_IMAGE,
                        MediaDataController.TYPE_MASK,
                        MediaDataController.TYPE_EMOJIPACKS
                };
                for (int type : types) {
                    ArrayList<TLRPC.TL_messages_stickerSet> sets = mdc.getStickerSets(type);
                    if (sets != null) {
                        for (TLRPC.TL_messages_stickerSet set : sets) {
                            if (set == null || set.documents == null) continue;
                            for (TLRPC.Document d : set.documents) {
                                if (d != null && d.id == docId) {
                                    return d;
                                }
                            }
                        }
                    }
                    ArrayList<TLRPC.Document> recent = mdc.getRecentStickers(type);
                    if (recent != null) {
                        for (TLRPC.Document d : recent) {
                            if (d != null && d.id == docId) {
                                return d;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            return null;
        }

        @Override
        public void updateColors() {
            int inBubbleOverride = EveExamChannelUi.resolveBubbleColor(rp);
            int rawChatIn = EveExamChannelUi.resolveColor(Theme.key_chat_inBubble, rp, 0);
            if (Theme.isCompactMode(rp) || inBubbleOverride != rawChatIn || rawChatIn == 0) {
                inBubbleDrawable.overrideColor = inBubbleOverride;
            } else {
                inBubbleDrawable.overrideColor = null;
            }

            int textColor = isOutgoing
                    ? EveExamChannelUi.resolveColor(Theme.key_chat_messageTextOut, rp, 0)
                    : EveExamChannelUi.resolveColor(Theme.key_chat_messageTextIn, rp, 0);
            if (textColor == 0) {
                textColor = EveExamChannelUi.resolveColor(Theme.key_windowBackgroundWhiteBlackText, rp, 0xFF111111);
            }
            titleView.setTextColor(textColor);
            bodyView.setTextColor(textColor);

            int linkColor = isOutgoing
                    ? EveExamChannelUi.resolveColor(Theme.key_chat_messageLinkOut, rp, 0)
                    : EveExamChannelUi.resolveColor(Theme.key_chat_messageLinkIn, rp, 0);
            if (linkColor == 0) {
                linkColor = EveExamChannelUi.resolveColor(Theme.key_windowBackgroundWhiteLinkText, rp, 0xFF2B7CE9);
            }
            bodyView.setLinkTextColor(linkColor);
            bubble.invalidate();
        }

        @Override
        public void addColorKeys(HashSet<Integer> colors) {
            colors.add(Theme.key_chat_inBubble);
            colors.add(Theme.key_chat_outBubble);
            colors.add(Theme.key_chat_messageTextIn);
            colors.add(Theme.key_chat_messageTextOut);
            colors.add(Theme.key_chat_messageLinkIn);
            colors.add(Theme.key_chat_messageLinkOut);
            colors.add(Theme.key_featuredStickers_addButton);
            colors.add(Theme.key_windowBackgroundWhite);
            colors.add(Theme.key_windowBackgroundWhiteBlackText);
        }

        static class Factory extends UItem.UItemFactory<ChannelPostBubbleView> {
            static {
                setup(new Factory());
            }

            static UItem of(int id, Payload payload) {
                UItem item = UItem.ofFactory(Factory.class);
                item.id = id;
                item.object = payload;
                item.selectable = false;
                return item;
            }

            @Override
            public ChannelPostBubbleView createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new ChannelPostBubbleView(context, resourcesProvider);
            }

            @Override
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
                ((ChannelPostBubbleView) view).bind((Payload) item.object);
            }

            @Override
            public boolean isClickable() {
                return false;
            }
        }
    }

    private static final class ChannelEmptyCardView extends FrameLayout implements Theme.Colorable {
        private final Theme.ResourcesProvider rp;
        private final LinearLayout card;
        private final RLottieImageView duckView;
        private final TextView titleView;
        private final TextView subtitleView;

        ChannelEmptyCardView(Context context, Theme.ResourcesProvider rp) {
            super(context);
            this.rp = rp;
            setTag(RecyclerListView.TAG_NOT_SECTION);
            setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            setPadding(dp(24), dp(52), dp(24), dp(36));

            card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setPadding(dp(24), dp(24), dp(24), dp(22));

            duckView = new RLottieImageView(context);
            duckView.setAutoRepeat(true);
            duckView.setAnimation(R.raw.utyan_empty, 108, 108);
            duckView.playAnimation();
            card.addView(duckView, LayoutHelper.createLinear(108, 108, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 12));

            titleView = new TextView(context);
            titleView.setText("Announcements");
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17f);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setGravity(Gravity.CENTER);
            card.addView(titleView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 6));

            subtitleView = new TextView(context);
            subtitleView.setText("Updates, exam alerts, photos and quizzes posted in this channel will appear here.");
            subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            subtitleView.setLineSpacing(dp(2), 1f);
            subtitleView.setGravity(Gravity.CENTER);
            card.addView(subtitleView, LayoutHelper.createLinear(232, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));

            addView(card, LayoutHelper.createFrame(280, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
            updateColors();
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (duckView != null) {
                duckView.playAnimation();
            }
        }

        @Override
        public void updateColors() {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(18));
            bg.setColor(EveExamChannelUi.resolveBubbleColor(rp));
            bg.setStroke(Math.max(1, dp(0.75f)), Theme.multAlpha(Theme.getColor(Theme.key_divider, rp), 0.7f));
            card.setBackground(bg);
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            subtitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
        }

        @Override
        public void addColorKeys(HashSet<Integer> colors) {
            colors.add(Theme.key_chat_inBubble);
            colors.add(Theme.key_divider);
            colors.add(Theme.key_windowBackgroundWhiteBlackText);
            colors.add(Theme.key_windowBackgroundWhiteGrayText);
        }

        static class Factory extends UItem.UItemFactory<ChannelEmptyCardView> {
            static {
                setup(new Factory());
            }

            static UItem of(int id) {
                UItem item = UItem.ofFactory(Factory.class);
                item.id = id;
                item.selectable = false;
                return item;
            }

            @Override
            public ChannelEmptyCardView createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new ChannelEmptyCardView(context, resourcesProvider);
            }

            @Override
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
            }

            @Override
            public boolean isClickable() {
                return false;
            }
        }
    }
}
