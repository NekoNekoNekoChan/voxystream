package dev.lodsync.core;

public final class Rings {
    private final int[] boundary;
    private long beyond = -1;
    private Boolean expanded;

    public Rings(Rings previous) {
        boundary=previous.boundary; // immutable after construction
        beyond=previous.beyond;
        expanded=previous.expanded;
    }

    public Rings(int vanilla, int radius) {
        this(vanilla,radius,0);
    }

    public Rings(int vanilla,int radius,int minAnchor) {
        int anchor=Math.max(vanilla,minAnchor);
        boundary = new int[5];
        boundary[1] = vanilla;
        for (int i = 2; i <= 4; i++)
            boundary[i] = Math.min(radius, Math.max(boundary[i-1]+8, anchor << (i-1)));
    }

    public boolean refine(int parent, double distance, long tick) {
        int b = boundary[parent], h = Math.max(2, 1 << (parent-1));
        if (expanded == null) expanded = distance <= b;
        if (distance <= b-h) expanded = true;
        if (distance < b+h) beyond = -1;
        else if (beyond < 0) beyond = tick;
        else if (tick-beyond >= 20) expanded = false;
        return expanded;
    }

    public static double distance(SectionKey k, int cx, int cz, boolean far) {
        int half = 1 << k.level();
        int dx = Math.abs((k.x()*2+1)*half-cx), dz = Math.abs((k.z()*2+1)*half-cz);
        int edge = far ? half : -half;
        return Math.hypot(Math.max(0, dx+edge), Math.max(0, dz+edge));
    }

    // Clockwise square spiral starting on the north-west corner of each ring.
    public static long spiral(SectionKey k, int cx, int cz) {
        long x = k.x() - (cx >> (k.level()+1)), z = k.z() - (cz >> (k.level()+1));
        long r = Math.max(Math.abs(x), Math.abs(z));
        long offset = z == -r ? x+r : x == r ? 3*r+z : z == r ? 5*r-x : 7*r-z;
        return 4*r*r + offset;
    }
}
