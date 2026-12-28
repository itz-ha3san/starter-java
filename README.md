# LabBank S3 — Payment Orchestration Service

سرویس هماهنگ‌سازی پرداخت LabBank. این سرویس درخواست‌های انتقال وجه را می‌پذیرد،
ارزیابی ریسک (S4)، بلوکه‌سازی وجه (S2)، احراز حساب (S1) و تسویه خارجی (S5) را
هماهنگ می‌کند و وضعیت نهایی را به فرانت‌اند برمی‌گرداند.

> ارتباط S3 با S1 برای احراز هویت مشتری و بررسی حساب‌ها بر اساس قرارداد REST/OpenAPI است.
> S4 نیز قرارداد HTTP ارزیابی ریسک و callback مستقل دارد. Kafka transport پیش‌فرض
> فرمان‌ها و نتایج مالی S2 و ارتباطات عملیاتی S5 است؛ فعال‌سازی REST برای S2 به پذیرش
> مشترک Provider/Consumer نیاز دارد.

## معماری

```
Frontend (React)
    │  REST (OpenAPI)
    ▼
S3 Payment (Spring Boot) ──┬── REST → S1 (auth/me + transfer-check)
    │  PostgreSQL           ├── REST → S4 (risk + signed callback)
    │                       ├── Kafka → S2 (Ledger; default transport)
    │                       └── Kafka → S5 (external settlement)
                               (S5 settlement webhook is authenticated with a timestamped HMAC-SHA256 signature)
```

## پورت‌ها

| سرویس | پورت | توضیح |
|-------|------|-------|
| S3 App | 8083 | API رو‌به‌فرانت‌اند + Swagger UI |
| PostgreSQL | 5432 | پایگاه‌داده مستقل S3 |
| Kafka | 9092 | Broker (KRaft mode، بدون Zookeeper) |
| Swagger UI | 8088 | نمایش OpenAPI |
| Frontend | 3000 / 5173 | Docker / Vite dev |

## پیکربندی محیطی

فایل `env.example` قالب متغیرهای محیطی است؛ آن را به `.env` کپی کنید و مقادیر واقعی را فقط در محیط محلی یا secret store قرار دهید. هیچ secret واقعی نباید commit شود.

برای webhook ورودی S5، مقدار تصادفی حداقل ۳۲ کاراکتری `S5_TO_S3_WEBHOOK_SECRET` را در S3 و S5 از مسیر امن و مشترک تنظیم کنید. هنگام چرخش کلید، مقدار قبلی را موقتاً در `S5_TO_S3_WEBHOOK_PREVIOUS_SECRET` قرار دهید؛ S5 باید فقط با کلید جدید امضا کند. endpoint وضعیت همسایه همچنان از secret مستقل `S3_NEIGHBOR_STATUS_BEARER_TOKEN` استفاده می‌کند. هیچ‌یک از این مقادیر را در Git یا issue قرار ندهید. در نبود کلید webhook، endpoint با پاسخ 503 fail-closed می‌شود و امضای نامعتبر یا منقضی 401 می‌گیرد.

