#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Create a lightweight vX.Y.Z tag and a GitHub Release for fk-chest-checker.

The tool talks to the GitHub REST API with the Python standard library only
(urllib). git is used read-only: worktree/HEAD checks and `git archive` for the
source zip. It never runs `git push`.

Publish flow (7 steps):
  1. local preflight: build.ps1 ModVersion == jar fabric.mod.json version ==
     CHANGELOG.md section; jar exists and sha256 is recorded
  2. git preflight: worktree clean, local HEAD == remote main, token can write
  3. create lightweight tag refs/tags/vX.Y.Z with POST /git/refs; abort if the
     tag already exists (unless --retag)
  4. create a draft release; notes come from the matching CHANGELOG.md section
  5. upload the jar (application/java-archive) and a source zip
     (application/zip, from `git archive HEAD`)
  6. GET /releases/{id}/assets and verify asset names and sizes
  7. PATCH the release to draft=false, then GET /releases/tags/vX.Y.Z and verify

Every failure after the first write rolls back the release/tag created by this
run (a pre-existing draft release is reverted to draft instead of deleted).

Exit codes:
  0    success (or --verify OK)
  1    release failed, rollback completed
  2    preflight failed, no remote writes were made by this run
  3    release failed and rollback was incomplete
  130  interrupted (Ctrl+C); rollback was attempted

Examples:
  python tools/gh_release.py --dry-run
  python tools/gh_release.py --version 0.3.1
  python tools/gh_release.py --version 0.3.1 --verify
  python tools/gh_release.py --version 0.3.1 --verify --verify-download

The token is read from $GITHUB_TOKEN or from --token-file (default:
C:\\Users\\Administrator\\Desktop\\.minecraft\\versions\\1.21.1\\.secrets\\github_token.txt).
It is never printed, echoed, or written to the workspace.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import traceback
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Optional

OWNER = "uranium259"
REPO = "fk-chest-checker"
DEFAULT_BRANCH = "main"
MOD_ID = "fkchestchecker"
MOD_DISPLAY_NAME = "AGOP-Chest-Tracker-Extra"
JAR_PREFIX = "agop-chest-tracker-extra"

DEFAULT_API_BASE = "https://api.github.com"
DEFAULT_UPLOAD_BASE = "https://uploads.github.com"
API_BASE_ENV = "CTE_RELEASE_API_BASE"
UPLOAD_BASE_ENV = "CTE_RELEASE_UPLOAD_BASE"
TOKEN_ENV = "GITHUB_TOKEN"
DEFAULT_TOKEN_FILE = (
    r"C:\Users\Administrator\Desktop\.minecraft\versions\1.21.1\.secrets\github_token.txt"
)

REPO_ROOT = Path(__file__).resolve().parent.parent
BUILD_DIR = REPO_ROOT / "build"
BUILD_PS1 = REPO_ROOT / "build.ps1"
CHANGELOG = REPO_ROOT / "CHANGELOG.md"

VERSION_RE = re.compile(r"^[0-9A-Za-z][0-9A-Za-z._+-]*$")
RETRYABLE_STATUS = {408, 429, 500, 502, 503, 504}
TOTAL_STEPS = 7


# --------------------------------------------------------------------------- errors


class ReleaseError(Exception):
    """A fatal release/API error."""


class PreflightError(ReleaseError):
    """A precondition failed before the first remote write."""


# --------------------------------------------------------------------------- basic log


def log(message: str = "") -> None:
    """Print a line, tolerating narrow Windows console encodings."""
    try:
        print(message, flush=True)
    except UnicodeEncodeError:
        encoding = sys.stdout.encoding or "utf-8"
        print(message.encode(encoding, "replace").decode(encoding, "replace"), flush=True)


def step(index: int, total: int, message: str) -> None:
    log("")
    log("[" + str(index) + "/" + str(total) + "] " + message)


def format_size(size: int) -> str:
    return "{:,} bytes".format(size)


def display_path(path: Path) -> str:
    try:
        return path.resolve().relative_to(REPO_ROOT.resolve()).as_posix()
    except (ValueError, OSError):
        return str(path)


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def cleanup_dir(path: Path) -> None:
    shutil.rmtree(str(path), ignore_errors=True)


def make_temp_dir() -> Path:
    """Create a scratch directory inside git-ignored build/ (system temp may be unwritable)."""
    BUILD_DIR.mkdir(parents=True, exist_ok=True)
    try:
        return Path(tempfile.mkdtemp(prefix=".release-tmp-", dir=str(BUILD_DIR)))
    except OSError:
        fallback = BUILD_DIR / (".release-tmp-" + str(os.getpid()))
        fallback.mkdir(parents=True, exist_ok=True)
        return fallback


# --------------------------------------------------------------------------- git helpers


