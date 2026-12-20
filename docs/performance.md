# کارایی — S3-PAY

> این سند مطابق ساختار `performance-template.md` تمرین جلسه ۱۱ تنظیم شده است. نتایج عددی و شواهدی که نیازمند اجرای محلی هستند عمداً خالی مانده‌اند؛ مقدار ساختگی جایگزین اندازه‌گیری واقعی نشده است.

## ۱. الزام و شرایط آزمون

| مورد | مقدار |
|---|---|
| الزام | `PAY-NFR-01`: صدک ۹۵ زمان پاسخ انتقال داخلی کمتر از ۸۰۰ms |
| Endpoint | `POST /api/v1/transfers` |
| نرخ درخواست و مدت | ۲۰ درخواست/ثانیه؛ ۳ دقیقه اندازه‌گیری پس از ۳۰ ثانیه گرم‌کردن؛ سه اجرا |
| Threshold در k6 | `p(95)<800`، نرخ خطای HTTP کمتر از ۱٪، موفقیت Check پاسخ `201` بیش از ۹۹٪، حداقل ۹۹٪ نرخ بار پیشنهادی و dropped iterations حداکثر ۱٪ فقط در فاز load |
| حجم داده | ۵۰۰٬۰۰۰ ردیف تاریخی در `transfers` از ۱٬۰۰۰ شماره حساب؛ `perf/seed.sql` |
| منابع | هرکدام از `app`، `app-2` و `db`: دو CPU و ۱GiB RAM در Overlay محلی |
| ماشین | هنگام اجرا ثبت شود: مدل CPU، RAM، سیستم‌عامل، نسخه Docker/k6؛ لپ‌تاپ به برق متصل باشد |
| همسایه‌ها | S1: ۲۰ms؛ S4: ۵۰ms؛ S2 REST: ۳۰ms در مسیرهای مربوطه |
| دستور اجرا | `bash perf/run.sh k6/post.js 3 -e NAME=baseline -e BASE_URL=http://perf-proxy/api/v1 -e PATH_TEMPLATE=/transfers -e BODY=../data/body.json -e IDS=../data/ids.txt -e RATE=20 -e P95_MS=800 -e TOKEN=s11-local-customer-token -e WARMUP=30s -e DURATION=3m` |

### تفسیر دقیق مسیر سنجش در S3

این endpoint پاسخ `201 Created` می‌دهد. در مسیر همگام، S3 ابتدا `GET /api/v1/auth/me` و سپس `POST /api/v1/accounts/transfer-check` را از S1 فراخوانی می‌کند؛ هر دو Stub با تأخیر ۲۰ms پاسخ می‌دهند. درخواست ارزیابی S4 از طریق Transactional Outbox و پس از پاسخ HTTP ارسال می‌شود؛ پس ۵۰ms مربوط به S4 در p95 این POST نیست. مسیر پیش‌فرض S2 نیز Kafka است؛ Stub سی‌میلی‌ثانیه‌ای S2 REST برای تست Adapter در دسترس است ولی در مسیر همگام POST فعال نیست. بنابراین k6 اینجا زمان پاسخ ایجاد Transfer را می‌سنجد، نه زمان تکمیل Saga تا `SETTLED`؛ این دو معیار نباید یکی گزارش شوند.

Stub محلی S1/S4 از HTTP/1.1 با پشتیبانی صریح از `Content-Length` و `Transfer-Encoding: chunked` استفاده می‌کند و پاسخ‌ها را با `Connection: close` می‌بندد تا بدنهٔ درخواست قبلی روی اتصال پایدار باقی نماند. تست رگرسیون `stub/test_perf_stub.py` ارسال Chunked برای Risk endpoint را بررسی می‌کند. در CI، علاوه بر موفقیت POST، تخلیهٔ Outbox و نبود شمارنده‌های `UNMATCHED`، `INVALID_BODY` و `INVALID_JSON` نیز اجباری است.

Prometheus از `/actuator/prometheus`، Histogram از `http_server_requests_seconds` و برچسب‌های `method`، `uri` (Route template) و `status` استفاده می‌کند. Bucketها شامل ۰٫۰۵، ۰٫۱، ۰٫۲، ۰٫۴، **۰٫۸**، ۱، ۲ و ۵ ثانیه هستند. داشبورد در `monitoring/grafana/dashboards/red-dashboard.json` قرار دارد؛ Prometheus در `http://localhost:9090/targets` و Grafana در `http://localhost:3001` قابل مشاهده‌اند. هر دو Target مربوط به `app` و `app-2` باید UP باشند.

