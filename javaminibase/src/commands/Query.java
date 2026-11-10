package commands;

import diskmgr.PCounter;
import global.AttrOperator;
import global.AttrType;
import global.IndexType;
import global.SystemDefs;
import global.TupleOrder;
import global.Vector100Dtype;
import heap.Tuple;
import index.NNIndexScan;
import index.RSIndexScan;
import iterator.CondExpr;
import iterator.FileScan;
import iterator.FldSpec;
import iterator.Iterator;
import iterator.Projection;
import iterator.RelSpec;
import iterator.Sort;
import iterator.TupleUtils;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.StringJoiner;

/** Phase II query DBNAME QSNAME INDEXOPTION NUMBUF. */
public final class Query {
    private Query() {}

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Exception failure) {
            System.err.println("query: " + failure.getMessage());
            System.exit(1);
        }
    }

    private static void run(String[] args) throws Exception {
        if (args.length != 4) {
            throw new IllegalArgumentException("Usage: query DBNAME QSNAME INDEXOPTION NUMBUF");
        }
        Path database = Path.of(args[0]);
        if (!Files.isRegularFile(database)) throw new IOException("Database does not exist at " + database);
        boolean indexed = switch (args[2].toUpperCase(Locale.ROOT)) {
            case "Y" -> true;
            case "N" -> false;
            default -> throw new IllegalArgumentException("INDEXOPTION must be Y or N");
        };
        Spec spec = Spec.read(Path.of(args[1]));
        int pages = Integer.parseInt(args[3]);
        int minimumPages = spec.nearest ? 8 : indexed ? 4 : 2;
        if (pages < minimumPages) {
            throw new IllegalArgumentException("This query needs at least " + minimumPages + " buffer pages");
        }

        PCounter.Snapshot before = PCounter.snapshot();
        long returned;
        new SystemDefs(database.toString(), 0, pages, "Clock");
        try {
            VectorTable table = VectorTable.open();
            if (spec.field < 1 || spec.field > table.fieldCount
                    || table.codes[spec.field - 1] != VectorDataFile.VECTOR) {
                throw new IOException("Query field " + spec.field + " must be a vector column");
            }
            returned = execute(table, VectorTable.ROWS, indexed ? table.indexName(spec.field) : null,
                    spec, pages, TupleOrder.Ascending);
            SystemDefs.JavabaseBM.flushAllPages();
        } finally {
            SystemDefs.JavabaseDB.closeDB();
        }
        PCounter.Snapshot io = PCounter.snapshot().since(before);
        System.out.println("Rows returned = " + returned);
        System.out.println("Page reads = " + io.reads());
        System.out.println("Page writes = " + io.writes());
    }

    static long execute(VectorTable table, String rowsName, String indexName, Spec spec,
                        int pages, int direction) throws Exception {
        FldSpec[] fields = table.projection(spec.selected);
        Iterator scan = openScan(table, rowsName, indexName, spec, pages, direction, fields);
        return writeRows(scan, table, fields, spec.nearest && indexName == null);
    }

    static long writeRows(Iterator scan, VectorTable table, FldSpec[] fields, boolean project)
            throws Exception {
        long returned = 0;
        try {
            AttrType[] outTypes = new AttrType[fields.length];
            Tuple projected = new Tuple();
            TupleUtils.setup_op_tuple(projected, outTypes, table.types, table.fieldCount,
                    table.stringSizes, fields, fields.length);
            Tuple row;
            while ((row = scan.get_next()) != null) {
                if (project) {
                    Projection.Project(row, table.types, projected, fields, fields.length);
                    printRow(projected, outTypes);
                } else {
                    printRow(row, outTypes);
                }
                returned++;
            }
        } finally {
            scan.close();
        }
        return returned;
    }

    static Iterator openScan(VectorTable table, String rowsName, String indexName, Spec spec,
                             int pages, int direction, FldSpec[] fields) throws Exception {
        if (indexName != null) {
            IndexType type = new IndexType(IndexType.LSHFIndex);
            if (spec.nearest) {
                return new NNIndexScan(type, rowsName, indexName, table.types, table.stringSizes,
                        table.fieldCount, fields.length, fields, null, spec.field, spec.target, spec.bound);
            }
            return new RSIndexScan(type, rowsName, indexName, table.types, table.stringSizes,
                    table.fieldCount, fields.length, fields, null, spec.field, spec.target, spec.bound);
        }
        if (!spec.nearest) {
            CondExpr radius = new CondExpr();
            radius.op = new AttrOperator(AttrOperator.aopLE);
            radius.type1 = new AttrType(AttrType.attrSymbol);
            radius.operand1.symbol = new FldSpec(new RelSpec(RelSpec.outer), spec.field);
            radius.type2 = new AttrType(AttrType.attrVector100D);
            radius.operand2.vector = spec.target;
            radius.distance = spec.bound;
            return new FileScan(rowsName, table.types, table.stringSizes, table.fieldCount,
                    fields.length, fields, new CondExpr[]{radius, null});
        }
        FileScan source = new FileScan(rowsName, table.types, table.stringSizes,
                table.fieldCount, table.fieldCount, table.projection(null), null);
        try {
            return new Sort(table.types, table.fieldCount, table.stringSizes, source, spec.field,
                    new TupleOrder(direction), Vector100Dtype.DIMENSIONS * Short.BYTES,
                    pages, spec.target, spec.bound);
        } catch (Exception failure) {
            source.close();
            throw failure;
        }
    }

    static void printRow(Tuple row, AttrType[] types) throws Exception {
        StringJoiner values = new StringJoiner("\t");
        for (int i = 0; i < types.length; i++) {
            int field = i + 1;
            values.add(switch (types[i].attrType) {
                case AttrType.attrInteger -> Integer.toString(row.getIntFld(field));
                case AttrType.attrReal -> Float.toString(row.getFloFld(field));
                case AttrType.attrString -> row.getStrFld(field).replace("\\", "\\\\").replace("\t", "\\t");
                case AttrType.attrVector100D -> vectorText(row.get100DVectFld(field));
                default -> throw new IOException("Cannot print attribute type " + types[i]);
            });
        }
        System.out.println(values);
    }

    private static String vectorText(Vector100Dtype vector) {
        StringJoiner coords = new StringJoiner(" ", "[", "]");
        for (int i = 0; i < Vector100Dtype.DIMENSIONS; i++) coords.add(Integer.toString(vector.get(i)));
        return coords.toString();
    }

    static Vector100Dtype readTarget(Path specFile, String name) throws IOException {
        Path target = Path.of(name.strip());
        if (!target.isAbsolute()) {
            Path besideQuery = specFile.toAbsolutePath().getParent().resolve(target);
            if (Files.isRegularFile(besideQuery) || !Files.isRegularFile(target)) target = besideQuery;
        }
        return VectorDataFile.parseVector(Files.readString(target, StandardCharsets.UTF_8));
    }

    static int[] fields(String[] args, int first) {
        if (args.length == first || (args.length == first + 1 && args[first].strip().equals("*"))) {
            return null;
        }
        int[] fields = new int[args.length - first];
        for (int i = 0; i < fields.length; i++) fields[i] = Integer.parseInt(args[i + first].strip());
        return fields;
    }

    record Spec(boolean nearest, int field, Vector100Dtype target, int bound, int[] selected) {
        static Spec read(Path file) throws IOException {
            String query = Files.readString(file, StandardCharsets.UTF_8).strip();
            int open = query.indexOf('(');
            if (open < 1 || !query.endsWith(")")) {
                throw new IOException("Expected Range(field, target-file, radius, ...) or NN(field, target-file, K, ...)");
            }
            boolean nearest = switch (query.substring(0, open).strip().toUpperCase(Locale.ROOT)) {
                case "NN" -> true;
                case "RANGE" -> false;
                default -> throw new IOException("Query type must be Range or NN");
            };
            String[] args = query.substring(open + 1, query.length() - 1).split(",", -1);
            if (args.length < 3 || args[1].isBlank()) {
                throw new IOException("Expected a field number, target filename, and radius or K");
            }
            int field = Integer.parseInt(args[0].strip());
            int bound = Integer.parseInt(args[2].strip());
            if (field < 1 || bound < 0) throw new IOException("Expected a positive field number and nonnegative radius or K");
            return new Spec(nearest, field, readTarget(file, args[1]), bound, fields(args, 3));
        }
    }
}
