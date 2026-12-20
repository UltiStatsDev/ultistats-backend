# Match Engine shadow comparison

The Backend's existing rules decide what gets recorded and what gets rejected. The opt-in observer compares event append decisions and supported tail undo with Match Engine JVM 0.6.0. It uses the same event prefix and confirmed lineup read that the write path used. Run it locally on synthetic matches.

## Run locally

Use Java 21 and point Gradle at the Maven directory of the local Match Engine distribution. Gradle verifies the expected JAR SHA-256. The Maven coordinate is `org.ultistats:ultistats-match-engine-jvm:0.6.0`.

```sh
export MATCH_ENGINE_MAVEN_REPO=/path/to/distribution/maven
ULTISTATS_MATCH_ENGINE_SHADOW_ENABLED=true \
  ./gradlew -PmatchEngineMavenRepo="$MATCH_ENGINE_MAVEN_REPO" bootRun
```

Use the application's ordinary configuration for a local PostgreSQL database. To record confirmed lineups in that database, also set `ULTISTATS_POINT_LINEUPS_WRITE_ENABLED=true`. The usual build and startup commands omit both Match Engine settings.

## Verify with synthetic matches

```sh
./gradlew test --tests '*MatchEngineShadowIntegrationTest'
ULTISTATS_MATCH_ENGINE_SHADOW_ENABLED=false \
  ./gradlew -PmatchEngineMavenRepo="$MATCH_ENGINE_MAVEN_REPO" \
  test --tests '*MatchEngineShadowIntegrationTest'
ULTISTATS_MATCH_ENGINE_SHADOW_ENABLED=true \
  ./gradlew -PmatchEngineMavenRepo="$MATCH_ENGINE_MAVEN_REPO" \
  test --tests '*MatchEngineShadowIntegrationTest' --tests '*MatchEngineRulesComparisonTest'
```

All runs exercise Spring-managed services in an isolated H2 database in PostgreSQL compatibility mode. The enabled run verifies the loaded JAR checksum. Look in the test XML's standard output for `match-engine-synthetic-matrix` and `match-engine-announcement-matrix`. The tests cover the opening play, roster and confirmed lineup boundaries, ordinary and goal undo, a neutral possession correction, legacy marker replay, strict holder validation, retries, rollback, and forced adapter failures. The timeout tests compare pauses before the first pull, between points and during possession. They cover normal and opposing-team END, roster substitutions, batches, rejected commands, exact receipt retries and addressed Undo.

The standalone announcement comparison runs in the synthetic tests. It calls `MatchAnnouncementService` and the gameplay and undo services, and feeds the same commands and the actual cancellation receipt time into Engine. It checks both decisions and interval state, including late START and END of a cancelled interval and the exact CANCEL retry while a new interval is open. The Backend statistics service measures announcement totals and active hold time. The runtime observer reads only gameplay input the write path already has.

## Interpret the local output

Each `match-engine-shadow` line on stderr is a JSON object with the action, Backend and Engine decisions, comparison outcome, reason, and comparable fields. Score equality uses the application's scoring attribution. Test output alone lists synthetic score values. The Backend phase and holder derive from its journal policies. Before the first accepted PULL, the observer applies the same input under both opening-side hypotheses and compares their common state. The pulling side and pull eligibility are unknown at that boundary. The first accepted PULL selects the hypothesis through the actor’s roster team. Undo of that PULL restores the unknown direction.

- `MATCH` and `DIFFERENCE` describe the available common fields. A matched rejection reports the Engine reason in the diagnostic and the Backend problem code in the HTTP response. Ordinary commands use strict `apply`. Engine checks new PASS timestamps against the active journal maximum, including earlier validated commands in the same batch. Stored PASS events use `replayEvent` with their original timestamps. New legacy START and END use `applyLegacyAnnouncement`, and stored markers use `replayEvent`. New START, new END and tail Undo compare the maximum and completeness of the active game timestamps. Standalone intervals and legacy markers remain separate.
- Timeout diagnostics compare the START team, original END attribution, resume phase, journal, score, holder and effective roster lineup. Team identities stay inside the comparison. The Backend owns occurrence-time validation, duration and receipt handling.
- A saved pass or goal with `HOLDER_MISMATCH` can replay with its original event and a discrepancy. `historyEqual` compares the two active warning lists by event ID, reason, holder and thrower. `historyReasons` can still show the original mismatch on a `MATCH` row. The new action and recorded pass and goal attribution are compared separately. Undo drops a warning when its event leaves the active journal. Only synthetic test output includes the warning IDs and actors.
- A saved END before its own START can replay and resume the game. The observer derives the expected `LEGACY_ANNOUNCEMENT_ORDER` warning from the Backend journal and compares the closing ID, opening ID, reason and both exact timestamps. Undo of that END removes its warning and restores the open pause. Runtime output includes the warning code.
- A saved first pickup from the pulling team can replay with its original actor and possession. The observer derives the expected `FIRST_PICKUP_TEAM` warning from the Backend journal and compares its event ID, reason, raw actor, and both teams independently of the continued play. Undo drops the warning when that pickup leaves the active journal. Raw fields appear only in local synthetic test output.
- `GAP` describes input the comparison cannot represent. Known absent lineups use the roster. A temporary lineup slot has no faithful mapping and causes a gap. Unsupported history produces `UNSUPPORTED_PREFIX` and a replay rejection produces `PREFIX_REJECTED`. Missing game timestamps produce `EVENT_TIMES_INCOMPLETE`.
- `ERROR` describes a capture or adapter failure. Runtime diagnostics omit identifiers, names, raw scores, request content, and exception details.

