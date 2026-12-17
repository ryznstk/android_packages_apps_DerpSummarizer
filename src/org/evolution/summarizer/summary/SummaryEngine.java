/*
 * SPDX-FileCopyrightText: oddlyspaced
 * SPDX-License-Identifier: Apache-2.0
 */

package org.evolution.summarizer.summary;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import org.evolution.summarizer.llm.NativeSummarizer;
import org.evolution.summarizer.model.ModelRepository;

import java.io.File;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Runs summaries on a single background thread. The model is loaded on first use and
 * released after a period of inactivity so it doesn't hold memory all the time.
 */
public final class SummaryEngine {
    private static final String TAG = "SummaryEngine";

    /** Performance cores on Snapdragon 888 class SoCs (1x X1 + 3x A78). */
    private static final int THREADS = 4;
    private static final int MAX_TOKENS = 48;
    private static final int MAX_SUMMARY_CHARS = 220;
    private static final long IDLE_UNLOAD_SECONDS = 120;

    private static final String INSTRUCTIONS = "Summarize these messages I received, in one "
            + "short sentence of at most 20 words. Refer to me as \"you\". Keep the important "
            + "details: requests, plans, times and places. Reply with only the summary.";

    private static SummaryEngine sInstance;

    private final ModelRepository mModels;
    private final ScheduledExecutorService mExecutor =
            Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "SummaryEngine"));

    // Only touched on mExecutor.
    @Nullable private NativeSummarizer mSummarizer;
    @Nullable private File mLoadedFile;
    @Nullable private ScheduledFuture<?> mUnloadFuture;

    public static synchronized SummaryEngine get(Context context) {
        if (sInstance == null) {
            sInstance = new SummaryEngine(context.getApplicationContext());
        }
        return sInstance;
    }

    private SummaryEngine(Context context) {
        mModels = ModelRepository.get(context);
    }

    /** True when a model is installed and summaries can be produced. */
    public boolean isAvailable() {
        return mModels.getUsableModelFile() != null;
    }

    /** Callback for {@link #summarize}. */
    public interface Callback {
        void onSummary(@Nullable String summary);
    }

    /** Queues a summary of |transcript|; the callback runs on the engine thread. */
    public void summarize(String transcript, Callback callback) {
        mExecutor.execute(() -> callback.onSummary(summarizeNow(transcript)));
    }

    /** Releases the loaded model, if any. */
    public void unload() {
        mExecutor.execute(this::release);
    }

    @WorkerThread
    @Nullable
    private String summarizeNow(String transcript) {
        File file = mModels.getUsableModelFile();
        if (file == null) {
            release();
            return null;
        }
        if (mSummarizer == null || !file.equals(mLoadedFile)) {
            release();
            long start = SystemClock.elapsedRealtime();
            mSummarizer = NativeSummarizer.load(file.getPath(), THREADS);
            if (mSummarizer == null) {
                Log.w(TAG, "Failed to load " + file);
                return null;
            }
            mLoadedFile = file;
            Log.i(TAG, "Loaded model in " + (SystemClock.elapsedRealtime() - start) + "ms");
        }

        long start = SystemClock.elapsedRealtime();
        String user = INSTRUCTIONS + "\n\n\"\"\"\n" + transcript + "\"\"\"";
        String raw = mSummarizer.generate("", user, MAX_TOKENS);
        Log.i(TAG, "Summary took " + (SystemClock.elapsedRealtime() - start) + "ms");
        scheduleUnload();
        return clean(raw);
    }

    private void scheduleUnload() {
        if (mUnloadFuture != null) mUnloadFuture.cancel(false);
        mUnloadFuture = mExecutor.schedule(this::release, IDLE_UNLOAD_SECONDS, TimeUnit.SECONDS);
    }

    private void release() {
        if (mUnloadFuture != null) {
            mUnloadFuture.cancel(false);
            mUnloadFuture = null;
        }
        if (mSummarizer != null) {
            mSummarizer.close();
            mSummarizer = null;
            mLoadedFile = null;
        }
    }

    /** Trims model output down to a single clean line. */
    @Nullable
    static String clean(@Nullable String raw) {
        if (raw == null) return null;
        String text = raw.trim();
        int newline = text.indexOf('\n');
        if (newline > 0) text = text.substring(0, newline).trim();
        if (text.toLowerCase().startsWith("summary:")) text = text.substring(8).trim();
        if (text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"")) {
            text = text.substring(1, text.length() - 1).trim();
        }
        if (text.length() > MAX_SUMMARY_CHARS) {
            text = text.substring(0, MAX_SUMMARY_CHARS).trim() + "…";
        }
        return text.isEmpty() ? null : text;
    }
}
