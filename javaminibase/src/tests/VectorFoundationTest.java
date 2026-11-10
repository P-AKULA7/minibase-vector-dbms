
package tests;

import global.AttrOperator;
import global.AttrType;
import global.Convert;
import global.RID;
import global.SystemDefs;
import global.Vector100Dtype;
import heap.Heapfile;
import heap.Tuple;
import iterator.CondExpr;
import iterator.FileScan;
import iterator.FldSpec;
import iterator.PredEval;
import iterator.RelSpec;
import iterator.TupleUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * javac -d ../baseline-classes -classpath ../baseline-classes -sourcepath . tests/VectorFoundationTest.java
 * java -cp ../baseline-classes tests.VectorFoundationTest
 *
 * Each run creates and removes its own temporary database.
 */
public final class VectorFoundationTest {
    private static final AttrType[] SCHEMA = {
        new AttrType(AttrType.attrInteger),
        new AttrType(AttrType.attrVector100D)
    };

    private static int checks;

    public static void main(String[] args) throws Exception {
        checkValuesAndBytes();
        System.out.println("PASS vector validation and byte conversion");

        checkTupleLayout();
        System.out.println("PASS tuple layout and field access");

        checkDistances();
        System.out.println("PASS distance calculations and ordering");

        checkPredicates();
        System.out.println("PASS vector comparison operators");

        checkStoredRows();
        System.out.println("PASS heap storage, range scans, and vector projection");
        System.out.println("ALL FOUNDATION CHECKS PASSED (" + checks + " assertions)");
    }

