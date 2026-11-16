package com.accusharp.hrms.util;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * Tells what kind of image a logo is from the file's own bytes. The type an
 * uploader states is never trusted: it costs nothing to send any bytes with
 * {@code image/png} written on them.
 */
public final class LogoFormat {

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
    private static final byte[] RIFF = {'R', 'I', 'F', 'F'};
    private static final byte[] WEBP = {'W', 'E', 'B', 'P'};
    /** Where a RIFF container names its content, after the 4-byte tag and the 4-byte length. */
    private static final int RIFF_FORMAT_OFFSET = 8;
    /** An SVG's root element sits near the top, even after a long doctype; the rest of the file need not be read. */
    private static final int SVG_HEAD_BYTES = 4096;

    private LogoFormat() {
    }

    /** {@code image/png}, {@code image/jpeg}, {@code image/webp} or {@code image/svg+xml} - empty for anything else. */
    public static Optional<String> contentTypeOf(byte[] image) {
        if (hasBytesAt(image, 0, PNG)) {
            return Optional.of("image/png");
        }
        if (hasBytesAt(image, 0, JPEG)) {
            return Optional.of("image/jpeg");
        }
        if (hasBytesAt(image, 0, RIFF) && hasBytesAt(image, RIFF_FORMAT_OFFSET, WEBP)) {
            return Optional.of("image/webp");
        }
        return isSvg(image) ? Optional.of("image/svg+xml") : Optional.empty();
    }

    private static boolean hasBytesAt(byte[] image, int offset, byte[] expected) {
        if (image.length < offset + expected.length) {
            return false;
        }
        for (int i = 0; i < expected.length; i++) {
            if (image[offset + i] != expected[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * XML whose first element is {@code <svg>}. Whatever comes before it - a
     * byte-order mark, the XML declaration, a doctype and its entities, comments
     * - also opens with {@code <?} or {@code <!}, so the first tag that does
     * neither is the root. A comment is stepped over whole, since its text may
     * hold a {@code <} of its own.
     */
    private static boolean isSvg(byte[] image) {
        String head = new String(image, 0, Math.min(image.length, SVG_HEAD_BYTES), StandardCharsets.UTF_8)
                .replace("\uFEFF", "").stripLeading();
        int root = 0;
        while (head.startsWith("<?", root) || head.startsWith("<!", root)) {
            int from = head.startsWith("<!--", root) ? head.indexOf("-->", root) : root + 1;
            root = from < 0 ? -1 : head.indexOf('<', from);
            if (root < 0) {
                return false;
            }
        }
        return head.startsWith("<svg", root);
    }
}
