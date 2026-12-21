package com.thedrackjesus.jarvislauncher;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.List;

/**
 * Read-only provider that serves APK files to the official package
 * installer. Only .apk files under the public Download folder, the
 * Jarvis inbox (app-specific external files, where LAN uploads land),
 * or the Jarvis caches are served, canonical-path checked, and only to
 * holders of a per-intent URI grant. No directory listing, no writes.
 *
 * v4.3 fix: uploads land in the inbox
 * (getExternalFilesDir(null)/Download), which v4.0-v4.2 did not allow
 * here, so the installer got FileNotFoundException on openFile and
 * showed "problema ao analisar o pacote" for a perfectly valid APK.
 */
public class ApkProvider extends ContentProvider {
    static final String AUTHORITY = "com.thedrackjesus.jarvislauncher.apks";

    static Uri uriFor(Context ctx, File apk) {
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath(apk.getAbsolutePath())
                .build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public void attachInfo(Context context, ProviderInfo info) {
        super.attachInfo(context, info);
    }

    private List<File> allowedRoots() throws Exception {
        List<File> roots = new ArrayList<>();
        Context ctx = getContext();
        File download = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS);
        if (download != null) roots.add(download.getCanonicalFile());
        File storage = Environment.getExternalStorageDirectory();
        if (storage != null) roots.add(storage.getCanonicalFile());
        if (ctx != null) {
            File inbox = ctx.getExternalFilesDir(null);
            if (inbox != null) roots.add(inbox.getCanonicalFile());
            File cache = ctx.getCacheDir();
            if (cache != null) roots.add(cache.getCanonicalFile());
            File externalCache = ctx.getExternalCacheDir();
            if (externalCache != null) roots.add(externalCache.getCanonicalFile());
        }
        return roots;
    }

    private File resolve(Uri uri) throws FileNotFoundException {
        try {
            String path = uri.getLastPathSegment();
            if (path == null) throw new FileNotFoundException("no path");
            File file = new File(path).getCanonicalFile();
            if (!file.isFile() || !(Tools.isApk(file) || Tools.isViewable(file))) {
                throw new FileNotFoundException("not a servable file");
            }
            String p = file.getPath();
            for (File root : allowedRoots()) {
                if (p.startsWith(root.getPath() + File.separator)) {
                    return file;
                }
            }
            throw new FileNotFoundException("outside allowed roots");
        } catch (FileNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw new FileNotFoundException(String.valueOf(e));
        }
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode)
            throws FileNotFoundException {
        if (!"r".equals(mode) && !"rt".equals(mode)) {
            throw new FileNotFoundException("read only");
        }
        return ParcelFileDescriptor.open(resolve(uri),
                ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        try {
            return Tools.mimeFor(resolve(uri));
        } catch (Exception e) {
            return "application/vnd.android.package-archive";
        }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        // Some firmware installers query OpenableColumns before parsing;
        // a null cursor reads as an unreadable package there.
        try {
            File file = resolve(uri);
            MatrixCursor cursor = new MatrixCursor(new String[]{
                    OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
            cursor.addRow(new Object[]{file.getName(), file.length()});
            return cursor;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
                      String[] selectionArgs) {
        return 0;
    }
}
