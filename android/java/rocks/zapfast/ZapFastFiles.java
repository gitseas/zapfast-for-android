package rocks.zapfast;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Hands one of ZapFast's own files to the app that opens it.
 *
 * Files arrive in the app's private folders, which another app cannot read
 * directly; a content URI with a temporary read grant is how Android passes
 * one over.
 */
public class ZapFastFiles extends ContentProvider {
    static final String AUTHORITY = "rocks.zapfast.files";

    /** A content URI for a file in the app's folders. */
    static Uri uriFor(File file) {
        return new Uri.Builder()
            .scheme("content")
            .authority(AUTHORITY)
            .appendPath("file")
            .appendQueryParameter("path", file.getAbsolutePath())
            .build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("read only");
        return ParcelFileDescriptor.open(
            allowed(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        String name = allowed(uri).getName();
        int dot = name.lastIndexOf('.');
        String extension = dot >= 0 ? name.substring(dot + 1).toLowerCase() : "";
        String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        return type != null ? type : "application/octet-stream";
    }

    @Override
    public Cursor query(
        Uri uri,
        String[] projection,
        String selection,
        String[] selectionArgs,
        String sortOrder
    ) {
        File file = allowed(uri);
        String[] columns = projection != null
            ? projection
            : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(columns, 1);
        Object[] row = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) {
                row[i] = file.getName();
            } else if (OpenableColumns.SIZE.equals(columns[i])) {
                row[i] = file.length();
            }
        }
        cursor.addRow(row);
        return cursor;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read only");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read only");
    }

    /** The file, if it really is inside the app's own folders. */
    private File allowed(Uri uri) {
        String path = uri.getQueryParameter("path");
        if (path == null) throw new SecurityException("no path");
        try {
            File file = new File(path).getCanonicalFile();
            File cache = getContext().getCacheDir().getCanonicalFile();
            File files = getContext().getFilesDir().getCanonicalFile();
            if (!inside(file, cache) && !inside(file, files)) {
                throw new SecurityException("outside the app's folders");
            }
            return file;
        } catch (SecurityException error) {
            throw error;
        } catch (Exception error) {
            throw new SecurityException("an unreadable path", error);
        }
    }

    private static boolean inside(File file, File folder) {
        return file.getPath().startsWith(folder.getPath() + File.separator);
    }
}
