# Vray VPN

اپلیکیشن VPN هوشمند برای اندروید و ویندوز، مبتنی بر هسته Xray-core. اتصال با یک لمس، انتخاب خودکار سریع‌ترین سرور، حالت‌های هوشمند، منطقه‌ای و دستی و تونل تفکیکی.

Smart VPN app for Android and Windows, powered by Xray-core. One-tap connection, automatic fastest-server selection, smart, regional and manual modes, and split tunneling.

> ## 📢 کانال تلگرام Vray VPN
>
> ### [@Vrayapp](https://t.me/Vrayapp)
>
> برای دریافت نسخه‌های جدید، اطلاع‌رسانی سرورها و اخبار پروژه در کانال تلگرام عضو شوید: **[@Vrayapp](https://t.me/Vrayapp)**
>
> ## 📢 Vray VPN Telegram channel
>
> ### [@Vrayapp](https://t.me/Vrayapp)
>
> Join the Telegram channel for new versions, server announcements and project news: **[@Vrayapp](https://t.me/Vrayapp)**

## دانلود / Download

دانلودها فقط از بخش Releases همین مخزن انجام می‌شود.

Downloads are available only from the Releases section of this repository.

- اندروید / Android: **1.9.98**
  - [ریلیز اندروید 1.9.98](https://github.com/mmdsharty-debug/vray-vpn/releases/tag/v1.9.98)
  - فایل‌ها: `VrayVPN-1.9.98.apk`، نسخه‌های `v7` و `v8` برای معماری‌های مختلف و `VrayVPN-1.9.98-source.zip`
- ویندوز / Windows: **2.0**
  - [ریلیز ویندوز 2.0](https://github.com/mmdsharty-debug/vray-vpn/releases/tag/windows-v2.0)
  - فایل‌ها: `VrayVPN-Windows-2.0-portable.zip` و `VrayVPN-Windows-2.0-source-nopanel.zip`

> سورس و ریلیز عمومی اندروید فقط نسخه **1.9.98** است. نسخه‌های جدیدتر اندروید در این مخزن عمومی منتشر نمی‌شوند.
>
> The public Android source and release are version **1.9.98** only. Newer Android versions are not published in this public repository.

## 📢 تلگرام / Telegram

### آیدی کانال تلگرام: [@Vrayapp](https://t.me/Vrayapp)

نسخه‌های جدید، اطلاعیه‌های سرور و اخبار Vray VPN در کانال تلگرام منتشر می‌شود.

**[@Vrayapp](https://t.me/Vrayapp)**

### Telegram channel: [@Vrayapp](https://t.me/Vrayapp)

New versions, server announcements and Vray VPN news are published on the Telegram channel.

**[@Vrayapp](https://t.me/Vrayapp)**

## امکانات / Features

- اتصال با یک لمس / One-tap connection
- انتخاب خودکار سریع‌ترین سرور / Automatic fastest-server selection
- حالت هوشمند، منطقه‌ای و دستی / Smart, regional and manual modes
- تونل تفکیکی برای انتخاب برنامه‌ها / Split tunneling by app
- تست پینگ و مرتب‌سازی سرورها / Ping test and server sorting
- رابط فارسی و راست‌چین / Persian RTL interface
- ویندوز: پروکسی سیستم، پورت محلی، TUN و WARP / Windows: system proxy, local port, TUN and WARP

## ساختار مخزن / Repository layout

- `android/` — سورس اندروید 1.9.98، بدون کلید و بدون سورس پنل
- `windows/` — سورس کلاینت ویندوز 2.0، بدون کلید و بدون سورس پنل
- `configs.enc` — فهرست رمزگذاری‌شده سرورها که برنامه آن را دریافت می‌کند

- `android/` — Android 1.9.98 source, with no keys and no panel source
- `windows/` — Windows 2.0 client source, with no keys and no panel source
- `configs.enc` — encrypted server list fetched by the app

سورس پنل مدیریت و هیچ کلید امضا، کلید خصوصی یا توکنی در این مخزن عمومی وجود ندارد.

The admin panel source, signing keys, private keys and tokens are not included in this public repository.

## نصب اندروید / Android installation

1. فایل `VrayVPN-1.9.98.apk` را از ریلیز اندروید دانلود کنید.
2. اگر گوشی شما قدیمی‌تر است، نسخه متناسب با معماری دستگاه را انتخاب کنید. `v8` برای گوشی‌های 64 بیتی جدید و `v7` برای گوشی‌های 32 بیتی قدیمی است.
3. فایل را نصب کنید و هنگام اولین اتصال، مجوز VPN اندروید را تأیید کنید.
4. دکمه اتصال را بزنید. برنامه سریع‌ترین سرور در دسترس را خودش انتخاب می‌کند.

1. Download `VrayVPN-1.9.98.apk` from the Android release.
2. Use the `v8` build for modern 64-bit phones and `v7` for older 32-bit devices.
3. Install it and approve the Android VPN permission on first connection.
4. Tap connect. The app selects the fastest available server automatically.

## نصب ویندوز / Windows installation

1. فایل `VrayVPN-Windows-2.0-portable.zip` را از ریلیز ویندوز دانلود کنید.
2. آن را در یک پوشه استخراج کنید.
3. برنامه را اجرا کنید. برای حالت TUN ممکن است اجرای برنامه با دسترسی مدیر لازم باشد.

راهنمای کامل کاربر ویندوز در فایل [`windows/START-FA.txt`](windows/START-FA.txt) و سند حریم خصوصی در [`windows/PRIVACY-FA.md`](windows/PRIVACY-FA.md) قرار دارد.

1. Download `VrayVPN-Windows-2.0-portable.zip` from the Windows release.
2. Extract it to a folder.
3. Run the app. TUN mode may require administrator access.

## ساخت از سورس / Building from source

### ویندوز / Windows

پیش‌نیازها: Python 3.11 یا جدیدتر، Go، Rust با هدف `x86_64-pc-windows-gnu`، MinGW-w64 و برای بسته نصبی NSIS 3.

Requirements: Python 3.11+, Go, Rust with the `x86_64-pc-windows-gnu` target, MinGW-w64, and NSIS 3 for the installer package.

```sh
cd windows
python3 build.py
```

برای ساخت بسته نصبی:

```sh
python3 build.py --installer
```

خروجی‌ها در `out/releases/` و محتویات برنامه در `out/package/` قرار می‌گیرند. جزئیات کامل ساخت و آزمون در [`windows/README-FA.md`](windows/README-FA.md) آمده است.

Outputs are placed in `out/releases/` and `out/package/`. Full build and test details are in [`windows/README-FA.md`](windows/README-FA.md).

### اندروید / Android

سورس اندروید 1.9.98 در پوشه `android/` همین مخزن و همچنین در فایل `VrayVPN-1.9.98-source.zip` در ریلیز اندروید قرار دارد. کلید امضای نسخه رسمی در سورس عمومی نیست، بنابراین نسخه‌ای که خودتان بسازید با کلید خودتان امضا می‌شود و روی نسخه رسمی به‌صورت ارتقا نصب نمی‌شود.

The Android 1.9.98 source is in the `android/` folder of this repository and in `VrayVPN-1.9.98-source.zip` in the Android release. The official signing key is not in the public source, so a build you compile yourself will be signed with your own key and will not upgrade over the official build.

## 📢 تلگرام / Telegram

### آیدی کانال تلگرام: [@Vrayapp](https://t.me/Vrayapp)

نسخه‌های جدید، اطلاعیه‌های سرور و اخبار Vray VPN در کانال تلگرام منتشر می‌شود.

**[@Vrayapp](https://t.me/Vrayapp)**

### Telegram channel: [@Vrayapp](https://t.me/Vrayapp)

New versions, server announcements and Vray VPN news are published on the Telegram channel.

**[@Vrayapp](https://t.me/Vrayapp)**

## حریم خصوصی / Privacy

- برنامه برای اتصال به سرورهای VPN نیاز دارد و ترافیک شما از سرور انتخاب‌شده عبور می‌کند.
- سند حریم خصوصی کلاینت ویندوز: [`windows/PRIVACY-FA.md`](windows/PRIVACY-FA.md)

- The app connects to VPN servers and your traffic passes through the selected server.
- Windows client privacy document: [`windows/PRIVACY-FA.md`](windows/PRIVACY-FA.md)

## امنیت / Security

- هیچ کلید امضا، کلید خصوصی، توکن یا سورس پنلی در این مخزن نیست.
- فقط از ریلیزهای همین مخزن دانلود کنید. فایل‌هایی که از جای دیگری با نام Vray VPN منتشر شوند رسمی نیستند.
- اگر آسیب‌پذیری پیدا کردید، آن را عمومی منتشر نکنید و از مسیر ارتباطی پروژه اطلاع دهید.

- No signing keys, private keys, tokens or panel source are in this repository.
- Download only from this repository's Releases. Builds published elsewhere under the Vray VPN name are not official.
- If you find a vulnerability, please report it privately instead of publishing it.

## مجوز / License

مجوزها و اطلاعیه‌های اجزای شخص ثالث در پوشه [`windows/notices/`](windows/notices/) قرار دارند. هسته Xray-core و سایر اجزا تحت مجوزهای خودشان منتشر می‌شوند.

Third-party licenses and notices are in [`windows/notices/`](windows/notices/). Xray-core and other components are distributed under their own licenses.
---

## 📢 [@Vrayapp](https://t.me/Vrayapp) — کانال تلگرام Vray VPN

برای نسخه‌های جدید و اطلاع‌رسانی‌ها: **[@Vrayapp](https://t.me/Vrayapp)**

## 📢 [@Vrayapp](https://t.me/Vrayapp) — Vray VPN Telegram channel

For new versions and announcements: **[@Vrayapp](https://t.me/Vrayapp)**
