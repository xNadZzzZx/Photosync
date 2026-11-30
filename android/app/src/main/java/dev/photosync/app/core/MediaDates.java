package dev.photosync.app.core;

import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Capture-date parsing independent of Android; never changes the original file. */
public final class MediaDates {
    private MediaDates() {}
    private static final Pattern NAME = Pattern.compile("(?<!\\d)((?:19|20)\\d{2})[-_]?([01]\\d)[-_]?([0-3]\\d)(?!\\d)");

    private static long parse(String value, String pattern, TimeZone zone) {
        if (value == null) return 0;
        SimpleDateFormat fmt = new SimpleDateFormat(pattern, Locale.ROOT);
        fmt.setLenient(false);
        if (zone != null) fmt.setTimeZone(zone);
        ParsePosition pos = new ParsePosition(0);
        Date d = fmt.parse(value, pos);
        return d != null && pos.getIndex() == value.length() && d.getTime() > 0 ? d.getTime() : 0;
    }

    public static long exif(String value, String offset) {
        if (value == null) return 0;
        value = value.trim();
        if (offset != null && offset.matches("[+-]\\d{2}:\\d{2}"))
            return parse(value + offset, "yyyy:MM:dd HH:mm:ssXXX", null);
        return parse(value, "yyyy:MM:dd HH:mm:ss", null);
    }

    public static long video(String value) {
        if (value == null) return 0;
        String s = value.trim();
        TimeZone utc = TimeZone.getTimeZone("UTC");
        for (String p : new String[]{"yyyyMMdd'T'HHmmss.SSS'Z'", "yyyyMMdd'T'HHmmss'Z'",
                "yyyy-MM-dd'T'HH:mm:ss.SSSXXX", "yyyy-MM-dd'T'HH:mm:ssXXX"}) {
            long date = parse(s, p, utc);
            if (date > 0) return date;
        }
        return 0;
    }

    public static long filename(String name) {
        Matcher m = NAME.matcher(name);
        while (m.find()) {
            long date = parse(m.group(1) + m.group(2) + m.group(3), "yyyyMMdd", null);
            if (date > 0) return date;
        }
        return 0;
    }

    public static long capture(long embedded, long indexed, long named, long modified) {
        if (embedded > 0) return embedded;
        if (indexed > 0 && indexed != modified) return indexed;
        if (named > 0) return named;
        return indexed > 0 ? indexed : modified;
    }
}
