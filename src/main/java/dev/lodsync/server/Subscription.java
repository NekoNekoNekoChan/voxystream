package dev.lodsync.server;

import dev.lodsync.SyncConfig;
import dev.lodsync.Packet;
import dev.lodsync.Packet.Entry;
import dev.lodsync.core.*;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import dev.lodsync.server.mixin.*;
import io.netty.channel.Channel;
import java.util.concurrent.atomic.AtomicReference;

import static dev.lodsync.Packet.Kind.*;

final class Subscription {
    private final int requestedRadius;
    private final String dimensionId;
    private int anchor;
    private boolean obsolete,settingsPending=true,blocked,bodyTurn;
    private BooleanSupplier writable=()->true;
    private DimensionCache dimension;
    private int stalePlans,requestBatches,readLimit;
    private long retryLog;
    private final Set<SectionKey> edits=new HashSet<>();
    private final Map<SectionKey,Long> served=new HashMap<>();
    private final Map<SectionKey,Long> missed=new HashMap<>();
    private long clock;
    private int remaining;
    private boolean controlWaiting;
    int weight,shortfall;
    double credit;
    int radius;
    final ServerLevel level;
    final long session=ThreadLocalRandom.current().nextLong();
    final int vanilla,capacity;
    final long challenge;
    long sent,compressed,bodiesSent,prewarmSent,manifestBytes;
    private final Predicate<Packet> transport;
    private final ThreadPoolExecutor plans;
    private final Map<SectionKey,Entry> announced=new ConcurrentHashMap<>();
    private final Set<SectionKey> invalidated=ConcurrentHashMap.newKeySet();
    private final Set<SectionKey> requests=ConcurrentHashMap.newKeySet();
    private final Set<SectionKey> arrivals=new HashSet<>();
    private double tokens=SyncConfig.get().burstBytes;
    private long last=System.nanoTime();
    private long nextPlan,settleUntil,nextSlowPlan;
    private boolean closed;
    private FutureTask<Plan> flight;
    private final AtomicReference<View> latest=new AtomicReference<>();
    private Plan active;

    Subscription(ServerPlayer player,Packet hello,ThreadPoolExecutor plans) {
        this(player.level(),hello,Math.clamp(player.requestedViewDistance(),2,
                player.level().getServer().getPlayerList().getViewDistance()),plans,packet->{
            if (!ServerPlayNetworking.canSend(player,Packet.DOWN)) return false;
            ServerPlayNetworking.send(player,packet);
            return true;
        });
        writable=()->{
            var connection=((ListenerAccess)player.connection).lodsync$connection();
            return writable(((ChannelAccess)connection).lodsync$channel());
        };
    }

    static boolean writable(Channel channel) {
        return channel!=null && channel.isActive() && channel.isWritable();
    }

    Subscription(ServerLevel level,Packet hello,int vanilla,ThreadPoolExecutor plans,Predicate<Packet> transport) {
        this.level=level;
        this.vanilla=vanilla;
        this.plans=plans;
        this.transport=transport;
        challenge=hello.challenge();
        var config=SyncConfig.get();
        requestedRadius=hello.radius();
        dimensionId=hello.dimension();
        anchor=config.minRingAnchor;
        radius=Math.clamp(requestedRadius,1,config.maxStreamRadius);
        capacity=Math.clamp(hello.capacity(),128,config.clientManifestLimit);
    }

    Subscription(Packet hello,ThreadPoolExecutor plans,Predicate<Packet> transport,BooleanSupplier writable) {
        this(null,hello,4,plans,transport);
        this.writable=writable;
    }

    void inheritBudget(Subscription previous) {
        if (previous==null) return;
        tokens=previous.tokens;
        last=previous.last;
    }

    private boolean canWrite() {
        try {
            blocked=!writable.getAsBoolean();
            return !blocked;
        }
        catch (RuntimeException | LinkageError error) {
            warn("channel unavailable",error);
            blocked=true;
            return false;
        }
    }

    private void warn(String message,Throwable error) {
        long now=System.nanoTime();
        if (retryLog==0 || now-retryLog>=0) {
            retryLog=now+TimeUnit.SECONDS.toNanos(30);
            SyncMod.LOG.warn("LOD "+message,error);
        }
    }

    private void sendSettings() {
        settingsPending=!send(new Packet(SERVER_SETTINGS,session,challenge,dimensionId,radius,List.of(),capacity),64+dimensionId.length()*3);
    }

    String status(String name) {
        int queued=requests.size();
        if (active!=null) queued+=active.withdraw.size()+active.invalidate.size()+active.manifest.size();
        return name+" dimension="+dimensionId+" radius="+radius+" vanilla="+vanilla+
                " frames="+bodiesSent+" compressedBytes="+compressed+" queued="+queued+
                " writable="+!blocked+" credit="+(int)credit+" "+Outbound.limits();
    }

