package commands;

import global.AttrOperator;
import global.AttrType;
import global.IndexType;
import global.TupleOrder;
import global.Vector100Dtype;
import heap.Tuple;
import iterator.CondExpr;
import iterator.FldSpec;
import iterator.INLJoins;
import iterator.Iterator;
import iterator.RelSpec;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;

/** Runs a Phase III distance join after a Range or NN outer query. */
final class DistanceJoin {
    private DistanceJoin() {}

    static long execute(ManagedTable left, String rightName, Path file, String[] args, int pages)
            throws Exception {
        if (args.length < 4 || rightName.equals("-")) {
            throw new IOException("DJOIN needs a nested query, right field, radius, index option, and second table");
        }
        NamedQuery.Call input = NamedQuery.parse(args[0]);
        boolean nearest = switch (input.operation()) {
            case "NN" -> true;
            case "RANGE" -> false;
            default -> throw new IOException("DJOIN requires a Range or NN outer query");
        };
        String[] outerArgs = input.args();
        if (outerArgs.length < 4) throw new IOException("Incomplete DJOIN outer query");
        ManagedTable right = ManagedTable.open(rightName);
        int leftField = vectorField(left, outerArgs[0]);
        int rightField = vectorField(right, args[1]);
        int outerBound = Integer.parseInt(outerArgs[2]);
        int radius = Integer.parseInt(args[2]);
        if (outerBound < 0 || radius < 0) throw new IOException("Radius and K must be nonnegative");
        String leftIndex = NamedQuery.indexName(left, leftField, outerArgs[3]);
        String rightIndex = NamedQuery.indexName(right, rightField, args[3]);
        NamedQuery.requirePages(pages, nearest ? 8 : rightIndex == null ? 4 : 6);
        Vector100Dtype target = Query.readTarget(file, NamedQuery.literal(outerArgs[1]));

        FldSpec[] leftFields = left.layout.projection(Query.fields(outerArgs, 4));
        FldSpec[] rightFields = right.layout.projection(Query.fields(args, 4));
        FldSpec[] projection = Arrays.copyOf(leftFields, leftFields.length + rightFields.length);
        AttrType[] outputTypes = new AttrType[projection.length];
        for (int i = 0; i < leftFields.length; i++) {
            outputTypes[i] = left.layout.types[leftFields[i].offset - 1];
        }
        for (int i = 0; i < rightFields.length; i++) {
            int field = rightFields[i].offset;
            projection[leftFields.length + i] = new FldSpec(new RelSpec(RelSpec.innerRel), field);
            outputTypes[leftFields.length + i] = right.layout.types[field - 1];
        }
        CondExpr within = new CondExpr();
        within.op = new AttrOperator(AttrOperator.aopLE);
        within.type1 = new AttrType(AttrType.attrSymbol);
        within.type2 = new AttrType(AttrType.attrSymbol);
        within.operand1.symbol = new FldSpec(new RelSpec(RelSpec.outer), leftField);
        within.operand2.symbol = new FldSpec(new RelSpec(RelSpec.innerRel), rightField);
        within.distance = radius;

        // Keep the vector field available for probing even if it is omitted from the final output.
        Iterator outer = Query.openScan(left.layout, left.rowsName, leftIndex,
                new Query.Spec(nearest, leftField, target, outerBound, null), pages,
                TupleOrder.Ascending, left.layout.projection(null));
        INLJoins join;
        try {
            join = new INLJoins(left.layout.types, left.layout.fieldCount, left.layout.stringSizes,
                    right.layout.types, right.layout.fieldCount, right.layout.stringSizes,
                    pages, outer, right.rowsName,
                    new IndexType(rightIndex == null ? IndexType.None : IndexType.LSHFIndex),
                    rightIndex, new CondExpr[]{within, null}, null, projection, projection.length);
        } catch (Exception failure) {
            try {
                outer.close();
            } catch (Exception cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        long count = 0;
        try {
            Tuple row;
            while ((row = join.get_next()) != null) {
                Query.printRow(row, outputTypes);
                count++;
            }
        } finally {
            join.close();
        }
        return count;
    }

    private static int vectorField(ManagedTable table, String argument) throws IOException {
        int field = Integer.parseInt(argument);
        if (field < 1 || field > table.layout.fieldCount || table.layout.codes[field - 1] != VectorDataFile.VECTOR) {
            throw new IOException("DJOIN field " + field + " must be a vector column in " + table.name);
        }
        return field;
    }
}
