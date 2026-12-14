package dev.casesignal.security;

import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PostgresAuthTest {
    @Test void postgresPersistsSessionsKeysAndRevocationAcrossInstances() {
        String url=System.getenv("CASESIGNAL_TEST_JDBC_URL");
        assumeTrue(url!=null && url.startsWith("jdbc:postgresql:"));
        Properties properties=new Properties();
        properties.setProperty("user",System.getenv("CASESIGNAL_TEST_DB_USER"));
        properties.setProperty("password",System.getenv("CASESIGNAL_TEST_DB_PASSWORD"));
        AuthStore first=new AuthStore(url,properties,Clock.systemUTC());
        String tenant="auth-"+UUID.randomUUID().toString().substring(0,12);
        String password="A synthetic PostgreSQL test password 123!";
        Principal admin=first.bootstrap(tenant,"admin",password);
        Principal agent=first.createUser(admin,"operator",password,Role.AGENT);
        AuthStore.Session session=first.login(tenant,"operator",password);
        String key=(String)first.issueKey(admin,"postgres-ingest",Role.INGESTOR,1).get("token");
        AuthStore second=new AuthStore(url,properties,Clock.systemUTC());
        assertEquals(agent.userId(),second.authenticateSession(session.token()).principal().userId());
        assertEquals(tenant,second.authenticateKey(key).tenantId());
        second.updateUser(admin,agent.userId(),Role.VIEWER,true);
        assertThrows(AuthException.class,()->first.authenticateSession(session.token()));
        second.changePassword(admin,password,"A rotated PostgreSQL password 456!");
        assertThrows(AuthException.class,()->first.authenticateKey(key));
    }
}
