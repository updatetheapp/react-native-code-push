package com.microsoft.codepush.react;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.GZIPOutputStream;

/** Writes a patch step by step, also a wrong one. */
class TestPatch {
    private final ByteArrayOutputStream mBytes = new ByteArrayOutputStream();

    TestPatch(long newSize) {
        this("ENDSLEY/BSDIFF43", newSize);
    }

    TestPatch(String magic, long newSize) {
        bytes(magic.getBytes());
        number(newSize);
    }

    /** Adds zero to the old bytes, so it takes them as they are. */
    TestPatch step(long addLength, String copied, long move) {
        number(addLength).number(copied.length()).number(move);
        return bytes(new byte[(int) Math.max(0, Math.min(addLength, 1 << 20))]).bytes(copied.getBytes());
    }

    TestPatch number(long value) {
        long bits = value < 0 ? -value | Long.MIN_VALUE : value;
        for (int shift = 0; shift < 64; shift += 8) {
            mBytes.write((int) (bits >>> shift));
        }
        return this;
    }

    TestPatch bytes(byte[] bytes) {
        mBytes.write(bytes, 0, bytes.length);
        return this;
    }

    byte[] gzip() throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(result)) {
            mBytes.writeTo(out);
        }
        return result.toByteArray();
    }
}
