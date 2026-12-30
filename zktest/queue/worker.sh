#!/bin/bash
# worker.sh ID: fetches and runs test classes until the queue is finished (exit 0) or the time is up (exit 10).
# Runs in the unpacked bundle. Needs QUEUE_URL, QUEUE_TOKEN, QUEUE_UNTIL (epoch seconds) and QUEUE_STOP (a file: when it exists, the time is up).
B=$(cd "$(dirname "$0")/.." && pwd); id=$1; silent=0; crashes=0
ask() { curl -s -m 10 -o /dev/null -w '%{http_code}' -X POST -H "X-Token: $QUEUE_TOKEN" "$QUEUE_URL/$1?worker=$id&kind=$2"; }
while true; do
	[ "$(date +%s)" -ge "$QUEUE_UNTIL" ] || [ -e "$QUEUE_STOP" ] && exit 10
	open=0 ran=0
	for kind in $(cat "$B/kinds/order.txt"); do
		code=$(ask peek "$kind")
		case $code in
			204) continue ;;
			202) open=1; continue ;;
			200) ;;
			*) silent=$((silent + 1)); [ $silent -ge 45 ] && { echo "[$id] the queue answers $code"; exit 11; }; open=1; continue ;;
		esac
		open=1 ran=1 silent=0
		(cd "$B/zktest" && exec "${JAVA_HOME:+$JAVA_HOME/bin/}java" "@$B/kinds/$kind.args" "-Dqueue.until=$QUEUE_UNTIL" Worker "$QUEUE_URL" "$id" "$kind")
		code=$?
		if [ $code -ne 0 ]; then
			echo "[$id] the $kind JVM ended with $code"; ask gone "$kind" > /dev/null
			crashes=$((crashes + 1)); [ $crashes -ge 20 ] && exit 12
		fi
		break # start again with the first kind
	done
	[ $open = 0 ] && exit 0
	[ $ran = 0 ] && sleep 2
done
