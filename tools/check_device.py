"""Record explicit ADB baseline/upgrade checks; no data clearing or uninstall."""

import argparse
import hashlib
import re
import shutil
import subprocess
import time
import shlex
import uuid
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from pathlib import Path

from inspect_apks import ROOT
from file_transactions import atomic_write, write_json
from png_capture import inspect_png


MARKET = "com.xiaomi.market"
SETTINGS = "com.xiaomi.market.business_ui.settings.function.FunctionSettingsFragmentActivity"
ADB_TIMEOUT = 30
INSTALL_TIMEOUT = 180


def parse_arguments(argv=None):
    manifest = ET.parse(ROOT / "module/AndroidManifest.xml").getroot()
    version = manifest.get("{http://schemas.android.com/apk/res/android}versionName")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--stage", choices=("before", "upgrade", "after", "settings", "settings-bottom"), required=True)
    parser.add_argument("--apk", default=f"release/storeclean-{version}.apk")
    parser.add_argument("--expect-text", action="append", default=[],
                        help="Expected visible settings text (repeatable); required to verify the bottom viewport")
    parser.add_argument("--expect-switch", action="append", type=switch_expectation, default=[],
                        metavar="LABEL=off,disabled", help="Verify the switch in the matching row (repeatable)")
    args = parser.parse_args(argv)
    if (args.expect_text or args.expect_switch) and args.stage not in {"settings", "settings-bottom"}:
        parser.error("--expect-text and --expect-switch require --stage settings or settings-bottom")
    return args


def package_paths(output):
    paths = []
    for line in output.splitlines():
        if not line.startswith("package:/") or not line.endswith(".apk"):
            raise ValueError("Unexpected pm path output")
        path = line.removeprefix("package:")
        if not re.fullmatch(r"/[A-Za-z0-9._~+=/-]+\.apk", path):
            raise ValueError("Unexpected characters in APK path")
        paths.append(path)
    if not paths:
        raise ValueError("No APK paths returned")
    return paths


def create_session():
    name = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S") + "-" + uuid.uuid4().hex
    directory = ROOT / "analysis/device_checks" / name
    directory.mkdir(parents=True, exist_ok=False)
    return directory


def swipe_coordinates(width, height):
    if width <= 0 or height <= 0:
        raise ValueError("Invalid screen dimensions")
    return width // 2, int(height * 0.82), width // 2, int(height * 0.24)


def settings_focused(output):
    short = SETTINGS.removeprefix(MARKET)
    return any(re.search(r"(?<![\w.])" + re.escape(MARKET) + r"/(?:"
                         + re.escape(SETTINGS) + "|" + re.escape(short) + r")(?=[\s}])", line)
               for line in output.splitlines() if "mCurrentFocus=" in line)


def check_settings_nodes(xml, expected_text):
    nodes = [node for node in ET.fromstring(xml).iter("node") if node.get("package") == MARKET]
    controls = [node for node in nodes if node.get("checkable") == "true" or
                node.get("resource-id", "").endswith((":id/checkbox", ":id/checkbox_widget", ":id/switch_widget"))]
    if not controls:
        raise ValueError("No app-store switch controls in the captured viewport")
    text = {node.get("text") for node in nodes}
    missing = sorted(set(expected_text) - text)
    if missing:
        raise ValueError(f"Expected settings text missing: {missing}")
    return len(controls)


def switch_expectation(value):
    label, _, state = value.rpartition("=")
    checked, _, enabled = state.partition(",")
    if not label.strip() or checked not in {"on", "off"} or enabled not in {"enabled", "disabled"}:
        raise argparse.ArgumentTypeError("Expected LABEL=on|off,enabled|disabled")
    return label.strip(), checked == "on", enabled == "enabled"


