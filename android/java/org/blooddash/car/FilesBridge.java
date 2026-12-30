package org.blooddash.car;

import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.util.Log;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Thin java.io.File / StatFs / USB mount adapter that marshals real filesystem
 * entries into Blood's FilesModel and executes open/copy/delete actions.
 */
public class FilesBridge {
    public static final int ROOT_INTERNAL = 0;
    public static final int ROOT_USB = 1;
    public static final int ROOT_DOWNLOADS = 2;
    public static final int ROOT_AUDIO = 3;
    public static final int ROOT_VIDEOS = 4;
    public static final int ROOT_IMAGES = 5;

    public static final int KIND_FOLDER = 0;
    public static final int KIND_AUDIO = 1;
    public static final int KIND_VIDEO = 2;
    public static final int KIND_IMAGE = 3;
    public static final int KIND_PLAYLIST = 4;
    public static final int KIND_OTHER = 5;

    public static final int MAX_ENTRIES = 80;
    public static final int CMD_FILES_MKDIR = 5510;
    public static final int CMD_FILES_RENAME = 5511;
    public static final int ACTION_FILES_EJECT_USB = 7311;

    private static final String TAG = "BloodDash";
    private static final Pattern VOLUME_ID_PATTERN = Pattern.compile("^[A-Za-z0-9:._,-]+$");
    private static final Pattern MOUNT_PATH_PATTERN = Pattern.compile("^/[A-Za-z0-9_./-]+$");

    public interface Sink {
        void begin(int rootId, boolean usbMounted, String subpath, String freeSpace);
        void paging(int page, int totalEntries);
        void pushEntry(int kindId, String name, String meta, int hostIdx);
        void commit();
        boolean isHostSelected(int hostIdx);
        void onStatusMessage(String message);
        void onUsbStateChanged(boolean mounted);
    }

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Sink sink;
    private boolean registered = false;

    private boolean lastUsbMounted = false;

    private int currentRootId = ROOT_INTERNAL;
    private int currentPage = 0;
    private int currentTotal = 0;
    private File currentRootDir = null;
    private File currentDir = null;
    private final List<File> currentEntries = new ArrayList<File>();

