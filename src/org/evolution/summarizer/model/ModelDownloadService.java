/*
 * SPDX-FileCopyrightText: oddlyspaced
 * SPDX-License-Identifier: Apache-2.0
 */

package org.evolution.summarizer.model;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import androidx.annotation.Nullable;

import org.evolution.summarizer.R;
import org.evolution.summarizer.model.ModelRepository.DownloadState;
import org.evolution.summarizer.model.ModelRepository.Status;
import org.evolution.summarizer.settings.ModelSettingsActivity;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Downloads a model file in the foreground, resuming partial downloads when possible. */
public class ModelDownloadService extends Service {
    private static final String TAG = "SummarizerDownload";

    static final String ACTION_START = "org.evolution.summarizer.action.DOWNLOAD";
    static final String ACTION_CANCEL = "org.evolution.summarizer.action.CANCEL_DOWNLOAD";
    static final String EXTRA_MODEL_ID = "model_id";

    private static final String CHANNEL_ID = "model_download";
    private static final int NOTIFICATION_ID = 1;
    private static final long PROGRESS_INTERVAL_MS = 500;

    private ModelRepository mRepository;
    private NotificationManager mNotificationManager;
    private Thread mWorker;
    private volatile boolean mCancelled;

    @Override
    public void onCreate() {
        super.onCreate();
        mRepository = ModelRepository.get(this);
        mNotificationManager = getSystemService(NotificationManager.class);
        mNotificationManager.createNotificationChannel(new NotificationChannel(CHANNEL_ID,
                getString(R.string.download_channel_name), NotificationManager.IMPORTANCE_LOW));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_CANCEL.equals(action)) {
            mCancelled = true;
            if (mWorker != null) {
                mWorker.interrupt();
            } else {
                stopSelf();
            }
            return START_NOT_STICKY;
        }

        ModelInfo model = mRepository.getCatalog().find(
                intent != null ? intent.getStringExtra(EXTRA_MODEL_ID) : null);
        if (model == null || mWorker != null) {
            if (mWorker == null) stopSelf();
            return START_NOT_STICKY;
        }

        startForeground(NOTIFICATION_ID, buildNotification(model, 0, model.size, true),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        mCancelled = false;
        mWorker = new Thread(() -> run(model), "ModelDownload");
        mWorker.start();
        return START_NOT_STICKY;
    }

    private void run(ModelInfo model) {
        PowerManager.WakeLock wakeLock = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG);
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire(60 * 60 * 1000L);
        String error = null;
        try {
            if (mRepository.isWifiOnly() && getSystemService(ConnectivityManager.class)
                    .isActiveNetworkMetered()) {
                throw new IOException(getString(R.string.download_error_metered));
            }
            File part = mRepository.partFile(model);
            download(model, part);
            mRepository.updateDownloadState(
                    new DownloadState(Status.VERIFYING, model.id, model.size, model.size, null));
            if (!model.sha256.equals(sha256(part))) {
                part.delete();
                throw new IOException(getString(R.string.download_error_checksum));
            }
            File target = mRepository.modelFile(model);
            if (!part.renameTo(target)) throw new IOException("rename failed");
            mRepository.markInstalled(model);
        } catch (InterruptedIOException e) {
            error = mCancelled ? null : e.getMessage();
        } catch (IOException | NoSuchAlgorithmException e) {
            Log.w(TAG, "Download failed", e);
            error = e.getMessage();
        } finally {
            wakeLock.release();
        }

        if (error != null) {
            mRepository.updateDownloadState(
                    new DownloadState(Status.FAILED, model.id, 0, model.size, error));
        } else {
            mRepository.updateDownloadState(new DownloadState(Status.IDLE, null, 0, 0, null));
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void download(ModelInfo model, File part) throws IOException {
        long existing = part.isFile() ? part.length() : 0;
        if (existing >= model.size) {
            return;
        }
        HttpURLConnection connection = (HttpURLConnection) new URL(model.url).openConnection();
        connection.setConnectTimeout(20_000);
        connection.setReadTimeout(30_000);
        connection.setInstanceFollowRedirects(true);
        if (existing > 0) connection.setRequestProperty("Range", "bytes=" + existing + "-");
        try {
            int code = connection.getResponseCode();
            boolean append = code == HttpURLConnection.HTTP_PARTIAL;
            if (!append && code != HttpURLConnection.HTTP_OK) throw new IOException("HTTP " + code);
            if (!append) existing = 0;

            long done = existing;
            long lastUpdate = 0;
            byte[] buffer = new byte[256 * 1024];
            try (InputStream in = connection.getInputStream();
                    FileOutputStream out = new FileOutputStream(part, append)) {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    if (mCancelled || Thread.interrupted()) {
                        throw new InterruptedIOException("cancelled");
                    }
                    out.write(buffer, 0, read);
                    done += read;
                    long now = System.currentTimeMillis();
                    if (now - lastUpdate >= PROGRESS_INTERVAL_MS) {
                        lastUpdate = now;
                        mRepository.updateDownloadState(new DownloadState(
                                Status.DOWNLOADING, model.id, done, model.size, null));
                        mNotificationManager.notify(NOTIFICATION_ID,
                                buildNotification(model, done, model.size, false));
                    }
                }
                out.getFD().sync();
            }
            if (done != model.size) throw new IOException("incomplete download");
        } finally {
            connection.disconnect();
        }
    }

    private static String sha256(File file) throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[1024 * 1024];
        try (FileInputStream in = new FileInputStream(file)) {
            int read;
            while ((read = in.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private Notification buildNotification(ModelInfo model, long done, long total,
            boolean indeterminate) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, ModelSettingsActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent cancel = PendingIntent.getService(this, 1,
                new Intent(this, ModelDownloadService.class).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE);
        int percent = total > 0 ? (int) (done * 100 / total) : 0;
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(getString(R.string.download_notification_title, model.name))
                .setContentText(getString(R.string.download_notification_progress, percent))
                .setProgress(100, percent, indeterminate)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null,
                        getString(android.R.string.cancel), cancel).build())
                .build();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