    // Never reuse rings built with old boundaries.
    private void updatePolicy() {
        var config=SyncConfig.get();
        int next=Math.clamp(requestedRadius,1,config.maxStreamRadius);
        if (next==radius && anchor==config.minRingAnchor) return;
        settingsPending|=next!=radius;
        radius=next;
        anchor=config.minRingAnchor;
        obsolete=flight!=null;
        active=null;
        nextPlan=0;
    }

    // The worker reads concurrent maps. The server reconciles only keys edited
    // during this flight before installing the queues. No O(manifest) tick copy.
    private record View(int x,int z,float yaw,long tick,long revision) {
        int heading() { return Math.floorMod(Math.round(yaw/15),24); }
    }
    private record Plan(View view,Map<SectionKey,Rings> rings,Map<SectionKey,Entry> desired,
                        List<SectionKey> order,Map<SectionKey,Integer> ranks,BitSet pending,
                        LinkedHashMap<SectionKey,Entry> withdraw,LinkedHashMap<SectionKey,Entry> invalidate,
                        LinkedHashMap<SectionKey,Entry> manifest) {
        void reconcile(SectionKey key,Entry old,boolean invalid) {
            var next=desired.get(key);
            if (old!=null && next==null) withdraw.put(key,old.reference());
            else withdraw.remove(key);
            if (old!=null && next!=null && !invalid && !old.hash().equals(next.hash()))
                invalidate.put(key,old.reference());
            else invalidate.remove(key);
            if (next!=null && (invalid || !next.equals(old))) manifest.put(key,next);
            else manifest.remove(key);
        }
        void mark(SectionKey key) {
            Integer rank=ranks.get(key);
            if (rank!=null) pending.set(rank);
        }
    }
    private record Job(AtomicReference<View> latest,int vanilla,int radius,int anchor,int capacity,Set<SectionKey> roots,
                       Map<SectionKey,LodStore.Meta> index,Map<SectionKey,Rings> previous,
                       Map<SectionKey,Entry> announced,Set<SectionKey> invalidated,Set<SectionKey> requests)
            implements Callable<Plan> {
        public Plan call() {
            var view=latest.get();
            var rings=new HashMap<SectionKey,Rings>();
            previous.forEach((key,r)->rings.put(key,new Rings(r)));
            var desired=StreamPlan.build(view.x,view.z,view.yaw,view.tick,vanilla,radius,anchor,capacity,roots,index,rings);
            rings.keySet().retainAll(desired.keySet());
            var plan=new Plan(view,rings,desired,List.copyOf(desired.keySet()),new HashMap<>(),
                    new BitSet(),new LinkedHashMap<>(),new LinkedHashMap<>(),new LinkedHashMap<>());
            for (var old:announced.values()) if (!desired.containsKey(old.key()))
                plan.withdraw.put(old.key(),old.reference());
            for (var key:desired.keySet()) {
                plan.ranks.put(key,plan.ranks.size());
                if (requests.contains(key)) plan.mark(key);
                plan.reconcile(key,announced.get(key),invalidated.contains(key));
            }
            return plan;
        }
    }

    // Resolve the planning classes before the first HELLO, without world access.
    static void warmup() {
        var view=new AtomicReference<>(new View(0,0,0,0,0));
        new Job(view,4,512,8,128,Set.of(),Map.of(),Map.of(),Map.of(),Set.of(),Set.of()).call();
    }

    void request(Packet p) {
        if (closed || p.kind()!=REQUEST || session!=p.session() || requestBatches>=32) return;
        requestBatches++;
        for (Entry e:p.entries()) {
            var allowed=announced.get(e.key());
            if (allowed==null || invalidated.contains(e.key()) || !allowed.hash().equals(e.hash())) continue;
            var lastSent=served.get(e.key());
            if ((lastSent!=null && clock-lastSent<5_000_000_000L) || !requests.add(e.key())) continue;
            if (active!=null) active.mark(e.key());
            if (flight!=null) arrivals.add(e.key());
        }
    }

    void close() {
        closed=true;
        if (flight!=null) {
            flight.cancel(true);
            plans.remove(flight);
            flight=null;
        }
    }

