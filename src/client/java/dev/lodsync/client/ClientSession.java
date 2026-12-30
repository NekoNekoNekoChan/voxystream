package dev.lodsync.client;

import dev.lodsync.Packet;
import dev.lodsync.SyncConfig;
import dev.lodsync.Packet.Entry;
import dev.lodsync.core.*;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.*;
import net.fabricmc.fabric.api.client.command.v2.*;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.*;
import net.fabricmc.fabric.api.client.networking.v1.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import java.io.IOException;
import java.lang.invoke.*;
import java.util.*;
import java.util.concurrent.*;

import static dev.lodsync.Packet.Kind.*;

public final class ClientSession {
    private static volatile boolean holderResolved;
    private static volatile MethodHandle holderGetter;

    private static VoxyRenderSystem currentRenderer() {
        MethodHandle getter = holderGetter;
        if (!holderResolved) {
            var lookup = MethodHandles.publicLookup();
            var type = MethodType.methodType(VoxyRenderSystem.class);
            for (String name : new String[] {
                    "me.cortex.voxy.client.core.IVoxyRenderSystemHolder",
                    "me.cortex.voxy.client.core.IGetVoxyRenderSystem"
            }) {
                try {
                    getter = lookup.findStatic(Class.forName(name), "getNullable", type);
                    break;
                } catch (Throwable ignored) {}
            }
            holderGetter = getter;
            holderResolved = true;
        }
        if (getter == null) return null;
        try { return (VoxyRenderSystem) getter.invokeExact(); }
        catch (Throwable ignored) { return null; }
    }

