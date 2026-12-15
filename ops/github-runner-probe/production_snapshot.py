"""Private output is encrypted by the runner before logging. GET/SELECT only."""
import json,os,sqlite3,urllib.request,urllib.error
from pathlib import Path
result={}
env={}
for entry in Path('/proc/1/environ').read_bytes().split(b'\0'):
    if b'=' in entry:
        k,v=entry.split(b'=',1);env[k.decode()]=v.decode()
properties={}
config=Path('/app/config.properties')
if config.exists():
    for line in config.read_text().splitlines():
        if line.strip() and not line.lstrip().startswith(('#','!')) and '=' in line:
            k,v=line.split('=',1);properties[k.strip()]=v.strip()
def setting(k):return env.get(k,os.environ.get(k,properties.get(k,'')))
class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args):raise ValueError('Redirect refused')
opener=urllib.request.build_opener(NoRedirect())
def get(url,headers=None):
    with opener.open(urllib.request.Request(url,method='GET',headers=headers or {}),timeout=12) as r:return json.load(r)
def attempt(name,fn):
    try:result[name]=fn()
    except urllib.error.HTTPError as e:result[name]={'error':'http','status':e.code}
    except Exception as e:result[name]={'error':type(e).__name__}
for name,path in [('health','/api/health'),('heartbeat','/api/heartbeat'),('paused','/api/trading/paused'),('behavior','/api/bot/behavior')]:
    attempt(name,lambda path=path:get('http://127.0.0.1:8080'+path))
result['admin_token_configured']=len(setting('TRADING_ADMIN_TOKEN'))>=32
maintenance=Path('/data/deployment-maintenance.json')
result['maintenance_marker']=json.loads(maintenance.read_text()) if maintenance.exists() else None
flags=['BROKERS','DATA_DIR','APCA_API_BASE_URL','SCALP_ENABLED','ATR_STOPS_ENABLED',
 'ATR_SIZING_ENABLED','CORRELATION_CAP_ENABLED','EARNINGS_BLACKOUT_ENABLED','TIME_STOP_ENABLED',
 'REGIME_STRICT_ROUTING_ENABLED','POST_LOSS_COOLDOWN_ENABLED','CIRCUIT_BREAKER_ENABLED',
 'EXPECTANCY_GATE_ENABLED','VOLUME_PROFILE_ENABLED','ALPHA_VANTAGE_ENABLED','EOD_EXIT_ENABLED',
 'MAIN_BULLISH_SYMBOLS','MAIN_BEARISH_SYMBOLS','MAIN_RISK_PER_TRADE_PERCENT','MAX_POSITION_PERCENT']
result['settings']={k:setting(k) for k in flags}
base=setting('APCA_API_BASE_URL').rstrip('/')
if base!='https://api.alpaca.markets':raise ValueError('Live endpoint not verified')
headers={'APCA-API-KEY-ID':setting('APCA_API_KEY_ID'),'APCA-API-SECRET-KEY':setting('APCA_API_SECRET_KEY')}
def account():
    a=get(base+'/v2/account',headers)
    fields=['status','equity','cash','buying_power','portfolio_value','last_equity',
      'trading_blocked','account_blocked','pattern_day_trader','daytrade_count']
    return {k:a.get(k) for k in fields}
attempt('account',account)
for name,path in [('positions','/v2/positions'),('orders','/v2/orders?status=open&nested=true&limit=500'),
 ('recent_orders','/v2/orders?status=all&nested=true&limit=100'),('clock','/v2/clock')]:
    attempt(name,lambda path=path:get(base+path,headers))
db=sqlite3.connect('file:/data/trades.db?mode=ro',uri=True,timeout=5);db.row_factory=sqlite3.Row
db.execute('PRAGMA query_only=ON')
tables=[r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table'")]
result['db']={'integrity':db.execute('PRAGMA quick_check').fetchone()[0],'tables':tables}
if 'trades' in tables:
    result['db']['columns']=[r[1] for r in db.execute('PRAGMA table_info(trades)')]
    result['db']['open_trades']=[dict(r) for r in db.execute("SELECT * FROM trades WHERE status='OPEN' LIMIT 100")]
    result['db']['recent_trades']=[dict(r) for r in db.execute('SELECT * FROM trades ORDER BY id DESC LIMIT 20')]
    result['db']['summary']=[dict(r) for r in db.execute('SELECT status,COUNT(*) AS n,SUM(pnl) AS pnl FROM trades GROUP BY status')]
    result['db']['daily']=[dict(r) for r in db.execute("SELECT substr(exit_time,1,10) AS day,COUNT(*) AS n,SUM(pnl) AS pnl FROM trades WHERE exit_time IS NOT NULL GROUP BY day ORDER BY day DESC LIMIT 30")]
for table in ['broker_entry_intents','broker_exit_intents','system_events','bot_state']:
    if table in tables:result['db'][table]=[dict(r) for r in db.execute('SELECT * FROM '+table+' ORDER BY rowid DESC LIMIT 20')]
result['db']['terminal_audit']=[dict(r) for r in db.execute("""
    SELECT broker,status,exit_time IS NULL AS missing_time,exit_price IS NULL AS missing_price,
           pnl IS NULL AS missing_pnl,entry_client_order_id IS NULL AS no_client,
           entry_client_order_id IN (SELECT client_order_id FROM broker_entry_intents
             UNION SELECT client_order_id FROM broker_exit_intents) AS linked,
           COUNT(*) AS records,MIN(id) AS earliest,MAX(id) AS latest
      FROM trades WHERE status IS NOT 'CLOSED'
      GROUP BY broker,status,missing_time,missing_price,missing_pnl,no_client,linked LIMIT 50""")]
result['db']['exceptions']=[dict(r) for r in db.execute("""
    SELECT * FROM trades WHERE status IS NOT 'CLOSED' ORDER BY id LIMIT 50""")]
db.close()
result['completed']=True
print(json.dumps(result,separators=(',',':')))