    // Poll before draining the next writer transaction so even an index updated every
    // tick has a publication window. Never wait on a worker from the game thread.
    void poll(DimensionCache dimension) {
        if (closed) return;
        updatePolicy();
        if (flight==null || !flight.isDone()) return;
        var done=flight;
        flight=null;
        try {
            if (obsolete) { obsolete=false; return; }
            if (done.state()!=Future.State.SUCCESS) {
                if (done.state()==Future.State.FAILED) warn("planning failed",done.exceptionNow());
                nextPlan=0;
                return;
            }
            var result=done.resultNow();
            var newest=latest.get();
            if (result.view.revision!=dimension.revision || result.view!=newest) {
                nextPlan=0;
                // Drop the first conflict and all distant teleports. Under sustained
                // churn permit a nearby interim plan, validating each advertised group.
                if (++stalePlans<2 || Math.abs(result.view.x-newest.x)>32 ||
                        Math.abs(result.view.z-newest.z)>32) return;
            }
            stalePlans=0;
            active=result;
            for (var key:edits) active.reconcile(key,announced.get(key),invalidated.contains(key));
            for (var key:arrivals) active.mark(key);
        } finally { arrivals.clear(); edits.clear(); }
    }

    Map<SectionKey,Entry> desired() {
        return active==null?Map.of():Collections.unmodifiableMap(active.desired);
    }

    private boolean send(Packet packet,int bytes) {
        if (remaining<bytes || !canWrite()) return false;
        try {
            if (!transport.test(packet)) { blocked=true; return false; }
        } catch (RuntimeException error) {
            blocked=true;
            warn("send failed",error);
            return false;
        }
        remaining-=bytes;
        tokens-=bytes;
        sent+=bytes;
        if (packet.kind()==MANIFEST) manifestBytes+=bytes;
        return true;
    }

    int refill(long now) {
        var config=SyncConfig.get();
        tokens=Math.min(config.burstBytes,tokens+Math.max(0,now-last)*1e-9*config.bytesPerSecond);
        last=clock=now;
        return (int)tokens;
    }

    int weight() {
        if (closed || !canWrite()) return 0;
        if (settingsPending) return 2;
        if (active==null) return 0;
        var head=active.manifest.firstEntry();
        int i=active.pending.nextSetBit(0);
        if (head!=null && head.getKey().level()>=3 || i>=0 && active.order.get(i).level()>=3) return 2;
        return i>=0 || head!=null || !active.withdraw.isEmpty() || !active.invalidate.isEmpty()?1:0;
    }

    // Single-subscription harness for the offline planner and regression tests.
    void tick(int x,int z,float yaw,long tick,DimensionCache dimension) {
        prepare(x,z,yaw,tick,dimension,false);
        credit=refill(System.nanoTime());
        if (weight()>0) transmit((int)credit);
    }

    void transmit(int global) {
        shortfall=0;
        remaining=(int)Math.min(Math.min(tokens,credit),global);
        if (settingsPending) {
            int size=64+dimensionId.length()*3;
            if (size>remaining && size<=Math.min(credit,tokens)) shortfall=size;
            sendSettings();
            if (settingsPending) return;
        }
        if (active==null || blocked) return;
        // Alternate first refusal. Save up for one indivisible frame if necessary.
        boolean first=bodyTurn;
        if (first) {
            if (sendBodies()) return;
            bodyTurn=false;
        }
        controlWaiting=false;
        if (!blocked) announce();
        if (!first && !blocked && !controlWaiting) bodyTurn=sendBodies();
    }

    void prepare(int x,int z,float yaw,long tick,DimensionCache dimension,boolean slow) {
        if (closed) return;
        this.dimension=dimension;
        readLimit=slow?4:32;
        requestBatches=0;
        poll(dimension);
        // A queued job picks up the latest view. poll handles conflicts with a running job.
        if (flight!=null) {
            var old=latest.get();
            if (old.x!=x || old.z!=z || old.revision!=dimension.revision ||
                    old.heading()!=Math.floorMod(Math.round(yaw/15),24))
                latest.set(new View(x,z,yaw,tick,dimension.revision));
            return;
        }
        if (tick<nextPlan || slow && tick<nextSlowPlan) return;
        var view=new View(x,z,yaw,tick,dimension.revision);
        var prev=active==null?null:active.view;
        boolean moved=prev==null || prev.x!=x || prev.z!=z;
        if (moved) settleUntil=tick+20;
        if (moved || prev.revision!=view.revision || prev.heading()!=view.heading() ||
                prev.tick<settleUntil) {
            latest.set(view);
            flight=new FutureTask<>(new Job(latest,vanilla,radius,anchor,capacity,
                    dimension.roots,dimension.published,prev==null?Map.of():active.rings,
                    Collections.unmodifiableMap(announced),Collections.unmodifiableSet(invalidated),requests));
            try {
                plans.execute(flight);
                nextSlowPlan=tick+20;
                nextPlan=tick+(active==null || active.order.isEmpty()?2:10);
            } catch (RejectedExecutionException full) {
                flight=null;
                nextPlan=tick+2;
                if (!plans.isShutdown()) warn("planner busy, deferring",full);
            }
        }
    }

