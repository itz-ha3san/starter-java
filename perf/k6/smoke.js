// CI regression smoke: 5 RPS for 30 seconds; not an NFR acceptance benchmark.
import http from 'k6/http';
import { check } from 'k6';
import { SharedArray } from 'k6/data';
const BASE_URL=__ENV.BASE_URL||'http://app:8083/api/v1';
const RATE=Number(__ENV.RATE||5), DURATION=__ENV.DURATION||'30s', P95_MS=Number(__ENV.P95_MS||2400);
const TOKEN=__ENV.TOKEN||'s11-ci-stub-token';
const bodyTemplate=open(`../${__ENV.BODY||'data/body.json'}`);
const ids=new SharedArray('ci-account-numbers',()=>open(`../${__ENV.IDS||'data/ids-ci.txt'}`).split(/\r?\n/).map(x=>x.trim()).filter(Boolean));
function uuid(){
  const raw=Array.from({length:32},()=>Math.floor(Math.random()*16).toString(16));
  raw[12]='4'; raw[16]=['8','9','a','b'][Math.floor(Math.random()*4)];
  const s=raw.join('');
  return `${s.slice(0,8)}-${s.slice(8,12)}-${s.slice(12,16)}-${s.slice(16,20)}-${s.slice(20)}`;
}
function pair(){
  if(ids.length<2) throw new Error('CI seed must contain at least two account numbers');
  const i=Math.floor(Math.random()*ids.length); let j=Math.floor(Math.random()*(ids.length-1)); if(j>=i)j++;
  return [ids[i],ids[j]];
}
export const options={
  scenarios:{post_smoke:{executor:'constant-arrival-rate',rate:RATE,timeUnit:'1s',duration:DURATION,preAllocatedVUs:5,maxVUs:30}},
  thresholds:{http_req_duration:[`p(95)<${P95_MS}`],http_req_failed:['rate<0.01'],checks:['rate>0.99'],dropped_iterations:['count<1']},
  summaryTrendStats:['avg','p(50)','p(95)','p(99)','max'],
};
export default function(){
  const [src,dst]=pair(), body=bodyTemplate.replaceAll('{id}',src).replaceAll('{id2}',dst);
  const response=http.post(`${BASE_URL}${__ENV.PATH_TEMPLATE||'/transfers'}`,body,{
    headers:{'Content-Type':'application/json',Authorization:`Bearer ${TOKEN}`,'Idempotency-Key':uuid(),'X-Correlation-ID':uuid()},
    tags:{name:'POST /api/v1/transfers'},
  });
  check(response,{'created':r=>r.status===201});
}
export function handleSummary(data){
  const summary={name:'perf-smoke',rate_rps:RATE,duration:DURATION,
    p95_ms:data.metrics.http_req_duration?.values['p(95)']??null,
    error_rate:data.metrics.http_req_failed?.values.rate??null,
    dropped_iterations:data.metrics.dropped_iterations?.values.count??0,
    checks_pass_rate:data.metrics.checks?.values.rate??null};
  const stamp=new Date().toISOString().replace(/[:.]/g,'-');
  return {stdout:`PERF_SMOKE ${JSON.stringify(summary)}\n`,[`results/perf-smoke-${stamp}.json`]:JSON.stringify(summary,null,2)};
}