## ۲. خط مبنا (پیش از هر تغییر)

| متریک | اجرای ۱ | اجرای ۲ | اجرای ۳ | میانه |
|---|---:|---:|---:|---:|
| p50 (ms) | ثبت‌نشده | ثبت‌نشده | ثبت‌نشده | — |
| p95 (ms) | ثبت‌نشده | ثبت‌نشده | ثبت‌نشده | — |
| p99 (ms) | ثبت‌نشده | ثبت‌نشده | ثبت‌نشده | — |
| Throughput (req/s) | ثبت‌نشده | ثبت‌نشده | ثبت‌نشده | — |
| نرخ خطا | ثبت‌نشده | ثبت‌نشده | ثبت‌نشده | — |
| dropped_iterations | ثبت‌نشده | ثبت‌نشده | ثبت‌نشده | — |

بعد از Seed، شناسه‌ها را از جدول بیرون بکشید و سه اجرا را با تنظیمات و ماشین ثابت انجام دهید. فایل JSON هر اجرا در `perf/results/` ذخیره می‌شود. اگر p95 در ۲۰ RPS الزام را رعایت کرد، نرخ را به ۴۰، سپس ۸۰ و به همین ترتیب افزایش دهید تا اولین نرخ شکست؛ مقدار «بیشترین نرخ موفق» را ثبت کنید و سنجش بعدی را در همان نرخ مشترک انجام دهید. تصویر قبل: `docs/perf/dashboard-before.png`.

## ۳. فرضیه (پیش از تغییر عملکردی، در Commit جدا)

- **فکر می‌کنیم زمان کجا می‌رود:** هنوز از روی اجرا داده‌ای به‌دست نیامده است. نامزد بررسی، انتظار شبکه برای دو فراخوانی همگام S1 در مسیر درخواست است.
- **چرا (شاهد فعلی):** در کد، S1 Transfer-check از داخل متد `@Transactional` سرویس Transfer فراخوانی می‌شود؛ این مشاهده‌ی ایستا است و هنوز اثبات نمی‌کند که زمان انتظار شبکه یا نگه‌داشتن Connection گلوگاه اصلی است.
- **اگر درست باشد، Profile و EXPLAIN چه نشان خواهند داد:** انتظار Thread در I/O شبکه/گرفتن اتصال یا اشغال طولانی Connection در Wall-clock/JFR، و در SQL زمان/تعداد فراخوانی‌های پایین‌تر از زمان کل درخواست. اگر این شواهد دیده نشوند، این فرضیه رد می‌شود.

این فرضیه باید پس از baseline با اعداد و Profile واقعی بازنویسی و در Commit جداگانه ثبت شود؛ هیچ بهبود عملکردی پیش از آن اعمال نشده است.

## ۴. شواهد

- **Profile (Java):** از Runner محافظت‌شدهٔ `CONFIRM_DISPOSABLE_DB=YES bash perf/run-measurement.sh baseline` استفاده کنید. این Runner به‌طور پیش‌فرض JFR پانزده‌دقیقه‌ای را روی هر دو Replica فعال می‌کند تا تمام سه تکرار بارگیری و Warm-up پوشش داده شوند؛ فایل‌های خام در `docs/perf/profile-baseline-app-1.jfr` و `profile-baseline-app-2.jfr` ذخیره می‌شوند. آن‌ها را در JDK Mission Control بررسی کنید (Wall-clock، Threads و Socket I/O) و Flame Graph واقعی را در `docs/perf/profile-before.svg` ذخیره کنید. پس از یک تغییر عملکردی واحد، همین Runner را با آرگومان `after` اجرا و Profileها را به همان روش تحلیل کنید.
- **EXPLAIN:** پرس‌وجوی واقعی را از `pg_stat_statements` انتخاب کنید؛ سپس `EXPLAIN (ANALYZE, BUFFERS)` را سه بار اجرا و خروجی آخر را ضمیمه کنید. `perf/sql-cheatsheet.sql` پرس‌وجوهای واقعی Repository و فرمان‌های کمکی را دارد؛ انتخاب Query نهایی باید مطابق workload واقعی باشد.
- **پنج Query پرهزینه:** بعد از آزمون، پنج ردیف اول `pg_stat_statements` را در جدول زیر وارد کنید.

