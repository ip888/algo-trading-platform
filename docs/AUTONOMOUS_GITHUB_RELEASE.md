# Autonomous GitHub-to-Fly release cycle

## Verified access and current activation state

The November 30 GitHub-hosted read-only probe reached GitHub, Fly Machines and
Alpaca from Actions. The first run (46564428405) could not proceed because no
Fly secret was provided under FLY_API_TOKEN, FLY_ACCESS_TOKEN, FLY_DEPLOY_TOKEN
or FLY_TOKEN. The second run (46564998857) also selected the `production` GitHub
Environment; the same four secret names were still empty. Secret values and
account data are not logged. Diagnostic PR #6 was merged so the read-only
workflow is available on main for subsequent verification.

The release workflow is prepared in the Draft P0 branch. It is not active in
main, and no production deployment or restart was performed to prepare it.
Existing P0 broker-validation/release criteria still apply before the first
merge/deployment. Green CI alone is not a completed live safety assessment.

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
   with no open orders. It never liquidates positions to satisfy this gate.
6. A consistent SQLite backup is saved on the existing persistent volume with
   private file permissions, verified, then the exact CI image is pushed to
   Fly's registry and deployed by digest. No spare Machine is requested.
7. Container ENTRYPOINT starts the Java bot. Fly's explicit `always` restart
   policy is independent of this chat and GitHub Actions after deployment.
8. The job checks the tested image digest, original Machine/volume, restart
   policy, SQLite integrity, Alpaca GET responses and /api/health. Success
   requires three consecutive healthy samples. A failed gate fails the job.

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
- A flat-account check is a point-in-time snapshot. This initial draft does
  not implement an atomic entry drain/maintenance lock spanning preflight and
  replacement. That race must be resolved before enabling automated production
  releases during active trading; do not treat this draft as that guarantee.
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

The draft can therefore test/build from GitHub now, but production activation
still needs usable protected access, completed read-only diagnosis, the P0
release review and an entry-drain solution. Keep it Draft until these are met.
