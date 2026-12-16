"""Whole profile documents for the authenticated Android settings screen (POSIX)."""

import fcntl
import hashlib
import os
import secrets
import stat
import subprocess
from contextlib import contextmanager

from fastapi import APIRouter, Depends, HTTPException, Request, Response
from pydantic import BaseModel, ConfigDict


def get_hermes_home():
    from hermes_constants import get_hermes_home as current_home
    return current_home()


def authorize(request: Request, response: Response):
    # The plugin host forwards admission, not the Android bearer credential.
    state = request.state
    if not (getattr(state, "hosted_http_authenticated", None) is True
            or getattr(state, "session", None) is not None
            or getattr(state, "native_http_principal", None) is not None):
        raise HTTPException(401, "Authentication required")
    response.headers["Cache-Control"] = "no-store"


router = APIRouter(dependencies=[Depends(authorize)])
LIMIT = 256 * 1024


class Edit(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    revision: str
    text: str


@contextmanager
def directory(name, *, create=False):
    if name not in ("SOUL.md", "MEMORY.md", "USER.md"):
        raise HTTPException(404, "Unknown document")
    parent = get_hermes_home()
    if name != "SOUL.md":
        parent = parent / "memories"
    try:
        if create and name != "SOUL.md":
            parent.mkdir(mode=0o700, exist_ok=True)
        try:
            fd = os.open(parent, os.O_DIRECTORY | os.O_NOFOLLOW)
        except FileNotFoundError:
            if create or name == "SOUL.md":
                raise
            yield None, parent
            return
        try:
            yield fd, parent
        finally:
            os.close(fd)
    except (OSError, UnicodeError):
        raise HTTPException(409, "Document unavailable") from None


def regular(fd):
    info = os.fstat(fd)
    if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_uid != os.geteuid():
        raise HTTPException(403, "Unsafe file")
    return info


def revision(parent, name, data):
    return hashlib.sha256(os.fsencode(parent / name) + b"\0" + data).hexdigest()


def read(fd, parent, name):
    try:
        raw = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=fd)
    except FileNotFoundError:
        return "", revision(parent, name, b"missing"), 0o600
    with os.fdopen(raw, "rb") as source:
        info = regular(raw)
        data = source.read(LIMIT + 1)
        if len(data) > LIMIT:
            raise HTTPException(413, "Document too large")
        return data.decode(), revision(parent, name, b"file:" + data), info.st_mode & 0o777


@router.get("/files/{name}")
def load(name: str):
    with directory(name) as (fd, parent):
        if fd is None:
            return {"text": "", "revision": revision(parent, name, b"missing")}
        text, version, _ = read(fd, parent, name)
        return {"text": text, "revision": version}


def replace(fd, name, data, mode):
    temp = f".{name}.{secrets.token_hex(12)}"
    raw = os.open(temp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600, dir_fd=fd)
    try:
        with os.fdopen(raw, "wb") as dest:
            dest.write(data)
            dest.flush()
            os.fchmod(raw, mode)
            os.fsync(raw)
        os.replace(temp, name, src_dir_fd=fd, dst_dir_fd=fd)
    finally:
        try:
            os.unlink(temp, dir_fd=fd)
        except FileNotFoundError:
            pass


def sync(parent, name, original, data):
    # Pin the object being sent: a concurrent local commit must not hitch a ride.
    def git(*args, stdin=None):
        return subprocess.run(
            ["git", *args], cwd=parent, input=stdin, capture_output=True, check=True,
            timeout=10, env={**os.environ, "GIT_TERMINAL_PROMPT": "0"},
        ).stdout.decode().strip()

    outcome = "local"
    try:
        path = git("ls-files", "--error-unmatch", "--full-name", "--", name)
        outcome = "not_committed"
        branch = git("symbolic-ref", "--short", "HEAD")
        base = git("rev-parse", "HEAD")
        # Do not fold someone else's edits to this file into the phone's commit.
        git("diff", "--cached", "--quiet", base, "--", name)
        if git("rev-parse", f"{base}:{path}") != git("hash-object", "--stdin", stdin=original):
            return outcome
        expected = git("hash-object", "--stdin", stdin=data)
        git("commit", "--only", "-m", f"Update {name}", "--", name)
        outcome = "committed"
        commit = git("rev-parse", "HEAD")
        if (git("symbolic-ref", "--short", "HEAD") != branch
                or git("show", "-s", "--format=%P", commit) != base
                or git("diff", "--name-only", base, commit) != path
                or git("rev-parse", f"{commit}:{path}") != expected):
            return outcome
        remote = git("config", "--get", f"branch.{branch}.remote")
        ref = git("config", "--get", f"branch.{branch}.merge")
        if remote in ("", ".") or remote.startswith("-") or not ref.startswith("refs/heads/"):
            return outcome
        git("check-ref-format", ref)
        urls = git("remote", "get-url", "--push", "--all", remote).splitlines()
        if len(urls) != 1 or urls[0] != git("remote", "get-url", remote):
            return outcome
        if git("ls-remote", "--refs", remote, ref) != f"{base}\t{ref}":
            return outcome
        git("push", "--no-follow-tags", "--recurse-submodules=no", remote, f"{commit}:{ref}")
        return "pushed"
    except (OSError, subprocess.SubprocessError, UnicodeError):
        return outcome


@router.post("/files/{name}")
def save(name: str, edit: Edit):
    data = edit.text.encode()
    if len(data) > LIMIT:
        raise HTTPException(413, "Document too large")
    with directory(name, create=True) as (fd, parent):
        # Same sibling lock as MemoryStore; never lock the inode being replaced.
        raw = os.open(name + ".lock", os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW | os.O_NONBLOCK, 0o600, dir_fd=fd)
        with os.fdopen(raw, "r+b"):
            regular(raw)
            fcntl.flock(raw, fcntl.LOCK_EX | fcntl.LOCK_NB)
            text, version, mode = read(fd, parent, name)
            if version != edit.revision:
                raise HTTPException(409, "Document changed")
            if text == edit.text:
                return {"revision": version, "sync": "unchanged"}
            replace(fd, name, data, mode)
            result = sync(parent, name, text.encode(), data)
            return {"revision": revision(parent, name, b"file:" + data), "sync": result}