| متغیر | مقدار نمونه | کاربرد و محدودیت |
|---|---|---|
| `DB_PORT` | `5432` | فقط پورت منتشرشده روی Host است. سرویس `app` داخل شبکه Compose همیشه به نام سرویس `db` و پورت داخلی `5432` متصل می‌شود؛ تغییر DB_PORT نباید مقدار داخلی `app` را تغییر دهد. |
| `S1_BASE_URL` | `https://s1.example.internal` | نشانی نمونه Provider؛ پیش از اجرای واقعی با endpoint HTTPS قابل‌دسترسی S1 جایگزین شود. |
| `S1_ALLOW_INSECURE_HTTP` | `false` | حالت امن پیش‌فرض؛ در production باید false باقی بماند. |
| `S1_CONNECT_TIMEOUT_MS` | `500` | Timeout اتصال S3 به S1. |
| `S1_READ_TIMEOUT_MS` | `2000` | Timeout دریافت پاسخ S1. |
| `S4_CALLBACK_JWKS_URI` | `http://host.docker.internal:8084/.well-known/jwks.json` | JWKS اختصاصی امضای callbackهای S4؛ در محیط غیرمحلی HTTPS اجباری است. |
| `S4_CALLBACK_JWT_ISSUER` | `labbank-s4-rsk` | Issuer اختصاصی callback S4. |
| `S4_CALLBACK_JWT_AUDIENCE` | `labbank-s3-pay-callback` | Audience مخصوص endpoint تصمیم انسانی S3. |
| `S4_CALLBACK_JWT_SUBJECT` | `s4-review-service` | هویت سرویس صادرکننده callback. |
| `S4_CALLBACK_JWKS_CACHE_SECONDS` | `300` | مدت cache کلیدهای عمومی S4. |
| `S4_CALLBACK_JWT_CLOCK_SKEW_SECONDS` | `30` | حداکثر اختلاف ساعت callback.
| `S3_REVIEW_TIMEOUT_HOURS` | `24` | مهلت بررسی انسانی؛ پس از انقضا، انتقال fail-closed می‌شود. |
| `S3_REVIEW_TIMEOUT_BATCH_SIZE` | `50` | حداکثر تعداد انتقال‌های بررسی‌شده در هر sweep. |
| `S3_RISK_ASSESSMENT_TIMEOUT_SECONDS` | `10` | مهلت پاسخ ارزیابی ریسک S4. |
| `S2_TRANSPORT` | `REST` | transport یکپارچه Saga (پیش‌فرض REST؛ برای شبکه‌ی داخلی `http://ledger:8082` مجاز است). |
| `S2_REST_ALLOW_INSECURE_HTTP` | `false` | فقط برای توسعه‌ی محلی؛ در production باید `false` بماند. |
| `S2_REST_CONTRACT_ACCEPTED` | `false` | در production مسیر REST تا دریافت قرارداد کامل v3 و پذیرش end-to-end توسط S2/S3/S6 قفل است؛ فقط پس از پذیرش رسمی `true` شود. |
| `S2_REST_SERVICE_TOKEN` | خالی | توکن opaque سرویس S3؛ فقط secret store؛ scopeهای لازم ledger.holds و ledger.read؛ هرگز ledger.reverse ندهید. |
| `S2_REST_CLEARING_ACCOUNT_ID` | خالی | فقط در `S2_TRANSPORT=REST` اجباری است؛ UUID canonical حساب سیستمی CLEARING که S2 برای credit انتقال خارجی استفاده می‌کند. مقدار رسمی را از S2 بگیرید؛ حدس نزنید. |
| `S2_REST_HOLD_TTL_SECONDS` | `10800` | مسیر REST باید Hold را حداقل تا پایان پنجره‌ی ۲ ساعته‌ی Inquiry و حاشیه‌ی ۱ ساعته‌ی recovery فعال نگه دارد. |

### قرارداد S2/S3 نسخه 3.0.0 و مرز Reverse با S6

S2 برای S3 یک service token تصادفی و opaque صادر می‌کند؛ JWT/OAuth نیست. توکن فقط در secret store نگهداری و روی HTTPS به S2 ارسال می‌شود. S3 برای Hold/Capture/Release به ledger.holds و برای Inquiry به ledger.read نیاز دارد؛ scope مربوط به ledger.reverse فقط برای هویت S6 است.


قرارداد رسمی موجود در `docs/contracts/source/OpenApi_LedgerAndInventory.yaml` نسخهٔ ۱٫۰٫۰ است؛ احراز هویت service-token و endpointهای operation-receipt که recovery مسیر REST به آن‌ها متکی است در آن تعریف نشده‌اند. بنابراین `S2_REST_CONTRACT_ACCEPTED=false` باید باقی بماند و Production با `S2_TRANSPORT=REST` تا دریافت قرارداد کامل v3 و پذیرش end-to-end توسط S2/S3/S6 بالا نمی‌آید. Kafka مسیر production فعلی و پیش‌فرض است. جزئیات و شروط پذیرش در [قرارداد مصرف‌کننده S2 v3](docs/contracts/S2-v3-consumer-contract.md) ثبت شده‌اند. موفقیت تست محلی به معنی پذیرش S2/S6 یا آمادگی Production نیست.

