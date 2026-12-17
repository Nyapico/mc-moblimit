package net.domcraft.moblimit;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.Instant;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.*;

/** Only byte arrays and immutable metadata reach this writer, never Bukkit objects. */
public final class ArchiveStore implements AutoCloseable {
    public record Snapshot(String id, UUID entityId, String type, UUID worldId, String worldName,
                           double x,double y,double z, byte[] nbt, String reason,String passengers,String vehicle,String leashHolder) {}
    private final Path root;
    private boolean closedCleanly;
    private final ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
        Thread t=new Thread(r,"DomMobLimit-archive");t.setDaemon(true);return t;
    });
    public ArchiveStore(Path root) throws IOException {this.root=root;Files.createDirectories(root);probe();}
    public void probe() throws IOException {
        Path p=root.resolve(".write-probe");durable(p,new byte[]{1});Files.delete(p);syncDirectory(root);
    }
    public CompletableFuture<String> prepare(Snapshot s) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                Properties p=new Properties();
                p.setProperty("format","1");p.setProperty("id",s.id());p.setProperty("time",Instant.now().toString());
                p.setProperty("uuid",s.entityId().toString());p.setProperty("type",s.type());
                p.setProperty("world-uuid",s.worldId().toString());p.setProperty("world-name",s.worldName());
                p.setProperty("x",Double.toString(s.x()));p.setProperty("y",Double.toString(s.y()));p.setProperty("z",Double.toString(s.z()));
                p.setProperty("reason",s.reason());p.setProperty("nbt",Base64.getEncoder().encodeToString(s.nbt()));
                p.setProperty("sha256",checksum(s.nbt()));
                p.setProperty("passenger-uuids",s.passengers());p.setProperty("vehicle-uuid",s.vehicle());p.setProperty("leash-holder-uuid",s.leashHolder());
                ByteArrayOutputStream bytes=new ByteArrayOutputStream();p.store(bytes,"DomMobLimit recovery snapshot; prepared is NOT evidence of removal");
                durable(root.resolve(s.id()+".properties"),bytes.toByteArray());return s.id();
            } catch(IOException e) {throw new CompletionException(e);}
        },writer);
    }
    public CompletableFuture<Void> mark(String id,String state) {
        return CompletableFuture.runAsync(() -> {
            try {durable(root.resolve(validId(id)+"."+state),(Instant.now()+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));}
            catch(IOException e){throw new CompletionException(e);}
        },writer);
    }
    public Properties readRemoved(String id) throws IOException {
        id=validId(id);
        if(!Files.isRegularFile(root.resolve(id+".removed"))) throw new IOException("削除完了記録がないため復元不可（未削除またはクラッシュ時の未確定記録）");
        if(Files.exists(root.resolve(id+".restored")) || Files.exists(root.resolve(id+".restoring"))) throw new IOException("復元済みまたは復元途中の記録です");
        Properties p=new Properties();try(InputStream in=Files.newInputStream(root.resolve(id+".properties"))){p.load(in);}
        if(!"1".equals(p.getProperty("format")) || !id.equals(p.getProperty("id"))) throw new IOException("invalid archive format/id");
        byte[] bytes=Base64.getDecoder().decode(p.getProperty("nbt"));
        if(!checksum(bytes).equals(p.getProperty("sha256")))throw new IOException("復旧データのハッシュ不一致");
        return p;
    }
    public static String checksum(byte[] bytes) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    public void restoring(String id) throws IOException {durable(root.resolve(validId(id)+".restoring"),new byte[]{1});}
    public void clearRestoring(String id) throws IOException {Files.deleteIfExists(root.resolve(validId(id)+".restoring"));syncDirectory(root);}
    public static String validId(String id) {
        if(!id.matches("[0-9]+-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))throw new IllegalArgumentException("invalid archive id");
        return id;
    }
    public static void durable(Path target,byte[] bytes) throws IOException {
        Path temp=target.resolveSibling(target.getFileName()+".tmp-"+UUID.randomUUID());
        try {
            try(FileChannel f=FileChannel.open(temp,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)) {
                ByteBuffer b=ByteBuffer.wrap(bytes);while(b.hasRemaining())f.write(b);f.force(true);
            }
            Files.move(temp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);syncDirectory(target.getParent());
        }finally{Files.deleteIfExists(temp);}
    }
    private static void syncDirectory(Path dir) throws IOException {try(FileChannel f=FileChannel.open(dir,StandardOpenOption.READ)){f.force(true);}}
    public boolean closedCleanly(){return closedCleanly;}
    @Override public void close() {
        writer.shutdown();try{closedCleanly=writer.awaitTermination(10,TimeUnit.SECONDS);if(!closedCleanly)writer.shutdownNow();}
        catch(InterruptedException e){Thread.currentThread().interrupt();writer.shutdownNow();}
    }
}
