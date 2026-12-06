# راهنمای پیاده‌سازی Story انتقال داخلی — KAN-8

> وضعیت این راهنما: بررسی اولیه بر اساس Jira و شاخه `main` مخزن `itz-ha3san/starter-java` در 2026-12-06. این سند نقشهٔ اجرا و تطبیق کد موجود است؛ قرارداد S2 هنوز در مخزن با برچسب PROPOSED ثبت شده و تا تأیید تیم S2 نباید به‌عنوان قرارداد نهایی تلقی شود.

## 1. محدوده و تصمیم‌های قطعی فعلی

- سرویس ما S3-PAY (Payment Orchestration) است؛ زبان Java 17 و Spring Boot 4.1.1.
- API فرانت‌اند به S3 از طریق REST/OpenAPI است.
- S3→S1 برای بررسی مالکیت و اعتبار حساب، استثنای REST ثبت‌شده در ADR-0002 است.
- S3→S4 برای ارزیابی ریسک و callback بررسی انسانی، استثنای REST ثبت‌شده در ADR-0003 است.
- S3↔S2 و S3↔S5 بر اساس ADR-0001 از Kafka و AsyncAPI استفاده می‌کنند.
- S2 مالک مانده، Hold و ثبت دوطرفهٔ دفترکل است. S3 نباید مانده یا سند مالی را مستقیماً در دیتابیس خودش تغییر دهد.
- ارتباط S2 در `asyncapi/asyncS2.yaml` نسخهٔ 0.4.0 و PROPOSED است. تأیید topic، schema، فیلدهای پاسخ، مدل Inquiry، امنیت و deployment از S2 لازم است؛ موارد نامعلوم باید `xx` بمانند.

## 2. ترتیب جریان داخلی که باید با S2 نهایی شود

جریان پیاده‌سازی فعلی در کد، به‌صورت زیر طراحی شده است:

1. درخواست معتبر و `Idempotency-Key` از مشتری دریافت می‌شود.
2. S1 مالکیت حساب مبدأ، فعال‌بودن حساب‌ها، محدودیت انتقال و حساب مقصد داخلی را بررسی می‌کند.
3. انتقال در دیتابیس مستقل S3 با UUID پایدار ذخیره می‌شود؛ رویداد `CREATED` و درخواست ارزیابی S4 در Outbox در همان تراکنش ذخیره می‌شوند.
4. پس از تصمیم معتبر S4:
   - `APPROVE`: انتقال وارد مسیر Hold می‌شود.
   - `REJECT`: انتقال رد می‌شود.
   - `REVIEW`: انتقال در انتظار تصمیم انسانی می‌ماند؛ پیش از تأیید انسانی Hold ارسال نمی‌شود.
5. برای انتقال داخلی، S3 فرمان Hold را به S2 می‌فرستد.
6. فقط پس از نتیجهٔ قطعی `HELD` از S2، فرمان انتقال داخلی به S2 فرستاده می‌شود.
7. فقط پس از نتیجهٔ قطعی `INTERNAL_TRANSFERRED` از S2، S3 وضعیت را `SETTLED` می‌کند.
8. اگر اجرای انتقال داخلی به‌صورت قطعی رد شود و Hold فعال باشد، S3 درخواست Release می‌فرستد و تا تأیید `RELEASED` در وضعیت جبرانی باقی می‌ماند.
9. `UNKNOWN`، `PENDING` یا timeout شکست قطعی نیست؛ نباید انتقال جدید ساخته شود یا Hold به‌صورت زودهنگام آزاد شود.

**تأیید الزامی S2:** آیا Hold و سپس ExecuteInternalTransfer ترتیب نهایی مورد توافق است؟ آیا ExecuteInternalTransfer خودش Hold را مصرف می‌کند؟ آیا Capture جداگانه برای انتقال داخلی لازم است؟ پاسخ فعلی کد را قرارداد نهایی فرض نکنید. مقدار/نام دقیق پاسخ‌ها و فیلدها باید در KAN-16 و KAN-30 با S2 تأیید شود.

## 3. تطبیق KAN-8 با فایل‌های موجود

