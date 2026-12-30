package dev.lodsync.server;

import dev.lodsync.Packet;
import dev.lodsync.SyncConfig;
import dev.lodsync.core.SectionCodec;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.*;
import net.fabricmc.fabric.api.networking.v1.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.world.level.*;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

import java.util.*;
import java.util.concurrent.*;

public final class SyncMod implements ModInitializer {
    private static final Map<ServerLevel,DimensionCache> worlds=new IdentityHashMap<>();
    private static final Map<ServerPlayer,Subscription> clients=new LinkedHashMap<>();
    private static final Map<ServerPlayer,Handshake> hellos=new IdentityHashMap<>();
    private static Outbound outbound;
    private static ScheduledThreadPoolExecutor executor;
    private static Background background;
    private static volatile MinecraftServer currentServer;
    static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger("voxystream");
    private static long offlineBytes;
    private static LodStore store;
    static Prewarm prewarm;
    static Selection selection;
    private static double mspt;
    private static boolean stopping;
    private static final java.util.concurrent.atomic.AtomicBoolean flushQueued=new java.util.concurrent.atomic.AtomicBoolean();

    private static void end(ServerPlayer player,String reason) {
        var sub=clients.remove(player);
        if (sub==null) return;
        sub.close();
        offlineBytes+=sub.sent;
        LOG.info("LOD end player={} dimension={} reason={} bytes={} compressedBytes={} bodies={} prewarmBodies={}",
                player.getName().getString(),sub.level.dimension().identifier(),reason,sub.sent,sub.compressed,sub.bodiesSent,sub.prewarmSent);
    }

