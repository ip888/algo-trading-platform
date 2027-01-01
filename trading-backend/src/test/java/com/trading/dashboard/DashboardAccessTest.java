package com.trading.dashboard;

import io.javalin.Javalin;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

class DashboardAccessTest {
    private static final String OWNER="a".repeat(40), VIEW="b".repeat(40);
    private final HttpClient client=HttpClient.newHttpClient();
    private final Javalin app=Javalin.create(c -> {
        c.staticFiles.add("/public");
        c.spaRoot.addFile("/", "/public/index.html");
    });
    private String origin;
    private final java.util.List<String[]> routes=new java.util.ArrayList<>();

    @BeforeEach void start() throws Exception {
        new DashboardAccess(OWNER,VIEW,Clock.systemUTC()).install(app);
        // Use inert endpoints for every registered production path, including commands.
        var root=Path.of("src/main/java/com/trading");
        var routesPattern=Pattern.compile("app[.](get|post|put|patch|delete)\\(\"([^\"]+)\"");
        for (String file:java.util.List.of("dashboard/DashboardServer","api/controller/DashboardController","api/controller/BacktestController")) {
            var matches=routesPattern.matcher(Files.readString(root.resolve(file+".java")));
            while(matches.find()) {
                String method=matches.group(1).toUpperCase(), route=matches.group(2);
                app.addHttpHandler(io.javalin.http.HandlerType.valueOf(method),route,c->c.result("sensitive"));
                routes.add(new String[]{method,route.replace("{symbol}","TEST")});
            }
        }
        app.get("/future",c->c.result("sensitive"));
        app.start("127.0.0.1",0);
        origin="http://127.0.0.1:"+app.port();
    }
    @AfterEach void stop() { app.stop(); client.close(); }
    HttpResponse<String> call(String method,String path,String token,String cookie,String source) throws Exception {
        var b=HttpRequest.newBuilder(URI.create(origin+path)).timeout(Duration.ofSeconds(4))
                .method(method,HttpRequest.BodyPublishers.noBody());
        if (token!=null) b.header("Authorization","Bearer "+token);
        if (cookie!=null) b.header("Cookie",cookie);
        if (source!=null) b.header("Origin",source);
        return client.send(b.build(),HttpResponse.BodyHandlers.ofString());
    }
    String login() throws Exception {
        var result=call("POST","/api/session",VIEW,null,origin);
        assertEquals(204,result.statusCode(),result.body());
        var header=result.headers().firstValue("Set-Cookie").orElseThrow();
        for(String flag:new String[]{"HttpOnly","Secure","SameSite=Strict","Path=/","Max-Age=28800"})
            assertTrue(header.contains(flag));
        assertFalse(header.contains(VIEW));
        return header.split(";")[0];
    }
    @Test void anonymousRequestsNeverReachPrivateHandlers() throws Exception {
        assertTrue(routes.size()>=60);
        assertEquals(200,call("GET","/",null,null,null).statusCode());
        assertEquals(200,call("GET","/index.html",null,null,null).statusCode());
        for(var r:routes) {
            if (r[1].equals("/api/health") || r[1].equals("/api/health/evaluation")) continue;
            var response=call(r[0],r[1],null,null,null);
            assertEquals(401,response.statusCode(),r[1]);
            assertFalse(response.body().contains("sensitive"));
            assertEquals("no-store",response.headers().firstValue("Cache-Control").orElse(""));
        }
        assertEquals(401,call("GET","/future",null,null,null).statusCode());
        assertEquals(401,call("HEAD","/api/account",null,null,null).statusCode());
        assertEquals(200,call("GET","/api/health",null,null,null).statusCode());
        assertEquals(401,call("GET","/api/orders/fills","wrong",null,null).statusCode());
    }
    @Test void readSessionNeverGrantsTradingAuthority() throws Exception {
        assertEquals(401,call("POST","/api/session","bad",null,origin).statusCode());
        assertEquals(403,call("POST","/api/session",OWNER,null,"https://untrusted.invalid").statusCode());
        String cookie=login();
        assertEquals(204,call("GET","/api/session",null,cookie,null).statusCode());
        for(String path:new String[]{"/api/account","/api/orders/history","/api/orders/fills","/api/heartbeat","/metrics"}) {
            assertEquals(200,call("GET",path,null,cookie,null).statusCode());
            assertEquals(200,call("GET",path,OWNER,null,null).statusCode());
            assertEquals(200,call("GET",path,VIEW,null,null).statusCode());
            var cross=call("GET",path,null,cookie,"https://untrusted.invalid");
            assertEquals(403,cross.statusCode());
            assertTrue(cross.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
        }
        assertEquals(200,call("POST","/api/backtest",null,cookie,origin).statusCode());
        assertEquals(401,call("POST","/api/trading/pause",null,cookie,origin).statusCode());
        assertEquals(401,call("POST","/api/trading/pause",VIEW,null,origin).statusCode());
        assertEquals(200,call("POST","/api/trading/pause",OWNER,null,null).statusCode());
        assertEquals(204,call("DELETE","/api/session",null,cookie,origin).statusCode());
        assertEquals(401,call("GET","/api/account",null,cookie,null).statusCode());
    }
    private CompletableFuture<WebSocket> socket(String cookie,String source, CompletableFuture<Integer> closed) {
        var b=client.newWebSocketBuilder().header("Origin",source);
        if(cookie!=null) b.header("Cookie",cookie);
        return b.buildAsync(URI.create(origin.replace("http:","ws:")+"/trading"),new WebSocket.Listener(){
            public CompletionStage<?> onClose(WebSocket ws,int code,String reason) {
                closed.complete(code);
                return null;
            }
        });
    }
    @Test void rejectUnverifiedUpgradesAndDisconnectOnLogout() throws Exception {
        var closed=new CompletableFuture<Integer>();
        var cookie=login();
        assertThrows(ExecutionException.class,()->socket(null,origin,closed).get(4,TimeUnit.SECONDS));
        assertThrows(ExecutionException.class,()->socket(cookie,"https://untrusted.invalid",closed).get(4,TimeUnit.SECONDS));
        var ws=socket(cookie,origin,closed).get(4,TimeUnit.SECONDS);
        try {
            assertEquals(204,call("DELETE","/api/session",null,cookie,origin).statusCode());
            assertEquals(1008,closed.get(5,TimeUnit.SECONDS));
        } finally { ws.abort(); }
    }
}
