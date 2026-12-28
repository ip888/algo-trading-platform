"""Runner entrypoint: encrypt private results before emitting public status."""
import datetime as dt
import json
import os
from pathlib import Path
import subprocess
import probe

PUBLIC_STATUS=('app_healthy','maintenance_active','entries_paused','account_active',
    'orders_complete','activities_complete','protection_observed','market_comparison_available',
    'db_integrity_ok','full_signal_order_correlation_available','observation_skipped',
    'market_session_active','clock_consistent','post_close_check_complete','post_close_check_passed')


def _instant(raw):
    parsed=dt.datetime.fromisoformat(raw.replace('Z','+00:00'))
    if parsed.tzinfo is None:raise ValueError('Timestamp offset missing')
    return parsed.astimezone(dt.timezone.utc)


def post_close_checks(result, now, *, scheduled=False):
    """Use the private payload, never the public status, to evaluate a single snapshot."""
    def read(name, kind):
        item=result[name]
        if item['status']!='ok' or not isinstance(item['value'],kind):
            raise ValueError('Unavailable observation')
        return item['value']

    session=result['session']
    start=_instant(result['observed_at'])
    end=_instant(result['capture_finished_at'])
    close=_instant(session['close'])
    clock=read('clock',dict)
    stamp=_instant(clock['timestamp'])
    if not (result['completed'] is True and result['mode']=='read_only' and result['broker']=='alpaca'
            and session['status']=='after_close' and close<=start<=end<=now+dt.timedelta(seconds=5)
            and now-start<=dt.timedelta(seconds=90) and end-start<=dt.timedelta(seconds=60)
            and abs((stamp-start).total_seconds())<=30 and stamp>=close):
        raise ValueError('Stale or unverified session')
    orders=read('orders',list)
    positions=read('positions',list)
    read('activities',list)
    read('session_orders',list)
    if len(orders)>=500 or result['orders_complete'] is not True or result['activities_complete'] is not True:
        raise ValueError('Incomplete coverage')
    health=read('health',dict)
    heartbeat=read('heartbeat',dict)
    pause=read('paused',dict)
    account=read('account',dict)
    db=result['database']
    flags=db['post_close']
    if not all(type(x) is bool for x in (
            clock['is_open'],pause['paused'],pause['maintenance'],heartbeat['newEntriesSoftPaused'],
            db['integrity_ok'],flags['trades_clear'],flags['entries_clear'],flags['exits_clear'],
            flags['urgent_clear'],flags['amendments_clear'])):
        raise ValueError('Expected boolean evidence')
    reconciliation=result['position_reconciliation']
    journals=result['durable_intent_orders']
    if (reconciliation['status'] not in ('matched','difference_observed')
            or journals['status']!='observed' or not isinstance(journals['orders'],list)):
        raise ValueError('Incomplete reconciliation')
    # ProfileManager resets the release probe every cycle and only arms it
    # under deploy maintenance. Routine closed-session reconciliation runs
    # outside that hold. A dispatch still requires positive readiness evidence.
    entry=health['releaseEntryState']
    unpaused=not (pause['paused'] or pause['maintenance'] or heartbeat['newEntriesSoftPaused'])
    routine_idle=(scheduled is True and entry=='NOT_TESTED' and unpaused
                  and clock['is_open'] is False and start<=close+dt.timedelta(minutes=30))
    return {
        'market_closed':clock['is_open'] is False,
        'account_active':account['status']=='ACTIVE',
        'positions_clear':positions==[], 'orders_clear':orders==[],
        'healthy':health['status']=='healthy' and heartbeat['status']=='ok',
        'entry_state_clear':entry in ('NEXT_SESSION_PENDING','PREOPEN_ARMED') or routine_idle,
        'pause_clear':unpaused,
        'integrity_ok':db['status']=='ok' and db['integrity_ok'] is True,
        'matched':reconciliation['status']=='matched' and reconciliation['differences']==[],
        'trades_clear':flags['trades_clear'] and db['open_trades']==[],
        'entries_clear':flags['entries_clear'] and db['broker_entry_intents']==[],
        'exits_clear':flags['exits_clear'] and db['broker_exit_intents']==[],
        'intent_orders_clear':journals['orders']==[],
        'urgent_clear':flags['urgent_clear'], 'amendments_clear':flags['amendments_clear'],
    }


def assess(result, now, *, scheduled=False):
    status=result.setdefault('status',{})
    # Neither injected verdicts nor a skipped run can produce a passing check.
    status.pop('post_close_check_complete',None)
    status.pop('post_close_check_passed',None)
    if status.get('observation_skipped') is True or (result.get('session') or {}).get('status')!='after_close':
        return
    status['post_close_check_complete']=False
    try:
        checks=post_close_checks(result,now,scheduled=scheduled)
    except (KeyError,ValueError,TypeError,AttributeError,OverflowError):
        return
    result['post_close_checks']=checks
    status['post_close_check_complete']=True
    status['post_close_check_passed']=bool(checks) and all(v is True for v in checks.values())


def write_summary(public):
    target=os.environ.get('GITHUB_STEP_SUMMARY')
    if not target:return
    if public.get('post_close_check_complete') is True:
        outcome='PASS' if public.get('post_close_check_passed') is True else 'BLOCKED'
    elif public.get('observation_skipped') is True:
        outcome='SKIPPED'
    elif 'post_close_check_complete' in public:
        outcome='INCOMPLETE'
    else:
        outcome='NOT EVALUATED'
    with open(target,'a',encoding='utf-8') as summary:
        summary.write('### Post-close reconciliation\n\n**'+outcome+
                      '** — snapshot only. Production release checks still apply.\n')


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
    only_session=os.environ.get('MONITOR_ONLY_SESSION','false').lower()=='true'
    if only_session:
        source=source.replace('ONLY_SESSION=False','ONLY_SESSION=True')
    code,execution=probe.http(probe.MACHINES+'/'+machine['id']+'/exec',token,
        {'cmd':'python3 -','stdin':source,'timeout':60})
    if code!=200 or not isinstance(execution,dict) or execution.get('exit_code',0) or execution.get('exit_signal',0):
        raise RuntimeError('Private observation incomplete')
    result=json.loads(execution.get('stdout',''))
    if not isinstance(result,dict) or result.get('completed') is not True:raise RuntimeError('No observation completion')
    result['machine']={'id':machine['id'],'state':machine['state'],'image_ref':machine.get('image_ref'),
                       'mounts':machine.get('config',{}).get('mounts')}
    assess(result,dt.datetime.now(dt.timezone.utc),
           scheduled=only_session and os.environ.get('GITHUB_EVENT_NAME')=='schedule')
    # Enrich only the private envelope. Never change public status or request additional data.
    if 'shadow_universe' in result:
        try:
            from shadow_followup import private_opportunities
            result['opportunities']=private_opportunities(result)
        except Exception:
            result['opportunities']={'status':'incomplete','shadow_only':True}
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
    write_summary(public)
    print(json.dumps({'market_observation_completed':True,'status':public},sort_keys=True))
    return 0


if __name__=='__main__':
    try:raise SystemExit(main())
    except Exception as error:
        print(json.dumps({'market_observation_completed':False,'error_type':type(error).__name__}))
        raise SystemExit(1)
