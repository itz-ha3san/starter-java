# گزارش آزمایشگاه مهندسی نرم‌افزار — جلسه ۹
## پایایی و رخدادها — سرویس S3 Payment

> وضعیت شواهد: بخش‌های کد و تست خودکار در این شاخه پیاده‌سازی شده‌اند. اجرای دستی Chaos روی Compose و سه اجرای M8 در محیط فعلی انجام نشده‌اند؛ به همین دلیل نتیجهٔ مشاهده‌شده برای آن‌ها جعل یا حدس زده نشده است. Compose فعلی فقط S3، PostgreSQL و Kafka دارد و image/سرویس S2 و S5 در آن تعریف نشده است.

## ۱. سیاست ارتباط

سند سیاست ارتباط و جدول کامل مقصدها، timeoutها، retry، دلیل امن بودن replay، رفتار شکست نهایی، فایل کد و تست‌ها در [docs/resilience.md](../resilience.md) قرار دارد. خلاصهٔ تصمیم‌های مهم:

- فراخوانی S1 یک POST بدون Idempotency-Key است؛ بنابراین با وجود timeout محدود، retry خودکار ندارد.
- POST ارزیابی ریسک S4 با شناسهٔ ثابت ردیف outbox به‌عنوان Idempotency-Key تا حداکثر سه تلاش retry می‌شود.
- Login و Refresh توکن S4 به‌صورت کور retry نمی‌شوند؛ Refresh توکن چرخشی است.
- فرمان‌های مالی S2/S5 از outbox پایدار ارسال می‌شوند. failure در ارسال، فرمان را حذف نمی‌کند و با backoff/jitter دوباره pending می‌شود.
- UNKNOWN/PENDING در S2/S5 معادل شکست قطعی نیست و به‌تنهایی مجوز آزادسازی وجه یا تأیید انتقال نیست.

## ۲. رفتار در خرابی همسایه‌ها

### سناریوی ۱ — S4 از دسترس خارج است

**دستور پیشنهادی برای Compose محلی** (با در دسترس بودن S1 و تنظیم credential معتبر S4 در حالت عادی):

```bash
docker compose --env-file env.example down
S4_RSK_BASE_URL=http://127.0.0.1:9 S4_RSK_MAX_ATTEMPTS=3 \
  docker compose --env-file env.example up -d --build
docker compose --env-file env.example ps
docker compose --env-file env.example logs -f app
```

**رفتار مورد انتظار طبق سند:** هیچ انتقالی به‌صورت خودکار APPROVE نمی‌شود؛ تصمیم ریسک unresolved باقی می‌ماند و دستور HoldFunds به S2 ارسال نمی‌شود. پس از برقراری S4، outbox همان assessment را با همان Idempotency-Key تحویل می‌دهد.

**رفتار مشاهده‌شده در اجرای دستی:** اجرا نشده است. در Compose فعلی، سرویس مستقل S4 وجود ندارد و این آزمایش با override کردن آدرس S4 قابل آماده‌سازی است؛ اما در این نوبت اجرای محلی Compose و ارسال تراکنش با S1 واقعی انجام نشده است. شواهد خودکار مرتبط: S4RiskAssessmentClientTest.retriesTransientAssessmentWithTheSameIdempotencyKeyAndCorrelationId آزمون ۵۰۳، دو تلاش ناموفق و پاسخ موفق در تلاش سوم را با همان کلید و correlation ID بررسی می‌کند.

### سناریوی ۲ — S2 در دسترس نیست یا دیر جواب می‌دهد

**دستور پیشنهادی برای شبیه‌سازی اختلال مسیر broker**:

```bash
docker compose --env-file env.example stop kafka
# یک انتقال آزمایشی را با S1 و S4 در دسترس ثبت کنید.
docker compose --env-file env.example logs --since=2m app
docker compose --env-file env.example start kafka
docker compose --env-file env.example logs -f app
```

**رفتار مورد انتظار طبق سند:** درخواست S3 پذیرفته و در وضعیت انتظار نگهداری می‌شود؛ مبلغ به‌طور قطعی جابه‌جا نمی‌شود. پس از برگشت dependency، فرمان durable دوباره ارسال می‌شود. S3 فقط بعد از پاسخ typed از S2 اجازهٔ ورود به FUNDS_RESERVED و برای انتقال بیرونی ورود به CLEARING را می‌دهد.

**رفتار مشاهده‌شده در اجرای دستی:** اجرا نشده است. خاموش کردن Kafka تنها اختلال transport را شبیه‌سازی می‌کند و جایگزین خاموش کردن خود S2 نیست. برای آزمون کامل باید image یا stub تأییدشدهٔ S2 روی Compose متصل شود؛ چنین سرویسی در docker-compose.yml فعلی موجود نیست. تست خودکار S1 برای تأخیر همسایه، با WireMock پاسخ را ۳۰۰۰ میلی‌ثانیه به تأخیر می‌اندازد و S1 read-timeout برابر ۳۵۰ میلی‌ثانیه است؛ تست باید در کمتر از ۱۲۰۰ میلی‌ثانیه برگردد و دقیقاً یک درخواست HTTP ثبت شود. تست S2SettlementResultService نیز UNKNOWN را غیرنهایی نگه می‌دارد.

