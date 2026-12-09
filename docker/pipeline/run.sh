#!/usr/bin/env bash
# Entry point of the pipeline container.
#
#   stages <name> [<name> ...]     run the named stages one after another (medsignal.common.StageRunner)
#   run <cadence> [options]        one orchestrated run (medsignal.run.Main), for example: run daily
#   anything else                  executed as given, for example: bash
#
# The container exits with the status of the first command that fails, so a failed stage or a
# failed quality check keeps the application from starting.
#
# Read from the environment:
#   MEDSIGNAL_DATA_DIR           the data folder inside the container (default /data)
#   MEDSIGNAL_SERVING_URL        JDBC URL of the serving database (required)
#   MEDSIGNAL_SERVING_USER       its user (required)
#   MEDSIGNAL_SERVING_PASSWORD   its password; read by the pipeline itself, never put on a command line
#   MEDSIGNAL_DRIVER_MEMORY      heap of the Spark driver (default 4g)
#   MEDSIGNAL_SPARK_MASTER       Spark master (default local[*])
#   MEDSIGNAL_CADENCE            cadence passed to each stage in "stages" mode (default full)
#   MEDSIGNAL_JAVA_OPTIONS       more options for the driver, for example
#                                -Dmedsignal.publish.skipUnchanged=false
set -euo pipefail

JAR=/opt/medsignal/medsignal-pipeline.jar
SEED=/opt/medsignal/reference
DATA_DIR="${MEDSIGNAL_DATA_DIR:-/data}"
MASTER="${MEDSIGNAL_SPARK_MASTER:-local[*]}"

usage() {
  sed -n '2,9p' "$0" | sed 's/^# \{0,1\}//'
}

# An empty data folder (a new volume, a clean machine) gets the committed reference files.
seed_reference() {
  if [ ! -e "$DATA_DIR/reference/formulary.csv" ]; then
    echo "medsignal: no reference files in $DATA_DIR, copying the committed ones"
    mkdir -p "$DATA_DIR/reference"
    for item in "$SEED"/*; do
      [ -e "$DATA_DIR/reference/$(basename "$item")" ] || cp -r "$item" "$DATA_DIR/reference/"
    done
  fi
}

require_serving() {
  : "${MEDSIGNAL_SERVING_URL:?MEDSIGNAL_SERVING_URL is not set}"
  : "${MEDSIGNAL_SERVING_USER:?MEDSIGNAL_SERVING_USER is not set}"
}

submit() {
  local main_class="$1"
  shift
  local options="-Dmedsignal.dataDir=$DATA_DIR"
  options="$options -Dmedsignal.spark.master=$MASTER"
  options="$options -Dmedsignal.serving.url=$MEDSIGNAL_SERVING_URL"
  options="$options -Dmedsignal.serving.user=$MEDSIGNAL_SERVING_USER"
  options="$options ${MEDSIGNAL_JAVA_OPTIONS:-}"
  "${SPARK_HOME:-/opt/spark}/bin/spark-submit" \
    --master "$MASTER" \
    --driver-memory "${MEDSIGNAL_DRIVER_MEMORY:-4g}" \
    --driver-java-options "$options" \
    --class "$main_class" \
    "$JAR" "$@"
}

case "${1:-}" in
  stages)
    shift
    if [ "$#" -eq 0 ]; then
      usage
      exit 1
    fi
    require_serving
    seed_reference
    for stage in "$@"; do
      echo "medsignal: stage $stage"
      submit medsignal.common.StageRunner "$stage" --cadence "${MEDSIGNAL_CADENCE:-full}"
    done
    echo "medsignal: all stages done: $*"
    ;;
  run)
    require_serving
    seed_reference
    submit medsignal.run.Main "$@"
    ;;
  "" | -h | --help | help)
    usage
    ;;
  *)
    exec "$@"
    ;;
esac