def run_git(arguments: list, check: bool = True) -> subprocess.CompletedProcess:
    git = shutil.which("git")
    if git is None:
        raise PreflightError("git executable not found in PATH")
    try:
        completed = subprocess.run(
            [git, "-C", str(REPO_ROOT)] + arguments,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
    except OSError as exc:
        raise PreflightError("could not run git: " + str(exc)) from exc
    if check and completed.returncode != 0:
        detail = (completed.stderr or completed.stdout or "").strip()
        raise PreflightError("git " + " ".join(arguments) + " failed: " + detail)
    return completed


def git_head() -> str:
    completed = run_git(["rev-parse", "HEAD"], check=False)
    if completed.returncode != 0:
        detail = (completed.stderr or "").strip()
        raise PreflightError("not a git repository or unborn HEAD: " + detail)
    return completed.stdout.strip()


def check_worktree_clean(allow_dirty: bool) -> None:
    completed = run_git(["status", "--porcelain=v1", "--untracked-files=normal"])
    dirty = completed.stdout.strip()
    if not dirty:
        log("  worktree    : clean")
        return
    if allow_dirty:
        log("  worktree    : DIRTY (allowed by --allow-dirty; intended for --dry-run only)")
        return
    lines = dirty.splitlines()
    preview = "\n".join("    " + line for line in lines[:12])
    if len(lines) > 12:
        preview += "\n    ... (" + str(len(lines) - 12) + " more)"
    raise PreflightError(
        "working tree is not clean; commit or stash the changes before releasing:\n" + preview
    )


# --------------------------------------------------------------------------- local preflight


def normalize_version(value: Optional[str]) -> str:
    if value is None:
        return ""
    text = value.strip()
    if text.startswith("v"):
        text = text[1:]
    return text


def read_build_version() -> str:
    if not BUILD_PS1.is_file():
        raise PreflightError("build.ps1 not found: " + display_path(BUILD_PS1))
    try:
        text = BUILD_PS1.read_text(encoding="utf-8-sig")
    except OSError as exc:
        raise PreflightError("could not read build.ps1: " + str(exc)) from exc
    match = re.search(r"^\s*\$ModVersion\s*=\s*['\"]([^'\"]+)['\"]", text, re.MULTILINE)
    if match is None:
        raise PreflightError("could not find $ModVersion in build.ps1")
    return match.group(1).strip()


def read_changelog_notes(version: str) -> str:
    if not CHANGELOG.is_file():
        raise PreflightError("CHANGELOG.md not found: " + display_path(CHANGELOG))
    try:
        lines = CHANGELOG.read_text(encoding="utf-8").splitlines()
    except OSError as exc:
        raise PreflightError("could not read CHANGELOG.md: " + str(exc)) from exc
    heading = None
    pattern = re.compile(r"^##\s+\[?v?" + re.escape(version) + r"\]?(?=\s|$)")
    for index, line in enumerate(lines):
        if pattern.match(line):
            heading = index
            break
    if heading is None:
        raise PreflightError(
            "CHANGELOG.md has no '## " + version + "' section; add the release notes first"
        )
    notes = []
    for line in lines[heading + 1:]:
        if re.match(r"^#{1,2}\s", line):
            break
        notes.append(line)
    text = "\n".join(notes).strip()
    if not text:
        raise PreflightError("CHANGELOG.md section for " + version + " is empty")
    return text


def read_jar_metadata(jar_path: Path) -> dict:
    try:
        with zipfile.ZipFile(str(jar_path)) as archive:
            names = archive.namelist()
            if "fabric.mod.json" not in names:
                raise PreflightError("jar has no fabric.mod.json: " + display_path(jar_path))
            raw = archive.read("fabric.mod.json")
    except zipfile.BadZipFile as exc:
        raise PreflightError("not a valid jar/zip: " + display_path(jar_path)) from exc
    try:
        return json.loads(raw.decode("utf-8-sig"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise PreflightError("could not parse fabric.mod.json in " + display_path(jar_path)) from exc


def attach_source_zip(plan: "ReleasePlan") -> None:
    """Best-effort source archive built from HEAD through `git archive`."""
    git = shutil.which("git")
    if git is None:
        log("  WARN: git not found; the release will contain the jar only")
        return
    temp_dir = make_temp_dir()
    archive_path = temp_dir / (JAR_PREFIX + "-" + plan.version + "-sources.zip")
    prefix = REPO + "-" + plan.version + "/"
    try:
        completed = subprocess.run(
            [
                git,
                "-C",
                str(REPO_ROOT),
                "archive",
                "--format=zip",
                "--prefix=" + prefix,
                "-o",
                str(archive_path),
                "HEAD",
            ],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
    except OSError as exc:
        cleanup_dir(temp_dir)
        log("  WARN: could not run git archive; the release will contain the jar only: " + str(exc))
        return
    if completed.returncode != 0 or not archive_path.is_file():
        cleanup_dir(temp_dir)
        detail = (completed.stderr or completed.stdout or "").strip().replace("\n", " ")[:300]
        log("  WARN: git archive failed; the release will contain the jar only" + (": " + detail if detail else ""))
        return
    plan.temp_dir = temp_dir
    plan.source_zip = archive_path
    plan.source_size = archive_path.stat().st_size
    plan.source_sha256 = sha256_file(archive_path)
    log("  source zip   : " + display_path(archive_path) + " (" + format_size(plan.source_size) + ")")
    log("  source sha256: " + plan.source_sha256)


@dataclass
class ReleasePlan:
    version: str
    tag: str
    notes: str
    jar_path: Path
    jar_size: int
    jar_sha256: str
    head_sha: str = ""
    remote_main_sha: str = ""
    source_zip: Optional[Path] = None
    source_size: int = 0
    source_sha256: str = ""
    temp_dir: Optional[Path] = None


def local_preflight(args: argparse.Namespace) -> ReleasePlan:
    build_version = read_build_version()
    requested = normalize_version(args.version)
    if requested and requested != build_version:
        raise PreflightError(
            "--version " + requested + " does not match build.ps1 $ModVersion " + build_version
            + "; bump the version and rebuild first"
        )
    version = build_version
    if not VERSION_RE.match(version):
        raise PreflightError("unsupported version string in build.ps1: " + repr(version))
    tag = "v" + version
    notes = read_changelog_notes(version)
    jar_path = BUILD_DIR / (JAR_PREFIX + "-" + version + ".jar")
    if not jar_path.is_file():
        raise PreflightError(
            "built jar not found: " + display_path(jar_path) + " (run build.ps1 first)"
        )
    metadata = read_jar_metadata(jar_path)
    jar_version = str(metadata.get("version", ""))
    if jar_version != version:
        raise PreflightError(
            "jar fabric.mod.json version is " + repr(jar_version) + " but build.ps1 says "
            + version + " (rebuild the jar)"
        )
    if metadata.get("id") != MOD_ID:
        log("  WARN: jar fabric.mod.json id is " + repr(metadata.get("id")) + ", expected " + repr(MOD_ID))
    jar_size = jar_path.stat().st_size
    jar_sha256 = sha256_file(jar_path)
    plan = ReleasePlan(
        version=version,
        tag=tag,
        notes=notes,
        jar_path=jar_path,
        jar_size=jar_size,
        jar_sha256=jar_sha256,
    )
    log("  version      : " + version + " (build.ps1 = fabric.mod.json = CHANGELOG.md)")
    log("  changelog    : " + str(len(notes.splitlines())) + " lines from CHANGELOG.md")
    log("  jar          : " + display_path(jar_path) + " (" + format_size(jar_size) + ")")
    log("  jar sha256   : " + jar_sha256)
    if args.skip_source_zip:
        log("  source zip   : skipped (--skip-source-zip)")
    else:
        attach_source_zip(plan)
    return plan


def expected_assets(plan: ReleasePlan) -> list:
    assets = [(plan.jar_path, plan.jar_path.name, "application/java-archive")]
    if plan.source_zip is not None:
        assets.append((plan.source_zip, plan.source_zip.name, "application/zip"))
    return assets


def build_release_body(plan: ReleasePlan) -> str:
    lines = [plan.notes.strip(), "", "---", "", "**Assets**", ""]
    lines.append(
        "- `" + plan.jar_path.name + "` - " + format_size(plan.jar_size)
        + " - SHA-256 `" + plan.jar_sha256 + "`"
    )
    if plan.source_zip is not None:
        lines.append(
            "- `" + plan.source_zip.name + "` - " + format_size(plan.source_size)
            + " - SHA-256 `" + plan.source_sha256 + "`"
        )
    lines += ["", "Built with `build.ps1` (Minecraft 1.21.1 / Fabric, Java 21)."]
    return "\n".join(lines).strip() + "\n"


# --------------------------------------------------------------------------- token


def resolve_token(args: argparse.Namespace) -> str:
    env_token = os.environ.get(TOKEN_ENV, "").strip()
    if env_token:
        return env_token
    token_path = Path(args.token_file or DEFAULT_TOKEN_FILE).expanduser()
    if not token_path.is_file():
        raise PreflightError(
            "GitHub token not found: " + str(token_path)
            + " (set " + TOKEN_ENV + " or pass --token-file)"
        )
    try:
        token = token_path.read_text(encoding="utf-8-sig").strip()
    except OSError as exc:
        raise PreflightError("could not read GitHub token file: " + str(exc)) from exc
    if not token:
        raise PreflightError("GitHub token file is empty: " + str(token_path))
    return token


# --------------------------------------------------------------------------- GitHub client


class GitHubClient:
    def __init__(
        self,
        token: str,
        *,
        api_base: str,
        upload_base: str,
        dry_run: bool = False,
        retries: int = 3,
        timeout: float = 120.0,
    ) -> None:
        self._token = token
        self.api_base = api_base.rstrip("/")
        self.upload_base = upload_base.rstrip("/")
        self.dry_run = dry_run
        self.retries = max(1, retries)
        self.timeout = timeout

    # -- low level ---------------------------------------------------------

    def _base_headers(self) -> dict:
        return {
            "Authorization": "Bearer " + self._token,
            "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28",
            "User-Agent": "fk-chest-checker-release/1.0",
        }

    def _redact(self, text: str) -> str:
        if self._token:
            return text.replace(self._token, "<redacted>")
        return text

    def _describe_http_error(self, method: str, url: str, status: int, raw: bytes) -> str:
        text = raw.decode("utf-8", "replace").strip()
        message = ""
        try:
            payload = json.loads(text)
            if isinstance(payload, dict):
                message = str(payload.get("message") or "")
                if payload.get("errors"):
                    message += " " + json.dumps(payload["errors"], ensure_ascii=True)[:600]
        except (json.JSONDecodeError, UnicodeDecodeError):
            message = text[:800]
        if not message:
            message = text[:800]
        hints = {
            401: "check the token value/expiry",
            403: "token needs Contents: Read and write for this repository",
            404: "repository/ref/release not found, or the token cannot see it",
            422: "validation failed (a tag or asset with that name may already exist)",
            429: "API rate limit reached; wait and retry",
        }
        hint = hints.get(status)
        text_out = "GitHub API " + method + " " + url + " -> HTTP " + str(status) + ": " + message
        if hint:
            text_out += " [" + hint + "]"
        return self._redact(text_out)

    def _decode_body(self, raw: bytes) -> object:
        if not raw:
            return None
        try:
            return json.loads(raw.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise ReleaseError("GitHub returned a non-JSON response: " + raw[:300].decode("utf-8", "replace")) from exc

    def _send_once(self, method: str, url: str, data: Optional[bytes], headers: dict, timeout: float):
        request = urllib.request.Request(url, data=data, headers=headers, method=method)
        with urllib.request.urlopen(request, timeout=timeout) as response:
            status = response.status
            raw = response.read()
            return status, raw

    def request(
        self,
        method: str,
        url: str,
        *,
        json_body: Optional[dict] = None,
        raw_body: Optional[bytes] = None,
        content_type: Optional[str] = None,
        allow_404: bool = False,
        timeout: Optional[float] = None,
    ):
        method = method.upper()
        if self.dry_run and method != "GET":
            self._log_dry_run_write(method, url, json_body, raw_body, content_type)
            return self._synthetic_response(method, url, json_body, raw_body)

        headers = self._base_headers()
        data = None
        if json_body is not None:
            data = json.dumps(json_body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
        elif raw_body is not None:
            data = raw_body
            headers["Content-Type"] = content_type or "application/octet-stream"
            headers["Content-Length"] = str(len(data))

        request_timeout = timeout if timeout is not None else self.timeout
        last_error = ""
        for attempt in range(1, self.retries + 1):
            retry_after = None
            try:
                status, raw = self._send_once(method, url, data, headers, request_timeout)
                if not 200 <= status < 300:
                    raise ReleaseError(
                        self._describe_http_error(method, url, status, raw)
                    )
                return self._decode_body(raw)
            except urllib.error.HTTPError as exc:
                status = exc.code
                try:
                    raw = exc.read()
                except OSError:
                    raw = b""
                if status == 404 and allow_404:
                    return None
                if status in RETRYABLE_STATUS and attempt < self.retries:
                    retry_after = self._retry_after_seconds(exc)
                    delay = retry_after if retry_after is not None else min(1.5 * attempt, 10.0)
                    log("  WARN: HTTP " + str(status) + " from " + method + " " + url
                        + "; retry " + str(attempt) + "/" + str(self.retries - 1)
                        + " in " + format(delay, ".1f") + "s")
                    time.sleep(delay)
                    continue
                raise ReleaseError(
                    self._describe_http_error(method, url, status, raw)
                ) from exc
            except (urllib.error.URLError, TimeoutError, OSError) as exc:
                last_error = self._redact(str(exc))
                if attempt < self.retries:
                    delay = min(1.5 * attempt, 10.0)
                    log("  WARN: network error from " + method + " " + url + " (" + last_error
                        + "); retry " + str(attempt) + "/" + str(self.retries - 1)
                        + " in " + format(delay, ".1f") + "s")
                    time.sleep(delay)
                    continue
                raise ReleaseError(
                    "network error calling " + method + " " + url + ": " + last_error
                ) from exc
        raise ReleaseError("request failed after retries: " + method + " " + url + " (" + last_error + ")")

    @staticmethod
    def _retry_after_seconds(exc: urllib.error.HTTPError) -> Optional[float]:
        value = None
        try:
            value = exc.headers.get("Retry-After") if exc.headers else None
        except (AttributeError, TypeError):
            value = None
        if value is None:
            return None
        try:
            seconds = float(value)
        except (TypeError, ValueError):
            return None
        return min(max(seconds, 0.0), 30.0)

    def _log_dry_run_write(self, method, url, json_body, raw_body, content_type) -> None:
        log("  [dry-run] " + method + " " + url)
        if json_body is not None:
            summary = dict(json_body)
            if "body" in summary:
                summary["body"] = "<" + str(len(str(summary["body"]))) + " chars>"
            log("            payload: " + json.dumps(summary, ensure_ascii=True, sort_keys=True))
        if raw_body is not None:
            log("            body: " + format_size(len(raw_body)) + " (Content-Type: " + str(content_type) + ")")

    @staticmethod
    def _synthetic_response(method, url, json_body, raw_body):
        if method == "DELETE":
            return None
        if method == "POST" and "/git/refs" in url:
            return {"ref": (json_body or {}).get("ref"), "object": {"sha": (json_body or {}).get("sha"), "type": "commit"}}
        if method == "POST" and "/assets" in url:
            name = ""
            query = urllib.parse.urlparse(url).query
            values = urllib.parse.parse_qs(query).get("name", [])
            if values:
                name = values[0]
            return {"id": 1000, "name": name, "size": len(raw_body or b"")}
        if method == "POST" and url.split("?")[0].endswith("/releases"):
            return {"id": 1, "tag_name": (json_body or {}).get("tag_name"), "draft": True}
        if method == "PATCH":
            return {"id": 1, "draft": (json_body or {}).get("draft")}
        return {}

    # -- endpoint helpers --------------------------------------------------

    def _repo_url(self, path: str = "") -> str:
        return self.api_base + "/repos/" + OWNER + "/" + REPO + path

    def get_repo(self) -> dict:
        return self.request("GET", self._repo_url())

    def get_ref(self, ref: str) -> Optional[dict]:
        url = self._repo_url("/git/ref/" + urllib.parse.quote(ref, safe="/"))
        return self.request("GET", url, allow_404=True)

    def create_tag_ref(self, tag: str, sha: str):
        url = self._repo_url("/git/refs")
        return self.request(
            "POST", url, json_body={"ref": "refs/tags/" + tag, "sha": sha}
        )

    def delete_ref(self, ref: str):
        url = self._repo_url("/git/refs/" + urllib.parse.quote(ref, safe="/"))
        return self.request("DELETE", url, allow_404=True)

    def get_release_by_tag(self, tag: str) -> Optional[dict]:
        url = self._repo_url("/releases/tags/" + urllib.parse.quote(tag, safe=""))
        return self.request("GET", url, allow_404=True)

    def create_release(self, payload: dict) -> dict:
        return self.request("POST", self._repo_url("/releases"), json_body=payload)

    def patch_release(self, release_id, payload: dict) -> dict:
        url = self._repo_url("/releases/" + str(release_id))
        return self.request("PATCH", url, json_body=payload)

    def delete_release(self, release_id):
        url = self._repo_url("/releases/" + str(release_id))
        return self.request("DELETE", url, allow_404=True)

    def list_assets(self, release_id) -> list:
        url = self._repo_url("/releases/" + str(release_id) + "/assets?per_page=100")
        response = self.request("GET", url)
        return response if isinstance(response, list) else []

    def upload_asset(self, release_id, name: str, path: Path, content_type: str) -> dict:
        url = (
            self.upload_base + "/repos/" + OWNER + "/" + REPO + "/releases/"
            + str(release_id) + "/assets?name=" + urllib.parse.quote(name, safe="")
        )
        return self.request(
            "POST", url, raw_body=path.read_bytes(), content_type=content_type
        )

    def delete_asset(self, asset_id):
        url = self.api_base + "/releases/assets/" + str(asset_id)
        return self.request("DELETE", url, allow_404=True)


# --------------------------------------------------------------------------- verification


def sha256_url(url: str) -> str:
    request = urllib.request.Request(
        url, headers={"User-Agent": "fk-chest-checker-release-verify/1.0"}
    )
    digest = hashlib.sha256()
    try:
        with urllib.request.urlopen(request, timeout=120) as response:
            for chunk in iter(lambda: response.read(64 * 1024), b""):
                digest.update(chunk)
    except (urllib.error.URLError, OSError) as exc:
        raise ReleaseError("could not download an asset for hash verification: " + str(exc)) from exc
    return digest.hexdigest()


def verify_uploaded_assets(gh: GitHubClient, plan: ReleasePlan, release_id) -> None:
    expected = {name: path.stat().st_size for path, name, _ in expected_assets(plan)}
    last_problem = ""
    for attempt in range(1, 7):
        assets = gh.list_assets(release_id)
        by_name = {asset.get("name"): asset for asset in assets if asset.get("name")}
        problems = []
        for name, size in expected.items():
            asset = by_name.get(name)
            if asset is None:
                problems.append(name + " is missing")
            elif asset.get("size") != size:
                problems.append(
                    name + " size is " + str(asset.get("size")) + ", expected " + str(size)
                )
        if not problems:
            for name, size in expected.items():
                log("  asset OK: " + name + " (" + format_size(size) + ")")
            return
        last_problem = "; ".join(problems)
        if attempt < 6:
            log("  assets not visible yet (" + last_problem + "); retrying")
            time.sleep(min(1.5 * attempt, 5.0))
    raise ReleaseError("release assets did not appear correctly: " + last_problem)


def verify_release_state(
    gh: GitHubClient,
    plan: ReleasePlan,
    *,
    require_published: bool,
    strict_tag_sha: bool,
    verify_download: bool = False,
) -> dict:
    ref = gh.get_ref("tags/" + plan.tag)
    if ref is None:
        raise ReleaseError("tag refs/tags/" + plan.tag + " not found")
    ref_object = ref.get("object") or {}
    tag_sha = str(ref_object.get("sha") or "")
    if ref_object.get("type") and ref_object.get("type") != "commit":
        log("  note: tag object type is '" + str(ref_object.get("type")) + "' (expected lightweight 'commit')")
    if strict_tag_sha and plan.head_sha and tag_sha.lower() != plan.head_sha.lower():
        raise ReleaseError(
            "tag " + plan.tag + " points to " + tag_sha[:12] + ", expected HEAD " + plan.head_sha[:12]
        )
    if not strict_tag_sha and plan.head_sha and tag_sha.lower() != plan.head_sha.lower():
        log("  note: tag points to " + tag_sha[:12] + ", local HEAD is " + plan.head_sha[:12]
            + " (fine if HEAD moved after the release)")

    release = gh.get_release_by_tag(plan.tag)
    if release is None:
        raise ReleaseError("release for tag " + plan.tag + " not found")
    release_id = release.get("id")
    if require_published and release.get("draft"):
        raise ReleaseError("release #" + str(release_id) + " is still a draft")
    if release.get("tag_name") and release.get("tag_name") != plan.tag:
        raise ReleaseError(
            "release #" + str(release_id) + " tag_name is " + repr(release.get("tag_name"))
            + ", expected " + plan.tag
        )

    expected = expected_assets(plan)
    expected_names = [name for _, name, _ in expected]
    assets = gh.list_assets(release_id)
    by_name = {}
    for asset in assets:
        name = asset.get("name")
        if not name:
            continue
        if name in by_name:
            raise ReleaseError("release #" + str(release_id) + " has duplicate asset name: " + name)
        by_name[name] = asset
    missing = [name for name in expected_names if name not in by_name]
    if missing:
        raise ReleaseError("release #" + str(release_id) + " is missing assets: " + ", ".join(missing))
    extra = [name for name in by_name if name not in expected_names]
    if extra:
        log("  note: extra assets not managed by this tool: " + ", ".join(sorted(extra)))

    for path, name, content_type in expected:
        asset = by_name[name]
        expected_size = path.stat().st_size
        actual_size = asset.get("size")
        if actual_size != expected_size:
            raise ReleaseError(
                "asset " + name + " size is " + str(actual_size) + ", expected " + str(expected_size)
            )
        actual_sha = sha256_file(path)
        digest = str(asset.get("digest") or "").strip()
        if digest.lower().startswith("sha256:"):
            remote_sha = digest.split(":", 1)[1].strip().lower()
            if remote_sha != actual_sha.lower():
                raise ReleaseError("asset " + name + " SHA-256 digest does not match the local file")
            digest_status = "sha256 digest OK"
        elif verify_download and asset.get("browser_download_url"):
            remote_sha = sha256_url(str(asset["browser_download_url"]))
            if remote_sha != actual_sha.lower():
                raise ReleaseError("asset " + name + " downloaded SHA-256 does not match the local file")
            digest_status = "downloaded hash OK"
        else:
            digest_status = "size OK (no digest returned by API)"
        asset_type = str(asset.get("content_type") or "")
        if asset_type and asset_type != content_type:
            log("  note: asset " + name + " content_type is " + asset_type + ", expected " + content_type)
        log("  asset OK: " + name + " (" + format_size(expected_size) + ", " + digest_status + ")")

    log("  tag        : " + plan.tag + " -> " + tag_sha[:12])
    log("  release    : #" + str(release_id) + " draft=" + str(bool(release.get("draft")))
        + " " + str(release.get("html_url") or ""))
    return release


def verify_published(gh: GitHubClient, plan: ReleasePlan) -> dict:
    last_error = ""
    for attempt in range(1, 6):
        try:
            return verify_release_state(
                gh, plan, require_published=True, strict_tag_sha=True
            )
        except ReleaseError as exc:
            last_error = str(exc)
            if attempt < 5:
                log("  verification not ready yet (" + last_error + "); retrying")
                time.sleep(2.0)
    raise ReleaseError("post-publish verification failed: " + last_error)


# --------------------------------------------------------------------------- transaction / rollback


class ReleaseTransaction:
    def __init__(self, gh: GitHubClient, plan: ReleasePlan) -> None:
        self.gh = gh
        self.plan = plan
        self.tag_previous_sha = ""
        self.tag_created = False
        self.release_id = None
        self.release_created = False
        self.release_published = False
        self.uploaded_asset_ids = []
        self.replaced_asset_names = []

    def rollback(self) -> list:
        if self.gh.dry_run:
            log("  [dry-run] no remote writes were made; nothing to roll back.")
            return []
        problems = []

        if self.release_created and self.release_id is not None:
            try:
                self.gh.delete_release(self.release_id)
                log("  rollback: deleted release #" + str(self.release_id))
            except ReleaseError as exc:
                problems.append("delete release #" + str(self.release_id) + ": " + str(exc))
        elif self.release_id is not None:
            if self.release_published:
                try:
                    self.gh.patch_release(self.release_id, {"draft": True})
                    log("  rollback: release #" + str(self.release_id) + " reverted to draft")
                except ReleaseError as exc:
                    problems.append("revert release #" + str(self.release_id) + " to draft: " + str(exc))
            for asset_id in reversed(self.uploaded_asset_ids):
                if asset_id is None:
                    continue
                try:
                    self.gh.delete_asset(asset_id)
                    log("  rollback: deleted asset #" + str(asset_id))
                except ReleaseError as exc:
                    problems.append("delete asset #" + str(asset_id) + ": " + str(exc))
            if self.replaced_asset_names:
                log("  rollback: note: pre-existing draft assets replaced in this run cannot be restored: "
                    + ", ".join(self.replaced_asset_names))

        if self.tag_created or self.tag_previous_sha:
            try:
                current = self.gh.get_ref("tags/" + self.plan.tag)
                current_sha = str(((current or {}).get("object") or {}).get("sha") or "")
                if self.tag_previous_sha:
                    if current_sha.lower() != self.tag_previous_sha.lower():
                        if current is not None:
                            self.gh.delete_ref("tags/" + self.plan.tag)
                        self.gh.create_tag_ref(self.plan.tag, self.tag_previous_sha)
                        log("  rollback: restored tag " + self.plan.tag + " -> "
                            + self.tag_previous_sha[:12])
                else:
                    if current is not None:
                        self.gh.delete_ref("tags/" + self.plan.tag)
                        log("  rollback: deleted tag " + self.plan.tag)
            except ReleaseError as exc:
                problems.append("restore tag " + self.plan.tag + ": " + str(exc))

        if self.release_published and self.release_created and not problems:
            log("  rollback: note: the release had already been published before the failure; it was deleted.")
        return problems


# --------------------------------------------------------------------------- commands


def build_client(args: argparse.Namespace, dry_run: bool) -> GitHubClient:
    token = resolve_token(args)
    return GitHubClient(
        token,
        api_base=args.api_base,
        upload_base=args.upload_base,
        dry_run=dry_run,
        retries=args.retries,
        timeout=args.timeout,
    )


def client_preflight(gh: GitHubClient, plan: ReleasePlan, allow_dirty: bool) -> None:
    if shutil.which("git") is None:
        raise PreflightError("git executable not found in PATH (required for worktree and HEAD checks)")
    repo = gh.get_repo()
    full_name = str(repo.get("full_name") or "")
    if full_name.lower() != (OWNER + "/" + REPO).lower():
        raise PreflightError("unexpected repository: " + repr(full_name))
    default_branch = str(repo.get("default_branch") or "")
    if default_branch != DEFAULT_BRANCH:
        raise PreflightError(
            "repository default branch is " + repr(default_branch) + ", expected " + DEFAULT_BRANCH
        )
    permissions = repo.get("permissions") or {}
    if "push" in permissions and not permissions.get("push"):
        raise PreflightError(
            "the token has no write access to " + full_name
            + "; it needs Contents: Read and write (fine-grained) or the repo scope (classic)"
        )
    check_worktree_clean(allow_dirty)
    head_sha = git_head()
    if not head_sha:
        raise PreflightError("could not read local HEAD")
    plan.head_sha = head_sha
    ref = gh.get_ref("heads/" + DEFAULT_BRANCH)
    if ref is None:
        raise PreflightError("remote branch " + DEFAULT_BRANCH + " not found")
    remote_sha = str(((ref.get("object") or {}).get("sha")) or "").lower()
    plan.remote_main_sha = remote_sha
    if not remote_sha:
        raise PreflightError("remote branch " + DEFAULT_BRANCH + " has no object sha")
    log("  repository  : " + full_name + " (default branch: " + default_branch + ")")
    log("  token       : push permission OK")
    log("  local HEAD  : " + head_sha)
    log("  remote main : " + remote_sha)
    if remote_sha != head_sha.lower():
        raise PreflightError(
            "local HEAD (" + head_sha[:12] + ") does not match origin/" + DEFAULT_BRANCH
            + " (" + remote_sha[:12] + "); push the release commit first so the tag points at the published HEAD"
        )
    log("  HEAD matches origin/" + DEFAULT_BRANCH)


def command_release(args: argparse.Namespace) -> int:
    plan: Optional[ReleasePlan] = None
    transaction: Optional[ReleaseTransaction] = None
    try:
        step(1, TOTAL_STEPS, "Preflight: version, jar, CHANGELOG.md")
        plan = local_preflight(args)
        gh = build_client(args, dry_run=args.dry_run)
        transaction = ReleaseTransaction(gh, plan)

        step(2, TOTAL_STEPS, "Preflight: git worktree, remote main, GitHub access")
        client_preflight(gh, plan, args.allow_dirty)
        if not plan.head_sha:
            raise PreflightError("HEAD sha is not known after the git preflight")

        step(3, TOTAL_STEPS, "Tag: create lightweight refs/tags/" + plan.tag)
        existing_release = gh.get_release_by_tag(plan.tag)
        if existing_release is not None and not existing_release.get("draft"):
            raise PreflightError(
                "release for " + plan.tag + " already exists and is published; use --verify instead"
            )
        existing_tag = gh.get_ref("tags/" + plan.tag)
        if existing_tag is not None:
            old_sha = str(((existing_tag.get("object") or {}).get("sha")) or "")
            if not args.retag:
                raise PreflightError(
                    "tag " + plan.tag + " already exists at " + old_sha[:12]
                    + "; aborting (use --retag only if the tag really must move to HEAD)"
                )
            transaction.tag_previous_sha = old_sha
            log("  --retag: existing tag -> " + old_sha[:12] + "; deleting it before re-creating at HEAD")
            gh.delete_ref("tags/" + plan.tag)
        else:
            log("  tag " + plan.tag + " does not exist yet")
        if gh.dry_run:
            gh.create_tag_ref(plan.tag, plan.head_sha)
            transaction.tag_created = True
            log("  target commit: " + plan.head_sha)
        else:
            try:
                gh.create_tag_ref(plan.tag, plan.head_sha)
            except ReleaseError:
                current = gh.get_ref("tags/" + plan.tag)
                current_sha = str(((current or {}).get("object") or {}).get("sha") or "")
                if current_sha.lower() != plan.head_sha.lower():
                    raise
                log("  note: tag exists at HEAD after a failed POST; continuing")
            transaction.tag_created = True
            log("  created tag refs/tags/" + plan.tag + " -> " + plan.head_sha[:12])

        step(4, TOTAL_STEPS, "Release: create or reuse a draft release")
        release_name = args.name or (MOD_DISPLAY_NAME + " " + plan.tag)
        body = build_release_body(plan)
        if existing_release is not None and existing_release.get("draft"):
            transaction.release_id = existing_release.get("id")
            log("  reusing draft release #" + str(transaction.release_id))
            gh.patch_release(
                transaction.release_id,
                {"name": release_name, "body": body, "draft": True},
            )
        else:
            payload = {
                "tag_name": plan.tag,
                "name": release_name,
                "body": body,
                "draft": True,
                "prerelease": False,
                "generate_release_notes": False,
            }
            if gh.dry_run:
                response = gh.create_release(payload)
            else:
                try:
                    response = gh.create_release(payload)
                except ReleaseError:
                    current = gh.get_release_by_tag(plan.tag)
                    if current is None or not current.get("draft"):
                        raise
                    response = current
                    log("  note: draft release appeared after a failed POST; adopting it")
            transaction.release_id = response.get("id")
            transaction.release_created = True
            log("  draft release #" + str(transaction.release_id) + " created"
                + " (notes: " + str(len(plan.notes.splitlines())) + " lines from CHANGELOG.md)")

        step(5, TOTAL_STEPS, "Assets: upload jar and source zip")
        existing_assets = {}
        if not gh.dry_run:
            for asset in gh.list_assets(transaction.release_id):
                name = asset.get("name")
                if name:
                    existing_assets[name] = asset
        for path, name, content_type in expected_assets(plan):
            size = path.stat().st_size
            previous = existing_assets.get(name)
            if previous is not None:
                log("  replacing existing asset " + name + " (#" + str(previous.get("id")) + ")")
                gh.delete_asset(previous.get("id"))
                transaction.replaced_asset_names.append(name)
            log("  uploading " + name + " (" + format_size(size) + ", " + content_type + ")")
            try:
                response = gh.upload_asset(transaction.release_id, name, path, content_type)
            except ReleaseError:
                if gh.dry_run:
                    raise
                found = [
                    asset for asset in gh.list_assets(transaction.release_id)
                    if asset.get("name") == name and asset.get("size") == size
                ]
                if not found:
                    raise
                response = found[0]
                log("  note: asset exists after a failed upload; adopting it")
            transaction.uploaded_asset_ids.append(response.get("id"))

        step(6, TOTAL_STEPS, "Verify: GET release assets and check names/sizes")
        if gh.dry_run:
            log("  [dry-run] would GET /releases/" + str(transaction.release_id)
                + "/assets and verify: " + ", ".join(name for _, name, _ in expected_assets(plan)))
        else:
            verify_uploaded_assets(gh, plan, transaction.release_id)

        step(7, TOTAL_STEPS, "Publish: PATCH draft=false, then GET /releases/tags/" + plan.tag)
        gh.patch_release(transaction.release_id, {"draft": False})
        transaction.release_published = True
        release = None
        if gh.dry_run:
            log("  [dry-run] would GET /releases/tags/" + plan.tag
                + " and verify draft=false and asset names/sizes")
        else:
            release = verify_published(gh, plan)

        release_url = (
            "https://github.com/" + OWNER + "/" + REPO + "/releases/tag/" + plan.tag
        )
        if release is not None and release.get("html_url"):
            release_url = str(release["html_url"])
        log("")
        if gh.dry_run:
            log("RELEASE PLAN OK (dry-run: no tag/release/asset writes were sent)")
        else:
            log("RELEASE OK")
        log("  tag        : " + plan.tag + " -> " + plan.head_sha[:12])
        log("  release    : " + release_url)
        for path, name, _ in expected_assets(plan):
            log("  asset      : " + name + " (" + format_size(path.stat().st_size)
                + ") sha256=" + sha256_file(path))
        return 0

    except PreflightError as exc:
        log("")
        log("PREFLIGHT FAILED (no release/tag writes were performed by this run):")
        log("  " + str(exc))
        return 2
    except ReleaseError as exc:
        log("")
        log("RELEASE FAILED: " + str(exc))
        problems = transaction.rollback() if transaction is not None else []
        if problems:
            log("  ROLLBACK INCOMPLETE:")
            for problem in problems:
                log("    - " + problem)
            log("  Inspect the repository manually before retrying.")
            return 3
        log("  rollback completed.")
        return 1
    except KeyboardInterrupt:
        log("")
        log("INTERRUPTED (Ctrl+C)")
        problems = transaction.rollback() if transaction is not None else []
        if problems:
            log("  ROLLBACK INCOMPLETE:")
            for problem in problems:
                log("    - " + problem)
            return 3
        return 130
    except Exception as exc:  # noqa: BLE001 - unexpected bug: still try to roll back
        log("")
        log("UNEXPECTED ERROR: " + repr(exc))
        traceback.print_exc()
        problems = transaction.rollback() if transaction is not None else []
        if problems:
            log("  ROLLBACK INCOMPLETE:")
            for problem in problems:
                log("    - " + problem)
            return 3
        return 1
    finally:
        if plan is not None and plan.temp_dir is not None:
            cleanup_dir(plan.temp_dir)


def command_verify(args: argparse.Namespace) -> int:
    plan: Optional[ReleasePlan] = None
    try:
        step(1, 2, "Preflight: version, jar, CHANGELOG.md")
        plan = local_preflight(args)
        gh = build_client(args, dry_run=False)

        step(2, 2, "Verify: published release /releases/tags/" + plan.tag)
        if shutil.which("git") is not None:
            try:
                plan.head_sha = git_head()
            except PreflightError:
                plan.head_sha = ""
        release = verify_release_state(
            gh,
            plan,
            require_published=True,
            strict_tag_sha=False,
            verify_download=args.verify_download,
        )
        log("")
        log("VERIFY OK: " + plan.tag + " " + str(release.get("html_url") or ""))
        return 0
    except PreflightError as exc:
        log("")
        log("PREFLIGHT FAILED: " + str(exc))
        return 2
    except ReleaseError as exc:
        log("")
        log("VERIFY FAILED: " + str(exc))
        return 1
    finally:
        if plan is not None and plan.temp_dir is not None:
            cleanup_dir(plan.temp_dir)


# --------------------------------------------------------------------------- CLI


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description=(
            "Create a lightweight vX.Y.Z tag and a GitHub release for "
            + OWNER + "/" + REPO + "."
        ),
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=(
            "Exit codes:\n"
            "  0    success / verify OK\n"
            "  1    release failed, rollback completed\n"
            "  2    preflight failed, no remote writes were made\n"
            "  3    release failed and rollback was incomplete\n"
            "  130  interrupted\n"
            "\n"
            "Examples:\n"
            "  python tools/gh_release.py --dry-run\n"
            "  python tools/gh_release.py --version 0.3.1\n"
            "  python tools/gh_release.py --version 0.3.1 --verify\n"
            "  python tools/gh_release.py --version 0.3.1 --verify --verify-download\n"
        ),
    )
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument(
        "--dry-run",
        action="store_true",
        help="print every planned request; perform read-only GETs but no writes",
    )
    mode.add_argument(
        "--verify",
        action="store_true",
        help="read-only check of an already published tag/release/assets",
    )
    parser.add_argument(
        "--version",
        default=None,
        help="version to release, e.g. 0.3.1 (default: $ModVersion from build.ps1)",
    )
    parser.add_argument(
        "--retag",
        action="store_true",
        help="move an existing lightweight tag to HEAD instead of aborting (dangerous)",
    )
    parser.add_argument(
        "--skip-source-zip",
        action="store_true",
        help="do not build/attach the git archive source zip",
    )
    parser.add_argument(
        "--allow-dirty",
        action="store_true",
        help="allow a dirty worktree; only valid together with --dry-run",
    )
    parser.add_argument(
        "--verify-download",
        action="store_true",
        help="with --verify: download assets and compare SHA-256 (public repo only)",
    )
    parser.add_argument(
        "--name",
        default=None,
        help="release title (default: '<mod display name> <tag>')",
    )
    parser.add_argument(
        "--token-file",
        default=None,
        help="path to a file containing a GitHub token (default: " + DEFAULT_TOKEN_FILE + ")",
    )
    parser.add_argument(
        "--api-base",
        default=None,
        help="override the API base URL (default: env " + API_BASE_ENV + " or " + DEFAULT_API_BASE + ")",
    )
    parser.add_argument(
        "--upload-base",
        default=None,
        help="override the uploads base URL (default: env " + UPLOAD_BASE_ENV + " or " + DEFAULT_UPLOAD_BASE + ")",
    )
    parser.add_argument("--timeout", type=float, default=120.0, help="per-request timeout in seconds")
    parser.add_argument("--retries", type=int, default=3, help="attempts for retryable HTTP/network errors")
    return parser


def main(argv: Optional[list] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if args.allow_dirty and not args.dry_run:
        parser.error("--allow-dirty is only supported together with --dry-run")
    if args.retries < 1:
        parser.error("--retries must be at least 1")
    args.api_base = (
        args.api_base or os.environ.get(API_BASE_ENV, "") or DEFAULT_API_BASE
    ).rstrip("/")
    args.upload_base = (
        args.upload_base or os.environ.get(UPLOAD_BASE_ENV, "") or DEFAULT_UPLOAD_BASE
    ).rstrip("/")
    if args.verify:
        return command_verify(args)
    return command_release(args)


if __name__ == "__main__":
    sys.exit(main())
