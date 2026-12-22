# گزارش فنی کارایی — S3-PAY (Session 11)

**نسخهٔ شواهد:** ۲۱ دسامبر ۲۰۲۶ · **معیار اصلی:** `PAY-NFR-01` · **محیط:** Docker Compose محلی، دو Replica از S3 و Stubهای همسایه

## ۱. معیار، محیط و روش سنجش

`PAY-NFR-01` زمان پاسخ `POST /api/v1/transfers` با پاسخ مورد انتظار `201 Created` را اندازه می‌گیرد و شرط پذیرش آن `p95 < 800 ms` است. این معیار، زمان ثبت و پذیرش HTTP را می‌سنجد؛ زمان تکمیل انتهابه‌انتهای Saga تا `SETTLED` نیست. ارسال S4 از طریق Transactional Outbox و پس از پاسخ HTTP انجام می‌شود.

| پارامتر | مقدار |
|---|---|
| داده | ۵۰۰٬۰۰۰ ردیف Transfer و ۱٬۰۰۰ حساب متمایز؛ بدون Self-transfer |
| Warm-up | ۳۰ ثانیه؛ خارج از اندازه‌گیری |
| مدت هر اجرا | ۱۸۰ ثانیه |
| تکرار Baseline و After در ۲۰ RPS | هرکدام ۳ اجرای مستقل |
| ظرفیت‌سنجی After | یک اجرا در ۴۰ RPS و سه اجرای تأییدی در ۸۰ RPS |
| منابع Container | هر Replica برنامه: ۲ vCPU و ۱ GiB؛ PostgreSQL: ۲ vCPU و ۱ GiB |
| Runtime / ابزار | Java 17.0.21.1، k6 0.54.0، Docker Compose محلی |
| وابستگی‌ها | S1 و S4 با Stub محلی؛ Kafka برای مسیر رویداد S2 |

Seed پیش از اجرا اعتبارسنجی شده است. دیتاست قبل از هر اجرا بازنشانی شده و پس از اجرای بار، تخلیهٔ Outbox به‌صورت جداگانه بررسی شده است. به‌دلیل استفاده از Stub، نتایج تضمین latency یا ظرفیت Production با سرویس‌ها و شبکهٔ واقعی نیستند.

## ۲. Baseline — سه اجرای ۲۰ RPS

| شاخص | اجرا ۱ | اجرا ۲ | اجرا ۳ | میانه |
|---|---:|---:|---:|---:|
| p50 | 50.2 ms | 50.9 ms | 49.5 ms | **50.2 ms** |
| p95 | 60.4 ms | 59.0 ms | 56.0 ms | **59.0 ms** |
| p99 | 67.5 ms | 65.5 ms | 60.4 ms | **65.5 ms** |
| Throughput | 20 RPS | 20 RPS | 20 RPS | **20 RPS** |
| Error rate | 0% | 0% | 0% | **0%** |
| Dropped iterations | 0 | 0 | 0 | **0** |

هر سه اجرا در PAY-NFR-01 قبول شدند. دادهٔ کامل در `docs/perf/baseline-k6.json` و نتیجه‌های خام در `perf/results/` نگهداری شده‌اند.

## ۳. تحلیل گلوگاه و شواهد JFR

### ۳.۱ CPU، حافظه و GC

دو ضبط JFR پانزده‌دقیقه‌ای برای Replicaها موجود است و هر سه پنجرهٔ اندازه‌گیری k6 در هر دو ضبط قرار دارند. در آن پنجره‌ها CPU میانگین App 1 برابر ۵٫۳۴٪ و App 2 برابر ۵٫۳۹٪ از سقف ۲ vCPU بود؛ بیشینهٔ CPU نمونه‌برداری‌شده به‌ترتیب ۷٫۵۶٪ و ۸٫۴۹٪ ثبت شد. بیشینهٔ Thread زنده ۴۷ و ۴۶ و بیشترین حافظهٔ ثبت‌شده ۳۶۲٫۶ و ۳۶۵٫۴ MiB بود. مکث p95 مربوط به GC کمتر از ۳٫۲ ms بود. بنابراین CPU saturation یا مکث GC عامل غالب در این بار نبوده است.

### ۳.۲ پروفایل Wall-clock و انتظار شبکه

