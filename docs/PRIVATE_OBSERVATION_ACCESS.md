# Private development access to production observations

The observer reads Alpaca and SQLite on the existing Fly Machine and encrypts the
result before it leaves the collection workflow. Development consumes the encrypted
artifact. Never place the account snapshot, decryption key, or live broker credential
in source control, workflow output, or chat.

## Use a collected artifact

Download the encrypted JSON from the observation run. Use a trusted environment
with the existing matching RSA private key provisioned as a regular owner-owned
file with mode 0600. The default public recipient in the collector is
production-inventory.pub. Mac paths are not available in a separate cloud workspace.

```bash
BOT_OBSERVATION_KEY_FILE=/secure/path/observation-key.pem \
  node ops/github-runner-probe/decrypt_observation.cjs envelope.json private-report.json
```

The command creates the report with mode 0600, rejects an existing output path
and emits no decrypted data to the console. Choose a private location outside
the repository. The same command accepts the encrypted marker line emitted by
older jobs.

## Cloud access acceptance

1. Provision the matching key via an approved secret mount, or add a separately
   provisioned development recipient and rotate collection to that public key.
   Keep release and broker credentials separate from observation decryption.
2. Run the collector against production through an authorized read-only workflow.
   Verify that a fresh snapshot can be decrypted from the intended development
   environment and that it contains complete broker and SQLite observations.
3. Review broker versus SQLite by order/client ID and active broker, checking
   quantities, statuses, fills, protective orders and unresolved intents.
   Record missing data as unknown. Validate collection on a session with activity.
4. Add the signal/decision journal and matched benchmark observations before
   claiming that fills and skipped entries can be attributed to signals.

This change provides the consumer, not secret provisioning or a verified live
round trip. Keep private historical snapshots with their original recipient.
