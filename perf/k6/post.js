// S3 POST /api/v1/transfers load. A fresh Idempotency-Key is generated per request.
import http from 'k6/http';
import { check } from 'k6';
import { SharedArray } from 'k6/data';
import { loadOptions, loadSummary } from './lib/common.js';

const BASE_URL=__ENV.BASE_URL||'http://localhost:8083/api/v1';
const PATH=__ENV.PATH_TEMPLATE||'/transfers';
const TOKEN=__ENV.TOKEN||'';
const OK=(__ENV.OK_STATUS||'201').split(',').map(Number);
const bodyTemplate=open(`../${__ENV.BODY||'data/body.json'}`);
const ids=new SharedArray('s3-source-account-numbers',()=>open(`../${__ENV.IDS||'data/ids.txt'}`).split(/\r?\n/).map(x=>x.trim()).filter(Boolean));
function uuid(){
  const raw=Array.from({length:32},()=>Math.floor(Math.random()*16).toString(16));
  raw[12]='4'; raw[16]=['8','9','a','b'][Math.floor(Math.random()*4)];
  const s=raw.join('');
  return `${s.slice(0,8)}-${s.slice(8,12)}-${s.slice(12,16)}-${s.slice(16,20)}-${s.slice(20)}`;
}
function distinct(){
  if(ids.length<2) throw new Error('IDS must contain at least two accounts');
  const i=Math.floor(Math.random()*ids.length);
  let j=Math.floor(Math.random()*(ids.length-1)); if(j>=i) j++;
  return [ids[i],ids[j]];
}
export const options=loadOptions();
export default function(){
  const [src,dst]=distinct();
  const body=bodyTemplate.replaceAll('{id}',src).replaceAll('{id2}',dst);
  const headers={'Content-Type':'application/json','Idempotency-Key':uuid(),'X-Correlation-ID':uuid()};
  if(TOKEN) headers.Authorization=`Bearer ${TOKEN}`;
  const response=http.post(BASE_URL+PATH,body,{headers,tags:{name:'POST /api/v1/transfers'}});
  check(response,{'POST /api/v1/transfers returns created':r=>OK.includes(r.status)});
}
export function handleSummary(data){return loadSummary(data);}
