package LSHFIndex;

import btree.BTFileScan;
import btree.BTreeFile;
import btree.DeleteFashion;
import btree.KeyClass;
import btree.KeyDataEntry;
import btree.LeafData;
import btree.StringKey;
import btree.Vector100DKey;
import diskmgr.DB;
import diskmgr.Page;
import global.AttrType;
import global.Convert;
import global.GlobalConst;
import global.PageId;
import global.RID;
import global.SystemDefs;
import global.Vector100Dtype;
import heap.HFPage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/** A named MiniBase index with one disk B+ tree per LSH layer. */
public final class LSHFFile implements GlobalConst {
    public static final int DEFAULT_BUCKET_WIDTH = 10_000;
    public static final long DEFAULT_SEED = 510L;

    private static final long FORMAT = 0x4c53484676303031L; // LSHFv001
    private static final int VECTOR_BYTES = Vector100Dtype.DIMENSIONS * Short.BYTES;
    private static final int VECTOR_CHARS = (VECTOR_BYTES * 8 + 5) / 6;
    private static final int RID_CHARS = 16;
    /**
     * Target candidate multiplier for approximate nearest-neighbor search.
     * The default preserves the original 4K policy. Experiments can override
     * it without changing stored index contents.
     */
    private static final long CANDIDATES_PER_RESULT = candidateMultiplier();
    private static final int KEY_OVERHEAD = 2 + VECTOR_CHARS + RID_CHARS;
    private static final int MAX_KEY_BYTES =
            (Math.min(MINIBASE_PAGESIZE, MAX_SPACE) - HFPage.DPFIXED) / 2
                    - HFPage.SIZE_OF_SLOT - 2 * Integer.BYTES;
    private static final HexFormat HEX = HexFormat.of();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private static long candidateMultiplier() {
        long value = Long.getLong("minibase.lsh.candidates.per.result", 4L);
        if (value < 1) {
            throw new IllegalArgumentException(
                    "minibase.lsh.candidates.per.result must be positive");
        }
        return value;
    }

    private final DB database;
    private final String catalogName;
    private final Definition definition;
    private final VectorHashes hashes;
    private final int vectorOffset;

    /** Open a forest already stored in the active MiniBase database. */
    public LSHFFile(String name) throws Exception {
        this(name, null);
    }

    /** Create a forest, or open one with the same configuration. */
    public LSHFFile(String name, int h, int layers) throws Exception {
        this(name, h, layers, DEFAULT_BUCKET_WIDTH, DEFAULT_SEED);
    }

    /** Use an explicit width and seed for reproducible index experiments. */
    public LSHFFile(String name, int h, int layers, int width, long seed) throws Exception {
        this(name, new Definition(h, layers, width, seed, UUID.randomUUID()));
    }

    private LSHFFile(String name, Definition requested) throws Exception {
        if (name == null || name.isBlank() || name.length() >= MAX_NAME
                || name.chars().anyMatch(c -> c < 32 || c > 126)) {
            throw new IllegalArgumentException("Expected a printable ASCII MiniBase index name under 50 characters");
        }
        database = SystemDefs.JavabaseDB;
        catalogName = name;
        if (database == null || SystemDefs.JavabaseBM == null) {
            throw new IllegalStateException("Open a MiniBase database first");
        }

        PageId header = database.get_file_entry(name);
        if (header == null) {
            if (requested == null) throw new IOException("LSH forest does not exist: " + name);
            validate(requested);
            create(name, requested);
            definition = requested;
        } else {
            definition = readHeader(name, header);
            validate(definition);
            if (requested != null && !definition.sameConfiguration(requested)) {
                throw new IllegalArgumentException("Existing forest has a different h, L, width, or seed");
            }
            for (int layer = 0; layer < definition.layers; layer++) {
                if (database.get_file_entry(definition.layerName(layer)) == null) {
                    throw new IOException("Missing LSH layer " + layer + " for " + name);
                }
            }
        }
        hashes = new VectorHashes(definition.h, definition.layers, definition.width, definition.seed);
        vectorOffset = definition.h * VectorHashes.BUCKET_CHARS;
    }

