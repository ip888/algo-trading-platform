import { useEffect, useState } from 'react';
import { CONFIG } from '../config';

type Counts = Record<string, number>;
interface Session {
  status: string;
  evaluated?: number;
  completed: number;
  failed: number;
  errors: number;
  buy: number | null;
  sell: number | null;
  hold: number;
  buyAttempts: number | null;
  staleOrInvalid: number;
  missing: number;
  lastCompleted?: string;
  detailStart?: string;
  detailedCycles: number;
  lastOutcome?: string;
  partial: boolean;
  cycleStops: Counts;
  rejections: Counts;
  volatilitySources?: Counts;
  entryPhases?: Counts;
  entryBarEvents?: Counts;
  lastEntryPhase?: string | null;
  buySignalsBySource?: Counts;
  lastScanSource?: string | null;
  volatilityDetails?: Counts;
  recordedRegimes?: Counts;
  unknownBuyCycles?: number;
  unknownBuyBlocksFirst11Minutes?: number;
  lastUnknownBuyCycle?: string | null;
  regimeScanWarnings?: Counts;
  buyRegimeStops?: Counts;
  fractionalLimits?: Counts;
  recoveredMinutes?: number;
  explanation: string;
  capitalUtilizationAvailable?: boolean;
  postClose?: {status: string; outcome: string | null; observedAt: string | null};
}

const time = (iso?: string) => iso ? new Date(iso).toLocaleTimeString('en-US',
  { timeZone: 'America/New_York', hour12: false }) + ' ET' : '—';
const reasons = (items: Counts) => Object.entries(items).sort((a,b) => b[1]-a[1])
  .map(([key,value]) => key.replaceAll('_',' ') + ' × ' + value).join(' · ');

export function SessionDiagnostics() {
  const [data, setData] = useState<Session | null>(null);
  useEffect(() => {
    let active = true;
    let timer: ReturnType<typeof setTimeout>;
    const refresh = async () => {
      try {
        const response = await fetch(CONFIG.API_BASE_URL + '/api/diagnostics/session',
          {cache: 'no-store', signal: AbortSignal.timeout(10000)});
        if (!response.ok) throw Error();
        const session = await response.json();
        if (active) setData(session);
      } catch {
        if (active) setData({status:'UNAVAILABLE'} as Session);
      } finally {
        if (active) timer = setTimeout(refresh, 15000);
      }
    };
    void refresh();
    return () => { active = false; clearTimeout(timer); };
  }, []);

  return <section style={{background:'#101b2c',padding:16,borderRadius:10,color:'#cbd5e1',fontSize:13,lineHeight:1.65}}>
    <strong>Session activity</strong> · <span style={{color:data?.status === 'OBSERVED' ? '#5eead4' : '#fcd34d'}}>
      {data?.status ?? 'Loading…'}</span>
    {data?.evaluated != null && <>
      <div>Last completed {time(data.lastCompleted)} · Latest outcome {data.lastOutcome ?? '—'}</div>
      <div style={{display:'flex',flexWrap:'wrap',gap:'6px 18px',margin:'10px 0'}}>
        {Object.entries({'Cycles':data.completed,Failed:data.failed,Evaluations:data.evaluated,
          HOLD:data.hold,'Stale / invalid':data.staleOrInvalid,Missing:data.missing,Errors:data.errors})
          .map(([label,value]) => <span key={label}>{label} <strong>{value}</strong></span>)}
      </div>
      {data.partial && <div style={{color:'#fcd34d'}}>Partial coverage · Detailed cycles {data.detailedCycles} · First {time(data.detailStart)}</div>}
      <div>BUY <b>{data.buy ?? '—'}</b> · SELL <b>{data.sell ?? '—'}</b> · Buy attempts <b>{data.buyAttempts ?? '—'}</b></div>
      <div>{data.explanation}</div>
      {reasons(data.cycleStops) && <div>Cycle stops · {reasons(data.cycleStops)}</div>}
      {data.volatilitySources && reasons(data.volatilitySources) && <div>Volatility source by cycle · {reasons(data.volatilitySources)}</div>}
      {data.lastEntryPhase && <div>Last entry scan · {data.lastEntryPhase.replaceAll('_',' ')}</div>}
      {data.entryPhases && reasons(data.entryPhases) && <div>Entry scan phases · {reasons(data.entryPhases)}</div>}
      {data.entryBarEvents && reasons(data.entryBarEvents) && <div>Entry bar events · {reasons(data.entryBarEvents)}</div>}
      {data.lastScanSource && <div>Last cycle source · {data.lastScanSource.replaceAll('_',' ')}</div>}
      {data.buySignalsBySource && reasons(data.buySignalsBySource) && <div>BUY signals by cycle source · {reasons(data.buySignalsBySource)}</div>}
      {data.volatilityDetails && reasons(data.volatilityDetails) && <div>Volatility checks · {reasons(data.volatilityDetails)}</div>}
      {data.recordedRegimes && reasons(data.recordedRegimes) && <div>Recorded regimes · {reasons(data.recordedRegimes)}</div>}
      {!!data.unknownBuyCycles && data.lastUnknownBuyCycle && <div>
        Unknown regime blocked BUY in {data.unknownBuyCycles} cycle(s) · Last {time(data.lastUnknownBuyCycle)}
        {data.unknownBuyBlocksFirst11Minutes != null && <> · Blocks in first 11 minutes {data.unknownBuyBlocksFirst11Minutes}</>}
      </div>}
      {data.regimeScanWarnings && reasons(data.regimeScanWarnings) && <div>Regime checks by cycle · {reasons(data.regimeScanWarnings)}</div>}
      {data.buyRegimeStops && reasons(data.buyRegimeStops) && <div>BUY signals blocked by regime · {reasons(data.buyRegimeStops)}</div>}
      {data.fractionalLimits && reasons(data.fractionalLimits) && <div>First limit below one share (included in FRACTIONAL) · {reasons(data.fractionalLimits)}</div>}
      {!!data.recoveredMinutes && <div>Recovered minute bars · {data.recoveredMinutes}</div>}
      {reasons(data.rejections) && <div>Skipped checks · {reasons(data.rejections)}</div>}
      {data.capitalUtilizationAvailable === false && <div>Capital utilization requires an owner-only account snapshot.</div>}
    </>}
    {data?.postClose && <div style={{marginTop:8,color:data.postClose.status === 'OBSERVED' &&
      data.postClose.outcome === 'EOD_BROKER_FLAT' ? '#5eead4' :
      data.postClose.outcome === 'EOD_MISSED_CLOSE' ? '#fda4af' : '#fcd34d'}}>
      After-close check · {data.postClose.status} · {data.postClose.outcome?.replaceAll('_',' ') ?? 'Unconfirmed'}
      {data.postClose.observedAt && <> · {time(data.postClose.observedAt)}</>}
    </div>}
  </section>;
}
