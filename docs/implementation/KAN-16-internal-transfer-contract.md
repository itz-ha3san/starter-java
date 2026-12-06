# KAN-16 — قرارداد و ترتیب اجرای انتقال داخلی S3 ↔ S2

وضعیت: **پیشنهاد فنی S3 برای تأیید مشترک؛ قرارداد اجرایی نهایی نیست.**  
مخزن مبنا: `itz-ha3san/starter-java`، شاخه `main`  
Jira: `KAN-16` (زیرتسک Story `KAN-8`)

این سند محدودهٔ KAN-16 را ثبت می‌کند: جایگاه S1، S4 و S2 در جریان انتقال داخلی، معنای پیام‌ها، ترتیب پیشنهادی، نتایج قطعی/نامشخص و تصمیم‌هایی که باید با تیم S2 بسته شوند. تا زمان تأیید کتبی provider، هیچ ترتیب مالی یا schema پیشنهادی نباید به‌عنوان قرارداد production پیاده‌سازی شود.

## 1. منابع بررسی‌شده در main

- `docs/adr/ADR-0001-kafka-vs-rest.md` — تصمیم Accepted: ارتباط بین‌سرویسی به‌طور معمول Kafka/AsyncAPI است.
- `docs/adr/ADR-0002-s1-rest-exception.md` — استثنای REST برای S1.
- `docs/adr/ADR-0003-s4-rest-first-contract.md` — استثنای REST برای S4.
- `asyncapi/asyncS2.yaml` — نسخهٔ 0.4.0، عنوان PROPOSED، wire schema پیشنهادی v3.
- `docs/database-design-s3.md` — S3 مالک orchestration و Saga است؛ S2 مالک ledger، balance و hold.
- Jira `KAN-16` — «مشخص‌کردن جایگاه فراخوانی‌های S1، بررسی ریسک S4 و عملیات S2؛ تعیین ارتباط hold، internal_transfer و capture؛ مستندسازی موفقیت، شکست و نتیجهٔ نامشخص؛ ترتیب مالی پیش از توافق قطعی فرض نشود.»

**محدودیت شواهد:** در Jira برای KAN-16 کامنت یا attachment ثبت نشده بود. در مسیرهای اسناد مخزن، گزارش ۲/ZIP قرارداد نهایی provider پیدا نشد. AsyncAPI فعلی خودش صریحاً می‌گوید پشتیبانی Kafka در S2، فیلدهای پاسخ موفق، مدل Inquiry، امنیت و deployment نیازمند تأیید S2 است.

## 2. مرز مالکیت سرویس‌ها

| سرویس | نقش در انتقال داخلی | پروتکل مطابق ADRهای فعلی | مالکیت داده |
|---|---|---|---|
| Frontend → S3 | ثبت درخواست و استعلام وضعیت انتقال | REST/OpenAPI | S3 مالک API و lifecycle انتقال |
| S1 | احراز/اعتبارسنجی حساب‌های مبدأ و مقصد و محدودیت‌های حساب | REST exception طبق ADR-0002 | S1 مرجع دادهٔ حساب |
| S4 | ارزیابی ریسک و در صورت نیاز تصمیم انسانی | REST exception طبق ADR-0003 | S4 مرجع تصمیم ریسک |
| S2 | Hold و ثبت اثر مالی انتقال داخلی، پاسخ به Inquiry و عملیات جبرانی | Kafka/AsyncAPI طبق ADR-0001؛ topic و schema موجود هنوز proposal است | S2 تنها مالک balance، hold و ledger |
| S5 | تسویهٔ انتقال خارجی | Kafka/AsyncAPI | در مسیر داخلی نباید فراخوانی شود |

S3 نباید مانده را محاسبه یا در دیتابیس خود تغییر دهد، hold یا journal بسازد، یا به دیتابیس S2 دسترسی مستقیم داشته باشد. S3 فقط intent انتقال، state ماشین Saga، شناسه‌های عملیات و نتیجه‌های دریافتی را ذخیره می‌کند.

## 3. جریان پیشنهادی داخلی (نیازمند تأیید S2)