| calls | total_ms | mean_ms | Query |
|---:|---:|---:|---|
| پس از اجرای واقعی ثبت شود | | | |

فرضیه درست بود؟ پس از مشاهده‌ی Profile، EXPLAIN و `pg_stat_statements` پاسخ داده شود؛ پیش از آن نتیجه‌گیری نشود.

## ۵. بهبود (فقط یکی)

- **تغییر:** هنوز اعمال نشده است؛ باید با شواهد بخش ۴ انتخاب و فقط در یک PR پیاده‌سازی شود.
- **چرا این و نه گزینه‌های دیگر:** بدون Profile/SQL نمی‌توان بین Index، مرز تراکنش، Pool یا هزینه‌ی همسایه تصمیم گرفت.
- **هزینه و ریسک:** همراه تغییر واقعی ثبت شود؛ به‌خصوص هزینه‌ی Index روی INSERT/UPDATE یا اثر تغییر مرز تراکنش بر سازگاری و Idempotency.
- **Cache:** این تغییر Cache اضافه نمی‌کند. وضعیت انتقال، تصمیم ریسک S4، سقف روزانه و تصمیمات مالی Cache نمی‌شوند. وضعیت حساب S1 تنها مورد مجاز برای Cache کوتاه‌مدت است و نیازمند invalidation روی `AccountStatusChanged` معتبر است؛ قرارداد/شاهد لازم هنوز برای این تمرین آماده نشده است.

## ۶. پیش و پس (همان اسکریپت، همان داده، همان ماشین و منابع)

| متریک (میانه‌ی سه اجرا) | پیش | پس | تغییر |
|---|---:|---:|---:|
| p50 (ms) | ثبت‌نشده | ثبت‌نشده | — |
| p95 (ms) | ثبت‌نشده | ثبت‌نشده | — |
| p99 (ms) | ثبت‌نشده | ثبت‌نشده | — |
| Throughput (req/s) | ثبت‌نشده | ثبت‌نشده | — |
| نرخ خطا | ثبت‌نشده | ثبت‌نشده | — |
| dropped_iterations | ثبت‌نشده | ثبت‌نشده | — |

Profile/EXPLAIN پس از تغییر: `docs/perf/profile-after.svg` و خروجی SQL واقعی پس از انتخاب یک بهبود ثبت شوند. آزمون‌های هم‌زمانی جلسه ۱۰ باید روی همین PR اجرا و لینک اجرای سبز آن درج شود. تصویر پس از تغییر: `docs/perf/dashboard-after.png`.

## ۷. وضعیت الزام

**هنوز قابل تأیید نیست.** اجرای واقعی سه‌باره‌ی baseline و after، نرخ خطا، dropped iterations و میانه‌ی p95 در محیط کنترل‌شده ثبت نشده‌اند. تا زمانی که p95 کمتر از ۸۰۰ms در حداقل ۲۰ RPS و محدودیت‌های خطا/دراپ برقرار نشده و شواهد قبل/بعد در دسترس نباشند، `PAY-NFR-01` را برآورده‌شده اعلام نمی‌کنیم.

### راه‌اندازی محیط و Seed

```bash
docker compose -f docker-compose.yml -f docker-compose.perf.yml --profile perf up -d --build app app-2 db kafka kafka-init neighbours perf-proxy prometheus grafana
docker compose -f docker-compose.yml -f docker-compose.perf.yml exec -T db sh -lc 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" "$POSTGRES_DB"' < perf/seed.sql
mkdir -p perf/data perf/results
docker compose -f docker-compose.yml -f docker-compose.perf.yml exec -T db sh -lc 'psql -U "$POSTGRES_USER" "$POSTGRES_DB" -At -c "SELECT DISTINCT source_account_number FROM transfers ORDER BY 1"' > perf/data/ids.txt
```

قبل از k6 آمار را صفر کنید: `SELECT pg_stat_statements_reset();`. پس از اتمام، دستورات `perf/sql-cheatsheet.sql` را اجرا کنید. همه‌ی این دستورات فقط برای دیتابیس محلیِ قابل حذف هستند.
