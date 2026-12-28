package dev.lodsync.client;

import dev.lodsync.Packet.Entry;
import dev.lodsync.core.*;
import java.util.*;

/** Client-thread staging. Hash dependencies describe a closed sibling group.
 * A delayed manifest, cache read or model mapping leaves the previous group intact. */
final class Frontier {
    record Tile(UUID hash, long[] cells) {}
    final Map<SectionKey,Entry> manifest = new HashMap<>();
    final Map<SectionKey,Tile> tiles = new HashMap<>();
    final Map<SectionKey,Overlay.Target> published = new HashMap<>();
    private final Set<SectionKey> roots = new HashSet<>();
    private final Map<SectionKey,Coverage> gates = new HashMap<>();

    void announce(Entry e) {
        manifest.put(e.key(),e);
        if (e.key().level()==4) roots.add(e.key());
    }

    void withdraw(SectionKey key) {
        manifest.remove(key);
        tiles.remove(key);
        roots.remove(key);
    }

    private void prune(SectionKey key) {
        var old=published.remove(key);
        gates.remove(key);
        if (old!=null) for (int i=0;i<8;i++) if ((old.mask() & 1<<i)!=0) prune(key.child(i));
    }

    private void stage(SectionKey key) {
        var e=manifest.get(key);
        var tile=tiles.get(key);
        if (e==null || tile==null || !e.hash().equals(tile.hash)) return;
        var gate=gates.computeIfAbsent(key,k->new Coverage());
        int before=gate.mask();
        Map<Integer,UUID> ready=new HashMap<>();
        for (int slot : e.children().keySet()) {
            var child=key.child(slot);
            var payload=tiles.get(child);
            var info=manifest.get(child);
            if (payload!=null && info!=null && info.hash().equals(payload.hash)) ready.put(slot,payload.hash);
        }

        int desired=e.children().isEmpty() ? 0 : e.visible();
        if (gate.commit(desired,e.children(),ready,0,true)) {
            for (int i=0;i<8;i++) {
                if ((desired & 1<<i)!=0) stage(key.child(i));
                else if ((before & 1<<i)!=0) prune(key.child(i));
            }
        }
        // A parent may be rendered immediately as a terminal. Existing branches
        // keep their prior children until the complete replacement is staged.
        published.put(key,new Overlay.Target(tile.cells,gate.mask()));
    }

    Map<SectionKey,Overlay.Target> commit() {
        for (var key : List.copyOf(published.keySet()))
            if (key.level()==4 && !roots.contains(key)) prune(key);
        for (var root : roots) stage(root);
        return published;
    }
}
