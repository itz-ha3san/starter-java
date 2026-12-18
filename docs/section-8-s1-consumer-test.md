# S1 Consumer Integration — Current Contract (1.1.0)

The active provider contracts are OpenAPI 3.1.0:
- `docs/contracts/source/s1-account.openapi.yaml` — S1 authentication API, including `GET /api/v1/auth/me`.
- `docs/contracts/source/s1-transfer-check.openapi.yaml` — provider-owned Transfer Check v1.1.0.
- `openapi/S1.yaml` — S3's consumer contract view used by contract validation.

Both archived provider files are synchronized byte-for-byte with the corresponding S1 repository documents. The detailed transfer-check contract requires `source.owner_id` and treats a zero source limit as valid.

## Runtime request flow

For every customer-scoped S3 request, the client sends only:

```http
Authorization: Bearer <S1 Customer Access Token>
```

S3 forwards the token unchanged to S1 `GET /api/v1/auth/me`. S1 is the only service that verifies its HS256 signature, expiry, version and account status. S3 reads only the canonical `User.id`, `status` and `role`; it does not decode, verify, cache, persist or log the token.

For transfer creation, S3 forwards the same access token to `POST /api/v1/accounts/transfer-check` with `source_sheba` and `destination_sheba`. Before writing the transfer or its outbox command, S3 requires the provider's `source.owner_id` to equal the canonical user UUID returned by `/auth/me`. Owner-scoped history, details, events and customer status queries use the same S1-backed identity resolution and owner-filtered repository methods.

S3 does not use a separate Owner JWT, a JWKS endpoint from S1, or an `X-S1-Customer-Token` header.

## Consumer test coverage

`S1TransferAccountCheckServiceTest` uses WireMock over real HTTP and covers:
- successful `/auth/me` identity resolution, invalid tokens, inactive users and staff-role rejection;
- correct owner binding, owner mismatch, missing or malformed `source.owner_id`;
- successful account checks, source-not-found, destination-not-found and inactive-account cases;
- transfer-limit enforcement, including a valid zero limit;
- provider Problem Details responses, connection failures and bounded timeouts;
- the requirement that owner mismatch fails before persistence or outbox creation.

Run the focused suite:

```bash
mvn -Dtest=S1TransferAccountCheckServiceTest test
```

For a local S1 instance running on the host while S3 runs in Docker Compose, use `S1_BASE_URL=http://host.docker.internal:8081` and the explicit development-only `S1_ALLOW_INSECURE_HTTP=true`. When running S3 directly on the host, `http://localhost:8081` is permitted as loopback. Production must use an HTTPS S1 URL and `S1_ALLOW_INSECURE_HTTP=false`.

## Asynchronous S4 approval boundary

The S4 human-review callback does not carry the customer's S1 token. S1 has not agreed to a service-token or post-review revalidation endpoint, and S3 never stores customer access or refresh tokens. Consequently, S3 records `NOT_AVAILABLE_IN_AGREED_PROVIDER_CONTRACT` in the audit event and does not claim that a fresh S1 account check occurs after manual approval. A future post-review recheck requires a new provider contract and joint acceptance.

This consumer integration is wired into the production transfer-creation path; it is not merely an isolated test adapter.
