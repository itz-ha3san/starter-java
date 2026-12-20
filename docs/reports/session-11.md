# گزارش جلسه ۱۱ — S3-PAY

## ۱. نتیجهٔ اندازه‌گیری Baseline

| الزام | نرخ و داده | p95 | p99 | Throughput | خطا / Dropped | وضعیت |
|---|---|---:|---:|---:|---:|---|
| `PAY-NFR-01`: `POST /api/v1/transfers`، p95 کمتر از ۸۰۰ms | ۲۰ RPS؛ ۵۰۰٬۰۰۰ انتقال / ۱٬۰۰۰ حساب؛ ۳ اجرا | **۵۹ms** (میانه) | **۶۵٫۵ms** | ۲۰ req/s | ۰٪ / ۰ | **MET در Baseline** |

نتایج هر سه اجرای مستقل:

| اجرا | p50 | p95 | p99 | Max | Throughput | Error | Checks | Dropped |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| ۱ | 50.2ms | 60.4ms | 67.5ms | 113.2ms | 20 RPS | 0% | 100% | 0 |
| ۲ | 50.9ms | 59.0ms | 65.5ms | 116.7ms | 20 RPS | 0% | 100% | 0 |
| ۳ | 49.5ms | 56.0ms | 60.4ms | 70.7ms | 20 RPS | 0% | 100% | 0 |
| **میانه** | **50.2ms** | **59.0ms** | **65.5ms** | — | **20 RPS** | **0%** | **100%** | **0** |

سه فایل خام k6 و جزئیات پارامترها در [baseline-k6.json](../perf/baseline-k6.json) نگهداری می‌شوند. Seed هر سه اجرا با موفقیت اعتبارسنجی شد: ۵۰۰٬۰۰۰ انتقال، ۱٬۰۰۰ حساب متمایز و صفر Self-transfer. Outbox بعد از هر اجرا drain شد.

**تفسیر:** PAY-NFR-01 در Baseline محلی، با Stubهای S1/S4، برای ۲۰ RPS محقق شده است. p95 میانه ۵۹ms حدود ۱۳٫۶ برابر زیر سقف ۸۰۰ms است. این عدد زمان پاسخ `201 Created` برای پذیرش Transfer است، نه زمان تکمیل Saga تا `SETTLED`.

## ۲. Profile و گلوگاه

هر دو Replica ضبط JFR پانزده‌دقیقه‌ای دارند. زمان JSON k6، timestamp پایان اجراست؛ سه پنجرهٔ ۱۸۰ثانیه‌ای Load با کم‌کردن `duration_s` از زمان ثبت‌شده به‌دست آمدند و هر سه داخل ضبط JFR هستند.

| شاخص حین پنجره‌های Load | App 1 | App 2 |
|---|---:|---:|
| CPU میانگین / سهم ۲ vCPU | 5.34% | 5.39% |
| Peak CPU نمونه‌های ۳۰ثانیه‌ای | 7.56% | 8.49% |
| Peak live Java threads | 47 | 46 |
| Thread-start events | 16,151 | 16,259 |
| مجموع GC pause | 229.2ms | 221.8ms |
| p95 مکث GC | 3.19ms | 3.03ms |
| Max مکث GC | 4.55ms | 3.30ms |
| Peak memory usage | 362.6 MiB | 365.4 MiB |

Thread churn بالاست: بخش عمدهٔ ThreadStart stackها به JDK `CompletableFuture$ThreadPerTaskExecutor` و Spring `SimpleAsyncTaskExecutor` در `OutputStreamPublisher` مربوط است. `S1AccountClient` از `JdkClientHttpRequestFactory` و JDK `HttpClient` استفاده می‌کند و Executor سفارشی صریحی ندارد؛ stackها با این مسیر سازگارند. این یک فرضیهٔ مقیاس‌پذیری برای نرخ بالاتر است، نه اثبات bottleneck در ۲۰ RPS یا memory leak. Peak تعداد Thread زنده در هر Replica زیر ۵۰ باقی مانده است.

CPU flame graphهای sampled برای هر دو Replica تولید شده‌اند؛ اینها `jdk.ExecutionSample` هستند و Wall-clock/Off-CPU را نشان نمی‌دهند. [خلاصهٔ JFR](../perf/jfr-summary-baseline.json) شامل جزئیات کامل‌تر است.

