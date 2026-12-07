#!/bin/sh
# Fetches label updates before the daily pipeline run: the DailyMed download (I4), then the conversion of
# new SPL files to JSON Lines (I5). Run from the repository root, then `run daily`.
#
#   scripts/run-labels.sh [data-dir]      default: data
#
# Stops with a non-zero exit code when either step fails, so the daily run does not start on half-written
# files. The labels module keeps its own manifest (raw/dailymed/manifest.tsv) and rejects
# (interchange/labels/rejects.jsonl); this script does not touch the pipeline's run manifest.
set -eu

DATA_DIR="${1:-data}"
SBT="${SBT:-sbt}"

if [ ! -f build.sbt ]; then
  echo "run-labels: run this from the repository root" >&2
  exit 2
fi

echo "run-labels: 1/2 download new label versions from DailyMed into $DATA_DIR"
"$SBT" -batch "labels/runMain medsignal.download.DailyMedDownloader --data-dir $DATA_DIR"

echo "run-labels: 2/2 convert new SPL files to JSON Lines"
"$SBT" -batch "labels/runMain medsignal.spl.SplToJsonLines --data-dir $DATA_DIR"

count=$(find "$DATA_DIR/interchange/labels" -maxdepth 1 -name 'sections-*.jsonl' | wc -l | tr -d ' ')
echo "run-labels: done; $count JSON Lines files in $DATA_DIR/interchange/labels"
