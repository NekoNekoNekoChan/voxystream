package dev.lodsync.client;

import dev.lodsync.SyncConfig;
import dev.lodsync.core.SectionCodec;
import net.fabricmc.loader.api.FabricLoader;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.regex.Pattern;

/** One disk budget across all v2 addresses and dimensions. Only decoder threads touch the disk. */
final class BlobCache {
    private static final Budget LOCAL=new Budget();
    private final Path base,root;
    private final Budget budget;
    private final long limit;

    BlobCache(String address,String dimension) {
        this(FabricLoader.getInstance().getGameDir().resolve("voxystream/cache/v2"),
                address,dimension,SyncConfig.get().clientCacheMaxBytes,LOCAL);
    }
    BlobCache(Path root,String address,String dimension,long limit,Budget budget) {
        this.root=root;
        base=root.resolve(scope(address)).resolve(scope(dimension));
        this.budget=budget;
        this.limit=limit;
    }
    private static String scope(String value) {
        return SectionCodec.hash(value.getBytes(StandardCharsets.UTF_8)).toString();
    }

    static final class Budget {
        private static final Pattern HASH=Pattern.compile("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
        private record File(Path path,long size,long time) {}
        private final LinkedHashMap<Path,Long> lru=new LinkedHashMap<>(128,.75f,true);
        private long used;
        private boolean loaded,disabled;

        // Charge at least a typical filesystem block, even for a 13-byte inline frame.
        private static long charge(long size) { return Math.max(4096,(size+4095)&~4095L); }

        private void scan(Path root) throws IOException {
            var files=new ArrayList<File>();
            if (Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS)) {
                try (var walk=Files.find(root,3,(p,a)->a.isRegularFile() && p.getNameCount()==root.getNameCount()+3)) {
                    for (var it=walk.iterator();it.hasNext();) {
                        Path p=it.next();
                        String name=p.getFileName().toString();
                        if (!name.endsWith(".zst") || !HASH.matcher(name.substring(0,name.length()-4)).matches()
                                || !HASH.matcher(p.getParent().getFileName().toString()).matches()
                                || !HASH.matcher(p.getParent().getParent().getFileName().toString()).matches()) continue;
                        try { files.add(new File(p,charge(Files.size(p)),Files.getLastModifiedTime(p).toMillis())); }
                        catch (NoSuchFileException gone) { /* concurrent external cleanup */ }
                    }
                }
            }
            files.sort(Comparator.comparingLong(File::time));
            for (var file:files) {
                lru.put(file.path,file.size);
                used+=file.size;
            }
            loaded=true;
        }

        synchronized void access(Path root,Path path,long limit,byte[] wire) {
            if (disabled || limit==0) return;
            try {
                if (!loaded) scan(root);
                Long old=lru.get(path);
                if (wire==null && old!=null) Files.setLastModifiedTime(path,FileTime.fromMillis(System.currentTimeMillis()));
                long cost=wire==null?0:charge(wire.length);
                if (cost>limit) return;
                if (wire!=null && old!=null) used-=lru.remove(path);
                while (used+cost>limit && !lru.isEmpty()) {
                    var first=lru.firstEntry();
                    Files.deleteIfExists(first.getKey());
                    used-=lru.pollFirstEntry().getValue();
                }
                if (wire==null) return;
                Files.createDirectories(path.getParent());
                Path temp=Files.createTempFile(path.getParent(),"blob",".tmp");
                try {
                    Files.write(temp,wire);
                    Files.move(temp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                    used+=cost;
                    lru.put(path,cost);
                } finally { Files.deleteIfExists(temp); }
            } catch (IOException | RuntimeException problem) {
                disabled=true;
                System.getLogger("voxystream").log(System.Logger.Level.WARNING,"Disk cache unavailable, disabling writes",problem);
            }
        }
    }

    SectionCodec.Data load(UUID hash,byte[] wire) throws IOException {
        var data=wire==null?null:SectionCodec.decode(hash,wire);
        if (limit==0 || Files.isSymbolicLink(root) || Files.isSymbolicLink(base.getParent()) ||
                Files.isSymbolicLink(base)) return data;
        var path=base.resolve(hash+".zst");
        if (wire==null && Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) {
            try (var input=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
                data=SectionCodec.decode(hash,input.readNBytes(SectionCodec.MAX_WIRE+1));
            }
        }
        budget.access(root,path,limit,wire);
        return data;
    }
}