## ۳. PostgreSQL

چهار Query عملیاتی اصلی در snapshot آخرین اجرا میانگین execution بین ۰٫۱۱۴ و ۰٫۲۸۷ms داشتند. جست‌وجوی idempotency miss در سه EXPLAIN از Index `uq_transfers_idempotency_key` استفاده کرد و execution بین ۰٫۰۶۶ تا ۰٫۰۸۷ms بود.

یک Query با ۵۸۶ms در top-five، شمارش حساب‌های متمایز برای validation قبل از k6 بود؛ در Baseline آمار PostgreSQL قبل از seed validation reset شده بود و در نتیجه این عملیات preflight وارد آمار شد. PR جاری reset را به بعد از validation منتقل می‌کند. Snapshotهای `pg_stat_activity` بعد از Load گرفته شده‌اند و نبود contention در اوج بار را ثابت نمی‌کنند.

## ۴. Dashboard و درخواست‌های ۰ req/s

پنل قبلی نرخ یک دقیقهٔ آخر را نشان می‌داد؛ بعد از اتمام k6، صفر نمایش‌دادن آن طبیعی بود و با نمودار تاریخی ۲۰ req/s تناقضی نداشت. در به‌روزرسانی داشبورد، Routeهای `/actuator/**` از نرخ ترافیک برنامه حذف می‌شوند، عنوان Stat به `Current request rate (last 1m)` تغییر می‌کند و پنل `Peak request rate (selected range)` اضافه می‌شود. برای گزارش NFR، مقادیر خام k6 از p95 تخمینی Histogram معتبرترند.

## ۵. نگهبان CI و فرانت‌اند

[CI روی Commit ادغام‌شدهٔ Baseline — Run #491](https://github.com/itz-ha3san/starter-java/actions/runs/50673873813) همهٔ Jobها را با موفقیت گذرانده است؛ از جمله Backend، API Contracts، Frontend، Docker Build و Performance Smoke.

Performance Smoke در CI عمداً یک Regression Guard سبک با ۵ RPS، ۳۰ ثانیه و دیتاست ۱۰٬۰۰۰ رکوردی است؛ این تست جایگزین Benchmark محلی ۲۰ RPS/۵۰۰k نیست.

Artifactهای Lighthouse Mobile و Network Waterfall در [CI Run #491](https://github.com/itz-ha3san/starter-java/actions/runs/50673873813) ذخیره شده‌اند. اعداد Lighthouse/Frontend مستقل از NFR زمان پاسخ S3 هستند و نباید با آنها ترکیب شوند.

## ۶. پیش از تغییر / پس از تغییر

| متریک | Baseline | After |
|---|---:|---:|
| p50 | 50.2ms | در انتظار اجرا |
| p95 | 59.0ms | در انتظار اجرا |
| p99 | 65.5ms | در انتظار اجرا |
| Throughput | 20 RPS | در انتظار اجرا |
| Error rate | 0% | در انتظار اجرا |
| Dropped iterations | 0 | در انتظار اجرا |
| JFR / SQL | موجود | در انتظار اجرا |

تا این مرحله هیچ تغییر performance در Runtime انجام نشده است. ابتدا باید Capacity sweep انجام شود (۴۰، ۸۰ و بالاتر تا اولین شکست)، سپس تنها یک بهینه‌سازی مبتنی بر شاهد انتخاب و در PR جداگانه تست شود. After باید با همان محیط، seed، نرخ ۲۰ RPS، warm-up سی‌ثانیه‌ای، Load سه‌دقیقه‌ای و سه تکرار اجرا شود.

## ۷. وضعیت نهایی فعلی

- **Baseline در ۲۰ RPS:** موفق؛ PAY-NFR-01 محقق شده است.
- **بیشترین نرخ موفق / اولین نرخ شکست:** هنوز اندازه‌گیری نشده است.
- **بهینه‌سازی Runtime و After:** هنوز انجام نشده است.
- **مقایسهٔ قبل/بعد و گزارش نهایی:** پس از capacity sweep و After تکمیل خواهد شد.

نتیجهٔ فعلی فقط ادعای پشتیبانی از ۲۰ RPS با شرایط آزمایش ثبت‌شده را مجاز می‌کند؛ برای Production readiness یا ظرفیت بالاتر هنوز شواهد کافی نداریم.
