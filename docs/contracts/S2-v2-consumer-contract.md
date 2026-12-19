> **سند تاریخی و superseded:** این نسخه v2 دیگر قرارداد فعال نیست. از 2026-12-18، نسخه v3.0.0 و مرز S6-owned Reverse مبنای مصرف S3 است. S3 مجاز به اجرای مستقیم Reverse یا استفاده از ledger.reverse نیست. سند جاری: [S2 v3.0.0](S2-v3-consumer-contract.md). محتوای زیر فقط برای traceability تصمیم‌ها و migrations قبلی نگهداری شده است.

# S2 v2.0.0 — قرارداد مصرف‌کننده S3

- Provider: S2 (Ledger & Inventory)
- Consumer: S3 (Payment Orchestration)
- Baseline اعلام‌شده توسط Provider: 2026-12-12
- Source: `s2-s3-v2.md` و `s2-s3-handoff.fa.md` تحویل‌شده به تیم S3
- وضعیت: قرارداد provider تکمیل‌شده در تغییرات محلی S2؛ فعال‌سازی مشترک منوط به merge/deploy، migration، credential و پذیرش S3 است.

## احراز هویت و مجوزها

S2 یک service token تصادفی و opaque صادر می‌کند. S3 آن را به شکل `Authorization: Bearer <token>` روی HTTPS می‌فرستد. این توکن JWT یا OAuth token نیست؛ S2 فقط SHA-256 hash را نگهداری می‌کند. S3 باید مقدار اصلی را فقط در secret store/environment نگهدارد و هرگز آن را در Git، Jira، browser code یا log قرار ندهد.

مجوزهای لازم:

| عملیات | Scope |
|---|---|
| Create/Get Hold، Capture، Release | `ledger.holds` |
| Transfer/operation inquiry و readهای ledger | `ledger.read` |
| Reverse | `ledger.reverse` |

S3 نباید scopeهای `ledger.post` یا `ledger.accounts` دریافت کند. اعتبارنامه نامعتبر/منقضی/لغوشده 401 و هویت معتبر بدون scope لازم 403 می‌گیرد. خطاها Problem Details هستند و Correlation ID را حفظ می‌کنند.

## Endpointها

تمام مبلغ‌ها عدد صحیح IRR هستند. تمام payment POSTها باید Idempotency-Key غیرخالی با طول 1 تا 128 داشته باشند و `X-Correlation-ID` را حفظ کنند.

| Method | Path | نتیجه |
|---|---|---|
| POST | `/api/v1/holds` | ایجاد Hold و رزرو وجه؛ 201 |
| GET | `/api/v1/holds/{holdId}` | خواندن وضعیت Hold؛ 200 |
| POST | `/api/v1/holds/{holdId}/capture` | مصرف اتمیک Hold و ثبت سند انتقال؛ 200 |
| POST | `/api/v1/holds/{holdId}/release` | آزادسازی Hold؛ 200 |
| POST | `/api/v1/journal-entries/{entryId}/reverse` | برگشت کامل سند؛ 201 |
| GET | `/api/v1/transfers/{transferId}/operations` | Snapshot وضعیت مالی transfer؛ 200 |
| GET | `/api/v1/operations?operation=...&idempotency_key=...` | بازیابی پاسخ اصلی operation و وضعیت فعلی transfer؛ 200 |

Inquiry دوم از operationهای `HOLD`، `CAPTURE`، `RELEASE` و `REVERSE` پشتیبانی می‌کند. مقدار idempotency key باید در query URL-encode شود. پاسخ موفق receipt دارای `status=COMMITTED`، `http_status`، `response` (پاسخ موفق اصلی) و `transfer` (snapshot جاری) است. وضعیت Hold در response اصلی و transfer جاری می‌تواند متفاوت باشد.

## Idempotency و نتیجه نامعلوم

- کلیدها در scope هر operation هستند؛ key/body دقیق باید در S3 پیش از ارسال persist شود.
- همان key و همان body پاسخ موفق قبلی را حداقل 24 ساعت replay می‌کند.
- body یا resource متفاوت با همان key برابر `409 IDEMPOTENCY_KEY_REUSED` است.
- timeout، disconnect، 5xx و نبود پاسخ outcome نامعلوم هستند؛ timeout سمت client commit سمت S2 را rollback یا cancel نمی‌کند.
- در outcome نامعلوم، همان request با همان key و همان body retry شود یا از Inquiry استفاده شود. هرگز key جدید نسازید.
- 404 در Inquiry فقط می‌گوید نتیجه commit‌شده‌ای در لحظه مشاهده نشده است؛ ثابت نمی‌کند درخواست اولیه نمی‌تواند بعداً commit شود.
- اگر outage ادامه داشت Saga باید pending بماند و recovery انجام شود. بعد از پنجره retention، قبل از هر mutation با transfer ID و journal referenceها reconcile شود.

