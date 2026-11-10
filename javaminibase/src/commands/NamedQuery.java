package commands;

import btree.BTFileScan;
import btree.BTreeFile;
import btree.KeyClass;
import btree.KeyDataEntry;
import btree.LeafData;
import global.AttrOperator;
import global.RID;
import global.TupleOrder;
import global.Vector100Dtype;
import heap.Heapfile;
import heap.Scan;
import heap.Tuple;
import index.IndexException;
import iterator.FldSpec;
import iterator.Iterator;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Phase III queries on a named relation. */
final class NamedQuery {
    private NamedQuery() {}

    static long execute(ManagedTable table, String rightName, Path file, int pages) throws Exception {
        Call query = parse(Files.readString(file, StandardCharsets.UTF_8));
        String operation = query.operation;
        String[] args = query.args;
        if (operation.equals("DJOIN")) return DistanceJoin.execute(table, rightName, file, args, pages);
        boolean sort = operation.equals("SORT");
        int projectionStart = sort ? 3 : 4;
        if (args.length < projectionStart) throw new IOException("Incomplete " + operation + " query");
        int field = Integer.parseInt(args[0].strip());
        if (field < 1 || field > table.layout.fieldCount) throw new IOException("Unknown query field " + field);
        int code = table.layout.codes[field - 1];
        String index = sort ? null : indexName(table, field, args[3]);
        int[] selected = Query.fields(args, projectionStart);

        if (operation.equals("FILTER")) {
            if (code == VectorDataFile.VECTOR) throw new IOException("Use Range to filter a vector field");
            requirePages(pages, index == null ? 2 : 4);
            Object value = VectorDataFile.parseValue(code, literal(args[1]));
            int operator = comparison(args[2]);
            FldSpec[] output = table.layout.projection(selected);
            return Query.writeRows(new FilterScan(table, index, field, value, operator),
                    table.layout, output, true);
        }
        if (code != VectorDataFile.VECTOR) throw new IOException("Query field must be a vector column");
        boolean nearest = switch (operation) {
            case "SORT", "NN" -> true;
            case "RANGE" -> false;
            default -> throw new IOException("Expected Sort, Filter, Range, or NN");
        };
        requirePages(pages, nearest ? 8 : index == null ? 2 : 4);
        Vector100Dtype target = Query.readTarget(file, literal(args[1]));
        int bound = sort ? 0 : Integer.parseInt(args[2].strip());
        if (bound < 0) throw new IOException("Radius and K must be nonnegative");
        int direction = sort ? direction(args[2]) : TupleOrder.Ascending;
        return Query.execute(table.layout, table.rowsName, index,
                new Query.Spec(nearest, field, target, bound, selected), pages, direction);
    }

    static String indexName(ManagedTable table, int field, String option) throws Exception {
        return switch (option.strip().toUpperCase(Locale.ROOT)) {
            case "N" -> null;
            case "H" -> {
                TableIndex.Definition index = table.indexFor(field);
                yield index == null ? null : index.name(table.name);
            }
            default -> throw new IOException("Index option must be N or H");
        };
    }

    static void requirePages(int pages, int minimum) throws IOException {
        if (pages < minimum) throw new IOException("This query needs at least " + minimum + " buffer pages");
    }

    private static int direction(String value) throws IOException {
        return switch (value.strip().toUpperCase(Locale.ROOT)) {
            case "ASC", "0" -> TupleOrder.Ascending;
            case "DESC", "1" -> TupleOrder.Descending;
            default -> throw new IOException("Sort direction must be ASC or DESC");
        };
    }

    private static int comparison(String value) throws IOException {
        return switch (value.strip()) {
            case "=", "==", "0" -> AttrOperator.aopEQ;
            case "<", "1" -> AttrOperator.aopLT;
            case ">", "2" -> AttrOperator.aopGT;
            case "!=", "3" -> AttrOperator.aopNE;
            case "<=", "4" -> AttrOperator.aopLE;
            case ">=", "5" -> AttrOperator.aopGE;
            default -> throw new IOException("Expected a comparison operator for Filter");
        };
    }

