package tests;

import global.AttrType;
import global.SystemDefs;
import global.TupleOrder;
import global.Vector100Dtype;
import heap.Heapfile;
import heap.Tuple;
import iterator.FileScan;
import iterator.FldSpec;
import iterator.RelSpec;
import iterator.Sort;
import iterator.SortException;
import iterator.VectorSort;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/** Independent exact-result and cleanup checks for the extended Sort constructor. */
public final class VectorTopKTest {
    private static final AttrType[] SCHEMA = {
        new AttrType(AttrType.attrInteger), new AttrType(AttrType.attrVector100D)
    };
    private static final FldSpec[] OUTPUT = {
        new FldSpec(new RelSpec(RelSpec.outer), 1),
        new FldSpec(new RelSpec(RelSpec.outer), 2)
    };
    private static int checks;
    private static int tableNumber;

    private static final class Example {
        final int id;
        final int[] coordinates;
        Example(int id, int[] coordinates) {
            this.id = id;
            this.coordinates = coordinates.clone();
        }
    }

    private static void require(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private static Example example(int id, int first, int second) {
        int[] coordinates = new int[100];
        coordinates[0] = first;
        coordinates[1] = second;
        return new Example(id, coordinates);
    }

    private static BigInteger squaredDistance(Example row, int[] target) {
        BigInteger sum = BigInteger.ZERO;
        for (int i = 0; i < 100; i++) {
            BigInteger difference = BigInteger.valueOf(row.coordinates[i])
                    .subtract(BigInteger.valueOf(target[i]));
            sum = sum.add(difference.multiply(difference));
        }
        return sum;
    }

    private static String load(List<Example> examples) throws Exception {
        String name = "topk_rows_" + tableNumber++;
        Heapfile rows = new Heapfile(name);
        for (Example example : examples) {
            Tuple tuple = new Tuple();
            tuple.setHdr((short) 2, SCHEMA, new short[0]);
            tuple.setIntFld(1, example.id);
            tuple.set100DVectFld(2, new Vector100Dtype(example.coordinates));
            rows.insertRecord(tuple.getTupleByteArray());
        }
        return name;
    }

    private static FileScan input(String table) throws Exception {
        return new FileScan(table, SCHEMA, new short[0], (short) 2, 2, OUTPUT, null);
    }

    private static VectorSort.Stats checkQuery(String table, List<Example> examples,
                                               int[] target, int k, int pages,
                                               boolean descending) throws Exception {
        List<Example> expected = new ArrayList<>(examples);
        Comparator<Example> byDistance = Comparator.comparing(row -> squaredDistance(row, target));
        if (descending) byDistance = byDistance.reversed();
        expected.sort(byDistance.thenComparingInt(row -> row.id));
        int expectedCount = k == 0 ? expected.size() : Math.min(k, expected.size());

        FileScan source = input(table);
        Sort sorted;
        try {
            sorted = new Sort(SCHEMA, (short) 2, new short[0], source, 2,
                    new TupleOrder(descending ? TupleOrder.Descending : TupleOrder.Ascending),
                    200, pages, new Vector100Dtype(target), k);
        } catch (Exception error) {
            source.close();
            throw error;
        }

        try {
            for (int i = 0; i < expectedCount; i++) {
                Tuple actual = sorted.get_next();
                require(actual != null, "Missing sorted row " + i);
                Example correct = expected.get(i);
                require(actual.getIntFld(1) == correct.id, "Wrong ID at sorted position " + i);
                Vector100Dtype vector = actual.get100DVectFld(2);
                for (int d = 0; d < 100; d++) {
                    require(vector.get(d) == correct.coordinates[d], "Changed coordinate at sorted position " + i);
                }
            }
            require(sorted.get_next() == null, "Returned too many rows");
            require(sorted.get_next() == null, "End of stream should stay at end");
        } finally {
            sorted.close();
            sorted.close();
        }
        require(SystemDefs.JavabaseBM.getNumUnpinnedBuffers() == SystemDefs.JavabaseBM.getNumBuffers(),
                "Sort leaked pinned pages");
        return sorted.getVectorSortStats();
    }

    private static void checkSmallCases(int pages) throws Exception {
        List<Example> examples = Arrays.asList(
                example(30, 6, 8), example(20, 3, -4), example(10, 0, 0));
        String table = load(examples);
        for (int k : new int[]{0, 1, 2, 20}) {
            checkQuery(table, examples, new int[100], k, pages, false);
        }
        int[] target = new int[100];
        target[0] = 6;
        target[1] = 8;
        checkQuery(table, examples, target, 0, pages, false);
        checkQuery(table, examples, target, 2, pages, true);

        List<Example> ties = Arrays.asList(
                example(5, 3, 4), example(-7, -3, 4),
                example(5, 3, -4), example(-2, -3, -4));
        checkQuery(load(ties), ties, new int[100], 0, pages, false);
        checkQuery(load(ties), ties, new int[100], 0, pages, true);
        List<Example> tiedRuns = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            int first = (i / 3) % 2 == 0 ? 3 : -3;
            int second = (i / 6) % 2 == 0 ? 4 : -4;
            tiedRuns.add(example(i % 3 - 1, first, second));
        }
        checkQuery(load(tiedRuns), tiedRuns, new int[100], 0, pages, false);
        checkQuery(load(Collections.emptyList()), Collections.emptyList(), new int[100], 0, pages, false);
        System.out.println("PASS K values, changed targets, descending order, ties, and empty input");
    }

