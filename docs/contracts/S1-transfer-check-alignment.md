# هم‌ترازی قرارداد جدید S1 Transfer Check با امنیت Owner در S3

تاریخ دریافت سند: 2026-12-14

منبع: `docs/contracts/source/s1-transfer-check.openapi.yaml`، نسخه OpenAPI `1.0.0`

وضعیت: **ناسازگاری باز؛ نیازمند تأیید و اصلاح Provider**

## قرارداد دریافت‌شده از S1

عملیات `POST /api/v1/accounts/transfer-check` با Customer Access Token احراز هویت می‌شود. طبق توضیح رسمی OpenAPI، فقط S1 این توکن را می‌خواند و S3 باید آن را بدون decode یا verify به S1 forward کند. پاسخ موفق شامل `source.account_id`، `source.active` و `source.limit` است؛ `source.owner_id` در Schema و مثال‌های پاسخ وجود ندارد.

## الزام امنیتی موجود در S3

در `docs/contracts/S1-owner-jwt.md` و پیاده‌سازی `S1TransferAccountCheckService.verifyOwnerBinding`، S3 مالک احرازشده از Owner JWT مستقل (RS256) را با مالک واقعی حسابی که S1 از روی Customer Access Token شناسایی کرده مقایسه می‌کند. نبود `source.owner_id` در پاسخ، عمداً خطای dependency ایجاد می‌کند و پیش از ایجاد Transfer/Outbox مانع ادامه می‌شود.

این دو قرارداد در وضعیت فعلی قابل جمع نیستند: S3 مجاز نیست Customer Access Token را decode/verify کند و پاسخ جدید S1 نیز شناسه مالک حساب را برنمی‌گرداند. حذف Owner binding یا استخراج مالک از Customer Token در S3، تضعیف امنیت و تغییر قرارداد مصوب قبلی خواهد بود؛ بنابراین انجام نمی‌شود.

## اقدام موردنیاز از S1

یکی از دو راه باید به‌صورت رسمی و در OpenAPI/تست Provider تأیید شود:

1. افزودن `source.owner_id` به پاسخ 200 (UUID و required)، با تضمین اینکه S1 آن را از مالکیت حساب پس از اعتبارسنجی Customer Access Token برمی‌گرداند؛ یا
2. ارائه یک سازوکار مورداعتماد جایگزین که S3 بتواند binding دو credential مستقل را بدون خواندن یا اعتبارسنجی Customer Access Token اثبات کند.

تا آن زمان، کنترل fail-closed در S3 حفظ می‌شود. تسک پیگیری: `KAN-111`.

## تفسیر سقف انتقال صفر

Schema جدید S1 برای `source.limit.amount` مقدار صحیح با `minimum: 0` را مجاز می‌داند. مقدار صفر پاسخ نامعتبر یا اختلال S1 نیست؛ یعنی منبع برای این نوع انتقال سقف قابل استفاده‌ای ندارد. S3 آن را پس از اعتبارسنجی پاسخ، به رد کسب‌وکاری (`TransferNotAllowedException`: مبلغ انتقال از limit بیشتر است) نگاشت می‌کند، نه `S1UnavailableException` و پاسخ 503.

این تطبیق در `S1AccountClient` و تست‌های داخلی/خارجی WireMock اعمال شده است.

## سایر قواعد سازگار

- قالب شبای منبع/مقصد: `IR` به‌علاوه 24 رقم ASCII.
- ترتیب بررسی Provider: مبدأ وجود ندارد → 404؛ توکن نامعتبر برای مبدأ → 401؛ مقصد ناموجود → 200 با `destination.found=false`؛ مقصد موجود → 200 با وضعیت.
- `active=true` تنها در صورت فعال بودن حساب و مالک است.
- مبلغ/limit عدد صحیح IRR است؛ استفاده از float مجاز نیست.
- S3 فقط Customer Access Token را در درخواست S1 forward می‌کند و آن را در جای دیگری نگهداری یا log نمی‌کند.

## نکته درباره مدل سند

فایل OpenAPI دریافت‌شده باید بدون تغییر محتوایی در مسیر `source/s1-transfer-check.openapi.yaml` نگهداری شود. فایل قبلی `openapi/S1.yaml` در مخزن، قرارداد تجمیعی بزرگ‌تری است و به‌تنهایی نباید جایگزین نسخه دریافتی Provider تلقی شود.


## شواهد تست مصرف‌کننده در S3

تست‌های regression سمت مصرف‌کننده در PR مربوط به KAN-111 موارد زیر را اثبات می‌کنند:

- پاسخ 200 بدون `source.owner_id` در مسیر داخلی و خارجی fail-closed می‌شود.
- `source.owner_id` با قالب UUID نامعتبر به‌عنوان پاسخ ناقص/ناسازگار Provider رد می‌شود.
- اختلاف مالک S1 با Owner JWT پیش از ذخیره Transfer یا enqueue کردن فرمان ریسک رد می‌شود.
- نبود Owner ID در پاسخ خارجی نیز پیش از هر write یا outbox dispatch رد می‌شود.

این تست‌ها تضمین رفتار امن S3 هستند و جایگزین پذیرش Provider نیستند. KAN-111 فقط پس از انتشار OpenAPI اصلاح‌شده و پاسخ واقعی S1 که `source.owner_id` را طبق قرارداد برمی‌گرداند، قابل بستن است.
