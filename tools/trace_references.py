"""Locate caller evidence without full third-party decompilation."""

import json
import argparse
import re
import subprocess
import tempfile
import zipfile
import hashlib
import shutil
from pathlib import Path

from inspect_apks import ROOT
from file_transactions import analysis_lock, replace_set, write_json


DEXDUMP = "F:/Android/Sdk/build-tools/36.1.0/dexdump.exe"
TRACE_TIMEOUT = 180
TARGETS = re.compile(r"OrchardEntranceManager;?\.(?:isOpen|close|reopen)|SettingsUtils;?\.(?:isOrchardEnabled|needBlockWelfare)|pref_key_short_play|pref_key_orchard|orchard_entry|orchard_floating_button|\.launchOrchard|\.handleOrchard")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", help="Limit tracing to one inventory analysis directory")
    args = parser.parse_args()
    with analysis_lock(ROOT):
        trace_locked(args)


def trace_locked(args):
    entries = json.loads((ROOT / "analysis/inventory.json").read_text(encoding="utf-8"))
    for entry in entries:
        directory = ROOT / entry["analysis_directory"]
        if args.directory and directory.name != args.directory:
            continue
        copy = ROOT / entry["copy"]
        with copy.open("rb") as source:
            if hashlib.file_digest(source, "sha256").hexdigest() != entry["sha256"]:
                raise ValueError(f"Analysis APK hash changed: {copy}")
        references = []
        commands = []
        with tempfile.TemporaryDirectory(prefix=".trace-", dir=directory) as temporary:
            work = Path(temporary)
            reports = []
            with zipfile.ZipFile(copy) as archive:
                for dex in entry["dex"]:
                    name = dex["name"]
                    if not re.fullmatch(r"classes\d*\.dex", name):
                        raise ValueError(f"Unexpected DEX filename: {name}")
                    path = work / name
                    with archive.open(name) as source, path.open("wb") as output:
                        shutil.copyfileobj(source, output)
                    with path.open("rb") as source:
                        if hashlib.file_digest(source, "sha256").hexdigest() != dex["sha256"]:
                            raise ValueError(f"DEX hash mismatch: {name}")
                    command = [DEXDUMP, "-d", str(path)]
                    stdout = work / (name + ".stdout.txt")
                    stderr = work / (name + ".stderr.txt")
                    with stdout.open("wb") as output, stderr.open("wb") as errors:
                        result = subprocess.run(command, stdout=output, stderr=errors, timeout=TRACE_TIMEOUT)
                    commands.append({"command": command, "exit_code": result.returncode,
                                     "dex_sha256": dex["sha256"], "timeout_seconds": TRACE_TIMEOUT})
                    if result.returncode:
                        raise RuntimeError(commands[-1])
                    reports.append(stderr)
                    class_name = method_name = ""
                    with stdout.open(encoding="utf-8", errors="replace") as output:
                        for line in output:
                            if "Class descriptor" in line:
                                class_name, method_name = line.strip(), ""
                            elif re.search(r"\bname\s+: '", line):
                                method_name = line.strip()
                            if TARGETS.search(line) and ("invoke-" in line or "const-string" in line):
                                references.append({"dex": name, "class": class_name, "method": method_name,
                                                   "instruction": line.strip()})
            for name, payload in (("caller_references.json", references), ("trace_commands.json", commands)):
                path = work / name
                write_json(path, payload)
                reports.append(path)
            # Backups live outside the temporary directory so recovery data survives a failed restore.
            replace_set(directory, [(path, directory / path.name) for path in reports], already_locked=True)
        print(f"{directory.name}: {len(references)} targeted caller references")


if __name__ == "__main__":
    main()
