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

[اجرای سبز CI شمارهٔ 491](https://github.com/itz-ha3san/starter-java/actions/runs/50673873813) — اجرای مستقل قبلی که پنج Job آن موفق شدند. در بررسی نهایی PR #126، هر پنج Job شامل Backend، API Contracts، Frontend، Docker Build Check و Performance Smoke با موفقیت پایان یافتند. Smoke نگهبان سبک ۵ RPS و ۳۰ ثانیه با Seed کوچک است و جایگزین Benchmark کامل نیست.

## ۵. عددهای فرانت‌اند

- Bundle اصلی JavaScript: **248.54 kB خام / 77.02 kB gzip**؛ CSS: 7.05 / 2.10 kB gzip.
- Lighthouse Mobile: Performance=**100**، Accessibility=100، Best Practices=100؛ `LCP=750.9ms`، `TBT=0ms` و `CLS=0`. SEO=63 به‌علت `robots.txt` با `Disallow: /` در محیط CI است.
- فهرست تاریخچه `GEN-09`: Cursor با `limit=20`، `next_cursor` و دکمهٔ «نمایش موارد بیشتر»؛ بدون `OFFSET`، در `frontend/src/pages/HistoryPage.tsx`.
- Health probeهای `/health` و `/ready` در صفحهٔ اصلی با `Promise.all` هم‌زمان اجرا می‌شوند. Waterfall موجود ۵ درخواست اولیه دارد و در آن درخواست XHR/Fetch زنجیره‌ای دیده نشد؛ Capture پیش از تغییر موجود نیست، بنابراین تعداد درخواست حذف‌شده قابل ادعا نیست.

---

**محدودیت نتیجه:** ۸۰ RPS بالاترین بار تأییدشده در این آزمایش است، نه ظرفیت نهایی. آزمون بارهای بالاتر، Release `v0.11.0`، PR به `labbank-platform` و Tag `s11` هنوز باقی مانده‌اند. p95 فقط پاسخ پذیرش HTTP را اندازه می‌گیرد و زمان تکمیل Saga نیست. جزئیات کامل و محدودیت‌های روش در [`docs/performance.md`](../performance.md) ثبت شده است.


---

## الحاقیهٔ به‌روزرسانی نهایی — ۲۲ دسامبر ۲۰۲۶

PR #129 با Commit `150c3819353556b91d0e8808061084e15fe94876` روی `main` ادغام شده است. [CI Run #522](https://github.com/itz-ha3san/starter-java/actions/runs/51001486529) با موفقیت کامل پایان یافته و هر پنج Job آن، از جمله Performance Smoke، سبز هستند.

[Release #90](https://github.com/itz-ha3san/starter-java/actions/runs/51001486520) نیز موفق است و Image زیر را منتشر کرده است:

```text
ghcr.io/itz-ha3san/labbank-payment:sha-150c381
sha256:48910bc40432e186cae4050501922453b5906c7b22ae7fce8da80570024e8412
```

در [PR #20 مخزن labbank-platform](https://github.com/AUT-SE1/labbank-platform/pull/20)، فقط خط `PAYMENT_IMAGE` به Image و Digest بالا pin شده است. [Verify #59](https://github.com/AUT-SE1/labbank-platform/actions/runs/51003519326) روی Commit `d9aa6032819dca815a45740f6fc6a39d6488366a` موفق است؛ بااین‌حال PR هنوز باز و Merge نشده و Review تیم `tas` در انتظار است. توضیحات PR هنوز Source commit قدیمی `e4ff69b` را ذکر می‌کند و باید پیش از Merge اصلاح شود.

Tagهای `s11` و `v0.11.0` هر دو به Commit `e4ff69b` اشاره دارند و `v0.11.1` به `913f0bb` اشاره می‌کند؛ هیچ‌کدام به Commit فعلی `150c381` اشاره نمی‌کند. Tag موجود بدون تصمیم نسخه‌بندی نباید Force جابه‌جا شود.

**محدودیت مهم:** Benchmarkهای ۲۰/۴۰/۸۰/۱۰۰/۱۶۰ RPS در این گزارش اندازه‌گیری‌های محلی ۲۱ دسامبر هستند. پس از Merge شدن PR #129، CI Performance Smoke سبز شده، اما Benchmark کامل ۵۰۰k روی Commit نهایی `150c381` دوباره اجرا نشده است. بنابراین این نتایج را نباید به‌عنوان Benchmark تکرارشده روی Image نهایی معرفی کرد.

موارد باز برای بستن پروندهٔ شواهد عبارت‌اند از: Benchmark کامل روی Commit نهایی، JFR After، EXPLAIN واقعی `lockTimedOutRiskChecks`، ریشه‌یابی قطعی 504ها، و Waterfall قبل/بعد در صورت دسترسی به Capture قدیمی. تا تکمیل این موارد، ۸۰ RPS فقط بالاترین بار تکرارشدهٔ موفق در آزمایش‌های قبلی است و ظرفیت نهایی Production محسوب نمی‌شود.


**وضعیت Artifactهای خام در شاخهٔ main:** بررسی درخت Git روی Commit `150c381` نشان می‌دهد فایل‌های JSON مربوط به سه اجرای After@20، اجرای 40 RPS و چهار اجرای ثبت‌شدهٔ 80 RPS در `perf/results/` موجودند؛ اما فایل خام `capacity-100` و `capacity-160` و Diagnostics متناظرشان در `docs/perf/` در درخت فعلی پیدا نشدند. بنابراین عددهای 100/160 در گزارش تاریخی آمده‌اند، ولی Artifact خام قابل بازبینی آن‌ها هنوز باید از محیط محلی بازیابی و به PR مستندات اضافه شود. `perf/data/ids.txt`، Tokenها و Secretها نباید Commit شوند.


در بازبینی Commit نهایی، متن SQL واقعی `TransferRepository.lockTimedOutRiskChecks` استخراج و در `docs/performance.md` درج شد؛ بااین‌حال `EXPLAIN (ANALYZE, BUFFERS)` آن هنوز روی دیتاست نماینده اجرا و ثبت نشده است. بنابراین بخش SQL از نظر شناسایی Query تکمیل‌تر شده، اما معیار EXPLAIN واقعی همچنان باز است.
