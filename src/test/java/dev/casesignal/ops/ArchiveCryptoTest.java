package dev.casesignal.ops;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.util.Random;
import static org.junit.jupiter.api.Assertions.*;
class ArchiveCryptoTest {
    @TempDir Path directory;
    @Test void nativeDumpRoundTripsWithoutOverwritingFiles()throws Exception {
        byte[] source=new byte[524288];new Random(42).nextBytes(source);
        String key=BackupService.generateKey();Path archive=directory.resolve("test.cspg"),restored=directory.resolve("verified.dump");
        ArchiveCrypto.encrypt(new ByteArrayInputStream(source),archive,key);
        assertThrows(FileAlreadyExistsException.class,()->ArchiveCrypto.encrypt(new ByteArrayInputStream(source),archive,key));
        ArchiveCrypto.decrypt(archive,restored,key);assertArrayEquals(source,Files.readAllBytes(restored));
        assertThrows(FileAlreadyExistsException.class,()->ArchiveCrypto.decrypt(archive,restored,key));
    }
    @Test void tamperedOrWrongKeyArchivesNeverPublishPlaintext()throws Exception {
        String key=BackupService.generateKey();Path archive=directory.resolve("test.cspg"),restored=directory.resolve("never.dump");
        ArchiveCrypto.encrypt(new ByteArrayInputStream("synthetic database payload".getBytes()),archive,key);
        assertThrows(Exception.class,()->ArchiveCrypto.decrypt(archive,restored,BackupService.generateKey()));assertFalse(Files.exists(restored));
        byte[] bytes=Files.readAllBytes(archive);bytes[bytes.length-2]^=1;Files.write(archive,bytes);
        assertThrows(Exception.class,()->ArchiveCrypto.decrypt(archive,restored,key));assertFalse(Files.exists(restored));
        try(var entries=Files.list(directory)){assertEquals(1,entries.count());}
    }
}
