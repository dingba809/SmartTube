package com.liskovsoft.smartyoutubetv2.common.exoplayer.other;

import android.util.Log;

import com.liskovsoft.mediaserviceinterfaces.data.MediaSubtitle;
import com.liskovsoft.sharedutils.okhttp.OkHttpManager;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.other.SubtitleVttParser.CueEntry;
import com.liskovsoft.smartyoutubetv2.common.utils.Utils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Downloads the whole subtitle file of the track being watched, locates the current playback
 * position, and streams batch translations ahead of playback so {@link SubtitleManager} finds
 * translations cached before or shortly after each cue appears.
 */
public class SubtitlePrefetcher {
    private static final String TAG = SubtitlePrefetcher.class.getSimpleName();
    private static final int FIRST_BATCH_SIZE = 10;
    private static final int BATCH_SIZE = 20;
    private static final int READY_MIN_LINES = 3;
    private static final int LAG_JUMP_THRESHOLD = 4;
    private static final long DOWNLOAD_TIMEOUT_SEC = 30;
    private static SubtitlePrefetcher sInstance;
    private final SubtitleTranslator mTranslator;
    private final Set<String> mInFlightTexts = new HashSet<>();
    private volatile boolean mStopped = true;
    private String mTrackId;
    private String mTrackName;
    private String mApiUrl;
    private String mApiKey;
    private String mModel;
    private String mTargetLanguage;
    private long mGeneration;
    private List<MediaSubtitle> mSubtitles;
    private List<CueEntry> mEntries;
    private long mStartPositionMs;
    private int mNextIndex = -1;
    private String mOriginalAudioLanguage;

    public SubtitlePrefetcher() {
        this(new SubtitleTranslator());
    }

    SubtitlePrefetcher(SubtitleTranslator translator) {
        mTranslator = translator;
    }

    public static SubtitlePrefetcher instance() {
        if (sInstance == null) {
            sInstance = new SubtitlePrefetcher();
        }

        return sInstance;
    }

    /**
     * Called when the format info of a new video arrives. Deliberately does not cancel a running
     * job: this is also called when the player is merely reconfigured.
     */
    public void setSubtitles(List<MediaSubtitle> subtitles) {
        mSubtitles = subtitles;
    }

    public List<MediaSubtitle> getSubtitles() {
        return mSubtitles;
    }

    public void setOriginalAudioLanguage(String languageCode) {
        mOriginalAudioLanguage = languageCode;
    }

    public String getOriginalAudioLanguage() {
        return mOriginalAudioLanguage;
    }

    public int getSubtitleIndex(MediaSubtitle subtitle) {
        return SubtitleTrackPreference.indexOfSubtitle(mSubtitles, subtitle);
    }

    public MediaSubtitle findSubtitle(String trackId, String trackName) {
        return SubtitleTrackPreference.findSubtitle(mSubtitles, trackId, trackName);
    }

    public void start(String apiUrl, String apiKey, String model, String targetLanguage,
                      String trackId, String trackName, SubtitleTranslationCache cache, Runnable onReady) {
        start(apiUrl, apiKey, model, targetLanguage, trackId, trackName, 0, cache, onReady);
    }

