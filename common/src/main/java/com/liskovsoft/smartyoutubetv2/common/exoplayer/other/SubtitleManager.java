package com.liskovsoft.smartyoutubetv2.common.exoplayer.other;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build.VERSION;
import android.util.Log;
import android.text.TextUtils;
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
import com.liskovsoft.smartyoutubetv2.common.prefs.common.DataChangeBase.OnDataChange;
import com.liskovsoft.smartyoutubetv2.common.prefs.PlayerData;
import com.liskovsoft.smartyoutubetv2.common.prefs.SubtitleTranslateData;
import com.liskovsoft.smartyoutubetv2.common.utils.Utils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

public class SubtitleManager implements TextOutput, OnDataChange {
    private static final String TAG = SubtitleManager.class.getSimpleName();
    /** How long playback may wait for the opening lines before giving up. */
    private static final long PREFETCH_WAIT_MS = 15_000;
    /** How many untranslated cues to log, to compare against what the prefetcher parsed. */
    private static final int LOGGED_MISSES = 3;
    private final SubtitleView mSubtitleView;
    private final Context mContext;
    private final List<SubtitleStyle> mSubtitleStyles = new ArrayList<>();
    private final AppPrefs mPrefs;
    private final PlayerData mPlayerData;
    private final SubtitleTranslateData mTranslateData;
    private final Runnable mRenderSubtitles = this::renderSubtitles;
    private final SubtitleTranslationCache mTranslationCache =
            new SubtitleTranslationCache(() -> Utils.post(mRenderSubtitles));
    private final Set<String> mPendingTranslations = new HashSet<>();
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
        configureSubtitleView();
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

    /**
     * ExoPlayer is already loading this track, so its url is known and the whole file can be
     * fetched and translated in batches before the cues reach us. Everything it produces lands
     * in the cache, which is what makes playback appear instant.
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
        MessageHelpers.showMessage(mContext, R.string.subtitle_translate_loading);
        boolean wasPlaying = player.getPlayWhenReady();
        player.setPlayWhenReady(false);
        long generation = mTranslationGeneration;
        final AtomicBoolean resumed = new AtomicBoolean();
        Runnable resume = () -> {
            if (generation == mTranslationGeneration && resumed.compareAndSet(false, true)) {
                Utils.removeCallbacks(mResumePlayback);
                mResumePlayback = null;
                renderSubtitles();
                if (wasPlaying && PlaybackPresenter.instance(mContext).getPlayer() == player) {
                    player.setPlayWhenReady(true);
                }
            }
        };
        mResumePlayback = resume;
        Utils.postDelayed(resume, PREFETCH_WAIT_MS);
        SubtitlePrefetcher.instance().start(mTranslateData.getApiUrl(), mTranslateData.getApiKey(),
                mTranslateData.getModel(), mTranslateData.getTargetLanguage(),
                selected.getFormatId(), selected.getLanguage(), mTranslationCache, resume);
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
        if (mResumePlayback != null) {
            mResumePlayback.run();
        }
        mTranslationGeneration++;
        mTranslationCache.clear();
        mPendingTranslations.clear();
        SubtitlePrefetcher.instance().stop();
        mPrefetchStarted = false;
        mMissLogged = 0;
    }

    private void renderSubtitles() {
        if (mReleased || mSubtitleView == null) {
            return;
        }

        if (!isTranslationEnabled()) {
            mSubtitleView.setCues(mLastCues);
            return;
        }

        List<Cue> rendered = new ArrayList<>();

        for (Cue cue : mLastCues) {
            if (cue.text == null) {
                rendered.add(cue);
                continue;
            }
            String source = cue.text.toString();
            String translation = mTranslationCache.get(source);

            if (translation != null) {
                rendered.add(new Cue(join(source, translation)));
            } else {
                if (mMissLogged < LOGGED_MISSES) {
                    mMissLogged++;
                    Log.i(TAG, "cache miss: [" + source + "]");
                }

                requestTranslation(source);

                // Keep the original on screen until the translation lands, but only when the
                // user asked for both lines: in translation only mode showing the original
                // first looks like the subtitle flickering between two languages.
                if (mTranslateData.isBilingual()) {
                    rendered.add(cue);
                }
            }
        }

        mSubtitleView.setCues(rendered);
    }

    private void requestTranslation(String source) {
        if (!isTranslatable(source) || !mPendingTranslations.add(source)) {
            return;
        }

        long generation = mTranslationGeneration;
        mTranslator.translate(mTranslateData.getApiUrl(), mTranslateData.getApiKey(), mTranslateData.getModel(),
                mTranslateData.getTargetLanguage(), source, translation -> {
                    if (generation != mTranslationGeneration) {
                        return;
                    }
                    mPendingTranslations.remove(source);

                    if (translation == null) {
                        return;
                    }

                    mTranslationCache.put(source, translation);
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

    private CharSequence join(String source, String translation) {
        return mTranslateData.isBilingual() ? source + "\n" + translation : translation;
    }

    /** Skip lines that hold no words (music notes, timestamps) to save API calls. */
    private static boolean isTranslatable(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isLetter(text.charAt(i))) {
                return true;
            }
        }

        return false;
    }

    public void release() {
        mReleased = true;
        mPlayerData.removeOnChange(this);
        mTranslateData.removeOnChange(this);
        Utils.removeCallbacks(mResumePlayback, mRenderSubtitles);
        mResumePlayback = null;
        mTranslationGeneration++;
        mPendingTranslations.clear();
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
