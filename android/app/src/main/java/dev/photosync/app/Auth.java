package dev.photosync.app;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

import com.google.android.gms.auth.GoogleAuthUtil;
import com.google.android.gms.auth.api.identity.AuthorizationRequest;
import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.common.api.Scope;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;

import java.io.IOException;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

/** Google Drive access tokens through Google Play services (no password ever reaches this app). */
public final class Auth {
    public static final String DRIVE_SCOPE = "https://www.googleapis.com/auth/drive";
    public static final int REQUEST_CODE = 4711;

    private Auth() {}

    static Task<AuthorizationResult> request(Context ctx) {
        AuthorizationRequest req = AuthorizationRequest.builder()
                .setRequestedScopes(Collections.singletonList(new Scope(DRIVE_SCOPE)))
                .build();
        return Identity.getAuthorizationClient(ctx).authorize(req);
    }

    public interface Done { void result(boolean ok, String message); }

    /** Called from the screen: shows Google's account/consent page if needed. */
    public static void signIn(Activity a, Done done) {
        request(a).addOnSuccessListener(r -> {
            if (r.hasResolution()) {
                PendingIntent pi = r.getPendingIntent();
                try {
                    a.startIntentSenderForResult(pi.getIntentSender(), REQUEST_CODE, null, 0, 0, 0);
                } catch (Exception e) { done.result(false, "Could not open Google sign-in: " + e.getMessage()); }
            } else done.result(true, "Signed in to Google Drive");
        }).addOnFailureListener(e -> done.result(false, "Sign-in failed: " + e.getMessage()));
    }

    public static boolean handleResult(Activity a, Intent data) {
        try {
            AuthorizationResult r = Identity.getAuthorizationClient(a).getAuthorizationResultFromIntent(data);
            return r.getAccessToken() != null;
        } catch (Exception e) { return false; }
    }

    /** Background use (SyncWorker): never shows UI. */
    public static DriveClient.Tokens background(Context ctx) {
        return new DriveClient.Tokens() {
            String cached;
            @Override public String get() throws IOException {
                if (cached != null) return cached;
                try {
                    AuthorizationResult r = Tasks.await(request(ctx), 60, TimeUnit.SECONDS);
                    if (r.hasResolution() || r.getAccessToken() == null)
                        throw new IOException("Google sign-in needed - open PhotoSync and tap Sign in");
                    return cached = r.getAccessToken();
                } catch (IOException e) { throw e; }
                catch (Exception e) { throw new IOException("Could not get Google token: " + e.getMessage(), e); }
            }
            @Override public void invalidate(String token) {
                cached = null;
                try { GoogleAuthUtil.clearToken(ctx, token); } catch (Exception ignored) {}
            }
        };
    }
}
