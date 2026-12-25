/*
 * Copyright (C) 2026 Lokesh Sparrow
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package app.loki.extension;

import android.annotation.SuppressLint;
import android.media.ExifInterface;
import android.os.Build;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/** Handles photo and video capture clocks and writes the local capture time and offset into staged JPEGs. */
@SuppressLint("ExifInterface") // This extension runs in the Photos process without bundling AndroidX ExifInterface.
final class PhotosCaptureDates {
    private PhotosCaptureDates() {
    }

    static void writeJpegCaptureTime(File file, long wall, long utc) throws IOException {
        // The extension still verifies both timestamps after upload on older Android versions.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
        String offset = offset(wall, utc);
        if (offset == null) throw new IOException("Could not read the original photo's capture timezone; original kept");
        String date = formatWall(wall, "yyyy:MM:dd HH:mm:ss");
        ExifInterface exif = new ExifInterface(file.getAbsolutePath());
        String dateField = ExifInterface.TAG_DATETIME_ORIGINAL;
        String offsetField = ExifInterface.TAG_OFFSET_TIME_ORIGINAL;
        if (matches(exif, dateField, date) && matches(exif, offsetField, offset)) return;

        exif.setAttribute(dateField, date);
        exif.setAttribute(offsetField, offset);
        exif.saveAttributes();
        ExifInterface saved = new ExifInterface(file.getAbsolutePath());
        if (!matches(saved, dateField, date) || !matches(saved, offsetField, offset)) {
            throw new IOException("Could not preserve the photo's capture date and timezone in the JPEG; original kept");
        }
    }

    private static boolean matches(ExifInterface exif, String field, String value) {
        return value.equals(exif.getAttribute(field));
    }

    static String offset(long wall, long utc) {
        if (wall == 0 || utc == 0) return null;
        // Photos stores the local clock reading as if it were UTC in capture_timestamp.
        long seconds = Math.floorDiv(wall, 1000L) - Math.floorDiv(utc, 1000L);
        if (seconds % 60 != 0 || Math.abs(seconds) > 18 * 3600L) return null;
        long minutes = Math.abs(seconds) / 60;
        return String.format(Locale.ROOT, "%s%02d:%02d", seconds < 0 ? "-" : "+", minutes / 60, minutes % 60);
    }

    static String describe(long wall, long utc) {
        String offset = offset(wall, utc);
        return formatWall(wall, "yyyy-MM-dd HH:mm:ss") + (offset == null ? " (offset unavailable)" : " " + offset);
    }

    private static String formatWall(long wall, String pattern) {
        SimpleDateFormat format = new SimpleDateFormat(pattern, Locale.ROOT);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date(wall));
    }
}
