"""Compare settings schemas and hook candidates, and verify read-only evidence."""

import hashlib
import json
import re

from inspect_apks import ROOT, evidence_matches
from file_transactions import analysis_lock, write_json


GETTERS = {
    "isH5TopicEnabled": False,
    "isGlobalNetEnabled": False,
    "isQuickAppEnabled": False,
    "needAutoAddCloudGameIcon": False,
    "needAutoAddCloudGameIconForCloud": False,
    "supportGameLottery": False,
    "isQuickAppGameEnabled": False,
    "isMiniProgramRevisitEnabled": False,
    "needBlockWelfare": True,
    "isChildModeSettingCheck": False,
    "isOrchardEnabled": False,
    "needPhoneClean": True,
    "isAppLockCheck": True,
    "isPermissionManagementCheck": True,
    "isMilinkServiceCheck": True,
}
LEGACY = {("4.126.10", 40007640), ("4.126.s.1", 40007621),
          ("4.126.s.2", 40007622), ("4.127.11", 40007661)}
SNAPSHOT = ("4.131.10", 40008800)
PERSONALIZED = "pref_key_personalized_recommend"
VIDEO = "pref_key_five_image_video_play"


def identity(directory):
    badging = (directory / "badging.txt").read_text(encoding="utf-8").splitlines()[0]
    if not badging.startswith("package: name='com.xiaomi.market' "):
        raise ValueError(f"Not an app-store sample: {directory}")
    return (re.search(r"versionName='([^']+)'", badging)[1],
            int(re.search(r"versionCode='([^']+)'", badging)[1]))


def snapshot_schema(settings, baseline):
    expected = {row["key"]: row["category"] for row in baseline}
    expected[VIDEO] = expected["pref_key_orchard"]
    if len(settings) != len(expected) or {row["key"]: row["category"] for row in settings} != expected:
        raise ValueError("Snapshot settings schema differs from registered policy")
    return [dict(row, required=False if row["required"] is False or row["key"] == VIDEO else None)
            for row in settings]


def schema(directory):
    resources = (directory / "resources.txt").read_text(encoding="utf-8")
    resources = "\n".join(block for block in re.split(r"^      config ", resources, flags=re.MULTILINE)[1:] if block.startswith("zh-rCN:"))
    titles = {}
    for match in re.finditer(r'resource (0x[0-9a-f]+) com\.xiaomi\.market:string/([^:]+):[^\n]*\n\s+\(string8\) "([^\n]*)"', resources):
        if re.search(r"[\u4e00-\u9fff]", match[3]):
            titles.setdefault(match[1], {"name": match[2], "text": match[3]})
    category = None
    item = None
    entries = []
    for line in (directory / "function_settings.xmltree.txt").read_text(encoding="utf-8").splitlines():
        if line.startswith("    E: PreferenceCategory"):
            category = None
            item = None
        elif line.startswith("      A: android:title"):
            category = titles[line.split("=@")[1]]["text"]
        elif line.startswith("      E: CheckBoxPreference"):
            item = {"category": category}
            entries.append(item)
        elif item is not None and line.startswith("        A: android:title"):
            item["title"] = titles[line.split("=@")[1]]["text"]
        elif item is not None and line.startswith("        A: android:key"):
            item["key"] = re.search(r'="([^"]+)"', line)[1]
            item["required"] = None if item["key"] == "pref_key_app_security_check" else item["category"] == "我的页功能管理"
    return entries


