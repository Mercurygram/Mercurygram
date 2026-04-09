/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.messenger;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class SmsReceiver extends BroadcastReceiver {

    /** Subscription that received the last retrieved SMS, -1 when the system didn't tell. */
    public static volatile int lastSubscriptionId = -1;

    /** SMS Retriever outcome for the SIM binding diagnostics: received, timeout, error; null while waiting. */
    public static volatile String retrieverResult;
    /** Platform status name of a Retriever failure (TIMEOUT, DEVELOPER_ERROR, ...), never an exception message. */
    public static volatile String retrieverError;
    public static volatile boolean retrieverStarted;
    /** Last code read by the Retriever: tells an auto-filled code from a typed one, kept in memory only. */
    public static volatile String lastRetrievedCode;

    @Override
    public void onReceive(Context context, Intent intent) {
        // GMS SmsRetriever removed
    }
}
