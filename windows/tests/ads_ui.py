"""Reproduce the Windows media/width regressions offline with Chromium and Go."""
import json, os, shutil, subprocess, tempfile
from pathlib import Path
from playwright.sync_api import sync_playwright,expect
ROOT = Path(__file__).resolve().parents[1]

def test(browser, folder, video, mode):
    child=subprocess.Popen([str(folder/"media-ui"),"-test.run=^TestMediaBrowser$"],stdin=subprocess.PIPE,stdout=subprocess.PIPE,cwd=ROOT,
             env=dict(os.environ,VRAY_TEST_MEDIA_DIR=str(folder),VRAY_TEST_MEDIA_VIDEO=str(int(video))))
    page=browser.new_page(viewport={'width':1050,'height':680})
    errors=[]
    page.on('pageerror',lambda e: errors.append(str(e)))
    page.set_default_timeout(8500)
    try:
        boot=json.loads(child.stdout.readline())
        origin=boot['origin']
        snap=json.loads(boot['snapshot'])
        page.add_init_script('''
          const fixture='''+json.dumps(snap)+''';
          window.testState=fixture;
          localStorage.setItem('vv-theme','dark');
          window.go={main:{App:{Snapshot:async (rev)=>{
             const {library,...rest}=fixture;
             if(rev!==fixture.rev)rest.library=library;
             return JSON.stringify(rest)
          },OpenPromotion:async (url)=>window.clicked=url}}};
        ''')
        if mode=='manual':
            page.add_init_script('''const oldPlay=HTMLMediaElement.prototype.play;
               HTMLMediaElement.prototype.play=function(){
                if(!this.tried){this.tried=true;return Promise.reject(new DOMException('Gesture required','NotAllowedError'))}
                return oldPlay.call(this);
               };''')
        hadFallback=[]
        def route(r):
            url=r.request.url
            if url.startswith(origin+'/_campaign/'):
                hadFallback.append(url)
                if mode=='reconnect' or mode=='retry':return r.fulfill(status=502)
                return r.continue_()
            if url.startswith(origin+'/'):return r.continue_()
            if url.startswith("https://media.example/"):
                assert not any(k in r.request.headers for k in ('authorization','referer','x-vray-windows-key'))
                if mode=='native' or (mode in ('reconnect','retry') and not restored[0]):return r.abort()
                if mode=='slow' and not restored[0]:
                    import time
                    restored[0]=True
                    time.sleep(8)
                clip=url.endswith('.mp4')
                return r.fulfill(path=folder/('movie.mp4' if clip else 'photo.jpg'),content_type='video/mp4' if clip else 'image/jpeg')
            return r.abort()
        restored=[False]
        page.route("**/*",route)
        page.goto(origin+"/static/")
        page.wait_for_selector('#promos .promo')
        if mode in ('reconnect','retry'):
            page.wait_for_function("()=>campaigns.status().includes('retry-media')")
            restored[0]=True
            if mode=='reconnect':
                page.evaluate("async()=>{testState.phase='connecting';await poll();testState.phase='online';testState.name='test';await poll()}")
            else:
                page.locator('nav [data-id="logs"]').click()
                expect(page.locator('#campaignStatus')).to_contain_text('میزبان')
                page.locator('[data-action="retry-media"]').click()
        overlay=page.locator('#campaign')
        expect(overlay).to_be_visible(timeout=12000)
        if video:
            if mode=='manual':
                expect(page.locator('.play-ad')).to_be_visible()
                assert not page.evaluate('localStorage.getItem("vv-impression:startup")')
                page.locator('.play-ad').click()
            page.wait_for_function("()=>{const v=document.querySelector('#campaign video');return v && v.currentTime>0 && v.videoWidth===320}")
        else:
            assert page.locator('#campaign img').evaluate('e=>e.naturalWidth===320')
        page.wait_for_function('()=>JSON.parse(localStorage.getItem("vv-impression:startup"))?.total===1')
        assert bool(hadFallback)==(mode in ('native','reconnect','retry')),hadFallback
        page.locator('#campaign .ad-frame').click()
        page.wait_for_function("()=>window.clicked==='https://win.example/start'")
        page.locator('#campaign .between button').click()
        page.evaluate('document.fonts.ready')
        if mode!='retry':
            expect(page.locator('.promo')).to_have_count(5)
            page.wait_for_function("()=>document.querySelectorAll('.promo img:not([hidden])').length===2")
            for width in [900,1050,1440]:
                page.set_viewport_size({'width':width,'height':680})
                sizes=page.locator('.promo').evaluate_all("""all=>all.map(e=>[e.innerText,e.clientWidth,e.scrollWidth,e.clientHeight,e.scrollHeight,getComputedStyle(e).whiteSpace])""")
                assert all(x[2]<=x[1]+1 and x[4]<=x[3]+1 and x[5]=='nowrap' for x in sizes),sizes
                assert sizes[2][1]>70 and sizes[2][3]==50,sizes
                assert page.evaluate("document.getElementById('view').scrollWidth<=document.getElementById('view').clientWidth+1")
            if os.getenv('UI_CAPTURES') and mode=='native' and not video:
                page.locator('#promos').screenshot(path=str(Path(os.getenv('UI_CAPTURES'))/'buttons.png'))
        page.evaluate("async()=>{await poll(true)}")
        expect(overlay).not_to_be_visible()
        assert not errors,errors
        print("PASS", "MP4 H.264" if video else "JPEG",mode,flush=True)
    finally:
        page.close()
        child.stdin.close()
        child.wait(timeout=5)

if __name__=="__main__":
    with tempfile.TemporaryDirectory() as d,sync_playwright() as pw:
        folder=Path(d)
        subprocess.run(["go","test","-c","-o",str(folder/"media-ui")],cwd=ROOT,check=True)
        args=["ffmpeg","-v","error","-nostdin","-f","lavfi","-i","testsrc2=size=320x180:rate=15:duration=2"]
        subprocess.run(args+["-frames:v","1","-threads","1",str(folder/"photo.jpg")],check=True)
        subprocess.run(args+["-an","-c:v","libx264","-pix_fmt","yuv420p","-movflags","+faststart",str(folder/"movie.mp4")],check=True)
        browser=pw.chromium.launch(executable_path=shutil.which("chromium"))
        try:
            for v,m in [(False,"direct"),(True,"direct"),(False,"native"),(True,"native"),(True,"manual"),(True,"reconnect"),(False,"retry"),(False,"slow")]:
                test(browser,folder,v,m)
        finally:browser.close()
