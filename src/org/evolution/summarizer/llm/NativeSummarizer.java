/*
 * SPDX-FileCopyrightText: oddlyspaced
 * SPDX-License-Identifier: Apache-2.0
 */

package org.evolution.summarizer.llm;

import androidx.annotation.Nullable;

import java.io.Closeable;

/** Thin wrapper around a llama.cpp model loaded in native code. Not thread safe. */
public final class NativeSummarizer implements Closeable {

    static {
        System.loadLibrary("evosummarizer_jni");
    }

    private long mHandle;

    private NativeSummarizer(long handle) {
        mHandle = handle;
    }

    /** Loads a GGUF model. Returns null if the file can't be loaded. */
    @Nullable
    public static NativeSummarizer load(String path, int threads) {
        long handle = nativeLoad(path, threads);
        return handle == 0 ? null : new NativeSummarizer(handle);
    }

    /** Runs one greedy generation. Returns null on failure. */
    @Nullable
    public synchronized String generate(String system, String user, int maxTokens) {
        if (mHandle == 0) return null;
        return nativeGenerate(mHandle, system, user, maxTokens);
    }

    @Override
    public synchronized void close() {
        if (mHandle != 0) {
            nativeFree(mHandle);
            mHandle = 0;
        }
    }

    private static native long nativeLoad(String path, int threads);

    private static native String nativeGenerate(long handle, String system, String user,
            int maxTokens);

    private static native void nativeFree(long handle);
}
