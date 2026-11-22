package it.belloworld.mercurygram.vault;

import android.content.Context;
import android.content.DialogInterface;
import android.os.Bundle;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;

/**
 * The encrypted vault screens: create (passphrase twice), unlock (passphrase
 * once), and the entry point that picks between them.
 */
public final class MgVaultDialogs {

    // Short passphrases fall to a dictionary even through scrypt; the rest is the user's call.
    private static final int MIN_PASSPHRASE = 8;

    private MgVaultDialogs() {
    }

    private static void toast(int res) {
        Toast.makeText(org.telegram.messenger.ApplicationLoader.applicationContext, LocaleController.getString(res), Toast.LENGTH_SHORT).show();
    }

    private static void openChat(BaseFragment fragment, long chatId) {
        Bundle args = new Bundle();
        args.putLong("chat_id", chatId);
        fragment.presentFragment(new ChatActivity(args));
    }

    /**
     * The "Encrypted vault" entry: opens the vault when unlocked here, else looks it
     * up and asks for the passphrase, or offers to create one when the account has none.
     */
    public static void openOrSetUp(BaseFragment fragment) {
        int account = fragment.getCurrentAccount();
        if (MgVault.isUnlocked(account)) {
            openChat(fragment, MgVault.channelId(account));
            return;
        }
        toast(R.string.MercurygramVaultSearching);
        MgVault.find(account, chatId -> {
            if (fragment.getParentActivity() == null) {
                return;
            }
            if (chatId == 0) {
                showCreate(fragment, () -> openChat(fragment, MgVault.channelId(account)));
            } else if (MgVault.isUnlocked(account)) {
                openChat(fragment, chatId);
            } else {
                showUnlock(fragment, chatId, () -> openChat(fragment, chatId));
            }
        }, () -> toast(R.string.MercurygramVaultFailed));
    }

    public static void showCreate(BaseFragment fragment, Runnable created) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        int account = fragment.getCurrentAccount();
        EditTextBoldCursor first = createField(context, LocaleController.getString(R.string.MercurygramVaultPassphrase));
        EditTextBoldCursor second = createField(context, LocaleController.getString(R.string.MercurygramVaultPassphraseRepeat));
        boolean[] busy = new boolean[1];
        showEntry(fragment, context,
            LocaleController.getString(R.string.MercurygramVaultCreateTitle),
            LocaleController.getString(R.string.MercurygramVaultCreateAbout),
            LocaleController.getString(R.string.MercurygramVaultCreate),
            new EditTextBoldCursor[] {first, second},
            dialog -> {
                if (busy[0]) {
                    return;
                }
                String passphrase = first.getText().toString();
                if (passphrase.length() < MIN_PASSPHRASE) {
                    AndroidUtilities.shakeViewSpring(first);
                    toast(R.string.MercurygramVaultTooShort);
                    return;
                } else if (!passphrase.equals(second.getText().toString())) {
                    AndroidUtilities.shakeViewSpring(second);
                    toast(R.string.MercurygramVaultMismatch);
                    return;
                }
                busy[0] = true;
                MgVault.create(account, passphrase, chatId -> {
                    busy[0] = false;
                    if (chatId == 0) {
                        toast(R.string.MercurygramVaultFailed);
                        return;
                    }
                    dialog.dismiss();
                    created.run();
                });
            });
    }

    public static void showUnlock(BaseFragment fragment, long chatId, Runnable unlocked) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        int account = fragment.getCurrentAccount();
        EditTextBoldCursor field = createField(context, LocaleController.getString(R.string.MercurygramVaultPassphrase));
        boolean[] busy = new boolean[1];
        showEntry(fragment, context,
            LocaleController.getString(R.string.MercurygramVaultUnlockTitle),
            LocaleController.getString(R.string.MercurygramVaultUnlockAbout),
            LocaleController.getString(R.string.MercurygramVaultUnlock),
            new EditTextBoldCursor[] {field},
            dialog -> {
                String passphrase = field.getText().toString();
                if (busy[0] || passphrase.isEmpty()) {
                    return;
                }
                busy[0] = true;
                MgVault.unlock(account, chatId, passphrase, ok -> {
                    busy[0] = false;
                    if (!ok) {
                        AndroidUtilities.shakeViewSpring(field);
                        toast(R.string.MercurygramVaultWrong);
                        return;
                    }
                    dialog.dismiss();
                    unlocked.run();
                }, () -> {
                    busy[0] = false;
                    toast(R.string.MercurygramVaultFailed);
                });
            });
    }

    private interface OnPositive {
        void onClick(AlertDialog dialog);
    }

    private static void showEntry(BaseFragment fragment, Context context, CharSequence title, CharSequence message, CharSequence positive, EditTextBoldCursor[] fields, OnPositive onPositive) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(8), AndroidUtilities.dp(24), 0);
        for (int i = 0; i < fields.length; i++) {
            layout.addView(fields[i], LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 36, Gravity.FILL_HORIZONTAL, 0, i == 0 ? 8 : 12, 0, 0));
        }
        AlertDialog dialog = new AlertDialog.Builder(context)
            .setTitle(title)
            .setMessage(message)
            .setView(layout)
            .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
            .setPositiveButton(positive, null)
            .create();
        dialog.setOnShowListener(d -> {
            fields[0].requestFocus();
            AndroidUtilities.showKeyboard(fields[0]);
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> onPositive.onClick(dialog));
        });
        fragment.showDialog(dialog);
    }

    private static EditTextBoldCursor createField(Context context, CharSequence hint) {
        EditTextBoldCursor editText = new EditTextBoldCursor(context);
        editText.setBackground(null);
        editText.setLineColors(Theme.getColor(Theme.key_dialogInputField), Theme.getColor(Theme.key_dialogInputFieldActivated), Theme.getColor(Theme.key_text_RedBold));
        editText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        editText.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        editText.setHint(hint);
        editText.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        editText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        editText.setTransformationMethod(PasswordTransformationMethod.getInstance());
        editText.setSingleLine(true);
        editText.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        editText.setCursorSize(AndroidUtilities.dp(20));
        editText.setCursorWidth(1.5f);
        editText.setPadding(0, AndroidUtilities.dp(4), 0, 0);
        return editText;
    }
}
