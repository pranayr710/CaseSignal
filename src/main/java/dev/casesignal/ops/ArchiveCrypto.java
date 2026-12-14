package dev.casesignal.ops;

import javax.crypto.*;
import javax.crypto.spec.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;

/** Authenticated encryption for native database dumps; plaintext is never a backup artifact. */
public final class ArchiveCrypto {
    private static final byte[] MAGIC="CSPG1".getBytes(StandardCharsets.US_ASCII);
    private static final long LIMIT=256L*1024*1024;
    private ArchiveCrypto() { }
    public static void main(String[] args)throws Exception {
        String keyFile=System.getenv("CASESIGNAL_BACKUP_KEY_FILE");
        String key=keyFile==null?System.getenv("CASESIGNAL_BACKUP_KEY"):Files.readString(Path.of(keyFile)).strip();
        if(args.length==2 && args[0].equals("encrypt"))encrypt(System.in,Path.of(args[1]),key);
        else if(args.length==3 && args[0].equals("decrypt"))decrypt(Path.of(args[1]),Path.of(args[2]),key);
        else throw new IllegalArgumentException("Use encrypt NEW_ARCHIVE or decrypt ARCHIVE NEW_PRIVATE_DUMP; configure the backup key environment variable");
    }
    public static void encrypt(InputStream input,Path output,String encodedKey)throws Exception {
        SecretKey key=key(encodedKey);output=output.toAbsolutePath().normalize();
        if(Files.exists(output))throw new FileAlreadyExistsException(output.toString());
        Files.createDirectories(output.getParent());Path temporary=Files.createTempFile(output.getParent(),".pg-encrypted-",".tmp");
        try {
            BackupService.restrict(temporary,false);byte[] nonce=new byte[12];new SecureRandom().nextBytes(nonce);
            try(OutputStream file=Files.newOutputStream(temporary)) {
                file.write(MAGIC);file.write(nonce);
                try(OutputStream encrypted=new CipherOutputStream(file,cipher(Cipher.ENCRYPT_MODE,key,nonce))){copy(input,encrypted);}
            }
            publish(temporary,output);
        } finally {Files.deleteIfExists(temporary);}
    }
    public static void decrypt(Path archive,Path output,String encodedKey)throws Exception {
        SecretKey key=key(encodedKey);output=output.toAbsolutePath().normalize();
        if(Files.exists(output))throw new FileAlreadyExistsException(output.toString());
        if(Files.size(archive)>LIMIT+64)throw new IOException("Encrypted dump exceeds 256 MiB");
        Files.createDirectories(output.getParent());Path temporary=Files.createTempFile(output.getParent(),".pg-verified-",".tmp");
        try {
            BackupService.restrict(temporary,false);
            try(InputStream file=Files.newInputStream(archive)) {
                if(!Arrays.equals(MAGIC,file.readNBytes(MAGIC.length)))throw new IOException("Unsupported database archive");
                byte[] nonce=file.readNBytes(12);if(nonce.length!=12)throw new IOException("Truncated database archive");
                try(InputStream plaintext=new CipherInputStream(file,cipher(Cipher.DECRYPT_MODE,key,nonce));OutputStream out=Files.newOutputStream(temporary)){copy(plaintext,out);}
            }
            publish(temporary,output);
        } finally {Files.deleteIfExists(temporary);}
    }
    private static void publish(Path temporary,Path output)throws IOException {
        try(var channel=java.nio.channels.FileChannel.open(temporary,StandardOpenOption.WRITE)){channel.force(true);}
        Files.createLink(output,temporary);Files.delete(temporary);
    }
    private static void copy(InputStream in,OutputStream out)throws IOException {
        byte[] buffer=new byte[8192];long count=0;
        for(int n;(n=in.read(buffer))!=-1;){count+=n;if(count>LIMIT)throw new IOException("Database dump exceeds 256 MiB");out.write(buffer,0,n);}
    }
    private static SecretKey key(String encoded) {
        try {byte[] bytes=Base64.getDecoder().decode(encoded==null?"":encoded);if(bytes.length!=32)throw new IllegalArgumentException();return new SecretKeySpec(bytes,"AES");}
        catch(IllegalArgumentException error){throw new IllegalArgumentException("Use a base64-encoded 32-byte backup key");}
    }
    private static Cipher cipher(int mode,SecretKey key,byte[] nonce)throws GeneralSecurityException {
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(mode,key,new GCMParameterSpec(128,nonce));cipher.updateAAD(MAGIC);return cipher;
    }
}
