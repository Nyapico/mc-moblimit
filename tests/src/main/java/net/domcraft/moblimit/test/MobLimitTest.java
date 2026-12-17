package net.domcraft.moblimit.test;

import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.EntityTransformEvent;
import org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/** Runs only in a disposable isolated server. Never connects to an external service. */
public final class MobLimitTest extends JavaPlugin implements CommandExecutor,Listener {
    private JavaPlugin subject;
    private World world,other;
    private final List<Entity> created=new ArrayList<>();
    private final List<String> assertions=new ArrayList<>();
    private final List<String> metrics=new ArrayList<>();
    private final List<String> diagnostics=new ArrayList<>();
    private final List<Entity> protectedEntities=new ArrayList<>();
    private final Map<UUID,List<Entity>> transforms=new HashMap<>();
    private final ArrayDeque<Runnable> stages=new ArrayDeque<>();
    private boolean running;
    private int failures,assertionCount,ticks,maxActualRemoved,maxPending;
    private long lastRemoved,startNanos;
    private BukkitTask monitor;
    private CountDownLatch gate;
    private AtomicBooleanFlag entered;
    private UUID restoreUuid;
    private String restoreId;
    private Path movedArchive;
    private Mob candidate;
    private int nextChunk=32;
    private final NamespacedKey pdcKey=new NamespacedKey(this,"recovery-proof");
    private static final class AtomicBooleanFlag {volatile boolean value;}

