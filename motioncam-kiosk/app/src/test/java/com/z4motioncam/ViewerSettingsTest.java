package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Test;

public class ViewerSettingsTest {
    private static Map<String, String> defaults() {
        Map<String, String> m = new HashMap<>();
        for (SettingsSpec.Field f : SettingsSpec.FIELDS) m.put(f.key, f.def);
        return m;
    }

    private static String check(String key, String value, Map<String, String> out) {
        Map<String, String> ch = new HashMap<>();
        ch.put(key, value);
        return SettingsSpec.validate(ch, defaults(), out);
    }

    @Test
    public void appModeAcceptsOnlyTheThreeModes() {
        for (String m : new String[] {"camera", "viewer", "both"}) assertNull(m, check("app_mode", m, new HashMap<String, String>()));
        assertNotNull(check("app_mode", "all", new HashMap<String, String>()));
        assertNotNull(check("app_mode", "", new HashMap<String, String>()));
        assertEquals("camera", SettingsSpec.find("app_mode").def); // an update never changes what an existing tablet does
    }

    @Test
    public void appModeListMatchesTheResourceArray() throws Exception {
        String xml = new String(Files.readAllBytes(new File("app/src/main/res/values/strings.xml").toPath()), "UTF-8");
        Matcher m = Pattern.compile("<string-array name=\"app_mode_values\">(.*?)</string-array>", Pattern.DOTALL).matcher(xml);
        assertTrue(m.find());
        Matcher item = Pattern.compile("<item>(.*?)</item>").matcher(m.group(1));
        java.util.List<String> values = new java.util.ArrayList<>();
        while (item.find()) values.add(item.group(1));
        org.junit.Assert.assertArrayEquals(values.toArray(new String[0]), SettingsSpec.find("app_mode").values);
    }

    @Test
    public void cameraListIsValidatedAndNormalized() {
        Map<String, String> out = new HashMap<>();
        assertNull(check("viewer_cameras", "  玄関 = 192.168.10.21:8080 ;\n\n自分=self", out));
        assertEquals("玄関 = 192.168.10.21:8080\n自分=self", out.get("viewer_cameras"));
        assertNotNull(check("viewer_cameras", "x=8.8.8.8", new HashMap<String, String>()));
        assertNotNull(check("viewer_cameras", "x=127.0.0.1:22", new HashMap<String, String>()));
        assertNull(check("viewer_cameras", "", new HashMap<String, String>()));
    }

    @Test
    public void ownPortAddressMeansSelfWhateverThePortIs() {
        Map<String, String> ch = new HashMap<>();
        ch.put("port", "9090");
        ch.put("viewer_cameras", "me=127.0.0.1:9090");
        assertNull(SettingsSpec.validate(ch, defaults(), new HashMap<String, String>()));
        ch.put("viewer_cameras", "me=127.0.0.1:8080"); // not this app's port any more: another local service
        assertNotNull(SettingsSpec.validate(ch, defaults(), new HashMap<String, String>()));
    }

    @Test
    public void numbersAreRangeChecked() {
        assertNull(check("viewer_tz_min", "540", new HashMap<String, String>()));
        assertNull(check("viewer_tz_min", "-300", new HashMap<String, String>()));
        assertNotNull(check("viewer_tz_min", "2000", new HashMap<String, String>()));
        assertNull(check("viewer_poll_sec", "30", new HashMap<String, String>()));
        assertNotNull(check("viewer_poll_sec", "1", new HashMap<String, String>()));
        assertNotNull(check("viewer_poll_sec", "abc", new HashMap<String, String>()));
    }

    @Test
    public void passwordRuleStillApplies() {
        assertNotNull(check("password", "short", new HashMap<String, String>()));
        assertNull(check("password", "long-enough-pw", new HashMap<String, String>()));
    }

    @Test
    public void everyFieldHasALabelInTheWebForm() throws Exception {
        // SettingsApi.labelOf falls back to a wrong label for unknown keys: every viewer key must be listed there
        String src = new String(Files.readAllBytes(new File("app/src/main/java/com/z4motioncam/SettingsApi.java").toPath()), "UTF-8");
        for (String k : new String[] {"app_mode", "viewer_cameras", "viewer_tz_min", "viewer_poll_sec"}) {
            assertTrue(k, src.contains("case \"" + k + "\": return R.string"));
            assertTrue(k + " in the form", src.contains("\"" + k + "\""));
        }
    }

    @Test
    public void sharedScreenFilesExistAndAreAndroidReady() throws Exception {
        File dir = new File("../xperia-z4-motion-camera/viewer/internal/web/static");
        for (String f : new String[] {"index.html", "app.js", "timeline.js", "style.css"}) assertTrue(f, new File(dir, f).length() > 100);
        String js = new String(Files.readAllBytes(new File(dir, "app.js").toPath()), "UTF-8");
        assertTrue("relative API base", js.contains("const BASE = "));
        assertTrue("settings link", js.contains("settingsUrl"));
        assertTrue("android platform", js.contains("'android'"));
        String html = new String(Files.readAllBytes(new File(dir, "index.html").toPath()), "UTF-8");
        assertTrue("relative script URLs", html.contains("src=\"app.js\"") && html.contains("href=\"style.css\""));
    }
}
