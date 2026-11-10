package iterator;

import diskmgr.Page;
import global.AttrType;
import global.GlobalConst;
import global.PageId;
import global.RID;
import global.SystemDefs;
import global.TupleOrder;
import global.Vector100Dtype;
import heap.HFPage;
import heap.Heapfile;
import heap.Scan;
import heap.Tuple;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;

/**
 * Exact external sorting of MiniBase tuples by distance from a target vector.
 * Sort's extended constructor delegates here. Temporary runs are MiniBase
 * heap files, and the run-generation arena uses pinned buffer-manager pages.
 *
 * Each heap scan pins a directory page and a data page. Merging reserves four
 * more frames for output/catalog/allocation work, so this path needs at least
 * eight pages. Small descriptors and decoded current tuples are Java objects.
 *
 * If field 1 is an integer, it is treated as the record ID for ascending tie
 * breaking. Otherwise equal distances preserve input order. Duplicate IDs
 * also preserve input order. k == 0 returns all sorted tuples.
 */
public final class VectorSort extends Iterator implements GlobalConst {
    private static final int KEY_BYTES = 3 * Long.BYTES;
    private static final int IO_RESERVE = 4;

    private final AttrType[] schema;
    private final short[] stringSizes;
    private final short fieldCount;
    private final Iterator input;
    private final int vectorField;
    private final Vector100Dtype target;
    private final int pageBudget;
    private final int limit;
    private final int tupleSize;
    private final boolean descending;
    private final boolean hasIntegerId;
    private final int fanIn;
    private final Set<Heapfile> ownedFiles = new LinkedHashSet<>();
    private final List<RunCursor> finalCursors = new ArrayList<>();

    private Arena arena;
    private PriorityQueue<RunCursor> finalQueue;
    private boolean initialized;
    private boolean inputClosed;
    private long returned;
    private int initialRuns;
    private int mergePasses;
    private int arenaPageCount;

    /** Execution counters used by the repeatable test and later experiments. */
    public static final class Stats {
        public final int initialRuns;
        public final int mergePasses;
        public final int arenaPages;
        public final int mergeFanIn;

        private Stats(VectorSort sort) {
            initialRuns = sort.initialRuns;
            mergePasses = sort.mergePasses;
            arenaPages = sort.arenaPageCount;
            mergeFanIn = sort.fanIn;
        }
    }

    public VectorSort(AttrType[] types, short len, short[] strings, Iterator source,
                      int field, TupleOrder order, int fieldBytes, int pages,
                      Vector100Dtype query, int k) throws SortException {
        if (types == null || len < 1 || len != types.length || field < 1 || field > len) {
            throw new SortException("Invalid vector-sort schema or field number");
        }
        for (AttrType type : types) {
            if (type == null) throw new SortException("Null field type");
        }
        if (types[field - 1].attrType != AttrType.attrVector100D || query == null || source == null) {
            throw new SortException("Vector sort needs a vector field, target, and input iterator");
        }
        if (k < 0 || pages < 8 || fieldBytes != Vector100Dtype.DIMENSIONS * Short.BYTES) {
            throw new SortException("Need k >= 0, at least 8 pages, and a 200-byte vector field");
        }
        if (order == null || (order.tupleOrder != TupleOrder.Ascending
                && order.tupleOrder != TupleOrder.Descending)) {
            throw new SortException("Expected ascending or descending order");
        }
        if (SystemDefs.JavabaseBM == null || pages > SystemDefs.JavabaseBM.getNumBuffers()) {
            throw new SortException("The database buffer pool is smaller than the sort page budget");
        }

        schema = new AttrType[len];
        for (int i = 0; i < len; i++) schema[i] = new AttrType(types[i].attrType);
        stringSizes = strings == null ? null : strings.clone();
        fieldCount = len;
        input = source;
        vectorField = field;
        target = query;
        pageBudget = pages;
        limit = k;
        descending = order.tupleOrder == TupleOrder.Descending;
        hasIntegerId = schema[0].attrType == AttrType.attrInteger;
        fanIn = (pages - IO_RESERVE) / 2;

        try {
            Tuple prototype = new Tuple();
            prototype.setHdr(len, schema, stringSizes);
            tupleSize = prototype.getLength();
        } catch (Exception error) {
            throw new SortException(error, "Could not calculate vector-sort tuple layout");
        }
        int largestRecord = MINIBASE_PAGESIZE - HFPage.DPFIXED - HFPage.SIZE_OF_SLOT;
        if (tupleSize > largestRecord || tupleSize + KEY_BYTES > MINIBASE_PAGESIZE) {
            throw new SortException("Tuple is too large for a temporary heap record or arena slot");
        }
    }

    public Stats stats() {
        return new Stats(this);
    }

    @Override
    public Tuple get_next() throws Exception {
        if (closeFlag) return null;
        try {
            if (!initialized) {
                initialized = true;
                initialize();
            }
            if (finalQueue.isEmpty()) {
                close();
                return null;
            }

            RunCursor cursor = finalQueue.remove();
            Tuple result = cursor.current;
            returned++;

            if (limit > 0 && returned >= limit) {
                close();
                return result;
            }
            if (cursor.advance()) finalQueue.add(cursor);
            if (finalQueue.isEmpty()) close();
            return result;
        } catch (Exception error) {
            try {
                close();
            } catch (Exception cleanupError) {
                error.addSuppressed(cleanupError);
            }
            throw error;
        }
    }

