package commands;

import global.Convert;
import global.PageId;
import global.RID;
import global.SystemDefs;
import heap.Heapfile;
import heap.Scan;
import heap.Tuple;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Heap rows and a persistent index catalog for one named relation. */
final class ManagedTable {
    final String name;
    final String rowsName;
    final VectorTable layout;
    private final Heapfile rows;

    private ManagedTable(String name, VectorTable layout, Heapfile rows) {
        this.name = name;
        this.layout = layout;
        this.rows = rows;
        rowsName = "p3r_" + name;
    }

    static ManagedTable open(String name) throws Exception {
        validateName(name);
        String heap = "p3r_" + name;
        if (!exists(schemaName(name)) || !exists(heap)) throw new IOException("Table does not exist: " + name);
        VectorTable layout = VectorTable.open(schemaName(name), heap);
        return new ManagedTable(name, layout, new Heapfile(heap));
    }

    static long create(Path source, String name) throws Exception {
        validateName(name);
        String heap = "p3r_" + name;
        if (exists(schemaName(name)) || exists(heap) || exists(indexCatalog(name))) {
            throw new IOException("Table already exists: " + name);
        }
        VectorTable layout;
        try (VectorDataFile data = new VectorDataFile(source)) {
            int[] widths = new int[data.codes.length];
            Object[] row;
            while ((row = data.next()) != null) {
                for (int i = 0; i < widths.length; i++) {
                    if (row[i] instanceof String text) widths[i] = Math.max(widths[i], VectorDataFile.stringBytes(text));
                }
            }
            VectorTable minimum = VectorTable.forDatabase(data.codes, widths, name, 1, 1);
            int spare = VectorTable.maxRowBytes() - minimum.newTuple().getLength();
            for (int i = 0; i < widths.length; i++) {
                if (data.codes[i] == VectorDataFile.STRING && widths[i] < 32) {
                    int extra = Math.min(32 - widths[i], spare);
                    widths[i] += extra;
                    spare -= extra;
                }
            }
            layout = VectorTable.forDatabase(data.codes, widths, name, 1, 1);
        }
        ManagedTable table = new ManagedTable(name, layout, new Heapfile(heap));
        try {
            long count = table.writeRows(source, List.of());
            layout.save(schemaName(name));
            return count;
        } catch (Exception failure) {
            try {
                if (exists(schemaName(name))) new Heapfile(schemaName(name)).deleteFile();
                table.rows.deleteFile();
            } catch (Exception cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    long createIndex(int field, int layers, int hashes) throws Exception {
        if (field < 1 || field > layout.fieldCount || layers < 1 || hashes < 1) {
            throw new IOException("Expected a valid column number and positive L and h");
        }
        TableIndex.Definition definition = new TableIndex.Definition(field, layers, hashes);
        TableIndex index = TableIndex.create(name, layout, definition);
        try {
            long entries = 0;
            Scan scan = rows.openScan();
            try {
                RID rid = new RID();
                Tuple row;
                while ((row = scan.getNext(rid)) != null) {
                    row.setHdr(layout.fieldCount, layout.types, layout.stringSizes);
                    index.insert(row, rid);
                    entries++;
                }
            } finally {
                scan.closescan();
            }
            new Heapfile(indexCatalog(name)).insertRecord(definition.bytes());
            return entries;
        } catch (Exception failure) {
            try {
                index.destroy();
            } catch (Exception cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    TableIndex.Definition indexFor(int field) throws Exception {
        for (TableIndex.Definition index : indexes()) {
            if (index.field() == field) return index;
        }
        return null;
    }

    private List<TableIndex.Definition> indexes() throws Exception {
        List<TableIndex.Definition> definitions = new ArrayList<>();
        String catalog = indexCatalog(name);
        if (!exists(catalog)) return definitions;
        Scan scan = new Heapfile(catalog).openScan();
        try {
            RID rid = new RID();
            Tuple record;
            while ((record = scan.getNext(rid)) != null) {
                TableIndex.Definition index = TableIndex.Definition.read(record.getTupleByteArray());
                if (index.field() < 1 || index.field() > layout.fieldCount || index.layers() < 1 || index.hashes() < 1) {
                    throw new IOException("Invalid index metadata for " + name);
                }
                definitions.add(index);
            }
        } finally {
            scan.closescan();
        }
        return definitions;
    }

    private List<TableIndex> openIndexes() throws Exception {
        List<TableIndex> handles = new ArrayList<>();
        for (TableIndex.Definition definition : indexes()) {
            handles.add(TableIndex.open(name, layout, definition));
        }
        return handles;
    }

    long insert(Path input) throws Exception {
        // Validate all records before applying any updates to the existing table.
        try (VectorDataFile data = new VectorDataFile(input)) {
            requireSchema(data);
            Object[] values;
            while ((values = data.next()) != null) layout.validateValues(values);
        }
        return writeRows(input, openIndexes());
    }

    private long writeRows(Path input, List<TableIndex> indexes) throws Exception {
        Tuple row = layout.newTuple();
        try (VectorDataFile data = new VectorDataFile(input)) {
            requireSchema(data);
            long count = 0;
            Object[] values;
            while ((values = data.next()) != null) {
                layout.setValues(row, values);
                insertRow(row, indexes);
                count++;
            }
            return count;
        }
    }

    private void insertRow(Tuple row, List<TableIndex> indexes) throws Exception {
        RID rid = rows.insertRecord(row.getTupleByteArray());
        int applied = 0;
        try {
            for (; applied < indexes.size(); applied++) indexes.get(applied).insert(row, rid);
        } catch (Exception failure) {
            for (int i = applied - 1; i >= 0; i--) {
                try {
                    indexes.get(i).delete(row, rid);
                } catch (Exception cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            try {
                rows.deleteRecord(rid);
            } catch (Exception cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    long delete(Path input) throws Exception {
        try (VectorDataFile data = new VectorDataFile(input)) {
            requireSchema(data);
            while (data.nextDeletion() != null) {
                // Validate the whole condition file before deleting any rows.
            }
        }
        List<TableIndex> indexes = openIndexes();
        try (VectorDataFile data = new VectorDataFile(input)) {
            requireSchema(data);
            long count = 0;
            VectorDataFile.Deletion condition;
            while ((condition = data.nextDeletion()) != null) {
                count += deleteMatching(condition, indexes);
            }
            return count;
        }
    }

    private long deleteMatching(VectorDataFile.Deletion condition, List<TableIndex> indexes) throws Exception {
        String name = "del_" + UUID.randomUUID().toString().replace("-", "");
        Heapfile matches = new Heapfile(name);
        try {
            // Save addresses on disk and close the heap scan before removing any data pages.
            Scan source = rows.openScan();
            try {
                RID rid = new RID();
                byte[] address = new byte[2 * Integer.BYTES];
                Tuple row;
                while ((row = source.getNext(rid)) != null) {
                    row.setHdr(layout.fieldCount, layout.types, layout.stringSizes);
                    if (layout.compare(row, condition.field(), condition.value()) == 0) {
                        rid.writeToByteArray(address, 0);
                        matches.insertRecord(address);
                    }
                }
            } finally {
                source.closescan();
            }
            Scan targets = matches.openScan();
            try {
                long count = 0;
                RID scratchRid = new RID();
                Tuple target;
                while ((target = targets.getNext(scratchRid)) != null) {
                    byte[] address = target.getTupleByteArray();
                    RID rid = new RID(new PageId(Convert.getIntValue(Integer.BYTES, address)),
                            Convert.getIntValue(0, address));
                    deleteRow(rid, indexes);
                    count++;
                }
                return count;
            } finally {
                targets.closescan();
            }
        } finally {
            matches.deleteFile();
        }
    }

    private void deleteRow(RID rid, List<TableIndex> indexes) throws Exception {
        Tuple row = rows.getRecord(rid);
        if (row == null) throw new IOException("Could not read the row to delete");
        row.setHdr(layout.fieldCount, layout.types, layout.stringSizes);
        int applied = 0;
        try {
            for (; applied < indexes.size(); applied++) {
                if (!indexes.get(applied).delete(row, rid)) throw new IOException("Missing index entry for a row");
            }
            if (!rows.deleteRecord(rid)) throw new IOException("Could not delete the heap row");
        } catch (Exception failure) {
            for (int i = applied - 1; i >= 0; i--) {
                try {
                    indexes.get(i).insert(row, rid);
                } catch (Exception cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    private void requireSchema(VectorDataFile data) throws IOException {
        if (!Arrays.equals(layout.codes, data.codes)) throw new IOException("Input schema differs from table " + name);
    }

    private static boolean exists(String filename) throws Exception {
        return SystemDefs.JavabaseDB.get_file_entry(filename) != null;
    }

    private static String schemaName(String relation) { return "p3s_" + relation; }

    private static String indexCatalog(String relation) { return "p3i_" + relation; }

    private static void validateName(String name) throws IOException {
        if (!name.matches("[A-Za-z_][A-Za-z0-9_]{0,29}")) {
            throw new IOException("Table names need 1–30 letters, digits, or underscores and a letter or underscore first");
        }
    }
}
