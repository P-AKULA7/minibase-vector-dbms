package iterator;

import LSHFIndex.LSHFFile;
import LSHFIndex.LSHFFileScan;
import btree.BTFileScan;
import btree.BTreeFile;
import btree.IntegerKey;
import btree.KeyClass;
import btree.KeyDataEntry;
import btree.LeafData;
import btree.OrderedScalarKey;
import btree.Vector100DKey;
import global.AttrOperator;
import global.AttrType;
import global.IndexType;
import global.RID;
import global.SystemDefs;
import global.Vector100Dtype;
import heap.Heapfile;
import heap.Scan;
import heap.Tuple;
import java.util.Arrays;

/** Nested-loop join with a B+ tree, LSH forest, or heap scan on the right. */
public final class INLJoins extends Iterator {
    private final AttrType[] leftTypes;
    private final AttrType[] rightTypes;
    private final short[] rightStrings;
    private final CondExpr[] predicates;
    private final CondExpr[] rightFilter;
    private final FldSpec[] projection;
    private final Iterator outer;
    private final int pages;
    private final String indexName;
    private final Probe probe;
    private final Heapfile right;
    private final LSHFFile forest;
    private final int rightRowBytes;
    private final Tuple output = new Tuple();
    private final RID heapRid = new RID();

    private Tuple leftRow;
    private Scan heap;
    private LSHFFileScan range;
    private BTreeFile tree;
    private BTFileScan keys;

    public INLJoins(AttrType[] in1, int len_in1, short[] t1_str_sizes,
                   AttrType[] in2, int len_in2, short[] t2_str_sizes,
                   int amt_of_mem, Iterator am1, String relationName,
                   IndexType index, String indexName, CondExpr[] outFilter,
                   CondExpr[] rightFilter, FldSpec[] proj_list, int n_out_flds)
            throws JoinsException {
        if (in1 == null || in2 == null || len_in1 < 1 || len_in1 > in1.length
                || len_in2 < 1 || len_in2 > in2.length || len_in2 > Short.MAX_VALUE
                || proj_list == null || n_out_flds < 1 || n_out_flds > proj_list.length
                || am1 == null || index == null || SystemDefs.JavabaseBM == null) {
            throw new JoinsException(null, "Invalid join inputs or database");
        }
        int mode = index.indexType;
        if (mode != IndexType.None && mode != IndexType.B_Index && mode != IndexType.LSHFIndex) {
            throw new JoinsException(null, "Expected a heap scan, B+ tree, or LSH forest");
        }
        leftTypes = Arrays.copyOf(in1, len_in1);
        rightTypes = Arrays.copyOf(in2, len_in2);
        rightStrings = t2_str_sizes == null ? new short[0] : t2_str_sizes.clone();
        predicates = terminated(outFilter);
        this.rightFilter = terminated(rightFilter);
        projection = Arrays.copyOf(proj_list, n_out_flds);
        outer = am1;
        pages = amt_of_mem;
        this.indexName = indexName;
        probe = findProbe(mode);
        int minimum = probe == null ? 2 : 4;
        if (pages < minimum || pages > SystemDefs.JavabaseBM.getNumBuffers()) {
            throw new JoinsException(null, "The join budget must fit the active buffer pool and allow at least "
                    + minimum + " pages");
        }

        try {
            short[] leftStrings = t1_str_sizes == null ? new short[0] : t1_str_sizes;
            TupleUtils.setup_op_tuple(output, new AttrType[n_out_flds], leftTypes, len_in1,
                    rightTypes, len_in2, leftStrings, rightStrings, projection, n_out_flds);
            Tuple prototype = new Tuple();
            prototype.setHdr((short) len_in2, rightTypes, rightStrings);
            rightRowBytes = prototype.getLength();
            if (relationName == null || SystemDefs.JavabaseDB.get_file_entry(relationName) == null) {
                throw new JoinsException(null, "Right relation does not exist: " + relationName);
            }
            if (probe != null && (indexName == null || SystemDefs.JavabaseDB.get_file_entry(indexName) == null)) {
                throw new JoinsException(null, "Right index does not exist: " + indexName);
            }
            right = new Heapfile(relationName);
            forest = probe != null && mode == IndexType.LSHFIndex ? new LSHFFile(indexName) : null;
        } catch (Exception failure) {
            if (failure instanceof JoinsException joinFailure) throw joinFailure;
            throw new JoinsException(failure, "Could not open the join");
        }
    }

