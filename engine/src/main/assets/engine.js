(()=>{
const wait=ms=>new Promise(r=>setTimeout(r,ms));
const BAD=/(^|[\s_-])(ads?|banner|related|recommend\w*|sidebar|comments?|logo|avatar|cover|thumb\w*)([\s_-]|$)/i;
const bad=e=>{for(;e&&e!==document.body;e=e.parentElement)if(/^(HEADER|FOOTER|NAV|ASIDE)$/.test(e.tagName)||BAD.test((e.getAttribute('class')||'')+' '+e.id))return true;return false};
const abs=u=>{try{const x=new URL(u,document.baseURI);return /^https?:$/.test(x.protocol)?x.href:null}catch(e){return null}};
const guard=()=>{const t=(document.title+' '+(document.body.innerText||'').slice(0,500)).toLowerCase();
 if(/just a moment|checking your browser/.test(t)||document.querySelector('#challenge-form'))throw 'cloudflare';
 if(document.querySelector('.g-recaptcha,.h-captcha,iframe[src*=captcha]'))throw 'captcha';
 if(document.querySelector('input[type=password]'))throw 'login_required'};
const largest=s=>(s||'').split(',').map(p=>p.trim().split(/\s+/)).filter(p=>p[0]).sort((a,b)=>parseFloat(b[1]||0)-parseFloat(a[1]||0))[0]?.[0];
const valid=u=>{const a=u&&abs(u);return a&&!/placeholder|spinner|loading\.(gif|png|svg)|pixel\.gif/i.test(a)?a:null};
const source=i=>{for(const u of [largest(i.getAttribute('data-srcset')),i.dataset.src,i.dataset.lazySrc,i.dataset.original,largest(i.getAttribute('srcset')),i.currentSrc,i.getAttribute('src')]){const a=valid(u);if(a)return a}return null};
function merge(list,now){let at=0;now.forEach((u,k)=>{const i=list.indexOf(u);if(i>=0){at=i+1;return}
 const next=now.slice(k+1).find(x=>list.includes(x));if(k===0&&next)at=list.indexOf(next);list.splice(at++,0,u)})}
async function walk(step,o){let stable=0,sig='';scrollTo(0,0);const t0=Date.now();
 while(Date.now()-t0<(o.maxMs||120000)){guard();const s=step();
  const end=innerHeight+scrollY>=document.documentElement.scrollHeight-4;
  const now=s+':'+document.documentElement.scrollHeight;
  stable=end&&now===sig?stable+1:0;sig=now;if(stable>=(o.stable||8))return true;
  scrollBy(0,innerHeight*0.6);await wait(o.delay||300)}
 return false}
async function read(o={}){const list=[],pending=new Set();let changed=Date.now();
 const observer=new MutationObserver(records=>{if(records.some(r=>r.type==='childList'&&r.addedNodes.length||r.type==='attributes'&&r.target.tagName==='IMG'))changed=Date.now()});
 observer.observe(document.documentElement,{subtree:true,childList:true,attributes:true,attributeFilter:['src','srcset','data-src','data-srcset','data-lazy-src','data-original']});
 try{
 const ended=await walk(()=>{const now=[];
  document.querySelectorAll('img').forEach(i=>{if(bad(i))return;const u=source(i);
   const real=u&&!/placeholder|spinner|loading\.(gif|png|svg)/i.test(u);
   if(!real){if(i.isConnected)pending.add(i);return}
   if(i.closest("a[href]")&&i.naturalWidth<300||i.complete&&i.naturalWidth>0&&i.naturalWidth<=2){pending.delete(i);return}
   pending.delete(i);if(!now.includes(u))now.push(u)});
  for(const i of pending)if(!i.isConnected)pending.delete(i);
  merge(list,now);return list.length+'/'+pending.size+'/'+(Date.now()-changed<1800?'busy':'quiet')},Object.assign({delay:250,stable:4,maxMs:120000},o));
 if(document.querySelector('main canvas,#reader canvas'))throw 'unsupported_canvas';
 if(!ended)throw 'incomplete_timeout: discovered='+list.length+', pending='+pending.size;
 if(pending.size)throw 'incomplete_unresolved_images: discovered='+list.length+', pending='+pending.size;
 if(!list.length)throw 'no_pages';
 return {pages:list}}finally{observer.disconnect()}}
const num=(t,u)=>{let m=t.match(/(?:chapter|ch\.?|episode|ep\.?|الفصل|فصل)\s*#?\s*(\d+(?:\.\d+)?)/i)||decodeURIComponent(u).match(/(?:chapter|ch|episode)[-_/]?(\d+(?:\.\d+)?)(?=$|[-_/?])/i);return m?parseFloat(m[1]):null};
async function index(o={}){const found=new Map();
 const ended=await walk(()=>{document.querySelectorAll('a[href]').forEach(a=>{if(bad(a))return;const u=abs(a.getAttribute('href'));
   if(!u||new URL(u).origin!==location.origin)return;const t=a.textContent.replace(/\s+/g,' ').trim();
   if(/^(first|last|latest|start|continue|read (first|last))/i.test(t))return;
   const n=num(t,u);if(n!==null&&!found.has(n))found.set(n,{number:n,title:t||'Chapter '+n,url:u.split('#')[0]})});
  const more=[...document.querySelectorAll('button')].find(b=>!b.disabled&&/^(load more|show more|show all|عرض المزيد)/i.test(b.textContent.trim()));
  if(more)more.click();return found.size},o);
 if(!ended)throw 'incomplete_timeout';
 const next=[...new Set([...document.querySelectorAll('a[rel=next],.pagination a[href]')].map(a=>abs(a.getAttribute('href'))).filter(u=>u&&new URL(u).origin===location.origin))];
 return {next,title:(document.querySelector('h1')?.textContent||document.title).trim(),chapters:[...found.values()].sort((a,b)=>a.number-b.number)}}
window.OopsX={read,index,run(name,id){this[name]().then(r=>OopsCallback.done(id,JSON.stringify(r)),e=>OopsCallback.done(id,JSON.stringify({error:String(e)})))}};
})();
