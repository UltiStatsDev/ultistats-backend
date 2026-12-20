# Native offline permit key operator commands

Use the checked Backend JAR, the existing installation's normal database configuration, and the native operation lock. The private PKCS#8 file must already be provisioned under the approved native custody procedure and configured by `APP_OFFLINE_PERMIT_KEY_FILE`. The command does not create, copy, back up, or rotate a private file. The only file option is the matching **public** DER SubjectPublicKeyInfo.

```text
java -jar <checked-backend.jar> offline-permit-key status --installation-id=<uuid>

java -jar <checked-backend.jar> offline-permit-key install-or-rotate --installation-id=<uuid> --expected-generation=<integer> --key-id=<uuid> --public-spki-file=<public-DER-path> --not-before=<UTC-Instant> --not-after=<UTC-Instant>

java -jar <checked-backend.jar> offline-permit-key revoke --installation-id=<uuid> --expected-generation=<integer> --key-id=<uuid>
```

All options use the literal `--name=value` form, with no duplicate, missing, or additional options. UUIDs are canonical lowercase strings. Generation is a nonnegative safe JSON integer. The public DER file must be regular and at most 512 bytes. The key service validates the actual installation ID, expected generation, explicit P-256 key pair, current private file, and validity interval before committing its locked CAS mutation. A rotation keeps previous approved public verifiers; revoking the active key clears active selection without falling back to an older key. The operator should reconcile a lost command result with `status` before retrying a mutation; a stale generation conflicts.

Each successful command emits one compact public JSON document on stdout, with no banner, application logs, or other lines:

- `installationId`, `generation`, nullable `activeKeyId` and `status` (`DISABLED`, `UNPROVISIONED`, `UNAVAILABLE` or `READY`).
- `verificationKeys`, each with `keyId`, `publicJwk` (`kty`, `crv`, `x`, `y`), `notBefore`, `notAfter`, `revoked`, and `publicKeySHA256` (lowercase SHA-256 of verified DER SPKI).

A successful status read exits 0 even when the signer is unavailable or disabled; the retained public metadata remains usable for recovery. An explicit successful revoke may also produce `UNAVAILABLE` after clearing the active key. Failed operations emit only one fixed code on stderr, no stdout:

| Exit | Code |
| --- | --- |
| 2 | `OFFLINE_PERMIT_KEY_INVALID` |
| 3 | `OFFLINE_PERMIT_KEY_CONFLICT` |
| 4 | `OFFLINE_PERMIT_KEY_UNAVAILABLE` |

The operator process runs without a web listener or background scheduling. It uses the existing key service and database; it creates no auth principal, cookie, or bearer. Ordinary installation, owner bootstrap/recovery, and authenticated match APIs keep their existing entry points. No private material or signer path is included in the public receipt.
