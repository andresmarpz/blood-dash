package org.blooddash.car;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Read-only ContentProvider for opening Files entries with content:// URIs.
 * Strictly confines reads to canonical paths under external storage or
 * mounted USB roots; rejects path traversal and write modes.
 */
public class FilesProvider extends ContentProvider {
    public static final String AUTHORITY = "org.blooddash.car.files";
    private static final String SEGMENT_OPEN = "open";

    public static Uri uriFor(File file) {
        String path;
        try {
            path = file.getCanonicalPath();
        } catch (IOException e) {
            path = file.getAbsolutePath();
        }
        Uri.Builder builder = new Uri.Builder();
        builder.scheme("content");
        builder.authority(AUTHORITY);
        builder.appendPath(SEGMENT_OPEN);
        String[] parts = path.split("/");
        for (String part : parts) {
            if (part != null && part.length() > 0) {
                builder.appendPath(part);
            }
        }
        return builder.build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (uri == null) throw new FileNotFoundException("Missing URI");
        if (mode != null && !"r".equals(mode)) {
            throw new SecurityException("FilesProvider is read-only");
        }
        File file = resolveFile(uri);
        try {
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        } catch (FileNotFoundException e) {
            throw e;
        } catch (Exception e) {
            FileNotFoundException fnf = new FileNotFoundException("Unable to open " + file);
            fnf.initCause(e);
            throw fnf;
        }
    }

    private File resolveFile(Uri uri) throws FileNotFoundException {
        List<String> segments = uri.getPathSegments();
        if (segments == null || segments.size() < 2 || !SEGMENT_OPEN.equals(segments.get(0))) {
            throw new SecurityException("Invalid file URI");
        }
        StringBuilder path = new StringBuilder();
        for (int i = 1; i < segments.size(); i++) {
            path.append('/').append(segments.get(i));
        }
        File candidate = new File(path.toString());
        String canonical;
        try {
            canonical = candidate.getCanonicalPath();
        } catch (IOException e) {
            throw new SecurityException("Unable to resolve path");
        }
        if (!isUnderAllowedRoot(canonical)) {
            throw new SecurityException("Path outside allowed storage roots");
        }
        File file = new File(canonical);
        if (!file.exists() || !file.isFile()) {
            throw new FileNotFoundException("File not found");
        }
        if (!file.canRead()) {
            throw new FileNotFoundException("File not readable");
        }
        return file;
    }

    private boolean isUnderAllowedRoot(String canonicalPath) {
        List<String> roots = allowedRootPaths(getContext());
        for (String root : roots) {
            if (canonicalPath.equals(root) || canonicalPath.startsWith(root + File.separator)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> allowedRootPaths(Context context) {
        List<String> roots = new ArrayList<String>();
        addRoot(roots, Environment.getExternalStorageDirectory());
        addRoot(roots, Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS));
        addRoot(roots, Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC));
        addRoot(roots, Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES));
        addRoot(roots, Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES));
        addRoot(roots, Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM));
        addRoot(roots, Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS));
        if (context != null) {
            addRoot(roots, context.getExternalFilesDir(null));
        }
        File usb = resolveUsbRoot();
        if (usb != null) {
            addRoot(roots, usb);
        }
        return roots;
    }

    private static void addRoot(List<String> roots, File dir) {
        if (dir == null) return;
        String canonical;
        try {
            canonical = dir.getCanonicalPath();
        } catch (IOException e) {
            canonical = dir.getAbsolutePath();
        }
        if (canonical != null && canonical.length() > 1 && !roots.contains(canonical)) {
            roots.add(canonical);
        }
    }

    private static File resolveUsbRoot() {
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

    @Override
    public String getType(Uri uri) {
        if (uri == null) return null;
        String path = uri.getLastPathSegment();
        if (path == null) return null;
        int dot = path.lastIndexOf('.');
        if (dot < 0 || dot >= path.length() - 1) return "*/*";
        String ext = path.substring(dot + 1).toLowerCase(Locale.US);
        if ("apk".equals(ext)) return "application/vnd.android.package-archive";
        String mapped = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (mapped != null && mapped.length() > 0) return mapped;
        if ("m3u".equals(ext) || "m3u8".equals(ext)) return "audio/x-mpegurl";
        if ("flac".equals(ext)) return "audio/flac";
        if ("mkv".equals(ext)) return "video/x-matroska";
        return "*/*";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File file;
        try {
            file = resolveFile(uri);
        } catch (Exception e) {
            return new MatrixCursor(new String[0]);
        }
        if (file == null) return null;
        if (projection == null) {
            projection = new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        }
        String[] cols = new String[projection.length];
        Object[] values = new Object[projection.length];
        int i = 0;
        for (String col : projection) {
            if (OpenableColumns.DISPLAY_NAME.equals(col)) {
                cols[i] = OpenableColumns.DISPLAY_NAME;
                values[i++] = file.getName();
            } else if (OpenableColumns.SIZE.equals(col)) {
                cols[i] = OpenableColumns.SIZE;
                values[i++] = file.length();
            }
        }
        String[] outCols = new String[i];
        Object[] outValues = new Object[i];
        System.arraycopy(cols, 0, outCols, 0, i);
        System.arraycopy(values, 0, outValues, 0, i);
        MatrixCursor cursor = new MatrixCursor(outCols, 1);
        cursor.addRow(outValues);
        return cursor;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("FilesProvider is read-only");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("FilesProvider is read-only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("FilesProvider is read-only");
    }
}