این ترتیب کم‌ریسک‌ترین پیشنهاد برای جلوگیری از ارسال دستور مالی پیش از بررسی حساب/ریسک است؛ **تا زمان پاسخ S2 نهایی تلقی نمی‌شود**.

1. S3 درخواست را validate می‌کند و `Idempotency-Key` را بررسی می‌کند. `transaction_id` پایدار قبل از اولین command ساخته و ذخیره می‌شود.
2. S3 از S1 بررسی حساب/مالکیت را می‌گیرد. در صورت رد یا نتیجهٔ نامشخص، هیچ command مالی به S2 منتشر نمی‌شود.
3. S3 درخواست ارزیابی ریسک را برای S4 می‌فرستد. فقط تصمیم APPROVE اجازهٔ ادامه می‌دهد. REJECT انتقال را رد می‌کند؛ REVIEW در انتظار بررسی انسانی می‌ماند و در این وضعیت Hold ارسال نمی‌شود.
4. پس از تأیید S1 و S4، S3 فرمان `HoldFunds` را به S2 می‌فرستد.
5. S3 تا دریافت نتیجهٔ typed و منطبق با همان عملیات صبر می‌کند. فقط `outcome=APPLIED` همراه `data.status=HELD` به معنی Hold قطعی است.
6. پس از Hold قطعی، S3 فرمان `ExecuteInternalTransfer` را به S2 می‌فرستد.
7. فقط `outcome=APPLIED` همراه `data.status=INTERNAL_TRANSFERRED` نتیجهٔ اجرای داخلی موفق است. S3 state مربوط به S2 را ثبت و Saga را مطابق قرارداد نهایی جلو می‌برد.
8. اگر ExecuteInternalTransfer به‌طور قطعی REJECTED شود و Hold هنوز فعال باشد، S3 باید Release را درخواست کند؛ تا پاسخ قطعی Release، Saga در حالت جبرانی/نامشخص باقی می‌ماند.
9. پس از اجرای داخلی موفق، آیا `CaptureFunds` لازم است یا خود `ExecuteInternalTransfer`، Hold را مصرف/نهایی می‌کند؟ این پرسش **باز و مسدودکننده** است. Capture را خودکار پس از Execute نفرستید؛ ممکن است برداشت دوم یا ثبت مالی دوباره ایجاد کند.
10. در صورت timeout یا پاسخ UNKNOWN/PENDING، عملیات شکست‌خورده فرض نمی‌شود. S3 همان operation را از طریق retry امن با همان `operation_id` یا Inquiry پیگیری می‌کند؛ عملیات مالی جدید با شناسهٔ جدید ساخته نمی‌شود.

### نمودار خلاصه

```text
Frontend
   |
   v
  S3 ----REST----> S1 (account checks)
   |
   +----REST----> S4 (risk decision)
   |                 | REJECT -> stop
   |                 | REVIEW -> wait; no hold yet
   |                 | APPROVE
   v
  S3 ----Kafka----> S2: HoldFunds
   | <--- result ---|
   | only APPLIED + HELD
   v
  S3 ----Kafka----> S2: ExecuteInternalTransfer
   | <--- result ---|
   | APPLIED + INTERNAL_TRANSFERRED -> internal ledger operation succeeded
   |
   +-- definite rejection after active hold --> ReleaseFunds --> wait for RELEASED
   |
   +-- UNKNOWN/PENDING/timeout --> keep unresolved; inquire/recover; no blind retry
```

این نمودار ترتیب پیشنهادی است، نه ادعای رفتار پیاده‌سازی‌شدهٔ S2.

## 4. قرارداد پیام پیشنهادی S2 که در AsyncAPI فعلی دیده می‌شود

فایل `asyncapi/asyncS2.yaml` شش command و شش result را پیشنهاد می‌کند. نام‌ها و topicها را تا تأیید S2 ثابت/قطعی تلقی نکنید.

