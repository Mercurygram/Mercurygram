package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.TextUtils;

import org.telegram.tgnet.ConnectionsManager;
import org.unifiedpush.android.connector.FailedReason;
import org.unifiedpush.android.connector.PushService;
import org.unifiedpush.android.connector.data.PushEndpoint;
import org.unifiedpush.android.connector.data.PushMessage;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

import it.belloworld.mercurygram.WebPushDecryptor;

public class UnifiedPushReceiver extends PushService {

    // Persisted, not plain statics: the interesting case is a push that never woke the app or a
    // process the system killed, and in-memory counters are gone by the time the user goes looking.
    private static final String STATS_PREFS = "mg_push_stats";
    private static final String KEY_LAST_RECEIVED = "lastReceived";
    private static final String KEY_RECEIVED = "received";
    private static final String KEY_DECRYPTED = "decrypted";
    private static final String KEY_DECRYPT_FAILED = "decryptFailed";
    private static final String KEY_WAKE_UPS = "wakeUps";
    // Last reason a distributor refused to register us, for the settings diagnostic: without it
    // a failed registration is indistinguishable from one that never got an answer.
    private static final String KEY_LAST_FAILURE = "lastFailure";
    private static final String KEY_EVENT_LOG = "eventLog";
    // Simple Push wake-ups carry no payload and only nudge the app to reconnect. One is enough
    // for a whole burst: the first already resumed the connection and armed the 60 s keep-alive,
    // so the next event arrives on the live socket. Without this, a busy account gets one
    // wake-up every few seconds and the process never leaves the keep-alive window.
    private static final long WAKEUP_THROTTLE_MS = 10_000;
    private static volatile long lastWakeUp = 0;
    // Short timeline of registration events for the settings diagnostic. A single "last
    // failure" string cannot tell whether an endpoint arrived before or after the failure,
    // which is exactly what a bug report about a missing endpoint needs.
    private static final int EVENT_LOG_SIZE = 20;
    private static ArrayDeque<String> eventLog;

    // Static WakeLock — prevents GC from finalizing/releasing it while async work is in progress.
    // Reference-counted: each onMessage() acquire increments, each completion release decrements.
    // Hard timeout (30s per-acquire) as safety net.
    private static PowerManager.WakeLock sWakeLock;

    private static synchronized void acquireWakeLock(PowerManager pm) {
        if (sWakeLock == null) {
            sWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mercurygram:wp");
            sWakeLock.setReferenceCounted(true);
        }
        sWakeLock.acquire(30_000);
    }

    private static synchronized void releaseWakeLock() {
        if (sWakeLock != null && sWakeLock.isHeld()) {
            try {
                sWakeLock.release();
            } catch (RuntimeException ignored) {
                // Already released by timeout
            }
        }
    }

    private static SharedPreferences stats() {
        return ApplicationLoader.applicationContext.getSharedPreferences(STATS_PREFS, Context.MODE_PRIVATE);
    }

    private static void bump(String key) {
        SharedPreferences prefs = stats();
        prefs.edit().putLong(key, prefs.getLong(key, 0) + 1).apply();
    }

    /** Wall clock, not elapsedRealtime: the counters outlive both the process and a reboot. */
    public static long getLastReceivedNotification() {
        return stats().getLong(KEY_LAST_RECEIVED, 0);
    }

    public static long getNumOfReceivedNotifications() {
        return stats().getLong(KEY_RECEIVED, 0);
    }

    public static long getNumDecryptSuccess() {
        return stats().getLong(KEY_DECRYPTED, 0);
    }

    public static long getNumDecryptFailed() {
        return stats().getLong(KEY_DECRYPT_FAILED, 0);
    }

    public static long getNumWakeUps() {
        return stats().getLong(KEY_WAKE_UPS, 0);
    }

    public static String getLastRegistrationFailure() {
        return stats().getString(KEY_LAST_FAILURE, null);
    }

    private static void setLastRegistrationFailure(String reason) {
        stats().edit().putString(KEY_LAST_FAILURE, reason).apply();
    }

    public static synchronized void resetStats() {
        stats().edit().clear().apply();
        eventLog = null;
    }

    private static ArrayDeque<String> eventLog() {
        if (eventLog == null) {
            eventLog = new ArrayDeque<>(EVENT_LOG_SIZE);
            String saved = stats().getString(KEY_EVENT_LOG, "");
            if (!saved.isEmpty()) {
                eventLog.addAll(Arrays.asList(saved.split("\n")));
            }
        }
        return eventLog;
    }

