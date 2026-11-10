package tests;

import LSHFIndex.LSHFFile;
import LSHFIndex.LSHFFileNNScan;
import LSHFIndex.LSHFFileScan;
import btree.IntegerKey;
import btree.KeyDataEntry;
import btree.LeafData;
import btree.Vector100DKey;
import global.AttrType;
import global.IndexType;
import global.RID;
import global.SystemDefs;
import global.TupleOrder;
import global.Vector100Dtype;
import heap.Heapfile;
import heap.Tuple;
import iterator.FileScan;
import iterator.FldSpec;
import iterator.RelSpec;
import iterator.Sort;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/** Exercises the persistent index against MiniBase heap rows and the exact sorter. */
public final class LSHForestTest {
    private static final AttrType[] SCHEMA = {
        new AttrType(AttrType.attrInteger), new AttrType(AttrType.attrVector100D)
    };
    private static final short[] NO_STRINGS = new short[0];
    private static final FldSpec[] ALL_FIELDS = {
        new FldSpec(new RelSpec(RelSpec.outer), 1), new FldSpec(new RelSpec(RelSpec.outer), 2)
    };
    private static final String TABLE = "lsh_test_rows";
    private static final String INDEX = "lsh_test_index";
    private static final Vector100DKey ZERO = point(0, 0);
    private static int checks;

    private record Row(int id, RID rid, Vector100DKey key) {}

    private static Vector100DKey point(int x, int y) {
        int[] coords = new int[Vector100Dtype.DIMENSIONS];
        coords[0] = x;
        coords[1] = y;
        return new Vector100DKey(new Vector100Dtype(coords));
    }

