# هم‌ترازی نهایی قرارداد S1 و S3 — Transfer Check نسخه 1.1.0

تاریخ تثبیت: 2026-12-17

وضعیت: **حل‌شده در سطح قرارداد و پیاده‌سازی مصرف‌کننده**

منابع رسمی Provider:
- `docs/contracts/source/s1-account.openapi.yaml`
- `docs/contracts/source/s1-transfer-check.openapi.yaml` — OpenAPI 3.1.0، نسخه 1.1.0
- `openapi/S1.yaml` — نسخه مورد استفاده Consumer در S3

## قرارداد احراز هویت مشترک

S1 فقط Customer Access Token را صادر می‌کند:
- Login: `POST /api/v1/auth/login`
- Refresh: `POST /api/v1/auth/refresh`
- توکن Access از نوع JWT با الگوریتم HS256 است؛ Secret فقط در S1 نگهداری می‌شود.
- Claimها شامل `sub` (UUID کاربر)، `type=access`، `ver`، `iat` و `exp` هستند.
- اعتبار Access Token پانزده دقیقه و Refresh Token هفت روز است.
- Refresh Token برای endpointهایی که Access Token می‌خواهند پذیرفته نمی‌شود.
- مسدود یا غیرفعال شدن کاربر توکن‌های او را نامعتبر می‌کند و S1 پاسخ 401 می‌دهد.
- S3 حق Decode/Verify کردن Customer Access Token را ندارد.

برای هر درخواست مالک‌محور به S3، کلاینت فقط این هدر را می‌فرستد:

`Authorization: Bearer <S1 Customer Access Token>`

S3 همان توکن را بدون ذخیره‌سازی یا log به `GET /api/v1/auth/me` می‌فرستد و فقط UUID کاربر (`User.id`) و وضعیت فعال او را مصرف می‌کند. پاسخ پروفایل S1 فقط در حافظه درخواست استفاده می‌شود؛ سایر اطلاعات پروفایل وارد مدل یا logهای S3 نمی‌شوند.

## قرارداد Transfer Check

Endpoint:

`POST /api/v1/accounts/transfer-check`

S3 همان Customer Access Token را با هدر استاندارد زیر به S1 ارسال می‌کند:

`Authorization: Bearer <S1 Customer Access Token>`

S1 مالکیت حساب مبدأ را خودش با دیتابیس بررسی می‌کند. پاسخ موفق 200 باید شامل فیلدهای الزامی زیر باشد:

- `source.account_id`: UUID حساب مبدأ
- `source.owner_id`: UUID مالک واقعی حساب از دیتابیس S1
- `source.active`: فقط وقتی true است که حساب و مالک هر دو ACTIVE باشند
- `source.limit.amount`: عدد صحیح IRR با حداقل صفر
- `destination.found`, `destination.account_id`, `destination.active`

S3 مقدار `source.owner_id` را با UUID دریافت‌شده از `/auth/me` مقایسه می‌کند. در صورت نبودن، malformed بودن یا عدم تطابق، درخواست قبل از ذخیره Transfer یا enqueue کردن Outbox رد می‌شود.

ترتیب check سمت S1:
1. مبدأ ناموجود → 404، بدون بررسی بعدی.
2. توکن نامعتبر/منقضی/Refresh یا متعلق به مالک دیگری → 401.
3. مقصد ناموجود → 200 با `destination.found=false` و اطلاعات کامل مبدأ.
4. مقصد موجود → 200 با وضعیت و شناسه مقصد.

مقدار صفر limit داده معتبر است؛ انتقال با مبلغ مثبت در S3 به‌عنوان رد کسب‌وکاری ثبت می‌شود، نه خطای 503.

## دامنه endpointهای توافق‌شده و ردشده

توافق‌شده:
- `GET /api/v1/auth/me`
- `POST /api/v1/accounts/transfer-check`
- `POST /api/v1/auth/login`
- `POST /api/v1/auth/refresh`

پیاده‌سازی نمی‌شوند چون خارج از سند و قرارداد توافق‌شده هستند:
- `POST /api/v1/auth/s3-owner-token`
- `GET /.well-known/jwks.json`
- `POST /api/v1/auth/service-token`
- `POST /api/v1/accounts/transfer-recheck`

## رفتار بعد از تأیید انسانی S4

