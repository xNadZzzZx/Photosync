package dev.photosync.app.core;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Only return fixed labels, numeric timestamps and known operations, never arbitrary log text. */
public final class LogSummary {
    private static final Pattern TIME = Pattern.compile("^\\d\\d\\.\\d\\d \\d\\d:\\d\\d");
    private static final Pattern OP = Pattern.compile("\\b(upload|download|delete_local|delete_remote|move_local|move_remote|conflict|record|forget)(?:[: ]|$)");
    private static final String[] REASONS = {"local changed", "remote changed", "checksum mismatch",
        "upload verification failed", "unexpected nas reply", "incomplete nas folder listing",
        "nas getinfo failed", "nas path appeared", "nas file changed", "nas file or parent still present",
        "tls certificate or handshake failed", "timed out", "timeout", "connection refused", "name not found",
        "invalid home address", "cannot reach the nas", "could not connect", "not enough space",
        "preview unavailable", "approval required", "different on both", "new local file", "new on drive",
        "new on nas", "skipping", "migration", "preview"};
    public final String stamp, scope, operation, reason, route;
    public final boolean error;
    public LogSummary(String line) {
        String s = line.toLowerCase(Locale.ROOT);
        Matcher time = TIME.matcher(line), op = OP.matcher(s);
        stamp = time.find() ? time.group() : "";
        scope = s.contains("fonesync") ? "FoneSync" : "PhotoSync";
        operation = op.find() ? op.group(1) : s.contains("connection via") ? "connection" : "sync";
        error = s.contains("error ") || s.contains("failed") || s.contains("couldn't") ||
                s.contains("could not connect") || s.contains("cannot reach");
        String match = "other";
        for (String token : REASONS) if (s.contains(token)) { match = token; break; }
        reason = match;
        route = s.contains("quickconnect relay") || s.contains("synr-") ? "relay" :
                s.contains("lan (quickconnect") ? "discovered LAN" :
                s.contains("direct (quickconnect") ? "discovered direct" :
                s.contains("via home address") ? "home" : "unknown";
    }
}
