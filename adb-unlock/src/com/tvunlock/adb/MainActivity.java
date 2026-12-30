package com.tvunlock.adb;

import android.app.Activity;
import android.content.ContentResolver;
import android.graphics.Color;
import android.os.Bundle;
import android.provider.Settings;
import android.text.method.ScrollingMovementMethod;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * TV ADB Unlock
 *
 * A one-screen app that tries to enable ADB by writing the relevant secure-settings keys.
 * It needs WRITE_SECURE_SETTINGS, which locked "user" firmware denies to sideloaded apps
 * (every write then throws and NOTHING is changed), but which eng/userdebug firmware grants.
 *
 * Writing adb_wifi_enabled=1 on Android 11 starts the TLS ADB service on a random port,
 * announced over mDNS as _adb-tls-connect._tcp. adb_enabled=1 is the classic USB/ADB flag.
 * The app has no INTERNET permission and only ever writes the value 1 to these keys.
 */
public class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        TextView tv = new TextView(this);
        tv.setTextSize(15f);
        tv.setPadding(48, 48, 48, 48);
        tv.setTextColor(Color.WHITE);
        tv.setBackgroundColor(Color.BLACK);
        tv.setMovementMethod(new ScrollingMovementMethod());

        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        setContentView(sv);

        tv.setText(run());
    }

    private String run() {
        ContentResolver cr = getContentResolver();
        StringBuilder sb = new StringBuilder();
        sb.append("TV ADB Unlock\n");
        sb.append("================\n\n");

        // Keys we attempt to set to 1 in Settings.Global.
        String[] globalKeys = {
                "adb_enabled",                   // classic ADB master switch
                "adb_wifi_enabled",              // Android 11 wireless debugging trigger
                "development_settings_enabled",  // makes Developer options page usable
                "device_provisioned"             // already 1 on a set-up device; idempotent
        };

        sb.append("Writing Settings.Global:\n");
        for (String key : globalKeys) {
            sb.append("  ").append(key).append("  ->  ")
              .append(putGlobal(cr, key, 1)).append('\n');
        }

        sb.append("\nWriting Settings.Secure:\n");
        sb.append("  adb_enabled  ->  ").append(putSecure(cr, "adb_enabled", 1)).append('\n');
        sb.append("  user_setup_complete  ->  ").append(putSecure(cr, "user_setup_complete", 1)).append('\n');

        sb.append("\nRead-back:\n");
        for (String key : globalKeys) {
            sb.append("  Global.").append(key).append(" = ").append(getGlobal(cr, key)).append('\n');
        }
        sb.append("  Secure.adb_enabled = ").append(getSecure(cr, "adb_enabled")).append('\n');

        boolean ok = getGlobal(cr, "adb_enabled") == 1
                || getGlobal(cr, "adb_wifi_enabled") == 1
                || getSecure(cr, "adb_enabled") == 1;

        sb.append("\nRESULT: ");
        if (ok) {
            sb.append("SUCCESS - ADB is now enabled.\n\n");
            sb.append("On the PC run:\n");
            sb.append("  adb mdns services        (look for _adb-tls-connect._tcp)\n");
            sb.append("  adb connect <ip>:<port>\n");
            sb.append("...or just try:\n");
            sb.append("  adb connect 192.168.0.104:5555\n");
            sb.append("Leave this screen open until the PC is connected.\n");
        } else {
            sb.append("DENIED - this firmware blocks WRITE_SECURE_SETTINGS.\n");
            sb.append("Nothing on the device was changed. (Every write above should\n");
            sb.append("show SecurityException.) A software-only unlock is not possible.\n");
        }
        return sb.toString();
    }

    private String putGlobal(ContentResolver cr, String key, int value) {
        try {
            Settings.Global.putInt(cr, key, value);
            return "OK";
        } catch (Throwable t) {
            return t.getClass().getSimpleName();
        }
    }

    private String putSecure(ContentResolver cr, String key, int value) {
        try {
            Settings.Secure.putInt(cr, key, value);
            return "OK";
        } catch (Throwable t) {
            return t.getClass().getSimpleName();
        }
    }

    private int getGlobal(ContentResolver cr, String key) {
        try {
            return Settings.Global.getInt(cr, key, -1);
        } catch (Throwable t) {
            return -2;
        }
    }

    private int getSecure(ContentResolver cr, String key) {
        try {
            return Settings.Secure.getInt(cr, key, -1);
        } catch (Throwable t) {
            return -2;
        }
    }
}
