# Application secrets

Open Applications → the concrete DEV/PROD application → Application secrets. Add a name/value, replace a value, or remove a managed override. Saved values cannot be read back. Edits apply on the next release, never restart a live application on save, and are refused while a release needs completion or reconciliation. Stale edits are rejected using the value's version. Only the owner browser session with CSRF can mutate secrets; MCP does not expose a secret-writing tool.

Native COMPOSE and STANDALONE applications are supported. Scope is the application UUID, so separate DEV/PROD applications never share values. YAML deployment and Android signing secrets retain their existing provisioning paths. Existing legacy STANDALONE environment values are not automatically migrated; the existing creation field remains a legacy path. Use Application secrets for encrypted storage.

Values use AES-256-GCM with a fresh random nonce and application/name authenticated data. Both application rows and per-deployment snapshots contain ciphertext. The 32-byte binary master key lives outside PostgreSQL and images. Configure `HUB_SECRETS_KEY_FILE` for the API and trusted deployer. The Compose deployment overlay mounts `/opt/infra-hub/secrets/environment/master.key` at `/run/hub-secrets/master.key`; provision once, root-owned, group 10001, directory 0750 and key 0440. Never generate a replacement key over an existing installation. Back up this key separately from the database; old snapshots need it. Losing/changing it makes stored values unreadable. Repository workers/build containers do not receive the key or values.

A release snapshots ciphertext before enqueueing. Its retry uses that snapshot even after later edits. A rollback copies the previous deployment's snapshot. Changing secrets does not create a build, leak values to logs, or alter `.env` on the target. For Compose, explicit managed keys override only the selected service via the existing protected Compose override file. Removing a managed key falls back to the repository Compose/environment/image defaults, not necessarily an empty value. Target Docker and root can inspect container environment; the override/receipt files must remain protected. Failed deployments restore the previous override with its previous values. Existing volumes, networks and target `.env` are preserved.

New values are not imported from target `.env` automatically. Copy only the desired keys through the owner UI. Google Sign-In currently uses a public `GOOGLE_CLIENT_ID` and enable flag, not an OAuth client secret. External GIS availability is a browser/network concern, not a build secret.

## Personal secrets

Open **Settings → Personal secrets** to save, reveal, replace, or delete credentials independently of projects and applications. Each stored value supports up to 64 KiB of UTF-8 text, including multiline keys. The owner session and CSRF token are required to reveal values in the browser.

To enable the store, set `HUB_PERSONAL_SECRETS_KEY_FILE` on the API to a separate 32-byte random binary key. The deployment overlay mounts the root-owned `/opt/infra-hub/secrets/personal` directory read-only in the API, with key path `/run/personal-secrets/master.key`. Use group 10001, directory mode 0750, and key mode 0440. Generate it once, keep a protected backup separate from the database, and preserve the key on every upgrade. Values use AES-256-GCM and the personal key is mounted only into the API.

In **Settings → MCP**, create a key with **Read personal secrets**, select the individual secrets, and set an expiry. Configure it as a separate MCP connection. Call `hub_get_secret` with `{"name":"DIRECT_TOKEN"}` to receive the current plaintext value for an authorized entry. Replacing a value keeps its grants. Deleting an entry removes its grants, even if the same name is used again later. Revoking or expiring the MCP key prevents future reads.

The Hub records the MCP client, secret name, and timestamp for each successful read. Keep the receiving client's tool traces and conversation logs private because the MCP response contains the secret value.
