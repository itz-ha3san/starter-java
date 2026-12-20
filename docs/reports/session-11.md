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

[اجرای نهایی پنج‌گانهٔ CI — Run #458](https://github.com/itz-ha3san/starter-java/actions/runs/50642792501) هر پنج Check را با موفقیت گذراند: Backend با ۵۰۴ تست و صفر Failure/Error/Skipped، API Contracts، Frontend، Docker/Lighthouse و Performance Smoke. نتیجهٔ k6 در Smoke: ۵ RPS به‌مدت ۳۰ ثانیه، ۱۵۰ POST موفق با p95 برابر ۶۲٫۸۸ms، نرخ خطا صفر، صفر Dropped Iterations و نرخ موفقیت Check برابر ۱۰۰٪. مهم‌تر اینکه Outbox کاملاً تخلیه شد و Stub پس از Drain تعداد ۱۵۰ درخواست S1 `auth/me`، ۱۵۰ Transfer-check، ۱۵۱ Risk assessment (شامل یک Preflight) و فقط ۳ Token (Preflight به‌علاوهٔ دو نمونهٔ S3) ثبت کرد. ۳۰۲ بدنهٔ Chunked بدون `INVALID_BODY`، `INVALID_JSON` یا مسیر `UNMATCHED` پردازش شدند؛ این شاهد، رفع Retry Storm قبلی در Stub HTTP/1.1 است. این Regression Smoke جایگزین پذیرش `PAY-NFR-01` در ۲۰ RPS، ۵۰۰٬۰۰۰ ردیف و سه اجرای مستقل نیست.

## ۵. فرانت‌اند

| مورد | پیش | پس |
|---|---|---|
| حجم JS اصلی در انتقال شبکه | ۲۴۸٬۸۹۶ بایت قبل از Gzip | ۷۷٬۹۶۷ بایت در Run #458؛ حدود ۶۸٫۷٪ کاهش انتقال |
| حجم CSS اصلی در انتقال شبکه | ۷٬۳۹۱ بایت قبل از Gzip | ۲٬۴۵۱ بایت در Run #458؛ حدود ۶۶٫۸٪ کاهش انتقال |
| Lighthouse Mobile | Run #426: Performance=۱۰۰، Accessibility=۹۵، Best Practices=۱۰۰، SEO=۹۱ | Run #458: Performance=۱۰۰، Accessibility=۱۰۰، Best Practices=۱۰۰، SEO=۶۳؛ FCP/LCP=۷۵۲٫۸ms، TBT=۰ms، CLS=۰ |
| فهرست طولانی با Cursor | صفحهٔ تاریخچهٔ انتقال‌ها از `next_cursor` و دکمهٔ «نمایش موارد بیشتر» استفاده می‌کند | رفتار موجود حفظ شده است |
| Waterfall صفحهٔ اولیه | پنج درخواست: Document، JS، CSS، تصویر SVG درون‌خطی و favicon | همچنان پنج درخواست؛ انتقال JS و CSS فشرده است. Waterfall تعامل احراز هویت‌شده هنوز نیازمند ثبت محلی است |

> امتیاز SEO در Snapshot جدید عمداً پایین‌تر است: `robots.txt` برای پورتال مالی خصوصی `Disallow: /` اعلام می‌کند؛ بنابراین افت Crawlability اثر سیاست عدم ایندکس است، نه افت عملکرد یا دسترس‌پذیری.

> این سند وضعیت فعلی را صادقانه ثبت می‌کند و هنوز گزارش نهاییِ پذیرش تمرین نیست. عدد یا تصویر اندازه‌گیری‌نشده به‌عنوان شاهد درج نشده است.
