package dev.lodsync.core;

import java.util.function.IntUnaryOperator;

public final class Mipper {
    private Mipper() {}

    // Water, glass and partial shapes retain vanilla attenuation, including zero.
    public static int opacity(int dampening, boolean leaves) {
        return leaves ? 15 : Math.clamp(dampening, 0, 15);
    }

    public static long[] reduce(long[] source, int side, IntUnaryOperator opacity) {
        int half = side / 2;
        long[] out = new long[half * half * half];
        for (int y = 0; y < half; y++) for (int z = 0; z < half; z++) for (int x = 0; x < half; x++) {
            int start = 2 * ((y * side + z) * side + x);
            int best = -1, sky = 0, light = 0;
            long winner = 0;
            // Later corners win ties. Iterate in ascending (x,y,z) order.
            for (int i = 0; i < 8; i++) {
                long v = source[start + (i>>2) + (i&1)*side + (i>>1&1)*side*side];
                int block = VoxelId.block(v);
                if (block == 0) {
                    sky += VoxelId.skyLight(v);
                    light += VoxelId.blockLight(v);
                } else {
                    int score = opacity.applyAsInt(block);
                    if (score >= best) {
                        best = score;
                        winner = v;
                    }
                }
            }
            out[(y*half + z)*half + x] = best < 0 ? VoxelId.of(0, 0, light/8, (sky+7)/8) : winner;
        }
        return out;
    }
}
