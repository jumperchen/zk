#!/bin/bash
# finish-bundle.sh BUNDLE: compiles the queue classes, adds the scripts and writes list.txt with the classes of each kind
set -e; H=$(cd "$(dirname "$0")" && pwd); cd "$1"; J="${JAVA_HOME:+$JAVA_HOME/bin/}"
mkdir -p queue/classes; /bin/cp -f "$H/worker.sh" "$H/run-workers.sh" queue/
"${J}javac" -nowarn -d queue/classes -cp "$(ls lib/*.jar | paste -sd: -)" queue/src/*.java
rm -f list.txt; cd zktest
for k in $(cat ../kinds/order.txt); do "${J}java" "@../kinds/$k.args" ListTests "$k" "../kinds/$k.candidates" ../list.txt; done
