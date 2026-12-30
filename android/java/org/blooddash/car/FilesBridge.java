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
import java.util.List;
import java.util.Locale;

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

    private static final String TAG = "BloodDash";

    public interface Sink {
        void begin(int rootId, boolean usbMounted, String subpath, String freeSpace);
        void pushEntry(int kindId, String name, String meta, int hostIdx);
        void commit();
        boolean isHostSelected(int hostIdx);
        void onStatusMessage(String message);
    }

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Sink sink;
    private boolean registered = false;

    private int currentRootId = ROOT_INTERNAL;
    private File currentRootDir = null;
    private File currentDir = null;
    private final List<File> currentEntries = new ArrayList<File>();

    private final BroadcastReceiver mediaReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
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
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_MEDIA_MOUNTED);
        filter.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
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
        registered = false;
    }

    public void openRoot(int rootId) {
        if (rootId < ROOT_INTERNAL || rootId > ROOT_IMAGES) {
            rootId = ROOT_INTERNAL;
        }
        currentRootId = rootId;
        currentRootDir = resolveRoot(rootId);
        currentDir = currentRootDir;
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
                sink.begin(ROOT_USB, false, "", "");
                sink.commit();
                return;
            }
            if (currentRootDir == null || !isSameOrChild(usbDir, currentDir)) {
                currentRootDir = usbDir;
                currentDir = usbDir;
            }
        } else if (currentRootDir == null) {
            currentRootDir = resolveRoot(currentRootId);
            currentDir = currentRootDir;
        }

        if (currentDir == null || !currentDir.exists() || !currentDir.isDirectory()) {
            currentEntries.clear();
            String free = formatFreeSpace(currentRootDir);
            sink.begin(currentRootId, usbMounted, "", free);
            sink.commit();
            return;
        }

        String subpath = relativeSubpath(currentRootDir, currentDir);
        String free = formatFreeSpace(currentDir);
        currentEntries.clear();
        sink.begin(currentRootId, usbMounted, subpath, free);

        File[] files = null;
        try {
            files = currentDir.listFiles();
        } catch (Exception e) {
            Log.w(TAG, "listFiles failed for " + currentDir + ": " + e.getMessage());
        }
        if (files != null) {
            int hostIdx = 0;
            for (File f : files) {
                if (hostIdx >= MAX_ENTRIES) break;
                if (f == null) continue;
                String name = f.getName();
                if (name == null || name.length() == 0) continue;
                int kindId = classifyFile(f);
                String meta = formatMeta(f);
                currentEntries.add(f);
                sink.pushEntry(kindId, name, meta, hostIdx);
                hostIdx++;
            }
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
            refresh();
            return;
        }
        String mime = mimeTypeFor(f.getName());
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            Uri uri = FilesProvider.uriFor(f);
            intent.setDataAndType(uri, mime);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            context.startActivity(intent);
        } catch (ActivityNotFoundException e) {
            notifyStatus("No app can open " + f.getName());
        } catch (Exception e) {
            Log.w(TAG, "Unable to open file " + f + ": " + e.getMessage());
            notifyStatus("Cannot open " + f.getName());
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
        refresh();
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