Callback غیرهم‌زمان S4 Customer Access Token مشتری را حمل نمی‌کند. S3 نیز توکن مشتری یا Refresh Token را در دیتابیس/Outbox نگه نمی‌دارد. با توجه به اینکه S1 endpoint Service Token و Revalidation را ارائه نمی‌کند، S3 بعد از APPROVE نمی‌تواند Transfer Check جدیدی را با هویت مشتری اجرا کند. رفتار توافق‌شده این است که S3 پس از callback معتبر از نتیجه Transfer Check اولیه استفاده کند و revalidation جدیدی را ادعا نکند. رویداد ممیزی این محدودیت را ثبت می‌کند. افزودن revalidation آینده نیازمند قرارداد جدید و تأیید دو تیم است.

## TLS و محیط عملیاتی

Customer Access Token یک Bearer credential است. ارسال آن به S1 از طریق HTTP در محیط غیرمحلی قابل قبول نیست. S3:
- در production، HTTPS را برای `S1_BASE_URL` اجباری می‌کند.
- redirect را دنبال نمی‌کند تا Authorization به مقصد دیگری ارسال نشود.
- `S1_ALLOW_INSECURE_HTTP` را فقط برای محیط توسعه/Staging فاقد TLS می‌پذیرد؛ این متغیر باید در production برابر false باشد.
- توکن را در log، trace، database، event، outbox یا metric ذخیره نمی‌کند.

Staging فعلی S1 که صرفاً HTTP است، تنها با گزینه صریح توسعه‌ای قابل تست است و برای production readiness کافی نیست.

## تست‌های مصرف‌کننده

تست‌های WireMock سمت S3 باید این موارد را ثابت کنند:
- `/auth/me` با Customer Access Token معتبر، شناسه canonical کاربر را برمی‌گرداند.
- 401/403 از S1 به 401 در S3 نگاشت می‌شود.
- پاسخ Transfer Check بدون owner_id یا با owner_id malformed fail-closed است.
- owner mismatch قبل از ذخیره Transfer یا Outbox رد می‌شود.
- مبدأ ناموجود 404، توکن نامعتبر 401، مقصد ناموجود 200، وضعیت غیرفعال و limit صفر مطابق قرارداد تفسیر می‌شوند.
- token در persistence و log ظاهر نمی‌شود.


## سابقه تاریخی — اختلاف نسخه قبلی 1.0.0 (منسوخ‌شده)

بخش زیر سابقه وضعیت اولیه در 2026-12-14 را نگه می‌دارد و دیگر توصیف‌کننده قرارداد فعال یا پیاده‌سازی فعلی نیست.

تاریخ دریافت سند اولیه: 2026-12-14

منبع اولیه: `docs/contracts/source/s1-transfer-check.openapi.yaml`، نسخه OpenAPI `1.0.0`

وضعیت آن زمان: **ناسازگاری باز؛ نیازمند تأیید و اصلاح Provider**

## قرارداد دریافت‌شده از S1

عملیات `POST /api/v1/accounts/transfer-check` با Customer Access Token احراز هویت می‌شود. طبق توضیح رسمی OpenAPI، فقط S1 این توکن را می‌خواند و S3 باید آن را بدون decode یا verify به S1 forward کند. پاسخ موفق شامل `source.account_id`، `source.active` و `source.limit` است؛ `source.owner_id` در Schema و مثال‌های پاسخ وجود ندارد.

## الزام امنیتی موجود در S3

در طراحی اولیه، S3 قرار بود مالک احرازشده از Owner JWT مستقل را با مالک واقعی حساب مقایسه کند. آن طراحی در 2026-12-17 superseded شد: مطابق قرارداد فعال، S3 مالک canonical را از `GET /api/v1/auth/me` می‌گیرد و آن را با `source.owner_id` پاسخ Transfer Check تطبیق می‌دهد.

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
- اختلاف مالک بین `/auth/me` و `source.owner_id` پیش از ذخیره Transfer یا enqueue کردن Outbox رد می‌شود.
- نبود Owner ID در پاسخ خارجی نیز پیش از هر write یا outbox dispatch رد می‌شود.

این تست‌ها تضمین رفتار fail-closed سمت Consumer هستند. قرارداد Provider اکنون نسخه 1.1.0 است و پاسخ رسمی باید `source.owner_id` را برگرداند؛ KAN-111 پس از merge شدن PR و تأیید اجرای مشترک قابل بستن است.
