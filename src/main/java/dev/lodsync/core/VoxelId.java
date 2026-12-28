package dev.lodsync.core;

public final class VoxelId {
    private VoxelId() {}
    public static long of(int block, int biome, int blockLight, int skyLight) {
        if ((block & ~0xfffff) != 0 || (biome & ~511) != 0 || ((skyLight | blockLight) & ~15) != 0)
            throw new IllegalArgumentException("voxel overflow");
        return (long)blockLight << 60 | (long)skyLight << 56 | (block == 0 ? 0 : (long)biome << 47 | (long)block << 27);
    }
    public static int block(long v) { return (int)(v >>> 27) & 0xfffff; }
    public static int biome(long v) { return (int)(v >>> 47) & 511; }
    public static int blockLight(long v) { return (int)(v >>> 60); }
    public static int skyLight(long v) { return (int)(v >>> 56) & 15; }
}
