package commands;

import diskmgr.PCounter;
import global.AttrOperator;
import global.AttrType;
import global.IndexType;
import global.SystemDefs;
import global.Vector100Dtype;
import heap.Tuple;
import iterator.CondExpr;
import iterator.FileScan;
import iterator.FldSpec;
import iterator.INLJoins;
import iterator.RelSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Reproducible multi-predicate join and alternate-plan check. */
public final class ComplexPredicateShowcase {
    private static FldSpec field(int relation, int offset) {
        return new FldSpec(new RelSpec(relation), offset);
    }

    private static CondExpr scalar(int relation, int offset, int operator, int value) {
        CondExpr c = new CondExpr();
        c.op = new AttrOperator(operator);
        c.type1 = new AttrType(AttrType.attrSymbol);
        c.type2 = new AttrType(AttrType.attrInteger);
        c.operand1.symbol = field(relation, offset);
        c.operand2.integer = value;
        return c;
    }

    private static CondExpr range() {
        CondExpr c = new CondExpr();
        c.op = new AttrOperator(AttrOperator.aopLE);
        c.type1 = new AttrType(AttrType.attrSymbol);
        c.type2 = new AttrType(AttrType.attrVector100D);
        c.operand1.symbol = field(RelSpec.outer, 3);
        c.operand2.vector = new Vector100Dtype(new int[100]);
        c.distance = 5;
        return c;
    }

    private static CondExpr distance() {
        CondExpr c = new CondExpr();
        c.op = new AttrOperator(AttrOperator.aopLE);
        c.type1 = new AttrType(AttrType.attrSymbol);
        c.type2 = new AttrType(AttrType.attrSymbol);
        c.operand1.symbol = field(RelSpec.outer, 3);
        c.operand2.symbol = field(RelSpec.innerRel, 3);
        c.distance = 5;
        return c;
    }

    private static List<String> execute(ManagedTable left, ManagedTable right, boolean pushed)
            throws Exception {
        CondExpr[] early = pushed ? new CondExpr[]{range(),
                scalar(RelSpec.outer, 1, AttrOperator.aopEQ, 2), null} : null;
        FileScan source = new FileScan(left.rowsName, left.layout.types, left.layout.stringSizes,
                left.layout.fieldCount, left.layout.fieldCount, left.layout.projection(null), early);
        CondExpr[] predicates = pushed ? new CondExpr[]{distance(), null}
                : new CondExpr[]{distance(), range(),
                    scalar(RelSpec.outer, 1, AttrOperator.aopEQ, 2),
                    scalar(RelSpec.innerRel, 1, AttrOperator.aopNE, 20), null};
        CondExpr[] rightFilter = pushed
                ? new CondExpr[]{scalar(RelSpec.outer, 1, AttrOperator.aopNE, 20), null} : null;
        String index = pushed ? right.indexFor(3).name(right.name) : null;
        FldSpec[] output = {field(RelSpec.outer, 1), field(RelSpec.innerRel, 1)};
        List<String> result = new ArrayList<>();
        INLJoins join = new INLJoins(left.layout.types, left.layout.fieldCount,
                left.layout.stringSizes, right.layout.types, right.layout.fieldCount,
                right.layout.stringSizes, 8, source, right.rowsName,
                new IndexType(pushed ? IndexType.LSHFIndex : IndexType.None), index,
                predicates, rightFilter, output, output.length);
        try {
            Tuple row;
            while ((row = join.get_next()) != null)
                result.add(row.getIntFld(1) + "," + row.getIntFld(2));
        } finally {
            join.close();
        }
        if (result.size() != 2 || !new HashSet<>(result).equals(Set.of("2,10", "2,30")))
            throw new AssertionError("Unexpected pairs: " + result);
        if (SystemDefs.JavabaseBM.getNumUnpinnedBuffers() != 8)
            throw new AssertionError("The complex join left a buffer pinned");
        return result;
    }

    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("complex-predicate-review-");
        try {
            Path database = directory.resolve("probe.db");
            new SystemDefs(database.toString(), 3000, 8, "Clock");
            ManagedTable.create(Path.of(args[0]), "Points");
            ManagedTable.create(Path.of(args[1]), "Matches");
            ManagedTable.open("Matches").createIndex(3, 3, 4);
            SystemDefs.JavabaseBM.flushAllPages();
            SystemDefs.JavabaseDB.closeDB();
            for (boolean pushed : new boolean[]{false, true}) {
                new SystemDefs(database.toString(), 0, 8, "Clock");
                try {
                    PCounter.Snapshot before = PCounter.snapshot();
                    List<String> result = execute(ManagedTable.open("Points"),
                            ManagedTable.open("Matches"), pushed);
                    SystemDefs.JavabaseBM.flushAllPages();
                    PCounter.Snapshot io = PCounter.snapshot().since(before);
                    System.out.println((pushed ? "PUSHED_LSH" : "HEAP_LATE_FILTERS")
                            + " PAIRS=" + result + " READS=" + io.reads()
                            + " WRITES=" + io.writes());
                } finally {
                    SystemDefs.JavabaseDB.closeDB();
                }
            }
            System.out.println("PASS: four predicates, alternate plans, expected pairs, and buffer cleanup");
        } finally {
            try (var paths = Files.walk(directory)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }
}
