# Repository builds

Follow the [rootless setup](self-hosting.md#repository-runner-and-deployer). Create a project with `https://github.com/owner/repository` or `git@github.com:owner/repository.git`. Choose a branch, tag or SHA (`HEAD` resolves the default branch), command and optional JAR path. A request UUID prevents duplicate enqueue. The stored SHA/recipe remains fixed even if the branch moves.

In the project’s **Settings and scripts → Repository source**, choose **GitHub** or **Infra Hub**. The default is GitHub. Switching to Infra Hub first imports all branches, tags and reachable history into a persistent bare Git repository; the setting changes only after successful import. After that, the repositories are independent: Infra Hub never fetches or overwrites its branches from GitHub. Push code to the SSH remote shown in the project. Branch/tag/commit lookup, configuration reads, edits, Android change detection and build archives all work locally without GitHub credentials or network access. File saves create local commits with an atomic compare-and-swap of the branch, protecting concurrent SSH pushes. A queued build stores its own provider and SHA; switching providers does not change it. Pinned objects survive branch changes and garbage collection.

Use owner-authenticated, CSRF-protected `POST /api/projects/{id}/source-provider` with `{ "provider": "INFRA_HUB", "expectedProvider": "GITHUB" }` (or the reverse) to change providers. Switching back does not copy commits between the independent repositories. Check branch SHAs before switching a live project.

The API mounts `source_repositories` at `HUB_REPOSITORY_DIRECTORY` (`/work/repositories` in the runner Compose overlays). Include it in backups. The API image needs Git. For SSH clone/push, configure a dedicated unprivileged Git account with the same UID/GID as the API (10001) and access only to this repository volume. Install `deploy/git-ssh.py` root-owned as a forced SSH command, passing the host path of that volume. Each authorized key must use `restrict,command="/usr/local/libexec/infra-hub-git-ssh HOST_REPOSITORY_ROOT"`. The wrapper accepts only Git transport commands for validated repository names, rejects shell commands, traversal and symlink escapes, and disables hooks. Give this account no platform credentials or Docker socket. Set `HUB_REPOSITORY_SSH_AUTHORITY=infra-git@your-host` so the panel displays e.g. `infra-git@your-host:owner/repository.git`. Imported repositories reject non-fast-forward pushes and hide internal snapshot refs. No GitHub token is stored in Git configuration, source archives or logs.

To migrate a local checkout while preserving GitHub as a separate source:

```sh
git remote rename origin github
git remote add origin infra-git@your-host:owner/repository.git
git fetch origin
git branch --set-upstream-to=origin/dev dev
```

Use the actual branch name. Check `git remote -v` and `git ls-remote origin` before the first push. New commits go only to the selected push destination; GitHub remains accessible as `github`.

Source delivery to jobs always uses archives. There is no `.git`, LFS or submodule content. Limit: 32 MiB. The command starts at the archive root, e.g. `sh ./gradlew --no-daemon build` or `cd backend && sh ./gradlew build`. Supply custom toolchains through a trusted builder image, never by adding host access to a job.

## Isolation and limits

A separate rootless Docker daemon with cgroup v2 executes jobs as UID/GID 10001. Containers have read-only root filesystems, no capabilities, no-new-privileges, no network interface beyond loopback, no host bind mounts, no Docker socket and no platform credentials. A shared read-only proxy socket permits only HTTPS CONNECT to allowlisted public dependency hosts. Review `deploy/runner/dependency-proxy.py` when dependencies need another host.

CPU/RAM are read from persisted runner settings when the job starts. Defaults: 6 CPU / 16 GiB, ceilings default 20/18. No additional swap, 512 PIDs, 40-minute command timeout, tmpfs `/work` 4 GiB and `/tmp` 512 MiB within job RAM. The trusted entrypoint validates effective cgroup limits before extraction. There is one active heavy build.

Cancellation, timeout or lost lease triggers cleanup; container removal is part of success. Worker recovery removes stale labeled containers before accepting another job. Interrupted jobs are not blindly retried. The trusted worker can control its rootless daemon; this is a single-owner setup, not public tenant isolation.

Dependency downloads are ephemeral; persistent shared caching is not implemented. A blank JAR path runs tests/build only and removes temporary artifacts. A populated JAR path enables [image publication](image-publication.md). Logs and history remain in PostgreSQL with no built-in retention policy.
