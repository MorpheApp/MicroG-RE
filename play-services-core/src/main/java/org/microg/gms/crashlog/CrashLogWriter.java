/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-microg
 */

package org.microg.gms.crashlog;

import android.Manifest;
import android.app.ActivityManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Looper;
import android.os.Process;
import android.provider.MediaStore;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.content.ContextCompat;

import com.google.android.gms.R;

import org.microg.gms.common.PackageUtils;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Writes a text file to the device Documents folder when any MicroG process crashes.
 * <p>
 * Android 10+ uses MediaStore, which does not require any storage permission.
 * Android 9 and lower write directly to the public Documents folder,
 * which requires the WRITE_EXTERNAL_STORAGE permission to be granted.
 * If the public folder cannot be written to, the app specific
 * external files folder is used instead (Android/data/[package]/files/Documents).
 */
public final class CrashLogWriter {

    private static final String TAG = "GmsCrashLog";

    private static final String CRASH_LOG_SUB_FOLDER = "MicroG";

    private static final String MANAGER_PACKAGE_NAME = "app.morphe.manager";

    /**
     * How long to keep the crashed process alive so the toast can be seen.
     */
    private static final long TOAST_DISPLAY_MILLISECONDS = 2000;

    private static volatile boolean handlerInstalled;

    /**
     * Prevents recursive crash handling if writing the crash log itself crashes.
     */
    private static volatile boolean handlingCrash;

    private CrashLogWriter() {
    }

    /**
     * Installs the process wide crash handler. Must be called once per process,
     * as early as possible during application startup.
     */
    public static void install(Context context) {
        try {
            if (handlerInstalled) {
                return;
            }
            handlerInstalled = true;

            Context appContext = context.getApplicationContext() != null
                    ? context.getApplicationContext()
                    : context;
            Thread.UncaughtExceptionHandler originalHandler = Thread.getDefaultUncaughtExceptionHandler();

            Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
                try {
                    if (!handlingCrash) {
                        handlingCrash = true;
                        String toastMessage = writeCrashLog(appContext, thread, throwable);
                        showToastAndWait(appContext, toastMessage);
                    }
                } catch (Throwable ex) {
                    Log.e(TAG, "uncaughtException failure", ex);
                } finally {
                    // Must always be called, otherwise the app can be left frozen instead of closing.
                    if (originalHandler != null) {
                        originalHandler.uncaughtException(thread, throwable);
                    }
                }
            });