    private final BroadcastReceiver mediaReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            String action = intent == null ? "" : intent.getAction();
            if (Intent.ACTION_MEDIA_MOUNTED.equals(action)) {
                scheduleUsbMountedCheck(0);
            } else if (Intent.ACTION_MEDIA_EJECT.equals(action)
                    || Intent.ACTION_MEDIA_UNMOUNTED.equals(action)
                    || Intent.ACTION_MEDIA_REMOVED.equals(action)
                    || Intent.ACTION_MEDIA_BAD_REMOVAL.equals(action)) {
                notifyUsbState(false);
            }
            if (currentRootDir != null || currentRootId == ROOT_USB) {
                refresh();
            }
        }
    };

    public FilesBridge(Context context) {
        this.context = context.getApplicationContext();
    }

    public void setSink(Sink sink) {
        this.sink = sink;
    }

    public void start() {
        if (registered) return;
        lastUsbMounted = resolveUsbRoot() != null;
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_MEDIA_MOUNTED);
        filter.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
        filter.addAction(Intent.ACTION_MEDIA_EJECT);
        filter.addAction(Intent.ACTION_MEDIA_REMOVED);
        filter.addAction(Intent.ACTION_MEDIA_BAD_REMOVAL);
        filter.addDataScheme("file");
        try {
            context.registerReceiver(mediaReceiver, filter);
            registered = true;
        } catch (Exception e) {
            Log.w(TAG, "Failed to register media receiver: " + e.getMessage());
        }
    }

    public void stop() {
        if (!registered) return;
        try {
            context.unregisterReceiver(mediaReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        mainHandler.removeCallbacksAndMessages(null);
        registered = false;
    }

    private void scheduleUsbMountedCheck(final int attempt) {
        if (resolveUsbRoot() != null) {
            notifyUsbState(true);
            return;
        }
        if (attempt >= 3) return;
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                scheduleUsbMountedCheck(attempt + 1);
            }
        }, 500L);
    }

    private void notifyUsbState(boolean mounted) {
        if (lastUsbMounted == mounted) return;
        lastUsbMounted = mounted;
        if (sink != null) sink.onUsbStateChanged(mounted);
    }

    public void openRoot(int rootId) {
        if (rootId < ROOT_INTERNAL || rootId > ROOT_IMAGES) {
            rootId = ROOT_INTERNAL;
        }
        currentRootId = rootId;
        currentPage = 0;
        currentRootDir = resolveRoot(rootId);
        currentDir = currentRootDir;
        refresh();
    }

    public void setPage(int page) {
        int p = page < 0 ? 0 : page;
        if (p == currentPage) return;
        currentPage = p;
        refresh();
    }

    public void refresh() {
        if (sink == null) return;
        File usbDir = resolveUsbRoot();
        boolean usbMounted = usbDir != null;

        if (currentRootId == ROOT_USB) {
            if (!usbMounted) {
                currentRootDir = null;
                currentDir = null;
                currentEntries.clear();
                currentTotal = 0;
                currentPage = 0;
                sink.begin(ROOT_USB, false, "", "");
                sink.paging(0, 0);
                sink.commit();
                return;
            }
            if (currentRootDir == null || !isSameOrChild(usbDir, currentDir)) {
                currentRootDir = usbDir;
                currentDir = usbDir;
                currentPage = 0;
            }
        } else if (currentRootDir == null) {
            currentRootDir = resolveRoot(currentRootId);
            currentDir = currentRootDir;
        }

        if (currentDir == null || !currentDir.exists() || !currentDir.isDirectory()) {
            currentEntries.clear();
            currentTotal = 0;
            currentPage = 0;
            String free = formatFreeSpace(currentRootDir);
            sink.begin(currentRootId, usbMounted, "", free);
            sink.paging(0, 0);
            sink.commit();
            return;
        }

        String subpath = relativeSubpath(currentRootDir, currentDir);
        String free = formatFreeSpace(currentDir);
        final List<File> all = new ArrayList<File>();
        File[] files = null;
        try {
            files = currentDir.listFiles();
        } catch (Exception e) {
            Log.w(TAG, "listFiles failed for " + currentDir + ": " + e.getMessage());
        }
        if (files != null) {
            for (File f : files) {
                if (f == null) continue;
                String name = f.getName();
                if (name == null || name.length() == 0) continue;
                all.add(f);
            }
        }
        Collections.sort(all, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                String an = a == null ? "" : a.getName();
                String bn = b == null ? "" : b.getName();
                int c = an.compareToIgnoreCase(bn);
                return c != 0 ? c : an.compareTo(bn);
            }
        });

        int total = all.size();
        int totalPages = (total + MAX_ENTRIES - 1) / MAX_ENTRIES;
        if (totalPages < 1) totalPages = 1;
        if (currentPage < 0) currentPage = 0;
        if (currentPage >= totalPages) currentPage = totalPages - 1;
        currentTotal = total;
        currentEntries.clear();
        sink.begin(currentRootId, usbMounted, subpath, free);
        sink.paging(currentPage, total);
        int start = currentPage * MAX_ENTRIES;
        int end = Math.min(total, start + MAX_ENTRIES);
        for (int idx = start; idx < end; idx++) {
            File f = all.get(idx);
            if (f == null) continue;
            String name = f.getName();
            if (name == null || name.length() == 0) continue;
            int kindId = classifyFile(f);
            String meta = formatMeta(f);
            int localIdx = currentEntries.size();
            currentEntries.add(f);
            sink.pushEntry(kindId, name, meta, localIdx);
        }
        sink.commit();
    }

    public void openEntry(int hostIdx) {
        if (hostIdx < 0 || hostIdx >= currentEntries.size()) return;
        File f = currentEntries.get(hostIdx);
        if (f == null || !f.exists()) {
            notifyStatus("File no longer exists");
            refresh();
            return;
        }
        if (f.isDirectory()) {
            currentDir = f;
            currentPage = 0;
            refresh();
            return;
        }
        String name = f.getName();
        boolean apk = isApkName(name);
        String mime = apk ? "application/vnd.android.package-archive" : mimeTypeFor(name);
        try {
            Intent intent = new Intent(apk ? Intent.ACTION_INSTALL_PACKAGE : Intent.ACTION_VIEW);
            Uri uri = FilesProvider.uriFor(f);
            intent.setDataAndType(uri, mime);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            context.startActivity(intent);
        } catch (ActivityNotFoundException e) {
            if (apk) {
                try {
                    Intent fallback = new Intent(Intent.ACTION_VIEW);
                    fallback.setDataAndType(FilesProvider.uriFor(f), mime);
                    fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    context.startActivity(fallback);
                    return;
                } catch (Exception ignored) {
                }
            }
            notifyStatus("No app can open " + name);
        } catch (Exception e) {
            Log.w(TAG, "Unable to open file " + f + ": " + e.getMessage());
            notifyStatus("Cannot open " + name);
        }
    }

    public void navigateUp() {
        if (currentDir == null || currentRootDir == null) return;
        if (pathsEqual(currentDir, currentRootDir)) return;
        File parent = currentDir.getParentFile();
        if (parent != null && isSameOrChild(currentRootDir, parent)) {
            currentDir = parent;
        } else {
            currentDir = currentRootDir;
        }
        currentPage = 0;
        refresh();
    }

    public void createFolder(final String name) {
        if (!isValidEntryName(name)) {
            notifyStatus("Invalid folder name");
            return;
        }
        final File dir = currentDir;
        if (dir == null || !dir.exists() || !dir.isDirectory()) {
            notifyStatus("Cannot create folder here");
            return;
        }
        final File target = new File(dir, name);
        if (!isDirectChild(dir, target)) {
            notifyStatus("Invalid folder name");
            return;
        }
        if (target.exists()) {
            notifyStatus("Folder already exists");
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                try {
                    ok = target.mkdirs();
                } catch (Exception e) {
                    Log.w(TAG, "mkdir failed for " + target + ": " + e.getMessage());
                }
                final boolean created = ok;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        notifyStatus(created ? "Folder created" : "Cannot create folder");
                        refresh();
                    }
                });
            }
        }).start();
    }

    public void renameEntry(final int hostIdx, final String newName) {
        if (!isValidEntryName(newName)) {
            notifyStatus("Invalid name");
            return;
        }
        if (hostIdx < 0 || hostIdx >= currentEntries.size()) {
            notifyStatus("File no longer exists");
            return;
        }
        final File src = currentEntries.get(hostIdx);
        if (src == null || !src.exists()) {
            notifyStatus("File no longer exists");
            refresh();
            return;
        }
        final File parent = src.getParentFile();
        if (parent == null) {
            notifyStatus("Rename failed");
            return;
        }
        final File dst = new File(parent, newName);
        if (!isDirectChild(parent, dst)) {
            notifyStatus("Invalid name");
            return;
        }
        if (src.getName().equals(newName)) {
            notifyStatus("Renamed");
            return;
        }
        if (dst.exists()) {
            notifyStatus("Name already exists");
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                try {
                    ok = src.renameTo(dst);
                } catch (Exception e) {
                    Log.w(TAG, "rename failed for " + src + ": " + e.getMessage());
                }
                final boolean renamed = ok;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        notifyStatus(renamed ? "Renamed" : "Rename failed");
                        refresh();
                    }
                });
            }
        }).start();
    }

    public void ejectUsb() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                File usb = resolveUsbRoot();
                String volumeId = findVolumeId(usb);
                String mountPath = canonicalPath(usb);
                boolean ok = false;
                if (isValidVolumeId(volumeId)) {
                    ok = runSuCommand("sm unmount " + volumeId);
                }
                if (!ok && isValidMountPath(mountPath)) {
                    ok = runSuCommand("umount " + mountPath);
                }
                final boolean ejected = ok;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (ejected) {
                            notifyStatus("USB safely ejected");
                            refresh();
                        } else {
                            notifyStatus("USB eject requires system permission");
                        }
                    }
                });
            }
        }).start();
    }

    public void copySelected(final int destRootId) {
        final List<File> selected = collectSelected();
        if (selected.isEmpty()) return;
        final File destDir = resolveRoot(destRootId);
        if (destDir == null || (!destDir.exists() && !destDir.mkdirs())) {
            notifyStatus("Destination unavailable");
            refresh();
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                int copied = 0;
                int failed = 0;
                for (File src : selected) {
                    if (src == null || !src.exists()) {
                        failed++;
                        continue;
                    }
                    File target = new File(destDir, src.getName());
                    try {
                        if (pathsEqual(src, target)) {
                            copied++;
                            continue;
                        }
                        if (src.isDirectory() && isSameOrChild(src, target)) {
                            failed++;
                            continue;
                        }
                        copyRecursive(src, target);
                        copied++;
                    } catch (IOException e) {
                        Log.w(TAG, "Copy failed for " + src + ": " + e.getMessage());
                        failed++;
                    }
                }
                final String msg = failed == 0
                        ? ("Copied " + copied + (copied == 1 ? " item" : " items"))
                        : ("Copied " + copied + ", failed " + failed);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        notifyStatus(msg);
                        refresh();
                    }
                });
            }
        }).start();
    }

    public void deleteSelected() {
        final List<File> selected = collectSelected();
        if (selected.isEmpty()) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                int deleted = 0;
                int failed = 0;
                for (File target : selected) {
                    if (target == null || !target.exists()) continue;
                    if (deleteRecursive(target)) {
                        deleted++;
                    } else {
                        failed++;
                    }
                }
                final String msg = failed == 0
                        ? ("Deleted " + deleted + (deleted == 1 ? " item" : " items"))
                        : ("Deleted " + deleted + ", failed " + failed);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        notifyStatus(msg);
                        refresh();
                    }
                });
            }
        }).start();
    }

    private List<File> collectSelected() {
        List<File> out = new ArrayList<File>();
        if (sink == null) return out;
        for (int i = 0; i < currentEntries.size(); i++) {
            if (sink.isHostSelected(i)) {
                out.add(currentEntries.get(i));
            }
        }
        return out;
    }

    private void notifyStatus(String msg) {
        if (sink != null && msg != null && msg.length() > 0) {
            sink.onStatusMessage(msg);
        }
    }

    private static File resolveRoot(int rootId) {
        switch (rootId) {
            case ROOT_USB:
                return resolveUsbRoot();
            case ROOT_DOWNLOADS:
                return Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            case ROOT_AUDIO:
                return Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC);
            case ROOT_VIDEOS:
                return Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES);
            case ROOT_IMAGES: {
                File pics = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES);
                if (pics != null && pics.exists()) return pics;
                return Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
            }
            case ROOT_INTERNAL:
            default:
                return Environment.getExternalStorageDirectory();
        }
    }

    /** Returns the currently mounted USB storage root, or null when none is mounted. */
    public static File getMountedUsbRoot() {
        return resolveUsbRoot();
    }

    private static File resolveUsbRoot() {
        // Scan /mnt/usb_storage*, /mnt/media_rw/*, and /storage/* (excluding emulated/self).
        File found = scanUsbParent(new File("/mnt"), "usb_storage", true);
        if (found != null) return found;
        found = scanUsbParent(new File("/mnt/media_rw"), null, false);
        if (found != null) return found;
        return scanStorageDir(new File("/storage"));
    }

    private static File scanUsbParent(File parent, String prefix, boolean checkNested) {
        File[] children = parent.listFiles();
        if (children == null) return null;
        for (File child : children) {
            if (child == null || !child.isDirectory()) continue;
            String name = child.getName();
            if (prefix != null && !name.startsWith(prefix)) continue;
            if (checkNested) {
                File[] nested = child.listFiles();
                if (nested != null) {
                    for (File sub : nested) {
                        if (isReadableMount(sub)) return sub;
                    }
                }
            }
            if (isReadableMount(child)) return child;
        }
        return null;
    }

    private static File scanStorageDir(File storageDir) {
        File[] children = storageDir.listFiles();
        if (children == null) return null;
        for (File child : children) {
            if (child == null || !child.isDirectory()) continue;
            String name = child.getName();
            if ("emulated".equalsIgnoreCase(name) || "self".equalsIgnoreCase(name)) continue;
            if (isReadableMount(child)) return child;
        }
        return null;
    }

    private static boolean isReadableMount(File dir) {
        if (dir == null || !dir.exists() || !dir.isDirectory() || !dir.canRead()) {
            return false;
        }
        return dir.listFiles() != null;
    }

    private static String relativeSubpath(File root, File current) {
        try {
            String rp = root.getCanonicalPath();
            String cp = current.getCanonicalPath();
            if (cp.equals(rp)) return "";
            if (cp.startsWith(rp + File.separator)) {
                return cp.substring(rp.length() + 1).replace(File.separatorChar, '/');
            }
        } catch (IOException ignored) {
        }
        return "";
    }

    private static boolean pathsEqual(File a, File b) {
        if (a == null || b == null) return false;
        try {
            return a.getCanonicalPath().equals(b.getCanonicalPath());
        } catch (IOException e) {
            return a.getAbsolutePath().equals(b.getAbsolutePath());
        }
    }

    private static boolean isSameOrChild(File base, File candidate) {
        if (base == null || candidate == null) return false;
        try {
            String bp = base.getCanonicalPath();
            String cp = candidate.getCanonicalPath();
            return cp.equals(bp) || cp.startsWith(bp + File.separator);
        } catch (IOException e) {
            String bp = base.getAbsolutePath();
            String cp = candidate.getAbsolutePath();
            return cp.equals(bp) || cp.startsWith(bp + File.separator);
        }
    }

    private static String formatFreeSpace(File dir) {
        if (dir == null || !dir.exists()) return "";
        try {
            StatFs stat = new StatFs(dir.getAbsolutePath());
            long bytes = stat.getAvailableBytes();
            if (bytes >= 1024L * 1024L * 1024L) {
                return String.format(Locale.US, "%.1f GB free", bytes / (1024.0 * 1024.0 * 1024.0));
            }
            if (bytes >= 1024L * 1024L) {
                return String.format(Locale.US, "%d MB free", bytes / (1024L * 1024L));
            }
            return String.format(Locale.US, "%d KB free", Math.max(0L, bytes / 1024L));
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String formatMeta(File f) {
        if (f.isDirectory()) {
            File[] items = f.listFiles();
            int n = items == null ? 0 : items.length;
            return n == 1 ? "1 item" : (n + " items");
        }
        long bytes = Math.max(0L, f.length());
        if (bytes >= 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        }
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        if (bytes >= 1024L) {
            return (bytes / 1024L) + " KB";
        }
        return bytes + " B";
    }

    public static boolean isValidEntryName(String name) {
        if (name == null) return false;
        int n = name.length();
        if (n == 0 || n > 255) return false;
        if (".".equals(name) || "..".equals(name)) return false;
        for (int i = 0; i < n; i++) {
            char c = name.charAt(i);
            if (c == '/' || c == '\\' || c < 0x20 || c == 0x7f) {
                return false;
            }
        }
        return true;
    }

    public static boolean isApkName(String name) {
        if (name == null) return false;
        return name.length() > 4 && name.toLowerCase(Locale.US).endsWith(".apk");
    }

    private static boolean isDirectChild(File parent, File child) {
        if (parent == null || child == null) return false;
        try {
            String pp = parent.getCanonicalPath();
            File cp = child.getParentFile();
            if (cp == null) return false;
            return pp.equals(cp.getCanonicalPath());
        } catch (IOException e) {
            File cp = child.getParentFile();
            return cp != null && parent.getAbsolutePath().equals(cp.getAbsolutePath());
        }
    }

    private static boolean isValidVolumeId(String id) {
        return id != null
                && id.length() > 0
                && !id.startsWith("-")
                && VOLUME_ID_PATTERN.matcher(id).matches();
    }

    private static String canonicalPath(File file) {
        if (file == null) return null;
        try {
            return file.getCanonicalPath();
        } catch (IOException e) {
            return file.getAbsolutePath();
        }
    }

    private static boolean isValidMountPath(String path) {
        return path != null
                && path.length() > 1
                && path.startsWith("/")
                && !path.contains("..")
                && MOUNT_PATH_PATTERN.matcher(path).matches();
    }

    private static String findVolumeId(File usb) {
        if (usb == null) return null;
        String path = canonicalPath(usb);
        if (path == null) return null;
        String smId = findVoldVolumeId(path);
        if (isValidVolumeId(smId)) {
            return smId;
        }
        String id = null;
        if (path.startsWith("/storage/")) {
            String rest = path.substring("/storage/".length());
            int slash = rest.indexOf('/');
            id = slash < 0 ? rest : rest.substring(0, slash);
            if ("emulated".equalsIgnoreCase(id) || "self".equalsIgnoreCase(id)) {
                id = null;
            }
        } else if (path.startsWith("/mnt/media_rw/")) {
            String rest = path.substring("/mnt/media_rw/".length());
            int slash = rest.indexOf('/');
            id = slash < 0 ? rest : rest.substring(0, slash);
        }
        if (id == null || id.length() == 0) {
            String name = usb.getName();
            if (name != null && name.length() > 0) id = name;
        }
        if (isValidVolumeId(id)) {
            return id;
        }
        return null;
    }

    /** Resolves the Android 7.1 vold volume ID (for example {@code public:8,1}) from sm list-volumes. */
    private static String findVoldVolumeId(String mountPath) {
        String output = runSuCommandCapture("sm list-volumes public");
        if (output == null || output.length() == 0) return null;
        String[] lines = output.split("\r?\n");
        String onlyMounted = null;
        int mountedCount = 0;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i] == null ? "" : lines[i].trim();
            if (line.length() == 0) continue;
            String[] tokens = line.split("\\s+");
            if (tokens.length < 2) continue;
            String id = tokens[0];
            if (!isValidVolumeId(id) || !id.startsWith("public:")) continue;
            if (!"mounted".equals(tokens[1])) continue;
            mountedCount++;
            onlyMounted = id;
            if (tokens.length >= 3) {
                String listedPath = tokens[2];
                if (listedPath.equals(mountPath)) return id;
                String listedCanon = listedPath.startsWith("/") ? canonicalPath(new File(listedPath)) : null;
                if (listedCanon != null && listedCanon.equals(mountPath)) return id;
            }
        }
        return mountedCount == 1 ? onlyMounted : null;
    }

    private static String runSuCommandCapture(String command) {
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", command);
            pb.redirectErrorStream(true);
            process = pb.start();
            InputStream is = process.getInputStream();
            StringBuilder out = new StringBuilder();
            byte[] buf = new byte[256];
            long deadline = System.currentTimeMillis() + 2500L;
            boolean exited = false;
            int exit = -1;
            while (System.currentTimeMillis() < deadline) {
                try {
                    while (is.available() > 0) {
                        int n = is.read(buf);
                        if (n > 0 && out.length() < 2048) {
                            out.append(new String(buf, 0, n, "UTF-8"));
                        }
                    }
                } catch (IOException ignored) {
                }
                if (!exited) {
                    try {
                        exit = process.exitValue();
                        exited = true;
                    } catch (IllegalThreadStateException e) {
                        try {
                            Thread.sleep(40L);
                        } catch (InterruptedException ignored) {
                        }
                    }
                } else if (is.available() <= 0) {
                    break;
                }
            }
            if (exited && exit == 0 && out.length() > 0) {
                return out.toString();
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (process != null) {
                try { process.destroy(); } catch (Throwable ignored) {}
            }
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
                            && !lower.contains("failed");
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
                try { process.destroy(); } catch (Throwable ignored) {}
            }
        }
    }

    private static String fileExtension(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot >= name.length() - 1) return "";
        return name.substring(dot + 1).toLowerCase(Locale.US);
    }

    private static int classifyFile(File f) {
        if (f.isDirectory()) return KIND_FOLDER;
        String ext = fileExtension(f.getName());
        if ("mp3".equals(ext) || "flac".equals(ext) || "wav".equals(ext) || "m4a".equals(ext)
                || "aac".equals(ext) || "ogg".equals(ext) || "opus".equals(ext) || "wma".equals(ext)) {
            return KIND_AUDIO;
        }
        if ("mp4".equals(ext) || "mkv".equals(ext) || "avi".equals(ext) || "mov".equals(ext)
                || "webm".equals(ext) || "3gp".equals(ext) || "m4v".equals(ext)) {
            return KIND_VIDEO;
        }
        if ("jpg".equals(ext) || "jpeg".equals(ext) || "png".equals(ext) || "webp".equals(ext)
                || "gif".equals(ext) || "bmp".equals(ext) || "heic".equals(ext)) {
            return KIND_IMAGE;
        }
        if ("m3u".equals(ext) || "m3u8".equals(ext) || "pls".equals(ext)) {
            return KIND_PLAYLIST;
        }
        return KIND_OTHER;
    }

    private static String mimeTypeFor(String name) {
        String ext = fileExtension(name);
        if ("apk".equals(ext)) return "application/vnd.android.package-archive";
        if (ext.length() > 0) {
            String mapped = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (mapped != null && mapped.length() > 0) return mapped;
        }
        if ("m3u".equals(ext) || "m3u8".equals(ext)) return "audio/x-mpegurl";
        if ("flac".equals(ext)) return "audio/flac";
        if ("mkv".equals(ext)) return "video/x-matroska";
        return "*/*";
    }

    private static void copyRecursive(File src, File dst) throws IOException {
        if (src.isDirectory()) {
            if (!dst.exists() && !dst.mkdirs()) {
                throw new IOException("mkdir failed: " + dst);
            }
            File[] children = src.listFiles();
            if (children == null) return;
            for (File child : children) {
                if (child == null) continue;
                copyRecursive(child, new File(dst, child.getName()));
            }
            return;
        }
        InputStream in = null;
        OutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
        } finally {
            if (in != null) try { in.close(); } catch (IOException ignored) {}
            if (out != null) try { out.close(); } catch (IOException ignored) {}
        }
    }

    private static boolean deleteRecursive(File target) {
        if (target.isDirectory()) {
            File[] children = target.listFiles();
            if (children != null) {
                for (File child : children) {
                    if (child != null) deleteRecursive(child);
                }
            }
        }
        return target.delete();
    }
}