    private static CondExpr[] terminated(CondExpr[] expressions) {
        return expressions == null ? null : Arrays.copyOf(expressions, expressions.length + 1);
    }

    private Probe findProbe(int mode) {
        if (mode == IndexType.None || predicates == null) return null;
        Probe chosen = null;
        for (CondExpr condition : predicates) {
            if (condition == null) break;
            // A disjunction cannot restrict the index to one of its branches.
            if (condition.next != null || condition.type1 == null || condition.type2 == null
                    || condition.type1.attrType != AttrType.attrSymbol
                    || condition.type2.attrType != AttrType.attrSymbol || condition.op == null) continue;
            FldSpec a = condition.operand1.symbol;
            FldSpec b = condition.operand2.symbol;
            if (a == null || b == null || a.relation == null || b.relation == null) continue;
            boolean leftFirst = a.relation.key == RelSpec.outer && b.relation.key == RelSpec.innerRel;
            boolean rightFirst = a.relation.key == RelSpec.innerRel && b.relation.key == RelSpec.outer;
            if (!leftFirst && !rightFirst) continue;
            int leftField = leftFirst ? a.offset : b.offset;
            int rightField = leftFirst ? b.offset : a.offset;
            if (leftField < 1 || leftField > leftTypes.length
                    || rightField < 1 || rightField > rightTypes.length) continue;
            int type = leftTypes[leftField - 1].attrType;
            if (type != rightTypes[rightField - 1].attrType) continue;
            int operator = condition.op.attrOperator;
            if (mode == IndexType.LSHFIndex) {
                if (type != AttrType.attrVector100D || condition.distance < 0
                        || (operator != AttrOperator.aopEQ && operator != AttrOperator.aopLE
                        && operator != AttrOperator.aopLT)) continue;
            } else {
                if (type != AttrType.attrInteger && type != AttrType.attrReal && type != AttrType.attrString) continue;
                if (operator != AttrOperator.aopEQ && operator != AttrOperator.aopLE
                        && operator != AttrOperator.aopLT && operator != AttrOperator.aopGE
                        && operator != AttrOperator.aopGT) continue;
                if (leftFirst) operator = reverse(operator);
            }
            // The public API identifies the right index by name. An ambiguous field uses the heap.
            if (chosen != null && chosen.rightField != rightField) return null;
            chosen = new Probe(leftField, rightField, type, operator, condition.distance);
        }
        return chosen;
    }

    private static int reverse(int operator) {
        return switch (operator) {
            case AttrOperator.aopLT -> AttrOperator.aopGT;
            case AttrOperator.aopLE -> AttrOperator.aopGE;
            case AttrOperator.aopGT -> AttrOperator.aopLT;
            case AttrOperator.aopGE -> AttrOperator.aopLE;
            default -> operator;
        };
    }

    private void openRight() throws Exception {
        int pinned = SystemDefs.JavabaseBM.getNumBuffers() - SystemDefs.JavabaseBM.getNumUnpinnedBuffers();
        int needed = probe == null ? 2 : 4;
        if (pinned + needed > pages) {
            throw new JoinsException(null, "The outer iterator leaves too few buffer pages for the inner scan");
        }
        if (probe == null) {
            heap = right.openScan();
        } else if (forest != null) {
            Vector100Dtype vector = leftRow.get100DVectFld(probe.leftField);
            range = forest.LSHFFileRangeScan(new Vector100DKey(vector), probe.distance);
        } else {
            tree = new BTreeFile(indexName);
            KeyClass key = scalarKey();
            KeyClass low = switch (probe.operator) {
                case AttrOperator.aopEQ, AttrOperator.aopGT, AttrOperator.aopGE -> key;
                default -> null;
            };
            KeyClass high = switch (probe.operator) {
                case AttrOperator.aopEQ, AttrOperator.aopLT, AttrOperator.aopLE -> key;
                default -> null;
            };
            keys = tree.new_scan(low, high);
        }
    }

