package tests;

import LSHFIndex.LSHFFile;
import btree.BTreeFile;
import btree.DeleteFashion;
import btree.IntegerKey;
import btree.KeyClass;
import btree.OrderedScalarKey;
import btree.Vector100DKey;
import global.AttrOperator;
import global.AttrType;
import global.IndexType;
import global.RID;
import global.SystemDefs;
import global.TupleOrder;
import global.Vector100Dtype;
import heap.Heapfile;
import heap.Tuple;
import iterator.CondExpr;
import iterator.FileScan;
import iterator.FldSpec;
import iterator.INLJoins;
import iterator.Iterator;
import iterator.JoinsException;
import iterator.RelSpec;
import iterator.Sort;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;
import java.util.stream.Stream;

/** Checks both shell distance joins and the join iterator's index probes. */
public final class VectorJoinTest {
    private static final AttrType[] VECTOR_SCHEMA = types(AttrType.attrInteger, AttrType.attrVector100D);
    private static final short[] NO_STRINGS = {};
    private static final FldSpec[] IDS = {field(RelSpec.outer, 1), field(RelSpec.innerRel, 1)};
    private static int checks;

    private record Result(int status, String output) {}

    private static void require(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private static AttrType[] types(int... codes) {
        AttrType[] types = new AttrType[codes.length];
        for (int i = 0; i < types.length; i++) types[i] = new AttrType(codes[i]);
        return types;
    }

    private static FldSpec field(int relation, int number) {
        return new FldSpec(new RelSpec(relation), number);
    }

    private static Vector100Dtype point(int x, int y) {
        int[] values = new int[Vector100Dtype.DIMENSIONS];
        values[0] = x;
        values[1] = y;
        return new Vector100Dtype(values);
    }

    private static String coords(int x, int y) {
        StringJoiner values = new StringJoiner(" ");
        values.add(Integer.toString(x)).add(Integer.toString(y));
        for (int i = 2; i < Vector100Dtype.DIMENSIONS; i++) values.add("0");
        return values.toString();
    }

    private static Path write(Path directory, String name, String text) throws Exception {
        return Files.writeString(directory.resolve(name), text, StandardCharsets.UTF_8);
    }

    private static String quoted(Path path) { return "\"" + path + "\""; }

    private static Result shell(Path dir, String... commands) throws Exception {
        Path script = write(dir, "shell input.txt", String.join("\n", commands) + "\n");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process process = new ProcessBuilder(java, "-Dfile.encoding=UTF-8", "-cp",
                System.getProperty("java.class.path"), "commands.DatabaseShell")
                .redirectInput(script.toFile()).redirectErrorStream(true).start();
        String text;
        try (var stream = process.getInputStream()) {
            text = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        return new Result(process.waitFor(), text);
    }

    private static List<String> query(Path dir, Path db, String right, String expression, int pages)
            throws Exception {
        Path spec = write(dir, "join request.q", expression + "\n");
        Result result = shell(dir, "open database " + quoted(db),
                "query LeftPoints " + right + " " + quoted(spec) + " " + pages,
                "close database", "exit");
        require(result.status == 0, "Shell join failed: " + result.output);
        require(result.output.contains("Page reads = ") && result.output.contains("Page writes = "),
                "Shell did not report join page transfers");
        return result.output.lines().filter(line -> line.indexOf('\t') >= 0).toList();
    }

    private static void checkPairs(List<String> rows, Set<String> expected, String message) {
        require(rows.size() == expected.size() && new HashSet<>(rows).equals(expected),
                message + " expected " + expected + " but returned " + rows);
    }

    private static void checkShell(Path dir) throws Exception {
        Path db = dir.resolve("join test.db");
        Path left = write(dir, "left.txt", "3\n1 3 4\n"
                + "2\nleft near\n" + coords(3, 4) + "\n3\nleft origin\n" + coords(0, 0)
                + "\n9\nleft far\n" + coords(8, 0) + "\n");
        Path right = write(dir, "right.txt", "3\n1 4 3\n"
                + "10\n" + coords(0, 0) + "\nright origin\n20\n" + coords(3, 4) + "\nright near\n"
                + "30\n" + coords(6, 8) + "\nright next\n40\n" + coords(-12, 0) + "\nright far\n");
        write(dir, "target, zero.txt", coords(0, 0) + "\n");
        Result loaded = shell(dir, "open database " + quoted(db),
                "batchcreate " + quoted(left) + " LeftPoints",
                "batchcreate " + quoted(right) + " RightPoints",
                "batchcreate " + quoted(right) + " NoIndex",
                "createindex LeftPoints 3 3 4", "createindex RightPoints 2 3 4",
                "close database", "exit");
        require(loaded.status == 0, "Could not load join fixture: " + loaded.output);
        Set<String> expected = Set.of("2\t10", "2\t20", "2\t30", "3\t10", "3\t20");
        String expr = "DJOIN(Range(3, \"target, zero.txt\", 5, %s, 1), 2, 5, %s, 1)";
        for (String a : List.of("N", "H")) {
            for (String b : List.of("N", "H")) {
                checkPairs(query(dir, db, "RightPoints", expr.formatted(a, b), b.equals("H") ? 6 : 4),
                        expected, "Range join differs across index options");
            }
        }
        checkPairs(query(dir, db, "NoIndex", expr.formatted("H", "H"), 4), expected,
                "Missing right index should use the heap");
        for (String option : List.of("N", "H")) {
            checkPairs(query(dir, db, "RightPoints",
                    "DJOIN(NN(3, \"target, zero.txt\", 1, " + option + ", 1), 2, 5, H, 1)", 8),
                    Set.of("3\t10", "3\t20"), "Outer top-K did not limit the join");
        }
        String zero = "[" + coords(0, 0) + "]";
        checkPairs(query(dir, db, "RightPoints",
                "DJOIN(Range(3, \"target, zero.txt\", 0, N, 3, 2), 2, 0, H, 2, 3)", 6),
                Set.of(zero + "\tleft origin\t" + zero + "\tright origin"),
                "Vector projections or zero-radius join failed");
        System.out.println("PASS Range and NN shell joins, boundary matches, index fallback, and vector projection");
    }

    private static CondExpr condition(int operator, FldSpec first, FldSpec second) {
        CondExpr condition = new CondExpr();
        condition.op = new AttrOperator(operator);
        condition.type1 = new AttrType(AttrType.attrSymbol);
        condition.type2 = new AttrType(AttrType.attrSymbol);
        condition.operand1.symbol = first;
        condition.operand2.symbol = second;
        return condition;
    }

    private static FileScan scan(String name, AttrType[] types, short[] strings) throws Exception {
        FldSpec[] fields = new FldSpec[types.length];
        for (int i = 0; i < fields.length; i++) fields[i] = field(RelSpec.outer, i + 1);
        return new FileScan(name, types, strings, (short) types.length, fields.length, fields, null);
    }

    private static RID add(Heapfile file, AttrType[] schema, short[] strings, int id, Object key)
            throws Exception {
        Tuple row = new Tuple();
        row.setHdr((short) schema.length, schema, strings);
        row.setIntFld(1, id);
        switch (schema[1].attrType) {
            case AttrType.attrInteger -> row.setIntFld(2, (Integer) key);
            case AttrType.attrReal -> row.setFloFld(2, (Float) key);
            case AttrType.attrString -> row.setStrFld(2, (String) key);
            case AttrType.attrVector100D -> row.set100DVectFld(2, (Vector100Dtype) key);
            default -> throw new AssertionError("Unexpected test type");
        }
        return file.insertRecord(row.getTupleByteArray());
    }

    private static INLJoins open(AttrType[] schema, short[] strings, Iterator left,
                                 String right, int mode, String index, CondExpr predicate,
                                 CondExpr filter, int pages) throws Exception {
        return new INLJoins(schema, schema.length, strings, schema, schema.length, strings,
                pages, left, right, new IndexType(mode), index, new CondExpr[]{predicate},
                filter == null ? null : new CondExpr[]{filter}, IDS, IDS.length);
    }

    private static List<String> drain(INLJoins join) throws Exception {
        List<String> rows = new ArrayList<>();
        try {
            Tuple row;
            while ((row = join.get_next()) != null) {
                rows.add(row.getIntFld(1) + "\t" + row.getIntFld(2));
            }
        } finally {
            join.close();
        }
        checkPins();
        return rows;
    }

    private static void checkPins() {
        require(SystemDefs.JavabaseBM.getNumUnpinnedBuffers() == 8, "Join leaked buffer pins");
    }

    private static void checkScalarJoins() throws Exception {
        AttrType[] schema = types(AttrType.attrInteger, AttrType.attrInteger);
        Heapfile left = new Heapfile("scalar_left");
        Heapfile right = new Heapfile("scalar_right");
        add(left, schema, NO_STRINGS, 1, Integer.MIN_VALUE);
        add(left, schema, NO_STRINGS, 2, Integer.MAX_VALUE);
        add(left, schema, NO_STRINGS, 3, 0);
        BTreeFile tree = new BTreeFile("scalar_native", AttrType.attrInteger, 4, DeleteFashion.NAIVE_DELETE);
        try {
            int[] values = {Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, -5, Integer.MAX_VALUE};
            for (int i = 0; i < values.length; i++) {
                RID rid = add(right, schema, NO_STRINGS, 10 + i, values[i]);
                tree.insert(new IntegerKey(values[i]), rid);
            }
        } finally {
            tree.close();
        }
        FldSpec a = field(RelSpec.outer, 2);
        FldSpec b = field(RelSpec.innerRel, 2);
        CondExpr eq = condition(AttrOperator.aopEQ, a, b);
        CondExpr filter = new CondExpr();
        filter.op = new AttrOperator(AttrOperator.aopNE);
        filter.type1 = new AttrType(AttrType.attrSymbol);
        filter.operand1.symbol = field(RelSpec.outer, 1);
        filter.type2 = new AttrType(AttrType.attrInteger);
        filter.operand2.integer = 11;
        for (int mode : new int[]{IndexType.None, IndexType.B_Index}) {
            checkPairs(drain(open(schema, NO_STRINGS, scan("scalar_left", schema, NO_STRINGS),
                            "scalar_right", mode, "scalar_native", eq, filter, 8)),
                    Set.of("1\t10", "2\t12", "2\t14"), "Scalar duplicates or right filter failed");
        }
        CondExpr gt = condition(AttrOperator.aopGT, b, a);
        Set<String> inequalities = Set.of("1\t12", "1\t13", "1\t14", "3\t12", "3\t14");
        checkPairs(drain(open(schema, NO_STRINGS, scan("scalar_left", schema, NO_STRINGS),
                        "scalar_right", IndexType.B_Index, "scalar_native", gt, null, 8)),
                inequalities, "Right-first scalar range failed");
        eq.next = condition(AttrOperator.aopLT, a, b);
        Set<String> disjunction = new HashSet<>(inequalities);
        disjunction.addAll(Set.of("1\t10", "2\t12", "2\t14"));
        checkPairs(drain(open(schema, NO_STRINGS, scan("scalar_left", schema, NO_STRINGS),
                        "scalar_right", IndexType.B_Index, "scalar_native", eq, filter, 8)),
                disjunction, "Disjunctive join lost matches");
        eq.next = null;
        INLJoins early = open(schema, NO_STRINGS, scan("scalar_left", schema, NO_STRINGS),
                "scalar_right", IndexType.B_Index, "scalar_native", eq, null, 8);
        try {
            require(early.get_next() != null, "Expected an early join result");
        } finally {
            early.close();
            early.close();
        }
        checkPins();
        INLJoins tooSmall = open(schema, NO_STRINGS, scan("scalar_left", schema, NO_STRINGS),
                "scalar_right", IndexType.B_Index, "scalar_native", eq, null, 4);
        try {
            tooSmall.get_next();
            throw new AssertionError("Exceeded the join buffer budget");
        } catch (JoinsException expected) {
            require(expected.getMessage().contains("too few buffer pages"), "Unexpected join failure");
        } finally {
            tooSmall.close();
        }
        checkPins();

        checkEncoded(AttrType.attrReal, NO_STRINGS, -0.0f, 0.0f, 1.25f);
        String prefix = "shared prefix ".repeat(3);
        checkEncoded(AttrType.attrString, new short[]{64}, prefix + "a", prefix + "a", prefix + "b");
        System.out.println("PASS scalar B+ tree joins, duplicates, filters, key encodings, and cleanup");
    }

    private static void checkEncoded(int type, short[] strings, Object leftKey, Object hit, Object miss)
            throws Exception {
        String leftName = "encoded_left_" + type;
        String rightName = "encoded_right_" + type;
        String index = "encoded_index_" + type;
        AttrType[] schema = types(AttrType.attrInteger, type);
        add(new Heapfile(leftName), schema, strings, 1, leftKey);
        Heapfile right = new Heapfile(rightName);
        BTreeFile tree = new BTreeFile(index, AttrType.attrString, 24, DeleteFashion.NAIVE_DELETE);
        try {
            for (Object value : List.of(hit, miss)) {
                KeyClass key = OrderedScalarKey.encode(type, value, 24);
                tree.insert(key, add(right, schema, strings, value.equals(hit) ? 10 : 20, value));
            }
        } finally {
            tree.close();
        }
        CondExpr eq = condition(AttrOperator.aopEQ, field(RelSpec.outer, 2), field(RelSpec.innerRel, 2));
        checkPairs(drain(open(schema, strings, scan(leftName, schema, strings),
                        rightName, IndexType.B_Index, index, eq, null, 8)),
                Set.of("1\t10"), "Encoded scalar key or exact recheck failed");
    }

    private static void checkSortPipeline() throws Exception {
        Heapfile left = new Heapfile("sort_join_left");
        Heapfile right = new Heapfile("sort_join_right");
        LSHFFile forest = new LSHFFile("sort_join_index", 4, 3);
        for (int i = 0; i < 96; i++) add(left, VECTOR_SCHEMA, NO_STRINGS, i, point(i, 0));
        Set<String> expected = new HashSet<>();
        for (int i = 0; i < 10; i++) {
            Vector100Dtype vector = point(i * 5, 0);
            RID rid = add(right, VECTOR_SCHEMA, NO_STRINGS, 100 + i, vector);
            forest.insert(new Vector100DKey(vector), rid);
            expected.add((i * 5) + "\t" + (100 + i));
        }
        Sort sorted = new Sort(VECTOR_SCHEMA, (short) 2, NO_STRINGS,
                scan("sort_join_left", VECTOR_SCHEMA, NO_STRINGS),
                2, new TupleOrder(TupleOrder.Ascending), 200, 8, point(0, 0), 0);
        CondExpr eq = condition(AttrOperator.aopLE, field(RelSpec.outer, 2), field(RelSpec.innerRel, 2));
        eq.distance = 0;
        checkPairs(drain(open(VECTOR_SCHEMA, NO_STRINGS, sorted, "sort_join_right",
                        IndexType.LSHFIndex, "sort_join_index", eq, null, 8)),
                expected, "Spilled outer sort and indexed inner join differed from the expected pairs");
        require(sorted.getVectorSortStats().mergePasses > 1, "Outer sort did not exercise multiple merge passes");
        System.out.println("PASS multi-pass outer sort and indexed join share eight buffer pages");
    }

    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("minibase join ");
        try {
            checkShell(directory);
            new SystemDefs(directory.resolve("iterator.db").toString(), 3000, 8, "Clock");
            try {
                checkScalarJoins();
                checkSortPipeline();
            } finally {
                try {
                    SystemDefs.JavabaseBM.flushAllPages();
                } finally {
                    SystemDefs.JavabaseDB.closeDB();
                }
            }
        } finally {
            try (Stream<Path> files = Files.walk(directory)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
        System.out.println("ALL JOIN CHECKS PASSED (" + checks + " assertions)");
    }
}
