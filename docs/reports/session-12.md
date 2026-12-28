# گزارش جلسه ۱۲ — S3 (Payment Orchestration Service)

> مرجع جزئیات: `docs/threat-model.md`، `docs/security.md` و `docs/security-attack-tests.md` (در PR #141).

## ۱. پنج تهدید اصلی

| تهدید | دسته‌ی STRIDE | راهکار | آزمون حمله |
|---|---|---|---|
| جعل یا انقضای توکن مشتری در ایجاد و خواندن انتقال | Spoofing | پذیرش فقط Bearer token، بررسی امضا/انقضا/وضعیت حساب در S1 (`/auth/me`) و تطبیق `owner_id` با `transfer-check` | `TransferControllerMvcTest.createTransferRejectsMissingCustomerBearerToken`, `createTransferRejectsCustomerTokenRejectedByS1` |
| جعل یا دستکاری بدنه/سرآیند وب‌هوک نتیجه‌ی تسویه از S5 | Tampering | بررسی HMAC-SHA256 روی بایت خام قبل از پارس JSON، بازه‌ی ۵ دقیقه (`PAY-NFR-03`)، مقایسه‌ی زمان-ثابت، پشتیبانی از کلید فعلی/قبلی و تطبیق `X-LabBank-Event-Id` و `X-Correlation-ID` با پاکت امضاشده (PR #143) | `S5SettlementWebhookControllerTest.rejectsMissingOrInvalidSignatureBeforeProcessingEvent`, `rejectsTamperedRawBodyBeforeJsonProcessing`, `rejectsExpiredSignature`, `WebhookSignatureTest.sharedTestVectorMatchesContract` |
| بازپخش یا تحویل تکراری پیام تسویه از S5 | Repudiation / Replay | کنترل پنجره‌ی زمانی ±۵ دقیقه و ثبت یکتای `Event-Id` برای جلوگیری از اثر مالی دوم | `S5SettlementWebhookControllerTest.rejectsExpiredSignature`, `returns200ForDuplicateDeliveryWithoutSecondBusinessEffect` |
| دسترسی غیرمجاز به انتقال مشتری دیگر (BOLA) | Information Disclosure | استخراج `owner_id` فقط از S1 و شرط مالک در پرس‌وجوی دیتابیس (`findByIdAndOwnerId` و تاریخچه) با پاسخ یکسان `404` | `CustomerTransferStatusControllerMvcTest.anotherOwnersTransferIsIndistinguishableFromMissingTransfer`, `missingTransferReturnsSameNotFoundContractAsCrossOwnerTransfer` |
| ورودی مالی نامعتبر، تزریق فیلدهای مالکیت/وضعیت، و بدنه‌ی بیش از حد بزرگ | Tampering / Elevation of Privilege / DoS | DTO بدون فیلدهای `owner_id`/`status`/`balance`، رد صریح مبلغ منفی/صفر/اعشاری/`10.0`/رشته‌ای/خارج از int64، رد `limit` خارج از `1..200` با `400` و سقف ۱ مگابایت بدنه با `413` | `TransferControllerMvcTest.createTransferIgnoresClientSuppliedOwnerStatusAndBalanceFields`, `createTransferRejectsEveryBoundaryAndCrossFieldViolationBeforeCallingService`, `listTransfersAndEventsRejectOutOfRangeLimitWith400BeforeCallingService`, `RequestBodySizeLimitFilterTest.oversizedBodyReturns413ProblemAndNeverInvokesDownstreamChain` |

*(نکته: `Information Disclosure` لاگ‌ها و سرآیندهای امنیتی/CORS فرانت‌اند هم در PR #139 و PR #140 پوشش داده شده‌اند.)*

## ۲. آزمون‌های حمله

آزمون‌های زیر در جاب اختصاصی `security-attack-tests` (PR #141) و همچنین در جاب اصلی `Backend (Java 17 / Maven)` روی هر PR و push به `main` اجرا می‌شوند:

- `CustomerTransferStatusControllerMvcTest`: `anotherOwnersTransferIsIndistinguishableFromMissingTransfer`, `missingTransferReturnsSameNotFoundContractAsCrossOwnerTransfer`, `missingOrInvalidBearerTokenIsUnauthorized`
- `TransferControllerMvcTest`: `createTransferRejectsMissingCustomerBearerToken`, `createTransferRejectsCustomerTokenRejectedByS1`, `createTransferIgnoresClientSuppliedOwnerStatusAndBalanceFields`, `createTransferRejectsEveryBoundaryAndCrossFieldViolationBeforeCallingService` (شامل `0`، `-1`، `1.5`، `10.0`، `"1000"`، `9223372036854775808`، شبای نامعتبر)، `listTransfersAndEventsRejectOutOfRangeLimitWith400BeforeCallingService`
- `NeighborTransferStatusControllerMvcTest` و `ServiceTokenValidatorTest`
- `S5SettlementWebhookControllerTest` و `WebhookSignatureTest` (شامل `sharedTestVectorMatchesContract`)
- `RequestBodySizeLimitFilterTest` (`413` بدون ورود به زنجیره‌ی پایین‌دستی)
- `S3CorsConfigurationTest` و بررسی هدرهای امنیتی Nginx + رد CORS ناشناخته در جاب `Docker Build Check`

لینک اجرای سبز CI:
- `security-attack-tests` روی PR #141: https://github.com/itz-ha3san/starter-java/actions/runs/52309490528
- `secrets` و `dependencies` (OSV-Scanner + npm audit + Trivy) روی PR #142: https://github.com/itz-ha3san/starter-java/actions/runs/52309592582
- *(پس از ادغام همه‌ی PRها روی `main`، لینک اجرای نهایی `main` جایگزین/اضافه شود.)*

## ۳. gitleaks و اسکن وابستگی

| | پیش | پس |
|---|---|---|
| یافته‌های gitleaks روی تاریخچه‌ی گیت | ۷ یافته روی `main` در ۱ دی (۱۱ اثر انگشت در کل تاریخچه‌ی دسترس‌پذیر `--all`) | 0 (موارد مثبت کاذب/تاریخی با دلیل در `.gitleaksignore` ثبت شده‌اند) |
| آسیب‌پذیری بالا یا بحرانی در وابستگی‌های سرویس (Maven) | یافته‌ی انتقالی `commons-compress` در گزارش OSV | 0 (ارتقا به `1.28.0` در PR #142) |
| آسیب‌پذیری بالا یا بحرانی در فرانت‌اند (npm) | ۴ بحرانی و ۳ بالا (`vite`، `vitest`، `jsdom`، `ws`، `cross-spawn`) | 0 (رفع در lockfile با `npm audit --audit-level=high` و Trivy سبز در PR #142) |

مقدار `S3_JWT_SECRET` در تاریخچه‌ی `2273d61:env.example:23` خالی بوده (`S3_JWT_SECRET=`) و هیچ Secret واقعی در تاریخچه لو نرفته بود؛ بنابراین چرخش کلید برای آن مورد لازم نبود. بقیه‌ی موارد `.gitleaksignore` شامل بردار تست عمومی وب‌هوک، مثال‌های نامعتبر OpenAPI، کلیدهای ساختگی تست واحد و متن مستندات هستند که همگی با توضیح ثبت شده‌اند. در بخش وابستگی‌ها، `org.apache.commons:commons-compress` در `pom.xml` به `1.28.0` ارتقا یافت (رفع `GHSA-4265-ccf5-phj5` و `GHSA-4g9r-vxhx-9pgx`) و جاب‌های `Security` به نام‌های الزامی `secrets` و `dependencies` هم‌تراز شدند.

## ۴. دو تصمیم

- **دسترسی به شیء دیگران (BOLA):** پاسخ **`404 Not Found`** (یکسان با انتقال ناموجود). این انتخاب مانع از آن می‌شود که یک مشتری بتواند با حدس UUID متوجه وجود داشتن یا نداشتن انتقال مشتری دیگر شود.
- **هویت صداکننده‌ها:**
  - **مشتری:** S3 فقط توکن Bearer صادرشده توسط S1 را به S1 (`/auth/me` و `transfer-check`) می‌فرستد و خودش آن را امضا یا ذخیره یا لاگ نمی‌کند.
  - **وب‌هوک S5:** احراز هویت با `X-LabBank-Signature` (HMAC-SHA256 روی `"<t>.<raw body>"`) و کلید مشترک `S5_TO_S3_WEBHOOK_SECRET` (و کلید قبلی فقط در دوران جابه‌جایی).
  - **سرویس همسایه (وضعیت انتقال):** توکن Bearer سرویس‌محور جداگانه (`S3_NEIGHBOR_STATUS_BEARER_TOKEN`).
  - **Callback از S4:** احراز هویت با JWT/JWKS اختصاصی (`RS256`).

## ۵. ریسک‌های پذیرفته‌شده

- **ترافیک داخلی بدون TLS در Compose محلی:** ارتباط بین سرویس‌ها و Kafka در محیط توسعه‌ی Compose به‌صورت HTTP/PLAINTEXT است؛ در محیط عملیاتی باید پشت شبکه‌ی خصوصی و TLS قرار گیرد.
- **نبود HSTS روی کانتینر Nginx فرانت‌اند:** چون لیسنر کانتینر روی HTTP ساده است، مرورگر HSTS را نادیده می‌گیرد و باید در لایه‌ی خاتمه‌ی TLS بیرونی تنظیم شود.
- **نبود Rate Limiting در سطح اپلیکیشن S3:** محدودسازی نرخ درخواست باید در API Gateway / Edge پیاده‌سازی شود.
- **بررسی رقم کنترل شبا (mod-97):** در حال حاضر ساختار `^IR[0-9]{24}$` در مرز HTTP و سرویس بررسی می‌شود؛ اعمال سخت‌گیرانه‌ی mod-97 به‌دلیل وجود داده‌های تست/قرارداد ساختگی مشترک با سرویس‌های همسایه به هماهنگی یکپارچه موکول شده است.
- **مقدار `Referrer-Policy`:** مقدار فعلی `strict-origin-when-cross-origin` است (امن‌تر از پیش‌فرض مرورگر، با امکان هماهنگی به `no-referrer` در صورت نیاز).
