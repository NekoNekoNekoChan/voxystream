package dev.lodsync.server;

import net.minecraft.SharedConstants;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.*;
import net.minecraft.world.level.*;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/** No vanilla RegionFile, chunk registration, tickets or POI side effects. */
final class Anvil implements AutoCloseable {
    static final int MAX_COMPRESSED=8<<20, MAX_NBT=32<<20;
    private final FileChannel file;
    private final Path dir;
    private final int rx,rz;
    private final int[] offsets=new int[1024];
    private final BitSet invalid=new BitSet(1024);

    Anvil(Path dir,int rx,int rz) throws IOException {
        this.dir=dir;
        this.rx=rx;
        this.rz=rz;
        file=FileChannel.open(dir.resolve("r."+rx+"."+rz+".mca"),StandardOpenOption.READ);
        try {
            read(file,ByteBuffer.allocate(8192),0).asIntBuffer().get(offsets);
            // An open vanilla region can end immediately after its last payload.
            // Only padding may be absent. The prefix and body still require exact reads.
            long sectors=Math.ceilDiv(file.size(),4096);
            var owners=new HashMap<Integer,Integer>();
            for (int i=0;i<1024;i++) {
                int ptr=offsets[i], start=ptr>>>8, count=ptr&255;
                if (ptr==0) continue;
                if (start<2 || count==0 || start+count>sectors) { invalid.set(i); continue; }
                for (int j=start;j<start+count;j++) {
                    Integer prev=owners.put(j,i);
                    if (prev!=null) { invalid.set(prev); invalid.set(i); }
                }
            }
        } catch (IOException | RuntimeException e) { file.close(); throw e; }
    }

    private static ByteBuffer read(FileChannel file,ByteBuffer dst,long offset) throws IOException {
        while (dst.hasRemaining()) if (file.read(dst,offset+dst.position())<=0) throw new EOFException("truncated region");
        return dst.flip();
    }
    boolean present(int slot) { return offsets[slot]!=0; }
    CompoundTag read(int x,int z) throws IOException {
        if (Math.floorDiv(x,32)!=rx || Math.floorDiv(z,32)!=rz) throw new IOException("wrong region");
        int slot=Math.floorMod(x,32)+32*Math.floorMod(z,32);
        if (!present(slot)) return null;
        if (invalid.get(slot)) throw new IOException("invalid or overlapping sectors");
        int ptr=offsets[slot];
        long offset=(long)(ptr>>>8)*4096;
        var prefix=read(file,ByteBuffer.allocate(5),offset);
        int length=prefix.getInt(), type=prefix.get()&255, id=type&127;
        if (length<1 || length>1+MAX_COMPRESSED || length>(ptr&255)*4096-4 || id<1 || id>4)
            throw new IOException("invalid length or compression "+length+"/"+type);
        byte[] bytes;
        if ((type&128)!=0) {
            if (length!=1) throw new IOException("invalid external pointer");
            try (var ext=FileChannel.open(dir.resolve("c."+x+"."+z+".mcc"),StandardOpenOption.READ)) {
                long size=ext.size();
                if (size<1 || size>MAX_COMPRESSED) throw new IOException("invalid external size");
                bytes=read(ext,ByteBuffer.allocate((int)size),0).array();
            }
        } else bytes=read(file,ByteBuffer.allocate(length-1),offset+5).array();
        var version=RegionFileVersion.fromId(id);
        if (version==null) throw new IOException("unsupported compression");
        try (var stream=version.wrap(new ByteArrayInputStream(bytes)); var input=new DataInputStream(stream)) {
            var nbt=NbtIo.read(input,NbtAccounter.create(MAX_NBT));
            if (input.read()!=-1) throw new IOException("trailing NBT");
            if (nbt.getIntOr("xPos",Integer.MIN_VALUE)!=x || nbt.getIntOr("zPos",Integer.MIN_VALUE)!=z)
                throw new IOException("chunk coordinate mismatch");
            return nbt;
        } catch (RuntimeException malformed) { throw new IOException("invalid chunk",malformed); }
    }
    public void close() throws IOException { file.close(); }

    enum Status { FULL, NOT_FULL, OLD_VERSION, FUTURE_VERSION }
    static Status status(CompoundTag tag) {
        String s=tag.getStringOr("Status","");
        if (!s.equals("minecraft:full") && !s.equals("full")) return Status.NOT_FULL;
        int version=tag.getIntOr("DataVersion",-1);
        int current=SharedConstants.getCurrentVersion().dataVersion().version();
        return version<current?Status.OLD_VERSION:version>current?Status.FUTURE_VERSION:Status.FULL;
    }

    record Context(LevelHeightAccessor height,PalettedContainerFactory factory,boolean hasSky) {
        List<Pyramid.Snapshot> parse(CompoundTag tag) throws IOException {
            if (status(tag)!=Status.FULL) return List.of();
            var raw=tag.getListOrEmpty("sections");
            if (raw.isEmpty() || raw.size()>height.getSectionsCount()+2) throw new IOException("missing/oversized sections");
            Set<Integer> seen=new HashSet<>();
            for (int i=0;i<raw.size();i++) {
                var section=raw.getCompound(i).orElseThrow(()->new IOException("bad section"));
                int y=section.getIntOr("Y",Integer.MIN_VALUE);
                if (!seen.add(y) || y<height.getMinSectionY()-1 || y>height.getMaxSectionY()+1)
                    throw new IOException("invalid section Y "+y);
                for (String key:List.of("SkyLight","BlockLight"))
                    if (section.contains(key) && section.getByteArray(key).map(a->a.length).orElse(0)!=2048)
                        throw new IOException("bad "+key);
            }
            var data=SerializableChunkData.parse(height,factory,tag);
            if (data==null) throw new IOException("unparseable chunk");
            int min=height.getMinSectionY(), n=height.getSectionsCount();
            var blocks=new LevelChunkSection[n];
            var sky=new DataLayer[n];
            var light=new DataLayer[n];
            for (var section:data.sectionData()) {
                int i=section.y()-min;
                if (i<0 || i>=n) continue;
                blocks[i]=section.chunkSection();
                sky[i]=section.skyLight();
                light[i]=section.blockLight();
            }
            for (int i=0;i<n;i++) if (blocks[i]==null) blocks[i]=new LevelChunkSection(factory);
            return snapshots(data.chunkPos(),min,blocks,hasSky,(layer,j)->layer==LightLayer.SKY?sky[j]:light[j],false);
        }
    }

    interface Lights { DataLayer get(LightLayer layer,int j); }
    static List<Pyramid.Snapshot> snapshots(ChunkPos pos,int min,LevelChunkSection[] sections,
                                            boolean hasSky,Lights lights,boolean copy) {
        int top=sections.length-1;
        while (top>=0 && sections[top].hasOnlyAir()) top--;
        var out=new ArrayList<Pyramid.Snapshot>();
        for (int j=0;j<sections.length && j<=top+1;j++) {
            int y=min+j;
            if (y< -256 || y>255) continue;
            var sky=hasSky?lights.get(LightLayer.SKY,j):null;
            if (sky==null && j>top && hasSky) sky=new DataLayer(15);
            out.add(new Pyramid.Snapshot(SectionPos.of(pos,y),copy?sections[j].copy():sections[j],
                    lights.get(LightLayer.BLOCK,j),sky));
        }
        return out;
    }
}
