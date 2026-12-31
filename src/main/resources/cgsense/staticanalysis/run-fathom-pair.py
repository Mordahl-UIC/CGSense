"""Run the Fathom entry point twice in one container."""

import os
import re
from pathlib import Path
import subprocess
import sys


def main():
    main_class, expected_java, timeout = sys.argv[1:]
    java_home = os.environ.get("JAVA_HOME")
    java = str(Path(java_home) / "bin" / "java") if java_home else "java"
    version = subprocess.check_output(
        [java, "-XshowSettings:properties", "-version"], stderr=subprocess.STDOUT, text=True
    )
    actual = java_specification_version(version)
    if actual != expected_java:
        sys.exit(f"Expected Java {expected_java} in the Soot image, found Java {actual}")
    if java_home:
        os.environ["PATH"] = str(Path(java_home) / "bin") + os.pathsep + os.environ["PATH"]

    failed = False
    test_roots = main_class == "@test-entrypoints"
    if test_roots:
        soot_jar = "/SootInterface/soot-interface.jar"
        if not Path(soot_jar).is_file():
            sys.exit("Test-derived entry points require a modern CGSense Soot runner")
        subprocess.run(["javac", "-cp", soot_jar, "-d", "/output",
                        "/output/TestRootRunner.java"], check=True)
    for side in ("before", "after"):
        bundle = Path("/input") / side
        graph = Path("/output/cfa0") / (side + ".json")
        complete = Path("/output") / (side + ".complete")
        missing = Path("/output") / (side + ".missing")
        if complete.is_file() and graph.is_file():
            continue
        for path in (graph, graph.with_suffix(".error"), graph.with_suffix(".timeout"), missing):
            if path.exists():
                path.unlink()
        supplemental = sorted((Path("/output") / "supplemental" / side).glob("*.jar"))
        command = [sys.executable, "/SootInterface/run_soot.py", str(bundle / "app.jar"),
                   "--main-class", main_class, "--config", "cfa0", "--timeout", timeout,
                   "--output", str(graph)]
        for dependency in sorted((bundle / "dependencies").glob("*.jar")):
            command.extend(["--dep", str(dependency)])
        for dependency in supplemental:
            command.extend(["--dep", str(dependency)])
        if test_roots:
            # New exports preserve the actual test classpath, which may resolve different
            # dependency versions than the main runtime classpath. Older bundles can still
            # use dependencies/ when they already contain everything required by their tests.
            dependencies = bundle / "test-dependencies"
            if not dependencies.is_dir():
                dependencies = bundle / "dependencies"
            classpath = os.pathsep.join(["VIRTUAL_FS_FOR_JDK", str(bundle / "app.jar"),
                                       str(bundle / "tests.jar"),
                                       *map(str, sorted(dependencies.glob("*.jar"))),
                                       *map(str, supplemental)])
            command = ["timeout", "--kill-after=10s", timeout, java, "-Xmx8g",
                       "-cp", "/output:" + soot_jar, "TestRootRunner", classpath,
                       "/output/" + side + ".entries", str(graph), str(bundle / "app.jar"),
                       str(bundle / "tests.jar")]
        # Keep diagnostics per side so only a failed revision is retried.
        result = subprocess.run(command, cwd="/SootInterface", check=False,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                                errors="replace")
        print(result.stdout, end="", flush=True)
        if (result.returncode != 0 or not graph.is_file()
                or graph.with_suffix(".error").exists() or graph.with_suffix(".timeout").exists()):
            print(f"Fathom did not finish the {side} analysis", file=sys.stderr)
            names = re.findall(r"SootClassNotFoundException: Couldn't find class ([\w.$]+)",
                               result.stdout)
            if names:
                missing.write_text("\n".join(sorted(set(names))) + "\n")
            failed = True
        else:
            complete.touch()
    return int(failed)


def java_specification_version(output):
    for line in output.splitlines():
        if line.strip().startswith("java.specification.version ="):
            value = line.split("=", 1)[1].strip()
            return value[2:] if value.startswith("1.") else value
    return "unknown"


if __name__ == "__main__":
    sys.exit(main())