در قرارداد فعال S1↔S3، فقط Customer Access Token صادرشده توسط S1 استفاده می‌شود. کلاینت همان توکن را با `Authorization: Bearer` به S3 می‌فرستد؛ S3 آن را برای `GET /api/v1/auth/me` به S1 forward می‌کند و UUID canonical کاربر را می‌گیرد. در ساخت انتقال، همان توکن بدون decode/verify یا ذخیره‌سازی به `POST /api/v1/accounts/transfer-check` forward می‌شود؛ پیش از ثبت Transfer و Outbox، مقدار `source.owner_id` باید با شناسه کاربر بازگشتی از `/auth/me` برابر باشد. توکن Customer Access در S3 ذخیره یا log نمی‌شود. شرح اجرایی در [docs/contracts/S1-transfer-check-alignment.md](docs/contracts/S1-transfer-check-alignment.md) است؛ سند قدیمی Owner JWT صرفاً سابقه طراحی superseded است. احراز هویت callback مربوط به S4 مستقل می‌ماند: S4 کلید خصوصی RS256 را نگه می‌دارد و JWKS اختصاصی callback را منتشر می‌کند؛ S3 فقط issuer، audience، subject و token-use قراردادی callback S4 را می‌پذیرد.

## شروع سریع

### با Docker Compose (پیشنهادی)

```bash
cp env.example .env
docker compose up -d --build
```

برای اجرای واقعی flow انتقال، مقدار `S1_BASE_URL` در فایل `.env` باید به endpoint قابل‌دسترسی Provider S1 اشاره کند. در production فقط HTTPS و `S1_ALLOW_INSECURE_HTTP=false` مجاز است. اگر S1 محلی روی Host و فقط با HTTP اجرا می‌شود، برای محیط توسعه Compose به‌صورت صریح از `S1_BASE_URL=http://host.docker.internal:8081` همراه `S1_ALLOW_INSECURE_HTTP=true` استفاده کنید؛ این تنظیم هرگز نباید به production منتقل شود.

> **نکته‌ی شبکه (ایران):** اگر هنگام `docker compose up --build` خطای
> `Remote host terminated the handshake` یا `SSL peer shut down incorrectly`
> هنگام دانلود از `repo.maven.apache.org` گرفتید، کافی است `Dockerfile`
> پروژه را همان‌طور که هست استفاده کنید. این پروژه از mirrorهای داخلی
> قابل‌دسترس از ایران استفاده می‌کند:
>
> - **Maven** (Backend): فایل [`.mvn-settings.xml`](.mvn-settings.xml) با
>   سه mirror: Aliyun → Huawei Cloud → Tencent Cloud.
> - **npm** (Frontend): فایل [`frontend/.npmrc`](frontend/.npmrc) با mirror
>   `https://registry.npmmirror.com` (تابعه‌ی علی‌بابا).
> - **Docker images**: برای pull کردن imageهای رسمی (postgres, kafka, node,
>   nginx, ...) باید `registry-mirrors` را در Docker Desktop اضافه کنید.
>   راهنمای کامل در [`MIRRORS.md`](MIRRORS.md).
>
> هیچ کار اضافه‌ای برای Maven و npm نیاز نیست؛ فقط برای Docker images اگر
> pull شکست می‌خورد، `MIRRORS.md` را بخوانید.


سپس:

```bash
# سلامت سرویس
curl http://localhost:8083/health

# آمادگی سرویس (فقط PostgreSQL داخلی S3؛ قطعی Kafka و همسایه‌ها readiness پایه را از بین نمی‌برد)
curl http://localhost:8083/ready

# Customer Access Token را از Login واقعی S1 بگیرید.
# مقادیر S1_NATIONAL_CODE و S1_PASSWORD را فقط در محیط امن وارد کنید.
export S1_CUSTOMER_TOKEN="$(curl -fsS -X POST http://localhost:8081/api/v1/auth/login \
  -H "Content-Type: application/json" \
  -d "{\\"national_code\\":\\"$S1_NATIONAL_CODE\\",\\"password\\":\\"$S1_PASSWORD\\"}" | jq -r '.access_token')"

# ساخت انتقال: همان Customer Access Token تنها credential ورودی S3 است.
curl -X POST http://localhost:8083/api/v1/transfers \
  -H "Authorization: Bearer $S1_CUSTOMER_TOKEN" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: my-key-001" \
  -H "X-Correlation-ID: $(uuidgen)" \
  -d '{"source_account_number":"001200456789","dest_account_number":"001200987654","source_sheba":"IR120990000000000000000001","destination_sheba":"IR330990000000000000002","amount":2500000,"currency":"IRR"}'

# Swagger UI
open http://localhost:8088
```

### محلی (بدون Docker)

```bash
# 1. برای اجرای مستقل API فقط PostgreSQL خود S3 را راه‌اندازی کنید:
docker compose up -d db
# 2. برای فعال شدن پردازش پیام‌های async، Kafka را جداگانه بالا بیاورید:
docker compose up -d kafka kafka-init
# 3. برنامه را اجرا کنید؛ در نبود Kafka سرویس بالا می‌آید و Outbox پیام‌ها را برای retry نگه می‌دارد:
DB_HOST=localhost KAFKA_BOOTSTRAP_SERVERS=localhost:9092 mvn spring-boot:run
```

## قراردادها

### AsyncAPI (ارتباط بین‌سرویسی Kafka)

| فایل | همسایه | نقش S3 | topicهای اصلی |
|------|--------|--------|---------------|
| `asyncapi/asyncS1.yaml` | S1 Account | Consumer | `lab.s3.s1.command.authorization.check.v2` |
| `asyncapi/asyncS2.yaml` | S2 Ledger | Consumer | `lab.s3.s2.command.funds.hold.v3` و ... |
| `asyncapi/asyncS4.yaml` | S4 Risk | **Consumer (حلقه)** | `lab.s3.s4.command.risk.assess.v1` |
| `asyncapi/asyncS4Review.yaml` | S4 Risk – تصمیم انسانی | Proposal-only؛ مصرف‌کنندهٔ پیشنهادی S3 | `lab.s4.s3.event.review-decision.v1` (تا تأیید S4 نهایی نیست) |
| `asyncapi/asyncS5.yaml` | S5 Settlement | **Provider (حلقه)** | `lab.s3.s5.command.transfer.external.v3` |

اعتبارسنجی:

```bash
npx @asyncapi/cli validate asyncapi/asyncS4.yaml
npx @asyncapi/cli validate asyncapi/asyncS4Review.yaml  # proposal only; pending S4 approval
```

### OpenAPI (API رو‌به‌فرانت‌اند)

| فایل | کاربرد |
|------|--------|
| `openapi/Payment.yaml` | REST API فرانت‌اند (POST /transfers, GET /transfers/{id}, ...) |
| `redocly.yaml` | تنظیمات lint |

اعتبارسنجی:

```bash
npx @redocly/cli lint openapi/Payment.yaml
```

## حلقه‌ی جلسه ۴

| نقش | قرارداد | Endpoint (REST) → Topic (Kafka) |
|-----|---------|--------------------------------|
| Provider | S3↔S5 | `POST /settlement-callbacks` → `lab.s3.s5.command.transfer.external.v3` |
| Consumer | S4→S3 | `POST /assessments` → `lab.s3.s4.command.risk.assess.v1` |

## برای تیم همسایه (For the neighbor team — Provider side, Section 7)

> این endpoint فقط‌خواندنی است، اما چون metadata مالی انتقال را برمی‌گرداند
> با Bearer token مستقل سرویس همسایه محافظت می‌شود. مقدار
> `S3_NEIGHBOR_STATUS_BEARER_TOKEN` را از secret manager به مصرف‌کننده بدهید؛
> از JWT مشتری یا token سرویس دیگری استفاده نکنید.
>
> This read-only endpoint exposes financial transfer metadata and therefore
> requires its dedicated `S3_NEIGHBOR_STATUS_BEARER_TOKEN`. Provision the same
> secret to the authorized neighbor through the secret manager.

