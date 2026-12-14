package dev.casesignal.ops;

import dev.casesignal.security.*;
import dev.casesignal.store.*;
import dev.casesignal.detect.*;
import dev.casesignal.data.DatasetGenerator;
import dev.casesignal.engine.CaseSignalEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Clock;
import java.util.Properties;
import static org.junit.jupiter.api.Assertions.*;

class BackupServiceTest {
    @TempDir Path directory;
    @Test void encryptedBackupRestoresIdentitiesAndTenantEvents() throws Exception {
        Path source=Files.createDirectory(directory.resolve("source"));
        AuthStore identities=new AuthStore("jdbc:sqlite:"+source.resolve("identity.db"),new Properties(),Clock.systemUTC());
        Principal admin=identities.bootstrap("alpha","admin","A strong backup test passphrase 123!");
        AuthStore.Session oldSession=identities.login("alpha","admin","A strong backup test passphrase 123!");
        String oldKey=(String)identities.issueKey(admin,"backup-test",Role.INGESTOR,1).get("token");
        try(EventStore events=new JdbcEventStore("jdbc:sqlite:"+source.resolve("events.db"),new Properties(),"alpha")){
            new CaseSignalEngine(events,new HybridDetector(DetectorConfig.DEFAULT),Clock.systemUTC()).ingest(DatasetGenerator.generate().cases());
            String key=BackupService.generateKey();Path archive=directory.resolve("workspace.csbk");
            BackupService.backup(source,archive,key);
            assertThrows(FileAlreadyExistsException.class,()->BackupService.backup(source,archive,key));
            Path restored=directory.resolve("restored");BackupService.restore(archive,restored,key);
            AuthStore restoredUsers=new AuthStore("jdbc:sqlite:"+restored.resolve("identity.db"),new Properties(),Clock.systemUTC());
            assertThrows(AuthException.class,()->restoredUsers.login("alpha","admin","A strong backup test passphrase 123!"));
            assertThrows(AuthException.class,()->restoredUsers.authenticateSession(oldSession.token()));
            assertThrows(AuthException.class,()->restoredUsers.authenticateKey(oldKey));
            RecoveryService.recoverAdministrator(restoredUsers.jdbcUrl(),new Properties(),"alpha","admin","A fresh recovery passphrase 456!");
            assertEquals("alpha",restoredUsers.login("alpha","admin","A fresh recovery passphrase 456!").principal().tenantId());
            try(EventStore reopened=new JdbcEventStore("jdbc:sqlite:"+restored.resolve("events.db"),new Properties(),"alpha")){
                assertEquals(100,new CaseSignalEngine(reopened,new HybridDetector(DetectorConfig.DEFAULT),Clock.systemUTC()).cases().size());
            }
            assertThrows(IllegalArgumentException.class,()->BackupService.restore(archive,restored,key));
        }
    }
    @Test void tamperingAndWrongKeysNeverProduceARestoredWorkspace() throws Exception {
        Path source=Files.createDirectory(directory.resolve("source"));
        new AuthStore("jdbc:sqlite:"+source.resolve("identity.db"),new Properties(),Clock.systemUTC()).bootstrap("alpha","admin","A strong backup test passphrase 123!");
        String key=BackupService.generateKey();Path archive=directory.resolve("private.csbk");BackupService.backup(source,archive,key);
        Path destination=directory.resolve("never-restored");
        assertThrows(Exception.class,()->BackupService.restore(archive,destination,BackupService.generateKey()));
        assertFalse(Files.exists(destination));
        byte[] bytes=Files.readAllBytes(archive);bytes[bytes.length-3]^=1;Files.write(archive,bytes);
        assertThrows(Exception.class,()->BackupService.restore(archive,destination,key));assertFalse(Files.exists(destination));
    }
}
