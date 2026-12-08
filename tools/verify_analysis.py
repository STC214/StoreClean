"""Record literal verification outputs and signature checks for collected APKs."""

import hashlib
import json
import subprocess
import tempfile
import uuid
from pathlib import Path

from inspect_apks import ROOT
from compare_apks import LEGACY, SNAPSHOT, build_reports, identity
from collect_evidence import LEGACY_EVIDENCE, SNAPSHOT_EVIDENCE, attest_evidence
from file_transactions import analysis_lock, replace_set, write_json


def run(command):
    result = subprocess.run(command, cwd=ROOT, capture_output=True, text=True, encoding="utf-8", errors="replace")
    record = {"command": command, "exit_code": result.returncode, "stdout": result.stdout, "stderr": result.stderr}
    if result.returncode != 0:
        raise RuntimeError(record)
    return record


def main():
    with analysis_lock(ROOT):
        verify_locked()


def verify_locked():
    if not __debug__:
        raise RuntimeError("Run analysis verification without Python optimization")
    for path in (ROOT / "tools").glob("*.py"):
        compile(path.read_text(encoding="utf-8"), str(path), "exec")
    records = []
    inventory_bytes = (ROOT / "analysis/inventory.json").read_bytes()
    inventory = json.loads(inventory_bytes)
    class_hashes = {}
    coverage = {}
    bound_evidence = {}
    for entry in inventory:
        directory = ROOT / entry["analysis_directory"]
        attest_evidence(ROOT, entry, {"badging.txt"})
        version = identity(directory)
        records.append(run(["java", "-jar", "F:/Android/Sdk/build-tools/36.1.0/lib/apksigner.jar", "verify", "--print-certs", str(ROOT / entry["copy"])]))
        class_hashes[directory.name] = {path.name: hashlib.sha256(path.read_bytes()).hexdigest() for path in directory.glob("*.smali")}
        for filename in ("evidence_commands.json", "trace_commands.json"):
            path = directory / filename
            if not path.exists() and version not in LEGACY and version != SNAPSHOT:
                continue
            commands = json.loads(path.read_text(encoding="utf-8"))
            assert commands and all(command["exit_code"] == 0 for command in commands)
            for command in commands:
                if command.get("stdout_sha256"):
                    artifact = ROOT / command["stdout_path"]
                    with artifact.open("rb") as data:
                        assert hashlib.file_digest(data, "sha256").hexdigest() == command["stdout_sha256"]
                    assert command["sample_sha256"] == entry["sha256"]
        if version in LEGACY or version == SNAPSHOT:
            assert len(class_hashes[directory.name]) >= 12
            required = LEGACY_EVIDENCE if version in LEGACY else SNAPSHOT_EVIDENCE
            bound_evidence[entry["sha256"]] = attest_evidence(ROOT, entry, required)
        coverage[version[0]] = "registered" if version in LEGACY or version == SNAPSHOT else "sample only"
    assert class_hashes["apk_2"] == class_hashes["apk_3"]
    comparison, summary = build_reports()
    records.insert(0, {"operation": "compare_apks.build_reports", "exit_code": 0})
    verification = {"records": records, "collected_class_sha256": class_hashes, "sample_coverage": coverage,
                    "bound_evidence": bound_evidence,
                    "s1_s2_collected_classes_identical": True, "device_runtime": "NOT TESTED",
                    "module_build": "See module build verification record"}
    generation = {"generation": uuid.uuid4().hex, "inventory_sha256": hashlib.sha256(inventory_bytes).hexdigest()}
    publish_reports(comparison, summary, verification, generation)
    count = len(class_hashes["apk_2"])
    print(f"PASS: scripts parse; {len(inventory)} sample signatures and original/copy hashes verified; "
          f"{count} collected classes identical between s.1 and s.2")


def publish_reports(comparison, summary, verification, generation):
    directory = ROOT / "analysis"
    staging = Path(tempfile.mkdtemp(prefix=".verified-analysis-", dir=directory))
    names = ("comparison.json", "verification.json", "verification_commands.json")
    for name, data in zip(names[:2], (comparison, summary)):
        write_json(staging / name, {**data, **generation})
    reports = {name: hashlib.sha256((staging / name).read_bytes()).hexdigest() for name in names[:2]}
    write_json(staging / names[2], {**verification, **generation, "report_hashes": reports})
    replace_set(staging, [(staging / name, directory / name) for name in names], already_locked=True)
    try:
        staging.rmdir()
    except OSError as error:
        print(f"Analysis reports committed; staging cleanup needs attention: {staging}: {error}")


if __name__ == "__main__":
    main()
