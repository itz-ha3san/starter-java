# گزارش جلسه ۱۱ — S3-PAY

## ۱. نتیجه در یک جدول

| الزام | نرخ و حجم داده | p95 پیش | p95 پس | Throughput پیش و پس | وضعیت الزام |
|---|---|---:|---:|---:|---|
| `PAY-NFR-01`: `POST /api/v1/transfers`، p95 کمتر از ۸۰۰ms | ۲۰ RPS؛ ۵۰۰٬۰۰۰ انتقال از ۱٬۰۰۰ حساب | اندازه‌گیری نشده | اندازه‌گیری نشده | اندازه‌گیری نشده | **هنوز قابل تأیید نیست** |

## ۲. گلوگاه و بهبود در سه جمله

بازبینی ایستای کد دو فراخوانی همگام به S1 را در مسیر ثبت انتقال نشان می‌دهد، اما هنوز با JFR، Wall-clock Profile و آمار SQL ثابت نشده که این بخش گلوگاه غالب است. ارزیابی S4 از مسیر Outbox و پس از پاسخ HTTP آغاز می‌شود و مسیر پیش‌فرض S2 مبتنی بر Kafka است؛ بنابراین زمان پاسخ HTTP را نباید بدون تعریف معیار جداگانه، زمان تکمیل Saga تا `SETTLED` گزارش کرد. تا زمان اجرای Baseline و جمع‌آوری شواهد، هیچ بهبود عملکردی انتخاب یا اعمال نشده است؛ در نتیجه Commit فرضیهٔ مبتنی بر Baseline و PR بهبود هنوز وجود ندارد.

## ۳. داشبورد

- تصویر Baseline و After محلی Grafana: هنوز ثبت نشده‌اند؛ مسیرهای مورد انتظار `docs/perf/dashboard-before.png` و `docs/perf/dashboard-after.png` هستند.
- Snapshot قبل از Gzip از [Artifact Lighthouse در Run #426](https://github.com/itz-ha3san/starter-java/actions/runs/50631857646) و Snapshot بعد از Gzip از [Artifact Lighthouse در Run #458](https://github.com/itz-ha3san/starter-java/actions/runs/50642792501) استخراج شده‌اند. انتقال JS از ۲۴۸٬۸۹۶ به ۷۷٬۹۶۷ بایت (حدود ۶۸٫۷٪ کمتر) و CSS از ۷٬۳۹۱ به ۲٬۴۵۱ بایت (حدود ۶۶٫۸٪ کمتر) رسیده است. این‌ها Snapshotهای CI هستند، نه سنجش محلی لپ‌تاپ تیم.

## ۴. نگهبان CI

[آخرین اجرای CI روی Commit نهایی PR — Run #459](https://github.com/itz-ha3san/starter-java/actions/runs/50644550380) هر پنج Job را با موفقیت گذرانده است: Backend، API Contracts، Frontend، Docker/Lighthouse و Performance Smoke. گزارش Surefire همین اجرا شامل ۵۰۴ تست در ۶۱ Test Suite است: صفر Failure، صفر Error و صفر Skipped.

نتیجهٔ Performance Smoke در Run #459: بار پیشنهادی ۵ RPS به‌مدت ۳۰ ثانیه، p95 برابر ۷۲٫۴۹ms، نرخ خطا صفر، صفر Dropped Iterations و موفقیت Checkها برابر ۱۰۰٪. Artifact همین اجرا تخلیهٔ Outbox را تأیید می‌کند؛ شمارنده‌های نهایی Stub شامل ۱۵۱ درخواست S1 `auth/me`، ۱۵۱ درخواست S1 transfer-check، ۱۵۲ درخواست S4 risk-assessment، ۳ درخواست دریافت Token و ۳۰۴ بدنهٔ Chunked مصرف‌شده است؛ درخواست نامعتبر/مسیر unmatched ثبت نشده است.

[Artifact Lighthouse Mobile و Network Waterfall در Run #459](https://github.com/itz-ha3san/starter-java/actions/runs/50644550380) نیز ثبت شده است: Performance=۱۰۰، Accessibility=۱۰۰، Best Practices=۱۰۰، SEO=۶۳؛ FCP/LCP=۷۵۳ms، TBT=۰ms، CLS=۰ و پنج درخواست در بارگذاری اولیه. حجم انتقالی JS برابر ۷۷٬۹۶۷ بایت و CSS برابر ۲٬۴۵۱ بایت است. در Snapshot قبلی CI پیش از اصلاح Gzip، این مقادیر به‌ترتیب ۲۴۸٬۸۹۶ و ۷٬۳۹۱ بایت بودند؛ مقایسهٔ CI نشان‌دهندهٔ کاهش تقریبی ۶۸٫۷٪ در JS و ۶۶٫۸٪ در CSS است.

این نتایج فقط Regression Guard هستند: بار Smoke برابر ۵ RPS و دادهٔ کوچک CI است؛ بنابراین اثبات‌کنندهٔ پذیرش `PAY-NFR-01` در ۲۰ RPS و ۵۰۰٬۰۰۰ ردیف نیستند. اجرای کامل محلی سه‌بارهٔ Baseline و After، JFR/Flame Graph و SQL analysis همچنان باید جداگانه انجام شوند.

## ۵. فرانت‌اند

| مورد | پیش | پس / آخرین شاهد |
|---|---|---|
| حجم JS اصلی در انتقال شبکه | Run #426، پیش از Gzip: ۲۴۸٬۸۹۶ بایت انتقال‌شده | Run #459: ۷۷٬۹۶۷ بایت؛ کاهش تقریبی ۶۸٫۷٪ |
| حجم CSS در انتقال شبکه | Run #426، پیش از Gzip: ۷٬۳۹۱ بایت | Run #459: ۲٬۴۵۱ بایت؛ کاهش تقریبی ۶۶٫۸٪ |
| Lighthouse Mobile | Run #426: Performance=۱۰۰، Accessibility=۹۵، Best Practices=۱۰۰، SEO=۹۱ | Run #459: Performance=۱۰۰، Accessibility=۱۰۰، Best Practices=۱۰۰، SEO=۶۳؛ FCP/LCP=۷۵۳ms، TBT=۰ms، CLS=۰ |
| فهرست طولانی با Cursor | صفحهٔ تاریخچهٔ انتقال‌ها از `next_cursor` و دکمهٔ «نمایش موارد بیشتر» استفاده می‌کند | رفتار موجود حفظ شده است |
| Waterfall صفحهٔ اولیه | Run #426: پنج درخواست | Run #459: پنج درخواست؛ Document، JS، CSS، data-URI icon و favicon |

> Lighthouse در CI از صفحهٔ اولیهٔ محیط تست گزارش می‌گیرد؛ این نتیجه جایگزین Waterfall محلی پس از ورود و تعامل با صفحات احراز هویت‌شده نیست. جزئیات کامل در Artifactهای Run #459 نگهداری شده‌اند.
