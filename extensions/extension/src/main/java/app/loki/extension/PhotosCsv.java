/*
 * Copyright (C) 2026 Lokesh Sparrow
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package app.loki.extension;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Exports the current filtered list without opening or modifying any media items. */
public final class PhotosCsv {
    private PhotosCsv() {
    }

    public static String save(Context context, List<PhotosLibrary.Item> items) {
        String timestamp = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(new Date());
        String name = "loki-google-photos-charged-" + timestamp + ".csv";
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                return saveToDownloads(context.getContentResolver(), MediaStore.Downloads.EXTERNAL_CONTENT_URI, name, items);
            }
            File folder = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (folder == null) return null;
            File file = new File(folder, name);
            if (!file.createNewFile()) return null;
            boolean saved = false;
            try {
                write(new FileOutputStream(file), items);
                saved = true;
                return file.getAbsolutePath();
            } finally {
                if (!saved) file.delete();
            }
        } catch (IOException | RuntimeException error) {
            return null;
        }
    }

    private static String saveToDownloads(ContentResolver resolver, Uri downloads, String name, List<PhotosLibrary.Item> items)
            throws IOException {
        String folder = Environment.DIRECTORY_DOWNLOADS + "/Loki Patches";
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "text/csv");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, folder);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri file = resolver.insert(downloads, values);
        if (file == null) return null;

        boolean saved = false;
        try {
            OutputStream stream = resolver.openOutputStream(file, "w");
            if (stream == null) return null;
            write(stream, items);
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            saved = resolver.update(file, values, null, null) == 1;
            return saved ? folder + "/" + name : null;
        } finally {
            if (!saved) resolver.delete(file, null, null);
        }
    }

    static void write(OutputStream stream, List<PhotosLibrary.Item> items) throws IOException {
        SimpleDateFormat date = PhotosLibrary.captureFormat("yyyy-MM-dd", Locale.US);
        try (BufferedWriter csv = new BufferedWriter(new OutputStreamWriter(stream, StandardCharsets.UTF_8))) {
            csv.write("\uFEFFfilename,date_shown,size_value,size_unit,on_this_phone,in_google_photos,quota_charged_bytes,"
                    + "is_favorite,in_album,album_names\r\n");
            for (PhotosLibrary.Item item : items) {
                String size = PhotosLibrary.size(item.bytes).replace(' ', ',');
                String day = item.time > 0 ? date.format(new Date(item.time)) : "";
                String metadata = ",,";
                if (item.metadata != null) {
                    List<String> names = new ArrayList<>();
                    for (PhotosCarry.Album album : item.metadata.albums()) names.add(album.name);
                    String inAlbum = item.metadata.albumsIncomplete() && names.isEmpty()
                            ? "" : Boolean.toString(!names.isEmpty());
                    metadata = item.metadata.favorite + "," + inAlbum + "," + text(android.text.TextUtils.join("; ", names));
                }
                csv.write(text(item.name) + "," + day + "," + size + "," + (item.uri != null)
                        + ",true," + item.bytes + "," + metadata + "\r\n");
            }
        }
    }

    private static String text(String name) {
        if (name == null) return "";
        // Quoting a CSV field does not stop spreadsheets from interpreting a formula.
        String trimmed = name.trim();
        if ((!trimmed.isEmpty() && "=+-@".indexOf(trimmed.charAt(0)) >= 0)
                || name.startsWith("\t") || name.startsWith("\r") || name.startsWith("\n")) {
            name = "'" + name;
        }
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }
}