| عملیات | Topic پیشنهادی | پیام نتیجهٔ متناظر | نتیجهٔ موفق پیشنهادی |
|---|---|---|---|
| Hold | `lab.s3.s2.command.funds.hold.v3` | `HoldFundsResult` | `APPLIED + HELD` |
| اجرای داخلی | `lab.s3.s2.command.transfer.internal.v3` | `ExecuteInternalTransferResult` | `APPLIED + INTERNAL_TRANSFERRED` |
| Capture | `lab.s3.s2.command.funds.capture.v3` | `CaptureFundsResult` | `APPLIED + CAPTURED` |
| Release | `lab.s3.s2.command.funds.release.v3` | `ReleaseFundsResult` | `APPLIED + RELEASED` |
| Reverse | `lab.s3.s2.command.transfer.reverse.v3` | `ReverseTransferResult` | `APPLIED + REVERSED` |
| Inquiry | `lab.s3.s2.command.operation.inquire.v3` | `InquireLedgerOperationResult` | `APPLIED + data.state` |

Topic مشترک پاسخ پیشنهادی: `lab.s2.s3.event.operation-result.v3`. نوع پاسخ با `message_type` مشخص می‌شود. Kafka ACK صرفاً تأیید broker است و معادل نتیجهٔ مالی S2 نیست.

### فیلدهای هویتی و idempotency

- `transaction_id`: UUID یکتای انتقال که S3 می‌سازد و در تمام مراحل ثابت می‌ماند.
- `operation_id`: UUID پایدار برای **یک گام منطقی**؛ برای هر گام جدید متفاوت و برای retry همان گام ثابت می‌ماند.
- `message_id`: شناسهٔ پیام؛ redelivery همان پیام ذخیره‌شده باید همین شناسه را حفظ کند.
- `correlation_id`: ردیابی کل Saga.
- `causation_id`: در پاسخ S2 باید برابر `message_id` فرمانی باشد که پاسخ را ایجاد کرده است.
- S2 باید dedup را با principal معتبر S3 + `operation_id` انجام دهد و نوع command، `transaction_id` و دادهٔ معنایی را به کلید bind کند. استفادهٔ مجدد از همان operation با ورودی متفاوت باید رد شود.
- عملیات مالی و ذخیرهٔ dedup و نتیجهٔ پایدار در S2 باید اتمیک باشند. Kafka producer idempotence به‌تنهایی جلوی اجرای دوبارهٔ اثر دیتابیسی را نمی‌گیرد.

### داده‌های مالی و شناسهٔ حساب

در proposal فعلی، `src_account_id` و `dest_account_id` در پیام S2 در واقع **شماره‌حساب رشته‌ای** هستند، نه UUID و نه IBAN؛ صفرهای ابتدایی باید حفظ شوند. این با شناسهٔ canonical حساب در S1 متفاوت است. S3 باید mapping معتبر ID و account number را نگه دارد و UUID دریافتی از S1 را بدون تبدیل/lookup به S2 نفرستد.

مبلغ باید integer مثبت IRR باشد؛ در Java از `long` یا `BigDecimal` با scale و validation روشن استفاده شود، نه `double`/floating point. نسخهٔ نهایی باید با قرارداد provider تطبیق داده شود.

## 5. معنای نتیجه‌ها و رفتار S3

| پاسخ S2 | تفسیر | رفتار S3 |
|---|---|---|
| `APPLIED` + دادهٔ موفق معتبر | اثر محلی S2 پایدار شده | فقط گام بعدی مجاز طبق state machine |
| `REJECTED` + error | S2 تضمین می‌کند اثر جدیدی برای همان command اعمال نشده | مسیر رد/جبران بر اساس اینکه Hold قبلاً اعمال شده یا نه |
| `PENDING` | هنوز نتیجهٔ نهایی در دسترس نیست | state غیرنهایی؛ Inquiry/recovery |
| `UNKNOWN` | معلوم نیست اثر اعمال شده یا نه | state غیرنهایی؛ Inquiry/recovery؛ هرگز retry مالی با operation جدید |
| عدم دریافت پیام/timeout | به‌تنهایی هیچ چیزی دربارهٔ اثر مالی ثابت نمی‌کند | UNKNOWN در S3؛ عدم اجرای کورکورانهٔ command بعدی |