    /**
     * @param trackId         {@code FormatItem.getFormatId()}, which is the caption track vssId
     * @param startPositionMs current playback position (supports resume/seek start)
     * @param onReady         called as soon as the opening lines are cached, or right away when
     *                        the prefetch cannot run. Playback waits on this.
     */
    public void start(String apiUrl, String apiKey, String model, String targetLanguage,
                      String trackId, String trackName, long startPositionMs,
                      SubtitleTranslationCache cache, Runnable onReady) {
        if (trackId == null || mSubtitles == null) {
            runOnReady(onReady);
            return;
        }

        if (trackId.equals(mTrackId)
                && (trackName == null ? mTrackName == null : trackName.equals(mTrackName))
                && !mStopped) {
            return; // this track is already being fetched
        }

        stop();
        mStartPositionMs = startPositionMs;
        mTrackId = trackId;
        mTrackName = trackName;
        mApiUrl = apiUrl;
        mApiKey = apiKey;
        mModel = model;
        mTargetLanguage = targetLanguage;
        mStopped = false;
        long generation = mGeneration;

        MediaSubtitle subtitle = findSubtitle(trackId, trackName);
        String url = subtitle != null ? subtitle.getBaseUrl() : null;

        if (url == null) {
            Log.e(TAG, "no subtitle url for track: " + trackId);
            mStopped = true;
            runOnReady(onReady);
            return;
        }

        new Thread(() -> {
            String vtt = download(url);
            List<CueEntry> entries = SubtitleVttParser.parseEntries(vtt);
            Log.i(TAG, "prefetch started, " + entries.size() + " unique cues");
            Log.i(TAG, "prefetch sample: " + sampleEntries(entries));
            Log.i(TAG, "raw vtt sample: " + sample(Arrays.asList(vtt != null ? vtt.split("\n") : new String[0])));

            Utils.post(() -> {
                if (generation != mGeneration || mStopped) {
                    return;
                }
                startEntries(entries, cache, onReady);
            });
        }).start();
    }

    void startEntries(List<CueEntry> entries, SubtitleTranslationCache cache, Runnable onReady) {
        mEntries = entries;
        if (entries.isEmpty()) {
            runOnReady(onReady);
            return;
        }
        mStopped = false;
        int startIdx = SubtitleVttParser.findIndexAtPosition(entries, mStartPositionMs);
        translateFrom(startIdx, true, cache, onReady, mGeneration);
    }

    /**
     * Jumps prefetch to {@code positionMs} if the upcoming lines are not yet cached.
     *
     * @return true when a new prefetch batch was started to cover {@code positionMs}
     */
    public boolean reposition(long positionMs, SubtitleTranslationCache cache, Runnable onReady) {
        // A seek can arrive while the subtitle file is still downloading.
        mStartPositionMs = positionMs;
        if (mStopped || mEntries == null || mEntries.isEmpty() || cache == null) {
            return false;
        }

        int targetIdx = SubtitleVttParser.findIndexAtPosition(mEntries, positionMs);
        if (targetIdx < 0) {
            return false;
        }

        int checked = 0;
        boolean needsTranslation = false;
        for (int i = targetIdx; i < mEntries.size() && checked < READY_MIN_LINES; i++) {
            String text = mEntries.get(i).text;
            if (!SubtitleVttParser.isTranslatable(text)) {
                continue;
            }
            checked++;
            if (cache.get(text) == null) {
                needsTranslation = true;
                break;
            }
        }

        if (!needsTranslation) {
            return false;
        }

        mGeneration++;
        long generation = mGeneration;
        mTranslator.cancelBatch();
        mInFlightTexts.clear();
        translateFrom(targetIdx, true, cache, onReady, generation);
        return true;
    }

    public boolean isTranslating(String text) {
        return !mStopped && text != null && mInFlightTexts.contains(text);
    }

    public boolean isLaggingBehind(long positionMs) {
        if (mStopped || mEntries == null || mEntries.isEmpty() || mNextIndex < 0) {
            return false;
        }
        int posIdx = SubtitleVttParser.findIndexAtPosition(mEntries, positionMs);
        return posIdx - mNextIndex >= LAG_JUMP_THRESHOLD;
    }

    private static void runOnReady(Runnable onReady) {
        if (onReady != null) {
            Utils.post(onReady);
        }
    }

    /** First few entries of a list, for comparing what the two sides see. */
    private static List<String> sample(List<String> items) {
        return items.subList(0, Math.min(3, items.size()));
    }

    private static List<String> sampleEntries(List<CueEntry> entries) {
        List<String> texts = new ArrayList<>(Math.min(3, entries.size()));
        for (int i = 0; i < entries.size() && i < 3; i++) {
            texts.add(entries.get(i).text);
        }
        return texts;
    }

