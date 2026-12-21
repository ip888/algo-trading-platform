"""Runs in-memory on the existing Machine. Pause/resume entries; never send broker orders."""
import json,os,time,urllib.request,subprocess,re
from pathlib import Path

MODE='__MODE__'
DEPLOYMENT_ID='__DEPLOYMENT_ID__'
marker=Path('/data/deployment-maintenance.json')
env={}
for entry in Path('/proc/1/environ').read_bytes().split(b'\0'):
    if b'=' in entry:
        k,v=entry.split(b'=',1);env[k.decode()]=v.decode()
token=env.get('TRADING_ADMIN_TOKEN',os.environ.get('TRADING_ADMIN_TOKEN',''))
def api(path,method='GET'):
    headers={'Authorization':'Bearer '+token} if token else {}
    data=b'' if method=='POST' else None
    request=urllib.request.Request('http://127.0.0.1:8080'+path,method=method,headers=headers,data=data)
    with urllib.request.urlopen(request,timeout=5) as response:return json.load(response)

def heartbeat_after_cycle(text):
    def body(signature):
        parts = text.split(signature, 1)
        return re.split(r'\n  (?:public|private|protected) ', parts[1], maxsplit=1)[0] if len(parts)==2 else ''
    method = body('public void run();')
    before, beat, _ = method.partition('TradingBot.beat:')
    if not beat:
        return False
    if 'runTradingCycle:' in before:
        return True
    if 'runObservedCycleWithMutationScope:' not in before:
        return False
    scope = body('void runObservedCycleWithMutationScope(')
    return (0 <= scope.find('beginMutationScope:') < scope.find('ObservedCycle.run:')
            < scope.find('recordCycle:'))

if MODE=='prepare':
    # Verify the actual deployed bytecode, rather than assuming its heartbeat
    # contract matches source in GitHub. This also covers the first legacy release.
    code=subprocess.run(['/opt/java/bin/javap','-classpath','/app/app.jar','-c','-p',
        'com.trading.portfolio.ProfileManager'],stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=15)
    text=code.stdout.decode(errors='replace')
    if code.returncode or not heartbeat_after_cycle(text):
        raise ValueError('Deployed heartbeat-after-cycle contract not verified')
    previous=api('/api/trading/paused')
    if type(previous.get('paused')) is not bool:raise ValueError('Pause state unknown')
    heartbeat=api('/api/heartbeat')
    profiles=[k for k in heartbeat.get('components',{}) if k.startswith('Profile-')]
    if not profiles:raise ValueError('Profile cycle heartbeat unavailable')
    os.umask(0o077)
    # Production releases are serialized by the workflow concurrency group.
    # A failed release can retain its lock. Re-drain it without changing its
    # owner or original operator pause, and take a fresh backup before retrying.
    if marker.exists() or marker.is_symlink():
        if marker.is_symlink() or previous['paused'] is not True:
            raise ValueError('Existing maintenance is not safely paused')
        held=json.loads(marker.read_text())
        if set(held)!={'deployment_id','was_paused'} or type(held['was_paused']) is not bool \
           or not isinstance(held['deployment_id'],str) \
           or not re.fullmatch(r'[0-9a-f]{40}-[0-9a-f]{16}',held['deployment_id']):
            raise ValueError('Existing maintenance ownership is invalid')
        DEPLOYMENT_ID=held['deployment_id']
    else:
        fd=os.open(marker,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
        with os.fdopen(fd,'w') as file:
            json.dump({'deployment_id':DEPLOYMENT_ID,'was_paused':previous['paused']},file)
            file.flush();os.fsync(file.fileno())
    api('/api/trading/pause','POST')
    if api('/api/trading/paused').get('paused') is not True:raise ValueError('Pause not confirmed')
    paused_at=time.monotonic()
    drained=False
    while time.monotonic()-paused_at<38:
        elapsed=time.monotonic()-paused_at
        current=api('/api/heartbeat').get('components',{})
        # Each Profile heartbeat is emitted AFTER runTradingCycle returns. A beat
        # after pause proves its previous cycle (including any in-flight BUY) ended.
        if all(type(current.get(p)) in (int,float) and 0<=current[p] and current[p]+2<elapsed for p in profiles):
            drained=True;break
        time.sleep(2)
    if not drained:raise TimeoutError('Entry cycle drain not confirmed')
    if api('/api/trading/paused').get('paused') is not True:raise ValueError('Pause was overridden')
    result={'completed':True,'entries_drained':True,'admin_token_configured':len(token)>=32,
            'maintenance_id':DEPLOYMENT_ID}
elif MODE=='complete':
    state=json.loads(marker.read_text())
    if state.get('deployment_id')!=DEPLOYMENT_ID:raise ValueError('Maintenance owner mismatch')
    health=api('/api/health')
    entry=health.get('releaseEntryState')
    if health.get('status')!='healthy' or entry not in ('OPEN_READY','PREOPEN_ARMED','NEXT_SESSION_PENDING'):
        raise ValueError('Bot entry readiness was lost')
    # Maintain the in-memory pause while removing its persistent counterpart.
    api('/api/trading/pause','POST')
    marker.unlink()
    if not state['was_paused']:api('/api/trading/resume','POST')
    actual=api('/api/trading/paused')
    if actual.get('paused') is not state['was_paused'] or actual.get('maintenance') is not False:
        raise ValueError('Expected pause state not restored')
    result={'completed':True,'maintenance_released':True,'operator_pause_preserved':state['was_paused']}
    if entry=='OPEN_READY' and not state['was_paused']:
        # A maintenance cycle cannot have evaluated a strategy. Require a real resumed cycle.
        deadline=time.monotonic()+42
        result['evaluation_confirmed']=False
        while time.monotonic()<deadline:
            time.sleep(2)
            resumed=api('/api/health')
            if resumed.get('status')=='healthy' and resumed.get('releaseEntryState')=='EVALUATING':
                pause=api('/api/trading/paused')
                result['evaluation_confirmed']=pause.get('paused') is False and pause.get('maintenance') is False
                break
else:
    raise ValueError('Unknown maintenance operation')
print(json.dumps(result))

