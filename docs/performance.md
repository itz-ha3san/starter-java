# مستند فنی کارایی - S3 Payment Orchestration

**درس:** آزمایشگاه مهندسی نرم افزار  
**تمرین:** جلسهٔ ۱۱  
**تیم:** s3  
**تاریخ شواهد:** ۲۱ و ۲۲ دسامبر ۲۰۲۶

## ۱. معیار و روش اندازه‌گیری

معیار اصلی PAY-NFR-01 زمان پاسخ Endpoint زیر را می‌سنجد:

- Method / Route: POST /api/v1/transfers
- پاسخ مورد انتظار: 201 Created
- شرط پذیرش: p95 کمتر از 800 ms

این معیار زمان پذیرش HTTP را اندازه‌گیری می‌کند؛ با توجه به معماری Saga و Transactional Outbox، زمان تکمیل انتهابه‌انتهای انتقال تا وضعیت SETTLED جداگانه است و با p95 این Endpoint یکسان نیست.

محیط اندازه‌گیری Docker Compose محلی، شامل دو Replica از S3، PostgreSQL، Kafka و Stubهای همسایه برای S1 و S4 بود. مشخصات اجرای آزمون:

| پارامتر | مقدار |
|---|---|
| دیتاست | 500,000 Transfer |
| حساب‌های متمایز | 1,000 |
| Self-transfer | صفر |
| Warm-up | 30 ثانیه |
| مدت بار اندازه‌گیری | 180 ثانیه برای هر اجرا |
| منابع هر Replica برنامه | 2 vCPU و 1 GiB |
| منابع PostgreSQL | 2 vCPU و 1 GiB |
| ابزار بار | k6 نسخهٔ 0.54.0 |
| تکرار Baseline و After در 20 RPS | هرکدام 3 اجرا |
| ظرفیت‌سنجی After | یک اجرا در 40 RPS و سه اجرای تأییدی در 80 RPS |

Seed با استفاده از PostgreSQL و دادهٔ تکرارپذیر تولید شد و تعداد Transferها، حساب‌ها و نبود Self-transfer پیش از آزمون کنترل شد.

## ۲. نتایج Baseline در 20 RPS

| شاخص | اجرا 1 | اجرا 2 | اجرا 3 | میانه |
|---|---:|---:|---:|---:|
| p50 | 50.2 ms | 50.9 ms | 49.5 ms | 50.2 ms |
| p95 | 60.4 ms | 59.0 ms | 56.0 ms | 59.0 ms |
| p99 | 67.5 ms | 65.5 ms | 60.4 ms | 65.5 ms |
| Throughput | 20 RPS | 20 RPS | 20 RPS | 20 RPS |
| Error rate | 0% | 0% | 0% | 0% |
| Dropped iterations | 0 | 0 | 0 | 0 |

هر سه اجرای Baseline شرط PAY-NFR-01 را پاس کردند. خلاصهٔ قابل‌ماشین‌خوانی در docs/perf/baseline-k6.json نگهداری می‌شود.

## ۳. پروفایلینگ Baseline و شواهد گلوگاه

### ۳.۱ CPU، حافظه و GC

دو ضبط JFR پانزده‌دقیقه‌ای برای Replicaها موجود است و هر سه پنجرهٔ اندازه‌گیری k6 در هر دو ضبط قرار دارند. در پنجره‌های بار:

| شاخص | App 1 | App 2 |
|---|---:|---:|
| میانگین CPU از سقف 2 vCPU | 5.34% | 5.39% |
| بیشینهٔ CPU نمونه‌برداری‌شده | 7.56% | 8.49% |
| بیشینهٔ Thread زنده | 47 | 46 |
| بیشترین حافظهٔ ثبت‌شده | 362.6 MiB | 365.4 MiB |

مکث p95 مربوط به GC کمتر از 3.2 ms بود. این شواهد نشان می‌دهند CPU saturation یا مکث GC عامل غالب در بار Baseline نبوده است.

### ۳.۲ Wall-clock و انتظار شبکه


با توجه به فرضیهٔ I/O، رخدادهای jdk.SocketRead در دو JFR و فقط در سه پنجرهٔ اندازه‌گیری 180ثانیه‌ای تحلیل شدند؛ Warm-up از تحلیل حذف شد. رخدادهای مرتبط با neighbours:9000 روی Thread با نام scheduling-1 چنین بودند:

| Replica | رخداد SocketRead | زمان تجمعی انتظار | میانگین هر رخداد |
|---|---:|---:|---:|
| App 1 | 5,394 | 272.992 s | 50.61 ms |
| App 2 | 5,404 | 273.471 s | 50.605 ms |