| Jira | هدف | فایل‌های اصلی | وضعیت اولیه در main |
|---|---|---|---|
| KAN-16 | قرارداد و ترتیب جریان داخلی | `docs/adr/ADR-0001-kafka-vs-rest.md`, `docs/adr/ADR-0002-s1-rest-exception.md`, `docs/adr/ADR-0003-s4-rest-first-contract.md`, `asyncapi/asyncS2.yaml`, `docs/database-design-s3.md` | نیازمند تأیید S2؛ قرارداد S2 فعلاً PROPOSED است. |
| KAN-17 | مدل پایدار و state transition | `Transfer.java`, `TransferStatus.java`, `TransferEventType.java`, `TransferRepository.java`, `V1__harden_s3_transfer_model.sql`, `V3__s4_risk_integration_and_saga_core.sql` | بخش زیادی از مدل و قیود در main وجود دارد؛ migration جدید را بی‌دلیل تکرار نکنید. |
| KAN-18 | API و idempotency | `api/TransferController.java`, `service/TransferService.java`, `domain/TransferRepository.java`, `api/GlobalExceptionHandler.java`, `TransferServiceIdempotencyTest.java`, `TransferControllerMvcTest.java` | API، کلید یکتا، request hash و پاسخ 201 در کد موجودند؛ تست race و replay در شرایط قطع S1 باید تکمیل شود. |
| KAN-19 | هماهنگ‌کنندهٔ داخلی | `S1TransferAccountCheckService.java`, `S4RiskAssessmentClient.java`, `OutboxDispatcher.java`, `TransferSagaService.java`, `TransferSagaStepService.java`, `SagaCommandService.java`, `S2SettlementResultService.java`, `S2ResultConsumer.java` | مسیر اصلی تا حدی وجود دارد؛ persistence گام‌های Saga در `saga_steps` هنوز باید با KAN-88/KAN-93 یکپارچه شود. |
| KAN-20 | تست یکپارچه و بازیابی | `src/test/java/edu/softwarelab/starter/**`, `docs/testing-messaging.md`, `docs/resilience.md` | تست‌های واحد و PostgreSQL موجودند؛ سناریوهای S2 واقعی/Stub و crash/replay باید تکمیل شوند. |

## 4. کارهای لازم به تفکیک Sub-task

### KAN-16 — قرارداد جریان داخلی
- با S2، topicهای Hold و ExecuteInternalTransfer و replyهای typed را تأیید کنید.
- مشخص کنید شناسهٔ حساب در payload شماره‌حساب رشته‌ای است یا UUID؛ صفرهای ابتدایی نباید حذف شوند.
- مرجع پایدار هر عملیات، `operation_id`، `message_id`، `causation_id` و رفتار retry/inquiry را نهایی کنید.
- موفقیت، رد قطعی، UNKNOWN/PENDING و timeout را جداگانه مستند کنید.
- ترتیب Capture/Release/Reversal را فقط پس از تأیید S2 نهایی کنید.
- تغییرات قرارداد را در `asyncapi/asyncS2.yaml` اعمال کنید؛ نسخهٔ قرارداد را بدون توافق provider بالا نبرید.

### KAN-17 — مدل پایدار
- از `UUID` برای `transfer_id` استفاده کنید.
- intent مالی شامل مبدأ، مقصد، مبلغ، ارز و idempotency key پس از ایجاد immutable باشد.
- انتقال وضعیت با row lock و optimistic version انجام شود؛ محدودیت انتقال وضعیت در PostgreSQL نیز اعمال شود.
- رویدادها append-only باشند.
- migrationهای منتشرشدهٔ V1 تا V5 را ویرایش نکنید؛ تغییر جدید فقط با Flyway migration جدید (V6 یا بالاتر) انجام شود.
- پیش از افزودن ستون/جدول، migration فعلی را بررسی کنید؛ `saga_steps`، `review_decisions` و وضعیت `COMPENSATING` از قبل در V3 وجود دارند.

### KAN-18 — API و idempotency
- درخواست نامعتبر باید پیش از هر فرمان مالی رد شود.
- همان کلید و همان body باید همان transfer را برگرداند؛ همان کلید با body متفاوت باید 409 بدهد.
- درج transfer، رویداد اولیه، outbox و response snapshot باید در یک تراکنش DB باشند.
- شکست تراکنش DB نباید هیچ فرمان S2/S5 منتشر کند؛ dispatcher فقط رکوردهای commit‌شدهٔ Outbox را می‌بیند.
- **اصلاح مورد نیاز:** در کد فعلی فراخوانی S1 در متد production که `@Transactional` است انجام می‌شود. تماس شبکه‌ای را از تراکنش DB خارج کنید تا transaction/connection هنگام انتظار S1 باز نماند.
- **اصلاح مورد نیاز:** replay یک Idempotency-Key معتبر نباید به در دسترس بودن S1 وابسته باشد. قبل از فراخوانی S1، درخواست تکراری با همان hash را به رکورد/response canonical هدایت کنید؛ رقابت هم‌زمان همچنان باید با unique constraint و مسیر conflict در DB بسته شود.

