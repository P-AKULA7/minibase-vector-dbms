package LSHFIndex;

import btree.KeyDataEntry;

/** A scan over vector keys and the RIDs of their rows. */
public abstract class LSHFFileScan implements AutoCloseable {
    /** Returns the next vector/RID pair, or null at the end of the scan. */
    public abstract KeyDataEntry get_next() throws Exception;

    @Override
    public abstract void close() throws Exception;
}
