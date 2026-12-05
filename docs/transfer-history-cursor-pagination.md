# Transfer history cursor pagination (KAN-49)

This document records the cursor format and the repository contract for the customer transfer-history endpoint. The cursor utilities are deliberately independent of the endpoint; the endpoint must remain blocked until the KAN-47 owner-scoped query is available.

## Ordering and SQL keyset predicate

Use one deterministic descending order for every page:

`ORDER BY created_at DESC, id DESC`

For a cursor containing the last returned `created_at` and `id`, apply the next-page predicate in PostgreSQL:

`(created_at, id) < (:cursor_created_at, :cursor_id)`

The cursor predicate, authenticated owner predicate, time bounds, and status filters must all be applied in SQL before `ORDER BY` and `LIMIT`. Do not fetch a page and then filter it in application memory.

The repository should fetch `limit + 1` rows. The extra row only indicates that another page exists. `next_cursor` is created from the last row actually returned to the caller, never from the extra look-ahead row.

## Limit

- Default: 50.
- Minimum: 1.
- Maximum: 200.
- Missing limit uses the default. Zero, negative, or greater-than-200 values are invalid and should map to HTTP 400.

## Opaque cursor format

The cursor is Base64 URL-safe without padding. Its versioned payload contains:

1. format version (`v1`);
2. `created_at` as an ISO-8601 UTC instant;
3. transfer UUID;
4. SHA-256 query fingerprint.

The fingerprint is calculated server-side from the authenticated owner ID and normalized `from`, `to`, and sorted status filters. The page size is excluded, so changing `limit` does not change the result set. A cursor from another owner or a different filter set is rejected.

The cursor is opaque pagination state, not an authorization token. The repository must still enforce `owner_id = :authenticated_owner_id` on every page, including the first page.

## Concurrent inserts and ties

Because pagination uses the immutable `created_at` plus unique `id` tuple, rows with identical timestamps still have a total deterministic order. A transfer inserted after page one will sort ahead of the current cursor and therefore will not shift rows across subsequent pages; the next-page predicate continues strictly below the last returned tuple.

Keyset pagination does not create a multi-page database snapshot. Changes to mutable fields such as `status` between requests can affect membership when status filtering is active; the repository still applies the current status predicate on each request. If the product requires a frozen snapshot across all pages, that is a separate contract and would require an explicit snapshot watermark.

## Safety and integration boundary

- Decode and validate the cursor before querying; malformed, unsupported-version, or wrong-scope cursors are HTTP 400.
- Never trust owner identity from the cursor. Resolve it from the authenticated request.
- Always bind `owner_id` in SQL. Cursor fingerprinting is an extra consistency check, not an access-control boundary.
- The value object and page slicer can be unit-tested independently. The final acceptance of KAN-49 also requires integration with KAN-47's owner-scoped repository query and the HTTP response contract.


## HTTP response naming

The public HTTP response field is `next_cursor`, matching the existing
`TransferEventPage` response convention and the frontend's API naming.
The Java record component `TransferHistoryPage.cursorNext` is an internal
implementation name; the endpoint DTO must explicitly serialize it as
`next_cursor`. This document describes the pagination primitive and contract
only: the customer history endpoint remains unavailable until KAN-47 and
KAN-99 provide owner-scoped repository/runtime integration.
