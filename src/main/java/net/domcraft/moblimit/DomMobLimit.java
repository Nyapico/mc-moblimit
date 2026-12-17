package net.domcraft.moblimit;

import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import io.papermc.paper.entity.EntitySerializationFlag;
import io.papermc.paper.event.entity.EntityMoveEvent;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.world.*;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.IOException;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.CompletableFuture;

public final class DomMobLimit extends JavaPlugin implements Listener, CommandExecutor {
    public record Key(UUID world,int x,int z) {
        static Key of(Location l){return new Key(l.getWorld().getUID(),l.getBlockX()>>4,l.getBlockZ()>>4);}
        static Key of(Chunk c){return new Key(c.getWorld().getUID(),c.getX(),c.getZ());}
    }
    private static final class Bucket {
        final Map<UUID,Mob> mobs=new LinkedHashMap<>();boolean initialized;
        long protectedSince,lastWarning;UUID arrival;
    }
    private record Reservation(Key key,long tick) {}
    private record Pending(Key key,UUID entity,String id,long epoch,long since,Assets assets,
                           CompletableFuture<String> future,int bytes) {}
    private record Assets(org.bukkit.inventory.ItemStack[] equipment,org.bukkit.inventory.ItemStack[] inventory,
                          List<UUID> passengers,UUID vehicle,UUID leashHolder) {
        boolean same(Assets other){return Arrays.equals(equipment,other.equipment)&&Arrays.equals(inventory,other.inventory)
            &&passengers.equals(other.passengers)&&Objects.equals(vehicle,other.vehicle)&&Objects.equals(leashHolder,other.leashHolder);}
    }
    private final Map<UUID,Long> transformations=new HashMap<>();
    private final Map<Key,Bucket> buckets=new LinkedHashMap<>();
    private final Map<UUID,Key> locations=new HashMap<>();
    private final Map<UUID,Reservation> reservations=new HashMap<>();
    private final Map<Key,Pending> pending=new LinkedHashMap<>();
    private final Set<Key> dirty=new LinkedHashSet<>();
    private final Map<UUID,Long> notices=new HashMap<>();
    private final List<CompletableFuture<Void>> markers=new ArrayList<>();
    private Settings settings;private ArchiveStore archive;private Path stopFile;
    private long tick,epoch,removed,blocked;private int pendingBytes;private boolean stopped;
    private static final int MAX_BYTES=4*1024*1024, MAX_SNAPSHOT=512*1024;

