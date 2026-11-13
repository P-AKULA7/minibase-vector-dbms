# Five MiniBase experiment sets

These experiments use your existing storage, Sort, LSH forest, indexed scans,
managed-table updates, and INLJoins. The only Java addition is a measurement adapter.
The Python runner generates data and checks answers independently.

Requirements: the MiniBase code fixes already applied, Java 17+, and Python 3.9+.
No Python packages need to be installed. Use 4096-byte MiniBase pages throughout.

## Files to add

```text
javaminibase/src/commands/ExperimentBench.java
experiments/run_experiments.py
experiments/README.md
experiments/.gitignore
```

The experiments directory belongs at your repository root, alongside javaminibase.
The benchmark adds no replacement engine files.

## Install and check set 1 first

From your repository root, with the ZIP in Downloads:

```bash
unzip -o ~/Downloads/MiniBase_Experiments.zip
cd javaminibase
./build.sh
cd ..
python3 experiments/run_experiments.py --set 1 --profile quick
```

The last lines should resemble:

```text
PASS SET 1: 60 checked observations
RESULTS SAVED: .../experiments/results/set1_quick_...
```

An observation is one measured load, index build, query, join, or update.
Quick set 1 has six dataset cases. Each case has one load, one index build, and
eight queries: two independent targets, two query types, and two access methods.
6 x (1 + 1 + 8) = 60 observations.

Run the blocks separately. A failed answer check stops the run, preserves its logs,
and records failure in metadata.json. Every run uses a new output directory.

## The five sets

| Set | Question | Standard configuration |
| --- | --- | --- |
| 1: scale | How do scan and index costs change with table size? | N=1000, 10000, 50000; uniform and clustered data; NN K=10 and Range at approximately 5% selectivity; B=32, h=4, L=3. |
| 2: index configuration | How do hash parameters affect recall, cost, and size? | Clustered N=10000; h in {2,4,6}, L in {1,3,5}, hash seeds {510,911,2026}; NN K=10, B=32, plus the exact-scan reference. |
| 3: selectivity | What changes when queries request more results? | N=10000, both distributions; NN K in {1,10,50,100}; Range selectivity targets {1%,5%,20%,50%}; B=32, h=4, L=3. |
| 4: buffers | How do buffer budget and reuse affect I/O and latency? | Clustered N=10000; B in {8,16,32,64,128,512}; cold and warm MiniBase buffers; NN K=10 and Range near 5%; h=4, L=3. |
| 5: joins and maintenance | What is the cost of indexed joins and keeping indexes current? | Clustered left N=1000, right N=10000; exact outer NN K in {5,20}; inner heap versus LSH radius probes. Separately, insert/delete batches of 1% and 5% with and without a registered index; check answers after each update and reopen. |

Standard runs use five independent targets and three measured repetitions per
target. Set 2 varies hash seeds; other sets use seed 510. Repetitions do not rebuild
an unchanged index. Each build observation measures one build, so build-time
variability needs additional complete runs if you want to analyze it later.

Sets 1–4 use a direct LSH forest so the runner can specify hash seeds without
changing the engine's index catalog. Set 5 uses registered indexes to exercise
the existing automatic insert/delete maintenance.

Run each standard set separately, from the repository root:

```bash
python3 experiments/run_experiments.py --set 1 --profile standard
```

```bash
python3 experiments/run_experiments.py --set 2 --profile standard
```

```bash
python3 experiments/run_experiments.py --set 3 --profile standard
```

```bash
python3 experiments/run_experiments.py --set 4 --profile standard
```

```bash
python3 experiments/run_experiments.py --set 5 --profile standard
```

To check any set on smaller data first, substitute --profile quick. Quick uses
N={300,1000,2500} for scale; fixed N=1000 elsewhere; left N=200; two query targets;
one measured repetition; L={1,3} and seeds {510,911} for set 2; B={8,32,128} for
set 4; outer K={3,10} for joins. Other selectivity settings remain the same.
Quick results check the pipeline; use standard runs for the planned evaluation.

## Data and correctness

- The default data seed is 20261110. Uniform coordinates cover [-10000,10000].
  Clustered data has four fixed 100-D centers, with Gaussian coordinate noise
  of standard deviation 600, rounded and clamped to the legal range.
- Every data row has an integer ID and one 100-D vector. Query targets are drawn
  separately from the same distribution, using a different random stream.
  The join's two relations also use different random streams but shared centers.
- Range radii are the ceilings of independently calculated distance quantiles.
  Integer radii and tied distances can make actual selectivity slightly exceed
  the target. raw.csv records the radius and expected result count for each query.
- Python calculates squared distances using its integer arithmetic, without
  calling Java's distance helpers. Exact NN must match the complete expected
  ordering, including ID tie breaking. Both range methods and both join methods
  must return exactly the expected ID sets or pairs, without duplicates.
- Positive-K indexed NN is approximate. Its result count and distance order
  are checked, and recall@K is measured rather than assumed to be 1. A low recall
  is a measured limitation, not automatically an implementation failure.
- Join comparisons use the same exact outer NN. Only the right-side access path
  changes. This keeps approximate outer candidates from changing the join input.
- Maintenance uses registered indexes through ManagedTable. Deleted IDs include
  both original rows and newly inserted rows. After insert and delete, NN recall
  is measured and a full-radius query checks the complete remaining ID set.
  Each Java operation closes and reopens the database across process boundaries.

