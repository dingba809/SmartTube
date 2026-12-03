package com.liskovsoft.smartyoutubetv2.common.exoplayer.other;

import android.util.Log;

import com.liskovsoft.sharedutils.okhttp.OkHttpManager;
import com.liskovsoft.smartyoutubetv2.common.utils.Utils;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Translates subtitle lines through any OpenAI compatible {@code /chat/completions} endpoint.
 */
public class SubtitleTranslator {
    public interface OnTranslate {
        /** Called on the main thread. {@code translation} is null when the request failed. */
        void onTranslate(String translation);
    }

    public interface OnTranslateBatch {
        /**
         * Called on the main thread. Same size as the request, an entry is null when that
         * particular line could not be translated.
         */
        void onTranslate(List<String> translations);
    }

    public interface OnBatchLine {
        /** Called as soon as one numbered translation line is parsed. */
        void onLine(int index, String translation);
    }

    private static final String TAG = SubtitleTranslator.class.getSimpleName();
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final long SINGLE_TIMEOUT_SEC = 20;
    private static final long BATCH_TIMEOUT_SEC = 60;
    private static final long BATCH_READ_TIMEOUT_SEC = 30;
    /** Numbered answers like {@code [1] 你好}. */
    private static final Pattern BATCH_LINE = Pattern.compile("^\\[(\\d+)]\\s*(.+)$");
    // Serial execution keeps the line order and stays clear of provider rate limits.
    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();
    private OkHttpClient mSingleClient;
    private OkHttpClient mBatchClient;
    private volatile Call mActiveBatchCall;

    public void translate(String apiUrl, String apiKey, String model, String targetLanguage, String text, OnTranslate callback) {
        if (isBlank(apiUrl) || isBlank(model) || isBlank(text)) {
            Utils.post(() -> callback.onTranslate(null));
            return;
        }

        String body = buildBody(model, targetLanguage, text);

        mExecutor.execute(() -> {
            String translation = null;

            try {
                translation = send(apiUrl, apiKey, body);
            } catch (Exception e) {
                Log.e(TAG, "translate failed: " + e.getMessage());
            }

            String result = translation;
            Utils.post(() -> callback.onTranslate(result));
        });
    }

    /**
     * Translates many lines in a single request. Far fewer round trips than one call per line,
     * and the system prompt is paid for once instead of once per line.
     */
    public void translateBatch(String apiUrl, String apiKey, String model, String targetLanguage,
                               List<String> texts, OnTranslateBatch callback) {
        if (isBlank(apiUrl) || isBlank(model) || texts == null || texts.isEmpty()) {
            Utils.post(() -> callback.onTranslate(null));
            return;
        }

        String body = buildBatchBody(model, targetLanguage, texts, false);
        int size = texts.size();

        mExecutor.execute(() -> {
            List<String> translations = null;

            try {
                translations = parseBatch(send(apiUrl, apiKey, body), size);
            } catch (Exception e) {
                Log.e(TAG, "translateBatch failed: " + e.getMessage());
            }

            List<String> result = translations;
            Utils.post(() -> callback.onTranslate(result));
        });
    }

    /**
     * Requests streaming SSE output so each translated subtitle line enters the cache immediately
     * instead of waiting for the full batch to finish. Automatically falls back to plain JSON if
     * the endpoint returns a non-streaming response.
     */
    public void translateBatchStream(String apiUrl, String apiKey, String model, String targetLanguage,
                                     List<String> texts, OnBatchLine onLine, OnTranslateBatch onComplete) {
        if (isBlank(apiUrl) || isBlank(model) || texts == null || texts.isEmpty()) {
            Utils.post(() -> {
                if (onComplete != null) {
                    onComplete.onTranslate(null);
                }
            });
            return;
        }

        String body = buildBatchBody(model, targetLanguage, texts, true);
        int size = texts.size();

        mExecutor.execute(() -> {
            List<String> translations = null;
            Call call = null;

            try {
                call = buildCall(getBatchClient(), apiUrl, apiKey, body);
                mActiveBatchCall = call;

                try (Response response = call.execute()) {
                    if (!response.isSuccessful() || response.body() == null) {
                        Log.e(TAG, "batch stream request failed: HTTP " + response.code());
                    } else {
                        translations = readBatchResponse(response.body(), size, onLine);
                    }
                }
            } catch (Exception e) {
                if (call == null || !call.isCanceled()) {
                    Log.e(TAG, "translateBatchStream failed: " + e.getMessage());
                }
            } finally {
                if (mActiveBatchCall == call) {
                    mActiveBatchCall = null;
                }
            }

            List<String> result = translations;
            Utils.post(() -> {
                if (onComplete != null) {
                    onComplete.onTranslate(result);
                }
            });
        });
    }

    public void cancelBatch() {
        Call call = mActiveBatchCall;
        if (call != null) {
            call.cancel();
        }
    }

