"""Runner entrypoint: encrypt private results before emitting public status."""
import json
import os
from pathlib import Path
import subprocess
import probe

PUBLIC_STATUS=('app_healthy','maintenance_active','entries_paused','account_active',
    'orders_complete','activities_complete','protection_observed','market_comparison_available',
    'db_integrity_ok','full_signal_order_correlation_available','observation_skipped',
    'market_session_active','clock_consistent')


def main():
    token,machines=None,None
    for key in probe.TOKEN_NAMES:
        candidate=os.environ.get(key,'').strip()
        if not candidate:continue
        code,body=probe.http(probe.MACHINES,candidate)
        if code==200 and isinstance(body,list):token,machines=candidate,body;break
    active=[m for m in machines or [] if m.get('state') not in ('destroyed','destroying')]
    if len(active)!=1 or active[0].get('state')!='started':raise RuntimeError('Production machine unavailable')
    machine=active[0]
    if not any(m.get('path')=='/data' and m.get('volume') for m in machine.get('config',{}).get('mounts',[])):
        raise RuntimeError('Persistent data volume unavailable')
    source=Path(__file__).with_name('market_observation.py').read_text()
    if os.environ.get('MONITOR_ONLY_SESSION','false').lower()=='true':
        source=source.replace('ONLY_SESSION=False','ONLY_SESSION=True')
    code,execution=probe.http(probe.MACHINES+'/'+machine['id']+'/exec',token,
        {'cmd':'python3 -','stdin':source,'timeout':60})
    if code!=200 or not isinstance(execution,dict) or execution.get('exit_code',0) or execution.get('exit_signal',0):
        raise RuntimeError('Private observation incomplete')
    result=json.loads(execution.get('stdout',''))
    if not isinstance(result,dict) or result.get('completed') is not True:raise RuntimeError('No observation completion')
    result['machine']={'id':machine['id'],'state':machine['state'],'image_ref':machine.get('image_ref'),
                       'mounts':machine.get('config',{}).get('mounts')}
    encryption=subprocess.run(['node',str(Path(__file__).with_name('encrypt_inventory.cjs'))],
        input=json.dumps(result,allow_nan=False).encode(),stdout=subprocess.PIPE,stderr=subprocess.PIPE)
    if encryption.returncode:raise RuntimeError('Observation encryption failed')
    output=encryption.stdout.decode()
    if not output.startswith('ENCRYPTED_INVENTORY='):raise RuntimeError('Encrypted marker absent')
    envelope=json.loads(output.split('=',1)[1])
    if set(envelope)!={'version','key','nonce','tag','ciphertext'} or envelope.get('version')!=1:
        raise RuntimeError('Encrypted envelope invalid')
    destination=os.environ.get('MONITOR_ENCRYPTED_OUTPUT','')
    if destination:
        descriptor=os.open(destination,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
        with os.fdopen(descriptor,'w') as file:json.dump(envelope,file)
    else:
        print(output,end='')
    status=result.get('status',{})
    public={key:status[key] for key in PUBLIC_STATUS if type(status.get(key)) is bool}
    print(json.dumps({'market_observation_completed':True,'status':public},sort_keys=True))
    return 0


if __name__=='__main__':
    try:raise SystemExit(main())
    except Exception as error:
        print(json.dumps({'market_observation_completed':False,'error_type':type(error).__name__}))
        raise SystemExit(1)