    private static void checkMixedSchema(int pages) throws Exception {
        AttrType[] schema = {
            new AttrType(AttrType.attrString), new AttrType(AttrType.attrVector100D),
            new AttrType(AttrType.attrReal)
        };
        short[] strings = {16};
        FldSpec[] fields = {
            new FldSpec(new RelSpec(RelSpec.outer), 1),
            new FldSpec(new RelSpec(RelSpec.outer), 2),
            new FldSpec(new RelSpec(RelSpec.outer), 3)
        };
        String table = "topk_rows_" + tableNumber++;
        Heapfile file = new Heapfile(table);
        String[] labels = {"first", "second", "closer"};
        Example[] examples = {example(0, 3, 4), example(0, -3, 4), example(0, 1, 0)};
        for (int i = 0; i < labels.length; i++) {
            Tuple row = new Tuple();
            row.setHdr((short) 3, schema, strings);
            row.setStrFld(1, labels[i]);
            row.set100DVectFld(2, new Vector100Dtype(examples[i].coordinates));
            row.setFloFld(3, i + 0.5f);
            file.insertRecord(row.getTupleByteArray());
        }
        FileScan source = new FileScan(table, schema, strings, (short) 3, 3, fields, null);
        Sort sorted = new Sort(schema, (short) 3, strings, source, 2,
                new TupleOrder(TupleOrder.Ascending), 200, pages,
                new Vector100Dtype(new int[100]), 0);
        try {
            for (int index : new int[]{2, 0, 1}) {
                Tuple actual = sorted.get_next();
                require(actual != null, "Missing mixed-schema result");
                require(actual.getStrFld(1).equals(labels[index]), "String or input-order tie changed");
                require(actual.getFloFld(3) == index + 0.5f, "Float field changed during sort");
                require(actual.get100DVectFld(2).get(0) == examples[index].coordinates[0],
                        "Mixed-schema vector changed during sort");
            }
            require(sorted.get_next() == null, "Extra mixed-schema result");
        } finally {
            sorted.close();
        }
        require(SystemDefs.JavabaseBM.getNumUnpinnedBuffers() == pages,
                "Mixed-schema sort leaked pages");
    }

    private static void checkLargeCase(int pages) throws Exception {
        List<Example> examples = new ArrayList<>();
        Random random = new Random(510);
        for (int i = 0; i < 1200; i++) {
            int[] coordinates = new int[100];
            for (int d = 0; d < 100; d++) coordinates[d] = random.nextInt(20_001) - 10_000;
            examples.add(new Example(1200 - i, coordinates));
        }
        String table = load(examples);
        int[] target = new int[100];
        Arrays.fill(target, 10_000);
        VectorSort.Stats stats = checkQuery(table, examples, target, 0, pages, false);
        require(stats.initialRuns > stats.mergeFanIn, "Input did not exercise additional merge passes");
        require(stats.mergePasses > 1, "Multiple merge passes were not exercised");
        checkQuery(table, examples, target, 17, pages, true);
        System.out.println("PASS 1200-row oracle comparison with B=" + pages
                + ", initialRuns=" + stats.initialRuns + ", mergePasses=" + stats.mergePasses);
    }

    private static void checkCleanupAndFailure(int pages) throws Exception {
        List<Example> examples = new ArrayList<>();
        for (int i = 0; i < 40; i++) examples.add(example(i, i, -i));
        String table = load(examples);

        Sort unstarted = new Sort(SCHEMA, (short) 2, new short[0], input(table), 2,
                new TupleOrder(TupleOrder.Ascending), 200, pages, new Vector100Dtype(new int[100]), 5);
        unstarted.close();
        require(unstarted.get_next() == null, "Closed unstarted sort should return no rows");
        require(SystemDefs.JavabaseBM.getNumUnpinnedBuffers() == pages, "Unstarted close leaked input pages");

        FileScan validInput = input(table);
        boolean[] closed = {false};
        iterator.Iterator failingInput = new iterator.Iterator() {
            int read;
            public Tuple get_next() throws Exception {
                if (++read == 30) throw new IOException("injected input failure");
                return validInput.get_next();
            }
            public void close() {
                validInput.close();
                closed[0] = true;
            }
        };
        Sort failing = new Sort(SCHEMA, (short) 2, new short[0], failingInput, 2,
                new TupleOrder(TupleOrder.Ascending), 200, pages, new Vector100Dtype(new int[100]), 5);
        boolean failed = false;
        try {
            failing.get_next();
        } catch (IOException expected) {
            failed = true;
        } finally {
            failing.close();
        }
        require(failed && closed[0], "Input failure was not propagated/closed");
        require(SystemDefs.JavabaseBM.getNumUnpinnedBuffers() == pages, "Failed sort leaked pages");

        FileScan invalidInput = input(table);
        boolean rejected = false;
        try {
            new Sort(SCHEMA, (short) 2, new short[0], invalidInput, 2,
                    new TupleOrder(TupleOrder.Ascending), 200, pages, new Vector100Dtype(new int[100]), -1);
        } catch (SortException expected) {
            rejected = true;
        } finally {
            invalidInput.close();
        }
        require(rejected, "Negative K was accepted");
        checkQuery(table, examples, new int[100], 3, pages, false);
        System.out.println("PASS early close, repeated close, input failure, and subsequent query");
    }

    public static void main(String[] args) throws Exception {
        for (int pages : new int[]{8, 12}) {
            Path directory = Files.createTempDirectory("minibase-vector-topk-");
            Path database = directory.resolve("test.db");
            new SystemDefs(database.toString(), 30_000, pages, "Clock");
            try {
                checkSmallCases(pages);
                checkMixedSchema(pages);
                checkLargeCase(pages);
                checkCleanupAndFailure(pages);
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
        System.out.println("ALL VECTOR TOP-K CHECKS PASSED (" + checks + " assertions)");
    }
}
