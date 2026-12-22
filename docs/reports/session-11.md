# گزارش نهایی تمرین جلسهٔ ۱۱ - S3 Payment Orchestration

**تحویل‌دهنده:** تیم s3  
**درس:** آزمایشگاه مهندسی نرم افزار  
**تاریخ:** ۲۲ دسامبر ۲۰۲۶  
**مخزن:** https://github.com/itz-ha3san/starter-java  
**Commit نهایی کد:** `68e0a76e305fd30a93468143dd55baed19a7e8fb`

## خلاصهٔ اجرایی

هدف این مرحله ارزیابی کارایی Endpoint ثبت انتقال و بررسی ظرفیت پردازش ناهمگام S3 بود. معیار اصلی `PAY-NFR-01`، زمان پاسخ `POST /api/v1/transfers` با پاسخ `201 Created` و شرط `p95 < 800 ms` است. در آزمون‌های محلی ثبت‌شده، سه اجرای Baseline و سه اجرای After در ۲۰ RPS، یک اجرای ۴۰ RPS و سه اجرای تأییدی ۸۰ RPS انجام شد؛ تمام این اجراها شرط p95 را پاس کردند. اصلاح Outbox نیز باعث شد پیام‌های S4 پس از تست‌های محلی ۲۰، ۴۰ و ۸۰ RPS تخلیه شوند.

## ۱. معیار، محیط و نتایج عملکرد

آزمون‌ها با Docker Compose محلی، دو Replica از S3، PostgreSQL و Stubهای همسایه اجرا شدند. دیتاست هر سناریوی اصلی شامل ۵۰۰٬۰۰۰ ردیف Transfer و ۱٬۰۰۰ حساب متمایز، بدون Self-transfer بود. Warm-up برابر ۳۰ ثانیه و مدت بار اندازه‌گیری‌شده برای هر اجرا ۱۸۰ ثانیه بود. منابع تخصیص‌یافته به هر Replica برنامه و PostgreSQL برابر ۲ vCPU و ۱ GiB حافظه بود. ابزار بار k6 نسخهٔ 0.54.0 استفاده شد.

### نتایج تجمیعی

| سناریو | تعداد اجرا | p50 میانه | p95 میانه | p99 میانه | Throughput | خطا | Dropped |
|---|---:|---:|---:|---:|---:|---:|---:|
| Baseline - 20 RPS | 3 | 50.2 ms | 59.0 ms | 65.5 ms | 20 RPS | 0% | 0 |
| After - 20 RPS | 3 | 50.4 ms | 58.1 ms | 63.1 ms | 20 RPS | میانه 0% | میانه 0 |
| After - 40 RPS | 1 | 48.9 ms | 58.3 ms | 64.6 ms | 40 RPS | 0% | 0 |
| After - 80 RPS (تأییدی) | 3 | 50.4 ms | 61.2 ms | 67.4 ms | 80 RPS | میانه 0% | 0 |

### جزئیات تکرارها

- **Baseline در ۲۰ RPS:** مقادیر p50 برابر 50.2، 50.9 و 49.5 ms؛ مقادیر p95 برابر 60.4، 59.0 و 56.0 ms؛ و مقادیر p99 برابر 67.5، 65.5 و 60.4 ms بودند. هر سه اجرا با Error rate برابر صفر و بدون Dropped iteration پایان یافتند.
- **After در ۲۰ RPS:** مقادیر p50 برابر 50.8، 48.8 و 50.4 ms؛ مقادیر p95 برابر 68.3، 58.1 و 58.0 ms؛ و مقادیر p99 برابر 984.7، 62.7 و 63.1 ms بودند. اجرای اول یک outlier داشت (Error rate برابر 0.11% و چهار Dropped iteration) و در محاسبه و گزارش حذف نشده است.
- **After در ۴۰ RPS:** یک اجرای ۱۸۰ثانیه‌ای با p50 برابر 48.9 ms، p95 برابر 58.3 ms، p99 برابر 64.6 ms، خطای صفر و بدون Dropped iteration ثبت شد.
- **After در ۸۰ RPS:** p95 سه اجرای تأییدی به‌ترتیب 67.8، 61.2 و 58.7 ms بود و میانهٔ p99 برابر 67.4 ms ثبت شد. در یکی از سه اجرا Error rate برابر 0.01% و در دو اجرای دیگر صفر بود؛ هیچ Dropped iteration ثبت نشد.

**نتیجهٔ معیار:** شرط `p95 < 800 ms` در تمام اجراهای فوق برقرار بود. بالاترین بار تأییدی ثبت‌شده در این مجموعه ۸۰ RPS است. این معیار زمان پذیرش HTTP با پاسخ 201 را می‌سنجد و معادل زمان تکمیل انتهابه‌انتهای Saga تا وضعیت `SETTLED` نیست.

## ۲. تحلیل گلوگاه، فرضیه و بهبود

