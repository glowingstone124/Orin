#!/usr/bin/env python3
"""Back up Orin SQLite before a release and verify history through disk and HTTP."""

import argparse
import contextlib
import datetime
import fcntl
import json
import os
import shutil
import signal
import socket
import sqlite3
import subprocess
import sys
import tempfile
import time
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path


class ReleaseError(RuntimeError):
    pass


def atomic_json(path, value):
    with tempfile.NamedTemporaryFile(mode="w", dir=path.parent, delete=False) as stream:
        temporary = Path(stream.name)
        try:
            json.dump(value, stream, ensure_ascii=False, indent=2)
            stream.write("\n")
            stream.flush()
            os.fsync(stream.fileno())
            temporary.replace(path)
        finally:
            temporary.unlink(missing_ok=True)


def read_db(path):
    return sqlite3.connect(path.as_uri() + "?mode=ro", uri=True, timeout=15)


def check_db(connection, label):
    if connection.execute("PRAGMA quick_check").fetchone() != ("ok",):
        raise ReleaseError(f"SQLite check failed for {label}")


class Release:
    def __init__(self, root):
        self.root = root.resolve()
        self.state = self.root / ".orin-release"
        settings = json.loads((self.state / "settings.json").read_text())
        self.jobs = self.root / settings["jobsDb"]
        self.service_logs = self.root / settings["serviceLogsDb"] if settings.get("serviceLogsDb") else None
        self.jar = self.root / settings.get("jar", "Orin-all.jar")
        self.port = int(settings["port"])
        self.origin = f"http://127.0.0.1:{self.port}"
        self.token = (self.state / "instance.token").read_text().strip()
        if not self.token:
            raise ReleaseError("Empty Orin management token")
        self.pending = self.state / "pending.json"
        self.verified = self.state / "verified.json"
        self.backups = self.state / "backups"
        self.backups.mkdir(mode=0o700, exist_ok=True)

    @contextlib.contextmanager
    def lock(self):
        with (self.state / "lock").open("a") as file:
            fcntl.flock(file, fcntl.LOCK_EX)
            yield

    def api(self, path):
        request = urllib.request.Request(
            self.origin + path, headers={"X-Orin-Instance-Token": self.token}
        )
        with urllib.request.urlopen(request, timeout=3) as response:
            return json.load(response)

    def require_idle(self):
        status = self.api("/api/status")
        if status["status"] != "UP":
            raise ReleaseError("Orin is unavailable")
        queue = status["queue"]
        if queue["queuedCount"] or queue["activeCount"]:
            raise ReleaseError("Orin has queued or active pipelines")
        jobs = self.api("/api/jobs")
        if any(job["status"] in ("QUEUED", "RUNNING") for job in jobs):
            raise ReleaseError("Orin is still reporting queued or running jobs")

    def copy_db(self, source, target):
        with contextlib.closing(read_db(source)) as live, contextlib.closing(sqlite3.connect(target)) as snapshot:
            live.backup(snapshot, pages=256, sleep=0.05)
            check_db(snapshot, source.name)

    def backup(self):
        if self.pending.exists():
            self.check_disk(json.loads(self.pending.read_text()))
        stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
        directory = Path(tempfile.mkdtemp(prefix=stamp + "-", dir=self.backups))
        try:
            self.copy_db(self.jobs, directory / "jobs.db")
            with contextlib.closing(read_db(directory / "jobs.db")) as db:
                job_count = db.execute("SELECT COUNT(*) FROM jobs").fetchone()[0]
                log_count = db.execute("SELECT COUNT(*) FROM job_logs").fetchone()[0]
            if self.service_logs is not None:
                self.copy_db(self.service_logs, directory / "service-logs.db")
            manifest = {"snapshot": directory.name, "jobs": job_count, "buildLogLines": log_count}
            atomic_json(directory / "manifest.json", manifest)
            atomic_json(self.pending, manifest)
        except Exception:
            shutil.rmtree(directory)
            raise
        print(f"[Orin release] SQLite snapshot {directory}: {job_count} jobs, {log_count} build log lines", flush=True)
        return manifest

    def original_snapshot(self, manifest):
        name = manifest["snapshot"]
        if Path(name).name != name or name in ("", ".", ".."):
            raise ReleaseError("Invalid snapshot name")
        return self.backups / name / "jobs.db"

    def check_disk(self, manifest):
        original = self.original_snapshot(manifest)
        with contextlib.closing(read_db(self.jobs)) as live:
            check_db(live, self.jobs.name)
            live.execute("ATTACH DATABASE ? AS snapshot", (original.as_uri() + "?mode=ro",))
            missing = live.execute("""
                SELECT COUNT(*) FROM snapshot.jobs AS old
                WHERE NOT EXISTS (
                    SELECT 1 FROM main.jobs AS current
                    WHERE current.id = old.id AND current.pipeline_name = old.pipeline_name
                      AND current.trigger = old.trigger AND current.created_at = old.created_at
                      AND current.inputs_json = old.inputs_json
                      AND (old.status NOT IN ('SUCCESS','FAILED') OR
                           (current.status = old.status AND current.completed_at IS old.completed_at
                            AND current.message IS old.message))
                )
            """).fetchone()[0]
            if missing:
                raise ReleaseError(f"{missing} pre-restart build records changed or are missing. Snapshot: {original}")
            missing_lines = live.execute("""
                SELECT COUNT(*) FROM snapshot.job_logs AS old
                WHERE NOT EXISTS (
                    SELECT 1 FROM main.job_logs AS current
                    WHERE current.job_id = old.job_id AND current.seq = old.seq AND current.line = old.line
                )
            """).fetchone()[0]
            if missing_lines:
                raise ReleaseError(f"{missing_lines} pre-restart build log lines are missing. Snapshot: {original}")
        if self.service_logs is not None:
            with contextlib.closing(read_db(self.service_logs)) as service_logs:
                check_db(service_logs, self.service_logs.name)

    def verify(self, manifest):
        self.check_disk(manifest)
        if self.api("/api/status")["status"] != "UP":
            raise ReleaseError("Orin did not report UP")
        jobs = self.api("/api/jobs")
        if not isinstance(jobs, list) or len(jobs) < min(manifest["jobs"], 200):
            raise ReleaseError("The Orin job list is missing persisted history")
        with contextlib.closing(read_db(self.original_snapshot(manifest))) as snapshot:
            samples = snapshot.execute("""
                SELECT id, status, pipeline_name,
                    EXISTS(SELECT 1 FROM job_logs WHERE job_id = jobs.id)
                FROM jobs ORDER BY created_at DESC LIMIT 5
            """).fetchall()
        for job_id, status, pipeline, has_logs in samples:
            path = "/api/jobs/" + urllib.parse.quote(job_id, safe="")
            job = self.api(path)
            if job["id"] != job_id or job["pipelineName"] != pipeline or (
                status in ("SUCCESS", "FAILED") and job["status"] != status
            ):
                raise ReleaseError(f"Orin returned a different build for {job_id}")
            if has_logs and not self.api(path + "/logs")["logLines"]:
                raise ReleaseError(f"Orin returned empty logs for {job_id}")
        atomic_json(self.verified, manifest)
        self.pending.unlink(missing_ok=True)
        print(f"[Orin release] History verified: {manifest['jobs']} jobs and {manifest['buildLogLines']} build log lines", flush=True)

    def stage(self, candidate):
        candidate = candidate.resolve(strict=True)
        if candidate == self.jar.resolve():
            raise ReleaseError("Use a candidate JAR outside the live JAR path")
        with zipfile.ZipFile(candidate) as archive:
            if "org/qo/MainKt.class" not in archive.namelist() or archive.testzip() is not None:
                raise ReleaseError("Invalid Orin JAR")
        self.require_idle()
        manifest = self.backup()
        directory = self.original_snapshot(manifest).parent
        shutil.copy2(self.jar, directory / self.jar.name)
        with tempfile.NamedTemporaryFile(dir=self.jar.parent, delete=False) as output:
            temporary = Path(output.name)
            try:
                with candidate.open("rb") as source:
                    shutil.copyfileobj(source, output)
                previous = self.jar.stat()
                os.fchmod(output.fileno(), previous.st_mode & 0o777)
                os.fchown(output.fileno(), previous.st_uid, previous.st_gid)
                output.flush()
                os.fsync(output.fileno())
                temporary.replace(self.jar)
            finally:
                temporary.unlink(missing_ok=True)
        print(f"[Orin release] Candidate staged. Restart Orin through its supervisor. Previous JAR: {directory / self.jar.name}", flush=True)

    def supervise(self, command, child_umask):
        stop_requested = False

        def request_stop(_signal, _frame):
            nonlocal stop_requested
            stop_requested = True

        for sig in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
            signal.signal(sig, request_stop)
        with self.lock():
            try:
                with socket.create_connection(("127.0.0.1", self.port), timeout=1):
                    raise ReleaseError("The previous Orin is still listening")
            except ConnectionRefusedError:
                pass
            manifest = json.loads(self.pending.read_text()) if self.pending.exists() else self.backup()
            self.check_disk(manifest)
            child = subprocess.Popen(command, cwd=self.root, stdin=subprocess.DEVNULL,
                                     start_new_session=True, umask=child_umask)
            try:
                deadline = time.monotonic() + 35
                while child.poll() is None and time.monotonic() < deadline:
                    try:
                        self.api("/api/status")
                        break
                    except OSError:
                        time.sleep(0.25)
                else:
                    raise ReleaseError("Orin did not start in time")
                self.verify(manifest)
            except BaseException:
                child.terminate()
                child.wait(timeout=12)
                raise

        while child.poll() is None:
            if stop_requested:
                with self.lock():
                    try:
                        self.require_idle()
                        self.backup()
                    except (ReleaseError, OSError, sqlite3.Error, ValueError) as exc:
                        print(f"[Orin release] Shutdown deferred: {exc}", file=sys.stderr, flush=True)
                        stop_requested = False
                    else:
                        child.terminate()
                        child.wait(timeout=30)
                        # Include writes completed by the JVM between the live snapshot and graceful exit.
                        self.backup()
                        return 0
            time.sleep(0.25)
        with self.lock():
            # Covers supervisors and existing helpers that send SIGTERM directly to the JVM.
            self.backup()
        return child.returncode if child.returncode >= 0 else 128 - child.returncode


def main():
    child_umask = os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path.cwd())
    sub = parser.add_subparsers(dest="action", required=True)
    sub.add_parser("backup")
    sub.add_parser("verify")
    sub.add_parser("stage").add_argument("candidate", type=Path)
    sub.add_parser("run").add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    release = Release(args.root)
    if args.action == "run":
        command = args.command[1:] if args.command and args.command[0] == "--" else args.command
        if not command:
            parser.error("run requires the existing Orin start command")
        return release.supervise(command, child_umask)
    with release.lock():
        if args.action == "backup":
            release.backup()
        elif args.action == "stage":
            release.stage(args.candidate)
        else:
            manifest_path = release.pending if release.pending.exists() else release.verified
            release.verify(json.loads(manifest_path.read_text()))
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (ReleaseError, OSError, KeyError, ValueError, sqlite3.Error, zipfile.BadZipFile, subprocess.TimeoutExpired) as error:
        sys.exit(f"[Orin release] {error}")
