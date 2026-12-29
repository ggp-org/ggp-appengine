package org.ggp.cloud.compression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import external.Base64Coder.Base64Coder;
import java.nio.charset.StandardCharsets;
import java.util.zip.Deflater;
import org.junit.jupiter.api.Test;

class StringCompressorTest {
    @Test
    void roundTripsUtf8Json() {
        String sample = "{\"game\":\"ticTacToe\",\"players\":[\"Alpha\",\"Bête\"],\"moves\":[1,2,3]}".repeat(20);
        String compressed = StringCompressor.compress(sample);
        assertEquals(sample, StringCompressor.decompress(compressed));
    }

    @Test
    void decompressesLegacyBase64CoderDeflaterLevel1Payload() {
        String legacyPayload = "{\"legacy\":true,\"score\":100,\"note\":\"hello world\"}";
        byte[] raw = legacyPayload.getBytes(StandardCharsets.UTF_8);
        byte[] buf = new byte[raw.length + 64];
        Deflater deflater = new Deflater(1);
        deflater.setInput(raw);
        deflater.finish();
        int len = deflater.deflate(buf);
        deflater.end();
        String legacyEncoded = new String(Base64Coder.encode(buf, 0, len));

        assertEquals(legacyPayload, StringCompressor.decompress(legacyEncoded));
        // Modern compress also produces identical format readable by legacy Base64Coder
        String modernEncoded = StringCompressor.compress(legacyPayload);
        assertEquals(legacyEncoded, modernEncoded);
    }

    @Test
    void handlesSmallIncompressibleStringsAndEnforcesMaxBytes() {
        String tiny = "a";
        assertEquals(tiny, StringCompressor.decompress(StringCompressor.compress(tiny)));

        String large = "A".repeat(10_000);
        String compressed = StringCompressor.compress(large);
        assertThrows(IllegalArgumentException.class, () -> StringCompressor.decompress(compressed, 512));
    }
}
