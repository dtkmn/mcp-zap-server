#!/usr/bin/env python3
"""Publish an operator's saved observation to an existing private POSIX directory."""

import argparse
from contextlib import contextmanager
from datetime import datetime, timezone
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import uuid


MAX_MANIFEST = 16 * 1024
MAX_REPORT = 8 * 1024 * 1024
REPORT_FIELDS = {"reportSha256", "reportSize"}


class PublicationError(Exception):
    pass


def require(condition, message):
    if not condition:
        raise PublicationError(message)


def label(value):
    require(isinstance(value, str) and value and value == value.strip()
            and not re.search(r"[\x00-\x1f\x7f]", value)
            and len(value.encode("utf-8")) <= 256,
            "Use nonblank labels of at most 256 UTF-8 bytes without padding or control characters")
    return value


def observed_at(value):
    require(isinstance(value, str) and re.fullmatch(
        r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]{1,6})?(?:Z|[+-][0-9]{2}:[0-9]{2})",
        value), "Supply an ISO-8601 observation time with a timezone and at most six fractional digits")
    pattern = "%Y-%m-%dT%H:%M:%S" + (".%f" if "." in value else "") + "%z"
    try:
        return datetime.strptime(value, pattern).astimezone(timezone.utc)
    except (ValueError, OverflowError) as exc:
        raise PublicationError("Invalid observation time") from exc


@contextmanager
def regular_file(path, directory=None, *, lock=False):
    flags = os.O_NOFOLLOW | os.O_NONBLOCK | (os.O_RDWR | os.O_CREAT if lock else os.O_RDONLY)
    try:
        info = os.stat(path, dir_fd=directory, follow_symlinks=False)
    except FileNotFoundError:
        if not lock:
            raise
    else:
        require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1, "Expected a single regular file")
    with os.fdopen(os.open(path, flags, 0o600, dir_fd=directory), "rb") as source:
        info = os.fstat(source.fileno())
        require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1, "Expected a single regular file")
        yield source


@contextmanager
def locked_directory(path):
    # Keep the lock inode stable across atomic manifest replacements.
    directory = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        with regular_file(".publisher.lock", directory, lock=True) as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            yield directory
    finally:
        os.close(directory)


def read_regular(path, limit, directory=None):
    with regular_file(path, directory) as source:
        info = os.fstat(source.fileno())
        require(info.st_size <= limit, "File exceeds the size limit")
        data = source.read(info.st_size + 1)
        require(len(data) == info.st_size and os.fstat(source.fileno()).st_mtime_ns == info.st_mtime_ns,
                "File changed while reading")
        return data


def atomic_write(directory, name, data):
    temp = f".{uuid.uuid4()}.tmp"
    fd = os.open(temp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600, dir_fd=directory)
    try:
        with os.fdopen(fd, "wb") as output:
            output.write(data)
            output.flush()
            os.fsync(output.fileno())
        os.replace(temp, name, src_dir_fd=directory, dst_dir_fd=directory)
    except BaseException:
        os.unlink(temp, dir_fd=directory)
        raise
    os.fsync(directory)


def unique_fields(pairs):
    fields = dict(pairs)
    require(len(fields) == len(pairs), "Duplicate fields in saved manifest")
    return fields


def previous_observation(directory, name, binding):
    try:
        data = read_regular(name, MAX_MANIFEST, directory)
        previous = json.loads(data.decode("utf-8"), object_pairs_hook=unique_fields)
    except FileNotFoundError as exc:
        raise PublicationError("Unknown run ID") from exc
    except (ValueError, RecursionError) as exc:
        raise PublicationError("Invalid saved manifest") from exc
    fields = set(binding) | {"status", "observedAt"}
    require(isinstance(previous, dict) and set(previous) in (fields, fields | REPORT_FIELDS)
            and type(previous["schemaVersion"]) is int, "Invalid saved manifest")
    require(all(previous[key] == value for key, value in binding.items()), "Run binding does not match")
    label(previous["status"])
    require(isinstance(previous["observedAt"], str) and previous["observedAt"].endswith("Z"),
            "Saved timestamp must be UTC")
    if "reportSha256" in previous:
        digest = previous["reportSha256"]
        size = previous["reportSize"]
        require(isinstance(digest, str) and re.fullmatch("[0-9a-f]{64}", digest)
                and type(size) is int and 0 <= size <= MAX_REPORT, "Invalid saved report metadata")
    return previous


