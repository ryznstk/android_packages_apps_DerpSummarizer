/*
 * SPDX-FileCopyrightText: oddlyspaced
 * SPDX-License-Identifier: Apache-2.0
 */

package org.derpfest.summarizer.settings;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.format.DateUtils;
import android.text.format.Formatter;
import android.widget.Toast;

import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.SwitchPreferenceCompat;

import org.derpfest.summarizer.AssistantActivation;
import org.derpfest.summarizer.R;
import org.derpfest.summarizer.model.ModelInfo;
import org.derpfest.summarizer.model.ModelRepository;
import org.derpfest.summarizer.model.ModelRepository.DownloadState;
import org.derpfest.summarizer.model.ModelRepository.Status;
import org.derpfest.summarizer.summary.SummaryEngine;

import java.util.List;

/** Shows the model state and lets the user download, update, redownload or delete it. */
public class ModelSettingsFragment extends PreferenceFragmentCompat
        implements ModelRepository.Listener {

    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private ModelRepository mRepository;
    private Preference mAssistantStatus;
    private ListPreference mModelSelect;
    private Preference mModelStatus;
    private Preference mDownload;
    private Preference mDelete;
    private Preference mCheckUpdates;
    private SwitchPreferenceCompat mWifiOnly;
    private Preference mTrySummary;
    private boolean mChecking;

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        setPreferencesFromResource(R.xml.model_settings, rootKey);
        mRepository = ModelRepository.get(requireContext());

        mAssistantStatus = findPreference("assistant_status");
        mModelSelect = findPreference("model_select");
        mModelStatus = findPreference("model_status");
        mDownload = findPreference("model_download");
        mDelete = findPreference("model_delete");
        mCheckUpdates = findPreference("check_updates");
        mWifiOnly = findPreference("wifi_only");
        mTrySummary = findPreference("try_summary");

        mAssistantStatus.setOnPreferenceClickListener(p -> {
            if (!AssistantActivation.isActive(requireContext())) {
                AssistantActivation.activate(requireContext());
                update();
            }
            return true;
        });
        mModelSelect.setOnPreferenceChangeListener((p, value) -> {
            mRepository.setSelectedModel((String) value);
            return true;
        });
        mDownload.setOnPreferenceClickListener(p -> {
            onDownloadClicked();
            return true;
        });
        mDelete.setOnPreferenceClickListener(p -> {
            confirmDelete();
            return true;
        });
        mCheckUpdates.setOnPreferenceClickListener(p -> {
            checkForUpdates();
            return true;
        });
        mWifiOnly.setOnPreferenceChangeListener((p, value) -> {
            mRepository.setWifiOnly((Boolean) value);
            return true;
        });
        mTrySummary.setOnPreferenceClickListener(p -> {
            trySummary();
            return true;
        });
    }

    @Override
    public void onResume() {
        super.onResume();
        mRepository.addListener(this);
        update();
    }

    @Override
    public void onPause() {
        mRepository.removeListener(this);
        super.onPause();
    }

    @Override
    public void onModelsChanged() {
        if (isAdded()) update();
    }

    private void update() {
        boolean active = AssistantActivation.isActive(requireContext());
        mAssistantStatus.setSummary(active
                ? R.string.assistant_status_active : R.string.assistant_status_inactive);
        mAssistantStatus.setSelectable(!active);

        List<ModelInfo> models = mRepository.getCatalog().models;
        CharSequence[] names = new CharSequence[models.size()];
        CharSequence[] ids = new CharSequence[models.size()];
        for (int i = 0; i < models.size(); i++) {
            ModelInfo model = models.get(i);
            names[i] = model.name + " · " + size(model.size);
            ids[i] = model.id;
        }
        ModelInfo model = mRepository.getSelectedModel();
        mModelSelect.setEntries(names);
        mModelSelect.setEntryValues(ids);
        mModelSelect.setValue(model.id);
        mModelSelect.setSummary(model.name + (model.description.isEmpty()
                ? "" : " · " + model.description));

        DownloadState state = mRepository.getDownloadState();
        boolean downloading = mRepository.isDownloading() && model.id.equals(state.modelId);
        boolean installed = mRepository.isInstalled(model);
        boolean updateAvailable = mRepository.isUpdateAvailable(model);
        // Switching models is blocked while a download runs.
        mModelSelect.setEnabled(!mRepository.isDownloading());

        mModelStatus.setTitle(model.name);
        if (downloading && state.status == Status.VERIFYING) {
            mModelStatus.setSummary(R.string.model_verifying);
        } else if (downloading) {
            int percent = state.totalBytes > 0
                    ? (int) (state.downloadedBytes * 100 / state.totalBytes) : 0;
            mModelStatus.setSummary(getString(R.string.model_downloading, percent,
                    size(state.downloadedBytes), size(state.totalBytes)));
        } else if (state.status == Status.FAILED && model.id.equals(state.modelId)) {
            mModelStatus.setSummary(getString(R.string.model_failed, state.error));
        } else if (updateAvailable) {
            mModelStatus.setSummary(getString(R.string.model_update_available,
                    mRepository.getInstalledVersion(model), model.version));
        } else if (installed) {
            mModelStatus.setSummary(getString(R.string.model_ready,
                    size(mRepository.getInstalledSize(model)),
                    mRepository.getInstalledVersion(model)));
        } else {
            mModelStatus.setSummary(getString(R.string.model_not_downloaded, size(model.size)));
        }

        if (downloading) {
            mDownload.setTitle(R.string.model_cancel_title);
            mDownload.setSummary(null);
        } else if (updateAvailable) {
            mDownload.setTitle(R.string.model_update_title);
            mDownload.setSummary(getString(R.string.model_download_summary, size(model.size)));
        } else if (installed) {
            mDownload.setTitle(R.string.model_redownload_title);
            mDownload.setSummary(getString(R.string.model_download_summary, size(model.size)));
        } else {
            mDownload.setTitle(R.string.model_download_title);
            mDownload.setSummary(getString(R.string.model_download_summary, size(model.size)));
        }
        mDownload.setEnabled(downloading || !mRepository.isDownloading());

        mDelete.setEnabled(installed && !downloading);
        mDelete.setSummary(installed
                ? getString(R.string.model_delete_summary,
                        size(mRepository.getInstalledSize(model)))
                : null);

        if (mChecking) {
            mCheckUpdates.setSummary(R.string.check_updates_checking);
        } else {
            long last = mRepository.getLastCheckTime();
            mCheckUpdates.setSummary(last == 0 ? getString(R.string.check_updates_never)
                    : getString(R.string.check_updates_last,
                            DateUtils.getRelativeTimeSpanString(last)));
        }
        mCheckUpdates.setEnabled(!mChecking);

        mWifiOnly.setChecked(mRepository.isWifiOnly());
        mTrySummary.setEnabled(installed && !downloading);
    }

    private void onDownloadClicked() {
        ModelInfo model = mRepository.getSelectedModel();
        DownloadState state = mRepository.getDownloadState();
        if (mRepository.isDownloading() && model.id.equals(state.modelId)) {
            mRepository.cancelDownload();
            return;
        }
        if (!mRepository.isLicenseAccepted(model)) {
            confirmLicense(model);
            return;
        }
        startDownload(model);
    }

    private void startDownload(ModelInfo model) {
        if (mRepository.isInstalled(model) && !mRepository.isUpdateAvailable(model)) {
            // Redownload: drop the current copy first so the file is fetched from scratch.
            mRepository.delete(model);
        }
        mRepository.startDownload();
    }

    private void confirmLicense(ModelInfo model) {
        AlertDialog dialog = new AlertDialog.Builder(requireContext())
                .setTitle(getString(R.string.model_license_title, model.name))
                .setMessage(getString(R.string.model_license_message, model.name, model.license))
                .setPositiveButton(R.string.model_license_accept, (d, w) -> {
                    mRepository.acceptLicense(model);
                    startDownload(model);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton(R.string.model_license_view, null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                .setOnClickListener(v -> openLicense(model)));
        dialog.show();
    }

    private void openLicense(ModelInfo model) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(model.licenseUrl)));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(requireContext(), model.licenseUrl, Toast.LENGTH_LONG).show();
        }
    }

    private void confirmDelete() {
        ModelInfo model = mRepository.getSelectedModel();
        new AlertDialog.Builder(requireContext())
                .setMessage(getString(R.string.model_delete_confirm, model.name))
                .setPositiveButton(R.string.model_delete_title,
                        (d, w) -> mRepository.delete(model))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void checkForUpdates() {
        mChecking = true;
        update();
        mRepository.checkForUpdates((success, error) -> {
            mChecking = false;
            if (!isAdded()) return;
            update();
            ModelInfo model = mRepository.getSelectedModel();
            String message;
            if (!success) {
                message = getString(R.string.check_updates_failed, error);
            } else if (mRepository.isUpdateAvailable(model)) {
                message = getString(R.string.check_updates_found);
            } else {
                message = getString(R.string.check_updates_up_to_date);
            }
            Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show();
        });
    }

    private void trySummary() {
        SummaryEngine engine = SummaryEngine.get(requireContext());
        if (!engine.isAvailable()) {
            Toast.makeText(requireContext(), R.string.try_summary_no_model,
                    Toast.LENGTH_SHORT).show();
            return;
        }
        AlertDialog dialog = new AlertDialog.Builder(requireContext())
                .setTitle(R.string.try_summary_title)
                .setMessage(R.string.try_summary_running)
                .setPositiveButton(android.R.string.ok, null)
                .show();
        long start = SystemClock.elapsedRealtime();
        engine.summarize(getString(R.string.try_summary_sample), summary -> mHandler.post(() -> {
            if (!dialog.isShowing()) return;
            float seconds = (SystemClock.elapsedRealtime() - start) / 1000f;
            dialog.setMessage(summary == null ? getString(R.string.try_summary_failed)
                    : getString(R.string.try_summary_result, summary, seconds));
        }));
    }

    private String size(long bytes) {
        return Formatter.formatShortFileSize(requireContext(), bytes);
    }
}
