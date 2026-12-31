use super::{json, V};
use std::collections::{HashMap, HashSet};

// Preserve JSON strings exactly, including embedded URLs and escaped quotes.
fn parse(raw: &str) -> Option<V> {
    if let Ok(v) = serde_json::from_str(raw) {
        return Some(v);
    }
    let mut chars = raw.trim_start_matches('\u{feff}').chars().peekable();
    let mut cleaned = String::with_capacity(raw.len());
    let mut quoted = false;
    let mut comma = None;
    while let Some(c) = chars.next() {
        if quoted {
            cleaned.push(c);
            if c == '\\' {
                cleaned.push(chars.next()?)
            } else if c == '"' {
                quoted = false
            }
            continue;
        }
        if c == '/' {
            match chars.peek() {
                Some('/') => {
                    for ch in chars.by_ref() {
                        if ch == '\n' {
                            break;
                        }
                    }
                    continue;
                }
                Some('*') => {
                    chars.next();
                    loop {
                        if chars.next()? == '*' && chars.peek() == Some(&'/') {
                            chars.next();
                            break;
                        }
                    }
                    continue;
                }
                _ => (),
            }
        }
        if c.is_whitespace() {
            cleaned.push(c);
            continue;
        }
        if matches!(c, ']' | '}') {
            if let Some(pos) = comma {
                cleaned.truncate(pos)
            }
        }
        comma = (c == ',').then_some(cleaned.len());
        quoted = c == '"';
        cleaned.push(c);
    }
    serde_json::from_str(&cleaned).ok()
}
fn text(v: &V) -> &str {
    v.as_str().unwrap_or("").trim()
}
fn dialer(v: &V) -> &str {
    text(&v["streamSettings"]["sockopt"]["dialerProxy"])
}
fn references(v: &V) -> [&str; 2] {
    [dialer(v), text(&v["proxySettings"]["tag"])]
}
// Resolve against imported tags before adding local routes or reserving names.
// Iterative cycle detection also bounds the call stack for long chains.
fn valid_references(obs: &[V]) -> Option<()> {
    let mut tags = HashMap::new();
    for (i, ob) in obs.iter().enumerate() {
        let tag = text(&ob["tag"]);
        if !tag.is_empty() && tags.insert(tag, i).is_some() {
            return None;
        }
    }
    let mut incoming = vec![0usize; obs.len()];
    let mut edges = vec![Vec::new(); obs.len()];
    for (i, ob) in obs.iter().enumerate() {
        for dest in references(ob).into_iter().filter(|s| !s.is_empty()) {
            let j = *tags.get(dest)?;
            edges[i].push(j);
            incoming[j] += 1;
        }
    }
    let mut ready: Vec<usize> = (0..obs.len()).filter(|&i| incoming[i] == 0).collect();
    let mut visited = 0;
    while let Some(i) = ready.pop() {
        visited += 1;
        for &j in &edges[i] {
            incoming[j] -= 1;
            if incoming[j] == 0 {
                ready.push(j);
            }
        }
    }
    (visited == obs.len()).then_some(())
}
pub fn import(raw: &str) -> Option<Vec<V>> {
    let mut root = parse(raw)?;
    let mut obs = match root.get_mut("outbounds").map(V::take).unwrap_or_default() {
        V::Array(v) => v,
        _ if root.get("protocol").is_some() => vec![root],
        _ => return None,
    };
    let refs: HashSet<String> = obs
        .iter()
        .flat_map(references)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .collect();
    obs.retain(
        |v| match text(&v["protocol"]).to_ascii_lowercase().as_str() {
            "" | "blackhole" | "dns" => false,
            "freedom" => {
                v["settings"].get("fragment").is_some()
                    || v["settings"].get("noises").is_some()
                    || refs.contains(text(&v["tag"]))
            }
            _ => true,
        },
    );
    let first = obs
        .iter()
        .position(|v| !text(&v["protocol"]).eq_ignore_ascii_case("freedom"))?;
    obs[..=first].rotate_right(1);
    valid_references(&obs)?;
    let mut used: HashSet<String> = ["proxy", "direct", "dns-out", "fragment-out"]
        .into_iter()
        .map(str::to_owned)
        .collect();
    let mut renames = HashMap::new();
    for (i, ob) in obs.iter_mut().enumerate() {
        let old = text(&ob["tag"]).to_owned();
        if i != 0 && !old.is_empty() && used.insert(old.clone()) {
            ob["tag"] = json!(old);
            continue;
        }
        let mut new = "proxy".to_string();
        if i > 0 {
            new = format!("proxy-{i}");
            let mut j = 0;
            while !used.insert(new.clone()) {
                j += 1;
                new = format!("proxy-{i}-{j}")
            }
        }
        if !old.is_empty() {
            renames.insert(old, new.clone());
        }
        ob["tag"] = V::String(new);
    }
    for ob in &mut obs {
        for (i, tag) in references(ob).map(str::to_owned).into_iter().enumerate() {
            if tag.is_empty() {
                continue;
            }
            let new = renames.get(&tag).unwrap_or(&tag);
            if i == 0 {
                ob["streamSettings"]["sockopt"]["dialerProxy"] = json!(new);
            } else {
                ob["proxySettings"]["tag"] = json!(new);
            }
        }
    }
    Some(obs)
}
pub fn attach(ob: &mut V) -> Option<()> {
    let s = &ob["streamSettings"];
    if text(&s["security"]).eq_ignore_ascii_case("tls")
        && matches!(
            text(&s["network"]).to_ascii_lowercase().as_str(),
            "" | "tcp" | "raw"
        )
        && references(ob).iter().all(|s| s.is_empty())
    {
        if !s["sockopt"].is_null() && !s["sockopt"].is_object() {
            return None;
        }
        ob["streamSettings"]["sockopt"]["dialerProxy"] = json!("fragment-out");
    }
    Some(())
}
pub fn wrap(mut out: Vec<V>, port: u64, bypass: bool, fragment: bool) -> V {
    if fragment && out.iter().any(|o| dialer(o) == "fragment-out") {
        out.push(json!({"tag":"fragment-out","protocol":"freedom","settings":{"fragment":{"packets":"tlshello","length":"100-200","interval":"10-20"}}}));
    }
    out.push(json!({"tag":"direct","protocol":"freedom","streamSettings":{"sockopt":{"domainStrategy":"UseIP","happyEyeballs":{"tryDelayMs":250,"interleave":2}}}}));
    out.push(json!({"tag":"dns-out","protocol":"dns"}));
    let mut rules = vec![
        json!({"type":"field","inboundTag":["socks"],"port":"53","outboundTag":"dns-out"}),
        json!({"type":"field","ip":["geoip:private"],"outboundTag":"direct"}),
    ];
    if bypass {
        rules.push(json!({"type":"field","domain":["domain:ir","geosite:category-ir"],"outboundTag":"direct"}));
        rules.push(json!({"type":"field","ip":["geoip:ir"],"outboundTag":"direct"}));
        rules.push(json!({"type":"field","ip":["224.0.0.0/4","255.255.255.255/32","169.254.0.0/16"],"outboundTag":"direct"}));
    }
    json!({
        "log":{"loglevel":"none"},"outbounds":out,
        "dns":{"servers":["https://1.1.1.1/dns-query"],"queryStrategy":"UseIPv4"},
        "routing":{"domainStrategy":"AsIs","rules":rules},
        "inbounds":[{"protocol":"socks","tag":"socks","port":port,"listen":"127.0.0.1",
            "settings":{"auth":"noauth","udp":true,"userLevel":0},
            "sniffing":{"enabled":true,"destOverride":["http","tls","quic"],"routeOnly":false}}],
        "policy":{"levels":{"0":{"handshake":4,"connIdle":300,"uplinkOnly":1,"downlinkOnly":1}}}
    })
}
