function settings(){
 const c=lib.settings;
 const toggle=(id,title,sub,checked=c[id])=>`<div class="setting"><label><span>${esc(title)}<small class="block">${esc(sub)}</small></span><input id="${id}" type="checkbox" ${checked?'checked':''}></label></div>`;
 const title=(i,t)=>`<h2 class="form-head">${icon(i,20)}${t}</h2>`;
 const field=(id,label,p='',t='text')=>`<label>${esc(label)}<input type="${t}" id="${id}" autocomplete="off" dir="ltr" value="${esc(c[id])}" placeholder="${esc(p)}"></label>`;
 return `<div class="form-grid">
 <div class="card gap" id="network-settings">
 ${title('ethernet-port','شبکهٔ ویندوز')}
 <div class="grid"><label>حالت شبکه<select id="Mode">${Object.entries(modes).map(v=>option(...v,c.Mode)).join('')}</select></label>${field('Port','پورت محلی HTTP و SOCKS5','10808','number')}</div>
 <div class="help" id="modeHint"></div>
 <div id="tunOnly" hidden>${field('Exclude','برنامه‌های خارج از تونل','app.exe, other.exe')}<small>نام فایل اجرایی هر برنامه را با ویرگول جدا کنید.</small></div>
 <div>${toggle('Bypass','اتصال مستقیم به سایت‌های ایرانی','در مسیرهای Xray از دامنه و IP و در WARP از پسوند ir استفاده می‌شود.')}
 ${toggle('Fragment','تقسیم بستهٔ TLS','فقط برای کانفیگ‌های سازگار با این قابلیت در Xray.')}
 ${toggle('Reconnect','اتصال مجدد','در صورت قطع مسیر، تا سه دور مسیرهای مجاز را امتحان می‌کند.')}
 ${toggle('Tray','ادامهٔ کار در سینی سیستم','با بستن پنجره، برنامه فعال می‌ماند. برای خروج از منوی کنار ساعت استفاده کنید.')}</div></div>
 <div class="card gap" id="subscription">
 ${title('folder-sync','همگام‌سازی با پنل')}
 <label>نوع دسترسی<select id="Access">${[['personal','شخصی • مستقل از سرویس'],['service','سرویس VrayVPN • بدون ورود کلید'],['windows','پنل با کلید ویندوز (قدیمی)'],['legacy','پنل اشتراکی قدیمی']].map(v=>option(...v,lib.access)).join('')}</select></label>
 <label>نشانی HTTPS<input dir="ltr" type="password" id="URL" value="${esc(lib.access==='personal'?lib.personalURL:lib.url)}" autocomplete="off"></label>
 <div class="row">${btn('show-url','link-2','نمایش نشانی','link')}<span id="resetPanel">${btn('reset-url','rotate-cw','نشانی اصلی پنل','link')}</span></div>
 <div class="notice" id="accessInfo"><bdi id="keyHost"></bdi><span id="keyHelp"></span></div>
 <div id="serviceConsent">${toggle('Consent','با ثبت این نصب روی پنل بالا موافقم','برنامه هنگام اجرا فهرست و هر پنج دقیقه حین اتصال سرویس، اعتبار مسیر را بررسی می‌کند. اگر تأیید نشود اتصال قطع می‌شود. پنل شناسهٔ تصادفی، وضعیت، زمان ثبت، آخرین نشست و انقضا را ذخیره می‌کند. سرویس نشانی IP و مسیرهای درخواستی را می‌بیند. شناسهٔ سخت‌افزار یا نام کاربر فرستاده نمی‌شود.',false)}</div>
 ${lib.deviceID?`<div id="deviceBox" class="gap"><div><strong>${esc(deviceLabel())}</strong>${lib.expires?' • اعتبار تا '+new Date(lib.expires*1000).toLocaleDateString('fa-IR'):''}</div>
 <label>شناسهٔ نصب برای مدیر<input id="deviceID" dir="ltr" readonly value="${esc(lib.deviceID)}"></label>
 <div class="row">${btn('unregister','trash-2','حذف ثبت از پنل','border danger')}${btn('forget-device','x','فقط پاک‌کردن محلی','link')}</div></div>`:''}
 <div class="grid"><label><span id="keyLabel"></span><input dir="ltr" type="password" id="Key" maxlength="64" spellcheck="false" autocomplete="new-password" placeholder="${lib.hasKey?'••••••••••••••••':'64 hex characters'}"></label>
 <label>اپراتور<select id="ISP">${[['','همهٔ اپراتورها'],['mci','همراه اول'],['mtn','ایرانسل'],['tci','مخابرات و شاتل']].map(v=>option(...v,c.ISP)).join('')}</select></label></div>
 <div>${lib.hasKey?toggle('Forget','حذف کلید ذخیره‌شده','برای جایگزینی کافی است کلید جدید را وارد کنید.',false):''}
 ${toggle('Usage','ارسال گزارش مصرف به پنل','هنگام همگام‌سازی، حجم و تعداد اتصال برای شناسهٔ کانفیگ ارسال می‌شود. خاموش کردن این گزینه صف آمار را پاک می‌کند.')}
 <div id="installOption">${toggle('ShareInstall','شمارش این نصب در آمار پنل','همراه گزارش مصرف، یک شناسهٔ تصادفی ویژهٔ همین اشتراک می‌فرستد. با خاموش کردن این گزینه، شناسه فراموش می‌شود.')}</div></div>
 ${lib.emptyMessage?`<div id="emptyPanel" class="notice" role="status">${esc(lib.emptyMessage)}</div>`:''}
 <div class="row">${btn('save-sync','refresh-cw','ذخیره و دریافت سرورها','soft')}</div>
 </div>
 <div class="card gap" id="warp-settings"><div class="between">${title('cloud','WARP و MASQUE')}<span class="badge">${!lib.warp.Enabled?'غیرفعال در پنل':lib.registered?'دستگاه ثبت شده':'نیاز به ثبت دستگاه'}</span></div>
 <div class="grid">${field('SNI','نام سرور TLS در MASQUE',lib.warp.masque_sni||'consumer-masque.cloudflareclient.com')}${field('Endpoint','میزبان و پورت اختیاری',lib.warp.Endpoint||'IP:port')}</div>
 <p class="help">با خالی‌گذاشتن فیلدها از تنظیمات پنل یا پیش‌فرض هسته استفاده می‌شود. کلید دستگاه WARP مستقل از کلید پنل است.</p>
 ${toggle('H2','فقط HTTP/2','در حالت خودکار ابتدا HTTP/3 و در صورت نیاز HTTP/2 امتحان می‌شود. روش موفق برای اتصال بعدی در اولویت است.')}
 <div class="row" id="reg-box">${lib.registered?btn('forget-warp','trash-2','حذف پروفایل محلی','border danger'):btn('register','cloud','ثبت دستگاه','soft')}</div>
 </div>
 <div class="actions savebar"><span class="help">${lib.admin?'اجرای دارای دسترسی مدیر':'اجرای عادی'}</span><div class="spacer"></div>${btn('reload','rotate-cw','انصراف')}<button id="save" class="primary" data-action="save">${icon('check')}ذخیرهٔ تنظیمات</button></div></div>`
}
const primaryURL='https://arrow-api.aliamoouu.workers.dev/api/v1/configs';
function deviceLabel(){
 return ({new:'آمادهٔ ثبت',registered:'ثبت شده',active:'فعال',unknown:'اعتبار نامعتبر',revoked:'دسترسی لغو شد',expired:'اعتبار پایان یافت',pending:'در انتظار تأیید مدیر'})[lib.deviceState]||'ثبت دستگاه'
}
function selectAccess(mode){
 el('Access').value=mode;
 el('URL').value=mode==='personal'?lib.personalURL:mode==='service'?lib.serviceURL:mode===lib.access?lib.url:primaryURL;
 el('Key').value='';el('Consent').checked=false;
 el('Usage').checked=mode===lib.access&&lib.settings.Usage;
 el('ShareInstall').checked=el('Usage').checked&&lib.settings.ShareInstall;
 el('ISP').value=mode===lib.access?lib.settings.ISP:'';
 accessHint()
}
function accessHint(){
 const mode=el('Access').value,privatePanel=mode==='windows',service=mode==='service',personal=mode==='personal',url=el('URL').value.trim();
 const same=lib.access===mode&&lib.url===url;
 el('Key').closest('label').hidden=service;
 el('ISP').closest('label').hidden=personal;
 el('serviceConsent').hidden=!service||lib.access==='service';
 if(el('deviceBox'))el('deviceBox').hidden=!service;
 if(el('emptyPanel'))el('emptyPanel').hidden=!same;
 el('resetPanel').hidden=personal||service&&!!lib.deviceID;
 el('URL').readOnly=service&&!!lib.deviceID;
 el('Usage').closest('.setting').hidden=personal;
 if(el('Forget'))el('Forget').closest('.setting').hidden=service||!same;
 el('keyLabel').textContent=privatePanel?'کلید اختصاصی ویندوز':'کلید رمزگشایی محلی (اختیاری)';
 el('Key').placeholder=lib.hasKey&&same?'••••••••••••••••':'64 hex characters';
 let host='';
 try{const u=new URL(url);if(u.protocol==='https:')host=u.host}catch{}
 el('keyHost').textContent=personal?'':host||'نشانی معتبر لازم است';
 el('keyHelp').textContent=service?'جزئیات اتصال هنگام تست و اتصال دریافت می‌شود. انتخاب هوشمند تا پنج مسیر را می‌سنجد. رسانهٔ تبلیغات ممکن است از میزبان دیگری دریافت شود که نشانی IP شما را می‌بیند. در حالت شخصی، تبلیغات و همگام‌سازی سرویس متوقف می‌شوند.':personal?
 'برای سرورهای محلی نشانی را خالی بگذارید. اشتراک شخصی فقط با درخواست شما دریافت می‌شود. ثبت دستگاه و گزارش مصرف خاموش است.':privatePanel?
 'کلید ۶۴ کاراکتری را از بخش کلیدهای ویندوز پنل بگیرید. این کلید فقط به نشانی بالا ارسال می‌شود. کلید اندروید را وارد نکنید.':
 'این حالت برای پنل قبلی و منابع جایگزین آن است. کلید این بخش فقط روی دستگاه استفاده می‌شود.';
 el('installOption').hidden=personal||!el('Usage').checked;
}
function modeHint(){
 if(!el('Mode'))return;
 const mode=el('Mode').value
 el('modeHint').textContent=({local:'فقط پورت محلی باز می‌شود. پروکسی برنامه‌ها را جداگانه تنظیم کنید.',system:'برنامه‌هایی که از پروکسی ویندوز استفاده می‌کنند از این مسیر عبور می‌کنند. تنظیمات قبلی پس از قطع اتصال بازمی‌گردد.',tun:'ترافیک از رابط مجازی عبور می‌کند. شبکهٔ محلی مستقیم است. '+(lib.admin?'دسترسی مدیر فعال است.':'برای اتصال برنامه را با Run as administrator اجرا کنید.')})[mode]
 el('tunOnly').hidden=mode!=='tun'
}
function add(){
 show('add','افزودن سرور',`<label>کانفیگ یا فهرست اشتراک<textarea id="raw" dir="ltr" rows="5" spellcheck="false" placeholder="vless://…&#10;vmess://…&#10;ss://…"></textarea></label>
 <div class="row">${btn('paste','clipboard-paste','چسباندن','border')}${btn('file','file-up','انتخاب فایل','border')}</div>
 <p class="help">لینک‌های هر سرور را در خط جداگانه وارد کنید. JSON، WireGuard و اشتراک Base64 هم قابل ورود هستند.</p>
 <div class="actions">${btn('subscription','folder-sync','تنظیم اشتراک آنلاین','link')}<div class="spacer"></div>${btn('import','plus','افزودن','primary')}</div>`);
 el('raw').focus()
}
function regions(){
 const c=new Map();
 for(const n of nodes)if(!n.Hops)c.set(n.Country,(c.get(n.Country)||0)+1)
 if(!c.size)return needsSetup()?settingsAt('subscription'):add()
 const groups=availableModes().map(m=>`<button class="chosen" data-action="select" data-id="mode:${esc(m.Slug)}"><span class="tile mode-symbol">${esc(m.Icon)}</span><span class="ell">${esc(m.Title)}</span><div class="spacer"></div><small>${num(nodes.filter(n=>inMode(n,m.Slug)).length)} سرور</small>${icon('chevron-left')}</button>`).join('');
 show('regions','مناطق و حالت‌ها',`<div class="list">${groups?'<h3 class="pool-heading">حالت‌ها</h3>'+groups:''}<h3 class="pool-heading">کشورها</h3>${[...c].map(([cc,n])=>`<button class="chosen" data-action="select" data-id="region:${esc(cc)}">${flag(cc)}${esc(country(cc))}<div class="spacer"></div><small>${num(n)} سرور</small>${icon('chevron-left')}</button>`).join('')}</div>`)
}
function chainDialog(id=''){
 const singles=nodes.filter(n=>n.Eligible)
 if(singles.length<2)return show('short','ساخت زنجیره',empty('دو سرور سازگار لازم است','سرورهای JSON و زنجیره‌های دیگر قابل استفاده به‌عنوان مرحله نیستند.','add','افزودن سرور','route'))
 const node=map.get(id)||lib.broken?.find(n=>n.ID===id)
 chainEdit={id,name:node?.Name||'',hops:node?.Hops.map(h=>map.get(h)?.Eligible?h:'')||['','']}
 show('chain',id?'ویرایش زنجیره':'زنجیرهٔ جدید',`<label>نام مسیر<input id="chainName" maxlength="60" placeholder="نام دلخواه" value="${esc(chainEdit.name)}"></label><p class="help">اولین مرحله مبدأ و آخرین مرحله مقصد است.</p><div id="steps"></div><div class="between">${btn('step','plus','مرحلهٔ جدید','soft')}${btn('chain-save','check','ذخیرهٔ زنجیره','primary')}</div>`)
 steps()
}
function steps(){
 const list=chainEdit.hops
 el('steps').innerHTML=list.map((id,i)=>`<div class="item"><span class="badge">${num(i+1)}</span><select data-step="${i}" aria-label="مرحله ${i+1}">${option('','انتخاب سرور',id)}${nodes.filter(n=>n.Eligible).map(n=>option(n.ID,n.Name+' · '+n.Protocol,id)).join('')}</select>${i>0?ib('move','arrow-up','انتقال به بالا',i):''}${list.length>2?ib('drop','x','حذف مرحله',i):''}</div>`).join('')
 $('[data-action="step"]').disabled=list.length>=5
}
function consent(){
 show('tos','فعال‌سازی WARP',`<p>با تأیید شما، هستهٔ Usque یک دستگاه جدید در سرویس WARP کلادفلر ثبت می‌کند. پروفایل دستگاه با حساب ویندوز شما رمزگذاری می‌شود.</p>${btn('terms','arrow-up-right','مطالعهٔ شرایط Cloudflare','link')}<label class="row"><input type="checkbox" id="accept" class="narrow">شرایط سرویس را می‌پذیرم.</label><div class="actions">${btn('close','x','انصراف')}${btn('agree','check','ثبت دستگاه','primary')}</div>`)
}
function settingsAt(id){
 close();navigate('settings');requestAnimationFrame(()=>{el(id)?.scrollIntoView({block:'start'});if(id==='subscription')el('Access')?.focus({preventScroll:true})})
}
async function save(sync=false){
 const config={...lib.settings}
 for(const k of Object.keys(config)){const f=el(k);if(f)config[k]=f.type==='checkbox'?f.checked:f.type==='number'?Number(f.value):f.value.trim()}
 const url=el('URL').value.trim()
 const access=el('Access').value,windows=access==='windows',key=access==='service'?'':el('Key').value.trim(),forget=access===lib.access&&!!el('Forget')?.checked;
 if(access==='service'&&lib.access!=='service'&&!el('Consent').checked)return toast('برای فعال‌سازی، رضایت ثبت دستگاه را علامت بزنید.')
 if(access==='personal'&&!url&&sync)sync=false;
 config.ShareInstall=config.Usage&&config.ShareInstall;
 const changeSource=url!==lib.url||access!==lib.access;
 if(sync&&windows&&!key&&(forget||changeSource||!lib.hasKey))return toast('کلید ویندوز این دستگاه را وارد کنید.');
 if(key&&!/^[a-f0-9]{64}$/i.test(key))return toast('کلید باید ۶۴ نویسه از صفر تا ۹ و A تا F باشد.');
 if((changeSource||forget||key)&&lib.updated&&!confirm('فهرست فعال تغییر می‌کند و صف آمار قبلی پاک می‌شود. کلید قدیمی پنل را پیش از تغییر نگه دارید. ادامه می‌دهید؟'))return
 const refreshService=access==='service'&&(changeSource||config.ISP!==lib.settings.ISP);
 const refreshPanel=windows&&!forget&&(!!key||(!changeSource&&lib.hasKey&&config.ISP!==lib.settings.ISP));
 await api.Save(JSON.stringify({Config:config,URL:url,Key:key,Forget:forget,Windows:windows,Access:access,Consent:el("Consent").checked}))
 el('Key').value='';
  await poll(true);toast('تنظیمات ذخیره شد')
 if(sync||refreshPanel||refreshService){navigate('home');await api.Sync()}
}
async function action(a,id){
 if(active()&&!['power','test','sync','theme','nav','close','reload','network','terms','show-url','more','reset','retry-media'].includes(a))return toast('ابتدا اتصال یا عملیات جاری را متوقف کنید.')
 switch(a){
 case 'nav':close();navigate(id);break
 case 'reload':render();break
 case 'retry-media':campaigns.retry();break
 case 'theme':mem.set('theme',document.documentElement.classList.toggle('dark')?'dark':'light');shell();break
 case 'close':close();break
 case 'network':settingsAt('network-settings');break
 case 'subscription':settingsAt('subscription');if(needsSetup())selectAccess('service');break
 case 'unregister':case 'forget-device':
 if(confirm(a==='unregister'?'درخواست حذف شناسه و اعتبار به پنل فرستاده شود؟ اشتراک شخصی باقی می‌ماند.':'اعتبار فقط از این رایانه پاک می‌شود. رکورد پنل باقی می‌ماند و حذف آن به مدیر نیاز خواهد داشت. ادامه می‌دهید؟')){
 await api.Unregister(a==='forget-device');navigate('home')
 }break
 case 'show-url':el('URL').type=el('URL').type==='text'?'password':'text';break
 case 'reset-url':el('URL').value=primaryURL;el('Consent').checked=false;el('Key').value='';accessHint();break
 case 'add':add();break
 case 'paste':{
  const v=await window.runtime.ClipboardGetText();el('raw').value+=(el('raw').value?'\n':'')+v;break
 }
 case 'file':{const v=await api.PickFile();if(v)el('raw').value=v;break}
 case 'import':{
  const submit=$('[data-action="import"]');
  if(submit.disabled)return;
  submit.disabled=true;
  try {
  const text=el('raw').value.trim();
  if(/^https:\/\/\S+$/i.test(text)){settingsAt('subscription');selectAccess('personal');el('URL').value=text;accessHint();return}
  await api.Import(text,'');close();query='';filter='all';sort='default';limit=60;await poll(true);navigate('servers');toast('کانفیگ‌ها اضافه شدند.');break
  } finally {submit.disabled=false}
 }
 case 'save':case 'save-sync':await save(a==='save-sync');break
 case 'sync':
 if(s.phase==='sync'){await api.Stop();break}
 if(needsSetup())return action('subscription')
 
 await api.Sync();break
 case 'mode':
 if(id==='region')return regions()
 if(id==='manual'){navigate('servers');return}
 if(id==='warp'&&!lib.warp.Enabled)return toast('WARP در پنل غیرفعال است.')
 choose(id);break
 case 'choose':if(kind()==='warp')settingsAt('warp-settings');else if(kind()==='region')regions();else if(!nodes.length)needsSetup()?settingsAt('subscription'):add();else navigate('servers');break
 case 'select':choose(id);break
 case 'quick':choose('quick:'+id);toast('هاپ سریع انتخاب شد. برای اتصال دکمهٔ روشن را بزنید.');break
 case 'power':
 if(active()){await api.Stop();break}
 if(selection==='warp'&&!lib.registered)return consent()
 if(selection!=='warp'&&!nodes.length){if(needsSetup())return action('subscription');if(lib.panel){await api.Sync();break}return add()}
 await api.Connect(selection);break
 case 'test':case 'test-one':{
 if(active()){if(s.phase==='testing')await api.Stop();else toast('برای تست گروهی ابتدا اتصال را قطع کنید.');break}
 if(selection==='warp'&&page==='home'){if(!lib.registered)return consent();await api.Measure(['warp']);break}
 if(page==='home'&&selection.startsWith('quick:')){await api.Measure([selection]);break}
 const ids=a==='test-one'?[id]:page==='servers'?matching().map(n=>n.ID):selected()?[selection]:nodes.filter(n=>!n.Hops&&isPoolMember(n)).map(n=>n.ID);
 if(lib.access==='service'&&ids.length>5){ids.length=5;toast('پنج مسیر اول تست می‌شوند.')}
 if(!ids.length)return nodes.length?toast('سروری برای تست وجود ندارد.'):needsSetup()?settingsAt('subscription'):add();
 await api.Measure(ids);break
 }
 case 'more':limit+=60;refreshList();break
 case 'reset':query='';filter='all';sort='default';render();break
 case 'star':await api.Star(id);break
 case 'rename':show('rename','تغییر نام سرور',`<label>نام نمایشی<input id="localName" value="${esc((map.get(id)||lib.broken?.find(n=>n.ID===id))?.Name)}" maxlength="80"></label><div class="actions">${btn('rename-save','check','ذخیره','primary',id)}</div>`);el('localName').select();break
 case 'rename-save':await api.Rename(id,el('localName').value);close();break
 case 'remove':show('remove','حذف مسیر',`<p>«${esc((map.get(id)||lib.broken?.find(n=>n.ID===id))?.Name)}» از این دستگاه حذف شود؟</p><div class="actions">${btn('close','x','انصراف')}${btn('delete','trash-2','حذف','danger border',id)}</div>`);break
 case 'delete':await api.Remove(id);close();break
 case 'edit-chain':chainDialog(id);break
 case 'step':if(chainEdit.hops.length<5)chainEdit.hops.push('');steps();break
 case 'drop':chainEdit.hops.splice(Number(id),1);steps();break
 case 'move':{const h=chainEdit.hops,i=Number(id);[h[i],h[i-1]]=[h[i-1],h[i]];steps();break}
 case 'chain-save':await api.Chain(chainEdit.id,el('chainName').value,chainEdit.hops);close();toast('زنجیره ذخیره شد.');break
 case 'register':consent();break
 case 'terms':await api.Terms();break
 case 'agree':if(!el('accept').checked)return toast('پذیرش شرایط برای ثبت دستگاه لازم است.');close();navigate('home');await api.RegisterWarp();break
 case 'forget-warp':show('forget','حذف پروفایل',`<p>فقط اطلاعات محلی دستگاه حذف می‌شود. ثبت دستگاه در Cloudflare باقی می‌ماند.</p>${btn('forget-confirm','trash-2','حذف پروفایل محلی','danger border')}`);break
 case 'forget-confirm':await api.ForgetWarp();close();break
 }
 await poll()
}
let polling=Promise.resolve(), lastSyncSeq=null, pollTimer
function poll(force=false){
 clearTimeout(pollTimer);
 polling=polling.then(async()=>{
 const next=JSON.parse(await api.Snapshot(force?-1:s.rev)),changed=!!next.library;
 lastPhase=s.phase;s=next;
 if(changed){
  lib=next.library;nodes=lib.nodes||[];map=new Map(nodes.map(n=>[n.ID,n]));
  if(filter.startsWith('mode:')&&!availableModes().some(x=>filter==='mode:'+x.Slug))filter='all';
  if(!['auto','warp'].includes(selection)&&!(selection.startsWith('mode:')&&availableModes().some(x=>selection==='mode:'+x.Slug))&&!map.has(selection)&&!(selection.startsWith('quick:')&&map.has(selection.slice(6)))&&!(selection.startsWith('region:')&&nodes.some(n=>n.Country===selection.slice(7))))selection='auto';
  if(selection==='warp'&&!lib.warp.Enabled)selection='auto'
 }
 const now=Date.now();
 if(online()&&now-lastTime>=750){const seconds=lastTime?(now-lastTime)/1000:1;rates.push([Math.max(0,s.down-lastDown)/seconds,Math.max(0,s.up-lastUp)/seconds]);rates=rates.slice(-48);lastTime=now;lastUp=s.up;lastDown=s.down}
 if(!online()){rates=[];lastTime=lastUp=lastDown=0}
 if(changed){const pos=el('view').scrollTop;render();el('view').scrollTop=pos}
 else if(page==='logs'&&s.phase!==lastPhase)render()
 else if(page==='servers'&&lastPhase==='testing'&&s.phase==='idle'){refreshList();update()}
 else update()
 if(lastPhase!==s.phase)campaigns.resume();
 // A fast sync can begin and end between two snapshots. Notify once per
 // committed feed, never for cancellation, profile deletion or a stale timestamp.
 if(lastSyncSeq===null)lastSyncSeq=lib.syncSeq;
 if(s.phase==='idle'&&lastSyncSeq!==lib.syncSeq){
  lastSyncSeq=lib.syncSeq;
  if(!s.error&&lib.updated){
   if(lib.remoteCount>0)toast(num(lib.remoteCount)+' سرور دریافت شد.')
   else if(page!=='home'&&page!=='servers')toast(lib.emptyMessage)
  }
 }
 if(s.phase==='idle'&&lastPhase!=='idle'){
 if(s.error&&page!=='home')toast(s.error);
 if(!s.error&&lastPhase==='register'&&lib.registered){choose('warp');toast('پروفایل WARP آماده است. برای اتصال کلیک کنید.')}
 if(!s.error&&lastPhase==='testing')toast('تست پینگ تمام شد.')
 }
 }).catch(e=>{console.error(e);toast('خواندن وضعیت برنامه ممکن نشد.')});
 // Schedule from completion so slow calls never build a backlog.
 const current=polling;
 return current.finally(()=>{
  if(polling!==current)return;
  const delay=document.hidden?3500:['connecting','stopping'].includes(s.phase)?100:s.phase==='idle'?1750:s.phase==='online'?1000:400;
  pollTimer=setTimeout(()=>poll(),delay)
 })
}
document.addEventListener('click',e=>{const b=e.target.closest('button[data-action]');if(!b)return;action(b.dataset.action,b.dataset.id||'').catch(err=>toast(String(err?.message||err)))});
document.addEventListener('input',e=>{if(e.target.id==='URL'){el('Key').value='';el('Consent').checked=false;accessHint()}if(e.target.id==='query'){query=e.target.value;limit=60;refreshList();update()}});
document.addEventListener('change',e=>{
 const f=e.target
 if(f.id==='filter'||f.id==='sort'){filter=el('filter').value;sort=el('sort').value;limit=60;refreshList();update()}
 if(f.dataset.step!==undefined)chainEdit.hops[Number(f.dataset.step)]=f.value
 if(f.id==='Mode')modeHint()
 if(f.id==='Access')selectAccess(f.value)
 if(f.id==='Usage'){if(!f.checked)el('ShareInstall').checked=false;accessHint()}
});
document.addEventListener('keydown',e=>{if(e.ctrlKey&&e.key.toLowerCase()==='f'&&!modal.open){e.preventDefault();navigate('servers');el('query').focus()}});
window.addEventListener('load',async()=>{
 document.documentElement.classList.toggle('dark',mem.get('theme')==='dark');
 api=window.go?.main?.App
 if(!api){toast('برنامه را از فایل VrayVPN.exe اجرا کنید.');return}
 await poll(true);
 document.addEventListener('visibilitychange',()=>{if(!document.hidden)poll().then(campaigns.resume);else campaigns.resume()})
});
modal.addEventListener('cancel',()=>{modal.replaceChildren();dialogKind=''})

modal.addEventListener('close',()=>{if(lib)campaigns.resume()});
