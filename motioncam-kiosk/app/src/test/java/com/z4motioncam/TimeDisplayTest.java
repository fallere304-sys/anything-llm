package com.z4motioncam;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

/**
 * The web pages show Japan time on any phone. No JavaScript engine is available to these tests, so
 * they check that the pages do not read a date in the viewing device's time zone.
 * (The arithmetic itself is tested in the PC viewer's e2e/timeline.test.js.)
 */
public class TimeDisplayTest {
    private static final String VIEWER = "../xperia-z4-motion-camera/viewer/internal/web/static/";
    private static final String[] PAGES = {
            VIEWER + "timeline.js", VIEWER + "app.js", "app/src/main/assets/index.html", "gas-viewer/Index.html"};
    private static final Pattern DEVICE_ZONE = Pattern.compile(
            "\\.get(FullYear|Month|Date|Day|Hours|Minutes|Seconds|TimezoneOffset)\\("
                    + "|toLocale(Date|Time)?String\\(|new Date\\([^()]*\\.value\\)");

    @Test
    public void noPageReadsADateInTheViewingDevicesZone() throws IOException {
        List<String> found = new ArrayList<>();
        for (String page : PAGES) {
            String text = new String(Files.readAllBytes(new File(page).toPath()), Charset.forName("UTF-8"));
            Matcher m = DEVICE_ZONE.matcher(text);
            while (m.find()) found.add(page + ": " + m.group());
        }
        assertEquals("[]", found.toString());
    }
}
