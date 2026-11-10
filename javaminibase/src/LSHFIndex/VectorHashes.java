package LSHFIndex;

import global.Vector100Dtype;
import java.util.HexFormat;
import java.util.Random;

/** Seeded, shifted Euclidean projection buckets. */
final class VectorHashes {
    private static final int SCALE = 1024;
    static final int BUCKET_CHARS = 8;

    private final int[][][] weights;
    private final long[][] offsets;
    private final long[] normUpperBounds;
    private final long width;

    VectorHashes(int hashes, int layers, int bucketWidth, long seed) {
        weights = new int[layers][hashes][Vector100Dtype.DIMENSIONS];
        offsets = new long[layers][hashes];
        normUpperBounds = new long[layers];
        width = (long) bucketWidth * SCALE;
        Random random = new Random(seed);
        for (int layer = 0; layer < layers; layer++) {
            for (int hash = 0; hash < hashes; hash++) {
                long squaredNorm = 0;
                for (int d = 0; d < Vector100Dtype.DIMENSIONS; d++) {
                    int weight = (int) Math.round(random.nextGaussian() * SCALE);
                    weights[layer][hash][d] = weight;
                    squaredNorm += (long) weight * weight;
                }
                offsets[layer][hash] = (long) (random.nextDouble() * width);
                if (hash == 0) {
                    long root = (long) Math.sqrt(squaredNorm);
                    normUpperBounds[layer] = root * root < squaredNorm ? root + 1 : root;
                }
            }
        }
    }

    private long project(int layer, int hash, Vector100Dtype value) {
        long sum = offsets[layer][hash];
        int[] projection = weights[layer][hash];
        for (int d = 0; d < projection.length; d++) {
            sum += (long) projection[d] * value.get(d);
        }
        return sum;
    }

    int[] label(int layer, Vector100Dtype value) {
        int[] buckets = new int[weights[layer].length];
        for (int hash = 0; hash < buckets.length; hash++) {
            buckets[hash] = bucket(project(layer, hash, value));
        }
        return buckets;
    }

    boolean sharesPrefix(int layer, Vector100Dtype value, int[] label, int depth) {
        for (int hash = 0; hash < depth; hash++) {
            if (bucket(project(layer, hash, value)) != label[hash]) return false;
        }
        return true;
    }

    BucketBand rangeBand(Vector100Dtype target, int radius) {
        BucketBand best = null;
        for (int layer = 0; layer < weights.length; layer++) {
            long center = project(layer, 0, target);
            // Cauchy-Schwarz bounds how much this projection can move inside the radius.
            long span = normUpperBounds[layer] * radius;
            BucketBand band = new BucketBand(layer, bucket(center - span), bucket(center + span));
            if (best == null || band.size() < best.size()) best = band;
        }
        return best;
    }

    private int bucket(long projected) {
        long value = Math.floorDiv(projected, width);
        return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, value));
    }

    static String prefix(int[] buckets, int depth) {
        StringBuilder label = new StringBuilder(depth * BUCKET_CHARS);
        for (int i = 0; i < depth; i++) label.append(encodeBucket(buckets[i]));
        return label.toString();
    }

    static String encodeBucket(int bucket) {
        // Flipping the sign bit makes fixed-width hex sort in signed bucket order.
        return HexFormat.of().toHexDigits(bucket ^ Integer.MIN_VALUE);
    }

    record BucketBand(int layer, int low, int high) {
        long size() {
            return (long) high - low + 1;
        }
    }
}
