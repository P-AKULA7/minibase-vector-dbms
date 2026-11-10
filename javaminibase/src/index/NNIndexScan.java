package index;

import LSHFIndex.LSHFFile;
import global.AttrType;
import global.IndexType;
import global.SystemDefs;
import global.TupleOrder;
import global.Vector100Dtype;
import heap.Heapfile;
import heap.Tuple;
import iterator.CondExpr;
import iterator.FileScan;
import iterator.FldSpec;
import iterator.RelSpec;
import iterator.Sort;
import java.util.UUID;

/** Nearest-neighbor search that applies row predicates before ranking and limiting. */
public final class NNIndexScan extends VectorIndexScan {
    private final int count;
    private final int bufferPages;
    private LSHFFile.CandidateStats stats = new LSHFFile.CandidateStats(0, -1);
    private Heapfile candidates;
    private Sort sorted;

    public NNIndexScan(IndexType index, String relName, String indName, AttrType[] types,
                       short[] strSizes, int noInFlds, int noOutFlds, FldSpec[] outFlds,
                       CondExpr[] selects, int fldNum, Vector100Dtype query, int count)
            throws IndexException {
        super(index, relName, indName, types, strSizes, noInFlds, noOutFlds,
                outFlds, selects, fldNum, query);
        if (count < 0) throw new IndexException("Neighbor count must be nonnegative");
        bufferPages = SystemDefs.JavabaseBM.getNumBuffers();
        if (bufferPages < 8) throw new IndexException("Nearest-neighbor scan needs at least 8 buffer pages");
        this.count = count;
    }

    /** After the first read, reports qualifying candidates and the shortest prefix used. */
    public LSHFFile.CandidateStats getCandidateStats() { return stats; }

    @Override
    Tuple readNextRow() throws Exception {
        if (sorted == null) initialize();
        return sorted.get_next();
    }

    private void initialize() throws Exception {
        String name = "nnrows_" + UUID.randomUUID().toString().replace("-", "");
        candidates = new Heapfile(name);
        stats = forest.visitNNCandidates(target, count, entry -> {
            Tuple row = qualifyingRow(entry);
            if (row == null) return false;
            candidates.insertRecord(row.getTupleByteArray());
            return true;
        });

        FldSpec[] allFields = new FldSpec[fieldCount];
        for (int i = 0; i < allFields.length; i++) {
            allFields[i] = new FldSpec(new RelSpec(RelSpec.outer), i + 1);
        }
        FileScan source = new FileScan(name, types, stringSizes, fieldCount, fieldCount, allFields, null);
        try {
            sorted = new Sort(types, fieldCount, stringSizes, source, vectorField,
                    new TupleOrder(TupleOrder.Ascending), Vector100Dtype.DIMENSIONS * Short.BYTES,
                    bufferPages, target.getKey(), count);
        } catch (Exception failure) {
            source.close();
            throw failure;
        }
    }

    @Override
    void releaseScan() throws Exception {
        Exception failure = null;
        if (sorted != null) {
            try {
                sorted.close();
                sorted = null;
            } catch (Exception error) {
                failure = error;
            }
        }
        if (candidates != null) {
            try {
                candidates.deleteFile();
                candidates = null;
            } catch (Exception error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
        }
        if (failure != null) throw failure;
    }
}
