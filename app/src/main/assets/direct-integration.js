(function(){
if(!window.SirmaNative)return;
let active='',last='',importing=false,initial=true;
const panel=document.createElement('div');panel.style.cssText='position:fixed;right:12px;top:12px;z-index:99999;background:white;color:#222;border:1px solid #ddd;border-radius:16px;padding:12px;display:none;align-items:center;gap:8px';
panel.innerHTML='<div id="directRing" style="width:48px;height:48px;border-radius:50%;display:grid;place-items:center;background:conic-gradient(#5865d8 0deg,#ddd 0)"><b id="directPct" style="background:white;border-radius:50%;width:38px;height:38px;display:grid;place-items:center">…</b></div><span id="directMsg"></span><button id="directCancel">Cancel</button>';document.body.appendChild(panel);
function start(){const u=document.querySelector('#u')?.value.trim();if(!/^https?:\/\//i.test(u||''))return toast('Enter a direct chapter URL');let parsed;try{parsed=new URL(u)}catch(e){return toast('Invalid URL')}if(/^\/title\//.test(parsed.pathname))return toast('This is a series page, not a chapter. Open a chapter and paste its URL.');active=u;last='';try{SirmaNative.start(u);toast('Extraction started')}catch(e){toast('Could not start extraction')}}
document.addEventListener('click',e=>{if(e.target.id==='directGo')start()});
document.getElementById('directCancel').onclick=()=>{if(confirm('Cancel extraction?'))SirmaNative.cancel()};
async function importOne(c){
if(localStorage.getItem('oops-direct-import-'+c.id)==='1'||series.some(s=>s.ch?.some(ch=>ch.sourceUrl===c.url)))return;
const pages=[];
for(let i=0;i<c.pages.length;i++){
 const len=SirmaNative.pageLength(c.id,i),parts=[];
 for(let off=0;off<len;off+=49152){const raw=atob(SirmaNative.pageChunk(c.id,i,off));const b=new Uint8Array(raw.length);for(let j=0;j<raw.length;j++)b[j]=raw.charCodeAt(j);parts.push(b)}
 const blob=new Blob(parts,{type:'image/*'});const src=URL.createObjectURL(blob);
 try{const im=await loadImg(src);const p=mk('Page '+(i+1),src);p.w=im.naturalWidth;p.h=im.naturalHeight;pages.push(p)}catch(e){URL.revokeObjectURL(src);throw e}
}
if(!pages.length)throw Error('No pages to import');
const group={name:c.title||'Chapter',sourceUrl:c.url,pages};
const folder={name:c.title||'Imported chapter',ch:[group]};series.push(folder);sx=series.length-1;ch=folder.ch;
try{await saveWorkspace();localStorage.setItem('oops-direct-import-'+c.id,'1');home();shut();toast('Saved '+pages.length+' pages')}catch(e){series.pop();for(const p of pages)URL.revokeObjectURL(p.src);throw e}
}
async function sync(){if(importing)return;importing=true;try{const all=JSON.parse(SirmaNative.chapters());for(const c of all)await importOne(c)}catch(e){console.error(e);toast('Import failed: '+e.message)}finally{importing=false}}
window.__oopsDirectSync=sync;
setInterval(()=>{try{const s=JSON.parse(SirmaNative.status());const run=s.state==='collecting'||s.state==='downloading';if(active&&s.url===active||run){panel.style.display='flex';const p=Math.max(0,s.percent||0);document.getElementById('directRing').style.background='conic-gradient(#5865d8 '+p*3.6+'deg,#ddd 0)';document.getElementById('directPct').textContent=s.percent<0?'…':p+'%';document.getElementById('directMsg').textContent=s.message||s.state;document.getElementById('directCancel').style.display=run?'':'none';if(s.state==='saved'&&last!=='saved')sync();if(s.state==='failed'&&last!=='failed')toast(s.message||'Extraction failed');last=s.state;if(!run)setTimeout(()=>{if(last===s.state)panel.style.display='none'},3000)}}catch(e){}},500);
})();