    private static ClientSession current;
    private final ClientLevel level;
    private final VoxyRenderSystem renderer;
    private final long challenge=ThreadLocalRandom.current().nextLong();
    private final String dimension;
    private final ClientPalette palette;
    private final BlobCache cache;
    private final Overlay overlay;
    private final Frontier frontier=new Frontier();
    private final Downloads downloads=new Downloads();
    private final Set<SectionKey> invalidated=new HashSet<>();
    private int decoding;
    // One mapped tile plus one overlay section cost 512 KiB before Voxy's own mesh/cache.
    private final int capacity=Math.min(SyncConfig.get().clientManifestLimit,
            (int)Math.clamp(Runtime.getRuntime().maxMemory()>>20,128,32768));
    private final ExecutorService decoder=new ThreadPoolExecutor(2,2,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128),Thread.ofPlatform().daemon().name("LOD cache ",0).factory());
    private final BlockingQueue<Decoded> completed=new ArrayBlockingQueue<>(64);
    private final int[] received=new int[5];
    private record Decoded(Entry entry,SectionCodec.Data data) {}
    private boolean sent, connected, changed;
    private long session;
    private int hits, failures, radius;
    private long receivedBytes, helloTime, firstSectionMs=-1, firstPublishMs=-1, nextWarning;
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger("voxystream");

    private synchronized void warn(String phase,Entry e,Throwable cause) {
        long now=System.nanoTime();
        if (nextWarning!=0 && now-nextWarning<0) return;
        nextWarning=now+TimeUnit.SECONDS.toNanos(5);
        LOG.warn("LOD {} failed key={} hash={}",phase,e.key(),e.hash(),cause);
    }
    private Fixture fixture;
    private Map<SectionKey,Overlay.Target> fixtureView=Map.of();

    private ClientSession(Minecraft mc,VoxyRenderSystem renderer) {
        this.renderer=renderer;
        level=mc.level;
        dimension=level.dimension().identifier().toString();
        palette=new ClientPalette(renderer.getEngine().getMapper(),level);
        overlay=new Overlay(renderer);
        var server=mc.getCurrentServer();
        cache=new BlobCache(server==null ? mc.getConnection().getConnection().getRemoteAddress().toString() : server.ip,dimension);
    }

    static void install() {
        ClientPlayNetworking.registerGlobalReceiver(Packet.DOWN,(p,ctx)->{
            if (current!=null && current.level==ctx.client().level) current.receive(p);
        });
        ClientWorldEvents.AFTER_CLIENT_WORLD_CHANGE.register((mc,level)->reset());
        ClientPlayConnectionEvents.DISCONNECT.register((listener,mc)->reset());
        ClientChunkEvents.CHUNK_UNLOAD.register((level,chunk)->{
            if (current!=null && current.level==level) current.overlay.unload(chunk.getPos());
        });
        ClientTickEvents.END_CLIENT_TICK.register(mc->{
            var renderer=mc.level==null || mc.getConnection()==null ? null : currentRenderer();
            if (current!=null && (current.level!=mc.level || current.renderer!=renderer)) reset();
            if (renderer==null || !VoxyConfig.CONFIG.isRenderingEnabled()) return;
            if (current==null && !mc.isLocalServer() && ClientPlayNetworking.canSend(Packet.UP))
                current=new ClientSession(mc,renderer);
            if (current!=null) current.tick(mc);
        });
        ClientCommandRegistrationCallback.EVENT.register((dispatcher,registry)->
                dispatcher.register(ClientCommandManager.literal("voxylodclient")
                        .then(ClientCommandManager.literal("diag").executes(ctx->command(ctx.getSource(),false)))
                        .then(ClientCommandManager.literal("treecheck").executes(ctx->{
                            TreeProbe.verify();
                            ctx.getSource().sendFeedback(Component.literal("CPU tree integrity OK (3 scenarios)"));
                            return 1;
                        }))
                        .then(ClientCommandManager.literal("fixture").executes(ctx->command(ctx.getSource(),true)))));
    }

    private static int command(FabricClientCommandSource source,boolean fixture) {
        var mc=Minecraft.getInstance();
        var renderer=currentRenderer();
        if (renderer==null) {
            source.sendFeedback(Component.literal("active=false connected=false Voxy renderer inactive"));
            return 0;
        }
        if (current==null && fixture) current=new ClientSession(mc,renderer);
        if (current!=null && fixture) current.advance(mc);
        source.sendFeedback(Component.literal(current==null ? "active=false connected=false" : current.diag()));
        return 1;
    }

    private void advance(Minecraft mc) {
        if (fixture==null) {
            var pos=mc.player.blockPosition();
            fixture=new Fixture(pos,renderer.getEngine().getMapper(),level);
        }
        if (fixture.step<7) fixtureView=fixture.next();
        else {
            fixture=null;
            fixtureView=Map.of();
        }
        changed=true;
        publish();
        if (fixture==null && !sent) reset();
    }

    private String diag() {
        return (fixture==null ? "fixture off" : fixture.info(Minecraft.getInstance().player))+" active="+(current==this)+" connected="+connected+
                " received="+Arrays.toString(received)+" L0="+received[0]+" L1="+received[1]+" L2="+received[2]+
                " L3="+received[3]+" L4="+received[4]+" compressedBytes="+receivedBytes+" firstSectionMs="+firstSectionMs+
                " firstPublishMs="+firstPublishMs+" fallback="+palette.fallbacks()+
                " capacity="+capacity+" radius="+radius+" vanilla="+Minecraft.getInstance().options.getEffectiveRenderDistance()+
                " voxyDist="+VoxyConfig.CONFIG.sectionRenderDistance+" manifest="+frontier.manifest.size()+
                " tiles="+frontier.tiles.size()+" published="+frontier.published.size()+" hits="+hits+
                " pending="+downloads.size()+" awaiting="+downloads.awaiting()+" errors="+failures+" "+overlay.diag();
    }

    public static void shutdown(VoxyRenderSystem renderer) {
        if (current!=null && current.renderer==renderer) reset();
    }

    private static void reset() {
        if (current==null) return;
        var old=current;
        current=null;
        old.decoder.shutdownNow();
        old.overlay.close();
    }

    private void receive(Packet packet) {
        if (packet.kind()==SERVER_SETTINGS) {
            if (sent && (!connected || session==packet.session()) && packet.challenge()==challenge && packet.dimension().equals(dimension)) {
                session=packet.session();
                radius=packet.radius();
                connected=true;
            }
            return;
        }
        if (!connected || session!=packet.session()) return;
        for (Entry e : packet.entries()) {
            SectionKey key=e.key();
            var old=frontier.manifest.get(key);
            switch (packet.kind()) {
                case INVALIDATE, WITHDRAW -> {
                    if (old!=null && !old.hash().equals(e.hash())) continue;
                    if (packet.kind()==WITHDRAW) {
                        invalidated.remove(key);
                        frontier.withdraw(key);
                    } else if (old!=null) {
                        frontier.manifest.remove(key);
                        invalidated.add(key); // still occupies a slot until replacement or WITHDRAW
                    }
                    downloads.remove(key);
                    changed=true;
                }
                case MANIFEST -> {
                    if (old==null && !invalidated.remove(key) && frontier.manifest.size()+invalidated.size()>=capacity) {
                        failures++;
                        warn("manifest limit",e,null);
                        continue;
                    }
                    frontier.announce(e);
                    var cached=frontier.tiles.get(key);
                    if (cached!=null && cached.hash().equals(e.hash())) {
                        downloads.remove(key);
                        changed=true;
                    } else downloads.announce(e);
                }
                case SECTIONS -> {
                    if (old!=null && e.hash().equals(old.hash()) && downloads.accept(e)) {
                        received[key.level()]++;
                        receivedBytes+=e.wire().length;
                        if (firstSectionMs<0) firstSectionMs=(System.nanoTime()-helloTime)/1_000_000;
                    }
                }
                default -> {}
            }
        }
    }

    private void queue(Entry e) {
        decoding++;
        decoder.execute(()->{
            SectionCodec.Data data=null;
            if (downloads.current(e)) {
                try { data=cache.load(e.hash(),e.wire()); }
                catch (IOException | RuntimeException problem) { warn(e.wire()==null ? "cache" : "decode",e,problem); }
            }
            // Even superseded jobs return one slot. Reset interrupts workers blocked on a full queue.
            try { completed.put(new Decoded(e,data)); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
    }

    private void finish(Decoded decoded) {
        Entry e=decoded.entry;
        var expected=frontier.manifest.get(e.key());
        if (expected==null || !expected.hash().equals(e.hash()) || !downloads.current(e)) return;
        var data=decoded.data;
        if (data==null && e.wire()==null) {
            downloads.miss(e);
            return;
        }
        downloads.remove(e.key());
        if (data==null || data.visible()!=expected.visible() || data.empty()!=expected.empty()) {
            if (data!=null) warn("coverage mismatch",e,null);
            failures++;
            return;
        }
        try {
            frontier.tiles.put(e.key(),new Frontier.Tile(e.hash(),palette.map(data)));
            if (e.wire()==null) hits++;
            changed=true;
        } catch (RuntimeException badMapping) {
            warn("map",e,badMapping);
            failures++;
        }
    }

    private void publish() {
        var plan=frontier.commit();
        if (firstPublishMs<0 && !plan.isEmpty()) {
            firstPublishMs=(System.nanoTime()-helloTime)/1_000_000;
            LOG.info("LOD first published root dimension={} after {} ms",dimension,firstPublishMs);
        }
        if (fixture==null) overlay.publish(plan);
        else {
            var combined=new HashMap<>(plan);
            combined.keySet().removeIf(key->{
                while (key.level()<4) key=key.parent();
                return key.equals(fixture.root);
            });
            combined.putAll(fixtureView);
            overlay.publish(combined);
        }
        changed=false;
    }

    private void tick(Minecraft mc) {
        if (!sent && !mc.isLocalServer() && ClientPlayNetworking.canSend(Packet.UP)) {
            int radius=(int)(VoxyConfig.CONFIG.sectionRenderDistance*32);
            helloTime=System.nanoTime();
            ClientPlayNetworking.send(new Packet(HELLO,0,challenge,dimension,radius,List.of(),capacity));
            sent=true;
        }
        // A cache miss is just a request, not a 32³ palette conversion. Let misses
        // through promptly so frequently changing ancestors can be fetched in time.
        long deadline=System.nanoTime()+3_000_000L;
        for (int i=0; i<Packet.BATCH; i++) {
            var decoded=completed.poll();
            if (decoded==null) break;
            decoding--;
            finish(decoded);
            if (System.nanoTime()>=deadline) break;
        }
        while (decoding<128) {
            var work=downloads.next();
            if (work==null) break;
            queue(work);
        }
        if (connected && ClientPlayNetworking.canSend(Packet.UP)) {
            var batch=downloads.request(System.nanoTime(),decoding);
            if (!batch.isEmpty()) ClientPlayNetworking.send(Packet.batch(REQUEST,session,batch));
        }
        if (overlay.updates(level) || changed) publish();
    }
}
