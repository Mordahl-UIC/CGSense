#!/usr/bin/env bash
set -euo pipefail

checkout=$1
build_tool=$2
java_home=$3
stage=$4
export JAVA_HOME="$java_home" PATH="$java_home/bin:$PATH"
cd "$checkout"

mkdir -p "$stage/bundle/dependencies" "$stage/classes"
if [[ $build_tool == MAVEN ]]; then
  # The compile goal also restores outputs when an adjacent pair reopened this checkout.
  timeout 30m mvn -B test-compile \
    org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath \
    -DincludeScope=runtime -Dmdep.outputFile=target/cgsense-static-classpath.txt
  find . -type d -path '*/target/classes' > "$stage/class-dirs"
  find . -type f -path '*/target/cgsense-static-classpath.txt' -exec cat {} \; \
    -exec printf '\n' \; | tr ':' '\n' > "$stage/classpath"
else
  timeout 30m bash ./gradlew --no-daemon \
    -Porg.gradle.java.installations.paths=/opt/jdk/8,/opt/jdk/11,/opt/jdk/17,/opt/jdk/21 \
    --init-script "$stage/static-classpath.gradle" \
    "-PcgsenseStaticExport=$stage" cgsenseWriteStaticClasspath
fi

declare -A application_dirs seen_dependencies
while IFS= read -r directory; do
  [[ -d $directory ]] || continue
  directory=$(realpath "$directory")
  application_dirs["$directory"]=1
  while IFS= read -r -d '' class; do
    destination="$stage/classes/${class#"$directory/"}"
    if [[ -f $destination ]] && ! cmp -s "$class" "$destination"; then
      echo "Conflicting application classes: ${class#"$directory/"}" >&2
      exit 1
    fi
    mkdir -p "${destination%/*}"
    cp -- "$class" "$destination"
  done < <(find "$directory" -type f -name '*.class' -print0)
done < "$stage/class-dirs"

if ! find "$stage/classes" -type f -name '*.class' -print -quit | grep -q .; then
  echo "No compiled application classes in $checkout" >&2
  exit 1
fi
jar cf "$stage/bundle/app.jar" -C "$stage/classes" .

index=0
while IFS= read -r dependency; do
  [[ -n $dependency ]] || continue
  if [[ ! -e $dependency ]]; then
    echo "Runtime classpath entry is missing: $dependency" >&2
    exit 1
  fi
  dependency=$(realpath "$dependency")
  if [[ ${application_dirs[$dependency]:-} || ${seen_dependencies[$dependency]:-} ]]; then
    continue
  fi
  seen_dependencies["$dependency"]=1
  index=$((index + 1))
  printf -v prefix '%05d' "$index"
  if [[ -d $dependency ]]; then
    jar cf "$stage/bundle/dependencies/$prefix.jar" -C "$dependency" .
  else
    cp -- "$dependency" "$stage/bundle/dependencies/$prefix.jar"
  fi
done < "$stage/classpath"