زمان تجمعی، زمان انتظار Thread است و CPU time نیست. مقدار حدود 50.6 ms برای هر رخداد با latency Stub همسایه و فراخوانی همگام S4 سازگار است. نمودار Wall-clock در docs/perf/flamegraph-baseline-wallclock.svg و دادهٔ خلاصه در docs/perf/wall-clock-profile-baseline.json موجود است.

### ۳.۳ تطبیق با ظرفیت Outbox پیش از اصلاح

در بار 80 RPS پیش از اصلاح Dispatcher، در پایان مهلت Drain تعداد 6,390 پیام Outbox باقی مانده بود: 6,376 پیام PENDING و 14 پیام PROCESSING. نرخ پردازش مشاهده‌شده تقریباً 5,143 / 180 = 28.6 پیام در ثانیه بود.

Dispatcher قبلی در هر Replica حداکثر 25 پیام S4 را Claim و سپس ترتیبی پردازش می‌کرد. با latency حدود 50 ms برای هر فراخوانی S4 و وقفهٔ 500 ms پس از هر Batch، ظرفیت نظری چنین است:

    25 / (25 × 0.050 s + 0.500 s) = 14.29 messages/s per replica
    2 replicas × 14.29 = 28.57 messages/s

ظرفیت نظری 28.57 پیام در ثانیه با نرخ 28.6 پیام در ثانیهٔ مشاهده‌شده هم‌خوان است. بنابراین محدودیت اصلی این سناریو ظرفیت پردازش ترتیبی پیام‌های S4 در Outbox بود، نه پذیرش HTTP یا CPU.

## ۴. بهبود پیاده‌سازی‌شده و نتایج After

PR #123 مسیر S4 را از Dispatcher ترتیبی Kafka جدا کرد و برای آن Poller و Worker Pool محدود و مستقل ایجاد کرد. تنظیمات پیش‌فرض شامل 8 Worker برای هر Replica (قابل تنظیم در بازهٔ 1 تا 16) و Poll interval برابر 50 ms است. پیش از Claim هر ردیف، Permit رزرو می‌شود تا پیام‌های Leaseشده در صف محلی نامحدود جمع نشوند. مسیر Kafka ترتیبی باقی مانده و semantics مربوط به SKIP LOCKED، Lease، Retry/Backoff و Idempotency حفظ شده‌اند.

پیوند تغییر: https://github.com/itz-ha3san/starter-java/pull/123

### ۴.۱ After در 20 RPS

| شاخص | اجرا 1 | اجرا 2 | اجرا 3 | میانه |
|---|---:|---:|---:|---:|
| p50 | 50.8 ms | 48.8 ms | 50.4 ms | 50.4 ms |
| p95 | 68.3 ms | 58.1 ms | 58.0 ms | 58.1 ms |
| p99 | 984.7 ms | 62.7 ms | 63.1 ms | 63.1 ms |
| Throughput | 20 RPS | 20 RPS | 20 RPS | 20 RPS |
| Error rate | 0.11% | 0% | 0% | میانه 0% |
| Dropped iterations | 4 | 0 | 0 | میانه 0 |

اجرای اول دارای outlier بود: p99 برابر 984.7 ms، بیشینهٔ 2,744.4 ms، Error rate برابر 0.11% و چهار Dropped iteration. این اجرا از آمار حذف نشده است. میانهٔ p95 در Before برابر 59.0 ms و در After برابر 58.1 ms است؛ بنابراین هدف اصلی تغییر، افزایش ظرفیت تخلیهٔ Outbox بود و نه ادعای کاهش معنادار latency HTTP.

### ۴.۲ ظرفیت 40 و 80 RPS

| سناریو | اجرا | p50 میانه | p95 میانه | p99 میانه | Throughput | Error rate | Dropped |
|---|---:|---:|---:|---:|---:|---:|---:|
| After - 40 RPS | 1 | 48.9 ms | 58.3 ms | 64.6 ms | 40 RPS | 0% | 0 |
| After - 80 RPS تأییدی | 3 | 50.4 ms | 61.2 ms | 67.4 ms | 80 RPS | میانه 0% | 0 |

در سه اجرای تأییدی 80 RPS، p95 به‌ترتیب 67.8، 61.2 و 58.7 ms بود. در یکی از اجراها Error rate برابر 0.01% و در دو اجرای دیگر صفر بود؛ هیچ Dropped iteration ثبت نشد. هر سه اجرا شرط p95 کمتر از 800 ms را پاس کردند.

### ۴.۳ تخلیهٔ Outbox

