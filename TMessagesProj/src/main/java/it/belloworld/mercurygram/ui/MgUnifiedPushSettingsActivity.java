package it.belloworld.mercurygram.ui;

import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Base64;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UnifiedPushReceiver;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import org.unifiedpush.android.connector.UnifiedPush;

import java.util.ArrayList;

import it.belloworld.mercurygram.push.MgEmbeddedFcmDistributor;
import it.belloworld.mercurygram.push.UnifiedPushListenerServiceProvider;

/**
 * UnifiedPush settings, split out of {@link MercurygramSettingsActivity}: the distributor
 * list and its registration state do not fit in the value column of a single row, and
 * this screen can follow the registration live instead of showing whatever was true when
 * the list was built.
 */
public class MgUnifiedPushSettingsActivity extends UniversalFragment {

    private static final int ID_DISABLE = 1;
    private static final int ID_GATEWAY = 2;
    private static final int ID_DISTRIBUTOR = 3;
    private static final int ID_FCM_VAPID = 4;
    private static final int ID_BATTERY = 5;
    private static final int ID_DIAGNOSTICS = 6;

    @Override
    protected CharSequence getTitle() {
        return LocaleController.getString(R.string.MercurygramUnifiedPush);
    }

    @Override
    public boolean onFragmentCreate() {
        UnifiedPushListenerServiceProvider.setStateListener(this::refreshList);
        return super.onFragmentCreate();
    }

    @Override
    public void onResume() {
        super.onResume();
        // Coming back from the system battery dialog: the row has to disappear once the
        // exemption is granted, and nothing else notifies this screen about it.
        refreshList();
    }

    @Override
    public void onFragmentDestroy() {
        UnifiedPushListenerServiceProvider.setStateListener(null);
        super.onFragmentDestroy();
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        Context context = ApplicationLoader.applicationContext;
        items.add(MgSettingsScope.globalCheck(ID_DISABLE, LocaleController.getString(R.string.MercurygramDisableUnifiedPush))
                .setChecked(SharedConfig.disableUnifiedPush));
        items.add(UItem.asShadow(MgSettingsScope.withAllAccountsNote(
                LocaleController.getString(R.string.MercurygramDisableUnifiedPushAbout))));
        if (SharedConfig.disableUnifiedPush) {
            return;
        }

        // The single most common reason a push never arrives: the system stops delivering to an
        // app it has put to sleep, and nothing else on this screen can tell that apart from a
        // broken registration. Only shown while the exemption is missing.
        PowerManager powerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        if (powerManager != null && !powerManager.isIgnoringBatteryOptimizations(context.getPackageName())) {
            items.add(UItem.asButton(ID_BATTERY, LocaleController.getString(R.string.MercurygramBatteryOptimization)));
            items.add(UItem.asShadow(LocaleController.getString(R.string.MercurygramBatteryOptimizationInfo)));
        }

        ArrayList<String> distributors = new ArrayList<>(UnifiedPush.getDistributors(context));
        // Without Play Services the embedded FCM distributor can only answer
        // REGISTRATION_FAILED, and the connector still lists it (see isAvailable), so offering
        // it would let the user replace a working distributor with a dead one.
        if (!MgEmbeddedFcmDistributor.isAvailable(context)) {
            distributors.remove(context.getPackageName());
        }
        String acked = UnifiedPush.getAckDistributor(context);
        String saved = UnifiedPush.getSavedDistributor(context);
        String current = acked != null ? acked : saved;
        items.add(UItem.asHeader(LocaleController.getString(R.string.UnifiedPushDistributor)));
        for (String pkg : distributors) {
            UItem row = UItem.asRadio(ID_DISTRIBUTOR, MgEmbeddedFcmDistributor.label(pkg)).setChecked(pkg.equals(current));
            // The package the row stands for, so the click handlers need no parallel list.
            row.object = pkg;
            items.add(row);
        }
        CharSequence status = null;
        if (distributors.isEmpty()) {
            // "Not set" under an empty list reads as an untouched setting; nothing can be set
            // here until a distributor app is installed, so say that instead.
            status = LocaleController.getString(R.string.UnifiedPushNoDistributors);
        } else if (acked == null && saved != null) {
            // Picked, but no endpoint came back yet (or ever): staying silent here hides a
            // stuck registration behind what looks like a done setting. A known refusal says
            // more than "waiting": it is the only part of a report that names a cause.
            String failure = UnifiedPushReceiver.getLastRegistrationFailure();
            status = failure != null
                    ? LocaleController.formatString("UnifiedPushDistributorFailed",
                            R.string.UnifiedPushDistributorFailed, MgEmbeddedFcmDistributor.label(saved), failure)
                    : LocaleController.formatString("UnifiedPushDistributorWaiting",
                            R.string.UnifiedPushDistributorWaiting, MgEmbeddedFcmDistributor.label(saved));
        }
        items.add(UItem.asShadow(status));

        // The same counters the long-press dialog shows, but reachable: a user reporting missing
        // notifications has to be able to say whether any push reached the device at all.
        long lastPush = UnifiedPushReceiver.getLastReceivedNotification();
        items.add(UItem.asButton(ID_DIAGNOSTICS, LocaleController.getString(R.string.MercurygramPushDiagnostics),
                lastPush == 0
                        ? LocaleController.getString(R.string.MercurygramPushDiagnosticsNever)
                        : LocaleController.formatDateTime(lastPush / 1000, true)));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader(LocaleController.getString(R.string.UnifiedPushGateway)));
        items.add(UItem.asButton(ID_GATEWAY, MgEmbeddedFcmDistributor.isDirect()
                ? LocaleController.getString(R.string.UnifiedPushGatewayDirect)
                : SharedConfig.unifiedPushGateway));
        items.add(UItem.asShadow(LocaleController.getString(SharedConfig.isNtfyDefaultServer()
                ? R.string.NtfyDefaultServerWarningRow : R.string.UnifiedPushGatewayInfo)));

