package main

import "fmt"

// Count only actual subscription servers. A chain refers to its hops and
// local profiles do not establish that the panel returned any servers.
func (f Feed) serverCount() int {
	n := 0
	for _, node := range f.Nodes {
		if !node.Local && len(node.Hops) == 0 {
			n++
		}
	}
	return n
}

// R1 and R2 both treat an authenticated empty catalog as authoritative.
// Don't keep stale remote routes or claim that a specific cause is known on R1.
func (d Data) emptyMessage() string {
	if d.Updated == 0 || d.Feed.serverCount() > 0 {
		return ""
	}
	if d.Access == "service" {
		switch d.Feed.EmptyReason {
		case "not_selected":
			return "پنل برای ویندوز هیچ مسیری انتخاب نکرده است. مدیر باید در «دسترسی ویندوز» یک مسیر فعال را انتخاب و ذخیره کند."
		case "isp":
			return "برای این اپراتور سروری در دسترس نیست. در تنظیمات، «همهٔ اپراتورها» را انتخاب کنید و دوباره همگام‌سازی کنید."
		case "unavailable":
			return "هیچ مسیر مجاز ویندوز قابل دریافت نیست. مدیر باید فعال بودن سرورها، نوع لینک و سهمیه را بررسی کند."
		}
		if d.Feed.ISP != "" {
			return "پنل هیچ سروری نفرستاد. «همهٔ اپراتورها» را امتحان کنید و از مدیر بخواهید مسیرهای مجاز ویندوز را بررسی کند."
		}
		return "پنل هیچ سروری نفرستاد. مدیر باید در «دسترسی ویندوز» مسیرهای مجاز، فعال بودن و سهمیه را بررسی کند."
	}
	return "فهرست دریافتی خالی است. فیلتر اپراتور و وضعیت سرورها را بررسی کنید."
}

// Caller holds mu. Only a committed response advances the notification ID.
func (a *App) commitFeed(d Data) error {
	if err := a.commit(d); err != nil {
		return err
	}
	a.ping = map[string]int{}
	a.syncSeq++
	if message := d.emptyMessage(); message != "" {
		a.log(message)
	} else {
		a.log(fmt.Sprintf("دریافت از %s • %d سرور", d.Feed.Source, d.Feed.serverCount()))
	}
	return nil
}
