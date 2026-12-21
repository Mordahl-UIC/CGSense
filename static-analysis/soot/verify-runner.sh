#!/usr/bin/env bash
set -euo pipefail

if (( $# < 1 || $# > 2 )); then
  echo "Usage: bash verify-runner.sh java-version [docker-image]" >&2
  exit 2
fi

version=$1
if [[ ! $version =~ ^[0-9]+$ ]]; then
  echo "Unknown CGSense Java version: $version" >&2
  exit 2
fi

repo=$(cd -- "$(dirname -- "$0")/../.." && pwd)
runner_options=()
if (( $# == 2 )); then
  image=$2
  runner_options=(--soot-runner "$version=$image")
else
  catalog="$repo/src/main/resources/cgsense/staticanalysis/soot-runners.properties"
  image=$(awk -F= -v version="$version" '$1 == version { print $2 }' "$catalog")
  if [[ -z $image ]]; then
    echo "No default runner image for Java $version. Pass a custom image to verify it." >&2
    exit 2
  fi
fi

driver="$repo/target/cgsense-0.1.0-SNAPSHOT-jar-with-dependencies.jar"
if [[ ! -f $driver ]]; then
  echo 'Build CGSense with mvn -B package before running this check.' >&2
  exit 1
fi
output=$(mktemp -d "$repo/target/soot-java$version.XXXXXX")

docker run --rm --user "$(id -u):$(id -g)" --entrypoint bash \
  -v "$repo/static-analysis/demo:/demo:ro" -v "$output:/demo-output" \
  "$image" /demo/prepare.sh /demo-output "$version"

java -jar "$driver" static-callgraph-pair \
  --before "$output/before" --after "$output/after" --output "$output/results" \
  --target-java "$version" --static-main-class demo.Main "${runner_options[@]}"

jq -e --arg image "$image" '.status == "success" and .image == $image' \
  "$output/results/analysis.json" >/dev/null

for side in before after; do
  graph="$output/results/$side/static-callgraph.json"
  jq -e 'any(.edges[]; .caller == "demo.Main#main([Ljava/lang/String;)V" and
    .callee == "demo.library.Support#check(Ljava/lang/Object;)V")' "$graph" >/dev/null
  jq -e 'any(.edges[]; .caller == "demo.library.Support#check(Ljava/lang/Object;)V" and
    .callee == "java.util.Objects#requireNonNull(Ljava/lang/Object;)Ljava/lang/Object;")' \
    "$graph" >/dev/null
  jq -e 'any(.edges[]; .caller == "java.util.Objects#requireNonNull(Ljava/lang/Object;)Ljava/lang/Object;" and
    .callee == "java.lang.NullPointerException#<init>()V")' "$graph" >/dev/null
done

checkout_ship='any(.edges[]; .caller == "demo.Main#checkout()V" and .callee == "demo.Main#ship()V")'
jq -e "$checkout_ship | not" "$output/results/before/static-callgraph.json" >/dev/null
jq -e "$checkout_ship" "$output/results/after/static-callgraph.json" >/dev/null
printf 'Java %s verified in %s\n' "$version" "$output/results"
