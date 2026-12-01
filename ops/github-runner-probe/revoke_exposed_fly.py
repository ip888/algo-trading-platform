"""Revoke only Fly credentials present in the known exposed historical config."""
import json,os,re,subprocess,urllib.request
import probe

def main():
    url='https://raw.githubusercontent.com/ip888/algo-trading-platform/2776a69ce2a4559f3a2410f235f8d6a3313776d4/.claude/settings.json'
    with urllib.request.urlopen(url,timeout=15) as response:
        source=response.read(100000).decode()
    # Only parse values; never execute commands from this historical document.
    matches=re.findall(r'FlyV1[ \t]+[A-Za-z0-9+/=_-]{20,}|fm[12]_[A-Za-z0-9_=-]{20,}',source)
    candidates=list(dict.fromkeys(v if v.startswith('FlyV1 ') else 'FlyV1 '+v for v in matches))
    current=[os.environ.get(k,'').strip() for k in probe.TOKEN_NAMES if os.environ.get(k,'').strip()]
    result={'known_exposed_credentials_found':len(candidates),'revocation_successes':0,'revocation_failures':0}
    for old in candidates:
        if old in current:
            raise RuntimeError('Current Actions credential matches an exposed credential; replacement required')
        env=os.environ.copy();env['FLY_API_TOKEN']=old;env['FLY_ACCESS_TOKEN']=old
        revoked=subprocess.run(['flyctl','tokens','revoke','supplied'],env=env,
            stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=40)
        result['revocation_successes' if revoked.returncode==0 else 'revocation_failures']+=1
    result['current_actions_access_verified']=any(probe.http(probe.MACHINES,t)[0]==200 for t in current)
    print(json.dumps(result,sort_keys=True))
    if not result['current_actions_access_verified']:raise RuntimeError('Current Actions access unavailable')

if __name__=='__main__':
    try:main()
    except Exception as error:
        print(json.dumps({'revocation_check_failed':True,'error_type':type(error).__name__}))
        raise SystemExit(1)
