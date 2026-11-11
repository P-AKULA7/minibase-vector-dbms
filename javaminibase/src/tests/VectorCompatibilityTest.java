package tests;

import btree.BTFileScan;
import btree.BTreeFile;
import btree.DeleteFashion;
import btree.IntegerKey;
import btree.KeyDataEntry;
import diskmgr.PCounter;
import global.AttrOperator;
import global.AttrType;
import global.GlobalConst;
import global.PageId;
import global.RID;
import global.SystemDefs;
import global.Vector100Dtype;
import heap.Heapfile;
import heap.Tuple;
import iterator.CondExpr;
import iterator.FldSpec;
import iterator.PredEval;
import iterator.RelSpec;
import iterator.TupleUtils;
import iterator.TupleUtilsException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

/** Handout API compatibility, larger-page persistence, and B-tree dirty-page checks. */
public final class VectorCompatibilityTest {
    private static final AttrType VECTOR = new AttrType(AttrType.attrVector100D);
    private static final AttrType[] TYPES = {new AttrType(AttrType.attrInteger), VECTOR};
    private static final int TREE_ROWS = 2000;
    private static int checks;

    private static void require(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private static Tuple row(int id, int[] coordinates) throws Exception {
        Tuple result = new Tuple();
        result.setHdr((short) 2, TYPES, new short[0]);
        result.setIntFld(1, id);
        result.set100DVectFld(2, new Vector100Dtype(coordinates));
        return result;
    }

    private static int[] point(int x, int y) {
        int[] result = new int[100];
        result[0] = x;
        result[1] = y;
        return result;
    }

    private static int oracle(int[] left, int[] right) {
        BigInteger total = BigInteger.ZERO;
        for (int i = 0; i < 100; i++) {
            BigInteger difference = BigInteger.valueOf(left[i]).subtract(BigInteger.valueOf(right[i]));
            total = total.add(difference.multiply(difference));
        }
        return total.sqrt().intValueExact();
    }

    private static void compare(int[] left, int[] right, int expected) throws Exception {
        Tuple first = row(1, left), second = row(2, right);
        require(TupleUtils.CompareTupleWithTuple(VECTOR, first, 2, second, 2) == expected,
                "Tuple comparison returned the wrong integer vector distance");
        require(TupleUtils.CompareTupleWithValue(VECTOR, first, 2, second) == expected,
                "Value comparison returned the wrong integer vector distance");
        require(TupleUtils.CompareTupleWithTuple(VECTOR, second, 2, first, 2) == expected,
                "Vector distance must be symmetric");
    }

    private static void checkVectorMethods() throws Exception {
        compare(point(0, 0), point(0, 0), 0);
        compare(point(3, -4), point(0, 0), 5);
        compare(point(1, 5), point(0, 0), 5); // integer API truncates sqrt(26)
        int[] low = new int[100], high = new int[100];
        Arrays.fill(low, -10_000);
        Arrays.fill(high, 10_000);
        compare(low, high, 200_000);

        Random random = new Random(13579);
        for (int trial = 0; trial < 64; trial++) {
            int[] left = new int[100], right = new int[100];
            for (int i = 0; i < 100; i++) {
                left[i] = random.nextInt(20_001) - 10_000;
                right[i] = random.nextInt(20_001) - 10_000;
            }
            compare(left, right, oracle(left, right));
        }

        Tuple first = row(1, point(3, 4)), second = row(2, point(0, 0));
        TupleUtils.SetValue(second, first, 2, VECTOR);
        require(second.getIntFld(1) == 2, "Copying a vector changed its neighboring integer");
        require(second.get100DVectFld(2).get(0) == 3 && second.get100DVectFld(2).get(1) == 4,
                "Vector field copy lost coordinates");
        require(TupleUtils.Equal(first, row(1, point(3, 4)), TYPES, 2), "Equal vector tuples differ");
        require(!TupleUtils.Equal(first, row(1, point(3, 5)), TYPES, 2), "Different vectors compare equal");
        require(TupleUtils.CompareTupleWithTuple(TYPES[0], first, 1, second, 1) < 0,
                "Scalar comparison behavior changed");

        Tuple vectorOnly = new Tuple();
        vectorOnly.setHdr((short) 1, new AttrType[]{VECTOR}, new short[0]);
        vectorOnly.set100DVectFld(1, new Vector100Dtype(point(0, 0)));
        require(TupleUtils.CompareTupleWithTuple(VECTOR, first, 2, vectorOnly, 1) == 5,
                "Comparison used the wrong vector field offsets");
        try {
            TupleUtils.CompareTupleWithTuple(VECTOR, first, 3, second, 2);
            throw new AssertionError("An invalid vector field was accepted");
        } catch (TupleUtilsException expected) {
            checks++;
        }

        CondExpr condition = new CondExpr();
        condition.op = new AttrOperator(AttrOperator.aopLE);
        condition.type1 = new AttrType(AttrType.attrSymbol);
        condition.operand1.symbol = new FldSpec(new RelSpec(RelSpec.outer), 2);
        condition.type2 = VECTOR;
        condition.operand2.vector = new Vector100Dtype(new int[100]);
        condition.distance = 5;
        require(PredEval.Eval(new CondExpr[]{condition, null}, first, null, TYPES, null),
                "An exact radius boundary was rejected");
        require(!PredEval.Eval(new CondExpr[]{condition, null}, row(1, point(1, 5)), null, TYPES, null),
                "Integer API rounding leaked into the exact radius predicate");
        System.out.println("PASS required vector comparison APIs, independent distance oracle, and exact predicates");
    }

    private static void checkBuffers() {
        require(SystemDefs.JavabaseBM.getNumUnpinnedBuffers() == SystemDefs.JavabaseBM.getNumBuffers(),
                "A test left pages pinned");
    }

    private static void closeDatabase() throws Exception {
        checkBuffers();
        SystemDefs.JavabaseBM.flushAllPages();
        SystemDefs.JavabaseDB.closeDB();
    }

    private static void prepare(Path database) throws Exception {
        require(GlobalConst.MINIBASE_PAGESIZE == 4096 && GlobalConst.MAX_SPACE == 4096,
                "Page storage and page arrays must both use 4096 bytes");
        new SystemDefs(database.toString(), 4096, 8, "Clock");
        Heapfile heap = new Heapfile("large_rows");
        AttrType[] types = new AttrType[20];
        Arrays.fill(types, VECTOR);
        for (int i = 0; i < 3; i++) {
            Tuple tuple = new Tuple();
            tuple.setHdr((short) types.length, types, new short[0]);
            for (int field = 1; field <= types.length; field++) {
                tuple.set100DVectFld(field, new Vector100Dtype(point(i + field, -field)));
            }
            require(tuple.getLength() > 1024, "The fixture did not exercise larger-than-1-KiB rows");
            heap.insertRecord(tuple.getTupleByteArray());
        }

        BTreeFile empty = new BTreeFile("empty_tree", AttrType.attrInteger, 4, DeleteFashion.NAIVE_DELETE);
        empty.close();
        BTreeFile tree = new BTreeFile("read_tree", AttrType.attrInteger, 4, DeleteFashion.NAIVE_DELETE);
        for (int i = 0; i < TREE_ROWS; i++) tree.insert(new IntegerKey(i), new RID(new PageId(i + 100), i % 7));
        tree.close();
        closeDatabase();
    }

    private static void checkLargeRows(Path database) throws Exception {
        new SystemDefs(database.toString(), 0, 8, "Clock");
        Heapfile heap = new Heapfile("large_rows");
        require(heap.getRecCnt() == 3, "Large rows did not persist across database reopen");
        AttrType[] types = new AttrType[20];
        Arrays.fill(types, VECTOR);
        heap.Scan scan = heap.openScan();
        Tuple tuple;
        RID rid = new RID();
        int i = 0;
        try {
            while ((tuple = scan.getNext(rid)) != null) {
                tuple.setHdr((short) types.length, types, new short[0]);
                require(tuple.get100DVectFld(20).get(0) == i + 20
                                && tuple.get100DVectFld(20).get(1) == -20,
                        "A field near the end of a 4-KiB page was corrupted");
                i++;
            }
        } finally {
            scan.closescan();
        }
        require(i == 3, "Missing a large row after reopen");
        closeDatabase();
        System.out.println("PASS 4096-byte pages and persisted rows larger than 1024 bytes");
    }

    private static void checkReadOnly(Path database) throws Exception {
        new SystemDefs(database.toString(), 0, 8, "Clock");
        PCounter.Snapshot before = PCounter.snapshot();
        BTreeFile empty = new BTreeFile("empty_tree");
        require(empty.getKeyType() == AttrType.attrInteger && empty.getMaxKeySize() == 4,
                "The newly created empty index header was not persisted");
        BTFileScan cursor = empty.new_scan(null, null);
        require(cursor.get_next() == null, "An empty tree returned an entry");
        cursor.DestroyBTreeFileScan();
        empty.close();

        BTreeFile tree = new BTreeFile("read_tree");
        cursor = tree.new_scan(null, null);
        int count = 0;
        KeyDataEntry entry;
        try {
            while ((entry = cursor.get_next()) != null) {
                require(((IntegerKey) entry.key).getKey() == count, "The B-tree root or a leaf did not persist");
                count++;
            }
        } finally {
            cursor.DestroyBTreeFileScan();
            cursor.DestroyBTreeFileScan();
            tree.close();
        }
        require(count == TREE_ROWS, "The full B-tree scan lost rows");

        tree = new BTreeFile("read_tree");
        cursor = tree.new_scan(new IntegerKey(10), new IntegerKey(12));
        for (int key = 10; key <= 12; key++) {
            entry = cursor.get_next();
            require(entry != null && ((IntegerKey) entry.key).getKey() == key, "Bounded scan returned a wrong key");
        }
        require(cursor.get_next() == null, "Bounded scan exceeded its upper key");
        cursor.DestroyBTreeFileScan();
        tree.close();

        tree = new BTreeFile("read_tree");
        cursor = tree.new_scan(null, null);
        require(cursor.get_next() != null, "Early-close fixture returned no row");
        cursor.DestroyBTreeFileScan();
        tree.close();
        closeDatabase();
        PCounter.Snapshot io = PCounter.snapshot().since(before);
        require(io.reads() > 8, "The read-only fixture did not exceed the buffer pool");
        require(io.writes() == 0, "Read-only index scans caused " + io.writes() + " page writes");
        System.out.println("PASS full, bounded, empty, and early-close B-tree scans: zero page writes");
    }

    private static void checkDelete(Path database) throws Exception {
        new SystemDefs(database.toString(), 0, 8, "Clock");
        PCounter.Snapshot before = PCounter.snapshot();
        BTreeFile tree = new BTreeFile("read_tree");
        BTFileScan cursor = tree.new_scan(null, null);
        KeyDataEntry entry;
        int count = 0;
        try {
            while ((entry = cursor.get_next()) != null) {
                require(((IntegerKey) entry.key).getKey() == count, "Scan deletion skipped or repeated a row");
                if (count == 0) cursor.delete_current();
                count++;
            }
        } finally {
            cursor.DestroyBTreeFileScan();
            tree.close();
        }
        require(count == TREE_ROWS, "Scan stopped early after deletion");
        closeDatabase();
        PCounter.Snapshot io = PCounter.snapshot().since(before);
        require(io.writes() == 1, "One-leaf deletion dirtied unrelated pages: " + io.writes() + " writes");

        new SystemDefs(database.toString(), 0, 8, "Clock");
        tree = new BTreeFile("read_tree");
        cursor = tree.new_scan(null, null);
        count = 1;
        try {
            while ((entry = cursor.get_next()) != null) {
                require(((IntegerKey) entry.key).getKey() == count, "Deletion did not persist after reopen");
                count++;
            }
        } finally {
            cursor.DestroyBTreeFileScan();
            tree.close();
        }
        require(count == TREE_ROWS, "Unexpected persisted index entry count");
        closeDatabase();
        System.out.println("PASS scan deletion persists and writes only the modified leaf");
    }

    private static void checkRootChanges(Path database) throws Exception {
        new SystemDefs(database.toString(), 0, 8, "Clock");
        BTreeFile tree = new BTreeFile("root_changes", AttrType.attrInteger, 4, DeleteFashion.FULL_DELETE);
        RID rid = new RID(new PageId(200), 0);
        tree.insert(new IntegerKey(7), rid);
        require(tree.Delete(new IntegerKey(7), rid), "Could not remove the last root entry");
        tree.close();
        closeDatabase();

        new SystemDefs(database.toString(), 0, 8, "Clock");
        tree = new BTreeFile("root_changes");
        BTFileScan cursor = tree.new_scan(null, null);
        require(cursor.get_next() == null, "Empty-root update did not persist");
        cursor.DestroyBTreeFileScan();
        tree.insert(new IntegerKey(99), rid);
        tree.close();
        closeDatabase();

        new SystemDefs(database.toString(), 0, 8, "Clock");
        tree = new BTreeFile("root_changes");
        cursor = tree.new_scan(null, null);
        KeyDataEntry entry = cursor.get_next();
        require(entry != null && ((IntegerKey) entry.key).getKey() == 99,
                "Recreated-root update did not persist");
        require(cursor.get_next() == null, "Recreated tree returned extra entries");
        cursor.DestroyBTreeFileScan();
        tree.close();
        closeDatabase();
        System.out.println("PASS index creation, root deletion, and root re-creation persist across reopen");
    }

    public static void main(String[] args) throws Exception {
        checkVectorMethods();
        Path directory = Files.createTempDirectory("minibase-vector-compatibility-");
        Path database = directory.resolve("checks.db");
        try {
            prepare(database);
            checkLargeRows(database);
            checkReadOnly(database);
            checkDelete(database);
            checkRootChanges(database);
        } finally {
            Files.deleteIfExists(database);
            Files.deleteIfExists(directory);
        }
        System.out.println("ALL COMPATIBILITY CHECKS PASSED (" + checks + " assertions)");
    }
}