def check_switch_rows(xml, expectations):
    root = ET.fromstring(xml)
    parents = {child: parent for parent in root.iter() for child in parent}

    def is_switch(node):
        return node.get("package") == MARKET and (node.get("checkable") == "true" or
               node.get("resource-id", "").endswith((":id/checkbox", ":id/checkbox_widget", ":id/switch_widget")))

    def is_title(node):
        return node.get("package") == MARKET and node.get("resource-id", "").endswith(":id/title")

    checked_rows = []
    for label, checked, enabled in expectations:
        matched = []
        for title in root.iter("node"):
            if title.get("text") != label or not (is_title(title) or is_switch(title)):
                continue
            row = title
            while row.tag == "node" and row.get("package") == MARKET:
                # A list contains sibling rows; a title cannot borrow another row's switch.
                if (row.get("scrollable") == "true" or row.get("class", "").endswith(
                        ("RecyclerView", "ListView", "ScrollView"))):
                    break
                if any(node is not title and is_title(node) for node in row.iter("node")):
                    break
                controls = [node for node in row.iter("node") if is_switch(node)
                            and not any(is_switch(child) for child in list(node.iter("node"))[1:])]
                if len(controls) > 1:
                    break
                if controls:
                    matched.append(controls[0])
                    break
                row = parents[row]
        if len(matched) != 1:
            raise ValueError(f"Missing or ambiguous switch row: {label}")
        control = matched[0]
        if (control.get("checked") != str(checked).lower()
                or control.get("enabled") != str(enabled).lower()):
            raise ValueError(f"Unexpected switch state for {label}: "
                             f"checked={control.get('checked')}, enabled={control.get('enabled')}")
        checked_rows.append({"label": label, "checked": checked, "enabled": enabled})
    return checked_rows


def prepare_install(apk, digest, directory, evidence):
    import json
    from build_module import BUILD_TOOLS, SIGNING_CERT_SHA256

    stem = apk.stem
    records = (apk.with_name(stem + "-verification.json"),
               ROOT / "analysis/release_artifacts" / (stem + "-verification.json"))
    for path in records:
        if path.is_file():
            record = json.loads(path.read_text(encoding="utf-8"))
            if Path(record["apk"]).resolve() == apk and record.get("apk_sha256") == digest:
                break
    else:
        raise ValueError("APK does not match a verification record for this path")
    candidate = directory / apk.name
    shutil.copyfile(apk, candidate)
    if hashlib.sha256(candidate.read_bytes()).hexdigest() != digest:
        raise ValueError("APK changed while preparing the install")
    checks = [
        ([str(BUILD_TOOLS / "aapt.exe"), "dump", "badging", str(candidate)], "package"),
        (["java", "-jar", str(BUILD_TOOLS / "lib/apksigner.jar"), "verify", "--print-certs", str(candidate)], "signature"),
    ]
    for command, kind in checks:
        try:
            result = subprocess.run(command, capture_output=True, timeout=ADB_TIMEOUT)
        except subprocess.TimeoutExpired:
            evidence.append({"command": command, "status": "timed_out", "timeout_seconds": ADB_TIMEOUT})
            raise
        stdout = result.stdout.decode("utf-8", errors="replace")
        evidence.append({"command": command, "exit_code": result.returncode, "stdout": stdout,
                         "stderr": result.stderr.decode("utf-8", errors="replace")})
        if result.returncode:
            raise ValueError(f"APK {kind} check failed")
        if kind == "package":
            first = stdout.splitlines()[0] if stdout else ""
            parsed = re.match(r"^package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'", first)
            if not parsed or parsed.groups() != (
                    "io.github.storeclean", str(record["version_code"]), record["version"]):
                raise ValueError("APK package or version differs from the verified StoreClean module")
        else:
            certs = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]+)", stdout, re.MULTILINE)
            if certs != [SIGNING_CERT_SHA256]:
                raise ValueError("APK is not signed by the expected StoreClean certificate")
    if hashlib.sha256(candidate.read_bytes()).hexdigest() != digest:
        raise ValueError("APK changed during local verification")
    return candidate


