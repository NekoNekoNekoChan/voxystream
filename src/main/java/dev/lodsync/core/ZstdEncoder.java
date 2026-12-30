package dev.lodsync.core;

import io.airlift.compress.zstd.ZstdCompressor;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.util.Arrays;
import static java.lang.foreign.ValueLayout.*;

/** Optional platform encoder. Both backends emit ordinary Zstd for the pure Java decoder. */
final class ZstdEncoder {
    private ZstdEncoder() {}
    private static final MethodHandle COMPRESS=resolve();

    private static MethodHandle resolve() {
        if (System.getProperty("os.name","").startsWith("Linux") && ADDRESS.byteSize()==8) {
            try {
                var lib=SymbolLookup.libraryLookup("libzstd.so.1",Arena.global());
                return Linker.nativeLinker().downcallHandle(lib.findOrThrow("ZSTD_compress"),
                        FunctionDescriptor.of(JAVA_LONG,ADDRESS,JAVA_LONG,ADDRESS,JAVA_LONG,JAVA_INT));
            } catch (RuntimeException | LinkageError unavailable) {
                // No library or native access denied. Keep the portable server usable.
            }
        }
        System.getLogger("voxystream").log(System.Logger.Level.INFO,"Using portable Zstd (fixed Airlift level)");
        return null;
    }

    static byte[] encode(byte[] raw,int level) {
        if (COMPRESS!=null && level>0) {
            // A regular downcall allows safepoints even at higher compression levels.
            try (var arena=Arena.ofConfined()) {
                long bound=raw.length+(raw.length>>8)+128L;
                var src=arena.allocateFrom(JAVA_BYTE,raw);
                var dst=arena.allocate(bound);
                long length=(long)COMPRESS.invokeExact(dst,bound,src,(long)raw.length,level);
                if (length>0 && length<=bound) {
                    byte[] wire=new byte[(int)length+4];
                    ByteBuffer.wrap(wire).putInt(raw.length);
                    MemorySegment.copy(dst,JAVA_BYTE,0,wire,4,(int)length);
                    return wire;
                }
            } catch (Throwable failure) {
                if (failure instanceof Error error) throw error;
                throw new IllegalStateException("Zstd encoder",failure);
            }
        }
        var codec=new ZstdCompressor();
        byte[] encoded=new byte[codec.maxCompressedLength(raw.length)+4];
        ByteBuffer.wrap(encoded).putInt(raw.length);
        int length=codec.compress(raw,0,raw.length,encoded,4,encoded.length-4);
        return Arrays.copyOf(encoded,length+4);
    }
}