    private KeyClass scalarKey() throws Exception {
        int keyType = tree.getKeyType();
        if (keyType == AttrType.attrInteger && probe.type == AttrType.attrInteger) {
            return new IntegerKey(leftRow.getIntFld(probe.leftField));
        }
        if (keyType != AttrType.attrString) throw new JoinsException(null, "Incompatible B+ tree key type");
        Object value = switch (probe.type) {
            case AttrType.attrInteger -> leftRow.getIntFld(probe.leftField);
            case AttrType.attrReal -> leftRow.getFloFld(probe.leftField);
            case AttrType.attrString -> leftRow.getStrFld(probe.leftField);
            default -> throw new IllegalStateException("Expected a scalar join field");
        };
        return OrderedScalarKey.encode(probe.type, value, tree.getMaxKeySize());
    }

    private Tuple nextRight() throws Exception {
        if (heap != null) {
            Tuple row = heap.getNext(heapRid);
            if (row != null) prepareRight(row);
            return row;
        }
        KeyDataEntry entry = range != null ? range.get_next() : keys.get_next();
        if (entry == null) return null;
        Tuple row = right.getRecord(((LeafData) entry.data).getData());
        prepareRight(row);
        if (range != null && ((Vector100DKey) entry.key).getKey()
                .squaredDistanceTo(row.get100DVectFld(probe.rightField)) != 0) {
            throw new JoinsException(null, "The vector index key differs from the right row");
        }
        return row;
    }

    private void prepareRight(Tuple row) throws Exception {
        if (row == null || row.getLength() != rightRowBytes) {
            throw new JoinsException(null, "Could not fetch a right row with the expected layout");
        }
        row.setHdr((short) rightTypes.length, rightTypes, rightStrings);
    }

    @Override
    public Tuple get_next() throws Exception {
        if (closeFlag) return null;
        try {
            while (true) {
                if (leftRow == null) {
                    leftRow = outer.get_next();
                    if (leftRow == null) {
                        close();
                        return null;
                    }
                    openRight();
                }
                Tuple row;
                while ((row = nextRight()) != null) {
                    if (PredEval.Eval(rightFilter, row, null, rightTypes, null)
                            && PredEval.Eval(predicates, leftRow, row, leftTypes, rightTypes)) {
                        Projection.Join(leftRow, leftTypes, row, rightTypes, output, projection, projection.length);
                        return output;
                    }
                }
                closeRight();
                leftRow = null;
            }
        } catch (Exception failure) {
            try {
                close();
            } catch (Exception cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void closeRight() throws Exception {
        if (heap != null) {
            heap.closescan();
            heap = null;
        } else if (range != null) {
            range.close();
            range = null;
        } else if (tree != null) {
            try {
                if (keys != null) keys.DestroyBTreeFileScan();
            } finally {
                tree.close();
                tree = null;
                keys = null;
            }
        }
    }

    @Override
    public void close() throws JoinsException {
        if (closeFlag) return;
        closeFlag = true;
        Exception failure = null;
        try {
            closeRight();
        } catch (Exception error) {
            failure = error;
        }
        try {
            outer.close();
        } catch (Exception error) {
            if (failure == null) failure = error;
            else failure.addSuppressed(error);
        }
        leftRow = null;
        if (failure != null) throw new JoinsException(failure, "Could not close the join");
    }

    private record Probe(int leftField, int rightField, int type, int operator, int distance) {}
}
