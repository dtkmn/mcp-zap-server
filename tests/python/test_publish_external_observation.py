"""Exercise the offline publisher with synthetic manifests and opaque byte attachments."""

from concurrent.futures import ThreadPoolExecutor
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import uuid


SCRIPT = Path(__file__).resolve().parents[2] / "scripts/publish_external_observation.py"
TIME = "2026-01-01T00:00:00.123456Z"
NEXT = "2026-01-01T00:00:00.123457Z"


@unittest.skipUnless(os.name == "posix", "The publisher requires POSIX locking")
class PublishExternalObservationTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.store = self.root / "store"
        self.store.mkdir()
        self.source = self.root / "attachment"
        self.source.write_bytes(b"fixture\x00\xff")

    def options(self, **changes):
        options = dict(directory=self.store, owner="alice", workspace="office",
                       instance_id="instance", session_id="session", native_id="7",
                       status="In progress", observed_at=TIME)
        options.update(changes)
        return options

    def invoke(self, **changes):
        options = self.options(**changes)
        arguments = [part for key, value in options.items() for part in ("--" + key.replace("_", "-"), str(value))]
        return subprocess.run([sys.executable, "-B", str(SCRIPT), *arguments],
                              capture_output=True, text=True, timeout=10)

    def publish(self, **changes):
        result = self.invoke(**changes)
        self.assertEqual(result.returncode, 0, result.stderr)
        run = result.stdout.strip()
        self.assertEqual(str(uuid.UUID(run)), run)
        return run

    def reject(self, **changes):
        result = self.invoke(**changes)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stdout, "")
        self.assertNotIn("Traceback", result.stderr)

    def manifest(self, run):
        return self.store / f"{run}.json"

    def test_creation_normalizes_time_and_duplicate_inputs_get_distinct_ids(self):
        run = self.publish(observed_at="2026-01-01T11:00:00.123456+11:00")
        self.assertEqual(uuid.UUID(run).version, 4)
        self.assertNotEqual(run, self.publish())
        self.assertEqual(json.loads(self.manifest(run).read_text()), {
            "schemaVersion": 1, "runId": run, "owner": "alice", "workspace": "office",
            "instanceId": "instance", "sessionId": "session", "nativeId": "7",
            "status": "In progress", "observedAt": TIME})
        self.assertEqual(self.manifest(run).stat().st_mode & 0o077, 0)

    def test_updates_require_same_binding_and_strict_time_except_identical_retries(self):
        run = self.publish()
        original = self.manifest(run).read_bytes()
        for field in ("owner", "workspace", "instance_id", "session_id", "native_id"):
            with self.subTest(field=field):
                self.reject(run_id=run, observed_at=NEXT, **{field: "different"})
        self.reject(run_id=run, observed_at="2026-01-01T00:00:00.123455Z")
        self.reject(run_id=run, status="Final")
        self.reject(run_id=run, report=self.source)
        self.assertEqual(self.manifest(run).read_bytes(), original)
        self.assertEqual(run, self.publish(run_id=run, observed_at=NEXT, status="Final"))
        inode = self.manifest(run).stat().st_ino
        self.assertEqual(run, self.publish(run_id=run, status="Final",
                                           observed_at="2026-01-01T01:00:00.123457+01:00"))
        self.assertEqual(inode, self.manifest(run).stat().st_ino)
        self.assertFalse(list(self.store.glob("*.report")))

    def test_equal_time_concurrent_writers_have_only_one_winner(self):
        run = self.publish()
        with ThreadPoolExecutor(max_workers=2) as pool:
            attempts = [pool.submit(self.invoke, run_id=run, status=status, observed_at=NEXT)
                        for status in ("one", "two")]
        results = [attempt.result() for attempt in attempts]
        self.assertCountEqual([r.returncode for r in results], [0, 1])
        winning_status = "one" if results[0].returncode == 0 else "two"
        self.assertEqual(json.loads(self.manifest(run).read_text())["status"], winning_status)

    def test_report_can_be_attached_once_then_preserved_and_verified(self):
        run = self.publish()
        self.publish(run_id=run, report=self.source, observed_at=NEXT)
        digest = hashlib.sha256(self.source.read_bytes()).hexdigest()
        attachment = self.store / f"{run}-{digest}.report"
        self.assertEqual(attachment.read_bytes(), self.source.read_bytes())
        self.assertEqual(attachment.stat().st_mode & 0o077, 0)
        self.publish(run_id=run, report=self.source, observed_at=NEXT)
        self.publish(run_id=run, status="Delivered", observed_at="2026-01-02T00:00:00Z")
        saved = json.loads(self.manifest(run).read_text())
        self.assertEqual((saved["reportSha256"], saved["reportSize"]), (digest, attachment.stat().st_size))
        self.source.write_bytes(b"replacement")
        self.reject(run_id=run, report=self.source, observed_at="2026-01-03T00:00:00Z")
        self.assertEqual(json.loads(self.manifest(run).read_text()), saved)

    def test_status_survives_unavailable_attachment_without_repairing_or_rebinding_it(self):
        for lost in (False, True):
            with self.subTest(lost=lost):
                run = self.publish(report=self.source)
                saved = json.loads(self.manifest(run).read_text())
                attachment = self.store / f"{run}-{saved['reportSha256']}.report"
                changed = b"!" * saved["reportSize"]
                if lost:
                    attachment.unlink()
                else:
                    attachment.write_bytes(changed)
                self.reject(run_id=run, status="Archived", observed_at=NEXT, report=self.source)
                self.assertEqual(json.loads(self.manifest(run).read_text()), saved)
                self.publish(run_id=run, status="Archived", observed_at=NEXT)
                saved.update(status="Archived", observedAt=NEXT)
                self.assertEqual(json.loads(self.manifest(run).read_text()), saved)
                if lost:
                    self.assertFalse(attachment.exists())
                else:
                    self.assertEqual(attachment.read_bytes(), changed)

    def test_empty_and_maximum_reports_are_distinct_from_missing_and_oversized(self):
        for size in (0, 8 * 1024 * 1024):
            with self.source.open("wb") as source:
                source.truncate(size)
            run = self.publish(report=self.source)
            self.assertEqual(json.loads(self.manifest(run).read_text())["reportSize"], size)
        with self.source.open("ab") as source:
            source.write(b"x")
        self.reject(report=self.source)
        self.assertEqual(len(list(self.store.glob("*.json"))), 2)

    def test_failed_manifest_replacement_keeps_previous_snapshot_and_retry_reuses_attachment(self):
        spec = importlib.util.spec_from_file_location("publisher", SCRIPT)
        publisher = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(publisher)
        run = self.publish()
        original = self.manifest(run).read_bytes()
        digest = hashlib.sha256(self.source.read_bytes()).hexdigest()
        attachment = self.store / f"{run}-{digest}.report"
        replace = os.replace

        def interrupt(source, destination, **kwargs):
            if destination == self.manifest(run).name:
                self.assertEqual(attachment.read_bytes(), self.source.read_bytes())
                raise OSError("interrupted")
            replace(source, destination, **kwargs)

        update = dict(run_id=run, report=self.source, observed_at=NEXT)
        with patch.object(os, "replace", side_effect=interrupt):
            with self.assertRaisesRegex(OSError, "interrupted"):
                publisher.publish(SimpleNamespace(**self.options(**update)))
        self.assertEqual(self.manifest(run).read_bytes(), original)
        self.assertFalse(list(self.store.glob("*.tmp")))
        inode = attachment.stat().st_ino
        self.publish(**update)
        self.assertEqual(attachment.stat().st_ino, inode)
        self.assertEqual(json.loads(self.manifest(run).read_text())["reportSha256"], digest)

    def test_invalid_inputs_create_no_run(self):
        self.reject(directory="")
        self.reject(run_id=str(uuid.uuid4()))
        self.reject(run_id="../other")
        for value in ("", " padded", "abc\x7f", "line\nbreak", "é" * 129):
            self.reject(status=value)
        for value in ("2026-01-01T00:00:00", "2026-01-01T00:00:00.0000001Z", "2026-02-30T00:00:00Z"):
            self.reject(observed_at=value)
        self.assertFalse(list(self.store.glob("*.json")))
        self.publish(status="é" * 128)

    def test_invalid_manifests_cannot_be_repaired_by_overwrite(self):
        run = self.publish()
        path = self.manifest(run)
        original = path.read_bytes()
        for invalid in (original.replace(b"{", b'{"owner":"mallory",', 1),
                        original.replace(b"{", b'{"reportSize":1,', 1),
                        original + b" " * 16384):
            path.write_bytes(invalid)
            self.reject(run_id=run, observed_at=NEXT)
            self.assertEqual(path.read_bytes(), invalid)

    def test_links_and_special_files_are_never_published(self):
        link = self.root / "link"
        link.symlink_to(self.store)
        self.reject(directory=link)
        link.unlink()
        link.symlink_to(self.source)
        self.reject(report=link)
        fifo = self.root / "fifo"
        os.mkfifo(fifo)
        self.reject(report=fifo)
        lock = self.store / ".publisher.lock"
        lock.symlink_to(self.source)
        self.reject()
        lock.unlink()
        run = self.publish()
        self.manifest(run).unlink()
        self.manifest(run).symlink_to(self.source)
        self.reject(run_id=run, observed_at=NEXT)
        self.assertEqual(self.source.read_bytes(), b"fixture\x00\xff")


if __name__ == "__main__":
    unittest.main()
