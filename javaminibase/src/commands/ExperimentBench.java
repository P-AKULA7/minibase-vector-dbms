package commands;

import LSHFIndex.LSHFFile;
import btree.Vector100DKey;
import diskmgr.PCounter;
import diskmgr.Page;
import global.AttrOperator;
import global.GlobalConst;
import global.IndexType;
import global.PageId;
import global.RID;
import global.SystemDefs;
import global.TupleOrder;
import global.Vector100Dtype;
import heap.Heapfile;
import heap.Scan;
import heap.Tuple;
import index.NNIndexScan;
import iterator.CondExpr;
import iterator.FldSpec;
import iterator.INLJoins;
import iterator.Iterator;
import iterator.RelSpec;
import iterator.Sort;
import iterator.VectorSort;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/** Measurement adapter for experiments/run_experiments.py; database operators are unchanged. */
public final class ExperimentBench {
    private static final int FIELD = 2;
    private static final FldSpec[] ID_ONLY = {new FldSpec(new RelSpec(RelSpec.outer), 1)};
    private static final int WIDTH = LSHFFile.DEFAULT_BUCKET_WIDTH;

    private ExperimentBench() {}

    @FunctionalInterface
    private interface Action { Answer run() throws Exception; }

    /** Result IDs belong to the benchmark observer, outside the database operators. */
    private static final class Answer {
        final int columns;
        final boolean capture;
        long count;
        long[] ids = new long[0];
        long candidates = -1;
        int prefix = -1;
        int runs = -1;
        int passes = -1;

        Answer(int columns, boolean capture) {
            this.columns = columns;
            this.capture = capture;
        }

        void add(int first, int second) {
            if (capture) {
                if (count >= Integer.MAX_VALUE - 8) throw new IllegalStateException("Too many observed result IDs");
                int position = (int) count;
                if (position == ids.length) ids = Arrays.copyOf(ids, Math.max(64, position + position / 2 + 1));
                ids[position] = columns == 1 ? first : ((long) first << 32) | (second & 0xffffffffL);
            }
            count++;
        }

        void emit() {
            if (!capture) return;
            for (int i = 0; i < count; i++) {
                if (columns == 1) System.out.println("RESULT\t" + ids[i]);
                else System.out.println("RESULT\t" + (int) (ids[i] >> 32) + "\t" + (int) ids[i]);
            }
        }
    }

