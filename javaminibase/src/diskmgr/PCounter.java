package diskmgr;

/** Counts successful page transfers between MiniBase and its database file. */
public final class PCounter {
    private static long reads;
    private static long writes;

    private PCounter() {}

    public static synchronized void initialize() {
        reads = 0;
        writes = 0;
    }

    static synchronized void recordRead() { reads++; }
    static synchronized void recordWrite() { writes++; }

    public static synchronized Snapshot snapshot() {
        return new Snapshot(reads, writes);
    }

    public record Snapshot(long reads, long writes) {
        public Snapshot since(Snapshot before) {
            return new Snapshot(reads - before.reads, writes - before.writes);
        }
    }
}