    private List<String> readBatchResponse(ResponseBody responseBody, int size, OnBatchLine onLine) throws IOException {
        MediaType contentType = responseBody.contentType();
        boolean isEventStream = contentType != null
                && contentType.toString().toLowerCase(Locale.ROOT).contains("text/event-stream");

        StreamBatchParser streamParser = new StreamBatchParser(size);
        OnBatchLine mainThreadConsumer = onLine == null ? null
                : (idx, line) -> Utils.post(() -> onLine.onLine(idx, line));

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(responseBody.byteStream(), Charset.forName("UTF-8")))) {
            String firstLine = reader.readLine();
            if (firstLine == null) {
                return streamParser.getResults();
            }

            String trimmedFirst = firstLine.trim();
            if (!isEventStream && !trimmedFirst.startsWith("data:") && !trimmedFirst.isEmpty()) {
                StringBuilder full = new StringBuilder(firstLine);
                String line;
                while ((line = reader.readLine()) != null) {
                    full.append('\n').append(line);
                }
                List<String> parsed = parseBatch(parse(full.toString()), size);
                if (mainThreadConsumer != null) {
                    for (int i = 0; i < parsed.size(); i++) {
                        String entry = parsed.get(i);
                        if (entry != null) {
                            mainThreadConsumer.onLine(i, entry);
                        }
                    }
                }
                return parsed;
            }

            processSseLine(firstLine, streamParser, mainThreadConsumer);
            String line;
            while ((line = reader.readLine()) != null) {
                if (!processSseLine(line, streamParser, mainThreadConsumer)) {
                    break;
                }
            }
            streamParser.finish(mainThreadConsumer);
            return streamParser.getResults();
        }
    }

    private boolean processSseLine(String rawLine, StreamBatchParser streamParser, OnBatchLine consumer) {
        if (rawLine == null) {
            return true;
        }
        String trimmed = rawLine.trim();
        if (!trimmed.startsWith("data:")) {
            return true;
        }
        String payload = trimmed.substring(5).trim();
        if (payload.isEmpty()) {
            return true;
        }
        if ("[DONE]".equals(payload)) {
            return false;
        }
        String delta = parseDeltaContent(payload);
        if (delta != null) {
            streamParser.feed(delta, consumer);
        }
        return true;
    }

    static String parseDeltaContent(String jsonPayload) {
        try {
            JSONArray choices = new JSONObject(jsonPayload).optJSONArray("choices");
            if (choices == null || choices.length() == 0) {
                return null;
            }
            JSONObject first = choices.optJSONObject(0);
            if (first == null) {
                return null;
            }
            JSONObject delta = first.optJSONObject("delta");
            if (delta != null && !delta.isNull("content")) {
                return delta.optString("content", null);
            }
            JSONObject message = first.optJSONObject("message");
            if (message != null && !message.isNull("content")) {
                return message.optString("content", null);
            }
            return null;
        } catch (JSONException e) {
            return null;
        }
    }

    private String send(String apiUrl, String apiKey, String body) throws IOException {
        Call call = buildCall(getSingleClient(), apiUrl, apiKey, body);

        try (Response response = call.execute()) {
            if (!response.isSuccessful()) {
                Log.e(TAG, "request failed: HTTP " + response.code());
                return null;
            }

            return parse(response.body() != null ? response.body().string() : null);
        }
    }

    private static Call buildCall(OkHttpClient client, String apiUrl, String apiKey, String body) {
        Request.Builder builder = new Request.Builder()
                .url(buildEndpoint(apiUrl))
                .post(RequestBody.create(JSON, body));

        if (!isBlank(apiKey)) {
            builder.header("Authorization", "Bearer " + apiKey.trim());
        }

        return client.newCall(builder.build());
    }

    private OkHttpClient getSingleClient() {
        if (mSingleClient == null) {
            // Derived from the app client so the user's proxy and custom DNS settings apply.
            mSingleClient = OkHttpManager.instance().getClient().newBuilder()
                    .callTimeout(SINGLE_TIMEOUT_SEC, TimeUnit.SECONDS)
                    .build();
        }

        return mSingleClient;
    }

    private OkHttpClient getBatchClient() {
        if (mBatchClient == null) {
            mBatchClient = OkHttpManager.instance().getClient().newBuilder()
                    .readTimeout(BATCH_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
                    .callTimeout(BATCH_TIMEOUT_SEC, TimeUnit.SECONDS)
                    .build();
        }

        return mBatchClient;
    }

    /**
     * Incrementally parses {@code [index] text} lines across arbitrary SSE token chunks.
     * Kept free of Android APIs so it can be unit tested on the JVM.
     */
    static class StreamBatchParser {
        private final List<String> mResults;
        private final StringBuilder mBuffer = new StringBuilder();

        StreamBatchParser(int size) {
            mResults = new ArrayList<>(Collections.nCopies(size, (String) null));
        }

        void feed(String delta, OnBatchLine consumer) {
            if (delta == null || delta.isEmpty()) {
                return;
            }
            mBuffer.append(delta);
            int newline;
            while ((newline = mBuffer.indexOf("\n")) >= 0) {
                String line = mBuffer.substring(0, newline);
                mBuffer.delete(0, newline + 1);
                processLine(line, consumer);
            }
        }

        void finish(OnBatchLine consumer) {
            if (mBuffer.length() > 0) {
                String remaining = mBuffer.toString();
                mBuffer.setLength(0);
                processLine(remaining, consumer);
            }
        }

        List<String> getResults() {
            return mResults;
        }

        private void processLine(String rawLine, OnBatchLine consumer) {
            String cleanedLine = rawLine.replace("```", "").trim();
            if (cleanedLine.isEmpty()) {
                return;
            }
            Matcher matcher = BATCH_LINE.matcher(cleanedLine);
            if (!matcher.matches()) {
                return;
            }
            int index = Integer.parseInt(matcher.group(1)) - 1;
            if (index >= 0 && index < mResults.size()) {
                String text = sanitize(matcher.group(2));
                if (text != null) {
                    mResults.set(index, text);
                    if (consumer != null) {
                        consumer.onLine(index, text);
                    }
                }
            }
        }
    }

    /**
     * Accepts {@code https://host}, {@code https://host/v1} and the full endpoint alike.
     */
    static String buildEndpoint(String apiUrl) {
        String url = apiUrl.trim();

        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }

        if (url.endsWith("/chat/completions")) {
            return url;
        }

        return url.endsWith("/v1") ? url + "/chat/completions" : url + "/v1/chat/completions";
    }

    static String buildBody(String model, String targetLanguage, String text) {
        try {
            JSONObject system = new JSONObject()
                    .put("role", "system")
                    .put("content", "You translate subtitle lines into " + targetLanguage
                            + ". Reply with the translation only. No quotes, no notes, no original text.");
            JSONObject user = new JSONObject()
                    .put("role", "user")
                    .put("content", text);

            return new JSONObject()
                    .put("model", model)
                    .put("temperature", 0.2)
                    .put("messages", new JSONArray().put(system).put(user))
                    .toString();
        } catch (JSONException e) {
            Log.e(TAG, "buildBody failed: " + e.getMessage());
            return null;
        }
    }

    static String buildBatchBody(String model, String targetLanguage, List<String> texts) {
        return buildBatchBody(model, targetLanguage, texts, false);
    }

    static String buildBatchBody(String model, String targetLanguage, List<String> texts, boolean stream) {
        try {
            JSONObject system = new JSONObject()
                    .put("role", "system")
                    .put("content", "You translate subtitle lines into " + targetLanguage
                            + ". The user sends numbered lines. Reply with the same numbers, one"
                            + " translation per line, nothing else. Keep the line count identical.");
            JSONObject message = new JSONObject()
                    .put("role", "user")
                    .put("content", buildBatchUserMessage(texts));

            JSONObject body = new JSONObject()
                    .put("model", model)
                    .put("temperature", 0.2)
                    .put("messages", new JSONArray().put(system).put(message));
            if (stream) {
                body.put("stream", true);
            }
            return body.toString();
        } catch (JSONException e) {
            Log.e(TAG, "buildBatchBody failed: " + e.getMessage());
            return null;
        }
    }

    /**
     * Plain text on purpose: the JSON wrapper around it cannot be unit tested, since
     * {@code org.json} is an Android class with no real implementation on the JVM.
     */
    static String buildBatchUserMessage(List<String> texts) {
        StringBuilder user = new StringBuilder();

        for (int i = 0; i < texts.size(); i++) {
            if (i > 0) {
                user.append('\n');
            }

            // The numbered format is one line per cue, so flatten any multi line cue.
            user.append('[').append(i + 1).append("] ").append(texts.get(i).replace('\n', ' '));
        }

        return user.toString();
    }

    /**
     * One entry per requested line. Unparsable answers simply stay null.
     */
    static List<String> parseBatch(String responseBody, int size) {
        List<String> result = new ArrayList<>(Collections.nCopies(size, (String) null));

        if (responseBody == null) {
            return result;
        }

        for (String line : responseBody.replace("```", "").split("\n")) {
            Matcher matcher = BATCH_LINE.matcher(line.trim());

            if (!matcher.matches()) {
                continue;
            }

            int index = Integer.parseInt(matcher.group(1)) - 1;

            if (index >= 0 && index < size) {
                result.set(index, sanitize(matcher.group(2)));
            }
        }

        return result;
    }

    static String parse(String responseBody) {
        if (responseBody == null) {
            return null;
        }

        try {
            JSONArray choices = new JSONObject(responseBody).optJSONArray("choices");

            if (choices == null || choices.length() == 0) {
                return null;
            }

            JSONObject message = choices.getJSONObject(0).optJSONObject("message");

            return message == null || message.isNull("content")
                    ? null : sanitize(message.optString("content", null));
        } catch (JSONException e) {
            Log.e(TAG, "parse failed: " + e.getMessage());
            return null;
        }
    }

    static String sanitize(String text) {
        if (text == null) {
            return null;
        }

        String result = text.trim();

        if (result.contains("```")) { // some models wrap the answer in a code block
            result = result.replace("```", "").trim();
        }

        if (result.length() > 1 && result.startsWith("\"") && result.endsWith("\"")) {
            result = result.substring(1, result.length() - 1).trim();
        }

        return result.isEmpty() ? null : result;
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
