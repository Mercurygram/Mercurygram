package it.belloworld.mercurygram;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.*;

public class MgLinkPreviewTest {

    private static TLGen_WebPage page(String type) {
        final TLGen_WebPage page = new TLGen_WebPage_webPage();
        page.type = type;
        page.photo = new TLRPC.TL_photo();
        return page;
    }

    private static TLRPC.Document document(String mime, TLRPC.DocumentAttribute... attributes) {
        final TLRPC.Document document = new TLRPC.TL_document();
        document.mime_type = mime;
        for (TLRPC.DocumentAttribute attribute : attributes) {
            document.attributes.add(attribute);
        }
        return document;
    }

    @Test
    public void photosOpen() {
        assertTrue(MgLinkPreview.hasViewableMedia(page("photo")));
        assertTrue(MgLinkPreview.hasViewableMedia(page("article")));
        assertTrue(MgLinkPreview.hasViewableMedia(page("telegram_album")));
        assertTrue(MgLinkPreview.hasViewableMedia(page(null)));
    }

    @Test
    public void missingMediaDoesNot() {
        assertFalse(MgLinkPreview.hasViewableMedia(null));
        final TLGen_WebPage page = page("article");
        page.photo = null;
        assertFalse(MgLinkPreview.hasViewableMedia(page));
    }

    @Test
    public void playersAndVideoStillsDoNot() {
        final TLGen_WebPage embed = page("photo");
        embed.embed_url = "https://example.com/embed";
        assertFalse(MgLinkPreview.hasViewableMedia(embed));
        assertFalse(MgLinkPreview.hasViewableMedia(page("video")));
    }

    @Test
    public void telegramObjectsDoNot() {
        assertFalse(MgLinkPreview.hasViewableMedia(page("telegram_bot")));
        assertFalse(MgLinkPreview.hasViewableMedia(page("telegram_story")));
    }

    @Test
    public void documents() {
        final TLGen_WebPage page = page("video");
        page.document = document("video/mp4", new TLRPC.TL_documentAttributeVideo());
        assertTrue(MgLinkPreview.hasViewableMedia(page));
        page.document = document("image/gif");
        assertTrue(MgLinkPreview.hasViewableMedia(page));
        page.document = document("application/pdf");
        assertFalse(MgLinkPreview.hasViewableMedia(page));
    }
}
