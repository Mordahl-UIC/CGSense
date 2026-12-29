#!/usr/bin/env bash
set -euo pipefail

checkout=$1
build_tool=$2
java_home=$3
stage=$4
export JAVA_HOME="$java_home" PATH="$java_home/bin:$PATH"
cd "$checkout"

mkdir -p "$stage/bundle/dependencies" "$stage/bundle/test-dependencies" "$stage/classes"
if [[ $build_tool == MAVEN ]]; then
  # The compile goal also restores outputs when an adjacent pair reopened this checkout.
  timeout 30m mvn -B test-compile \
    org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath \
    -DincludeScope=runtime -Dmdep.outputFile=target/cgsense-static-classpath.txt
  timeout 30m mvn -B test-compile \
    org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath \
    -DincludeScope=test -Dmdep.outputFile=target/cgsense-static-test-classpath.txt
  find . -type d -path '*/target/classes' > "$stage/class-dirs"
  find . -type d -path '*/target/test-classes' > "$stage/test-dirs"
  find . -type f -path '*/target/cgsense-static-classpath.txt' -exec cat {} \; \
    -exec printf '\n' \; | tr ':' '\n' > "$stage/classpath"
  find . -type f -path '*/target/cgsense-static-test-classpath.txt' -exec cat {} \; \
    -exec printf '\n' \; | tr ':' '\n' > "$stage/test-classpath"
else
  timeout 30m bash ./gradlew --no-daemon \
    -Porg.gradle.java.installations.paths=/opt/jdk/8,/opt/jdk/11,/opt/jdk/17,/opt/jdk/21 \
    --init-script "$stage/static-classpath.gradle" \
    "-PcgsenseStaticExport=$stage" cgsenseWriteStaticClasspath
fi

declare -A application_dirs test_dirs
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

mkdir -p "$stage/test-classes"
while IFS= read -r directory; do
  [[ -d $directory ]] || continue
  directory=$(realpath "$directory")
  test_dirs["$directory"]=1
  while IFS= read -r -d '' class; do
    destination="$stage/test-classes/${class#"$directory/"}"
    if [[ -f $destination ]] && ! cmp -s "$class" "$destination"; then
      echo "Conflicting test classes: $destination" >&2
      exit 1
    fi
    mkdir -p "${destination%/*}"
    cp -- "$class" "$destination"
  done < <(find "$directory" -type f -name '*.class' -print0)
done < "$stage/test-dirs"
jar cf "$stage/bundle/tests.jar" -C "$stage/test-classes" .

export_dependencies() {
  local classpath=$1 destination=$2
  local dependency prefix index=0 relative group artifact version filename
  local -A seen_dependencies=()
  while IFS= read -r dependency; do
    [[ -n $dependency ]] || continue
    if [[ ! -e $dependency ]]; then
      echo "Classpath entry is missing: $dependency" >&2
      exit 1
    fi
    dependency=$(realpath "$dependency")
    if [[ ${application_dirs[$dependency]:-} || ${test_dirs[$dependency]:-} || ${seen_dependencies[$dependency]:-} ]]; then
      continue
    fi
    seen_dependencies["$dependency"]=1
    index=$((index + 1))
    printf -v prefix '%05d' "$index"
    if [[ -d $dependency ]]; then
      jar cf "$destination/$prefix.jar" -C "$dependency" .
    else
      cp -- "$dependency" "$destination/$prefix.jar"
      # Preserve the original artifact identity even though exported JARs have numbered names.
      # Only recognize standard Maven and Gradle cache layouts with an unclassified JAR.
      if [[ $dependency == */.m2/repository/* ]]; then
        relative=${dependency#*/.m2/repository/}
        filename=${relative##*/}
        relative=${relative%/*}
        version=${relative##*/}
        relative=${relative%/*}
        artifact=${relative##*/}
        group=${relative%/*}
        group=${group//\//.}
      elif [[ $dependency == */modules-2/files-2.1/* ]]; then
        relative=${dependency#*/modules-2/files-2.1/}
        IFS=/ read -r group artifact version _hash filename <<< "$relative"
      else
        continue
      fi
      if [[ $filename == "$artifact-$version.jar" && -n $group ]]; then
        printf '%s\t%s:%s:%s\n' "${destination##*/}/$prefix.jar" "$group" "$artifact" "$version" \
          >> "$stage/bundle/dependency-coordinates.tsv"
      fi
    fi
  done < "$classpath"
}

export_dependencies "$stage/classpath" "$stage/bundle/dependencies"
export_dependencies "$stage/test-classpath" "$stage/bundle/test-dependencies"
