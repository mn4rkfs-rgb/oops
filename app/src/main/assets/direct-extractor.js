(async function(){
const sleep=ms=>new Promise(r=>setTimeout(r,ms)), seen=new Map(), start=Date.now();
const junk=/placeholder|spinner|avatar|favicon|logo|banner|advert|\.svg(?:\?|$)/i;
function blocked(){const t=((document.title||'')+' '+(document.body?.innerText||'').slice(0,800)).toLowerCase();return /just a moment|checking your browser|verify you are human|attention required|sign in to continue|login to continue/.test(t)||!!document.querySelector('#challenge-form,.cf-browser-verification,iframe[src*="captcha"],input[type=password]')}
function source(el){for(const k of ['currentSrc','data-src','data-original','data-lazy-src','data-image-src','src']){const v=el[k]||el.getAttribute(k);if(v&&!v.startsWith('data:')&&!junk.test(v)){try{const u=new URL(v,location.href);if(u.protocol==='https:'||u.protocol==='http:')return u.href}catch(e){}}}return null}
function collect(){let n=0;for(const img of document.images){const u=source(img);if(!u)continue;const w=img.naturalWidth||Number(img.getAttribute('width'))||0,h=img.naturalHeight||Number(img.getAttribute('height'))||0;if(w&&w<250||h&&h<250)continue;const r=img.getBoundingClientRect();if(!seen.has(u)){seen.set(u,{url:u,y:r.top+window.scrollY,order:n});}n++}return n}
function scrollers(){return [...document.querySelectorAll('main,article,[class*=reader],[class*=chapter],div')].filter(e=>e.clientHeight>100&&e.scrollHeight>e.clientHeight+100&&/auto|scroll/.test(getComputedStyle(e).overflowY))}
try{
while(Date.now()-start<15000){if(blocked())throw Error('Page requires access or verification');if(collect()>0)break;await sleep(400)}
if(!seen.size)throw Error('No readable chapter images found');
let stable=0,last=-1,steps=0;
while(steps++<400&&Date.now()-start<150000){
if(blocked())throw Error('Page requires access or verification');
collect();const root=document.scrollingElement||document.documentElement;
const nested=scrollers();const before=[root.scrollTop,...nested.map(e=>e.scrollTop)].join(',');
root.scrollTop=Math.min(root.scrollHeight,root.scrollTop+Math.max(350,innerHeight*.72));
for(const e of nested)e.scrollTop=Math.min(e.scrollHeight,e.scrollTop+Math.max(300,e.clientHeight*.72));
window.dispatchEvent(new Event('scroll'));await sleep(500);collect();
const after=[root.scrollTop,...nested.map(e=>e.scrollTop)].join(',');
const pending=[...document.images].some(i=>!i.complete&&source(i));
stable=(before===after&&seen.size===last&&!pending)?stable+1:0;last=seen.size;
if(stable>=5)break;
}
if(stable<5)throw Error('Reader did not reach a stable end; retry');
const images=[...seen.values()].sort((a,b)=>a.y-b.y||a.order-b.order).map(x=>x.url);
SirmaDirect.onResult(JSON.stringify({title:document.title,images}));
}catch(e){SirmaDirect.onResult(JSON.stringify({error:String(e.message||e)}))}
})();