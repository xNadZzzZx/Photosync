package dev.photosync.app;

import android.content.Context;
import android.media.MediaDataSource;
import java.io.IOException;
import dev.photosync.app.core.VideoBlocks;

/** The player receives media bytes only. NAS credentials stay inside the app. */
public final class NasVideoSource extends MediaDataSource {
    private final Context app;

    private final VideoBlocks blocks;
    private NasClient client;
    private volatile boolean closed;
    private boolean offline;

    public final int quality;
    private final String path;
    private final long size;

    private NasVideoSource(Context context, Offload.Row row, int quality, String path, long size, long stamp) {
        this.app = context.getApplicationContext();

        this.quality = quality;
        this.path = path;
        this.size = size;
        String key = quality == 1 ? row.hash : "proxyv1" + row.md5 + "q" + quality + "t" + stamp;
        blocks = new VideoBlocks(this::range, size, key, Offload.get(app).cache,
                () -> Offload.cacheLimit(app), () -> Offload.floor(app));
    }

    private static int target(Context c, int setting) {
        android.net.ConnectivityManager cm = c.getSystemService(android.net.ConnectivityManager.class);
        android.net.Network network = cm.getActiveNetwork();
        android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        boolean home = false;
        if (caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                && !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
            android.net.LinkProperties links = cm.getLinkProperties(network);
            String lan = Prefs.nasLan(c);
            String host = android.net.Uri.parse(lan.contains("://") ? lan : "https://" + lan).getHost();
            if (links != null && host != null && host.matches("[0-9.]+")) {
                try {
                    java.net.InetAddress ip = java.net.InetAddress.getByName(host);
                    for (android.net.RouteInfo route : links.getRoutes())
                        if (!route.hasGateway() && !route.isDefaultRoute() && route.matches(ip)) home = true;
                } catch (IOException ignored) {}
            }
        }
        return dev.photosync.app.core.StreamQuality.choose(setting, home,
                caps == null || cm.isActiveNetworkMetered(), caps == null ? 0 : caps.getLinkDownstreamBandwidthKbps());
    }

    // Runs on the player's worker thread. Never substitute an original for a data-saving choice.
    public static NasVideoSource open(Context c, Offload.Row row, int setting) throws IOException {
        if (c.getSystemService(android.net.ConnectivityManager.class).getActiveNetwork() == null
                && row.md5 != null && setting != 1) {
            for (int q = setting == 0 ? 2 : setting; q <= (setting == 0 ? 4 : setting); q++) {
                long[] match = VideoBlocks.offline(Offload.get(c).cache.directory, "proxyv1" + row.md5 + "q" + q + "t");
                if (match == null) continue;
                NasVideoSource cached = new NasVideoSource(c, row, q, null, match[0], match[1]);
                cached.offline = true;
                return cached;
            }
            if (setting != 0) throw new IOException("Quality unavailable offline");
            NasVideoSource cached = new NasVideoSource(c, row, 1, row.nasId, row.size, 0);
            cached.offline = true;
            return cached;
        }
        int wanted = target(c, setting);
        if (wanted == 1) return new NasVideoSource(c, row, 1, row.nasId, row.size, 0);
        if (row.md5 == null || !Prefs.nasOn(c)) throw new IOException("Missing NAS details");
        NasClient nas = Prefs.nas(c, null, null).connect();
        boolean handedOff = false;
        try {
            if (nas.streamInfo(row.nasId)[0] != row.size) throw new IOException("Original changed");
            for (int q = wanted; q <= (setting == 0 ? 4 : wanted); q++) {
                String path = dev.photosync.app.core.StreamQuality.path(row.md5, q);
                long[] info;
                try { info = nas.streamInfo(path); } catch (IOException missing) { continue; }
                if (info[0] <= 0 || info[0] >= row.size) continue;
                NasVideoSource source = new NasVideoSource(c, row, q, path, info[0], info[1]);
                source.client = nas;
                handedOff = true;
                return source;
            }
            throw new IOException("No smaller stream available");
        } finally { if (!handedOff) nas.logout(); }
    }

    private synchronized byte[] range(long first, int length) throws IOException {
        if (closed || offline || !Prefs.nasOn(app)) throw new IOException("Playback stopped");
        for (int attempt = 0; ; attempt++) {
            try {
                if (client == null) client = Prefs.nas(app, null, null).connect();
                return client.videoRange(path, size, first, length);
            } catch (IOException e) {
                disconnect();
                if (attempt > 0 || closed) throw e;
            }
        }
    }
    private synchronized void disconnect() {
        if (client != null) client.logout();
        client = null;
    }
    @Override public int readAt(long pos, byte[] buffer, int offset, int size) throws IOException {
        if (closed) return -1;
        return blocks.read(pos, buffer, offset, size);
    }
    @Override public long getSize() { return size; }
    @Override public void close() {
        if (!closed) {
            closed = true;
            new Thread(this::disconnect, "PhotoSync video logout").start();
        }
    }
}
