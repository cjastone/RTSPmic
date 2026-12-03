#!/usr/bin/env bash
# Soak test: one continuous RTSP (TCP) client + periodic status sampling.
# Usage: tools/soak.sh <seconds> [status-url] [rtsp-url] [sample-seconds]
# Reports capture frame-rate stability, overruns, recoveries and whether the client received the full duration.
set -u
DURATION=${1:-600}
STATUS=${2:-http://127.0.0.1:18080/api/status}
RTSP=${3:-rtsp://127.0.0.1:18554/audio}
STEP=${4:-30}
OUT=${SOAK_OUT:-/tmp/soak}
mkdir -p "$OUT"; rm -f "$OUT"/*

ffmpeg -nostdin -loglevel error -y -rtsp_transport tcp -i "$RTSP" -t "$DURATION" "$OUT/client.wav" 2>"$OUT/client.err" &
FF=$!
sample() {
  curl -s -m 5 "$STATUS" | python -I -c "
import sys, json, time
s = json.load(sys.stdin)
print('%s state=%s frames=%d overruns=%d recoveries=%d rtsp_clients=%d mic=%s peak=%d' % (
  time.strftime('%H:%M:%S'), s['service']['state'], s['microphone']['framesCaptured'], s['microphone']['suspectedOverruns'],
  s['service']['recoveries'], s['rtsp']['clientCount'], s['microphone']['state'], s['microphone']['lastPeak']))" 2>/dev/null \
  || echo "$(date +%H:%M:%S) status unreachable"
}
START=$(date +%s)
while [ $(( $(date +%s) - START )) -lt "$DURATION" ]; do sample >>"$OUT/samples.log"; sleep "$STEP"; done
sample >>"$OUT/samples.log"
wait $FF; echo "ffmpeg exit=$?" >"$OUT/result.txt"
ffprobe -v error -show_entries stream=codec_name,sample_rate,channels,duration -of csv=p=0 "$OUT/client.wav" >>"$OUT/result.txt" 2>&1
echo "expected duration ~${DURATION}s" >>"$OUT/result.txt"
echo DONE >>"$OUT/result.txt"
