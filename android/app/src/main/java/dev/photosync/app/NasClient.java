package dev.photosync.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

import dev.photosync.app.core.Sync;
import dev.photosync.app.core.SafePaths;

/**
 * Synology NAS through the File Station Web API. Same behaviour as nas.py on Windows:
 * home address first (fast), then QuickConnect (https://ID.quickconnect.to), deletes
 * into the NAS Recycle Bin, MD5 computed by the NAS itself and cached by size + mtime.
 */
public class NasClient implements Sync.Remote {
    public interface Md5Cache {
        String remoteMd5(String path, long size, long mtime);
        void cacheRemoteMd5(String path, long size, long mtime, String md5);
        void forgetRemote(String path);
    }

    public static class NasException extends IOException {
        public final int code;
        public NasException(String m, int code) { super(m); this.code = code; }
    }

    public static class NeedOtpException extends NasException {
        public NeedOtpException(String m, int code) { super(m, code); }
    }

    static String QC_URL = "https://%s.quickconnect.to";          // web page; only a last resort
    static String QC_GLOBAL = "https://global.quickconnect.to/Serv.php";
    static String QC_SCHEME = "https";                            // tests use http
    public static String DEVICE_NAME = "Android";      // set to the phone model by the app
    static final String[][] APIS = {
            {"SYNO.API.Auth", "6"}, {"SYNO.FileStation.List", "2"}, {"SYNO.FileStation.CreateFolder", "2"},
            {"SYNO.FileStation.Upload", "2"}, {"SYNO.FileStation.Download", "2"}, {"SYNO.FileStation.Delete", "2"},
            {"SYNO.FileStation.CopyMove", "3"}, {"SYNO.FileStation.Rename", "2"}, {"SYNO.FileStation.MD5", "2"},
            {"SYNO.FileStation.Thumb", "2"}};
    static final Set<Integer> SESSION_LOST = new HashSet<>(Arrays.asList(106, 107, 119));

    private final List<String[]> candidates = new ArrayList<>();   // {url, timeoutMs}
    private final String user, password, folder;
    private final Md5Cache cache;
    private String otp, deviceId, sid, base, via, qcId;
    private final Map<String, String[]> apis = new HashMap<>();     // api -> {path, version}
    private final Map<String, Sync.Entry> entries = new HashMap<>();

    public NasClient(String quickConnectId, String lanUrl, String user, String password, String folder,
                     Md5Cache cache, String deviceId, String otp) throws NasException {
        if (lanUrl != null && !lanUrl.trim().isEmpty()) {
            try { candidates.add(new String[]{homeAddress(lanUrl), "4000", "Home address"}); }
            catch (Exception e) { homeIssue = "Invalid home address"; }
        }
        if (quickConnectId != null && !quickConnectId.trim().isEmpty()) {
            String q = quickConnectId.trim();
            if (q.contains("://")) candidates.add(new String[]{strip(q), "30000", "Configured URL"});
            else qcId = q.split("\\.")[0];                         // "zgamer" or "zgamer.quickconnect.to"
        }
        if (candidates.isEmpty() && qcId == null) throw new NasException("No NAS address set", 0);
        this.user = user; this.password = password; this.cache = cache;
        this.deviceId = deviceId; this.otp = otp;
        this.folder = "/" + SafePaths.relative(folder.replaceAll("^/+|/+$", ""));
    }

    private static String strip(String u) { return u.replaceAll("/+$", ""); }

    public String deviceId() { return deviceId; }
    public String via() { return via; }
    private String route = "", homeIssue = "", certificateName = "";
    private boolean home;
    public String route() { return route; }
    public String homeIssue() { return homeIssue; }
    public String description() { return route + (homeIssue.isEmpty() ? "" : " · " + homeIssue); }

    static String homeAddress(String input) throws Exception {
        String s = strip(input.trim());
        boolean bare = !s.contains("://");
        java.net.URI u = new java.net.URI(bare ? "https://" + s : s);
        if (u.getHost() == null || u.getUserInfo() != null || u.getQuery() != null || u.getFragment() != null
                || !u.getPath().isEmpty() || u.getPort() > 65535 || u.getPort() == 0
                || !(u.getScheme().equalsIgnoreCase("https") || u.getScheme().equalsIgnoreCase("http")))
            throw new IOException("Invalid home address");
        return u.toString() + (bare && u.getPort() < 0 ? ":5001" : "");
    }

    NasClient certificateName(String name) throws NasException {
        certificateName = name.trim().toLowerCase(Locale.ROOT);
        if (!certificateName.isEmpty() && !certificateName.matches("[a-z0-9-]+([.][a-z0-9-]+)+"))
            throw new NasException("Enter only the DNS name on the NAS certificate", 0);
        return this;
    }

    private HttpURLConnection connection(URL url) throws IOException {
        HttpURLConnection h = (HttpURLConnection) url.openConnection();
        h.setInstanceFollowRedirects(false);
        if (home && !certificateName.isEmpty()) {
            if (!(h instanceof javax.net.ssl.HttpsURLConnection)) throw new IOException("HTTPS required");
            javax.net.ssl.HttpsURLConnection tls = (javax.net.ssl.HttpsURLConnection) h;
            javax.net.ssl.HostnameVerifier platform = tls.getHostnameVerifier();
            String expected = certificateName;
            // Keep system trust validation. Only the user's configured DNS identity can authenticate this IP.
            tls.setHostnameVerifier((host, session) -> host.equalsIgnoreCase(url.getHost())
                    && platform.verify(expected, session));
        }
        return h;
    }

    static String reason(Exception e) {
        if (e instanceof javax.net.ssl.SSLException) return "TLS certificate or handshake failed";
        if (e instanceof java.net.SocketTimeoutException) return "timed out";
        if (e instanceof java.net.UnknownHostException) return "name not found";
        if (e instanceof java.net.ConnectException) return "connection refused or unavailable";
        return "DSM unavailable (" + e.getClass().getSimpleName() + ")";
    }