    private static void require(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private static void checkBuffers() {
        require(SystemDefs.JavabaseBM.getNumUnpinnedBuffers() == SystemDefs.JavabaseBM.getNumBuffers(),
                "An index operation left MiniBase pages pinned");
    }

    private static List<Row> load(Heapfile table, LSHFFile index) throws Exception {
        List<Vector100DKey> vectors = new ArrayList<>();
        for (int i = 1; i <= 60; i++) vectors.add(point(i, 0));
        vectors.add(point(3, 4));
        vectors.add(point(3, 5));
        Random random = new Random(987);
        for (int i = 0; i < 540; i++) {
            int[] coords = new int[Vector100Dtype.DIMENSIONS];
            for (int d = 0; d < coords.length; d++) coords[d] = random.nextInt(20_001) - 10_000;
            vectors.add(new Vector100DKey(new Vector100Dtype(coords)));
        }
        for (int bound : new int[]{-10_000, 10_000}) {
            int[] coords = new int[Vector100Dtype.DIMENSIONS];
            Arrays.fill(coords, bound);
            vectors.add(new Vector100DKey(new Vector100Dtype(coords)));
        }
        vectors.add(ZERO);
        vectors.add(ZERO);

        List<Row> rows = new ArrayList<>();
        Tuple tuple = new Tuple();
        tuple.setHdr((short) 2, SCHEMA, NO_STRINGS);
        for (Vector100DKey vector : vectors) {
            int id = rows.size() + 1;
            tuple.setIntFld(1, id);
            tuple.set100DVectFld(2, vector.getKey());
            RID rid = table.insertRecord(tuple.getTupleByteArray());
            index.insert(vector, rid);
            rows.add(new Row(id, rid, vector));
        }
        return rows;
    }

    private static List<Integer> ids(LSHFFileScan scan, Heapfile table,
                                     Vector100DKey orderBy) throws Exception {
        List<Integer> ids = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        long previous = -1;
        try (scan) {
            KeyDataEntry entry;
            while ((entry = scan.get_next()) != null) {
                Tuple row = table.getRecord(((LeafData) entry.data).getData());
                require(row != null, "RID did not identify a stored row");
                row.setHdr((short) 2, SCHEMA, NO_STRINGS);
                Vector100DKey key = (Vector100DKey) entry.key;
                require(key.getKey().squaredDistanceTo(row.get100DVectFld(2)) == 0,
                        "Index key differs from the row's vector");
                int id = row.getIntFld(1);
                require(seen.add(id), "Repeated RID in scan output");
                ids.add(id);
                if (orderBy != null) {
                    long distance = orderBy.getKey().squaredDistanceTo(key.getKey());
                    require(distance >= previous, "NN distances must be ascending");
                    previous = distance;
                }
            }
        }
        checkBuffers();
        return ids;
    }

    private static List<Integer> exactTopK(Vector100DKey target, int count) throws Exception {
        FileScan source = new FileScan(TABLE, SCHEMA, NO_STRINGS, (short) 2, 2, ALL_FIELDS, null);
        Sort sorted = new Sort(SCHEMA, (short) 2, NO_STRINGS, source, 2,
                new TupleOrder(TupleOrder.Ascending), 200, SystemDefs.JavabaseBM.getNumBuffers(),
                target.getKey(), count);
        List<Integer> result = new ArrayList<>();
        try {
            Tuple tuple;
            while ((tuple = sorted.get_next()) != null) result.add(tuple.getIntFld(1));
        } finally {
            sorted.close();
        }
        checkBuffers();
        return result;
    }

    private static void range(LSHFFile index, Heapfile table, List<Row> rows,
                               Vector100DKey target, int radius) throws Exception {
        long bound = (long) radius * radius;
        Set<Integer> expected = new HashSet<>();
        for (Row row : rows) {
            if (target.getKey().squaredDistanceTo(row.key.getKey()) <= bound) expected.add(row.id);
        }
        Set<Integer> actual = new HashSet<>(ids(index.LSHFFileRangeScan(target, radius), table, null));
        require(expected.equals(actual), "Range result differs from exact full scan at radius " + radius);
    }

    private static void checkNN(LSHFFile index, Heapfile table, int size) throws Exception {
        List<Integer> exact = exactTopK(ZERO, 5);
        LSHFFileNNScan nearest = index.LSHFFileNNScan(ZERO, 5);
        require(new HashSet<>(ids(nearest, table, ZERO)).equals(new HashSet<>(exact)),
                "Indexed top five differ from exact top five on the clustered fixture");
        require(nearest.getPrefixDepth() > 0 && nearest.getCandidateCount() < size,
                "Clustered fixture did not exercise a selective prefix scan");
        System.out.println("PASS indexed top 5 matches exact Sort, "
                + nearest.getCandidateCount() + " of " + size + " candidates, prefix depth "
                + nearest.getPrefixDepth());

        LSHFFileNNScan widened = index.LSHFFileNNScan(ZERO, 17);
        require(widened.getPrefixDepth() > 0 && widened.getPrefixDepth() < nearest.getPrefixDepth(),
                "Expected a shorter prefix without a full scan");
        require(new HashSet<>(ids(widened, table, ZERO)).equals(new HashSet<>(exactTopK(ZERO, 17))),
                "Widened prefix missed an exact neighbor on the clustered fixture");
        System.out.println("PASS prefix widening to depth " + widened.getPrefixDepth());

        for (int k : new int[]{0, size + 10}) {
            LSHFFileNNScan all = index.LSHFFileNNScan(ZERO, k);
            require(ids(all, table, ZERO).size() == size, "Expected every row for K=" + k);
            require(all.getCandidateCount() == size && all.getPrefixDepth() == 0,
                    "Full fallback lost or duplicated candidates");
        }
        try (LSHFFileNNScan unstarted = index.LSHFFileNNScan(ZERO, 1)) {
            require(unstarted.getCandidateCount() > 0, "Expected candidates before early close");
        }
        try (LSHFFileNNScan partial = index.LSHFFileNNScan(ZERO, 3)) {
            require(partial.get_next() != null, "Expected a row before early close");
        }
        checkBuffers();
        System.out.println("PASS K=0, K beyond row count, and early scan cleanup");
    }

    private static void checkUpdates(LSHFFile index, Heapfile table, List<Row> rows) throws Exception {
        Row firstZero = rows.get(rows.size() - 2);
        Row secondZero = rows.get(rows.size() - 1);
        index.insert(firstZero.key, firstZero.rid);
        require(ids(index.LSHFFileScan(), table, null).size() == rows.size(), "Retry created a duplicate");
        require(index.Delete(firstZero.key, firstZero.rid), "Delete failed");
        require(!index.Delete(firstZero.key, firstZero.rid), "Repeated delete found a removed entry");
        List<Integer> remaining = ids(index.LSHFFileRangeScan(ZERO, 0), table, null);
        require(remaining.equals(List.of(secondZero.id)), "Deleting one RID removed its equal-vector neighbor");
        require(ids(index.LSHFFileNNScan(ZERO, rows.size()), table, ZERO).size() == rows.size() - 1,
                "A deleted pair remained in a layer");
        index.insert(firstZero.key, firstZero.rid);
        range(index, table, rows, ZERO, 0);
        System.out.println("PASS insertion retry, deletion by RID, and re-insertion");
    }

    private static void checkValidation(LSHFFile empty) throws Exception {
        try (LSHFFileScan scan = empty.LSHFFileNNScan(ZERO, 2)) {
            require(scan.get_next() == null, "Expected empty NN scan");
        }
        try (LSHFFileScan scan = empty.LSHFFileRangeScan(ZERO, 1)) {
            require(scan.get_next() == null, "Expected empty range scan");
        }
        try {
            empty.LSHFFileRangeScan(new IntegerKey(3), 1);
            throw new AssertionError("Scalar key accepted by vector range scan");
        } catch (IllegalArgumentException expected) {
            checks++;
        }
        try {
            empty.LSHFFileNNScan(ZERO, -1);
            throw new AssertionError("Negative K accepted");
        } catch (IllegalArgumentException expected) {
            checks++;
        }
        try {
            new LSHFFile(TABLE);
            throw new AssertionError("Heap table treated as an index");
        } catch (IOException expected) {
            checks++;
        }
        require(new IndexType(IndexType.LSHFIndex).toString().equals("LSHFIndex"), "Missing index type");
        checkBuffers();
    }

    private static void closeDatabase() throws Exception {
        try {
            SystemDefs.JavabaseBM.flushAllPages();
        } finally {
            SystemDefs.JavabaseDB.closeDB();
        }
    }

    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("minibase-lsh-");
        Path database = directory.resolve("test.db");
        try {
            List<Row> rows;
            new SystemDefs(database.toString(), 30_000, 8, "Clock");
            try {
                Heapfile table = new Heapfile(TABLE);
                LSHFFile index = new LSHFFile(INDEX, 4, 3, 10_000, 510);
                checkValidation(index);
                rows = load(table, index);
                for (int radius : new int[]{0, 5, 80, 100_000, Integer.MAX_VALUE}) {
                    range(index, table, rows, ZERO, radius);
                }
                // Narrow buckets force a range to span many different first-hash values.
                List<Row> near = rows.subList(0, 62);
                LSHFFile narrow = new LSHFFile("lsh_narrow", 1, 2, 1, 771);
                for (Row row : near) narrow.insert(row.key, row.rid);
                range(narrow, table, near, point(3, 1), 5);
                range(narrow, table, near, ZERO, Integer.MAX_VALUE);
                System.out.println("PASS exact range boundaries, multiple buckets, and large radii");
                checkNN(index, table, rows.size());
                checkUpdates(index, table, rows);
                Row removed = rows.remove(rows.size() - 3);
                require(index.Delete(removed.key, removed.rid), "Could not delete before reopen");
                require(table.deleteRecord(removed.rid), "Could not delete the heap row");
            } finally {
                closeDatabase();
            }

            new SystemDefs(database.toString(), 0, 12, "Clock");
            try {
                Heapfile table = new Heapfile(TABLE);
                LSHFFile reopened = new LSHFFile(INDEX);
                require(reopened.getHashesPerLayer() == 4 && reopened.getLayers() == 3
                        && reopened.getBucketWidth() == 10_000 && reopened.getSeed() == 510,
                        "Index configuration did not persist");
                require(ids(reopened.LSHFFileScan(), table, null).size() == rows.size(),
                        "Reopened full scan lost entries");
                range(reopened, table, rows, ZERO, 5);
                checkNN(reopened, table, rows.size());
                System.out.println("PASS database close/reopen and persisted hashes");
            } finally {
                closeDatabase();
            }
        } finally {
            Files.deleteIfExists(database);
            Files.deleteIfExists(directory);
        }
        System.out.println("ALL LSH FOREST CHECKS PASSED (" + checks + " assertions)");
    }
}
