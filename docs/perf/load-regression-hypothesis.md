# فرضیهٔ رگرسیون لودتست ۲۰ RPS (پیش از تغییر کد)

**تاریخ ثبت فرضیه:** ۲۲ دسامبر ۲۰۲۶ · **محدودهٔ بررسی:** Commits `#129` تا `#133` · **معیار:** `PAY-NFR-01`

## ۱. مشاهده و بازهٔ تغییر

پیش از تغییرات دو روز اخیر، لودتست تا زیر ۱۰۰ RPS بدون خطا و تا ۱۶۰ RPS با نرخ خطایزیر ۵٪ اجرا می‌شد. پس از ادغام `#129` تا `#133`، اجرای ۲۰ RPS دیگر به‌درستی تکمیل نمی‌شود، در حالی که CI Performance Smoke (۵ RPS / ۳۰ ثانیه / ۱۰٬۰۰۰ ردیف) و Platform Verify سبزند.

مرور دقیق دیف‌ها سه تغییر را به‌عنوان عامل بالقوهٔ رگرسیون مشخص می‌کند:

| Commit | تغییر اثرگذار بر اجرای لودتست |
|---|---|
| `#129` | حذف `depends_on: kafka / kafka-init` از `app` و `app-2`، فعال‌سازی `spring.kafka.listener.missing-topics-fatal=false` و `spring.kafka.admin.fail-fast=false`،增加 `spring.task.scheduling.pool.size=6` |
| `#131` | معرفی `SchedulingConfiguration`: کاهش استخر زمان‌بند عمومی از **۶ به ۱** و قرار دادن هر دو Pollerٔ Outbox (Kafka و S4) روی **یک استخر ۲تایی**؛ اضافه‌سازی الزام `Idempotency-Key` و کش نامحدود پاسخ در `stub/perf_stub.py` |
| `#132` | جابه‌جایی Actuator به پورت `9091`، تغییر ترتیب تراکنش نوشتن در `TransferService`، اضافه‌سازی `/stub/stats/reset`، ذخیرهٔ آمار هر Run در `perf/run.sh` |
| `#133` | اضافه‌سازی `perf_probe_kafka_topics` با الزام دقیق **۳ Partition** برای ۱۱ Topic و `depends_on: kafka-init` صرفاً در overlay perf؛ در حالی‌که `kafka-init` از `--create --if-not-exists` استفاده می‌کند |

## ۲. فرضیهٔ قابل آزمون

**H1 — ناسازگاری Partitionهای Kafka در بوم محلی (مهم‌ترین عامل توقف کامل لودتست):**
پس از `#129`، راه‌اندازی سرویس‌ها پیش از `kafka-init` این امکان را دارد که Topicها را با `auto.create.topics.enable=true` و `num.partitions=1` بسازد. `kafka-init` با `--if-not-exists` کاری برای اصلاح Topic موجود انجام نمی‌دهد. از طرفی `#133` دقیقاً ۳ Partition را شرط Ready شدن(stack) قرار داده است. **پیش‌بینی شاهد:** در `perf_wait_for_stack` پیام `Kafka topic ...: expected 3 partitions, found 1` ظاهر شود و k6 اصلاً شروع نشود؛ یا در صورت شروع، تنها یک Partition برای هر Topic، مصرف‌کنندگان Saga را سریال کند و تخلیهٔ Outbox متوقف شود.

**H2 — گرسنگی (starvation) زمان‌بندها و مسدود شدن تخلیهٔ Outbox:**
با کاهش `taskScheduler` به **۱ thread**، چهار کار دوره‌ای (`SagaDriver`، `TransferSagaService`، `S5InquiryScheduler`، `RiskAssessmentTimeoutScheduler`) روی یک thread صف می‌شوند. هر یک از این کارها پرس‌وجوهایی روی ۵۰۰٬۰۰۰ ردیف `transfers` اجرا می‌کند (از جمله `lockTimedOutRiskChecks` که در شواهد قبلی میانگین حدود ۵۸۶ ms داشت). هم‌زمان `dispatch()` (ارسال همگام Kafka تا ۱۲ ثانیه) و `dispatchS4()` (تکلیهٔ ۵۰ms با ۸ Worker) یک استخر ۲تایی را به اشتراک می‌گذارند. **پیش‌بینی شاهد:** در ۲۰ RPS با وجود پاسخ HTTP سریع، `wait_for_outbox_drain` در `perf/run.sh` پس از ۱۸۰ ثانیه با ردیف‌های `PENDING`/`PROCESSING` مواجه شود و Run شکست بخورد؛ Thread dump نشان دهد `s3-outbox-scheduling-*` در `KafkaTemplate.send(...).get(...)` یا قفل DB مسدود است و `s3-scheduling-1` پشت صف 경험ی کرده است.

**H3 — شکنندگی Reset در Stub همسایه:**
`IDEMPOTENCY_RESPONSES` در `perf_stub.py` بدون سقف رشد می‌کند و `/stub/stats/reset` در صورت وجود حتی یک درخواست در حال پردازش، `409` برمی‌گرداند؛ `perf/run.sh` این وضعیت را «Dataset setup failed» تلقی می‌کند. **پیش‌بینی شاهد:** خطای `Could not reset the local neighbour stub before run i` یا `IDEMPOTENCY_IN_PROGRESS` در آمار Stub بین دو Run.

## ۳. بهبود پیشنهادی (یک تغییر هدفمند بر پایهٔ شاهد)

1. **تفکیک کامل زمان‌بندها:** اختصاص `businessTaskScheduler` با ۴ thread به کارهای دوره‌ای کسب‌وکار، `outboxTaskScheduler` با ۲ thread به `dispatch()` (Kafka) و `s4OutboxTaskScheduler` مستقل با ۲ thread به `dispatchS4()`؛ حفظ `s2RestRecoveryScheduler` مجزا.
2. **خودترمیمی Topicهای Kafka:** تنظیم `KAFKA_NUM_PARTITIONS=3` روی Broker و ارتقای `kafka-init` به `--alter --partitions 3` برای Topicهای موجود با Partition کمتر از ۳، تا Ready Probe `#133` روی اجرای مجدد محلی هم قطعی باشد.
3. **محافظت از Stub:** محدودسازی اندازهٔ کش Idempotency و تلاش مجدد کوتاه برای `/stub/stats/reset` در `perf/run.sh`.

## ۴. نحوهٔ تأیید پیش/پس

روی همان لپتاپ، همان Compose، همان دیتاست ۵۰۰٬۰۰۰ رکوردی و با سه اجرای ۲۰ RPS (Warm-up ۳۰s، Load ۱۸۰s):

```bash
CONFIRM_DISPOSABLE_DB=YES RATE=20 RUNS=3 CAPTURE_JFR=0 bash perf/run-measurement.sh after
```

معیار قبول: `Stack ready` بدون خطای Partition، تکمیل سه Run بدون `Could not reset`، `Outbox drained` پس از هر Run، و `p95 < 800 ms` با خطای کمتر از ۱٪.
