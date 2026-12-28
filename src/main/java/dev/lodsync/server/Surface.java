package dev.lodsync.server;

import dev.lodsync.core.VoxelId;
import java.util.Arrays;
import java.util.function.IntPredicate;

/** Complete 16x16 overworld column in ascending Y order. Offsets are relative to its bottom. */
final class Surface {
    private Surface() {}
    private static final byte ROCK=1, VOID=2, KEEP=3;
    private static final int[] FACES={-1,1,-16,16,-256,256};

    // Compute every cut before writing. Never depend on whether neighbouring chunks have arrived.
    private static int[] cuts(long[][] sections,int depth,IntPredicate ground,boolean pure) {
        int size=sections.length*4096;
        int[] top=new int[256];
        Arrays.fill(top,-1);
        int remaining=256;
        for (int i=size-1;i>=0 && remaining>0;i--) {
            int col=i&255;
            if (top[col]<0 && ground.test(VoxelId.block(get(sections,i)))) {
                top[col]=i>>8;
                remaining--;
            }
        }
        int[] cut=new int[256];
        for (int col=0;col<256;col++) {
            int y=top[col];
            for (int dz=-1;dz<=1;dz++) for (int dx=-1;dx<=1;dx++) {
                int x=(col&15)+dx,z=(col>>4)+dz;
                if (x<0 || x>=16 || z<0 || z>=16) continue;
                int neighbour=top[x+16*z];
                // A missing top protects its own column in both modes, and neighbours in conservative.
                if (!pure || neighbour>=0) y=Math.min(y,neighbour);
            }
            cut[col]=y-depth;
        }
        return cut;
    }

    static void foldPureShell(long[][] sections,int depth,long stone,IntPredicate ground) {
        if (sections.length*16<=depth) return;
        int[] cut=cuts(sections,depth,ground,true);
        // Include the outer ring. On a cliff this can cover an exposed wall, never carve air.
        for (int col=0;col<256;col++) {
            for (int y=0;y<cut[col];y++) sections[y>>4][(y&15)*256+col]=stone;
        }
    }

    // Keep side-connected caves, fluid, non-rock, light and immediate walls.
    static void fold(long[][] sections, int depth, long stone, IntPredicate rock, IntPredicate ground) {
        if (sections.length*16<=depth) return;
        int[] cut=cuts(sections,depth,ground,false);
        int high=0;
        for (int y:cut) high=Math.max(high,y);
        if (high<=1) return;
        // Zero is protected, including the entire unknown-facing outer voxel ring.
        int stop=high*256;
        byte[] mark=new byte[stop+256];
        for (int i=256;i<stop;i++) {
            int x=i&15,z=i>>4&15;
            if (x==0 || x==15 || z==0 || z==15 || (i>>8)>=cut[i&255]) continue;
            long v=get(sections,i);
            if ((v>>>56)!=0) continue;
            int id=VoxelId.block(v);
            if (id==0) mark[i]=VOID;
            else if (rock.test(id)) mark[i]=ROCK;
        }
        // Seed at every opening into the shell. A solid neighbour blocks the flood.
        int[] queue=null;
        int tail=0;
        for (int i=256;i<stop;i++) if (mark[i]==VOID) {
            for (int d:FACES) if (mark[i+d]==0 && !rock.test(VoxelId.block(get(sections,i+d)))) {
                if (queue==null) queue=new int[stop];
                mark[i]=KEEP;
                queue[tail++]=i;
                break;
            }
        }
        for (int head=0;head<tail;head++) {
            int i=queue[head];
            for (int d:FACES) if (mark[i+d]==VOID) {
                mark[i+d]=KEEP;
                queue[tail++]=i+d;
            }
        }
        for (int i=256;i<stop;i++) {
            if (mark[i]==0 || mark[i]==KEEP) continue;
            if (mark[i]==ROCK) {
                boolean wall=false;
                for (int d:FACES) if (mark[i+d]==KEEP ||
                        mark[i+d]==0 && !rock.test(VoxelId.block(get(sections,i+d)))) {
                    wall=true;
                    break;
                }
                if (wall) continue;
            }
            sections[i>>12][i&4095]=stone;
        }
    }

    private static long get(long[][] sections,int i) { return sections[i>>12][i&4095]; }
}