            Log.d(TAG, "Crash log handler installed");
        } catch (Exception ex) {
            Log.e(TAG, "install failure", ex);
        }
    }

    /**
     * @return Toast message describing where the crash log was saved.
     */
    private static String writeCrashLog(Context context, Thread thread, Throwable throwable) throws IOException {
        Date now = new Date();
        String fileTimestamp = formatUtc("yyyy-MM-dd_HH-mm-ss", now);
        String fileName = "crash_" + context.getPackageName() + "_" + fileTimestamp + ".txt";
        byte[] contents = buildCrashLog(context, now, thread, throwable).getBytes(StandardCharsets.UTF_8);

        String savedLocation = null;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            savedLocation = writeToMediaStoreDocuments(context, fileName, contents);
        } else if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED) {
            File documents = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
            savedLocation = writeToFolder(new File(documents, CRASH_LOG_SUB_FOLDER), fileName, contents);
        }

        if (savedLocation != null) {
            Log.i(TAG, "Crash log saved: " + savedLocation);
            return context.getString(R.string.crash_log_saved_documents, fileName);
        }

        // Public Documents folder is not available. Use the app specific folder that never needs permissions.
        File appDocuments = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS);
        if (appDocuments == null) {
            throw new IOException("External storage is not available");
        }
        savedLocation = writeToFolder(appDocuments, fileName, contents);
        if (savedLocation == null) {
            throw new IOException("Could not write crash log");
        }

        Log.i(TAG, "Crash log saved: " + savedLocation);
        return context.getString(R.string.crash_log_saved, savedLocation);
    }

    /**
     * Shows a toast and blocks the calling thread so the toast is visible before the app closes.
     * <p>
     * The toast is shown on a new thread with its own looper, because this is called on the crashed thread:
     * <ul>
     * <li>If the main thread crashed, its looper is no longer running. Toasts posted to the main thread
     *     never show, and Android 10 and lower cannot show a toast directly on the main thread either.
     * <li>If a background thread crashed, it usually has no looper and creating a toast throws an exception.
     * </ul>
     */
    private static void showToastAndWait(Context context, String message) throws InterruptedException {
        Thread toastThread = new Thread(() -> {
            try {
                // A toast requires a looper on the thread that shows it.
                Looper.prepare();
                Toast.makeText(context, message, Toast.LENGTH_LONG).show();
                Looper.loop();
            } catch (Exception ex) {
                Log.e(TAG, "showToastAndWait failure", ex);
            }
        }, "MicroG crash log toast");
        toastThread.setDaemon(true);
        toastThread.start();

        // Keep the process alive while the toast is visible, otherwise the original handler closes the app immediately.
        Thread.sleep(TOAST_DISPLAY_MILLISECONDS);
    }

    @Nullable
    @RequiresApi(Build.VERSION_CODES.Q)
    private static String writeToMediaStoreDocuments(Context context, String fileName, byte[] contents) {
        Uri uri = null;
        ContentResolver resolver = context.getContentResolver();
        String relativePath = Environment.DIRECTORY_DOCUMENTS + File.separator + CRASH_LOG_SUB_FOLDER;

        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
            values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath);

            uri = resolver.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
            if (uri == null) {
                Log.d(TAG, "MediaStore insert returned null");
                return null;
            }

            try (OutputStream stream = resolver.openOutputStream(uri)) {
                if (stream == null) {
                    throw new IOException("Could not open output stream: " + uri);
                }
                stream.write(contents);
            }

            return relativePath + File.separator + fileName;
        } catch (Exception ex) {
            Log.e(TAG, "writeToMediaStoreDocuments failure", ex);

            if (uri != null) {
                resolver.delete(uri, null, null);
            }

            return null;
        }
    }

    @Nullable
    private static String writeToFolder(File folder, String fileName, byte[] contents) {
        try {
            if (!folder.isDirectory() && !folder.mkdirs()) {
                throw new IOException("Could not create folder: " + folder);
            }

            File file = new File(folder, fileName);
            try (OutputStream stream = new FileOutputStream(file)) {
                stream.write(contents);
            }

            return file.getAbsolutePath();
        } catch (Exception ex) {
            Log.e(TAG, "writeToFolder failure: " + folder, ex);
            return null;
        }
    }

    /**
     * Uses UTC so the crash log and file name do not reveal the user's time zone.
     */
    private static String formatUtc(String pattern, Date date) {
        SimpleDateFormat format = new SimpleDateFormat(pattern, Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(date);
    }

    private static String buildCrashLog(Context context, Date time, Thread thread, Throwable throwable) {
        StringWriter stackTrace = new StringWriter();
        throwable.printStackTrace(new PrintWriter(stackTrace));

        return "MicroG crash log\n\n"
                + "Time: " + formatUtc("yyyy-MM-dd HH:mm:ss.SSS", time) + " UTC\n"
                + "App: " + context.getPackageName() + " " + getInstalledVersion(context, context.getPackageName()) + "\n"
                + "Manager: " + getInstalledVersion(context, MANAGER_PACKAGE_NAME) + "\n"
                + "Device: " + Build.MANUFACTURER + " " + Build.MODEL + " (" + Build.DEVICE + ")\n"
                + "Android: " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")\n"
                + "ABIs: " + Arrays.toString(Build.SUPPORTED_ABIS) + "\n"
                + "Process: " + getProcessName() + " (" + (is64BitProcess() ? "64-bit" : "32-bit") + ")\n"
                + "RAM: " + getRamInfo(context) + "\n"
                + "Heap: " + getHeapInfo() + "\n"
                + "Thread: " + thread.getName() + "\n"
                + "\nStack trace:\n" + stackTrace;
    }

    private static String getProcessName() {
        try {
            String processName = PackageUtils.getProcessName();
            return processName != null ? processName : "Unknown";
        } catch (Exception ex) {
            Log.e(TAG, "getProcessName failure", ex);
            return "Unknown";
        }
    }

    private static boolean is64BitProcess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return Process.is64Bit();
        }
        String arch = System.getProperty("os.arch");
        return arch != null && arch.contains("64");
    }

    private static String getRamInfo(Context context) {
        ActivityManager activityManager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (activityManager == null) {
            return "Unknown";
        }

        ActivityManager.MemoryInfo memoryInfo = new ActivityManager.MemoryInfo();
        activityManager.getMemoryInfo(memoryInfo);

        long availMb = memoryInfo.availMem / (1024 * 1024);
        long totalMb = memoryInfo.totalMem / (1024 * 1024);

        return availMb + " MB available / " + totalMb + " MB" + (memoryInfo.lowMemory ? " (low memory)" : "");
    }

    private static String getHeapInfo() {
        Runtime runtime = Runtime.getRuntime();
        long usedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024);
        long maxMb = runtime.maxMemory() / (1024 * 1024);

        return usedMb + " MB used / " + maxMb + " MB";
    }

    @SuppressWarnings("deprecation")
    private static String getInstalledVersion(Context context, String packageName) {
        PackageManager packageManager = context.getPackageManager();
        try {
            PackageInfo packageInfo = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    ? packageManager.getPackageInfo(packageName,
                            PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNATURES))
                    : packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES);

            String versionName = packageInfo.versionName != null ? packageInfo.versionName : "Unknown";
            String signatureHash = getSignatureHash(packageInfo.signatures);
            String signatureInfo = signatureHash != null ? ", sig: " + signatureHash : "";

            return versionName + " (" + packageInfo.versionCode + signatureInfo + ")";
        } catch (PackageManager.NameNotFoundException ex) {
            return "Not installed";
        }
    }

    /**
     * @return The first 16 hex characters of the SHA-256 digest of the first signature.
     */
    @Nullable
    private static String getSignatureHash(@Nullable Signature[] signatures) {
        if (signatures == null || signatures.length == 0 || signatures[0] == null) {
            return null;
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(signatures[0].toByteArray());
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", hash[i]));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException ex) {
            Log.e(TAG, "getSignatureHash failure", ex);
            return null;
        }
    }
}
