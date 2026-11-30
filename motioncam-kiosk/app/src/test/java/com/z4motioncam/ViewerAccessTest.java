package com.z4motioncam;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.Test;

public class ViewerAccessTest {
    private static boolean host(String h) {
        return ViewerAccess.hostOk(h, "home.example.net", "myhome");
    }

    @Test
    public void ipAddressesAndShortNamesAreAccepted() {
        assertTrue(host("192.168.10.5:8080"));
        assertTrue(host("127.0.0.1"));
        assertTrue(host("[fe80::1]:8443"));
        assertTrue(host("tablet:8080"));
        assertTrue(host("tablet.local"));
        assertTrue(host("nas.home.arpa:8080"));
    }

    @Test
    public void theOwnExternalNamesAreAccepted() {
        assertTrue(host("myhome.duckdns.org:8443"));
        assertTrue(host("MyHome.DuckDNS.org"));
        assertTrue(host("home.example.net:8443"));
    }

    @Test
    public void foreignNamesAreRefusedAgainstDnsRebinding() {
        assertFalse(host("evil.example.com"));
        assertFalse(host("evil.example.com:8080"));
        assertFalse(host("other.duckdns.org"));
        assertFalse(host("myhome.duckdns.org.evil.com"));
    }

    @Test
    public void missingOrBrokenHostIsRefused() {
        assertFalse(host(null));
        assertFalse(host(""));
        assertFalse(host("a b"));
        assertFalse(host("host:port"));
        assertFalse(host("::1"));
    }

    private static Map<String, String> h(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    @Test
    public void postNeedsTheActionHeader() {
        assertFalse(ViewerAccess.csrfOk("POST", h("host", "a:1")));
        assertFalse(ViewerAccess.csrfOk("POST", h("host", "a:1", "x-z4-action", "")));
        assertTrue(ViewerAccess.csrfOk("POST", h("host", "a:1", "x-z4-action", "viewer")));
        assertTrue(ViewerAccess.csrfOk("POST", h("host", "a:1", "x-motioncam-action", "viewer")));
        assertTrue(ViewerAccess.csrfOk("GET", h()));
    }

    @Test
    public void foreignOriginIsRefusedEvenWithTheHeader() {
        assertTrue(ViewerAccess.csrfOk("POST", h("host", "a:1", "x-z4-action", "v", "origin", "http://a:1")));
        assertFalse(ViewerAccess.csrfOk("POST", h("host", "a:1", "x-z4-action", "v", "origin", "http://evil.example")));
        assertFalse(ViewerAccess.csrfOk("POST", h("host", "a:1", "x-z4-action", "v", "origin", "null")));
        assertFalse(ViewerAccess.csrfOk("POST", h("host", "a:1", "x-z4-action", "v", "origin", "http://a:2")));
    }
}
