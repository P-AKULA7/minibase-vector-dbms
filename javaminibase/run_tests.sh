#!/bin/bash
# Runs vector-DBMS tests and the page-size boundary test. Run ./build.sh first.
cd "$(dirname "$0")/out" || exit 1
export LC_ALL=C.UTF-8
unset JAVA_TOOL_OPTIONS
fail=0
for t in VectorFoundationTest LSHForestTest VectorTopKTest VectorIndexScanTest \
         VectorJoinTest VectorCommandsTest ManagedDatabaseTest VectorCompatibilityTest DBTest; do
  echo "=== $t"
  java -Dfile.encoding=UTF-8 -cp . tests.$t || fail=1
done
if [ $fail -eq 0 ]; then echo "ALL TESTS PASSED"; else echo "SOME TESTS FAILED"; exit 1; fi