اندازه‌گیری JFR در Baseline نشان داد CPU میانگین دو Replica به‌ترتیب ۵٫۳۴٪ و ۵٫۳۹٪ از سقف ۲ vCPU بوده و مکث p95 مربوط به GC کمتر از ۳٫۲ ms است؛ بنابراین CPU saturation و GC عامل غالب نبودند. در پروفایل Wall-clock، انتظار `SocketRead` به مقصد `neighbours:9000` روی Thread با نام `scheduling-1` در App 1 شامل ۵٬۳۹۴ رخداد و ۲۷۲٫۹۹۲ ثانیه زمان تجمعی و در App 2 شامل ۵٬۴۰۴ رخداد و ۲۷۳٫۴۷۱ ثانیه زمان تجمعی بود؛ میانگین هر انتظار حدود ۵۰٫۶ ms ثبت شد. در بار ۸۰ RPS پیش از اصلاح، ۶٬۳۹۰ پیام Outbox (شامل ۶٬۳۷۶ پیام `PENDING` و ۱۴ پیام `PROCESSING`) باقی می‌ماند و نرخ پردازش مشاهده‌شده حدود ۲۸٫۶ پیام بر ثانیه بود که با ظرفیت نظری Dispatcher ترتیبی دو Replica تطبیق داشت. با Batch برابر ۲۵ پیام، latency برابر ۵۰ ms برای هر فراخوانی S4 و وقفهٔ ۵۰۰ ms پس از هر Batch، ظرفیت نظری هر Replica برابر `25 / (25 × 0.050 + 0.500) = 14.29` پیام بر ثانیه و ظرفیت دو Replica برابر ۲۸٫۵۷ پیام بر ثانیه است.

