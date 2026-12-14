package dev.casesignal.ops;

import dev.casesignal.json.Json;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Bounded read-only load probe. Requires an authorized workspace key in the environment. */
public final class LoadProbe {
    private LoadProbe() { }
    public static void main(String[] args) throws Exception {
        if(args.length!=1)throw new IllegalArgumentException("Provide one authorized service origin");
        URI origin=URI.create(args[0]);
        if(origin.getHost()==null || origin.getRawUserInfo()!=null || origin.getRawQuery()!=null || origin.getRawFragment()!=null || !(origin.getScheme().equals("https") || (origin.getScheme().equals("http") && Set.of("localhost","127.0.0.1").contains(origin.getHost()))))throw new IllegalArgumentException("Use HTTPS or a loopback origin");
        String token=System.getenv("CASESIGNAL_PROBE_KEY");
        if(token==null || !token.startsWith("cs_"))throw new IllegalArgumentException("Set CASESIGNAL_PROBE_KEY to an authorized service key");
        HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        ExecutorService pool=Executors.newFixedThreadPool(8);
        List<Future<Long>> requests=new ArrayList<>();long started=System.nanoTime();
        try {
            for(int i=0;i<240;i++)requests.add(pool.submit(()->{
                long requestStart=System.nanoTime();
                HttpRequest request=HttpRequest.newBuilder(origin.resolve("/api/overview")).timeout(Duration.ofSeconds(15)).header("Authorization","Bearer "+token).GET().build();
                HttpResponse<Void> response=client.send(request,HttpResponse.BodyHandlers.discarding());
                if(response.statusCode()!=200)throw new IllegalStateException("Probe failed with HTTP "+response.statusCode());
                return (System.nanoTime()-requestStart)/1_000_000;
            }));
            List<Long> durations=new ArrayList<>();for(Future<Long> request:requests)durations.add(request.get());
            durations.sort(Long::compareTo);
            double seconds=(System.nanoTime()-started)/1_000_000_000.0;
            System.out.println(Json.write(Map.of("requests",240,"concurrency",8,"errors",0,"p50Ms",durations.get(119),"p95Ms",durations.get(227),"p99Ms",durations.get(237),"elapsedSeconds",seconds,"requestsPerSecond",240/seconds,"scope","authenticated overview reads; fixture and hardware dependent")));
        } finally {pool.shutdownNow();}
    }
}
