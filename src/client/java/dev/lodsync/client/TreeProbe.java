package dev.lodsync.client;

import dev.lodsync.core.SectionKey;
import me.cortex.voxy.client.core.rendering.SectionUpdateRouter;
import me.cortex.voxy.client.core.rendering.building.BuiltSection;
import me.cortex.voxy.client.core.rendering.hierachical.NodeManager;

/** CPU-only integrity probe. Never connects the test manager to a world or GPU. */
public final class TreeProbe {
    private static final ThreadLocal<Boolean> testing = new ThreadLocal<>();
    static boolean running() { return testing.get()!=null; }

    public static void verify() {
        testing.set(true);
        try {
            check(1,false);
            check(2,false);
            check(2,true);
        } finally {
            testing.remove();
        }
    }

    private static void check(int count,boolean clean) {
        var router=new SectionUpdateRouter();
        router.setCallbacks(pos->{},pos->{},section->{});
        var manager=new NodeManager(65536,null,router);
        var root=new SectionKey(4,-524288,-1,0);
        manager.insertTopLevelNode(root.packed());
        manager.processGeometryResult(BuiltSection.empty(root.packed()));
        manager.processRequest(root.packed());
        manager.verifyIntegrity();
        manager.processChildChange(root.packed(),(byte)3);
        for (int i=0; i<2; i++) {
            manager.processGeometryResult(BuiltSection.empty(root.child(i).packed()));
            manager.verifyIntegrity();
        }
        for (int i=0; i<count; i++) {
            var key=root.child(i);
            manager.processChildChange(key.packed(),(byte)1);
            manager.processRequest(key.packed());
            manager.processGeometryResult(BuiltSection.empty(key.child(0).packed()));
            manager.verifyIntegrity();
        }
        for (int i=0; i<count; i++) {
            var key=root.child(i);
            if (clean) manager.removeNodeGeometry(key.child(0).packed());
            else manager.processChildChange(key.packed(),(byte)0);
            manager.verifyIntegrity();
        }
        manager.processChildChange(root.packed(),(byte)0);
        manager.verifyIntegrity();
        manager.removeTopLevelNode(root.packed());
        manager.verifyIntegrity();
    }
}
