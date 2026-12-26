package it.belloworld.mercurygram;

import org.telegram.messenger.MessageObject;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;

/**
 * Mercurygram: predicates for the per-account link preview toggles.
 *
 * <p><b>Disable link previews</b> (issue #26), {@link #suppressed(int)}.
 * Telegram fires {@code account.getWebPagePreview} the moment a URL appears
 * in a compose field, so its servers fetch the link before the message is even
 * sent. Every compose surface that would issue that RPC — the chat message
 * field, the share dialog, the poll editor, bot share, and the story-link
 * sheet — consults {@link #suppressed(int)} before sending, so a pasted URL is
 * never handed to the server for preview while the user is composing.
 *
 * <p>Deliberately NOT consulted on non-composing paths: opening a link
 * ({@code Browser}) and reloading previews on already-received messages
 * ({@code MessagesController.reloadWebPages}). Those render existing content
 * rather than leaking a freshly typed URL, and the toggle is scoped to
 * composing.
 *
 * <p><b>Open preview media in the viewer</b> (issue #193),
 * {@link #opensInViewer(int, TLRPC.WebPage)}. Consulted when the image of a
 * received link preview is tapped.
 */
public final class MgLinkPreview {

    private MgLinkPreview() {
    }

    /** True when account {@code account} has link-preview fetching disabled. */
    public static boolean suppressed(int account) {
        return UserConfig.getInstance(account).mg.disableLinkPreviews;
    }

    /**
     * True when tapping the image of {@code webPage}'s preview should open the
     * media viewer instead of the link.
     */
    public static boolean opensInViewer(int account, TLRPC.WebPage webPage) {
        return UserConfig.getInstance(account).mg.openPreviewMediaInViewer && hasViewableMedia(webPage);
    }

    /**
     * True when the preview image is the content itself. Embedded players and
     * videos that only come with a still frame are not, and neither are the
     * pictures of Telegram objects (bots, stories, themes...), albums excepted.
     */
    static boolean hasViewableMedia(TLRPC.WebPage webPage) {
        if (webPage == null || webPage.embed_url != null && !webPage.embed_url.isEmpty()) {
            return false;
        }
        if (webPage.type != null && webPage.type.startsWith("telegram_") && !"telegram_album".equals(webPage.type)) {
            return false;
        }
        if (webPage.document != null) {
            return MessageObject.isVideoDocument(webPage.document)
                    || MessageObject.isGifDocument(webPage.document)
                    || MessageObject.canPreviewDocument(webPage.document);
        }
        return webPage.photo != null && !"video".equals(webPage.type);
    }
}
