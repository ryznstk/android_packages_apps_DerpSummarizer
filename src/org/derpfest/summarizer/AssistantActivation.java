/*
 * SPDX-FileCopyrightText: oddlyspaced
 * SPDX-License-Identifier: Apache-2.0
 */

package org.derpfest.summarizer;

import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.derpfest.summarizer.notification.SummarizerAssistant;

/** Makes this app the system notification assistant. */
public final class AssistantActivation {
    private static final String TAG = "AssistantActivation";
    private static final String PREFS = "activation";
    private static final String KEY_MIGRATED = "migrated_from_extservices";

    private AssistantActivation() {}

    public static ComponentName component(Context context) {
        return new ComponentName(context, SummarizerAssistant.class);
    }

    public static boolean isActive(Context context) {
        ComponentName current = context.getSystemService(NotificationManager.class)
                .getAllowedNotificationAssistant();
        return component(context).equals(current);
    }

    public static void activate(Context context) {
        try {
            context.getSystemService(NotificationManager.class)
                    .setNotificationAssistantAccessGranted(component(context), true);
        } catch (SecurityException e) {
            Log.e(TAG, "Unable to become the notification assistant", e);
        }
    }

    /**
     * Takes over from the stock ExtServices assistant once, so devices updated from a build
     * without this app pick it up. Later changes by the user are left alone.
     */
    public static void migrateOnce(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (prefs.getBoolean(KEY_MIGRATED, false)) return;
        ComponentName current = context.getSystemService(NotificationManager.class)
                .getAllowedNotificationAssistant();
        if (current == null || current.getPackageName().contains("ext.services")) {
            Log.i(TAG, "Replacing notification assistant " + current);
            activate(context);
        }
        prefs.edit().putBoolean(KEY_MIGRATED, true).apply();
    }
}
