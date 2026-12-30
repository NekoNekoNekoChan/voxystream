package dev.lodsync.core;

import io.airlift.compress.zstd.ZstdCompressor;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** Portable Java 21 backend. Airlift uses a fixed compression level. */
final class ZstdEncoder {
    private ZstdEncoder() {}

    static byte[] encode(byte[] raw, int level) {
        var codec=new ZstdCompressor();
        byte[] encoded=new byte[codec.maxCompressedLength(raw.length)+4];
        ByteBuffer.wrap(encoded).putInt(raw.length);
        int length=codec.compress(raw,0,raw.length,encoded,4,encoded.length-4);
        return Arrays.copyOf(encoded,length+4);
    }
}
