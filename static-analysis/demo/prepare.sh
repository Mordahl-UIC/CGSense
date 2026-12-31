#!/usr/bin/env bash
set -euo pipefail

demo=$(cd -- "$(dirname -- "$0")" && pwd)
destination=${1:-target/static-analysis-demo}
version=${2:-8}
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT

release=(--release "$version")
if [[ $version == 8 && $(javac -version 2>&1) == 'javac 1.8.'* ]]; then
  release=(-source 8 -target 8)
fi
mkdir -p "$scratch/dependency"
javac "${release[@]}" -g -d "$scratch/dependency" "$demo/dependency/Support.java"
jar cf "$scratch/support.jar" -C "$scratch/dependency" .

for side in before after; do
  mkdir -p "$scratch/$side" "$destination/$side/dependencies"
  cp -- "$scratch/support.jar" "$destination/$side/dependencies/support.jar"
  javac "${release[@]}" -g -cp "$scratch/support.jar" -d "$scratch/$side" "$demo/$side/Main.java"
  jar cf "$destination/$side/app.jar" -C "$scratch/$side" .
done
