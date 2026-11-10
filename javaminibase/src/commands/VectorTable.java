package commands;

import global.AttrType;
import global.GlobalConst;
import global.RID;
import global.SystemDefs;
import global.Vector100Dtype;
import heap.HFPage;
import heap.Heapfile;
import heap.Scan;
import heap.Tuple;
import iterator.FldSpec;
import iterator.RelSpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import static commands.VectorDataFile.INTEGER;
import static commands.VectorDataFile.REAL;
import static commands.VectorDataFile.STRING;
import static commands.VectorDataFile.VECTOR;

/** Table layout and index naming information stored in the database. */
final class VectorTable {
    static final String ROWS = "vdb_rows";
    private static final String SCHEMA = "vdb_schema";
    private static final int FORMAT = 0x56444231; // VDB1

    final int[] codes;
    final AttrType[] types;
    final short fieldCount;
    final short[] stringSizes;
    final int hashes;
    final int layers;
    final int vectorFields;
    private final int[] widths;
    private final String indexBase;

    static VectorTable forDatabase(int[] codes, int[] widths, String filename, int hashes, int layers)
            throws IOException {
        String base = filename.replaceAll("[^ -~]", "_");
        if (base.isBlank()) base = "database";
        int maxLength = GlobalConst.MAX_NAME - 1 - suffix(codes.length, hashes, layers).length();
        return new VectorTable(codes, widths, base.substring(0, Math.min(base.length(), maxLength)),
                hashes, layers);
    }

    private VectorTable(int[] codes, int[] widths, String indexBase, int hashes, int layers)
            throws IOException {
        if (codes.length < 1 || codes.length > Short.MAX_VALUE || hashes < 1 || layers < 1
                || indexBase.isBlank() || indexBase.length() + suffix(codes.length, hashes, layers).length()
                >= GlobalConst.MAX_NAME) {
            throw new IOException("Invalid table schema or index configuration");
        }
        this.codes = codes.clone();
        this.widths = widths.clone();
        this.indexBase = indexBase;
        this.hashes = hashes;
        this.layers = layers;
        fieldCount = (short) codes.length;
        types = new AttrType[fieldCount];
        long rowBytes = (fieldCount + 2) * Short.BYTES;
        int strings = 0;
        int vectors = 0;
        for (int i = 0; i < fieldCount; i++) {
            switch (codes[i]) {
                case INTEGER -> {
                    types[i] = new AttrType(AttrType.attrInteger);
                    rowBytes += Integer.BYTES;
                }
                case REAL -> {
                    types[i] = new AttrType(AttrType.attrReal);
                    rowBytes += Float.BYTES;
                }
                case STRING -> {
                    types[i] = new AttrType(AttrType.attrString);
                    strings++;
                    rowBytes += (long) widths[i] + Short.BYTES;
                }
                case VECTOR -> {
                    types[i] = new AttrType(AttrType.attrVector100D);
                    vectors++;
                    rowBytes += (long) Vector100Dtype.DIMENSIONS * Short.BYTES;
                }
                default -> throw new IOException("Unknown field type code " + codes[i]);
            }
        }
        int maxRow = maxRowBytes();
        if (rowBytes > maxRow) {
            throw new IOException("The row layout needs " + rowBytes
                    + " bytes. A heap record on these pages can hold " + maxRow);
        }
        stringSizes = new short[strings];
        int stringIndex = 0;
        for (int i = 0; i < fieldCount; i++) {
            if (codes[i] == STRING) stringSizes[stringIndex++] = (short) widths[i];
        }
        vectorFields = vectors;
    }

    static int maxRowBytes() {
        return Math.min(GlobalConst.MINIBASE_PAGESIZE, GlobalConst.MAX_SPACE)
                - HFPage.DPFIXED - HFPage.SIZE_OF_SLOT;
    }

    String indexName(int field) {
        return indexBase + suffix(field, hashes, layers);
    }

    private static String suffix(int field, int hashes, int layers) {
        return "_" + field + "_" + hashes + "_" + layers;
    }

    Tuple newTuple() throws Exception {
        Tuple tuple = new Tuple();
        tuple.setHdr(fieldCount, types, stringSizes);
        return tuple;
    }

