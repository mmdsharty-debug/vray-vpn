use serde_json::{json, Value as V};
use std::io::{self, BufRead, Write};
mod profile;
mod uri;

fn render(job: &V, validate: bool) -> Option<V> {
    let hops = job.get("hops")?.as_array()?;
    if !(1..=5).contains(&hops.len()) {
        return None;
    }
    let mut out = vec![];
    for (i, h) in hops.iter().rev().enumerate() {
        let raw = h["raw"].as_str()?.trim();
        if raw.starts_with('{')
            || h["type"]
                .as_str()
                .unwrap_or("")
                .eq_ignore_ascii_case("json")
        {
            if hops.len() != 1 {
                return None;
            }
            out = profile::import(raw)?;
        } else {
            let mut ob = uri::outbound(raw)?;
            if i > 0 {
                ob["tag"] = json!(format!("chain-hop-{i}"))
            }
            if i + 1 < hops.len() {
                ob["streamSettings"]["sockopt"]["dialerProxy"] =
                    json!(format!("chain-hop-{}", i + 1));
            }
            out.push(ob);
        }
    }
    let entry = if hops.len() == 1 { 0 } else { out.len() - 1 };
    let fragment = job["fragment"] == true;
    if fragment {
        profile::attach(&mut out[entry])?
    }
    if validate {
        return Some(V::Null);
    }
    let port = job["port"].as_u64().filter(|n| (1..=65535).contains(n))?;
    Some(profile::wrap(
        out,
        port,
        job["bypass"].as_bool().unwrap_or(true),
        fragment,
    ))
}

// A single, bounded line per job. Never include a profile or parse error in logs.
fn main() -> io::Result<()> {
    let validate = std::env::args().nth(1).as_deref() == Some("--validate");
    let mut input = io::stdin().lock();
    let mut out = io::BufWriter::new(io::stdout().lock());
    let mut row = Vec::new();
    const MAX: usize = 48 * 1024 * 1024;
    loop {
        row.clear();
        if std::io::Read::take(&mut input, (MAX + 1) as u64).read_until(b'\n', &mut row)? == 0 {
            break;
        }
        if row.len() > MAX {
            return Err(io::ErrorKind::InvalidData.into());
        }
        let result = serde_json::from_slice::<V>(&row)
            .ok()
            .and_then(|v| render(&v, validate));
        match (validate, result) {
            (true, Some(_)) => out.write_all(b"1")?,
            (true, None) => out.write_all(b"0")?,
            (false, None) => out.write_all(b"{}")?,
            (false, Some(v)) => serde_json::to_writer(&mut out, &v)?,
        }
        out.write_all(b"\n")?;
    }
    out.flush()
}

#[cfg(test)]
mod tests {
    use super::*;
    fn config(raw: &str) -> Option<V> {
        render(&json!({"hops":[{"raw":raw}],"port":19333}), false)
    }
    #[test]
    fn rejects_invalid_explicit_port() {
        for u in [
            "socks://localhost:0",
            "socks://localhost:",
            "trojan://demo@localhost:65536",
            "vless://u@localhost:abc",
            "socks://[::1]9050",
            "socks://invalid host:443",
        ] {
            assert!(config(u).is_none());
        }
        let profile = config("socks://localhost").unwrap();
        assert_eq!(
            profile["outbounds"][0]["settings"]["servers"][0]["port"],
            1080
        );
    }
    #[test]
    fn decodes_credentials_once() {
        let ob = &config("hy2://x%2By%252F%40z@localhost:8443").unwrap()["outbounds"][0];
        assert_eq!(ob["streamSettings"]["hysteriaSettings"]["auth"], "x+y%2F@z");
    }
    #[test]
    fn keeps_wireguard_ranges() {
        let ob = &config(
            "wireguard://fixture@localhost:51820?publickey=sample&allowedIPs=192.0.2.0%2F24",
        )
        .unwrap()["outbounds"][0];
        assert_eq!(
            ob["settings"]["peers"][0]["allowedIPs"],
            json!(["192.0.2.0/24"])
        );
    }
    #[test]
    fn rejects_ambiguous_wireguard_peers() {
        assert!(config("[Interface]\nPrivateKey = test\n[Peer]\nPublicKey = fixture1\nEndpoint = localhost:1111\n[Peer]\nPublicKey = fixture2\nEndpoint = localhost:2222").is_none());
    }
    #[test]
    fn preserves_json_references() {
        let input = json!({"outbounds":[
            {"protocol":"socks","tag":"first","proxySettings":{"tag":"direct"}},
            {"protocol":"socks","tag":"direct"}]});
        let out = &config(&input.to_string()).unwrap()["outbounds"];
        assert_eq!(out[0]["proxySettings"]["tag"], out[1]["tag"]);
        assert_ne!(out[1]["tag"], "direct");
    }
    #[test]
    fn rejects_invalid_references() {
        for next in ["absent", "entry"] {
            let input = json!({"outbounds":[{"protocol":"socks","tag":"entry","streamSettings":{"sockopt":{"dialerProxy":next}}}]});
            assert!(config(&input.to_string()).is_none());
        }
        let cycle = json!({"outbounds":[
            {"protocol":"socks","tag":"entry","proxySettings":{"tag":"other"}},
            {"protocol":"socks","tag":"other","streamSettings":{"sockopt":{"dialerProxy":"entry"}}}]});
        assert!(config(&cycle.to_string()).is_none());
    }
    #[test]
    fn rejects_missing_credentials() {
        for u in [
            "hy2://localhost:443",
            "wireguard://localhost:51820",
            "wireguard://abc@localhost:51820",
        ] {
            assert!(config(u).is_none());
        }
    }
}
