# MiniBase Vector DBMS (CSE 510)

A vector database built on MiniBase: a 100-dimensional vector type, top-k sort,
an LSH-forest index (range and nearest-neighbor scans), index nested-loop and
distance joins, and a database shell with batch create/insert/delete/query.

## Requirements
Java 17 or newer (tested on Java 21). Linux or macOS.

## Build and test
```
cd javaminibase
./build.sh        # compiles into javaminibase/out
./run_tests.sh    # runs all tests; ends with "ALL TESTS PASSED"
```

## Layout (javaminibase/src)
- `global`, `diskmgr`, `bufmgr`, `heap`, `btree`: core MiniBase (page counters are in `diskmgr/PCounter`)
- `LSHFIndex`: LSH-forest index file and scans
- `index`: RSIndexScan, NNIndexScan
- `iterator`: Sort (top-k), INLJoins and other operators
- `commands`: batch insert, query, database shell, distance join
- `tests`: test programs

## Team workflow
Never commit directly to `main`. Create a branch, push it, open a pull request.
```
git checkout -b my-feature
git push -u origin my-feature
```

## TODO
- Performance experiments (at least 5 sets) with graphs and formulas
- More tests plus scripts
- One consolidated technical report
