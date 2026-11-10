package index;

import LSHFIndex.LSHFFileScan;
import btree.KeyDataEntry;
import global.AttrType;
import global.IndexType;
import global.Vector100Dtype;
import heap.Tuple;
import iterator.CondExpr;
import iterator.FldSpec;

/** Inclusive vector range search with row predicates and projection. */
public final class RSIndexScan extends VectorIndexScan {
    private LSHFFileScan scan;

    public RSIndexScan(IndexType index, String relName, String indName, AttrType[] types,
                       short[] strSizes, int noInFlds, int noOutFlds, FldSpec[] outFlds,
                       CondExpr[] selects, int fldNum, Vector100Dtype query, int distance)
            throws IndexException {
        super(index, relName, indName, types, strSizes, noInFlds, noOutFlds,
                outFlds, selects, fldNum, query);
        try {
            scan = forest.LSHFFileRangeScan(target, distance);
        } catch (Exception failure) {
            throw new IndexException(failure, "Could not start the indexed range scan");
        }
    }

    @Override
    Tuple readNextRow() throws Exception {
        KeyDataEntry entry;
        while ((entry = scan.get_next()) != null) {
            Tuple row = qualifyingRow(entry);
            if (row != null) return row;
        }
        return null;
    }

    @Override
    void releaseScan() throws Exception {
        if (scan != null) {
            scan.close();
            scan = null;
        }
    }
}
