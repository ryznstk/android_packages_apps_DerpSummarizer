/*
 * SPDX-FileCopyrightText: The Android Open Source Project
 * SPDX-FileCopyrightText: oddlyspaced
 * SPDX-License-Identifier: Apache-2.0
 */

package org.evolution.summarizer.notification;

import static android.content.pm.PackageManager.FEATURE_WATCH;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.app.INotificationManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.Trace;
import android.os.UserHandle;
import android.service.notification.Adjustment;
import android.service.notification.NotificationAssistantService;
import android.service.notification.NotificationStats;
import android.service.notification.StatusBarNotification;
import android.util.ArrayMap;
import android.util.Log;
import android.view.textclassifier.TextClassificationManager;
import android.view.textclassifier.TextClassifier;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.android.textclassifier.notification.SmartSuggestions;
import com.android.textclassifier.notification.SmartSuggestionsHelper;

import org.evolution.summarizer.summary.ConversationFormatter;
import org.evolution.summarizer.summary.SummaryEngine;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Notification assistant that keeps what ExtServices provides (smart replies and actions,
 * OTP detection) and adds on-device summaries of long messages and group conversations.
 *
 * Based on android.ext.services.notification.Assistant.
 */
@SuppressLint("OverrideAbstract")
public class SummarizerAssistant extends NotificationAssistantService {
    private static final String TAG = "SummarizerAssistant";
    private static final int MAX_QUEUED_ML_JOBS = 20;
    private static final boolean DEBUG = Log.isLoggable(TAG, Log.DEBUG);

    // SBN key : entry
    protected ArrayMap<String, NotificationEntry> mLiveNotifications = new ArrayMap<>();

    protected boolean mIsWatch;
    protected boolean mIsLowRamDevice;
    protected Context mContext;
    protected PackageManager mPm;

