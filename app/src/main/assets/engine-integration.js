let oopsTimer=null;
const OOPS_BUSY=['discovering','loading','downloading','verifying','saving'];
const oopsStatus=()=>JSON.parse(OopsEngine.getStatus());
function oopsMessage(s){
  if(s.state==='partial_failure')return `${s.pagesDone} of ${s.pagesTotal} pages downloaded. Tap ↻ to retry the failed pages.`;
  if(s.state==='cancelled')return 'CANCELLED';
  const d=s.errorDetail,e=s.error||'',c=d&&d.code;
  const kind=c===401||c===403||/cloudflare|captcha|login/.test(e)?'ACCESS_DENIED':c===404?'NOT_FOUND':c===429?'RATE_LIMITED':
    /incomplete_timeout|TimeoutException/.test(e)?'PAGE_DISCOVERY_TIMEOUT':/no_pages|no_chapters/.test(e)?'NO_PAGES_FOUND':
    /bad_image|verify_failed/.test(e)?'IMAGE_INVALID':/storage|ENOSPC/.test(e)?'STORAGE_ERROR':/network|resolve host|timeout/i.test(e)?'NETWORK_UNAVAILABLE':'FAILED';
  return kind+': '+e+(d?` (${d.source}, page ${d.page})`:'');
}
function oopsCircle(){
  let el=document.getElementById('oopsProgress');
  if(!el){el=document.createElement('button');el.id='oopsProgress';
    el.style.cssText='position:fixed;right:14px;bottom:90px;z-index:9999;width:76px;height:76px;border-radius:50%;border:0;padding:5px;font:inherit';
    el.innerHTML='<span style="display:flex;width:100%;height:100%;border-radius:50%;background:#111;color:#fff;align-items:center;justify-content:center;white-space:pre;font-size:11px;text-align:center"></span>';
    document.body.appendChild(el)}
  return el;
}
function oopsDraw(s,label){const el=oopsCircle();el.style.background=`conic-gradient(#4caf50 ${(s.percent||0)*3.6}deg,#555 0)`;el.firstChild.textContent=label;return el}
function oopsDone(){clearInterval(oopsTimer);oopsTimer=null;localStorage.removeItem('oopsJob');document.getElementById('oopsProgress')?.remove()}
function oopsStart(job){return job.single?OopsEngine.startChapter(job.u):OopsEngine.startRange(job.u,job.from,job.to)}
function oopsExtract(single=false){
  const u=$('#u').value.trim(),from=Number($('#a').value),to=Number($('#b').value);
  if(!/^https?:\/\//i.test(u)||(!single&&!(from>=0&&to>=from)))return toast('Enter a valid URL and range');
  const folder=target==='folder'?series.findIndex(s=>s.ch===ch):-1;
  if(target==='folder'&&folder<0)return toast('Destination unavailable');
  const job={u,from,to,single,folder,name:folder<0?'':series[folder].name};
  if(!oopsStart(job))return toast('Extractor is busy or input is invalid');
  localStorage.setItem('oopsJob',JSON.stringify(job));shut();oopsWatch(job);
}
async function oopsImport(job){
  let i=job.folder>=0&&series[job.folder]?.name===job.name?job.folder:-1;
  const have=new Set((i<0?[]:series[i].ch).map(g=>g.eid)),groups=[];
  const list=JSON.parse(OopsEngine.getCompletedChapters()).filter(c=>job.single?c.url===job.u:c.series===job.u&&c.number>=job.from&&c.number<=job.to);
  if(!list.length)throw Error('No completed chapters');
  for(const c of list){
    if(have.has(c.id))continue;
    const pages=[];
    for(let n=0;n<c.pageCount;n++){const blob=await(await fetch(OopsEngine.readPage(c.id,n))).blob(),url=URL.createObjectURL(blob),im=await loadImg(url),p=mk('Page '+(n+1),url);p.w=im.naturalWidth;p.h=im.naturalHeight;pages.push(p)}
    groups.push({eid:c.id,name:c.title||'Chapter '+c.number,pages});
  }
  if(i<0){series.push({name:job.u.split('/').filter(Boolean).pop(),ch:groups});home()}
  else{series[i].ch.push(...groups);sx=i;ch=series[i].ch;chap();go('chap')}
  await saveWorkspace();toast('Imported '+groups.length+' chapters');
}
function oopsWatch(job){
  clearInterval(oopsTimer);let working=false;
  oopsTimer=setInterval(async()=>{
    if(working)return;const s=oopsStatus();
    if(OOPS_BUSY.includes(s.state)){
      const known=s.pagesTotal>0;
      oopsDraw(s,(known?`${s.percent??0}%\n${s.pagesDone}/${s.pagesTotal}`:'Finding\npages…')+'\n✕').onclick=()=>OopsEngine.cancel();return}
    if(s.state==='completed'){working=true;try{await oopsImport(job);oopsDone()}catch(e){console.error(e);toast(e.message);oopsDone()}return}
    clearInterval(oopsTimer);
    if(s.state==='cancelled'){toast('Cancelled');return oopsDone()}
    if(s.state!=='idle')toast(oopsMessage(s));
    oopsDraw(s,'↻\nRetry').onclick=()=>{if(oopsStart(job))oopsWatch(job);else toast('Extractor is busy')};
  },300);
}
window.oopsReady?.then(()=>{const j=localStorage.getItem('oopsJob');if(j)oopsWatch(JSON.parse(j))});
