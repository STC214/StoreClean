"""Verify an explicit local build candidate without modifying the analysis or release."""

import argparse
import json
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from datetime import datetime, timezone

import build_module
from file_transactions import write_json
from inspect_apks import ROOT


def preference_lookup_owner(source):
    match = re.search(r"L([^;\n]+);->findPreference\(Ljava/lang/CharSequence;\)Landroidx/preference/Preference;", source)
    if not match:
        raise ValueError("No observed findPreference owner")
    return match[1].replace("/", ".")


def workspace_path(value, within=ROOT):
    path = (ROOT / value).resolve()
    path.relative_to(within.resolve())
    return path


def candidate_inputs(verification):
    work = workspace_path(verification["work_directory"], ROOT / "module/build")
    expected = verification.get("jvm_outputs")
    if not expected or build_module.jvm_outputs(work) != expected:
        raise ValueError("Candidate JVM outputs do not match their verification record; build a new candidate")
    paths = {key: workspace_path(verification[key]) for key in ("apk", "patch", "source_zip")}
    sidecar = workspace_path(verification["artifact_directory"]) / (paths["apk"].name + ".idsig")
    for key, path in {**paths, "idsig": sidecar}.items():
        if build_module.sha256(path) != verification[key + "_sha256"]:
            raise ValueError(f"Candidate {key} does not match its verification record")
    return paths, work


def assert_source_archive(archive, verification):
    expected = verification.get("source_inputs")
    if not expected:
        raise ValueError("Build-time source snapshot missing; build a new candidate")
    build_module.require_source_snapshot(expected)
    build_module.verify_source_archive(archive, expected)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--verification", required=True, help="Verification JSON from an isolated --stage-only build")
    args = parser.parse_args()
    directory = ROOT / "analysis/reviews"
    directory.mkdir(parents=True, exist_ok=True)
    output = workspace_path(tempfile.mkdtemp(prefix="offline-", dir=directory)) / "commands.json"
    records = []
    result = {"time_utc": datetime.now(timezone.utc).isoformat(), "passed": False,
              "scope": "Offline review only. No Android execution or production artifact writes.", "commands": records}
    print(f"Recording: {output}")

    def run(command):
        command = list(map(str, command))
        entry = {"command": command, "status": "started"}
        records.append(entry)
        try:
            child = subprocess.run(command, cwd=ROOT, capture_output=True, timeout=120)
        except subprocess.TimeoutExpired:
            entry.update(status="timed_out", timeout_seconds=120)
            raise
        entry.update(status="finished", exit_code=child.returncode,
                     stdout=child.stdout.decode("utf-8", errors="replace"),
                     stderr=child.stderr.decode("utf-8", errors="replace"))
        if child.returncode:
            raise RuntimeError(entry)
        return entry["stdout"]

    try:
        if not __debug__:
            raise RuntimeError("Run the review without Python optimization")
        verification_path = workspace_path(args.verification)
        result["verification"] = str(verification_path)
        verification_digest = build_module.sha256(verification_path)
        verification = json.loads(verification_path.read_text(encoding="utf-8"))
        result["apk_sha256"] = verification["apk_sha256"]
        build_module.require_matching_inputs(verification)
        paths, work = candidate_inputs(verification)
        assert_source_archive(paths["source_zip"], verification)
        targets = build_module.preflight()
        if targets != verification.get("static_hook_validation"):
            raise ValueError("Static analysis generation or contracts changed; build a new candidate")
        run([sys.executable, "-X", "utf8", "tools/test_regressions.py", "-v"])
        classpath = ";".join(map(str, (work / "tests", work / "classes", build_module.ANDROID, build_module.API)))
        for test in (("PolicyTest",), ("RuntimeFixtureTest", "baseline"),
                     ("RuntimeFixtureTest", "enabled"), ("HookCallbackTest",), ("UpdateOrderTest",), ("AdRulesTest",)):
            run(["java", "-cp", classpath, "io.github.storeclean." + test[0], *test[1:]])
        signer = run(["java", "-jar", build_module.BUILD_TOOLS / "lib/apksigner.jar",
                      "verify", "--print-certs", paths["apk"]])
        certs = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]+)", signer, re.MULTILINE)
        if certs != [build_module.SIGNING_CERT_SHA256]:
            raise ValueError("Candidate signer differs from the expected StoreClean certificate")
        run([build_module.BUILD_TOOLS / "zipalign.exe", "-c", "4", paths["apk"]])
        run(["git", "apply", "--check", "--directory=module/build/patch-check", paths["patch"]])
        if "DRY RUN: no device command executed" not in run([sys.executable, "-X", "utf8", "tools/rollback_module.py"]):
            raise ValueError("Rollback failed to confirm preview-only mode")
        for path in (ROOT / "module/res").rglob("*.xml"):
            ET.parse(path)
        build_module.require_matching_inputs(verification)
        candidate_inputs(verification)
        assert_source_archive(paths["source_zip"], verification)
        if build_module.sha256(verification_path) != verification_digest or build_module.preflight() != targets:
            raise ValueError("Candidate identity changed during review")
        result["passed"] = True
    except BaseException as error:
        result["failure"] = str(error)
        raise
    finally:
        write_json(output, result)
    print("PASS: candidate offline review complete; production APKs and analysis reports unchanged")


if __name__ == "__main__":
    main()
