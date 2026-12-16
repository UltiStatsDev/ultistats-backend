# Point lineups

A successful, complete GET `/api/v1/matches/{matchId}/point-lineups` carries the canonical point IDs and `logRevision`. An explicit `lineup: null` for the current point means it has no confirmed lineup. A failed or incomplete read leaves the lineup unknown. Refresh both snapshots if the point or revision differs from the journal.

An eligible match-roster player can record PULL on an unconfirmed `NEXT` point even when an earlier point had a confirmed lineup. After PULL, that point has the same `pointId`, status `ACTIVE`, and the saved `pullEventId`. Its lineup remains null. Confirmed points use their own effective lineup, and existing capability requirements still apply to the journal. Substitutions require a confirmed active point.

A fresh confirmation needs the current log revision and a canonical `NEXT` point. After a successful PULL, a fresh confirmation returns HTTP 409 `EVENT_LOG_STALE` with the old log revision or `POINT_LINEUP_CONFLICT` with the current revision. Omitting `expectedLineupRevision` and replaying the same previously confirmed selection can still return that saved lineup for a canonical point.

## Edit a confirmed next point lineup

Public GET `/api/v1/matches/{matchId}/point-lineups` gives the canonical points and journal revision. If `nextLineupEditsWriteEnabled` is true, staff can edit the confirmed point whose status is `NEXT` and whose `pullEventId` is null. False means the server supports edits with point lineup writes disabled. A missing field means the server does not advertise the edit contract.

Use the existing PUT `/api/v1/matches/{matchId}/point-lineups/{pointId}` with `SPORTS_WRITE`, CSRF and the journal's existing `X-UltiStats-Point-Lineups` capability. The body carries both match teams with their ordered entries, the snapshot's `logRevision` as `expectedLogRevision`, and the confirmed lineup's `revision` as `expectedLineupRevision`. Both revisions are nonnegative JSON integers in the int64 range. Omit `expectedLineupRevision` for the original confirmation flow. Explicit null is invalid in edit mode.

Entry requirements are the same as for confirmation. Include each match team once. Each team may have zero to `playersPerTeam` entries. Known players must be unique match roster players on their own team. Temporary slots use unique match-scoped IDs and team-local numbers from 1 through `playersPerTeam`. A retained slot keeps its team, number and existing identification even when reordered. An archived incoming reserve still owns its ID and number. A slot with any event reference (including undone events) or identification cannot be removed.

A change returns 200 with the same point ID and the lineup revision incremented by one. The server keeps the journal revision, score, other points and original confirmation timestamp. Portable export uses the resulting selection in the existing format. An identical selection at the current revision is a no-op. With the same journal base, the same selection at the immediately previous confirmed revision also returns 200 with the current lineup. Other stale edits, including a different selection competing at the same base, receive a conflict. The edit gate and NEXT check also apply to no-ops and retries.

A stale journal base returns 409 `EVENT_LOG_STALE`. A noncanonical, unconfirmed or no-longer-NEXT point, a conflicting lineup revision, or an edit blocked by stored actor history returns 409 `POINT_LINEUP_CONFLICT`. Disabled writes return 409 `POINT_LINEUP_WRITE_DISABLED`. Invalid bodies or selections return 400. After a conflict, refresh the public snapshot before deciding whether to submit another edit.

## Correct a known starter on a completed point

The public point-lineups snapshot advertises the protocol with `starterCorrectionsWriteEnabled`. Its value follows the point lineup write flag. Use the snapshot's `logRevision`, the selected completed point's `lineup.revision`, and its `closingEventId` to build the request.

Send the same JSON body to POST `/api/v1/matches/{matchId}/point-lineups/{pointId}/starter-correction/preview` and PUT `/api/v1/matches/{matchId}/point-lineups/{pointId}/starter-correction`. The required fields are `expectedLogRevision`, `expectedLineupRevision`, `expectedClosingEventId`, `fromParticipantId`, and `toParticipantId`. The revisions are nonnegative int64 integers. The two participants must be distinct known players on the same roster snapshot team, with the source in a confirmed initial PLAYER entry. Both calls require `SPORTS_WRITE`, CSRF and the existing `X-UltiStats-Point-Lineups` capability for journals with substitutions or introduced reserves.

The preview returns `pointId`, `teamId`, the zero-based `entryIndex` within that team's initial entries, both participant IDs, a `boundary` with `eventId` and `kind`, and an ordered `changedEvents` list. Each change includes `eventId`, `type`, and `sides`. `FROM` denotes `participantId` for one-player events. The boundary is `OUTGOING_SUBSTITUTION` at the source player's first actual exit, where only `FROM` can change, or `POINT_CLOSE` at the closing event. An empty change list means only participation will change.

