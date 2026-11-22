/*
 * SPDX-FileCopyrightText: oddlyspaced
 * SPDX-License-Identifier: Apache-2.0
 */

package org.derpfest.summarizer.model;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.MainThread;
import androidx.annotation.Nullable;

import org.derpfest.summarizer.R;
import org.derpfest.summarizer.summary.SummaryEngine;
import org.json.JSONException;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Keeps track of the model catalog, which model is selected, what is installed on disk and
 * the state of any running download. All listeners are called on the main thread.
 */
public final class ModelRepository {
    private static final String TAG = "SummarizerModels";

    static final String CATALOG_URL = "https://raw.githubusercontent.com/"
            + "derpfest-lemonadep-oddlyspaced/android_packages_apps_DerpSummarizer/17/models.json";

    private static final String PREFS = "models";
    private static final String KEY_SELECTED = "selected_model";
    private static final String KEY_WIFI_ONLY = "wifi_only";
    private static final String KEY_CATALOG = "catalog_json";
    private static final String KEY_LAST_CHECK = "last_check";
    private static final String KEY_INSTALLED_PREFIX = "installed_version_";
    private static final String KEY_LICENSE_PREFIX = "license_accepted_";

    public enum Status { IDLE, DOWNLOADING, VERIFYING, FAILED }

    /** Snapshot of the download state. */
    public static final class DownloadState {
        public final Status status;
        @Nullable public final String modelId;
        public final long downloadedBytes;
        public final long totalBytes;
        @Nullable public final String error;

        DownloadState(Status status, @Nullable String modelId, long downloadedBytes,
                long totalBytes, @Nullable String error) {
            this.status = status;
            this.modelId = modelId;
            this.downloadedBytes = downloadedBytes;
            this.totalBytes = totalBytes;
            this.error = error;
        }
    }

    /** Notified whenever anything shown in the settings screen changes. */
    public interface Listener {
        void onModelsChanged();
    }

    /** Result of a catalog refresh. */
    public interface CheckCallback {
        void onChecked(boolean success, @Nullable String error);
    }

    private static ModelRepository sInstance;

    private final Context mContext;
    private final SharedPreferences mPrefs;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mNetworkExecutor = Executors.newSingleThreadExecutor();
    private final CopyOnWriteArrayList<Listener> mListeners = new CopyOnWriteArrayList<>();

    private ModelCatalog mCatalog;
    private volatile DownloadState mDownloadState =
            new DownloadState(Status.IDLE, null, 0, 0, null);

    public static synchronized ModelRepository get(Context context) {
        if (sInstance == null) {
            sInstance = new ModelRepository(context.getApplicationContext());
        }
        return sInstance;
    }

    private ModelRepository(Context context) {
        mContext = context;
        mPrefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        mCatalog = loadCatalog();
    }

    private ModelCatalog loadCatalog() {
        String cached = mPrefs.getString(KEY_CATALOG, null);
        if (cached != null) {
            try {
                return ModelCatalog.parse(cached);
            } catch (JSONException e) {
                Log.w(TAG, "Ignoring bad cached catalog", e);
            }
        }
        try (InputStream in = mContext.getResources().openRawResource(R.raw.models)) {
            return ModelCatalog.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) {
            throw new IllegalStateException("Bundled model catalog is broken", e);
        }
    }

    public synchronized ModelCatalog getCatalog() {
        return mCatalog;
    }

    public ModelInfo getSelectedModel() {
        ModelCatalog catalog = getCatalog();
        ModelInfo model = catalog.find(mPrefs.getString(KEY_SELECTED, null));
        return model != null ? model : catalog.defaultModel();
    }

    public void setSelectedModel(String id) {
        mPrefs.edit().putString(KEY_SELECTED, id).apply();
        notifyChanged();
    }

    public boolean isWifiOnly() {
        return mPrefs.getBoolean(KEY_WIFI_ONLY, true);
    }

    public void setWifiOnly(boolean wifiOnly) {
        mPrefs.edit().putBoolean(KEY_WIFI_ONLY, wifiOnly).apply();
    }

    /** Apache models are accepted by shipping them. Others wait for an explicit choice. */
    public boolean isLicenseAccepted(ModelInfo model) {
        return !model.requiresLicenseAcceptance()
                || mPrefs.getBoolean(KEY_LICENSE_PREFIX + model.id, false);
    }

    public void acceptLicense(ModelInfo model) {
        mPrefs.edit().putBoolean(KEY_LICENSE_PREFIX + model.id, true).apply();
    }

    public long getLastCheckTime() {
        return mPrefs.getLong(KEY_LAST_CHECK, 0);
    }

