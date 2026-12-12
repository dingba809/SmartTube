package com.liskovsoft.smartyoutubetv2.common.exoplayer.other;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build.VERSION;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.View;
import android.view.accessibility.CaptioningManager;
import android.view.accessibility.CaptioningManager.CaptionStyle;

import androidx.annotation.RequiresApi;
import androidx.core.content.ContextCompat;
import com.google.android.exoplayer2.text.CaptionStyleCompat;
import com.google.android.exoplayer2.text.Cue;
import com.google.android.exoplayer2.text.TextOutput;
import com.google.android.exoplayer2.ui.SubtitleView;
import com.liskovsoft.mediaserviceinterfaces.data.MediaSubtitle;
import com.liskovsoft.sharedutils.helpers.MessageHelpers;
import com.liskovsoft.smartyoutubetv2.common.R;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.PlaybackPresenter;
import com.liskovsoft.smartyoutubetv2.common.app.views.PlaybackView;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.FormatItem;
import com.liskovsoft.smartyoutubetv2.common.prefs.AppPrefs;
import com.liskovsoft.smartyoutubetv2.common.prefs.PlayerData;
import com.liskovsoft.smartyoutubetv2.common.prefs.SubtitleTranslateData;
import com.liskovsoft.smartyoutubetv2.common.prefs.common.DataChangeBase.OnDataChange;
import com.liskovsoft.smartyoutubetv2.common.utils.Utils;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public class SubtitleManager implements TextOutput, OnDataChange {
    private static final String TAG = SubtitleManager.class.getSimpleName();
    /** Max wait for initial opening lines; streaming typically resumes much sooner. */
    private static final long PREFETCH_WAIT_MS = 12_000;
    /** Max wait when buffering after a seek or when pause-on-miss is enabled. */
    private static final long SEEK_WAIT_MS = 8_000;
    /** How many untranslated cues to log, to compare against what the prefetcher parsed. */
    private static final int LOGGED_MISSES = 3;
    private static WeakReference<SubtitleManager> sActive = new WeakReference<>(null);
    private final SubtitleView mSubtitleView;
    private final Context mContext;
    private final List<SubtitleStyle> mSubtitleStyles = new ArrayList<>();
    private final AppPrefs mPrefs;
    private final PlayerData mPlayerData;
    private final SubtitleTranslateData mTranslateData;
    private final Runnable mRenderSubtitles = this::renderSubtitles;
    private final SubtitleTranslationCache mTranslationCache =
            new SubtitleTranslationCache(() -> Utils.post(mRenderSubtitles));
    private final SubtitleTranslator mTranslator = new SubtitleTranslator();
    private SubtitleTextDeduplicator mDeduplicator = new SubtitleTextDeduplicator();
    private List<Cue> mLastCues = new ArrayList<>();
    private boolean mPrefetchStarted;
    private String mTranslateConfig;
    private int mMissLogged;
    private String mTrackKey;
    private boolean mReleased;
    private long mTranslationGeneration;
    private Runnable mResumePlayback;
    private boolean mResumeWasPlaying;
    private PlaybackView mPausedPlayer;
    private String mFallbackInFlight;
    private String mFallbackPending;

    public static class SubtitleStyle {
        public final int nameResId;
        public final int subsColorResId;
        public final int backgroundColorResId;
        public final int captionStyle;

        public SubtitleStyle(int nameResId) {
            this(nameResId, -1, -1, -1);
        }

        public SubtitleStyle(int nameResId, int subsColorResId, int backgroundColorResId, int captionStyle) {
            this.nameResId = nameResId;
            this.subsColorResId = subsColorResId;
            this.backgroundColorResId = backgroundColorResId;
            this.captionStyle = captionStyle;
        }

        public boolean isSystem() {
            return subsColorResId == -1 && backgroundColorResId == -1 && captionStyle == -1;
        }
    }

    public SubtitleManager(SubtitleView subtitleView) {
        mContext = subtitleView.getContext();
        mSubtitleView = subtitleView;
        mPrefs = AppPrefs.instance(mContext);
        mPlayerData = PlayerData.instance(mContext);
        mTranslateData = SubtitleTranslateData.instance(mContext);
        mPlayerData.setOnChange(this);
        mTranslateData.setOnChange(this);
        mTranslateConfig = buildTranslateConfig();
        sActive = new WeakReference<>(this);
        configureSubtitleView();
    }

    public static void notifyTrackSelected() {
        Utils.post(() -> {
            SubtitleManager manager = sActive.get();
            if (manager != null && !manager.mReleased) {
                manager.updateSubtitleTrack();
                manager.startPrefetchIfNeeded();
            }
        });
    }

    public static void notifySeek(long positionMs) {
        Utils.post(() -> {
            SubtitleManager manager = sActive.get();
            if (manager != null && !manager.mReleased) {
                manager.onSeek(positionMs);
            }
        });
    }

    @Override
    public void onDataChange() {
        if (mReleased) {
            return;
        }
        configureSubtitleView();
        updateSubtitleTrack();

        // PlayerData fires on every playback tweak, so only restart when the translation
        // settings themselves changed. Clearing the cache on every callback threw away work
        // that was still in flight and kept the translations behind the audio.
        String config = buildTranslateConfig();

        if (config.equals(mTranslateConfig)) {
            renderSubtitles();
            return;
        }

        mTranslateConfig = config;
        resetTranslation();
        startPrefetchIfNeeded();
        renderSubtitles();
    }

    @Override
    public void onCues(List<Cue> cues) {
        if (!mReleased && mSubtitleView != null) {
            updateSubtitleTrack();
            mLastCues = forceCenterAlignment(cues);
            startPrefetchIfNeeded();
            renderSubtitles();
        }
    }

    private void onSeek(long positionMs) {
        if (mReleased || !isTranslationEnabled()) {
            return;
        }
        mDeduplicator = new SubtitleTextDeduplicator();
        mFallbackPending = null;
        if (!mPrefetchStarted) {
            startPrefetchIfNeeded();
            return;
        }

        final AtomicBoolean readyEarly = new AtomicBoolean(false);
        long generation = mTranslationGeneration;
        boolean started = SubtitlePrefetcher.instance().reposition(positionMs, mTranslationCache, () -> {
            if (generation == mTranslationGeneration) {
                readyEarly.set(true);
                finishBufferingPause();
            }
        });
        if (started && !readyEarly.get()) {
            pauseForBuffering(SEEK_WAIT_MS, R.string.subtitle_translate_buffering);
        }
    }

    /**
     * Downloads the subtitle file and streams batch translations starting from the current
     * playback position so resume and seek positions are covered immediately.
     */
    private void startPrefetchIfNeeded() {
        if (mReleased || mPrefetchStarted || !isTranslationEnabled()) {
            return;
        }

        PlaybackView player = PlaybackPresenter.instance(mContext).getPlayer();
        FormatItem selected = player != null ? player.getSubtitleFormat() : null;
        if (selected == null || selected.isDefault()) {
            return;
        }
        mPrefetchStarted = true;
        long startPositionMs = Math.max(0, player.getPositionMs());
        long generation = mTranslationGeneration;
        final AtomicBoolean readyEarly = new AtomicBoolean(false);
        pauseForBuffering(PREFETCH_WAIT_MS, R.string.subtitle_translate_loading);
        SubtitlePrefetcher.instance().start(mTranslateData.getApiUrl(), mTranslateData.getApiKey(),
                mTranslateData.getModel(), mTranslateData.getTargetLanguage(),
                selected.getFormatId(), selected.getLanguage(), startPositionMs, mTranslationCache, () -> {
                    if (generation == mTranslationGeneration) {
                        readyEarly.set(true);
                        finishBufferingPause();
                    }
                });
        if (readyEarly.get()) {
            finishBufferingPause();
        }
    }

    private void pauseForBuffering(long timeoutMs, int messageResId) {
        PlaybackView player = PlaybackPresenter.instance(mContext).getPlayer();
        if (player == null) {
            return;
        }

        if (mResumePlayback == null) {
            mResumeWasPlaying = player.getPlayWhenReady();
            mPausedPlayer = player;
            if (mResumeWasPlaying) {
                player.setPlayWhenReady(false);
                MessageHelpers.showMessage(mContext, messageResId);
            }
        } else {
            Utils.removeCallbacks(mResumePlayback);
        }

        if (!mResumeWasPlaying) {
            mResumePlayback = null;
            return;
        }

        long generation = mTranslationGeneration;
        final AtomicBoolean resumed = new AtomicBoolean();
        Runnable resume = () -> {
            if (generation == mTranslationGeneration && resumed.compareAndSet(false, true)) {
                Utils.removeCallbacks(mResumePlayback);
                mResumePlayback = null;
                boolean shouldResume = mResumeWasPlaying;
                PlaybackView targetPlayer = mPausedPlayer;
                mResumeWasPlaying = false;
                mPausedPlayer = null;
                renderSubtitles();
                if (shouldResume && targetPlayer != null
                        && PlaybackPresenter.instance(mContext).getPlayer() == targetPlayer) {
                    targetPlayer.setPlayWhenReady(true);
                }
            }
        };
        mResumePlayback = resume;
        Utils.postDelayed(resume, timeoutMs);
    }

    private void finishBufferingPause() {
        if (mResumePlayback != null) {
            mResumePlayback.run();
        }
    }

    private void updateSubtitleTrack() {
        PlaybackView player = PlaybackPresenter.instance(mContext).getPlayer();
        FormatItem selected = player != null ? player.getSubtitleFormat() : null;
        String videoId = PlaybackPresenter.instance(mContext).getVideo() != null
                ? PlaybackPresenter.instance(mContext).getVideo().videoId : null;
        String key = selected == null || selected.isDefault() ? null
                : videoId + "|" + selected.getFormatId() + "|" + selected.getLanguage();
        if (!TextUtils.equals(key, mTrackKey)) {
            mTrackKey = key;
            resetTranslation();
            mDeduplicator = new SubtitleTextDeduplicator();
            mLastCues = new ArrayList<>();
            configureSubtitleView();
        }
    }

    private void resetTranslation() {
        // Finish only a pause owned by this manager, then invalidate every old-track callback.
        finishBufferingPause();
        mTranslationGeneration++;
        mTranslationCache.clear();
        mFallbackInFlight = null;
        mFallbackPending = null;
        SubtitlePrefetcher.instance().stop();
        mPrefetchStarted = false;
        mMissLogged = 0;
    }

    private void renderSubtitles() {
        if (mReleased || mSubtitleView == null) {
            return;
        }

        if (!isTranslationEnabled()) {
            mSubtitleView.setItalic(false);
            mSubtitleView.setCues(mLastCues);
            return;
        }

        List<Cue> rendered = new ArrayList<>();
        boolean hasTranslated = false;
        boolean hasMiss = false;
        PlaybackView player = PlaybackPresenter.instance(mContext).getPlayer();
        long positionMs = player != null ? player.getPositionMs() : 0;

        for (Cue cue : mLastCues) {
            if (cue.text == null) {
                rendered.add(cue);
                continue;
            }
            String source = cue.text.toString();
            String translation = mTranslationCache.get(source);

            String display = displayText(source, translation, mTranslateData.isBilingual());
            if (display != null) {
                rendered.add(new Cue(display));
            }
            if (translation != null) {
                hasTranslated = true;
            } else {
                if (mMissLogged < LOGGED_MISSES) {
                    mMissLogged++;
                    Log.i(TAG, "cache miss: [" + source + "]");
                }

                if (SubtitleVttParser.isTranslatable(source)) {
                    hasMiss = true;
                    if (!SubtitlePrefetcher.instance().isTranslating(source)) {
                        requestFallbackTranslation(source);
                    }
                }
            }
        }

        if (hasMiss && player != null) {
            if (SubtitlePrefetcher.instance().isLaggingBehind(positionMs)) {
                long generation = mTranslationGeneration;
                SubtitlePrefetcher.instance().reposition(positionMs, mTranslationCache, () -> {
                    if (generation == mTranslationGeneration) {
                        finishBufferingPause();
                    }
                });
            }
            if (mTranslateData.isPauseOnMissEnabled() && mResumePlayback == null && player.getPlayWhenReady()) {
                pauseForBuffering(SEEK_WAIT_MS, R.string.subtitle_translate_buffering);
            }
        } else if (!hasMiss && mResumePlayback != null && hasTranslated) {
            finishBufferingPause();
        }

        mSubtitleView.setItalic(hasTranslated);
        mSubtitleView.setCues(rendered);
    }

    /**
     * Single-slot latest-only fallback translation: if a newer cue misses while a fallback call
     * is already in flight, stale queued lines are replaced instead of piling up behind audio.
     */
    private void requestFallbackTranslation(String source) {
        if (!SubtitleVttParser.isTranslatable(source)) {
            return;
        }
        if (source.equals(mFallbackInFlight)) {
            return;
        }
        if (mFallbackInFlight != null) {
            mFallbackPending = source;
            return;
        }
        dispatchFallbackTranslation(source);
    }

    private void dispatchFallbackTranslation(String source) {
        mFallbackInFlight = source;
        long generation = mTranslationGeneration;
        mTranslator.translate(mTranslateData.getApiUrl(), mTranslateData.getApiKey(), mTranslateData.getModel(),
                mTranslateData.getTargetLanguage(), source, translation -> {
                    if (generation != mTranslationGeneration) {
                        return;
                    }
                    mFallbackInFlight = null;

                    if (translation != null) {
                        mTranslationCache.put(source, translation);
                    }

                    String next = mFallbackPending;
                    mFallbackPending = null;
                    if (next != null && mTranslationCache.get(next) == null
                            && !SubtitlePrefetcher.instance().isTranslating(next)) {
                        dispatchFallbackTranslation(next);
                    }
                });
    }

    private String buildTranslateConfig() {
        return mTranslateData.isAutoTranslateEnabled() + "|" + mTranslateData.getTargetLanguage()
                + "|" + mTranslateData.getModel() + "|" + mTranslateData.getApiUrl();
    }

    private boolean isTranslationEnabled() {
        if (!mTranslateData.isAutoTranslateEnabled() || !mTranslateData.isConfigured()) {
            return false;
        }
        PlaybackView player = PlaybackPresenter.instance(mContext).getPlayer();
        FormatItem selected = player != null ? player.getSubtitleFormat() : null;
        if (selected == null || selected.isDefault()) {
            return false;
        }
        String languageCode = getSelectedLanguageCode(selected);
        return SubtitleTrackPreference.shouldTranslate(languageCode, mTranslateData.getTargetLanguage());
    }

    private String getSelectedLanguageCode(FormatItem selected) {
        MediaSubtitle subtitle = SubtitlePrefetcher.instance().findSubtitle(
                selected.getFormatId(), selected.getLanguage());
        return subtitle != null ? subtitle.getLanguageCode()
                : SubtitleTrackPreference.languageCodeOf(selected.getFormatId());
    }

    static String displayText(String source, String translation, boolean bilingual) {
        if (translation == null) {
            return bilingual || !SubtitleVttParser.isTranslatable(source) ? source : null;
        }
        return bilingual ? source + "\n" + translation : translation;
    }

    public void release() {
        mReleased = true;
        if (sActive.get() == this) {
            sActive.clear();
        }
        mPlayerData.removeOnChange(this);
        mTranslateData.removeOnChange(this);
        Utils.removeCallbacks(mResumePlayback, mRenderSubtitles);
        mResumePlayback = null;
        mResumeWasPlaying = false;
        mPausedPlayer = null;
        mTranslationGeneration++;
        mFallbackInFlight = null;
        mFallbackPending = null;
        SubtitlePrefetcher.instance().stop();
    }

    public void show(boolean show) {
        if (mSubtitleView != null) {
            mSubtitleView.setVisibility(show ? View.VISIBLE : View.GONE);
        }
    }

    private List<SubtitleStyle> getSubtitleStyles() {
        return mSubtitleStyles;
    }

    private SubtitleStyle getSubtitleStyle() {
        return mPlayerData.getSubtitleStyle();
    }

    private void setSubtitleStyle(SubtitleStyle subtitleStyle) {
        mPlayerData.setSubtitleStyle(subtitleStyle);
        configureSubtitleView();
    }

    private List<Cue> forceCenterAlignment(List<Cue> cues) {
        List<Cue> result = new ArrayList<>();

        for (Cue cue : cues) {
            // Autogenerated subs repeated lines fix. Shared with the prefetcher, so both sides
            // derive the exact same cache keys.
            if (cue.text == null) {
                result.add(cue);
                continue;
            }
            String text = mDeduplicator.deduplicate(cue.text.toString());

            if (text != null && !text.isEmpty()) {
                result.add(new Cue(text)); // sub centered by default
            }
        }

        return result;
    }

    private void configureSubtitleView() {
        if (mSubtitleView != null) {
            // disable default style
            mSubtitleView.setApplyEmbeddedStyles(false);

            SubtitleStyle subtitleStyle = getSubtitleStyle();

            if (subtitleStyle.isSystem()) {
                if (VERSION.SDK_INT >= 19) {
                    applySystemStyle();
                }
            } else {
                applyStyle(subtitleStyle);
            }

            mSubtitleView.setBottomPaddingFraction(mPlayerData.getSubtitlePosition());
            mSubtitleView.setItalic(isTranslationEnabled());
        }
    }

    private void applyStyle(SubtitleStyle subtitleStyle) {
        int textColor = ContextCompat.getColor(mContext, subtitleStyle.subsColorResId);
        int outlineColor = ContextCompat.getColor(mContext, R.color.black);
        int backgroundColor = ContextCompat.getColor(mContext, subtitleStyle.backgroundColorResId);

        CaptionStyleCompat style =
                new CaptionStyleCompat(textColor,
                        backgroundColor, Color.TRANSPARENT,
                        subtitleStyle.captionStyle,
                        outlineColor, Typeface.DEFAULT_BOLD);
        mSubtitleView.setStyle(style);

        float textSize = getTextSizePx();
        mSubtitleView.setFixedTextSize(TypedValue.COMPLEX_UNIT_PX, textSize);
    }

    @RequiresApi(19)
    private void applySystemStyle() {
        CaptioningManager captioningManager =
                (CaptioningManager) mContext.getSystemService(Context.CAPTIONING_SERVICE);

        if (captioningManager != null) {
            CaptionStyle userStyle = captioningManager.getUserStyle();

            CaptionStyleCompat style =
                    new CaptionStyleCompat(userStyle.foregroundColor,
                            userStyle.backgroundColor, VERSION.SDK_INT >= 21 ? userStyle.windowColor : Color.TRANSPARENT,
                            userStyle.edgeType,
                            userStyle.edgeColor, userStyle.getTypeface());
            mSubtitleView.setStyle(style);

            float textSizePx = getTextSizePx();
            mSubtitleView.setFixedTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx * captioningManager.getFontScale());
        }
    }

    private float getTextSizePx() {
        float textSizePx = mSubtitleView.getContext().getResources().getDimension(R.dimen.subtitle_text_size);
        return textSizePx * mPlayerData.getSubtitleScale();
    }
}
