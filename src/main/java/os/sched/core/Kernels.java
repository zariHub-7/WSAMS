package os.sched.core;

import java.util.Arrays;
import java.util.SplittableRandom;

/**
 * Real computational kernels. Each returns a checksum derived from its full output so that
 * (a) the JIT cannot eliminate the work and (b) tests can verify that every mode computes
 * identical results. No kernel sleeps.
 */
public final class Kernels {
    private Kernels() {}

    public static long execute(TaskSpec spec) {
        switch (spec.kind()) {
            case MATRIX: return matrix(spec.size(), spec.seed());
            case PRIMES: return primes(spec.size() * 1000, spec.seed());
            case SORT: return sort(spec.size() * 1000, spec.seed());
            case IMAGE: return image(spec.size(), spec.seed());
            default: throw new IllegalStateException();
        }
    }

    /** C = A × B for n×n doubles using the cache-friendly i-k-j loop order. */
    static long matrix(int n, long seed) {
        SplittableRandom r = new SplittableRandom(seed);
        double[] a = new double[n * n], b = new double[n * n], c = new double[n * n];
        for (int i = 0; i < a.length; i++) { a[i] = r.nextDouble() - 0.5; b[i] = r.nextDouble() - 0.5; }
        for (int i = 0; i < n; i++) {
            int ri = i * n;
            for (int k = 0; k < n; k++) {
                double aik = a[ri + k];
                int rk = k * n;
                for (int j = 0; j < n; j++) c[ri + j] += aik * b[rk + j];
            }
        }
        double tr = 0, sum = 0;
        for (int i = 0; i < n; i++) tr += c[i * n + i];
        for (double v : c) sum += v;
        return mix(Double.doubleToLongBits(tr) ^ Double.doubleToLongBits(sum) * 31);
    }

    /** Sieve of Eratosthenes up to limit (offset by a seed-dependent amount so tasks differ). */
    static long primes(int limit, long seed) {
        int n = limit + (int) (Math.floorMod(seed, 997));
        boolean[] composite = new boolean[n + 1];
        long count = 0, sum = 0;
        for (int i = 2; i <= n; i++) {
            if (!composite[i]) {
                count++;
                sum += i;
                long sq = (long) i * i;
                if (sq <= n) for (int j = (int) sq; j <= n; j += i) composite[j] = true;
            }
        }
        return mix(count * 1_000_003L + sum);
    }

    /** Sort n pseudo-random ints, then fold a sample of the sorted order into a checksum. */
    static long sort(int n, long seed) {
        SplittableRandom r = new SplittableRandom(seed);
        int[] v = new int[n];
        for (int i = 0; i < n; i++) v[i] = r.nextInt();
        Arrays.sort(v);
        long h = n;
        int step = Math.max(1, n / 64);
        for (int i = 0; i < n; i += step) h = h * 1_000_003L + v[i];
        for (int i = 1; i < n; i++) if (v[i - 1] > v[i]) throw new IllegalStateException("sort failed");
        return mix(h);
    }

    /**
     * Batch image processing pipeline on an s×s synthetic RGB image (procedural gradient +
     * shapes + noise, generated from the seed): grayscale conversion, separable 5×5 Gaussian
     * blur, Sobel gradient magnitude, 256-bin histogram and edge-pixel count.
     */
    static long image(int s, long seed) {
        SplittableRandom r = new SplittableRandom(seed);
        int[] rgb = new int[s * s];
        int cx = r.nextInt(s), cy = r.nextInt(s), rad = s / 4 + r.nextInt(Math.max(1, s / 4));
        for (int y = 0; y < s; y++) {
            for (int x = 0; x < s; x++) {
                int dx = x - cx, dy = y - cy;
                boolean inCircle = dx * dx + dy * dy < rad * rad;
                int R = (x * 255 / s + (inCircle ? 80 : 0)) & 0xff;
                int G = (y * 255 / s) & 0xff;
                int B = ((x ^ y) + r.nextInt(32)) & 0xff;
                rgb[y * s + x] = (R << 16) | (G << 8) | B;
            }
        }
        float[] gray = new float[s * s];
        for (int i = 0; i < rgb.length; i++) {
            int p = rgb[i];
            gray[i] = 0.299f * ((p >> 16) & 0xff) + 0.587f * ((p >> 8) & 0xff) + 0.114f * (p & 0xff);
        }
        float[] k = {1f / 16, 4f / 16, 6f / 16, 4f / 16, 1f / 16};
        float[] tmp = new float[s * s], blur = new float[s * s];
        for (int y = 0; y < s; y++)
            for (int x = 0; x < s; x++) {
                float acc = 0;
                for (int t = -2; t <= 2; t++) {
                    int xx = Math.min(s - 1, Math.max(0, x + t));
                    acc += k[t + 2] * gray[y * s + xx];
                }
                tmp[y * s + x] = acc;
            }
        for (int y = 0; y < s; y++)
            for (int x = 0; x < s; x++) {
                float acc = 0;
                for (int t = -2; t <= 2; t++) {
                    int yy = Math.min(s - 1, Math.max(0, y + t));
                    acc += k[t + 2] * tmp[yy * s + x];
                }
                blur[y * s + x] = acc;
            }
        int[] hist = new int[256];
        long edges = 0;
        for (int y = 1; y < s - 1; y++)
            for (int x = 1; x < s - 1; x++) {
                int i = y * s + x;
                float gx = -blur[i - s - 1] - 2 * blur[i - 1] - blur[i + s - 1] + blur[i - s + 1] + 2 * blur[i + 1] + blur[i + s + 1];
                float gy = -blur[i - s - 1] - 2 * blur[i - s] - blur[i - s + 1] + blur[i + s - 1] + 2 * blur[i + s] + blur[i + s + 1];
                int mag = (int) Math.min(255, Math.sqrt(gx * gx + gy * gy));
                hist[mag]++;
                if (mag > 64) edges++;
            }
        long h = edges;
        for (int v : hist) h = h * 31 + v;
        return mix(h);
    }

    static long mix(long z) {
        z = (z ^ (z >>> 33)) * 0xff51afd7ed558ccdL;
        z = (z ^ (z >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return z ^ (z >>> 33);
    }
}