## Capture و شناسه سند

Capture برای `INTERNAL` حساب مقصد را بستانکار می‌کند و برای `EXTERNAL` حساب سیستمی CLEARING را. حساب مسدود مبدأ/مقصد باعث 422 `ACCOUNT_BLOCKED` می‌شود و Hold مصرف نمی‌شود. Hold منقضی قابل Capture نیست.

شناسه سند Capture در wire response دقیقاً `capture_entry_id` است؛ املای `captured_entry_id` در مستند v1 اشتباه بوده و نباید در S3 استفاده شود.

## Release

Release روی حساب مسدود مجاز است. Hold با وضعیت RELEASED یا EXPIRED با پاسخ 200 بدون تغییر برمی‌گردد. Hold با وضعیت CAPTURED با 409 `HOLD_ALREADY_CAPTURED` رد می‌شود و باید در صورت نیاز با Reverse جبران شود، نه Release. تکرار Release با کلید جدید نیز نباید وجه را دوباره آزاد کند.

## Reverse

Reverse فقط full reversal است؛ partial reversal پشتیبانی نمی‌شود. Body:

```json
{"reason":"Settlement rejected","case_id":"optional-case"}
```

Reason اجباری با طول 1 تا 300 و case_id اختیاری با حداکثر 128 کاراکتر است. سند جدید، جهت مخالف، مبلغ/واحد یکسان، original reference و `reverses_entry_id` را نگه می‌دارد؛ سند اصلی immutable است.

حساب مسدود مانع Reverse نیست، اما book balance مشتری پس از عملیات باید حداقل برابر funds held بماند؛ در غیر این صورت 422 `INSUFFICIENT_FUNDS` با rollback کامل. سند اصلی فقط یک بار reverse می‌شود؛ key جدید پس از برگشت موفق 409 `ENTRY_ALREADY_REVERSED` می‌گیرد و تلاش برای Reverse سند reversal با 409 `ENTRY_NOT_REVERSIBLE` رد می‌شود. همان key/body پاسخ 201 و reversal ID قبلی را بازمی‌گرداند.

## Transfer Inquiry و Saga recovery

Transfer inquiry، Hold و Capture و Reversal را در یک SQL statement از primary database می‌خواند و به RabbitMQ وابسته نیست. Snapshot در لحظه مشاهده authoritative است، نه پیش‌بینی وضعیت‌های بعدی. Stateهای کلی:

- ACTIVE: Hold ایجاد شده و هنوز به deadline نرسیده.
- RELEASED: Hold بدون Capture آزاد شده.
- EXPIRED: deadline گذشته؛ worker ممکن است هنوز persisted state را ACTIVE نگه داشته باشد.
- CAPTURED: Capture journal commit شده.
- REVERSED: reversal کامل commit شده؛ Hold همچنان CAPTURED است و هر دو journal ارائه می‌شوند.

در recovery، قبل از تصمیم Saga snapshot transfer بررسی شود. Transfer کپچر‌شده Release نمی‌شود؛ اگر compensation لازم و مجاز بود، Reverse انجام می‌شود. UNKNOWN هرگز خودکار به RELEASE یا REVERSE تبدیل نمی‌شود.

## شواهد و rollout

S2 در handoff خود 125 تست موفق، صفر ناموفق و صفر skipped را برای suite خودش گزارش کرده است. این اعداد شواهد Provider هستند و جایگزین تست‌های مصرف‌کننده S3 یا تست مشترک نمی‌شوند.

S2 اعلام کرده پیش از integration مشترک باید merge/deploy تغییرات، اجرای همه migrationها (از جمله `20261212130000_AddReversalCaseId`)، تنظیم secret hash سمت S2 و تبادل خصوصی token/HTTPS URL سمت S3 انجام شود. پذیرش رسمی قرارداد و نتیجه تست مشترک باید ثبت شود.

Kafka تا تکمیل adapter REST، Saga routing سراسری، Inquiry/recovery، credential واقعی و تست مشترک default باقی می‌ماند. پیگیری در Jira: `KAN-104`، `KAN-109`، `KAN-110` و `KAN-112`.
