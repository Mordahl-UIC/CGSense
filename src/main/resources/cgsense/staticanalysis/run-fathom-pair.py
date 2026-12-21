"""Run the Fathom entry point twice in one container."""

import os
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
    for side in ("before", "after"):
        bundle = Path("/input") / side
        graph = Path("/output/cfa0") / (side + ".json")
        command = [sys.executable, "/SootInterface/run_soot.py", str(bundle / "app.jar"),
                   "--main-class", main_class, "--config", "cfa0", "--timeout", timeout,
                   "--output", str(graph)]
        for dependency in sorted((bundle / "dependencies").glob("*.jar")):
            command.extend(["--dep", str(dependency)])
        result = subprocess.run(command, cwd="/SootInterface", check=False)
        if (result.returncode != 0 or not graph.is_file()
                or graph.with_suffix(".error").exists() or graph.with_suffix(".timeout").exists()):
            print(f"Fathom did not finish the {side} analysis", file=sys.stderr)
            failed = True
        else:
            (Path("/output") / (side + ".complete")).touch()
    return int(failed)


def java_specification_version(output):
    for line in output.splitlines():
        if line.strip().startswith("java.specification.version ="):
            value = line.split("=", 1)[1].strip()
            return value[2:] if value.startswith("1.") else value
    return "unknown"


if __name__ == "__main__":
    sys.exit(main())