    private static void start(MinecraftServer server) {
        var c=SyncConfig.get();
        LOG.info("LOD v{} planWorkers={} analysisWorkers={} readWorkers={}",
                net.fabricmc.loader.api.FabricLoader.getInstance().getModContainer("voxystream").orElseThrow()
                        .getMetadata().getVersion().getFriendlyString(),c.planWorkers,c.analysisWorkers,c.readWorkers);
        LOG.info("LOD {}",Outbound.limits());
        LOG.info("LOD overworld sampling={} surfaceProfile={} surfaceDepth={}",LodStore.sampling(c),
                c.surfaceMode?c.surfaceProfile:"off",c.surfaceMode?c.surfaceDepth:0);
        var root=server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
        var dims=new ArrayList<LodStore.Dimension>();
        for (var level:server.getAllLevels())
            dims.add(new LodStore.Dimension(level.dimension().identifier().toString(),level.getMinY(),level.getHeight()));
        if (c.persistenceEnabled) {
            try {
                store=new LodStore(root.resolve("voxystream").resolve(LodStore.fileName(c)),c,dims);
            } catch (Exception e) { LOG.warn("LOD store unavailable, using bounded memory only",e); }
        }
        var targets=new HashMap<String,Prewarm.Target>();
        for (var level:server.getAllLevels()) {
            var id=level.dimension().identifier().toString();
            var cache=cache(level);
            var context=new Anvil.Context(LevelHeightAccessor.create(level.getMinY(),level.getHeight()),
                    PalettedContainerFactory.create(level.registryAccess()),level.dimensionType().hasSkyLight());
            cache.attach(store,id,context);
            LOG.info("LOD loaded {} {} {}",id,cache.status(),store==null?"memory":store.status());
            targets.put(id,new Prewarm.Target(DimensionType.getStorageFolder(level.dimension(),root).resolve("region"),context,cache));
        }
        selection=new Selection(c);
        if (store==null) return;
        prewarm=new Prewarm(targets,store,executor,c);
        prewarm.pending=worlds.values().stream().mapToInt(DimensionCache::backlog).sum();
        prewarm.players=server.getPlayerCount();
        prewarm.mspt=server.getCurrentSmoothedTickTime();
        if (c.autoPrewarmEnabled) prewarm.automatic();
        executor.scheduleWithFixedDelay(()->{
            try {
                maintenance();
            } catch (RuntimeException e) {
                // An exception escaping a scheduled task suppresses all later flushes.
                store.warn("maintenance failed",e);
            }
        },100,100,TimeUnit.MILLISECONDS);
    }
    private static void maintenance() {
        var live=SyncConfig.get();
        store.maintain(System.nanoTime(),false);
        prewarm.report();
        if (prewarm.pending<=live.prewarmMaxLivePending && prewarm.mspt<=live.prewarmMaxMspt)
            store.refresh();
    }
    static void await(ExecutorService pool) {
        boolean interrupted=false;
        while (!pool.isTerminated()) {
            try { pool.awaitTermination(1,TimeUnit.SECONDS); }
            catch (InterruptedException e) { interrupted=true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
    private static void stop(MinecraftServer server) {
        if (stopping) return;
        stopping=true;
        currentServer=null;
        clients.values().forEach(Subscription::close);
        if (selection!=null) selection.cancelPreview();
        if (prewarm!=null) prewarm.close();
        if (store!=null) store.stopReaders();
        executor.shutdown();
        await(executor);
        background.close();
        if (store!=null) {
            try { store.close(); } catch (RuntimeException e) { LOG.warn("LOD close failed",e); }
        }
        store=null;
        prewarm=null;
        selection=null;
        clients.clear();
        hellos.clear();
        outbound=null;
        flushQueued.set(false);
        worlds.clear();
        offlineBytes=0;
    }

    @Override public void onInitialize() {
        SyncConfig.init();
        Packet.register();
        ServerLifecycleEvents.SERVER_STARTING.register(server->{
            stopping=false;
            outbound=new Outbound();
            mspt=0;
            background=new Background(SyncConfig.get());
            background.plans.execute(Subscription::warmup);
            currentServer=server;
            executor=new ScheduledThreadPoolExecutor(1,Thread.ofPlatform().daemon().name("LOD mip").factory());
            executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
            executor.execute(()->{
                try { SectionCodec.warmup(); }
                catch (RuntimeException error) { LOG.warn("LOD codec warmup failed",error); }
            });
        });
        ServerLifecycleEvents.SERVER_STARTED.register(SyncMod::start);
        ServerLifecycleEvents.SERVER_STOPPING.register(SyncMod::stop);
        ServerLifecycleEvents.SERVER_STOPPED.register(SyncMod::stop);
        ServerLevelEvents.UNLOAD.register((server,level)->worlds.remove(level));
        ServerChunkEvents.CHUNK_LOAD.register((level,chunk,generated)->{
            if (stopping) return;
            var cache=cache(level);
            cache.loaded.add(chunk.getPos().pack());
            cache.mark(chunk.getPos());
        });
        ServerChunkEvents.CHUNK_UNLOAD.register((level,chunk)->{
            if (!stopping) cache(level).loaded.remove(chunk.getPos().pack());
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler,server)->server.execute(()->{
            hellos.remove(handler.player);
            end(handler.player,"disconnect");
        }));
        ServerPlayNetworking.registerGlobalReceiver(Packet.UP,(p,context)->{
            if (stopping) return;
            var player=context.player();
            if (p.kind()==Packet.Kind.HELLO) {
                if (p.dimension().equals(player.level().dimension().identifier().toString()) &&
                        ServerPlayNetworking.canSend(player,Packet.DOWN))
                    hellos.computeIfAbsent(player,k->new Handshake()).offer(p);
            } else {
                var sub=clients.get(player);
                if (sub!=null && sub.level==player.level()) sub.request(p);
            }
        });
        ServerTickEvents.END_SERVER_TICK.register(server->{
            if (stopping) return;
            long now=System.nanoTime();
            hellos.entrySet().removeIf(entry->{
                var player=entry.getKey();
                if (player.isRemoved() || !ServerPlayNetworking.canSend(player,Packet.DOWN)) return true;
                var p=entry.getValue().poll(now,clients.get(player),player.level().dimension().identifier().toString());
                if (p!=null) {
                    var next=new Subscription(player,p,background.plans);
                    next.inheritBudget(clients.get(player));
                    end(player,"renegotiate");
                    clients.put(player,next);
                    LOG.info("LOD start player={} dimension={} radius={} vanilla={}",player.getName().getString(),
                            p.dimension(),next.radius,next.vanilla);
                }
                return false;
            });
            for (var p:List.copyOf(clients.keySet())) {
                if (p.isRemoved() || clients.get(p).level!=p.level() || !ServerPlayNetworking.canSend(p,Packet.DOWN))
                    end(p,"player/dimension/channel changed");
            }
            clients.values().forEach(sub->sub.poll(cache(sub.level)));
            worlds.forEach((level,cache)->cache.tick(level,executor,clients.values().stream().anyMatch(s->s.level==level)));
            mspt=server.getCurrentSmoothedTickTime();
            boolean slow=!Double.isFinite(mspt) || mspt>40;
            clients.forEach((player,sub)->sub.prepare(player.chunkPosition().x(),player.chunkPosition().z(),
                    player.getYRot(),server.getTickCount(),cache(sub.level),slow));
            outbound.tick(List.copyOf(clients.values()),now);
            if (prewarm!=null) {
                prewarm.players=server.getPlayerCount();
                prewarm.mspt=mspt;
                prewarm.pending=worlds.values().stream().mapToInt(DimensionCache::backlog).sum();
                var c=SyncConfig.get();
                if (c.playerFollowPrewarmEnabled && c.prewarmWhenPlayersOnline && prewarm.players>0) {
                    var targets=new ArrayList<Prewarm.Player>();
                    for (var p:server.getPlayerList().getPlayers()) {
                        if (p.level().dimension().identifier().toString().equals(c.prewarmDimension))
                            targets.add(new Prewarm.Player(p.getGameProfile().name(),p.getBlockX(),p.getBlockZ()));
                    }
                    prewarm.follow(targets);
                } else prewarm.follow(List.of());
            }
        });
        CommandRegistrationCallback.EVENT.register((dispatcher,registries,environment)->AdminCommands.register(dispatcher));
    }

    static void changed(SyncConfig before) {
        var c=SyncConfig.get();
        if (prewarm!=null) prewarm.reconfigure(before);
        if (store!=null && (before.maxStoreBytes!=c.maxStoreBytes || before.minFreeDiskBytes!=c.minFreeDiskBytes ||
                before.persistCommitBatch!=c.persistCommitBatch || before.persistFlushSeconds!=c.persistFlushSeconds))
            executor.execute(()->{
                try { store.maintain(System.nanoTime(),true); }
                catch (RuntimeException error) { store.warn("maintenance failed",error); }
            });
        if (before.liveCaptureEnabled!=c.liveCaptureEnabled)
            worlds.values().forEach(cache->cache.capture(c.liveCaptureEnabled));
    }
    static String flush() {
        if (store==null) return "Persistence unavailable";
        if (flushQueued.compareAndSet(false,true)) executor.execute(()->{
            try { store.flush(); } finally { flushQueued.set(false); }
        });
        return "LOD flush queued";
    }
    static String persistInfo() {
        var c=SyncConfig.get();
        return store!=null?store.info():"persistence=false ("+(c.persistenceEnabled?"unavailable":"disabled")+
                ") sampling="+LodStore.sampling(c)+" maxStoreBytes="+c.maxStoreBytes+
                " minFreeDiskBytes="+c.minFreeDiskBytes+" compactStoreOnStartup="+c.compactStoreOnStartup;
    }
    static String players() {
        if (clients.isEmpty()) return "No active LOD subscriptions. "+Outbound.limits();
        var lines=new StringJoiner("\n");
        clients.forEach((p,s)->lines.add(s.status(p.getGameProfile().name())));
        return lines.toString();
    }
    static String status(ServerLevel level) {
        return status(level.dimension().identifier().toString(),cache(level));
    }
    static String status(String dimension,DimensionCache cache) {
        long online=clients.values().stream().mapToLong(s->s.sent).sum();
        return "dimension="+dimension+" "+Outbound.limits()+" planWorkers="+SyncConfig.get().planWorkers+
                " analysisWorkers="+SyncConfig.get().analysisWorkers+" readWorkers="+SyncConfig.get().readWorkers+
                " cullFarInterior="+SyncConfig.get().cullFarInterior+
                " simplifyFarLight="+SyncConfig.get().simplifyFarLight+" liveCapture="+SyncConfig.get().liveCaptureEnabled+" "+cache.status()+" subscribers="+clients.size()+
                " active="+clients.values().stream().map(s->s.level.dimension().identifier()).distinct().toList()+
                " onlineBytes="+online+" totalBytes="+(offlineBytes+online)+
                " compressedBytesOnline="+clients.values().stream().mapToLong(s->s.compressed).sum()+
                " bodies="+clients.values().stream().mapToLong(s->s.bodiesSent).sum()+
                " prewarmBodies="+clients.values().stream().mapToLong(s->s.prewarmSent).sum()+
                " manifestBytes="+clients.values().stream().mapToLong(s->s.manifestBytes).sum()+
                " mspt="+mspt+(store==null?" memory":store.status())+" "+(prewarm==null?"prewarm=IDLE":prewarm.status());
    }
    private static DimensionCache cache(ServerLevel level) {
        return worlds.computeIfAbsent(level,k->new DimensionCache(background.analysis));
    }
    public static void dirty(ServerLevel level,ChunkPos pos) {
        var server=currentServer;
        if (server==null) return;
        if (!server.isSameThread()) {
            // Lighting callbacks can run off-thread. Resolve the level only on the server.
            server.execute(()->{ if (server==currentServer) cache(level).mark(pos); });
        } else if (!stopping) cache(level).mark(pos);
    }
}