    public static synchronized void log(String event) {
        ArrayDeque<String> log = eventLog();
        if (log.size() == EVENT_LOG_SIZE) {
            log.removeFirst();
        }
        log.addLast(new SimpleDateFormat("dd/MM HH:mm:ss", Locale.US).format(new Date()) + " " + event);
        stats().edit().putString(KEY_EVENT_LOG, TextUtils.join("\n", log)).apply();
    }

    public static synchronized String getEventLog() {
        return TextUtils.join("\n", eventLog());
    }

    /**
     * The one token type Telegram may push to a distributor endpoint without a gateway. Each
     * server answers only one of the two the way Telegram accepts, and one bad answer stops
     * every push: ntfy (its UnifiedPush topics always carry up=1) answers a WebPush POST with
     * 200, standard WebPush servers answer a Simple Push PUT with 406.
     */
    public static int directTokenType(String endpoint) {
        return "1".equals(android.net.Uri.parse(endpoint).getQueryParameter("up"))
                ? PushListenerController.PUSH_TYPE_SIMPLE
                : PushListenerController.PUSH_TYPE_WEB;
    }

    @Override
    public void onNewEndpoint(PushEndpoint endpoint, String instance) {
        if (SharedConfig.disableUnifiedPush) {
            // A distributor re-announcing its endpoint (reboot, distributor update, ntfy
            // re-subscribe) would otherwise re-register both token types behind the toggle.
            // Tell it to stop rather than merely ignoring it.
            org.unifiedpush.android.connector.UnifiedPush.unregister(this, instance);
            return;
        }
        log("endpoint: " + android.net.Uri.parse(endpoint.getUrl()).getHost());
        setLastRegistrationFailure(null);
        it.belloworld.mercurygram.push.UnifiedPushListenerServiceProvider.resetRegistrationBackoff();
        Utilities.globalQueue.postRunnable(() -> {
            SharedConfig.pushStringGetTimeEnd = SystemClock.elapsedRealtime();

            // Distributors backed by Mozilla autopush (Sunup) mint a new URL for the same
            // channel on every register(), and register() runs on each cold start. Telegram
            // keeps every token it was given, so without this the stale ones pile up and
            // turn into 404/410 once the channel changes, after which Telegram stops pushing
            // that token type. Revoke the old token before the new one is registered.
            String previous = SharedConfig.unifiedPushEndpointUrl;
            if (!TextUtils.isEmpty(previous) && !previous.equals(endpoint.getUrl())) {
                log("endpoint changed, revoking old token");
                it.belloworld.mercurygram.push.UnifiedPushListenerServiceProvider.revokeServerTokens();
            } else if (!TextUtils.isEmpty(previous)) {
                log("endpoint unchanged");
            }

            // Persist the raw endpoint URL so we can detect ntfy.sh usage
            SharedConfig.setUnifiedPushEndpointUrl(endpoint.getUrl());

            // Ensure WebPush ECDH keys exist before registering
            SharedConfig.ensureWebPushKeys();

            // With a gateway, every distributor routes through its /aesgcm route, which
            // serializes the WebPush headers into the body (common-proxies compatible format).
            // Without one, Telegram pushes straight to the distributor: the headers are lost,
            // so each push only wakes the app (onMessage() falls back to an MTProto fetch).
            String gateway = it.belloworld.mercurygram.push.MgEmbeddedFcmDistributor.gatewayBase();
            boolean direct = it.belloworld.mercurygram.push.MgEmbeddedFcmDistributor.isDirect();

            // The embedded FCM distributor already points at the gateway's /fcm route,
            // which folds the headers itself and signs the push for FCM. Wrapping it in
            // /aesgcm would fold twice and strip the VAPID signing.
            boolean fcm = it.belloworld.mercurygram.push.MgEmbeddedFcmDistributor.isFcmEndpoint(endpoint.getUrl());
            if (fcm && !SharedConfig.mgEmbeddedFcmChosen) {
                // Migration for installs that picked the built-in distributor before the
                // choice was remembered: a working FCM endpoint is proof they did.
                SharedConfig.setMgEmbeddedFcmChosen(true);
            }
            if (direct && fcm) {
                // The endpoint is a bare /fcm/<token> path with no host: there is no
                // gateway to sign for FCM, so nothing Telegram could push to. Forget it too,
                // or MgSimplePush's migration would rebuild a type-4 token from it.
                SharedConfig.setUnifiedPushEndpointUrl("");
                setLastRegistrationFailure(LocaleController.getString(R.string.MercurygramEmbeddedFcmNeedsGateway));
                log("not registered: built-in FCM without a gateway");
            } else if (direct && directTokenType(endpoint.getUrl()) == PushListenerController.PUSH_TYPE_SIMPLE) {
                // ntfy answers a WebPush POST with 200 instead of 201, which Telegram takes as
                // a failure: with both tokens registered, pushes stopped after the first one.
                // Its PUT answer is fine, so ntfy gets the Simple Push token alone.
                PushListenerController.sendRegistrationToServer(PushListenerController.PUSH_TYPE_SIMPLE, endpoint.getUrl());
            } else {
                try {
                    String gatewayUrl = fcm || direct
                            ? endpoint.getUrl()
                            : gateway + "aesgcm?e=" + URLEncoder.encode(endpoint.getUrl(), StandardCharsets.UTF_8.name());

                    // WebPush JSON token: endpoint + client keys for Telegram to encrypt payloads
                    String p256dh = android.util.Base64.encodeToString(SharedConfig.webPushPublicKey,
                            android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP);
                    String auth = android.util.Base64.encodeToString(SharedConfig.webPushAuthSecret,
                            android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP);

                    org.json.JSONObject keys = new org.json.JSONObject();
                    keys.put("p256dh", p256dh);
                    keys.put("auth", auth);
                    org.json.JSONObject tokenObj = new org.json.JSONObject();
                    tokenObj.put("endpoint", gatewayUrl);
                    tokenObj.put("keys", keys);
                    PushListenerController.sendRegistrationToServer(PushListenerController.PUSH_TYPE_WEB, tokenObj.toString());

                    // Direct, a standard WebPush server (Mozilla autopush, behind Sunup) answers
                    // the Simple Push PUT with 406, and pushes stopped after the first one just
                    // as with ntfy's 200, so the WebPush token has to wake the app alone.
                    if (!direct) {
                        // Also register Simple Push (token_type=4) for encrypted chat wake-ups.
                        // Telegram sends a PUT to this URL for events where no content can be
                        // included (e.g. secret chats). The gateway correlates it with the Web
                        // Push POST and triggers a synthetic wake-up if no encrypted payload arrives.
                        String simplePushUrl = fcm
                                ? endpoint.getUrl()
                                : gateway + URLEncoder.encode(endpoint.getUrl(), StandardCharsets.UTF_8.name());
                        it.belloworld.mercurygram.push.UnifiedPushListenerServiceProvider.sendSimplePushRegistration(simplePushUrl);
                    }
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }

            // Notify NotificationsSettingsActivity to rebuild its rows (shows/hides ntfy.sh warning)
            AndroidUtilities.runOnUIThread(() -> {
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    if (UserConfig.getInstance(a).isClientActivated()) {
                        NotificationCenter.getInstance(a).postNotificationName(NotificationCenter.notificationsSettingsUpdated);
                    }
                }
            });
            it.belloworld.mercurygram.push.UnifiedPushListenerServiceProvider.notifyStateChanged();
        });
    }