    protected final ExecutorService mSingleThreadExecutor = Executors.newSingleThreadExecutor();
    // Using newFixedThreadPool because that returns a ThreadPoolExecutor, allowing us to access
    // the queue of jobs
    private final ThreadPoolExecutor mMachineLearningExecutor =
            (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
    protected AssistantSettings.Factory mSettingsFactory = AssistantSettings.FACTORY;
    protected AssistantSettings mSettings;
    protected SmsHelper mSmsHelper;
    protected SmartSuggestionsHelper mSmartSuggestionsHelper;
    protected TextClassifier mTc;

    private INotificationManager mNoMan;
    private NotificationManager mNotificationManager;
    private SummaryEngine mSummaryEngine;
    // Latest summary request per notification key, so stale results are dropped.
    private final Map<String, Long> mSummaryRequests = new ConcurrentHashMap<>();
    // Keys that currently carry a summary from us.
    private final Map<String, Boolean> mSummarizedKeys = new ConcurrentHashMap<>();
    private final AtomicLong mSummarySequence = new AtomicLong();

    @Override
    public void onCreate() {
        super.onCreate();
        mContext = this;
        mPm = getPackageManager();
        mSettings = mSettingsFactory.createAndRegister();
        mSmartSuggestionsHelper = new SmartSuggestionsHelper(this, mSettings);
        mSmsHelper = new SmsHelper(this);
        mSmsHelper.initialize();
        mIsLowRamDevice = getSystemService(ActivityManager.class).isLowRamDevice();
        mIsWatch = mPm.hasSystemFeature(FEATURE_WATCH);
        mTc = getSystemService(TextClassificationManager.class).getTextClassifier();

        mNoMan = INotificationManager.Stub.asInterface(
                ServiceManager.getService(Context.NOTIFICATION_SERVICE));
        mNotificationManager = getSystemService(NotificationManager.class);
        mSummaryEngine = SummaryEngine.get(this);
    }

    @Override
    public void onDestroy() {
        if (mSmsHelper != null) {
            mSmsHelper.destroy();
        }
        super.onDestroy();
    }

    @Override
    public Adjustment onNotificationEnqueued(@NonNull StatusBarNotification sbn) {
        // we use the version with channel, so this is never called.
        return null;
    }

    @Override
    public Adjustment onNotificationEnqueued(@NonNull StatusBarNotification sbn,
            @NonNull NotificationChannel channel) {
        if (DEBUG) Log.i(TAG, "ENQUEUED " + sbn.getKey() + " on " + channel.getId());
        if (!isForCurrentUser(sbn)) {
            return null;
        }

        boolean clearSummary = requestSummary(sbn);

        final boolean shouldCheckForOtp =
                Objects.equals(sbn.getPackageName(), mSmsHelper.getDefaultSmsPackage())
                && NotificationOtpDetectionHelper.shouldCheckForOtp(sbn.getNotification());
        boolean foundOtpWithRegex = shouldCheckForOtp
                && NotificationOtpDetectionHelper.containsOtp(sbn.getNotification(), true, null);
        Adjustment earlyReturn = null;
        if (foundOtpWithRegex || clearSummary) {
            earlyReturn = createNotificationAdjustment(sbn, null, null,
                    foundOtpWithRegex ? Boolean.TRUE : null);
            if (clearSummary) {
                earlyReturn.getSignals().putString(Adjustment.KEY_SUMMARIZATION, null);
            }
        }

        if (mMachineLearningExecutor.getQueue().size() >= MAX_QUEUED_ML_JOBS) {
            return earlyReturn;
        }

        mMachineLearningExecutor.submit(() -> {
            Boolean containsOtp = null;
            if (shouldCheckForOtp && !mIsLowRamDevice && !mIsWatch) {
                // Second pass with the text classifier to detect languages and drop false
                // positives from the regex.
                containsOtp = containsOtp(sbn);
            }

            // If we found an otp (and didn't already send an adjustment), send one early
            if (Boolean.TRUE.equals(containsOtp) && !foundOtpWithRegex) {
                adjustNotificationIfNotNull(
                        createNotificationAdjustment(sbn, null, null, true));
            }

            SmartSuggestions suggestions = getSmartSuggestion(sbn);
            adjustNotificationIfNotNull(createNotificationAdjustment(
                    sbn,
                    new ArrayList<>(suggestions.getActions()),
                    new ArrayList<>(suggestions.getReplies()),
                    containsOtp));
        });

        return earlyReturn;
    }

    /**
     * Starts an asynchronous summary for |sbn| if it qualifies. Returns true when an older
     * summary for the same key should be cleared right away because the content changed.
     */
    private boolean requestSummary(StatusBarNotification sbn) {
        final String key = sbn.getKey();
        boolean hadSummary = mSummarizedKeys.containsKey(key);
        String transcript = null;
        if (mSummaryEngine.isAvailable() && isSummarizationAllowed(sbn)) {
            transcript = ConversationFormatter.format(sbn.getNotification());
        }
        if (transcript == null) {
            mSummaryRequests.remove(key);
            if (hadSummary) mSummarizedKeys.remove(key);
            return hadSummary;
        }

        final long request = mSummarySequence.incrementAndGet();
        mSummaryRequests.put(key, request);
        mSummaryEngine.summarize(transcript, summary -> {
            Long latest = mSummaryRequests.get(key);
            if (latest == null || latest != request) return;
            mSummaryRequests.remove(key);
            if (summary == null) return;
            Bundle signals = new Bundle();
            signals.putString(Adjustment.KEY_SUMMARIZATION, summary);
            adjustNotification(new Adjustment(sbn.getPackageName(), key, signals, "",
                    sbn.getUser().getIdentifier()));
            mSummarizedKeys.put(key, Boolean.TRUE);
        });
        return hadSummary;
    }

    private boolean isSummarizationAllowed(StatusBarNotification sbn) {
        try {
            List<String> allowed = mNotificationManager.getAllowedAssistantAdjustments();
            if (!allowed.contains(Adjustment.KEY_SUMMARIZATION)) return false;
            return mNoMan.isAdjustmentSupportedForPackage(sbn.getUserId(),
                    Adjustment.KEY_SUMMARIZATION, sbn.getPackageName());
        } catch (RemoteException | SecurityException e) {
            Log.w(TAG, "Unable to query summary settings", e);
            return false;
        }
    }

    private SmartSuggestions getSmartSuggestion(@NonNull StatusBarNotification sbn) {
        SmartSuggestions suggestions;
        Trace.beginSection(TAG + "_SmartSuggestions");
        try {
            suggestions = mSmartSuggestionsHelper.onNotificationEnqueued(sbn);
        } finally {
            Trace.endSection();
        }
        if (DEBUG) {
            Log.d(TAG, String.format(
                    "Creating Adjustment for %s, with %d actions, and %d replies.",
                    sbn.getKey(),
                    suggestions.getActions().size(),
                    suggestions.getReplies().size()));
        }
        return suggestions;
    }

    private boolean containsOtp(@NonNull StatusBarNotification sbn) {
        Trace.beginSection(TAG + "_RegexWithTc");
        try {
            return NotificationOtpDetectionHelper.containsOtp(sbn.getNotification(), true, mTc);
        } finally {
            Trace.endSection();
        }
    }

    private void adjustNotificationIfNotNull(@Nullable Adjustment adjustment) {
        if (adjustment != null) {
            adjustNotification(adjustment);
        }
    }

    /** A convenience helper for creating an adjustment for an SBN. */
    protected Adjustment createNotificationAdjustment(
            StatusBarNotification sbn,
            ArrayList<Notification.Action> smartActions,
            ArrayList<CharSequence> smartReplies,
            Boolean hasSensitiveContent) {
        Bundle signals = new Bundle();

        if (smartActions != null && !smartActions.isEmpty()) {
            signals.putParcelableArrayList(Adjustment.KEY_CONTEXTUAL_ACTIONS, smartActions);
        }
        if (smartReplies != null && !smartReplies.isEmpty()) {
            signals.putCharSequenceArrayList(Adjustment.KEY_TEXT_REPLIES, smartReplies);
        }

        if (hasSensitiveContent != null) {
            signals.putBoolean(Adjustment.KEY_SENSITIVE_CONTENT, hasSensitiveContent);
        }

        return new Adjustment(sbn.getPackageName(), sbn.getKey(), signals, "",
                sbn.getUser().getIdentifier());
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn, RankingMap rankingMap) {
        if (DEBUG) Log.i(TAG, "POSTED " + sbn.getKey());
        try {
            if (!isForCurrentUser(sbn)) {
                return;
            }
            Ranking ranking = new Ranking();
            boolean found = rankingMap.getRanking(sbn.getKey(), ranking);
            if (found && ranking.getChannel() != null) {
                NotificationEntry entry = new NotificationEntry(this, mPm,
                        sbn, ranking.getChannel(), mSmsHelper);
                mLiveNotifications.put(sbn.getKey(), entry);
            }
        } catch (Throwable e) {
            Log.e(TAG, "Error occurred processing post", e);
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn, RankingMap rankingMap,
            NotificationStats stats, int reason) {
        try {
            if (!isForCurrentUser(sbn)) {
                return;
            }
            mLiveNotifications.remove(sbn.getKey());
            mSummaryRequests.remove(sbn.getKey());
            mSummarizedKeys.remove(sbn.getKey());
        } catch (Throwable e) {
            Log.e(TAG, "Error occurred processing removal of " + sbn.getKey(), e);
        }
    }

    @Override
    public void onNotificationSnoozedUntilContext(@NonNull StatusBarNotification sbn,
            @NonNull String snoozeCriterionId) {
    }

    @Override
    public void onNotificationsSeen(@NonNull List<String> keys) {
    }

    @Override
    public void onNotificationExpansionChanged(@NonNull String key, boolean isUserAction,
            boolean isExpanded) {
        NotificationEntry entry = mLiveNotifications.get(key);
        if (entry != null) {
            mSingleThreadExecutor.submit(
                    () -> mSmartSuggestionsHelper.onNotificationExpansionChanged(
                            entry.getSbn(), isExpanded));
        }
    }

    @Override
    public void onNotificationDirectReplied(@NonNull String key) {
        mSingleThreadExecutor.submit(
                () -> mSmartSuggestionsHelper.onNotificationDirectReplied(key));
    }

    @Override
    public void onSuggestedReplySent(@NonNull String key, @NonNull CharSequence reply,
            int source) {
        mSingleThreadExecutor.submit(
                () -> mSmartSuggestionsHelper.onSuggestedReplySent(key, reply, source));
    }

    @Override
    public void onActionInvoked(@NonNull String key, @NonNull Notification.Action action,
            int source) {
        mSingleThreadExecutor.submit(
                () -> mSmartSuggestionsHelper.onActionClicked(key, action, source));
    }

    @Override
    public void onListenerConnected() {
        if (DEBUG) Log.i(TAG, "Connected");
        setAdjustmentTypeSupportedState(Adjustment.KEY_SUMMARIZATION, true);
    }

    @Override
    public void onListenerDisconnected() {
    }

    private boolean isForCurrentUser(StatusBarNotification sbn) {
        return sbn != null && sbn.getUserId() == UserHandle.myUserId();
    }
}
