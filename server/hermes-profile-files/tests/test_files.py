import importlib.util
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from fastapi import FastAPI, Request
from fastapi.testclient import TestClient


API = Path(__file__).resolve().parents[1] / "dashboard" / "plugin_api.py"
ROOT = "/api/plugins/hermes-profile-files/files/"


class ProfileFiles(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.home = Path(temp.name) / "profile"
        (self.home / "memories").mkdir(parents=True)
        self.path = self.home / "memories" / "MEMORY.md"
        self.path.write_bytes("привет\r\n§\r\nsecond\r\n".encode())
        self.path.chmod(0o600)
        app = FastAPI()
        self.admitted = True

        @app.middleware("http")
        async def admission(request: Request, call_next):
            request.state.hosted_http_authenticated = self.admitted
            return await call_next(request)

        if API.exists():
            spec = importlib.util.spec_from_file_location("profile_files", API)
            assert spec and spec.loader
            self.api = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(self.api)
            app.include_router(self.api.router, prefix=ROOT.removesuffix("/files/"))
            setattr(self.api, "get_hermes_home", lambda: self.home)
        self.client = TestClient(app)
        self.addCleanup(self.client.close)

    def load(self, name="MEMORY.md"):
        result = self.client.get(ROOT + name)
        self.assertEqual(result.status_code, 200)
        self.assertEqual(result.headers["cache-control"], "no-store")
        return result.json()

    def save(self, previous, text, name="MEMORY.md"):
        return self.client.post(ROOT + name, json={"revision": previous["revision"], "text": text})

    def test_edit_whole_document_rejects_stale_save(self):
        before = self.load()
        self.assertEqual(before["text"].encode(), self.path.read_bytes())
        text = "  first\n§\nlast\n"
        result = self.save(before, text)
        self.assertEqual(result.status_code, 200)
        self.assertEqual(result.json()["sync"], "local")
        self.assertEqual(self.load(), {"text": text, "revision": result.json()["revision"]})
        self.assertEqual(self.save(before, "lost update").status_code, 409)
        self.assertEqual(self.path.read_bytes(), text.encode())
        self.assertEqual(self.path.stat().st_mode & 0o777, 0o600)

    def git(self, *args):
        return subprocess.check_output(["git", "-C", self.home, *args], stderr=subprocess.PIPE).decode().strip()

    def tracked(self):
        env = patch.dict(os.environ, GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1")
        env.start()
        self.addCleanup(env.stop)
        self.remote = self.home.parent / "remote.git"
        self.git("init", "-b", "notes")
        self.git("config", "user.name", "Fixture")
        self.git("config", "user.email", "test@example.com")
        self.git("add", "memories/MEMORY.md")
        self.git("commit", "-m", "base")
        self.git("init", "--bare", str(self.remote))
        self.git("remote", "add", "store", str(self.remote))
        self.git("push", "-u", "store", "notes:archive")
        self.base = self.git("rev-parse", "HEAD")

    def test_push_only_this_document_to_its_upstream(self):
        self.tracked()
        (self.home / "unrelated").write_text("not for publication")
        self.git("add", "unrelated")
        result = self.save(self.load(), "new notes\n")
        self.assertEqual(result.json()["sync"], "pushed")
        self.assertEqual(self.git("diff", "--cached", "--name-only"), "unrelated")
        self.assertEqual(self.git("diff", "--name-only", self.base, "HEAD"), "memories/MEMORY.md")
        self.assertEqual(self.git("--git-dir", str(self.remote), "rev-parse", "archive"), self.git("rev-parse", "HEAD"))
        self.assertEqual(self.git("--git-dir", str(self.remote), "show", "archive:memories/MEMORY.md"), "new notes")

    def test_never_publish_preexisting_local_commits(self):
        self.tracked()
        (self.home / "private").write_text("local")
        self.git("add", "private")
        self.git("commit", "-m", "unpublished work")
        self.assertEqual(self.save(self.load(), "updated").json()["sync"], "committed")
        self.assertEqual(self.git("--git-dir", str(self.remote), "rev-parse", "archive"), self.base)
        self.assertEqual(self.git("show", "HEAD:memories/MEMORY.md"), "updated")

    def test_failed_push_keeps_local_commit(self):
        self.tracked()
        self.git("--git-dir", str(self.remote), "config", "receive.denyCurrentBranch", "refuse")
        self.git("--git-dir", str(self.remote), "symbolic-ref", "HEAD", "refs/heads/archive")
        self.git("--git-dir", str(self.remote), "config", "core.bare", "false")
        self.assertEqual(self.save(self.load(), "saved").json()["sync"], "committed")
        self.assertEqual(self.git("show", "HEAD:memories/MEMORY.md"), "saved")
        self.assertEqual(self.git("--git-dir", str(self.remote), "rev-parse", "archive"), self.base)
        self.assertEqual(self.load()["text"], "saved")

    def test_untracked_unchanged_or_dirty(self):
        self.tracked()
        for name, path in [("SOUL.md", self.home / "SOUL.md"), ("USER.md", self.path.with_name("USER.md"))]:
            before = self.load(name)
            self.assertEqual(before["text"], "")
            self.assertEqual(self.save(before, name, name).json()["sync"], "local")
            self.assertEqual(path.read_text(), name)
            self.assertEqual(self.save(self.load(name), name, name).json()["sync"], "unchanged")
        self.path.write_text("previous work")
        self.git("add", "memories/MEMORY.md")
        self.assertEqual(self.save(self.load(), "current").json()["sync"], "not_committed")
        self.assertEqual(self.git("show", ":memories/MEMORY.md"), "previous work")
        self.assertEqual(self.git("rev-parse", "HEAD"), self.base)
        self.assertEqual(self.git("ls-files"), "memories/MEMORY.md")

    def test_reject_unauthorized_other_paths_and_links(self):
        previous = self.load()
        self.admitted = False
        self.assertEqual(self.client.get(ROOT + "MEMORY.md").status_code, 401)
        self.assertEqual(self.save(previous, "unauthorized").status_code, 401)
        self.admitted = True
        self.assertEqual(self.client.get(ROOT + "config.yaml").status_code, 404)
        self.assertEqual(self.save(previous, "invalid", "config.yaml").status_code, 404)
        self.assertEqual(self.save(previous, "other", "USER.md").status_code, 409)
        victim = self.home / "other"
        self.path.rename(victim)
        self.path.symlink_to(victim)
        self.assertGreaterEqual(self.client.get(ROOT + "MEMORY.md").status_code, 400)
        self.assertGreaterEqual(self.save(previous, "overwrite").status_code, 400)
        self.path.unlink()
        self.path.hardlink_to(victim)
        self.assertEqual(self.client.get(ROOT + "MEMORY.md").status_code, 403)
        self.assertEqual(self.save(previous, "overwrite").status_code, 403)
        self.assertEqual(victim.read_text(), previous["text"].replace("\r\n", "\n"))

    def test_external_lock_and_failed_replace_leave_original_intact(self):
        import fcntl
        before = self.load()
        with self.path.with_suffix(".md.lock").open("w") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            self.assertGreaterEqual(self.save(before, "busy").status_code, 400)
        with patch.object(os, "replace", side_effect=OSError):
            self.assertGreaterEqual(self.save(before, "disk full").status_code, 400)
        self.assertEqual(self.load(), before)
        self.assertFalse(list(self.path.parent.glob(".MEMORY.md.*")))

    def test_missing_memory_directory_is_empty_until_first_save(self):
        self.path.unlink()
        self.path.parent.rmdir()
        before = self.load("USER.md")
        self.assertEqual(before["text"], "")
        self.assertFalse(self.path.parent.exists())
        self.assertEqual(self.save(before, "first", "USER.md").status_code, 200)
        self.assertEqual(self.load("USER.md")["text"], "first")