از آنجا که فرضیهٔ اصلی به انتظار I/O مربوط بود، رخدادهای `jdk.SocketRead` در هر دو JFR استخراج و فقط به سه پنجرهٔ اندازه‌گیری ۱۸۰ثانیه‌ای محدود شدند؛ Warm-up حذف شد. رخدادهای `host=neighbours` و `port=9000` روی Thread با نام `scheduling-1` چنین بودند:

| Replica | رخداد SocketRead | زمان تجمعی انتظار | میانگین هر رخداد | سهم از ۵۴۰ ثانیهٔ Load |
|---|---:|---:|---:|---:|
| App 1 | 5,394 | 272.992 s | 50.61 ms | 50.55% |
| App 2 | 5,404 | 273.471 s | 50.605 ms | 50.64% |

زمان تجمعی، زمان انتظار Thread است و نه CPU time؛ همچنین نباید زمان دو Replica را به‌عنوان latency یک درخواست واحد جمع کرد. Thread `scheduling-1`، مقصد `neighbours:9000` و میانگین حدود ۵۰ ms با فراخوانی همگام S4 از Dispatcher زمان‌بندی‌شده و تأخیر Stub هم‌خوان‌اند. تصویر در [flamegraph-baseline-wallclock.svg](perf/flamegraph-baseline-wallclock.svg) و دادهٔ قابل‌ماشین‌خوانی در [wall-clock-profile-baseline.json](perf/wall-clock-profile-baseline.json) قرار دارد.

### ۳.۳ تطبیق با ظرفیت Outbox پیش از اصلاح

در اجرای پیش از اصلاح با ۸۰ RPS، پاسخ HTTP به ۸۰ RPS رسید و p95 حدود ۶۱٫۲ ms بود؛ بااین‌حال در پایان مهلت ۱۸۰ثانیه‌ای تخلیه، ۶٬۳۷۶ پیام `PENDING` و ۱۴ پیام `PROCESSING` باقی مانده بود (مجموع ۶٬۳۹۰). نرخ تخلیهٔ مشاهده‌شده تقریباً `5,143 / 180 = 28.6` پیام در ثانیه بود.

Dispatcher قبلی در هر Replica حداکثر ۲۵ پیام S4 را Claim و سپس ترتیبی پردازش می‌کرد. با پاسخ ۵۰ ms برای هر فراخوانی S4 و ۵۰۰ ms فاصله پس از هر Batch، حد نظری هر Replica چنین بود:

```text
25 / (25 × 0.050 s + 0.500 s) = 14.29 messages/s
2 replicas × 14.29 = 28.57 messages/s
```

این مقدار با نرخ ۲۸٫۶ پیام بر ثانیهٔ اندازه‌گیری‌شده منطبق است. بنابراین گلوگاه اصلی در این آزمون، مسیر همگام پذیرش HTTP یا SQL نبود؛ پردازش ترتیبی پیام‌های S4 در Outbox بود.

### ۳.۴ PostgreSQL

EXPLAIN سه‌بارهٔ جست‌وجوی Idempotency با کلید آزمایشی ناموجود از Index موجود `uq_transfers_idempotency_key` استفاده کرد؛ Execution Time در Baseline بین ۰٫۰۶۶ و ۰٫۰۸۷ ms بود. این آزمایش فقط Lookup از نوع miss را پوشش می‌دهد و اثبات عملکرد همهٔ Queryهای Endpoint نیست.

در `pg_stat_statements` میانگین چهار Query عملیاتی اصلی در Snapshot Baseline بین ۰٫۱۱۴ و ۰٫۲۸۷ ms بود. یک Query با میانگین ۵۸۶٫۳۳۵ ms، شمارش حساب‌های متمایز برای اعتبارسنجی Seed بود که در آمار پیش‌بار باقی مانده بود؛ این Query جزو بار k6 نبود. Snapshotهای `pg_stat_activity` پس از آزمون گرفته شده‌اند و وضعیت انتظار در اوج بار را نشان نمی‌دهند. بر اساس این شواهد، تغییر Schema یا افزودن Index جدید توجیه نشده است.

## ۴. بهبود پیاده‌سازی‌شده — PR #123

