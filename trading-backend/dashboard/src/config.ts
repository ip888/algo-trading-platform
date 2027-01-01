// Both Vite and the deployed dashboard proxy on the page origin.
export const CONFIG = {
  API_BASE_URL: '',
  WS_URL: (window.location.protocol === 'https:' ? 'wss://' : 'ws://') + window.location.host + '/trading',
  CORTEX_URL: 'https://watchdog-worker.ihorpetroff.workers.dev'
};
