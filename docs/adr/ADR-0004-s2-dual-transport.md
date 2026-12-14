# ADR-0004: حفظ سازگاری دوگانهٔ S3 با S2 (Kafka و REST)

- Date: 2026-12-14
- Status: Proposed
- Deciders: تیم S3؛ نیازمند بازبینی تیم و پذیرش مشترک S2
- Tags: s2, integration, kafka, rest, saga

## زمینه

ADR-0001، Kafka/AsyncAPI را به‌عنوان تصمیم معماری فعلی S3 ثبت کرده است. در ادامه، S2 قرارداد REST نسخهٔ `2.0.0` را با baseline مورخ 2026-12-12 به S3 تحویل داده است. خلاصهٔ جزئیات اجرایی و قواعد بازیابی در `docs/contracts/S2-v2-consumer-contract.md` ثبت شده است.

قرارداد v2.0.0 موارد زیر را مشخص می‌کند:

- Bearer service token opaque روی HTTPS؛ S2 فقط SHA-256 hash را نگهداری می‌کند و JWT/OAuth/mTLS در این قرارداد وجود ندارد.
- Scopeهای `ledger.holds` برای Hold/Get/Capture/Release، `ledger.read` برای Inquiry و readها، و `ledger.reverse` برای Reverse. S3 نباید `ledger.post` یا `ledger.accounts` بگیرد.
- عملیات `POST /holds`، `GET /holds/{holdId}`، `POST /holds/{holdId}/capture`، `POST /holds/{holdId}/release` و `POST /journal-entries/{entryId}/reverse`.
- Inquiry بر اساس transfer: `GET /transfers/{transferId}/operations` و Inquiry بر اساس operation/idempotency key: `GET /operations?operation=...&idempotency_key=...`.
- Idempotency-Key برای همهٔ payment POSTها الزامی است؛ همان key و body پاسخ موفق اصلی را replay می‌کند. کلید یا body جدید برای جبران نتیجهٔ نامعلوم مجاز نیست.
- نام wire field شناسه سند Capture برابر `capture_entry_id` است.
- timeout، disconnect، 5xx و نبود پاسخ نتیجهٔ UNKNOWN هستند. 404 در Inquiry فقط می‌گوید نتیجهٔ commit‌شده‌ای مشاهده نشده و اثبات نمی‌کند درخواست اولیه دیگر commit نخواهد شد.
- Reverse فقط کامل است؛ سیاست کمبود موجودی و رفتار Holdهای RELEASED/EXPIRED/CAPTURED نیز در سند v2 مشخص شده است.

## وضعیت پیاده‌سازی S3 در زمان ثبت این ADR

- Kafka command publisher، result consumer، outbox/inbox و مسیر Saga موجود هستند و باید حفظ شوند.
- REST موجود در S3 فعلاً یک foundation محدود برای ایجاد Hold است (`S2RestHoldClient` و persistence مربوط به Hold). این کد به‌تنهایی adapter کامل نیست.
- مراحل بعدی Saga (از جمله Capture/Release و اجرای انتقال داخلی) در پیاده‌سازی فعلی همچنان از مسیر Kafka انجام می‌شوند. بنابراین فعال‌کردن مستقل REST Hold می‌تواند یک Saga را بین دو transport تقسیم کند؛ این حالت مجاز نیست.
- Adapter کامل REST، persistence شناسه‌های `hold_id`/`capture_entry_id`/reversal، Inquiry و انتخاب انحصاری transport هنوز باید تکمیل و با تست اثبات شوند.

## تصمیم پیشنهادی

1. Kafka/AsyncAPI فعلی حفظ و تا اطلاع ثانوی transport پیش‌فرض باقی بماند.
2. هر دو adapter در کد باقی بمانند؛ منطق domain و state machine مشترک باشد و transport فقط در مرز integration انتخاب شود.
3. transport در سطح deployment صریح و mutually exclusive انتخاب شود (`KAFKA` یا `REST`)، نه با toggle محدود به Hold. هیچ گام مالی از یک Saga نباید به هر دو transport dispatch شود.
4. REST فقط پس از تکمیل تمام عملیات و مسیرهای Inquiry قابل فعال‌سازی است. روشن‌کردن Hold به‌تنهایی به معنای فعال‌سازی REST نیست.
5. قبل از dispatch، transfer ID، operation ID، Idempotency-Key و body دقیق باید پایدار ذخیره شوند. در retry همان key و همان body استفاده شود.
6. نتیجهٔ نامعلوم به `UNKNOWN` نگاشت می‌شود و تا بازیابی از operation/key inquiry یا transfer inquiry باقی می‌ماند. 404 Inquiry مجوز ساخت key جدید یا فرض شکست قطعی نیست.
7. برای Capture، شناسهٔ واقعی `capture_entry_id` از پاسخ Hold/Capture ذخیره می‌شود؛ Reverse فقط با مرجع journal entry قطعی و trigger تجاری مجاز انجام می‌شود.
8. Token اختصاصی S3 فقط از secret store/environment خوانده شود، در repository/Jira/log ثبت نشود و صرفاً سه scope موردنیاز S3 را داشته باشد.

## شکاف‌های باقیمانده پیش از فعال‌سازی REST

- `s2-s3-v2.md` اعلام می‌کند تغییرات S2 هنوز محلی‌اند. Merge، deploy، اجرای migrationهای جدید (از جمله `20261212130000_AddReversalCaseId`) و آماده‌شدن endpoint HTTPS هنوز باید از Provider تأیید شود.
- توکن اختصاصی S3 و endpoint محیط مشترک باید خصوصی تبادل شوند؛ تا آن زمان S3 نباید credential جعلی یا مقدار پیش‌فرض ناامن ایجاد کند.
- پیاده‌سازی کامل S3 برای Release/Capture/Reverse، دو مسیر Inquiry، persistence و recovery و عدم double dispatch باقی است.
- تست مشترک واقعی S2/S3 و ثبت پذیرش قرارداد از سوی S3 انجام نشده است. 125 تست گزارش‌شده در handoff، شواهد تست Provider S2 هستند و جای تست‌های مصرف‌کننده یا تست مشترک را نمی‌گیرند.
- فایل `docs/contracts/source/OpenApi_LedgerAndInventory.yaml` در مخزن، نسخهٔ قبلی قرارداد S2 است. تا زمانی که machine-readable OpenAPI متناظر با v2.0.0 از S2 دریافت نشود، نباید با حدس و از روی MD به‌عنوان قرارداد کامل v2 بازنویسی شود.

## پیامدها و شروط پذیرش

- Kafka default و مسیر عملیاتی فعلی باقی می‌ماند.
- انتخاب REST به تکمیل همه عملیات، credential واقعی، endpoint HTTPS، migration/deploy Provider و تست مشترک وابسته است.
- تست‌ها باید replay همان key/body، timeout و recovery، outcome نامعلوم، عدم Release برای Hold کپچر‌شده، Reverse تک‌باره و عدم dispatch دوگانه را ثابت کنند.
- این سند همچنان Proposed است و ADR-0001 را supersede نمی‌کند. پیگیری اجرایی: `KAN-104`، `KAN-109`، `KAN-110` و `KAN-112`.