    public static void main(String[] args) {
        try {
            if (args.length == 1 && args[0].equals("info")) {
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("operation", "info");
                info.put("page_bytes", GlobalConst.MINIBASE_PAGESIZE);
                info.put("page_array_bytes", GlobalConst.MAX_SPACE);
                info.put("java_version", System.getProperty("java.version"));
                info.put("max_heap_bytes", Runtime.getRuntime().maxMemory());
                info.put("bucket_width", WIDTH);
                emit(info);
                return;
            }
            run(args);
        } catch (Exception failure) {
            failure.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void run(String[] args) throws Exception {
        if (args.length < 4) throw new IllegalArgumentException("Use the Python experiment runner");
        String operation = args[0];
        Path db = Path.of(args[1]);
        int frames = Integer.parseInt(args[2]);
        if (frames < 8) throw new IllegalArgumentException("The benchmark needs at least eight frames");
        if (GlobalConst.MINIBASE_PAGESIZE != 4096 || GlobalConst.MAX_SPACE != 4096) {
            throw new IllegalStateException("Apply MiniBase_Code_Fixes and rebuild before these experiments");
        }

        if (operation.equals("load")) {
            if (args.length != 6) throw new IllegalArgumentException("load DB FRAMES RELATION DATA DBPAGES");
            if (Files.exists(db)) new SystemDefs(db.toString(), 0, frames, "Clock");
            else new SystemDefs(db.toString(), Integer.parseInt(args[5]), frames, "Clock");
        } else {
            if (!Files.isRegularFile(db)) throw new IllegalArgumentException("Benchmark database does not exist");
            new SystemDefs(db.toString(), 0, frames, "Clock");
        }

        Map<String, Object> extra = new LinkedHashMap<>();
        Answer answer;
        try {
            Action action;
            int warmups = 0;
            switch (operation) {
                case "load" -> action = () -> counted(ManagedTable.create(Path.of(args[4]), args[3]));
                case "index" -> {
                    if (args.length != 9) throw new IllegalArgumentException("index DB FRAMES RELATION h L SEED registered|direct WIDTH");
                    String relation = args[3];
                    int h = Integer.parseInt(args[4]), layers = Integer.parseInt(args[5]);
                    long seed = Long.parseLong(args[6]);
                    boolean registered = args[7].equals("registered");
                    int width = Integer.parseInt(args[8]);
                    String name = registered ? new TableIndex.Definition(FIELD, layers, h).name(relation) : indexName(relation);
                    if (registered && (seed != LSHFFile.DEFAULT_SEED || width != WIDTH)) {
                        throw new IllegalArgumentException("Managed indexes use the database's default seed and width");
                    }
                    if (!registered && SystemDefs.JavabaseDB.get_file_entry(name) != null) {
                        new LSHFFile(name).destroyFile();
                        finish(); // previous-index removal is outside the next build measurement
                    }
                    extra.put("index_name", name);
                    extra.put("h", h);
                    extra.put("layers", layers);
                    extra.put("hash_seed", seed);
                    extra.put("bucket_width", width);
                    action = () -> {
                        ManagedTable table = ManagedTable.open(relation);
                        if (registered) return counted(table.createIndex(FIELD, layers, h));
                        LSHFFile forest = new LSHFFile(name, h, layers, width, seed);
                        long count = 0;
                        Scan scan = new Heapfile(table.rowsName).openScan();
                        try {
                            RID rid = new RID();
                            Tuple tuple;
                            while ((tuple = scan.getNext(rid)) != null) {
                                tuple.setHdr(table.layout.fieldCount, table.layout.types, table.layout.stringSizes);
                                forest.insert(new Vector100DKey(tuple.get100DVectFld(FIELD)), rid);
                                count++;
                            }
                        } finally {
                            scan.closescan();
                        }
                        return counted(count);
                    };
                }
                case "query" -> {
                    if (args.length != 10) throw new IllegalArgumentException("query DB FRAMES RELATION NN|Range N|H TARGET BOUND WARMUPS direct|registered");
                    boolean nearest = switch (args[4]) {
                        case "NN" -> true;
                        case "Range" -> false;
                        default -> throw new IllegalArgumentException("Expected NN or Range");
                    };
                    requireMode(args[5]);
                    Vector100Dtype target = target(Path.of(args[6]));
                    int bound = Integer.parseInt(args[7]);
                    warmups = Integer.parseInt(args[8]);
                    if (bound < 0 || warmups < 0) throw new IllegalArgumentException("Negative query parameter");
                    for (int i = 0; i < warmups; i++) {
                        search(args[3], nearest, args[5], target, bound, frames, args[9], false);
                        finish();
                    }
                    action = () -> search(args[3], nearest, args[5], target, bound, frames, args[9], true);
                }
                case "join" -> {
                    if (args.length != 11) throw new IllegalArgumentException("join DB FRAMES LEFT RIGHT TARGET K RADIUS N|H WARMUPS registered");
                    requireMode(args[8]);
                    Vector100Dtype target = target(Path.of(args[5]));
                    int k = Integer.parseInt(args[6]), radius = Integer.parseInt(args[7]);
                    warmups = Integer.parseInt(args[9]);
                    if (k < 1 || radius < 0 || warmups < 0 || !args[10].equals("registered")) {
                        throw new IllegalArgumentException("Invalid join benchmark parameters");
                    }
                    for (int i = 0; i < warmups; i++) {
                        join(args[3], args[4], target, k, radius, args[8], frames, false);
                        finish();
                    }
                    action = () -> join(args[3], args[4], target, k, radius, args[8], frames, true);
                }
                case "insert", "delete" -> {
                    if (args.length != 5) throw new IllegalArgumentException("insert|delete DB FRAMES RELATION DATA");
                    action = () -> {
                        ManagedTable table = ManagedTable.open(args[3]);
                        return counted(operation.equals("insert") ? table.insert(Path.of(args[4])) : table.delete(Path.of(args[4])));
                    };
                }
                default -> throw new IllegalArgumentException("Unknown benchmark operation");
            }
            extra.put("warmups", warmups);
            answer = measure(operation, frames, action, extra);
        } finally {
            SystemDefs.JavabaseDB.closeDB();
        }
        answer.emit(); // console output is excluded from measured latency
    }

    private static Answer counted(long rows) {
        Answer result = new Answer(0, false);
        result.count = rows;
        return result;
    }

    private static void requireMode(String mode) {
        if (!mode.equals("N") && !mode.equals("H")) throw new IllegalArgumentException("Expected mode N or H");
    }

    private static Vector100Dtype target(Path path) throws Exception {
        return VectorDataFile.parseVector(Files.readString(path));
    }

    private static String indexName(String relation) { return "bench_" + relation; }

    private static String resolveIndex(ManagedTable table, String mode, String catalog) throws Exception {
        if (mode.equals("N")) return null;
        String name;
        if (catalog.equals("direct")) name = indexName(table.name);
        else if (catalog.equals("registered")) {
            TableIndex.Definition definition = table.indexFor(FIELD);
            if (definition == null) throw new IllegalStateException("Requested managed index is missing");
            name = definition.name(table.name);
        } else throw new IllegalArgumentException("Expected direct or registered index");
        if (SystemDefs.JavabaseDB.get_file_entry(name) == null) throw new IllegalStateException("Requested index is missing");
        return name;
    }

    private static Answer search(String relation, boolean nearest, String mode, Vector100Dtype target,
                                 int bound, int frames, String catalog, boolean capture) throws Exception {
        ManagedTable table = ManagedTable.open(relation);
        String index = resolveIndex(table, mode, catalog);
        Iterator scan = Query.openScan(table.layout, table.rowsName, index,
                new Query.Spec(nearest, FIELD, target, bound, new int[]{1}), frames,
                TupleOrder.Ascending, ID_ONLY);
        Answer result = new Answer(1, capture);
        try {
            Tuple row;
            while ((row = scan.get_next()) != null) result.add(row.getIntFld(1), 0);
            if (scan instanceof NNIndexScan indexed) {
                result.candidates = indexed.getCandidateStats().acceptedCount();
                result.prefix = indexed.getCandidateStats().prefixDepth();
            }
            if (scan instanceof Sort sorted) {
                VectorSort.Stats stats = sorted.getVectorSortStats();
                result.runs = stats.initialRuns;
                result.passes = stats.mergePasses;
            }
        } finally {
            scan.close();
        }
        return result;
    }

    private static Answer join(String leftName, String rightName, Vector100Dtype target, int k,
                               int radius, String mode, int frames, boolean capture) throws Exception {
        ManagedTable left = ManagedTable.open(leftName), right = ManagedTable.open(rightName);
        String index = resolveIndex(right, mode, "registered");
        CondExpr within = new CondExpr();
        within.op = new AttrOperator(AttrOperator.aopLE);
        within.type1 = new global.AttrType(global.AttrType.attrSymbol);
        within.type2 = new global.AttrType(global.AttrType.attrSymbol);
        within.operand1.symbol = new FldSpec(new RelSpec(RelSpec.outer), FIELD);
        within.operand2.symbol = new FldSpec(new RelSpec(RelSpec.innerRel), FIELD);
        within.distance = radius;
        FldSpec[] projection = {new FldSpec(new RelSpec(RelSpec.outer), 1), new FldSpec(new RelSpec(RelSpec.innerRel), 1)};
        // Exact outer NN is shared by both modes; only the inner access path changes.
        Iterator outer = Query.openScan(left.layout, left.rowsName, null,
                new Query.Spec(true, FIELD, target, k, null), frames, TupleOrder.Ascending, left.layout.projection(null));
        INLJoins joined;
        try {
            joined = new INLJoins(left.layout.types, left.layout.fieldCount, left.layout.stringSizes,
                    right.layout.types, right.layout.fieldCount, right.layout.stringSizes, frames,
                    outer, right.rowsName, new IndexType(index == null ? IndexType.None : IndexType.LSHFIndex),
                    index, new CondExpr[]{within, null}, null, projection, projection.length);
        } catch (Exception error) {
            outer.close();
            throw error;
        }
        Answer result = new Answer(2, capture);
        try {
            Tuple row;
            while ((row = joined.get_next()) != null) result.add(row.getIntFld(1), row.getIntFld(2));
        } finally {
            joined.close();
        }
        return result;
    }

    private static void finish() throws Exception {
        if (SystemDefs.JavabaseBM.getNumUnpinnedBuffers() != SystemDefs.JavabaseBM.getNumBuffers()) {
            throw new IllegalStateException("Benchmark operation leaked pinned MiniBase pages");
        }
        SystemDefs.JavabaseBM.flushAllPages();
    }

    /** Count allocated bits, rather than reporting the sparse database file's capacity. */
    private static long allocatedPages() throws Exception {
        int total = SystemDefs.JavabaseDB.db_num_pages();
        int bits = GlobalConst.MAX_SPACE * Byte.SIZE;
        int maps = (int) (((long) total + bits - 1) / bits);
        long used = 0;
        for (int map = 0; map < maps; map++) {
            Page page = new Page();
            SystemDefs.JavabaseDB.read_page(new PageId(map + 1), page);
            byte[] bytes = page.getpage();
            int valid = (int) Math.min(bits, (long) total - (long) map * bits);
            for (int bit = 0; bit < valid; bit++) if ((bytes[bit / 8] & (1 << (bit % 8))) != 0) used++;
        }
        return used;
    }

    private static Answer measure(String operation, int frames, Action action, Map<String, Object> metrics) throws Exception {
        finish();
        long allocatedBefore = allocatedPages(); // bitmap inspection is outside both measurement intervals
        PCounter.Snapshot before = PCounter.snapshot();
        long start = System.nanoTime();
        Answer answer = action.run();
        finish();
        long elapsed = System.nanoTime() - start;
        PCounter.Snapshot io = PCounter.snapshot().since(before);
        long allocatedAfter = allocatedPages();
        metrics.put("operation", operation);
        metrics.put("buffer_pages", frames);
        metrics.put("page_bytes", GlobalConst.MINIBASE_PAGESIZE);
        metrics.put("rows", answer.count);
        metrics.put("reads", io.reads());
        metrics.put("writes", io.writes());
        metrics.put("io_total", io.reads() + io.writes());
        metrics.put("elapsed_ms", elapsed / 1_000_000.0);
        metrics.put("allocated_before", allocatedBefore);
        metrics.put("allocated_after", allocatedAfter);
        metrics.put("allocated_delta", allocatedAfter - allocatedBefore);
        metrics.put("candidates", answer.candidates);
        metrics.put("prefix_depth", answer.prefix);
        metrics.put("initial_runs", answer.runs);
        metrics.put("merge_passes", answer.passes);
        emit(metrics);
        return answer;
    }

    private static void emit(Map<String, Object> values) {
        StringBuilder json = new StringBuilder("{");
        boolean comma = false;
        for (var entry : values.entrySet()) {
            if (comma) json.append(',');
            comma = true;
            json.append(quoted(entry.getKey())).append(':');
            Object value = entry.getValue();
            json.append(value instanceof String text ? quoted(text) : value);
        }
        System.out.println("BENCH\t" + json.append('}'));
    }

    private static String quoted(String text) {
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\"";
    }
}
