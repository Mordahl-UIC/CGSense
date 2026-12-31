#!/usr/bin/env bash
set -euo pipefail

if (( $# < 2 )); then
  echo "Usage: bash build-runners.sh /path/to/SootInterface java-version [java-version ...]" >&2
  exit 2
fi

upstream=$1
shift
soot_interface_revision=a779d35bb9e7677f2c47e078f5c380b36c34947e
runner_dir=$(cd -- "$(dirname -- "$0")" && pwd)
context=$(mktemp -d)
trap 'rm -rf -- "$context"' EXIT
mkdir "$context/SootInterface"
git -C "$upstream" archive "$soot_interface_revision" | tar -x -C "$context/SootInterface"
(
  cd "$context/SootInterface"
  git apply "$runner_dir/modern-soot.patch"
)
cp -- "$runner_dir/Dockerfile" "$runner_dir/run_soot.py" "$context/"

for version in "$@"; do
  case "$version" in
    11|17|21|25|26) ;;
    *) echo "Unsupported modern runner version: $version" >&2; exit 2 ;;
  esac
  docker build --build-arg "JAVA_VERSION=$version" \
    -t "cgsense-soot:4.7.1-java$version" "$context"
done
