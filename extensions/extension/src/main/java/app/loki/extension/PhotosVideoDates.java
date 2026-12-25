/*
 * Copyright (C) 2026 Lokesh Sparrow
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package app.loki.extension;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/** Preserves the capture timestamp Android reads from an MP4 or QuickTime movie header. */
final class PhotosVideoDates {
    private static final long MP4_EPOCH_OFFSET_SECONDS = 2_082_844_800L;
    private static final long UNSIGNED_INT_MAX = 0xffff_ffffL;
    private static final int MOOV = 0x6d6f6f76;
    private static final int MVHD = 0x6d766864;

    private PhotosVideoDates() {
    }

    static void writeCaptureTime(File file, long captureMillis) throws IOException {
        if (captureMillis == 0) return;
        long seconds = Math.floorDiv(captureMillis, 1000L) + MP4_EPOCH_OFFSET_SECONDS;
        if (seconds <= 0) return;

        try (RandomAccessFile movie = new RandomAccessFile(file, "rw")) {
            long movieEnd = findBox(movie, movie.length(), MOOV);
            if (movieEnd < 0) return;
            long headerEnd = findBox(movie, movieEnd, MVHD);
            if (headerEnd < 0 || headerEnd - movie.getFilePointer() < 4) return;

            int version = movie.readInt() >>> 24;
            long remaining = headerEnd - movie.getFilePointer();
            // Replace only the creation time. No box sizes, media offsets, or streams change.
            if (version == 0 && remaining >= 16 && seconds <= UNSIGNED_INT_MAX) {
                movie.writeInt((int) seconds);
            } else if (version == 1 && remaining >= 28) {
                movie.writeLong(seconds);
            }
        }
    }

    /** Finds a direct child box, positions at its payload, and returns its exclusive end. */
    private static long findBox(RandomAccessFile file, long end, int wanted) throws IOException {
        while (end - file.getFilePointer() >= 8) {
            long start = file.getFilePointer();
            long size = file.readInt() & UNSIGNED_INT_MAX;
            int type = file.readInt();
            if (size == 1) {
                if (end - start < 16) return -1;
                size = file.readLong();
            } else if (size == 0) {
                size = end - start;
            }
            if (size < file.getFilePointer() - start || size > end - start) return -1;
            if (type == wanted) return start + size;
            file.seek(start + size);
        }
        return -1;
    }
}
