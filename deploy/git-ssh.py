#!/usr/bin/env python3
"""Forced SSH command for a Git-only account sharing the API repository volume.

Install root-owned as /usr/local/libexec/infra-hub-git-ssh. Authorize keys with:
restrict,command="/usr/local/libexec/infra-hub-git-ssh /work/repositories" ssh-ed25519 ...
The account needs no shell/port forwarding, Docker access or platform credentials.
The repository root argument must match the mounted volume's host path.
"""
import os
from pathlib import Path
import re
import shlex
import sys


def repository_command(command, directory):
    args = shlex.split(command)
    if len(args) != 2 or args[0] not in {"git-upload-pack", "git-receive-pack", "git-upload-archive"}:
        raise ValueError("Only Git transport is allowed")
    name = args[1]
    if not re.fullmatch(r"[A-Za-z0-9_-]+/[A-Za-z0-9_][A-Za-z0-9_.-]*\.git", name):
        raise ValueError("Invalid repository name")
    root = Path(directory).resolve(strict=True)
    target = (root / name).resolve(strict=True)
    if not target.is_relative_to(root) or not (target / "HEAD").is_file():
        raise ValueError("Repository unavailable")
    return ["/usr/bin/git", "-c", "core.hooksPath=/dev/null", args[0].removeprefix("git-"), str(target)]


def main():
    try:
        args = repository_command(os.environ.get("SSH_ORIGINAL_COMMAND", ""), sys.argv[1])
    except (ValueError, OSError, IndexError):
        sys.exit("Infra Hub: only authorized Git repositories are available.")
    os.execve(args[0], args, {"PATH": "/usr/bin:/bin", "LANG": "C.UTF-8", "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": "/dev/null"})


if __name__ == "__main__":
    main()
