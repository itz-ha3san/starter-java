# گزارش نهایی تمرین جلسهٔ ۱۱ — S3 Payment Orchestration

**تحویل‌دهنده:** تیم s3  
**درس:** آزمایشگاه مهندسی نرم افزار  
**تاریخ جمع‌بندی:** ۲۲ دسامبر ۲۰۲۶  
**مخزن:** [itz-ha3san/starter-java](https://github.com/itz-ha3san/starter-java)  
**Commit مبنای کد:** [68e0a76e305f](https://github.com/itz-ha3san/starter-java/commit/68e0a76e305fd30a93468143dd55baed19a7e8fb)

## خلاصهٔ اجرایی

در اندازه‌گیری‌های محلی ثبت‌شده در ۲۱ دسامبر، معیار PAY-NFR-01 برای درخواست POST /api/v1/transfers در بارهای ۲۰، ۴۰ و ۸۰ درخواست بر ثانیه پاس شده است. در سه اجرای تأییدی ۸۰ RPS، میانهٔ p95 برابر ۶۱٫۲ ms بوده و Outbox پس از هر اجرا تخلیه شده است. تحلیل JFR نشان داد که محدودیت اصلی در مرحلهٔ پردازش ناهمگام S4 و Dispatcher ترتیبی Outbox بوده است؛ این مسیر در PR #123 با Worker Pool محدود و Poller مستقل بهبود یافت.

این اعداد متعلق به اندازه‌گیری‌های محلی قبلی هستند و روی Commit فعلی دوباره اجرا نشده‌اند. اجرای نهایی محلی در ۲۲ دسامبر پیش از شروع Seed و K6، به‌علت صفر بودن Targetهای Prometheus پس از ۳۰۰ ثانیه متوقف شد. این شکست به‌عنوان نتیجهٔ بارگذاری گزارش نمی‌شود و هیچ p95 جدیدی از آن استخراج نشده است.

## ۱. نتیجهٔ معیار عملکرد

PAY-NFR-01 برای POST /api/v1/transfers با پاسخ مورد انتظار 201 Created و آستانهٔ p95 کمتر از ۸۰۰ ms تعریف شده است. محیط محلی شامل دو Replica از S3، PostgreSQL و Stubهای همسایه بوده است. Seed شامل ۵۰۰٬۰۰۰ Transfer روی ۱٬۰۰۰ حساب متمایز، بدون Self-transfer بوده؛ Warm-up برابر ۳۰ ثانیه و مدت هر اجرای اندازه‌گیری ۱۸۰ ثانیه بوده است. محدودیت منابع هر Replica برنامه و PostgreSQL برابر ۲ vCPU و ۱ GiB بوده است.

| سناریو | تعداد اجرا | p50 میانه | p95 میانه | p99 میانه | نرخ بار | خطا / Dropped |
|---|---:|---:|---:|---:|---:|---|
| Baseline | ۳ | 50.2 ms | 59.0 ms | 65.5 ms | 20 RPS | 0% / 0 |
| After | ۳ | 50.4 ms | 58.1 ms | 63.1 ms | 20 RPS | میانه 0% / 0 |
| After - ظرفیت | ۱ | 48.9 ms | 58.3 ms | 64.6 ms | 40 RPS | 0% / 0 |
| After - ظرفیت تأییدی | ۳ | 50.4 ms | 61.2 ms | 67.4 ms | 80 RPS | میانه 0% / 0 |

جزئیات اجرای After در ۲۰ RPS: p95 سه اجرا ۶۸٫۳، ۵۸٫۱ و ۵۸٫۰ ms بوده است. اجرای اول دارای outlier با p99 برابر ۹۸۴٫۷ ms، خطای ۰٫۱۱٪ و چهار Dropped iteration بوده و از گزارش حذف نشده است. در سه اجرای تأییدی ۸۰ RPS، p95 به‌ترتیب ۶۷٫۸، ۶۱٫۲ و ۵۸٫۷ ms بوده است؛ یک اجرا خطای ۰٫۰۱٪ و دو اجرا خطای صفر داشته‌اند و هیچ Dropped iteration ثبت نشده است. Outbox پس از هر اجرای محلی ۲۰، ۴۰ و ۸۰ RPS به صفر رسید.

**نتیجهٔ NFR:** تمام اجراهای فوق از نظر p95 کمتر از ۸۰۰ ms قبول شده‌اند. ۸۰ RPS بالاترین بار تأییدیِ ثبت‌شده در این شواهد است، نه حداکثر ظرفیت سیستم. p95 فوق زمان پذیرش HTTP با پاسخ 201 را می‌سنجد و نباید به‌عنوان زمان تکمیل انتهابه‌انتهای Saga تا SETTLED تفسیر شود.

### وضعیت اجرای محلی ۲۲ دسامبر

فرمان سه‌اجرایی final-20 در مرحلهٔ readiness متوقف شد. Stack پس از چند تلاش به وضعیتی رسید که هر دو برنامه در حال اجرا بودند و درخواست /ready از طریق Proxy پاسخ 200 می‌داد؛ Kafka نیز در وضعیت healthy قرار گرفت و گروه مصرف‌کننده مجدداً به چهار عضو Stable رسید. بااین‌حال readiness به‌دلیل مشاهدهٔ صفر Target سالم در Prometheus پس از ۳۰۰ ثانیه fail شد. در این اجرا Seed، K6 و جمع‌آوری JFR بار آغاز نشد؛ بنابراین نتیجهٔ آن «Benchmark ناموفق» نیست، بلکه «Benchmark شروع‌نشده به‌علت آماده‌نشدن Observability» است.

لاگ هر دو Replica خطاهای تکراری NoResourceFoundException با پاسخ 500 را در فواصل تقریباً پنج‌ثانیه‌ای نشان می‌دهد. پیکربندی ثبت‌شده در مخزن، Prometheus را روی app:9091 و app-2:9091 با مسیر /actuator/prometheus تنظیم کرده است؛ در application.properties نیز پورت مدیریتی 9091 و exposure مربوط به prometheus تنظیم شده و وابستگی‌های Actuator و Micrometer Prometheus در pom.xml وجود دارند. بنابراین اختلاف میان پیکربندی موجود در مخزن و وضعیت runtime باید با بررسی Target details و پاسخ مستقیم endpoint در کانتینرها تعیین شود. احتمال قدیمی‌بودن پیکربندی بارگذاری‌شده در کانتینر Prometheus که از قبل reuse شده بود مطرح است، اما با شواهد فعلی قطعی نیست.

## ۲. گلوگاه، فرضیه و بهبود

### شواهد Baseline

در JFR دو Replica، CPU میانگین حدود ۵٫۳۴٪ و ۵٫۳۹٪ از سقف ۲ vCPU بوده و مکث p95 مربوط به GC کمتر از ۳٫۲ ms ثبت شده است؛ بنابراین CPU saturation و GC عامل غالب در بار Baseline نبوده‌اند. در سه پنجرهٔ اندازه‌گیری، رخدادهای SocketRead به مقصد neighbours:9000 روی Thread با نام scheduling-1، در App 1 برابر ۵٬۳۹۴ رخداد با مجموع ۲۷۲٫۹۹۲ ثانیه انتظار و در App 2 برابر ۵٬۴۰۴ رخداد با مجموع ۲۷۳٫۴۷۱ ثانیه انتظار بوده‌اند. میانگین هر انتظار حدود ۵۰٫۶ ms است.

در بار ۸۰ RPS قبل از اصلاح، در پایان مهلت Drain تعداد ۶٬۳۹۰ پیام Outbox باقی مانده بود: ۶٬۳۷۶ پیام PENDING و ۱۴ پیام PROCESSING. نرخ مشاهده‌شدهٔ پردازش حدود ۲۸٫۶ پیام بر ثانیه بود. Dispatcher قبلی در هر Replica حداکثر ۲۵ پیام S4 را به‌صورت ترتیبی پردازش می‌کرد؛ با latency حدود ۵۰ ms و فاصلهٔ ۵۰۰ ms پس از هر Batch، ظرفیت نظری دو Replica تقریباً ۲۸٫۵۷ پیام در ثانیه می‌شد که با مقدار مشاهده‌شده تطبیق دارد.

### فرضیه و تغییر

فرضیهٔ فنی این بود که انتظار I/O همگام S4 روی Thread زمان‌بندی و پردازش ترتیبی Batchها، ظرفیت تخلیهٔ Outbox را محدود کرده است؛ در نتیجه حتی وقتی Endpoint پذیرش HTTP زیر آستانهٔ p95 قرار دارد، کارهای ناهمگام انباشته می‌شوند.

[PR #123 - Parallel S4 risk assessment dispatch](https://github.com/itz-ha3san/starter-java/pull/123) برای این مسیر Poller مستقل و Worker Pool محدود ایجاد کرد. مقدار پیش‌فرض Worker برابر ۸ برای هر Replica و Poll interval برابر ۵۰ ms است؛ Permit پیش از Claim رزرو می‌شود تا پیام‌های Leaseشده در صف محلی نامحدود جمع نشوند. مسیر Kafka ترتیبی باقی مانده و semantics مربوط به SKIP LOCKED، Lease، Retry/Backoff و Idempotency حفظ شده‌اند. پس از این اصلاح، Outbox در تست‌های محلی ۲۰، ۴۰ و ۸۰ RPS تخلیه شد.

**محدودیت فرایندی:** فرضیهٔ اولیهٔ Thread churn مسیر S1 پیش از تغییر مطرح شده بود؛ اما فرضیهٔ مشخص S4 پیش از اولین Commit کد به‌صورت Commit مستقل ثبت نشده است. این شرط ترتیب سخت‌گیرانهٔ تمرین به‌طور کامل رعایت نشده و در این گزارش پنهان نشده است.

### شواهد PostgreSQL

سه اجرای EXPLAIN برای Lookup ناموجود Idempotency از Index موجود استفاده کرده‌اند و زمان اجرا بین ۰٫۰۶۶ تا ۰٫۰۸۷ ms بوده است. این Plan فقط Lookup ناموجود را پوشش می‌دهد و اثبات عملکرد تمام Queryهای Endpoint نیست. Query واقعی lockTimedOutRiskChecks در docs/performance.md درج شده است، اما EXPLAIN (ANALYZE, BUFFERS) آن روی دیتاست نماینده هنوز به‌عنوان Artifact ثبت نشده است؛ بنابراین افزودن Index جدید بدون Plan واقعی توجیه نمی‌شود.

## ۳. داشبورد Grafana و شواهد تصویری

داشبورد RED برای مشاهدهٔ نرخ درخواست، نرخ خطا و latency بر اساس مسیرهای Endpoint طراحی شده است. Histogramهای Prometheus برای نمایش روند و برآورد percentile به‌کار می‌روند؛ برای پذیرش PAY-NFR-01، percentile خام k6 ملاک اصلی گزارش است.

**Baseline - 20 RPS**

![Grafana Baseline](../perf/dashboard-baseline2.png)

**After - 80 RPS**

![Grafana After 80 RPS](../perf/dashboard-capacity-80-after.png)

فایل داشبورد در monitoring/grafana/dashboards/red-dashboard.json و تصاویر در docs/perf نگهداری می‌شوند. مقدار لحظه‌ای Req/s پس از پایان بار می‌تواند صفر باشد؛ برای ارزیابی، بازهٔ زمانی اجرای تست و پنل Peak/History باید انتخاب شود، نه فقط مقدار لحظه‌ای پس از تست.

## ۴. CI Performance Smoke و انتشار

[آخرین CI اصلی - Run #51094970579](https://github.com/itz-ha3san/starter-java/actions/runs/51094970579) روی Commit مبنای فوق با موفقیت کامل پایان یافته است. هر پنج Job موفق‌اند: Backend، Frontend، API Contracts، Docker Build Check و Performance Smoke. Job مربوط به Smoke، Seed کامل ۵۰۰٬۰۰۰ Transfer و ۱٬۰۰۰ حساب را اعتبارسنجی کرده، سپس Seed کوچک ۱۰٬۰۰۰ رکوردی را برای تست اجرا کرده، بار ۵ RPS به مدت ۳۰ ثانیه اعمال کرده و Drain شدن Outbox و صحت مسیرهای Stub را کنترل کرده است. این CI یک Regression sentinel است و جایگزین Benchmark پذیرش محلی ۲۰ RPS با دیتاست کامل نیست.

[PR #133](https://github.com/itz-ha3san/starter-java/pull/133) برای قطعی‌کردن آماده‌سازی Kafka در محیط Performance و بررسی وجود ۱۱ Topic با سه Partition ادغام شده است. Commit ادغام‌شده همان 68e0a76e305fd30a93468143dd55baed19a7e8fb است.

[Release workflow - Run #51094970553](https://github.com/itz-ha3san/starter-java/actions/runs/51094970553) با موفقیت Image ساخته و منتشر کرده است:
- Image: ghcr.io/itz-ha3san/labbank-payment:sha-68e0a76
- Digest: sha256:69c193250cb3ab321747a1a728534431a9e46d2c52aecce87c3b50792c3f2934

**محدودیت نسخه‌بندی و Platform:** Tagهای موجود s11 و v0.11.0 هنوز به Commit قدیمی e4ff69bbcb89074caa50bb94f962f02709d7476e اشاره می‌کنند و به Commit فعلی منتقل نشده‌اند. Tag موجود نباید بدون تصمیم نسخه‌بندی Force جابه‌جا شود. PR #20 مخزن labbank-platform همچنان خارج از این تغییرات است؛ بنا بر محدودهٔ کاری تعیین‌شده، در این مرحله هیچ تغییری در مخزن Platform انجام نشده است. بنابراین الزام Release با Tag معنایی جدید و Verify/merge سمت Platform را نباید تکمیل‌شده تلقی کرد.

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

امتیاز SEO برابر ۶۳ به‌علت Disallow: / در robots.txt محیط CI است و به‌عنوان امتیاز SEO محیط Production تفسیر نمی‌شود. Capture موجود پنج درخواست اولیه دارد و در آن XHR/Fetch زنجیره‌ای ثبت نشده است؛ Capture هم‌شرایط Before برای مقایسهٔ عددی در دسترس نیست.

صفحهٔ تاریخچه در frontend/src/pages/HistoryPage.tsx از limit=20، cursor و next_cursor به‌همراه دکمهٔ «نمایش موارد بیشتر» استفاده می‌کند و OFFSET ندارد. دو Health probe صفحهٔ اصلی در frontend/src/lib/health.ts با Promise.all هم‌زمان اجرا می‌شوند، نه به‌صورت زنجیره‌ای.

## جمع‌بندی وضعیت تحویل

| بخش | وضعیت |
|---|---|
| Baseline و After محلی ۲۰ RPS | شواهد سه‌اجرایی موجود؛ PAY-NFR-01 پاس |
| ظرفیت ۴۰ و ۸۰ RPS | شواهد موجود؛ ۸۰ RPS سه بار تأیید شده |
| پروفایلینگ Baseline و تحلیل Outbox | موجود |
| بهبود S4 Outbox و PR #123 | ادغام‌شده؛ Outbox در ۸۰ RPS تخلیه شده |
| داشبورد RED و تصاویر Grafana | موجود در مخزن |
| CI Smoke و اعتبارسنجی Seed کامل | سبز در Run #51094970579 |
| Frontend bundle، Lighthouse و Cursor | موجود با محدودیت نبودن Before waterfall |
| Benchmark کامل روی Commit فعلی | اجرا نشد؛ readiness مربوط به Prometheus مانع شروع K6 شد |
| JFR After و EXPLAIN واقعی Query زمان‌دار | کامل نشده |
| Tag معنایی s11/v0.11.0 روی Commit فعلی | کامل نشده |
| Verify/Merge در labbank-platform | در این تحویل انجام نشده است |

**نتیجهٔ نهایی:** شواهد ثبت‌شده نشان می‌دهند PAY-NFR-01 در اندازه‌گیری‌های محلی قبلی تا ۸۰ RPS پاس شده و بهبود Outbox گلوگاه پردازش S4 را برطرف کرده است. CI نهایی S3 سبز و Image با Tag مبتنی بر SHA منتشر شده است. بااین‌حال، به‌علت اجرا نشدن Benchmark کامل روی Commit فعلی و باقی‌ماندن موارد نسخه‌بندی، JFR After و EXPLAIN نهایی، این گزارش وضعیت واقعی شواهد را نشان می‌دهد و ادعای تکمیل مواردی را که هنوز Artifact ندارند مطرح نمی‌کند.

## پیوندهای شواهد

- [مخزن S3](https://github.com/itz-ha3san/starter-java)
- [PR #123 - بهبود Outbox](https://github.com/itz-ha3san/starter-java/pull/123)
- [PR #133 - قطعی‌سازی Kafka در تست Performance](https://github.com/itz-ha3san/starter-java/pull/133)
- [CI Run #51094970579](https://github.com/itz-ha3san/starter-java/actions/runs/51094970579)
- [Release Run #51094970553](https://github.com/itz-ha3san/starter-java/actions/runs/51094970553)
- [مستند فنی کامل کارایی](../performance.md)
- [Baseline Grafana](../perf/dashboard-baseline2.png)
- [After 80 RPS Grafana](../perf/dashboard-capacity-80-after.png)