    private void initialize() throws Exception {
        List<Heapfile> runs = generateRuns();
        initialRuns = runs.size();

        while (runs.size() > fanIn) {
            List<Heapfile> nextPass = new ArrayList<>();
            for (int first = 0; first < runs.size(); first += fanIn) {
                int end = Math.min(first + fanIn, runs.size());
                List<Heapfile> group = runs.subList(first, end);
                if (group.size() == 1) {
                    nextPass.add(group.get(0));
                } else {
                    Heapfile merged = mergeGroup(group);
                    for (Heapfile run : group) deleteRun(run);
                    nextPass.add(merged);
                }
            }
            runs = nextPass;
            mergePasses++;
        }

        finalQueue = newQueue();
        for (int i = 0; i < runs.size(); i++) {
            RunCursor cursor = new RunCursor(runs.get(i), i);
            finalCursors.add(cursor);
            if (cursor.advance()) finalQueue.add(cursor);
        }
        if (runs.size() > 1) mergePasses++;
    }

    private List<Heapfile> generateRuns() throws Exception {
        int sourcePins = SystemDefs.JavabaseBM.getNumBuffers()
                - SystemDefs.JavabaseBM.getNumUnpinnedBuffers();
        int pagesForArena = pageBudget - Math.max(2, sourcePins) - IO_RESERVE;
        if (pagesForArena < 1) {
            throw new SortException("Too many input pages are pinned for this sort budget");
        }
        arenaPageCount = pagesForArena;
        arena = new Arena(pagesForArena);
        List<Heapfile> runs = new ArrayList<>();
        long ordinal = 0;

        try {
            Tuple next;
            while ((next = input.get_next()) != null) {
                arena.add(next, ordinal++);
                if (arena.isFull()) {
                    runs.add(writeArenaRun());
                    arena.count = 0;
                }
            }
            if (arena.count > 0) runs.add(writeArenaRun());
        } finally {
            try {
                closeInput();
            } finally {
                releaseArena();
            }
        }
        return runs;
    }

    private Heapfile writeArenaRun() throws Exception {
        arena.sort();
        Heapfile run = createRun();
        byte[] tupleBytes = new byte[tupleSize];
        // Only the first k rows of a sorted run can reach a top-k answer.
        int keep = limit > 0 ? Math.min(arena.count, limit) : arena.count;
        for (int i = 0; i < keep; i++) {
            System.arraycopy(arena.page(i), arena.offset(i) + KEY_BYTES,
                    tupleBytes, 0, tupleSize);
            run.insertRecord(tupleBytes);
        }
        return run;
    }

    private Heapfile mergeGroup(List<Heapfile> group) throws Exception {
        Heapfile output = createRun();
        List<RunCursor> cursors = new ArrayList<>();
        PriorityQueue<RunCursor> queue = newQueue();
        try {
            for (int i = 0; i < group.size(); i++) {
                RunCursor cursor = new RunCursor(group.get(i), i);
                cursors.add(cursor);
                if (cursor.advance()) queue.add(cursor);
            }
            long written = 0;
            while (!queue.isEmpty() && (limit == 0 || written < limit)) {
                RunCursor cursor = queue.remove();
                output.insertRecord(cursor.current.getTupleByteArray());
                written++;
                if (cursor.advance()) queue.add(cursor);
            }
        } finally {
            for (RunCursor cursor : cursors) cursor.close();
        }
        return output;
    }

    private PriorityQueue<RunCursor> newQueue() {
        return new PriorityQueue<>((left, right) -> {
            int result = compareKeys(left.distance, left.tie, right.distance, right.tie);
            return result != 0 ? result : Integer.compare(left.runOrder, right.runOrder);
        });
    }

    private int compareKeys(long leftDistance, long leftTie, long rightDistance, long rightTie) {
        int result = Long.compare(leftDistance, rightDistance);
        if (descending) result = -result;
        return result != 0 ? result : Long.compare(leftTie, rightTie);
    }

    private Heapfile createRun() throws Exception {
        // MiniBase catalog names must fit MAX_NAME regardless of OS username.
        String name = "vsort_" + UUID.randomUUID().toString().replace("-", "");
        Heapfile run = new Heapfile(name);
        ownedFiles.add(run);
        return run;
    }

    private void deleteRun(Heapfile run) throws Exception {
        run.deleteFile();
        ownedFiles.remove(run);
    }

    private void closeInput() throws Exception {
        if (!inputClosed) {
            input.close();
            inputClosed = true;
        }
    }

    private void releaseArena() throws Exception {
        if (arena != null) {
            arena.close();
            arena = null;
        }
    }

