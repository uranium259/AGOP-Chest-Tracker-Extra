"""Publish the working tree to GitHub as a commit via the REST API.

GitHub's git-over-HTTPS endpoint is effectively unreachable from this machine
(clone/push time out), while api.github.com works. This tool builds the tree
with the Git data API, creates a commit on top of the current main, and moves
the ref. Each call represents one logical change.

Usage:
  python gh_publish.py "commit message"
"""
import base64
import datetime
import json
import os
import sys

import urllib.request

WORKSPACE = r"C:\Users\Administrator\Desktop\CTE"
REPO_DIR = os.path.join(WORKSPACE, "fk-chest-checker")
TOKEN_FILE = r"C:\Users\Administrator\Desktop\.minecraft\versions\1.21.1\.secrets\github_token.txt"
API = "https://api.github.com/repos/uranium259/fk-chest-checker"
NAME = "uranium259"
EMAIL = "uranium259@users.noreply.github.com"
IGNORE_DIRS = {".git", "build", "run", "test-server", "test-client", "logs", "__pycache__", "reference",
               "crash-reports", "screenshots", "downloads", ".secrets", ".idea", ".vscode"}
IGNORE_FILES = {"Thumbs.db", ".DS_Store"}


def token():
    with open(TOKEN_FILE, "r", encoding="utf-8") as f:
        return f.read().strip()


def request(method, url, payload=None):
    data = None
    headers = {
        "Authorization": "Bearer " + token(),
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "fk-chest-checker-publisher",
    }
    if payload is not None:
        data = json.dumps(payload).encode("utf-8")
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=60) as resp:
        return json.loads(resp.read().decode("utf-8"))


def create_blob(content: bytes):
    return request("POST", API + "/git/blobs", {
        "content": base64.b64encode(content).decode("ascii"),
        "encoding": "base64",
    })["sha"]


def upload_tree(path: str):
    entries = []
    for name in sorted(os.listdir(path)):
        if name in IGNORE_DIRS or name in IGNORE_FILES or name.endswith(".pyc"):
            continue
        full = os.path.join(path, name)
        if os.path.isdir(full):
            entries.append({
                "path": name, "mode": "040000", "type": "tree", "sha": upload_tree(full),
            })
        else:
            with open(full, "rb") as f:
                content = f.read()
            entries.append({
                "path": name, "mode": "100644", "type": "blob", "sha": create_blob(content),
            })
    return request("POST", API + "/git/trees", {"tree": entries})["sha"]


def main():
    message = sys.argv[1] if len(sys.argv) > 1 else "update"
    ref = request("GET", API + "/git/ref/heads/main")
    parent = ref["object"]["sha"]
    print("parent:", parent)
    tree = upload_tree(REPO_DIR)
    print("tree:", tree)
    now = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    commit = request("POST", API + "/git/commits", {
        "message": message,
        "tree": tree,
        "parents": [parent],
        "author": {"name": NAME, "email": EMAIL, "date": now},
        "committer": {"name": NAME, "email": EMAIL, "date": now},
    })
    print("commit:", commit["sha"])
    request("PATCH", API + "/git/refs/heads/main", {"sha": commit["sha"], "force": False})
    print("ref updated")


if __name__ == "__main__":
    main()
