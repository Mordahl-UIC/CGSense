"""Fathom-compatible invocation of classic Soot on a modular JDK."""

import argparse
import os
from pathlib import Path
import subprocess


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("--dep", action="append", type=Path, default=[])
    parser.add_argument("--main-class", required=True)
    parser.add_argument("--config", choices=["cfa0"], default="cfa0")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--timeout", default="7200")
    args = parser.parse_args()

    output = args.output
    if not output.is_absolute():
        output = Path("/output") / args.config / output
    output.parent.mkdir(parents=True, exist_ok=True)

    classpath = os.pathsep.join(["VIRTUAL_FS_FOR_JDK", str(args.jar), *map(str, args.dep)])
    command = [
        "timeout", "--kill-after=10s", args.timeout,
        "java", "-Xmx8g", "-jar", "/SootInterface/soot-interface.jar",
        "--callgraph-output", str(output), "-w", "-app", "-f", "none",
        "-p", "cg.spark", "enabled:true", "-cp", classpath,
        "-main-class", args.main_class, args.main_class,
    ]
    result = subprocess.run(command, check=False)
    if result.returncode:
        suffix = ".timeout" if result.returncode in (124, 137) else ".error"
        output.with_suffix(suffix).write_text(f"Soot exited with {result.returncode}\n")
    return result.returncode


if __name__ == "__main__":
    raise SystemExit(main())
