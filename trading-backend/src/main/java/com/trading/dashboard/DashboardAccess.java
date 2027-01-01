package com.trading.dashboard;

import com.trading.websocket.TradingWebSocketHandler;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.ForbiddenResponse;
import io.javalin.http.UnauthorizedResponse;
import io.javalin.websocket.WsConnectContext;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Opaque read sessions. Only explicit Bearer credentials authorize trading commands. */
public final class DashboardAccess {
    static final String COOKIE = "__Host-trading-view";
    static final Duration LIFE = Duration.ofHours(8);
    private static final String VERIFIED = "dashboard.authorized";
    private static final int MAX_SESSIONS = 32;
    private final SecureRandom random = new SecureRandom();
    private final Map<String,View> sessions = new ConcurrentHashMap<>();
    private final Clock clock;
    private final String admin, viewer;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("dashboard-expiry").factory());

    private static final class View {
        final long until;
        final Map<String,WsConnectContext> sockets = new ConcurrentHashMap<>();
        View(long until) { this.until=until; }
    }

    DashboardAccess(String admin, String viewer, Clock clock) {
        this.admin=admin;
        this.viewer=viewer;
        this.clock=clock;
    }

    public static boolean verified(Context ctx) { return Boolean.TRUE.equals(ctx.attribute(VERIFIED)); }

    private static boolean sameOrigin(String origin, String host) {
        if (host==null || origin==null) return false;
        return origin.equals("https://"+host)
                || (host.matches("(localhost|127[.]0[.]0[.]1)(:[0-9]+)?") && origin.equals("http://"+host));
    }

    private View view(String id) {
        if (id==null) return null;
        View v=sessions.get(id);
        return v!=null && clock.millis()<v.until ? v : null;
    }

    private void revoke(String id) {
        if (id==null) return;
        View v=sessions.remove(id);
        if (v!=null) for (var socket:v.sockets.values()) {
            try { socket.closeSession(1008,"Sign in again"); }
            catch (RuntimeException ignored) { /* transport already closed */ }
        }
    }

    private void expire() {
        sessions.forEach((id,v)-> { if (clock.millis()>=v.until) revoke(id); });
    }

    private static void setCookie(Context ctx,String id,long seconds) {
        ctx.header("Set-Cookie", COOKIE+"="+id+"; Path=/; Max-Age="+seconds+"; Secure; HttpOnly; SameSite=Strict");
    }

    private synchronized void login(Context ctx) {
        if (!sameOrigin(ctx.header("Origin"),ctx.header("Host"))) throw new ForbiddenResponse();
        expire();
        revoke(ctx.cookie(COOKIE));
        if (sessions.size()>=MAX_SESSIONS) throw new io.javalin.http.ServiceUnavailableResponse();
        byte[] nonce=new byte[32];
        random.nextBytes(nonce);
        String id=Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
        sessions.put(id,new View(clock.millis()+LIFE.toMillis()));
        setCookie(ctx,id,LIFE.toSeconds());
        ctx.status(204);
    }

    private void guard(Context ctx) {
        String route=ctx.endpointHandlerPath();
        String method=ctx.req().getMethod();
        boolean read=method.equals("GET") || method.equals("HEAD");
        // Javalin reports static files and SPA fallbacks as "*". Only the login
        // shell and its built assets are public. A concrete handler never matches this.
        if (read && route.equals("*") && (Set.of("/","/index.html","/vite.svg").contains(ctx.path())
                || ctx.path().matches("/assets/[A-Za-z0-9_-]+[.](js|css|svg|woff2?)"))) return;
        String origin=ctx.header("Origin");
        if (origin!=null && !sameOrigin(origin,ctx.header("Host"))) throw new ForbiddenResponse();
        String bearer=ctx.header("Authorization");
        boolean owner=TradingApiAuthorization.isAuthorized(bearer,admin);
        boolean reader=owner || TradingApiAuthorization.isAuthorized(bearer,viewer);
        boolean session=bearer==null && view(ctx.cookie(COOKIE))!=null;
        if (read && route.equals("/api/health")) {
            ctx.attribute(VERIFIED,reader || session);
            return;
        }
        if (read && route.equals("/api/health/evaluation")) return;
        if (method.equals("POST") && route.equals("/api/session")) {
            if (!reader) throw new UnauthorizedResponse();
            return;
        }
        if (method.equals("DELETE") && route.equals("/api/session")) {
            if (!sameOrigin(origin,ctx.header("Host"))) throw new ForbiddenResponse();
            return; // idempotent logout, can only invalidate the current browser cookie
        }
        if (read || (method.equals("POST") && route.equals("/api/backtest") && sameOrigin(origin,ctx.header("Host")))) {
            if (reader || session) return;
        } else if (owner) return;
        throw new UnauthorizedResponse();
    }

    void install(Javalin app) {
        app.before(ctx->{
            ctx.header("Cache-Control","no-store");
            ctx.header("X-Content-Type-Options","nosniff");
            ctx.header("Referrer-Policy","no-referrer");
            ctx.header("Content-Security-Policy","frame-ancestors 'none'; base-uri 'none'; object-src 'none'; script-src 'self'");
        });
        app.beforeMatched(this::guard);
        app.post("/api/session",this::login);
        app.get("/api/session",ctx->ctx.status(204));
        app.delete("/api/session",ctx->{
            revoke(ctx.cookie(COOKIE));
            setCookie(ctx,"",0);
            ctx.status(204);
        });
        app.wsBeforeUpgrade(ctx->{
            if (!sameOrigin(ctx.header("Origin"),ctx.header("Host"))) throw new ForbiddenResponse();
            if (view(ctx.cookie(COOKIE))==null) throw new UnauthorizedResponse();
        });
        app.ws("/trading",ws->{
            ws.onConnect(ctx->{
                String id=ctx.cookie(COOKIE);
                var v=view(id);
                if (v==null) { ctx.closeSession(1008,"Sign in again"); return; }
                v.sockets.put(ctx.sessionId(),ctx);
                if (view(id)!=v) { ctx.closeSession(1008,"Sign in again"); return; }
                TradingWebSocketHandler.onConnect(ctx);
            });
            ws.onMessage(ctx->{
                if (view(ctx.cookie(COOKIE))==null) ctx.closeSession(1008,"Sign in again");
                else TradingWebSocketHandler.onMessage(ctx);
            });
            ws.onClose(ctx->{
                var v=view(ctx.cookie(COOKIE));
                if (v!=null) v.sockets.remove(ctx.sessionId());
                TradingWebSocketHandler.onClose(ctx);
            });
            ws.onError(TradingWebSocketHandler::onError);
        });
        timer.scheduleAtFixedRate(this::expire,1,1,TimeUnit.SECONDS);
        app.events(e->e.serverStopping(()->{
            timer.shutdownNow();
            sessions.keySet().forEach(this::revoke);
        }));
    }
}
