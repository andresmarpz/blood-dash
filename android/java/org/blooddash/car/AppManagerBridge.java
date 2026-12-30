package org.blooddash.car;

import android.app.ActivityManager;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Thin PackageManager / launcher adapter that streams installed apps into Blood
 * and executes package management actions on background threads.
 */
public class AppManagerBridge {
    public static final int CMD_APP_LAUNCH = 5501;
    public static final int CMD_APP_FORCE_STOP = 5502;
    public static final int CMD_APP_CLEAR_CACHE = 5503;
    public static final int CMD_APP_UNINSTALL = 5504;
    public static final int CMD_APP_TOGGLE_FAVORITE = 5505;
    public static final int ACTION_REPAIR_DEFAULT_HOME = 7410;

    private static final String TAG = "BloodDash";
    private static final String PREFS_NAME = "blood_dash_apps";
    private static final String KEY_FAVORITES = "favorites";
    private static final String SELF_PACKAGE = "org.blooddash.car";
    private static final Pattern PACKAGE_PATTERN = Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$");

    public interface Sink {
        void begin();
        void pushEntry(
                String label,
                String packageName,
                String versionName,
                String categoryTag,
                boolean isSystem,
                boolean isProtected,
                boolean favorite);
        void commit();
        void onDefaultHomeChanged(boolean isDefault);
        void onStatusMessage(String message);
    }

    private static class AppInfo {
        String label;
        String packageName;
        String versionName;
        String categoryTag;
        boolean isSystem;
        boolean isProtected;
        boolean favorite;
    }

    private final Context context;
    private final PackageManager pm;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final SharedPreferences prefs;
    private final Set<String> favorites = Collections.synchronizedSet(new HashSet<String>());
    private Sink sink;
    private boolean registered = false;
    private volatile int refreshGeneration = 0;

