# Transfer history filter semantics (KAN-48)

This document defines the filter values consumed by the customer transfer-history query. The list endpoint is intentionally not exposed by this change: it must be wired together with the owner-scoped query from KAN-47 and cursor pagination from KAN-49.

## Time filters

- `from` is an optional ISO-8601 date-time with an explicit UTC offset. It is inclusive.
- `to` is an optional ISO-8601 date-time with an explicit UTC offset. It is exclusive.
- Either bound may be omitted. When both are supplied, `from` must be strictly earlier than `to`.
- Offsets are converted to UTC while preserving the represented instant. No server-local timezone is assumed.
- The range applies to `transfers.created_at`, not `updated_at`.

The interval is therefore `[from, to)`. Using an exclusive upper bound allows adjacent time windows to meet without overlapping.

## Status filter

- `status` may be supplied more than once to request multiple statuses.
- Values are matched case-insensitively against the `TransferStatus` enum and are normalized to the enum values.
- Repeated values are deduplicated.
- An omitted or empty status list means no status predicate. A blank or unknown status is invalid.

## Validation and query execution

A malformed timestamp, a timestamp without an explicit UTC offset, a blank/unknown status, or a range where `from >= to` is rejected with `IllegalArgumentException`; the API layer should map this to the existing HTTP 400 Problem Details response.

The repository must apply time and status predicates in SQL before ordering and pagination. Do not fetch a page and then filter it in memory: doing so can return short pages and create cursor gaps.

The implementation is a validated query value object only. It deliberately does not add an unauthenticated `GET /transfers` endpoint; owner scoping remains mandatory before the history API is exposed.
