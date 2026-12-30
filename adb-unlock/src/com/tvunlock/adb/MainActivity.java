package com.tvunlock.adb;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.method.ScrollingMovementMethod;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * TV ADB Unlock + BadBox scanner
 *
 * Two jobs, both from a normal (non-root) app:
 *
 *  1. SCAN for the BadBox proxy malware common on Allwinner H713 projectors by checking
 *     whether the known dropper/backdoor packages are installed and enabled, plus the
 *     fake "ADT-3" model spoof. This needs no special permission (only <queries> in the
 *     manifest so the packages are visible on Android 11).
 *
 *  2. ENABLE ADB by writing adb_enabled / adb_wifi_enabled via WRITE_SECURE_SETTINGS.
 *     On a locked "user" build the writes throw and nothing changes; on eng/userdebug
 *     firmware they succeed. The actual malware *removal* is done from the PC over adb
 *     (pm disable-user / pm clear) - a sandboxed app cannot disable other apps itself.
 *
 * No INTERNET permission: this app cannot phone home.
 */
public class MainActivity extends Activity {

    /** Known BadBox indicators of compromise (package names). */
    private static final String[] BADBOX_PKGS = {
            "com.android.umanalytics.yiyou",   // dropper
            "com.android.umanalytics.kege",    // dropper (variant name)
            "com.android.sysapp",              // OTA-channel backdoor
            "com.cloudmedia.testapk",          // bundled factory-test app
            "com.google.adtest",               // 2nd-stage loader
            "com.fotas.wanapp"                 // 2nd-stage loader (real name)
    };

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

        tv.setText(scanBadBox() + "\n" + enableAdb());
    }

    // ---- 1. BadBox scan ------------------------------------------------------

    private String scanBadBox() {
        PackageManager pm = getPackageManager();
        StringBuilder sb = new StringBuilder();
        sb.append("TV ADB Unlock\n================\n\n");
        sb.append("BadBox scan:\n");

        boolean anyActive = false, anyDisabled = false;
        for (String pkg : BADBOX_PKGS) {
            String status = pkgStatus(pm, pkg);
            if ("ACTIVE".equals(status)) anyActive = true;
            else if ("disabled".equals(status)) anyDisabled = true;
            sb.append("  ").append(status.equals("absent") ? "[ ]" : (status.equals("ACTIVE") ? "[!]" : "[x]"))
              .append(' ').append(pkg).append("  ->  ").append(status).append('\n');
        }

        String model = Build.MODEL;
        boolean spoof = "ADT-3".equalsIgnoreCase(model);
        sb.append("  ").append(spoof ? "[!]" : "[ ]")
          .append(" ro.product.model = ").append(model)
          .append(spoof ? "  (fake Google ADT-3 - spoof)" : "").append('\n');

        sb.append("\n  VERDICT: ");
        if (anyActive) {
            sb.append("BADBOX ACTIVE - malware is installed and enabled.\n");
            sb.append("  Neutralize from the PC over adb:\n");
            sb.append("    adb shell pm disable-user --user 0 <package>\n");
            sb.append("    adb shell pm clear <package>\n");
        } else if (anyDisabled) {
            sb.append("BadBox present but DISABLED - previously neutralized.\n");
            sb.append("  (Files remain in /system; a factory reset would re-activate them.)\n");
        } else {
            sb.append("no known BadBox indicators found.\n");
        }
        return sb.toString();
    }

    /** ACTIVE (installed+enabled), disabled (installed but off), or absent. */
    private String pkgStatus(PackageManager pm, String pkg) {
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            int st = pm.getApplicationEnabledSetting(pkg);
            boolean enabled;
            switch (st) {
                case PackageManager.COMPONENT_ENABLED_STATE_DISABLED:
                case PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER:
                case PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED:
                    enabled = false;
                    break;
                case PackageManager.COMPONENT_ENABLED_STATE_ENABLED:
                    enabled = true;
                    break;
                default: // COMPONENT_ENABLED_STATE_DEFAULT
                    enabled = ai.enabled;
            }
            return enabled ? "ACTIVE" : "disabled";
        } catch (PackageManager.NameNotFoundException e) {
            return "absent";
        }
    }

    // ---- 2. ADB enable -------------------------------------------------------

    private String enableAdb() {
        ContentResolver cr = getContentResolver();
        StringBuilder sb = new StringBuilder();

        String[] globalKeys = {
                "adb_enabled",
                "adb_wifi_enabled",
                "development_settings_enabled",
                "device_provisioned"
        };

        sb.append("ADB enable (Settings.Global):\n");
        for (String key : globalKeys) {
            sb.append("  ").append(key).append("  ->  ").append(putGlobal(cr, key, 1)).append('\n');
        }
        sb.append("  Secure.adb_enabled  ->  ").append(putSecure(cr, "adb_enabled", 1)).append('\n');

        boolean ok = getGlobal(cr, "adb_enabled") == 1
                || getGlobal(cr, "adb_wifi_enabled") == 1
                || getSecure(cr, "adb_enabled") == 1;

        sb.append("\n  RESULT: ");
        if (ok) {
            sb.append("ADB enabled. On the PC:\n");
            sb.append("    adb connect 192.168.0.104:5555\n");
            sb.append("    (or: adb mdns services  ->  adb connect <ip>:<port>)\n");
        } else {
            sb.append("DENIED - firmware blocks WRITE_SECURE_SETTINGS. Nothing changed.\n");
        }
        return sb.toString();
    }

    private String putGlobal(ContentResolver cr, String key, int value) {
        try { Settings.Global.putInt(cr, key, value); return "OK"; }
        catch (Throwable t) { return t.getClass().getSimpleName(); }
    }

    private String putSecure(ContentResolver cr, String key, int value) {
        try { Settings.Secure.putInt(cr, key, value); return "OK"; }
        catch (Throwable t) { return t.getClass().getSimpleName(); }
    }

    private int getGlobal(ContentResolver cr, String key) {
        try { return Settings.Global.getInt(cr, key, -1); } catch (Throwable t) { return -2; }
    }

    private int getSecure(ContentResolver cr, String key) {
        try { return Settings.Secure.getInt(cr, key, -1); } catch (Throwable t) { return -2; }
    }
}