    @Override public void onEnable(){getServer().getPluginManager().registerEvents(this,this);Objects.requireNonNull(getCommand("moblimittest")).setExecutor(this);getLogger().info("ISOLATED TEST HARNESS READY; use moblimittest run");}
    @Override public void onDisable(){if(gate!=null)gate.countDown();}
    @Override public boolean onCommand(CommandSender sender,Command command,String label,String[] args) {
        if(!(sender instanceof ConsoleCommandSender)){sender.sendMessage("Console only; isolated rig only.");return true;}
        if(args.length!=1||!args[0].equals("run")){sender.sendMessage("/moblimittest run");return true;}
        if(running){sender.sendMessage("Already running");return true;}
        try{begin();}catch(Throwable e){failFatal(e);}return true;
    }
    private void begin() throws Exception {
        if(!getServer().getOnlinePlayers().isEmpty())throw new IllegalStateException("Test rig must have no players");
        subject=(JavaPlugin)getServer().getPluginManager().getPlugin("DomMobLimit");
        if(subject==null||!subject.isEnabled())throw new IllegalStateException("DomMobLimit not enabled");
        world=getServer().getWorld("Main");
        if(world==null)throw new IllegalStateException("Main flat world required");
        if(!getServer().getWorldContainer().getCanonicalPath().contains("/work/moblimit/rig"))throw new IllegalStateException("Refusing non-rig world container");
        running=true;startNanos=System.nanoTime();getDataFolder().mkdirs();
        world.setGameRule(GameRule.DO_MOB_SPAWNING,false);world.setGameRule(GameRule.DO_DAYLIGHT_CYCLE,false);
        world.setGameRule(GameRule.MAX_ENTITY_CRAMMING,0);world.setTime(6000);
        subject.getConfig().set("limit",100);subject.getConfig().set("dry-run",false);subject.saveConfig();cmd("reload");cmd("pause");
        lastRemoved=numberField("removed");
        monitor=getServer().getScheduler().runTaskTimer(this,()->guard(()->{
            ticks++;long n=numberField("removed");maxActualRemoved=Math.max(maxActualRemoved,(int)(n-lastRemoved));lastRemoved=n;
            maxPending=Math.max(maxPending,((Map<?,?>)field(subject,"pending")).size());
            if(ticks>15000)throw new IllegalStateException("Global timeout");
        }),1,1);
        stages.add(this::mixed);for(String rule:List.of("majority","young","uuid"))stages.add(()->selection(rule));stages.add(this::boundary);stages.add(this::bucketAsset);stages.add(this::transformation);stages.add(this::teleport);stages.add(this::coordinates);
        stages.add(this::otherWorld);stages.add(this::dryRun);stages.add(this::recovery);
        for(String mode:List.of("name","tame","move","pause","saddle","reload","unload"))stages.add(()->race(mode));
        stages.add(this::protectedWarning);stages.add(this::load);stages.add(this::archiveFailure);stages.add(this::finish);next();
    }
    private void mixed() {
        stage("mixed-existing-and-protection");cmd("pause");Location l=location(0,0,80);
        for(int i=0;i<104;i++)spawn(l,new EntityType[]{EntityType.COW,EntityType.PIG,EntityType.SHEEP,EntityType.CHICKEN}[i%4],m->{});
        protectedEntities.clear();
        protectedEntities.add(spawn(l,EntityType.COW,m->m.setCustomName("named-cow")));
        protectedEntities.add(spawn(l,EntityType.WOLF,m->((Tameable)m).setTamed(true)));
        protectedEntities.add(spawn(l,EntityType.HORSE,m->((AbstractHorse)m).setTamed(true)));
        protectedEntities.add(spawn(l,EntityType.VILLAGER,m->{}));protectedEntities.add(spawn(l,EntityType.WANDERING_TRADER,m->{}));
        for(EntityType type:List.of(EntityType.BLOCK_DISPLAY,EntityType.ITEM_DISPLAY,EntityType.TEXT_DISPLAY,EntityType.ARMOR_STAND)){
            Entity e=world.spawnEntity(l,type);created.add(e);protectedEntities.add(e);
        }
        check(count(l)==104,"paused retains 104 counted mobs");
        YamlConfiguration saved=YamlConfiguration.loadConfiguration(subject.getDataFolder().toPath().resolve("config.yml").toFile());
        check(!saved.getBoolean("enabled"),"pause persisted enabled=false");
        cmd("resume");await("mixed converges to100",()->count(l)==100,600,()->{
            check(protectedEntities.stream().allMatch(Entity::isValid),"named/tamed horse/wolf/villager/trader/display/stand survive");cleanup();next();
        });
    }
    private void selection(String rule){
        stage("existing-density-select-"+rule);cmd("pause");Location l=fresh();List<Mob> all=new ArrayList<>(),expectedPool=new ArrayList<>();
        if(rule.equals("majority")){
            for(int i=0;i<90;i++){Mob m=spawn(l,EntityType.COW,v->((Ageable)v).setAdult());all.add(m);expectedPool.add(m);}
            for(int i=0;i<11;i++)all.add(spawn(l,EntityType.PIG,v->{((Ageable)v).setBaby();((Ageable)v).setAgeLock(true);}));
        }else if(rule.equals("young")){
            for(int i=0;i<99;i++)all.add(spawn(l,EntityType.COW,v->((Ageable)v).setAdult()));
            for(int i=0;i<2;i++){Mob m=spawn(l,EntityType.COW,v->{((Ageable)v).setBaby();((Ageable)v).setAgeLock(true);});all.add(m);expectedPool.add(m);}
        }else{
            for(int i=0;i<101;i++){Mob m=spawn(l,EntityType.COW,v->((Ageable)v).setAdult());all.add(m);expectedPool.add(m);}
        }
        Mob expected=expectedPool.stream().min(Comparator.comparing(m->m.getUniqueId().toString())).orElseThrow();UUID id=expected.getUniqueId();long before=numberField("removed");
        check(count(l)==101&&all.stream().allMatch(Entity::isValid),"selection "+rule+" starts from101 existing paused mobs");cmd("resume");
        await("selection "+rule+" converges",()->count(l)==100&&numberField("removed")==before+1,300,()->{
            check(!expected.isValid()&&all.stream().filter(m->!m.getUniqueId().equals(id)).allMatch(Entity::isValid),"selection "+rule+" removes exact expected UUID="+id);
            cmd("pause");await("selection "+rule+" exact UUID durable archive",()->findRemoved(id)!=null,200,()->{cleanup();next();});
        });
    }
    private void boundary(){
        stage("same-tick-99-100-101");Location l=fresh();cmd("pause");for(int i=0;i<98;i++)spawn(l,EntityType.COW,m->{});
        cmd("resume");await("boundary initialized98 matches physical entities",()->indexed(l,98),1200,()->{
            spawn(l,EntityType.COW,m->{});check(count(l)==99,"same tick first spawn reaches99");
            spawn(l,EntityType.COW,m->{});check(count(l)==100,"same tick second spawn reaches100");
            long before=numberField("blocked");spawn(l,EntityType.COW,m->{});
            check(count(l)==100&&numberField("blocked")==before+1,"same tick third spawn rejected at101");cleanup();next();
        });
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void transformed(EntityTransformEvent event){if(running){transforms.put(event.getEntity().getUniqueId(),List.copyOf(event.getTransformedEntities()));created.addAll(event.getTransformedEntities());}}
    private void transformation(){
        stage("at-cap-real-mooshroom-shear-transformation");cmd("pause");Location l=fresh();for(int i=0;i<99;i++)spawn(l,EntityType.COW,m->{});
        MushroomCow original=(MushroomCow)spawn(l,EntityType.MOOSHROOM,m->((Ageable)m).setAdult());
        cmd("resume");await("transform initialized100 matches physical entities",()->indexed(l,100),1200,()->{
            check(count(l)==100&&original.readyToBeSheared(),"100 mobs ready before real shear");long blocked=numberField("blocked"),removed=numberField("removed");
            original.shear();later(10,()->{
                List<Entity> replacements=transforms.get(original.getUniqueId());
                check(replacements!=null&&replacements.size()==1,"real API shear emits one-to-one transform");
                check(!original.isValid()&&replacements!=null&&replacements.size()==1&&replacements.get(0).isValid()&&replacements.get(0).getType()==EntityType.COW,"mooshroom becomes living cow at cap");
                check(count(l)==100,"one-to-one transformation keeps100");check(numberField("blocked")==blocked&&numberField("removed")==removed,"one-to-one transform neither canceled nor evicted");
                for(Entity e:l.getChunk().getEntities())if(e instanceof Item)e.remove();cleanup();next();
            });
        });
    }
    private void teleport(){
        stage("arrival-eviction");cmd("pause");Location target=fresh(),source=fresh();for(int i=0;i<100;i++)spawn(target,EntityType.COW,m->{});
        Mob incoming=spawn(source,EntityType.PIG,m->{});cmd("resume");await("teleport initialized target100 and source1",()->indexed(target,100)&&indexed(source,1),1200,()->{
            check(incoming.teleport(target),"teleport event accepted");trace(incoming,"teleport");
            await("teleport overload removed",()->count(target)==100,300,()->{
                check(!incoming.isValid(),"arrival candidate archived and removed");cleanup();next();
            });
        });
    }
    private void coordinates(){
        stage("negative-coordinate-height-aggregation");cmd("pause");Location low=location(-1,-1,70),high=location(-1,-1,170);
        for(int i=0;i<51;i++)spawn(low,EntityType.COW,m->{});for(int i=0;i<50;i++)spawn(high,EntityType.PIG,m->{});
        check(count(low)==101,"negative chunk shares all heights");cmd("resume");
        await("negative height chunk reduced",()->count(low)==100,300,()->{cleanup();next();});
    }
    private void otherWorld(){
        stage("non-target-world");cmd("pause");other=getServer().getWorld("Main_nether");
        if(other==null)other=getServer().createWorld(new WorldCreator("Main_nether").type(WorldType.FLAT).generateStructures(false));
        if(other==null)throw new IllegalStateException("Cannot create non-target world");
        other.setGameRule(GameRule.DO_MOB_SPAWNING,false);other.setGameRule(GameRule.MAX_ENTITY_CRAMMING,0);
        Location l=new Location(other,8,80,8);other.getChunkAt(0,0).addPluginChunkTicket(this);
        for(int i=0;i<105;i++)spawn(l,EntityType.COW,m->{});cmd("resume");
        later(120,()->{check(count(l)==105,"Main_nether keeps105 without restriction");cleanup();next();});
    }
    private void dryRun(){
        stage("dry-run-no-delete-no-spawn-cancel");cmd("pause");subject.getConfig().set("dry-run",true);subject.saveConfig();cmd("reload");cmd("resume");
        Location l=fresh();for(int i=0;i<101;i++)spawn(l,EntityType.COW,m->{});long blocked=numberField("blocked"),removed=numberField("removed");
        later(120,()->{
            spawn(l,EntityType.PIG,m->{});check(count(l)==102,"dry-run retains overload and accepts new mob");
            check(numberField("blocked")==blocked&&numberField("removed")==removed,"dry-run counters unchanged");
            cmd("pause");subject.getConfig().set("dry-run",false);subject.saveConfig();cmd("reload");cleanup();next();
        });
    }
    private void recovery(){
        stage("archive-restore-uuid-equipment-pdc");cmd("pause");Location l=fresh();for(int i=0;i<100;i++)spawn(l,EntityType.COW,m->{});
        cmd("resume");await("recovery initialized100 matches physical entities",()->indexed(l,100),1200,()->{
            long removedBefore=numberField("removed");
            Mob proof=spawn(l,EntityType.ZOMBIE,SpawnReason.CUSTOM,m->{((Zombie)m).setShouldBurnInDay(false);m.getEquipment().setHelmet(new ItemStack(Material.DIAMOND_HELMET));m.getEquipment().setItemInMainHand(new ItemStack(Material.DIAMOND_SWORD));m.getPersistentDataContainer().set(pdcKey,PersistentDataType.STRING,"exact-proof-123");});
            restoreUuid=proof.getUniqueId();trace(proof,"recovery");check(proof.isValid()&&count(l)==101,"CUSTOM recovery proof spawned alive into initialized100");
            await("proof eviction increments limiter removed count",()->!proof.isValid()&&count(l)==100&&numberField("removed")==removedBefore+1,300,()->{
                cmd("pause");await("proof UUID removed marker durable",()->findRemoved(restoreUuid)!=null,200,()->{
                    restoreId=findRemoved(restoreUuid);check(restoreId!=null,"proof UUID archive includes properties plus removed marker");cmd("restore "+restoreId);
                    later(5,()->{
                        Entity restored=getServer().getEntity(restoreUuid);check(restored instanceof Mob&&restored.isValid(),"restored original UUID");
                        if(restored instanceof Mob m){created.add(m);check(m.getEquipment().getHelmet().getType()==Material.DIAMOND_HELMET&&m.getEquipment().getItemInMainHand().getType()==Material.DIAMOND_SWORD,"restored exact equipment types");check("exact-proof-123".equals(m.getPersistentDataContainer().get(pdcKey,PersistentDataType.STRING)),"restored PDC payload");}
                        int before=count(l);cmd("restore "+restoreId);check(count(l)==before,"duplicate restore adds no entity");
                        await("restored marker durable",()->Files.isRegularFile(archivePath().resolve(restoreId+".restored")),200,()->{cleanup();next();});
                    });
                });
            });
        });
    }
    private String findRemoved(UUID id){try(var paths=Files.list(archivePath())){return paths.filter(p->p.getFileName().toString().endsWith("-"+id+".removed")).map(p->p.getFileName().toString().replace(".removed","")).findFirst().orElse(null);}catch(Exception e){return null;}}
    private void race(String mode){
        stage("async-recheck-"+mode);cmd("pause");Location l=fresh();
        EntityType type=mode.equals("tame")?EntityType.WOLF:mode.equals("saddle")?EntityType.PIG:EntityType.COW;
        for(int i=0;i<101;i++)spawn(l,type,m->{});
        gate=new CountDownLatch(1);entered=new AtomicBooleanFlag();
        try{ExecutorService writer=(ExecutorService)field(field(subject,"archive"),"writer");CountDownLatch release=gate;AtomicBooleanFlag signal=entered;writer.submit(()->{signal.value=true;try{release.await(10,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}});}catch(Exception e){throw new RuntimeException(e);}
        await("writer blocked",()->entered.value,50,()->{
            cmd("resume");await("snapshot pending for race",()->pendingCandidate(l)!=null,100,()->{
                candidate=pendingCandidate(l);check(candidate!=null,"captured pending candidate "+mode);Mob protectedCandidate=candidate;
                if(mode.equals("saddle")||mode.equals("reload")||mode.equals("unload")){staleRecheck(protectedCandidate,mode,l);return;}
                switch(mode){
                    case "name" -> candidate.setCustomName("named-during-persistence");
                    case "tame" -> ((Tameable)candidate).setTamed(true);
                    case "move" -> candidate.teleport(fresh());
                    case "pause" -> cmd("pause");
                }
                gate.countDown();gate=null;
                later(30,()->{check(protectedCandidate.isValid(),"candidate survives async "+mode+" mutation");cleanup();next();});
            });
        });
    }
    private void staleRecheck(Mob mob,String mode,Location l){
        UUID uuid=mob.getUniqueId();String oldId=pendingId(uuid);CountDownLatch originalGate=gate;
        gate=new CountDownLatch(1);entered=new AtomicBooleanFlag();
        ExecutorService writer=(ExecutorService)field(field(subject,"archive"),"writer");
        CountDownLatch secondGate=gate;AtomicBooleanFlag secondSignal=entered;
        writer.submit(()->{secondSignal.value=true;try{secondGate.await(10,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}});
        switch(mode){
            case "saddle" -> ((Pig)mob).setSaddle(true);
            case "reload" -> cmd("reload");
            case "unload" -> {
                world.removePluginChunkTicket(l.getBlockX()>>4,l.getBlockZ()>>4,this);
                if(!world.unloadChunk(l.getBlockX()>>4,l.getBlockZ()>>4,true)){
                    assertions.add("{\"skipped\":true,\"message\":\"chunk unload refused by server\"}");getLogger().warning("TEST_SKIP chunk unload refused");
                    originalGate.countDown();gate.countDown();gate=null;cleanup();next();return;
                }
                check(!world.isChunkLoaded(l.getBlockX()>>4,l.getBlockZ()>>4),"pending entity chunk unloaded");
            }
        }
        originalGate.countDown();
        await(mode+" stale snapshot rechecked",()->entered.value&&!Objects.equals(oldId,pendingId(uuid)),100,()->{
            cmd("pause");check(!Files.exists(archivePath().resolve(oldId+".removed")),"stale "+mode+" snapshot has no removed marker");
            if(!mode.equals("unload"))check(mob.isValid()&&(!mode.equals("saddle")||((Pig)mob).hasSaddle()),"candidate survives "+mode+" during persistence");
            gate.countDown();gate=null;
            if(mode.equals("unload")){
                world.getChunkAt(l.getBlockX()>>4,l.getBlockZ()>>4).addPluginChunkTicket(this);
                await("unloaded UUID reappears intact",()->getServer().getEntity(uuid)!=null,100,()->{
                    check(count(l)==101,"unload during persistence preserves101 saved mobs");
                    created.addAll(Arrays.asList(l.getChunk().getEntities()));cleanup();next();
                });
            }else {cleanup();next();}
        });
    }
    private String pendingId(UUID id){try{for(Object p:((Map<?,?>)field(subject,"pending")).values())if(id.equals(access(p,"entity")))return (String)access(p,"id");return null;}catch(Exception e){throw new RuntimeException(e);}}
    private Mob pendingCandidate(Location l){try{
        for(Object p:((Map<?,?>)field(subject,"pending")).values()){
            Object key=access(p,"key");if(((Integer)access(key,"x"))==(l.getBlockX()>>4)&&((Integer)access(key,"z"))==(l.getBlockZ()>>4))return (Mob)getServer().getEntity((UUID)access(p,"entity"));
        }return null;
    }catch(Exception e){throw new RuntimeException(e);}}
    private void bucketAsset(){
        stage("bucket-resource-not-lost");cmd("pause");Location l=fresh();for(int i=0;i<100;i++)spawn(l,EntityType.COW,m->{});
        cmd("resume");await("BUCKET initialized100 matches physical entities",()->indexed(l,100),1200,()->{
            long blocked=numberField("blocked");Mob fish=spawn(l,EntityType.COD,SpawnReason.BUCKET,m->m.getPersistentDataContainer().set(pdcKey,PersistentDataType.STRING,"bucket-resource-proof"));UUID id=fish.getUniqueId();trace(fish,"BUCKET");
            check(fish.isValid()&&count(l)==101,"BUCKET arrival alive immediately at cap");check(numberField("blocked")==blocked,"BUCKET never immediately canceled");
            await("BUCKET arrival evicted after archive",()->!fish.isValid()&&count(l)==100,300,()->{
                cmd("pause");await("BUCKET removed archive durable",()->findRemoved(id)!=null,200,()->{
                    String archiveId=findRemoved(id);try{
                        Properties archive=new Properties();try(var in=Files.newInputStream(archivePath().resolve(archiveId+".properties"))){archive.load(in);}
                        check(archive.getProperty("nbt")!=null&&!archive.getProperty("nbt").isBlank(),"BUCKET snapshot retains NBT");
                        Entity deserialized=Bukkit.getUnsafe().deserializeEntity(Base64.getDecoder().decode(archive.getProperty("nbt")),world,true,false);
                        check(id.equals(deserialized.getUniqueId())&&"bucket-resource-proof".equals(deserialized.getPersistentDataContainer().get(pdcKey,PersistentDataType.STRING)),"BUCKET archived UUID/PDC retained");
                    }catch(Exception e){throw new RuntimeException(e);}cleanup();next();
                });
            });
        });
    }
    private void protectedWarning(){
        stage("protected-only-console-warning");cmd("pause");Location l=fresh();for(int i=0;i<3;i++)spawn(l,EntityType.COW,m->m.setCustomName("protected-warning-proof"));
        int originalThreshold=subject.getConfig().getInt("protected-warning.threshold");int originalSustained=subject.getConfig().getInt("protected-warning.sustained-seconds");int originalCooldown=subject.getConfig().getInt("protected-warning.cooldown-seconds");int originalInterval=subject.getConfig().getInt("check-interval-ticks");
        subject.getConfig().set("protected-warning.threshold",1);subject.getConfig().set("protected-warning.sustained-seconds",1);subject.getConfig().set("protected-warning.cooldown-seconds",2);subject.getConfig().set("check-interval-ticks",2);subject.saveConfig();cmd("reload");
        AtomicBooleanFlag warning=new AtomicBooleanFlag();Handler capture=new Handler(){public void publish(LogRecord r){if(r.getMessage().contains("保護モブの過密")&&r.getMessage().contains("chunk="+(l.getBlockX()>>4)+","+(l.getBlockZ()>>4)))warning.value=true;}public void flush(){}public void close(){}};
        subject.getLogger().addHandler(capture);long removed=numberField("removed");cmd("resume");
        await("protected-only warning logged to console",()->warning.value,100,()->{
            subject.getLogger().removeHandler(capture);check(count(l)==0&&Arrays.stream(l.getChunk().getEntities()).filter(e->e instanceof Mob).count()==3,"protected-only warning retains3 uncounted mobs");check(numberField("removed")==removed,"protected-only warning removes zero");
            cmd("pause");subject.getConfig().set("protected-warning.threshold",originalThreshold);subject.getConfig().set("protected-warning.sustained-seconds",originalSustained);subject.getConfig().set("protected-warning.cooldown-seconds",originalCooldown);subject.getConfig().set("check-interval-ticks",originalInterval);subject.saveConfig();cmd("reload");cleanup();next();
        });
    }
    private void load(){
        stage("load-1000");cmd("pause");Location l=fresh();double baseline=getServer().getAverageTickTime();long spawnStart=System.nanoTime();
        for(int i=0;i<1000;i++)spawn(l,EntityType.COW,m->{});
        metric("spawn1000-main-thread-ms",(System.nanoTime()-spawnStart)/1e6);check(count(l)==1000,"1000 paused mobs prepared");
        long removedStart=numberField("removed"),loadStart=System.nanoTime();final double[] peak={baseline};cmd("resume");
        await("1000 converges to100",()->{peak[0]=Math.max(peak[0],getServer().getAverageTickTime());return count(l)==100;},6000,()->{
            check(numberField("removed")-removedStart==900,"1000-load archives900 removals");
            metric("mspt-baseline",baseline);metric("mspt-load-max-rolling-average",peak[0]);metric("mspt-rolling-additional",Math.max(0,peak[0]-baseline));metric("load-convergence-wall-seconds",(System.nanoTime()-loadStart)/1e9);
            check(maxActualRemoved<=10,"actual removals per observed tick <=10; max="+maxActualRemoved);
            check(maxPending<=20,"pending chunks <=20; max="+maxPending);cleanup();next();
        });
    }
    private void archiveFailure(){
        stage("archive-write-failure-failclosed");cmd("pause");Location l=fresh();for(int i=0;i<101;i++)spawn(l,EntityType.PIG,m->{});
        await("drain prior writer",()->((Map<?,?>)field(subject,"pending")).isEmpty()&&((List<?>)field(subject,"markers")).isEmpty(),200,()->{
            try{
                Path root=archivePath();movedArchive=root.resolveSibling("archive-test-preserved");Files.move(root,movedArchive);Files.writeString(root,"injected invalid directory");
                // Enable via reload; resume's probe would correctly reject before a snapshot is attempted.
                subject.getConfig().set("enabled",true);subject.saveConfig();cmd("reload");
                await("safety-stop after write failure",()->Files.isRegularFile(subject.getDataFolder().toPath().resolve("safety-stop.txt")),300,()->{
                    check(count(l)==101,"archive write failure deletes zero mobs");check((Boolean)field(subject,"stopped"),"archive failure stops limiter");
                    cmd("pause");restoreArchivePath();cleanup();next();
                });
            }catch(Exception e){throw new RuntimeException(e);}
        });
    }
    private void restoreArchivePath(){try{if(movedArchive!=null&&Files.isDirectory(movedArchive)){Files.deleteIfExists(archivePath());Files.move(movedArchive,archivePath());movedArchive=null;}}catch(Exception e){throw new RuntimeException(e);}}
    private void finish(){
        cmd("pause");check(maxActualRemoved<=10,"global actual removal tick ceiling");
        metric("total-seconds",(System.nanoTime()-startNanos)/1e9);metric("max-actual-removals-tick",maxActualRemoved);metric("max-pending-chunks",maxPending);
        running=false;if(monitor!=null)monitor.cancel();writeResults();getLogger().info("MOBLIMIT_TEST_COMPLETE assertions="+assertionCount+" failures="+failures+" result="+(failures==0?"PASS":"FAIL"));
    }
    private void failFatal(Throwable e){if(!running&&startNanos==0)startNanos=System.nanoTime();failures++;assertions.add("{\"pass\":false,\"message\":\""+escape("FATAL "+e)+"\"}");getLogger().severe("FAIL FATAL "+e);e.printStackTrace();if(gate!=null)gate.countDown();try{restoreArchivePath();}catch(Exception ignored){}try{if(subject!=null)cmd("pause");}catch(Exception ignored){}running=false;if(monitor!=null)monitor.cancel();writeResults();getLogger().info("MOBLIMIT_TEST_COMPLETE failures="+failures+" result=FAIL");}
    private void writeResults(){try{Files.writeString(getDataFolder().toPath().resolve("results.json"),"{\n\"assertions\":"+assertionCount+",\n\"failures\":"+failures+",\n\"result\":\""+(failures==0?"PASS":"FAIL")+"\",\n\"checks\":["+String.join(",\n",assertions)+"],\n\"metrics\":{ "+String.join(",\n",metrics)+"},\n\"diagnostics\":["+String.join(",\n",diagnostics)+"]\n}\n");}catch(Exception e){getLogger().severe("Result writing failed "+e);}}
    private void check(boolean ok,String text){assertionCount++;if(!ok)failures++;assertions.add("{\"pass\":"+ok+",\"message\":\""+escape(text)+"\"}");getLogger().info((ok?"ASSERT PASS ":"ASSERT FAIL ")+text);}
    private void metric(String key,double value){metrics.add("\""+key+"\":"+value);getLogger().info("METRIC "+key+"="+value);}
    private static String escape(String s){return s.replace("\\","\\\\").replace("\"","\\\"").replace("\n","\\n").replace("\r","\\r");}
    private void stage(String name){getLogger().info("TEST_STAGE "+name);}
    private void next(){later(2,()->{if(!stages.isEmpty())stages.remove().run();});}
    private void later(int ticks,Runnable r){getServer().getScheduler().runTaskLater(this,()->{if(running)guard(r);},ticks);}
    private void guard(Runnable r){try{r.run();}catch(Throwable e){failFatal(e);}}
    private void await(String name,BooleanSupplier condition,int deadlineTicks,Runnable success){
        if(condition.getAsBoolean()){check(true,name);success.run();return;}
        if(deadlineTicks<=0)throw new IllegalStateException("Timeout: "+name);
        later(2,()->await(name,condition,deadlineTicks-2,success));
    }
    private void cmd(String command){if(!getServer().dispatchCommand(getServer().getConsoleSender(),"dommoblimit "+command))throw new IllegalStateException("command failed "+command);}
    private Location fresh(){return location(nextChunk+=4,0,80);}
    private Location location(int cx,int cz,int y){world.getChunkAt(cx,cz).addPluginChunkTicket(this);return new Location(world,cx*16+8.5,y,cz*16+8.5);}
    private void trace(Mob desired,String label){
        UUID desiredId=desired.getUniqueId();Location location=desired.getLocation().clone();long startTick=numberField("tick");
        final String[] last={null};final int[] samples={0};final BukkitTask[] task={null};
        Runnable sample=()->{
            try{
                Object key=null,bucket=null;Map<?,?> pending=(Map<?,?>)field(subject,"pending");
                for(var entry:((Map<?,?>)field(subject,"buckets")).entrySet()){
                    Object k=entry.getKey();if(location.getWorld().getUID().equals(access(k,"world"))&&(location.getBlockX()>>4)==(Integer)access(k,"x")&&(location.getBlockZ()>>4)==(Integer)access(k,"z")){key=k;bucket=entry.getValue();break;}
                }
                int dirtyPosition=-1,index=0;for(Object dirtyKey:(Set<?>)field(subject,"dirty")){if(Objects.equals(key,dirtyKey)){dirtyPosition=index;break;}index++;}
                long tick=numberField("tick");Object arrival=bucket==null?null:field(bucket,"arrival");Object p=key==null?null:pending.get(key);
                String pendingInfo="none";
                if(p!=null){
                    UUID pendingUuid=(UUID)access(p,"entity");Mob live=(Mob)getServer().getEntity(pendingUuid);Object stored=access(p,"assets");
                    Method assetMethod=subject.getClass().getDeclaredMethod("assets",Mob.class);assetMethod.setAccessible(true);Object current=live==null?null:assetMethod.invoke(null,live);
                    Method same=stored.getClass().getDeclaredMethod("same",stored.getClass());same.setAccessible(true);boolean equal=current!=null&&(Boolean)same.invoke(current,stored);
                    List<String> changes=new ArrayList<>();if(current!=null){
                        ItemStack[] a=(ItemStack[])access(stored,"equipment"),b=(ItemStack[])access(current,"equipment");
                        for(int i=0;i<a.length;i++)if(!Objects.equals(a[i],b[i]))changes.add(org.bukkit.inventory.EquipmentSlot.values()[i]+":"+itemBrief(a[i])+"->"+itemBrief(b[i]));
                        for(String name:List.of("inventory","passengers","vehicle","leashHolder"))if(!Objects.deepEquals(access(stored,name),access(current,name)))changes.add(name+" differs");
                    }
                    pendingInfo="uuid="+pendingUuid+" id="+access(p,"id")+" sameDesired="+pendingUuid.equals(desiredId)+" valid="+(live!=null&&live.isValid())+" ageMillis="+(System.currentTimeMillis()-((Number)access(p,"since")).longValue())+" futureDone="+((CompletableFuture<?>)access(p,"future")).isDone()+" assetsSame="+equal+" diff="+changes;
                }
                String state="desired="+desiredId+" type="+desired.getType()+" valid="+desired.isValid()+" arrival="+arrival+" dirtyPosition="+dirtyPosition+" dirtySize="+((Set<?>)field(subject,"dirty")).size()+" pending{"+pendingInfo+"}";
                if(!state.equals(last[0])){String line="DIAG "+label+" elapsedTicks="+(tick-startTick)+" "+state;getLogger().info(line);diagnostics.add("\""+escape(line)+"\"");last[0]=state;}
                if(++samples[0]>=120||!running||(!desired.isValid()&&p==null))if(task[0]!=null)task[0].cancel();
            }catch(Exception e){throw new RuntimeException(e);}
        };
        sample.run();task[0]=getServer().getScheduler().runTaskTimer(this,()->guard(sample),1,1);
    }
    private static String itemBrief(ItemStack item){return item==null?"null":item.getType()+"*"+item.getAmount()+"/metaHash="+(item.hasItemMeta()?item.getItemMeta().hashCode():0);}
    private boolean indexed(Location l,int expected){
        int cx=l.getBlockX()>>4,cz=l.getBlockZ()>>4;UUID worldId=l.getWorld().getUID();
        try{
            Map<?,?> buckets=(Map<?,?>)field(subject,"buckets"),locations=(Map<?,?>)field(subject,"locations");
            Object targetKey=null,targetBucket=null;
            for(var entry:buckets.entrySet()){
                Object key=entry.getKey();if(worldId.equals(access(key,"world"))&&cx==(Integer)access(key,"x")&&cz==(Integer)access(key,"z")){targetKey=key;targetBucket=entry.getValue();break;}
            }
            if(targetBucket==null||!(Boolean)field(targetBucket,"initialized")||count(l)!=expected)return false;
            Set<UUID> physical=new HashSet<>(),indexed=new HashSet<>();
            for(Entity e:l.getChunk().getEntities())if(e instanceof Mob&&e.isValid()&&!e.isDead())physical.add(e.getUniqueId());
            for(Object value:((Map<?,?>)field(targetBucket,"mobs")).values()){
                Mob m=(Mob)value;if(m.isValid()&&!m.isDead()&&worldId.equals(m.getWorld().getUID())&&(m.getLocation().getBlockX()>>4)==cx&&(m.getLocation().getBlockZ()>>4)==cz)indexed.add(m.getUniqueId());
            }
            if(!physical.equals(indexed))return false;
            for(UUID uuid:physical)if(!Objects.equals(targetKey,locations.get(uuid)))return false;
            return true;
        }catch(Exception e){throw new RuntimeException(e);}
    }
    private Mob spawn(Location l,EntityType type,Consumer<Mob> extra){return spawn(l,type,SpawnReason.NATURAL,extra);}
    private Mob spawn(Location l,EntityType type,SpawnReason reason,Consumer<Mob> extra){
        Class<? extends Entity> c=Objects.requireNonNull(type.getEntityClass());
        Entity e=l.getWorld().spawn(l,c,reason,v->{if(v instanceof Mob m){m.setAI(false);m.setCollidable(false);m.setGravity(false);m.setInvulnerable(true);m.setPersistent(true);m.setRemoveWhenFarAway(false);extra.accept(m);}});
        created.add(e);return (Mob)e;
    }
    private static boolean counted(Entity e){return e instanceof Mob&&e.getCustomName()==null&&!(e instanceof AbstractVillager)&&!(e instanceof Tameable t&&t.isTamed());}
    private int count(Location l){int n=0;for(Entity e:l.getWorld().getChunkAt(l.getBlockX()>>4,l.getBlockZ()>>4).getEntities())if(e.isValid()&&counted(e))n++;return n;}
    private void cleanup(){cmd("pause");for(Entity e:created)if(e.isValid())e.remove();created.clear();}
    private Path archivePath(){return subject.getDataFolder().toPath().resolve("archive");}
    private long numberField(String name){return ((Number)field(subject,name)).longValue();}
    private static Object field(Object object,String name){try{Field f=object.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(object);}catch(Exception e){throw new RuntimeException(e);}}
    private static Object access(Object record,String name)throws Exception{Method m=record.getClass().getDeclaredMethod(name);m.setAccessible(true);return m.invoke(record);}
}
