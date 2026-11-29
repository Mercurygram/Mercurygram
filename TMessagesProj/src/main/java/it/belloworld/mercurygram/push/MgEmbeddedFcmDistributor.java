package it.belloworld.mercurygram.push;

import android.content.Context;
import android.content.pm.PackageManager;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.unifiedpush.android.connector.UnifiedPush;
import org.unifiedpush.android.embedded_fcm_distributor.EmbeddedDistributorReceiver;
import org.unifiedpush.android.embedded_fcm_distributor.Gateway;

import it.belloworld.mercurygram.MgInstallSource;

/**
 * UnifiedPush distributor that delivers through Firebase Cloud Messaging without any
 * Google library: the upstream receiver only talks to Play Services over IPC, and Play
 * Services answers with a plain WebPush endpoint.
 *
 * FCM accepts pushes to that endpoint only with a VAPID authorization, which Telegram
 * does not send, so the endpoint handed to Telegram is the aesgcm-proxy gateway's /fcm
 * route: it folds the aesgcm headers into the body, signs with the private half of the
 * configured VAPID key and forwards to FCM. From
 * {@link org.telegram.messenger.UnifiedPushReceiver} on, the payload is handled exactly
 * like any other distributor's.
 *
 * The route and the VAPID public key are one gateway identity and only work as a pair:
 * a host that does not hold the matching private half signs with a key FCM does not
 * know, and every push is rejected. So both follow the same UnifiedPush gateway setting
 * - the route is derived from it, and the key sits next to it in the settings - instead
 * of being pinned to the Mercurygram gateway, which used to lock self-hosters out.
 */
public class MgEmbeddedFcmDistributor extends EmbeddedDistributorReceiver {

    public static final String DEFAULT_VAPID_PUBLIC_KEY =
            "BOocuINYMsroo0cng_bA3B1AhDGnfxkGuYE_J_gH5G3w_Ek1t_kAOXA8CZS1WtenzRFaGMwnTKGQ7Hp4h3Dmw1g";

    private static final Gateway GATEWAY = new Gateway() {
        @NonNull
        @Override
        public String getVapid() {
            return SharedConfig.mgFcmVapidKey;
        }

        @NonNull
        @Override
        public String getEndpoint(@NonNull String token) {
            return endpointPrefix() + token;
        }
    };

    /** The UnifiedPush gateway with the trailing slash the URL building below assumes. */
    public static String gatewayBase() {
        String gateway = SharedConfig.unifiedPushGateway;
        return gateway.endsWith("/") ? gateway : gateway + "/";
    }

    /**
     * True when no gateway is set: Telegram then pushes straight to the distributor endpoint.
     * Distributors forward only the body and drop the Encryption and Crypto-Key headers, so
     * such a push cannot be decrypted and only wakes the app. This distributor cannot run this
     * way: FCM needs the VAPID signature the gateway's /fcm route adds.
     */
    public static boolean isDirect() {
        return TextUtils.isEmpty(SharedConfig.unifiedPushGateway.trim());
    }

    /** The gateway route FCM endpoints are handed to Telegram under. */
    public static String endpointPrefix() {
        return gatewayBase() + "fcm/";
    }

    @Nullable
    @Override
    public Gateway getGateway() {
        return GATEWAY;
    }

    /** True when the endpoint came from this distributor, which needs no extra wrapping. */
    public static boolean isFcmEndpoint(String endpoint) {
        return endpoint != null && endpoint.startsWith(endpointPrefix());
    }

    /**
     * Gateway-independent shape test, for deciding after the fact that an endpoint came from
     * this distributor. isFcmEndpoint() answers that against the gateway in use right now, which
     * is what registration needs but not what a migration can rely on: the user may have moved
     * the gateway since. Only this distributor's endpoints carry an /fcm/ path segment.
     */
    public static boolean looksLikeFcmEndpoint(String endpoint) {
        return endpoint != null && endpoint.contains("/fcm/");
    }

    /**
     * True when this distributor can actually register. Without Play Services the receiver can
     * only answer REGISTRATION_FAILED, and the connector does not filter it out for us: its own
     * "own package needs Play Services" check matches the class names of the legacy 2.x embedded
     * distributor, which this artifact no longer ships, so our package is always listed.
     */
    public static boolean isAvailable(Context context) {
        try {
            context.getPackageManager().getPackageInfo("com.google.android.gms", 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /**
     * True when this distributor should be the default choice: a Google Play install with Play
     * Services and no distributor app installed. Play users expect notifications to work out of
     * the box; every other channel keeps the entry opt-in. Evaluated only until a setter writes
     * {@code mg_embeddedFcmChosen}, so installing a distributor app later flips the default back.
     */
    public static boolean isPlayDefault(Context context) {
        return MgInstallSource.isPlayStore()
                && isAvailable(context)
                && firstThirdPartyDistributor(context) == null;
    }

    /**
     * The first installed distributor that is not this built-in one, or null when none is
     * installed. Every "is there a real distributor app" question routes through here so the
     * own-package filter is stated once.
     */
    public static String firstThirdPartyDistributor(Context context) {
        for (String distributor : UnifiedPush.getDistributors(context)) {
            if (!isSelf(context, distributor)) return distributor;
        }
        return null;
    }

    /** True when the given distributor package name is this built-in distributor. */
    public static boolean isSelf(Context context, String distributor) {
        return context.getPackageName().equals(distributor);
    }

    /** This distributor is our own package: show what it is, not the application id. */
    public static CharSequence label(CharSequence distributor) {
        return isSelf(ApplicationLoader.applicationContext, distributor.toString())
                ? LocaleController.getString(R.string.MercurygramEmbeddedFcm)
                : distributor;
    }
}
