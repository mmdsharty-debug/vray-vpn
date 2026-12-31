"""Offline R3 compatibility fixtures. Only synthetic profiles, no connections."""
import argparse, base64, copy, hashlib, json, os, subprocess
from pathlib import Path
from urllib.parse import quote

def b64(s):
    return base64.urlsafe_b64encode(s.encode()).rstrip(b'=').decode()

def jobs():
    key="11111111-1111-4111-8111-111111111111"
    uris=[
        'ss://'+b64('aes-256-gcm:p+ass')+'@[::1]:8008',
        'ss://'+b64('aes-128-gcm:abc@example.test:9082'),
        'socks://localhost','socks://user:p%40ss+a@127.0.0.1:8080', 'socks://'+b64('name:secret')+'@[::1]:9090',
        'hy2://x%2Bz@host.test:843?obfs-password=abc&mport=20-30&alpn=h3&vcn=example.test',
        'hysteria2://secret@ex.test?sni=example.test&pinSHA256=00:01',
        'wireguard://abc%3D@[::1]:88?dns=1.1.1.1&reserved=1,2,3&publickey=def&address=10.10.0.1/32&mtu=1380',
        '[Interface]\nPrivateKey = test\nAddress = 10.1.2.3/32\n[Peer]\nPublicKey = fixture\nEndpoint = [::1]:333\nPersistentKeepAlive = 5',
        '{"outbounds":[{"protocol":"blackhole"},{"protocol":"socks","tag":"foo","settings":{"servers":[{"address":"localhost","port":9050}]}}]}',
        '{"outbounds":[{"protocol":"freedom","tag":"direct"},{"protocol":"vless","tag":"test","streamSettings":{"sockopt":{"dialerProxy":"direct"}}}]}',
        '{"protocol":"trojan","streamSettings":{"security":"tls"}}',
        'socks://', 'vless://invalid', 'ss://broken', 'vmess://bad',
    ]
    for net in ('tcp','raw','ws','httpupgrade','grpc','xhttp','splithttp','h2','http','none'):
        for proto in ('vless','trojan'):
            for security in ('none','tls','reality'):
                uris.append(f'{proto}://{key}@edge.test:433?type={net}&security={security}&host=test.example&fp=firefox&serviceName=h&mode=multi&headerType=http&path=%2Fa%2Bb&alpn=h2,http%2F1.1&extra='+quote('{"x":{"a":1}}')+'&pbk=k&sid=d&spx=%2F&flow=test&pcs=AA:BB')
        for tls in ('tls','none',''):
            uris.append("vmess://"+b64(json.dumps(dict(add='example.test',port=443,net=net,id=key,host='node.test',type='http',path='/socket',alpn='h2,http/1.1',tls=tls))))
    for group in [[u] for u in uris]+[[uris[16+1]]+uris[2:2+i] for i in range(1,5)]:
        for bypass in (True,False):
            for fragment in (True,False):
                yield dict(hops=[dict(raw=u,type='json' if u.startswith('{') else 'uri') for u in group],bypass=bypass,fragment=fragment,port=17481)

def result(args, payload):
    raw=subprocess.run(args,input=payload,stdout=subprocess.PIPE,check=True)
    return [json.loads(row) for row in raw.stdout.splitlines()]

if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('converter')
    parser.add_argument('--r3-dir',type=Path)
    opt=parser.parse_args()
    cases=list(jobs())
    payload=b''.join(json.dumps(job).encode()+b'\n' for job in cases)
    got=result([opt.converter],payload)
    assert len(got)==len(cases)
    # R3/R4 decoded Hysteria2 userinfo twice. Verify the corrected
    # credentials independently before comparing every other field to R3.
    legacy=copy.deepcopy(got)
    for i in [*range(20,24), *range(436,440)]:
        hy=legacy[i]['outbounds'][0]['streamSettings']['hysteriaSettings']
        assert hy['auth']=='x+z'
        hy['auth']='x z'
    if opt.r3_dir:
        jars=os.pathsep.join(str(opt.r3_dir/j) for j in ('converter.jar','json-20240303.jar','kotlin-stdlib-2.2.21.jar'))
        expected=result(['java','-cp',jars,'com.vray.vpn.core.BridgeKt'],payload)
        diffs=[i for i in range(len(cases)) if legacy[i]!=expected[i]]
        if diffs:
            print(len(diffs),'differences',diffs[:15])
            i=diffs[0]
            print(got[i],expected[i])
        assert legacy==expected
    digest=hashlib.sha256(json.dumps(legacy,sort_keys=True,ensure_ascii=True).encode()).hexdigest()
    assert digest=="a0404df21efba2489cc1f6446e85b36bf4ab85ef9dd42b85cac04a97a1ce8684"
    print(len(got),'cases passed including 8 intentional Hysteria2 fixes, legacy digest',digest)
    flags=result([opt.converter,'--validate'],payload)
    assert flags==[int(bool(obj)) for obj in got]