[PR #123: parallelize S4 risk assessment dispatch](https://github.com/itz-ha3san/starter-java/pull/123) مسیر S4 را از Dispatcher ترتیبی Kafka جدا کرد و برای آن Poller و Worker Pool محدود و مستقل ایجاد کرد. هر Replica به‌صورت پیش‌فرض ۸ Worker دارد (قابل تنظیم در بازهٔ ۱ تا ۱۶)، Poll interval پیش‌فرض ۵۰ ms است و قبل از Claim هر ردیف، Permit رزرو می‌شود تا پیام‌های Leaseشده در صف محلی نامحدود جمع نشوند. Dispatcher Kafka همچنان ترتیبی باقی مانده و semantics مربوط به `SKIP LOCKED`، Lease، Retry/Backoff و Idempotency حفظ شده‌اند.

این تغییر با هدف ظرفیت Outbox انجام شد، نه کاهش latency پاسخ HTTP. تحلیل علت ریشه‌ای در [یادداشت Outbox](perf/outbox-s4-dispatcher.md) ثبت شده است. **نکتهٔ فرایندی:** در تاریخچهٔ Git، فرضیهٔ اولیهٔ Thread churn مسیر S1 پیش از تغییر وجود داشت؛ فرضیهٔ مشخص S4 پس از اندازه‌گیری ظرفیت اولیه و در جریان PR #123 مستند شد و Commit مستقل آن پیش از اولین Commit کد ثبت نشده است. بنابراین شرط ترتیب سخت‌گیرانهٔ «Commit فرضیهٔ S4 پیش از Commit کد» به‌طور کامل رعایت نشده است.

## ۵. نتایج After

### ۵.۱ سه اجرای ۲۰ RPS

| شاخص | اجرا ۱ | اجرا ۲ | اجرا ۳ | میانه |
|---|---:|---:|---:|---:|
| p50 | 50.8 ms | 48.8 ms | 50.4 ms | **50.4 ms** |
| p95 | 68.3 ms | 58.1 ms | 58.0 ms | **58.1 ms** |
| p99 | 984.7 ms | 62.7 ms | 63.1 ms | **63.1 ms** |
| Throughput | 20 RPS | 20 RPS | 20 RPS | **20 RPS** |
| Error rate | 0.11% | 0% | 0% | **0% (میانه)** |
| Dropped iterations | 4 | 0 | 0 | **0 (میانه)** |

در اجرای اول After یک outlier وجود دارد: `p99=984.7 ms`، `max=2,744.4 ms`، Error rate برابر ۰٫۱۱٪ و چهار Dropped iteration. این اجرا از گزارش حذف نشده است. هر سه اجرا شرط p95 را پاس کردند. در مقایسهٔ میانهٔ ۲۰ RPS، p95 از ۵۹٫۰ به ۵۸٫۱ ms رسیده است؛ این تغییر کوچک است و ادعای بهبود معنادار latency نمی‌کنیم.

### ۵.۲ ظرفیت ۴۰ و ۸۰ RPS

| بار | تکرار | p50 میانه | p95 میانه | p99 میانه | Throughput | Error rate | Dropped |
|---|---:|---:|---:|---:|---:|---:|---:|
| ۴۰ RPS | ۱ | 48.9 ms | 58.3 ms | 64.6 ms | 40 RPS | 0% | 0 |
| ۸۰ RPS، اجرای اکتشافی | ۱ | 53.0 ms | 66.9 ms | 79.8 ms | 80 RPS | 0% | 0 |
| ۸۰ RPS، سه اجرای تأییدی | ۳ | **50.4 ms** | **61.2 ms** | **67.4 ms** | **80 RPS** | **میانه ۰٪** | **۰** |

سه اجرای تأییدی ۸۰ RPS هرکدام ۱۸۰ ثانیه بودند (مجموع ۵۴۰ ثانیه و حدود ۴۳٬۲۰۰ درخواست پیشنهادی). p95 اجراها به‌ترتیب ۶۷٫۸، ۶۱٫۲ و ۵۸٫۷ ms بود. در یکی از سه اجرا Error rate برابر ۰٫۰۱٪ ثبت شد؛ دو اجرای دیگر صفر بودند. هیچ‌یک Dropped iteration نداشتند. تمام اجراها `nfr_met=true` گزارش شده‌اند.

**Outbox:** مطابق مشاهدهٔ جداگانهٔ پس از هر تست محلی ۲۰، ۴۰ و ۸۰ RPS، Outbox پس از بار به صفر رسید. این وضعیت فیلد JSON مربوط به k6 نیست و به‌عنوان مشاهدهٔ عملیاتی مستقل گزارش می‌شود. در نقطهٔ ۸۰ RPS، در مقایسه با قبل از اصلاح که ۶٬۳۹۰ ردیف باقی می‌ماند، پس از اصلاح صف به‌طور کامل تخلیه شد.

نتیجه: `PAY-NFR-01` در همهٔ اجراهای ثبت‌شده پاس شده و ۸۰ RPS در سه اجرای محلی تأییدی با تخلیهٔ Outbox مشاهده شده است. ۸۰ RPS آخرین نرخ موفق اندازه‌گیری‌شده است، نه حداکثر ظرفیت؛ نرخ‌های بالاتر و نقطهٔ اولین شکست هنوز آزمایش نشده‌اند.

## ۶. فرانت‌اند و CI

### ۶.۱ Bundle و Lighthouse Mobile

خروجی Production Build فرانت‌اند با Vite 6.4.5:

| Asset | اندازهٔ خام | اندازهٔ gzip |
|---|---:|---:|
| JavaScript اصلی | 248.54 kB | **77.02 kB** |
| CSS | 7.05 kB | 2.10 kB |
| HTML | 0.69 kB | 0.43 kB |

Artifact مربوط به Lighthouse Mobile در [CI Run #491](https://github.com/itz-ha3san/starter-java/actions/runs/50673873813) این نتایج را دارد: Performance=100، Accessibility=100، Best Practices=100، SEO=63، `LCP=750.9 ms`، `TBT=0 ms` و `CLS=0`. امتیاز SEO=63 به‌دلیل `Disallow: /` در `robots.txt` محیط محلی CI است و نباید به‌عنوان امتیاز SEO Production تفسیر شود. خلاصهٔ قابل‌ماشین‌خوانی و Waterfall به‌ترتیب در `docs/perf/frontend-lighthouse-mobile-summary.json` و `docs/perf/frontend-network-waterfall.json` هستند.

Waterfall Artifact شامل ۵ درخواست (Document، JS، CSS، SVG درون‌خطی و favicon) است؛ در این Capture درخواست XHR/Fetch زنجیره‌ای ثبت نشده است. Capture قبلیِ Lighthouse/Waterfall برای مقایسهٔ قبل/بعد در Artifactهای موجود پیدا نشد؛ بنابراین ادعای حذف تعداد معینی درخواست یا بهبود عددی Lighthouse نسبت به Before قابل ارائه نیست.

### ۶.۲ GEN-09 و درخواست‌های صفحهٔ اصلی

`frontend/src/pages/HistoryPage.tsx` تاریخچه را با `limit=20` و `cursor` دریافت می‌کند، مقدار `next_cursor` را ذخیره می‌کند و دکمهٔ «نمایش موارد بیشتر» صفحهٔ بعد را اضافه می‌کند؛ از `OFFSET` یا شمارهٔ صفحه استفاده نمی‌شود. در صفحهٔ اصلی، دو Health probe مستقل `/health` و `/ready` در `frontend/src/lib/health.ts` با `Promise.all` هم‌زمان اجرا می‌شوند، نه به‌صورت زنجیره‌ای. در این کد مسیر زنجیره‌ای غیرضروری مشاهده نشد؛ اما مقایسهٔ Waterfall پیش و پس از تغییر موجود نیست و این بخش فقط بر بازبینی کد و Capture فعلی متکی است.

### ۶.۳ CI

[CI Run #491](https://github.com/itz-ha3san/starter-java/actions/runs/50673873813) شامل Backend، Frontend، API Contracts، Docker Build و Performance Smoke بوده و همهٔ Jobها را با موفقیت گذرانده است. Performance Smoke نگهبان Regression سبک ۵ RPS، ۳۰ ثانیه و Seed کوچک ۱۰٬۰۰۰ رکوردی است؛ جایگزین Benchmark محلی ۲۰ RPS/۵۰۰k نیست.

## ۷. جمع‌بندی وضعیت تحویل

| مورد تمرین | وضعیت شواهد |
|---|---|
| Endpoint Histogram و داشبورد Grafana | موجود؛ تصاویر Baseline و After در `docs/perf/` |
| Seed و k6 و سه نتیجهٔ Baseline و After | موجود |
| Hypothesis / Profile / EXPLAIN / pg_stat_statements | شواهد موجود؛ ترتیب Commit فرضیهٔ S4 نسبت به کد، انحراف فرایندی دارد |
| بهبود Runtime و PR و تست‌ها | PR #123 ادغام‌شده |
| CI Performance Smoke | سبز در Run #491 |
| Frontend Bundle / Lighthouse / Cursor | اندازه‌ها و پیاده‌سازی Cursor موجود؛ Waterfall قبل/بعد کامل نیست |
| Capacity beyond 80 RPS | اندازه‌گیری نشده؛ ظرفیت نهایی نامشخص است |
| Release `v0.11.0` و PR به `labbank-platform` و verify | انجام نشده؛ مخزن مقصد در اتصال فعلی قابل دسترسی/تأیید نیست |
| Tag `s11` روی `main` | تا پیش از Release نهایی ایجاد نشده |

**نتیجهٔ فنی:** معیار latency در بارهای اندازه‌گیری‌شده پاس شده است و اصلاح S4 Outbox مسئلهٔ تخلیهٔ صف در ۸۰ RPS را برطرف کرده است. این نتیجه ظرفیت نهایی Production را اثبات نمی‌کند. برای بستن کامل تحویل رسمی، باید Capacity sweep بالاتر از ۸۰ RPS انجام شود و سپس Release/نسخه‌بندی cross-repository، verify و Tag `s11` تکمیل شوند.


---

## الحاقیهٔ وضعیت نهایی — ۲۲ دسامبر ۲۰۲۶

این بخش بر اطلاعات قدیمی‌تر انتشار و CI در متن بالا مقدم است.

### کد نهایی و CI
- PR #129 ادغام شده است؛ Commit فعلی `main`: `150c3819353556b91d0e8808061084e15fe94876`.
- [CI Run #522](https://github.com/itz-ha3san/starter-java/actions/runs/51001486529) روی این Commit با موفقیت کامل پایان یافته است؛ هر پنج Job شامل Backend، API Contracts، Frontend، Docker Build Check و Performance Smoke موفق‌اند.
- Performance Smoke نگهبان Regression کوتاه ۵ RPS / ۳۰ ثانیه با Seed کوچک است؛ جایگزین Benchmark محلی ۲۰ RPS / ۵۰۰k نیست.

### Release و Platform
- [Release Run #90](https://github.com/itz-ha3san/starter-java/actions/runs/51001486520) موفق است.
- Image: `ghcr.io/itz-ha3san/labbank-payment:sha-150c381`
- Digest: `sha256:48910bc40432e186cae4050501922453b5906c7b22ae7fce8da80570024e8412`
- Source commit: `150c3819353556b91d0e8808061084e15fe94876`
- [Platform PR #20](https://github.com/AUT-SE1/labbank-platform/pull/20) فقط `PAYMENT_IMAGE` را به این Image pin کرده است. [Verify #59](https://github.com/AUT-SE1/labbank-platform/actions/runs/51003519326) روی Head فعلی `d9aa6032819dca815a45740f6fc6a39d6488366a` موفق است. PR هنوز Open و Unmerged است و Review تیم `tas` در انتظار است. توضیحات PR هنوز Source commit قدیمی `e4ff69b` را ذکر می‌کند و باید پیش از Merge اصلاح شود.

### Tagها
Tagهای `s11` و `v0.11.0` هر دو به Commit قدیمی `e4ff69bbcb89074caa50bb94f962f02709d7476e` اشاره دارند؛ Tag `v0.11.1` به `913f0bb` اشاره دارد. هیچ‌یک به Commit فعلی `150c381` اشاره نمی‌کند. Tagهای موجود نباید بدون تصمیم نسخه‌بندی و ثبت صریح تغییر، Force جابه‌جا شوند.

### اعتبار نتایج Performance
نتایج Baseline، After و Capacity در متن بالا اندازه‌گیری‌های محلی ۲۱ دسامبر و متعلق به نسخهٔ کد همان زمان‌اند. پس از ادغام PR #129، CI کوتاه Performance Smoke سبز شده، اما Benchmark کامل ۵۰۰k/۲۰ RPS و Capacity روی Commit نهایی `150c381` دوباره اجرا نشده است. بنابراین نتایج تاریخی معتبرند، اما نباید به‌عنوان Benchmark تکرارشده روی Image نهایی معرفی شوند.

نتایج ظرفیت تاریخی: ۸۰ RPS بالاترین نرخ تکرارشده‌ای است که همهٔ معیارها را پاس کرده؛ ۱۰۰ RPS با Error=1.32% و Checks=98.68% و ۱۶۰ RPS با p95=881.7ms، Error=7.77% و Checks=92.23% معیار کلی را رد کرده‌اند. این نتایج ظرفیت نهایی Production را تعیین نمی‌کنند.

### موارد باز
1. اجرای مجدد Benchmark کامل و حداقل سه Run در ۲۰ RPS روی Commit نهایی `150c381`؛ سپس تکرار Capacity ۸۰ RPS در صورت ثبات محیط.
2. ضبط و تحلیل JFR After روی همان نسخه و شرایط قابل مقایسه با Baseline.
3. استخراج SQL واقعی `lockTimedOutRiskChecks` با `queryid=-8946250812235526964` و ثبت `EXPLAIN (ANALYZE, BUFFERS)` با پارامترهای نماینده؛ تا مشاهدهٔ Plan، Index جدید اضافه نشود.
4. ریشه‌یابی 504ها با correlation id و لاگ‌های هم‌زمان؛ علت ریشه‌ای فعلاً اثبات نشده است.
5. Waterfall قبل/بعد هم‌شرایط در صورت بازیابی Capture قدیمی؛ در غیر این صورت محدودیت مقایسه حفظ شود.
6. اصلاح توضیحات PR #20، دریافت Review تیم TAS و سپس Merge پس از تأیید نهایی.

**نتیجه:** CI اصلی S3 و Platform Verify هر دو موفق‌اند و Image جدید منتشر شده است. شواهد Performance قبلی هنوز به‌صورت صادقانه قابل گزارش‌اند، اما Benchmark کامل روی Artifact نهایی هنوز لازم است.


**وضعیت Artifactهای خام در شاخهٔ main:** بررسی درخت Git روی Commit `150c381` نشان می‌دهد فایل‌های JSON مربوط به سه اجرای After@20، اجرای 40 RPS و چهار اجرای ثبت‌شدهٔ 80 RPS در `perf/results/` موجودند؛ اما فایل خام `capacity-100` و `capacity-160` و Diagnostics متناظرشان در `docs/perf/` در درخت فعلی پیدا نشدند. بنابراین عددهای 100/160 در گزارش تاریخی آمده‌اند، ولی Artifact خام قابل بازبینی آن‌ها هنوز باید از محیط محلی بازیابی و به PR مستندات اضافه شود. `perf/data/ids.txt`، Tokenها و Secretها نباید Commit شوند.


### استخراج SQL واقعی برای مرحلهٔ EXPLAIN

در بازبینی کد Commit نهایی `150c381`، Query واقعی متد `TransferRepository.lockTimedOutRiskChecks` از فایل `src/main/java/edu/softwarelab/starter/domain/TransferRepository.java` استخراج شد. بنابراین متن Query دیگر ناشناخته نیست؛ مورد باز، اجرای آن روی دیتاست نماینده و ثبت Plan است.

```sql
BEGIN;

EXPLAIN (ANALYZE, BUFFERS, VERBOSE)
SELECT t.id, t.source_account_number, t.dest_account_number, t.dest_iban,
       t.source_account_id, t.dest_account_id, t.amount, t.currency, t.status,
       t.is_internal, t.description, t.idempotency_key, t.correlation_id,
       t.risk_decision, t.risk_score, t.external_reference,
       t.request_hash, t.created_at, t.updated_at, t.version,
       t.owner_id, t.risk_decision_id, t.review_reason, t.review_deadline_at, t.failure_reason
  FROM transfers t
 WHERE t.status = 'RISK_CHECKING'
   AND t.risk_decision_id IS NULL
   AND EXISTS (
       SELECT 1
         FROM outbox_messages o
        WHERE o.aggregate_id = t.id
          AND o.topic = 'http.s4.risk-assessments'
          AND o.first_attempted_at IS NOT NULL
          AND o.first_attempted_at <= now() - interval '10 seconds'
   )
   AND NOT EXISTS (
       SELECT 1
         FROM transfer_events e
        WHERE e.transfer_id = t.id
          AND e.event_type = 'RISK_ASSESSMENT_TIMEOUT'
   )
 ORDER BY t.created_at ASC, t.id ASC
 LIMIT 50
 FOR UPDATE OF t SKIP LOCKED;

ROLLBACK;
```

در اجرای واقعی، مقدار cutoff و batch size باید با مقادیر تنظیم‌شدهٔ همان محیط S3 یکسان باشد؛ `10 seconds` و `50` فقط defaultهای سازندهٔ Service هستند. اجرای `EXPLAIN ANALYZE` برای این Query قفل ردیف‌ها را تا پایان تراکنش نگه می‌دارد؛ به همین دلیل مثال در تراکنش جداگانه و با `ROLLBACK` پایان می‌یابد. اجرا فقط روی دیتابیس disposable و با رکوردهای نمایندهٔ واجد شرایط انجام شود. این فایل/متن، Plan اجراشده محسوب نمی‌شود و هیچ نتیجهٔ Performance یا توصیهٔ Index از آن استنتاج نشده است.


---

## الحاقیهٔ وضعیت نهایی — ۲۲ دسامبر ۲۰۲۶

این الحاقیه وضعیت فعلی را نسبت به یادداشت‌های قدیمی‌تر همین فایل به‌روزرسانی می‌کند:

- Commit فعلی main برابر 68e0a76e305fd30a93468143dd55baed19a7e8fb است و PR #133 برای آماده‌سازی قطعی Kafka در تست Performance ادغام شده است.
- CI Run #51094970579 روی این Commit با موفقیت کامل پایان یافته است؛ هر پنج Job موفق‌اند. Performance Smoke ابتدا Seed کامل ۵۰۰٬۰۰۰ Transfer / ۱٬۰۰۰ حساب را اعتبارسنجی می‌کند، سپس روی Seed کوچک ۱۰٬۰۰۰تایی ۵ RPS / ۳۰ ثانیه اجرا می‌شود و Outbox و مسیرهای Stub را کنترل می‌کند.
- Release Run #51094970553 موفق است. Image فعلی با Tag مبتنی بر SHA برابر ghcr.io/itz-ha3san/labbank-payment:sha-68e0a76 و Digest برابر sha256:69c193250cb3ab321747a1a728534431a9e46d2c52aecce87c3b50792c3f2934 منتشر شده است.
- اجرای محلی final-20 در ۲۲ دسامبر پیش از Seed و K6 در readiness متوقف شد؛ پس از ۳۰۰ ثانیه Prometheus صفر Target سالم گزارش کرد. هیچ عدد Performance تازه‌ای از این اجرا تولید نشده است.
- در لاگ هر دو Replica خطاهای تکراری NoResourceFoundException با پاسخ ۵۰۰ دیده می‌شود. فایل monitoring/prometheus.yml در مخزن مسیر /actuator/prometheus را روی پورت مدیریتی 9091 هدف می‌گیرد و application.properties نیز همین پورت و Exposure را تنظیم می‌کند. احتمال reuse شدن کانتینر قدیمی Prometheus و عدم بارگذاری مجدد config مطرح است، اما علت قطعی از خروجی فعلی قابل اثبات نیست.
- Tagهای s11 و v0.11.0 هنوز به Commit قدیمی e4ff69bbcb89074caa50bb94f962f02709d7476e اشاره می‌کنند. Platform PR #20 خارج از محدودهٔ این تغییر باقی مانده و هیچ تغییری در labbank-platform داده نشده است.

بنابراین نتایج محلی ۲۰/۴۰/۸۰ RPS در این سند نتایج تاریخی معتبرند؛ اما Benchmark کامل روی Commit فعلی هنوز انجام نشده است. برای اجرای مجدد فقط پس از رفع readiness، کانتینر Prometheus را بدون حذف Volumeها recreate کنید و API مربوط به /api/v1/targets و پاسخ مستقیم app:9091/actuator/prometheus را بررسی کنید. اجرای measurement helper دیتابیس را TRUNCATE می‌کند؛ فقط دیتابیس disposable مجاز است.
