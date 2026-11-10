package commands;

import LSHFIndex.LSHFFile;
import btree.Vector100DKey;
import diskmgr.PCounter;
import global.GlobalConst;
import global.RID;
import global.SystemDefs;
import global.Vector100Dtype;
import heap.Heapfile;
import heap.Tuple;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;

/** Phase II batchinsert h L DATAFILENAME DBNAME. */
public final class BatchInsert {
    private BatchInsert() {}

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Exception failure) {
            System.err.println("batchinsert: " + failure.getMessage());
            System.exit(1);
        }
    }

    private static void run(String[] args) throws Exception {
        if (args.length != 4) {
            throw new IllegalArgumentException("Usage: batchinsert h L DATAFILENAME DBNAME");
        }
        int hashes = Integer.parseInt(args[0]);
        int layers = Integer.parseInt(args[1]);
        if (hashes < 1 || layers < 1) throw new IllegalArgumentException("h and L must be positive");
        Path input = Path.of(args[2]);
        Path database = Path.of(args[3]).toAbsolutePath().normalize();
        if (Files.exists(database, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Database already exists at " + database);
        }

        LoadPlan plan = inspect(input, database.getFileName().toString(), hashes, layers);
        PCounter.Snapshot before = PCounter.snapshot();
        Path directory = Files.createTempDirectory(database.getParent(), ".minibase-load-");
        Path staged = directory.resolve("table.db");
        try {
            new SystemDefs(staged.toString(), plan.pages, GlobalConst.NUMBUF, "Clock");
            try {
                insert(input, plan);
                SystemDefs.JavabaseBM.flushAllPages();
            } finally {
                SystemDefs.JavabaseDB.closeDB();
            }
            // Publish only the completed database. A competing loader cannot replace this path.
            Files.createLink(database, staged);
        } finally {
            Files.deleteIfExists(staged);
            Files.deleteIfExists(directory);
        }

        PCounter.Snapshot io = PCounter.snapshot().since(before);
        System.out.println("Rows inserted = " + plan.rows);
        System.out.println("Page reads = " + io.reads());
        System.out.println("Page writes = " + io.writes());
    }

    private static LoadPlan inspect(Path input, String name, int hashes, int layers) throws Exception {
        try (VectorDataFile data = new VectorDataFile(input)) {
            int[] widths = new int[data.codes.length];
            long rows = 0;
            Object[] values;
            while ((values = data.next()) != null) {
                for (int i = 0; i < widths.length; i++) {
                    if (values[i] instanceof String text) {
                        widths[i] = Math.max(widths[i], VectorDataFile.stringBytes(text));
                    }
                }
                rows++;
            }
            VectorTable table = VectorTable.forDatabase(data.codes, widths, name, hashes, layers);
            long trees = (long) table.vectorFields * layers;
            // Reserve pages for each tree, heap data, and temporary runs used by queries.
            long pages = Math.addExact(1024 + 3 * trees, Math.multiplyExact(rows, 6 + 2 * trees));
            if (pages > Integer.MAX_VALUE - GlobalConst.MAX_SPACE * Byte.SIZE) {
                throw new IOException("The input and index configuration exceed MiniBase's page limit");
            }
            return new LoadPlan(table, rows, (int) Math.max(pages, GlobalConst.MINIBASE_DB_SIZE));
        }
    }

    private static void insert(Path input, LoadPlan plan) throws Exception {
        VectorTable table = plan.table;
        Heapfile rows = new Heapfile(VectorTable.ROWS);
        LSHFFile[] indexes = new LSHFFile[table.fieldCount];
        for (int i = 0; i < indexes.length; i++) {
            if (table.codes[i] == VectorDataFile.VECTOR) {
                indexes[i] = new LSHFFile(table.indexName(i + 1), table.hashes, table.layers);
            }
        }
        Tuple row = table.newTuple();
        try (VectorDataFile data = new VectorDataFile(input)) {
            if (!Arrays.equals(data.codes, table.codes)) {
                throw new IOException("The input schema changed after validation");
            }
            long loaded = 0;
            Object[] values;
            while ((values = data.next()) != null) {
                if (++loaded > plan.rows) throw new IOException("The input row count grew after validation");
                table.setValues(row, values);
                RID rid = rows.insertRecord(row.getTupleByteArray());
                for (int i = 0; i < indexes.length; i++) {
                    if (indexes[i] != null) {
                        indexes[i].insert(new Vector100DKey((Vector100Dtype) values[i]), rid);
                    }
                }
            }
            if (loaded != plan.rows) throw new IOException("The input row count shrank after validation");
        }
        table.save();
    }

    private record LoadPlan(VectorTable table, long rows, int pages) {}
}
