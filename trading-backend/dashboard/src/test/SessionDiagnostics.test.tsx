import { afterEach, expect, it, vi } from 'vitest';
import { render, screen, cleanup } from '@testing-library/react';
import { SessionDiagnostics } from '../components/SessionDiagnostics';

afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

it('does not invent a signal split for older cycles', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok:true, json:async()=>({
    status:'PARTIAL', evaluated:10, hold:9, partial:true, detailedCycles:0,
    cycleStops:{}, rejections:{}, buy:null, sell:null, buyAttempts:null
  })}));
  render(<SessionDiagnostics />);
  expect(await screen.findByText(/Partial coverage/)).toBeTruthy();
  expect(screen.getAllByText('—')).toHaveLength(3);
});

it('reports lost telemetry separately from zero trades', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ok:false}));
  render(<SessionDiagnostics />);
  expect(await screen.findByText('UNAVAILABLE')).toBeTruthy();
  expect(screen.queryByText('0')).toBeNull();
});

it('shows after-close problem separately from the regular session status', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ok:true, json:async()=>({
    status:'OBSERVED', evaluated:1, completed:1, failed:0, partial:false,
    detailedCycles:1, cycleStops:{}, rejections:{}, buy:0, sell:0, buyAttempts:0,
    postClose:{status:'OBSERVED', outcome:'EOD_MISSED_CLOSE', observedAt:'2026-12-16T21:00:20Z'}
  })}));
  render(<SessionDiagnostics />);
  expect(await screen.findByText(/After-close check.*EOD MISSED CLOSE/)).toBeTruthy();
});

it('does not infer utilization when only public cycle evidence is available', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ok:true, json:async()=>({
    status:'OBSERVED', evaluated:1, completed:1, failed:0, partial:false,
    detailedCycles:1, cycleStops:{}, rejections:{FINAL_AFFORDABILITY:1}, buy:1, sell:0, buyAttempts:0,
    capitalUtilizationAvailable:false
  })}));
  render(<SessionDiagnostics />);
  expect(await screen.findByText(/Capital utilization requires an owner-only account snapshot/)).toBeTruthy();
  expect(screen.getByText(/FINAL AFFORDABILITY × 1/)).toBeTruthy();
});

it('separates regime scan warnings from blocked BUY signals', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ok:true, json:async()=>({
    status:'OBSERVED', evaluated:3, completed:1, failed:0, partial:false,
    detailedCycles:1, cycleStops:{}, rejections:{ANALYSIS_STALE:3,FRACTIONAL:1}, buy:3, sell:0, buyAttempts:0,
    volatilitySources:{SPY_REALIZED:1}, fractionalLimits:{SIZE_PARITY:1}, recoveredMinutes:2,
    regimeScanWarnings:{REGIME_NO_VOLATILITY:1}, buyRegimeStops:{BUY_REGIME_UNKNOWN:2}
  })}));
  render(<SessionDiagnostics />);
  expect(await screen.findByText(/Regime checks by cycle.*REGIME NO VOLATILITY × 1/)).toBeTruthy();
  expect(screen.getByText(/BUY signals blocked by regime.*BUY REGIME UNKNOWN × 2/)).toBeTruthy();
  expect(screen.getByText(/Volatility source by cycle.*SPY REALIZED × 1/)).toBeTruthy();
  expect(screen.getByText(/included in FRACTIONAL.*SIZE PARITY × 1/)).toBeTruthy();
  expect(screen.getByText(/Recovered minute bars · 2/)).toBeTruthy();
  expect(screen.getByText(/Skipped checks.*ANALYSIS STALE × 3/)).toBeTruthy();
});
