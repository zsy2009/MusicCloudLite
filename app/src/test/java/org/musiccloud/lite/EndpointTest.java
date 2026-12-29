package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.net.URL;

public class EndpointTest {
    @Test
    public void streamUriCarriesQualityAndGenerationButNeverToken() throws Exception {
        URL url = Endpoint.streamUrl(101, "high", 7);
        String text = url.toString();
        assertFalse("MediaItem URI 不能带 token", text.contains("token="));
        assertTrue(text.endsWith("/api/stream/101?quality=high&gen=7"));
        assertTrue(Endpoint.isStreamUrl(url));
        assertEquals(101, Endpoint.streamSongId(url));
        assertEquals("high", Endpoint.streamQuality(url));
        assertEquals(7, Endpoint.streamGeneration(url));
        assertFalse(Endpoint.isStreamUrl(new URL(text.replace("/api/stream/101", "/api/songs/101"))));
    }

    @Test
    public void qualitiesAreNormalizedWhenParsedFromUri() throws Exception {
        URL url = Endpoint.streamUrl(205, "bogus", -3);
        assertEquals(AudioQuality.ORIGINAL, Endpoint.streamQuality(url));
        assertEquals(-3, Endpoint.streamGeneration(url));
    }

    @Test
    public void coverAllowListRejectsOtherHostsAndSensitivePaths() {
        assertNotNull(Endpoint.resolveCover("/covers/cover_1.jpg?v=2"));
        assertNotNull(Endpoint.resolveCover("/custom-covers/song_1.png?v=3"));
        assertNull(Endpoint.resolveCover("/avatars/user_1.png"));
        assertNull(Endpoint.resolveCover("/api/users/me"));
        assertNull(Endpoint.resolveCover("https://evil.example/covers/cover_1.jpg"));
        assertNull(Endpoint.resolveCover("http://evil.example/covers/cover_1.jpg"));
        assertNull(Endpoint.resolveCover("file:///c:/windows/win.ini"));
        assertNull(Endpoint.resolveCover(""));
        assertNull(Endpoint.resolveCover(null));
    }

    @Test
    public void apiPathsAreRestrictedToApiRoot() {
        try {
            Endpoint.api("https://evil.example/steal");
            throw new AssertionError("应拒绝非 /api/ 路径");
        } catch (Exception expected) {
            assertTrue(expected instanceof java.io.IOException);
        }
        try {
            Endpoint.api("/api/songs?token=leak");
            throw new AssertionError("应拒绝手工拼接查询串");
        } catch (Exception expected) {
            assertTrue(expected instanceof java.io.IOException);
        }
    }
}
