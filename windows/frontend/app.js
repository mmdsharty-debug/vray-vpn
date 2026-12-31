'use strict';
const $=s=>document.querySelector(s), $$=s=>Array.from(document.querySelectorAll(s));
const el=id=>document.getElementById(id);
const esc=s=>String(s??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const icon=(name,size=19)=>`<svg aria-hidden="true" width="${size}" height="${size}" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.85" stroke-linecap="round" stroke-linejoin="round">${glyphs[name]||''}</svg>`;
const num=n=>Number(n).toLocaleString('fa-IR');
const btn=(a,ic,title,cls='',id='')=>`<button type="button" class="${cls}" data-action="${a}" data-id="${esc(id)}">${icon(ic)}${esc(title)}</button>`;
const ib=(a,ic,title,id='',cls='')=>`<button type="button" class="icon ${cls}" data-action="${a}" data-id="${esc(id)}" aria-label="${esc(title)}" title="${esc(title)}">${icon(ic,18)}</button>`;
const pages={home:['house','اتصال'],servers:['server','سرورها'],chains:['git-fork','زنجیره‌ها'],settings:['settings-2','تنظیمات'],logs:['activity','گزارش‌ها']};
const modes={system:'پروکسی سیستم',tun:'تونل TUN',local:'پروکسی محلی'};
const activities={idle:'قطع است',testing:'سنجش تأخیر',sync:'دریافت سرورها',register:'ثبت دستگاه',connecting:'در حال اتصال',online:'متصل است',stopping:'در حال توقف'};
const countries=new Intl.DisplayNames(['fa'],{type:'region'});
function country(code){try{return code&&countries.of(code)||'سایر'}catch{return 'سایر'}}
const mem={get:k=>localStorage.getItem('vv-'+k)||'',set:(k,v)=>localStorage.setItem('vv-'+k,v)};
let s={phase:'idle',rev:-1},lib,nodes=[],map=new Map(),api,page='home',lastPhase='',selection=mem.get('selected')||'auto',timer,dialogKind='',query='',filter='all',sort='default',chainEdit=null;
let rates=[],lastTime=0,lastUp=0,lastDown=0;
const modal=el('modal');
const active=()=>s.phase!=='idle';
const online=()=>s.phase==='online';
const selected=()=>map.get(selection);
const stamp=t=>t?new Date(t*1000).toLocaleString('fa-IR',{month:'short',day:'numeric',hour:'2-digit',minute:'2-digit'}):'هنوز دریافت نشده';
const duration=()=>{const t=s.since?Math.max(0,Math.floor(Date.now()/1000)-s.since):0;return [Math.floor(t/3600),Math.floor(t/60)%60,t%60].map(n=>String(n).padStart(2,'0')).join(':')};
function bytes(x){let v=Math.max(0,x||0),i=0;while(v>=1024&&i<4){i++;v/=1024}return v.toFixed(i&&v<100?1:0)+' '+['B','KB','MB','GB','TB'][i]}
function flag(cc,ic='globe'){
 if(!/^[A-Z]{2}$/.test(cc))return `<span class="tile">${icon(ic,23)}</span>`;
 return `<span class="flag"><img alt="${esc(cc)}" src="flags/flag_${cc.toLowerCase()}.png"></span>`;
}
document.addEventListener('error',e=>{if(e.target.tagName==='IMG'&&e.target.closest('.flag'))e.target.parentElement.innerHTML=icon('globe')},true);
function toast(t){
 if(modal.open){const r=el('hint');r.textContent=t;r.hidden=false;return}
 const b=el('toast');b.textContent=t;b.hidden=false;clearTimeout(timer);timer=setTimeout(()=>b.hidden=true,4400);
}
function close(){if(modal.open)modal.close();modal.replaceChildren();dialogKind=''}
function show(kind,title,html){
 dialogKind=kind;
 modal.innerHTML=`<div class="between section-title"><h2>${esc(title)}</h2>${ib('close','x','بستن')}</div><div class="gap">${html}<p class="notice error" id="hint" role="alert" hidden></p></div>`;
 if(!modal.open)modal.showModal();modal.scrollTop=0;
}
function choose(id){
 if(active())return toast('برای تغییر مسیر، ابتدا عملیات فعلی را متوقف کنید.');
 selection=id;mem.set('selected',id);close();navigate('home')
}
function navigate(next){page=next;render();el('view').scrollTop=0}
function shell(){
 el('theme').innerHTML=icon(document.documentElement.classList.contains('dark')?'sun':'moon');
 el('theme').title='تغییر پوسته';el('theme').ariaLabel='تغییر پوسته';
 el('nav').innerHTML=Object.entries(pages).map(([id,[i,t]])=>`<button data-action="nav" data-id="${id}" class="${page===id?'on':''}">${icon(i,20)}${t}${id==='servers'?'<em>'+num(nodes.filter(n=>!n.Hops).length)+'</em>':''}</button>`).join('');
 el('title').textContent=pages[page][1];
 el('sync').innerHTML=icon('refresh-cw',17)+'<span></span>';
 el('add').innerHTML=icon('plus',18)+'افزودن';
 el('network').innerHTML=icon(lib.settings.Mode==='tun'?'shield':'monitor',17)+modes[lib.settings.Mode]+icon('chevron-left',15);
}
function render(){
 if(!lib)return;
 shell();
 el('view').innerHTML='<div class="page">'+({home,servers,chains,settings,logs}[page])()+'</div>';
 if(page==='home')el('art').innerHTML=terrain();
 campaigns.render();
 if(page==='servers')refreshList();
 if(page==='settings'){modeHint();accessHint()}
 update();
}
function terrain(){
 let paths='';
 for(let i=0;i<38;i++){
 const y=55+i*5.7,k=i/38;
 paths+=`<path d="M-20 ${y} C 120 ${y+36},195 ${260-105*k},346 ${245+50*k} S 595 ${335-82*k},760 ${207+48*k} S 948 ${43+150*k},1030 ${62+205*k}" stroke-width="${0.8+k*.45}" opacity="${.17+.48*k}"/>`;
 }
 return `<defs><linearGradient id="wave"><stop stop-color="#ffab61"/><stop offset=".29" stop-color="#fd6b32" stop-opacity=".67"/><stop offset=".53" stop-color="#c75a66" stop-opacity=".12"/><stop offset=".78" stop-color="#ff6d33" stop-opacity=".67"/><stop offset="1" stop-color="#ffc16e"/></linearGradient></defs><g stroke="url(#wave)" fill="none">${paths}</g>`
}
function kind(){
 if(selection==='auto'||selection==='warp')return selection
 if(selection.startsWith('region:')||selection.startsWith('mode:'))return 'region'
 return 'manual'
}
const needsSetup=()=>lib.access==='personal'&&!lib.personalURL||lib.access==='windows'&&!lib.hasKey;
const inMode=(n,id)=>!n.Hops&&n.Modes?.includes(id);
const availableModes=()=>lib.modes.filter(m=>nodes.some(n=>inMode(n,m.Slug)));
const isPoolMember=n=>selection.startsWith('mode:')?inMode(n,selection.slice(5)):kind()==='region'?n.Country===selection.slice(7):n.Smart;
function label(){
 const n=selected(),x=map.get(selection.slice(6));
 if(selection==='warp')return ['WARP','MASQUE · '+(lib.settings.H2?'HTTP/2':'خودکار'),'','cloud'];
 if(selection.startsWith('quick:')&&x)return ['هاپ سریع • '+x.Name,'مبدأ هوشمند، مقصد انتخابی',x.Country,'git-fork'];
 if(selection.startsWith('mode:')){
  const m=lib.modes.find(x=>x.Slug===selection.slice(5));
  return [(m?.Icon||'')+' '+(m?.Title||''),'اولین مسیر پاسخ‌گو در این حالت','','layers']
 }
 if(kind()==='region'){const cc=selection.slice(7);return [country(cc),'اولین مسیر پاسخ‌گو در منطقه',cc,'earth']}
 if(n)return [n.Name,n.Hops?num(n.Hops.length)+' مرحله • '+n.Protocol:n.Protocol+' · '+country(n.Country),n.Country,'server'];
 return ['انتخاب هوشمند',nodes.length?'اولین مسیر پاسخ‌گو با اولویت پینگ بهتر':needsSetup()?'سرویس یا سرور شخصی را انتخاب کنید':lib.panel?'دریافت خودکار سرورها از پنل':'برای شروع یک کانفیگ اضافه کنید','','zap']
}
function pingText(p){return p>0?p+' ms':p<0?'Timeout':'—'}
function home(){
 const [name,sub,cc,ic]=label();
 return `${needsSetup()&&!nodes.length&&selection!=='warp'?`<div class="enroll between">
 <span class="tile">${icon('shield',23)}</span><div class="col"><h3>شروع اتصال</h3><span class="help">سرویس را بدون ورود کلید فعال کنید یا از «افزودن» سرور شخصی بسازید.</span></div>
 <div class="spacer"></div>${btn('subscription','log-in','انتخاب سرویس','soft')}</div>`:''}
 <div id="issue" class="notice error" role="alert" hidden></div>
 <div class="hero" id="hero">
 <svg class="art" id="art" viewBox="0 0 1000 330" preserveAspectRatio="none" aria-hidden="true"></svg>
 <div class="hero-top"><span class="row">${icon('clock-3',17)}<bdi class="timer" id="duration">00:00:00</bdi></span><bdi class="protocol" id="proto">${esc(selected()?.Protocol||({auto:'SMART',warp:'MASQUE',region:'REGION',manual:'QUICK HOP'})[kind()])}</bdi></div>
 <div class="hero-center"><div class="ring"><button data-action="power" id="power" aria-label="اتصال">${icon('power',56)}</button></div><strong id="status"></strong><span id="detail" class="hint ell"></span></div>
 <div class="hero-base"><span class="row hero-name">${icon('route',17)}<bdi id="active" class="ell">${esc(name)}</bdi></span><span class="row" dir="ltr">${icon('signal',17)}<bdi id="latency">—</bdi></span></div>
 </div>
 <div id="promos"></div>
 <div class="modes">${[['auto','zap','هوشمند'],['region','earth','مناطق و حالت‌ها'],['manual','server','دستی'],['warp','cloud','WARP']].map(([m,i,t])=>btn('mode',i,t,kind()===m?'on':'',m)).join('')}</div>
 <div class="grid">
 <div class="card choice"><div class="between"><h3>مسیر اتصال</h3>${btn('test','gauge','تست پینگ','link')}</div>
 <button class="chosen" data-action="choose">${flag(cc,ic)}<span class="col"><bdi class="ell">${esc(name)}</bdi><small class="ell">${esc(sub)}</small></span><span class="spacer"></span>${icon('chevron-left',17)}</button>
 <div class="sub"><span>${esc(lib.source||"آخرین همگام‌سازی")}</span><b>${stamp(lib.updated)}</b></div></div>
 <div class="card speed"><div class="between"><h3>ترافیک این اتصال</h3><span class="sub" id="total" dir="ltr">0 B</span></div>
 <div class="grid">
 <div><span class="tile">${icon('arrow-down',19)}</span><small>دانلود</small><bdi id="rx">0 B/s</bdi></div>
 <div><span class="tile purple">${icon('arrow-up',19)}</span><small>آپلود</small><bdi id="tx">0 B/s</bdi></div></div>
 <svg id="graph" viewBox="0 0 400 56" preserveAspectRatio="none" aria-label="نمودار ترافیک"></svg></div>
 </div>
 
 <div class="footnote">${lib.settings.Mode==='local'?'پروکسی محلی را در برنامهٔ مورد نظر روی ':lib.settings.Mode==='system'?'پروکسی سیستم · ': 'رابط مجازی VrayVPN · '}<bdi class="selectable">127.0.0.1:${lib.settings.Port}</bdi>${lib.settings.Mode==='local'?' تنظیم کنید.':''}</div>`
}
function graph(){
 const data=rates.slice(-48);while(data.length<48)data.unshift([0,0]);
 const peak=Math.max(1,...data.flat());
 const line=(i,y)=>data.map((r,j)=>(j?'L':'M')+(j*400/47).toFixed(1)+' '+(y-r[i]*42/peak).toFixed(1)).join(' ');
 el('graph').innerHTML=`<defs><linearGradient x1="0" x2="0" y1="0" y2="1" id="fill"><stop stop-color="#ef7228" stop-opacity=".32"/><stop offset="1" stop-color="#ef7228" stop-opacity=".01"/></linearGradient></defs><path d="M0 10H400M0 29H400M0 48H400" stroke="var(--line)" stroke-dasharray="4 5"/><path d="${line(0,47)} L400 56H0Z" fill="url(#fill)"/><path d="${line(1,51)}" fill="none" stroke="var(--plum)" stroke-width="1.7"/><path d="${line(0,47)}" fill="none" stroke="var(--accent)" stroke-width="2"/>`
}
function currentPing(){
 if(online())return s.pings[s.id];
 if(selected()||selection==='warp')return s.pings[selection];
 const values=selection.startsWith('quick:')?Object.entries(s.pings).filter(([id])=>id.startsWith('quick:')&&id.endsWith(':'+selection.slice(6))).map(x=>x[1]):nodes.filter(n=>!n.Hops&&isPoolMember(n)).map(n=>s.pings[n.ID]);
 const delays=values.filter(x=>x>0);
 return delays.length?Math.min(...delays):values.length&&values.every(x=>x<0)?-1:0;
}
function update(){
 el('sync').disabled=active()&&s.phase!=='sync';el('sync').classList.toggle('spin',s.phase==='sync');
 el('sync').querySelector('span').textContent=s.phase==='sync'?'توقف دریافت':'همگام‌سازی';
 el('add').disabled=active();
 if(el('liveUp')){el('liveUp').textContent=bytes(lib.totalUp+s.up);el('liveDown').textContent=bytes(lib.totalDown+s.down)}
 for(const b of $$('[data-action="save-sync"],[data-action="subscription"]'))b.disabled=active();
 
 if(page==='home'){
  const wait=active()&&!online();
  el('hero').className='hero '+(online()?'online':wait?'waiting':'');
  el('duration').textContent=duration();
  el('status').textContent=activities[s.phase];el('power').ariaLabel=active()?'قطع یا توقف':'اتصال';
  el('detail').textContent=online()?'برای قطع اتصال کلیک کنید':wait?s.detail||'برای لغو کلیک کنید':needsSetup()&&!nodes.length&&selection!=='warp'?'برای انتخاب سرویس کلیک کنید':'برای اتصال کلیک کنید';
  el('active').textContent=online()?s.name:label()[0];
  el('latency').textContent=pingText(currentPing());
  const issue=s.error||(!active()&&lib.emptyMessage)||'';
  el('issue').hidden=!issue;el('issue').textContent=issue;
  el('issue').classList.toggle('error',!!s.error);
  el('rx').textContent=bytes(rates.at(-1)?.[0])+'/s';el('tx').textContent=bytes(rates.at(-1)?.[1])+'/s';el('total').textContent=bytes(s.down+s.up);
  graph()
 }
 if(el('testAll')){el('testAll').textContent=s.phase==='testing'?'توقف تست '+s.detail:'تست پینگ';el('testAll').disabled=active()&&s.phase!=='testing'}
 for(const row of $$('.ping')){
 const p=s.pings[row.dataset.id];row.textContent=pingText(p);row.className='ping '+(p>0?'ok':p<0?'danger':'')
 }
 if(el('save'))el('save').disabled=active();
 if(el('reg-box'))$('#reg-box button').disabled=active()||!lib.warp.Enabled&&!lib.registered;
}
function serverItem(n){
 const id=esc(n.ID),fav=lib.stars?.[n.ID];
 const route=n.Hops?.map((x,i)=>{
  const hop=map.get(x),cc=hop?.Country;
  const symbol=n.Flags?.[i]||(/^[A-Z]{2}$/.test(cc)?String.fromCodePoint(...[...cc].map(x=>x.charCodeAt(0)+127397)):'');
  return [symbol,hop?.Name||'ناموجود'].filter(Boolean).join(' ')
 }).join(' ← ');
 return `<div class="item"><button class="select" data-action="select" data-id="${id}">${flag(n.Country,n.Hops?'git-fork':'globe')}<span class="col"><bdi class="ell">${esc(n.Name)}</bdi><span class="sub ell">${esc(route||[n.Protocol,country(n.Country),n.Local?'محلی':n.GroupName||'اشتراک'].join(' · '))}</span></span>${selection===n.ID?icon('check'):''}</button>
 <span data-id="${id}" class="ping">${pingText(s.pings[n.ID])}</span>
 <div class="actions">${ib('test-one','gauge','تست این مسیر',n.ID)}
 ${n.Eligible?ib('quick','git-branch','هاپ سریع به این مقصد',n.ID):''}
 ${ib('star','star','علاقه‌مندی',n.ID,fav?'active':'')}
 ${n.Local&&!n.Hops?ib('rename','pencil','تغییر نام',n.ID):''}
 ${n.Local&&n.Hops?ib('edit-chain','pencil','ویرایش',n.ID):''}
 ${n.Local?ib('remove','trash-2','حذف',n.ID):''}</div></div>`
}
function empty(text,detail,action,title,ic='server'){
 return `<div class="empty"><span class="tile">${icon(ic,31)}</span><h2>${esc(text)}</h2><p>${esc(detail)}</p>${btn(action,'plus',title,'primary')}</div>`
}
const option=(v,t,sel)=>`<option value="${esc(v)}" ${String(v)===String(sel)?'selected':''}>${esc(t)}</option>`;
function servers(){
 return `<div class="row tools"><div class="field">${icon('search')}<input id="query" placeholder="جست‌وجوی نام، کشور یا پروتکل" value="${esc(query)}"></div>
 <select id="filter" aria-label="فیلتر">${[['all','همهٔ سرورها'],['stars','علاقه‌مندی‌ها'],['local','محلی'],['remote','اشتراک'],['alive','پاسخ‌گو']].map(v=>option(...v,filter)).join('')}${availableModes().map(m=>option('mode:'+m.Slug,m.Icon+' '+m.Title,filter)).join('')}</select>
 <select id="sort" aria-label="مرتب‌سازی">${[['default','اولویت'],['delay','کمترین تأخیر'],['name','نام']].map(v=>option(...v,sort)).join('')}</select>
 <button class="soft" data-action="test" id="testAll">تست پینگ</button></div>
 ${lib.emptyMessage&&nodes.length?`<div class="notice" role="status">${esc(lib.emptyMessage)}</div>`:''}
 <div class="card list" id="results"></div>`
}
function matching(){
 const filtered=nodes.filter(n=>!n.Hops&&[n.Name,n.Protocol,n.Country,country(n.Country),n.GroupName].join(' ').toLowerCase().includes(query.trim().toLowerCase())&&(filter.startsWith('mode:')?inMode(n,filter.slice(5)):({all:true,stars:lib.stars?.[n.ID],local:n.Local,remote:!n.Local,alive:s.pings[n.ID]>0})[filter]));
 if(sort==='name')filtered.sort((a,b)=>a.Name.localeCompare(b.Name,'fa'));
 if(sort==='delay')filtered.sort((a,b)=>(s.pings[a.ID]>0?s.pings[a.ID]:1e9)-(s.pings[b.ID]>0?s.pings[b.ID]:1e9));
 return filtered
}
let limit=60;
function refreshList(){
 const f=matching();
 el('results').innerHTML=f.length?f.slice(0,limit).map(serverItem).join('')+(f.length>limit?btn('more','chevron-down','نمایش بیشتر • '+num(f.length-limit),'link'):''):nodes.length?empty('نتیجه‌ای نیست','جست‌وجو یا فیلتر را تغییر دهید.','reset','پاک‌کردن فیلترها'):needsSetup()?empty('شروع اتصال',s.error||'سرویس را فعال کنید یا سرور شخصی اضافه کنید.','subscription','انتخاب سرویس','key-round'):lib.panel?empty('فهرست سرورهای پنل',s.error||lib.emptyMessage||'برای دریافت فهرست، همگام‌سازی را بزنید.','sync','دریافت دوباره'):empty('هنوز سروری ندارید','فایل یا لینک کانفیگ را وارد کنید.','add','افزودن سرور')
}
function chains(){
 const list=nodes.filter(n=>n.Hops);
 const broken=(lib.broken||[]).map(n=>`<div class="item"><span class="tile">${icon('circle-alert')}</span><span class="col"><bdi class="ell">${esc(n.Name)}</bdi><small>یک یا چند مرحله موجود نیست. مسیر را ویرایش یا حذف کنید.</small></span><div class="spacer"></div>${ib('edit-chain','pencil','ویرایش',n.ID)}${ib('remove','trash-2','حذف',n.ID)}</div>`).join('');
 return `<div class="between"><div><h2>مسیرهای چندمرحله‌ای</h2><p class="help">اتصال به ترتیب از مبدأ تا مقصد، با دو تا پنج سرور</p></div>${btn('edit-chain','plus','زنجیرهٔ جدید','primary')}</div>
 <div class="card list">${broken}${list.length||broken?list.map(serverItem).join(''):empty('زنجیره‌ای ثبت نشده','دو سرور یا بیشتر وارد کنید، سپس مسیر خود را بسازید.','edit-chain','ساخت زنجیره','route')}</div>
 <div class="card"><h3>هاپ سریع</h3><p class="help">در فهرست سرورها، روی نماد شاخه در کنار مقصد بزنید. برنامه از میان سرورهای مجاز، مبدأ را بر اساس تأخیر انتخاب می‌کند.</p>${btn('nav','server','انتخاب مقصد','link','servers')}</div>`
}
function logs(){
 const rows=(s.events||[]).map(x=>`<div class="log"><time>${esc(x.slice(0,8))}</time>${esc(x.slice(8))}</div>`).join('')
 return `<div class="grid"><div class="card"><div class="row">${icon('arrow-down')} دانلود کل</div><h1><bdi id="liveDown">${bytes(lib.totalDown+s.down)}</bdi></h1></div><div class="card"><div class="row">${icon('arrow-up')} آپلود کل</div><h1><bdi id="liveUp">${bytes(lib.totalUp+s.up)}</bdi></h1></div></div>
 ${campaigns.status()}
 <div class="card"><div class="between section-title"><h2>رویدادهای این اجرا</h2>${btn('reload','refresh-cw','تازه‌سازی','link')}</div>${rows||'<p class="help">هنوز رویدادی ثبت نشده است.</p>'}</div>
 <div class="help">حجم‌ها از شمارندهٔ هستهٔ شبکه خوانده می‌شوند و تقریبی‌اند. ${lib.settings.Usage?'گزارش در انتظار ارسال: '+num(lib.pending):'گزارش مصرف به پنل ارسال نمی‌شود.'}</div>`
}
