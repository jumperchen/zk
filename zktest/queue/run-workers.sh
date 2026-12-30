#!/bin/bash
# run-workers.sh NAME COUNT SECONDS: one turn on one machine.
# Exit 0: the queue is finished, 10: the time is up or another build came, else a problem.
# QUEUE_OTHERS: a script that prints the other builds on this machine. When there is one, each worker finishes its class and ends.
H=$(cd "$(dirname "$0")" && pwd); mkdir -p "$H/../logs"; pids=()
export QUEUE_UNTIL=$(($(date +%s) + $3)) QUEUE_STOP="$H/../stop" QUEUE_TURN="$1-$$-$(date +%s)"; rm -f "$QUEUE_STOP"
for i in $(seq 1 "$2"); do nice "$H/worker.sh" "$1-$i" >> "$H/../logs/$1-$i.log" 2>&1 & pids+=($!); done
watch() {
	while sleep "${QUEUE_WATCH:-10}"; do
		o=$(sh -c "$QUEUE_OTHERS"); [ -n "$o" ] && { echo "$1 is wanted by" $o; touch "$QUEUE_STOP"; return; }
	done
}
[ -n "$QUEUE_OTHERS" ] && { watch "$1" & watcher=$!; }
result=0
for p in "${pids[@]}"; do wait "$p"; c=$?; [ $c -gt $result ] && result=$c; done
[ -n "$watcher" ] && { kill "$watcher"; wait "$watcher"; } 2>/dev/null
# what a test left behind, such as a browser: only the processes of this turn have its name in their environment
for f in $(grep -lzx "QUEUE_TURN=$QUEUE_TURN" /proc/[0-9]*/environ 2>/dev/null); do
	p=${f//[!0-9]/}; [ -r "/proc/$p/cmdline" ] && { echo "left behind: $p $(tr '\0' ' ' < "/proc/$p/cmdline" | cut -c1-120)"; kill -9 "$p"; }
done 2>/dev/null
exit $result
