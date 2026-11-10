#!/bin/bash
# Compiles the project into javaminibase/out (needs Java 17+).
set -e
cd "$(dirname "$0")/src"
rm -rf ../out && mkdir ../out
find . -name '*.java' \
  -not -path './javadoc/*' -not -path './catalog/*' \
  -not -path '*javadoc_src*' -not -path '*sm_join_assign_src*' \
  -not -name SM_JoinTest.java > ../files.txt
javac -nowarn -encoding UTF-8 -d ../out -sourcepath . @../files.txt
echo "Build OK -> javaminibase/out"
