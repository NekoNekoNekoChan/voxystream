package dev.lodsync.core;

public record SectionKey(int level, int x, int y, int z) {
    public SectionKey {
        if (level < 0 || level > 4 || !fits(x, 23-level) || !fits(z, 23-level) || !fits(y, 7-level))
            throw new IllegalArgumentException("section outside L0 domain");
    }

    private static boolean fits(int n, int bits) {
        return n >= -(1 << bits) && n < (1 << bits);
    }

    public long packed() {
        return (long) level << 60 | (y & 255L) << 52 | (z & 0xffffffL) << 28 | (x & 0xffffffL) << 4;
    }

    public static SectionKey unpack(long key) {
        if ((key & 15) != 0) throw new IllegalArgumentException("reserved bits");
        return new SectionKey((int)(key >>> 60), (int)(key << 36 >> 40), (byte)(key >>> 52), (int)(key << 12 >> 40));
    }

    public static SectionKey at(int level, int x, int y, int z) {
        int width = 32 << level;
        return new SectionKey(level, Math.floorDiv(x, width), Math.floorDiv(y, width), Math.floorDiv(z, width));
    }

    public static int local(int level, int block) {
        return Math.floorMod(block, 32 << level) >> level;
    }

    public static int index(int x, int y, int z) {
        if (((x | y | z) & ~31) != 0) throw new IndexOutOfBoundsException();
        return y * 1024 + z * 32 + x;
    }

    public SectionKey parent() { return new SectionKey(level+1, x>>1, y>>1, z>>1); }
    public int slot() { return (x&1) | (z&1)<<1 | (y&1)<<2; }
    public SectionKey child(int slot) {
        if ((slot & ~7) != 0) throw new IllegalArgumentException();
        return new SectionKey(level-1, x*2+(slot&1), y*2+(slot>>2), z*2+(slot>>1&1));
    }

    // A 16-block aligned patch is contiguous along x at all five resolutions.
    public int patchStart(int sx, int sy, int sz) {
        return index(local(level, sx*16), local(level, sy*16), local(level, sz*16));
    }
}
