package io.snens.android;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;

public final class PhotoProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (uri.getPathSegments().size() == 4 && !"r".equals(mode)) {
            throw new FileNotFoundException("Attachments are read-only");
        }
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.parseMode(mode));
    }

    @Override public String getType(Uri uri) {
        return uri.getPathSegments().size() == 4 ? "application/octet-stream" : "image/jpeg";
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        String[] columns = projection == null
                ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
        MatrixCursor cursor = new MatrixCursor(columns);
        File file = file(uri);
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String column : columns) {
            if (OpenableColumns.DISPLAY_NAME.equals(column)) row.add(file.getName());
            else if (OpenableColumns.SIZE.equals(column)) row.add(file.length());
            else row.add(null);
        }
        return cursor;
    }

    private File file(Uri uri) {
        java.util.List<String> segments = uri.getPathSegments();
        String name = uri.getLastPathSegment();
        if (segments.size() == 4 && "attachment".equals(segments.get(0))
                && segments.get(1).matches("[A-Za-z0-9_-]{43}")
                && segments.get(2).matches("[A-Za-z0-9_-]{43}")
                && segments.get(3).matches("file-[A-Za-z0-9_-]{43}")) {
            return new File(getContext().getFilesDir(), "profiles/" + segments.get(1)
                    + "/" + segments.get(2) + "/" + segments.get(3));
        }
        if (segments.size() != 1 || name == null
                || !name.matches("[A-Za-z0-9_-]{43}(\\.capture)?\\.jpg")) {
            throw new IllegalArgumentException("Invalid photo URI");
        }
        return new File(getContext().getFilesDir(), "photos/" + name);
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
    @Override public int delete(Uri uri, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
}