### Endpoint

| Method | Path | Description |
|--------|------|-------------|
| `GET` | `/api/v1/transfers/{id}/status` | Returns a minimal status snapshot of one transfer |

### Request

- Path parameter `id` — UUID of the transfer (one of the seed identifiers below).
- Required: `Authorization: Bearer $S3_NEIGHBOR_STATUS_BEARER_TOKEN`.
- Optional: `X-Correlation-ID` is propagated to logs.

### Responses

- `200 OK` — body:

  ```json
  {
    "id": "0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11",
    "status": "SETTLED",
    "is_internal": true,
    "amount": 2500000,
    "currency": "IRR",
    "external_reference": null,
    "updated_at": "2026-11-01T08:00:05Z"
  }
  ```

- `401 UNAUTHORIZED` — missing or invalid neighbor service Bearer token; rejected before reading transfer data.
- `503 SERVICE_UNAVAILABLE` — the neighbor service credential is not configured on S3; configure `S3_NEIGHBOR_STATUS_BEARER_TOKEN` through the secret manager.
- `404 NOT_FOUND` — `application/problem+json`:

  ```json
  {
    "type": "https://errors.labbank.example/problem/not_found",
    "title": "Resource not found",
    "status": 404,
    "code": "NOT_FOUND",
    "detail": "The requested resource was not found",
    "correlation_id": "<uuid>"
  }
  ```

### Seed identifiers

`docker compose up --build -d` automatically applies the Flyway migration
`V2__seed_neighbor_data.sql`, so the following deterministic UUIDs are always
present and can be hard-coded in the neighbor team's tests:

| UUID | Status | Notes |
|------|--------|-------|
| `0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11` | `SETTLED` | internal transfer, happy path |
| `0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c12` | `SETTLED` | external transfer with `external_reference=S5-DEMO-REFERENCE-001` |
| `0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c13` | `RISK_REJECTED` | rejected by S4 |
| `0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c14` | `RISK_CHECKING` | pending transfer |

### Example calls

```bash
# Success
curl -sS -H "Authorization: Bearer $S3_NEIGHBOR_STATUS_BEARER_TOKEN" http://localhost:8083/api/v1/transfers/0192a7e4-6b1d-7c3e-9a41-2f5d8e0b7c11/status

# Error: unknown id → 404 problem+json
curl -sS -i -H "Authorization: Bearer $S3_NEIGHBOR_STATUS_BEARER_TOKEN" http://localhost:8083/api/v1/transfers/00000000-0000-4000-8000-000000000000/status
```

### Provider-side API tests (committed to `main`)

Classes:
- `edu.softwarelab.starter.api.NeighborTransferStatusControllerMvcTest` — HTTP binding, service-token authentication, 401 before DB access, and minimal 200/404 responses.
- `edu.softwarelab.starter.api.NeighborTransferStatusControllerTest` — direct controller behavior with a valid and invalid service token.

Run both with:

```bash
mvn -Dtest=NeighborTransferStatusControllerMvcTest,NeighborTransferStatusControllerTest test
```

### OpenAPI

The endpoint is also described in [`openapi/Payment.yaml`](openapi/Payment.yaml)
under `GET /transfers/{id}/status`.

## تست‌ها

```bash
mvn test
```

تست‌ها:
- `TransferStatusTest`: اعتبارسنجی enumها (۸ تست)
- `S4ResultConsumerTest`: ماشین حالت consumer با Mockito (۷ تست)

## فرانت‌اند

```bash
cd frontend
npm install
npm run gen:api    # تولید TypeScript types از openapi/Payment.yaml
npm run dev        # http://localhost:5173
```

## ساختار پروژه