PUT recomputes the preview under the match write lock and returns `correction` (the applied preview), `point` (the canonical updated lineup), and the new `logRevision`. Both revisions advance once, including for a participation-only change. Event IDs, types, order, occurrence times, scores, and adjacent points are preserved. Journal reads return corrected actors. Old receipts that depend on the superseded journal fail with a conflict.

A stale log returns 409 `EVENT_LOG_STALE`. A stale lineup or closing event, an ineligible pair, overlapping participation, or an invalid replay returns 409 `POINT_LINEUP_CONFLICT`. A replacement may appear later as a raw PLAYER after leaving at the correction boundary, provided the suffix replays. A player already identified as an initial temporary actor or active introduced reserve cannot take the corrected starter entry. The portable lineup requires distinct identified players across those entries. If the outgoing starter pulled and a later BRICK refers to that original puller, the correction conflicts because preserving the BRICK reference would break its connection to the corrected PULL. Neither preview nor save changes state on conflict. Refresh the lineup and journal before submitting a new proposal.

## Identify one UNKNOWN event role on a completed point

GET `/api/v1/matches/{matchId}/point-lineups` advertises `unknownEventCorrectionsWriteEnabled` when point lineup writes are enabled. An older server omits the field. Use a completed point with a confirmed lineup, its current `closingEventId` and `lineup.revision`, and the snapshot's `logRevision`.

POST `/api/v1/matches/{matchId}/point-lineups/{pointId}/unknown-event-correction/preview` and PUT the same path without `/preview` take the same JSON:

```json
{
  "eventId": "00000000-0000-4000-8000-000000000001",
  "role": "FROM",
  "expectedUnknownParticipantId": "00000000-0000-4000-8000-000000000002",
  "targetParticipantId": "00000000-0000-4000-8000-000000000003",
  "expectedClosingEventId": "00000000-0000-4000-8000-000000000004",
  "expectedLogRevision": 12,
  "expectedLineupRevision": 1
}
```

Both routes require a session with `SPORTS_WRITE`, CSRF and `X-UltiStats-Point-Lineups`. Send 1 for base lineups, 2 or higher for substitutions, 3 or higher for introduced reserves and 4 for POINT_RESULT. `FROM` denotes `participantId` on one-player events. `TO` requires a two-player event. The event must be part of the canonical point, and the selected role must still contain the expected match-wide UNKNOWN. The target must be a PLAYER in the match snapshot on that UNKNOWN's team.

If the target is a named entry in the effective lineup immediately before the event, omit `wrongStarterId`. Otherwise send `wrongStarterId` identifying a named starter on the same team who was still on the field for that event. This option requires a full confirmed starting lineup for the UNKNOWN's team. It uses the starter-correction period from PULL through the starter's first outgoing substitution or point close. A named player represented by a TEMPORARY slot, an overlapping replacement or an edit that separates a PULL from its BRICK requires a different correction.

Preview returns `pointId`, `teamId`, `eventId`, `role`, `expectedUnknownParticipantId`, `targetParticipantId`, the resulting initial `lineup`, `starterCorrection` (the known-starter preview or null), and `changedEvents`. Each change has `eventId`, `type` and `sides`. The top-level changes combine both operations in journal order and list a changed event once. Only the selected UNKNOWN role maps to the target as an identification. Other changed roles come from the optional starter correction.

PUT independently recomputes the proposal under the match lock. It returns `logRevision`, the canonical updated `point` and `correction` (the applied preview). The log revision increases once. The lineup revision increases once only when the starter changes. Re-read the journal and statistics with the new revision. Preview and rejected requests leave the journal and lineup as they were.

Malformed requests return 400, a missing session 401, rejected permission or CSRF 403, and a missing match 404. Conflict responses include `EVENT_LOG_STALE` (including an exact retry of an applied request), `POINT_LINEUP_WRITE_DISABLED`, `POINT_LINEUP_CLIENT_REQUIRED`, `POINT_RESULT_CLIENT_REQUIRED`, `POINT_SUBSTITUTION_WRITE_DISABLED`, `POSSESSION_CHANGE_WRITE_DISABLED`, `POINT_LINEUP_CONFLICT` (including stale point/lineup, conflicting roles and replay failures), and `POINT_COMPLETION_APPROVAL_LOCKED` for an approved point. Refresh the journal and point-lineups before retrying any stale command.
