package dev.lodsync.client;

import dev.lodsync.Packet.Entry;
import dev.lodsync.core.*;
import java.nio.file.*;
import java.util.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class M8CacheTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    private static SectionCodec.Blob blob(int light) throws Exception {
        long[] data=new long[32768];
        Arrays.fill(data,(long)light<<56);
        var known=new BitSet();
        known.set(0,32768);
        return SectionCodec.encode(data,known,v->"");
    }

    @Test public void globalLruReopenQuotaAndUnrelatedFiles() throws Exception {
        var dir=temp.getRoot().toPath();
        var budget=new BlobCache.Budget();
        var a=new BlobCache(dir,"a","nether",8192,budget);
        var b=new BlobCache(dir,"b","world",8192,budget);
        var x=blob(1);var y=blob(2);var z=blob(3);
        a.load(x.hash(),x.wire());
        b.load(y.hash(),y.wire());
        assertNotNull(a.load(x.hash(),null));
        b.load(z.hash(),z.wire());
        assertNull(b.load(y.hash(),null));
        assertNotNull(a.load(x.hash(),null));
        var keep=Files.writeString(dir.resolve("notes.zst"),"keep");
        var reopen=new BlobCache(dir,"b","world",4096,new BlobCache.Budget());
        assertNotNull(reopen.load(z.hash(),null));
        try (var walk=Files.walk(dir)) { assertEquals(2,walk.filter(Files::isRegularFile).count()); }
        assertEquals("keep",Files.readString(keep));
    }
    @Test public void unwritableAndDisabledStillDecode() throws Exception {
        var x=blob(3);
        var path=temp.newFile().toPath();
        for (long limit:new long[]{0,8192}) {
            var cache=new BlobCache(path,"server","world",limit,new BlobCache.Budget());
            assertNotNull(cache.load(x.hash(),x.wire()));
            assertNull(cache.load(x.hash(),null));
            assertThrows(java.io.IOException.class,()->cache.load(UUID.randomUUID(),x.wire()));
        }
    }
    private static Entry entry(int i) {
        return new Entry(new SectionKey(4,i,0,0),new UUID(0,i),1,0,Map.of(),null);
    }
    @Test public void staleSameHashCompletionAndWithdrawStorm() {
        var d=new Downloads();
        for (int i=0;i<10000;i++) {
            var a=entry(i);
            d.announce(a);
            assertSame(a,d.next());
            d.remove(a.key());
            var fresh=entry(i);
            d.announce(fresh);
            assertFalse(d.current(a));
            d.miss(a);
            assertTrue(d.request(0,0).isEmpty());
            d.remove(a.key());
        }
        assertEquals(0,d.size());
        assertNull(d.next());
    }
    @Test public void boundedOutstandingTimeoutAndBodyPriority() {
        var d=new Downloads();
        for (int i=0;i<1000;i++) d.announce(entry(i));
        for (int i=0;i<900;i++) d.miss(d.next());
        for (int i=0;i<20;i++) d.request(0,0);
        assertEquals(256,d.awaiting());
        assertEquals(64,d.request(60_000_000_000L,0).size());
        assertEquals(256,d.awaiting());
        var body=entry(0).body(new byte[15]);
        assertTrue(d.accept(body));
        assertFalse(d.accept(body));
        assertSame(body,d.next());
        for (int i=0;i<1000;i++) d.remove(entry(i).key());
        assertEquals(0,d.size());
        assertEquals(0,d.awaiting());
        assertNull(d.next());
    }
}
