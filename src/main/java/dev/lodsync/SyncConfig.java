package dev.lodsync;

import com.google.gson.*;
import java.util.*;
import java.util.function.Supplier;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.nio.file.*;

public final class SyncConfig {
    public int l0HotLimit=128, coarseCacheLimit=8192, maxStreamRadius=512;
    public int bytesPerSecond=2097152, burstBytes=262144, clientManifestLimit=12288;
    public int globalBytesPerSecond=8388608, globalBurstBytes=1048576;
    public long clientCacheMaxBytes=512L<<20;
    public int maxBatchBytes=98304, chunkSamplesPerTick=8;
    public boolean persistenceEnabled=true, liveCaptureEnabled=true, autoPrewarmEnabled=false, prewarmWhenPlayersOnline=true;
    public boolean surfaceMode=true, normalizeVisualPalette=true, cullInteriorAllLevels=true;
    public String surfaceProfile="pure_shell";
    public int surfaceDepth=6, zstdLevel=9, minRingAnchor=8;
    public boolean compactStoreOnStartup=false, persistRootViews=true;
    public long maxStoreBytes=2L<<30, minFreeDiskBytes=15L<<30;
    public int persistFlushSeconds=10, persistCommitBatch=128, hotGridLimit=2048, blobCacheLimit=8192, readWorkers=2;
    public int planWorkers=Math.clamp(Runtime.getRuntime().availableProcessors()/4,1,2);
    public int analysisWorkers=Math.clamp(Runtime.getRuntime().availableProcessors()/3,1,4);
    public String prewarmDimension="minecraft:overworld", prewarmOrder="recent";
    public int prewarmCenterX, prewarmCenterZ, prewarmMaxRegions=64, prewarmMaxLivePending=0;
    public int prewarmIdleChunksPerSec=32, prewarmOnlineChunksPerSec=4;
    public boolean cullFarInterior=true, simplifyFarLight=true, playerFollowPrewarmEnabled=true;
    public int playerFollowRegionRadius=2, playerFollowMaxRegionsPerPlayer=16;
    public double prewarmMaxMspt=25;
    private static final Gson JSON=new GsonBuilder().setPrettyPrinting().setStrictness(Strictness.STRICT).create();
    private static final SyncConfig DEFAULTS=new SyncConfig();
    private static volatile ConfigManager manager;
    private transient ConfigManager owner;

    public boolean pureShell() { return !"conservative".equals(surfaceProfile); }
    public static SyncConfig get() {
        var m=manager;
        return m==null?DEFAULTS:m.effective();
    }
    // Keep standalone configurations usable by offline tools without binding them to the game.
    public Supplier<SyncConfig> source() { return owner==null?()->this:owner::effective; }
    public static ConfigManager manager() { return Objects.requireNonNull(manager,"Config not initialized"); }
    void bind(ConfigManager owner) { this.owner=owner; }

    public static void init() {
        init(FabricLoader.getInstance().getConfigDir().resolve("voxystream.json"));
    }
    public static void init(Path path) {
        manager=new ConfigManager(path,load(path));
        LoggerFactory.getLogger("voxystream").info("LOD config {}",new Gson().toJson(get()));
    }

    static SyncConfig load(Path path) {
        try {
            if (Files.notExists(path)) save(path,new SyncConfig());
            return read(path,false);
        } catch (IOException | RuntimeException e) {
            LoggerFactory.getLogger("voxystream").warn("Cannot load {}, using defaults",path,e);
            return new SyncConfig();
        }
    }

    static SyncConfig read(Path path,boolean strict) throws IOException {
        var data=JSON.fromJson(Files.readString(path),JsonObject.class);
        if (data==null) throw new IllegalArgumentException("Empty config");
        var c=new SyncConfig();
        for (var option:ConfigManager.options().values()) {
            var value=data.get(option.name());
            if (value==null) continue;
            if (!strict && value.isJsonNull()) continue;
            try {
                if (!value.isJsonPrimitive() || (strict && !option.accepts(value.getAsJsonPrimitive())))
                    throw option.invalid();
                option.set(c,option.parse(value.getAsString(),strict));
            } catch (IllegalArgumentException invalid) {
                if (strict) throw invalid;
                // A typo in an unrelated option must not reset valid resource ceilings.
                LoggerFactory.getLogger("voxystream").warn("Ignoring invalid startup value for {}",option.name());
            }
        }
        if (!strict) c.prewarmOnlineChunksPerSec=Math.min(c.prewarmOnlineChunksPerSec,c.prewarmIdleChunksPerSec);
        ConfigManager.validate(c);
        return c;
    }

    static void save(Path path,SyncConfig c) throws IOException {
        Path dir=path.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp=Files.createTempFile(dir,".voxystream-",".tmp");
        try {
            Files.writeString(tmp,JSON.toJson(c)+"\n");
            Files.move(tmp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }
}