### KAN-19 — Orchestration
- ترتیب اجرای گام‌ها باید در یک service واحد و بر اساس state ثبت‌شده باشد.
- commandهای S2 فقط از Outbox منتشر شوند؛ هیچ dual-write به Kafka و DB مجاز نیست.
- برای هر `(transfer_id, step)` یک `operation_id` ثابت و یکتا ذخیره شود.
- پاسخ S2 باید با `transaction_id`، `operation_id`، `causation_id` و `correlation_id` تطبیق داده شود.
- نتیجهٔ تکراری یا دیررس نباید state نهایی را برگرداند.
- `UNKNOWN/PENDING` باید non-terminal بماند و مسیر Inquiry/Recovery را فعال کند؛ نباید به SETTLED یا FAILED تبدیل شود.

### KAN-20 — تست
حداقل این سناریوها باید تست شوند:
1. انتقال داخلی موفق: S1 مجاز، S4 APPROVE، S2 HELD، S2 INTERNAL_TRANSFERRED.
2. S1 رد یا timeout: هیچ transfer/فرمان مالی جدیدی ایجاد نشود.
3. شکست DB هنگام ثبت اولیه: هیچ Outbox command قابل انتشار نباشد.
4. دو POST هم‌زمان با یک Idempotency-Key: دقیقاً یک transfer و یک درخواست ارزیابی ساخته شود.
5. همان کلید با body متفاوت: 409.
6. S4 REJECT یا REVIEW: هیچ Hold زودهنگامی ارسال نشود.
7. Hold REJECTED: انتقال بدون سند قطعی متوقف شود.
8. Hold UNKNOWN/PENDING یا timeout: نتیجه نامشخص بماند و همان operation پیگیری شود.
9. ExecuteInternalTransfer REJECTED بعد از Hold: Release همان Hold با همان operation identity.
10. پیام S2 تکراری یا دیررس: فقط یک اثر و یک تغییر وضعیت.
11. اجرای هم‌زمان دو worker: یک step/command برای هر گام.
12. restart برنامه پس از commit Outbox و قبل از publish: command پس از restart ارسال شود.

## 5. کارهای زیرساختی وابسته — KAN-88

KAN-88 و زیرتسک‌هایش از قبل در Jira وجود دارند؛ Story یا Sub-task مشابه جدید نسازید.

- KAN-92: migration V3 و مدل `saga_steps`. در main فایل V3، enumهای `TransferStatus`/`TransferEventType` و فیلدهای owner/review تا حدی موجودند. معیار تکمیل باید اجرای migration روی دیتابیس خالی و دیتابیس دارای V1/V2 و تست قیدهای DB باشد.
- KAN-93: `SagaCommandService` در main operation/message ID قطعی و Outbox دارد، اما ایجاد/بازیابی step پایدار از جدول `saga_steps` باید اضافه شود. تکرار درخواست step باید همان operation_id و payload را بازگرداند.
- KAN-94: به Erfan تخصیص دارد. Consumer نتیجهٔ S2 باید بر اساس step پایدار dispatch کند؛ KAN-93 پیش‌نیاز آن است.

## 6. ریسک‌ها و مرزهای سرویس

- S3 مالک موجودی یا ledger نیست؛ فقط شناسه‌های مرجع S2 و وضعیت orchestration را نگه می‌دارد.
- S1 REST: مطابق ADR-0002 retry کور POST ممنوع است؛ در timeout نتیجه را failure قطعی فرض نکنید.
- S4 REST: مطابق ADR-0003، ارزیابی اولیه و callback انسانی باید idempotent باشند؛ callback نباید مستقیماً Hold را اجرا کند.
- S2 Kafka: AsyncAPI فعلی proposal است. تا تأیید provider، پیام واقعی production نفرستید.
- S5 فقط برای انتقال خارجی است؛ در مسیر داخلی نباید فرمان S5 ایجاد شود.
- هیچ token، password، shared secret یا دادهٔ محرمانهٔ ریسک را در log یا Git قرار ندهید.
- مقدارهای تأییدنشدهٔ Jira/قرارداد در مستندات با `xx` نگه داشته شوند؛ عدد یا enum حدسی نسازید.

