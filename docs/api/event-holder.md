# Disc holder validation for event writes

New events submitted to `POST /api/v1/matches/{matchId}/events` or
`POST /api/v2/matches/{matchId}/events/batch` use the active gameplay journal
in sequence order. Each event in a batch sees the earlier events in that
batch. When the prefix identifies a holder, `fromParticipantId` must match
that holder for PASS, GOAL, BLOCK, BLOCK_MARKER, BLOCK_FIELD, INTERCEPTION
and CALLAHAN. For INCOMPLETE_PASS the holder must match `participantId`.
The second actor still follows the existing team rules for the event.

PICKUP and POSSESSION_SET establish the holder. A completed pass or
interception transfers the disc to the receiving actor. Substituting
the holder transfers it to the incoming actor. Turnovers where the disc
becomes free and point closures clear the holder. Pauses and announcements
preserve it. Match-wide UNKNOWN participants and point lineup slots use
their recorded IDs.

A holder conflict returns HTTP 409 with `application/problem+json`,
`code: EVENT_HOLDER_MISMATCH`, and `attemptedEventType`. A batch conflict
also includes the current `lastSequenceNumber` and `logRevision`, the
failed request item's `eventId`, and its zero-based `eventIndex`. A rejected
batch applies no events. Exact retries of successful batches return their
original events under the existing receipt and invalidation rules.

Ordinary PATCH and DELETE evaluate the proposed journal. A newly inconsistent
event produces the same conflict with that event's type in
`attemptedEventType`, even when it follows the edited event. Previously
recorded mismatches with the same event, holder and thrower can remain in the
journal. Starter correction uses the same comparison and reports failures
as `POINT_LINEUP_CONFLICT`. Dedicated UNKNOWN identification retains its
role-specific correction contract. Reads and portable exports preserve
the recorded events.
