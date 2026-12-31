# گزارش جلسه ۱۳ — S3 Payment Service

## ۱. بازخوردها

- جواب مورد به مورد: پاسخ به بازخوردها در قالب یک Comment روی PR شمارهٔ ۲۲ ثبت شد.
- Comment Link: https://github.com/AUT-SE1/labbank-platform/pull/22#issuecomment-8227413721
- چیزهایی که مانده:
    - موردی باقی نمانده است.

## ۲. آزمایش با سرویس‌های واقعی

| با کدام سرویس | چه چیزی را امتحان کردید | نتیجه |
|---|---|---|
| S3 Payment Service (`app`) | ارسال `GET /health` با هدر `X-Correlation-ID: check-2` | موفق؛ پاسخ `200 OK` و بدنه `{"status":"ok"}` دریافت شد. |
| S3 Payment Service (`app`) | ارسال درخواست دارای `X-Correlation-ID: check-3` برای بررسی ثبت شناسه‌ها در لاگ | درخواست به مسیر نامعتبر `/api/v1/health` ارسال شد و پاسخ `500` با `NoResourceFoundException` دریافت شد؛ هر دو شناسه در لاگ ثبت شدند. |
| Jaeger | دریافت و مشاهده Traceهای سرویس S3 | موفق؛ Traceهای سرویس `s3-payment-service` در Jaeger قابل مشاهده‌اند. |
| S1 و S3 | ورود از طریق S1 و ارسال درخواست به S3 با توکن دریافتی | موفق؛ احراز هویت از طریق سرویس واقعی S1 انجام شد. |
| S3 | ایجاد انتقال و دریافت اطلاعات و تاریخچهٔ رویدادهای آن | موفق؛ درخواست‌ها از طریق API واقعی S3 انجام شدند. |
| S3 | بررسی Idempotency با ارسال درخواست‌های تکراری و کلید یکسان | موفق؛ تست‌های مربوط به Idempotency اجرا و پاس شدند. |
| S4 | اجرای ارزیابی ریسک در مسیر S1 → S3 → S4 → S3 | موفق؛ رویداد `RISK_ASSESSED` دریافت و تصمیم S4 با وضعیت ثبت‌شده در S3 تطبیق داده شد. |
| S2 | ارسال درخواست واقعی Hold از S3 به S2 از طریق REST | موفق؛ پاسخ واقعی `INSUFFICIENT_FUNDS` دریافت شد و S3 وضعیت `HOLD_FAILED` را ثبت کرد. |

## ۳. یک Trace از سرویس S3

- `trace_id`: `ed3f8e18850d934db6a9074e6ee92593`
- تصویر:
- ![ErrorTrace.png](ErrorTrace.png)
- یک خط لاگ با همان شناسه:

```json
{"time":"2026-12-30T22:12:59.507+0000","level":"ERROR","service":"s3-payment-service","trace_id":"ed3f8e18850d934db6a9074e6ee92593","correlation_id":"check-3","logger":"edu.softwarelab.starter.api.GlobalExceptionHandler","msg":"Unhandled exception type=NoResourceFoundException correlation_id=null"}
```

چیزی که از این Trace فهمیدیم: OpenTelemetry Java Agent توانست درخواست ورودی S3 را ردیابی کند و trace_id را در کنار correlation_id متناظر در لاگ ثبت کند؛ بنابراین امکان ارتباط دادن Trace و لاگ همان درخواست فراهم شد.

## ۴. باگی که با Agent درست شد

- Pull Request: [KAN-115 — PR #155](https://github.com/itz-ha3san/starter-java/pull/155)
- Postmortem: [docs/postmortem.md](../postmortem.md)

Agent در تحلیل مسئله و تکمیل پوشش تست‌های رگرسیون `CorrelationIdFilter` کمک کرد. توسعه‌دهنده تغییرات پیشنهادی را بررسی کرد و تست‌ها را به‌صورت محلی اجرا و تأیید کرد.