        // Only the built-in distributor signs its pushes with this key, so the row would be
        // inert noise under any other one.
        if (current != null && MgEmbeddedFcmDistributor.isSelf(context, current)) {
            items.add(UItem.asHeader(LocaleController.getString(R.string.MercurygramEmbeddedFcm)));
            items.add(UItem.asButton(ID_FCM_VAPID,
                    LocaleController.getString(R.string.MercurygramEmbeddedFcmVapid),
                    MgEmbeddedFcmDistributor.DEFAULT_VAPID_PUBLIC_KEY.equals(SharedConfig.mgFcmVapidKey)
                            ? LocaleController.getString(R.string.MercurygramEmbeddedFcmVapidDefault)
                            : LocaleController.getString(R.string.MercurygramEmbeddedFcmVapidCustom)));
            items.add(UItem.asShadow(LocaleController.formatString("MercurygramEmbeddedFcmVapidInfo",
                    R.string.MercurygramEmbeddedFcmVapidInfo, MgEmbeddedFcmDistributor.endpointPrefix())));
        }
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_DISABLE) {
            SharedConfig.toggleDisableUnifiedPush();
            if (SharedConfig.disableUnifiedPush) {
                UnifiedPushListenerServiceProvider.applyDisabled();
            } else {
                UnifiedPushListenerServiceProvider.INSTANCE.onRequestPushToken();
            }
            refreshList();
        } else if (item.id == ID_GATEWAY) {
            showGatewayDialog();
        } else if (item.id == ID_FCM_VAPID) {
            showFcmVapidDialog();
        } else if (item.id == ID_BATTERY) {
            requestIgnoreBatteryOptimizations();
        } else if (item.id == ID_DIAGNOSTICS) {
            showUnifiedPushStatsDialog();
        } else if (item.id == ID_DISTRIBUTOR) {
            selectDistributor((String) item.object);
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_DISTRIBUTOR) {
            showUnifiedPushStatsDialog();
            return true;
        }
        return false;
    }

    private void refreshList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private void selectDistributor(String pkg) {
        Runnable select = () -> UnifiedPushListenerServiceProvider.switchDistributor(pkg);
        // The warning is not optional: keying it off getParentActivity() would silently route
        // push metadata through Google whenever the activity is gone.
        if (MgEmbeddedFcmDistributor.isSelf(ApplicationLoader.applicationContext, pkg)) {
            Context context = getParentActivity();
            if (context == null) {
                return;
            }
            if (MgEmbeddedFcmDistributor.isDirect()) {
                showEmbeddedFcmNeedsGateway(context);
                return;
            }
            showDialog(new AlertDialog.Builder(context)
                    .setTitle(LocaleController.getString(R.string.MercurygramEmbeddedFcm))
                    .setMessage(LocaleController.getString(R.string.MercurygramEmbeddedFcmWarning))
                    .setPositiveButton(LocaleController.getString(R.string.OK), (d, w) -> select.run())
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .create());
        } else {
            select.run();
        }
    }

    private void requestIgnoreBatteryOptimizations() {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        try {
            context.startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + context.getPackageName())));
        } catch (Exception e) {
            // Several vendor ROMs ship without the direct dialog; the list of exempted apps is
            // the next best place to land, and it is what the OEM battery menus link to anyway.
            try {
                context.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignore) {
                Toast.makeText(context, LocaleController.getString(R.string.ErrorOccurred), Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void showUnifiedPushStatsDialog() {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        String txt;
        if (UnifiedPushReceiver.getNumOfReceivedNotifications() == 0) {
            txt = "No push has ever reached this device since these counters were last reset.";
        } else {
            long ago = (System.currentTimeMillis() - UnifiedPushReceiver.getLastReceivedNotification()) / 1000;
            long total = UnifiedPushReceiver.getNumOfReceivedNotifications();
            long ok = UnifiedPushReceiver.getNumDecryptSuccess();
            long fail = UnifiedPushReceiver.getNumDecryptFailed();
            long wake = UnifiedPushReceiver.getNumWakeUps();
            txt = String.format("Last push: %ds ago\nReceived since the last reset: %d (decrypted: %d, wake-ups: %d, decrypt failed: %d)",
                    ago, total, ok, wake, fail);
        }
        txt += String.format("\n\nWebPush keys: %s", SharedConfig.webPushPublicKey != null ? "present" : "not generated");
        txt += String.format("\nCurrent endpoint: %s", SharedConfig.pushString);
        String failure = UnifiedPushReceiver.getLastRegistrationFailure();
        if (failure != null) {
            txt += String.format("\nLast registration failure: %s", failure);
        }
        String saved = UnifiedPush.getSavedDistributor(ApplicationLoader.applicationContext);
        String acked = UnifiedPush.getAckDistributor(ApplicationLoader.applicationContext);
        txt += String.format("\nSaved distributor: %s", saved != null ? MgEmbeddedFcmDistributor.label(saved) : "none");
        txt += String.format("\nAcked distributor: %s", acked != null ? MgEmbeddedFcmDistributor.label(acked) : "none");
        String events = UnifiedPushReceiver.getEventLog();
        if (!events.isEmpty()) {
            txt += "\n\nEvents:\n" + events;
        }
        showDialog(new AlertDialog.Builder(context)
                .setTitle("UnifiedPush Notifications")
                .setMessage(txt)
                // The counters survive a restart now, so without this they can never be cleared
                // and a fresh measurement ("reset, wait two hours, look again") is impossible.
                .setNeutralButton("Reset", (dialog, which) -> {
                    UnifiedPushReceiver.resetStats();
                    refreshList();
                })
                .setNegativeButton(LocaleController.getString(R.string.OK), null)
                .create());
    }

    private void showGatewayDialog() {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        EditText editText = new EditText(context);
        editText.setText(SharedConfig.unifiedPushGateway);
        editText.setSelectAllOnFocus(true);
        new AlertDialog.Builder(context)
                .setTitle(LocaleController.getString(R.string.UnifiedPushGateway))
                .setView(editText)
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .setPositiveButton(LocaleController.getString(R.string.OK), (dialog, which) -> {
                    String gateway = editText.getText().toString().trim();
                    if (gateway.equals(SharedConfig.unifiedPushGateway)) {
                        return;
                    }
                    // An empty gateway means direct push, which the built-in distributor cannot
                    // do: keep the old value rather than leave it with nothing to register.
                    String current = UnifiedPush.getAckDistributor(context);
                    if (current == null) {
                        current = UnifiedPush.getSavedDistributor(context);
                    }
                    if (gateway.isEmpty() && current != null && MgEmbeddedFcmDistributor.isSelf(context, current)) {
                        showEmbeddedFcmNeedsGateway(context);
                        return;
                    }
                    SharedConfig.setUnifiedPushGateway(gateway);
                    // The token Telegram holds is built from the gateway - wrapped as
                    // /aesgcm?e=<endpoint>, or the /fcm/ route for the built-in distributor - so
                    // it still points at the old host until we register again.
                    UnifiedPushListenerServiceProvider.reregisterCurrent();
                    refreshList();
                })
                .show();
    }

    private void showEmbeddedFcmNeedsGateway(Context context) {
        showDialog(new AlertDialog.Builder(context)
                .setTitle(LocaleController.getString(R.string.MercurygramEmbeddedFcm))
                .setMessage(LocaleController.getString(R.string.MercurygramEmbeddedFcmNeedsGateway))
                .setPositiveButton(LocaleController.getString(R.string.OK), null)
                .create());
    }

    private void showFcmVapidDialog() {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        EditText editText = new EditText(context);
        // A raw EditText ignores the app theme and paints black text, which is invisible on the
        // dark dialog background.
        editText.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        editText.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        editText.setHint(LocaleController.getString(R.string.MercurygramEmbeddedFcmVapidHint));
        editText.setText(SharedConfig.mgFcmVapidKey);
        editText.setSingleLine(true);
        editText.setSelectAllOnFocus(true);
        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        int side = AndroidUtilities.dp(20);
        container.setPadding(side, AndroidUtilities.dp(4), side, 0);
        container.addView(editText, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle(LocaleController.getString(R.string.MercurygramEmbeddedFcmVapid))
                .setView(container)
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .setNeutralButton(LocaleController.getString(R.string.Reset), null)
                .setPositiveButton(LocaleController.getString(R.string.OK), null)
                .create();
        dialog.setOnShowListener(d -> {
            View reset = dialog.getButton(DialogInterface.BUTTON_NEUTRAL);
            if (reset != null) {
                // Fills the field instead of saving straight away, so the reset can still be
                // backed out of with Cancel.
                reset.setOnClickListener(v -> editText.setText(MgEmbeddedFcmDistributor.DEFAULT_VAPID_PUBLIC_KEY));
            }
            View ok = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
            if (ok == null) {
                return;
            }
            // Override the positive button so a bad paste keeps the dialog open (the default
            // AlertDialog button always dismisses).
            ok.setOnClickListener(v -> {
                String key = editText.getText().toString().trim();
                if (!isValidVapidKey(key)) {
                    Toast.makeText(context,
                            LocaleController.getString(R.string.MercurygramEmbeddedFcmVapidInvalid),
                            Toast.LENGTH_LONG).show();
                    return;
                }
                dialog.dismiss();
                if (key.equals(SharedConfig.mgFcmVapidKey)) {
                    return;
                }
                SharedConfig.setMgFcmVapidKey(key);
                // The key is baked into the registration the distributor already answered with.
                UnifiedPushListenerServiceProvider.reregisterCurrent();
                refreshList();
            });
        });
        showDialog(dialog);
    }

    /** An uncompressed P-256 point in base64url, the shape a VAPID public key always has. */
    private static boolean isValidVapidKey(String key) {
        try {
            byte[] raw = Base64.decode(key, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
            return raw.length == 65 && raw[0] == 4;
        } catch (Exception e) {
            return false;
        }
    }
}