    void setValues(Tuple tuple, Object[] values) throws Exception {
        validateValues(values);
        for (int i = 0; i < fieldCount; i++) {
            int field = i + 1;
            switch (codes[i]) {
                case INTEGER -> tuple.setIntFld(field, (Integer) values[i]);
                case REAL -> tuple.setFloFld(field, (Float) values[i]);
                case STRING -> tuple.setStrFld(field, (String) values[i]);
                case VECTOR -> tuple.set100DVectFld(field, (Vector100Dtype) values[i]);
                default -> throw new IllegalStateException("Unknown field code");
            }
        }
    }

    void validateValues(Object[] values) throws IOException {
        for (int i = 0; i < fieldCount; i++) {
            if (codes[i] == STRING && VectorDataFile.stringBytes((String) values[i]) > widths[i]) {
                throw new IOException("String field " + (i + 1) + " exceeds its stored width of "
                        + widths[i] + " bytes");
            }
        }
    }

    Object value(Tuple tuple, int field) throws Exception {
        return switch (codes[field - 1]) {
            case INTEGER -> tuple.getIntFld(field);
            case REAL -> tuple.getFloFld(field);
            case STRING -> tuple.getStrFld(field);
            case VECTOR -> tuple.get100DVectFld(field);
            default -> throw new IllegalStateException("Unknown field code");
        };
    }

    int compare(Tuple row, int field, Object target) throws Exception {
        Object actual = value(row, field);
        return switch (codes[field - 1]) {
            case INTEGER -> Integer.compare((Integer) actual, (Integer) target);
            case REAL -> {
                float left = (Float) actual;
                float right = (Float) target;
                yield left == right ? 0 : Float.compare(left, right);
            }
            case STRING -> ((String) actual).compareTo((String) target);
            case VECTOR -> Long.signum(((Vector100Dtype) actual).squaredDistanceTo((Vector100Dtype) target));
            default -> throw new IllegalStateException("Unknown field code");
        };
    }

    FldSpec[] projection(int[] selected) throws IOException {
        FldSpec[] fields = new FldSpec[selected == null ? fieldCount : selected.length];
        for (int i = 0; i < fields.length; i++) {
            int field = selected == null ? i + 1 : selected[i];
            if (field < 1 || field > fieldCount) {
                throw new IOException("Output field " + field + " is outside the table schema");
            }
            fields[i] = new FldSpec(new RelSpec(RelSpec.outer), field);
        }
        return fields;
    }

    void save() throws Exception {
        save(SCHEMA);
    }

    void save(String schemaName) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream data = new DataOutputStream(bytes)) {
            data.writeInt(FORMAT);
            data.writeInt(hashes);
            data.writeInt(layers);
            data.writeUTF(indexBase);
            data.writeShort(fieldCount);
            for (int i = 0; i < fieldCount; i++) {
                data.writeByte(codes[i]);
                if (codes[i] == STRING) data.writeShort(widths[i]);
            }
        }
        new Heapfile(schemaName).insertRecord(bytes.toByteArray());
    }

    static VectorTable open() throws Exception {
        return open(SCHEMA, ROWS);
    }

    static VectorTable open(String schemaName, String rowsName) throws Exception {
        if (SystemDefs.JavabaseDB.get_file_entry(schemaName) == null
                || SystemDefs.JavabaseDB.get_file_entry(rowsName) == null) {
            throw new IOException("Missing table schema or heap file");
        }
        Scan scan = new Heapfile(schemaName).openScan();
        try {
            Tuple metadata = scan.getNext(new RID());
            if (metadata == null) throw new IOException("Missing table schema record");
            try (DataInputStream data = new DataInputStream(
                    new ByteArrayInputStream(metadata.getTupleByteArray()))) {
                if (data.readInt() != FORMAT) throw new IOException("Unknown table schema format");
                int hashes = data.readInt();
                int layers = data.readInt();
                String base = data.readUTF();
                int count = data.readUnsignedShort();
                int[] codes = new int[count];
                int[] widths = new int[count];
                for (int i = 0; i < count; i++) {
                    codes[i] = data.readUnsignedByte();
                    if (codes[i] == STRING) widths[i] = data.readUnsignedShort();
                }
                if (data.available() != 0) throw new IOException("Unexpected bytes in table schema");
                return new VectorTable(codes, widths, base, hashes, layers);
            }
        } finally {
            scan.closescan();
        }
    }
}
