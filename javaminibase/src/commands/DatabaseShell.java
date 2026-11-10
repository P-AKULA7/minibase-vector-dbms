package commands;

import diskmgr.PCounter;
import global.GlobalConst;
import global.SystemDefs;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Named-table commands for an open Phase III database. */
public final class DatabaseShell {
    private static final int DEFAULT_BUFFERS = Math.max(GlobalConst.NUMBUF, 8);
    private static final int DATABASE_PAGES = Math.max(GlobalConst.MINIBASE_DB_SIZE, 500_000);
    private static final Pattern WORD = Pattern.compile("\"([^\"]*)\"|'([^']*)'|([^\\s\"']+)");
    private Path database;
    private int buffers;

    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            System.err.println("Usage: java commands.DatabaseShell < commands.txt");
            System.exit(1);
        }
        DatabaseShell shell = new DatabaseShell();
        BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        if (!shell.run(input)) System.exit(1);
    }

    private boolean run(BufferedReader input) throws Exception {
        boolean ok = true;
        try {
            String line;
            while ((line = input.readLine()) != null) {
                line = line.strip();
                if (line.isEmpty() || line.startsWith("#")) continue;
                if (line.equalsIgnoreCase("exit")) break;
                try {
                    PCounter.Snapshot before = PCounter.snapshot();
                    execute(words(line));
                    if (database != null) SystemDefs.JavabaseBM.flushAllPages();
                    PCounter.Snapshot io = PCounter.snapshot().since(before);
                    System.out.println("Page reads = " + io.reads());
                    System.out.println("Page writes = " + io.writes());
                } catch (Exception failure) {
                    ok = false;
                    System.err.println("Error: " + failure.getMessage());
                }
            }
        } finally {
            closeDatabase();
        }
        return ok;
    }

    private void execute(List<String> args) throws Exception {
        switch (args.get(0).toLowerCase(Locale.ROOT)) {
            case "open" -> {
                requireArguments(args, 3, "open database DBNAME");
                requireDatabaseWord(args.get(1));
                openDatabase(Path.of(args.get(2)).toAbsolutePath().normalize());
                System.out.println("Database opened");
            }
            case "close" -> {
                requireArguments(args, 2, "close database");
                requireDatabaseWord(args.get(1));
                requireOpen();
                closeDatabase();
                System.out.println("Database closed");
            }
            case "batchcreate" -> {
                requireArguments(args, 3, "batchcreate DATAFILENAME RELNAME");
                useBuffers(DEFAULT_BUFFERS);
                System.out.println("Rows created = " + ManagedTable.create(Path.of(args.get(1)), args.get(2)));
            }
            case "createindex" -> {
                requireArguments(args, 5, "createindex RELNAME COLUMNID L h");
                useBuffers(DEFAULT_BUFFERS);
                ManagedTable table = ManagedTable.open(args.get(1));
                long count = table.createIndex(Integer.parseInt(args.get(2)),
                        Integer.parseInt(args.get(3)), Integer.parseInt(args.get(4)));
                System.out.println("Rows indexed = " + count);
            }
            case "batchinsert" -> {
                requireArguments(args, 3, "batchinsert UPDATEFILENAME RELNAME");
                useBuffers(DEFAULT_BUFFERS);
                ManagedTable table = ManagedTable.open(args.get(2));
                System.out.println("Rows inserted = " + table.insert(Path.of(args.get(1))));
            }
            case "batchdelete" -> {
                requireArguments(args, 3, "batchdelete UPDATEFILENAME RELNAME");
                useBuffers(DEFAULT_BUFFERS);
                ManagedTable table = ManagedTable.open(args.get(2));
                System.out.println("Rows deleted = " + table.delete(Path.of(args.get(1))));
            }
            case "query" -> {
                requireArguments(args, 5, "query RELNAME1 RELNAME2 QSNAME NUMBUF");
                int pages = Integer.parseInt(args.get(4));
                if (pages < 2) throw new IOException("Query needs at least two buffer pages");
                useBuffers(pages);
                ManagedTable table = ManagedTable.open(args.get(1));
                long returned = NamedQuery.execute(table, args.get(2), Path.of(args.get(3)), pages);
                System.out.println("Rows returned = " + returned);
            }
            default -> throw new IOException("Unknown command " + args.get(0));
        }
    }

    private void openDatabase(Path path) throws Exception {
        if (database != null) throw new IOException("Close the current database before opening another");
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            Path directory = Files.createTempDirectory(path.getParent(), ".minibase-create-");
            Path staged = directory.resolve("database.db");
            try {
                new SystemDefs(staged.toString(), DATABASE_PAGES, DEFAULT_BUFFERS, "Clock");
                SystemDefs.JavabaseDB.closeDB();
                Files.createLink(path, staged);
            } finally {
                Files.deleteIfExists(staged);
                Files.deleteIfExists(directory);
            }
        }
        if (!Files.isRegularFile(path)) throw new IOException("Database path must be a regular file");
        reopen(path, DEFAULT_BUFFERS);
    }

    private void requireOpen() throws IOException {
        if (database == null) throw new IOException("Open a database first");
    }

    private void useBuffers(int pages) throws Exception {
        requireOpen();
        if (buffers == pages) return;
        Path path = database;
        closeDatabase();
        reopen(path, pages);
    }

    private void reopen(Path path, int pages) {
        new SystemDefs(path.toString(), 0, pages, "Clock");
        database = path;
        buffers = pages;
    }

    private void closeDatabase() throws Exception {
        if (database == null) return;
        database = null;
        try {
            SystemDefs.JavabaseBM.flushAllPages();
        } finally {
            SystemDefs.JavabaseDB.closeDB();
        }
    }

    private static void requireArguments(List<String> args, int expected, String usage) throws IOException {
        if (args.size() != expected) throw new IOException("Usage: " + usage);
    }

    private static void requireDatabaseWord(String word) throws IOException {
        if (!word.equalsIgnoreCase("database")) throw new IOException("Expected the word database");
    }

    private static List<String> words(String line) throws IOException {
        List<String> args = new ArrayList<>();
        Matcher matcher = WORD.matcher(line);
        int end = 0;
        while (matcher.find()) {
            if (!line.substring(end, matcher.start()).isBlank() || (!args.isEmpty() && end == matcher.start())) {
                throw new IOException("Separate arguments with spaces and close quoted paths");
            }
            String value = matcher.group(1);
            if (value == null) value = matcher.group(2);
            if (value == null) value = matcher.group(3);
            args.add(value);
            end = matcher.end();
        }
        if (args.isEmpty() || !line.substring(end).isBlank()) throw new IOException("Invalid command arguments");
        return args;
    }
}