    @Override
    public void close() throws SortException {
        closeFlag = true;
        Exception failure = null;
        try {
            closeInput();
        } catch (Exception error) {
            failure = error;
        }
        for (RunCursor cursor : finalCursors) cursor.close();
        finalCursors.clear();
        if (finalQueue != null) finalQueue.clear();
        try {
            releaseArena();
        } catch (Exception error) {
            if (failure == null) failure = error; else failure.addSuppressed(error);
        }
        for (Heapfile run : new ArrayList<>(ownedFiles)) {
            try {
                deleteRun(run);
            } catch (Exception error) {
                if (failure == null) failure = error; else failure.addSuppressed(error);
            }
        }
        if (failure != null) throw new SortException(failure, "Could not clean up vector sort");
    }

    private final class RunCursor {
        private final Scan scan;
        private final RID rid = new RID();
        private final int runOrder;
        private Tuple current;
        private long distance;
        private long tie;
        private boolean closed;

        RunCursor(Heapfile run, int order) throws Exception {
            runOrder = order;
            scan = run.openScan();
        }

        boolean advance() throws Exception {
            current = scan.getNext(rid);
            if (current == null) {
                close();
                return false;
            }
            current.setHdr(fieldCount, schema, stringSizes);
            distance = target.squaredDistanceTo(current.get100DVectFld(vectorField));
            tie = hasIntegerId ? current.getIntFld(1) : 0;
            return true;
        }

        void close() {
            if (!closed) {
                scan.closescan();
                closed = true;
            }
        }
    }

    /** Packed slots live in real pinned MiniBase pages. Sorting moves whole slots. */
    private final class Arena {
        private final byte[][] pages;
        private final PageId[] ids;
        private final int entryBytes = tupleSize + KEY_BYTES;
        private final int entriesPerPage = MINIBASE_PAGESIZE / entryBytes;
        private final byte[] swap = new byte[entryBytes];
        private int count;

        Arena(int pageCount) throws Exception {
            pages = new byte[pageCount][];
            ids = new PageId[pageCount];
            try {
                for (int i = 0; i < pageCount; i++) {
                    Page page = new Page();
                    PageId id = SystemDefs.JavabaseBM.newPage(page, 1);
                    if (id == null) throw new SortException("Could not allocate sort arena page");
                    ids[i] = id;
                    pages[i] = page.getpage();
                }
            } catch (Exception error) {
                try { close(); } catch (Exception cleanupError) { error.addSuppressed(cleanupError); }
                throw error;
            }
        }

        byte[] page(int index) { return pages[index / entriesPerPage]; }
        int offset(int index) { return (index % entriesPerPage) * entryBytes; }
        boolean isFull() { return count == pages.length * entriesPerPage; }

        void add(Tuple tuple, long ordinal) throws Exception {
            if (tuple.getLength() != tupleSize) throw new SortException("Input tuple layout changed");
            byte[] bytes = page(count);
            int start = offset(count);
            putLong(bytes, start, target.squaredDistanceTo(tuple.get100DVectFld(vectorField)));
            putLong(bytes, start + 8, hasIntegerId ? tuple.getIntFld(1) : 0);
            putLong(bytes, start + 16, ordinal);
            System.arraycopy(tuple.returnTupleByteArray(), tuple.getOffset(),
                    bytes, start + KEY_BYTES, tupleSize);
            count++;
        }

        int compare(int first, int second) {
            byte[] left = page(first), right = page(second);
            int a = offset(first), b = offset(second);
            int result = compareKeys(getLong(left, a), getLong(left, a + 8),
                    getLong(right, b), getLong(right, b + 8));
            return result != 0 ? result : Long.compare(getLong(left, a + 16), getLong(right, b + 16));
        }

        void swap(int first, int second) {
            byte[] left = page(first), right = page(second);
            int a = offset(first), b = offset(second);
            System.arraycopy(left, a, swap, 0, entryBytes);
            System.arraycopy(right, b, left, a, entryBytes);
            System.arraycopy(swap, 0, right, b, entryBytes);
        }

        void sort() {
            for (int root = count / 2 - 1; root >= 0; root--) sift(root, count);
            for (int end = count - 1; end > 0; end--) {
                swap(0, end);
                sift(0, end);
            }
        }

        void sift(int root, int end) {
            while (root < end / 2) {
                int child = root * 2 + 1;
                if (child + 1 < end && compare(child, child + 1) < 0) child++;
                if (compare(root, child) >= 0) return;
                swap(root, child);
                root = child;
            }
        }

        void close() throws Exception {
            Exception failure = null;
            for (int i = 0; i < ids.length; i++) {
                if (ids[i] != null) {
                    try {
                        SystemDefs.JavabaseBM.freePage(ids[i]);
                        ids[i] = null;
                    } catch (Exception error) {
                        if (failure == null) failure = error; else failure.addSuppressed(error);
                    }
                }
            }
            if (failure != null) throw failure;
        }
    }

    private static long getLong(byte[] bytes, int offset) {
        long value = 0;
        for (int i = 0; i < Long.BYTES; i++) value = (value << 8) | (bytes[offset + i] & 255L);
        return value;
    }

    private static void putLong(byte[] bytes, int offset, long value) {
        for (int i = Long.BYTES - 1; i >= 0; i--) {
            bytes[offset + i] = (byte) value;
            value >>>= 8;
        }
    }
}
