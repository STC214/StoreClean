"""Locate caller evidence without full third-party decompilation."""

import json
import argparse
import re
import subprocess
import zipfile
import hashlib

from inspect_apks import ROOT
from file_transactions import analysis_lock, atomic_write, write_json


DEXDUMP = "F:/Android/Sdk/build-tools/36.1.0/dexdump.exe"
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
        references = []
        commands = []
        copy = ROOT / entry["copy"]
        with copy.open("rb") as source:
            if hashlib.file_digest(source, "sha256").hexdigest() != entry["sha256"]:
                raise ValueError(f"Analysis APK hash changed: {copy}")
        with zipfile.ZipFile(copy) as archive:
            for dex in entry["dex"]:
                path = directory / dex["name"]
                if not path.is_file() or hashlib.sha256(path.read_bytes()).hexdigest() != dex["sha256"]:
                    data = archive.read(dex["name"])
                    if hashlib.sha256(data).hexdigest() != dex["sha256"]:
                        raise ValueError(f"DEX hash mismatch: {path}")
                    atomic_write(path, data)
                command = [DEXDUMP, "-d", str(path)]
                class_name = method_name = ""
                with (directory / (dex["name"] + ".stderr.txt")).open("w", encoding="utf-8") as errors:
                    process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=errors, text=True, encoding="utf-8", errors="replace")
                    for line in process.stdout:
                        if "Class descriptor" in line:
                            class_name = line.strip()
                        elif re.search(r"\bname\s+: '", line):
                            method_name = line.strip()
                        if TARGETS.search(line) and ("invoke-" in line or "const-string" in line):
                            references.append({"dex": dex["name"], "class": class_name, "method": method_name, "instruction": line.strip()})
                    status = process.wait()
                commands.append({"command": command, "exit_code": status})
                if status:
                    raise RuntimeError(commands[-1])
        write_json(directory / "caller_references.json", references)
        write_json(directory / "trace_commands.json", commands)
        print(f"{directory.name}: {len(references)} targeted caller references")


if __name__ == "__main__":
    main()
