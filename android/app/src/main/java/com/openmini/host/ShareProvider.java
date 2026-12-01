package com.openmini.host;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.regex.Pattern;

/**
 * 把宿主 cacheDir/share/ 下的文件安全地暴露给系统分享（微信等）。
 * 不引入 androidx，保持零第三方依赖；只认固定目录 + 白名单文件名，
 * 不做任意路径读取，避免被当成通用文件读取通道。
 */
public class ShareProvider extends ContentProvider {

    public static final String AUTHORITY = "com.openmini.host.shareprovider";

    private static final Pattern NAME =
            Pattern.compile("[A-Za-z0-9_-]{1,60}\\.(pdf|jpg|jpeg|png)");

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        String name = safeName(uri);
        if (name == null) return null;
        File f = fileFor(uri, name);
        if (f == null || !f.isFile()) return null;
        // WebView 处理 content:// 的 <input type=file> 时会查这两个字段
        MatrixCursor c = new MatrixCursor(new String[]{"_display_name", "_size"});
        c.addRow(new Object[]{name, f.length()});
        return c;
    }

    @Override
    public String getType(Uri uri) {
        String name = safeName(uri);
        if (name == null) return "application/octet-stream";
        if (name.endsWith(".pdf")) return "application/pdf";
        if (name.endsWith(".png")) return "image/png";
        return "image/jpeg";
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
        if (!"r".equals(mode)) throw new FileNotFoundException("read only");
        String name = safeName(uri);
        if (name == null) throw new FileNotFoundException("bad name");
        File f = fileFor(uri, name);
        if (f == null || !f.isFile()) throw new FileNotFoundException("no such file");
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    /** share/ 给系统分享；capture/ 是相机拍照后给 WebView 回读的临时图。两者都只读。 */
    private File fileFor(Uri uri, String name) {
        if (uri == null) return null;
        String path = uri.getPath();
        String sub = (path != null && path.contains("/capture/")) ? "capture" : "share";
        return new File(new File(getContext().getCacheDir(), sub), name);
    }

    private static String safeName(Uri uri) {
        if (uri == null) return null;
        String s = uri.getLastPathSegment();
        if (s == null || !NAME.matcher(s).matches()) return null;
        return s;
    }
}
