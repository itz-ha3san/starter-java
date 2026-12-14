# گزارش جلسه ۱۰ — \<S3-PAY\>

> این فایل را در docs/reports/session-10.md بگذارید. یک تا دو صفحه کافی است. کارهای روزمره (PRها، Reviewها، Commitها، Storyها و نقش‌ها) را اینجا ننویسید؛ آن‌ها را از GitHub و Jira می‌بینیم.

## ۱. بخش‌های بحرانی

لینک: [docs/concurrency.md](../concurrency.md)

| بخش بحرانی | قاعده | تست | اجرای قرمز | اجرای سبز (چند تکرار) | سازوکار | ADR |
| ----- | ----- | ----- | ----- | ----- | ----- | ----- |
| ۱. ایجاد همزمان Saga Step | برای هر ترکیب transfer\_id و step فقط یک رکورد و یک operation\_id وجود داشته باشد. همه‌ی فراخوان‌ها باید همان رکورد canonical را دریافت کنند. | concurrentSagaStepCreationConvergesOnOneOperationId و primaryKeyCollisionWithAnotherSagaStepDoesNotReturnUnrelatedRow در SagaExternalTransferSettlementE2ETest | در اجرای اولیه، ۴ مورد از ۱۰ اجرای تست هم‌زمان با DuplicateKeyException روی قید saga\_steps\_pkey شکست خوردند. | (RepeatedTest(20@همه تست ها پاس شدند. | INSERT ... ON CONFLICT DO NOTHING | ADR-0006 |
| ۲. دریافت همزمان نتایج S5 | برای هر انتقال فقط یک تصمیم نهایی ثبت شود و نتایج متناقض باعث ایجاد چند دستور مالی نشوند. | concurrentSettledAndRejectedS5ResultsCreateOnlyOneCapture در SagaExternalTransferSettlementE2ETest | اجرای قرمز مستقلی برای این تست ثبت نشده است. | (RepeatedTest(20@همه تست ها پاس شدند. | ثبت تصمیم نهایی در پایگاه داده، Inbox پیام‌ها و جلوگیری از ایجاد دستور مالی تکراری | ADR-0006 |

### **توضیح اجرای قرمز و سبز**

در بخش اول، اجرای اولیه‌ی تست همزمانی نشان داد که دستور درج، تعارض روی کلید اصلی جدول saga\_steps را پوشش نمی‌دهد. علت آن استفاده از خط زیر بود که در نتیجه برخورد روی id باعث DuplicateKeyException میشد:  
ON CONFLICT (transfer\_id, step) DO NOTHING   
با تغییر دستور به ON CONFLICT DO NOTHING و سپس بازیابی رکورد بر اساس کلید منطقی انتقال و مرحله، همه‌ی فراخوان‌ها به رکورد canonical هدایت می‌شوند. همچنین تست برخورد کلید اصلی بررسی می‌کند که یک رکورد نامرتبط به‌اشتباه به‌عنوان نتیجه‌ی موفق برگردانده نشود.  
در بخش دوم، ده نتیجه همزمان S5 شامل پنج نتیجه‌ی SETTLED و پنج نتیجه‌ی REJECTED بررسی می‌شوند. طبق قرارداد فعلی S3/S2، ثبت تصمیم SETTLED باعث ایجاد یک دستور Capture می‌شود، اما وضعیت انتقال تا دریافت تأیید CAPTURED از S2 به SETTLED تغییر نمی‌کند.

### **نتیجه‌ی اجرای تست‌ها**

دستور زیر برای اجرای تست‌های دو کلاس SagaExternalTransferSettlementE2ETest و TransferPostgresIntegrationTest اجرا شد:

```sh
mvn -B -Dtest="SagaExternalTransferSettlementE2ETest,TransferPostgresIntegrationTest" test
```

این اجرا شامل تست‌های همزمانی با ۲۰ تکرار و تست Idempotency با ۱۰ درخواست همزمان و ۲۰ تکرار است که هر ۸۰ تست پاس شدند.

## ۲. دو نمونه از سرویس

دستور زیر اجرا و هر دو نمونه با موفقیت اجرا شدند.

```sh
docker compose up -d --build app app-2
```

| بخش بحرانی | تعداد درخواست | پاسخ‌ها (کد HTTP و تعداد) | پرس‌وجوی بررسی Invariant | نتیجه‌ی پرس‌وجو | درست است؟ |
| ----: | ----: | ----: | ----: | ----- | ----: |
| ۱. Saga Step (جایگزین سقف روزانه) | ۲۰ (۱۰ به هر نمونه) | 20 \* 200 | اولین SQL | یک OperationID | بله |
| ۲. تصمیم نهایی S5 | ۲۰ (۱۰ به هر نمونه) | 20 \* 200 | دومین SQL | SETTLED \= 1 | بله |

## 

```sql
SELECT
    COUNT(*) AS total_rows,
    COUNT(DISTINCT operation_id) AS unique_operation_ids,
    MIN(operation_id) AS operation_id
FROM saga_steps
WHERE transfer_id = '<TRANSFER_UUID>'::uuid
  AND step = '<STEP_NAME>';
```

## 

```sql
SELECT
    transfer_id,
    COUNT(*) AS decision_count,
    STRING_AGG(decision, ', ') AS decisions
FROM s5_final_decisions
WHERE transfer_id = '<TRANSFER_UUID>'::uuid
GROUP BY transfer_id;
```

## ۳. خطاهایی که دیدید

هر خطای ۵۰۰، Deadlock، Timeout یا رفتار عجیبی که حین کار دیدید و کاری که برایش کردید. اگر چیزی ندیدید، بنویسید «ندیدیم».

| چه دیدیم | کد خطای PostgreSQL | علت | اصلاح |
| ----: | ----: | ----: | ----: |
| ندیدیم |  |  |  |

## ۴. Idempotency-Key هم‌زمان

- Endpoint:  
  POST /api/v1/transfers  
- نام تست: tenConcurrentRequestsWithSameIdempotencyKeyCommitOnlyOneTransferAndOneOutboxCommand در کلاس TransferPostgresIntegrationTest   
- نتیجه: تست با موفقیت اجرا شد. ۱۰ درخواست همزمان با یک Idempotency-Key و بدنه یکسان، در هر بار اجرا، یک Transfer یکسان دریافت کردند. فقط یک رکورد در جدول transfers، یک رکورد در outbox\_messages و یک رکورد در idempotency\_responses ایجاد شد. تست بیست بار تکرار شد. هر ۳۶ تست کلاس با موفقیت پاس شدند.  
- کدام خط کد جلوی اثر دوم را می‌گیرد:  
  - TransferRepository.java: دستور ON CONFLICT (idempotency\_key) DO NOTHING در SQL\_INSERT\_TRANSFER به همراه Unique Constraint دیتابیس.  
  - TransferService.java: شرط if (\!saved.id().equals(transfer.id())) return saved; مانع ثبت رویداد و اثر جانبی مجدد برای درخواست تکراری می‌شود.

## ۵. فرانت‌اند

در زمان اجرای آزمون‌های رابط کاربری، درخواست ایجاد انتقال از فرانت‌اند به بک‌اند ارسال شد، اما پاسخ 503 Service Unavailable دریافت شد (سرویس S1 در محیط توسعه در دسترس نیست و S3 برای اعتبارسنجی اطلاعات مشتری به این سرویس وابستگی دارد). به همین دلیل، امکان تکمیل فرآیند ایجاد انتقال و بررسی اثر آن در پایگاه داده فراهم نشد. آزمون‌های دوبار کلیک سریع، باز کردن هم‌زمان فرم در دو تب مرورگر و نمایش پاسخ 409 Conflict از طریق رابط کاربری اجرا نشدند.

| آزمون | فرم | چه دیدید | چند اثر در پایگاه‌داده |
| ----: | ----: | ----: | ----: |
| دوبار کلیک سریع |  |  |  |
| دو تب مرورگر |  |  |  |
| پیام ۴۰۹ |  | متن پیام: |  |

