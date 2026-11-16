package com.accusharp.hrms.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** A logo's type is read from the file itself, never from what the uploader says it is. */
class LogoFormatTest {

    @Test
    @DisplayName("PNG, JPEG and WebP pictures are recognised by their first bytes")
    void picturesAreRecognised() {
        assertThat(LogoFormat.contentTypeOf(bytes(0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0)))
                .contains("image/png");
        assertThat(LogoFormat.contentTypeOf(bytes(0xFF, 0xD8, 0xFF, 0xE0, 0, 0x10, 'J', 'F', 'I', 'F')))
                .contains("image/jpeg");
        assertThat(LogoFormat.contentTypeOf(bytes('R', 'I', 'F', 'F', 0x24, 0, 0, 0, 'W', 'E', 'B', 'P', 'V', 'P')))
                .contains("image/webp");
    }

    @Test
    @DisplayName("an SVG is recognised with or without an XML declaration and comments in front of it")
    void svgIsRecognised() {
        assertThat(LogoFormat.contentTypeOf(text("<svg xmlns=\"http://www.w3.org/2000/svg\"/>")))
                .contains("image/svg+xml");
        assertThat(LogoFormat.contentTypeOf(text(
                "\uFEFF<?xml version=\"1.0\"?>\n<!-- brand mark, <1 KB -->\n<svg viewBox=\"0 0 1 1\"></svg>")))
                .contains("image/svg+xml");
    }

    @Test
    @DisplayName("anything else is not a logo - a PDF, a web page, a RIFF file that is not WebP, or nothing at all")
    void anythingElseIsNotALogo() {
        assertThat(LogoFormat.contentTypeOf(text("%PDF-1.7"))).isEmpty();
        assertThat(LogoFormat.contentTypeOf(text("<html><body>svg</body></html>"))).isEmpty();
        assertThat(LogoFormat.contentTypeOf(bytes('R', 'I', 'F', 'F', 0x24, 0, 0, 0, 'W', 'A', 'V', 'E'))).isEmpty();
        assertThat(LogoFormat.contentTypeOf(new byte[0])).isEmpty();
    }

    private static byte[] bytes(int... values) {
        byte[] bytes = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            bytes[i] = (byte) values[i];
        }
        return bytes;
    }

    private static byte[] text(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
