let oopsTimer=null;
function oopsExtract(single=false){
  const u=$('#u').value.trim(),from=Number($('#a').value),to=Number($('#b').value),btn=$('#go');
  const busy=s=>['discovering','loading','downloading','verifying','saving'].includes(s);
  if(oopsTimer&&busy(JSON.parse(OopsEngine.getStatus()).state))return OopsEngine.cancel();
  if(!/^https?:\/\//i.test(u)||(!single&&!(from>=0&&to>=from)))return toast('Enter a valid URL and range');
  const dest=target,into=target==='folder'?ch:null;
  const started=single?OopsEngine.startChapter(u):OopsEngine.startRange(u,from,to);
  if(!started)return toast('Extractor is busy or input is invalid');
  clearInterval(oopsTimer);
  oopsTimer=setInterval(async()=>{
    const s=JSON.parse(OopsEngine.getStatus()),b=document.querySelector('#go');
    if(busy(s.state)){if(b)b.textContent=`${s.state} ${s.percent==null?'…':s.percent+'%'} · ch ${s.chaptersDone}/${s.chaptersTotal} · p ${s.pagesDone}/${s.pagesTotal} ✕`;return}
    clearInterval(oopsTimer);oopsTimer=null;if(b)b.textContent='Fetch range';
    if(s.state!=='completed'){const d=s.errorDetail;toast(s.state==='failed'?s.error+(d?` (${d.source}, ch ${d.chapter??'-'}, page ${d.page})`:''):s.state);return}
    try{
      const groups=[];
      for(const c of JSON.parse(OopsEngine.getCompletedChapters()).filter(c=>c.series===u&&(single||(c.number>=from&&c.number<=to)))){
        const pages=[];
        for(let i=0;i<c.pageCount;i++){const data=OopsEngine.readPage(c.id,i),blob=await(await fetch(data)).blob(),url=URL.createObjectURL(blob),im=await loadImg(url),p=mk('Page '+(i+1),url);p.w=im.naturalWidth;p.h=im.naturalHeight;pages.push(p)}
        groups.push({name:c.title||'Chapter '+c.number,pages});
      }
      if(!groups.length)throw Error('No completed chapters');
      if(dest==='folder'){if(!into)throw Error('Destination unavailable');into.push(...groups);chap();go('chap')}else{series.push({name:u.split('/').filter(Boolean).pop(),ch:groups});home()}
      shut();await saveWorkspace();toast('Imported '+groups.length+' chapters');
    }catch(e){console.error(e);toast(e.message||'Import failed')}
  },500);
  btn.textContent='discovering …';
}
