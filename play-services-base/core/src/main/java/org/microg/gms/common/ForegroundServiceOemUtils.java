package org.microg.gms.common;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.Nullable;

import java.util.Locale;

public class ForegroundServiceOemUtils {
    private static final String TAG = "BatteryOptimizationOem";

    private static final String[] KNOWN_RESTRICTED_MANUFACTURERS = {
            "huawei", "xiaomi", "oneplus", "samsung", "meizu", "asus", "wiko",
            "lenovo", "oppo", "vivo", "realme", "motorola", "blackview", "tecno",
            "sony", "unihertz"
    };

    public static String getDkmaSlug() {
        String manufacturer = Build.MANUFACTURER.toLowerCase(Locale.ROOT);

        for (String brand : KNOWN_RESTRICTED_MANUFACTURERS) {
            if (manufacturer.contains(brand)) {
                return brand;
            }
        }

        return ""; // Oem not listed, hide dontkillmyapp option
    }

    public static Intent getDkmaIntent(String slug) {
        String url = "https://dontkillmyapp.com/" + slug;
        return new Intent(Intent.ACTION_VIEW, Uri.parse(url));
    }

    @Nullable
    private static volatile Boolean cachedIsXiaomi;

    public static boolean isXiaomi() {
        Boolean cached = cachedIsXiaomi;
        if (cached != null) {
            return cached;
        }
        boolean result = false;
        if (Build.MANUFACTURER.toLowerCase(Locale.ROOT).contains("xiaomi")) {
            // Check for MIUI/HyperOS so AOSP custom ROMs (e.g. LineageOS) on Xiaomi hardware aren't treated as stock.
            String hyperOs = getSystemProperty("ro.mi.os.version.name");
            String miui = getSystemProperty("ro.miui.ui.version.name");
            result = hyperOs == null || miui == null || !hyperOs.isEmpty() || !miui.isEmpty();
        }
        cachedIsXiaomi = result;
        return result;
    }

    @Nullable
    private static String getSystemProperty(String key) {
        try {
            Class<?> systemProperties = Class.forName("android.os.SystemProperties");
            return (String) systemProperties.getMethod("get", String.class).invoke(null, key);
        } catch (Exception e) {
            Log.w(TAG, "Failed to read system property: " + key, e);
            return null;
        }
    }

    public static Intent getBatteryOptimizationIntent(Context context) {
        // Temporary fix issues: https://github.com/MorpheApp/morphe-microg/issues/112
        if (isXiaomi()) {
            return new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
        } else {
            return new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:" + context.getPackageName()));
        }
    }

    public interface IntentLauncher {
        void launch(Intent intent);
    }

    public static void openBatteryOptimizationSettings(Context context, IntentLauncher launcher) {
        Intent intent = getBatteryOptimizationIntent(context);
        try {
            launcher.launch(intent);
        } catch (Exception e) {
            if (!Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS.equals(intent.getAction())) {
                try {
                    launcher.launch(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                } catch (Exception e2) {
                    Log.w(TAG, "Failed to launch battery optimization settings", e2);
                }
            } else {
                Log.w(TAG, "Failed to launch battery optimization settings", e);
            }
        }
    }
}