/*
 * Adapted from Akash-Sriram/morphe-google-photos (GPL-3.0), extensions/.../toolkit/DedupBreaker.java at v1.20.0.
 * Loki Patches also handles JPEG MP indexes so adding a comment preserves auxiliary images.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package app.loki.extension;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;

/**
 * Makes a file differ from every earlier upload without touching the picture or sound: one comment segment (JPEG),
 * a trailing 'free' box (MP4, MOV, HEIC), tEXt (PNG), comment (GIF), JUNK (WebP) or Void (MKV/WebM). Google matches
 * uploads by content, so the tagged copy is taken as a new item instead of the old charged one.
 */
public final class PhotosDedupBreaker {
    private static final byte[] PNG_SIGNATURE = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};
    private static final byte[] IEND = {0, 0, 0, 0, 73, 69, 78, 68, (byte) 174, 66, 96, (byte) 130};

    private PhotosDedupBreaker() {
    }

    private enum Container {
        JPEG {
            @Override
            boolean tag(File file, String token) throws IOException {
                long insertion = 2;
                try (RandomAccessFile input = new RandomAccessFile(file, "rw")) {
                    long mpfStart = -1;
                    MpfPrimary mpf = null;
                    while (true) {
                        input.seek(insertion);
                        if (input.read() != 0xFF) return false;
                        int marker;
                        do {
                            marker = input.read();
                        } while (marker == 0xFF);
                        if (marker < 0xC0 || marker == 0xD8 || marker == 0xD9
                                || (marker >= 0xD0 && marker <= 0xD7)) return false;
                        if (input.length() - input.getFilePointer() < 2) return false;
                        int length = input.readUnsignedShort();
                        long end = input.getFilePointer() + length - 2;
                        if (length < 2 || end > input.length()) return false;
                        if (marker < 0xE0 || marker > 0xEF) break;
                        if (marker == 0xE2 && length >= 6 && input.readInt() == 0x4d504600) { // MPF\0
                            if (mpf != null) return false;
                            mpfStart = insertion;
                            mpf = MpfPrimary.read(input, end);
                            if (mpf == null) return false;
                        }
                        insertion = end;
                    }

                    byte[] payload = token.getBytes(StandardCharsets.UTF_8);
                    int payloadLength = Math.min(payload.length, 65533);
                    int segmentLength = payloadLength + 4;
                    if (mpf != null) {
                        // Insert before the MP header, so its relative auxiliary-image offsets do not move.
                        // A primary size measured from the first SOI still needs to grow.
                        insertion = mpfStart;
                        if (!mpf.grow(input, segmentLength)) return false;
                    }
                    byte[] buffer = new byte[65536];
                    long length = input.length();
                    input.setLength(length + segmentLength);
                    long position = length;
                    while (position > insertion) {
                        int size = (int) Math.min(buffer.length, position - insertion);
                        position -= size;
                        input.seek(position);
                        input.readFully(buffer, 0, size);
                        input.seek(position + segmentLength);
                        input.write(buffer, 0, size);
                    }
                    input.seek(insertion);
                    input.write(0xFF);
                    input.write(0xFE);
                    input.writeShort(payloadLength + 2);
                    input.write(payload, 0, payloadLength);
                    return true;
                }
            }
        },
        ISO_BMFF {
            @Override
            boolean tag(File file, String token) throws IOException {
                long length;
                try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
                    length = input.length();
                    long position = 0;
                    while (position < length) {
                        if (length - position < 8) return false;
                        input.seek(position);
                        long size = input.readInt() & 0xFFFFFFFFL;
                        input.skipBytes(4);
                        int header = 8;
                        if (size == 0) return false;
                        if (size == 1) {
                            if (length - position < 16) return false;
                            size = input.readLong();
                            header = 16;
                        }
                        if (size < header || size > length - position) return false;
                        position += size;
                    }
                }
                byte[] payload = token.getBytes(StandardCharsets.UTF_8);
                long size = 8L + payload.length;
                try (FileOutputStream output = new FileOutputStream(file, true)) {
                    output.write(new byte[]{(byte) (size >>> 24), (byte) (size >>> 16),
                            (byte) (size >>> 8), (byte) size, 'f', 'r', 'e', 'e'});
                    output.write(payload);
                } catch (IOException e) {
                    try (RandomAccessFile output = new RandomAccessFile(file, "rw")) {
                        output.setLength(length);
                    }
                    throw e;
                }
                return true;
            }
        },
        PNG {
            @Override
            boolean tag(File file, String token) throws IOException {
                byte[] text = ("Comment\0" + token).getBytes(StandardCharsets.ISO_8859_1);
                byte[] type = {'t', 'E', 'X', 't'};
                CRC32 crc = new CRC32();
                crc.update(type);
                crc.update(text);
                try (RandomAccessFile output = new RandomAccessFile(file, "rw")) {
                    long length = output.length();
                    if (length < PNG_SIGNATURE.length + IEND.length) return false;
                    byte[] end = new byte[IEND.length];
                    output.seek(length - IEND.length);
                    output.readFully(end);
                    if (!Arrays.equals(end, IEND)) return false;
                    try {
                        output.setLength(length - IEND.length);
                        output.seek(length - IEND.length);
                        output.writeInt(text.length);
                        output.write(type);
                        output.write(text);
                        output.writeInt((int) crc.getValue());
                        output.write(IEND);
                    } catch (IOException e) {
                        output.setLength(length - IEND.length);
                        output.seek(length - IEND.length);
                        output.write(IEND);
                        throw e;
                    }
                }
                return true;
            }
        },
        GIF {
            @Override
            boolean tag(File file, String token) throws IOException {
                byte[] payload = token.getBytes(StandardCharsets.UTF_8);
                int subLen = Math.min(payload.length, 255);
                if (subLen <= 0) return false;
                try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
                    long length = raf.length();
                    if (length < 14) return false;
                    byte[] hdr = new byte[6];
                    raf.seek(0);
                    raf.readFully(hdr);
                    String sig = new String(hdr, StandardCharsets.US_ASCII);
                    if (!"GIF87a".equals(sig) && !"GIF89a".equals(sig)) return false;
                    raf.seek(length - 1);
                    if (raf.readUnsignedByte() != 0x3B) return false;
                    try {
                        raf.seek(length - 1);
                        raf.write(0x21); // Extension Introducer
                        raf.write(0xFE); // Comment Label
                        raf.write(subLen);
                        raf.write(payload, 0, subLen);
                        raf.write(0x00); // Block Terminator
                        raf.write(0x3B); // GIF Trailer
                    } catch (IOException e) {
                        raf.setLength(length);
                        raf.seek(length - 1);
                        raf.write(0x3B);
                        throw e;
                    }
                }
                return true;
            }
        },
        WEBP {
            @Override
            boolean tag(File file, String token) throws IOException {
                byte[] payload = token.getBytes(StandardCharsets.UTF_8);
                if (payload.length == 0) return false;
                int pad = payload.length & 1;
                long chunkTotal = 8L + payload.length + pad;
                try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
                    long length = raf.length();
                    if (length < 12) return false;
                    byte[] hdr = new byte[12];
                    raf.seek(0);
                    raf.readFully(hdr);
                    if (hdr[0] != 'R' || hdr[1] != 'I' || hdr[2] != 'F' || hdr[3] != 'F'
                            || hdr[8] != 'W' || hdr[9] != 'E' || hdr[10] != 'B' || hdr[11] != 'P') {
                        return false;
                    }
                    long declaredRiffSize = readLeInt(hdr, 4);
                    if (declaredRiffSize + 8L != length) return false;
                    long pos = 12L;
                    byte[] ch = new byte[8];
                    while (pos < length) {
                        if (length - pos < 8L) return false;
                        raf.seek(pos);
                        raf.readFully(ch);
                        long cSize = readLeInt(ch, 4);
                        long padded = cSize + (cSize & 1L);
                        if (padded > length - (pos + 8L)) return false;
                        pos += 8L + padded;
                    }
                    long newRiffSize = declaredRiffSize + chunkTotal;
                    if (newRiffSize >= 0xFFFFFFFFL) return false;
                    try {
                        raf.seek(length);
                        raf.write(new byte[]{'J', 'U', 'N', 'K',
                                (byte) (payload.length), (byte) (payload.length >>> 8),
                                (byte) (payload.length >>> 16), (byte) (payload.length >>> 24)});
                        raf.write(payload);
                        if (pad != 0) raf.write(0);
                        raf.seek(4);
                        raf.write(new byte[]{
                                (byte) (newRiffSize), (byte) (newRiffSize >>> 8),
                                (byte) (newRiffSize >>> 16), (byte) (newRiffSize >>> 24)});
                    } catch (IOException e) {
                        raf.setLength(length);
                        raf.seek(4);
                        raf.write(hdr, 4, 4);
                        throw e;
                    }
                }
                return true;
            }
        },
        EBML {
            @Override
            boolean tag(File file, String token) throws IOException {
                byte[] payload = token.getBytes(StandardCharsets.UTF_8);
                int len = Math.min(payload.length, 126);
                if (len <= 0) return false;
                try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
                    long length = raf.length();
                    if (length < 16) return false;
                    byte[] hdr = new byte[4];
                    raf.seek(0);
                    raf.readFully(hdr);
                    if ((hdr[0] & 0xFF) != 0x1A || (hdr[1] & 0xFF) != 0x45
                            || (hdr[2] & 0xFF) != 0xDF || (hdr[3] & 0xFF) != 0xA3) {
                        return false;
                    }
                    try {
                        raf.seek(length);
                        raf.write(0xEC); // EBML Void element ID
                        raf.write(0x80 | len); // 1-byte VINT size
                        raf.write(payload, 0, len);
                    } catch (IOException e) {
                        raf.setLength(length);
                        throw e;
                    }
                }
                return true;
            }
        };

        abstract boolean tag(File file, String token) throws IOException;

        private static long readLeInt(byte[] b, int off) {
            return (b[off] & 0xFFL)
                    | ((b[off + 1] & 0xFFL) << 8)
                    | ((b[off + 2] & 0xFFL) << 16)
                    | ((b[off + 3] & 0xFFL) << 24);
        }

        static Container detect(File file) throws IOException {
            byte[] header = new byte[12];
            try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
                int length = input.read(header);
                if (length >= 2 && (header[0] & 0xFF) == 0xFF && (header[1] & 0xFF) == 0xD8) return JPEG;
                if (length >= 6) {
                    String s6 = new String(header, 0, 6, StandardCharsets.US_ASCII);
                    if ("GIF87a".equals(s6) || "GIF89a".equals(s6)) return GIF;
                }
                if (length < 8) return null;
                if (header[4] == 'f' && header[5] == 't' && header[6] == 'y' && header[7] == 'p') return ISO_BMFF;
                if (header[0] == PNG_SIGNATURE[0] && header[1] == PNG_SIGNATURE[1]
                        && header[2] == PNG_SIGNATURE[2] && header[3] == PNG_SIGNATURE[3]
                        && header[4] == PNG_SIGNATURE[4] && header[5] == PNG_SIGNATURE[5]
                        && header[6] == PNG_SIGNATURE[6] && header[7] == PNG_SIGNATURE[7]) {
                    return PNG;
                }
                if (length >= 12
                        && header[0] == 'R' && header[1] == 'I' && header[2] == 'F' && header[3] == 'F'
                        && header[8] == 'W' && header[9] == 'E' && header[10] == 'B' && header[11] == 'P') {
                    return WEBP;
                }
                if ((header[0] & 0xFF) == 0x1A && (header[1] & 0xFF) == 0x45
                        && (header[2] & 0xFF) == 0xDF && (header[3] & 0xFF) == 0xA3) {
                    return EBML;
                }
                return null;
            }
        }
    }

    /** CIPA MP Index: the first 16-byte MP entry describes the primary JPEG. */
    private static final class MpfPrimary {
        final long sizePosition;
        final long size;
        final ByteOrder order;

        MpfPrimary(long sizePosition, long size, ByteOrder order) {
            this.sizePosition = sizePosition;
            this.size = size;
            this.order = order;
        }

        static MpfPrimary read(RandomAccessFile file, long end) throws IOException {
            long tiffStart = file.getFilePointer();
            if (end - tiffStart < 10) return null;
            byte[] data = new byte[(int) (end - tiffStart)];
            file.readFully(data);
            ByteBuffer tiff = ByteBuffer.wrap(data);
            int marker = tiff.getShort(0);
            if (marker == 0x4949) tiff.order(ByteOrder.LITTLE_ENDIAN);
            else if (marker != 0x4d4d) return null;
            if (tiff.getShort(2) != 42) return null;
            int directory = tiff.getInt(4);
            if (directory < 8 || directory > data.length - 2) return null;
            int count = tiff.getShort(directory) & 0xffff;
            if (count > (data.length - directory - 2) / 12) return null;
            for (int i = 0; i < count; i++) {
                int entry = directory + 2 + i * 12;
                if ((tiff.getShort(entry) & 0xffff) != 0xb002) continue;
                int bytes = tiff.getInt(entry + 4);
                int mpEntries = tiff.getInt(entry + 8);
                if (tiff.getShort(entry + 2) != 7 || bytes < 32 || bytes % 16 != 0
                        || mpEntries < 8 || mpEntries > data.length - bytes || tiff.getInt(mpEntries + 8) != 0) return null;
                long primarySize = tiff.getInt(mpEntries + 4) & 0xffff_ffffL;
                long firstAuxiliary = tiffStart + (tiff.getInt(mpEntries + 24) & 0xffff_ffffL);
                if (firstAuxiliary < end + 2 || firstAuxiliary > file.length() - 2) return null;
                file.seek(firstAuxiliary);
                if (file.readUnsignedShort() != 0xffd8) return null;
                if (endsPrimary(file, primarySize, end, firstAuxiliary)) {
                    return new MpfPrimary(tiffStart + mpEntries + 4, primarySize, tiff.order());
                }
                // Some Google exports count from the end of the MP header. Use the actual primary length from SOI.
                if (endsPrimary(file, end + primarySize, end, firstAuxiliary)) {
                    return new MpfPrimary(tiffStart + mpEntries + 4, end + primarySize, tiff.order());
                }
                return null;
            }
            return null;
        }

        private static boolean endsPrimary(RandomAccessFile file, long at, long headerEnd, long firstAuxiliary) throws IOException {
            if (at < headerEnd + 2 || at > firstAuxiliary) return false;
            file.seek(at - 2);
            return file.readUnsignedShort() == 0xffd9;
        }

        boolean grow(RandomAccessFile file, int bytes) throws IOException {
            if (size + bytes > 0xffff_ffffL) return false;
            file.seek(sizePosition);
            file.write(ByteBuffer.allocate(4).order(order).putInt((int) (size + bytes)).array());
            return true;
        }
    }

    public static boolean tag(File file, String token) throws IOException {
        Container container = Container.detect(file);
        return container != null && container.tag(file, token);
    }

    /**
     * Whether a JPEG has a CIPA MP Index (an Ultra HDR gain map, for example). Rewriting its EXIF would move the
     * primary image without updating the index's primary size.
     */
    static boolean hasMultiPicture(File file) throws IOException {
        if (Container.detect(file) != Container.JPEG) return false;
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            long position = 2;
            while (input.length() - position >= 4) {
                input.seek(position);
                if (input.read() != 0xFF) return false;
                int marker;
                do {
                    marker = input.read();
                } while (marker == 0xFF);
                if (marker < 0xE0 || marker > 0xEF) return false;
                int length = input.readUnsignedShort();
                if (length < 2) return false;
                long next = input.getFilePointer() + length - 2;
                if (marker == 0xE2 && length >= 6 && input.readInt() == 0x4d504600) return true; // MPF\0
                position = next;
            }
            return false;
        }
    }

    /**
     * Zero-copy streaming wrapper for ISO-BMFF media (MP4/MOV/M4V/3GP/HEIC).
     * Validates top-level box framing on the fly as bytes stream directly to MediaStore,
     * then appends a trailing 'free' box on {@link #appendTagIfValid(String)} without
     * needing a multi-GB temp file or second disk copy.
     */
    public static final class IsoBmffTaggingStream extends FilterOutputStream {
        private long pos = 0L;
        private long nextBoxStart = 0L;
        private final byte[] headerBuf = new byte[16];
        private int headerFilled = 0;
        private boolean waitingForLargeSize = false;
        private boolean isIsoBmff = false;
        private boolean validBoxes = true;

        public IsoBmffTaggingStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            byte[] one = new byte[]{(byte) b};
            write(one, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (len <= 0) return;
            out.write(b, off, len);
            if (validBoxes) {
                inspectRange(b, off, len);
            }
            pos += len;
        }

        private void inspectRange(byte[] b, int off, int len) {
            long chunkStart = pos;
            long chunkEnd = pos + len;
            while (validBoxes && nextBoxStart < chunkEnd) {
                int needed = waitingForLargeSize ? 16 : 8;
                long captureStart = nextBoxStart + headerFilled;
                if (captureStart >= chunkEnd) {
                    break;
                }
                int srcOff = off + (int) (captureStart - chunkStart);
                int avail = (int) Math.min(needed - headerFilled, chunkEnd - captureStart);
                System.arraycopy(b, srcOff, headerBuf, headerFilled, avail);
                headerFilled += avail;

                if (headerFilled < needed) {
                    break;
                }

                if (nextBoxStart == 0L && !waitingForLargeSize) {
                    isIsoBmff = headerBuf[4] == 'f' && headerBuf[5] == 't'
                            && headerBuf[6] == 'y' && headerBuf[7] == 'p';
                    if (!isIsoBmff) {
                        validBoxes = false;
                        break;
                    }
                }

                if (!waitingForLargeSize) {
                    long size32 = ((headerBuf[0] & 0xFFL) << 24)
                            | ((headerBuf[1] & 0xFFL) << 16)
                            | ((headerBuf[2] & 0xFFL) << 8)
                            | (headerBuf[3] & 0xFFL);
                    if (size32 == 0L) {
                        // Box extends to EOF; cannot safely append a trailing box.
                        validBoxes = false;
                        break;
                    } else if (size32 == 1L) {
                        waitingForLargeSize = true;
                        continue;
                    } else if (size32 < 8L) {
                        validBoxes = false;
                        break;
                    } else {
                        nextBoxStart += size32;
                        headerFilled = 0;
                    }
                } else {
                    long size64 = ((headerBuf[8] & 0xFFL) << 56)
                            | ((headerBuf[9] & 0xFFL) << 48)
                            | ((headerBuf[10] & 0xFFL) << 40)
                            | ((headerBuf[11] & 0xFFL) << 32)
                            | ((headerBuf[12] & 0xFFL) << 24)
                            | ((headerBuf[13] & 0xFFL) << 16)
                            | ((headerBuf[14] & 0xFFL) << 8)
                            | (headerBuf[15] & 0xFFL);
                    if (size64 < 16L || size64 > Long.MAX_VALUE - nextBoxStart) {
                        validBoxes = false;
                        break;
                    }
                    nextBoxStart += size64;
                    headerFilled = 0;
                    waitingForLargeSize = false;
                }
            }
        }

        /**
         * Appends the trailing 'free' box if the streamed data formed a valid ISO-BMFF container.
         * @return true if the tag was appended, false if the stream was not a valid ISO-BMFF container.
         */
        public boolean appendTagIfValid(String token) throws IOException {
            if (!isIsoBmff || !validBoxes || waitingForLargeSize || headerFilled != 0 || nextBoxStart != pos || pos <= 0L) {
                return false;
            }
            byte[] payload = token.getBytes(StandardCharsets.UTF_8);
            long size = 8L + payload.length;
            out.write(new byte[]{
                    (byte) (size >>> 24), (byte) (size >>> 16),
                    (byte) (size >>> 8), (byte) size,
                    'f', 'r', 'e', 'e'
            });
            out.write(payload);
            pos += size;
            return true;
        }
    }
}
