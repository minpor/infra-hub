# Operations and recovery

The [installation guide](self-hosting.md#operations) contains commands. Run from `deploy/self-host`, consistently using both Compose files once the runner overlay is enabled. Historical `enable-*` and `update-*` scripts target a prior installation and are not the generic maintenance path.

## Back up before upgrades

Keep a consistent PostgreSQL dump; SSH private-key volume; `.env`; GitHub App key; Compose/Caddy configuration; exact release commit and saved images; registry data; release artifacts; and target deployment receipt/override directories. Protect these as credentials and store an encrypted copy off the hub. Rootless Docker has a separate data directory and UID mapping. Application databases, uploads and remote `.env` files need their own backups.

Test restoration into an isolated replacement host: restore the empty database and volumes with correct ownership, confirm login and source access, run a disposable build/deploy, then switch traffic. Never use a production DB for test cleanup. A backup on the same disk is not disaster recovery. Retention and recovery-time targets are operator decisions; no managed backup service is included.

## Update safely

Pause automatic pipelines, wait for active builds and deployments, and resolve interrupted work. Record old image tags and take backups. Build release files and API/web images first, then worker/deployer; rebuild a compatible builder when its execution protocol changes. Recreate services, inspect Flyway startup and health, confirm owner login and unauthorized API rejection, then exercise a disposable release before unpausing.

Migrations are append-only. Returning to an old container image does not revert a schema migration. Review compatibility before rolling back; use tested data restoration in a maintenance window if necessary. Application deployment rollback likewise does not reverse application database migrations.

## Monitor

Check host memory/CPU/OOM, disk/inodes, PostgreSQL and registry size, Docker layers, artifact growth, queue age, stale leases, failed health checks, TLS, source access and backup freshness. Use an external availability check so a failed hub can still be detected. Plan separate retention for logs, release artifacts and deployment receipts.

A lost worker becomes INTERRUPTED, not automatically retried. For deployments, reconcile the original UUID against its remote receipt. Avoid concurrent manual Compose changes that bypass Infra Hub's selected image override. Keep one release authority per application/environment.

## Image cleanup

Upgrade the API, worker, deployer and web together after draining executors (V20). The owner uses **Settings → Images** to review the candidate count, save rules, run once or enable daily cleanup. New installations start with scheduling off. The worker checks every 30 seconds and starts only when build and deployment queues are idle. New jobs can queue during cleanup.

The supported installation uses the unmodified, dedicated rootless [Distribution stack](../deploy/runner/compose.registry.yaml), `HUB_IMAGE_NAMESPACE=localhost:5000/infra-hub`, the trusted Python-equipped builder and a worker with Buildx support for `--max-used-space`. Keep the registry exclusive to Infra Hub. External registries, shared writers, custom volume names and digest-only publications are unsupported. Back up the registry and database together before enabling deletion.

* The defaults retain 14 days of history and at least five successful builds per project, ref and artifact path, plus five distinct successful builds per application. Current, queued, in-progress, interrupted and pipeline-selected releases are protected. A retained build protects its entire digest.
* The worker verifies catalog ownership and tag digests, retires eligible builds under the deployment lock, removes their UUID tags, stops the registry for offline garbage collection and verifies remaining tags after restart. A retired build retains provenance and logs. Rebuild before deploying it again.
* Local transfer tags and pulled copies expire after 24 hours. The BuildKit target defaults to 12 GiB. Entries used within 24 hours are kept, so actual usage can exceed the target. Set the target to zero to skip cache pruning. The displayed space change is the observed increase in free space on the registry filesystem.
* Target servers, system Docker, dependency volumes and downloadable release artifacts are outside this policy. No volume pruning is performed.

On failure, check the worker log and registry health. Investigate unexpected repositories, missing tags or digest mismatches before retrying. An interrupted worker resumes a running cleanup before accepting jobs. If registry deletion partially succeeded, **Clean up now** finishes pending retirements even if you changed the age threshold. Never restart a stopped registry while the `infra-hub-registry-gc` container is running.

Owner API requests use a session and CSRF. `GET /api/image-cleanup` returns the policy, count and last result. `POST /api/image-cleanup` saves `{"enabled":true,"days":14,"keepVersions":5,"cacheGiB":12}`. Send the same saved policy to `POST /api/image-cleanup/run` for one run.
