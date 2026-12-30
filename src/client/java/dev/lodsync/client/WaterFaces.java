package dev.lodsync.client;

import dev.lodsync.core.SectionKey;
import dev.lodsync.core.VoxelId;
import java.util.Map;

/** Horizontal face samples for independently refined sections. */
final class WaterFaces {
    private WaterFaces() {}

    // The nearest published representation wins, even when its sample is air.
    // Never walk past an existing dry shore to a coarser, flooded mip.
    static <T> T resolve(Map<Long,T> views, SectionKey key) {
        while (true) {
            T value=views.get(key.packed());
            if (value!=null || key.level()==4) return value;
            key=key.parent();
        }
    }

    static <T> boolean changed(Map<Long,T> old, Map<Long,T> next, SectionKey key) {
        return resolve(old,key)!=resolve(next,key);
    }

    // Voxy reads exactly the touching plane. Keep the neighbour non-occluding
    // everywhere except between two source-water cells. In particular, coarse
    // solids must never occlude cliff faces, glass, foliage or a real waterfall.
    static void join(long[] face,long[] center,long[] adjacent,int water,
                     SectionKey neighbor,int level,int dx,int dz) {
        int shift=level-neighbor.level();
        int sx=neighbor.x()*32, sy=neighbor.y()*32, sz=neighbor.z()*32;
        int offset=31*(dx+32*dz);
        for (int y=0;y<32;y++) for (int u=0;u<32;u++) {
            int x=dx==0 ? u : dx<0 ? 31 : 0;
            int z=dz==0 ? u : dz<0 ? 31 : 0;
            int i=SectionKey.index(x,y,z);
            int block=VoxelId.block(center[i+offset]);
            if (block==0) continue;
            int j=shift==0 ? i : SectionKey.index(((sx+x)>>shift)&31,
                    ((sy+y)>>shift)&31,((sz+z)>>shift)&31);
            long sample=adjacent[j];
            if (VoxelId.block(sample)!=water) continue;
            // A submerged bank needs the water's light, never its occupancy.
            // Full skylight on a deep ledge makes an artificial white stripe.
            face[i]=block==water ? sample : sample & (255L<<56);
        }
    }
}