## Measurements

The Java adapter measures elapsed time inside the JVM with System.nanoTime.
It includes table/index lookup, iterator construction, consuming results, closing
operators, and flushing dirty MiniBase pages. JVM startup, database opening, target
file parsing, bitmap size inspection, console output, and Python validation are
outside this interval. Load and update intervals include their native input-file
validation and parsing.

Result IDs are collected by the benchmark observer before being printed after
timing. This observer and the independent Python oracle are outside the database
operators and their page budgets. The database operators still use the existing
MiniBase buffer manager and disk-based sorting.

Page reads and writes are deltas of diskmgr.PCounter over the same measured
operation and flush interval. They count database page transfers, not Java object
allocations, operating-system cache misses, console output, or plain-text input I/O.
Positive query write counts can be valid because disk-based sorting creates and
removes temporary heap files.

Index size is additional allocated MiniBase pages after a build, including newly
allocated metadata. Bitmap inspection occurs outside the timed/counted interval.
index_bytes = index_pages x 4096. Sparse database file capacity is not used as
index size. For set 2, the previous direct index is removed outside the next build
measurement; freed pages may be reused. Existing catalog capacity can be reused,
so this is incremental allocated footprint, not a compressed payload-byte count.
Query allocated_delta can include retained MiniBase catalog capacity after
temporary-file creation; it is recorded separately from index_pages.

Cold means a fresh MiniBase pool after database opening; the database header may
already be cached. Warm means one identical untimed query in the same pool before
the measured query. These labels do not claim the operating-system file cache is
cold. Each query trial runs in its own JVM; warm trials also warm classes/JIT code.
Latency therefore describes this execution protocol, not a long-running server.

Loads, index builds, and updates use 512 buffer frames. Queries use 32 except in
the buffer experiment. All JVMs have a 512 MiB heap cap by default. The cap, actual
page size, Java version, source hashes, and Git revision are saved in metadata.
The index bucket width is held at 10000. Scan/index execution order alternates
between targets and repetitions. Run sets sequentially on an otherwise idle
machine for the results you intend to analyze.

## Output files

Each run creates experiments/results/<new-run-name>/ containing:

| File/directory | Contents |
| --- | --- |
| raw.csv | One row per measured operation, including parameters, reads, writes, latency, recall/precision, and correctness status. |
| summary.csv | Grouped medians, minima, maxima, and quartiles across target/repetition trials; group keys preserve h, L, seed, buffers, cache, and operation. |
| metadata.json | Exact run configuration, environment, source/input hashes, and final pass/fail status. |
| inputs/, targets/ | The generated plain-text fixtures and independent query vectors. |
| logs/ | Java measurements and returned IDs/pairs, preserving the evidence behind each CSV row. |
| work/ | Generated database files, removed after each successful case by default. Failures retain the current database for inspection. |

The CSV column names explain which costs are being compared. For NN, candidates
and prefix_depth come from the native NNIndexScan when available. Exact Sort
observations also report initial_runs and merge_passes. Precision/recall use 1 for
an empty expected set with an empty answer. There is no manual editing of results.

Use the raw CSV for individual targets and the summary CSV for repeated-trial
comparisons. Queries with different numerical range radii can share a summary
group when they have the same target selectivity. Independent target variation
and repetition variation are therefore combined in those summary distributions.

## Optional controls

Example with a custom new output directory:

```bash
python3 experiments/run_experiments.py --set 2 --profile standard --output experiments/results/my-set2
```

Use --queries and --repeats to override counts, --data-seed for another dataset,
--keep-databases to retain database files, --timeout to change the per-operation
timeout, and --heap to change the JVM heap limit. Overrides are recorded in
metadata; do not label a reduced run as the unmodified standard configuration.

The runner refuses existing output directories and uses only the generated
benchmark database paths. It does not open or overwrite your demo databases.

## Validation performed before delivery

All five quick sets passed with two targets and two repetitions (514 checked
observations). All five sets also passed at the standard dataset sizes and
parameter ranges using one target and one repetition, including the 50000-row
scale cases and the 500-row maintenance batches. The documented first command
was checked separately and produced its expected 60 observations.

Validation used Java 21 on Linux, and the adapter was also compiled with Java 17
source/target settings. Python 3.9 syntax was checked. The independent checker
was challenged with deliberately wrong, duplicate, stale, and out-of-range IDs.
Use your own sequential standard runs for report measurements; the validation
runs above do not replace that evaluation.

## GitHub

Keep the four source/instruction files in Git. experiments/.gitignore excludes
generated results, inputs inside result directories, logs, and benchmark databases.
The original tests remain separate from the performance experiments.

After checking set 1, use your team's branch/PR workflow. These commands assume
you are on a branch containing the code fixes:

```bash
git switch -c experiments/vector-benchmarks
git add javaminibase/src/commands/ExperimentBench.java experiments/run_experiments.py experiments/README.md experiments/.gitignore
git commit -m "Add five reproducible vector database experiment sets"
git push -u origin experiments/vector-benchmarks
```

Graphs and the report are intentionally left for the next stage, after collecting
your measurements. This package supplies the generator, runner, independent
checks, and CSV outputs needed for that stage.
