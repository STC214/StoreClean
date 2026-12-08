"""Offline regression checks for artifact integrity and non-destructive tool behavior."""

import hashlib
import io
import json
import struct
import tempfile
import unittest
import shutil
import subprocess
import zlib
from pathlib import Path
from contextlib import redirect_stderr
from unittest.mock import patch

import build_module
import inspect_apks
import check_device
import analyze_update
import collect_evidence
import review_project
import rollback_module
import trace_references
import verify_analysis
from file_transactions import TransactionBusy, TransactionRecoveryRequired, atomic_write, replace_set, transaction_lock
from png_capture import SIGNATURE, inspect_png


class BuildTests(unittest.TestCase):
    def test_build_timeout_records_partial_output_without_marking_step_passed(self):
        command = ["fixture-sdk", "package"]

        def hang(command, **options):
            self.assertGreater(options.get("timeout", 0), 0, "Build steps need a deadline")
            raise subprocess.TimeoutExpired(command, options["timeout"], output=b"partial build output", stderr=b"busy")

        with patch.object(build_module, "RECORDS", []) as records, patch.object(
                build_module.subprocess, "run", side_effect=hang), self.assertRaisesRegex(RuntimeError, "timed_out"):
            build_module.run(command)
        self.assertEqual(records[0]["command"], command)
        self.assertEqual(records[0]["status"], "timed_out")
        self.assertIsNone(records[0]["exit_code"])
        self.assertEqual(records[0]["stdout"], "partial build output")
        self.assertEqual(records[0]["stderr"], "busy")

    def test_reviewer_rejects_a_source_archive_replaced_with_newer_sources(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            fixture = root / "Case.java"
            fixture.write_bytes(b"class Case {}")
            archive = root / "source.zip"

            def pack_source():
                with build_module.zipfile.ZipFile(archive, "w") as zipped:
                    zipped.write(fixture, fixture.name)

            with patch.object(build_module, "ROOT", root), patch.object(build_module, "source_paths", return_value=[fixture]):
                record = {"source_inputs": build_module.source_snapshot()}
                pack_source()
                review_project.assert_source_archive(archive, record)
                original = fixture.read_bytes()
                fixture.write_bytes(b"class Case { boolean changed; }")
                pack_source()
                with self.assertRaisesRegex(ValueError, "Source inputs changed"):
                    review_project.assert_source_archive(archive, record)
                fixture.write_bytes(original)
                with self.assertRaisesRegex(ValueError, "archive does not match"):
                    review_project.assert_source_archive(archive, record)

    def test_build_rejects_fixture_changed_after_jvm_execution(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            module = root / "module"
            (root / "analysis").mkdir()
            (root / "analysis/inventory.json").write_text("[]", encoding="utf-8")
            (module / "fixtures").mkdir(parents=True)
            manifest = module / "AndroidManifest.xml"
            manifest.write_text("<manifest/>", encoding="utf-8")
            fixture = module / "fixtures/Case.java"
            fixture.write_text("class Case {}", encoding="utf-8")
            commands = []

            def run(command):
                commands.append(command)
                if command[-1] == "io.github.storeclean.HookCallbackTest":
                    fixture.write_text("class Case { boolean changed; }", encoding="utf-8")
                if command[0] == "jar":
                    raise AssertionError("Packaging started after test fixture changed")

            with patch.object(build_module, "ROOT", root), patch.object(build_module, "MODULE", module), \
                    patch.object(build_module, "preflight"), patch.object(build_module, "run", side_effect=run), \
                    patch.object(build_module, "jvm_outputs", return_value={"tests": {}, "classes": {}}), \
                    patch.object(build_module, "source_paths", return_value=[manifest, fixture]), \
                    patch("sys.argv", ["build_module.py", "--stage-only"]), \
                    self.assertRaisesRegex(ValueError, "Source inputs changed"):
                build_module.main()
            self.assertEqual(commands[-1][-1], "io.github.storeclean.HookCallbackTest")
            self.assertFalse(list(root.rglob("*-verification.json")))

    def test_atomic_write_flush_failure_preserves_destination_and_cleans_temporary_file(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            destination = root / "commands.json"
            destination.write_bytes(b"previous evidence")
            create = tempfile.NamedTemporaryFile

            class FailingFlush:
                def __init__(self, **options):
                    self.file = create(**options)
                    self.name = self.file.name

                def __enter__(self):
                    return self.file

                def __exit__(self, *_):
                    self.file.close()
                    raise OSError("injected close-time flush failure")

            with patch("file_transactions.tempfile.NamedTemporaryFile", side_effect=FailingFlush), \
                    self.assertRaisesRegex(OSError, "injected close-time flush failure"):
                atomic_write(destination, b"incomplete evidence")
            self.assertEqual(destination.read_bytes(), b"previous evidence")
            self.assertEqual(list(root.iterdir()), [destination])

    def test_lock_removal_failure_keeps_success_or_original_error(self):
        for fail_operation in (False, True):
            with self.subTest(fail_operation=fail_operation), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                marker = root / ".storeclean-delivery.lock"
                source, destination = root / "new", root / "old"
                source.write_bytes(b"new")
                destination.write_bytes(b"old")
                unlink = Path.unlink
                def deny_marker(path, *args, **kwargs):
                    if path == marker:
                        raise PermissionError("fixture cannot unlink marker")
                    return unlink(path, *args, **kwargs)
                with patch.object(Path, "unlink", deny_marker), redirect_stderr(io.StringIO()) as stderr:
                    if fail_operation:
                        with self.assertRaisesRegex(RuntimeError, "original failure"), transaction_lock(marker):
                            raise RuntimeError("original failure")
                    else:
                        replace_set(root, [(source, destination)])
                status = "failed" if fail_operation else "completed"
                self.assertIn(f"status={status}", marker.read_text())
                self.assertIn(f"Transaction {status}", stderr.getvalue())
                self.assertEqual(destination.read_bytes(), b"old" if fail_operation else b"new")
                with self.assertRaises(TransactionBusy), transaction_lock(marker):
                    self.fail("lock must still prevent a later writer")

    def test_backup_cleanup_failure_does_not_report_commit_failure(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            source, destination = root / "new", root / "old"
            source.write_bytes(b"new")
            destination.write_bytes(b"old")
            with patch("file_transactions.shutil.rmtree", side_effect=PermissionError("cleanup locked")):
                replace_set(root, [(source, destination)])
            self.assertEqual(destination.read_bytes(), b"new")
            self.assertFalse((root / ".storeclean-delivery.lock").exists())
    def test_competing_publish_and_refresh_share_exclusive_lock(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            release = root / "release"
            with transaction_lock(build_module.release_lock(release)), patch.object(build_module, "ROOT", root):
                with self.assertRaises(TransactionBusy):
                    build_module.promote_release(root / "unread-staging", release)
                with self.assertRaises(TransactionBusy):
                    build_module.refresh_sources()
            self.assertFalse(build_module.release_lock(release).exists())

    def test_restore_failure_keeps_recovery_marker(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            workspace, release = root / "stage", root / "release"
            workspace.mkdir()
            release.mkdir()
            plan = [(workspace / name, release / name) for name in ("first", "second")]
            for source, destination in plan:
                source.write_bytes(b"new")
                destination.write_bytes(b"old")
            real = Path.replace
            def fail(source, destination):
                if source == workspace / "second" or (source.parent.name.startswith("delivery-backup-")
                                                      and source.name.isdecimal()):
                    raise PermissionError("injected commit or recovery failure")
                return real(source, destination)
            with patch.object(Path, "replace", fail), self.assertRaises(TransactionRecoveryRequired):
                replace_set(workspace, plan)
            self.assertTrue((release / ".storeclean-delivery.lock").is_file())
            self.assertEqual(next(workspace.glob("delivery-backup-*/0")).read_bytes(), b"old")
            with self.assertRaises(TransactionBusy):
                replace_set(workspace, plan[1:])

    def test_commit_failure_restores_all_replaced_files(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            staged, release = root / "staging", root / "release"
            staged.mkdir()
            release.mkdir()
            replacements = []
            for name in ("patch", "new-only", "apk", "verification"):
                source = staged / name
                destination = release / name
                source.write_bytes(b"new")
                if name != "new-only":
                    destination.write_bytes(b"old")
                replacements.append((source, destination))
            real_replace = Path.replace
            def fail_at_final(source, destination):
                if source == staged / "verification":
                    raise PermissionError("injected final replacement failure")
                return real_replace(source, destination)
            with patch.object(Path, "replace", fail_at_final), self.assertRaises(PermissionError):
                replace_set(staged, replacements)
            self.assertEqual({item.name: item.read_bytes() for item in release.iterdir()},
                             {"patch": b"old", "apk": b"old", "verification": b"old"})

    def test_refresh_failure_before_commit_does_not_overwrite_archive(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            release = root / "release"
            artifacts = root / "analysis/release_artifacts"
            work = root / "build"
            for path in (release, artifacts, work):
                path.mkdir(parents=True)
            stem = "storeclean-" + build_module.VERSION
            apk = release / (stem + ".apk")
            with build_module.zipfile.ZipFile(apk, "w") as archive:
                archive.writestr("sample", "valid zip")
            patch_path = artifacts / (stem + ".patch")
            source_zip = artifacts / (stem + "-source.zip")
            verification = artifacts / (stem + "-verification.json")
            patch_path.write_bytes(b"old patch")
            source_zip.write_bytes(b"old sources")
            record = {"version": build_module.VERSION, "version_code": build_module.VERSION_CODE,
                      "compilation_inputs": build_module.compilation_inputs(), "apk": str(apk),
                      "apk_sha256": build_module.sha256(apk)}
            for key, path in (("patch", patch_path), ("source_zip", source_zip)):
                record[key], record[key + "_sha256"] = str(path), build_module.sha256(path)
            verification.write_text(json.dumps(record), encoding="utf-8")
            before = {file.name: file.read_bytes() for file in artifacts.iterdir()}
            def stage_patch(path):
                path.write_bytes(b"staged patch")
                return []
            with patch.object(build_module, "ROOT", root), patch.object(build_module, "ARTIFACTS", artifacts), \
                 patch.object(build_module, "create_work_directory", return_value=work), \
                 patch.object(build_module, "write_patch", side_effect=stage_patch), \
                 patch.object(build_module, "run", side_effect=RuntimeError("git apply rejected")), \
                 self.assertRaises(RuntimeError):
                build_module.refresh_sources()
            self.assertEqual({file.name: file.read_bytes() for file in artifacts.iterdir()}, before)

    def test_failed_staging_preserves_existing_release(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            staging, release = root / "staging", root / "release"
            staging.mkdir()
            release.mkdir()
            stem = "storeclean-" + build_module.VERSION
            old = release / (stem + ".apk")
            old.write_bytes(b"previous verified APK")
            record = {}
            for key, suffix in (("apk", ".apk"), ("patch", ".patch"), ("source_zip", "-source.zip")):
                (staging / (stem + suffix)).write_bytes(b"new artifact")
                record[key + "_sha256"] = hashlib.sha256(b"new artifact").hexdigest()
            record["source_zip_sha256"] = "wrong"
            (staging / (stem + "-verification.json")).write_text(json.dumps(record), encoding="utf-8")
            with self.assertRaises(ValueError):
                build_module.promote_release(staging, release)
            self.assertEqual(old.read_bytes(), b"previous verified APK")
            old.unlink()  # Remove the intentionally incomplete fixture before a first promotion.
            record["source_zip_sha256"] = hashlib.sha256(b"new artifact").hexdigest()
            (staging / (stem + ".apk.idsig")).write_bytes(b"signature fixture")
            record["idsig_sha256"] = hashlib.sha256(b"signature fixture").hexdigest()
            (staging / (stem + "-verification.json")).write_text(json.dumps(record), encoding="utf-8")
            build_module.promote_release(staging, release)
            self.assertEqual(old.read_bytes(), b"new artifact")
            self.assertEqual([path.name for path in release.iterdir()], [stem + ".apk"])
            artifacts = root / "analysis/release_artifacts"
            self.assertTrue((artifacts / (stem + "-verification.json")).exists())
            self.assertTrue((artifacts / (stem + "-source.zip")).exists())
            self.assertTrue((artifacts / (stem + ".patch")).exists())
            self.assertEqual((artifacts / (stem + ".apk.idsig")).read_bytes(), b"signature fixture")

    def test_release_version_does_not_replace_previous_apk(self):
        for history in ("current", "archived", "incomplete", "tampered"):
            with self.subTest(history=history), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                staging, release = root / "staging", root / "release"
                staging.mkdir()
                stem = "storeclean-" + build_module.VERSION
                record = {}
                for key, suffix in (("apk", ".apk"), ("patch", ".patch"), ("source_zip", "-source.zip")):
                    path = staging / (stem + suffix)
                    path.write_bytes(b"original " + key.encode())
                    record[key + "_sha256"] = build_module.sha256(path)
                verification = staging / (stem + "-verification.json")
                verification.write_text(json.dumps(record), encoding="utf-8")
                build_module.promote_release(staging, release)
                artifacts = root / "analysis/release_artifacts"
                old = release / (stem + ".apk")
                if history == "archived":
                    old.rename(artifacts / old.name)
                elif history == "incomplete":
                    (artifacts / verification.name).unlink()
                elif history == "tampered":
                    old.write_bytes(b"tampered original")
                staged = staging / old.name
                staged.write_bytes(b"different APK under the same version")
                for key, suffix in (("patch", ".patch"), ("source_zip", "-source.zip")):
                    (staging / (stem + suffix)).write_bytes(b"original " + key.encode())
                record["apk_sha256"] = build_module.sha256(staged)
                verification.write_text(json.dumps(record), encoding="utf-8")
                before = {p: p.read_bytes() for directory in (release, artifacts) for p in directory.iterdir()}
                with self.assertRaisesRegex(ValueError, "New version required|incomplete or inconsistent"):
                    build_module.promote_release(staging, release)
                self.assertEqual(before, {p: p.read_bytes() for d in (release, artifacts) for p in d.iterdir()})

    def test_review_rejects_changed_jvm_output_before_execution(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            work = root / "module/build/run"
            record = {"work_directory": str(work), "artifact_directory": str(work), "jvm_outputs": {}}
            for name in ("tests", "classes"):
                directory = work / name
                directory.mkdir(parents=True)
                output = directory / (name + ".class")
                output.write_bytes(name.encode())
                record["jvm_outputs"][name] = {output.name: build_module.sha256(output)}
            for key, file in (("apk", "module.apk"), ("patch", "module.patch"),
                              ("source_zip", "source.zip"), ("idsig", "module.apk.idsig")):
                path = work / file
                path.write_bytes(file.encode())
                record[key], record[key + "_sha256"] = str(path), build_module.sha256(path)
            with patch.object(review_project, "ROOT", root), patch.object(
                    review_project, "workspace_path", side_effect=lambda value, within=None: Path(value)):
                self.assertEqual(review_project.candidate_inputs(record)[1], work)
                (work / "tests/tests.class").write_bytes(b"changed fixture")
                with self.assertRaisesRegex(ValueError, "JVM outputs"):
                    review_project.candidate_inputs(record)

    def test_refresh_rejects_changed_resources_and_missing_snapshot(self):
        with tempfile.TemporaryDirectory() as temporary:
            module = Path(temporary)
            (module / "AndroidManifest.xml").write_text("<manifest/>", encoding="utf-8")
            (module / "res").mkdir()
            image = module / "res/icon.png"
            image.write_bytes(b"image fixture")
            with patch.object(build_module, "MODULE", module):
                record = {"compilation_inputs": build_module.compilation_inputs()}
                build_module.require_matching_inputs(record)
                with self.assertRaises(ValueError):
                    build_module.require_matching_inputs({})
                image.write_bytes(b"changed fixture")
                with self.assertRaises(ValueError):
                    build_module.require_matching_inputs(record)

    def test_each_build_gets_empty_unique_workspace(self):
        with tempfile.TemporaryDirectory() as temporary:
            with patch.object(build_module, "MODULE", Path(temporary)):
                first = build_module.create_work_directory()
                (first / "stale.class").write_bytes(b"old")
                second = build_module.create_work_directory()
                self.assertNotEqual(first, second)
                self.assertEqual(list(second.iterdir()), [])


class InventoryTests(unittest.TestCase):
    def test_trace_bounds_the_child_and_preserves_stderr_on_timeout(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            directory = root / "analysis/sample"
            directory.mkdir(parents=True)
            apk = directory / "input.apk"
            payload = b"dex fixture"
            with build_module.zipfile.ZipFile(apk, "w") as archive:
                archive.writestr("classes.dex", payload)
            entry = {"analysis_directory": "analysis/sample", "copy": "analysis/sample/input.apk",
                     "sha256": build_module.sha256(apk), "dex": [{"name": "classes.dex",
                     "sha256": hashlib.sha256(payload).hexdigest()}]}
            (root / "analysis/inventory.json").write_text(json.dumps([entry]), encoding="utf-8")
            names = ("caller_references.json", "trace_commands.json", "classes.dex.stderr.txt")
            for name in names:
                (directory / name).write_bytes(b"old evidence")
            args = check_device.argparse.Namespace(directory="sample")

            def run(command, *, stdout, stderr, timeout):
                self.assertGreater(timeout, 0)
                self.assertEqual(Path(command[-1]).read_bytes(), payload)
                stderr.write(b"incomplete stderr")
                raise subprocess.TimeoutExpired(command, timeout)

            with patch.object(trace_references, "ROOT", root), patch.object(
                    trace_references.subprocess, "run", side_effect=run), self.assertRaises(subprocess.TimeoutExpired):
                trace_references.trace_locked(args)
            self.assertEqual([(directory / name).read_bytes() for name in names], [b"old evidence"] * 3)
            self.assertFalse(list(directory.glob(".trace-*")))

            def success(command, *, stdout, stderr, timeout):
                stdout.write(b"Class descriptor : 'Ltest;'\nname : 'test'\nconst-string pref_key_orchard\n")
                stderr.write(b"success evidence")
                return subprocess.CompletedProcess(command, 0)

            with patch.object(trace_references, "ROOT", root), patch.object(
                    trace_references.subprocess, "run", side_effect=success):
                trace_references.trace_locked(args)
            (caller,) = json.loads((directory / names[0]).read_text(encoding="utf-8"))
            self.assertEqual(caller["method"], "name : 'test'")
            self.assertEqual((directory / names[2]).read_bytes(), b"success evidence")

    def test_trace_failure_preserves_both_previous_reports(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            directory = root / "analysis/sample"
            directory.mkdir(parents=True)
            apk = directory / "input.apk"
            with build_module.zipfile.ZipFile(apk, "w") as archive:
                archive.writestr("placeholder", b"fixture")
            entry = {"analysis_directory": "analysis/sample", "copy": "analysis/sample/input.apk",
                     "sha256": build_module.sha256(apk), "dex": []}
            (root / "analysis/inventory.json").write_text(json.dumps([entry]), encoding="utf-8")
            previous = {directory / "caller_references.json": b"[1]", directory / "trace_commands.json": b"[2]"}
            for path, content in previous.items():
                path.write_bytes(content)
            write = trace_references.write_json

            def fail(path, record):
                if path.name == "trace_commands.json":
                    raise OSError("injected receipt failure")
                write(path, record)

            with patch.object(trace_references, "ROOT", root), patch.object(
                    trace_references, "write_json", side_effect=fail), self.assertRaisesRegex(OSError, "receipt failure"):
                trace_references.trace_locked(check_device.argparse.Namespace(directory="sample"))
            self.assertEqual({path: path.read_bytes() for path in previous}, previous)

    def test_inventory_uses_the_verified_copy_when_original_is_replaced_mid_capture(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            originals = root / "store_apk"
            originals.mkdir()
            apk = originals / "fixture.apk"
            alternate = root / "alternate.apk"
            for path, data in ((apk, b"original dex"), (alternate, b"different dex")):
                with build_module.zipfile.ZipFile(path, "w") as archive:
                    archive.writestr("classes.dex", data)
            original = apk.read_bytes()

            def capture(_command, output, *_):
                output.write_text("fixture", encoding="utf-8")
                if output.name == "manifest.txt":
                    apk.write_bytes(alternate.read_bytes())

            def read_dex(_data):
                apk.write_bytes(original)
                return []

            with patch.object(inspect_apks, "ROOT", root), patch.object(
                    inspect_apks, "capture_cached", side_effect=capture), patch.object(
                    inspect_apks, "dex_strings", side_effect=read_dex):
                inspect_apks.main()
            (entry,) = json.loads((root / "analysis/inventory.json").read_text(encoding="utf-8"))
            self.assertEqual(entry["sha256"], hashlib.sha256(original).hexdigest())
            self.assertEqual(entry["dex"][0]["sha256"], hashlib.sha256(b"original dex").hexdigest())

    def test_failed_optional_class_is_never_compared_using_stale_file(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            analysis = root / "analysis"
            baseline = analysis / "old"
            sample = analysis / "candidate"
            baseline.mkdir(parents=True)
            sample.mkdir()
            apk = root / "fixture.apk"
            with build_module.zipfile.ZipFile(apk, "w") as archive:
                archive.writestr("fixture", "mock APK")
            (sample / "input.apk").write_bytes(apk.read_bytes())
            (baseline / "X.smali").write_text(".method public before()V")
            (sample / "X.smali").write_text(".method public stale()V")
            (analysis / "inventory.json").write_text(json.dumps(
                [{"analysis_directory": "analysis/old", "sha256": "legacy"}]))
            def collect(command, destination, *_):
                if destination.name == "X.smali":
                    raise RuntimeError("optional capture failed")
                destination.write_text("unused fixture")
            with patch.object(analyze_update, "ROOT", root), patch.object(analyze_update, "CLASSES", ["pkg.X"]), \
                 patch.object(analyze_update, "capture_cached", side_effect=collect), \
                 patch.object(analyze_update, "schema", return_value=[]), \
                 patch.object(analyze_update, "identity", return_value=("4.999.1", 40009999)):
                analyze_update.analyze_locked(check_device.argparse.Namespace(apk=apk, directory=sample))
            report = json.loads((analysis / "update_comparison.json").read_text())
            self.assertEqual(report["classes"], [])
            self.assertTrue(report["failed_optional"])
            self.assertIn("stale()", (sample / "X.smali").read_text())

    def test_analysis_signature_failure_preserves_previous_report_set(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            analysis = root / "analysis"
            analysis.mkdir()
            names = ("comparison.json", "verification.json", "verification_commands.json")
            for name in names:
                (analysis / name).write_text(f"old {name}")
            (analysis / "inventory.json").write_text(json.dumps(
                [{"analysis_directory": "analysis/sample", "copy": "fixture.apk"}]))
            with patch.object(verify_analysis, "ROOT", root), \
                 patch.object(verify_analysis, "build_reports", return_value=({}, {})), \
                 patch.object(verify_analysis, "identity", return_value=("4.999.1", 40009999)), \
                 patch.object(verify_analysis, "attest_evidence", return_value={}), \
                 patch.object(verify_analysis, "run", side_effect=RuntimeError("signature failed")), \
                 self.assertRaisesRegex(RuntimeError, "signature failed"):
                verify_analysis.main()
            self.assertEqual([(analysis / name).read_text() for name in names], [f"old {name}" for name in names])

    def test_legacy_evidence_requires_successful_capture_from_correct_apk(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            directory = root / "analysis/legacy"
            directory.mkdir(parents=True)
            artifact = directory / "SettingsUtils.smali"
            artifact.write_bytes(b"genuine method and body")
            entry = {"analysis_directory": "analysis/legacy", "copy": "analysis/legacy/input.apk", "sha256": "vendor-sha"}
            receipt = directory / "evidence_commands.json"
            relative = "analysis/legacy/SettingsUtils.smali"
            record = {"stdout_path": relative, "command": collect_evidence.capture_command(
                          artifact.name, directory, root / entry["copy"]),
                      "exit_code": 0, "sample_sha256": "vendor-sha", "stdout_sha256": build_module.sha256(artifact)}
            receipt.write_text(json.dumps([record]), encoding="utf-8")
            names = [artifact.name]
            self.assertEqual(collect_evidence.attest_evidence(root, entry, names), {relative: record["stdout_sha256"]})
            for updates in ({"stdout_sha256": None}, {"exit_code": 1}, {"sample_sha256": "other"},
                            {"command": ["dex", "wrong.apk"]}):
                receipt.write_text(json.dumps([{**record, **updates}]))
                with self.assertRaisesRegex(ValueError, "changed successful evidence"):
                    collect_evidence.attest_evidence(root, entry, names)
            receipt.write_text(json.dumps([record]))
            artifact.write_bytes(b".method public static name()Z")
            with self.assertRaisesRegex(ValueError, "changed successful evidence"):
                collect_evidence.attest_evidence(root, entry, names)

    def test_published_reports_reject_tampering_and_mixed_generation(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            analysis = root / "analysis"
            analysis.mkdir()
            inventory = b"[]"
            (analysis / "inventory.json").write_bytes(inventory)
            generation = {"generation": "g1", "inventory_sha256": hashlib.sha256(inventory).hexdigest()}
            with patch.object(verify_analysis, "ROOT", root):
                verify_analysis.publish_reports({"versions": []}, {"checks": []}, {}, generation)
            self.assertEqual(build_module.verified_inventory(root)[0]["generation"], "g1")
            (analysis / "verification.json").write_text(json.dumps({**generation, "tampered": True}))
            with self.assertRaisesRegex(ValueError, "changed after verification"):
                build_module.verified_inventory(root)
            (analysis / "verification.json").write_text(json.dumps({**generation, "generation": "g2"}))
            with self.assertRaisesRegex(ValueError, "stale or mixed"):
                build_module.verified_inventory(root)

    def test_evidence_cache_requires_success_sample_and_matching_bytes(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            destination = root / "signature.txt"
            log = root / "evidence_commands.json"
            records = []
            command = ["fixture"]
            fail = subprocess.CompletedProcess(command, 1, b"partial", b"error")
            ok = subprocess.CompletedProcess(command, 0, b"verified", b"")
            with patch.object(inspect_apks, "ROOT", root), patch.object(
                    inspect_apks.subprocess, "run", side_effect=(fail, ok, ok, ok)) as probe:
                with self.assertRaises(RuntimeError):
                    inspect_apks.capture_cached(command, destination, log, records, "sample-1")
                self.assertFalse(destination.exists())
                self.assertFalse(log.exists())
                first = inspect_apks.capture_cached(command, destination, log, records, "sample-1")
                self.assertEqual(inspect_apks.capture_cached(command, destination, log, records, "sample-1"), first)
                self.assertEqual(probe.call_count, 2)
                destination.write_bytes(b"modified")
                inspect_apks.capture_cached(command, destination, log, records, "sample-1")
                inspect_apks.capture_cached(command, destination, log, records, "sample-2")
                self.assertEqual(probe.call_count, 4)
                self.assertEqual(len(records), 1)
                self.assertEqual(records[0]["sample_sha256"], "sample-2")

    def test_preference_owner_is_discovered_not_assumed_unobfuscated(self):
        source = "invoke-virtual {p0, v0}, Landroidx/preference/g;->findPreference(Ljava/lang/CharSequence;)Landroidx/preference/Preference;"
        self.assertEqual(review_project.preference_lookup_owner(source), "androidx.preference.g")
        with self.assertRaises(ValueError):
            review_project.preference_lookup_owner("no such call")

    def test_analysis_output_cannot_overwrite_unbound_or_out_of_scope_directory(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            directory = root / "analysis/apk_1"
            directory.mkdir(parents=True)
            (directory / "smali.fixture").write_bytes(b"existing unrelated evidence")
            with patch.object(analyze_update, "ROOT", root):
                for invalid in (root / ".git", root / "analysis", directory):
                    with self.assertRaises(ValueError):
                        analyze_update.validate_evidence_destination(invalid)
                (directory / "input.apk").write_bytes(b"bound fixture")
                analyze_update.validate_evidence_destination(directory)

    def test_rerun_preserves_appended_sample_and_existing_evidence(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "store_apk").mkdir()
            (root / "analysis/apk_1").mkdir(parents=True)
            (root / "store_apk/old.apk").write_bytes(b"original")
            (root / "analysis/apk_1/input.apk").write_bytes(b"original")
            digest = hashlib.sha256(b"original").hexdigest()
            entries = [{"file": "store_apk/old.apk", "copy": "analysis/apk_1/input.apk",
                        "analysis_directory": "analysis/apk_1", "sha256": digest},
                       {"file": "store_apk/device_new/base.apk", "analysis_directory": "analysis/apk_4",
                        "sha256": "retained nested sample"}]
            inventory = root / "analysis/inventory.json"
            inventory.write_text(json.dumps(entries), encoding="utf-8")
            with patch.object(inspect_apks, "ROOT", root), patch.object(inspect_apks, "capture") as capture:
                inspect_apks.main()
                capture.assert_not_called()
            self.assertEqual(json.loads(inventory.read_text(encoding="utf-8")), entries)


class DeviceTests(unittest.TestCase):
    def test_settings_viewport_does_not_certify_invisible_switches_or_labels(self):
        row = ('<node package="com.xiaomi.market"><node package="com.xiaomi.market" text="Orchard"'
               ' resource-id="android:id/title" bounds="[10,20][80,40]"/><node package="com.xiaomi.market"'
               ' class="android.widget.Switch" checkable="true" checked="false" enabled="false"'
               ' bounds="[90,20][110,40]"/></node>')
        expectation = [check_device.switch_expectation("Orchard=off,disabled")]
        make_xml = lambda xml: f"<hierarchy>{xml}</hierarchy>"
        self.assertEqual(check_device.check_settings_nodes(make_xml(row), ["Orchard"]), 1)
        self.assertEqual(len(check_device.check_switch_rows(make_xml(row), expectation)), 1)
        for omitted in (row.replace("[90,20][110,40]", "[0,0][0,0]"),
                        row.replace('class="android.widget.Switch"', 'class="android.widget.Switch" visible-to-user="false"'),
                        row.replace("[10,20][80,40]", "[10,20][80,20]")):
            with self.subTest(omitted=omitted):
                with self.assertRaises(ValueError):
                    check_device.check_settings_nodes(make_xml(omitted), ["Orchard"])
                with self.assertRaisesRegex(ValueError, "Missing or ambiguous"):
                    check_device.check_switch_rows(make_xml(omitted), expectation)

    def test_upgrade_checkpoints_survive_interruption_at_device_boundaries(self):
        for timed_out in ("install", "force_stop", "relaunch", None):
            with self.subTest(timed_out=timed_out), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                (root / "candidate.apk").write_bytes(b"fixture")
                digest = hashlib.sha256(b"fixture").hexdigest()
                args = check_device.argparse.Namespace(apk="candidate.apk", stage="upgrade", serial="fixture")
                steps = {"install": "install", "force-stop": "force_stop", "start": "relaunch"}

                def adb(command, **options):
                    parts = command[3:]
                    step = next((steps[token] for token in parts if token in steps), None)
                    if step is None:
                        output = b""
                        if parts[:3] == ["shell", "pm", "path"]:
                            output = b"package:/data/app/base.apk\n"
                        elif parts[:2] == ["shell", "sha256sum"]:
                            output = f"{digest}  /data/app/base.apk\n".encode()
                        return subprocess.CompletedProcess(command, 0, output, b"")
                    files = list(root.glob("analysis/device_checks/*/upgrade-commands.json"))
                    self.assertEqual(len(files), 1, "A device mutation must not start without its record")
                    record = json.loads(files[0].read_text(encoding="utf-8"))
                    self.assertEqual(record["upgrade"][step], "in_progress")
                    self.assertFalse(record["completed"])
                    if step == timed_out:
                        raise subprocess.TimeoutExpired(command, options["timeout"])
                    output = b"Status: ok\n" if step == "relaunch" else b"Success\n"
                    return subprocess.CompletedProcess(command, 0, output, b"")

                with patch.object(check_device, "ROOT", root), patch.object(
                        check_device, "parse_arguments", return_value=args), patch.object(
                        check_device, "prepare_install", return_value=root / "candidate.apk"), patch.object(
                        check_device.subprocess, "run", side_effect=adb), patch.object(check_device.time, "sleep"), \
                        patch.object(check_device, "inspect_png", return_value={"width": 1, "height": 1}):
                    if timed_out is None:
                        check_device.main()
                    else:
                        with self.assertRaises(subprocess.TimeoutExpired):
                            check_device.main()
                record = json.loads(next(root.glob("analysis/device_checks/*/upgrade-commands.json")).read_text())
                expected = {"install": "not_started", "force_stop": "not_started", "relaunch": "not_started"}
                for step in expected:
                    if step == timed_out:
                        expected[step] = "unconfirmed"
                        break
                    expected[step] = "reported_success"
                self.assertEqual({key: record["upgrade"][key] for key in expected}, expected)
                self.assertEqual(record["upgrade"]["installed_apk_verified"], timed_out is None)
                self.assertEqual(record["completed"], timed_out is None)

    def test_baseline_rejects_unverified_pull_and_changed_installed_apk(self):
        original = b"device baseline fixture"
        digest = hashlib.sha256(original).hexdigest()
        apk_path = "/data/app/storeclean/base.apk"
        for mode in ("corrupt pull", "changed during capture", "normal"):
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                (root / "fixture.apk").write_bytes(b"new release")
                args = check_device.argparse.Namespace(apk="fixture.apk", stage="before", serial="fixture")
                hash_calls = 0

                def adb(command, **_):
                    nonlocal hash_calls
                    parts = command[3:]
                    stdout = b""
                    if parts[:3] == ["shell", "pm", "path"]:
                        stdout = f"package:{apk_path}\n".encode()
                    elif parts[:2] == ["shell", "sha256sum"]:
                        hash_calls += 1
                        value = "0" * 64 if mode == "changed during capture" and hash_calls > 1 else digest
                        stdout = f"{value}  {apk_path}\n".encode()
                    elif parts[0] == "pull":
                        Path(parts[2]).write_bytes(b"truncated" if mode == "corrupt pull" else original)
                    elif parts == ["exec-out", "screencap", "-p"]:
                        stdout = b"fixture PNG"
                    return subprocess.CompletedProcess(command, 0, stdout, b"")

                with patch.object(check_device, "ROOT", root), patch.object(
                        check_device, "parse_arguments", return_value=args), patch.object(
                        check_device.subprocess, "run", side_effect=adb), patch.object(
                        check_device, "inspect_png", return_value={"width": 1, "height": 1}):
                    if mode == "normal":
                        check_device.main()
                    else:
                        with self.assertRaisesRegex(RuntimeError, "Baseline APK"):
                            check_device.main()
                report = json.loads(next(root.glob("analysis/device_checks/*/before-commands.json")).read_text())
                self.assertEqual(report["completed"], mode == "normal")

    def test_expectations_rejected_outside_settings_before_adb(self):
        for stage in ("before", "upgrade", "after"):
            for flag, value in (("--expect-switch", "Orchard=off,disabled"), ("--expect-text", "Orchard")):
                with self.subTest(stage=stage, flag=flag), patch(
                        "sys.argv", ["check_device.py", "--serial", "FIXTURE", "--stage", stage, flag, value]), \
                     patch.object(check_device.subprocess, "run") as adb, redirect_stderr(io.StringIO()), \
                     self.assertRaises(SystemExit) as result:
                    check_device.main()
                self.assertEqual(result.exception.code, 2)
                adb.assert_not_called()

    def test_screenshot_validates_chunks_crc_and_decompressed_pixels(self):
        def chunk(name, payload):
            return struct.pack(">I", len(payload)) + name + payload + struct.pack(">I", zlib.crc32(name + payload))
        header = chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 6, 0, 0, 0))
        end = chunk(b"IEND", b"")
        encoded = zlib.compress(b"\x00\x00\x00\x00\xff")
        valid = SIGNATURE + header + chunk(b"IDAT", encoded[:3]) + chunk(b"IDAT", encoded[3:]) + end
        self.assertEqual(inspect_png(valid), {"width": 1, "height": 1})
        for payload in (SIGNATURE, valid[:-1], valid + b"extra", valid[:-1] + bytes([valid[-1] ^ 1]),
                        SIGNATURE + header + chunk(b"IDAT", zlib.compress(b"short")) + end,
                        SIGNATURE + header + chunk(b"IDAT", zlib.compress(b"\x05\x00\x00\x00\xff")) + end,
                        SIGNATURE + header + chunk(b"IDAT", zlib.compress(b"oversized pixels")) + end):
            with self.subTest(png=payload), self.assertRaises(ValueError):
                inspect_png(payload)

    def test_window_timeout_preserves_failure_and_partial_evidence(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "fixture.apk").write_bytes(b"fixture")
            args = check_device.argparse.Namespace(apk="fixture.apk", stage="settings", serial="fixture")
            timed_out = subprocess.TimeoutExpired("dumpsys window", check_device.ADB_TIMEOUT)
            with patch.object(check_device, "ROOT", root), patch.object(check_device, "parse_arguments", return_value=args), \
                 patch.object(check_device.time, "sleep"), patch.object(check_device.subprocess, "run", side_effect=(
                     subprocess.CompletedProcess([], 0, b"Status: ok", b""), timed_out)), \
                 self.assertRaises(subprocess.TimeoutExpired):
                check_device.main()
            report = json.loads(next(root.glob("analysis/device_checks/*/settings-commands.json")).read_text())
            self.assertFalse(report["ui"]["verified"])
            self.assertEqual(report["commands"][1]["status"], "timed_out")

    def test_install_validates_hash_package_version_and_signature(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            apk = root / "fixture.apk"
            apk.write_bytes(b"fixture")
            digest = hashlib.sha256(b"fixture").hexdigest()
            session = root / "device-session"
            session.mkdir()
            verify = apk.with_name("fixture-verification.json")
            record = {"apk": str(apk), "apk_sha256": digest, "version": "1.2.3", "version_code": 12}
            packaging = b"package: name='io.github.storeclean' versionCode='12' versionName='1.2.3'\n"
            certificate = f"Signer #1 certificate SHA-256 digest: {build_module.SIGNING_CERT_SHA256}\n".encode()
            process = lambda stdout: subprocess.CompletedProcess([], 0, stdout, b"")
            with patch.object(check_device, "ROOT", root), patch.object(check_device.subprocess, "run") as proc:
                for expected in (False, True):
                    if expected:
                        verify.write_text(json.dumps({**record, "apk_sha256": "wrong"}))
                    with self.assertRaisesRegex(ValueError, "verification record"):
                        check_device.prepare_install(apk, digest, session, [])
                proc.assert_not_called()
                verify.write_text(json.dumps(record))
                proc.side_effect = [process(packaging.replace(b"io.github.storeclean", b"com.example.other"))]
                with self.assertRaisesRegex(ValueError, "package or version"):
                    check_device.prepare_install(apk, digest, session, [])
                proc.side_effect = [process(packaging), process(certificate.replace(b"7afe", b"abcd"))]
                with self.assertRaisesRegex(ValueError, "expected StoreClean certificate"):
                    check_device.prepare_install(apk, digest, session, [])
                proc.side_effect = [process(packaging), process(certificate)]
                evidence = []
                candidate = check_device.prepare_install(apk, digest, session, evidence)
                self.assertNotEqual(candidate, apk)
                self.assertEqual(candidate.read_bytes(), apk.read_bytes())
                self.assertEqual([item["exit_code"] for item in evidence], [0, 0])

    def test_wrong_install_input_never_invokes_adb(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "foreign.apk").write_bytes(b"unverified")
            args = check_device.argparse.Namespace(apk="foreign.apk", stage="upgrade", serial="fixture")
            with patch.object(check_device, "ROOT", root), patch.object(check_device, "parse_arguments", return_value=args), \
                 patch.object(check_device.subprocess, "run") as process, self.assertRaises(ValueError):
                check_device.main()
            process.assert_not_called()
            report = json.loads(next(root.glob("analysis/device_checks/*/upgrade-commands.json")).read_text())
            self.assertFalse(report["completed"])
            self.assertIn("verification record", report["failure"])

    def test_switch_expectation_requires_same_row_and_exact_state(self):
        body = ('<node package="com.xiaomi.market"><node package="com.xiaomi.market" resource-id="android:id/title" text="Orchard"/>'
                '<node package="com.xiaomi.market" resource-id="android:id/checkbox" checked="false" enabled="false"/></node>')
        xml = f"<hierarchy>{body}</hierarchy>"
        expected = [check_device.switch_expectation("Orchard=off,disabled")]
        self.assertEqual(check_device.check_switch_rows(xml, expected),
                         [{"label": "Orchard", "checked": False, "enabled": False}])
        with self.assertRaisesRegex(ValueError, "Unexpected switch state"):
            check_device.check_switch_rows(xml.replace('enabled="false"', 'enabled="true"'), expected)
        with self.assertRaisesRegex(ValueError, "Missing or ambiguous"):
            check_device.check_switch_rows(xml.replace('resource-id="android:id/title"', ""), expected)
        with self.assertRaisesRegex(ValueError, "Missing or ambiguous"):
            check_device.check_switch_rows(f"<hierarchy>{body}{body}</hierarchy>", expected)
        sibling = ('<hierarchy><node package="com.xiaomi.market" class="androidx.recyclerview.widget.RecyclerView">'
                   '<node package="com.xiaomi.market"><node package="com.xiaomi.market" resource-id="android:id/title" text="Orchard"/></node>'
                   '<node package="com.xiaomi.market"><node package="com.xiaomi.market" resource-id="android:id/checkbox" checked="false" enabled="false"/></node>'
                   '</node></hierarchy>')
        with self.assertRaisesRegex(ValueError, "Missing or ambiguous"):
            check_device.check_switch_rows(sibling, expected)

    def test_settings_foreground_and_viewport_are_independent(self):
        correct = f"mCurrentFocus=Window{{x u0 {check_device.MARKET}/{check_device.SETTINGS}}}"
        self.assertTrue(check_device.settings_focused(correct))
        self.assertFalse(check_device.settings_focused("mCurrentFocus=NotificationShade"))
        self.assertFalse(check_device.settings_focused(correct.replace("Activity}", "ActivityAlias}")))
        self.assertFalse(check_device.settings_focused(correct.replace("mCurrentFocus", "mFocusedApp")))
        xml = '<hierarchy><node package="com.xiaomi.market" checkable="true" text="Orchard"/></hierarchy>'
        self.assertEqual(check_device.check_settings_nodes(xml, ["Orchard"]), 1)
        with self.assertRaisesRegex(ValueError, "Expected settings text missing"):
            check_device.check_settings_nodes(xml, ["Video"])
        with self.assertRaisesRegex(ValueError, "No app-store switch controls"):
            check_device.check_settings_nodes(xml.replace("com.xiaomi.market", "com.example.other"), [])

    def test_capture_on_wrong_foreground_is_recorded_as_failed(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            apk = root / "fixture.apk"
            apk.write_bytes(b"fixture")
            with patch.object(check_device, "ROOT", root), patch.object(check_device, "parse_arguments",
                    return_value=check_device.argparse.Namespace(apk=apk.name, stage="settings", serial="fixture",
                                                                expect_text=[])), patch.object(check_device.time, "sleep"), \
                 patch.object(check_device.subprocess, "run", side_effect=(
                         subprocess.CompletedProcess([], 0, b"Status: ok\n", b""),
                         subprocess.CompletedProcess([], 0, b"mCurrentFocus=NotificationShade\n", b""),
                 )) as adb, self.assertRaisesRegex(RuntimeError, "not foreground"):
                check_device.main()
            self.assertEqual(adb.call_count, 2)
            record = json.loads(next(root.glob("analysis/device_checks/*/settings-commands.json")).read_text())
            self.assertFalse(record["completed"])
            self.assertFalse(record["ui"]["verified"])

    def test_partial_rollback_is_persisted_if_force_stop_fails(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            with patch.object(rollback_module, "ROOT", root), patch(
                 "sys.argv", ["rollback_module.py", "--serial", "FIXTURE", "--apply"]), \
                 patch.object(rollback_module.subprocess, "run", side_effect=(
                     subprocess.CompletedProcess([], 0, "Success\n", ""),
                     subprocess.CompletedProcess([], 1, "", "fixture disconnected"),
                 )), self.assertRaises(RuntimeError):
                rollback_module.main()
            record = json.loads(next(root.glob("analysis/device_checks/*/rollback-device-verification.json")).read_text())
            self.assertTrue(record["module_uninstalled"])
            self.assertFalse(record["store_stopped"])
            self.assertFalse(record["completed"])
            self.assertEqual([step["status"] for step in record["commands"]], ["succeeded", "failed"])

    def test_default_apk_is_current_manifest_version(self):
        args = check_device.parse_arguments(["--serial", "fixture", "--stage", "after"])
        self.assertEqual(args.apk, f"release/storeclean-{build_module.VERSION}.apk")

    def test_sessions_never_overwrite_history(self):
        with tempfile.TemporaryDirectory() as temporary:
            with patch.object(check_device, "ROOT", Path(temporary)):
                first = check_device.create_session()
                (first / "evidence").write_bytes(b"historical")
                second = check_device.create_session()
                self.assertNotEqual(first, second)
                self.assertEqual((first / "evidence").read_bytes(), b"historical")

    def test_split_package_paths_and_input_bounds(self):
        self.assertEqual(check_device.package_paths("package:/data/base.apk\npackage:/data/split.apk\n"),
                         ["/data/base.apk", "/data/split.apk"])
        for output in ("", "error", "package:relative.apk", "package:/data/a;command.apk"):
            with self.assertRaises(ValueError):
                check_device.package_paths(output)
        for size in ((1156, 2510), (720, 1280)):
            x1, y1, x2, y2 = check_device.swipe_coordinates(*size)
            self.assertTrue(0 <= x1 == x2 < size[0])
            self.assertTrue(0 <= y2 < y1 < size[1])


class CleanupTests(unittest.TestCase):
    @unittest.skipUnless(shutil.which("powershell.exe"), "Windows PowerShell required")
    def test_both_powershell_writers_refuse_python_release_lock(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            release = root / "release"
            for path in (release, root / "module", root / "tools"):
                path.mkdir()
            old = release / "storeclean-1.1.6.apk"
            old.write_bytes(b"fixture")
            for name in ("release_lock.ps1", "clean_release.ps1", "organize_release.ps1"):
                shutil.copyfile(Path(__file__).with_name(name), root / "tools" / name)
            marker = build_module.release_lock(release)
            with transaction_lock(marker):
                for name in ("organize_release.ps1", "clean_release.ps1"):
                    result = subprocess.run(["powershell.exe", "-NoProfile", "-File", str(root / "tools" / name), "-Apply"],
                                            capture_output=True, text=True, encoding="utf-8", errors="replace")
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn("Release transaction already active", result.stderr)
                    self.assertTrue(old.is_file())
                    self.assertTrue(marker.is_file())
            self.assertFalse(marker.exists())

    @unittest.skipUnless(shutil.which("powershell.exe"), "Windows PowerShell required")
    def test_archive_preview_accepts_old_apks_and_keeps_current(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            for directory in ("tools", "module", "release"):
                (root / directory).mkdir()
            script = root / "tools/organize_release.ps1"
            shutil.copyfile(Path(__file__).with_name(script.name), script)
            shutil.copyfile(Path(__file__).with_name("release_lock.ps1"), script.with_name("release_lock.ps1"))
            (root / "module/AndroidManifest.xml").write_text(
                '<manifest xmlns:android="http://schemas.android.com/apk/res/android" android:versionName="1.2.0"/>')
            latest = root / "release/storeclean-1.2.0.apk"
            old = root / "release/storeclean-1.1.0.apk"
            latest.write_bytes(b"latest")
            old.write_bytes(b"old")
            result = subprocess.run(["powershell.exe", "-NoProfile", "-File", str(script)],
                                    capture_output=True, text=True, encoding="utf-8", errors="replace")
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn(f"Move: {old}", result.stdout)
            self.assertNotIn(f"Move: {latest}", result.stdout)
            self.assertIn("DRY RUN: no file moved", result.stdout)
            self.assertTrue(old.is_file() and latest.is_file())

    @unittest.skipUnless(shutil.which("powershell.exe"), "Windows PowerShell required")
    def test_numeric_order_sidecar_paths_and_dry_run(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "tools").mkdir()
            release = root / "release"
            release.mkdir()
            script = root / "tools/clean_release.ps1"
            shutil.copyfile(Path(__file__).with_name("clean_release.ps1"), script)
            shutil.copyfile(Path(__file__).with_name("release_lock.ps1"), script.with_name("release_lock.ps1"))
            for version in ("1.9.0", "1.10.0"):
                (release / f"storeclean-{version}.apk").write_bytes(b"fixture")
                (release / f"storeclean-{version}.apk.idsig").write_bytes(b"sidecar")
            record = {"version": "1.10.0", "apk_sha256": hashlib.sha256(b"fixture").hexdigest()}
            artifacts = root / "analysis/release_artifacts"
            artifacts.mkdir(parents=True)
            (artifacts / "storeclean-1.10.0-verification.json").write_text(json.dumps(record), encoding="utf-8")
            before = {path.name: path.read_bytes() for path in release.iterdir()}
            result = subprocess.run(["powershell.exe", "-NoProfile", "-File", str(script)],
                                    capture_output=True, text=True, encoding="utf-8", errors="replace")
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("DRY RUN: no file removed", result.stdout)
            self.assertIn("storeclean-1.9.0.apk.idsig", result.stdout)
            self.assertIn("Keep: " + str(release / "storeclean-1.10.0.apk"), result.stdout)
            self.assertEqual({path.name: path.read_bytes() for path in release.iterdir()}, before)


if __name__ == "__main__":
    unittest.main()