    @Override public void onEnable() {
        saveDefaultConfig();stopFile=getDataFolder().toPath().resolve("safety-stop.txt");
        try {
            validateConfigFile();settings=Settings.read(getConfig());archive=new ArchiveStore(getDataFolder().toPath().resolve("archive"));
            stopped=Files.exists(stopFile);
        }catch(Exception e){getLogger().severe("初期化失敗。削除は開始しません: "+e);getServer().getPluginManager().disablePlugin(this);return;}
        getServer().getPluginManager().registerEvents(this,this);Objects.requireNonNull(getCommand("dommoblimit")).setExecutor(this);
        seed();getServer().getScheduler().runTaskTimer(this,this::work,1,1);
        getLogger().info("DomMobLimit "+getPluginMeta().getVersion()+" worlds="+settings.worlds()+" limit="+settings.limit()+" active="+active()+" dryRun="+settings.dryRun());
    }
    @Override public void onDisable(){
        epoch++;
        if(archive!=null){
            archive.close();
            if(!archive.closedCleanly())fail("保存処理の終了待ちがタイムアウト。未確定記録を確認してください",null);
            for(var f:markers)if(f.isDone())try{f.join();}catch(Exception e){fail("停止時の完了記録保存失敗",e);}
        }
        buckets.clear();locations.clear();pending.clear();
    }
    private boolean active(){return settings.enabled()&&!settings.dryRun()&&!stopped;}
    private boolean target(World w){return settings.worlds().contains(w.getName());}
    private void seed(){for(World w:getServer().getWorlds())if(target(w))for(Chunk c:w.getLoadedChunks())dirty.add(Key.of(c));}
    private void track(Mob m,Key key,boolean arrival) {
        UUID id=m.getUniqueId();Key old=locations.put(id,key);
        if(old!=null&&!old.equals(key)){Bucket b=buckets.get(old);if(b!=null)b.mobs.remove(id);dirty.add(old);}
        Bucket b=buckets.computeIfAbsent(key,k->new Bucket());b.mobs.put(id,m);
        if(arrival&&active()&&b.initialized&&MobPolicy.counted(m)) {
            int total=count(key,b).size();
            // Move/teleport MONITOR events can precede applying the destination location.
            if(!key.equals(Key.of(m.getLocation())))total++;
            if(total>settings.limit())b.arrival=id;
        }
        reservations.remove(id);dirty.add(key);
    }
    private void forget(UUID id){Key key=locations.remove(id);reservations.remove(id);if(key!=null){Bucket b=buckets.get(key);if(b!=null)b.mobs.remove(id);dirty.add(key);}}
    @EventHandler(priority=EventPriority.MONITOR)
    public void added(EntityAddToWorldEvent e){if(e.getEntity() instanceof Mob m && target(m.getWorld()))track(m,Key.of(m.getLocation()),true);}
    @EventHandler(priority=EventPriority.MONITOR)
    public void removed(EntityRemoveFromWorldEvent e){forget(e.getEntity().getUniqueId());}
    @EventHandler(priority=EventPriority.MONITOR)
    public void loaded(EntitiesLoadEvent e){if(target(e.getWorld())){Bucket b=buckets.get(Key.of(e.getChunk()));if(b!=null)b.arrival=null;for(Entity v:e.getEntities())if(v instanceof Mob m)track(m,Key.of(m.getLocation()),false);dirty.add(Key.of(e.getChunk()));}}
    @EventHandler(priority=EventPriority.MONITOR)
    public void unloaded(EntitiesUnloadEvent e){if(target(e.getWorld()))for(Entity v:e.getEntities())forget(v.getUniqueId());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void chunkUnloaded(ChunkUnloadEvent e){Key k=Key.of(e.getChunk());Bucket b=buckets.remove(k);if(b!=null)for(UUID id:b.mobs.keySet())locations.remove(id,k);dirty.remove(k);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void move(EntityMoveEvent e){if(!(e.getEntity() instanceof Mob m)||!target(m.getWorld()))return;Key a=Key.of(e.getFrom()),b=Key.of(e.getTo());if(!a.equals(b))track(m,b,true);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void teleport(EntityTeleportEvent e){if(!(e.getEntity() instanceof Mob m)||e.getTo()==null)return;Key a=Key.of(e.getFrom()),b=Key.of(e.getTo());if(target(e.getTo().getWorld())){if(!a.equals(b))track(m,b,true);}else forget(m.getUniqueId());}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void spawn(CreatureSpawnEvent e){if(active()&&target(e.getLocation().getWorld())&&MobPolicy.counted(e.getEntity())&&safeToReject(e.getSpawnReason())&&!transformations.containsKey(e.getEntity().getUniqueId())&&atLimit(Key.of(e.getLocation()))){e.setCancelled(true);blocked++;}}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void transform(EntityTransformEvent e) {
        if(target(e.getEntity().getWorld()))for(Entity entity:e.getTransformedEntities())transformations.put(entity.getUniqueId(),tick);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void reserve(CreatureSpawnEvent e){if(target(e.getLocation().getWorld())&&MobPolicy.counted(e.getEntity()))reservations.put(e.getEntity().getUniqueId(),new Reservation(Key.of(e.getLocation()),tick));}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void breed(EntityBreedEvent e) {
        if(active()&&target(e.getEntity().getWorld())&&MobPolicy.counted(e.getEntity())&&atLimit(Key.of(e.getEntity().getLocation()))) {
            e.setCancelled(true);blocked++;
            if(e.getBreeder() instanceof Player p){long now=System.currentTimeMillis(),last=notices.getOrDefault(p.getUniqueId(),0L);
                if(now-last>=settings.noticeCooldown()){p.sendMessage("このチャンクのモブ上限"+settings.limit()+"体に達しています。");notices.put(p.getUniqueId(),now);}}
        }
    }
    // Existing entities released from buckets/other plugins and transforms must reach durable eviction,
    // otherwise their source inventory or old entity may be consumed even when spawn is cancelled.
    private static boolean safeToReject(CreatureSpawnEvent.SpawnReason reason) {
        return reason==CreatureSpawnEvent.SpawnReason.NATURAL || reason==CreatureSpawnEvent.SpawnReason.SPAWNER
            || reason==CreatureSpawnEvent.SpawnReason.BREEDING;
    }
    private boolean atLimit(Key key){Bucket b=buckets.get(key);if(b==null||!b.initialized){dirty.add(key);return false;}return count(key,b).size()+reservations.values().stream().filter(r->r.key().equals(key)).count()>=settings.limit();}
    private List<Mob> count(Key key,Bucket b) {
        List<Mob> v=new ArrayList<>();
        for(Mob m:b.mobs.values())if(m.isValid()&&!m.isDead()&&key.equals(Key.of(m.getLocation()))&&MobPolicy.counted(m))v.add(m);
        return v;
    }
    private void refresh(Key key,Bucket b) {
        World w=getServer().getWorld(key.world());if(w==null||!target(w)||!w.isChunkLoaded(key.x(),key.z()))return;
        Chunk c=w.getChunkAt(key.x(),key.z());if(!c.isEntitiesLoaded())return;
        Map<UUID,Mob> live=new LinkedHashMap<>();
        for(Entity e:c.getEntities())if(e instanceof Mob m && m.isValid()){live.put(m.getUniqueId(),m);locations.put(m.getUniqueId(),key);}
        for(UUID id:b.mobs.keySet())if(!live.containsKey(id))locations.remove(id,key);
        b.mobs.clear();b.mobs.putAll(live);b.initialized=true;
    }
    private void work() {
        long start=System.nanoTime();tick++;
        reservations.entrySet().removeIf(e->tick-e.getValue().tick()>2);
        transformations.entrySet().removeIf(e->tick-e.getValue()>10);
        if(tick%settings.interval()==0){dirty.addAll(buckets.keySet());notices.entrySet().removeIf(e->System.currentTimeMillis()-e.getValue()>settings.noticeCooldown()*2);}
        int actualRemoved=0;
        for(Iterator<CompletableFuture<Void>> it=markers.iterator();it.hasNext();) {
            CompletableFuture<Void> f=it.next();if(!f.isDone())continue;it.remove();try{f.join();}catch(Exception e){fail("削除/復元の完了記録に失敗",e);}
        }
        for(Pending p:new ArrayList<>(pending.values())) {
            if(System.nanoTime()-start>=settings.budgetNanos()||actualRemoved>=settings.removalsPerTick())break;
            if(!p.future().isDone())continue;
            pending.remove(p.key());pendingBytes-=p.bytes();
            try{p.future().join();}catch(Exception e){fail("削除前バックアップ保存失敗",e);continue;}
            Bucket b=buckets.get(p.key());World w=getServer().getWorld(p.key().world());
            if(!active()||p.epoch()!=epoch||w==null||!w.isChunkLoaded(p.key().x(),p.key().z())||b==null)continue;
            Mob m=b.mobs.get(p.entity());
            if(m==null||!m.isValid()||m.isDead()||!p.key().equals(Key.of(m.getLocation()))||!MobPolicy.counted(m)
                ||System.currentTimeMillis()-p.since()>5000||!assets(m).same(p.assets())) {dirty.add(p.key());continue;}
            if(count(p.key(),b).size()<=settings.limit())continue;
            try{m.remove();removed++;actualRemoved++;markers.add(archive.mark(p.id(),"removed"));
                getLogger().info("removed id="+p.id()+" type="+m.getType()+" chunk="+w.getName()+":"+p.key().x()+","+p.key().z());
            }catch(Exception e){fail("モブ削除処理失敗",e);}
            dirty.add(p.key());
        }
        int chunks=0;
        while(!dirty.isEmpty()&&chunks<settings.chunksPerTick()&&System.nanoTime()-start<settings.budgetNanos()) {
            Iterator<Key> it=dirty.iterator();Key key=it.next();it.remove();chunks++;
            World w=getServer().getWorld(key.world());
            if(w==null||!target(w)||!w.isChunkLoaded(key.x(),key.z()))continue;
            Bucket b=buckets.computeIfAbsent(key,k->new Bucket());refresh(key,b);if(!b.initialized)continue;
            warn(key,b);List<Mob> counted=count(key,b);
            if(!active()||counted.size()<=settings.limit()){b.arrival=null;continue;}
            if(pending.containsKey(key))continue;
            if(pending.size()>=settings.maxPending()||pendingBytes>=MAX_BYTES){dirty.add(key);break;}
            Mob candidate=select(counted,b.arrival);b.arrival=null;
            try {
                byte[] data=Bukkit.getUnsafe().serializeEntity(candidate,EntitySerializationFlag.FORCE);
                if(data.length>MAX_SNAPSHOT||pendingBytes+data.length>MAX_BYTES) {fail("復旧データがサイズ上限を超えました",null);break;}
                Location l=candidate.getLocation();String id=System.currentTimeMillis()+"-"+candidate.getUniqueId();
                ArchiveStore.Snapshot snap=new ArchiveStore.Snapshot(id,candidate.getUniqueId(),candidate.getType().name(),w.getUID(),w.getName(),l.getX(),l.getY(),l.getZ(),data,"chunk-over-limit",
                    candidate.getPassengers().stream().map(e->e.getUniqueId().toString()).collect(java.util.stream.Collectors.joining(",")),
                    candidate.getVehicle()==null?"":candidate.getVehicle().getUniqueId().toString(),
                    candidate.isLeashed()?candidate.getLeashHolder().getUniqueId().toString():"");
                pending.put(key,new Pending(key,candidate.getUniqueId(),id,epoch,System.currentTimeMillis(),assets(candidate),archive.prepare(snap),data.length));pendingBytes+=data.length;
            }catch(Exception e){fail("削除前NBT取得失敗",e);}
        }
    }
    private static Mob select(List<Mob> list,UUID arrival) {
        if(arrival!=null)for(Mob m:list)if(m.getUniqueId().equals(arrival))return m;
        Map<EntityType,Integer> sizes=new EnumMap<>(EntityType.class);for(Mob m:list)sizes.merge(m.getType(),1,Integer::sum);
        return list.stream().min(Comparator.<Mob>comparingInt(m->-sizes.get(m.getType()))
            .thenComparingInt(m->m instanceof Ageable a&&!a.isAdult()?0:1).thenComparing(m->m.getUniqueId().toString())).orElseThrow();
    }
    private static Assets assets(Mob m) {
        var slots=org.bukkit.inventory.EquipmentSlot.values();var equipment=new org.bukkit.inventory.ItemStack[slots.length];
        for(int i=0;i<slots.length;i++){var item=m.getEquipment()==null?null:m.getEquipment().getItem(slots[i]);equipment[i]=item==null?null:item.clone();}
        var inventory=m instanceof InventoryHolder holder?holder.getInventory().getContents():new org.bukkit.inventory.ItemStack[0];
        for(int i=0;i<inventory.length;i++)if(inventory[i]!=null)inventory[i]=inventory[i].clone();
        List<UUID> passengers=m.getPassengers().stream().map(Entity::getUniqueId).toList();
        UUID vehicle=m.getVehicle()==null?null:m.getVehicle().getUniqueId();
        UUID leash=m.isLeashed()?m.getLeashHolder().getUniqueId():null;
        return new Assets(equipment,inventory,passengers,vehicle,leash);
    }
    private void warn(Key key,Bucket b) {
        int protectedCount=0;for(Mob m:b.mobs.values())if(m.isValid()&&MobPolicy.protectedMob(m))protectedCount++;
        long now=System.currentTimeMillis();
        if(protectedCount<=settings.warningThreshold()){b.protectedSince=0;return;}
        if(b.protectedSince==0)b.protectedSince=now;
        if(now-b.protectedSince>=settings.warningSustained()&&now-b.lastWarning>=settings.warningCooldown()) {
            b.lastWarning=now;String msg="[DomMobLimit] 保護モブの過密: "+getServer().getWorld(key.world()).getName()+" chunk="+key.x()+","+key.z()+" protected="+protectedCount+"（削除しません）";
            getLogger().warning(msg);for(Player p:getServer().getOnlinePlayers())if(p.hasPermission("dommoblimit.admin"))p.sendMessage(msg);
        }
    }
    private void fail(String message,Exception e) {
        if(stopped)return;stopped=true;epoch++;
        try{ArchiveStore.durable(stopFile,(message+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));}
        catch(IOException ex){getConfig().set("enabled",false);saveConfig();getLogger().severe("停止記録も失敗: "+ex);}
        getLogger().severe(message+"。削除を停止しました。原因解消後に /dommoblimit resume。"+(e==null?"":" "+e));
        for(Player p:getServer().getOnlinePlayers())if(p.hasPermission("dommoblimit.admin"))p.sendMessage("[DomMobLimit] "+message+"。削除停止。");
    }
    @Override public boolean onCommand(CommandSender sender,Command command,String label,String[] args) {
        if(!sender.hasPermission("dommoblimit.admin")){sender.sendMessage("権限がありません。");return true;}
        String sub=args.length==0?"status":args[0].toLowerCase(Locale.ROOT);
        try {
            switch(sub) {
                case "status" -> sender.sendMessage("DomMobLimit active="+active()+" enabled="+settings.enabled()+" dryRun="+settings.dryRun()+" safetyStop="+stopped+" limit="+settings.limit()+" indexedChunks="+buckets.size()+" queued="+dirty.size()+" pending="+pending.size()+" removed="+removed+" blocked="+blocked);
                case "scan" -> scan(sender);
                case "pause" -> {epoch++;clearArrivals();getConfig().set("enabled",false);settings=Settings.read(getConfig());persistConfig();sender.sendMessage("削除・生成制限を停止しました（再起動後も停止）。");}
                case "resume" -> {archive.probe();getConfig().set("enabled",true);Settings next=Settings.read(getConfig());persistConfig();Files.deleteIfExists(stopFile);stopped=false;epoch++;clearArrivals();settings=next;seed();dirty.addAll(buckets.keySet());sender.sendMessage("制限を再開しました。dryRun="+settings.dryRun());}
                case "reload" -> {epoch++;clearArrivals();validateConfigFile();reloadConfig();Settings next=Settings.read(getConfig());settings=next;seed();dirty.addAll(buckets.keySet());sender.sendMessage("設定を再読込しました。limit="+settings.limit()+" active="+active());}
                case "restore" -> {if(args.length!=2){sender.sendMessage("/dommoblimit restore <archive-id>");break;}restore(sender,args[1]);}
                default -> sender.sendMessage("/dommoblimit status|scan|pause|resume|reload|restore <archive-id>");
            }
        }catch(Exception e){sender.sendMessage("処理失敗: "+e.getMessage());getLogger().warning("command "+sub+": "+e);if(sub.equals("reload")||sub.equals("pause")||sub.equals("resume"))fail("設定/停止状態の変更失敗",e);}
        return true;
    }
    private void clearArrivals(){for(Bucket b:buckets.values())b.arrival=null;}
    private void validateConfigFile() throws Exception {
        var yaml=new org.bukkit.configuration.file.YamlConfiguration();yaml.load(getDataFolder().toPath().resolve("config.yml").toFile());
        Settings.read(yaml);
    }
    private void persistConfig() throws IOException {
        ArchiveStore.durable(getDataFolder().toPath().resolve("config.yml"),getConfig().saveToString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    private void scan(CommandSender sender) {
        dirty.addAll(buckets.keySet());List<String> lines=new ArrayList<>();
        for(var entry:buckets.entrySet()) {
            Key k=entry.getKey();Bucket b=entry.getValue();World w=getServer().getWorld(k.world());if(w==null||!target(w)||!w.isChunkLoaded(k.x(),k.z()))continue;
            int c=count(k,b).size(),p=0;for(Mob m:b.mobs.values())if(m.isValid()&&MobPolicy.protectedMob(m))p++;
            if(c>settings.limit()||p>settings.warningThreshold())lines.add(w.getName()+" chunk="+k.x()+","+k.z()+" block="+(k.x()*16)+","+(k.z()*16)+" counted="+c+" protected="+p+" excess="+Math.max(0,c-settings.limit()));
        }
        sender.sendMessage("過密チャンク="+lines.size()+"（索引から取得、保護分は上限に含まない）");for(String line:lines.stream().limit(30).toList())sender.sendMessage(line);
    }
    private void restore(CommandSender sender,String id) throws Exception {
        if(settings.enabled())throw new IllegalStateException("先に pause してください。");
        if(!pending.isEmpty())throw new IllegalStateException("保存処理の完了後に再実行してください。");
        Properties p=archive.readRemoved(id);World w=getServer().getWorld(UUID.fromString(p.getProperty("world-uuid")));
        if(w==null)throw new IllegalStateException("元ワールドが見つかりません。");
        Location l=new Location(w,Double.parseDouble(p.getProperty("x")),Double.parseDouble(p.getProperty("y")),Double.parseDouble(p.getProperty("z")));
        if(!w.isChunkLoaded(l.getBlockX()>>4,l.getBlockZ()>>4))throw new IllegalStateException("元チャンクを先に読み込んでください（強制ロードしません）。");
        if(!w.getChunkAt(l.getBlockX()>>4,l.getBlockZ()>>4).isEntitiesLoaded())throw new IllegalStateException("元チャンクの個体データ読込が完了するまで待ってください。");
        UUID uuid=UUID.fromString(p.getProperty("uuid"));if(getServer().getEntity(uuid)!=null)throw new IllegalStateException("同じUUIDの個体が存在します。");
        byte[] bytes=Base64.getDecoder().decode(p.getProperty("nbt"));if(bytes.length>MAX_SNAPSHOT)throw new IllegalStateException("snapshot too large");
        Entity entity=Bukkit.getUnsafe().deserializeEntity(bytes,w,true,false);
        if(!(entity instanceof Mob)||!entity.getUniqueId().equals(uuid))throw new IllegalStateException("復元個体の種類/UUID不一致");
        archive.restoring(id);
        if(!entity.spawnAt(l,CreatureSpawnEvent.SpawnReason.CUSTOM)){archive.clearRestoring(id);throw new IllegalStateException("他プラグイン等により復元が拒否されました。");}
        markers.add(archive.mark(id,"restored"));sender.sendMessage("復元しました uuid="+uuid+"。完了記録は非同期保存中。制限再開時に再削除される可能性があります。");
    }
}
