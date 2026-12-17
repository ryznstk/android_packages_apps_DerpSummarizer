/*
 * SPDX-FileCopyrightText: oddlyspaced
 * SPDX-License-Identifier: Apache-2.0
 */

package org.evolution.summarizer;

import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.evolution.summarizer.notification.SummarizerAssistant;

import java.util.Arrays;

/** Makes this app the system notification assistant. */
public final class AssistantActivation {
    private static final String TAG = "AssistantActivation";
    private static final String PREFS = "activation";
    private static final String KEY_MIGRATED = "migrated_v3";

    // Assistants this app replaces on first run: the stock ExtServices one, and Android
    // System Intelligence from GApps, which only summarizes on Pixel hardware.
    private static final String[] REPLACED_ASSISTANT_PACKAGES = {
            "android.ext.services",
            "com.android.ext.services",
            "com.google.android.ext.services",
            "com.google.android.as",
    };

    private AssistantActivation() {}

    public static ComponentName component(Context context) {
        return new ComponentName(context, SummarizerAssistant.class);
    }

    public static boolean isActive(Context context) {
        ComponentName current = context.getSystemService(NotificationManager.class)
                .getAllowedNotificationAssistant();
        return component(context).equals(current);
    }

    /** @return true when this app is the notification assistant afterwards. */
    public static boolean activate(Context context) {
        try {
            context.getSystemService(NotificationManager.class)
                    .setNotificationAssistantAccessGranted(component(context), true);
        } catch (SecurityException e) {
            Log.e(TAG, "Unable to become the notification assistant", e);
            return false;
        }
        return isActive(context);
    }

    /**
     * Takes over from the stock or GApps assistant, so a GMS build whose config still
     * names Android System Intelligence picks this app up. The preference is recorded
     * only after the grant sticks, or when some other assistant was already chosen.
     * A failed grant is tried again on the next boot and whenever model settings open.
     */
    public static void migrateOnce(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (prefs.getBoolean(KEY_MIGRATED, false)) return;
        if (isActive(context)) {
            prefs.edit().putBoolean(KEY_MIGRATED, true).apply();
            return;
        }
        ComponentName current = context.getSystemService(NotificationManager.class)
                .getAllowedNotificationAssistant();
        if (current != null && !Arrays.asList(REPLACED_ASSISTANT_PACKAGES)
                .contains(current.getPackageName())) {
            prefs.edit().putBoolean(KEY_MIGRATED, true).apply();
            return;
        }
        Log.i(TAG, "Replacing notification assistant " + current);
        if (activate(context)) {
            prefs.edit().putBoolean(KEY_MIGRATED, true).apply();
        }
    }
}
