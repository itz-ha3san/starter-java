import BackgroundPaths from '../components/BackgroundPaths'
import EvervaultCard from '../components/EvervaultCard'
import InteractiveBankCard from '../components/InteractiveBankCard'
import { IconArrowLeft, IconHistory, IconSend, IconTrack } from '../components/Icons'
import type { ServiceHealth } from '../lib/health'
import type { AppRoute } from '../lib/router'

type HomePageProps = {
  hasToken: boolean
  health: ServiceHealth
  onRefreshHealth: () => void
  onNavigate: (route: AppRoute) => void
  onEnableDemo: () => void
}

export default function HomePage({
  hasToken,
  health,
  onRefreshHealth,
  onNavigate,
  onEnableDemo,
}: HomePageProps) {
  return (
    <section className="unified-frame" aria-label="نمای اصلی کنسول پرداخت">
      <div className="home-hero">
        <div className="hero-primary" style={{ position: 'relative', overflow: 'hidden' }}>
          <BackgroundPaths />
          <div style={{ position: 'relative', zIndex: 1 }}>
            <span className="hero-kicker">LABBANK · S3 PAYMENT CONSOLE</span>
            <h1>انتقال وجه با ردیابی دقیق هر مرحله</h1>
            <p>
              ثبت یکتا، بررسی ریسک، رزرو وجه و تسویه نهایی در یک کنسول واحد و قابل استعلام.
            </p>
          </div>
          <div className="hero-actions" style={{ position: 'relative', zIndex: 1 }}>
            <button
              type="button"
              className="btn btn-primary"
              onClick={() => onNavigate({ page: 'new' })}
            >
              <IconSend size={16} />
              <span>شروع انتقال جدید</span>
            </button>
            <button
              type="button"
              className="btn btn-secondary"
              onClick={onEnableDemo}
            >
              <IconHistory size={16} />
              <span>مشاهده حالت دمو</span>
            </button>
          </div>
        </div>

        <aside className="hero-side" aria-label="کارت وضعیت زنده سرویس">
          <InteractiveBankCard
            hasToken={hasToken}
            health={health}
            onManageSession={() => onNavigate({ page: 'session' })}
            onRefreshHealth={onRefreshHealth}
          />
          {health.readiness === 'offline' && (
            <p className="hero-side-hint" style={{ marginTop: 0 }}>
              بک‌اند روی پورت <span className="mono">8083</span> متوقف است؛ برای دیدن جدول و خط‌زمان رسید «مشاهده حالت دمو» را بزنید.
            </p>
          )}
        </aside>
      </div>

      <div className="quick-links-grid" aria-label="بخش‌های اصلی">
        <button
          type="button"
          className="action-tile"
          onClick={() => onNavigate({ page: 'history' })}
        >
          <div>
            <div className="action-tile-head">
              <span className="tile-icon">
                <IconHistory size={16} />
              </span>
              <h3>دفتر تاریخچه انتقال‌ها</h3>
            </div>
            <p>فیلتر سریع وضعیت، تقویم شمسی و مشاهده رسید هر انتقال.</p>
          </div>
          <span className="tile-arrow">
            <IconArrowLeft size={16} />
          </span>
        </button>

        <button
          type="button"
          className="action-tile"
          onClick={() => onNavigate({ page: 'track' })}
        >
          <div>
            <div className="action-tile-head">
              <span className="tile-icon">
                <IconTrack size={16} />
              </span>
              <h3>پیگیری و خط‌زمان پردازش</h3>
            </div>
            <p>استعلام شناسه یکتا و دیدن مراحل واقعی سرویس پرداخت.</p>
          </div>
          <span className="tile-arrow">
            <IconArrowLeft size={16} />
          </span>
        </button>
      </div>

      <div className="saga-rail-strip" aria-labelledby="saga-overview-title">
        <div className="home-bottom-split">
          <div>
            <h2 id="saga-overview-title" style={{ marginBottom: '16px' }}>مراحل استاندارد پردازش یک انتقال (نمای راهنما)</h2>
            <ol className="saga-rail">
              <li>
                <strong>
                  <span className="saga-rail-num">01</span>ثبت یکتا
                </strong>
                <span>اعتبارسنجی مالکیت</span>
              </li>
              <li>
                <strong>
                  <span className="saga-rail-num">02</span>ارزیابی ریسک
                </strong>
                <span>کنترل خودکار یا انسانی</span>
              </li>
              <li>
                <strong>
                  <span className="saga-rail-num">03</span>رزرو وجه
                </strong>
                <span>بلوکه‌سازی در دفتر کل</span>
              </li>
              <li>
                <strong>
                  <span className="saga-rail-num">04</span>اجرا و تسویه
                </strong>
                <span>داخلی یا بین‌بانکی</span>
              </li>
              <li>
                <strong>
                  <span className="saga-rail-num">05</span>نتیجه نهایی
                </strong>
                <span>موفق یا برگشت‌خورده</span>
              </li>
            </ol>
          </div>

          <EvervaultCard
            activeLabel="Idempotency"
            title="حفاظت از انتقال تکراری"
            subtitle="موس را روی این کادر حرکت دهید؛ توکن مشتری هرگز در مرورگر ذخیره نمی‌شود."
          />
        </div>
      </div>
    </section>
  )
}