    static String literal(String value) {
        String text = value.strip();
        if (text.length() >= 2
                && ((text.startsWith("\"") && text.endsWith("\""))
                || (text.startsWith("'") && text.endsWith("'")))) {
            return text.substring(1, text.length() - 1);
        }
        return text;
    }

    record Call(String operation, String[] args) {}

    static Call parse(String text) throws IOException {
        String query = text.strip();
        int open = query.indexOf('(');
        if (open < 1 || !query.endsWith(")")) throw new IOException("Expected a query expression");
        String operation = query.substring(0, open).strip().toUpperCase(Locale.ROOT);
        String body = query.substring(open + 1, query.length() - 1);
        List<String> args = new ArrayList<>();
        int start = 0;
        int depth = 0;
        char quote = 0;
        boolean atStart = true;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (atStart && (c == '"' || c == '\'')) {
                quote = c;
                atStart = false;
            } else if (c == '(') {
                depth++;
                atStart = true;
            } else if (c == ')') {
                if (--depth < 0) throw new IOException("Unbalanced query parentheses");
                atStart = false;
            } else if (c == ',') {
                if (depth == 0) {
                    args.add(body.substring(start, i).strip());
                    start = i + 1;
                }
                atStart = true;
            } else if (!Character.isWhitespace(c)) {
                atStart = false;
            }
        }
        if (quote != 0 || depth != 0) throw new IOException("Unclosed query argument");
        args.add(body.substring(start).strip());
        return new Call(operation, args.toArray(String[]::new));
    }

    private static final class FilterScan extends Iterator {
        private final ManagedTable table;
        private final Heapfile rows;
        private final int field;
        private final Object value;
        private final int operator;
        private final RID rid = new RID();
        private Scan heap;
        private BTreeFile tree;
        private BTFileScan index;

        FilterScan(ManagedTable table, String indexName, int field, Object value, int operator)
                throws Exception {
            this.table = table;
            this.field = field;
            this.value = value;
            this.operator = operator;
            rows = new Heapfile(table.rowsName);
            if (indexName == null) {
                heap = rows.openScan();
                return;
            }
            KeyClass bound = TableIndex.scalarKey(table.layout.types[field - 1].attrType, value);
            KeyClass low = switch (operator) {
                case AttrOperator.aopEQ, AttrOperator.aopGT, AttrOperator.aopGE -> bound;
                default -> null;
            };
            KeyClass high = switch (operator) {
                case AttrOperator.aopEQ, AttrOperator.aopLT, AttrOperator.aopLE -> bound;
                default -> null;
            };
            tree = new BTreeFile(indexName);
            try {
                index = tree.new_scan(low, high);
            } catch (Exception failure) {
                tree.close();
                throw failure;
            }
        }

        @Override
        public Tuple get_next() throws Exception {
            if (closeFlag) return null;
            Tuple row;
            while ((row = readRow()) != null) {
                row.setHdr(table.layout.fieldCount, table.layout.types, table.layout.stringSizes);
                int comparison = table.layout.compare(row, field, value);
                boolean matches = switch (operator) {
                    case AttrOperator.aopEQ -> comparison == 0;
                    case AttrOperator.aopNE -> comparison != 0;
                    case AttrOperator.aopLT -> comparison < 0;
                    case AttrOperator.aopLE -> comparison <= 0;
                    case AttrOperator.aopGT -> comparison > 0;
                    case AttrOperator.aopGE -> comparison >= 0;
                    default -> throw new IllegalStateException("Unknown comparison");
                };
                if (matches) return row;
            }
            return null;
        }

        private Tuple readRow() throws Exception {
            if (heap != null) return heap.getNext(rid);
            KeyDataEntry entry = index.get_next();
            if (entry == null) return null;
            Tuple row = rows.getRecord(((LeafData) entry.data).getData());
            if (row == null) throw new IOException("Index points to a missing row");
            return row;
        }

        @Override
        public void close() throws IndexException {
            if (closeFlag) return;
            closeFlag = true;
            if (heap != null) heap.closescan();
            if (tree != null) {
                try {
                    try {
                        index.DestroyBTreeFileScan();
                    } finally {
                        tree.close();
                    }
                } catch (Exception failure) {
                    throw new IndexException(failure, "Could not close scalar index scan");
                }
            }
        }
    }
}
