package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ViewerCamerasTest {
    private static ViewerCameras.Result parse(String s) {
        return ViewerCameras.parse(s, 8080);
    }

    @Test
    public void parsesNamesAddressesAndDefaultPort() {
        ViewerCameras.Result r = parse("玄関=192.168.10.21:8080\nリビング = 192.168.10.22\n庭=garden.local:9000");
        assertNull(r.error);
        assertEquals(3, r.cams.size());
        assertEquals("c1", r.cams.get(0).id);
        assertEquals("玄関", r.cams.get(0).name);
        assertEquals("192.168.10.21", r.cams.get(0).host);
        assertEquals(8080, r.cams.get(1).port);
        assertEquals("garden.local", r.cams.get(2).host);
        assertEquals(9000, r.cams.get(2).port);
    }

    @Test
    public void semicolonsAndBlankLinesWork() {
        assertEquals(2, parse("a=192.168.0.2;\n\nb=192.168.0.3").cams.size());
        assertEquals(0, parse("").cams.size());
        assertEquals(0, parse(null).cams.size());
    }

    @Test
    public void selfInAllItsSpellings() {
        assertTrue(parse("me=self").cams.get(0).self());
        assertTrue(parse("me=SELF").cams.get(0).self());
        assertTrue(parse("me=127.0.0.1:8080").cams.get(0).self()); // the app's own port
        assertTrue(parse("me=localhost:8080").cams.get(0).self());
        assertTrue(parse("self").cams.get(0).name.length() > 0);
    }

    @Test
    public void ownCameraTwiceIsRefused() {
        assertNotNull(parse("a=self\nb=127.0.0.1:8080").error);
    }

    @Test
    public void publicAddressesAndOtherLocalServicesAreRefused() {
        // SSRF: the list is the only place the viewer connects to, and it must stay on the home network
        assertNotNull(parse("x=8.8.8.8:8080").error);
        assertNotNull(parse("x=198.51.100.7").error);
        assertNotNull(parse("x=203.0.113.5").error);
        assertNotNull(parse("x=100.64.0.1").error); // carrier-grade NAT
        assertNotNull(parse("x=127.0.0.1:22").error);
        assertNotNull(parse("x=localhost:22").error);
        assertNotNull(parse("x=169.254.169.254").error);
        assertNotNull(parse("x=example.com").error);
        assertNotNull(parse("x=cam.duckdns.org:8080").error);
        assertNotNull(parse("x=192.168.1.1/admin").error);
        assertNotNull(parse("x=user@192.168.1.1").error);
        assertNotNull(parse("x=http://192.168.1.1").error);
        assertNotNull(parse("x=192.168.1.1:99999").error);
        assertNotNull(parse("x=192.168.1.1:abc").error);
    }

    @Test
    public void privateRangesAreAccepted() {
        assertNull(parse("a=10.0.0.5").error);
        assertNull(parse("a=172.16.3.4:8081").error);
        assertNull(parse("a=172.31.255.255").error);
        assertNotNull(parse("a=172.32.0.1").error);
        assertNull(parse("a=192.168.255.1").error);
    }

    @Test
    public void limitsAndDuplicates() {
        StringBuilder many = new StringBuilder();
        for (int i = 1; i <= 9; i++) many.append("c").append(i).append("=192.168.0.").append(i + 1).append('\n');
        assertNotNull(parse(many.toString()).error);
        assertNotNull(parse("a=192.168.0.2\nb=192.168.0.2").error);
        assertNull(parse("a=192.168.0.2:8080\nb=192.168.0.2:8081").error);
        assertNotNull(parse("名前が長すぎる名前が長すぎる名前が長すぎる名前が長すぎる名前が長すぎる=192.168.0.2").error);
        assertNotNull(parse("a=").error);
    }

    @Test
    public void loopbackCamerasOnlyForTests() {
        assertNotNull(ViewerCameras.parse("a=127.0.0.1:9999", 8080, false).error);
        assertNull(ViewerCameras.parse("a=127.0.0.1:9999", 8080, true).error);
    }

    @Test
    public void findById() {
        ViewerCameras.Result r = parse("a=192.168.0.2\nb=192.168.0.3");
        assertEquals("b", ViewerCameras.find(r.cams, "c2").name);
        assertNull(ViewerCameras.find(r.cams, "c3"));
        assertFalse(ViewerCameras.find(r.cams, "c1").self());
    }
}
