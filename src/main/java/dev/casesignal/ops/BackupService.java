package dev.casesignal.ops;

import dev.casesignal.json.Json;
import javax.crypto.*;
import javax.crypto.spec.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.zip.*;

/** Encrypted, integrity-checked SQLite backups; restoration never overwrites an existing workspace. */
public final class BackupService {
    private static final byte[] MAGIC="CSBK1".getBytes(StandardCharsets.US_ASCII);
    private static final long MAX_BYTES=256L*1024*1024;
    private static final Set<String> DATABASES=Set.of("events.db","identity.db");
    private BackupService() { }

    public static void backup(Path data,Path output,String encodedKey) throws Exception {
        data=data.toAbsolutePath().normalize();output=output.toAbsolutePath().normalize();
        if(!Files.isDirectory(data))throw new IllegalArgumentException("Workspace directory does not exist");
        if(Files.exists(output))throw new FileAlreadyExistsException(output.toString());
        SecretKey key=key(encodedKey); Path parent=output.getParent();Files.createDirectories(parent);
        Path work=privateDirectory(data,".backup-");Path temporary=Files.createTempFile(parent,".encrypted-backup-",".tmp");
        boolean moved=false;
        try {
            Map<String,Object> files=new TreeMap<>();long totalBytes=0;
            for(String name:DATABASES) {
                Path source=data.resolve(name);if(!Files.exists(source))continue;
                Path snapshot=work.resolve(name);
                try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+source)) {
                    try(Statement settings=c.createStatement()){settings.execute("PRAGMA busy_timeout=30000");}
                    try(PreparedStatement statement=c.prepareStatement("VACUUM INTO ?")){statement.setString(1,snapshot.toString());statement.execute();}
                }
                totalBytes+=Files.size(snapshot);
                if(totalBytes>MAX_BYTES-1048576)throw new IOException("Databases exceed the local backup size limit");
                files.put(name,Map.of("sha256",sha256(snapshot),"bytes",Files.size(snapshot)));
            }
            if(files.isEmpty())throw new IllegalArgumentException("No SQLite databases found; PostgreSQL deployments require the database backup script");
            Map<String,Object> manifest=Map.of("version",1,"createdAt",Instant.now().toString(),"files",files);
            byte[] nonce=new byte[12];new SecureRandom().nextBytes(nonce);
            Cipher cipher=cipher(Cipher.ENCRYPT_MODE,key,nonce);
            try(OutputStream file=Files.newOutputStream(temporary)) {
                file.write(MAGIC);file.write(nonce);
                try(ZipOutputStream zip=new ZipOutputStream(new CipherOutputStream(file,cipher))) {
                    add(zip,"manifest.json",Json.write(manifest).getBytes(StandardCharsets.UTF_8));
                    for(String name:files.keySet()){zip.putNextEntry(new ZipEntry(name));Files.copy(work.resolve(name),zip);zip.closeEntry();}
                }
            }
            try(var channel=java.nio.channels.FileChannel.open(temporary,StandardOpenOption.WRITE)){channel.force(true);}
            Files.createLink(output,temporary); // Atomic publication, including when another backup wins the race.
            Files.delete(temporary);moved=true;
        } finally {if(!moved)Files.deleteIfExists(temporary);clean(work,data);}
    }

    public static void restore(Path archive,Path destination,String encodedKey) throws Exception {
        archive=archive.toAbsolutePath().normalize();destination=destination.toAbsolutePath().normalize();
        if(Files.size(archive)>MAX_BYTES)throw new IOException("Backup exceeds the size limit");
        if(Files.exists(destination)) {try(var entries=Files.list(destination)){if(entries.findAny().isPresent())throw new IllegalArgumentException("Restore requires a new or empty directory");}}
        Path parent=destination.getParent();Files.createDirectories(parent);Path work=privateDirectory(parent,".restore-");Path extracted=Files.createDirectory(work.resolve("workspace"));
        try {
            Path zipFile=work.resolve("verified.zip");
            // Authentication of the complete ciphertext finishes before any entry is extracted.
            try(InputStream file=Files.newInputStream(archive)) {
                if(!Arrays.equals(MAGIC,file.readNBytes(MAGIC.length)))throw new IOException("Unsupported backup format");
                byte[] nonce=file.readNBytes(12);if(nonce.length!=12)throw new IOException("Truncated backup");
                try(InputStream plaintext=new CipherInputStream(file,cipher(Cipher.DECRYPT_MODE,key(encodedKey),nonce));OutputStream out=Files.newOutputStream(zipFile)){copyBounded(plaintext,out,MAX_BYTES);}
            }
            Set<String> seen=new HashSet<>();long total=0;
            try(ZipInputStream zip=new ZipInputStream(Files.newInputStream(zipFile))) {
                for(ZipEntry entry;(entry=zip.getNextEntry())!=null;) {
                    String name=entry.getName();
                    if(!(DATABASES.contains(name)||name.equals("manifest.json"))||!seen.add(name)||entry.isDirectory())throw new IOException("Invalid backup entry");
                    Path target=extracted.resolve(name);
                    try(OutputStream out=Files.newOutputStream(target,StandardOpenOption.CREATE_NEW)){total+=copyBounded(zip,out,MAX_BYTES-total);}
                    zip.closeEntry();
                }
            }
            if(!seen.contains("manifest.json"))throw new IOException("Missing backup manifest");
            Map<String,Object> manifest=Json.parseObject(Files.readString(extracted.resolve("manifest.json")));
            if(!(manifest.get("version") instanceof Number version)||version.intValue()!=1||!(manifest.get("files") instanceof Map<?,?> files))throw new IOException("Invalid backup manifest");
            if(files.isEmpty()||files.size()>2||seen.size()!=files.size()+1)throw new IOException("Backup manifest does not match its files");
            for(var entry:files.entrySet()) {
                if(!(entry.getKey() instanceof String name)||!DATABASES.contains(name)||!(entry.getValue() instanceof Map<?,?> metadata))throw new IOException("Invalid database manifest");
                Path file=extracted.resolve(name);
                if(!Files.isRegularFile(file)||!sha256(file).equals(metadata.get("sha256")))throw new IOException("Backup integrity check failed");
                try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+file);Statement s=c.createStatement();ResultSet r=s.executeQuery("PRAGMA integrity_check")){if(!r.next()||!r.getString(1).equals("ok"))throw new IOException("Restored database integrity check failed");}
            }
            // Backups contain historical access state. Quarantine it before bringing restored data online.
            Path identity=extracted.resolve("identity.db");
            if(Files.exists(identity)) RecoveryService.quarantine("jdbc:sqlite:"+identity,new Properties());
            Files.delete(extracted.resolve("manifest.json"));
            if(Files.exists(destination))Files.delete(destination); // Only an empty directory can be deleted here.
            Files.move(extracted,destination,StandardCopyOption.ATOMIC_MOVE);
        } finally {clean(work,parent);}
    }
    public static String generateKey(){byte[] key=new byte[32];new SecureRandom().nextBytes(key);return Base64.getEncoder().encodeToString(key);}
    private static SecretKey key(String encoded) {
        try {byte[] bytes=Base64.getDecoder().decode(encoded==null?"":encoded);if(bytes.length!=32)throw new IllegalArgumentException();return new SecretKeySpec(bytes,"AES");}
        catch(IllegalArgumentException error){throw new IllegalArgumentException("CASESIGNAL_BACKUP_KEY must be a base64-encoded 32-byte key");}
    }
    private static Cipher cipher(int mode,SecretKey key,byte[] nonce)throws GeneralSecurityException {
        Cipher result=Cipher.getInstance("AES/GCM/NoPadding");result.init(mode,key,new GCMParameterSpec(128,nonce));result.updateAAD(MAGIC);return result;
    }
    private static void add(ZipOutputStream zip,String name,byte[] bytes)throws IOException{zip.putNextEntry(new ZipEntry(name));zip.write(bytes);zip.closeEntry();}
    private static long copyBounded(InputStream input,OutputStream output,long maximum)throws IOException {
        long copied=0;byte[] buffer=new byte[8192];for(int n;(n=input.read(buffer))!=-1;){copied+=n;if(copied>maximum)throw new IOException("Expanded backup exceeds the size limit");output.write(buffer,0,n);}return copied;
    }
    private static String sha256(Path path)throws Exception {
        MessageDigest digest=MessageDigest.getInstance("SHA-256");try(InputStream input=Files.newInputStream(path)){byte[] buffer=new byte[8192];for(int n;(n=input.read(buffer))!=-1;)digest.update(buffer,0,n);}return HexFormat.of().formatHex(digest.digest());
    }
    private static Path privateDirectory(Path parent,String prefix)throws IOException {
        Path path=Files.createTempDirectory(parent,prefix);
        restrict(path,true);
        return path;
    }
    public static void restrict(Path path,boolean directory)throws IOException {
        if(Files.getFileStore(path).supportsFileAttributeView("posix"))Files.setPosixFilePermissions(path,java.nio.file.attribute.PosixFilePermissions.fromString(directory?"rwx------":"rw-------"));
        java.nio.file.attribute.AclFileAttributeView acl=Files.getFileAttributeView(path,java.nio.file.attribute.AclFileAttributeView.class);
        if(acl!=null) {
            var user=path.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(System.getProperty("user.name"));
            var entry=java.nio.file.attribute.AclEntry.newBuilder().setType(java.nio.file.attribute.AclEntryType.ALLOW).setPrincipal(user).setPermissions(EnumSet.allOf(java.nio.file.attribute.AclEntryPermission.class));
            if(directory)entry.setFlags(java.nio.file.attribute.AclEntryFlag.DIRECTORY_INHERIT,java.nio.file.attribute.AclEntryFlag.FILE_INHERIT);
            acl.setAcl(List.of(entry.build()));
        }
    }
    private static void clean(Path directory,Path expectedParent)throws IOException {
        if(!directory.toAbsolutePath().normalize().getParent().equals(expectedParent.toAbsolutePath().normalize()))throw new IOException("Refusing cleanup outside the temporary directory parent");
        if(!Files.exists(directory))return;
        try(var files=Files.walk(directory)){for(Path path:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);}
    }
}
