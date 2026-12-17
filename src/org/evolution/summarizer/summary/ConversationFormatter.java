/*
 * SPDX-FileCopyrightText: oddlyspaced
 * SPDX-License-Identifier: Apache-2.0
 */

package org.evolution.summarizer.summary;

import android.app.Notification;
import android.app.Person;
import android.os.Bundle;
import android.os.Parcelable;
import android.text.TextUtils;

import androidx.annotation.Nullable;

import java.util.List;

/**
 * Turns a messaging notification into a plain-text transcript for the model, and decides
 * whether it is worth summarizing (long messages and group conversations, like Pixel).
 */
public final class ConversationFormatter {

    /** Messages shown to the model, newest last. */
    private static final int MAX_MESSAGES = 12;
    /** Rough cap that keeps the prompt well inside the model context. */
    private static final int MAX_TRANSCRIPT_CHARS = 2400;
    /** A single message at least this long gets summarized. */
    private static final int MIN_LONG_MESSAGE_CHARS = 160;
    /** A conversation with this many incoming messages gets summarized. */
    private static final int MIN_GROUP_MESSAGES = 3;

    private ConversationFormatter() {}

    /** Returns the transcript to summarize, or null if the notification isn't eligible. */
    @Nullable
    public static String format(Notification notification) {
        Bundle extras = notification.extras;
        if (extras == null || !Notification.MessagingStyle.class.getName().equals(
                extras.getString(Notification.EXTRA_TEMPLATE))) {
            return null;
        }
        Parcelable[] parcelables = extras.getParcelableArray(Notification.EXTRA_MESSAGES,
                Parcelable.class);
        List<Notification.MessagingStyle.Message> messages =
                Notification.MessagingStyle.Message.getMessagesFromBundleArray(parcelables);
        if (messages.isEmpty()) return null;

        CharSequence selfName = null;
        Person self = extras.getParcelable(Notification.EXTRA_MESSAGING_PERSON, Person.class);
        if (self != null) selfName = self.getName();

        int start = Math.max(0, messages.size() - MAX_MESSAGES);
        int incoming = 0;
        int longest = 0;
        StringBuilder body = new StringBuilder();
        for (int i = start; i < messages.size(); i++) {
            Notification.MessagingStyle.Message message = messages.get(i);
            CharSequence text = message.getText();
            if (TextUtils.isEmpty(text)) continue;
            Person sender = message.getSenderPerson();
            boolean fromSelf = sender == null
                    || (selfName != null && TextUtils.equals(sender.getName(), selfName));
            CharSequence name = fromSelf ? "Me" : sender.getName();
            if (TextUtils.isEmpty(name)) name = "Someone";
            if (!fromSelf) {
                incoming++;
                longest = Math.max(longest, text.length());
            }
            body.append(name).append(": ").append(text.toString().trim()).append('\n');
        }
        if (incoming == 0) return null;
        if (incoming < MIN_GROUP_MESSAGES && longest < MIN_LONG_MESSAGE_CHARS) return null;

        CharSequence title = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE);
        if (TextUtils.isEmpty(title)) title = extras.getCharSequence(Notification.EXTRA_TITLE);
        boolean group = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION);

        String transcript = body.toString();
        if (transcript.length() > MAX_TRANSCRIPT_CHARS) {
            // Keep the newest messages.
            transcript = transcript.substring(transcript.length() - MAX_TRANSCRIPT_CHARS);
            int newline = transcript.indexOf('\n');
            if (newline > 0) transcript = transcript.substring(newline + 1);
        }

        StringBuilder out = new StringBuilder();
        if (!TextUtils.isEmpty(title)) {
            out.append("Conversation: ").append(title);
            if (group) out.append(" (group chat)");
            out.append('\n');
        }
        out.append(transcript);
        return out.toString();
    }
}
