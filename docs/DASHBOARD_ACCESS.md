# Dashboard access

Use the embedded dashboard on the HTTPS origin of the bot. Reload existing tabs after an upgrade.
Sign in with the separately provisioned dashboard token. Alpaca credentials are never used for dashboard login.

* TRADING_VIEW_TOKEN is an optional independent view credential. TRADING_ADMIN_TOKEN remains supported.
  Each must be at least 32 characters. Provision random values as deployment secrets only.
* The login form exchanges the submitted credential for a server-side view session. The browser receives
  an opaque Secure, HttpOnly, SameSite=Strict host cookie, valid for eight hours or until logout or restart.
  Losing a browser session does not stop the trading engine. Use Sign out on shared devices.
* Read sessions allow dashboard data and same-origin simulations. Trading commands still require an explicit
  admin Bearer header. API integrations must send Bearer credentials directly, never in a URL.
* WebSocket subscriptions require a live session and matching origin. The browser should connect to
  the dashboard host. Local Vite proxies HTTP and WebSocket to the loopback backend.
* Anonymous health checks return only service status and time. The evaluation check returns timestamps
  only for a verified unpaused, complete scan. Detailed health, metrics, exports and diagnostics require login.
* Production probes keep the dashboard credential on the machine. A successful release verifies protected
  heartbeat and pause reads and restores the operator pause state. Check release logs for completion.
  Hosting an older dashboard build separately is unsupported. The legacy web container redirects to Fly.
