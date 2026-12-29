package dev.photosync.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;

import dev.photosync.app.core.Sync;
import dev.photosync.app.core.SafePaths;

/** Google Drive REST v3 with HttpURLConnection. Same behaviour as drive.py on Windows. */
public class DriveClient implements Sync.Remote {
    public interface Tokens {
        String get() throws IOException;
        void invalidate(String token);
    }

    static String API = "https://www.googleapis.com/drive/v3";
    static String UPLOAD = "https://www.googleapis.com/upload/drive/v3";
    static final String FOLDER = "application/vnd.google-apps.folder";
    static final String FIELDS = "id,name,mimeType,md5Checksum,sha256Checksum,size,modifiedTime";

    private final Tokens tokens;
    private final String folderPath;
    private String rootId;
    private final Map<String, String> folders = new HashMap<>();
    private final Map<String, Sync.Entry> entries = new HashMap<>();

    public DriveClient(Tokens tokens, String folderPath) {
        this.tokens = tokens;
        this.folderPath = folderPath.replaceAll("^/+|/+$", "");
    }

    // ---------------------------------------------------------------- http
    private HttpURLConnection open(String method, String url, JSONObject body, Map<String, String> headers)
            throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            String tok = tokens.get();
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(30000);
            c.setReadTimeout(120000);
            if (method.equals("PATCH")) {           // HttpURLConnection has no PATCH
                c.setRequestMethod("POST");
                c.setRequestProperty("X-HTTP-Method-Override", "PATCH");
            } else c.setRequestMethod(method);
            c.setRequestProperty("Authorization", "Bearer " + tok);
            if (headers != null) for (Map.Entry<String, String> h : headers.entrySet()) c.setRequestProperty(h.getKey(), h.getValue());
            if (body != null) {
                byte[] b = body.toString().getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                c.setFixedLengthStreamingMode(b.length);
                try (OutputStream o = c.getOutputStream()) { o.write(b); }
            }
            int code;
            try { code = c.getResponseCode(); } catch (IOException e) { last = e; sleep(attempt); continue; }
            if (code < 300) return c;
            String err = readError(c);
            if (code == 401) { tokens.invalidate(tok); last = new IOException("Drive 401: " + err); continue; }
            if (code == 429 || code >= 500 || (code == 403 && err.contains("rateLimit"))) {
                last = new IOException("Drive " + code + ": " + err); sleep(attempt); continue;
            }
            throw new IOException("Drive " + code + " on " + method + ": " + err);
        }
        throw last;
    }

    private JSONObject json(String method, String url, JSONObject body) throws IOException {
        HttpURLConnection c = open(method, url, body, null);
        try (InputStream in = c.getInputStream()) {
            String s = readAll(in);
            return s.isEmpty() ? new JSONObject() : new JSONObject(s);
        } catch (org.json.JSONException e) { throw new IOException(e); }
        finally { c.disconnect(); }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) bo.write(buf, 0, n);
        return bo.toString("UTF-8");
    }

    private static String readError(HttpURLConnection c) {
        try (InputStream in = c.getErrorStream()) {
            String s = in == null ? "" : readAll(in);
            return s.length() > 300 ? s.substring(0, 300) : s;
        } catch (IOException e) { return ""; }
        finally { c.disconnect(); }
    }

    private static void sleep(int attempt) {
        try { Thread.sleep(1000L << attempt); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (UnsupportedEncodingException e) { throw new RuntimeException(e); }
    }

    // ---------------------------------------------------------------- folders
    private List<JSONObject> children(String folderId) throws IOException {
        List<JSONObject> out = new ArrayList<>();
        String q = enc("'" + folderId + "' in parents and trashed = false");
        String page = null;
        try {
            do {
                String url = API + "/files?pageSize=1000&spaces=drive&q=" + q
                        + "&fields=" + enc("nextPageToken,files(" + FIELDS + ")")
                        + (page != null ? "&pageToken=" + enc(page) : "");
                JSONObject res = json("GET", url, null);
                JSONArray files = res.optJSONArray("files");
                if (files != null) for (int i = 0; i < files.length(); i++) out.add(files.getJSONObject(i));
                page = res.optString("nextPageToken", null);
                if (page != null && page.isEmpty()) page = null;
            } while (page != null);
        } catch (org.json.JSONException e) { throw new IOException(e); }
        return out;
    }

    private String createFolder(String name, String parent) throws IOException {
        try {
            JSONObject m = new JSONObject().put("name", name).put("mimeType", FOLDER)
                    .put("parents", new JSONArray().put(parent));
            return json("POST", API + "/files?fields=id", m).getString("id");
        } catch (org.json.JSONException e) { throw new IOException(e); }
    }

    private void resolveRoot() throws IOException {
        String id = "root";
        for (String part : folderPath.split("/")) {
            if (part.isEmpty()) continue;
            String found = null;
            for (JSONObject c : children(id))
                if (FOLDER.equals(c.optString("mimeType")) && part.equals(c.optString("name"))) { found = c.optString("id"); break; }
            id = found != null ? found : createFolder(part, id);
        }
        rootId = id;
    }

    private String folderFor(String rel) throws IOException {
        int i = rel.lastIndexOf('/');
        String dir = i >= 0 ? rel.substring(0, i) : "";
        String id = folders.get(dir);
        if (id == null) {
            String parent = folderFor(dir);
            id = createFolder(dir.substring(dir.lastIndexOf('/') + 1), parent);
            folders.put(dir, id);
        }
        return id;
    }

    // ---------------------------------------------------------------- Remote
    @Override public Map<String, Sync.Entry> listAll() throws IOException {
        if (rootId == null) resolveRoot();
        folders.clear(); entries.clear();
        folders.put("", rootId);
        Deque<String> stack = new ArrayDeque<>();
        stack.push("");
        while (!stack.isEmpty()) {
            String dir = stack.pop();
            for (JSONObject f : children(folders.get(dir))) {
                String name = f.optString("name");
                if (!FOLDER.equals(f.optString("mimeType")) && !f.has("md5Checksum")) continue;
                String rel = SafePaths.child(dir, name);
                if (FOLDER.equals(f.optString("mimeType"))) { folders.put(rel, f.optString("id")); stack.push(rel); }
                else if (f.has("md5Checksum") && !name.startsWith(".")) {
                    Sync.Entry e = toEntry(f);
                    Sync.Entry old = entries.get(rel);
                    if (old == null || e.mtimeMs > old.mtimeMs) entries.put(rel, e);  // duplicates: newest wins
                }
            }
        }
        return new HashMap<>(entries);
    }

    private static Sync.Entry toEntry(JSONObject f) {
        String md5 = f.optString("md5Checksum"), sha = f.optString("sha256Checksum", "");
        return new Sync.Entry(sha.isEmpty() ? "md5:" + md5 : sha, f.optLong("size", 0),
                parseTime(f.optString("modifiedTime", "")), f.optString("id"), md5);
    }

    /** Resolved destination ID is stable across token refreshes and distinguishes Drive folders. */
    public String approvalRootId() throws IOException {
        if ("root".equals(rootId)) return json("GET", API + "/files/root?fields=id", null).optString("id", "");
        return rootId == null ? "" : rootId;
    }

    @Override public Sync.Entry entry(String path) { return entries.get(path); }

    @Override public Sync.Entry upload(File file, String rel, long mtimeMs) throws IOException {
        SafePaths.relative(rel);
        try {
            JSONObject meta = new JSONObject();
            if (mtimeMs > 0) meta.put("modifiedTime", formatTime(mtimeMs));
            Sync.Entry existing = entries.get(rel);
            String url, method;
            if (existing != null) {
                url = UPLOAD + "/files/" + existing.id + "?uploadType=resumable&fields=" + enc(FIELDS);
                method = "PATCH";
            } else {
                url = UPLOAD + "/files?uploadType=resumable&fields=" + enc(FIELDS);
                method = "POST";
                meta.put("name", rel.substring(rel.lastIndexOf('/') + 1))
                    .put("parents", new JSONArray().put(folderFor(rel)));
            }
            Map<String, String> h = new HashMap<>();
            h.put("X-Upload-Content-Length", String.valueOf(file.length()));
            HttpURLConnection start = open(method, url, meta, h);
            String session = start.getHeaderField("Location");
            start.disconnect();
            if (session == null) throw new IOException("Drive did not return an upload session");

            HttpURLConnection put = (HttpURLConnection) new URL(session).openConnection();
            put.setRequestMethod("PUT");
            put.setDoOutput(true);
            put.setConnectTimeout(30000);
            put.setReadTimeout(600000);
            put.setFixedLengthStreamingMode(file.length());
            try (OutputStream o = put.getOutputStream(); InputStream in = new FileInputStream(file)) {
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
            }
            int code = put.getResponseCode();
            if (code >= 300) throw new IOException("Upload failed " + code + ": " + readError(put));
            JSONObject res;
            try (InputStream in = put.getInputStream()) { res = new JSONObject(readAll(in)); }
            finally { put.disconnect(); }
            Sync.Entry e = toEntry(res);
            entries.put(rel, e);
            return e;
        } catch (org.json.JSONException e) { throw new IOException(e); }
    }

    void thumbnail(String id, File dest) throws IOException {
        JSONObject meta = json("GET", API + "/files/" + enc(id) + "?fields=thumbnailLink", null);
        URL url = new URL(meta.optString("thumbnailLink", ""));
        if (!"https".equals(url.getProtocol()) || !url.getHost().endsWith(".googleusercontent.com"))
            throw new IOException("No Drive preview");
        HttpURLConnection h = open("GET", url.toString(), null, null);
        try (InputStream in = h.getInputStream(); OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[16384];
            int bytes = 0;
            for (int n; (n = in.read(buf)) > 0;) {
                if ((bytes += n) > 4 * 1024 * 1024) throw new IOException("Preview too large");
                out.write(buf, 0, n);
            }
        } finally { h.disconnect(); }
    }

    @Override public void download(Sync.Entry e, File dest) throws IOException {
        HttpURLConnection c = open("GET", API + "/files/" + e.id + "?alt=media", null, null);
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        } finally { c.disconnect(); }
    }

    @Override public void trash(String path) throws IOException {
        SafePaths.relative(path);
        Sync.Entry e = entries.remove(path);
        try { json("PATCH", API + "/files/" + e.id + "?fields=id", new JSONObject().put("trashed", true)); }
        catch (org.json.JSONException ex) { throw new IOException(ex); }
    }

    @Override public void move(String src, String dst) throws IOException {
        SafePaths.relative(src); SafePaths.relative(dst);
        Sync.Entry e = entries.get(src);
        try {
            JSONArray parents = json("GET", API + "/files/" + e.id + "?fields=parents", null).optJSONArray("parents");
            StringBuilder remove = new StringBuilder();
            if (parents != null) for (int i = 0; i < parents.length(); i++) {
                if (i > 0) remove.append(',');
                remove.append(parents.getString(i));
            }
            String url = API + "/files/" + e.id + "?fields=id&addParents=" + enc(folderFor(dst))
                    + "&removeParents=" + enc(remove.toString());
            json("PATCH", url, new JSONObject().put("name", dst.substring(dst.lastIndexOf('/') + 1)));
        } catch (org.json.JSONException ex) { throw new IOException(ex); }
        entries.put(dst, entries.remove(src));
    }

    // ---------------------------------------------------------------- time
    static String formatTime(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date(ms));
    }

    static long parseTime(String s) {
        if (s == null || s.isEmpty()) return 0;
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            return f.parse(s).getTime();
        } catch (java.text.ParseException e) { return 0; }
    }
}