فرضیه این بود که انتظار I/O همگام S4 و پردازش ترتیبی Batchها ظرفیت تخلیهٔ Outbox را محدود می‌کند؛ برای رفع آن، در [PR #123](https://github.com/itz-ha3san/starter-java/pull/123) Poller مستقل S4 و Worker Pool محدود با مقدار پیش‌فرض ۸ Worker برای هر Replica و Poll interval برابر ۵۰ ms اضافه شد و Permit پیش از Claim رزرو می‌شود. پس از این اصلاح، Outbox در تست‌های محلی ۲۰، ۴۰ و ۸۰ RPS تخلیه شد و سه اجرای ۸۰ RPS با میانهٔ p95 برابر ۶۱٫۲ ms ثبت شدند؛ این تغییر ظرفیت پردازش ناهمگام را بهبود می‌دهد و ادعای کاهش معنادار latency HTTP مطرح نمی‌کند.

### شواهد PostgreSQL

سه اجرای `EXPLAIN` برای Lookup ناموجود Idempotency از Index موجود `uq_transfers_idempotency_key` استفاده کردند و Execution Time بین ۰٫۰۶۶ و ۰٫۰۸۷ ms بود. این آزمایش Lookup ناموجود را پوشش می‌دهد. در Snapshot مربوط به `pg_stat_statements`، میانگین چهار Query عملیاتی اصلی بین ۰٫۱۱۴ و ۰٫۲۸۷ ms ثبت شد؛ Query اعتبارسنجی Seed با میانگین ۵۸۶٫۳۳۵ ms مربوط به بار k6 نبود. متن Query مربوط به `lockTimedOutRiskChecks` نیز در مستند فنی کارایی نگهداری شده است.

Artifactهای پروفایل و سنجش Baseline در مخزن: [خلاصهٔ k6](https://github.com/itz-ha3san/starter-java/blob/main/docs/perf/baseline-k6.json)، [خلاصهٔ JFR](https://github.com/itz-ha3san/starter-java/blob/main/docs/perf/jfr-summary-baseline.json)، [پروفایل Wall-clock](https://github.com/itz-ha3san/starter-java/blob/main/docs/perf/wall-clock-profile-baseline.json) و [Flame Graph](https://github.com/itz-ha3san/starter-java/blob/main/docs/perf/flamegraph-baseline-wallclock.svg).

## ۳. داشبورد RED و شواهد Grafana

داشبورد RED برای نمایش نرخ درخواست، نرخ خطا و latency بر اساس مسیر Endpoint طراحی شده است. نمودارهای Histogram در Prometheus برای مشاهدهٔ روند و برآورد percentile استفاده می‌شوند؛ برای ارزیابی مستقیم `PAY-NFR-01`، مقدار p95 خام k6 ملاک این گزارش است.

تصاویر واقعی داشبورد ذخیره‌شده در مخزن:

- **Baseline - 20 RPS:** [dashboard-baseline2.png](https://github.com/itz-ha3san/starter-java/blob/main/docs/perf/dashboard-baseline2.png)
- **After - 80 RPS:** [dashboard-capacity-80-after.png](https://github.com/itz-ha3san/starter-java/blob/main/docs/perf/dashboard-capacity-80-after.png)
- **Grafana Dashboard JSON:** [red-dashboard.json](https://github.com/itz-ha3san/starter-java/blob/main/monitoring/grafana/dashboards/red-dashboard.json)

مقدار لحظه‌ای Req/s پس از پایان بار می‌تواند صفر باشد؛ برای تفسیر صحیح باید بازهٔ زمانی اجرای تست و پنل Peak/History انتخاب شود، نه صرفاً مقدار لحظه‌ای پس از اتمام تست.

## ۴. CI، تست دود و Artifact انتشار

[اجرای CI شمارهٔ 51094970579](https://github.com/itz-ha3san/starter-java/actions/runs/51094970579) روی Commit `68e0a76e305fd30a93468143dd55baed19a7e8fb` با موفقیت کامل پایان یافت. هر پنج Job شامل Backend، Frontend، API Contracts، Docker Build Check و Performance Smoke موفق بودند. Job مربوط به Performance Smoke ابتدا Seed کامل ۵۰۰٬۰۰۰ Transfer / ۱٬۰۰۰ حساب را اعتبارسنجی کرد؛ سپس تست دود روی Seed کوچک ۱۰٬۰۰۰ رکوردی با بار ۵ RPS به مدت ۳۰ ثانیه اجرا شد و Drain شدن Outbox و صحت مسیرهای Stub بررسی شد. این Smoke یک Regression sentinel سبک است و جایگزین Benchmark پذیرش محلی ۲۰ RPS با دیتاست کامل نیست.

[PR #133](https://github.com/itz-ha3san/starter-java/pull/133) برای قطعی‌کردن آماده‌سازی Kafka در محیط Performance ادغام شد: هر دو Replica در Overlay تست منتظر تکمیل `kafka-init` می‌مانند و readiness وجود ۱۱ Topic موردنیاز با سه Partition را بررسی می‌کند. این تغییر فقط به زیرساخت تست Performance مربوط است و رفتار Compose پایه/مسیر پرداخت را تغییر نمی‌دهد.

[اجرای Release شمارهٔ 51094970553](https://github.com/itz-ha3san/starter-java/actions/runs/51094970553) با موفقیت Image زیر را منتشر کرد:

- **Image:** `ghcr.io/itz-ha3san/labbank-payment:sha-68e0a76`
- **Digest:** `sha256:69c193250cb3ab321747a1a728534431a9e46d2c52aecce87c3b50792c3f2934`

## ۵. نتایج فرانت‌اند

| شاخص | نتیجه |
|---|---:|
| JavaScript اصلی | 248.54 kB خام / 77.02 kB gzip |
| CSS | 7.05 kB خام / 2.10 kB gzip |
| HTML | 0.69 kB خام / 0.43 kB gzip |
| Lighthouse Performance | 100 |
| Accessibility | 100 |
| Best Practices | 100 |
| SEO | 63 |
| LCP | 750.9 ms |
| TBT | 0 ms |
| CLS | 0 |
| تعداد درخواست در Capture موجود | ۵ |

امتیاز SEO برابر ۶۳ به‌علت دستور `Disallow: /` در `robots.txt` محیط CI است و امتیاز SEO محیط Production محسوب نمی‌شود. Capture موجود پنج درخواست اولیه دارد و در آن XHR/Fetch زنجیره‌ای ثبت نشده است.

در صفحهٔ تاریخچه، `frontend/src/pages/HistoryPage.tsx` از `limit=20`، `cursor` و `next_cursor` به‌همراه دکمهٔ «نمایش موارد بیشتر» استفاده می‌کند و `OFFSET` ندارد. دو Health probe صفحهٔ اصلی در `frontend/src/lib/health.ts` با `Promise.all` هم‌زمان اجرا می‌شوند، نه به‌صورت زنجیره‌ای.

## جمع‌بندی

- `PAY-NFR-01` در سه اجرای Baseline و سه اجرای After در ۲۰ RPS، یک اجرای ۴۰ RPS و سه اجرای تأییدی ۸۰ RPS پاس شد.
- تحلیل JFR و رفتار Outbox، پردازش ترتیبی فراخوانی‌های S4 را به‌عنوان محدودیت اصلی ظرفیت پردازش ناهمگام مشخص کرد؛ Poller مستقل و Worker Pool محدود در PR #123 این مسیر را اصلاح کرد.
- پس از اصلاح، Outbox در سناریوهای محلی ثبت‌شده تا ۸۰ RPS تخلیه شد.
- CI اصلی S3 و Performance Smoke سبز هستند و Image مبتنی بر Commit نهایی با Digest مشخص منتشر شده است.
- Bundle، Lighthouse و پیاده‌سازی Cursor-based pagination مستند شده‌اند.

## پیوندهای شواهد

- مخزن S3: https://github.com/itz-ha3san/starter-java
- PR #123 - بهبود Outbox: https://github.com/itz-ha3san/starter-java/pull/123
- PR #133 - آماده‌سازی قطعی Kafka برای Performance: https://github.com/itz-ha3san/starter-java/pull/133
- CI Run #51094970579: https://github.com/itz-ha3san/starter-java/actions/runs/51094970579
- Release Run #51094970553: https://github.com/itz-ha3san/starter-java/actions/runs/51094970553
- مستند فنی تفصیلی: https://github.com/itz-ha3san/starter-java/blob/main/docs/performance.md