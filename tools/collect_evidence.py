"""Collect reproducible evidence for APKs in the analysis inventory."""

import hashlib
import json
import re

from inspect_apks import AAPT, ROOT, capture_cached, evidence_matches
from file_transactions import analysis_lock
from compare_apks import LEGACY, SNAPSHOT, identity


CLASSES = (
    "com.xiaomi.market.business_ui.settings.function.FunctionSettingsFragment",
    "com.xiaomi.market.business_ui.settings.PreferenceHelperKt",
    "com.xiaomi.market.util.SettingsUtils",
    "com.xiaomi.market.util.OrchardEntranceManager",
    "com.xiaomi.market.util.PrefUtils",
    "com.xiaomi.market.model.PageConfig",
    "com.xiaomi.market.incentive.orchard.OrchardSdkHelper",
    "com.xiaomi.market.incentive.IncentiveSDKHelper",
    "com.xiaomi.market.incentive.IncentiveRouter",
    "com.xiaomi.market.business_ui.main.MarketTabActivity",
    "com.xiaomi.market.business_ui.main.home.NativeHomePagePagerFragment",
    "com.xiaomi.market.business_ui.main.home.HomeFeatureTabFragment",
    "com.xiaomi.market.widget.MainSearchContainer",
    "com.xiaomi.market.ui.DoubleTabProxyActivityWrapper",
    "com.xiaomi.market.ui.entrance.EntranceView",
    "com.xiaomi.market.util.EntranceManager",
    "com.xiaomi.market.util.EntranceConfig",
    "androidx.preference.Preference",
    "androidx.preference.TwoStatePreference",
)
JAVA = [
    "java",
    "-Dcom.android.sdklib.toolsdir=F:/Android/Sdk/cmdline-tools/latest",
    "-classpath",
    "F:/Android/Sdk/cmdline-tools/latest/lib/apkanalyzer-classpath.jar",
    "com.android.tools.apk.analyzer.ApkAnalyzerCli",
]

COMMON_EVIDENCE = {
    "badging.txt", "resources.txt", "signature.txt", "function_settings.xmltree.txt",
    "PrefUtils.smali", "SettingsUtils.smali", "OrchardEntranceManager.smali", "OrchardSdkHelper.smali",
    "Preference.smali", "TwoStatePreference.smali", "FunctionSettingsFragment.smali",
}
LEGACY_EVIDENCE = COMMON_EVIDENCE | {"EntranceManager.smali", "EntranceView.smali"}
SNAPSHOT_EVIDENCE = COMMON_EVIDENCE | {
    "recommend_settings.xmltree.txt", "RecommendSettingsFragment.smali", "PreferenceLookupOwner.smali",
}


def capture_command(name, directory, sample):
    if name == "badging.txt":
        command = [AAPT, "dump", "badging", sample]
    elif name == "resources.txt":
        command = [AAPT, "dump", "--values", "resources", sample]
    elif name == "signature.txt":
        command = ["java", "-jar", AAPT.parent / "lib/apksigner.jar", "verify", "--verbose", "--print-certs", sample]
    elif name.endswith(".xmltree.txt"):
        resource = name.removesuffix(".xmltree.txt")
        text = (directory / "resources.txt").read_text(encoding="utf-8")
        match = re.search(r"resource 0x[0-9a-f]+ com\.xiaomi\.market:xml/" + re.escape(resource)
                          + r':[^\n]*\n\s+\(string8\) "([^"]+)"', text)
        if match is None:
            raise ValueError(f"Missing XML contract: {resource}")
        command = [AAPT, "dump", "xmltree", sample, match[1]]
    elif name.endswith(".smali"):
        classes = (*CLASSES, "com.xiaomi.market.business_ui.settings.recommend.RecommendSettingsFragment")
        target = next((cls for cls in classes if cls.rsplit(".", 1)[-1] + ".smali" == name), None)
        if name == "PreferenceLookupOwner.smali":
            source = (directory / "FunctionSettingsFragment.smali").read_text(encoding="utf-8")
            match = re.search(r"L([^;]+);->findPreference\(Ljava/lang/CharSequence;\)Landroidx/preference/Preference;", source)
            target = match[1].replace("/", ".") if match else None
        if target is None:
            raise ValueError(f"Unrecognized class evidence: {name}")
        command = JAVA + ["dex", "code", "--class", target, sample]
    else:
        raise ValueError(f"Unrecognized evidence contract: {name}")
    return list(map(str, command))


def attest_evidence(root, entry, names):
    directory = root / entry["analysis_directory"]
    sample = root / entry["copy"]
    receipt = directory / "evidence_commands.json"
    if not receipt.is_file():
        raise ValueError(f"Missing evidence receipt: {receipt}; run collect_evidence.py")
    records = {record["stdout_path"].replace("\\", "/"): record
               for record in json.loads(receipt.read_text(encoding="utf-8"))}
    verified = {}
    for name in sorted(names):
        path = directory / name
        relative = path.relative_to(root).as_posix()
        record = records.get(relative, {})
        if (not evidence_matches(record, path, entry["sha256"])
                or record.get("command") != capture_command(name, directory, sample)):
            raise ValueError(f"Missing or changed successful evidence: {path}; run collect_evidence.py")
        verified[relative] = record["stdout_sha256"]
    return verified


def main():
    with analysis_lock(ROOT):
        collect_locked()


def collect_locked():
    inventory = json.loads((ROOT / "analysis/inventory.json").read_text(encoding="utf-8"))
    for entry in inventory:
        directory = ROOT / entry["analysis_directory"]
        apk = ROOT / entry["copy"]
        command_file = directory / "evidence_commands.json"
        commands = json.loads(command_file.read_text(encoding="utf-8")) if command_file.exists() else []
        with apk.open("rb") as source:
            if hashlib.file_digest(source, "sha256").hexdigest() != entry["sha256"]:
                raise ValueError(f"Analysis APK hash changed: {apk}")
        def collect(command, artifact):
            capture_cached(command, artifact, command_file, commands, entry["sha256"])

        collect([AAPT, "dump", "badging", apk], directory / "badging.txt")
        collect([AAPT, "dump", "--values", "resources", apk], directory / "resources.txt")
        collect(["java", "-jar", AAPT.parent / "lib/apksigner.jar", "verify", "--verbose", "--print-certs", apk],
                directory / "signature.txt")
        version = identity(directory)
        if version not in LEGACY and version != SNAPSHOT:
            print(f"{directory.name}: core receipts refreshed; optional unregistered evidence uses analyze_update.py")
            continue
        for name in CLASSES:
            artifact = directory / (name.rsplit(".", 1)[1] + ".smali")
            collect(JAVA + ["dex", "code", "--class", name, str(apk)], artifact)
        extra = SNAPSHOT_EVIDENCE - COMMON_EVIDENCE if version == SNAPSHOT else set()
        for name in sorted({"function_settings.xmltree.txt"} | extra):
            collect(capture_command(name, directory, apk), directory / name)
        resources = (directory / "resources.txt").read_text(encoding="utf-8")
        for layout in ("native_main_search_box_layout", "main_search_container"):
            match = re.search(r"resource 0x[0-9a-f]+ com\.xiaomi\.market:layout/" + layout + r":.*?\n\s+\(string8\) \"([^\"]+)\"", resources)
            if not match:
                raise ValueError("Missing layout: " + layout)
            artifact = directory / (layout + ".xmltree.txt")
            collect([str(AAPT), "dump", "xmltree", str(apk), match[1]], artifact)
        print(f"{directory.name}: {len(commands)} evidence commands passed")


if __name__ == "__main__":
    main()
