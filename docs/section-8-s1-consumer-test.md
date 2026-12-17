# Section 8 — S1 Consumer-side HTTP integration

The active provider contract is OpenAPI 3.1.0 version 1.1.0:
- `docs/contracts/source/s1-account.openapi.yaml` describes the S1 auth API, including `GET /api/v1/auth/me`.
- `docs/contracts/source/s1-transfer-check.openapi.yaml` describes the exact S1 transfer-check contract.
- `openapi/S1.yaml` is the checked-in transfer-check contract used by S3.

## Runtime request flow

For every authenticated customer request, S3 forwards the S1 Customer Access Token to
`GET /api/v1/auth/me`. It reads only the canonical `id` and `status` fields. S3
does not decode/verify HS256, store the token, or retain it beyond the current request.

For transfer creation, S3 forwards the same token to
`POST /api/v1/accounts/transfer-check`. S1 validates account ownership and returns
`source.owner_id` from its database. S3 checks that it matches the user id returned
by `/auth/me` before any transfer persistence or outbox write.

## Test coverage

`S1TransferAccountCheckServiceTest` executes real HTTP requests against a local
WireMock S1 provider. It covers:
- successful internal and external transfer checks;
- owner match, owner mismatch, missing owner_id and malformed owner_id;
- source not found, invalid token, destination not found and inactive accounts;
- amount above limit and valid zero limit;
- Problem Details mapping, connection errors and bounded timeouts;
- the `GET /auth/me` token acceptance, invalid-token and inactive-user paths.

Run focused tests:

```bash
mvn -Dtest=S1TransferAccountCheckServiceTest test
```

For local non-TLS S1, configure `S1_BASE_URL=http://localhost:8081`. Production must
use HTTPS. A non-loopback HTTP Staging endpoint requires the explicit development-only
`S1_ALLOW_INSECURE_HTTP=true`; this flag must be false in production.

The S1 consumer is invoked from `TransferService.createTransfer` and the S1
current-user resolver is used by owner-scoped S3 read APIs. There is no separate
Owner JWT or `X-S1-Customer-Token` header.


The S3 → S1 `POST /api/v1/accounts/transfer-check` consumer is implemented in
`integration/s1/S1AccountClient`. Its base URL is configured by
`NEIGHBOR_BASE_URL` (default: `http://localhost:8081`). The request follows
`openapi/S1.yaml`: two Iranian Sheba values, the S1 customer Bearer token, and
an optional `X-Correlation-ID`.

`S1TransferAccountCheckService` applies S3-side transfer eligibility rules to
the returned account facts: source must be active, destination must be found
and active, and amount must not exceed the source limit.

`S1TransferAccountCheckServiceTest` runs a real HTTP exchange against a local
WireMock server. The stub is not called as a Java mock; `S1AccountClient`
performs the HTTP request. The success payloads mirror the named 200 examples
in `openapi/S1.yaml`. Tests assert S3's decisions, request body and headers,
not merely that WireMock received a call.

Covered cases: accepted transfer; destination not found; inactive source;
inactive destination; amount over source limit; S1 400/401/404/503 responses;
connection failure; invalid Sheba; and missing customer token.

Run the focused test with:

```bash
mvn -Dtest=S1TransferAccountCheckServiceTest test
```

Set the neighbor address when running against a different local S1 instance:

```powershell
$env:NEIGHBOR_BASE_URL = "http://localhost:8081"
```

The S1 client and its consumer-side test are complete as an isolated integration
component. It is deliberately not yet invoked from `TransferService.createTransfer`:
the current public S3 request contract does not supply source/destination Sheba
and the S1 customer token. Wiring it into the transfer flow before those values
are defined would require fabricating identity/account data. This boundary is
recorded in ADR-0002 and does not affect the Section 8 HTTP consumer stub test.
