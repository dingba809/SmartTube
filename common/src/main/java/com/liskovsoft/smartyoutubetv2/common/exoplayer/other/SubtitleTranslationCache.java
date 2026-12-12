package com.liskovsoft.smartyoutubetv2.common.exoplayer.other;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Keeps translated subtitle lines in memory so repeated cues (seek back, repeated lines)
 * and re-renders don't hit the API again.
 */
public class SubtitleTranslationCache {
    static final int MAX_ENTRIES = 5000;
    private final int mMaxEntries;
    private final Runnable mOnChange;
    private final Map<String, String> mCache;

    public SubtitleTranslationCache() {
        this(MAX_ENTRIES, null);
    }

    public SubtitleTranslationCache(Runnable onChange) {
        this(MAX_ENTRIES, onChange);
    }

    SubtitleTranslationCache(int maxEntries, Runnable onChange) {
        mMaxEntries = maxEntries;
        mOnChange = onChange;
        mCache = new LinkedHashMap<String, String>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                return size() > mMaxEntries;
            }
        };
    }

    public String get(String source) {
        return source == null ? null : mCache.get(source);
    }

    public void put(String source, String translation) {
        if (source != null && translation != null && !translation.trim().isEmpty()) {
            String previous = mCache.put(source, translation);
            if (!translation.equals(previous)) {
                notifyDisplay();
            }
        }
    }

    void notifyDisplay() {
        if (mOnChange != null) {
            mOnChange.run();
        }
    }

    public void clear() {
        mCache.clear();
    }
}
