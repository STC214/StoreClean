"""Commit validated files and preserve the previous set on a failed replacement."""

import json
import os
import shutil
import sys
import tempfile
import uuid
from contextlib import contextmanager
from pathlib import Path


def atomic_write(path, data):
    staged = None
    try:
        with tempfile.NamedTemporaryFile(dir=path.parent, prefix=".storeclean-", delete=False) as output:
            staged = Path(output.name)
            output.write(data)
        staged.replace(path)
    except BaseException as failure:
        if staged is not None:
            try:
                staged.unlink(missing_ok=True)
            except OSError as error:
                failure.add_note(f"Temporary file cleanup failed for {staged}: {error}")
        raise


def write_json(path, value):
    atomic_write(path, (json.dumps(value, ensure_ascii=False, indent=2) + "\n").encode("utf-8"))


class TransactionBusy(ValueError):
    """The target already has a writer, or an interrupted write needs review."""


class TransactionRecoveryRequired(RuntimeError):
    """The previous generation could not be fully restored."""


@contextmanager
def transaction_lock(path):
    path.parent.mkdir(parents=True, exist_ok=True)
    try:
        marker = path.open("x", encoding="utf-8")
    except FileExistsError as error:
        raise TransactionBusy(f"Transaction already active or interrupted; inspect {path}") from error
    preserve = False
    state = "failed"
    owner = f"pid={os.getpid()} token={uuid.uuid4().hex}\n"
    try:
        with marker:
            marker.write(owner)
        yield
        state = "completed"
    except TransactionRecoveryRequired:
        preserve = True
        state = "recovery_required"
        raise
    finally:
        try:
            if path.read_text(encoding="utf-8") != owner:
                raise OSError("lock owner changed")
            if preserve:
                with path.open("a", encoding="utf-8") as output:
                    output.write(f"status={state}\n")
            else:
                try:
                    path.unlink()
                except OSError:
                    with path.open("a", encoding="utf-8") as output:
                        output.write(f"status={state}\n")
                    raise
        except OSError as error:
            print(f"Transaction {state}; lock cleanup needs attention: {path}: {error}", file=sys.stderr)


def analysis_lock(root):
    return transaction_lock(root / "analysis/.analysis-reports.lock")


def replace_set(workspace, replacements, *, already_locked=False):
    if not replacements:
        return
    if already_locked:
        _replace_set(workspace, replacements)
        return
    scope = Path(os.path.commonpath([str(destination.parent.resolve()) for _, destination in replacements]))
    with transaction_lock(scope / ".storeclean-delivery.lock"):
        _replace_set(workspace, replacements)


def _replace_set(workspace, replacements):
    """Each file replacement is atomic; roll back the entire set if one fails."""
    destinations = [destination for _, destination in replacements]
    if len(set(destinations)) != len(destinations):
        raise ValueError("Duplicate transaction destination")
    for source, destination in replacements:
        if not source.is_file():
            raise FileNotFoundError(source)
        if destination.is_symlink() or (destination.exists() and not destination.is_file()):
            raise ValueError(f"Invalid transaction destination: {destination}")
    backup = Path(tempfile.mkdtemp(prefix="delivery-backup-", dir=workspace))
    originals = {}
    applied = []
    preserve = False
    try:
        for index, (_, destination) in enumerate(replacements):
            destination.parent.mkdir(parents=True, exist_ok=True)
            previous = backup / str(index) if destination.exists() else None
            if previous is not None:
                shutil.copy2(destination, previous)
            originals[destination] = previous
        write_json(backup / "destinations.json", {str(path): old.name if old else None
                                                for path, old in originals.items()})
        for source, destination in replacements:
            source.replace(destination)
            applied.append(destination)
    except BaseException as failure:
        for destination in reversed(applied):
            try:
                previous = originals[destination]
                if previous is None:
                    destination.unlink()
                else:
                    previous.replace(destination)
            except OSError as error:
                preserve = True
                failure.add_note(f"Restore failed for {destination}: {error}; backups: {backup}")
        if preserve:
            raise TransactionRecoveryRequired(f"Restore incomplete; recover from {backup}") from failure
        raise
    finally:
        if not preserve:
            try:
                shutil.rmtree(backup)
            except OSError as error:
                print(f"Transaction file cleanup incomplete; inspect {backup}: {error}", file=sys.stderr)
