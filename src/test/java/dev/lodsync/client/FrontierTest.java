package dev.lodsync.client;

import dev.lodsync.Packet.Entry;
import dev.lodsync.core.SectionKey;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class FrontierTest {
    private final Frontier tree=new Frontier();
    private final SectionKey root=new SectionKey(4,-1,-1,0);
    private final UUID parent=UUID.randomUUID(), left=UUID.randomUUID(), right=UUID.randomUUID();

    private void stage(SectionKey key,UUID hash,Map<Integer,UUID> next) {
        int mask=next.keySet().stream().mapToInt(i->1<<i).sum();
        tree.announce(new Entry(key,hash,mask,0,next,null));
        tree.tiles.put(key,new Frontier.Tile(hash,new long[32768]));
    }

    @Test public void delayedAndReorderedGenerations() {
        stage(root.child(0),left,Map.of());
        assertTrue(tree.commit().isEmpty());
        stage(root,parent,Map.of(0,left,7,right));
        assertEquals(0,tree.commit().get(root).mask());
        stage(root.child(7),UUID.randomUUID(),Map.of());
        assertEquals(0,tree.commit().get(root).mask());
        stage(root.child(7),right,Map.of());
        assertEquals(129,tree.commit().get(root).mask());
        var old=tree.published.get(root.child(7));
        var revision=UUID.randomUUID();
        stage(root,parent,Map.of(0,left,7,revision));
        tree.withdraw(root.child(7));
        assertSame(old,tree.commit().get(root.child(7)));
        stage(root.child(7),revision,Map.of());
        assertNotSame(old,tree.commit().get(root.child(7)));
        stage(root,parent,Map.of());
        assertEquals(Set.of(root),tree.commit().keySet());
        tree.withdraw(root);
        assertTrue(tree.commit().isEmpty());
    }
}
