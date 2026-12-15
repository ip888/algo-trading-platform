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
