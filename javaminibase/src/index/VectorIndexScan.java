package index;

import LSHFIndex.LSHFFile;
import btree.KeyDataEntry;
import btree.LeafData;
import btree.Vector100DKey;
import global.AttrType;
import global.IndexType;
import global.RID;
import global.SystemDefs;
import global.Vector100Dtype;
import heap.Heapfile;
import heap.Tuple;
import iterator.CondExpr;
import iterator.FldSpec;
import iterator.Iterator;
import iterator.PredEval;
import iterator.Projection;
import iterator.RelSpec;
import iterator.TupleUtils;
import java.util.Arrays;

/** Shared tuple retrieval, predicate evaluation, and projection for vector indexes. */
abstract class VectorIndexScan extends Iterator {
    final LSHFFile forest;
    final Vector100DKey target;
    final AttrType[] types;
    final short[] stringSizes;
    final short fieldCount;
    final int vectorField;
    private final Heapfile relation;
    private final FldSpec[] outputFields;
    private final CondExpr[] selects;
    private final int rowLength;
    private final Tuple output = new Tuple();

    VectorIndexScan(IndexType index, String relName, String indName, AttrType[] types,
                    short[] strSizes, int noInFlds, int noOutFlds, FldSpec[] outFlds,
                    CondExpr[] selects, int fldNum, Vector100Dtype query) throws IndexException {
        if (index == null || index.indexType != IndexType.LSHFIndex) {
            throw new IndexException("Vector index scans require IndexType.LSHFIndex");
        }
        if (types == null || noInFlds < 1 || noInFlds > Short.MAX_VALUE
                || noInFlds > types.length || fldNum < 1 || fldNum > noInFlds
                || types[fldNum - 1] == null || types[fldNum - 1].attrType != AttrType.attrVector100D) {
            throw new IndexException("Expected a vector field in the input schema");
        }
        if (outFlds == null || noOutFlds < 1 || noOutFlds > Short.MAX_VALUE
                || noOutFlds > outFlds.length || query == null) {
            throw new IndexException("Expected output fields and a query vector");
        }
        if (relName == null || relName.isBlank() || SystemDefs.JavabaseDB == null) {
            throw new IndexException("Open the MiniBase database and name an existing relation");
        }

        fieldCount = (short) noInFlds;
        vectorField = fldNum;
        target = new Vector100DKey(query);
        this.types = new AttrType[noInFlds];
        for (int i = 0; i < noInFlds; i++) {
            if (types[i] == null) throw new IndexException("Missing input field type");
            this.types[i] = new AttrType(types[i].attrType);
        }
        stringSizes = strSizes == null ? new short[0] : strSizes.clone();
        this.selects = selects == null || selects.length == 0
                ? null : Arrays.copyOf(selects, selects.length + 1);
        outputFields = new FldSpec[noOutFlds];
        for (int i = 0; i < noOutFlds; i++) {
            FldSpec field = outFlds[i];
            if (field == null || field.relation == null || field.relation.key != RelSpec.outer
                    || field.offset < 1 || field.offset > noInFlds) {
                throw new IndexException("Output fields must refer to the input relation");
            }
            outputFields[i] = new FldSpec(new RelSpec(RelSpec.outer), field.offset);
        }

        try {
            Tuple prototype = new Tuple();
            prototype.setHdr(fieldCount, this.types, stringSizes);
            rowLength = prototype.getLength();
            TupleUtils.setup_op_tuple(output, new AttrType[noOutFlds], this.types,
                    fieldCount, stringSizes, outputFields, noOutFlds);
            if (SystemDefs.JavabaseDB.get_file_entry(relName) == null) {
                throw new IndexException("Relation does not exist: " + relName);
            }
            forest = new LSHFFile(indName);
            relation = new Heapfile(relName);
        } catch (IndexException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IndexException(failure, "Could not open the vector index scan");
        }
    }

    final Tuple qualifyingRow(KeyDataEntry entry) throws Exception {
        RID rid = ((LeafData) entry.data).getData();
        Tuple row = relation.getRecord(rid);
        if (row == null || row.getLength() != rowLength) {
            throw new IndexException("Index RID does not identify a row with the expected schema");
        }
        row.setHdr(fieldCount, types, stringSizes);
        Vector100Dtype indexed = ((Vector100DKey) entry.key).getKey();
        if (indexed.squaredDistanceTo(row.get100DVectFld(vectorField)) != 0) {
            throw new IndexException("Index key differs from the stored vector at RID "
                    + rid.pageNo.pid + "/" + rid.slotNo);
        }
        return PredEval.Eval(selects, row, null, types, null) ? row : null;
    }

    abstract Tuple readNextRow() throws Exception;

    abstract void releaseScan() throws Exception;

    /** The projected tuple is reused on the next call, as in FileScan. */
    @Override
    public final Tuple get_next() throws IndexException {
        if (closeFlag) return null;
        try {
            Tuple row = readNextRow();
            if (row == null) {
                close();
                return null;
            }
            Projection.Project(row, types, output, outputFields, outputFields.length);
            return output;
        } catch (Exception failure) {
            try {
                close();
            } catch (IndexException cleanup) {
                failure.addSuppressed(cleanup);
            }
            if (failure instanceof IndexException indexFailure) throw indexFailure;
            throw new IndexException(failure, "Could not read a row through the vector index");
        }
    }

    @Override
    public final void close() throws IndexException {
        closeFlag = true;
        try {
            releaseScan();
        } catch (Exception failure) {
            throw new IndexException(failure, "Could not close the vector index scan");
        }
    }
}
