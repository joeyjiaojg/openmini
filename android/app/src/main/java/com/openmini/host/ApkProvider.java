package com.openmini.host;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 极简 FileProvider：只暴露两类白名单文件——cacheDir 里的更新包，
 * 以及 cacheDir/capture/ 下由宿主自己创建的临时拍照文件。
 * 不引入 androidx，保持小盒子零第三方依赖；任何越界路径一律拒绝，
 * 避免被当成任意文件读取通道。
 */
public class ApkProvider extends ContentProvider {

    static final String AUTHORITY = "com.openmini.host.apkprovider";
    static final String CAPTURE_DIR = "capture";

    static Uri updateUri() {
        return new Uri.Builder().scheme("content").authority(AUTHORITY).path("/update.apk").build();
    }

    static Uri captureUri(String name) {
        return new Uri.Builder().scheme("content").authority(AUTHORITY)
                .path("/" + CAPTURE_DIR + "/" + name).build();
    }

    static Uri diagUri() {
        return new Uri.Builder().scheme("content").authority(AUTHORITY)
                .path("/diagnostics.txt").build();
    }

    /** 只解析本 provider 的白名单路径；越界返回 null */
    private File resolve(Uri uri) {
        if (uri == null || !AUTHORITY.equals(uri.getAuthority())) return null;
        String path = uri.getPath();
        if (path == null) return null;
        Context c = getContext();
        if (c == null) return null;
        // 兼容历史路径：自更新一直用 /openmini-update.apk，不能改
        if ("/update.apk".equals(path) || ("/" + MainActivity.UPDATE_APK).equals(path)) {
            return new File(c.getCacheDir(), MainActivity.UPDATE_APK);
        }
        if ("/backup.zip".equals(path)) {
            return new File(c.getCacheDir(), "backup.zip");
        }
        if ("/diagnostics.txt".equals(path)) {
            return new File(c.getCacheDir(), "diagnostics.txt");
        }
        String prefix = "/" + CAPTURE_DIR + "/";
        if (path.startsWith(prefix)) {
            String name = path.substring(prefix.length());
            // 只有单层文件名、且是宿主生成的照片名才放行，挡住 ../ 穿越
            if (name.length() == 0 || name.contains("/") || name.contains("\\") || name.contains("..")) return null;
            if (!name.startsWith("om_") || !name.endsWith(".jpg")) return null;
            return new File(new File(c.getCacheDir(), CAPTURE_DIR), name);
        }
        return null;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        File f = resolve(uri);
        if (f == null) return null;
        String n = f.getName();
        if (n.endsWith(".jpg")) return "image/jpeg";
        if (n.endsWith(".zip")) return "application/zip";
        if (n.endsWith(".txt")) return "text/plain";
        return "application/vnd.android.package-archive";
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
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = resolve(uri);
        if (f == null || !f.isFile()) throw new FileNotFoundException("no such file");
        int m = ParcelFileDescriptor.MODE_READ_ONLY;
        if (mode != null && mode.contains("w")) m = ParcelFileDescriptor.MODE_READ_WRITE;
        return ParcelFileDescriptor.open(f, m);
    }
}
