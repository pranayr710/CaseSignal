package dev.casesignal.api;

import dev.casesignal.data.DatasetGenerator;
import dev.casesignal.detect.DetectorConfig;
import dev.casesignal.json.Json;
import dev.casesignal.security.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class SecureHttpApiTest {
    @TempDir Path directory;
    private static final String PASSWORD="A secure example passphrase 123!";
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private AuthStore identities; private TenantRegistry tenants; private HttpApi server; private String base;
    private Principal alpha; private Principal beta;
    private record Login(String cookie,String csrf) { }

    @BeforeEach void start() throws Exception {
        identities=new AuthStore("jdbc:sqlite:"+directory.resolve("identity.db"),new Properties(),Clock.systemUTC());
        alpha=identities.bootstrap("alpha","admin",PASSWORD); beta=identities.bootstrap("beta","admin",PASSWORD);
        tenants=new TenantRegistry("jdbc:sqlite:"+directory.resolve("events.db"),new Properties(),Clock.systemUTC(),DetectorConfig.DEFAULT,10);
        AuthService security=new AuthService(identities,false,Set.of("http://127.0.0.1:0"),Clock.systemUTC());
        server=new HttpApi(tenants,security,DatasetGenerator.generate(),"127.0.0.1",0,true); server.start();
        base="http://127.0.0.1:"+server.port();
    }
    @AfterEach void stop() { if(server!=null)server.stop(); if(tenants!=null)tenants.close(); }
    private HttpResponse<String> request(String method,String path,Object data,Login login,String bearer,Map<String,String> extra) throws Exception {
        HttpRequest.Builder b=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(20));
        if(login!=null){b.header("Cookie",login.cookie()); if(login.csrf()!=null)b.header("X-CSRF-Token",login.csrf());}
        if(bearer!=null)b.header("Authorization","Bearer "+bearer);
        extra.forEach(b::header);
        if(data!=null)b.header("Content-Type","application/json");
        b.method(method,data==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(Json.write(data)));
        return client.send(b.build(),HttpResponse.BodyHandlers.ofString());
    }
    private HttpResponse<String> get(String path,Login login) throws Exception {return request("GET",path,null,login,null,Map.of());}
    private HttpResponse<String> post(String path,Object body,Login login) throws Exception {return request("POST",path,body,login,null,Map.of());}
    private Login login(String tenant,String user) throws Exception {
        HttpResponse<String> result=post("/api/auth/login",Map.of("tenant",tenant,"username",user,"password",PASSWORD),null);
        assertEquals(200,result.statusCode(),result.body());
        String cookie=result.headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(cookie.contains("HttpOnly"));assertTrue(cookie.contains("SameSite=Strict"));
        return new Login(cookie.substring(0,cookie.indexOf(';')),(String)Json.parseObject(result.body()).get("csrfToken"));
    }
    @SuppressWarnings("unchecked") private List<Map<String,Object>> rows(HttpResponse<String> response,String name){return (List<Map<String,Object>>)Json.parseObject(response.body()).get(name);}

    @Test void unauthenticatedAndCrossTenantAccessIsDenied() throws Exception {
        assertEquals(401,get("/api/cases",null).statusCode());
        Login first=login("alpha","admin"), second=login("beta","admin");
        assertEquals(200,post("/api/replay",Map.of(),first).statusCode());
        assertEquals(100,rows(get("/api/cases",first),"cases").size());
        HttpResponse<String> hidden=request("GET","/api/cases",null,second,null,Map.of("X-Tenant-ID","alpha"));
        assertEquals(0,rows(hidden,"cases").size());
        String incident=(String)rows(get("/api/incidents",first),"incidents").get(0).get("incidentId");
        assertEquals(404,get("/api/incidents/"+incident,second).statusCode());
        assertEquals(404,post("/api/incidents/"+incident+"/resolve",Map.of(),second).statusCode());
    }
    @Test void csrfAndOriginsAreCheckedBeforeMutations() throws Exception {
        Login signed=login("alpha","admin");
        assertEquals(403,post("/api/replay",Map.of(),new Login(signed.cookie(),null)).statusCode());
        assertEquals(403,request("POST","/api/replay",Map.of(),signed,null,Map.of("Origin","https://attacker.invalid")).statusCode());
        assertEquals(403,request("POST","/api/replay",Map.of(),signed,null,Map.of("Origin","null")).statusCode());
        assertEquals(200,post("/api/replay",Map.of(),signed).statusCode());
    }
    @Test void rolesLimitWorkflowAndServiceIntake() throws Exception {
        identities.createUser(alpha,"reader",PASSWORD,Role.VIEWER);
        Login reader=login("alpha","reader"); assertEquals(200,get("/api/incidents",reader).statusCode());
        assertEquals(403,post("/api/replay",Map.of(),reader).statusCode());
        assertEquals(403,get("/api/admin/users",reader).statusCode());
        String key=(String)identities.issueKey(alpha,"intake",Role.INGESTOR,1).get("token");
        assertEquals(403,request("GET","/api/cases",null,null,key,Map.of()).statusCode());
        Map<String,Object> support=Map.of("caseId","api-case","customerId","customer-1","product","Checkout","errorCode","PAY-503","provider","gateway-a","subject","Gateway unavailable","description","Payment failed","createdAt","2026-03-10T10:00:00Z","channel","salesforce");
        assertEquals(200,request("POST","/api/cases",Map.of("cases",List.of(support)),null,key,Map.of()).statusCode());
        assertEquals(403,request("POST","/api/incidents/unknown/resolve",Map.of(),null,key,Map.of()).statusCode());
    }
    @Test void auditActorComesFromCredentialRatherThanPayload() throws Exception {
        Login signed=login("alpha","admin"); post("/api/replay",Map.of(),signed);
        String incident=(String)rows(get("/api/incidents",signed),"incidents").get(0).get("incidentId");
        String support=(String)rows(get("/api/incidents/"+incident,signed),"links").get(0).get("caseId");
        assertEquals(409,post("/api/incidents/"+incident+"/links/"+support+"/confirm",Map.of("expectedRevision",99),signed).statusCode());
        HttpResponse<String> decision=post("/api/incidents/"+incident+"/links/"+support+"/confirm",Map.of("agent","forged-admin","expectedRevision",1),signed);
        assertEquals(200,decision.statusCode(),decision.body());
        assertEquals("admin",Json.parseObject(decision.body()).get("decidedBy"));
    }
    @Test void logoutRevokesSessionAndMetricsRequireAdministrator() throws Exception {
        Login signed=login("alpha","admin"); assertEquals(200,get("/metrics",signed).statusCode());
        assertTrue(get("/metrics",signed).body().contains("casesignal_http_requests_total"));
        assertEquals(401,get("/metrics",null).statusCode());
        assertEquals(200,post("/api/auth/logout",Map.of(),signed).statusCode());
        assertEquals(401,get("/api/auth/me",signed).statusCode());
        assertEquals(200,get("/live",null).statusCode());assertEquals(200,get("/ready",null).statusCode());
    }
    @Test void concurrentReadersRemainTenantIsolatedAndBounded() throws Exception {
        Login first=login("alpha","admin"),second=login("beta","admin");post("/api/replay",Map.of(),first);
        ExecutorService pool=Executors.newFixedThreadPool(12);
        try {
            List<Future<Integer>> futures=new ArrayList<>();
            for(int i=0;i<60;i++){boolean alphaRequest=i%2==0;futures.add(pool.submit(()->rows(get("/api/cases",alphaRequest?first:second),"cases").size()));}
            for(int i=0;i<futures.size();i++)assertEquals(i%2==0?100:0,futures.get(i).get(30,TimeUnit.SECONDS));
        }finally{pool.shutdownNow();}
    }
    @Test void invalidHostCannotUseTheLoopbackServer() throws Exception {
        try(Socket socket=new Socket("127.0.0.1",server.port())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write("GET /live HTTP/1.1\r\nHost: attacker.invalid\r\nConnection: close\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            String result=new String(socket.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(result.startsWith("HTTP/1.1 403"),result);
        }
    }
}
