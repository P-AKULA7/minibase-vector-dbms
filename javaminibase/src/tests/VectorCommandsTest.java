package tests;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.StringJoiner;
import java.util.stream.Stream;

/** Tests the actual command entry points in separate Java processes. */
public final class VectorCommandsTest {
    private static int checks;

    private record Result(int exit, String output) {
        List<String> rows() {
            return output.lines().filter(line -> !line.isEmpty()
                    && !line.startsWith("Replacer:")
                    && !line.startsWith("Rows returned = ")
                    && !line.startsWith("Page reads = ")
                    && !line.startsWith("Page writes = ")).toList();
        }

        long count(String label) {
            String prefix = label + " = ";
            return output.lines().filter(line -> line.startsWith(prefix))
                    .mapToLong(line -> Long.parseLong(line.substring(prefix.length())))
                    .findFirst().orElseThrow(() -> new AssertionError("Missing " + label + " in " + output));
        }
    }

    private static void require(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private static Result run(String program, String... args) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> command = new ArrayList<>(List.of(java, "-Dfile.encoding=UTF-8", "-cp",
                System.getProperty("java.class.path"), "commands." + program));
        command.addAll(List.of(args));
        Process child = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output;
        try (InputStream stream = child.getInputStream()) {
            output = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        return new Result(child.waitFor(), output);
    }

    private static Result query(Path db, Path spec, String mode, int pages) throws Exception {
        Result result = run("Query", db.toString(), spec.toString(), mode, Integer.toString(pages));
        require(result.exit == 0, "Query failed: " + result.output);
        require(result.count("Page reads") > 0 && result.count("Page writes") >= 0,
                "Query did not report disk-manager page transfers");
        return result;
    }

    private static String vector(int x, int y) {
        StringJoiner coordinates = new StringJoiner(" ");
        coordinates.add(Integer.toString(x));
        coordinates.add(Integer.toString(y));
        for (int i = 2; i < 100; i++) coordinates.add("0");
        return coordinates.toString();
    }

    private static Path write(Path directory, String filename, String content) throws Exception {
        return Files.writeString(directory.resolve(filename), content, StandardCharsets.UTF_8);
    }

    private static void checkQueries(Path directory) throws Exception {
        Path target = write(directory, "zero vector.txt", vector(0, 0) + "\n");
        String[] values = {
            "5", "1 2 3 4 4",
            "70", "1.5", "north side", vector(3, 4), vector(8, 0),
            "10", "-2.25", "origin", vector(0, 0), vector(11, 0),
            "30", "3.25", "café west", vector(-3, 4), vector(0, 0),
            "20", "0", "", vector(6, 8), vector(0, 2),
            "40", "0.5", "tab\there\\x", vector(1, 1), vector(0, 3)
        };
        Path input = write(directory, "rows with spaces.txt", String.join("\n", values) + "\n");
        Path loaded = directory.resolve("initial name.db");
        Result load = run("BatchInsert", "4", "3", input.toString(), loaded.toString());
        require(load.exit == 0 && Files.isRegularFile(loaded), "Batch load failed: " + load.output);
        require(load.count("Rows inserted") == 5 && load.count("Page writes") > 0,
                "Wrong load count or missing page writes");
        require(load.count("Page reads") >= 0, "Missing load reads");

        Result repeat = run("BatchInsert", "4", "3", input.toString(), loaded.toString());
        require(repeat.exit != 0 && repeat.output.contains("already exists"), "Loader accepted an existing DB");
        Path db = Files.move(loaded, directory.resolve("renamed database.db"));
        Files.delete(input);

        Path range = write(directory, "range.q", "Range(4, " + target.getFileName() + ", 5, 3, 1, 2)\n");
        Set<String> expected = Set.of("north side\t70\t1.5", "origin\t10\t-2.25",
                "café west\t30\t3.25", "tab\\there\\\\x\t40\t0.5");
        for (String mode : List.of("N", "Y")) {
            Result result = query(db, range, mode, mode.equals("Y") ? 4 : 2);
            require(result.count("Rows returned") == 4 && new HashSet<>(result.rows()).equals(expected),
                    "Range projection, inclusive boundary, or UTF-8 string failed");
        }
        System.out.println("PASS load, persistent schema after reopen, and exact/indexed range");

        Path top3 = write(directory, "top3.q", "NN(4, zero vector.txt, 3, 1)\n");
        Path all = write(directory, "all.q", "NN(4, zero vector.txt, 0, 1)\n");
        Path otherColumn = write(directory, "second vector.q", "NN(5, zero vector.txt, 2, 1)\n");
        Path allFields = write(directory, "all fields.q", "NN(5, zero vector.txt, 1, *)\n");
        for (String mode : List.of("N", "Y")) {
            require(query(db, top3, mode, 8).rows().equals(List.of("10", "40", "30")),
                    "Top-K order or ID tie-breaking failed");
            require(query(db, all, mode, 8).rows().equals(List.of("10", "40", "30", "70", "20")),
                    "K=0 did not return every row in order");
            require(query(db, otherColumn, mode, 8).rows().equals(List.of("30", "20")),
                    "Second vector column did not use its own index");
            String[] projected = query(db, allFields, mode, 8).rows().get(0).split("\t", -1);
            require(projected.length == 5 && projected[0].equals("30") && projected[2].equals("café west")
                            && projected[3].equals("[" + vector(-3, 4) + "]")
                            && projected[4].equals("[" + vector(0, 0) + "]"),
                    "All-fields output did not preserve both vectors");
        }
        System.out.println("PASS top-K, ties, K=0, and two indexed vector columns");

        Path invalidField = write(directory, "invalid field.q", "Range(1, zero vector.txt, 5, 1)\n");
        Result badField = run("Query", db.toString(), invalidField.toString(), "Y", "8");
        require(badField.exit != 0 && badField.output.contains("must be a vector column"),
                "Query accepted a non-vector field");
        Result smallBuffer = run("Query", db.toString(), top3.toString(), "Y", "7");
        require(smallBuffer.exit != 0 && smallBuffer.output.contains("at least 8 buffer pages"),
                "Nearest-neighbor query accepted an insufficient buffer pool");
        require(query(db, top3, "Y", 8).rows().equals(List.of("10", "40", "30")),
                "Rejected commands changed the database");
    }

    private static void checkFailedLoadAndEmptyTable(Path directory) throws Exception {
        Path invalid = write(directory, "invalid.txt", "2\n1 4\n1\n1 2\n");
        Path absent = directory.resolve("invalid.db");
        Result failed = run("BatchInsert", "4", "3", invalid.toString(), absent.toString());
        require(failed.exit != 0 && failed.output.contains("exactly 100") && !Files.exists(absent),
                "Malformed input left a database");

        Path empty = write(directory, "empty.txt", "2\n1 4\n");
        Result badConfig = run("BatchInsert", "1000000", "3", empty.toString(), absent.toString());
        require(badConfig.exit != 0 && badConfig.output.contains("h must be") && !Files.exists(absent),
                "Failed index creation published a database");
        try (Stream<Path> files = Files.list(directory)) {
            require(files.noneMatch(file -> file.getFileName().toString().startsWith(".minibase-load-")),
                    "Failed load left its temporary database directory");
        }

        Path db = directory.resolve("empty.db");
        Result loaded = run("BatchInsert", "4", "3", empty.toString(), db.toString());
        require(loaded.exit == 0 && loaded.count("Rows inserted") == 0, "Empty table did not load");
        Path spec = write(directory, "empty topk.q", "NN(2, zero vector.txt, 0, 1)\n");
        for (String mode : List.of("N", "Y")) {
            Result queried = query(db, spec, mode, 8);
            require(queried.count("Rows returned") == 0 && queried.rows().isEmpty(),
                    "Empty table returned a row");
        }
        System.out.println("PASS rejected inputs, preserved database, and empty-table queries");
    }

    private static void checkSpilledSort(Path directory) throws Exception {
        record Expected(int id, long distance) {}
        Random random = new Random(510);
        List<Expected> expected = new ArrayList<>();
        StringBuilder data = new StringBuilder("2\n1 4\n");
        for (int id = 1; id <= 1200; id++) {
            data.append(id).append('\n');
            long distance = 0;
            StringJoiner coordinates = new StringJoiner(" ");
            for (int d = 0; d < 100; d++) {
                int coordinate = random.nextInt(20_001) - 10_000;
                distance += (long) coordinate * coordinate;
                coordinates.add(Integer.toString(coordinate));
            }
            data.append(coordinates).append('\n');
            expected.add(new Expected(id, distance));
        }
        expected.sort(Comparator.comparingLong(Expected::distance).thenComparingInt(Expected::id));
        List<String> order = expected.stream().map(row -> Integer.toString(row.id)).toList();
        Path input = write(directory, "large.txt", data.toString());
        Path db = directory.resolve("large.db");
        Result loaded = run("BatchInsert", "4", "3", input.toString(), db.toString());
        require(loaded.exit == 0 && loaded.count("Rows inserted") == order.size(),
                "Large load failed: " + loaded.output);

        Path spec = write(directory, "large topk.q", "NN(2, zero vector.txt, 0, 1)\n");
        for (String mode : List.of("N", "Y")) {
            Result ranked = query(db, spec, mode, 8);
            require(ranked.count("Rows returned") == order.size() && ranked.rows().equals(order),
                    "Disk sort failed the independent ordering check in mode " + mode);
        }
        System.out.println("PASS 1,200 rows ranked with 8 pages against an independent ordering");
    }

    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("minibase command test ");
        try {
            checkQueries(directory);
            checkFailedLoadAndEmptyTable(directory);
            checkSpilledSort(directory);
        } finally {
            try (Stream<Path> paths = Files.walk(directory)) {
                for (Path file : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(file);
                }
            }
        }
        System.out.println("ALL VECTOR COMMAND CHECKS PASSED (" + checks + " assertions)");
    }
}
