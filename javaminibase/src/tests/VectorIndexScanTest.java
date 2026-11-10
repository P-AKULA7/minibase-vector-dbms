package tests;

import LSHFIndex.LSHFFile;
import btree.Vector100DKey;
import diskmgr.InvalidPageNumberException;
import diskmgr.PCounter;
import diskmgr.Page;
import global.AttrOperator;
import global.AttrType;
import global.IndexType;
import global.PageId;
import global.RID;
import global.SystemDefs;
import global.Vector100Dtype;
import heap.Heapfile;
import heap.Tuple;
import index.IndexException;
import index.NNIndexScan;
import index.RSIndexScan;
import iterator.CondExpr;
import iterator.FldSpec;
import iterator.Iterator;
import iterator.RelSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/** Indexed tuple queries and actual MiniBase disk-manager page transfers. */
public final class VectorIndexScanTest {
    private static final IndexType INDEX_TYPE = new IndexType(IndexType.LSHFIndex);
    private static final String TABLE = "scan_test_rows";
    private static final String INDEX = "scan_test_forest";
    private static final int VECTOR_FIELD = 5;
    private static final Vector100Dtype ZERO = point(0, 0);
    private static final Vector100Dtype OTHER = point(123, 321);
    private static final AttrType[] TYPES = {
        new AttrType(AttrType.attrInteger),
        new AttrType(AttrType.attrString),
        new AttrType(AttrType.attrVector100D),
        new AttrType(AttrType.attrReal),
        new AttrType(AttrType.attrVector100D)
    };
    private static final short[] STRINGS = {24};
    private static final FldSpec[] OUTPUT = { field(2), field(5), field(1), field(4) };
    private static int checks;

    private record Row(int id, Vector100Dtype vector, RID rid) {}

    private static Vector100Dtype point(int x, int y) {
        int[] coords = new int[100];
        coords[0] = x;
        coords[1] = y;
        return new Vector100Dtype(coords);
    }

    private static FldSpec field(int offset) {
        return new FldSpec(new RelSpec(RelSpec.outer), offset);
    }

