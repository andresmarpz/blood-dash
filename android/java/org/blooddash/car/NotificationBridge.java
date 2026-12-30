package org.blooddash.car;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Thin NotificationListenerService adapter. Keeps a safe in-memory snapshot of
 * up to 12 recent active user notifications and streams them into Blood through
 * dash_notifs_begin / dash_notifs_push / dash_notifs_commit.
 */
public class NotificationBridge extends NotificationListenerService {
    private static final String TAG = "BloodDash";
    private static final Object LOCK = new Object();
    public static final int MAX_ENTRIES = 12;
    public static final int CMD_NOTIF_DISMISS = 5601;

    private static final List<Entry> sEntries = new ArrayList<Entry>();
    private static volatile NotificationBridge sInstance;
    private static volatile Runnable sChangeListener = null;

    private final Map<String, String> appLabels = new HashMap<String, String>();

    public static final class Entry {
        public final String key;
        public final String appName;
        public final String title;
        public final String text;
        public final String timeLabel;
        public final boolean clearable;
        final long postTime;

        Entry(String key, String appName, String title, String text, String timeLabel, boolean clearable, long postTime) {
            this.key = key;
            this.appName = appName;
            this.title = title;
            this.text = text;
            this.timeLabel = timeLabel;
            this.clearable = clearable;
            this.postTime = postTime;
        }
    }

