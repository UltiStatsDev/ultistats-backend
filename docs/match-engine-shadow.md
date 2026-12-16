# Match Engine shadow comparison

The Backend's existing rules decide what gets recorded and what gets rejected. The opt-in observer compares event append decisions and supported tail undo with Match Engine JVM 0.2.0. It uses the same event prefix and confirmed lineup read that the write path used. Run it locally on synthetic matches.

## Run locally

Use Java 21 and point Gradle at the Maven directory of the local Match Engine distribution. Gradle verifies the expected JAR SHA-256. The Maven coordinate is `org.ultistats:ultistats-match-engine-jvm:0.2.0`.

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

All runs exercise Spring-managed services in an isolated H2 database in PostgreSQL compatibility mode. The enabled run verifies the loaded JAR checksum. Look in the test XML's standard output for `match-engine-synthetic-matrix` and `match-engine-announcement-matrix`. The tests cover the opening play, roster and confirmed lineup boundaries, ordinary and goal undo, a neutral possession correction, legacy marker replay, strict holder validation, retries, rollback, and forced adapter failures.

The standalone announcement comparison runs in the synthetic tests. It calls `MatchAnnouncementService` and the gameplay and undo services, and feeds the same commands and the actual cancellation receipt time into Engine. It checks both decisions and interval state, including late START and END of a cancelled interval and the exact CANCEL retry while a new interval is open. The Backend statistics service measures announcement totals and active hold time. The runtime observer reads only gameplay input the write path already has.

## Interpret the local output

Each `match-engine-shadow` line on stderr is a JSON object with the action, Backend and Engine decisions, comparison outcome, reason, and comparable fields. Score equality uses the application's scoring attribution. Test output alone lists synthetic score values. The Backend phase and holder derive from its journal policies. The adapter infers the opening pulling side from the first PULL, or from the attempted PULL for an empty journal. Sides in the output are relative to that inference.

- `MATCH` and `DIFFERENCE` describe the available common fields. New commands use strict `apply`. Engine rejects new legacy START and END markers with `ACTION_NOT_ALLOWED`. Stored markers use `replayEvent` and restore the game phase as recorded. Standalone intervals and legacy markers remain separate.
- A saved pass or goal with `HOLDER_MISMATCH` can replay with its original event and a discrepancy. `historyReasons` records this even when the score and the new action agree. The synthetic matrix includes the retained event IDs and the ID that carried the discrepancy.
- `GAP` describes input the comparison cannot represent. Known absent lineups use the roster. A temporary lineup slot has no faithful mapping and causes a gap. Unsupported history produces `UNSUPPORTED_PREFIX` and a replay rejection produces `PREFIX_REJECTED`.
- `ERROR` describes a capture or adapter failure. Runtime diagnostics omit identifiers, names, raw scores, request content, and exception details.

Accepted observations are queued after commit. Earlier commands from the same batch still use strict `apply` for `VALIDATED_BATCH` comparisons. If a staged command is rejected by Engine, the downstream comparison produces `STAGED_PREFIX_REJECTED`. A factory rejection can use a cached, same-revision snapshot for an active point with a confirmed roster-only lineup. An unavailable or stale snapshot, including a factory rejection at a NEXT point, produces a gap. Supported tail undo uses `UndoLast` with the Engine revision from its reconstructed journal. Backend checks its own revision and returns its own receipt.

The observer uses a local worker and a 16-item queue. It compares prefixes of at most 128 events and snapshots of at most 256 roster players. It keeps at most eight committed snapshots for factory rejects. A saturated queue drops observations and prints a `match-engine-shadow-dropped` count when it next drains. The shadow path performs no additional database calls and uses stderr directly, outside the application logging pipeline.
