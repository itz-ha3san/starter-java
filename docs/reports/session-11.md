# گزارش جلسه ۱۱ — S3-PAY

## ۱. نتیجه در یک جدول

| الزام | نرخ و حجم داده | p95 پیش | p95 پس | Throughput پیش و پس | وضعیت الزام |
|---|---|---:|---:|---:|---|
| `PAY-NFR-01`: `POST /api/v1/transfers`، p95 کمتر از ۸۰۰ms | ۲۰ RPS؛ ۵۰۰٬۰۰۰ انتقال از ۱٬۰۰۰ حساب | اندازه‌گیری نشده | اندازه‌گیری نشده | اندازه‌گیری نشده | **هنوز قابل تأیید نیست** |

## ۲. گلوگاه و بهبود در سه جمله

بازبینی ایستای کد دو فراخوانی همگام به S1 را در مسیر ثبت انتقال نشان می‌دهد، اما هنوز با JFR، Wall-clock Profile و آمار SQL ثابت نشده که این بخش گلوگاه غالب است. ارزیابی S4 از مسیر Outbox و پس از پاسخ HTTP آغاز می‌شود و مسیر پیش‌فرض S2 مبتنی بر Kafka است؛ بنابراین زمان پاسخ HTTP را نباید بدون تعریف معیار جداگانه، زمان تکمیل Saga تا `SETTLED` گزارش کرد. تا زمان اجرای Baseline و جمع‌آوری شواهد، هیچ بهبود عملکردی انتخاب یا اعمال نشده است؛ در نتیجه Commit فرضیهٔ مبتنی بر Baseline و PR بهبود هنوز وجود ندارد.

## ۳. داشبورد

- تصویر Baseline: هنوز از اجرای محلی Grafana ثبت نشده است؛ مسیر مورد انتظار `docs/perf/dashboard-before.png` است.
- تصویر After: هنوز پس از بهبود اندازه‌گیری‌شده وجود ندارد؛ مسیر مورد انتظار `docs/perf/dashboard-after.png` است.
- Snapshot قبل از Gzip از [Artifact Lighthouse در Run #426](https://github.com/itz-ha3san/starter-java/actions/runs/50631857646) استخراج شده است: JS برابر ۲۴۸٬۸۹۶ بایت انتقال شبکه، CSS برابر ۷٬۳۹۱ بایت؛ پنج درخواست در بارگذاری اولیه. این Snapshot از CI است، نه از لپ‌تاپ تیم.

## ۴. نگهبان CI

[اجرای CI پس از Merge — Run #375](https://github.com/itz-ha3san/starter-java/actions/runs/50616830151) سبز است و Job مربوط به `perf-smoke` را نیز با موفقیت اجرا کرده است. نتیجهٔ ثبت‌شده: ۵ RPS به‌مدت ۳۰ ثانیه، ۱۰٬۰۰۰ رکورد، p95 برابر ۷۴٫۹۲ms، نرخ خطا صفر، صفر Dropped Iterations و نرخ موفقیت Checkها برابر ۱۰۰٪. همچنین [اجرای اعتبارسنجی PR — Run #408](https://github.com/itz-ha3san/starter-java/actions/runs/50622722411) هر پنج Check را گذرانده و Smoke آن p95 برابر ۶۳٫۳۱ms، نرخ خطای صفر، صفر Dropped Iterations و موفقیت Check برابر ۱۰۰٪ در ۵ RPS/۳۰ ثانیه ثبت کرده است. [اجرای بعدی — Run #426](https://github.com/itz-ha3san/starter-java/actions/runs/50631857646) Backend (۵۰۴ تست)، Frontend، API Contracts و Docker/Lighthouse را گذراند، اما Performance Smoke به‌علت تخلیه‌نشدن Outbox S4 شکست خورد؛ p95 آن در ۵ RPS برابر ۱۷۵٫۵۲ms، نرخ خطا صفر و Dropped Iterations صفر بود، ولی به‌دلیل پیام‌های Outbox معوق این اجرا معیار پذیرش محسوب نمی‌شود. Smokeها جایگزین پذیرش `PAY-NFR-01` در ۲۰ RPS و ۵۰۰٬۰۰۰ رکورد نیستند.

## ۵. فرانت‌اند

| مورد | پیش | پس |
|---|---|---|
| حجم JS اصلی در انتقال شبکه | پیش از Gzip: ۲۴۸٬۸۹۶ بایت انتقال‌شده در Lighthouse CI | پس از فعال‌سازی Gzip/Cache در Nginx، نیازمند Artifact اجرای تازهٔ CI |
| Lighthouse Mobile | Run #426: Performance=۱۰۰، Accessibility=۹۵، Best Practices=۱۰۰، SEO=۹۱؛ FCP/LCP=۷۵۰٫۷ms، TBT=۱۳٫۵ms، CLS=۰ | پس از اصلاح Gzip، robots.txt و کنتراست، نیازمند اجرای مجدد |
| فهرست طولانی با Cursor | صفحهٔ تاریخچهٔ انتقال‌ها از `next_cursor` و دکمهٔ «نمایش موارد بیشتر» استفاده می‌کند | رفتار موجود حفظ شده است |
| Waterfall صفحهٔ اولیه | پنج درخواست: Document، JS، CSS، favicon و robots در Snapshot قبل از Gzip | Artifact جدید CI باید تعداد و اندازهٔ انتقال‌ها را دوباره ثبت کند؛ Waterfall تعامل احراز هویت‌شده هنوز نیازمند ثبت محلی است |

> این سند وضعیت فعلی را صادقانه ثبت می‌کند و هنوز گزارش نهاییِ پذیرش تمرین نیست. عدد یا تصویر اندازه‌گیری‌نشده به‌عنوان شاهد درج نشده است.