    public static boolean isAccessEnabled(Context context) {
        if (context == null) return false;
        try {
            String flat = Settings.Secure.getString(
                    context.getContentResolver(), "enabled_notification_listeners");
            if (flat == null || flat.length() == 0) return false;
            String pkg = context.getPackageName();
            String[] parts = flat.split(":");
            for (String part : parts) {
                if (part == null || part.length() == 0) continue;
                ComponentName cn = ComponentName.unflattenFromString(part);
                if (cn != null && pkg.equals(cn.getPackageName())) return true;
                if (part.equals(pkg) || part.startsWith(pkg + "/")) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static void openAccessSettings(Context context) {
        if (context == null) return;
        try {
            Intent intent = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Throwable t) {
            Log.w(TAG, "Unable to open notification listener settings: " + t.getMessage());
            try {
                Intent fallback = new Intent(Settings.ACTION_SETTINGS);
                fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(fallback);
            } catch (Throwable ignored) {
            }
        }
    }

    public static void setChangeListener(Runnable listener) {
        sChangeListener = listener;
    }

    private static void notifyChanged() {
        Runnable listener = sChangeListener;
        if (listener == null) return;
        try {
            listener.run();
        } catch (Throwable ignored) {
        }
    }

    public static List<Entry> snapshot() {
        synchronized (LOCK) {
            List<Entry> out = new ArrayList<Entry>(sEntries.size());
            for (Entry e : sEntries) {
                out.add(new Entry(
                        e.key,
                        e.appName,
                        e.title,
                        e.text,
                        formatTimeLabel(e.postTime),
                        e.clearable,
                        e.postTime));
            }
            return out;
        }
    }

    public static boolean dismissByKey(String key) {
        if (key == null || key.length() == 0) return false;
        boolean removed = false;
        synchronized (LOCK) {
            Iterator<Entry> it = sEntries.iterator();
            while (it.hasNext()) {
                Entry e = it.next();
                if (key.equals(e.key)) {
                    it.remove();
                    removed = true;
                    break;
                }
            }
        }
        NotificationBridge instance = sInstance;
        if (instance != null) {
            try {
                instance.cancelNotification(key);
            } catch (Throwable t) {
                Log.w(TAG, "Unable to dismiss notification: " + t.getMessage());
            }
        }
        if (removed) notifyChanged();
        return removed;
    }

    public static boolean clearAllClearable() {
        List<String> keys = new ArrayList<String>();
        synchronized (LOCK) {
            Iterator<Entry> it = sEntries.iterator();
            while (it.hasNext()) {
                Entry e = it.next();
                if (e.clearable) {
                    keys.add(e.key);
                    it.remove();
                }
            }
        }
        NotificationBridge instance = sInstance;
        for (String key : keys) {
            if (instance != null) {
                try {
                    instance.cancelNotification(key);
                } catch (Throwable ignored) {
                }
            }
        }
        if (!keys.isEmpty()) notifyChanged();
        return !keys.isEmpty();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
    }

    @Override
    public void onDestroy() {
        if (sInstance == this) sInstance = null;
        super.onDestroy();
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        sInstance = this;
        rebuildFromActive();
        notifyChanged();
    }

    private void rebuildFromActive() {
        List<Entry> built = new ArrayList<Entry>();
        try {
            StatusBarNotification[] active = getActiveNotifications();
            if (active != null) {
                for (StatusBarNotification sbn : active) {
                    Entry e = buildEntry(sbn);
                    if (e != null) insertSorted(built, e);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Unable to read active notifications: " + t.getMessage());
        }
        synchronized (LOCK) {
            sEntries.clear();
            for (Entry e : built) {
                if (sEntries.size() >= MAX_ENTRIES) break;
                sEntries.add(e);
            }
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        Entry entry = buildEntry(sbn);
        String key = sbn.getKey();
        synchronized (LOCK) {
            if (key != null) {
                Iterator<Entry> it = sEntries.iterator();
                while (it.hasNext()) {
                    if (key.equals(it.next().key)) {
                        it.remove();
                        break;
                    }
                }
            }
            if (entry != null) {
                insertSorted(sEntries, entry);
                while (sEntries.size() > MAX_ENTRIES) {
                    sEntries.remove(sEntries.size() - 1);
                }
            }
        }
        notifyChanged();
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null) return;
        String key = sbn.getKey();
        if (key == null) return;
        boolean removed = false;
        synchronized (LOCK) {
            Iterator<Entry> it = sEntries.iterator();
            while (it.hasNext()) {
                if (key.equals(it.next().key)) {
                    it.remove();
                    removed = true;
                    break;
                }
            }
        }
        if (removed) notifyChanged();
    }

    private static void insertSorted(List<Entry> list, Entry entry) {
        int idx = 0;
        while (idx < list.size() && list.get(idx).postTime >= entry.postTime) {
            idx++;
        }
        list.add(idx, entry);
        while (list.size() > MAX_ENTRIES) {
            list.remove(list.size() - 1);
        }
    }

    private Entry buildEntry(StatusBarNotification sbn) {
        String pkg = sbn.getPackageName();
        if (pkg == null || pkg.length() == 0) return null;
        if (pkg.equals(getPackageName())) return null;
        Notification n = sbn.getNotification();
        if (n == null) return null;
        int flags = n.flags;
        if ((flags & Notification.FLAG_GROUP_SUMMARY) != 0) return null;
        Bundle extras = n.extras;
        if (extras == null) return null;
        CharSequence titleCs = extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence textCs = extras.getCharSequence(Notification.EXTRA_TEXT);
        if (textCs == null) textCs = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        if (textCs == null) textCs = extras.getCharSequence(Notification.EXTRA_SUB_TEXT);
        String title = titleCs == null ? "" : titleCs.toString().trim();
        String text = textCs == null ? "" : textCs.toString().trim();
        if (title.length() == 0 && text.length() == 0) return null;
        boolean usefulOngoing = isUsefulOngoing(title, text);
        boolean ongoing = (flags & Notification.FLAG_ONGOING_EVENT) != 0;
        boolean foreground = (flags & Notification.FLAG_FOREGROUND_SERVICE) != 0;
        boolean systemPkg = "android".equals(pkg) || pkg.startsWith("com.android.systemui");
        if (foreground && !usefulOngoing) return null;
        if (ongoing && systemPkg && !usefulOngoing) return null;
        if (ongoing && text.length() == 0 && !usefulOngoing) return null;
        String appName = appLabelFor(pkg);
        if (title.length() == 0) title = appName;
        boolean clearable = ((flags & Notification.FLAG_NO_CLEAR) == 0) && !ongoing;
        long postTime = sbn.getPostTime();
        String key = sbn.getKey();
        if (key == null || key.length() == 0) {
            key = pkg + ":" + title.hashCode() + ":" + postTime;
        }
        return new Entry(key, appName, title, text, formatTimeLabel(postTime), clearable, postTime);
    }

    private static boolean isUsefulOngoing(String title, String text) {
        String combined = (title + " " + text).toLowerCase(Locale.US);
        return combined.contains("usb")
                || combined.contains("download")
                || combined.contains("transfer")
                || combined.contains("update")
                || combined.contains("navigation")
                || combined.contains("charging")
                || combined.contains("recording")
                || combined.contains("call");
    }

    private static String formatTimeLabel(long postTime) {
        long ageMs = System.currentTimeMillis() - postTime;
        if (ageMs < 0L) ageMs = 0L;
        long seconds = ageMs / 1000L;
        if (seconds < 60L) return "now";
        long minutes = seconds / 60L;
        if (minutes < 60L) return minutes + "m";
        long hours = minutes / 60L;
        if (hours < 24L) return hours + "h";
        return "1d";
    }

    private String appLabelFor(String pkg) {
        if ("android".equals(pkg)) return "System";
        synchronized (appLabels) {
            String cached = appLabels.get(pkg);
            if (cached != null) return cached;
        }
        String label = pkg;
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            CharSequence cs = pm.getApplicationLabel(info);
            if (cs != null && cs.length() > 0) label = cs.toString();
        } catch (Throwable ignored) {
        }
        synchronized (appLabels) {
            appLabels.put(pkg, label);
        }
        return label;
    }
}
