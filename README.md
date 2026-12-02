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

## Reproducing the submitted report

### Software requirements

Use macOS or Linux with Bash, a JDK providing Java and javac version
17 or newer, and Python 3.9 or newer. The benchmark runner uses only
Python's standard library. No external Java libraries are required.

Check the installed tools:

```bash
java -version
javac -version
python3 --version
```

The reported standard measurements were collected on a MacBook Air
with an Apple M3 processor and 16 GB RAM, running macOS 15.7.9 and
OpenJDK 23.0.2. Execution times can vary across machines.

### Build and verify

Run from the project root:

```bash
bash javaminibase/build.sh
bash javaminibase/run_tests.sh
```

The build generates javaminibase/out. The test script runs eight
vector suites and the original MiniBase disk-manager test. Successful
execution ends with ALL TESTS PASSED.

### Datasets

All performance datasets are synthetic and generated automatically
by experiments/run_experiments.py.

Each row contains an integer ID and a 100-dimensional vector.
Coordinates are integers in [-10000, 10000]. The uniform distribution
samples coordinates uniformly. The clustered distribution uses four
fixed centers and Gaussian coordinate noise with standard deviation
600, followed by rounding and clamping.

The default data seed is 20261110. Query targets use a separate random
stream. All experiments use 4096-byte database pages.

No public dataset download is required.

### Experiments in the report

| Experiment | Standard configuration |
| --- | --- |
| Set 1 | Uniform and clustered data with 1000, 10000, and 50000 rows. NN K=10 and range near 5% selectivity. |
| Set 2 | 10000 clustered rows. h={2,4,6}, L={1,3,5}, hash seeds={510,911,2026}. |
| Set 3 | 10000 rows under both distributions. K={1,10,50,100} and range selectivity targets={1%,5%,20%,50%}. |
| Set 4 | 10000 clustered rows. Buffer budgets={8,16,32,64,128,512}, cold and warm execution. |
| Set 5 | Distance joins and registered-index maintenance during 1% and 5% insertion and deletion batches. |
| Candidate budget | Standard Set 3 repeated with candidate multipliers 2, 4, 8, and 16. |

Standard query configurations use five targets and three measured
repetitions per target. Unless varied, h=4, L=3, hash seed=510,
bucket width=10000, and query buffer budget=32.

Run the original five standard sets:

```bash
python3 experiments/run_experiments.py --set all --profile standard
```

Run the supplemental candidate-budget experiments:

```bash
for m in 2 4 8 16; do
  python3 experiments/run_experiments.py \
    --set 3 --profile standard --candidate-multiplier "$m"
done
```

For a smaller initial check:

```bash
python3 experiments/run_experiments.py --set 1 --profile quick
```

### Recorded results and generated output

The original five standard runs are included under
experiments/results/Standard/.

The four standard candidate-budget runs are included under
experiments/results/candidates/candidate_std_m2/,
candidate_std_m4/, candidate_std_m8/, and candidate_std_m16/.

Each result directory includes raw.csv, summary.csv, metadata.json,
generated inputs, query targets, and operation logs.

New executions create separate result directories. They preserve
the included measurements.

raw.csv records individual operations. summary.csv contains grouped
statistics. metadata.json records the configuration, environment,
source hashes, and completion status. logs/ contains returned IDs
and the Java measurements.

Python independently checks exact query and join answers. Indexed
positive-K NN is approximate, so its recall is measured. Passing a
check does not imply perfect indexed NN recall.

Page counters measure MiniBase database page reads and writes.
Elapsed time is measured inside the JVM. See experiments/README.md
for the detailed timing and cache protocol.

### Recreate the candidate-budget table

Run:

```bash
python3 experiments/summarize_candidate_budget.py
```

This reads the included standard candidate runs and prints the
medians used in Table II. The exact-search row pools the corresponding
NN observations from all four runs.

### LLM usage in experiments

The database and experiment runner make no LLM calls. There are no
experimental LLM prompts or model-service dependencies.

## Complex join validation

After building, run from the project root:

```bash
mkdir -p verification/join-classes

javac -cp javaminibase/out \
  -d verification/join-classes \
  experiments/validation/ComplexPredicateShowcase.java

java -cp "verification/join-classes:javaminibase/out" \
  commands.ComplexPredicateShowcase \
  javaminibase/src/examples/rows.txt \
  javaminibase/src/examples/joins/right.txt
```

This combines a distance join, a left-side range condition,
equality on the left ID, and inequality on the right ID.
Both plans return pairs (2,10) and (2,30). The reference run
records 8 heap reads, 14 indexed reads, zero writes, and PASS.