def publish(args):
    run_id = args.run_id if args.run_id is not None else str(uuid.uuid4())
    require(re.fullmatch(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", run_id),
            "Use a canonical lowercase UUID")
    binding = {"schemaVersion": 1, "runId": run_id,
               "owner": label(args.owner), "workspace": label(args.workspace),
               "instanceId": label(args.instance_id), "sessionId": label(args.session_id),
               "nativeId": label(args.native_id)}
    instant = observed_at(args.observed_at)
    observation = {**binding, "status": label(args.status),
                   "observedAt": instant.isoformat().replace("+00:00", "Z")}
    report = None if args.report is None else read_regular(args.report, MAX_REPORT)
    if report is not None:
        observation.update(reportSha256=hashlib.sha256(report).hexdigest(), reportSize=len(report))

    require(args.directory, "Specify a publication directory")
    with locked_directory(Path(args.directory)) as directory:
        name = f"{run_id}.json"
        if args.run_id is None:
            try:
                os.stat(name, dir_fd=directory, follow_symlinks=False)
            except FileNotFoundError:
                pass
            else:
                raise PublicationError("Run ID collision")
        else:
            previous = previous_observation(directory, name, binding)
            if "reportSha256" in previous:
                # Status remains publishable even if the immutable report is unavailable.
                if report is not None:
                    require(all(observation[key] == previous[key] for key in REPORT_FIELDS),
                            "An attached report cannot be replaced")
                    attachment = f"{run_id}-{previous['reportSha256']}.report"
                    require(read_regular(attachment, len(report), directory) == report,
                            "Saved report no longer matches the manifest")
                    report = None
                observation.update({key: previous[key] for key in REPORT_FIELDS})
            previous_instant = observed_at(previous["observedAt"])
            require(instant >= previous_instant, "Stale observation")
            if instant == previous_instant:
                require(observation["status"] == previous["status"] and report is None,
                        "Conflicting observation at the same instant")
                return run_id

        manifest = (json.dumps(observation, ensure_ascii=False) + "\n").encode("utf-8")
        require(len(manifest) <= MAX_MANIFEST, "Manifest exceeds the size limit")
        if report is not None:
            # An interrupted publication may have left a complete, unreferenced report.
            attachment = f"{run_id}-{observation['reportSha256']}.report"
            try:
                stored = read_regular(attachment, MAX_REPORT, directory)
            except FileNotFoundError:
                atomic_write(directory, attachment, report)
            else:
                require(stored == report, "Existing report content differs")
        atomic_write(directory, name, manifest)
    return run_id


def main():
    parser = argparse.ArgumentParser(
        description=__doc__, allow_abbrev=False,
        epilog="Use trusted operator inputs and parent directories. All publishers must share the same "
               "directory, file locking and atomic rename support. Keep .publisher.lock in place.")
    parser.add_argument("--directory", required=True)
    parser.add_argument("--owner", required=True)
    parser.add_argument("--workspace", required=True)
    parser.add_argument("--instance-id", required=True)
    parser.add_argument("--session-id", required=True)
    parser.add_argument("--native-id", required=True)
    parser.add_argument("--status", required=True)
    parser.add_argument("--observed-at", required=True, help="ISO-8601 timestamp with Z or an explicit UTC offset")
    parser.add_argument("--report", type=Path, help="Saved regular file up to 8 MiB, immutable once attached")
    parser.add_argument("--run-id", help="Update an existing run. Omit to create a new UUID.")
    args = parser.parse_args()
    try:
        print(publish(args))
    except PublicationError as exc:
        parser.exit(1, f"Publication failed. {exc}\n")
    except OSError as exc:
        parser.exit(1, f"Publication failed. {exc.strerror}\n")
    except UnicodeError:
        parser.exit(1, "Publication failed. Use valid UTF-8 labels.\n")


if __name__ == "__main__":
    main()
