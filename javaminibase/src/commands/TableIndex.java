package commands;

import LSHFIndex.LSHFFile;
import btree.BTreeFile;
import btree.DeleteFashion;
import btree.KeyClass;
import btree.OrderedScalarKey;
import btree.Vector100DKey;
import global.AttrType;
import global.GlobalConst;
import global.RID;
import global.SystemDefs;
import global.Vector100Dtype;
import heap.HFPage;
import heap.Tuple;
import java.io.IOException;
import java.nio.ByteBuffer;

/** One index registered for a named table. */
final class TableIndex {
    private static final int KEY_BYTES =
            (Math.min(GlobalConst.MINIBASE_PAGESIZE, GlobalConst.MAX_SPACE) - HFPage.DPFIXED) / 2
                    - HFPage.SIZE_OF_SLOT - 2 * Integer.BYTES;

    record Definition(int field, int layers, int hashes) {
        String name(String relation) {
            return "p3x_" + relation + "_" + field + "_" + layers + "_" + hashes;
        }

        byte[] bytes() {
            return ByteBuffer.allocate(3 * Integer.BYTES).putInt(field).putInt(layers).putInt(hashes).array();
        }

        static Definition read(byte[] record) throws IOException {
            if (record.length != 3 * Integer.BYTES) throw new IOException("Invalid index catalog entry");
            ByteBuffer bytes = ByteBuffer.wrap(record);
            return new Definition(bytes.getInt(), bytes.getInt(), bytes.getInt());
        }
    }

    private final VectorTable layout;
    private final Definition definition;
    private final String name;
    private final int code;
    private final LSHFFile forest;

    private TableIndex(VectorTable layout, Definition definition, String name, LSHFFile forest) {
        this.layout = layout;
        this.definition = definition;
        this.name = name;
        this.forest = forest;
        code = layout.types[definition.field - 1].attrType;
    }

    static TableIndex create(String relation, VectorTable layout, Definition definition) throws Exception {
        String name = definition.name(relation);
        if (name.length() >= GlobalConst.MAX_NAME) throw new IOException("Index name exceeds the catalog limit");
        if (SystemDefs.JavabaseDB.get_file_entry(name) != null) throw new IOException("Index already exists");
        if (layout.codes[definition.field - 1] == VectorDataFile.VECTOR) {
            LSHFFile forest = new LSHFFile(name, definition.hashes, definition.layers);
            return new TableIndex(layout, definition, name, forest);
        }
        BTreeFile tree = new BTreeFile(name, AttrType.attrString, KEY_BYTES, DeleteFashion.NAIVE_DELETE);
        tree.close();
        return new TableIndex(layout, definition, name, null);
    }

    static TableIndex open(String relation, VectorTable layout, Definition definition) throws Exception {
        String name = definition.name(relation);
        if (SystemDefs.JavabaseDB.get_file_entry(name) == null) throw new IOException("Missing index " + name);
        LSHFFile forest = layout.codes[definition.field - 1] == VectorDataFile.VECTOR ? new LSHFFile(name) : null;
        return new TableIndex(layout, definition, name, forest);
    }

    void insert(Tuple row, RID rid) throws Exception {
        Object value = layout.value(row, definition.field);
        if (forest != null) {
            forest.insert(new Vector100DKey((Vector100Dtype) value), rid);
            return;
        }
        BTreeFile tree = new BTreeFile(name);
        try {
            tree.insert(scalarKey(code, value), rid);
        } finally {
            tree.close();
        }
    }

    boolean delete(Tuple row, RID rid) throws Exception {
        Object value = layout.value(row, definition.field);
        if (forest != null) return forest.Delete(new Vector100DKey((Vector100Dtype) value), rid);
        BTreeFile tree = new BTreeFile(name);
        try {
            return tree.Delete(scalarKey(code, value), rid);
        } finally {
            tree.close();
        }
    }

    void destroy() throws Exception {
        if (forest != null) forest.destroyFile();
        else new BTreeFile(name).destroyFile();
    }

    static KeyClass scalarKey(int code, Object value) {
        return OrderedScalarKey.encode(code, value, KEY_BYTES);
    }
}