def build_reports():
    inventory = json.loads((ROOT / "analysis/inventory.json").read_text(encoding="utf-8"))
    summaries = []
    checks = []
    baseline = None
    for entry in inventory:
        directory = ROOT / entry["analysis_directory"]
        with (ROOT / entry["file"]).open("rb") as source:
            assert hashlib.file_digest(source, "sha256").hexdigest() == entry["sha256"]
        with (ROOT / entry["copy"]).open("rb") as source:
            assert hashlib.file_digest(source, "sha256").hexdigest() == entry["sha256"]
        name, code = identity(directory)
        profile = "legacy" if (name, code) in LEGACY else "snapshot" if (name, code) == SNAPSHOT else "unregistered"
        settings = []
        settings_path = directory / "function_settings.xmltree.txt"
        relative = str(settings_path.relative_to(ROOT))
        capture = next((item for item in reversed(entry.get("commands", []))
                        if item.get("stdout_path") == relative), {})
        if profile != "unregistered" or evidence_matches(capture, settings_path, entry["sha256"]):
            try:
                settings = schema(directory)
            except (ValueError, KeyError, IndexError, TypeError):
                if profile != "unregistered":
                    raise
        getters = GETTERS if profile == "legacy" else {}
        if profile == "legacy":
            if len(settings) != 16:
                raise ValueError(f"{name}: legacy settings schema changed")
            if baseline is None:
                baseline = settings
        if profile == "snapshot":
            if baseline is None:
                raise ValueError("Missing historical baseline for the snapshot schema")
            settings = snapshot_schema(settings, baseline)
            recommend = (directory / "recommend_settings.xmltree.txt").read_text(encoding="utf-8")
            if len(re.findall(r'android:key[^\n]*="' + PERSONALIZED + r'"', recommend)) != 1:
                raise ValueError("Snapshot personalized switch missing or ambiguous")
            getters = {key: value for key, value in GETTERS.items() if value is False or key == "needBlockWelfare"}
            getters["shouldShowPersonalizedRecommend"] = False
        utils = (directory / "SettingsUtils.smali").read_text(encoding="utf-8") if getters else ""
        hooks = {}
        for method, result in getters.items():
            match = re.search(r"^\.method public static " + method + r"\(\)Z\n.*?^\.end method", utils, re.MULTILINE | re.DOTALL)
            assert match, f"Missing getter: {method} ({name})"
            hooks[method] = {"required_return": result, "strings": re.findall(r'const-string(?:/jumbo)? \w+, "([^"]*)"', match[0])}
        if getters:
            orchard = (directory / "OrchardEntranceManager.smali").read_text(encoding="utf-8")
            assert ".method public static final isOpen()Z" in orchard
        assert "isSupportAppSecurityCheck" not in GETTERS
        checks.append({"version": name, "profile": profile, "original_and_copy_hash": "PASS",
                       "settings_count": len(settings), "getters_present": len(hooks), "security_check_excluded": "PASS"})
        summaries.append({"version": name, "version_code": code, "sha256": entry["sha256"],
                          "directory": entry["analysis_directory"], "settings": settings,
                          "additional_switches": {PERSONALIZED: False} if profile == "snapshot" else {},
                          "getter_candidates": hooks})
        print(f"{name} ({code}): {profile}; original/copy SHA-256 PASS; {len(settings)} settings; {len(hooks)} getter candidates")
    key_schemas = [[(item["category"], item["key"], item["required"]) for item in value["settings"]]
                   for value in summaries if (value["version"], value["version_code"]) in LEGACY]
    schemas_equal = all(value == key_schemas[0] for value in key_schemas)
    assert schemas_equal
    return ({"schemas_equal": schemas_equal, "schema_equality_scope": "legacy only", "versions": summaries},
            {"checks": checks, "schemas_equal": schemas_equal, "schema_equality_scope": "legacy only",
             "scope": "static analysis only; device runtime not tested"})


def main():
    # A comparison alone is not a signed verification run and must not supersede that generation.
    with analysis_lock(ROOT):
        comparison, verification = build_reports()
        path = ROOT / "analysis/comparison_preview"
        path.mkdir(exist_ok=True)
        write_json(path / "comparison.json", comparison)
        write_json(path / "verification.json", verification)
        print(f"Comparison preview: {path}; run verify_analysis.py to update the verified generation")


if __name__ == "__main__":
    main()