| بار محلی | وضعیت پس از اصلاح |
|---|---|
| 20 RPS | Outbox drained |
| 40 RPS | Outbox drained |
| 80 RPS | Outbox drained |

پس از اصلاح، Outbox در اجرای‌های محلی 20، 40 و 80 RPS به صفر رسید. در بار 80 RPS، این نتیجه در مقابل 6,390 پیام باقی‌مانده پیش از اصلاح ثبت شد.

## ۵. شواهد PostgreSQL

سه اجرای EXPLAIN برای Lookup ناموجود Idempotency از Index موجود uq_transfers_idempotency_key استفاده کردند؛ Execution Time بین 0.066 و 0.087 ms بود. این آزمایش Lookup از نوع miss را پوشش می‌دهد.

در Snapshot مربوط به pg_stat_statements، میانگین چهار Query عملیاتی اصلی بین 0.114 و 0.287 ms بود. Query با میانگین 586.335 ms مربوط به شمارش حساب‌های متمایز برای اعتبارسنجی Seed بود و جزو بار k6 نبود. Snapshotهای pg_stat_activity پس از آزمون گرفته شده‌اند و وضعیت انتظار در اوج بار را نشان نمی‌دهند.

## ۶. فرانت‌اند

| شاخص | اندازه / امتیاز |
|---|---:|
rmance | 100 |
=======
| JavaScript اصلی | 248.54 kB خام / 77.02 kB gzip (پیش از `#124`) → **313.22 kB خام / 93.93 kB gzip (فعلی)** |
| CSS | 7.05 kB خام / 2.10 kB gzip (پیش از `#124`) → **46.85 kB خام / 9.64 kB gzip (فعلی)** |
| HTML | 0.69 kB خام / 0.43 kB gzip → 0.72 kB خام / 0.46 kB gzip |
| Lighthouse Performance | 100 (اندازه‌گیری ۲۰ دسامبر؛ پیش از تغییر UI در `#124`) |

| Accessibility | 100 |
| Best Practices | 100 |
| SEO | 63 |
| LCP | 750.9 ms |
| TBT | 0 ms |
| CLS | 0 |
| تعداد درخواست در Capture موجود | 5 |


امتیاز SEO برابر 63 به‌علت Disallow: / در robots.txt محیط CI است و امتیاز SEO Production محسوب نمی‌شود. Capture موجود پنج درخواست اولیه دارد و در آن XHR/Fetch زنجیره‌ای ثبت نشده است. عددهای Lighthouse و Waterfall فعلی مربوط به بستهٔ پیش از `#124` بوده و روی بستهٔ فعلی بازاندازی نشده‌اند؛ CI در هر Run آزمون Lighthouse Mobile و Waterfall را اجرا و Artifact `s3-frontend-lighthouse-mobile` را منتشر می‌کند.

صفحهٔ تاریخچه در frontend/src/pages/HistoryPage.tsx از limit=20، cursor و next_cursor و دکمهٔ «نمایش موارد بیشتر» استفاده می‌کند و OFFSET ندارد. دو Health probe صفحهٔ اصلی در frontend/src/lib/health.ts با Promise.all هم‌زمان اجرا می‌شوند.

## ۷. CI و انتشار

CI Run شمارهٔ 51094970579 با موفقیت کامل پایان یافت و هر پنج Job شامل Backend، Frontend، API Contracts، Docker Build Check و Performance Smoke موفق بودند. Performance Smoke ابتدا Seed کامل 500,000 Transfer / 1,000 حساب را اعتبارسنجی کرد و سپس تست Regression سبک 5 RPS / 30 ثانیه را روی Seed کوچک 10,000 رکوردی اجرا کرد؛ Drain شدن Outbox و صحت مسیرهای Stub نیز بررسی شد.

CI: https://github.com/itz-ha3san/starter-java/actions/runs/51094970579

PR #133 آماده‌سازی Kafka در Overlay تست Performance را قطعی کرد: هر دو Replica منتظر تکمیل kafka-init می‌مانند و readiness وجود 11 Topic با سه Partition را بررسی می‌کند. این تغییر مختص زیرساخت تست Performance است.

PR: https://github.com/itz-ha3san/starter-java/pull/133

Release Run شمارهٔ 51094970553 Image زیر را منتشر کرد:

- Image: ghcr.io/itz-ha3san/labbank-payment:sha-68e0a76
- Digest: sha256:69c193250cb3ab321747a1a728534431a9e46d2c52aecce87c3b50792c3f2934

Release: https://github.com/itz-ha3san/starter-java/actions/runs/51094970553

## ۸. فایل‌های شواهد

