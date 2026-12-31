"""Run from the source directory on Linux. Native Go state, no internet."""

import json, os, shutil, subprocess, tempfile
from pathlib import Path
from playwright.sync_api import sync_playwright, expect

ROOT = Path(__file__).resolve().parents[1]


def test(width, height, exe, browser, panel=False):
    video = width==900 and not panel and shutil.which("ffmpeg") is not None
    clip=Path(exe).with_name("start.webm")
    if video:
        subprocess.run(["ffmpeg","-v","error","-y","-f","lavfi","-i","color=size=128x80:color=teal:duration=2","-c:v","libvpx","-an",str(clip)],check=True)
    child = subprocess.Popen(
        [exe, "-test.run=^TestUIBridge$"],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        text=True,
        env={**os.environ, "VRAY_TEST_AD_VIDEO":str(int(video)), "VRAY_TEST_UI": "1", "VRAY_TEST_PANEL": str(int(panel))},
    )

    def call(method, args):
        child.stdin.write(json.dumps({"method": method, "args": args}) + "\n")
        child.stdin.flush()
        return json.loads(child.stdout.readline())

    p = browser.new_page(viewport={"width": width, "height": height})
    p.set_default_timeout(3700)
    errors = []
    p.on("pageerror", lambda err: errors.append(str(err)))
    p.expose_function("pipe", call)
    p.add_init_script(
        """window.go={main:{App:new Proxy({},{get:(target,k)=>async(...args)=>{const r=await pipe(k,args); if(r.error) throw r.error; return r.result;}})}};"""
    )

    def route(r):
        if r.request.url.startswith("https://media.example/"):
            if any(k in r.request.headers for k in ("authorization","x-vray-windows-key","referer")):
                errors.append("unexpected header in media request")
        if r.request.url=="https://media.example/start.webm" and video:
            return r.fulfill(path=clip,content_type='video/webm')
        if r.request.url=="https://media.example/art.png":
            return r.fulfill(path=ROOT/"frontend/icon.png")
        if not r.request.url.startswith("http://app.test/"):
            return r.abort()
        f = ROOT / "frontend" / (r.request.url[16:] or "index.html")
        if not f.is_file():
            return r.fulfill(status=404)
        return r.fulfill(path=f)

    p.route("**/*", route)
    try:
        p.goto("http://app.test/")

        def shot(name):
            if os.getenv("UI_CAPTURES"):
                p.screenshot(
                    path=str(Path(os.getenv("UI_CAPTURES")) / f"{name}-{width}.png")
                )

        def btn(name, n=0):
            return p.locator('[data-action="' + name + '"]').nth(n)

        def nav(page):
            p.locator('nav [data-id="' + page + '"]').click()

        def layout():
            assert p.evaluate(
                "document.body.scrollWidth <= innerWidth && document.querySelector('#view').scrollWidth <= document.querySelector('#view').clientWidth + 2"
            )

        expect(p.locator("#status")).to_have_text("قطع است")
        p.evaluate("document.fonts.ready")
        if panel:
            expect(p.locator("#campaign")).to_be_visible()
            expect(p.locator(".promo")).to_have_count(2)
            expect(p.locator(".promo").first).to_have_text("تازه‌های سرویس")
            p.locator("#campaign button").last.click()
            expect(p.locator("#modal")).to_contain_text("به پنل متصل شدید")
            btn("close").first.click()
            expect(p.locator("#modal")).not_to_be_visible()
            expect(p.locator(".choice")).to_contain_text("گیت‌هاب")
            p.locator(".promo").first.click()
            layout()
            shot("panel")
            nav("servers")
            expect(p.locator(".item")).to_have_count(3)
            nav("home")
            expect(p.locator(".promo")).to_have_count(2)
            expect(p.locator("#campaign")).not_to_be_visible()
            p.reload()
            expect(p.locator(".promo")).to_have_count(1)
            expect(p.locator(".promo").first).to_have_text("پشتیبانی آنلاین")
            expect(p.locator("#campaign")).not_to_be_visible()
            expect(p.locator("#modal")).not_to_be_visible()
            assert not errors,errors
            print("PASS panel",width,"startup, notice, promo, caps, API fallback")
            return
        shot("home")
        layout()
        btn("add").click()
        p.locator("#raw").fill(
            "socks://127.0.0.1:38000#Berlin\nsocks://127.0.0.1:39000#London\nvless://11111111-1111-4111-8111-111111111111@demo.example:443#Paris"
        )
        btn("import").click()
        expect(p.locator(".item")).to_have_count(3)
        layout()
        shot("servers")
        btn("rename").click()
        p.locator("#localName").fill("Berlin local")
        btn("rename-save").click()
        expect(p.locator(".item").first).to_contain_text("Berlin local")
        btn("star").click()
        expect(p.locator(".item .active")).to_have_count(1)
        p.locator("#filter").select_option("stars")
        expect(p.locator(".item")).to_have_count(1)
        p.locator("#filter").select_option("all")
        p.locator("#query").fill("paris")
        expect(p.locator(".item")).to_have_count(1)
        btn("quick").click()
        expect(p.locator("#active")).to_contain_text("Paris")
        nav("chains")
        btn("edit-chain").click()
        p.locator("#chainName").fill("مسیر آزمایشی")
        p.locator('[data-step="0"]').select_option(index=1)
        p.locator('[data-step="1"]').select_option(index=2)
        btn("chain-save").click()
        expect(p.locator(".item")).to_have_count(1)
        layout()
        btn("select").click()
        expect(p.locator("#active")).to_have_text("مسیر آزمایشی")
        btn("theme").click()
        shot("dark")
        nav("settings")
        p.locator("#Mode").select_option("tun")
        expect(p.locator("#Exclude")).to_be_visible()
        p.locator("#SNI").fill("https://invalid.example")
        btn("save").click()
        expect(p.locator("#toast")).to_contain_text("پورت")
        p.locator("#SNI").fill("example.org")
        p.locator("#Mode").select_option("local")
        btn("save").click()
        expect(p.locator("#network")).to_contain_text("محلی")
        expect(p.locator("#SNI")).to_have_value("example.org")
        nav("settings")
        layout()
        shot("settings")
        nav("logs")
        layout()
        nav("home")
        p.locator('[data-id="warp"]').click()
        btn("power").click()
        btn("agree").click()
        expect(p.locator("#hint")).to_be_visible()
        btn("close").click()
        nav("home")
        btn("sync").click()
        expect(p.locator("#Access")).to_have_value("service")
        expect(p.locator("#Key")).not_to_be_visible()
        expect(p.locator("#Consent")).not_to_be_checked()
        btn("save-sync").click()
        expect(p.locator("#toast")).to_contain_text("رضایت")
        layout()
        shot("service")
        p.locator("#Consent").check()
        btn("save-sync").click()
        expect(p.locator(".choice")).to_contain_text("سرویس ویندوز")
        expect(p.locator("#issue")).to_contain_text("پنل هیچ سروری نفرستاد")
        expect(p.locator("#toast")).not_to_contain_text("سرورها به‌روز شدند")
        layout()
        shot("empty-catalog")
        nav("servers")
        expect(p.locator("#view .notice")).to_contain_text("مسیرهای مجاز")
        nav("home")
        btn("sync").click()
        expect(p.locator("#toast")).to_contain_text("۱ سرور دریافت شد")
        expect(p.locator("#issue")).not_to_be_visible()
        expect(p.locator("#campaign")).to_be_visible()
        expect(p.locator("#campaign video" if video else "#campaign img")).to_be_visible()
        expect(p.locator("#campaign")).not_to_contain_text("ثانیه")
        expect(p.locator(".promo")).to_have_count(2)
        expect(p.locator(".promo").first).to_have_text("ویندوز")
        expect(p.locator(".promo").last).to_have_text("مشترک")
        p.locator("#campaign button").last.click()
        p.locator(".promo").first.click()
        expect(p.locator("#campaign")).not_to_be_visible()
        layout()
        print("PASS service ads",width,"video" if video else "image", "targeting and click")
        nav("servers")
        p.locator("#query").fill("")
        p.locator("#filter").select_option("remote")
        expect(p.locator(".item")).to_have_count(1)
        p.locator("#filter").select_option("all")
        nav("settings")
        expect(p.locator("#deviceID")).to_be_visible()
        assert len(p.locator("#deviceID").input_value())==36
        assert "c"*64 not in p.content()
        layout()
        shot("active-device")
        p.once("dialog",lambda d: d.accept())
        btn("unregister").click()
        expect(p.locator(".promo")).to_have_count(0)
        expect(p.locator("#status")).to_have_text("قطع است")
        btn("sync").click()
        expect(p.locator("#deviceID")).not_to_be_visible()
        p.locator("#Access").select_option("windows")
        expect(p.locator("#Key")).to_be_visible()
        p.locator("#Key").fill("invalid")
        btn("save-sync").click()
        expect(p.locator("#toast")).to_contain_text("۶۴")
        p.locator("#Key").fill("0123456789abcdef"*4)
        p.locator("#ISP").select_option("mci")
        layout()
        shot("access")
        btn("save-sync").click()
        expect(p.locator(".choice")).to_contain_text("پنل ویندوز")
        nav("settings")
        expect(p.locator("#Key")).to_have_value("")
        assert "0123456789abcdef" not in p.content()
        nav("home")
        p.locator('.modes [data-id="region"]').click()
        expect(p.locator('[data-id="mode:cinema"]')).to_contain_text("۲ سرور")
        shot("modes")
        p.locator('[data-id="mode:cinema"]').click()
        expect(p.locator("#active")).to_contain_text("سینما")
        nav("servers")
        p.locator("#query").fill("")
        p.locator("#filter").select_option("mode:cinema")
        expect(p.locator(".item")).to_have_count(2)
        nav("chains")
        expect(p.locator(".item").first).to_contain_text("✈")
        nav("settings")
        p.locator("#Key").fill("a"*64)
        p.once("dialog",lambda d: d.accept())
        btn("save-sync").click()
        expect(p.locator("#issue")).to_contain_text("۴۰۳")
        nav("servers")
        expect(p.locator(".item")).to_have_count(3)
        assert not errors, errors
        print(
            "PASS",
            width,
            "import, search, favourite, filter, chain, quick hop, settings, consent, private panel, modes, revocation, RTL",
        )
    finally:
        if errors:
            print(errors)
        p.close()
        child.stdin.close()
        child.wait(timeout=3)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as d, sync_playwright() as pw:
        exe = str(Path(d) / "ui-test")
        subprocess.run(["go", "test", "-c", "-o", exe], cwd=ROOT, check=True)
        browser = pw.chromium.launch(executable_path=shutil.which("chromium"))
        for size in [(1130, 790), (900, 665), (1440, 900)]:
            test(*size, exe, browser)
            test(*size, exe, browser, True)
        browser.close()
