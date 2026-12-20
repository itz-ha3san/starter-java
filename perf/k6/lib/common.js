// Shared k6 scenario, threshold and summary helpers for session 11.
export function seconds(value) {
  const match = String(value).match(/^(\d+)(ms|s|m|h)$/);
  if (!match) throw new Error(`Invalid duration: ${value}`);
  return Number(match[1]) * { ms: 0.001, s: 1, m: 60, h: 3600 }[match[2]];
}
export const RATE = Number(__ENV.RATE || 20);
export const P95_MS = Number(__ENV.P95_MS || 800);
export const WARMUP = __ENV.WARMUP || '30s';
export const DURATION = __ENV.DURATION || '3m';
export const NAME = __ENV.NAME || 'run';
export function loadOptions() {
  const measured = seconds(DURATION);
  return {
    scenarios: {
      warmup: { executor:'constant-arrival-rate', rate:RATE, timeUnit:'1s', duration:WARMUP, preAllocatedVUs:10, maxVUs:100, tags:{phase:'warmup'} },
      load: { executor:'constant-arrival-rate', rate:RATE, timeUnit:'1s', duration:DURATION, startTime:WARMUP, preAllocatedVUs:Math.max(10,RATE), maxVUs:Math.max(100,RATE*10), tags:{phase:'load'} },
    },
    thresholds: {
      'http_req_duration{scenario:load}': [`p(95)<${P95_MS}`],
      'http_req_failed{scenario:load}': ['rate<0.01'],
      'checks{scenario:load}': ['rate>0.99'],
      'http_reqs{scenario:load}': [`count>=${Math.floor(RATE*measured*0.99)}`],
      'dropped_iterations{scenario:load}': [`count<=${Math.ceil(RATE*measured*0.01)}`],
    },
    summaryTrendStats: ['avg','p(50)','p(95)','p(99)','max'],
  };
}
function stamp() {
  const d=new Date(), p=n=>String(n).padStart(2,'0');
  return `${d.getFullYear()}${p(d.getMonth()+1)}${p(d.getDate())}-${p(d.getHours())}${p(d.getMinutes())}${p(d.getSeconds())}`;
}
export function loadSummary(data) {
  const metrics=data.metrics;
  const values=name=>metrics[name]?.values || {};
  const duration=seconds(DURATION);
  const latency=values('http_req_duration{scenario:load}');
  const row={
    name:NAME,time:new Date().toISOString(),offered_rps:RATE,duration_s:duration,
    p50_ms:+(latency['p(50)']||0).toFixed(1),p95_ms:+(latency['p(95)']||0).toFixed(1),
    p99_ms:+(latency['p(99)']||0).toFixed(1),max_ms:+(latency.max||0).toFixed(1),
    throughput_rps:+((values('http_reqs{scenario:load}').count||0)/duration).toFixed(1),
    error_rate:+(values('http_req_failed{scenario:load}').rate||0).toFixed(4),
    checks_pass_rate:+(values('checks{scenario:load}').rate||0).toFixed(4),
    dropped_iterations:values('dropped_iterations{scenario:load}').count||0,nfr_p95_ms:P95_MS,
  };
  row.nfr_met=row.p95_ms<P95_MS && row.error_rate<0.01 &&
    row.checks_pass_rate>0.99 && row.throughput_rps>=RATE*0.99 &&
    row.dropped_iterations<=Math.ceil(RATE*duration*0.01);
  const report=`\n  ${NAME}: offered ${RATE} req/s for ${duration}s (warm-up ${WARMUP})\n  p50=${row.p50_ms}ms p95=${row.p95_ms}ms p99=${row.p99_ms}ms\n  throughput=${row.throughput_rps} req/s errors=${row.error_rate} checks=${row.checks_pass_rate} dropped=${row.dropped_iterations}\n  PAY-NFR-01: ${row.nfr_met?'MET':'NOT MET'}\n  RESULT ${JSON.stringify(row)}\n`;
  return {stdout:report,[`results/${NAME}-${stamp()}.json`]:JSON.stringify(row,null,2)};
}
