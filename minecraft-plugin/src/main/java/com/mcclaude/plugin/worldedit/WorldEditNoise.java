package com.mcclaude.plugin.worldedit;

/** Seeded 3D simplex sampling, independent of either editor's command parsers. */
final class WorldEditNoise {
    private static final int[][] GRADIENTS = {
            {1,1,0}, {-1,1,0}, {1,-1,0}, {-1,-1,0}, {1,0,1}, {-1,0,1},
            {1,0,-1}, {-1,0,-1}, {0,1,1}, {0,-1,1}, {0,1,-1}, {0,-1,-1}
    };

    private WorldEditNoise() {}

    static int hash(int x, int y, int z, int seed) {
        int h = seed ^ x * 0x9e3779b9 ^ y * 0x85ebca6b ^ z * 0xc2b2ae35;
        h ^= h >>> 16;
        h *= 0x7feb352d;
        h ^= h >>> 15;
        h *= 0x846ca68b;
        return h ^ h >>> 16;
    }

    static double simplex(double x, double y, double z, int seed) {
        double skew = (x + y + z) / 3;
        int i = (int) Math.floor(x + skew);
        int j = (int) Math.floor(y + skew);
        int k = (int) Math.floor(z + skew);
        double unskew = (i + j + k) / 6.0;
        double a = x - i + unskew, b = y - j + unskew, c = z - k + unskew;

        int rankA = (a >= b ? 1 : 0) + (a >= c ? 1 : 0);
        int rankB = (b > a ? 1 : 0) + (b >= c ? 1 : 0);
        int rankC = 3 - rankA - rankB;
        int ia = rankA == 2 ? 1 : 0, ja = rankB == 2 ? 1 : 0, ka = rankC == 2 ? 1 : 0;
        int ib = rankA >= 1 ? 1 : 0, jb = rankB >= 1 ? 1 : 0, kb = rankC >= 1 ? 1 : 0;
        return 32 * (corner(i, j, k, a, b, c, seed)
                + corner(i + ia, j + ja, k + ka, a - ia + 1.0 / 6, b - ja + 1.0 / 6, c - ka + 1.0 / 6, seed)
                + corner(i + ib, j + jb, k + kb, a - ib + 1.0 / 3, b - jb + 1.0 / 3, c - kb + 1.0 / 3, seed)
                + corner(i + 1, j + 1, k + 1, a - 0.5, b - 0.5, c - 0.5, seed));
    }

    private static double corner(int i, int j, int k, double x, double y, double z, int seed) {
        double t = 0.6 - x * x - y * y - z * z;
        if (t <= 0) return 0;
        var g = GRADIENTS[Math.floorMod(hash(i, j, k, seed), GRADIENTS.length)];
        t *= t;
        return t * t * (g[0] * x + g[1] * y + g[2] * z);
    }
}
