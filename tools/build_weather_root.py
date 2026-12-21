"""Build and verify the independent Weather root companion without touching a device."""

import argparse
import io
import json
import shutil
import subprocess
import tempfile
import zipfile

from build_module import ANDROID, BUILD_TOOLS, MODULE, ROOT, VERSION, VERSION_CODE, sha256


SOURCE = MODULE / "weather-root"
MAIN = "io.github.storeclean.weather.WeatherPreferences"
SCRIPTS = ("customize.sh", "service.sh", "weather-lock.sh", "weather-guard.sh")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--evidence-apk", type=lambda value: (ROOT / value).resolve(strict=True))
    args = parser.parse_args()
    parent = MODULE / "build" / VERSION
    parent.mkdir(parents=True, exist_ok=True)
    work = type(SOURCE)(tempfile.mkdtemp(prefix="weather-", dir=parent))
    steps = []

    def check(*command):
        command = list(map(str, command))
        result = subprocess.run(command, capture_output=True, text=True, encoding="utf-8",
                                errors="replace", timeout=120)
        steps.append(dict(command=command, code=result.returncode, stdout=result.stdout,
                          stderr=result.stderr))
        print(result.stdout, end="")
        if result.returncode:
            raise RuntimeError(f"{command}: exit {result.returncode}: {result.stderr}")

    try:
        metadata = (SOURCE / "module.prop").read_text(encoding="utf-8")
        config = dict(line.split("=", 1) for line in metadata.splitlines() if line)
        if config.get("version") != VERSION or config.get("versionCode") != str(VERSION_CODE):
            raise ValueError("Weather and LSPosed module versions differ")
        classes = work / "classes"
        classes.mkdir()
        check("javac", "--release", "8", "-d", classes, SOURCE / "src/WeatherPreferences.java")
        check("java", "-cp", classes, MAIN, "self-test")
        if args.evidence_apk:
            check("java", "-cp", classes, MAIN, "verify-apk", args.evidence_apk)
        bytecode = work / "classes.jar"
        with zipfile.ZipFile(bytecode, "w") as archive:
            for entry in sorted(classes.rglob("*.class")):
                archive.write(entry, entry.relative_to(classes).as_posix())
        dex = work / "weather-tool.jar"
        check("java", "-cp", BUILD_TOOLS / "lib/d8.jar", "com.android.tools.r8.D8",
              "--min-api", "26", "--lib", ANDROID, "--output", dex, bytecode)
        sh = shutil.which("sh")
        if not sh:
            raise RuntimeError("Shell syntax verification requires sh")
        entries = {"module.prop": metadata.encode(), "weather-tool.jar": dex.read_bytes()}
        for name in SCRIPTS:
            sample = work / name
            entries[name] = (SOURCE / name).read_text(encoding="utf-8").encode()
            sample.write_bytes(entries[name])
            check(sh, "-n", sample)
        fixtures = work / "guard-fixture"
        for state in ("active", "disabled", "removed", "interrupted"):
            (fixtures / state).mkdir(parents=True)
        (fixtures / "disabled/disable").touch()
        (fixtures / "removed/remove").touch()
        guard_test = work / "guard-test.sh"
        guard_test.write_bytes((SOURCE / "tests/guard-test.sh").read_text(encoding="utf-8").encode())
        check(sh, guard_test, work / "weather-guard.sh", fixtures)
        candidate = work / f"storeclean-weather-{VERSION}.zip"
        with zipfile.ZipFile(candidate, "x", compression=zipfile.ZIP_DEFLATED) as archive:
            for name, data in entries.items():
                member = zipfile.ZipInfo(name)
                member.create_system = 3
                member.external_attr = (0o100755 if name in SCRIPTS else 0o100644) << 16
                archive.writestr(member, data, compress_type=zipfile.ZIP_DEFLATED)
        with zipfile.ZipFile(candidate) as archive:
            if archive.testzip() or set(archive.namelist()) != entries.keys():
                raise ValueError("Weather archive is incomplete")
            if any(archive.read(name) != data for name, data in entries.items()):
                raise ValueError("Weather archive contents changed")
            with zipfile.ZipFile(io.BytesIO(archive.read("weather-tool.jar"))) as jar:
                if jar.testzip() or jar.namelist() != ["classes.dex"] or not jar.read("classes.dex").startswith(b"dex\n"):
                    raise ValueError("Weather archive does not contain the expected Dalvik entry")
        print(f"Verified Weather candidate: {candidate} (SHA-256 {sha256(candidate)})")
    finally:
        receipt = dict(steps=steps, device_deployed=False)
        if args.evidence_apk:
            receipt["evidence_apk"] = {"path": str(args.evidence_apk), "sha256": sha256(args.evidence_apk)}
        if "candidate" in locals() and candidate.is_file():
            receipt["artifact"] = {"path": str(candidate), "sha256": sha256(candidate)}
        (work / "weather-verification.json").write_text(json.dumps(receipt, indent=2), encoding="utf-8")


if __name__ == "__main__":
    main()