**Correlation ID و log:** برای هر درخواست/تلاش HTTP، destination، شمارهٔ تلاش، نتیجه و correlation ID ثبت می‌شود. relay برای outbox نیز target، attempt، message ID و correlation ID را log می‌کند. در این گزارش log دستی با correlation ID ثبت نشده، چون سناریوهای Compose بالا اجرا نشده‌اند.

## ۳. رخداد و Webhook

### خروجی S3 به S5

- نام پیام: ExecuteExternalTransfer.v3
- Routing key/topic فعلی قرارداد: lab.s3.s5.command.transfer.external.v3
- Producer: S3-PAY
- Message type و operation_id برای هر transfer-step پایدار هستند؛ message_id نیز deterministic ساخته شده و replay همان command را حفظ می‌کند.

نمونهٔ بدنهٔ مطابق قرارداد (نمونهٔ مستنداتی است، نه capture از اجرای دستی):

```json
{
  "message_id": "810e79bb-5651-3a10-9df5-708ea0f0776d",
  "schema_version": "3.0",
  "transaction_id": "0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b",
  "correlation_id": "f18c2e22-80c8-4e1f-bc73-1ccfc21d1c9f",
  "occurred_at": "2026-12-05T13:00:00Z",
  "producer": "S3-PAY",
  "message_type": "ExecuteExternalTransfer.v3",
  "operation_id": "14f6d8b4-63b0-3db3-b7c0-d2423ae0f290",
  "data": {
    "dest_iban": "IR430120000000000000000001",
    "amount": 2500000,
    "currency": "IRR"
  }
}
```

### ورودی S5 به S3

- Event/message: ExecuteExternalTransferResult.v3
- Header: X-LabBank-Event-Id که دقیقاً برابر body.message_id است و در retry ثابت می‌ماند.
- مسیر consumer در S3: POST /api/v1/webhooks/s5/settlement
- Envelope correlation ID باید با X-Correlation-ID (در صورت ارسال) برابر باشد.
- شناسه و canonical payload hash در processed_events ذخیره می‌شود. تکرار دقیق، ۲۰۰ و no-op؛ استفادهٔ مجدد از event ID با payload/transfer متفاوت، ۴۰۹ IDEMPOTENCY_KEY_REUSED.
- علاوه بر inbox هر رخداد، اولین تصمیم قطعی SETTLED یا FAILED/REJECTED در s5_final_decisions با کلید یکتای transfer_id ثبت append-only می‌شود. رخداد قطعی بعدی با همان نتیجه no-op و رخداد متناقض یا خارج از ترتیب audit و ۲۰۰/IGNORED می‌شود؛ در نتیجه برای یک transfer همزمان Capture و Release ایجاد نمی‌شود.
- پس از تأیید HELD از S2، دستور بیرونی S5 در outbox ثبت و وضعیت به CLEARING تغییر می‌کند؛ تأخیر پاسخ S5 این وضعیت را حفظ می‌کند. فقط S2 CAPTURED یا RELEASED انتقال را نهایی می‌کند.
- رخداد دیررس برای transfer نهایی فقط audit می‌شود و وضعیت نهایی را تغییر نمی‌دهد.

نمونهٔ نتیجهٔ SETTLED (نمونهٔ قرارداد، نه capture دستی):

```json
{
  "message_id": "0192f5a0-8a11-7b6c-8e4d-1a2b3c4d5e6f",
  "schema_version": "3.0",
  "transaction_id": "0192f5a0-7c1e-7d3a-9b2f-3c4d5e6f7a8b",
  "correlation_id": "f18c2e22-80c8-4e1f-bc73-1ccfc21d1c9f",
  "causation_id": "810e79bb-5651-3a10-9df5-708ea0f0776d",
  "occurred_at": "2026-12-05T13:10:00Z",
  "producer": "S5-STL",
  "message_type": "ExecuteExternalTransferResult.v3",
  "operation_id": "14f6d8b4-63b0-3db3-b7c0-d2423ae0f290",
  "outcome": "APPLIED",
  "data": {
    "dest_iban": "IR430120000000000000000001",
    "amount": 2500000,
    "currency": "IRR",
    "external_reference": "S5-DEMO-REFERENCE-001",
    "status": "SETTLED",
    "updated_at": "2026-12-05T13:10:00Z"
  }
}
```

نتیجهٔ دستی جدول بخش ۴: اجرا نشده؛ S5 در Compose موجود نیست و قرارداد HTTP callback نیز هنوز نیازمند تأیید provider است. نتیجهٔ خودکار مربوط به duplicate، out-of-order و شروع compensation در S5SettlementResultServiceTest اضافه شده است.

## ۴. طراحی Idempotency

### POST /api/v1/transfers