    private static void require(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private static void checkBuffers() {
        require(SystemDefs.JavabaseBM.getNumUnpinnedBuffers() == SystemDefs.JavabaseBM.getNumBuffers(),
                "Scan left pages pinned");
    }

    private static Tuple tuple(int id, Vector100Dtype vector) throws Exception {
        Tuple row = new Tuple();
        row.setHdr((short) TYPES.length, TYPES, STRINGS);
        row.setIntFld(1, id);
        row.setStrFld(2, "row-" + id);
        row.set100DVectFld(3, id == 100 ? point(124, 321) : OTHER);
        row.setFloFld(4, id + 0.25f);
        row.set100DVectFld(VECTOR_FIELD, vector);
        return row;
    }

    private static Row insert(Heapfile table, LSHFFile forest, int id, Vector100Dtype vector)
            throws Exception {
        RID rid = table.insertRecord(tuple(id, vector).getTupleByteArray());
        forest.insert(new Vector100DKey(vector), rid);
        return new Row(id, vector, rid);
    }

    private static List<Row> load() throws Exception {
        Heapfile table = new Heapfile(TABLE);
        LSHFFile forest = new LSHFFile(INDEX, 4, 3);
        List<Row> rows = new ArrayList<>();
        rows.add(insert(table, forest, 900, point(3, 4)));
        rows.add(insert(table, forest, 100, ZERO));
        rows.add(insert(table, forest, 71, point(1, 1)));
        rows.add(insert(table, forest, 91, point(4, 4)));
        for (int i = 0; i < 50; i++) rows.add(insert(table, forest, 1000 + i, point(6 + i, 0)));
        rows.add(insert(table, forest, 33, point(-3, 4)));

        Random random = new Random(157);
        for (int i = 0; i < 240; i++) {
            int[] values = new int[100];
            for (int d = 0; d < values.length; d++) values[d] = random.nextInt(20_001) - 10_000;
            rows.add(insert(table, forest, 2000 + i, new Vector100Dtype(values)));
        }
        rows.add(insert(table, forest, 5010, point(8500, 8500)));
        rows.add(insert(table, forest, 5003, point(-8500, -8500)));
        checkBuffers();
        return rows;
    }

    private static CondExpr idCondition(int operator, int value) {
        CondExpr condition = new CondExpr();
        condition.op = new AttrOperator(operator);
        condition.type1 = new AttrType(AttrType.attrSymbol);
        condition.operand1.symbol = field(1);
        condition.type2 = new AttrType(AttrType.attrInteger);
        condition.operand2.integer = value;
        return condition;
    }

    private static CondExpr otherVectorCondition() {
        CondExpr condition = new CondExpr();
        condition.op = new AttrOperator(AttrOperator.aopEQ);
        condition.type1 = new AttrType(AttrType.attrSymbol);
        condition.operand1.symbol = field(3);
        condition.type2 = new AttrType(AttrType.attrVector100D);
        condition.operand2.vector = OTHER;
        condition.distance = 0;
        return condition;
    }

    private static RSIndexScan range(CondExpr[] filters, int distance) throws IndexException {
        return new RSIndexScan(INDEX_TYPE, TABLE, INDEX, TYPES, STRINGS, TYPES.length,
                OUTPUT.length, OUTPUT, filters, VECTOR_FIELD, ZERO, distance);
    }

    private static NNIndexScan nearest(CondExpr[] filters, int k) throws IndexException {
        return new NNIndexScan(INDEX_TYPE, TABLE, INDEX, TYPES, STRINGS, TYPES.length,
                OUTPUT.length, OUTPUT, filters, VECTOR_FIELD, ZERO, k);
    }

    private static List<Integer> collect(Iterator scan, Map<Integer, Row> expected) throws Exception {
        List<Integer> ids = new ArrayList<>();
        try {
            Tuple row;
            while ((row = scan.get_next()) != null) {
                require(row.noOfFlds() == OUTPUT.length, "Incorrect projection width");
                int id = row.getIntFld(3);
                Row original = expected.get(id);
                require(original != null, "Unknown projected ID");
                require(row.getStrFld(1).equals("row-" + id), "String projection changed");
                require(row.get100DVectFld(2).squaredDistanceTo(original.vector) == 0,
                        "Vector projection changed");
                require(row.getFloFld(4) == id + 0.25f, "Real projection changed");
                ids.add(id);
            }
            require(scan.get_next() == null, "Exhausted scan returned another tuple");
        } finally {
            scan.close();
        }
        checkBuffers();
        return ids;
    }

    private static void checkQueries(List<Row> rows) throws Exception {
        Map<Integer, Row> byId = new HashMap<>();
        for (Row row : rows) byId.put(row.id, row);
        PCounter.Snapshot before = PCounter.snapshot();
        CondExpr[] rangeFilters = {
            idCondition(AttrOperator.aopLE, 100), otherVectorCondition(), null
        };
        List<Integer> hits = collect(range(rangeFilters, 5), byId);
        require(hits.size() == 2 && new HashSet<>(hits).equals(Set.of(33, 71)),
                "Range filter or inclusive radius failed");
        System.out.println("PASS inclusive range, row predicates, and reordered mixed-field projection");

        NNIndexScan selective = nearest(null, 3);
        require(collect(selective, byId).equals(List.of(100, 71, 33)),
                "Indexed top three should break the distance tie by row ID");
        require(selective.getCandidateStats().prefixDepth() > 0
                        && selective.getCandidateStats().acceptedCount() < rows.size(),
                "Nearest-neighbor scan did not narrow its candidate set");
        System.out.println("PASS selective top 3 and record-ID tie-breaking");

        CondExpr[] distantOnly = {idCondition(AttrOperator.aopGE, 5000), null};
        for (int k : new int[]{0, 2, 10}) {
            NNIndexScan filtered = nearest(distantOnly, k);
            require(collect(filtered, byId).equals(List.of(5003, 5010)),
                    "Rejected rows consumed the limit for K=" + k);
            require(filtered.getCandidateStats().acceptedCount() == 2
                            && filtered.getCandidateStats().prefixDepth() == 0,
                    "Filtered NN should reach a full layer when fewer candidates qualify");
        }
        List<Integer> exact = rows.stream().sorted(Comparator
                        .comparingLong((Row row) -> ZERO.squaredDistanceTo(row.vector))
                        .thenComparingInt(Row::id))
                .map(Row::id).toList();
        require(collect(nearest(null, 0), byId).equals(exact), "K=0 differs from exact full ordering");
        require(collect(nearest(new CondExpr[]{idCondition(AttrOperator.aopLT, 0), null}, 3), byId)
                        .isEmpty(),
                "Expected no result when every candidate is filtered out");
        System.out.println("PASS filters before K, fewer than K matches, and exact K=0 ordering");

        RSIndexScan earlyRange = range(null, 5);
        require(earlyRange.get_next() != null, "Expected an early range hit");
        earlyRange.close();
        earlyRange.close();
        NNIndexScan earlyNN = nearest(null, 2);
        require(earlyNN.get_next() != null, "Expected an early NN result");
        earlyNN.close();
        earlyNN.close();
        NNIndexScan unopened = nearest(null, 1);
        unopened.close();
        require(unopened.get_next() == null, "Closed NN scan started a search");
        checkBuffers();
        PCounter.Snapshot measured = PCounter.snapshot().since(before);
        require(measured.reads() > 0 && measured.writes() > 0, "Missing query page transfers");
        System.out.println("PASS early close and measured query reads/writes");
    }

    private static void checkStaleEntries() throws Exception {
        String tableName = "scan_stale_rows";
        String indexName = "scan_stale_forest";
        Heapfile table = new Heapfile(tableName);
        LSHFFile forest = new LSHFFile(indexName, 2, 2);
        Row removed = insert(table, forest, 6010, ZERO);
        Row changed = insert(table, forest, 6020, point(3, 4));
        require(removed.rid.pageNo.pid == changed.rid.pageNo.pid, "Fixture needs two rows on a page");
        require(table.deleteRecord(removed.rid), "Could not delete test row");

        RSIndexScan range = new RSIndexScan(INDEX_TYPE, tableName, indexName, TYPES, STRINGS,
                TYPES.length, OUTPUT.length, OUTPUT, null, VECTOR_FIELD, ZERO, 0);
        expectReadFailure(range);
        require(forest.Delete(new Vector100DKey(removed.vector), removed.rid), "Could not remove stale RID");
        require(table.updateRecord(changed.rid, tuple(changed.id, point(4, 4))), "Could not modify row");
        NNIndexScan nn = new NNIndexScan(INDEX_TYPE, tableName, indexName, TYPES, STRINGS,
                TYPES.length, OUTPUT.length, OUTPUT, null, VECTOR_FIELD, ZERO, 1);
        expectReadFailure(nn);

        try {
            new RSIndexScan(INDEX_TYPE, "scan_missing", INDEX, TYPES, STRINGS, TYPES.length,
                    OUTPUT.length, OUTPUT, null, VECTOR_FIELD, ZERO, 5);
            throw new AssertionError("Missing relation was accepted");
        } catch (IndexException expected) {
            require(SystemDefs.JavabaseDB.get_file_entry("scan_missing") == null,
                    "Opening a scan created a missing relation");
        }
        checkBuffers();
        System.out.println("PASS stale RIDs, mismatched vectors, and missing relation cleanup");
    }

    private static void expectReadFailure(Iterator scan) throws Exception {
        try {
            scan.get_next();
            throw new AssertionError("Stale index entry should fail");
        } catch (IndexException expected) {
            require(scan.get_next() == null, "Failed scan was still open");
        } finally {
            scan.close();
        }
        checkBuffers();
    }

    private static void checkDiskTransfers(Row last) throws Exception {
        PCounter.initialize();
        PageId header = new PageId(0);
        Page page = new Page();
        SystemDefs.JavabaseBM.pinPage(header, page, false);
        SystemDefs.JavabaseBM.unpinPage(header, false);
        require(PCounter.snapshot().equals(new PCounter.Snapshot(0, 0)), "A buffer hit counted as a read");

        Heapfile table = new Heapfile(TABLE);
        PCounter.Snapshot before = PCounter.snapshot();
        require(table.getRecord(last.rid) != null, "Could not fetch late heap row");
        PCounter.Snapshot lookup = PCounter.snapshot().since(before);
        require(lookup.reads() > 0 && lookup.reads() <= 5,
                "RID lookup read unrelated data pages: " + lookup.reads());

        before = PCounter.snapshot();
        SystemDefs.JavabaseDB.read_page(header, page);
        SystemDefs.JavabaseDB.write_page(header, page);
        require(PCounter.snapshot().since(before).equals(new PCounter.Snapshot(1, 1)),
                "Each successful database page transfer should count once");
        before = PCounter.snapshot();
        try {
            SystemDefs.JavabaseDB.read_page(new PageId(-1), page);
            throw new AssertionError("Invalid page read succeeded");
        } catch (InvalidPageNumberException expected) {
            require(PCounter.snapshot().equals(before), "Failed read incremented counters");
        }
        PCounter.initialize();
        require(PCounter.snapshot().equals(new PCounter.Snapshot(0, 0)), "Counter reset failed");
        checkBuffers();
        System.out.println("PASS page counters, cached page hit, and late RID lookup (" + lookup.reads() + " reads)");
    }

    private static void closeDatabase() throws Exception {
        try {
            SystemDefs.JavabaseBM.flushAllPages();
        } finally {
            SystemDefs.JavabaseDB.closeDB();
        }
    }

    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("minibase-index-scan-");
        Path db = directory.resolve("test.db");
        try {
            List<Row> rows;
            new SystemDefs(db.toString(), 30_000, 8, "Clock");
            try {
                rows = load();
                checkQueries(rows);
                checkStaleEntries();
            } finally {
                closeDatabase();
            }
            new SystemDefs(db.toString(), 0, 12, "Clock");
            try {
                checkDiskTransfers(rows.get(rows.size() - 1));
            } finally {
                closeDatabase();
            }
        } finally {
            Files.deleteIfExists(db);
            Files.deleteIfExists(directory);
        }
        System.out.println("ALL VECTOR INDEX SCAN CHECKS PASSED (" + checks + " assertions)");
    }
}
