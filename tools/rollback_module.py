"""Preview or explicitly uninstall StoreClean and restart the target process."""

import argparse
import subprocess
import tempfile
from pathlib import Path
from file_transactions import write_json


ROOT = Path(__file__).resolve().parents[1]
ADB = "F:/Android/Sdk/platform-tools/adb.exe"


def commands(serial):
    return [
        [ADB, "-s", serial, "uninstall", "io.github.storeclean"],
        [ADB, "-s", serial, "shell", "am", "force-stop", "com.xiaomi.market"],
    ]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial")
    parser.add_argument("--apply", action="store_true", help="Explicitly confirm the displayed uninstall operation")
    args = parser.parse_args()
    if args.apply and not args.serial:
        parser.error("--apply requires an explicit --serial")
    plan = commands(args.serial or "SERIAL")
    print("Target: io.github.storeclean (module only); stop com.xiaomi.market, then reopen it manually")
    for command in plan:
        print(subprocess.list2cmdline(command))
    if not args.apply:
        print("DRY RUN: no device command executed")
        return
    parent = ROOT / "analysis/device_checks"
    parent.mkdir(parents=True, exist_ok=True)
    log = Path(tempfile.mkdtemp(prefix="rollback-", dir=parent)) / "rollback-device-verification.json"
    record = {"completed": False, "module_uninstalled": False, "store_stopped": False, "commands": []}
    write_json(log, record)
    print(f"Recording: {log}")
    try:
        for index, command in enumerate(plan):
            step = {"command": command, "status": "started"}
            record["commands"].append(step)
            write_json(log, record)
            timeout = 90 if index == 0 else 30
            try:
                result = subprocess.run(command, capture_output=True, text=True, encoding="utf-8",
                                        errors="replace", timeout=timeout)
            except subprocess.TimeoutExpired:
                step.update(status="timed_out", timeout_seconds=timeout, outcome_uncertain=True)
                raise
            succeeded = result.returncode == 0 and (index != 0 or result.stdout.strip() == "Success")
            step.update(status="succeeded" if succeeded else "failed", exit_code=result.returncode,
                        stdout=result.stdout, stderr=result.stderr)
            if succeeded:
                record["module_uninstalled" if index == 0 else "store_stopped"] = True
            write_json(log, record)
            print(result.stdout.strip())
            if not succeeded:
                raise RuntimeError(step)
        record["completed"] = True
    except BaseException as error:
        record["error"] = str(error)
        raise
    finally:
        write_json(log, record)


if __name__ == "__main__":
    main()