- docs/perf/baseline-k6.json
- docs/perf/jfr-summary-baseline.json
- docs/perf/wall-clock-profile-baseline.json
- docs/perf/flamegraph-baseline-wallclock.svg
- docs/perf/dashboard-baseline2.png
- docs/perf/dashboard-capacity-80-after.png
- monitoring/grafana/dashboards/red-dashboard.json

## ۹. بازبینی رگرسیون لودتست ۲۲ دسامبر و اصلاح پایداری

پس از ادغام تغییرات مربوط به استقلال Startup/Readiness در `#129` تا `#133`، اجرای لودتست ۲۰ RPS روی محیط محلی تیم به‌درستی تکمیل نمی‌شد، در حالی‌که CI Performance Smoke (۵ RPS / ۳۰ ثانیه) سبز بود. فرضیهٔ این رگرسیون **پیش از هر تغییر کد** در [`docs/perf/load-regression-hypothesis.md`](perf/load-regression-hypothesis.md) ثبت شد و سپس اصلاحات زیر پیاده‌سازی شدند:

| ریشهٔ شناسایی‌شده | شاهد در کد/اسکریپت | اصلاح |
|---|---|---|
| Topicهای Kafka که پیش از `kafka-init` با ۱ Partition ساخته شده بودند توسط `--if-not-exists` اصلاح نمی‌شدند، در حالی‌که `#133` دقیقاً ۳ Partition را شرط Ready می‌دانست | `docker-compose.yml` (`kafka-init`) در برابر `perf_probe_kafka_topics` | `KAFKA_NUM_PARTITIONS=3` روی Broker و ارتقای `kafka-init` به `--alter --partitions 3` برای Topicهای موجود با Partition کمتر از ۳ |
| کاهش استخر زمان‌بند عمومی از ۶ به ۱ و اشتراک Pollerهای Kafka و S4 روی یک استخر ۲تایی | `SchedulingConfiguration` و `@Scheduled` در `OutboxDispatcher` | تفکیک به `taskScheduler` (۴ thread برای چهار کار دوره‌ای)، `outboxTaskScheduler` (۲ thread برای Kafka) و `s4OutboxTaskScheduler` (۲ thread مستقل برای S4) |
| رشد نامحدود کش Idempotency در Stub و شکنندگی `/stub/stats/reset` هنگام وجود درخواست در حال پردازش | `stub/perf_stub.py` و `perf/run.sh` | سقف ۵۰٬۰۰۰ ورودی برای کش، تست رگرسیون مربوطه، و ۵ تلاش مجدد با فاصلهٔ ۱ ثانیه برای Reset |

**وضعیت شواهد:** نتایج عددی بخش‌های ۲ تا ۸ مربوط به اجراهای محلی ۲۰/۲۱ دسامبر و نسخهٔ کد همان زمان معتبرند. اصلاحات ۲۲ دسامبر بر اساس تحلیل ریشه و تست‌های خودکار مربوطه تأیید شده‌اند، اما **سه اجرای ۲۰ RPS / ۵۰۰٬۰۰۰ رکوردی و آزمون ظرفیت روی Commit نهایی هنوز روی لپتاپ تیم تکرار نشده‌اند** و نباید به‌عنوان Benchmark تکرارشده روی Image نهایی معرفی شوند:

```bash
CONFIRM_DISPOSABLE_DB=YES RATE=20 RUNS=3 CAPTURE_JFR=0 bash perf/run-measurement.sh after
```

**موارد باقی‌مانده برای تکمیل رسمی:** تکرار سه اجرای ۲۰ RPS و تأیید تخلیهٔ Outbox روی Commit نهایی، ضبط JFR After، اجرای `EXPLAIN (ANALYZE, BUFFERS)` برای `lockTimedOutRiskChecks` روی دیتاست نماینده، مقایسهٔ Waterfall پیش/پس فرانت‌اند در صورت بازیابی Capture قدیمی، انتشار Image نهایی و به‌روزرسانی خط `PAYMENT_IMAGE` در `labbank-platform` با Verify سبز، دریافت تأیید تدریس‌یار و زدن تگ `s11` روی `main`.

**وضعیت الزام (`PAY-NFR-01`):** در همهٔ اجراهای ثبت‌شدهٔ ۲۰، ۴۰ و ۸۰ RPS برآورده شده است (`p95` میانهٔ ۵۸٫۱ ms در ۲۰ RPS در برابر آستانهٔ ۸۰۰ ms)؛ بااین‌حال پس از اصلاحات ۲۲ دسامبر، تأیید نهایی با سه اجرای تکرارشده روی Commit نهایی الزامی است.

