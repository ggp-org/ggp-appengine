package org.ggp.cloud.compression;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Wire-compatible zlib (Deflater level 1) + standard Base64 compressor matching
 * legacy {@code ggp.database.statistics.StringCompressor} stored in Datastore.
 */
public final class StringCompressor {
    private static final int COMPRESSION_LEVEL = 1;
    private static final int BUFFER_SIZE = 4096;
    private static final int DEFAULT_MAX_DECOMPRESSED_BYTES = 50 * 1024 * 1024; // 50 MiB zip-bomb guard

    private StringCompressor() {}

    public static String compress(String input) {
        if (input == null) {
            throw new IllegalArgumentException("input must not be null");
        }
        byte[] inputBytes = input.getBytes(StandardCharsets.UTF_8);
        Deflater deflater = new Deflater(COMPRESSION_LEVEL);
        try {
            deflater.setInput(inputBytes);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(32, inputBytes.length / 2));
            byte[] buffer = new byte[BUFFER_SIZE];
            while (!deflater.finished()) {
                int count = deflater.deflate(buffer);
                if (count > 0) {
                    out.write(buffer, 0, count);
                }
            }
            return Base64.getEncoder().encodeToString(out.toByteArray());
        } finally {
            deflater.end();
        }
    }

    public static String decompress(String base64Zlib) {
        return decompress(base64Zlib, DEFAULT_MAX_DECOMPRESSED_BYTES);
    }

    public static String decompress(String base64Zlib, int maxBytes) {
        if (base64Zlib == null) {
            throw new IllegalArgumentException("compressed input must not be null");
        }
        byte[] compressed = Base64.getDecoder().decode(base64Zlib);
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, Math.max(64, compressed.length * 2)));
            byte[] buffer = new byte[BUFFER_SIZE];
            int total = 0;
            while (!inflater.finished()) {
                int count = inflater.inflate(buffer);
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        throw new IllegalArgumentException("Truncated or invalid zlib stream");
                    }
                    continue;
                }
                total += count;
                if (total > maxBytes) {
                    throw new IllegalArgumentException("Decompressed payload exceeds maxBytes=" + maxBytes);
                }
                out.write(buffer, 0, count);
            }
            return out.toString(StandardCharsets.UTF_8);
        } catch (DataFormatException e) {
            throw new IllegalArgumentException("Invalid zlib-compressed payload", e);
        } finally {
            inflater.end();
        }
    }
}