    private void validate(Definition config) {
        long keyBytes = (long) config.h * VectorHashes.BUCKET_CHARS + KEY_OVERHEAD;
        if (config.h < 1 || keyBytes > MAX_KEY_BYTES) {
            int maxHashes = (MAX_KEY_BYTES - KEY_OVERHEAD) / VectorHashes.BUCKET_CHARS;
            throw new IllegalArgumentException("h must be in [1, " + maxHashes + "] for these MiniBase pages");
        }
        if (config.layers < 1 || config.layers >= database.db_num_pages() || config.width < 1) {
            throw new IllegalArgumentException("Need positive L and bucket width, and space for the layer headers");
        }
    }

    private void create(String name, Definition config) throws Exception {
        int created = 0;
        PageId header = null;
        try {
            int keyBytes = config.h * VectorHashes.BUCKET_CHARS + KEY_OVERHEAD;
            while (created < config.layers) {
                String layerName = config.layerName(created);
                if (database.get_file_entry(layerName) != null) {
                    throw new IOException("LSH layer name already exists: " + layerName);
                }
                BTreeFile tree = new BTreeFile(layerName, AttrType.attrString, keyBytes,
                        DeleteFashion.NAIVE_DELETE);
                created++;
                tree.close();
            }

            Page page = new Page();
            header = SystemDefs.JavabaseBM.newPage(page, 1);
            if (header == null) throw new IOException("Could not allocate LSH forest header");
            ByteBuffer.wrap(page.getpage()).putLong(FORMAT)
                    .putInt(config.h).putInt(config.layers).putInt(config.width).putLong(config.seed)
                    .putLong(config.storageId.getMostSignificantBits())
                    .putLong(config.storageId.getLeastSignificantBits());
            SystemDefs.JavabaseBM.unpinPage(header, true);
            database.add_file_entry(name, header);
        } catch (Exception failure) {
            if (header != null) {
                try {
                    SystemDefs.JavabaseBM.freePage(header);
                } catch (Exception cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            for (int layer = created - 1; layer >= 0; layer--) {
                try {
                    // During construction these trees contain only their headers.
                    new BTreeFile(config.layerName(layer)).destroyFile();
                } catch (Exception cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    private Definition readHeader(String name, PageId header) throws Exception {
        Page page = new Page();
        SystemDefs.JavabaseBM.pinPage(header, page, false);
        try {
            ByteBuffer bytes = ByteBuffer.wrap(page.getpage());
            if (bytes.getLong() != FORMAT) throw new IOException("Not an LSH forest header: " + name);
            int h = bytes.getInt();
            int layers = bytes.getInt();
            int width = bytes.getInt();
            long seed = bytes.getLong();
            return new Definition(h, layers, width, seed, new UUID(bytes.getLong(), bytes.getLong()));
        } finally {
            SystemDefs.JavabaseBM.unpinPage(header, false);
        }
    }

    public int getHashesPerLayer() { return definition.h; }
    public int getLayers() { return definition.layers; }
    public int getBucketWidth() { return definition.width; }
    public long getSeed() { return definition.seed; }

    /** Remove every layer and the forest header after its scans have closed. */
    public void destroyFile() throws Exception {
        checkDatabase();
        for (int layer = 0; layer < definition.layers; layer++) {
            String name = definition.layerName(layer);
            if (database.get_file_entry(name) != null) new BTreeFile(name).destroyFile();
        }
        PageId header = database.get_file_entry(catalogName);
        if (header != null) {
            database.delete_file_entry(catalogName);
            SystemDefs.JavabaseBM.freePage(header);
        }
    }

    /** Add a vector/RID pair to each layer. Repeating the same insertion is safe. */
    public void insert(KeyClass key, RID rid) throws Exception {
        change(key, rid, true);
    }

    /** Remove the given vector/RID pair from all layers. */
    public boolean Delete(KeyClass key, RID rid) throws Exception {
        return change(key, rid, false);
    }

    private boolean change(KeyClass key, RID rid, boolean inserting) throws Exception {
        checkDatabase();
        Vector100Dtype vector = vector(key);
        if (rid == null || rid.pageNo == null || rid.pageNo.pid < 0 || rid.slotNo < 0) {
            throw new IllegalArgumentException("Expected a valid row RID");
        }
        byte[] bytes = new byte[VECTOR_BYTES];
        Convert.set100DVectorValue(vector, 0, bytes);
        String suffix = ENCODER.encodeToString(bytes)
                + HEX.toHexDigits(rid.pageNo.pid) + HEX.toHexDigits(rid.slotNo);

        boolean[] changed = new boolean[definition.layers];
        boolean any = false;
        try {
            for (int layer = 0; layer < definition.layers; layer++) {
                BTreeFile tree = new BTreeFile(definition.layerName(layer));
                try {
                    StringKey stored = storedKey(layer, vector, suffix);
                    boolean present = contains(tree, stored);
                    if (inserting && !present) {
                        tree.insert(stored, rid);
                        changed[layer] = true;
                    } else if (!inserting && present) {
                        if (!tree.Delete(stored, rid)) {
                            throw new IOException("Could not remove the indexed pair in layer " + layer);
                        }
                        changed[layer] = true;
                    }
                    any |= changed[layer];
                } finally {
                    tree.close();
                }
            }
            return any;
        } catch (Exception failure) {
            for (int layer = changed.length - 1; layer >= 0; layer--) {
                if (!changed[layer]) continue;
                try {
                    BTreeFile tree = new BTreeFile(definition.layerName(layer));
                    try {
                        StringKey stored = storedKey(layer, vector, suffix);
                        if (inserting) tree.Delete(stored, rid);
                        else tree.insert(stored, rid);
                    } finally {
                        tree.close();
                    }
                } catch (Exception rollback) {
                    failure.addSuppressed(rollback);
                }
            }
            throw failure;
        }
    }

    private StringKey storedKey(int layer, Vector100Dtype vector, String suffix) {
        return new StringKey(VectorHashes.prefix(hashes.label(layer, vector), definition.h) + suffix);
    }

    private static boolean contains(BTreeFile tree, StringKey key) throws Exception {
        BTFileScan scan = tree.new_scan(key, key);
        try {
            return scan.get_next() != null;
        } finally {
            scan.DestroyBTreeFileScan();
        }
    }

    /** Scan one complete layer, returning each indexed pair once. */
    public LSHFFileScan LSHFFileScan() throws Exception {
        checkDatabase();
        return scanLayer(0, null, null, null, 0);
    }

    /** Return every vector whose Euclidean distance is at most the radius. */
    public LSHFFileScan LSHFFileRangeScan(KeyClass key, int distance) throws Exception {
        checkDatabase();
        Vector100Dtype query = vector(key);
        if (distance < 0) throw new IllegalArgumentException("Range radius must be nonnegative");
        VectorHashes.BucketBand band = hashes.rangeBand(query, distance);
        return scanLayer(band.layer(), VectorHashes.encodeBucket(band.low()),
                VectorHashes.encodeBucket(band.high()) + "~", query, (long) distance * distance);
    }

    /** Approximate nearest neighbors for count > 0, or all ordered pairs for count == 0. */
    public LSHFFileNNScan LSHFFileNNScan(KeyClass key, int count) throws Exception {
        checkDatabase();
        Vector100Dtype query = vector(key);
        if (count < 0) throw new IllegalArgumentException("Neighbor count must be nonnegative");
        return LSHFFileNNScan.open(this, query, count);
    }

    @FunctionalInterface
    public interface CandidateVisitor {
        /** Accept a candidate for ranking, or reject it so the search can keep widening. */
        boolean accept(KeyDataEntry entry) throws Exception;
    }

    /** Accepted pairs and the shortest prefix visited. Depth zero means a full layer scan. */
    public record CandidateStats(long acceptedCount, int prefixDepth) {}

    /** Visit distinct candidates with the same prefix policy used by the raw NN scan. */
    public CandidateStats visitNNCandidates(KeyClass key, int count, CandidateVisitor visitor)
            throws Exception {
        checkDatabase();
        Vector100Dtype target = vector(key);
        Objects.requireNonNull(visitor, "candidate visitor");
        if (count < 0) throw new IllegalArgumentException("Neighbor count must be nonnegative");

        int[][] labels = new int[definition.layers][];
        long accepted = 0;
        if (count > 0) {
            for (int layer = 0; layer < labels.length; layer++) {
                labels[layer] = hashes.label(layer, target);
            }
            long wanted = CANDIDATES_PER_RESULT * count;
            for (int depth = definition.h; depth > 0; depth--) {
                for (int layer = 0; layer < labels.length; layer++) {
                    try (LSHFFileScan scan = scanPrefix(layer, labels[layer], depth)) {
                        KeyDataEntry entry;
                        while ((entry = scan.get_next()) != null) {
                            if (firstAtDepth(vector(entry.key), labels, layer, depth)
                                    && visitor.accept(entry)) {
                                accepted++;
                            }
                        }
                    }
                }
                if (accepted >= wanted) return new CandidateStats(accepted, depth);
            }
        }

        // A full layer supplies all remaining pairs, with no repeat visits from deeper prefixes.
        try (LSHFFileScan scan = LSHFFileScan()) {
            KeyDataEntry entry;
            while ((entry = scan.get_next()) != null) {
                if ((count == 0 || firstAtDepth(vector(entry.key), labels, 0, 0))
                        && visitor.accept(entry)) {
                    accepted++;
                }
            }
        }
        return new CandidateStats(accepted, 0);
    }

    private boolean firstAtDepth(Vector100Dtype value, int[][] labels, int layer, int depth) {
        // A pair belongs to its deepest matching prefix, then to the earliest layer at that depth.
        for (int other = 0; other < labels.length; other++) {
            int disqualifyingDepth = other < layer ? depth : depth + 1;
            if (disqualifyingDepth <= definition.h
                    && hashes.sharesPrefix(other, value, labels[other], disqualifyingDepth)) {
                return false;
            }
        }
        return true;
    }

    private LSHFFileScan scanPrefix(int layer, int[] label, int depth) throws Exception {
        String prefix = VectorHashes.prefix(label, depth);
        return scanLayer(layer, prefix, prefix + "~", null, 0);
    }

    private LSHFFileScan scanLayer(int layer, String low, String high,
                                    Vector100Dtype target, long radiusSquared) throws Exception {
        BTreeFile tree = new BTreeFile(definition.layerName(layer));
        try {
            BTFileScan scan = tree.new_scan(low == null ? null : new StringKey(low),
                    high == null ? null : new StringKey(high));
            return new LayerScan(tree, scan, target, radiusSquared);
        } catch (Exception failure) {
            try {
                tree.close();
            } catch (Exception cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void checkDatabase() {
        if (database != SystemDefs.JavabaseDB) {
            throw new IllegalStateException("Reopen the LSH forest in the active database");
        }
    }

    private static Vector100Dtype vector(KeyClass key) {
        if (key instanceof Vector100DKey vectorKey) return vectorKey.getKey();
        throw new IllegalArgumentException("Expected a Vector100DKey");
    }

    private final class LayerScan extends LSHFFileScan {
        private final BTreeFile tree;
        private final Vector100Dtype target;
        private final long radiusSquared;
        private BTFileScan scan;

        LayerScan(BTreeFile tree, BTFileScan scan, Vector100Dtype target, long radiusSquared) {
            this.tree = tree;
            this.scan = scan;
            this.target = target;
            this.radiusSquared = radiusSquared;
        }

        @Override
        public KeyDataEntry get_next() throws Exception {
            if (scan == null) return null;
            try {
                KeyDataEntry entry;
                while ((entry = scan.get_next()) != null) {
                    String stored = ((StringKey) entry.key).getKey();
                    byte[] bytes = DECODER.decode(stored.substring(vectorOffset, vectorOffset + VECTOR_CHARS));
                    Vector100Dtype vector = Convert.get100DVectorValue(0, bytes);
                    if (target == null || target.squaredDistanceTo(vector) <= radiusSquared) {
                        RID rid = ((LeafData) entry.data).getData();
                        return new KeyDataEntry(new Vector100DKey(vector), rid);
                    }
                }
                close();
                return null;
            } catch (Exception failure) {
                try {
                    close();
                } catch (Exception cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        @Override
        public void close() throws Exception {
            if (scan != null) {
                scan.DestroyBTreeFileScan();
                scan = null;
            }
            tree.close();
        }
    }

    private record Definition(int h, int layers, int width, long seed, UUID storageId) {
        String layerName(int layer) {
            return "lf_" + HEX.toHexDigits(storageId.getMostSignificantBits())
                    + HEX.toHexDigits(storageId.getLeastSignificantBits()) + "_" + layer;
        }

        boolean sameConfiguration(Definition other) {
            return h == other.h && layers == other.layers && width == other.width && seed == other.seed;
        }
    }
}
