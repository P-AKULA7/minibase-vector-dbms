package tests;

import LSHFIndex.LSHFFile;
import btree.Vector100DKey;
import diskmgr.Page;
import global.PageId;
import global.RID;
import global.SystemDefs;
import global.Vector100Dtype;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;
import java.util.stream.Stream;

/** End-to-end tests of named tables, indexed updates, and database reopen. */
public final class ManagedDatabaseTest {
    private static final String SCHEMA = "4\n1 2 3 4\n";
    private static int checks;

    private record Result(int exit, String output) {
        List<String> rows() {
            // Every query in this test projects the integer ID.
            return output.lines().filter(line -> line.matches("-?[0-9]+")).toList();
        }
    }

    private static void require(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private static String vector(int x, int y) {
        StringJoiner value = new StringJoiner(" ");
        value.add(Integer.toString(x)).add(Integer.toString(y));
        for (int i = 2; i < 100; i++) value.add("0");
        return value.toString();
    }

    private static String row(int id, String real, String label, int x, int y) {
        return id + "\n" + real + "\n" + label + "\n" + vector(x, y) + "\n";
    }

    private static Path write(Path dir, String name, String text) throws Exception {
        return Files.writeString(dir.resolve(name), text, StandardCharsets.UTF_8);
    }

    private static String quoted(Path path) {
        return "\"" + path + "\"";
    }

    private static Result shell(Path dir, String... commands) throws Exception {
        Path script = write(dir, "shell input.txt", String.join("\n", commands) + "\n");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process child = new ProcessBuilder(java, "-Dfile.encoding=UTF-8", "-cp",
                System.getProperty("java.class.path"), "commands.DatabaseShell")
                .redirectInput(script.toFile()).redirectErrorStream(true).start();
        String output;
        try (var stream = child.getInputStream()) {
            output = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        return new Result(child.waitFor(), output);
    }

    private static List<String> query(Path dir, Path db, String relation, String expression, int pages)
            throws Exception {
        Path spec = write(dir, "named query.q", expression + "\n");
        Result result = shell(dir, "open database " + quoted(db),
                "query " + relation + " - " + quoted(spec) + " " + pages, "close database", "exit");
        require(result.exit == 0, "Query failed: " + result.output);
        require(result.output.contains("Page reads = ") && result.output.contains("Page writes = "),
                "Missing page counters");
        return result.rows();
    }

    private static void checkManagedTables(Path dir) throws Exception {
        Path db = dir.resolve("managed database.db");
        write(dir, "zero.txt", vector(0, 0) + "\n");
        Path source = write(dir, "initial points.txt", SCHEMA
                + row(10, "-0.0", "origin", 0, 0) + row(20, "1", "near", 3, 4)
                + row(30, "9", "far", 6, 8) + row(40, "-1", "duplicate", 1, 1)
                + row(50, "3", "also duplicate", 1, 1));
        Path add = write(dir, "insert points.txt", SCHEMA
                + row(25, "5.5", "café newer", 0, 1)
                + row(Integer.MAX_VALUE, "-2.5", "large ID", 3, 4)
                + row(Integer.MIN_VALUE, "2.5", "negative ID", -3, 4));
        Path delete = write(dir, "delete points.txt", SCHEMA
                + "2 0.0\n3 near\n4 " + vector(1, 1) + "\n1 40\n");
        Result updated = shell(dir, "open database " + quoted(db),
                "batchcreate " + quoted(source) + " Points", "batchcreate " + quoted(source) + " Other",
                "createindex Points 1 1 1", "createindex Points 2 1 1", "createindex Points 3 1 1",
                "createindex Points 4 3 4", "createindex Points 4 2 3",
                "batchinsert " + quoted(add) + " Points", "batchdelete " + quoted(delete) + " Points",
                "close database", "exit");
        require(updated.exit == 0 && Files.isRegularFile(db), "Shell updates failed: " + updated.output);
        require(updated.output.lines().filter(line -> line.equals("Rows created = 5")).count() == 2,
                "Two named tables did not load");
        require(updated.output.lines().filter(line -> line.equals("Rows indexed = 5")).count() == 5,
                "Scalar and vector indexes did not build");
        require(updated.output.contains("Rows inserted = 3") && updated.output.contains("Rows deleted = 4"),
                "Wrong update counts");
        require(updated.output.lines().filter(line -> line.startsWith("Page reads = ")).count() == 11,
                "Each successful operation should report its page transfers");
        System.out.println("PASS named tables, five indexes, batch insert/delete, and close");

        Set<String> rangeIds = Set.of("25", Integer.toString(Integer.MIN_VALUE), Integer.toString(Integer.MAX_VALUE));
        List<String> ordered = List.of("25", Integer.toString(Integer.MIN_VALUE));
        for (String option : List.of("N", "H")) {
            int rangePages = option.equals("N") ? 2 : 4;
            List<String> range = query(dir, db, "Points", "Range(4, zero.txt, 5, " + option + ", 1)", rangePages);
            require(range.size() == 3 && new HashSet<>(range).equals(rangeIds),
                    "Range " + option + " expected " + rangeIds + " but returned " + range);
            require(query(dir, db, "Points", "NN(4, zero.txt, 2, " + option + ", 1)", 8).equals(ordered),
                    "Indexed or exact NN differs after reopen");
        }
        require(new HashSet<>(query(dir, db, "Other", "Range(4, zero.txt, 5, H, 1)", 2))
                .equals(Set.of("10", "20", "40", "50")), "Table without an index should use a heap scan");
        require(query(dir, db, "Points", "Sort(4, zero.txt, DESC, 1)", 8)
                .equals(List.of("30", Integer.toString(Integer.MIN_VALUE), Integer.toString(Integer.MAX_VALUE), "25")),
                "Descending sort failed");
        for (String option : List.of("N", "H")) {
            int pages = option.equals("N") ? 2 : 4;
            require(new HashSet<>(query(dir, db, "Points", "Filter(1, 0, >=, " + option + ", 1)", pages))
                    .equals(Set.of("25", "30", Integer.toString(Integer.MAX_VALUE))), "Integer filter failed");
            require(query(dir, db, "Points", "Filter(2, 0, <, " + option + ", 1)", pages)
                    .equals(List.of(Integer.toString(Integer.MAX_VALUE))), "Real filter failed");
            require(query(dir, db, "Points", "Filter(3, \"café newer\", =, " + option + ", 1)", pages)
                    .equals(List.of("25")), "String filter failed");
        }
        System.out.println("PASS persisted updates, exact/indexed Range and NN, Sort, and scalar filters");

        Path badRows = write(dir, "invalid insert.txt", SCHEMA + row(101, "2", "valid row", 2, 0)
                + "102\n2\ninvalid row\n1 2\n");
        Path badDelete = write(dir, "invalid deletion.txt", SCHEMA + "1 30\n5 7\n");
        Result rejected = shell(dir, "open database " + quoted(db),
                "batchinsert " + quoted(badRows) + " Points", "batchdelete " + quoted(badDelete) + " Points",
                "createindex Points 4 3 4", "close database", "exit");
        require(rejected.exit != 0 && rejected.output.contains("exactly 100")
                        && rejected.output.contains("unknown field 5") && rejected.output.contains("Index already exists"),
                "Expected bad inputs and duplicate index to be rejected: " + rejected.output);
        require(query(dir, db, "Points", "NN(4, zero.txt, 0, H, 1)", 8).equals(
                List.of("25", Integer.toString(Integer.MIN_VALUE), Integer.toString(Integer.MAX_VALUE), "30")),
                "Rejected batch modified the table");
        System.out.println("PASS invalid batches preserve data and indexes");

        new SystemDefs(db.toString(), 0, 8, "Clock");
        try {
            LSHFFile second = new LSHFFile("p3x_Points_4_2_3");
            int count = 0;
            try (var scan = second.LSHFFileScan()) {
                while (scan.get_next() != null) count++;
            }
            require(count == 4, "Updates did not reach the second index on the same field");
        } finally {
            closeDatabase();
        }
    }

    private static void checkIndexCleanup(Path dir) throws Exception {
        Path db = dir.resolve("cleanup.db");
        new SystemDefs(db.toString(), 600, 8, "Clock");
        try {
            PageId bitmap = new PageId(1);
            Page before = new Page();
            SystemDefs.JavabaseDB.read_page(bitmap, before);
            LSHFFile forest = new LSHFFile("discarded", 4, 2);
            for (int i = 0; i < 180; i++) {
                int[] coordinates = new int[100];
                coordinates[0] = 31 * i - 3500;
                coordinates[1] = i * 3;
                forest.insert(new Vector100DKey(new Vector100Dtype(coordinates)), new RID(new PageId(2), i));
            }
            forest.destroyFile();
            require(SystemDefs.JavabaseDB.get_file_entry("discarded") == null, "Forest catalog entry leaked");
            require(SystemDefs.JavabaseBM.getNumUnpinnedBuffers() == 8, "Index cleanup leaked pins");
            SystemDefs.JavabaseBM.flushAllPages();
            Page after = new Page();
            SystemDefs.JavabaseDB.read_page(bitmap, after);
            require(Arrays.equals(before.getpage(), after.getpage()), "Index cleanup leaked disk pages");
        } finally {
            closeDatabase();
        }
        System.out.println("PASS multi-page index cleanup releases every allocated page");
    }

    private static void closeDatabase() throws Exception {
        try {
            SystemDefs.JavabaseBM.flushAllPages();
        } finally {
            SystemDefs.JavabaseDB.closeDB();
        }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("minibase management ");
        try {
            checkManagedTables(dir);
            checkIndexCleanup(dir);
        } finally {
            try (Stream<Path> paths = Files.walk(dir)) {
                for (Path file : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
        System.out.println("ALL MANAGED DATABASE CHECKS PASSED (" + checks + " assertions)");
    }
}
