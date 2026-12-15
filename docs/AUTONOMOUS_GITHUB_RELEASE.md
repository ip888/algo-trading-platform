# Autonomous GitHub-to-Fly release cycle

## Verified access and current activation state

Protected Fly access was verified after FLY_API_TOKEN was provisioned. The
read-only probe passed; encrypted inventory verified broker/SQLite/heartbeat
state without exposing financial data. The known exposed historical Fly bundle
was revoked and the current Actions credential remained usable.

This release adds an owner-bound persistent entry-maintenance marker and an
end-of-cycle drain barrier, validated against the actual deployed bytecode. It
stages a protected dashboard admin secret if missing, applies the tested image,
verifies it while entries remain paused, then restores the prior operator pause.
The production rollout result must be checked in Actions; source preparation
alone is not a successful deployment.

## What executes where

1. An authorized coding agent (this chat through the GitHub connector, or a
   separately configured coding agent) makes source changes and opens a PR.
   GitHub Actions does not invent or implement new features by itself.
2. PR CI runs Java 25 `mvn clean verify`, dashboard npm ci/lint/tests/build,
   operational-script tests and a Linux amd64 Docker build. CI uses dummy broker
   credentials. Pull requests never deploy.
3. After an authorized merge, a push to main runs all checks again. The exact
   built container image is retained as a short-lived Actions artifact.
4. Only after every CI job succeeds, the serialized production job checks that
   it is still releasing the current main SHA and reads the existing Fly app.
5. The initial release containment gate requires exactly one started Machine,
   a persistent /data mount, healthy bot/SQLite/Alpaca reads, and a flat account
   with no open orders. The gate also requires empty SQLite entry and exit
   intent journals. It checks both before maintenance and again after the
   entry-cycle drain. Immediately before changing the Machine, it checks the
   release SHA, Machine and volume, entry pause, maintenance owner, broker exposure, intent journals
   and Alpaca Clock again. It never liquidates positions to satisfy this gate.
6. A consistent SQLite backup is saved on the existing persistent volume with
   private file permissions, verified, then the exact CI image is pushed to
   Fly's registry and deployed by digest. No spare Machine is requested.
7. Container ENTRYPOINT starts the Java bot. Fly's explicit `always` restart
   policy is independent of this chat and GitHub Actions after deployment.
8. While the persistent maintenance marker still blocks entries, the job checks the tested image digest, original Machine/volume, restart
   policy, SQLite integrity, Alpaca GET responses and /api/health. Success
   requires three consecutive healthy samples. A failed gate fails the job; the maintenance lock is retained on an uncertain release.
   Only verified completion removes its own marker and restores the prior operator pause.

## Required protected access

Store a valid Fly deploy credential as repository Actions secret FLY_API_TOKEN
or as the same secret in the GitHub Environment named `production`. It must
permit registry push, app deployment, Machine reads and Machine exec for this
app. Existing aliases are supported for diagnosis. Broker credentials stay in
the existing Fly secrets; they are not copied to GitHub.

Previously committed Fly credentials remain exposed in Git history and must be
revoked/rotated with Fly. Do not copy an exposed credential into Actions secrets.
The chat's GitHub connection cannot read secret values or administer Actions
secrets; absent usable protected access requires account-owner setup.

## Limits and first-release blockers

- The complete release has not been exercised against production. The Docker
  image build and exact-head CI must pass before release readiness is claimed.
- The entry drain relies on each profile heartbeat being emitted after a complete
  cycle; deployed bytecode is inspected before maintenance. Unknown contracts,
  stale cycles, different marker owners or non-flat broker state block release.
- Health/read checks do not prove future profitability, successful real order
  lifecycles, broker stop coverage, or absence of every business-logic defect.
- Existing Environment required reviewers or branch policies can still pause
  a job. Their current configuration was not inspected by this connector.
- A singleton SQLite Machine can have deployment downtime and host outages.
  `always` handles process exits; it does not guarantee host failover or restart
  a process that remains alive but hangs. No such guarantee is claimed here.
- The job does not blindly roll back a migrated trading database or place live
  orders. Failure is surfaced as a failed GitHub Actions check/notification.
- Automated merge of arbitrary future PRs is not enabled. The authorized agent
  must review the actual changes and final checks before each merge.

The release requires exact-head green CI and an observed successful production
job. Real broker edge-case acceptance remains a follow-up; do not claim it was
completed by unit tests or read-only health probes.

### Recovery of an interrupted release

Record the running platform image digest and source revision from the encrypted
inventory before promotion. Verify the previous image is still retrievable.
Keep the original Machine, volume, maintenance owner and verified backup path
in the private release record. If verification fails, retain the maintenance
marker and reconcile broker positions, orders and durable intents.

For a software rollback, revert the authorized release on main through the
guarded workflow after confirming the previous application can safely read the
current schema and trade accounting. A rollback to a binary that predates
partial-fill checkpoints can open the newer schema but discard a durable
intent with an observed partial fill. Keep maintenance active and preserve the
live database if either intent journal is nonempty or unavailable. Reconcile
broker fills and remaining positions before retrying. Use the intent-aware
release checks even if reverting the release would also revert those checks.
Re-run the flat preflight, backup and post-deployment verification. If outstanding broker mutations or a schema
incompatibility prevent that path, retain maintenance and reconcile privately.
Restoring an older database can lose fills or pending intents recorded since
the backup and requires separate recovery authorization.