    private boolean current(Entry entry) {
        var row=dimension.published.get(entry.key());
        if (row==null || !entry.hash().equals(row.hash())) return false;
        for (var child:entry.children().entrySet()) {
            var m=dimension.published.get(entry.key().child(child.getKey()));
            if (m==null || !child.getValue().equals(m.hash())) return false;
        }
        return true;
    }

    private boolean drain(Packet.Kind kind,LinkedHashMap<SectionKey,Entry> queue) {
        if (queue.isEmpty()) return true;
        var batch=new ArrayList<Entry>();
        int bytes=32,slots=capacity-announced.size(),checked=0;
        int limit=Math.min(remaining,SyncConfig.get().maxBatchBytes);
        for (var it=queue.values().iterator();it.hasNext() && ++checked<=Packet.BATCH;) {
            var e=it.next();
            int size=kind==MANIFEST?e.size():32;
            if (bytes+size>limit) {
                if (batch.isEmpty()) {
                    controlWaiting=true;
                    if (bytes+size<=Math.min(credit,tokens)) shortfall=bytes+size;
                }
                break;
            }
            if (kind==MANIFEST) {
                if (!current(e)) { it.remove(); continue; }
                if (!announced.containsKey(e.key()) && slots--<=0) break;
            }
            batch.add(e);
            bytes+=size;
        }
        if (batch.isEmpty() || !send(Packet.batch(kind,session,batch),bytes)) return false;
        for (var e:batch) {
            var key=e.key();
            queue.remove(key);
            if (flight!=null) edits.add(key);
            if (kind==MANIFEST) {
                announced.put(key,e);
                if (requests.contains(key)) active.mark(key);
                invalidated.remove(key);
                if (key.level()==4 && readLimit>0 && active.pending.isEmpty()) {
                    readLimit--;
                    dimension.request(key,dimension.published.get(key));
                }
            } else {
                requests.remove(key);
                served.remove(key);
                missed.remove(key);
                if (kind==WITHDRAW) {
                    announced.remove(key);
                    invalidated.remove(key);
                } else invalidated.add(key);
            }
        }
        return queue.isEmpty();
    }

    private void announce() {
        long before=sent;
        if (drain(WITHDRAW,active.withdraw) && drain(INVALIDATE,active.invalidate))
            drain(MANIFEST,active.manifest);
        // Once any control made progress, let a body claim the next turn.
        if (sent!=before) controlWaiting=false;
    }

    // True if a body is waiting for more credit (or a failed write).
    private boolean sendBodies() {
        var config=SyncConfig.get();
        var pending=active.pending;
        if (pending.isEmpty()) return false;
        var bodies=new ArrayList<Entry>();
        int bytes=32,misses=0,waitingLevel=0,checked=0;
        for (int i=pending.nextSetBit(0);i>=0;i=pending.nextSetBit(i+1)) {
            if (++checked>Packet.BATCH*2) break;
            var k=active.order.get(i);
            if (k.level()<waitingLevel) break;
            Entry e=announced.get(k);
            var meta=dimension.published.get(k);
            if (!requests.contains(k) || invalidated.contains(k) || e==null || meta==null || !e.hash().equals(meta.hash())
                    || !e.equals(active.desired.get(k))) {
                pending.clear(i);
                continue;
            }
            if (readLimit<=0) break;
            var b=dimension.request(k,meta);
            if (b==null) {
                // A failed row has a bounded retry delay. It consumes no new I/O slot.
                if (dimension.table!=null && dimension.table.coolingDown(k,meta)) continue;
                readLimit--;
                // A permanently unreadable row must not block every finer level.
                if (clock-missed.computeIfAbsent(k,ignored->clock)<5_000_000_000L) waitingLevel=k.level();
                if (++misses>=Math.min(64,config.blobCacheLimit/2)) break;
                continue;
            }
            var body=e.body(b.wire());
            missed.remove(k);
            int cost=bytes+body.size();
            if (bodies.isEmpty() && cost>remaining) {
                if (cost<=Math.min(tokens,credit)) shortfall=cost;
                return true;
            }
            if (cost>remaining || bodies.size()==Packet.BATCH ||
                    (!bodies.isEmpty() && bytes+body.size()>config.maxBatchBytes)) break;
            bodies.add(body);
            bytes+=body.size();
        }
        if (bodies.isEmpty()) return false;
        if (!send(Packet.batch(SECTIONS,session,bodies),bytes)) return true;
        for (var e:bodies) {
            served.put(e.key(),clock);
            bodiesSent++;
            if (!dimension.published.get(e.key()).live()) prewarmSent++;
            compressed+=e.wire().length;
            requests.remove(e.key());
            pending.clear(active.ranks.get(e.key()));
        }
        return false;
    }
}