    public void stop() {
        mStopped = true;
        mGeneration++;
        mTranslator.cancelBatch();
        mInFlightTexts.clear();
        mEntries = null;
        mNextIndex = -1;
    }

    private void translateFrom(int from, boolean isFirstBatch, SubtitleTranslationCache cache,
                               Runnable onReady, long generation) {
        if (mStopped || generation != mGeneration || mEntries == null || from >= mEntries.size()) {
            runOnReady(onReady);
            return;
        }

        int limit = isFirstBatch ? FIRST_BATCH_SIZE : BATCH_SIZE;
        Set<String> uniqueBatch = new LinkedHashSet<>();
        int cursor = from;
        while (cursor < mEntries.size() && uniqueBatch.size() < limit) {
            String text = mEntries.get(cursor).text;
            cursor++;
            if (SubtitleVttParser.isTranslatable(text) && cache.get(text) == null) {
                uniqueBatch.add(text);
            }
        }
        // Measure lag from the end of the requested range, including during retries.
        mNextIndex = cursor;
        if (uniqueBatch.isEmpty()) {
            runOnReady(onReady);
            return;
        }
        translateBatch(new ArrayList<>(uniqueBatch), cursor, cache, onReady, generation, false);
    }

    private void translateBatch(List<String> batch, int nextFrom, SubtitleTranslationCache cache,
                                Runnable onReady, long generation, boolean retry) {
        mInFlightTexts.clear();
        mInFlightTexts.addAll(batch);

        final AtomicBoolean readyFired = new AtomicBoolean(onReady == null);
        final int readyThreshold = Math.min(READY_MIN_LINES, batch.size());
        final int[] receivedCount = {0};

        mTranslator.translateBatchStream(mApiUrl, mApiKey, mModel, mTargetLanguage, batch,
                (index, translation) -> {
                    if (mStopped || generation != mGeneration) {
                        return;
                    }
                    if (index >= 0 && index < batch.size() && translation != null) {
                        String source = batch.get(index);
                        boolean wasMissing = cache.get(source) == null;
                        cache.put(source, translation);
                        if (wasMissing) {
                            receivedCount[0]++;
                        }
                        if (!readyFired.get() && receivedCount[0] >= readyThreshold
                                && readyFired.compareAndSet(false, true)) {
                            runOnReady(onReady);
                        }
                    }
                },
                translations -> {
                    if (mStopped || generation != mGeneration) {
                        return;
                    }

                    mInFlightTexts.clear();

                    if (translations != null) {
                        for (int i = 0; i < batch.size() && i < translations.size(); i++) {
                            cache.put(batch.get(i), translations.get(i));
                        }
                    }

                    List<String> missing = new ArrayList<>();
                    for (String text : batch) {
                        if (cache.get(text) == null) {
                            missing.add(text);
                        }
                    }
                    if (!missing.isEmpty()) {
                        if (!retry) {
                            // Keep the next batch independent so it gets its own retry budget.
                            translateBatch(missing, nextFrom, cache, readyFired.get() ? null : onReady,
                                    generation, true);
                            return;
                        }
                        // An active cue can now use single-line fallback even if no new cue arrives.
                        cache.notifyDisplay();
                    }

                    if (readyFired.compareAndSet(false, true)) {
                        runOnReady(onReady);
                    }

                    if (nextFrom < mEntries.size()) {
                        translateFrom(nextFrom, false, cache, null, generation);
                    }
                });
    }

    private String download(String url) {
        OkHttpClient client = OkHttpManager.instance().getClient().newBuilder()
                .callTimeout(DOWNLOAD_TIMEOUT_SEC, TimeUnit.SECONDS)
                .build();
        Request request = new Request.Builder().url(url).build();

        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                Log.e(TAG, "download failed: HTTP " + response.code());
                return null;
            }

            return response.body() != null ? response.body().string() : null;
        } catch (Exception e) {
            Log.e(TAG, "download failed: " + e.getMessage());
            return null;
        }
    }
}
