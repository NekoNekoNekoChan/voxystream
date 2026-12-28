package dev.lodsync.client;

import dev.lodsync.Packet;
import dev.lodsync.Packet.Entry;
import dev.lodsync.core.SectionKey;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Client tick owns transitions. Workers only check the exact task identity, even on A -> B -> A. */
final class Downloads {
    private final Map<SectionKey,Entry> pending=new ConcurrentHashMap<>();
    private final LinkedHashMap<SectionKey,Entry> lookups=new LinkedHashMap<>(),bodies=new LinkedHashMap<>();
    private final LinkedHashMap<SectionKey,Entry> requests=new LinkedHashMap<>();
    private final LinkedHashMap<SectionKey,Long> awaiting=new LinkedHashMap<>();
    private static final int WINDOW=256;

    int size() { return pending.size(); }
    int awaiting() { return awaiting.size(); }
    boolean current(Entry entry) { return pending.get(entry.key())==entry; }
    void remove(SectionKey key) {
        pending.remove(key);
        requests.remove(key);
        awaiting.remove(key);
        lookups.remove(key);
        bodies.remove(key);
    }
    void announce(Entry entry) {
        var prev=pending.get(entry.key());
        if (prev!=null && entry.hash().equals(prev.hash())) return;
        remove(entry.key());
        pending.put(entry.key(),entry);
        lookups.put(entry.key(),entry);
    }
    boolean accept(Entry e) {
        var key=e.key();
        var expected=pending.get(key);
        if (expected==null || !expected.hash().equals(e.hash()) || awaiting.remove(key)==null) return false;
        pending.put(key,e);
        bodies.put(key,e);
        return true;
    }
    Entry next() {
        var head=bodies.isEmpty()?lookups.pollFirstEntry():bodies.pollFirstEntry();
        return head==null?null:head.getValue();
    }
    void miss(Entry e) { if (current(e)) requests.put(e.key(),e.reference()); }

    List<Entry> request(long now,int decoding) {
        // Retry expired requests in place. Never release an extra slot for a delayed reply.
        var batch=new ArrayList<Entry>();
        while (!awaiting.isEmpty() && batch.size()<Packet.BATCH) {
            var first=awaiting.firstEntry();
            if (now-first.getValue()<60_000_000_000L) break;
            awaiting.putLast(first.getKey(),now);
            batch.add(pending.get(first.getKey()).reference());
        }
        while (batch.size()<Packet.BATCH && !requests.isEmpty() && awaiting.size()+bodies.size()+decoding<WINDOW) {
            var e=requests.pollFirstEntry().getValue();
            awaiting.put(e.key(),now);
            batch.add(e);
        }
        return batch;
    }
}
