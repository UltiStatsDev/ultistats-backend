# Match Engine on hosted testing

The Backend enables authoritative Match Engine 0.6.0 with the application process
environment variable `ULTISTATS_MATCH_ENGINE_AUTHORITATIVE_ENABLED=true`. Build
with the pinned local Maven package using the Gradle setup in
[Match Engine shadow comparison](../match-engine-shadow.md). Startup requires
the packaged adapters. Leave both `ULTISTATS_MATCH_ENGINE_PILOT_MATCH_ID` and
`ULTISTATS_MATCH_ENGINE_PILOT_PULLING_TEAM_ID` unset for this mode, and set
`ULTISTATS_MATCH_ENGINE_SHADOW_ENABLED=false`. The authoritative flag defaults to
false. It does not replace the existing capabilities, write flags or permissions.

Successful `GET /api/v2/matches/{matchId}/events` responses include
`X-UltiStats-Match-Engine-Mode` with `off`, `pilot` or `authoritative`.
The authoritative response also includes
`X-UltiStats-Match-Engine-Version: 0.6.0`. The append view (`?view=append`)
has the same headers and works for matches with approved completion. The
canonical v3 history still supplies the complete ordered view of those matches.

Send the advertised version in `X-UltiStats-Match-Engine-Version` for new v2
batch and live Undo commands, and for v1 match start/finish, point result,
next-point lineup confirmation/edit, live announcement start/end/cancel, and
new voice commands.
Missing or mismatched versions yield `409 MATCH_ENGINE_CLIENT_REQUIRED`.
Existing exact receipt paths keep their authentication, capability and
idempotency requirements, with no version header needed. Direct v1 event
mutations cannot write a live authoritative event journal. Ordinary finished
match corrections and completion keep their existing API.

Standalone announcements are independent intervals. Their open state permits
ordinary gameplay, Undo and point results; ending or cancelling an interval
keeps its existing UUID and receipt. Gameplay phase restrictions, legacy
announcement markers, timing statistics and automatic closure at match
finish retain their existing semantics.

For a new authoritative match, `POST /api/v1/matches/{id}/start` requires
`firstPullingTeamId` alongside `timestamp`. The ID must identify one of the
match's two teams. The selected side is persisted at START and returned in the
match detail. A missing or unrelated team yields `400 INVALID_REQUEST`. Outside
authoritative mode, a timestamp-only START remains compatible.

The initial PULL must belong to the selected team. Following a GOAL, CALLAHAN
or POINT_RESULT, the scoring team pulls. Following HALFTIME_END, the team
opposite the selected initial pulling team pulls, including after a timeout.
For already stored matches without an initial selection, the Backend retains
both possible opening sides until the first actual opening or post-halftime
PULL establishes the initial side. An ordinary post-score PULL does not
establish it. Confirmed historical events keep their IDs, order and recorded
actors. If the Engine cannot restore a historical prefix, a fresh write fails
before insertion.

After an incomplete pass or block, a new PICKUP must belong to the turnover
team. POSSESSION_SET remains available as a possession correction. Match-wide
UNKNOWN actors participate under their actual team and the Engine's eligible
roles. A fresh temporary reserve requires an eligible outgoing active actor in
a confirmed lineup. The Engine's allocated slot metadata agrees with the
persisted reservation, including numbering retained after Undo.
`archivedSubstitutionSlots` in the point-lineup response exposes those archived
reservations separately from active slots.

The secure installation offline-preparation metadata reports
`engineVersion: "0.6.0"` when the authoritative adapter is enabled. Its
`metadataReady` flag requires a ready key, a configured manifest identifier and
the supported authoritative Engine. Permit issuance and offline delivery use
separate operation contracts.
