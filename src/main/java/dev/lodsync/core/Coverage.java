package dev.lodsync.core;

import java.util.Map;
import java.util.UUID;

/** The visible mask covers only octants represented by the current parent mesh.
 * Unknown space is never certified empty. A terminal child may have no children itself. */
public final class Coverage {
    private int committed;

    public int mask() { return committed; }

    public boolean commit(int visible, Map<Integer, UUID> expected, Map<Integer, UUID> ready,
                          int local, boolean parentReady) {
        if ((visible & ~255) != 0 || (local & ~255) != 0) throw new IllegalArgumentException();
        for (int i=0; i<8; i++) {
            if ((visible & ~local & 1<<i) == 0) continue;
            UUID hash = expected.get(i);
            if (hash == null || !hash.equals(ready.get(i))) return false;
        }
        if ((committed & ~visible) != 0 && !parentReady) return false;
        committed = visible;
        return true;
    }
}
