use super::{json, V};
use base64::{engine::general_purpose::STANDARD, Engine};
use percent_encoding::percent_decode_str;
use std::collections::BTreeMap;

type Params = BTreeMap<String, String>;
fn get<'a>(p: &'a Params, k: &str, default: &'a str) -> &'a str {
    p.get(k)
        .map(String::as_str)
        .filter(|s| !s.trim().is_empty())
        .unwrap_or(default)
}
fn opt(v: &mut V, k: &str, value: &str) {
    if !value.trim().is_empty() {
        v[k] = json!(value)
    }
}
fn decode(s: &str) -> String {
    percent_decode_str(s).decode_utf8_lossy().into_owned()
}
fn form(s: &str) -> String {
    decode(&s.replace('+', " "))
}
fn b64(s: &str) -> Option<String> {
    let mut norm = s
        .trim()
        .replace(['\r', '\n', ' '], "")
        .replace('-', "+")
        .replace('_', "/");
    while norm.len() % 4 != 0 {
        norm.push('=')
    }
    let bytes = STANDARD.decode(norm).ok()?;
    if bytes.is_empty() {
        return None;
    }
    Some(String::from_utf8_lossy(&bytes).into_owned())
}
fn csv(s: &str) -> Vec<&str> {
    s.split(',')
        .map(str::trim)
        .filter(|v| !v.is_empty())
        .collect()
}
fn number(s: &str) -> Option<u16> {
    if !s.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    s.parse::<u16>().ok().filter(|n| *n != 0)
}
fn valid_host(h: &str) -> bool {
    if h.contains(':') {
        return h.parse::<std::net::Ipv6Addr>().is_ok();
    }
    !h.is_empty()
        && !h
            .chars()
            .any(|c| c.is_whitespace() || c.is_control() || "@[]\\/?#".contains(c))
}
fn hostport(hp: &str, default: u16) -> Option<(&str, u16)> {
    if let Some(rest) = hp.strip_prefix('[') {
        let (host, suffix) = rest.split_once(']')?;
        host.parse::<std::net::Ipv6Addr>().ok()?;
        let port = if suffix.is_empty() {
            default
        } else {
            number(suffix.strip_prefix(':')?)?
        };
        return Some((host, port));
    }
    let (h, p) = match hp.rsplit_once(':') {
        Some((h, port)) => (h, number(port)?),
        None => (hp, default),
    };
    (valid_host(h) && !h.contains(':')).then_some((h, p))
}
fn tls(p: &Params, sni: &str, network: &str) -> V {
    let mut t = json!({"serverName":sni});
    let hy = network == "hysteria";
    if !hy {
        opt(&mut t, "fingerprint", get(p, "fp", ""))
    }
    let mut alpn = csv(get(p, "alpn", if hy { "h3" } else { "" }));
    if matches!(network, "ws" | "httpupgrade") {
        let h1 = alpn.iter().any(|a| a.eq_ignore_ascii_case("http/1.1"));
        alpn.retain(|a| {
            if h1 {
                a.eq_ignore_ascii_case("http/1.1")
            } else {
                !a.eq_ignore_ascii_case("h2") && !a.eq_ignore_ascii_case("h3")
            }
        });
    }
    if !alpn.is_empty() {
        t["alpn"] = json!(alpn)
    }
    let pin = get(p, "pinsha256", get(p, "pcs", "")).replace([':', ' '], "");
    opt(&mut t, "pinnedPeerCertSha256", &pin);
    opt(&mut t, "verifyPeerCertByName", get(p, "vcn", ""));
    t
}
fn stream(host: &str, port: u16, p: &Params, vm: bool) -> V {
    let input = get(p, if vm { "net" } else { "type" }, "tcp").to_ascii_lowercase();
    let net = match input.as_str() {
        "splithttp" | "h2" | "http" => "xhttp",
        "none" => "tcp",
        o => o,
    };
    let header = get(p, if vm { "type" } else { "headertype" }, "");
    let sni = get(p, "sni", get(p, "host", host));
    let domain = get(p, "host", sni);
    let path = get(p, "path", "/");
    let security = if vm {
        let mode = get(p, "tls", "");
        let implicit = ["fp", "alpn", "pinsha256"]
            .iter()
            .any(|k| !get(p, k, "").is_empty())
            || (port == 443 && matches!(net, "ws" | "xhttp" | "httpupgrade" | "grpc"));
        if mode.eq_ignore_ascii_case("tls") || (mode.is_empty() && implicit) {
            "tls"
        } else {
            "none"
        }
    } else {
        get(p, "security", "tls")
    }
    .to_ascii_lowercase();
    let mut s = json!({"network":net,"security":security});
    match security.as_str() {
        "tls" => s["tlsSettings"] = tls(p, sni, net),
        "reality" => {
            let mut r = json!({"serverName":sni,"fingerprint":get(p,"fp","chrome"),
                "publicKey":get(p,"pbk",get(p,"publickey","")),"shortId":get(p,"sid",get(p,"shortid",""))});
            opt(&mut r, "spiderX", get(p, "spx", get(p, "spiderx", "")));
            s["realitySettings"] = r;
        }
        _ => (),
    }
    match net {
        "tcp" | "raw" if header.eq_ignore_ascii_case("http") => {
            let mut request = json!({"path":csv(path)});
            if !csv(domain).is_empty() {
                request["headers"] = json!({"Host":csv(domain)})
            }
            s[if net == "raw" {
                "rawSettings"
            } else {
                "tcpSettings"
            }] = json!({"header":{"type":"http","request":request}});
        }
        "ws" => s["wsSettings"] = json!({"path":path,"headers":{"Host":domain}}),
        "httpupgrade" => s["httpupgradeSettings"] = json!({"path":path,"host":domain}),
        "grpc" => {
            let mut g = json!({"serviceName":get(p,if vm{"path"}else{"servicename"},"")});
            if (if vm { header } else { get(p, "mode", "") }).eq_ignore_ascii_case("multi") {
                g["multiMode"] = json!(true)
            }
            if !vm {
                opt(&mut g, "authority", get(p, "authority", ""))
            }
            s["grpcSettings"] = g;
        }
        "xhttp" => {
            let legacy = matches!(input.as_str(), "h2" | "http");
            let mode = if legacy {
                "stream-one"
            } else if vm {
                match header {
                    "stream-one" | "packet-up" | "stream-up" => header,
                    _ => "auto",
                }
            } else {
                get(p, "mode", "auto")
            };
            let mut x = json!({"mode":mode,"host":domain,"path":path});
            if !vm && !legacy {
                if let Ok(extra @ V::Object(_)) = serde_json::from_str(get(p, "extra", "")) {
                    x["extra"] = extra
                }
            }
            s["xhttpSettings"] = x;
        }
        _ => (),
    }
    s
}
fn vmess(body: &str) -> Option<V> {
    let v: V = serde_json::from_str(&b64(body)?).ok()?;
    let p: Params = v
        .as_object()?
        .iter()
        .filter(|(_, v)| !v.is_null())
        .map(|(k, v)| {
            (
                k.to_ascii_lowercase(),
                match v.as_str() {
                    Some(s) => s.trim().to_owned(),
                    None => v.to_string(),
                },
            )
        })
        .collect();
    let host = get(&p, "add", "");
    if !valid_host(host) || get(&p, "id", "").is_empty() {
        return None;
    }
    let port = match p.get("port") {
        Some(v) => number(v)?,
        None => 443,
    };
    let user = json!({"id":get(&p,"id",""),"security":get(&p,"scy","auto"),"alterId":get(&p,"aid","0").parse::<i32>().unwrap_or(0)});
    Some(
        json!({"tag":"proxy","protocol":"vmess","streamSettings":stream(host,port,&p,true),
        "settings":{"vnext":[{"address":host,"port":port,"users":[user]}]}}),
    )
}
fn wireguard(host: &str, port: u16, secret: &str, p: &Params) -> Option<V> {
    if secret.trim().is_empty() || get(p, "publickey", "").is_empty() {
        return None;
    }
    let end = if host.contains(':') {
        format!("[{host}]:{port}")
    } else {
        format!("{host}:{port}")
    };
    let mut addresses = csv(get(p, "address", ""));
    if addresses.is_empty() {
        addresses.push("172.16.0.2/32")
    }
    let mut allowed = csv(get(p, "allowedips", ""));
    if p.contains_key("allowedips") {
        if allowed.is_empty() {
            return None;
        }
        for item in &allowed {
            let (ip, prefix) = item.split_once('/')?;
            let limit = if ip.parse::<std::net::IpAddr>().ok()?.is_ipv4() {
                32
            } else {
                128
            };
            if prefix.parse::<u8>().ok()? > limit {
                return None;
            }
        }
    } else {
        allowed = vec!["0.0.0.0/0", "::/0"]
    }
    let mut reserved: Vec<i32> = csv(get(p, "reserved", ""))
        .iter()
        .filter_map(|s| s.parse().ok())
        .collect();
    if reserved.is_empty() {
        reserved = vec![0; 3]
    }
    let mut peer = json!({"endpoint":end,"publicKey":get(p,"publickey",""),"allowedIPs":allowed,
        "keepAlive":get(p,"keepalive",get(p,"persistentkeepalive","")).parse::<i32>().unwrap_or(0)});
    opt(&mut peer, "preSharedKey", get(p, "presharedkey", ""));
    let mut settings = json!({"secretKey":secret,"address":addresses,"peers":[peer],"reserved":reserved,
        "mtu":get(p,"mtu","").parse::<i32>().unwrap_or(1420),"noKernelTun":true});
    let dns = csv(get(p, "dns", ""));
    if !dns.is_empty() {
        settings["remoteDNS"] = json!(dns)
    }
    Some(json!({"tag":"proxy","protocol":"wireguard","settings":settings}))
}
fn wg_file(raw: &str) -> Option<V> {
    let mut p = Params::new();
    let mut peer = false;
    let mut seen_peer = false;
    for line in raw.lines().map(str::trim) {
        if line.eq_ignore_ascii_case("[peer]") {
            if seen_peer {
                return None;
            }
            seen_peer = true;
            peer = true;
            continue;
        }
        if line.eq_ignore_ascii_case("[interface]") {
            peer = false;
            continue;
        }
        if let Some((k, v)) = line.split_once('=') {
            let key = k.trim().to_ascii_lowercase();
            if matches!(
                (peer, key.as_str()),
                (
                    true,
                    "endpoint"
                        | "publickey"
                        | "presharedkey"
                        | "allowedips"
                        | "persistentkeepalive"
                ) | (false, "privatekey" | "address" | "mtu" | "dns")
            ) {
                if key == "allowedips" || key == "address" {
                    let entry = p.entry(key).or_default();
                    if !entry.is_empty() {
                        entry.push(',');
                    }
                    entry.push_str(v.trim());
                } else {
                    p.insert(key, v.trim().to_string());
                }
            }
        }
    }
    let ep = p.get("endpoint")?;
    if !ep.contains(':') {
        return None;
    }
    let (host, port) = hostport(ep, 51820)?;
    wireguard(host, port, get(&p, "privatekey", ""), &p)
}
fn hy(host: &str, port: u16, auth: &str, p: &Params) -> V {
    let mut s = json!({"network":"hysteria","security":"tls","tlsSettings":tls(p,get(p,"sni",host),"hysteria"),
        "hysteriaSettings":{"version":2,"auth":auth}});
    let mut masks = vec![];
    if let Some(pass) = p.get("obfs-password").filter(|s| !s.trim().is_empty()) {
        masks.push(json!({"type":"salamander","settings":{"password":pass}}));
    }
    if let Some(ports) = p.get("mport").filter(|s| !s.trim().is_empty()) {
        masks.push(
            json!({"type":"udphop","settings":{"mode":"intervalremote","remotePorts":ports}}),
        );
    }
    if !masks.is_empty() {
        s["finalmask"] = json!({"udp":masks})
    }
    json!({"tag":"proxy","protocol":"hysteria","settings":{"version":2,"address":host,"port":port},"streamSettings":s})
}
pub fn outbound(raw: &str) -> Option<V> {
    if raw.starts_with('[') {
        return wg_file(raw);
    }
    let (scheme, rest) = raw.split_once("://")?;
    let scheme = scheme.to_ascii_lowercase();
    let rest = rest.split('#').next()?;
    if scheme == "vmess" {
        return vmess(rest);
    }
    let (authority, query) = rest.split_once('?').unwrap_or((rest, ""));
    let legacy;
    let authority = if scheme == "ss" && !authority.contains('@') {
        legacy = b64(authority.trim_end_matches('/'))?;
        &legacy
    } else {
        authority
    };
    let (info, hp) = authority.rsplit_once('@').unwrap_or(("", authority));
    let defaults = match scheme.as_str() {
        "socks" => 1080,
        "wireguard" => 51820,
        _ => 443,
    };
    let (host, port) = hostport(hp.split(['/', '?']).next()?, defaults)?;
    let auth = decode(info);
    let decoder = if matches!(scheme.as_str(), "hy2" | "hysteria2") {
        form
    } else {
        decode
    };
    let p: Params = query
        .split('&')
        .filter_map(|pair| pair.split_once('='))
        .map(|(k, v)| (decoder(k).trim().to_ascii_lowercase(), decoder(v)))
        .collect();
    match scheme.as_str() {
        "socks" | "ss" => {
            let mut server = json!({"address":host,"port":port});
            let ss = scheme == "ss";
            let pair = if auth.contains(':') {
                auth
            } else {
                b64(&auth).unwrap_or(auth)
            };
            if ss {
                let (method, password) = pair.split_once(':')?;
                if method.trim().is_empty() || !hp.contains(':') {
                    return None;
                }
                server["method"] = json!(method.trim());
                server["password"] = json!(password);
            } else if !info.is_empty() {
                let (user, pass) = pair.split_once(':').unwrap_or((&pair, ""));
                server["users"] = json!([{"user":user,"pass":pass}]);
            }
            Some(
                json!({"tag":"proxy","protocol":if ss{"shadowsocks"}else{"socks"},"settings":{"servers":[server]}}),
            )
        }
        "wireguard" => wireguard(host, port, &auth, &p),
        "hy2" | "hysteria2" if !auth.trim().is_empty() => Some(hy(host, port, &auth, &p)),
        "vless" | "trojan" if !auth.trim().is_empty() => {
            let settings = if scheme == "trojan" {
                json!({"servers":[{"address":host,"port":port,"password":auth}]})
            } else {
                let mut user = json!({"id":auth,"encryption":get(&p,"encryption","none")});
                opt(&mut user, "flow", get(&p, "flow", ""));
                json!({"vnext":[{"address":host,"port":port,"users":[user]}]})
            };
            Some(
                json!({"tag":"proxy","protocol":scheme,"streamSettings":stream(host,port,&p,false),"settings":settings}),
            )
        }
        _ => None,
    }
}
