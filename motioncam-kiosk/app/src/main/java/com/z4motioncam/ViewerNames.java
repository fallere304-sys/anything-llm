package com.z4motioncam;

import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.Locale;
import java.util.TimeZone;

/** Recording names are {@code yyyyMMdd_HHmmss(_n).mp4} in the camera's own clock. */
final class ViewerNames {
    private ViewerNames() {}

    static boolean validName(String name) {
        return name != null && RecordingStore.NAME.matcher(name).matches();
    }

    /** Parses names in one time zone; not thread safe (make one per use). */
    static final class Parser {
        private final SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US);

        Parser(TimeZone tz) {
            fmt.setTimeZone(tz);
            fmt.setLenient(false);
        }

        /** Start time (epoch ms) of the recording, or -1 when the name is not a recording name. */
        long startMs(String name) {
            if (!validName(name)) return -1;
            java.util.Date d = fmt.parse(name.substring(0, 15), new ParsePosition(0));
            return d == null ? -1 : d.getTime();
        }
    }

    /** A camera whose clock runs at a fixed offset from UTC (Japan: 540 minutes). */
    static TimeZone fixedZone(int offsetMinutes) {
        return new java.util.SimpleTimeZone(offsetMinutes * 60_000, "camera");
    }
}
