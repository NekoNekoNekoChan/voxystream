package dev.lodsync.core;

import dev.lodsync.SyncConfig;
import io.airlift.compress.zstd.ZstdDecompressor;
import java.io.*;
import java.nio.ByteBuffer;
import java.security.*;
import java.util.*;
import java.util.function.LongFunction;

/** Canonical identity is independent of Mapper IDs and compression. Empty string means air. */
public final class SectionCodec {
    public static final int SIZE = 32768, MAX_RAW = 512 * 1024, MAX_WIRE = 112 * 1024;
    public record Blob(UUID hash, byte[] wire, int visible, int empty) {}
    public record Data(String[] palette, int[] indices, byte[] light, BitSet known, int visible, int empty) {}

    private SectionCodec() {}

    public static UUID hash(byte[] data) {
        try {
            var b = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(data));
            return new UUID(b.getLong(), b.getLong());
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    /** Resolve optional native symbols on the writer before the first cold subscription. */
    public static void warmup() {
        try {
            var raw=new byte[SIZE];
            decompress(ZstdEncoder.encode(raw,SyncConfig.get().zstdLevel));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static final int VERSION=3, FULL=1, FIXED_LIGHT=2, INLINE=-3;
    private static int octant(int i) { return 1 << ((i>>4&1) | (i>>8&2) | (i>>12&4)); }

    public static Blob encode(long[] voxels, BitSet known, LongFunction<String> names) throws IOException {
        return encode(voxels,known,names,SyncConfig.get().zstdLevel);
    }

    public static Blob encode(long[] voxels, BitSet known, LongFunction<String> names,int level) throws IOException {
        if (voxels.length!=SIZE || known.length()>SIZE) throw new IOException("invalid extent");
        boolean full=known.nextClearBit(0)>=SIZE;
        boolean uniform=full;
        if (full) for (long v:voxels) if (v!=voxels[0]) { uniform=false; break; }
        if (uniform) {
            long id=voxels[0]&0x00ffffffffffffffL;
            int mask=VoxelId.block(id)==0?0:255;
            var buf=new ByteArrayOutputStream();
            var out=new DataOutputStream(buf);
            header(out,FULL|FIXED_LIGHT,mask,255^mask);
            out.writeShort(1);
            symbol(out,mask==0?"":names.apply(id));
            out.writeByte((int)(voxels[0]>>>56));
            return finish(buf.toByteArray(),mask,255^mask,level);
        }

        // Resolve each numeric material once. Consecutive runs avoid boxing on every cell.
        var symbols=new HashMap<Long,String>();
        var palette=new TreeMap<String,Integer>();
        int visible=0, complete=255;
        boolean fixed=true;
        int first=known.get(0)?(int)(voxels[0]>>>56):0;
        long previous=-1;
        for (int i=0;i<SIZE;i++) {
            boolean present=full || known.get(i);
            if (!present) complete&=~octant(i);
            long v=present?voxels[i]:0;
            if ((int)(v>>>56)!=first) fixed=false;
            long id=material(v);
            if (id!=0) visible|=octant(i);
            if (id!=previous && !symbols.containsKey(id)) {
                String name=id==0?"":names.apply(id);
                symbols.put(id,name);
                palette.put(name,0);
            }
            previous=id;
        }
        int empty=complete & ~visible;
        var buf=new ByteArrayOutputStream(70000);
        var out=new DataOutputStream(buf);
        header(out,(full?FULL:0)|(fixed?FIXED_LIGHT:0),visible,empty);
        if (!full) out.write(Arrays.copyOf(known.toByteArray(),SIZE/8));
        out.writeShort(palette.size());
        int n=0;
        for (var e:palette.entrySet()) {
            e.setValue(n++);
            symbol(out,e.getKey());
            if (buf.size()>MAX_RAW) throw new IOException("palette too large");
        }
        if (n>1) {
            var lookup=new HashMap<Long,Integer>();
            symbols.forEach((id,name)->lookup.put(id,palette.get(name)));
            byte[] indices=new byte[n<=256?SIZE:2*SIZE];
            int index=0;
            previous=-1;
            for (int i=0;i<SIZE;i++) {
                long id=full || known.get(i)?material(voxels[i]):0;
                if (id!=previous) index=lookup.get(id);
                previous=id;
                indices[i]=(byte)index;
                if (n>256) indices[SIZE+i]=(byte)(index>>>8);
            }
            out.write(indices);
        }
        if (fixed) out.writeByte(first);
        else {
            byte[] planes=new byte[SIZE];
            for (int i=0;i<SIZE;i+=2) {
                int a=full || known.get(i)?(int)(voxels[i]>>>56):0;
                int b=full || known.get(i+1)?(int)(voxels[i+1]>>>56):0;
                planes[i/2]=(byte)((a&15)|(b<<4));
                planes[SIZE/2+i/2]=(byte)((a>>>4)|(b&240));
            }
            out.write(planes);
        }
        return finish(buf.toByteArray(),visible,empty,level);
    }

    private static long material(long v) { return VoxelId.block(v)==0?0:v&0x00ffffffffffffffL; }
    private static void header(DataOutputStream out,int flags,int visible,int empty) throws IOException {
        out.writeByte(VERSION);
        out.writeByte(flags);
        out.writeByte(visible);
        out.writeByte(empty);
    }
    private static void symbol(DataOutputStream out,String name) throws IOException {
        if (name.length()>2048) throw new IOException("symbol too long");
        out.writeUTF(name);
    }
    private static Blob finish(byte[] raw,int visible,int empty,int level) throws IOException {
        if (raw.length>MAX_RAW) throw new IOException("section too large");
        byte[] wire=raw.length<=96?ByteBuffer.allocate(raw.length+4).putInt(INLINE).put(raw).array()
                :ZstdEncoder.encode(raw,level);
        if (wire.length>MAX_WIRE) throw new IOException("oversized frame");
        return new Blob(hash(raw),wire,visible,empty);
    }

    private static byte[] decompress(byte[] wire) throws IOException {
        if (wire.length < 10 || wire.length > MAX_WIRE) throw new IOException("invalid frame");
        int size = ByteBuffer.wrap(wire).getInt();
        if (size==INLINE && wire.length<=100) return Arrays.copyOfRange(wire,4,wire.length);
        if (size <= 0 || size > MAX_RAW) throw new IOException("raw size");
        byte[] raw = new byte[size];
        try {
            if (new ZstdDecompressor().decompress(wire,4,wire.length-4,raw,0,size) != size)
                throw new IOException("short frame");
        } catch (RuntimeException e) {
            throw new IOException("invalid Zstd", e);
        }
        return raw;
    }

    // Disk and network use identical frames. Hash the canonical bytes, never the Zstd output.
    public static byte[] compact(Blob source) { return source.wire; }

    public static Blob expand(UUID expected,byte[] wire) throws IOException {
        byte[] raw=verified(expected,wire);
        return new Blob(expected,wire,raw[2]&255,raw[3]&255);
    }

    private static byte[] verified(UUID expected,byte[] wire) throws IOException {
        byte[] raw=decompress(wire);
        if (raw.length<9 || raw[0]!=VERSION || (raw[1]&~3)!=0 || !hash(raw).equals(expected))
            throw new IOException("invalid schema or content hash");
        return raw;
    }

    public static Data decode(UUID expected,byte[] wire) throws IOException {
        var raw=verified(expected,wire);
        var in=new DataInputStream(new ByteArrayInputStream(raw,4,raw.length-4));
        int flags=raw[1],visible=raw[2]&255,empty=raw[3]&255;
        boolean full=(flags&FULL)!=0, fixed=(flags&FIXED_LIGHT)!=0;
        var known=new BitSet(SIZE);
        if (full) known.set(0,SIZE);
        else known=BitSet.valueOf(in.readNBytes(SIZE/8));
        int n=in.readUnsignedShort();
        if (n==0 || n>SIZE) throw new IOException("palette size");
        String[] palette=new String[n];
        for (int i=0;i<n;i++) {
            String s=in.readUTF();
            if (s.length()>2048 || i>0 && palette[i-1].compareTo(s)>=0) throw new IOException("bad palette");
            palette[i]=s;
        }
        int size=n==1?0:n<=256?SIZE:2*SIZE;
        if (in.available()!=size+(fixed?1:SIZE)) throw new IOException("section length");
        int start=raw.length-in.available(), lights=start+size;
        int[] indices=new int[SIZE];
        byte[] light=new byte[SIZE];
        if (fixed) Arrays.fill(light,raw[lights]);
        else for (int i=0;i<SIZE;i+=2) {
            int sky=raw[lights+i/2]&255, block=raw[lights+SIZE/2+i/2]&255;
            light[i]=(byte)((sky&15)|(block<<4));
            light[i+1]=(byte)((sky>>>4)|(block&240));
        }
        int found=0,complete=255;
        boolean air=palette[0].isEmpty();
        for (int i=0;i<SIZE;i++) {
            int id=n==1?0:raw[start+i]&255;
            if (n>256) id|=(raw[start+SIZE+i]&255)<<8;
            if (id>=n) throw new IOException("invalid palette index");
            indices[i]=id;
            boolean solid=id!=0 || !air;
            if (!full && !known.get(i)) {
                if (solid || light[i]!=0) throw new IOException("unknown voxel");
                complete&=~octant(i);
            }
            if (solid) found|=octant(i);
        }
        if (found!=visible || (complete & ~found)!=empty) throw new IOException("coverage mismatch");
        return new Data(palette,indices,light,known,visible,empty);
    }
}
