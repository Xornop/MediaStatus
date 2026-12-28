package nl.xornop.mediastatus;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity {

    private TextView info;
    private Button update;
    private String error = "";
    private final Handler main = new Handler(Looper.getMainLooper());

    // Keeps the screen current: the mDNS name is only known a moment after the service starts.
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            show();
            main.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(80, 80, 80, 80);

        info = new TextView(this);
        info.setTextSize(22);
        l.addView(info);

        Button btn = new Button(this);
        btn.setText("Open app settings");
        btn.setOnClickListener(v -> openSettings());
        l.addView(btn);

        update = new Button(this);
        update.setOnClickListener(v -> {
            if (Updater.available == null) Updater.check(this);
            else Updater.install(this);
            show();
        });
        l.addView(update);
        setContentView(l);
    }

    private void openSettings() {
        // On Google TV the switch can't be changed on the screen that
        // ACTION_NOTIFICATION_LISTENER_SETTINGS opens, but it can when reached through Apps.
        for (String action : new String[]{Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS,
                Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS}) {
            try {
                startActivity(new Intent(action));
                return;
            } catch (Exception ignored) {}
        }
        error = "\n\nSettings are not available on this TV. Run this from a computer:\n"
                + "adb shell cmd notification allow_listener "
                + "nl.xornop.mediastatus/nl.xornop.mediastatus.MediaListener";
        show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh.run();
    }

    @Override
    protected void onPause() {
        main.removeCallbacks(refresh);
        super.onPause();
    }

    private void show() {
        String enabled = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
        boolean ok = enabled != null && enabled.contains(getPackageName());
        String host = MdnsResponder.host;
        String text = "Status: " + (ok ? "notification access ON" : "notification access OFF")
                + (ok ? "" : "\nSelect the button below, then go to Special app access"
                        + " > Notification access > Media Status.")
                + "\n\nAvailable at two URLs:"
                + "\nIP: " + url(ip())
                + "\nmDNS: " + (host == null ? "not available yet" : url(host))
                + "\n\n" + MediaListener.json
                + "\n\nVersion " + Updater.installedVersion(this)
                + (Updater.status.isEmpty() ? "" : "\n" + Updater.status) + error;
        if (!text.contentEquals(info.getText())) info.setText(text);

        String version = Updater.available;
        String label = version == null ? "Check for updates" : "Install update " + version;
        if (!label.contentEquals(update.getText())) update.setText(label);
    }

    private static String url(String host) {
        return "http://" + host + ":" + MediaListener.PORT;
    }

    private String ip() {
        MdnsResponder.Local local = MdnsResponder.Local.find();
        return local == null ? "?" : local.address.getHostAddress();
    }
}
