/*
 * SPDX-FileCopyrightText: oddlyspaced
 * SPDX-License-Identifier: Apache-2.0
 */

package org.derpfest.summarizer;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Runs the one-time assistant migration after boot. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            AssistantActivation.migrateOnce(context);
        }
    }
}
