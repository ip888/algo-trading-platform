import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { WebSocketService } from '../services/WebSocketService';
import { useTradingStore } from '../store/tradingStore';

class Socket {
  static OPEN = 1;
  static all: Socket[] = [];
  readyState = 0;
  onopen?: () => void;
  onerror?: () => void;
  onmessage?: (event: {data:string}) => void;
  send = vi.fn();
  close = vi.fn();
  constructor() { Socket.all.push(this); }
}
let service: WebSocketService;
beforeEach(() => {
  vi.useFakeTimers();
  vi.stubGlobal('WebSocket', Socket);
  Socket.all = [];
  service = new WebSocketService();
  service.connect();
});
afterEach(() => {
  service.disconnect();
  vi.useRealTimers();
  vi.unstubAllGlobals();
});
it('reconnects on silent loss and accepts a real pong', () => {
  const first = Socket.all[0];
  first.readyState = 1;
  first.onopen?.();
  expect(first.send).toHaveBeenCalledWith('{"type":"ping"}');
  first.onmessage?.({data:'{"type":"pong"}'});
  expect(useTradingStore.getState().connected).toBe(true);
  vi.advanceTimersByTime(48000);
  expect(first.close).toHaveBeenCalledOnce();
  expect(useTradingStore.getState().connected).toBe(false);
  expect(Socket.all).toHaveLength(2);
  Socket.all[1].onmessage?.({data:'{"type":"pong"}'});
  expect(useTradingStore.getState().connected).toBe(true);
});
it('recovers stalled handshakes and leaves no retries after unmount', () => {
  vi.advanceTimersByTime(18000);
  expect(Socket.all).toHaveLength(2);
  Socket.all[1].onerror?.();
  service.disconnect();
  vi.advanceTimersByTime(60000);
  expect(Socket.all).toHaveLength(2);
});
