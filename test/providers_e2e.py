"""E2E probe: /api/providers -> contract-backed session creation.

Usage: python3 test/providers_e2e.py [base-url]  (default http://127.0.0.1:8193)
Stdlib only. Exits nonzero on the first failed assertion.
"""
import json, sys, urllib.error, urllib.request

BASE = (sys.argv[1] if len(sys.argv) > 1 else 'http://127.0.0.1:8193').rstrip('/')
P = 'providers-e2e:'


def call(method, path, body=None, token=None, timeout=60):
    data = json.dumps(body).encode() if body is not None else None
    headers = {'Content-Type': 'application/json'}
    if token:
        headers['Authorization'] = 'Bearer ' + token
    req = urllib.request.Request(BASE + path, data, headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as res:
            return res.status, json.load(res)
    except urllib.error.HTTPError as e:
        print(f'{P} FAIL {method} {path} -> HTTP {e.code}: {e.read().decode("utf-8", "replace")[:400]}')
        sys.exit(1)


def check_catalogue(provider):
    """Every contract on a provider must carry address, expiresAt, cpuCores, memoryMb."""
    for c in provider.get('contracts') or []:
        missing = [k for k in ('address', 'expiresAt', 'cpuCores', 'memoryMb') if c.get(k) in (None, '')]
        assert not missing, f'contract {c.get("id")} missing {missing}: {c}'


def main():
    # 1) provider catalogue
    _, body = call('GET', '/api/providers')
    assert body.get('status') == 'ok', f'/api/providers payload: {body}'
    providers = body.get('providers')
    assert isinstance(providers, list) and providers, f'providers empty: {body}'
    print(f'{P} source={body.get("source")} providers={len(providers)}')
    for p in providers:
        cap = p.get('capacity') or {}
        print(f'{P} label={p.get("label")} node_id={p.get("node_id")} version={p.get("version")} '
              f'capacity=cpuCores:{cap.get("cpuCores")} memoryMb:{cap.get("memoryMb")} '
              f'diskFreeMb:{cap.get("diskFreeMb")} loadAvg:{cap.get("loadAvg")} '
              f'uptimeSec:{cap.get("uptimeSec")} platform:{cap.get("platform")} '
              f'hostname:{cap.get("hostname")} contracts={len(p.get("contracts") or [])}')

    # 2) at least one provider has usable capacity; its contracts are well-formed
    usable = [p for p in providers
              if (p.get('capacity') or {}).get('cpuCores', 0) >= 1
              and (p.get('capacity') or {}).get('memoryMb', 0) > 0]
    assert usable, 'no provider with capacity.cpuCores >= 1 and capacity.memoryMb > 0'
    for p in usable:
        check_catalogue(p)
    print(f'{P} capacity ok on {len(usable)}/{len(providers)} provider(s)')

    # 3) create a session from the first provider that offers a contract
    provider = next((p for p in usable if p.get('contracts')), None)
    if provider is None:
        print(f'{P} SKIP session check: no usable provider exposes contracts')
    else:
        contract = provider['contracts'][0]
        print(f'{P} contract id={contract.get("id")} address={contract.get("address")} '
              f'expiresAt={contract.get("expiresAt")} cpuCores={contract.get("cpuCores")} '
              f'memoryMb={contract.get("memoryMb")}')
        _, created = call('POST', '/api/sessions', {'name': 'provider-e2e', 'contract': contract['id']})
        sid, token = created.get('id'), created.get('token')
        assert sid and token, f'POST /api/sessions missing id/token: {created}'
        print(f'{P} created session id={sid}')
        try:
            _, got = call('GET', f'/api/sessions/{sid}', token=token)
            sb = (got.get('session') or {}).get('sandbox') or {}
            print(f'{P} sandbox cpuCores={sb.get("cpuCores")} memoryMb={sb.get("memoryMb")} '
                  f'storageMb={sb.get("storageMb")} mode={sb.get("mode")}')
            assert sb.get('cpuCores') == contract['cpuCores'], \
                f'cpuCores mismatch: sandbox={sb.get("cpuCores")} contract={contract["cpuCores"]}'
            assert sb.get('memoryMb') == contract['memoryMb'], \
                f'memoryMb mismatch: sandbox={sb.get("memoryMb")} contract={contract["memoryMb"]}'
        finally:
            try:
                call('DELETE', f'/api/sessions/{sid}', token=token)
            except SystemExit:
                print(f'{P} WARN cleanup DELETE failed (ignored)')

    # 4) contract catalogue still served
    _, body = call('GET', '/api/contracts')
    assert body.get('status') == 'ok', f'/api/contracts payload: {body}'
    contracts = body.get('contracts')
    assert isinstance(contracts, list) and contracts, f'contracts empty: {body}'
    print(f'{P} GET /api/contracts ok source={body.get("source")} contracts={len(contracts)}')
    print(f'{P} PASS')


if __name__ == '__main__':
    try:
        main()
    except AssertionError as e:
        print(f'{P} FAIL {e}')
        sys.exit(1)
