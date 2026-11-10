package LSHFIndex;

import btree.KeyDataEntry;
import btree.LeafData;
import btree.Vector100DKey;
import global.AttrType;
import global.PageId;
import global.RID;
import global.SystemDefs;
import global.TupleOrder;
import global.Vector100Dtype;
import heap.Heapfile;
import heap.Tuple;
import iterator.FileScan;
import iterator.FldSpec;
import iterator.RelSpec;
import iterator.Sort;
import java.util.UUID;

/** Re-ranks the forest's candidates by exact distance using MiniBase's external sort. */
public final class LSHFFileNNScan extends LSHFFileScan {
    private static final AttrType[] SCHEMA = {
        new AttrType(AttrType.attrInteger),
        new AttrType(AttrType.attrInteger),
        new AttrType(AttrType.attrVector100D)
    };
    private static final short[] STRING_SIZES = new short[0];
    private static final short FIELD_COUNT = (short) SCHEMA.length;
    private static final int VECTOR_FIELD = 3;
    private static final FldSpec[] ALL_FIELDS = {
        new FldSpec(new RelSpec(RelSpec.outer), 1),
        new FldSpec(new RelSpec(RelSpec.outer), 2),
        new FldSpec(new RelSpec(RelSpec.outer), VECTOR_FIELD)
    };
    private final Sort sorted;
    private final long candidateCount;
    private final int prefixDepth;
    private Heapfile candidates;

    private LSHFFileNNScan(Sort sorted, Heapfile candidates, long candidateCount, int prefixDepth) {
        this.sorted = sorted;
        this.candidates = candidates;
        this.candidateCount = candidateCount;
        this.prefixDepth = prefixDepth;
    }

    static LSHFFileNNScan open(LSHFFile forest, Vector100Dtype target, int count) throws Exception {
        int pages = SystemDefs.JavabaseBM.getNumBuffers();
        if (pages < 8) throw new IllegalArgumentException("Nearest-neighbor scan needs at least 8 buffer pages");

        CandidateFile output = new CandidateFile();
        try {
            LSHFFile.CandidateStats stats = forest.visitNNCandidates(
                    new Vector100DKey(target), count, output::add);
            FileScan source = new FileScan(output.name, SCHEMA, STRING_SIZES,
                    FIELD_COUNT, FIELD_COUNT, ALL_FIELDS, null);
            try {
                Sort sorted = new Sort(SCHEMA, FIELD_COUNT, STRING_SIZES, source, VECTOR_FIELD,
                        new TupleOrder(TupleOrder.Ascending), Vector100Dtype.DIMENSIONS * Short.BYTES,
                        pages, target, count);
                return new LSHFFileNNScan(sorted, output.file, stats.acceptedCount(), stats.prefixDepth());
            } catch (Exception failure) {
                source.close();
                throw failure;
            }
        } catch (Exception failure) {
            try {
                output.file.deleteFile();
            } catch (Exception cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private static Vector100Dtype value(KeyDataEntry entry) {
        return ((Vector100DKey) entry.key).getKey();
    }

    /** Number of distinct indexed pairs sent to the sorter. */
    public long getCandidateCount() { return candidateCount; }

    /** Shortest prefix visited. Zero means a complete layer was scanned. */
    public int getPrefixDepth() { return prefixDepth; }

    @Override
    public KeyDataEntry get_next() throws Exception {
        if (candidates == null) return null;
        try {
            Tuple row = sorted.get_next();
            if (row == null) {
                close();
                return null;
            }
            Vector100DKey key = new Vector100DKey(row.get100DVectFld(VECTOR_FIELD));
            RID rid = new RID(new PageId(row.getIntFld(1)), row.getIntFld(2));
            if (sorted.closeFlag) close();
            return new KeyDataEntry(key, rid);
        } catch (Exception failure) {
            try {
                close();
            } catch (Exception cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    @Override
    public void close() throws Exception {
        if (candidates == null) return;
        Exception failure = null;
        try {
            sorted.close();
        } catch (Exception error) {
            failure = error;
        }
        try {
            candidates.deleteFile();
            candidates = null;
        } catch (Exception error) {
            if (failure == null) failure = error;
            else failure.addSuppressed(error);
        }
        if (failure != null) throw failure;
    }

    private static final class CandidateFile {
        private final String name = "lfnn_" + UUID.randomUUID().toString().replace("-", "");
        private final Tuple row = new Tuple();
        private final Heapfile file;

        CandidateFile() throws Exception {
            row.setHdr(FIELD_COUNT, SCHEMA, STRING_SIZES);
            file = new Heapfile(name);
        }

        boolean add(KeyDataEntry entry) throws Exception {
            RID rid = ((LeafData) entry.data).getData();
            row.setIntFld(1, rid.pageNo.pid);
            row.setIntFld(2, rid.slotNo);
            row.set100DVectFld(VECTOR_FIELD, value(entry));
            file.insertRecord(row.getTupleByteArray());
            return true;
        }
    }
}