def main():
    args = parse_arguments()
    apk = (ROOT / args.apk).resolve()
    apk.relative_to(ROOT)
    expected = hashlib.sha256(apk.read_bytes()).hexdigest()
    directory = create_session()
    records = []
    completed = False
    failure = None
    ui_check = {"verified": False, "viewport_asserted": False, "reason": "Not a settings stage"}
    wants_settings = args.stage in ("settings", "settings-bottom")

    def run(arguments, required=True, timeout=ADB_TIMEOUT):
        command = ["adb", "-s", args.serial] + arguments
        try:
            result = subprocess.run(command, capture_output=True, timeout=timeout)
        except subprocess.TimeoutExpired:
            record = {"command": command, "status": "timed_out", "timeout_seconds": timeout,
                      "exit_code": None, "stdout": "", "stderr": ""}
            records.append(record)
            if required:
                raise
            return record
        record = {"command": command, "exit_code": result.returncode,
                  "stdout": result.stdout.decode("utf-8", errors="replace"),
                  "stderr": result.stderr.decode("utf-8", errors="replace")}
        records.append(record)
        if required and result.returncode:
            raise RuntimeError(record)
        return record

    def require_settings_focus():
        focus = run(["shell", "dumpsys", "window"])
        focus["stdout"] = "\n".join(line for line in focus["stdout"].splitlines() if "mCurrentFocus=" in line)
        focus["output_filter"] = "mCurrentFocus only"
        if not settings_focused(focus["stdout"]):
            raise RuntimeError("Settings is not foreground; skipping settings capture or interaction")

    try:
        if args.stage == "before":
            package = run(["shell", "pm", "path", "io.github.storeclean"])
            paths = package_paths(package["stdout"])
            for index, path in enumerate(paths):
                run(["pull", path, str(directory / f"installed-module-before-{index}.apk")],
                    timeout=INSTALL_TIMEOUT)
        if args.stage == "upgrade":
            candidate = prepare_install(apk, expected, directory, records)
            installed = run(["install", "-r", str(candidate)], timeout=INSTALL_TIMEOUT)
            if "Success" not in installed["stdout"].splitlines():
                raise RuntimeError("Install did not report Success")
            run(["shell", "am", "force-stop", "com.xiaomi.market"])
            start = run(["shell", "am", "start", "-W", "-n", "com.xiaomi.market/.ui.DefaultLauncherIcon"])
            if "Status: ok" not in start["stdout"].splitlines():
                raise RuntimeError("Module installed, but app-store relaunch did not report Status: ok")
            time.sleep(5)
        if wants_settings:
            ui_check["reason"] = "Settings evidence not yet verified"
            run(["shell", "su", "-c", f"am start -W -n {MARKET}/{SETTINGS}"])
            time.sleep(1)
            require_settings_focus()
            if args.stage == "settings-bottom":
                size = run(["shell", "wm", "size"])
                dimensions = re.findall(r"(\d+)x(\d+)", size["stdout"])
                if not dimensions:
                    raise RuntimeError("Screen dimensions unavailable")
                coordinates = swipe_coordinates(*map(int, dimensions[-1]))
                require_settings_focus()
                run(["shell", "su", "-c", "input swipe " + " ".join(map(str, coordinates)) + " 450"])
                time.sleep(1)
                require_settings_focus()
        for package in ("io.github.storeclean", "com.xiaomi.market"):
            result = run(["shell", "dumpsys", "package", package])
            result["stdout"] = "\n".join(line for line in result["stdout"].splitlines()
                                             if "versionName=" in line or "versionCode=" in line)
            result["output_filter"] = "versionName/versionCode only (includes disabled system package if present)"
        module = run(["shell", "pm", "path", "io.github.storeclean"])
        module_paths = package_paths(module["stdout"])
        if len(module_paths) != 1:
            raise RuntimeError("Expected standalone module APK")
        module_hash = run(["shell", "sha256sum", module_paths[0]])
        if args.stage != "before":
            reported = module_hash["stdout"].split()
            if not reported or reported[0] != expected:
                raise RuntimeError("Installed APK differs from release")
        paths = run(["shell", "pm", "path", "com.xiaomi.market"])
        for path in package_paths(paths["stdout"]):
            run(["shell", "su", "-c", "sha256sum " + shlex.quote(path)])
        run(["shell", "pidof", "com.xiaomi.market"], required=False)
        listing = run(["shell", "su", "-c", "ls /data/adb/lspd/log"])
        logs = [name for name in listing["stdout"].split() if re.fullmatch(r"modules_[\w:.-]+\.log", name)]
        for name in logs:
            run(["shell", "su", "-c", "grep StoreClean /data/adb/lspd/log/" + name], required=False)
        run(["logcat", "-d", "-b", "crash", "-v", "threadtime"])
        if wants_settings:
            require_settings_focus()
            remote_xml = f"/data/local/tmp/storeclean-{directory.name}.xml"
            try:
                run(["shell", "uiautomator", "dump", remote_xml])
                xml_record = run(["exec-out", "cat", remote_xml])
                xml = xml_record["stdout"]
                evidence = directory / (args.stage + "-window.xml")
                atomic_write(evidence, xml.encode("utf-8"))
                xml_record["stdout"] = f"Saved to {evidence.name}"
                ui_check["switch_controls"] = check_settings_nodes(xml, args.expect_text)
                ui_check["switch_assertions"] = check_switch_rows(xml, args.expect_switch)
            finally:
                run(["shell", "rm", "-f", remote_xml], required=False)
            require_settings_focus()
        command = ["adb", "-s", args.serial, "exec-out", "screencap", "-p"]
        try:
            result = subprocess.run(command, capture_output=True, timeout=ADB_TIMEOUT)
        except subprocess.TimeoutExpired:
            records.append({"command": command, "status": "timed_out", "timeout_seconds": ADB_TIMEOUT})
            raise
        records.append({"command": command, "exit_code": result.returncode,
                        "stderr": result.stderr.decode("utf-8", errors="replace")})
        if result.returncode != 0:
            raise RuntimeError("Device did not return a PNG screenshot")
        dimensions = inspect_png(result.stdout)
        screen = directory / (args.stage + "-screen.png")
        atomic_write(screen, result.stdout)
        records.append({"command": command, "exit_code": result.returncode, "stdout_artifact": str(screen),
                        "sha256": hashlib.sha256(result.stdout).hexdigest(), "png": dimensions})
        if wants_settings:
            require_settings_focus()
            ui_check["viewport_asserted"] = bool(args.expect_text or args.expect_switch)
            ui_check["verified"] = args.stage == "settings" or ui_check["viewport_asserted"]
            ui_check["reason"] = "Settings foreground and controls observed" if ui_check["verified"] else (
                "Settings verified; supply --expect-text or --expect-switch to verify the bottom viewport")
        completed = True
    except Exception as error:
        failure = str(error)
        if wants_settings:
            ui_check["reason"] = failure
        raise
    finally:
        record = {"stage": args.stage, "time_utc": datetime.now(timezone.utc).isoformat(),
                  "completed": completed, "requested_apk": str(apk), "requested_apk_sha256": expected,
                  "commands": records, "ui": ui_check, "failure": failure,
                  "scope": "No app data clearing; actual switch values and operability are not inferred from the viewport check"}
        write_json(directory / (args.stage + "-commands.json"), record)
    print(f"RECORDED {directory / (args.stage + '-commands.json')}")
    for record in records:
        if "StoreClean]" in record.get("stdout", ""):
            print("\n".join(record["stdout"].splitlines()[-4:]))


if __name__ == "__main__":
    main()
