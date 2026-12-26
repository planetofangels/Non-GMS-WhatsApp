package lolz.planetofangels.whatspush.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaHostTest {
    @Test
    fun mediaHostsAreRecognized() {
        assertTrue(WebHost.isMediaHost("mmg.whatsapp.net"))
        assertTrue(WebHost.isMediaHost("pps.whatsapp.net"))
        assertTrue(WebHost.isMediaHost("media-fra5-1.cdn.whatsapp.net"))
        assertTrue(WebHost.isMediaHost("media.fmuc1-1.fna.whatsapp.net"))
    }

    @Test
    fun everythingElseIsLeftAlone() {
        assertFalse(WebHost.isMediaHost("web.whatsapp.com"))
        assertFalse(WebHost.isMediaHost("static.whatsapp.net"))
        assertFalse(WebHost.isMediaHost("g.whatsapp.net"))
        assertFalse(WebHost.isMediaHost("mmg.whatsapp.net.evil.example"))
        assertFalse(WebHost.isMediaHost("whatsapp.net"))
    }
}