```
.
├── asyncapi/           # قراردادهای AsyncAPI (Kafka بین‌سرویسی)
│   ├── asyncS1.yaml    # S3↔S1 احراز حساب
│   ├── asyncS2.yaml    # S3↔S2 دفترکل
│   ├── asyncS4.yaml    # S3↔S4 ریسک (Consumer حلقه) ⭐
│   ├── asyncS4Review.yaml # پیشنهاد تصمیم انسانی S4؛ نیازمند تأیید
│   └── asyncS5.yaml    # S3↔S5 تسویه (Provider حلقه) ⭐
├── openapi/
│   └── payment.yaml    # API رو‌به‌فرانت‌اند
├── redocly.yaml        # تنظیمات lint OpenAPI
├── docs/
│   ├── adr/
│   │   └── ADR-0001-kafka-vs-rest.md  # تصمیم معماری
│   ├── sequence-diagram-s3-s4.md      # نمودار تعاملی Consumer
│   └── sequence-diagram-s3-s4.png     # تصویر رندرشده
├── bruno/
│   └── bruno_collection.json  # درخواست‌های نمونه Bruno
├── src/main/java/edu/softwarelab/starter/
│   ├── api/            # REST controllers + exception handler
│   ├── config/         # Kafka config + CorrelationId filter
│   ├── domain/         # Entity, Repository, enums
│   ├── exception/      # Problem Details
│   ├── messaging/      # Kafka producers/consumers + DTOs
│   └── service/        # TransferService (orchestration)
├── src/main/resources/
│   ├── application.properties
│   ├── schema.sql      # DDL
│   └── data.sql        # Seed data
├── src/test/java/      # تست‌ها
├── frontend/           # React + Vite + openapi-fetch
├── docker-compose.yml  # PostgreSQL + Kafka + App + Swagger + Frontend
├── env.example
└── pom.xml
```

## استانداردهای رعایت‌شده

| الزام | وضعیت |
|-------|-------|
| GEN-01: OpenAPI/AsyncAPI | ✅ AsyncAPI برای Kafka، OpenAPI برای فرانت‌اند |
| GEN-02: مسیر /api/v1 | ✅ |
| GEN-03: مبلغ integer ریال | ✅ |
| GEN-04: UUID | ✅ |
| GEN-05: زمان UTC ISO 8601 | ✅ |
| GEN-06: Problem Details (RFC 9457) | ✅ |
| GEN-07: Idempotency-Key | ✅ جدول idempotency_keys |
| GEN-08: X-Correlation-ID | ✅ CorrelationIdFilter + MDC |
| GEN-10: /health + /ready | ✅ |
| GEN-11: لاگ JSON | ✅ |
| GEN-12: PostgreSQL مستقل | ✅ |
| GEN-13: شبا IR | ✅ |
| GEN-15: پورت 8083 | ✅ |


## Database migrations and Kafka acknowledgement safety

This project uses Spring Boot 4.x. The Maven build must include
`spring-boot-starter-flyway` in addition to `flyway-core` and
`flyway-database-postgresql`: Boot 4 moved Flyway auto-configuration into its
own module, so the Flyway engine dependencies alone do not activate migrations.
The application is expected to fail startup if the configured migration cannot
run; do not create the outbox/inbox tables manually or delete the PostgreSQL
volume to work around a migration error.

Kafka result listeners use `AckMode.MANUAL`, not `MANUAL_IMMEDIATE`. The
acknowledgement is queued by the listener and committed by the container after
the listener invocation returns, allowing the listener's database transaction
to commit before the Kafka offset is committed.


پس از callback معتبر APPROVE از S4، S3 از نتیجه Transfer Check موفق اولیه استفاده می‌کند. قرارداد فعلی S1 endpoint احراز هویت service-to-service یا post-review recheck ندارد و callback نیز Customer Access Token را حمل نمی‌کند؛ S3 هم توکن مشتری/Refresh Token را نگهداری نمی‌کند. بنابراین S3 ادعای revalidation جدید پس از بررسی انسانی ندارد و این محدودیت را در رویداد ممیزی با `NOT_AVAILABLE_IN_AGREED_PROVIDER_CONTRACT` ثبت می‌کند. هرگونه revalidation آتی نیازمند قرارداد جدید و تأیید دو تیم است؛ جزئیات در [docs/contracts/S1-post-review-transfer-recheck.md](docs/contracts/S1-post-review-transfer-recheck.md) به‌عنوان قابلیت پشتیبانی‌نشده ثبت شده است.