قواعد تطبیق پاسخ:
- `message_type` باید نوع نتیجهٔ مورد انتظار همان step باشد.
- `transaction_id`، `correlation_id` و `operation_id` باید با step ذخیره‌شده تطبیق داشته باشند.
- `causation_id` باید با command `message_id` ذخیره‌شده برابر باشد.
- `APPLIED` باید data داشته و error نداشته باشد؛ `REJECTED/UNKNOWN` باید error داشته و data نداشته باشد؛ `PENDING` نباید data یا error داشته باشد.
- نتیجهٔ تکراری باید dedup شود؛ نتیجهٔ دیررس/نامنتظر نباید state نهایی را عقب ببرد یا step دیگری را advance کند.

## 6. تصمیم‌های باز که باید از S2 پاسخ بگیریم

تا پاسخ این موارد، KAN-16 از نظر فنی آمادهٔ approval نهایی نیست. موارد نامشخص را در پیگیری Jira با `xx` نگه دارید؛ مقدار حدسی ثبت نکنید.

| ID | سؤال لازم از S2 | چرا مسدودکننده است؟ |
|---|---|---|
| S2-xx-01 | آیا S2 واقعاً Kafka را برای این APIها پشتیبانی می‌کند یا فقط REST طبق `api.txt`؟ | ADR-0001 در سطح معماری Kafka را می‌گوید، اما قرارداد provider هنوز proposal است. |
| S2-xx-02 | آیا ترتیب `HoldFunds → ExecuteInternalTransfer` تأیید می‌شود؟ | باید از برداشت قبل از مجاز بودن انتقال جلوگیری شود. |
| S2-xx-03 | آیا `ExecuteInternalTransfer` خودش Hold را مصرف می‌کند/settle می‌کند؟ | مشخص می‌کند Capture لازم است یا اجرای دوبارهٔ مالی خطر دارد. |
| S2-xx-04 | اگر Capture لازم است، دقیقاً پس از کدام اثر و با چه precondition انجام می‌شود؟ | جلوگیری از برداشت یا posting تکراری. |
| S2-xx-05 | در صورت رد قطعی Execute بعد از Hold، Release با `transaction_id` کافی است یا hold reference مجزا لازم است؟ | جبران باید به همان Hold دقیق اشاره کند. |
| S2-xx-06 | آیا هر انتقال داخلی دقیقاً یک Hold و یک posting دارد؟ اگر چند مورد ممکن است، target ID چیست؟ | proposal فعلی Capture/Release/Reverse را با `data: {}` تعریف کرده است. |
| S2-xx-07 | آیا نام topicها، suffix v3، message typeها و schema_version 3.0 تأیید می‌شوند؟ | consumer/producer باید دقیقاً یک نسخهٔ wire را بفهمند. |
| S2-xx-08 | آیا outcomeهای `APPLIED/REJECTED/UNKNOWN/PENDING` و data.statusهای `HELD/INTERNAL_TRANSFERRED/CAPTURED/RELEASED/REVERSED` معتبرند؟ | نگاشت پاسخ و state transition. |
| S2-xx-09 | مدل Inquiry و stateهای `NOT_STARTED/HELD/INTERNAL_TRANSFERRED/CAPTURED/RELEASED/REVERSED/UNKNOWN` تأیید می‌شود؟ | recovery امن پس از timeout و restart. |
| S2-xx-10 | تضمین اتمیک dedup + mutation + durable result/outbox در S2 چیست و retention کلیدها چقدر است؟ | جلوگیری از double spend در retry/replay. |
| S2-xx-11 | authentication، TLS/SASL، ACL، principal معتبر S3 و topic provisioning چیست؟ | producer فیلد `producer` به‌تنهایی احراز هویت نیست. |
| S2-xx-12 | account number format/length و mapping به شناسهٔ S1 چیست؟ | جلوگیری از فرستادن UUID اشتباه یا حذف صفر ابتدایی. |
| S2-xx-13 | مقدارهای timeout، retry/backoff، DLQ و SLA نتیجهٔ نهایی چقدر است؟ | recovery قابل پیش‌بینی و ظرفیت worker. |
| S2-xx-14 | آیا ReverseTransfer برای انتقال داخلی هم مجاز است و شرایط/مرجع posting اصلی آن چیست؟ | جبران پس از posting باید سند معکوس باشد، نه حذف/ویرایش سند. |

## 7. قرارداد جبرانی و invariants مالی

این موارد باید در قرارداد نهایی S2 تضمین شوند:

1. Hold فقط available balance را کم/رزرو می‌کند؛ book balance را جابه‌جا نمی‌کند.
2. اجرای انتقال داخلی یک debit و یک credit متوازن و immutable ثبت می‌کند.
3. Capture فقط Hold فعال و مربوط به همین انتقال را یک‌بار نهایی می‌کند؛ اگر Execute خودش Hold را مصرف می‌کند، Capture جداگانه نباید دوباره اثر مالی بسازد.
4. Release فقط Hold فعال را آزاد می‌کند و posting مالی جدید ایجاد نمی‌کند.
5. Reverse پس از posting، سند جبرانی متوازن با ارجاع به posting اصلی ایجاد می‌کند؛ سند اصلی را پاک/ویرایش نمی‌کند.
6. Capture در برابر Release و اجرای چند worker باید در S2 با قفل/نسخه و constraint مالی serialize شود.
7. dedup بر اساس operation_id لازم است، اما برای جلوگیری از همان اثر با operation_id متفاوت، invariant سطح transfer/hold/journal هم لازم است.

## 8. تغییرات فایل و مرز KAN-16

این PR فقط این سند را اضافه می‌کند:

- `docs/implementation/KAN-16-internal-transfer-contract.md`

در این PR عمداً این فایل‌ها را تغییر نمی‌دهیم:
- `asyncapi/asyncS2.yaml` — چون proposal است و provider approval نداریم.
- Java source — چون KAN-16 تعیین قرارداد است، نه پیاده‌سازی Saga.
- Flyway migrations — تغییر schema قبل از قرارداد و نیاز واقعی زودهنگام است.
- ADRها — تصمیم‌های Accepted موجود بدون مدرک جدید بازنویسی نمی‌شوند.

پس از پاسخ S2، یک PR مستقل برای اصلاح AsyncAPI (در صورت نیاز) و سپس PRهای مستقل برای KAN-17/18/19/20 ساخته می‌شوند. هر task از `main` تازه branch جداگانه می‌گیرد.

## 9. Definition of Done برای KAN-16

- [ ] جایگاه S1/S4/S2 و protocol هر ارتباط با ADRهای موجود تطبیق داده شده.
- [ ] ترتیب Hold/Execute/Capture/Release/Reverse با S2 تأیید کتبی شده.
- [ ] payload و result schema و نسخهٔ wire با S2 تأیید شده.
- [ ] semantics مربوط به REJECTED/UNKNOWN/PENDING و Inquiry تأیید شده.
- [ ] idempotency، correlation، causation و dedup در دو طرف توافق شده.
- [ ] امنیت، topic/ACL و retry/recovery مشخص شده.
- [ ] AsyncAPI به‌روزشده با provider تطبیق دارد و validate می‌شود.
- [ ] این PR به‌تنهایی هیچ کد اجرایی یا migration زودهنگام اضافه نکرده است.

## 10. پرسش‌های آماده برای تیم S2

لطفاً در جلسهٔ هماهنگی/کامنت Jira برای S2 ارسال شود:

1. آیا قرارداد Kafka در `asyncapi/asyncS2.yaml` نسخهٔ 0.4.0 را به‌عنوان مبنا قبول دارید؟ اگر نه، قرارداد رسمی و topicها کدام‌اند؟
2. برای انتقال داخلی، آیا ترتیب Hold → ExecuteInternalTransfer درست است؟ Execute دقیقاً Hold را consume می‌کند یا Capture جداگانه لازم است؟
3. در صورت رد Execute بعد از Hold، Release دقیقاً با چه شناسه‌ای به همان Hold متصل می‌شود؟
4. آیا resultها با operation_id، transaction_id، correlation_id و causation_id echo می‌شوند و dedup در S2 اتمیک است؟
5. برای UNKNOWN/PENDING/timeout، Inquiry چه stateهایی برمی‌گرداند و تضمین consistency آن چیست؟
6. account identifier، amount/currency، authentication، Kafka ACL و retry/SLA نهایی چیست؟

**تا دریافت این پاسخ‌ها، ترتیب بالا یک design proposal است و هیچ‌یک از فرمان‌های مالی نباید در محیط واقعی ارسال شود.**