    File modelDir() {
        File dir = new File(mContext.getFilesDir(), "models");
        dir.mkdirs();
        return dir;
    }

    File modelFile(ModelInfo model) {
        return new File(modelDir(), model.id + ".gguf");
    }

    File partFile(ModelInfo model) {
        return new File(modelDir(), model.id + ".gguf.part");
    }

    @Nullable
    public String getInstalledVersion(ModelInfo model) {
        String version = mPrefs.getString(KEY_INSTALLED_PREFIX + model.id, null);
        return version != null && modelFile(model).isFile() ? version : null;
    }

    public boolean isInstalled(ModelInfo model) {
        return getInstalledVersion(model) != null;
    }

    public boolean isUpdateAvailable(ModelInfo model) {
        String installed = getInstalledVersion(model);
        return installed != null && !installed.equals(model.version);
    }

    /** The file summaries should use right now, or null if the selected model isn't installed. */
    @Nullable
    public File getUsableModelFile() {
        ModelInfo model = getSelectedModel();
        return isInstalled(model) ? modelFile(model) : null;
    }

    public long getInstalledSize(ModelInfo model) {
        File file = modelFile(model);
        return isInstalled(model) ? file.length() : 0;
    }

    public DownloadState getDownloadState() {
        return mDownloadState;
    }

    public boolean isDownloading() {
        Status status = mDownloadState.status;
        return status == Status.DOWNLOADING || status == Status.VERIFYING;
    }

    /** Downloads (or updates) the selected model in a foreground service. */
    public void startDownload() {
        if (isDownloading()) return;
        ModelInfo model = getSelectedModel();
        updateDownloadState(new DownloadState(Status.DOWNLOADING, model.id, 0, model.size, null));
        Intent intent = new Intent(mContext, ModelDownloadService.class)
                .setAction(ModelDownloadService.ACTION_START)
                .putExtra(ModelDownloadService.EXTRA_MODEL_ID, model.id);
        mContext.startForegroundService(intent);
    }

    public void cancelDownload() {
        mContext.startService(new Intent(mContext, ModelDownloadService.class)
                .setAction(ModelDownloadService.ACTION_CANCEL));
    }

    /** Removes the model from disk. Summaries stop until a model is downloaded again. */
    public void delete(ModelInfo model) {
        SummaryEngine.get(mContext).unload();
        modelFile(model).delete();
        partFile(model).delete();
        mPrefs.edit().remove(KEY_INSTALLED_PREFIX + model.id).apply();
        notifyChanged();
    }

    /** Fetches the latest catalog from GitHub. */
    public void checkForUpdates(@Nullable CheckCallback callback) {
        mNetworkExecutor.execute(() -> {
            String error = null;
            try {
                String text = fetch(CATALOG_URL);
                ModelCatalog catalog = ModelCatalog.parse(text);
                synchronized (this) {
                    mCatalog = catalog;
                }
                mPrefs.edit()
                        .putString(KEY_CATALOG, text)
                        .putLong(KEY_LAST_CHECK, System.currentTimeMillis())
                        .apply();
            } catch (IOException | JSONException e) {
                Log.w(TAG, "Catalog check failed", e);
                error = e.getMessage();
            }
            final String result = error;
            mMainHandler.post(() -> {
                notifyChanged();
                if (callback != null) callback.onChecked(result == null, result);
            });
        });
    }

    private static String fetch(String url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(15_000);
        connection.setUseCaches(false);
        try {
            int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) throw new IOException("HTTP " + code);
            try (InputStream in = connection.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                in.transferTo(out);
                return out.toString(StandardCharsets.UTF_8);
            }
        } finally {
            connection.disconnect();
        }
    }

    // Called by ModelDownloadService.

    void updateDownloadState(DownloadState state) {
        mDownloadState = state;
        notifyChanged();
    }

    void markInstalled(ModelInfo model) {
        SharedPreferences.Editor editor = mPrefs.edit()
                .putString(KEY_INSTALLED_PREFIX + model.id, model.version);
        // Keep a single model on disk.
        for (ModelInfo other : getCatalog().models) {
            if (other.id.equals(model.id)) continue;
            modelFile(other).delete();
            partFile(other).delete();
            editor.remove(KEY_INSTALLED_PREFIX + other.id);
        }
        editor.apply();
        SummaryEngine.get(mContext).unload();
    }

    public void addListener(Listener listener) {
        mListeners.add(listener);
    }

    public void removeListener(Listener listener) {
        mListeners.remove(listener);
    }

    private void notifyChanged() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mMainHandler.post(this::notifyChanged);
            return;
        }
        dispatch();
    }

    @MainThread
    private void dispatch() {
        for (Listener listener : mListeners) {
            listener.onModelsChanged();
        }
    }
}
