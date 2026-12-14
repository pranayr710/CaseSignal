package dev.casesignal.ops;

import dev.casesignal.security.AuthStore;
import dev.casesignal.security.Passwords;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/** Offline recovery operations. Invoke only while application instances are stopped. */
public final class RecoveryService {
    private RecoveryService() { }
    public static void quarantine(String url,Properties properties) throws SQLException {
        try(Connection c=DriverManager.getConnection(url,properties)) {
            c.setAutoCommit(false);
            try(Statement s=c.createStatement()) {
                s.executeUpdate("DELETE FROM cs_sessions");
                s.executeUpdate("UPDATE cs_api_keys SET active=0");
                s.executeUpdate("UPDATE cs_users SET active=0,failures=0,locked_until=0");
                c.commit();
            } catch(SQLException error) {c.rollback();throw error;}
        }
    }
    public static void recoverAdministrator(String url,Properties properties,String tenant,String username,String password) throws SQLException {
        AuthStore.tenant(tenant);username=AuthStore.username(username);Passwords.Hash hash=Passwords.hash(password);
        try(Connection c=DriverManager.getConnection(url,properties)) {
            c.setAutoCommit(false);
            try {
                try(PreparedStatement s=c.prepareStatement("UPDATE cs_users SET salt=?,password_hash=?,iterations=?,active=1,role='ADMIN',failures=0,locked_until=0 WHERE tenant_id=? AND username=?")) {
                    s.setString(1,hash.salt());s.setString(2,hash.digest());s.setInt(3,hash.iterations());s.setString(4,tenant);s.setString(5,username);
                    if(s.executeUpdate()!=1)throw new IllegalArgumentException("Choose an existing user in the restored workspace");
                }
                try(PreparedStatement s=c.prepareStatement("INSERT INTO cs_security_audit(audit_id,tenant_id,actor,action,target,occurred_at) VALUES (?,?,?,?,?,?)")) {
                    s.setString(1,UUID.randomUUID().toString());s.setString(2,tenant);s.setString(3,"offline-recovery");s.setString(4,"ADMINISTRATOR_RECOVERED");s.setString(5,username);s.setLong(6,Instant.now().toEpochMilli());s.executeUpdate();
                }
                c.commit();
            } catch(SQLException|RuntimeException error) {c.rollback();throw error;}
        }
    }
}
