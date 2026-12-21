# گزارش جلسهٔ ۱۱ — S3-PAY

**تحویل‌دهنده: تیم S3**  
**کارایی، پروفایلینگ و فرانت‌اند | ۲۱ دسامبر ۲۰۲۶**

## ۱. نتیجهٔ معیار عملکرد

`PAY-NFR-01`: شرط `p95 < 800 ms` برای `POST /api/v1/transfers` با پاسخ `201`، دیتاست ۵۰۰٬۰۰۰ انتقال و ۱٬۰۰۰ حساب متمایز، Warm-up سی‌ثانیه‌ای و Load ۱۸۰ ثانیه‌ای.

| شاخص | Baseline: ۲۰ RPS | After: ۲۰ RPS | After: ۸۰ RPS (۳ اجرا) |
|---|---:|---:|---:|
| p95 (میانه) | 59.0 ms | 58.1 ms | 61.2 ms |
| Throughput | 20 RPS | 20 RPS | 80 RPS |
| خطا / Dropped | 0% / 0 | میانه 0% / 0 | میانه 0% / 0 |
| تخلیهٔ Outbox پس از بار | بله | بله | بله |
| وضعیت NFR | **MET** | **MET** | **MET** |

در اجرای اول After@20 یک outlier ثبت شد (p99=984.7ms، خطا=0.11% و ۴ Dropped iteration)؛ در یکی از سه اجرای تأییدی ۸۰ RPS نیز خطای ۰٫۰۱٪ بود. همهٔ اجراها p95 کمتر از ۸۰۰ms داشتند.

## ۲. گلوگاه و بهبود

در آزمون پیش از اصلاح، HTTP در ۸۰ RPS با p95≈61.2ms پاسخ می‌داد، اما پس از مهلت تخلیه ۶٬۳۹۰ پیام Outbox باقی می‌ماند؛ JFR در هر Replica حدود ۲۷۳ ثانیه انتظار تجمعی SocketRead روی `scheduling-1` به `neighbours:9000` با میانگین ۵۰٫۶ms برای هر رخداد نشان داد که با ظرفیت ترتیبی ۲۸٫۶ پیام بر ثانیه سازگار است. [PR #123](https://github.com/itz-ha3san/starter-java/pull/123) Poller مجزا و Worker Pool محدود ۸تایی به‌ازای هر Replica، رزرو Permit پیش از Claim و Poll interval برابر ۵۰ms اضافه کرد و مسیر Kafka را بدون تغییر ترتیبی نگه داشت. پس از اصلاح، Outbox در اجرای‌های محلی ۸۰ RPS تخلیه شد و سه اجرای ۱۸۰ثانیه‌ای p95 میانهٔ ۶۱٫۲ms داشتند؛ این بهبود ظرفیت پردازش ناهمگام است، نه ادعای کاهش معنادار latency HTTP.

## ۳. داشبورد Grafana حین آزمون

**Baseline — ۲۰ RPS**

![Grafana Baseline](../perf/dashboard-baseline2.png)

**After — ۸۰ RPS**

![Grafana After](../perf/dashboard-capacity-80-after.png)

## ۴. نگهبان کارایی CI

[اجرای سبز CI شمارهٔ 491](https://github.com/itz-ha3san/starter-java/actions/runs/50673873813) — اجرای مستقل قبلی که پنج Job آن موفق شدند. در آخرین بررسی PR #126، چهار Job از پنج Job (Backend، API Contracts، Frontend و Docker Build Check) موفق شده بودند و Performance Smoke هنوز در حال اجرا بود؛ بنابراین وضعیت نهایی همان Workflow تا پایان Job پنجم قطعی نیست. Smoke نگهبان سبک ۵ RPS و ۳۰ ثانیه با Seed کوچک است و جایگزین Benchmark کامل نیست.

## ۵. عددهای فرانت‌اند

- Bundle اصلی JavaScript: **248.54 kB خام / 77.02 kB gzip**؛ CSS: 7.05 / 2.10 kB gzip.
- Lighthouse Mobile: Performance=**100**، Accessibility=100، Best Practices=100؛ `LCP=750.9ms`، `TBT=0ms` و `CLS=0`. SEO=63 به‌علت `robots.txt` با `Disallow: /` در محیط CI است.
- فهرست تاریخچه `GEN-09`: Cursor با `limit=20`، `next_cursor` و دکمهٔ «نمایش موارد بیشتر»؛ بدون `OFFSET`، در `frontend/src/pages/HistoryPage.tsx`.
- Health probeهای `/health` و `/ready` در صفحهٔ اصلی با `Promise.all` هم‌زمان اجرا می‌شوند. Waterfall موجود ۵ درخواست اولیه دارد و در آن درخواست XHR/Fetch زنجیره‌ای دیده نشد؛ Capture پیش از تغییر موجود نیست، بنابراین تعداد درخواست حذف‌شده قابل ادعا نیست.

---

**محدودیت نتیجه:** ۸۰ RPS بالاترین بار تأییدشده در این آزمایش است، نه ظرفیت نهایی. آزمون بارهای بالاتر، Release `v0.11.0`، PR به `labbank-platform` و Tag `s11` هنوز باقی مانده‌اند. p95 فقط پاسخ پذیرش HTTP را اندازه می‌گیرد و زمان تکمیل Saga نیست. جزئیات کامل و محدودیت‌های روش در [`docs/performance.md`](../performance.md) ثبت شده است.
