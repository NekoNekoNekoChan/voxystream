package dev.lodsync.server;

import dev.lodsync.SyncConfig;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/** Shared by all operators for one server lifetime. A run captures its own immutable scope. */
final class Selection {
    enum Shape { square, circle }
    String dimension;
    int x,z,blocks=4096;
    Shape shape=Shape.square;
    Selection(SyncConfig c) {
        dimension=c.prewarmDimension;
        x=c.prewarmCenterX;
        z=c.prewarmCenterZ;
    }
    static int parseRadius(String text) {
        if (text.matches("[0-9]{1,6}[cr]?")) {
            int scale=text.endsWith("r")?512:text.endsWith("c")?16:1;
            int n=Integer.parseInt(scale==1?text:text.substring(0,text.length()-1))*scale;
            if (n>=16 && n<=131072) return n;
        }
        throw new IllegalArgumentException("Radius must be 16..131072 blocks, 1..8192c or 1..256r");
    }
    Prewarm.Scope scope() { return new Prewarm.Scope(x,z,blocks,true,shape); }
    String describe() { return "dimension="+dimension+" "+scope().describe(); }

    private record Preview(Path dir,Prewarm.Scope scope,CompletableFuture<Integer> result) {}
    private Preview preview;
    private volatile long completed;
    void cancelPreview() { if (preview!=null) preview.result.cancel(false); }
    CompletableFuture<Integer> preview(Path dir) {
        var area=scope();
        if (preview!=null && dir.equals(preview.dir) && area.equals(preview.scope) &&
                (!preview.result.isDone() || System.nanoTime()-completed<TimeUnit.SECONDS.toNanos(5)))
            return preview.result;
        cancelPreview();
        var task=new CompletableFuture<Integer>();
        preview=new Preview(dir,area,task);
        Thread.ofVirtual().name("LOD region count").start(()->{
            try {
                int n=visit(dir,area,task::isCancelled,null);
                if (!task.isCancelled()) completed=System.nanoTime();
                task.complete(n);
            } catch (Exception e) { task.completeExceptionally(e); }
        });
        return task;
    }

    private static final Pattern NAME=Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");
    // One predicate for previews and real scans. No RegionFile or generation tickets.
    static List<Prewarm.Region> regions(Path dir,Prewarm.Scope scope,int limit,BooleanSupplier cancelled) throws IOException {
        Comparator<Prewarm.Region> sort=scope.center()?Comparator.comparingLong(Prewarm.Region::distance):
                Comparator.comparingLong(Prewarm.Region::time).reversed();
        sort=sort.thenComparingInt(Prewarm.Region::x).thenComparingInt(Prewarm.Region::z);
        var best=new PriorityQueue<>(sort.reversed());
        visit(dir,scope,cancelled,r->{
            best.add(r);
            if (best.size()>limit) best.remove();
        });
        return cancelled.getAsBoolean()?List.of():best.stream().sorted(sort).toList();
    }
    private static int visit(Path dir,Prewarm.Scope scope,BooleanSupplier cancelled,
                             java.util.function.Consumer<Prewarm.Region> accept) throws IOException {
        int count=0;
        if (Files.notExists(dir)) return 0;
        try (var files=Files.newDirectoryStream(dir,"r.*.*.mca")) {
            for (var path:files) {
                if (cancelled.getAsBoolean()) break;
                var m=NAME.matcher(path.getFileName().toString());
                if (!m.matches()) continue;
                try {
                    int x=Integer.parseInt(m.group(1)),z=Integer.parseInt(m.group(2));
                    if (Math.abs((long)x)>58594 || Math.abs((long)z)>58594 || !scope.intersects(x,z)) continue;
                    if (!path.getFileName().toString().equals("r."+x+"."+z+".mca")) continue;
                    var a=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                    if (!a.isRegularFile()) continue;
                    count++;
                    if (accept==null) continue;
                    long dx=x*512L+256-scope.x(),dz=z*512L+256-scope.z();
                    accept.accept(new Prewarm.Region(x,z,a.lastModifiedTime().toMillis(),a.size(),dx*dx+dz*dz));
                } catch (NoSuchFileException | NumberFormatException ignored) { /* vanished or invalid coordinates */ }
                catch (IOException e) { SyncMod.LOG.warn("LOD cannot inspect {}",path,e); }
            }
        }
        return count;
    }
}
