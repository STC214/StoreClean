"""Append an APK sample without reindexing historical evidence; compare hook classes."""

import argparse
import hashlib
import json
import re
import shutil
import zipfile
from pathlib import Path

from collect_evidence import CLASSES, JAVA
from compare_apks import LEGACY, SNAPSHOT, PERSONALIZED, identity, schema, snapshot_schema
from inspect_apks import AAPT, ROOT, capture_cached, dex_strings
from file_transactions import analysis_lock, write_json


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def validate_evidence_destination(directory):
    directory = directory.resolve()
    base = (ROOT / "analysis").resolve()
    directory.relative_to(base)
    if directory == base:
        raise ValueError("Use a dedicated analysis subdirectory")
    if directory.exists() and any(directory.iterdir()) and not (directory / "input.apk").is_file():
        raise ValueError("Nonempty evidence directory has no bound input.apk")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--directory", type=Path, required=True)
    args = parser.parse_args()
    with analysis_lock(ROOT):
        analyze_locked(args)


def analyze_locked(args):
    if not __debug__:
        raise RuntimeError("Run APK analysis without Python optimization")
    apk = args.apk.resolve()
    directory = args.directory.resolve()
    apk.relative_to(ROOT)
    directory.relative_to(ROOT)
    validate_evidence_destination(directory)
    inventory_path = ROOT / "analysis/inventory.json"
    inventory = json.loads(inventory_path.read_text(encoding="utf-8"))
    original = digest(apk)
    directory.mkdir(parents=True, exist_ok=True)
    copy = directory / "input.apk"
    if copy.exists():
        assert digest(copy) == original, "Existing evidence belongs to another APK"
    else:
        shutil.copyfile(apk, copy)
    command_file = directory / "evidence_commands.json"
    commands = json.loads(command_file.read_text(encoding="utf-8")) if command_file.exists() else []

    def collect(command, name):
        capture_cached(command, directory / name, command_file, commands, original)

    collect([AAPT, "dump", "badging", copy], "badging.txt")
    collect([AAPT, "dump", "--values", "resources", copy], "resources.txt")
    collect([AAPT, "dump", "xmltree", copy, "AndroidManifest.xml"], "manifest.txt")
    collect(["java", "-jar", AAPT.parent / "lib/apksigner.jar", "verify", "--verbose", "--print-certs", copy], "signature.txt")
    version = identity(directory)
    classes = list(CLASSES)
    if version == SNAPSHOT:
        classes.append("com.xiaomi.market.business_ui.settings.recommend.RecommendSettingsFragment")
    failed_optional = []
    collected_classes = []
    for name in classes:
        try:
            collect(JAVA + ["dex", "code", "--class", name, str(copy)], name.rsplit(".", 1)[1] + ".smali")
        except (RuntimeError, ValueError) as error:
            if version in LEGACY or version == SNAPSHOT:
                raise
            failed_optional.append({"class": name, "error": str(error)})
        else:
            collected_classes.append(name)
    if version == SNAPSHOT:
        fragment = (directory / "FunctionSettingsFragment.smali").read_text(encoding="utf-8")
        owner = re.search(r"L([^;]+);->findPreference\(Ljava/lang/CharSequence;\)Landroidx/preference/Preference;", fragment)
        if owner is None:
            raise ValueError("Missing snapshot preference fragment owner")
        collect(JAVA + ["dex", "code", "--class", owner[1].replace("/", "."), str(copy)],
                "PreferenceLookupOwner.smali")
    resources = (directory / "resources.txt").read_text(encoding="utf-8")
    resource_names = [("xml", "function_settings"), ("layout", "main_search_container"),
                      ("layout", "native_main_search_box_layout")]
    if version == SNAPSHOT:
        resource_names.append(("xml", "recommend_settings"))
    collected_settings = False
    for kind, name in resource_names:
        match = re.search(r"resource 0x[0-9a-f]+ com\.xiaomi\.market:" + kind + "/" + name
                          + r':.*?\n\s+\(string8\) "([^"]+)"', resources)
        if not match:
            if version in LEGACY or version == SNAPSHOT:
                raise ValueError("Missing resource: " + name)
            failed_optional.append({"resource": name, "error": "Missing resource"})
            continue
        collect([AAPT, "dump", "xmltree", copy, match[1]], name + ".xmltree.txt")
        collected_settings |= name == "function_settings"
    settings = []
    if collected_settings:
        try:
            settings = schema(directory)
        except (ValueError, KeyError, IndexError, TypeError) as error:
            if version in LEGACY or version == SNAPSHOT:
                raise
            failed_optional.append({"resource": "function_settings", "error": str(error)})
    baseline = ROOT / inventory[0]["analysis_directory"]
    old_settings = schema(baseline)
    schemas_equal = [(s["category"], s["key"], s["required"]) for s in settings] == [
        (s["category"], s["key"], s["required"]) for s in old_settings
    ]
    if version == SNAPSHOT:
        settings = snapshot_schema(settings, old_settings)
    dex = []
    with zipfile.ZipFile(copy) as archive:
        assert archive.testzip() is None
        for name in archive.namelist():
            if re.fullmatch(r"classes\d*\.dex", name):
                data = archive.read(name)
                dex.append({"name": name, "sha256": hashlib.sha256(data).hexdigest(),
                            "strings": sum(1 for _ in dex_strings(data))})
    differences = []
    for name in collected_classes:
        artifact = name.rsplit(".", 1)[1] + ".smali"
        if not (baseline / artifact).is_file() or not (directory / artifact).is_file():
            continue
        old = (baseline / artifact).read_text(encoding="utf-8")
        new = (directory / artifact).read_text(encoding="utf-8")
        method_pattern = r"^\.method (.+)$"
        old_methods = set(re.findall(method_pattern, old, re.MULTILINE))
        new_methods = set(re.findall(method_pattern, new, re.MULTILINE))
        differences.append({"class": name, "identical_smali": old == new,
                            "added_methods": sorted(new_methods - old_methods),
                            "removed_methods": sorted(old_methods - new_methods)})
    assert digest(apk) == digest(copy) == original
    entry = {"file": str(apk.relative_to(ROOT)), "analysis_directory": str(directory.relative_to(ROOT)),
             "copy": str(copy.relative_to(ROOT)), "bytes": apk.stat().st_size, "sha256": original,
             "unchanged": True, "zip_integrity": "passed", "dex": dex, "commands": commands}
    matches = [item for item in inventory if item["sha256"] == original]
    if matches:
        assert matches[0]["analysis_directory"] == entry["analysis_directory"]
        if matches[0].get("commands") != commands:
            matches[0]["commands"] = commands
            write_json(inventory_path, inventory)
    else:
        inventory.append(entry)
        write_json(inventory_path, inventory)
    report = {"apk_sha256": original, "directory": entry["analysis_directory"],
              "baseline_directory": str(baseline.relative_to(ROOT)), "schemas_equal": schemas_equal,
              "settings": settings, "classes": differences, "failed_optional": failed_optional,
              "additional_switches": {PERSONALIZED: False} if version == SNAPSHOT else {},
              "scope": "static evidence only; registration here does not enable a runtime policy"}
    write_json(ROOT / "analysis/update_comparison.json", report)
    write_json(directory / "update_comparison.json", report)
    print(f"PASS: sample inventoried, originals unchanged; equals historical schema: {schemas_equal}")


if __name__ == "__main__":
    main()