    @Override
    public void onMessage(PushMessage message, String instance) {
        final long receiveTime = SystemClock.elapsedRealtime();

        stats().edit().putLong(KEY_LAST_RECEIVED, System.currentTimeMillis()).apply();
        bump(KEY_RECEIVED);

        // Completion-based WakeLock: released when async work finishes,
        // hard 30s timeout as safety net. Reference-counted so concurrent
        // pushes don't release each other's lock.
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        acquireWakeLock(pm);

        final byte[] content = message.getContent();
        if (!WebPushDecryptor.looksLikeWebPush(content)) {
            // Simple Push (token type 4): a bare wake-up with no payload, not a decrypt failure.
            log("wake-up");
            bump(KEY_WAKE_UPS);
            if (BuildVars.LOGS_ENABLED) {
                FileLog.d("UP wake-up (simple push)");
            }
            if (receiveTime - lastWakeUp < WAKEUP_THROTTLE_MS) {
                releaseWakeLock();
                return;
            }
            lastWakeUp = receiveTime;
        } else if (SharedConfig.webPushPrivateKey != null && SharedConfig.webPushPublicKey != null && SharedConfig.webPushAuthSecret != null) {
            // Try WebPush decryption first
            try {
                byte[] plaintext = WebPushDecryptor.decrypt(
                        content,
                        SharedConfig.webPushPrivateKey,
                        SharedConfig.webPushPublicKey,
                        SharedConfig.webPushAuthSecret
                );
                // Decrypted payload is JSON {"p":"<base64url-mtproto>"}, same as FCM
                org.json.JSONObject payloadJson = new org.json.JSONObject(new String(plaintext, StandardCharsets.UTF_8));
                String encoded = payloadJson.getString("p");
                bump(KEY_DECRYPTED);
                log("push");
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("WP START PROCESSING (decrypted)");
                }
                // Background thread: processRemoteMessage() blocks via static
                // countDownLatch.await() — calling from main thread deadlocks.
                // Pass System.currentTimeMillis() (not elapsedRealtime) because
                // processRemoteMessage() uses it as messageOwner.date (Unix epoch).
                Utilities.globalQueue.postRunnable(() -> {
                    try {
                        PushListenerController.processRemoteMessage(
                                PushListenerController.PUSH_TYPE_WEB, encoded, System.currentTimeMillis());
                    } finally {
                        releaseWakeLock();
                    }
                });
                return;
            } catch (Exception e) {
                bump(KEY_DECRYPT_FAILED);
                log("push (decrypt failed)");
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("WP DECRYPT ERROR, falling back to wake-up: " + e.getMessage());
                }
                // Fall through to wake-up behavior
            }
        }

        // Fallback: wake up the app to fetch updates via MTProto.
        // MG: when embedded tor is on, the wake-up has to cover a tor cold
        // bootstrap (10-30s) on top of the MTProto handshake. Take a SECOND
        // acquire on the ref-counted lock so the two finally branches each
        // own one release — keeps ref-count symmetry across the tor path
        // without leaking the lock if a release is skipped. The single
        // acquire(30_000) timeout still applies to the WakeLock as a whole
        // (Android resets the timer per acquire, it does NOT sum), so the
        // wall-clock budget is still ~30s; the doubled ref count is purely
        // about pairing releases, not about extending the safety window.
        final boolean torStartingForFallback = SharedConfig.mg_useTor;
        if (torStartingForFallback) {
            acquireWakeLock(pm);
            it.belloworld.mercurygram.tor.MgTorClient.getInstance().requestStartForPushFallback();
        }
        AndroidUtilities.runOnUIThread(() -> {
            boolean stageQueueScheduled = false;
            try {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("UP PRE INIT APP");
                }
                ApplicationLoader.postInitApplication();
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("UP POST INIT APP");
                }
                Utilities.stageQueue.postRunnable(() -> {
                    try {
                        if (BuildVars.LOGS_ENABLED) {
                            FileLog.d("UP START PROCESSING (wake-up fallback)");
                        }
                        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                            if (UserConfig.getInstance(a).isClientActivated()) {
                                ConnectionsManager.onInternalPushReceived(a);
                                ConnectionsManager.getInstance(a).resumeNetworkMaybe();
                            }
                        }
                    } finally {
                        releaseWakeLock();
                        if (torStartingForFallback) {
                            releaseWakeLock();
                        }
                    }
                });
                stageQueueScheduled = true;
            } finally {
                // If postInitApplication threw, or stageQueue.postRunnable
                // never got called, the inner finally never runs and the
                // wake-lock(s) would sit pinned until the 30s safety
                // timeout — which only decrements ONE ref count, leaving
                // any extra acquire stuck for the process lifetime.
                if (!stageQueueScheduled) {
                    releaseWakeLock();
                    if (torStartingForFallback) {
                        releaseWakeLock();
                    }
                }
            }
        });
    }

    @Override
    public void onRegistrationFailed(FailedReason reason, String instance) {
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("Failed to get endpoint: " + reason);
        }
        onRegistrationLost(String.valueOf(reason));
    }

    @Override
    public void onUnregistered(String instance) {
        onRegistrationLost("unregistered by the distributor");
    }

    /**
     * The connector has already dropped the token and the saved distributor by the time this
     * runs. Revoking both tokens at Telegram leaves SharedConfig.pushString empty, which is
     * what lets UnifiedPushListenerServiceProvider.ensureRegistered() register again on the
     * next reconnect instead of the next cold start.
     */
    private static void onRegistrationLost(String reason) {
        log(reason);
        SharedConfig.pushStringStatus = "__UNIFIEDPUSH_FAILED__";
        setLastRegistrationFailure(reason);
        // Without this the settings screen keeps claiming it is waiting for an endpoint that
        // will never arrive.
        it.belloworld.mercurygram.push.UnifiedPushListenerServiceProvider.notifyStateChanged();
        Utilities.globalQueue.postRunnable(() -> {
            SharedConfig.pushStringGetTimeEnd = SystemClock.elapsedRealtime();
            PushListenerController.sendRegistrationToServer(PushListenerController.PUSH_TYPE_WEB, null);
            it.belloworld.mercurygram.push.UnifiedPushListenerServiceProvider.revokeServerTokens();
        });
    }
}
