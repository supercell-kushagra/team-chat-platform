package com.teamchat.platform.attachment;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;

/**
 * The accepted file types, recognised by how the file starts (PRD 3.8). The name and the type the
 * browser sends are only claims: an HTML page renamed to photo.png would pass both.
 *
 * <p>This proves how a file starts, not that all of it is valid. What keeps a crafted file harmless is
 * how it is served: always with the type found here, never as a page of our site.
 */
enum FileType {

    PNG("image/png"),
    JPEG("image/jpeg"),
    GIF("image/gif"),
    WEBP("image/webp"),
    PDF("application/pdf");

    /** Enough bytes to recognise any of them. */
    static final int HEADER_LENGTH = 12;

    private static final byte[] PNG_START = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
    private static final byte[] JPEG_START = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};

    final String contentType;

    FileType(String contentType) {
        this.contentType = contentType;
    }

    static Optional<FileType> detect(byte[] header) {
        if (has(header, 0, PNG_START)) {
            return Optional.of(PNG);
        }
        if (has(header, 0, JPEG_START)) {
            return Optional.of(JPEG);
        }
        if (has(header, 0, ascii("GIF87a")) || has(header, 0, ascii("GIF89a"))) {
            return Optional.of(GIF);
        }
        // RIFF is a container also used by WAV and AVI; bytes 4-7 are the length.
        if (has(header, 0, ascii("RIFF")) && has(header, 8, ascii("WEBP"))) {
            return Optional.of(WEBP);
        }
        if (has(header, 0, ascii("%PDF-"))) {
            return Optional.of(PDF);
        }
        return Optional.empty();
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static boolean has(byte[] data, int from, byte[] expected) {
        return data.length >= from + expected.length
                && Arrays.equals(data, from, from + expected.length, expected, 0, expected.length);
    }
}