    private final BroadcastReceiver packageReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            String action = intent == null ? null : intent.getAction();
            if (Intent.ACTION_PACKAGE_ADDED.equals(action)
                    || Intent.ACTION_PACKAGE_REMOVED.equals(action)
                    || Intent.ACTION_PACKAGE_REPLACED.equals(action)) {
                refreshApps();
            }
        }
    };

    public AppManagerBridge(Context context) {
        this.context = context.getApplicationContext();
        this.pm = this.context.getPackageManager();
        this.prefs = this.context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        Set<String> saved = prefs.getStringSet(KEY_FAVORITES, null);
        if (saved != null) {
            favorites.addAll(saved);
        }
    }

    public void setSink(Sink sink) {
        this.sink = sink;
    }

    public void start() {
        if (!registered) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_PACKAGE_ADDED);
            filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
            filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
            filter.addDataScheme("package");
            try {
                context.registerReceiver(packageReceiver, filter);
                registered = true;
            } catch (Exception e) {
                Log.w(TAG, "Failed to register package receiver: " + e.getMessage());
            }
        }
        refreshApps();
        refreshDefaultHome();
    }

    public void stop() {
        if (!registered) return;
        try {
            context.unregisterReceiver(packageReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        registered = false;
    }

    public void onResume() {
        refreshDefaultHome();
        refreshApps();
    }

    public boolean handleCommand(int cmdId, String payload) {
        if (payload == null) return false;
        if (cmdId == CMD_APP_LAUNCH) {
            launchApp(payload);
            return true;
        }
        if (cmdId == CMD_APP_FORCE_STOP) {
            forceStop(payload);
            return true;
        }
        if (cmdId == CMD_APP_CLEAR_CACHE) {
            clearCache(payload);
            return true;
        }
        if (cmdId == CMD_APP_UNINSTALL) {
            uninstall(payload);
            return true;
        }
        if (cmdId == CMD_APP_TOGGLE_FAVORITE) {
            toggleFavorite(payload);
            return true;
        }
        return false;
    }

    public static boolean isValidPackage(String pkg) {
        return pkg != null && pkg.length() > 0 && pkg.length() <= 160
                && PACKAGE_PATTERN.matcher(pkg).matches();
    }

    public static boolean isProtectedPackage(String pkg) {
        if (pkg == null) return true;
        if ("android".equals(pkg)
                || "com.android.systemui".equals(pkg)
                || "com.android.settings".equals(pkg)
                || "com.bt.bc03".equals(pkg)
                || "com.zjinnova.zlink".equals(pkg)
                || SELF_PACKAGE.equals(pkg)) {
            return true;
        }
        return pkg.startsWith("com.android.providers.") || pkg.startsWith("com.nwd.");
    }

    private static String inferCategory(String pkg, String label) {
        String source = (pkg == null ? "" : pkg).toLowerCase(Locale.US)
                + " " + (label == null ? "" : label).toLowerCase(Locale.US);
        if (source.contains("map") || source.contains("navi") || source.contains("waze")
                || source.contains("zlink") || source.contains("carplay") || source.contains("osmand")) {
            return "Nav";
        }
        if (source.contains("music") || source.contains("spotify") || source.contains("vlc")
                || source.contains("radio") || source.contains("tube") || source.contains("video")
                || source.contains("podcast") || source.contains("netflix") || source.contains("newpipe")
                || source.contains("mxplayer") || source.contains("gallery")) {
            return "Media";
        }
        if (pkg != null && (pkg.startsWith("com.android.") || pkg.startsWith("com.nwd.")
                || pkg.startsWith("com.bt.") || pkg.startsWith("com.zjinnova."))) {
            return "System";
        }
        return "App";
    }

    public void refreshApps() {
        final int generation = ++refreshGeneration;
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<AppInfo> apps = queryApps();
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (generation != refreshGeneration) return;
                        Sink s = sink;
                        if (s == null) return;
                        s.begin();
                        for (AppInfo app : apps) {
                            s.pushEntry(
                                    app.label,
                                    app.packageName,
                                    app.versionName,
                                    app.categoryTag,
                                    app.isSystem,
                                    app.isProtected,
                                    app.favorite);
                        }
                        s.commit();
                    }
                });
            }
        }).start();
    }

    private List<AppInfo> queryApps() {
        Map<String, AppInfo> byPackage = new LinkedHashMap<String, AppInfo>();
        try {
            Intent main = new Intent(Intent.ACTION_MAIN);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> resolved = pm.queryIntentActivities(main, 0);
            if (resolved != null) {
                for (ResolveInfo ri : resolved) {
                    if (ri == null || ri.activityInfo == null) continue;
                    ActivityInfo ai = ri.activityInfo;
                    String pkg = ai.packageName;
                    if (pkg == null || pkg.length() == 0 || SELF_PACKAGE.equals(pkg)) continue;
                    if (byPackage.containsKey(pkg)) continue;
                    String label = null;
                    try {
                        CharSequence cs = ri.loadLabel(pm);
                        label = cs == null ? null : cs.toString();
                    } catch (Exception ignored) {
                    }
                    if (label == null || label.length() == 0) label = pkg;
                    String version = "";
                    boolean system = false;
                    try {
                        PackageInfo pi = pm.getPackageInfo(pkg, 0);
                        if (pi != null) {
                            version = pi.versionName == null ? "" : pi.versionName;
                            if (pi.applicationInfo != null) {
                                system = (pi.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                            }
                        }
                    } catch (Exception ignored) {
                    }
                    AppInfo info = new AppInfo();
                    info.label = label;
                    info.packageName = pkg;
                    info.versionName = version;
                    info.categoryTag = inferCategory(pkg, label);
                    info.isSystem = system;
                    info.isProtected = isProtectedPackage(pkg);
                    info.favorite = favorites.contains(pkg);
                    byPackage.put(pkg, info);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "App query failed: " + e.getMessage());
        }
        List<AppInfo> list = new ArrayList<AppInfo>(byPackage.values());
        Collections.sort(list, new Comparator<AppInfo>() {
            @Override
            public int compare(AppInfo a, AppInfo b) {
                int c = a.label.compareToIgnoreCase(b.label);
                return c != 0 ? c : a.packageName.compareTo(b.packageName);
            }
        });
        return list;
    }

    private boolean isSystemPackage(String pkg) {
        try {
            PackageInfo pi = pm.getPackageInfo(pkg, 0);
            return pi != null && pi.applicationInfo != null
                    && (pi.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isPackageInstalled(String pkg) {
        try {
            return pm.getPackageInfo(pkg, 0) != null;
        } catch (Exception e) {
            return false;
        }
    }

    public void launchApp(final String pkg) {
        if (!isValidPackage(pkg)) {
            notifyStatus("Invalid package");
            return;
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Intent intent = pm.getLaunchIntentForPackage(pkg);
                    if (intent == null) {
                        notifyStatus("App not installed");
                        return;
                    }
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(intent);
                } catch (Exception e) {
                    Log.w(TAG, "Unable to launch " + pkg + ": " + e.getMessage());
                    notifyStatus("Unable to launch app");
                }
            }
        });
    }

    public void forceStop(final String pkg) {
        if (!isValidPackage(pkg)) {
            notifyStatus("Invalid package");
            return;
        }
        if (isProtectedPackage(pkg)) {
            notifyStatus("Protected system app cannot be force-stopped");
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (!isPackageInstalled(pkg)) {
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            notifyStatus("App not installed");
                        }
                    });
                    return;
                }
                final boolean rooted = runSuCommand("am force-stop " + pkg);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (rooted) {
                            notifyStatus("Force stopped");
                        } else {
                            try {
                                ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
                                if (am != null) am.killBackgroundProcesses(pkg);
                            } catch (Exception ignored) {
                            }
                            notifyStatus("Force-stop requires root; background process stopped");
                        }
                    }
                });
            }
        }).start();
    }

    public void clearCache(final String pkg) {
        if (!isValidPackage(pkg)) {
            notifyStatus("Invalid package");
            return;
        }
        if (isProtectedPackage(pkg)) {
            notifyStatus("Protected system app cannot clear cache");
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (!isPackageInstalled(pkg)) {
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            notifyStatus("App not installed");
                        }
                    });
                    return;
                }
                final boolean rooted = runSuCommand(
                        "rm -rf /data/data/" + pkg + "/cache/* /sdcard/Android/data/" + pkg + "/cache/*");
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (rooted) {
                            notifyStatus("Cache cleared");
                        } else {
                            openAppDetails(pkg);
                            notifyStatus("Clear cache requires root; opened App info");
                        }
                    }
                });
            }
        }).start();
    }

    public void uninstall(final String pkg) {
        if (!isValidPackage(pkg)) {
            notifyStatus("Invalid package");
            return;
        }
        if (isProtectedPackage(pkg) || isSystemPackage(pkg)) {
            notifyStatus("System app cannot be uninstalled");
            return;
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Intent intent = new Intent(Intent.ACTION_UNINSTALL_PACKAGE);
                    intent.setData(Uri.parse("package:" + pkg));
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(intent);
                } catch (Exception e) {
                    Log.w(TAG, "Unable to uninstall " + pkg + ": " + e.getMessage());
                    notifyStatus("Unable to uninstall app");
                }
            }
        });
    }

    public void toggleFavorite(final String pkg) {
        if (!isValidPackage(pkg)) return;
        boolean nowFavorite;
        synchronized (favorites) {
            if (favorites.contains(pkg)) {
                favorites.remove(pkg);
                nowFavorite = false;
            } else {
                favorites.add(pkg);
                nowFavorite = true;
            }
        }
        try {
            Set<String> snapshot;
            synchronized (favorites) {
                snapshot = new HashSet<String>(favorites);
            }
            prefs.edit().putStringSet(KEY_FAVORITES, snapshot).apply();
        } catch (Exception e) {
            Log.w(TAG, "Failed to persist favorites: " + e.getMessage());
        }
        refreshApps();
        notifyStatus(nowFavorite ? "Pinned to top" : "Unpinned");
    }

    private void openAppDetails(String pkg) {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.parse("package:" + pkg));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Exception e) {
            Log.w(TAG, "Unable to open App info: " + e.getMessage());
        }
    }

    public boolean isDefaultHome() {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = pm.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            return ri != null && ri.activityInfo != null
                    && SELF_PACKAGE.equals(ri.activityInfo.packageName);
        } catch (Exception e) {
            return false;
        }
    }

    public void refreshDefaultHome() {
        final boolean isDefault = isDefaultHome();
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                Sink s = sink;
                if (s != null) s.onDefaultHomeChanged(isDefault);
            }
        });
    }

    public void repairDefaultHome() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                runSuCommand("cmd package set-home-activity " + SELF_PACKAGE + "/.DashActivity");
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        boolean isDefault = isDefaultHome();
                        if (isDefault) {
                            notifyStatus("Default launcher set to Blood Dash");
                            Sink s = sink;
                            if (s != null) s.onDefaultHomeChanged(true);
                        } else {
                            try {
                                Intent intent = new Intent(Settings.ACTION_HOME_SETTINGS);
                                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                context.startActivity(intent);
                            } catch (Exception e) {
                                Log.w(TAG, "Unable to open Home settings: " + e.getMessage());
                            }
                            notifyStatus("Select Blood Dash as Home app");
                            Sink s = sink;
                            if (s != null) s.onDefaultHomeChanged(false);
                        }
                    }
                });
            }
        }).start();
    }

    private void notifyStatus(String message) {
        Sink s = sink;
        if (s != null && message != null && message.length() > 0) {
            s.onStatusMessage(message);
        }
    }

    private static boolean runSuCommand(String command) {
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", command);
            pb.redirectErrorStream(true);
            process = pb.start();
            InputStream is = process.getInputStream();
            StringBuilder out = new StringBuilder();
            byte[] buf = new byte[256];
            long deadline = System.currentTimeMillis() + 2500L;
            while (System.currentTimeMillis() < deadline) {
                try {
                    while (is.available() > 0) {
                        int n = is.read(buf);
                        if (n > 0 && out.length() < 1024) {
                            out.append(new String(buf, 0, n, "UTF-8"));
                        }
                    }
                } catch (IOException ignored) {
                }
                try {
                    int exit = process.exitValue();
                    String lower = out.toString().toLowerCase(Locale.US);
                    return exit == 0
                            && !lower.contains("permission denied")
                            && !lower.contains("operation not permitted")
                            && !lower.contains("not found")
                            && !lower.contains("unknown package")
                            && !lower.contains("failed")
                            && !lower.contains("error");
                } catch (IllegalThreadStateException e) {
                    try {
                        Thread.sleep(40L);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (process != null) {
                try { process.destroy(); } catch (Throwable ignored) {
                }
            }
        }
    }
}
