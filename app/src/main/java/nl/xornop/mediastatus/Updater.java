package nl.xornop.mediastatus;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.atomic.AtomicBoolean;

/** Looks for a newer release on GitHub and installs it, both only when the user asks for it. */
public class Updater extends BroadcastReceiver {

    private static final String LATEST =
            "https://api.github.com/repos/Xornop/MediaStatus/releases/latest";
    private static final String DOWNLOADS = "https://github.com/Xornop/MediaStatus/releases/download/";

    // Version name of a newer release (such as "1.5"), or null while there is none.
    static volatile String available;
    // What the user should know about the last check or installation.
    static volatile String status = "";

    private static volatile String apkUrl;
    private static final AtomicBoolean busy = new AtomicBoolean();

    /** Asks GitHub for the latest release. The result ends up in available and status. */
    static void check(Context context) {
        if (!busy.compareAndSet(false, true)) return;
        status = "Checking for updates...";
        String installed = installedVersion(context);
        new Thread(() -> {
            try {
                JSONObject release = new JSONObject(readText(LATEST));
                String version = release.getString("tag_name").replaceFirst("^v", "");
                if (!isNewer(version, installed)) {
                    status = "You have the latest version.";
                } else {
                    apkUrl = findApk(release);
                    available = version;
                    status = "Version " + version + " is available.";
                }
            } catch (Exception e) {
                status = "Update check failed: " + e.getMessage();
            } finally {
                busy.set(false);
            }
        }, "mediastatus-update-check").start();
    }

    private static String findApk(JSONObject release) throws Exception {
        JSONArray assets = release.getJSONArray("assets");
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.getJSONObject(i);
            String url = asset.getString("browser_download_url");
            if (asset.getString("name").equals("mediastatus.apk") && url.startsWith(DOWNLOADS)) return url;
        }
        throw new IOException("the new release has no mediastatus.apk");
    }

    static String installedVersion(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    /** Compares versions such as "1.10" and "1.9.2" number by number. */
    static boolean isNewer(String candidate, String installed) {
        try {
            String[] a = candidate.split("\\.");
            String[] b = installed.split("\\.");
            for (int i = 0; i < Math.max(a.length, b.length); i++) {
                int x = i < a.length ? Integer.parseInt(a[i]) : 0;
                int y = i < b.length ? Integer.parseInt(b[i]) : 0;
                if (x != y) return x > y;
            }
        } catch (NumberFormatException ignored) {}
        return false;
    }

    /** Downloads the update and hands it to Android, which asks the user to confirm. */
    static void install(Context context) {
        if (apkUrl == null || !busy.compareAndSet(false, true)) return;
        status = "Downloading update...";
        Context app = context.getApplicationContext();
        new Thread(() -> {
            PackageInstaller installer = app.getPackageManager().getPackageInstaller();
            int id = -1;
            try {
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                        PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(app.getPackageName());
                id = installer.createSession(params);
                try (PackageInstaller.Session session = installer.openSession(id)) {
                    try (InputStream in = open(apkUrl);
                         OutputStream out = session.openWrite("mediastatus.apk", 0, -1)) {
                        copy(in, out);
                        session.fsync(out);
                    }
                    // Android adds the result to this intent, so it has to be mutable.
                    int flags = PendingIntent.FLAG_UPDATE_CURRENT
                            | (android.os.Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                    status = "Waiting for confirmation...";
                    session.commit(PendingIntent.getBroadcast(app, id,
                            new Intent(app, Updater.class), flags).getIntentSender());
                }
            } catch (Exception e) {
                if (id != -1) {
                    try { installer.abandonSession(id); } catch (Exception ignored) {}
                }
                status = "Update failed: " + e.getMessage();
            } finally {
                busy.set(false);
            }
        }, "mediastatus-update").start();
    }

    /** Receives the installation result from Android. */
    @Override
    public void onReceive(Context context, Intent intent) {
        int result = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        switch (result) {
            case PackageInstaller.STATUS_PENDING_USER_ACTION:
                try {
                    Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                    context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (Exception e) {
                    status = "Update failed: could not open the confirmation screen.";
                }
                break;
            case PackageInstaller.STATUS_SUCCESS:
                status = "";
                break;
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                status = "Update cancelled.";
                break;
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
                status = "Update failed: the installed app has a different signature. "
                        + "Uninstall it and install the new version by hand once.";
                break;
            default:
                status = "Update failed: "
                        + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        }
    }

    private static InputStream open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", "MediaStatus");
        if (c.getResponseCode() != 200) {
            c.disconnect();
            throw new IOException("GitHub answered " + c.getResponseCode());
        }
        return c.getInputStream();
    }

    private static String readText(String url) throws IOException {
        try (InputStream in = open(url)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            copy(in, out);
            return out.toString("UTF-8");
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
    }
}