- کلید در ستون transfers.idempotency_key با unique index ذخیره می‌شود؛ hash بدنه در request_hash نگهداری می‌شود.
- پاسخ اولیهٔ POST به‌صورت immutable در idempotency_responses.response_snapshot ذخیره می‌شود.
- ردیف transfer و پاسخ snapshot در transaction پایگاه داده ثبت می‌شوند. ساخت transfer از INSERT ... ON CONFLICT DO NOTHING استفاده می‌کند.
- snapshot حذف یا update نمی‌شود؛ بنابراین از حداقل ۲۴ ساعت مقرر بیشتر نگه داشته می‌شود. هیچ cleanup jobی در کد فعلی وجود ندارد.
- دو درخواست همزمان با یک کلید نمی‌توانند دو transfer بسازند: unique constraint و INSERT ... ON CONFLICT DO NOTHING یک برنده ایجاد می‌کند؛ درخواست دیگر canonical transfer و snapshot را می‌خواند.
- همان کلید و همان request hash، همان پاسخ ذخیره‌شده را می‌دهد. همان کلید با body متفاوت، ۴۰۹ IDEMPOTENCY_KEY_REUSED می‌دهد.

### پیام‌ها و Webhookها

- مصرف‌کنندهٔ S2: processed_messages با کلید اصلی (consumer_name,message_id).
- مصرف‌کنندهٔ S5: processed_events با کلید اصلی (consumer_name,event_id)، همراه transfer_id و SHA-256 payload hash.
- ثبت inbox و اثر business در همان transaction هستند؛ ACK Kafka فقط پس از برگشت موفق متد transactional انجام می‌شود.
- update/delete جدول inbox و snapshot پاسخ با trigger ممنوع است.

## ۵. نمونهٔ Timeout که معنی آن «نمی‌دانم» است

S3 درخواست POST ارزیابی ریسک S4 را از طریق outbox می‌فرستد. ممکن است S4 درخواست را ثبت کرده باشد اما پاسخ در مسیر برگشت timeout شود. در این حالت S3 نباید فرض کند assessment انجام نشده و انتقال جدیدی بسازد. ردیف outbox pending می‌ماند و همان message UUID به‌عنوان Idempotency-Key در تلاش بعدی استفاده می‌شود؛ S4 باید همان پاسخ اولیه را replay کند. تا دریافت پاسخ معتبر، انتقال در وضعیت غیرنهایی RISK_CHECKING می‌ماند. اگر تصمیم S4 برابر REVIEW باشد، انتقال در RISK_MANUAL_REVIEW/PENDING_REVIEW می‌ماند تا callback انسانی APPROVE/REJECT را روشن کند. در هیچ‌کدام از این حالت‌ها صرف timeout موجب HoldFunds یا release نمی‌شود.

در مسیر S5 نیز UNKNOWN/PENDING غیرنهایی می‌ماند. S5 SETTLED فقط CaptureFunds را enqueue می‌کند و S3 تا دریافت CAPTURED از S2 وضعیت نهایی نمی‌گیرد؛ S5 FAILED/REJECTED فقط درخواست ReleaseFunds می‌سازد و انتقال تا RELEASED در COMPENSATING می‌ماند.

## ۶. سه اجرای M8 — انتقال بیرونی

| اجرا | سناریو مورد انتظار | نتیجهٔ این تحویل |
|---|---|---|
| ۱ — عادی | یک انتقال با S5 SETTLED و یک انتقال ردشده با IBAN ختم‌شونده به ۰۰۰۰؛ ماندهٔ S2 کنترل شود | اجرا نشده: image/سرویس S2 و S5 در Compose فعلی وجود ندارند. |
| ۲ — تأخیر ۱۰ ثانیه‌ای S5 | پاسخ اولیه منتظر S5 نمی‌ماند؛ transfer در CLEARING می‌ماند؛ با Webhook نهایی می‌شود؛ ماندهٔ S2 کنترل شود | اجرا نشده: شبیه‌ساز و تنظیم تأخیر S5 در این مخزن/Compose حاضر نیست. |
| ۳ — Webhook تکراری و خارج از ترتیب | وضعیت نهایی فقط یک بار تعیین شود؛ capture/release در S2 فقط یک بار اجرا شود | تست واحد هر دو ترتیب متناقض و تست PostgreSQL برای تصمیم نهایی append-only اضافه شده‌اند؛ اجرای end-to-end با S5/S2 روی Compose انجام نشده است. |

## موارد نیازمند تکمیل بیرون از این مخزن

- S2 باید topic/schema و پیام‌های HoldFunds/CaptureFunds/ReleaseFunds را تأیید کند و image یا محیط قابل اجرا بدهد.
- S5 باید مسیر Webhook، authentication/signature، key rotation، event ID و retry/timeout را تأیید کند و سه اجرای M8 را با S2 فراهم کند.
- فایل فشردهٔ همراه تمرین (templateهای report/resilience، SQL، RabbitMQ و code snippets) در این گفت‌وگو در دسترس نبود؛ بنابراین این دو سند بر اساس PDF و فایل‌های واقعی مخزن نوشته شده‌اند، نه قالب غایب.
- پس از اجرای دستی دو سناریوی خرابی و سه اجرای M8، باید status code، X-Correlation-ID و log واقعی جایگزین سطرهای «اجرا نشده» شود.