    // ------------------------------------------------------------------ QuickConnect
    private static String postJson(String url, String body, int timeout) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(timeout); h.setReadTimeout(timeout);
        h.setRequestMethod("POST"); h.setDoOutput(true);
        h.setRequestProperty("Content-Type", "application/json");
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        h.setFixedLengthStreamingMode(b.length);
        try (OutputStream o = h.getOutputStream()) { o.write(b); }
        try (InputStream in = h.getInputStream()) { return readAll(in); } finally { h.disconnect(); }
    }

    /** Is this address really our NAS? (it answers with the MD5 of its server ID) */
    private static boolean pingpong(String base, String serverId, int timeout) {
        try {
            HttpURLConnection h = (HttpURLConnection) new URL(base + "/webman/pingpong.cgi?action=cors&quickconnect=true").openConnection();
            h.setConnectTimeout(timeout); h.setReadTimeout(timeout);
            String s;
            try (InputStream in = h.getInputStream()) { s = readAll(in); } finally { h.disconnect(); }
            JSONObject d = new JSONObject(s);
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            StringBuilder hex = new StringBuilder();
            for (byte x : md.digest(serverId.getBytes(StandardCharsets.UTF_8))) hex.append(String.format("%02x", x));
            return d.optBoolean("success", false) && hex.toString().equals(d.optString("ezid"));
        } catch (Exception e) { return false; }
    }

    /** Asks QuickConnect where the NAS is, like Synology's apps: home-network names, then the
     *  direct internet address (e.g. id.direct.quickconnect.to:port), then the relay. */
    private List<String[]> quickConnectAddresses() throws IOException {
        try {
            JSONObject req = new JSONObject().put("version", 1).put("command", "get_server_info")
                    .put("stop_when_error", false).put("stop_when_success", false)
                    .put("id", "dsm_portal_https").put("serverID", qcId).put("is_gofile", false);
            String url = QC_GLOBAL;
            JSONObject info = null;
            for (int i = 0; i < 3; i++) {
                info = new JSONArray(postJson(url, new JSONArray().put(req).toString(), 15000)).getJSONObject(0);
                JSONArray sites = info.optJSONArray("sites");
                if (info.optJSONObject("server") != null || sites == null || sites.length() == 0) break;
                url = "https://" + sites.getString(0) + "/Serv.php";
            }
            JSONObject server = info.optJSONObject("server");
            if (server == null) throw new NasException("QuickConnect doesn't know the ID '" + qcId + "'", 0);
            JSONObject service = info.optJSONObject("service"), smart = info.optJSONObject("smartdns");
            String sid = server.optString("serverID");
            long port = service == null ? 5001 : service.optLong("port", 5001);
            long ext = service == null ? port : service.optLong("ext_port", port);
            if (ext == 0) ext = port;
            List<String[]> out = new ArrayList<>();
            if (smart != null) {
                JSONArray lan = smart.optJSONArray("lan");
                if (lan != null) for (int i = 0; i < lan.length(); i++) out.add(new String[]{QC_SCHEME + "://" + lan.getString(i) + ":" + port, "3000", "LAN (QuickConnect discovery)"});
                if (!smart.optString("host").isEmpty()) out.add(new String[]{QC_SCHEME + "://" + smart.optString("host") + ":" + ext, "6000", "Direct (QuickConnect discovery)"});
            }
            for (String k : new String[]{"fqdn", "ddns"}) {
                String v = server.optString(k);
                if (!v.isEmpty() && !v.equals("NULL")) out.add(new String[]{QC_SCHEME + "://" + v + ":" + ext, "6000", "Direct (QuickConnect discovery)"});
            }
            List<String[]> good = new ArrayList<>();
            for (String[] c : out) if (pingpong(c[0], sid, Integer.parseInt(c[1]))) good.add(c);
            if (!good.isEmpty()) return good;
            // relay through Synology's servers: slower, but works anywhere
            JSONObject env = info.optJSONObject("env");
            String control = env == null ? "" : env.optString("control_host");
            if (!control.isEmpty()) {
                req.put("command", "request_tunnel").put("stop_when_success", true);
                String turl = QC_SCHEME.equals("https") ? "https://" + control + "/Serv.php" : url;
                JSONObject t = new JSONArray(postJson(turl, new JSONArray().put(req).toString(), 30000)).getJSONObject(0);
                JSONObject svc = t.optJSONObject("service");
                if (svc != null && svc.optLong("relay_port", 0) > 0) {
                    String host = !svc.optString("relay_dn").isEmpty() ? svc.optString("relay_dn") : svc.optString("relay_ip");
                    good.add(new String[]{QC_SCHEME + "://" + host + ":" + svc.optLong("relay_port", 0), "30000", "QuickConnect relay"});
                }
            }
            return good;
        } catch (org.json.JSONException e) {
            throw new IOException("Unexpected QuickConnect reply", e);
        }
    }

    // ------------------------------------------------------------------ connection
    public NasClient connect() throws IOException {
        StringBuilder errors = new StringBuilder();
        List<String[]> options = new ArrayList<>(candidates);
        boolean discovered = qcId == null;
        route = "";
        via = null;
        StringBuilder names = new StringBuilder();
        for (String[] a : APIS) { if (names.length() > 0) names.append(','); names.append(a[0]); }
        for (int i = 0; i < options.size() || !discovered; i++) {
            if (i == options.size()) {
                discovered = true;
                try { options.addAll(quickConnectAddresses()); }
                catch (Exception e) { errors.append("QuickConnect: ").append(reason(e)); }
                if (i == options.size()) break;
            }
            String[] c = options.get(i);
            home = c[2].equals("Home address");
            try {
                URL u = new URL(c[0] + "/webapi/query.cgi?api=SYNO.API.Info&version=1&method=query&query=" + enc(names.toString()));
                HttpURLConnection h = connection(u);
                int t = Integer.parseInt(c[1]);
                h.setConnectTimeout(t); h.setReadTimeout(t);
                if (!home) h.setInstanceFollowRedirects(true);
                if (home && h.getResponseCode() / 100 == 3) {
                    h.disconnect();
                    throw new IOException("Home address redirects");
                }
                String body;
                try (InputStream in = h.getInputStream()) { body = readAll(in); }
                String finalUrl = h.getURL().toString();      // QuickConnect redirects to its relay
                h.disconnect();
                JSONObject info = new JSONObject(body);
                if (!info.optBoolean("success", false)) throw new IOException("not a Synology NAS");
                JSONObject data = info.getJSONObject("data");
                apis.clear();
                for (String[] a : APIS) {
                    JSONObject o = data.optJSONObject(a[0]);
                    if (o == null) throw new NasException("The NAS does not offer " + a[0] + " (is File Station enabled?)", 0);
                    int v = Math.min(Integer.parseInt(a[1]), (int) o.optLong("maxVersion", 1));
                    apis.put(a[0], new String[]{o.optString("path", "entry.cgi"), String.valueOf(v)});
                }
                base = finalUrl.substring(0, finalUrl.indexOf("/webapi/"));
                via = base;
                route = base.equalsIgnoreCase(c[0]) ? c[2] : "Redirected connection";
                if (home) homeIssue = "";
                login();
                return this;
            } catch (NasException e) { throw e; }
            catch (Exception e) {
                if (home) homeIssue = "Home address: " + reason(e);
                errors.append(c[2]).append(": ").append(reason(e)).append(" | ");
            }
        }
        throw new NasException("Cannot reach the NAS. " + errors, 0);
    }

    private void login() throws IOException {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("account", user); p.put("passwd", password); p.put("session", "FileStation"); p.put("format", "sid");
        p.put("enable_device_token", "yes"); p.put("device_name", "PhotoSync-" + DEVICE_NAME);
        if (deviceId != null && !deviceId.isEmpty()) p.put("device_id", deviceId);
        if (otp != null && !otp.isEmpty()) p.put("otp_code", otp);
        JSONObject res = post("SYNO.API.Auth", "login", p);
        if (!res.optBoolean("success", false)) {
            int code = errorCode(res);
            String msg;
            switch (code) {
                case 400: msg = "wrong NAS user name or password"; break;
                case 401: msg = "this NAS account is disabled"; break;
                case 402: msg = "this NAS user may not use File Station"; break;
                case 403: throw new NeedOtpException("2-step verification code needed", code);
                case 404: throw new NeedOtpException("2-step verification code is wrong", code);
                case 406: msg = "this NAS account must set up 2-step verification first"; break;
                case 407: msg = "this device's IP is blocked by the NAS"; break;
                default: msg = "NAS login failed (error " + code + ")";
            }
            throw new NasException(msg, code);
        }
        try {
            JSONObject d = res.getJSONObject("data");
            sid = d.getString("sid");
            String did = d.optString("did", "");
            if (!did.isEmpty()) deviceId = did;      // remembered: no 2-step code next time
        } catch (org.json.JSONException e) { throw new IOException(e); }
        otp = null;
    }

    public void logout() {
        if (sid == null) return;
        try { Map<String, String> p = new HashMap<>(); p.put("session", "FileStation"); post("SYNO.API.Auth", "logout", p); }
        catch (Exception ignored) {}
        sid = null;
    }

    // ------------------------------------------------------------------ http
    private Map<String, String> form(String api, String method, Map<String, String> params) {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("api", api); f.put("version", apis.get(api)[1]); f.put("method", method);
        f.putAll(params);
        if (sid != null) f.put("_sid", sid);
        return f;
    }

    private String url(String api) { return base + "/webapi/" + apis.get(api)[0]; }

    private HttpURLConnection open(String api, String method, Map<String, String> params, int timeout) throws IOException {
        return open(api, method, params, timeout, null);
    }

    private HttpURLConnection open(String api, String method, Map<String, String> params, int timeout,
                                   String range) throws IOException {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, String> e : form(api, method, params).entrySet()) {
            if (b.length() > 0) b.append('&');
            b.append(enc(e.getKey())).append('=').append(enc(e.getValue()));
        }
        byte[] body = b.toString().getBytes(StandardCharsets.UTF_8);
        IOException last = null;
        for (int attempt = 0; attempt < 4; attempt++) {
            try {
                HttpURLConnection h = connection(new URL(url(api)));
                h.setConnectTimeout(30000); h.setReadTimeout(timeout);
                h.setRequestMethod("POST"); h.setDoOutput(true);
                h.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                if (range != null) {
                    h.setInstanceFollowRedirects(false);
                    h.setRequestProperty("Accept-Encoding", "identity");
                    h.setRequestProperty("Range", range);
                }
                h.setFixedLengthStreamingMode(body.length);
                try (OutputStream o = h.getOutputStream()) { o.write(body); }
                h.getResponseCode();
                return h;
            } catch (IOException e) {
                last = e;
                try { Thread.sleep(1000L << attempt); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }
        }
        throw new NasException("Network error talking to the NAS: " + last.getMessage(), 0);
    }

    private JSONObject post(String api, String method, Map<String, String> params) throws IOException {
        for (int attempt = 0; ; attempt++) {
            HttpURLConnection h = open(api, method, params, 120000);
            try (InputStream in = h.getInputStream()) { return new JSONObject(readAll(in)); }
            catch (org.json.JSONException e) { throw new IOException("Unexpected NAS reply", e); }
            catch (IOException e) {                    // connection dropped while reading (Wi-Fi hiccup): ask again
                if (attempt >= 3) throw new NasException("Network error talking to the NAS: " + e.getMessage(), 0);
                try { Thread.sleep(2000L << attempt); } catch (InterruptedException ie) { throw new InterruptedIOException(); }
            }
            finally { h.disconnect(); }
        }
    }

    /** The NAS's own preview of a photo or video (made by DSM), saved as a JPEG. */
    /** Read a playback segment only. Never accept an ignored range or use this as a verified original. */
    public byte[] videoRange(String path, long size, long first, int length) throws IOException {
        if (first < 0 || length <= 0 || length > 4 * 1024 * 1024 || first > size - length)
            throw new IOException("Invalid video range");
        String interval = first + "-" + (first + length - 1);
        HttpURLConnection h = open("SYNO.FileStation.Download", "download",
                p("path", arr(path), "mode", "download"), 30000, "bytes=" + interval);
        try {
            if (h.getResponseCode() != 206 ||
                    !("bytes " + interval + "/" + size).equals(h.getHeaderField("Content-Range")))
                throw new IOException("Video changed or partial playback unavailable");
            byte[] data = new byte[length];
            try (java.io.DataInputStream in = new java.io.DataInputStream(h.getInputStream())) {
                in.readFully(data);
            }
            return data;
        } finally { h.disconnect(); }
    }

    public void thumbnail(String nasPath, File dest) throws IOException {
        HttpURLConnection h = open("SYNO.FileStation.Thumb", "get", p("path", nasPath, "size", "small"), 60000);
        try {
            String ct = h.getContentType();
            if (h.getResponseCode() != 200 || h.getContentLengthLong() > 4 * 1024 * 1024 || (ct != null && (ct.contains("json") || ct.contains("html"))))
                throw new NasException("No preview from the NAS", 0);
            try (InputStream in = h.getInputStream(); OutputStream out = new FileOutputStream(dest)) {
                byte[] buf = new byte[1 << 16];
                int bytes = 0;
                for (int n; (n = in.read(buf)) > 0; ) {
                    if ((bytes += n) > 4 * 1024 * 1024) throw new IOException("Preview too large");
                    out.write(buf, 0, n);
                }
            }
        } finally { h.disconnect(); }
        if (dest.length() < 100) { dest.delete(); throw new NasException("No preview from the NAS", 0); }
    }

    private static int errorCode(JSONObject res) {
        JSONObject e = res.optJSONObject("error");
        return e == null ? 0 : (int) e.optLong("code", 0);
    }

    private JSONObject call(String api, String method, Map<String, String> params) throws IOException {
        JSONObject res = post(api, method, params);
        if (!res.optBoolean("success", false)) {
            int code = errorCode(res);
            if (SESSION_LOST.contains(code)) { login(); res = post(api, method, params); }
            if (!res.optBoolean("success", false))
                throw new NasException("NAS " + api.substring(api.lastIndexOf('.') + 1) + "." + method
                        + " failed (" + errorCode(res) + ")", errorCode(res));
        }
        JSONObject d = res.optJSONObject("data");
        return d == null ? new JSONObject() : d;
    }

    private JSONObject task(String api, Map<String, String> params) throws IOException {
        String tid = call(api, "start", params).optString("taskid");
        long t0 = System.currentTimeMillis(), delay = 200;
        Map<String, String> q = new HashMap<>();
        q.put("taskid", tid);
        try {
            while (true) {
                JSONObject st = call(api, "status", q);
                if (st.optBoolean("finished", false)) return st;
                // an MD5 the NAS hasn't finished in 2 minutes is treated like a lost one (read the file instead)
                long limit = api.endsWith(".MD5") ? 120000 : 600000;
                if (System.currentTimeMillis() - t0 > limit)
                    throw new NasException("NAS task timed out", api.endsWith(".MD5") ? 599 : 0);
                try { Thread.sleep(delay); } catch (InterruptedException e) { throw new InterruptedIOException(); }
                delay = Math.min(delay * 3 / 2, 2000);
            }
        } finally {
            try { call(api, "stop", q); } catch (IOException ignored) {}   // DSM keeps finished tasks until stopped
        }
    }

    private static Map<String, String> p(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private static String arr(String s) { return new JSONArray().put(s).toString(); }

    // ------------------------------------------------------------------ helpers
    private String abs(String rel) { return rel.isEmpty() ? folder : folder + "/" + SafePaths.relative(rel); }

    private void mkdirs(String dir) throws IOException {
        int i = dir.lastIndexOf('/');
        String parent = i > 0 ? dir.substring(0, i) : "/";
        call("SYNO.FileStation.CreateFolder", "create",
                p("folder_path", arr(parent), "name", arr(dir.substring(i + 1)), "force_parent", "true"));
    }

    private List<JSONObject> listDir(String dir) throws IOException {
        List<JSONObject> out = new ArrayList<>();
        int offset = 0;
        long expectedTotal = -1;
        Set<String> seen = new HashSet<>();
        try {
            while (true) {
                JSONObject d = call("SYNO.FileStation.List", "list", p("folder_path", dir,
                        "additional", "[\"size\",\"time\"]", "offset", String.valueOf(offset), "limit", "1000"));
                JSONArray files = d.getJSONArray("files");
                int n = files.length();
                long total = d.getLong("total");
                if (total < 0 || (expectedTotal != -1 && total != expectedTotal)
                        || offset + n > total || (n == 0 && offset < total))
                    throw new IOException("Incomplete NAS folder listing");
                expectedTotal = total;
                for (int i = 0; i < n; i++) {
                    JSONObject row = files.getJSONObject(i);
                    String name = row.getString("name");
                    if (name.isEmpty() || !seen.add(name) || !row.has("isdir") || row.has("error")
                            || row.optInt("code", 0) != 0)
                        throw new IOException("Invalid NAS folder entry");
                    out.add(row);
                }
                offset += n;
                if (offset == total) return out;
            }
        } catch (org.json.JSONException e) { throw new IOException(e); }
    }

    /** Told while the NAS works out fingerprints of files it hasn't seen before. */
    public interface ListProgress { void at(int done, int total); }
    public volatile ListProgress listProgress;

    interface Md5Fallback { String get() throws IOException; }

    String md5Of(String nasPath) throws IOException { return md5Of(nasPath, null); }

    /** MD5 worked out by the NAS. If the NAS keeps losing the task (error 599), use the fallback
     *  or, without one, download the file and work it out here. */
    private int lost599;          // NAS MD5 tasks lost in a row: after 3, stop asking it this session

    String md5Of(String nasPath, Md5Fallback fallback) throws IOException {
        for (int i = 0; i < 3 && lost599 < 3; i++) {
            try {
                String m = task("SYNO.FileStation.MD5", p("file_path", nasPath)).optString("md5").toLowerCase(Locale.ROOT);
                lost599 = 0;
                return m;
            } catch (NasException e) {
                if (e.code != 599) throw e;
                if (i == 2) lost599++;
                if (i < 2) try { Thread.sleep(1000L * (i + 1)); } catch (InterruptedException x) { throw new InterruptedIOException(); }
            }
        }
        if (fallback != null) return fallback.get();
        for (int i = 0; ; i++) {
            try { return md5ByDownload(nasPath); }
            catch (IOException e) {                    // dropped connection: try again a couple of times
                if (i >= 2 || (e instanceof NasException && ((NasException) e).code == 599)) throw e;
                try { Thread.sleep(2000L * (i + 1)); } catch (InterruptedException x) { throw new InterruptedIOException(); }
            }
        }
    }

    private String md5ByDownload(String nasPath) throws IOException {
        HttpURLConnection h = open("SYNO.FileStation.Download", "download", p("path", arr(nasPath), "mode", "download"), 900000);
        try {
            String ct = h.getContentType();
            if (ct != null && ct.contains("json")) throw new NasException("NAS could not give the file's MD5 (599)", 599);
            return md5(h.getInputStream());
        } finally { h.disconnect(); }
    }

    private static String md5(InputStream input) throws IOException {
        try (InputStream in = input) {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format(Locale.ROOT, "%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
    }

    private static String localMd5(File f) throws IOException { return md5(new FileInputStream(f)); }

    long[] streamInfo(String path) throws IOException { return info(path); }

    private long[] info(String nasPath) throws IOException {
        try {
            JSONArray rows = call("SYNO.FileStation.List", "getinfo",
                    p("path", arr(nasPath), "additional", "[\"size\",\"time\"]")).getJSONArray("files");
            if (rows.length() != 1) throw new IOException("Unexpected NAS file count");
            JSONObject f = rows.getJSONObject(0);
            if (!nasPath.equals(f.optString("path", ""))) throw new IOException("NAS returned a different path");
            if (f.has("code") && f.getInt("code") != 0) {
                int code = f.getInt("code");
                if (f.has("additional") || f.has("error")) throw new IOException("Ambiguous NAS file status");
                throw new NasException("NAS getinfo failed (" + code + ")", code);
            }
            JSONObject error = f.optJSONObject("error");
            if (error != null) throw new NasException("NAS getinfo failed (" + error.optInt("code") + ")", error.optInt("code"));
            if (f.optBoolean("isdir", false)) throw new IOException("Expected a file, found a folder: " + nasPath);
            JSONObject a = f.getJSONObject("additional");
            return new long[]{a.getLong("size"), a.getJSONObject("time").getLong("mtime")};
        } catch (org.json.JSONException | NullPointerException e) { throw new IOException("Unexpected NAS reply", e); }
    }

    /** Recheck a planned path against the NAS itself, bypassing cached checksums. */
    @Override public void assertCurrent(String path, Sync.Entry expected) throws IOException {
        String absolute = abs(path);
        long[] before;
        try { before = info(absolute); }
        catch (NasException e) {
            if (e.code == 408 && expected == null) {
                String current = absolute;
                while (current.startsWith(folder + "/")) {
                    int split = current.lastIndexOf('/');
                    String parent = current.substring(0, split), name = current.substring(split + 1);
                    try {
                        for (JSONObject item : listDir(parent))
                            if (name.equalsIgnoreCase(item.optString("name")))
                                throw new IOException("NAS file or parent still present: " + path);
                        return;
                    } catch (NasException missing) {
                        if (missing.code != 408) throw missing;
                        current = parent;
                    }
                }
                throw new IOException("Could not verify missing NAS path");
            }
            if (e.code == 408 && cache != null) cache.forgetRemote(path);
            throw e;
        }
        if (expected == null) throw new IOException("NAS path appeared since scan: " + path);
        String actual = md5Of(absolute);
        long[] after = info(absolute);
        if (!Arrays.equals(before, after) || !actual.matches("[0-9a-f]{32}"))
            throw new IOException("NAS file changed during verification: " + path);
        if (cache != null) cache.cacheRemoteMd5(path, after[0], after[1], actual);
        if (expected.size != after[0] || expected.mtimeMs / 1000 != after[1] || !actual.equals(expected.md5)) {
            entries.put(path, new Sync.Entry("md5:" + actual, after[0], after[1] * 1000, absolute, actual));
            indexChanged = true;
            throw new IOException("NAS file changed since scan: " + path);
        }
    }

    // ------------------------------------------------------------------ Remote
    @Override public Map<String, Sync.Entry> listAll() throws IOException {
        if (sid == null) connect();
        try { listDir(folder); }
        catch (NasException e) { if (e.code != 408) throw e; mkdirs(folder); }
        List<Object[]> found = new ArrayList<>();      // {rel, size, mtime}
        Deque<String> stack = new ArrayDeque<>();
        stack.push("");
        while (!stack.isEmpty()) {
            String dir = stack.pop();
            for (JSONObject f : listDir(abs(dir))) {
                String name = f.optString("name");
                String rel = SafePaths.child(dir, name);
                if (name.startsWith(".") || name.startsWith("#") || name.equals("@eaDir")) continue;
                if (f.optBoolean("isdir", false)) { stack.push(rel); continue; }
                JSONObject a = f.optJSONObject("additional");
                long size = a == null ? 0 : a.optLong("size", 0);
                JSONObject t = a == null ? null : a.optJSONObject("time");
                found.add(new Object[]{rel, size, t == null ? 0L : t.optLong("mtime", 0)});
            }
        }
        Map<String, String> md5s = new HashMap<>();
        List<Object[]> todo = new ArrayList<>();
        Map<String, String[]> idx = null;
        for (Object[] x : found) {
            if (migrationMode) { todo.add(x); continue; }
            String rel = (String) x[0];
            String m = cache == null ? null : cache.remoteMd5(rel, (Long) x[1], (Long) x[2]);
            if (m == null) {
                if (idx == null) idx = loadIndex();                      // only fetched when something is unknown
                String[] k = idx.get(rel);
                if (k != null && k[0].equals(String.valueOf(x[1])) && k[1].equals(String.valueOf(x[2]))) {
                    m = k[2];
                    if (cache != null) cache.cacheRemoteMd5(rel, (Long) x[1], (Long) x[2], m);
                }
            }
            if (m != null) md5s.put(rel, m); else todo.add(x);
        }
        if (known != null) {                         // new to this device: no need to ask, learned while downloading
            List<Object[]> need = new ArrayList<>();
            for (Object[] x : todo) if (known.contains((String) x[0])) need.add(x);
            todo = need;
        }
        if (md5s.size() < found.size() || !wroteIndex) indexChanged = true;     // keep the shared list complete
        int checked = 0;
        for (Object[] x : todo) {                    // one at a time: parallel MD5 tasks make DSM lose some (599)
            if (listProgress != null) listProgress.at(checked++, todo.size());
            String m = md5Of(abs((String) x[0]));
            md5s.put((String) x[0], m);
            if (cache != null) cache.cacheRemoteMd5((String) x[0], (Long) x[1], (Long) x[2], m);
        }
        entries.clear();
        for (Object[] x : found) {
            String rel = (String) x[0], m = md5s.get(rel);
            entries.put(rel, m != null ? new Sync.Entry("md5:" + m, (Long) x[1], (Long) x[2] * 1000, abs(rel), m)
                    : new Sync.Entry("pending:" + x[1] + ":" + x[2] + ":" + rel, (Long) x[1], (Long) x[2] * 1000, abs(rel), null));
        }
        return new HashMap<>(entries);
    }

    @Override public Sync.Entry entry(String path) { return entries.get(path); }

    /** Names of the folders directly inside the sync folder (for FoneSync: every device gets all of them). */
    public List<String> topFolders() throws IOException {
        if (sid == null) connect();
        List<String> out = new ArrayList<>();
        try {
            for (JSONObject f : listDir(folder)) {
                String n = f.optString("name");
                if (f.optBoolean("isdir", false) && !n.startsWith(".") && !n.startsWith("#") && !n.startsWith("@"))
                    out.add(SafePaths.segment(n));
            }
        } catch (NasException e) { if (e.code != 408) throw e; }
        return out;
    }

    @Override public Sync.Entry upload(File file, String rel, long mtimeMs) throws IOException {
        String nasPath = abs(rel);
        int i = nasPath.lastIndexOf('/');
        long size = file.length(), originalMtime = file.lastModified();
        String expected = localMd5(file);
        if (file.length() != size || file.lastModified() != originalMtime)
            throw new IOException("Local file changed while preparing upload: " + rel);
        Sync.Entry previous = entries.get(rel);
        if (migrationMode && previous != null)
            throw new NasException("Migration cannot overwrite " + rel, 0);
        if (previous != null) assertCurrent(rel, previous);
        // Invalidate the old fingerprint before writing: an unsuccessful upload may have changed the remote.
        if (cache != null) cache.forgetRemote(rel);
        entries.remove(rel);
        indexChanged = true;
        // New names must not overwrite a file created after this scan.
        rawUpload(file, nasPath.substring(0, i), nasPath.substring(i + 1), mtimeMs, previous != null);
        long[] si = info(nasPath);
        if (si[0] != size)
            throw new NasException("Upload to NAS incomplete (" + si[0] + " of " + size + " bytes)", 0);
        // Never substitute a local checksum for a checksum of the actual remote bytes.
        String md5 = md5Of(nasPath);
        long[] after = info(nasPath);
        if (!expected.equals(md5) || !Arrays.equals(si, after)
                || file.length() != size || file.lastModified() != originalMtime)
            throw new IOException("NAS upload verification failed: " + rel
                    + (file.length() != size || file.lastModified() != originalMtime ? " [local changed]"
                    : !Arrays.equals(si, after) ? " [remote changed]" : " [checksum mismatch]"));
        if (cache != null) cache.cacheRemoteMd5(rel, si[0], si[1], md5);
        Sync.Entry e = new Sync.Entry("md5:" + md5, si[0], si[1] * 1000, nasPath, md5);
        entries.put(rel, e);
        indexChanged = true;
        return e;
    }

    private void rawUpload(File file, String dir, String name, long mtimeMs) throws IOException {
        rawUpload(file, dir, name, mtimeMs, true);
    }

    private void rawUpload(File file, String dir, String name, long mtimeMs, boolean overwrite) throws IOException {
        Map<String, String> fields = form("SYNO.FileStation.Upload", "upload",
                p("path", dir, "create_parents", "true", "overwrite", String.valueOf(overwrite)));
        fields.remove("_sid");
        if (mtimeMs > 0) fields.put("mtime", String.valueOf(mtimeMs));
        String boundary = "----PhotoSync" + UUID.randomUUID().toString().replace("-", "");
        StringBuilder head = new StringBuilder();
        for (Map.Entry<String, String> e : fields.entrySet())
            head.append("--").append(boundary).append("\r\nContent-Disposition: form-data; name=\"")
                .append(e.getKey()).append("\"\r\n\r\n").append(e.getValue()).append("\r\n");
        head.append("--").append(boundary).append("\r\nContent-Disposition: form-data; name=\"file\"; filename=\"")
            .append(name.replace("\"", "%22")).append("\"\r\nContent-Type: application/octet-stream\r\n\r\n");
        byte[] h = head.toString().getBytes(StandardCharsets.UTF_8);
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);

        HttpURLConnection c = connection(new URL(url("SYNO.FileStation.Upload") + "?_sid=" + enc(sid)));
        c.setRequestMethod("POST"); c.setDoOutput(true);
        c.setConnectTimeout(30000); c.setReadTimeout(900000);
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        c.setFixedLengthStreamingMode(h.length + file.length() + tail.length);
        try (OutputStream o = c.getOutputStream(); InputStream in = new FileInputStream(file)) {
            o.write(h);
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
            o.write(tail);
        }
        JSONObject res;
        try (InputStream in = c.getInputStream()) { res = new JSONObject(readAll(in)); }
        catch (org.json.JSONException e) { throw new IOException("Unexpected NAS reply", e); }
        finally { c.disconnect(); }
        if (!res.optBoolean("success", false)) {
            int code = errorCode(res);
            if (SESSION_LOST.contains(code)) { login(); rawUpload(file, dir, name, mtimeMs, overwrite); return; }
            throw new NasException("Upload to NAS failed (" + code + ")", code);
        }
    }

    // ------------------------------------------------------------------ shared fingerprint list
    /**
     * A hidden file in the NAS folder listing every file's size, time and MD5, written by each device
     * after a sync. A new device reads it instead of asking the NAS for 1000s of MD5s (slow, and DSM
     * sometimes loses those tasks). Entries are only trusted when size and time still match.
     */
    static final String INDEX = ".photosync-index.json";
    private boolean indexChanged;
    /** Paths this device has or synced before: only those need a fingerprint before planning (null = all). */
    public Set<String> known;
    public boolean migrationMode;
    private static boolean wroteIndex;      // written at least once since the app started

    /** rel -> {size, md5, unix time} of files deleted (into the NAS Recycle Bin), from all devices. */
    private Map<String, String[]> tomb;
    private String activityId = "", activityName = "Android";
    private final Map<String, String[]> activityEvents = new HashMap<>();

    private JSONObject readIndex() {
        try {
            HttpURLConnection h = open("SYNO.FileStation.Download", "download", p("path", arr(abs(INDEX)), "mode", "download"), 120000);
            try {
                String ct = h.getContentType();
                if (ct != null && ct.contains("json")) return new JSONObject();          // not there yet
                return new JSONObject(readAll(h.getInputStream()));
            } finally { h.disconnect(); }
        } catch (Exception e) { return new JSONObject(); }
    }

    private static Map<String, String[]> rows(JSONObject o) {
        Map<String, String[]> m = new HashMap<>();
        if (o == null) return m;
        for (Iterator<String> it = o.keys(); it.hasNext(); ) {
            String rel = it.next();
            JSONArray a = o.optJSONArray(rel);
            if (a != null && a.length() >= 3) m.put(rel, new String[]{a.optString(0), a.optString(1), a.optString(2)});
        }
        return m;
    }

    private Map<String, String[]> loadIndex() {
        JSONObject idx = readIndex();
        if (tomb == null) tomb = rows(idx.optJSONObject("deleted"));
        return rows(idx.optJSONObject("files"));
    }

    /** MD5s of files deleted recently by any device (still in the NAS Recycle Bin). */
    public Set<String> deletedMd5s() {
        if (tomb == null) loadIndex();
        Set<String> out = new HashSet<>();
        for (String[] v : tomb.values()) if (!v[1].isEmpty()) out.add(v[1]);
        return out;
    }

    /** Writes the fingerprint list (call after a sync). */
    public void saveIndex() throws IOException {
        if (!indexChanged) return;
        JSONObject files = new JSONObject();
        try {
            for (Map.Entry<String, Sync.Entry> e : entries.entrySet()) {
                Sync.Entry x = e.getValue();
                if (x.md5 == null) continue;
                files.put(e.getKey(), new JSONArray().put(String.valueOf(x.size)).put(String.valueOf(x.mtimeMs / 1000)).put(x.md5));
            }
            Map<String, String[]> del = rows(readIndex().optJSONObject("deleted"));   // keep other devices' notes
            if (tomb != null) del.putAll(tomb);
            long old = System.currentTimeMillis() / 1000 - 180L * 86400;
            JSONObject deleted = new JSONObject();
            for (Map.Entry<String, String[]> e : del.entrySet()) {
                long t;
                try { t = Long.parseLong(e.getValue()[2]); } catch (Exception x) { t = 0; }
                if (t > old && !entries.containsKey(e.getKey()))
                    deleted.put(e.getKey(), new JSONArray().put(e.getValue()[0]).put(e.getValue()[1]).put(e.getValue()[2]));
            }
            JSONObject root = new JSONObject().put("v", 1).put("by", DEVICE_NAME).put("files", files).put("deleted", deleted);
            File tmp = File.createTempFile("photosync-index", ".json");
            try {
                try (OutputStream o = new FileOutputStream(tmp)) { o.write(root.toString().getBytes(StandardCharsets.UTF_8)); }
                rawUpload(tmp, folder, INDEX, 0);
                indexChanged = false;
                wroteIndex = true;
            } finally { tmp.delete(); }
        } catch (org.json.JSONException e) { throw new IOException(e); }
    }

    void verifyBeforeOffload(File file, Sync.Entry scanned, Sync.Entry remote) throws IOException {
        String stored = md5Of(remote.id);
        if (file.length() != scanned.size || scanned.size != remote.size ||
                !stored.equals(scanned.md5) || !stored.equals(localMd5(file)))
            throw new NasException("NAS or local file changed; keeping original", 0);
    }

    /** Advisory per-installation metadata, separate from the shared fingerprint index. */
    public void enableActivity(String id, String name) {
        if (id != null && id.matches("[0-9a-f]{32}")) {
            activityId = id;
            activityName = name == null ? "Android" : name.substring(0, Math.min(100, name.length()));
        }
    }

    private JSONObject readActivity() throws IOException {
        // Some DSM versions return an HTTP error for a missing download on first use.
        boolean directory = false, found = false;
        for (JSONObject entry : listDir(folder))
            if (".photosync-devices".equals(entry.optString("name"))) directory = true;
        if (!directory) return null;
        for (JSONObject entry : listDir(abs(".photosync-devices")))
            if ((activityId + ".json").equals(entry.optString("name"))) found = true;
        if (!found) return null;
        String path = abs(".photosync-devices/" + activityId + ".json");
        HttpURLConnection h = open("SYNO.FileStation.Download", "download",
                p("path", arr(path), "mode", "download"), 120000);
        try (InputStream in = h.getInputStream()) {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) != -1;) {
                if (data.size() + n > 8 * 1024 * 1024) throw new IOException("Device activity record too large");
                data.write(buf, 0, n);
            }
            JSONObject record = new JSONObject(data.toString("UTF-8"));
            if (!record.optBoolean("success", true)) {
                if (errorCode(record) == 408) return null;
                throw new IOException("Cannot read device activity");
            }
            if (record.optInt("v") != 1 || !activityId.equals(record.optString("id")))
                throw new IOException("Invalid device activity record");
            return record;
        } catch (org.json.JSONException e) { throw new IOException(e); }
        finally { h.disconnect(); }
    }

    public void publishActivity() throws IOException {
        if (activityId.isEmpty() || sid == null) return;
        try {
            JSONObject old = readActivity();
            Map<String, String[]> events = old == null ? new HashMap<>() : rows(old.optJSONObject("deleted"));
            events.putAll(activityEvents);
            long now = System.currentTimeMillis() / 1000;
            List<Map.Entry<String, String[]>> retained = new ArrayList<>();
            for (Map.Entry<String, String[]> row : events.entrySet()) {
                try {
                    long t = Long.parseLong(row.getValue()[2]);
                    if (t >= now - 180L * 86400 && t <= now + 86400
                            && Long.parseLong(row.getValue()[0]) >= 0
                            && row.getValue()[1].matches("[0-9a-fA-F]{32}")) retained.add(row);
                } catch (NumberFormatException ignored) {}
            }
            retained.sort((a,b) -> Long.compare(Long.parseLong(b.getValue()[2]), Long.parseLong(a.getValue()[2])));
            JSONObject deleted = new JSONObject();
            for (int i=0; i<Math.min(10000, retained.size()); i++) {
                Map.Entry<String, String[]> e = retained.get(i);
                deleted.put(e.getKey(), new JSONArray().put(e.getValue()[0]).put(e.getValue()[1]).put(e.getValue()[2]));
            }
            JSONObject root = new JSONObject().put("v",1).put("id",activityId).put("name",activityName)
                    .put("platform","Android").put("seen",now).put("deleted",deleted);
            File tmp = File.createTempFile("photosync-device", ".json");
            try {
                try (OutputStream o = new FileOutputStream(tmp)) { o.write(root.toString().getBytes(StandardCharsets.UTF_8)); }
                rawUpload(tmp, abs(".photosync-devices"), activityId + ".json", 0, old != null);
                activityEvents.clear();
            } finally { tmp.delete(); }
        } catch (org.json.JSONException e) { throw new IOException(e); }
    }

    /** Separate appearance metadata. Older clients ignore this hidden directory. */
    private static final String ALBUM_STYLES = ".photosync-album-styles";
    public Map<String,JSONObject> readAlbumStyleRecords() throws IOException {
        List<JSONObject> files;
        try { files = listDir(abs(ALBUM_STYLES)); }
        catch (NasException e) { if (e.code == 408) return new HashMap<>(); throw e; }
        Map<String,JSONObject> result = new HashMap<>();
        long total = 0;
        for (JSONObject file : files) {
            String name = file.optString("name");
            if (file.optBoolean("isdir") || !name.matches("[0-9a-f]{32}\\.json")) continue;
            if (result.size() >= 128) throw new IOException("Too many album appearance records");
            HttpURLConnection h = open("SYNO.FileStation.Download","download",
                    p("path",arr(abs(ALBUM_STYLES+"/"+name)),"mode","download"),120000);
            try (InputStream in = h.getInputStream()) {
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                for (int count; (count = in.read(buf)) != -1;) {
                    total += count;
                    if (data.size()+count > 8*1024*1024 || total > 32L*1024*1024)
                        throw new IOException("Album appearance metadata exceeds the size limit");
                    data.write(buf,0,count);
                }
                JSONObject record = new JSONObject(data.toString("UTF-8"));
                if (!record.optBoolean("success",true))
                    throw new NasException("Cannot read album appearance",errorCode(record));
                result.put(name.substring(0,32),record);
            } catch (org.json.JSONException e) { throw new IOException(e); }
            finally { h.disconnect(); }
        }
        return result;
    }

    public void writeAlbumStyleRecord(JSONObject record) throws IOException {
        String id = record.optString("id");
        if (!id.matches("[0-9a-f]{32}") || !id.equals(activityId) || record.optInt("v") != 1)
            throw new IOException("Invalid album appearance device");
        byte[] data = record.toString().getBytes(StandardCharsets.UTF_8);
        if (data.length > 8*1024*1024) throw new IOException("Album appearance metadata exceeds the size limit");
        File tmp = File.createTempFile("photosync-albums",".json");
        try {
            try (OutputStream out = new FileOutputStream(tmp)) { out.write(data); }
            rawUpload(tmp,abs(ALBUM_STYLES),id+".json",0);
        } finally { tmp.delete(); }
    }

    @Override public void download(Sync.Entry e, File dest) throws IOException {
        HttpURLConnection h = open("SYNO.FileStation.Download", "download", p("path", arr(e.id), "mode", "download"), 900000);
        try {
            String ct = h.getContentType();
            if (ct != null && ct.contains("json")) throw new NasException("Download from NAS failed", 0);
            java.security.MessageDigest md;
            try { md = java.security.MessageDigest.getInstance("MD5"); }
            catch (java.security.NoSuchAlgorithmException x) { throw new IOException(x); }
            try (InputStream in = h.getInputStream(); OutputStream out = new FileOutputStream(dest)) {
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) { md.update(buf, 0, n); out.write(buf, 0, n); }
            }
            if (dest.length() != e.size) throw new NasException("Download from NAS incomplete", 0);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format(Locale.ROOT, "%02x", b));
            String md5 = sb.toString();
            if (!md5.equals(md5Of(e.id)) || (e.md5 != null && !md5.equals(e.md5)))
                throw new NasException("NAS download checksum mismatch", 0);
            if (e.md5 == null) {
                String rel = e.id.substring(folder.length() + 1);
                if (cache != null) cache.cacheRemoteMd5(rel, e.size, e.mtimeMs / 1000, md5);
                entries.put(rel, new Sync.Entry("md5:" + md5, e.size, e.mtimeMs, e.id, md5));
                indexChanged = true;
            }
        } finally { h.disconnect(); }
    }

    @Override public void trash(String path) throws IOException {
        Sync.Entry e = entries.get(path);
        if (e == null) throw new IOException("Missing planned NAS deletion: " + path);
        if (tomb == null) loadIndex();
        assertCurrent(path, e);
        task("SYNO.FileStation.Delete", p("path", arr(e.id), "recursive", "false"));
        entries.remove(path);
        indexChanged = true;
        if (e.md5 != null) {
            String[] event = new String[]{String.valueOf(e.size), e.md5, String.valueOf(System.currentTimeMillis() / 1000)};
            tomb.put(path, event);
            if (!activityId.isEmpty()) activityEvents.put(path, event);
        }
        if (cache != null) cache.forgetRemote(path);
    }

    @Override public void move(String src, String dst) throws IOException {
        Sync.Entry e = entries.get(src);
        int i = e.id.lastIndexOf('/');
        String srcDir = e.id.substring(0, i), srcName = e.id.substring(i + 1);
        String dstPath = abs(dst);
        int j = dstPath.lastIndexOf('/');
        String dstDir = dstPath.substring(0, j), dstName = dstPath.substring(j + 1);
        if (entries.containsKey(dst)) throw new IOException("NAS move destination already existed: " + dst);
        assertCurrent(dst, null);
        assertCurrent(src, e);
        String cur = e.id;
        if (!dstDir.equals(srcDir)) {
            mkdirs(dstDir);
            task("SYNO.FileStation.CopyMove", p("path", arr(cur), "dest_folder_path", dstDir,
                    "overwrite", "false", "remove_src", "true"));
            cur = dstDir + "/" + srcName;
        }
        if (!dstName.equals(srcName)) {
            assertCurrent(dst, null);
            call("SYNO.FileStation.Rename", "rename", p("path", arr(cur), "name", arr(dstName)));
        }
        long[] si = info(dstPath);
        if (cache != null) { cache.forgetRemote(src); cache.cacheRemoteMd5(dst, si[0], si[1], e.md5); }
        entries.remove(src);
        indexChanged = true;
        entries.put(dst, new Sync.Entry(e.hash, si[0], si[1] * 1000, dstPath, e.md5));
    }

    // ------------------------------------------------------------------ util
    private static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (UnsupportedEncodingException e) { throw new RuntimeException(e); }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) bo.write(buf, 0, n);
        return bo.toString("UTF-8");
    }
}