Accepted observations are queued after commit. Earlier commands from the same batch still use strict `apply` for `VALIDATED_BATCH` comparisons. If a staged command is rejected by Engine, the downstream comparison produces `STAGED_PREFIX_REJECTED`. A factory rejection can use a cached, same-revision snapshot for an active point with a confirmed roster-only lineup. An unavailable or stale snapshot, including a factory rejection at a NEXT point, produces a gap. Supported tail undo uses `UndoLast` with the Engine revision from its reconstructed journal. Backend checks its own revision and returns its own receipt. For an absent lineup, Undo can reuse the roster from a cached frame with the exact preceding revision and identical journal. Without that frame it reports a gap. Exact Backend receipt retries return before the observer runs.

The observer uses a local worker and a 16-item queue. It compares prefixes of at most 128 events and snapshots of at most 256 roster players. It keeps at most eight committed snapshots for factory rejects and absent-lineup Undo. A saturated queue drops observations and prints a `match-engine-shadow-dropped` count when it next drains. The shadow path performs no additional database calls and uses stderr directly, outside the application logging pipeline.

## Closed first-point pilot

The optional JVM build also provides a synchronous decision for one explicitly
configured synthetic match. Leave both settings absent for ordinary operation.
Set both UUIDs together on the isolated Backend only:

```sh
export ULTISTATS_MATCH_ENGINE_PILOT_MATCH_ID='<synthetic match UUID>'
export ULTISTATS_MATCH_ENGINE_PILOT_PULLING_TEAM_ID='<first pulling team UUID>'
export ULTISTATS_POINT_LINEUPS_WRITE_ENABLED=true
```

Start that match and confirm its first-point roster lineup before sending its
first v2 batch. The only supported opening is PULL, PICKUP, PASS, GOAL. A batch
may send a contiguous part of that opening. The Backend applies Engine under
the match lock before insertion and stores the accepted Engine score. Normal
auth, CSRF and revision checks apply. Exact pilot retries return their original
position even after later batches. The canonical GET returns the current position. The shadow flag is
independent and can stay off.

The v2 conflict response includes the event ID and index. Engine rejections use
`MATCH_ENGINE_PILOT_REJECTED` with the Engine reason in `detail`.
`MATCH_ENGINE_PILOT_UNAVAILABLE` covers an absent JVM adapter, missing lineup, or
an unavailable decision. `MATCH_ENGINE_PILOT_SCOPE` covers other append paths,
direct event edits, deletions, point journal corrections and attempts outside the opening. The chosen match has no legacy append
fallback. Guarded v2 Undo remains available.

### Multiple points in the closed profile

The closed profile can set `ULTISTATS_MATCH_ENGINE_PILOT_MODE=full-match`.
The match and first pulling team UUIDs are still required. This mode applies
Engine 0.6.0 to multiple points and guarded v2 Undo. It covers the event journal,
including BLOCK, INTERCEPTION, CALLAHAN and halftime. Historical BLOCK_MARKER
and BLOCK_FIELD are replayed. New block input uses BLOCK. A halftime ends with
the team opposite the configured initial pulling team eligible to pull.
Saved pulls after a score retain the side of their recorded participant, including
when an earlier version of the app saved a pull by the other team.
New pickups after an incomplete pass or block follow the turnover team.
The observer reports the resulting difference where the ordinary recorder
still permits either team. The match can finish only at a completed point.

The capability-4 point result follows the existing point-lineup result route.
Engine counts that team-only score before it is written. Ordinary v2 append
and guarded Undo keep POINT_RESULT read-only.

The active journal is reconstructed with its committed point lineups. A point
opened by an earlier candidate in the same batch uses Engine local-lineup
semantics if its lineup is absent. A committed point with a confirmed lineup
checks that point's own players. A missing confirmed lineup on an otherwise
known point uses the match roster. Nothing is written if a later candidate is
rejected. Normal configurations and the earlier first-point mode keep their
existing scope.
