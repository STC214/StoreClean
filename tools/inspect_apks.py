"""Read-only APK inventory and targeted DEX/resource evidence collection."""

import hashlib
import json
import re
import shutil
import struct
import subprocess
import zipfile
from pathlib import Path
from file_transactions import analysis_lock, atomic_write, write_json


ROOT = Path(__file__).resolve().parents[1]
AAPT = Path("F:/Android/Sdk/build-tools/36.1.0/aapt.exe")
KEYWORDS = re.compile(
    r"导航栏管理|游戏服务管理|其他功能管理|我的页功能管理|应用安全检测|种果树|"
    r"fruit|orchard|plant|function.?setting|navigation.?manage|game.?service|"
    r"feature.?manage|mine.?setting|tab.?manage|home.?activity|welfare|"
    r"功能设置|签到|种树",
    re.IGNORECASE,
)


def dex_strings(data):
    if not data.startswith(b"dex\n"):
        raise ValueError("Unsupported DEX header")
    count, offset = struct.unpack_from("<II", data, 0x38)
    for index in range(count):
        cursor = struct.unpack_from("<I", data, offset + index * 4)[0]
        while data[cursor] & 0x80:
            cursor += 1
        cursor += 1
        end = data.index(b"\0", cursor)
        yield data[cursor:end].decode("utf-8", errors="replace")


def capture(command, output):
    command = list(map(str, command))
    result = subprocess.run(command, capture_output=True, check=False)
    record = {
        "command": command,
        "exit_code": result.returncode,
        "stdout_path": str(output.relative_to(ROOT)),
        "stderr": result.stderr.decode("utf-8", errors="replace"),
    }
    if result.returncode:
        raise RuntimeError(record)
    if not result.stdout:
        raise ValueError(f"Empty evidence from {command}")
    atomic_write(output, result.stdout)
    record["stdout_sha256"] = hashlib.sha256(result.stdout).hexdigest()
    return record


def capture_cached(command, output, command_file, records, sample_hash):
    command = list(map(str, command))
    relative = str(output.relative_to(ROOT))
    prior = next((entry for entry in reversed(records) if entry.get("stdout_path") == relative), None)
    if prior and prior.get("command") == command and evidence_matches(prior, output, sample_hash):
        return prior
    record = capture(command, output)
    record["sample_sha256"] = sample_hash
    records[:] = [entry for entry in records if entry.get("stdout_path") != relative] + [record]
    write_json(command_file, records)
    return record


def evidence_matches(record, output, sample_hash):
    return (record.get("exit_code") == 0 and record.get("sample_sha256") == sample_hash and output.is_file()
            and record.get("stdout_sha256") == hashlib.sha256(output.read_bytes()).hexdigest())


def main():
    with analysis_lock(ROOT):
        inspect_locked()


def inspect_locked():
    if not __debug__:
        raise RuntimeError("Run APK inventory without Python optimization")
    output = ROOT / "analysis"
    output.mkdir(exist_ok=True)
    inventory_path = output / "inventory.json"
    entries = json.loads(inventory_path.read_text(encoding="utf-8")) if inventory_path.exists() else []
    initial_count = len(entries)
    for apk in sorted((ROOT / "store_apk").glob("*.apk")):
        known = next((entry for entry in entries if ROOT / entry["file"] == apk), None)
        if known:
            with apk.open("rb") as source:
                assert hashlib.file_digest(source, "sha256").hexdigest() == known["sha256"], "Registered original changed"
            with (ROOT / known["copy"]).open("rb") as source:
                assert hashlib.file_digest(source, "sha256").hexdigest() == known["sha256"], "Registered copy changed"
            print(f"{apk.name}: existing evidence preserved")
            continue
        number = 1
        while (output / f"apk_{number}").exists():
            number += 1
        directory = output / f"apk_{number}"
        directory.mkdir(exist_ok=True)
        with apk.open("rb") as source:
            original_hash = hashlib.file_digest(source, "sha256").hexdigest()
        copy = directory / "input.apk"
        shutil.copyfile(apk, copy)
        with copy.open("rb") as source:
            assert original_hash == hashlib.file_digest(source, "sha256").hexdigest()
        commands = []
        for command, name in (
                ([AAPT, "dump", "badging", copy], "badging.txt"),
                ([AAPT, "dump", "--values", "resources", copy], "resources.txt"),
                ([AAPT, "dump", "xmltree", copy, "AndroidManifest.xml"], "manifest.txt")):
            capture_cached(command, directory / name, directory / "evidence_commands.json", commands, original_hash)
        hits = []
        dex_inventory = []
        with zipfile.ZipFile(copy) as archive:
            corrupt = archive.testzip()
            if corrupt:
                raise ValueError(f"Corrupt archive member: {corrupt}")
            for name in archive.namelist():
                if re.fullmatch(r"classes\d*\.dex", name):
                    data = archive.read(name)
                    strings = list(dex_strings(data))
                    dex_inventory.append({"name": name, "sha256": hashlib.sha256(data).hexdigest(), "strings": len(strings)})
                    hits.extend({"dex": name, "string": value} for value in strings if KEYWORDS.search(value))
        write_json(directory / "dex_hits.json", hits)
        resources = (directory / "resources.txt").read_text(encoding="utf-8", errors="replace").splitlines()
        resource_hits = []
        for index, line in enumerate(resources):
            if KEYWORDS.search(line):
                resource_hits.append("\n".join(resources[max(0, index - 3):index + 2]))
        atomic_write(directory / "resource_hits.txt", ("\n\n".join(resource_hits) + "\n").encode("utf-8"))
        with apk.open("rb") as source:
            final_hash = hashlib.file_digest(source, "sha256").hexdigest()
        assert original_hash == final_hash, "Original APK changed"
        with copy.open("rb") as source:
            assert hashlib.file_digest(source, "sha256").hexdigest() == original_hash, "Analysis copy changed"
        entry = {"file": str(apk.relative_to(ROOT)), "analysis_directory": str(directory.relative_to(ROOT)), "copy": str(copy.relative_to(ROOT)), "bytes": copy.stat().st_size, "sha256": original_hash, "unchanged": True, "zip_integrity": "passed", "dex": dex_inventory, "commands": commands, "dex_hits": len(hits)}
        entries.append(entry)
        print(f"{apk.name}: sha256={original_hash}; dex={len(dex_inventory)}; hits={len(hits)}; unchanged=True")
    if len(entries) != initial_count or not inventory_path.exists():
        write_json(inventory_path, entries)


if __name__ == "__main__":
    main()
