# MiniBase Vector DBMS

A Java MiniBase extension for storing 100-dimensional integer vectors and running exact range queries, exact top-K search, and approximate nearest-neighbor search through a persistent LSH forest. It also supports distance joins and batch updates that maintain registered indexes.

## Requirements

Use a JDK with Java 17 or newer and Bash on macOS or Linux. The project uses 4 KiB database pages. Python 3.9 or newer runs the benchmarks.

## Build and test

From the repository root:

```bash
bash javaminibase/build.sh
bash javaminibase/run_tests.sh
```

The build writes to `javaminibase/out`. The test suite covers vector storage, distance predicates, sorting, index scans, joins, persistence, and page I/O.

## Try the example

From the repository root after building:

```bash
cd javaminibase/src
db="$(mktemp -d)/demo.db"
java -cp ../out commands.BatchInsert 4 3 examples/rows.txt "$db"
java -cp ../out commands.Query "$db" examples/top2.q N 8
java -cp ../out commands.Query "$db" examples/top2.q Y 8
```

Both example queries return IDs 3 and 2 in that order, followed by page read and write counts. `N` selects the exact heap path. `Y` requests the index. Indexed NN with positive K can miss true neighbors. Both range paths use an exact distance check.

For named tables, index creation, and batch updates, start the shell from `javaminibase/src` with `java -cp ../out commands.DatabaseShell`. Sample data and queries are under `javaminibase/src/examples/`.

## Experiments

The five experiment sets cover table size, LSH settings, result size, buffer budgets, and joins and maintenance. Run this from the repository root after building:

```bash
python3 experiments/run_experiments.py --set 1 --profile quick
```

Use `--profile standard` for the full workload. Set `--set` to 1 through 5 to select a workload. See [the experiment instructions](experiments/README.md) for the verification and measurement methods.

## Source layout

- `javaminibase/src/global`, `heap`, `diskmgr`, and `bufmgr` manage storage and page I/O.
- `javaminibase/src/LSHFIndex` and `btree` implement the indexes.
- `javaminibase/src/index` and `iterator` implement scans, sorting, and joins.
- `javaminibase/src/commands`, `tests`, and `examples` contain interfaces, tests, and sample inputs.