## 7. تست و کنترل کیفیت

از ریشهٔ مخزن:

```bash
mvn test
mvn verify
```

برای تست DB واقعی، فقط از دیتابیس disposable استفاده کنید و متغیرهای `S3_TEST_DB_URL`، `S3_TEST_DB_USER` و `S3_TEST_DB_PASSWORD` را تنظیم کنید. تست PostgreSQL موجود فقط در صورت تنظیم `S3_TEST_DB_URL` فعال می‌شود.

قبل از PR:
- [ ] `mvn test` موفق
- [ ] `mvn verify` موفق و گزارش JaCoCo تولید شده
- [ ] migration روی دیتابیس خالی اجرا شده
- [ ] migration روی دیتابیس نسخهٔ قبلی با seed اجرا شده
- [ ] OpenAPI/AsyncAPI lint موفق
- [ ] هیچ secret یا فایل `.env` commit نشده
- [ ] سناریوهای concurrency/idempotency/recovery در CI پاس شده‌اند

CI موفق اخیر در مخزن مربوط به PR شاخهٔ `feature/session-09-resilience-events` است؛ این موفقیت به‌تنهایی اثبات نمی‌کند تغییرات جدید KAN-8 تست شده‌اند.

## 8. Branch / commit / push / PR

هر Jira Sub-task یک branch و PR مستقل داشته باشد. branchها از `main` تازه ساخته شوند؛ PRها به `main` باشند و تا سبزشدن CI و review مرج نشوند.

الگوی نام‌گذاری:
- `feature/KAN-16-internal-contract`
- `feature/KAN-17-transfer-model`
- `feature/KAN-18-create-transfer-api`
- `feature/KAN-19-internal-saga`
- `test/KAN-20-internal-transfer-tests`
- `feature/KAN-92-saga-migration`
- `feature/KAN-93-s2-command-outbox`

نمونهٔ دستورات برای هر task:

```bash
git checkout main
git pull --ff-only origin main
git checkout -b feature/KAN-18-create-transfer-api

# فقط فایل‌های مربوط به همین Jira task را تغییر دهید
git status
git diff --check
git add <file-1> <file-2>
git commit -m "feat(KAN-18): make transfer creation idempotent"
git push -u origin feature/KAN-18-create-transfer-api
```

سپس در GitHub یک PR به `main` باز کنید:
- Title: `[KAN-18] Idempotent transfer creation API`
- Description: خلاصه، Jira key، فایل‌های تغییرکرده، تست‌های اجراشده و موارد باز.
- Jira link: `KAN-18` (در صورت نیاز URL/شمارهٔ مرتبط با issue از Jira برداشته شود؛ شناسهٔ نامعلوم را `xx` بگذارید).
- Merge فقط پس از CI سبز و review انجام شود.

## 9. تقسیم کار و زمان‌بندی

تخصیص فعلی Storyها در Sprint 5 متوازن است: Hassan روی KAN-8/11/14/88، Erfan روی KAN-9/12/89/91 و Parsa روی KAN-10/13/15/90. برای این scope نیازی به ساخت Story تکراری یا تغییر assignmentهای موجود دیده نشد.

Sprint 5 در Jira از 2026-12-05 تا 2026-12-19 ثبت شده (دو هفته)، در حالی که هدف تیم در این درخواست یک هفته است. تاریخ Sprint فعال را بدون توافق تیم تغییر ندهید؛ یک deadline داخلی 7 روزه تعیین کنید و وابستگی‌های S2/S1 را در روز اول پیگیری کنید.

## 10. ورودی‌های باز برای تکمیل نهایی

1. تأیید رسمی S2 برای AsyncAPI v0.4.0 و ترتیب Hold → ExecuteInternalTransfer / Capture / Release.
2. گزارش ۲ که گفتید User Storyها و taskها را تعریف کرده است؛ در مخزن فعلی `docs/reports` فقط `session-09.md` دیده شد و `docs/HW4_report.html` گزارش جلسهٔ ۴ است.
3. اگر ZIP قراردادها/سند پروژه نسخهٔ دیگری از قراردادهای مخزن دارد، همان فایل را در مخزن یا همین گفت‌وگو در دسترس قرار دهید تا با نسخهٔ موجود تطبیق داده شود.