    private static void require(boolean condition, String message) {
        checks++;
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static Vector100Dtype vector(int first, int second) {
        int[] coordinates = new int[100];
        coordinates[0] = first;
        coordinates[1] = second;
        return new Vector100Dtype(coordinates);
    }

    private static Tuple row(int id, Vector100Dtype vector) throws Exception {
        Tuple result = new Tuple();
        result.setHdr((short) 2, SCHEMA, new short[0]);
        result.setIntFld(1, id);
        result.set100DVectFld(2, vector);
        return result;
    }

    private static void checkValuesAndBytes() throws Exception {
        int[] coordinates = new int[100];
        coordinates[0] = -10_000;
        coordinates[1] = 3;
        coordinates[99] = 10_000;
        Vector100Dtype original = new Vector100Dtype(coordinates);

        coordinates[0] = 0;
        require(original.get(0) == -10_000, "Vector must copy the constructor input");

        byte[] bytes = new byte[204];
        Convert.setIntValue(42, 0, bytes);
        Convert.set100DVectorValue(original, 4, bytes);
        Vector100Dtype decoded = Convert.get100DVectorValue(4, bytes);
        require(Convert.getIntValue(0, bytes) == 42, "Vector write changed the earlier integer");
        for (int i = 0; i < 100; i++) {
            require(decoded.get(i) == original.get(i), "Byte conversion changed coordinate " + i);
        }

        boolean rejectedLength = false;
        try {
            new Vector100Dtype(new int[99]);
        } catch (IllegalArgumentException expected) {
            rejectedLength = true;
        }
        require(rejectedLength, "A 99-coordinate vector must be rejected");

        boolean rejectedRange = false;
        coordinates[0] = 10_001;
        try {
            new Vector100Dtype(coordinates);
        } catch (IllegalArgumentException expected) {
            rejectedRange = true;
        }
        require(rejectedRange, "Coordinate 10001 must be rejected");
    }

    private static void checkTupleLayout() throws Exception {
        Tuple original = row(42, vector(3, -4));
        require(Arrays.equals(original.copyFldOffset(), new short[]{8, 12, 212}),
                "Integer/vector offsets should be [8, 12, 212]");
        require(original.getIntFld(1) == 42, "Integer field changed");
        require(original.get100DVectFld(2).get(1) == -4, "Vector getter lost a negative coordinate");

        Tuple reversed = new Tuple();
        AttrType[] reverseSchema = {SCHEMA[1], SCHEMA[0]};
        reversed.setHdr((short) 2, reverseSchema, new short[0]);
        reversed.set100DVectFld(1, vector(6, 8));
        reversed.setIntFld(2, 99);
        require(Arrays.equals(reversed.copyFldOffset(), new short[]{8, 208, 212}),
                "Vector/integer offsets should be [8, 208, 212]");
        require(reversed.getIntFld(2) == 99, "Vector write changed the following integer");
    }

    private static void checkDistances() throws Exception {
        Vector100Dtype zero = vector(0, 0);
        require(vector(3, -4).squaredDistanceTo(zero) == 25, "Expected squared distance 25");

        int[] low = new int[100];
        int[] high = new int[100];
        Arrays.fill(low, -10_000);
        Arrays.fill(high, 10_000);
        require(new Vector100Dtype(low).squaredDistanceTo(new Vector100Dtype(high)) == 40_000_000_000L,
                "Distance sum overflowed or used a narrow integer type");

        Tuple first = row(1, vector(3, -4));
        Tuple second = row(2, vector(6, 8));
        require(TupleUtils.CompareTupleDistances(first, 2, second, 2, zero) == -1,
                "First vector should be closer to zero");
        require(TupleUtils.CompareTupleDistances(first, 2, second, 2, vector(6, 8)) == 1,
                "Second vector should be closer to the changed target");
        require(TupleUtils.CompareTupleDistances(first, 2, first, 2, zero) == 0,
                "Equal distances should compare as zero");
    }

    private static CondExpr rangeCondition(int radius) {
        CondExpr condition = new CondExpr();
        condition.op = new AttrOperator(AttrOperator.aopLE);
        condition.type1 = new AttrType(AttrType.attrSymbol);
        condition.operand1.symbol = new FldSpec(new RelSpec(RelSpec.outer), 2);
        condition.type2 = new AttrType(AttrType.attrVector100D);
        condition.operand2.vector = vector(0, 0);
        condition.distance = radius;
        return condition;
    }

    private static void checkPredicates() throws Exception {
        Tuple fiveAway = row(1, vector(3, -4));
        CondExpr condition = rangeCondition(5);
        int[] operators = {
            AttrOperator.aopEQ, AttrOperator.aopLT, AttrOperator.aopGT,
            AttrOperator.aopNE, AttrOperator.aopLE, AttrOperator.aopGE
        };
        boolean[] expected = {true, false, false, false, true, true};
        for (int i = 0; i < operators.length; i++) {
            condition.op = new AttrOperator(operators[i]);
            boolean actual = PredEval.Eval(new CondExpr[]{condition, null}, fiveAway, null, SCHEMA, null);
            require(actual == expected[i], "Wrong result for operator " + operators[i]);
        }

        condition = rangeCondition(5);
        require(!PredEval.Eval(new CondExpr[]{condition, null}, row(2, vector(1, 5)), null, SCHEMA, null),
                "Distance sqrt(26) must fall outside radius 5");
    }

    private static void checkStoredRows() throws Exception {
        Path directory = Files.createTempDirectory("minibase-vector-foundation-");
        Path database = directory.resolve("checks.db");
        new SystemDefs(database.toString(), 100, 20, "Clock");

        try {
            Heapfile records = new Heapfile("vectors");
            int[][] examples = {{0, 0}, {3, -4}, {6, 8}, {0, 0}, {1, 5}};
            for (int i = 0; i < examples.length; i++) {
                Tuple original = row(i + 1, vector(examples[i][0], examples[i][1]));
                RID rid = records.insertRecord(original.getTupleByteArray());
                Tuple loaded = records.getRecord(rid);
                loaded.setHdr((short) 2, SCHEMA, new short[0]);
                require(loaded.getIntFld(1) == i + 1, "RID lookup returned the wrong ID");
                require(loaded.get100DVectFld(2).get(1) == examples[i][1],
                        "RID lookup changed vector data");
            }

            checkRange(0, Set.of(1, 4), examples);
            checkRange(5, Set.of(1, 2, 4), examples);
            checkRange(10, Set.of(1, 2, 3, 4, 5), examples);
        } finally {
            try {
                SystemDefs.JavabaseBM.flushAllPages();
            } finally {
                SystemDefs.JavabaseDB.closeDB();
            }
            Files.deleteIfExists(database);
            Files.deleteIfExists(directory);
        }
    }

    private static void checkRange(int radius, Set<Integer> expected, int[][] examples) throws Exception {
        FldSpec[] output = {
            new FldSpec(new RelSpec(RelSpec.outer), 1),
            new FldSpec(new RelSpec(RelSpec.outer), 2)
        };
        FileScan scan = new FileScan("vectors", SCHEMA, new short[0], (short) 2, 2,
                output, new CondExpr[]{rangeCondition(radius), null});
        Set<Integer> actual = new HashSet<>();

        try {
            Tuple match;
            while ((match = scan.get_next()) != null) {
                int id = match.getIntFld(1);
                require(id >= 1 && id <= examples.length, "Scan returned an unknown ID");
                require(actual.add(id), "Scan returned a row twice");
                Vector100Dtype result = match.get100DVectFld(2);
                require(result.get(0) == examples[id - 1][0], "Projection changed coordinate 0");
                require(result.get(1) == examples[id - 1][1], "Projection changed coordinate 1");
            }
        } finally {
            scan.close();
        }

        require(actual.equals(expected), "Wrong IDs for radius " + radius + ": " + actual);
        require(SystemDefs.JavabaseBM.getNumUnpinnedBuffers() == SystemDefs.JavabaseBM.getNumBuffers(),
                "A completed scan left a page pinned");
    }
}



