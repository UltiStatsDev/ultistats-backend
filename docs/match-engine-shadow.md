# Match Engine shadow comparison

The Backend's existing rules decide what gets recorded and what gets rejected. The opt-in observer compares event append decisions and goal undo with Match Engine JVM 0.1.0. It uses the same event prefix and confirmed lineup read that the write path used. Run it locally on synthetic matches.

## Run locally

Use Java 21 and point Gradle at the Maven directory of the local Match Engine distribution. Gradle verifies the expected JAR SHA-256. The Maven coordinate is `org.ultistats:ultistats-match-engine-jvm:0.1.0`.

```sh
export MATCH_ENGINE_MAVEN_REPO=/path/to/distribution/maven
ULTISTATS_MATCH_ENGINE_SHADOW_ENABLED=true \
  ./gradlew -PmatchEngineMavenRepo="$MATCH_ENGINE_MAVEN_REPO" bootRun
```

Use the application's ordinary configuration for a local PostgreSQL database. To record confirmed lineups in that database, also set `ULTISTATS_POINT_LINEUPS_WRITE_ENABLED=true`. The usual build and startup commands omit both Match Engine settings.

## Verify with synthetic matches

```sh
./gradlew test --tests '*MatchEngineShadowIntegrationTest'
ULTISTATS_MATCH_ENGINE_SHADOW_ENABLED=true \
  ./gradlew -PmatchEngineMavenRepo="$MATCH_ENGINE_MAVEN_REPO" \
  test --tests '*MatchEngineShadowIntegrationTest'
```

Both commands exercise Spring-managed services and an isolated in-memory H2 database in PostgreSQL compatibility mode. They use the test schema. The opted-in run verifies the loaded JAR checksum and writes a JSON matrix prefixed with `match-engine-synthetic-matrix` in the test XML's standard output. The tests cover the supported five-action journal, a cross-team pass, opening and subsequent pulls, goal undo, a goal by a player who did not receive the previous pass, and an announcement. They also check idempotent retry, batch rollback, and forced observation failures.

## Interpret the local output

Each `match-engine-shadow` line on stderr is a JSON object with the action, Backend and Engine decisions, comparison outcome, reason, and fields that could be compared. Score equality uses the application's scoring attribution. Test output alone lists synthetic score values. Phase names are normalized to `AWAITING_PULL`, `AWAITING_PICKUP`, and `IN_POSSESSION`. Engine possession, holder, and pulling side are contextual values. Backend validates the journal phase and actor eligibility and stores event attribution. It has no authoritative holder or opening pulling side. The adapter infers the opening pulling side from the first PULL, or from the attempted PULL for an empty journal. Sides in the output are relative to that inference.

- `MATCH` and `DIFFERENCE` describe the available common fields. After a difference, a later command can be compared only if the Engine can replay its authoritative Backend prefix.
- `GAP` describes a command, actor or lineup that the comparison cannot represent. Announcements stop replay. Known absent lineups use the Engine roster fallback. Unsupported temporary lineup entries produce a gap rather than a roster fallback. Earlier journal events rejected by the Engine produce `PREFIX_REJECTED`.
- `ERROR` describes a capture or adapter failure. Diagnostics omit identifiers, names, raw scores, request content, and exception details.

Accepted observations are queued after commit. Write rejections are observed on the in-memory prefix at validation. A later rejected batch item may have a `VALIDATED_BATCH` prefix of staged earlier items. A factory rejection can use a cached, same-revision snapshot for an active point with a confirmed roster-only lineup. An unavailable or stale snapshot, including a factory rejection at a NEXT point, produces a gap. Tail GOAL undo invokes the Engine's undo command from the preceding journal. Backend's restored point and score come from its canonical deletion path.

The observer uses a local worker and a 16-item queue. It compares prefixes of at most 128 events and snapshots of at most 256 roster players. It keeps at most eight committed snapshots for factory rejects. A saturated queue drops observations and prints a `match-engine-shadow-dropped` count when it next drains. The shadow path performs no additional database calls and uses stderr directly, outside the application logging pipeline.
