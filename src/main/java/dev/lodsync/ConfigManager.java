package dev.lodsync;

import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.*;

/** Published configs are never edited. A writer replaces both snapshots only after the move succeeds. */
public final class ConfigManager {
    private static final SyncConfig DEFAULTS=new SyncConfig();
    private static final Map<String,Option> OPTIONS=metadata();
    private record State(SyncConfig saved,SyncConfig live) {}
    private final Path path;
    private final SyncConfig startup;
    private volatile State state;

    ConfigManager(Path path,SyncConfig startup) {
        this.path=path;
        this.startup=startup;
        publish(startup);
    }
    public static Map<String,Option> options() { return OPTIONS; }
    public static Option option(String name) {
        var option=OPTIONS.get(name);
        if (option==null) throw new IllegalArgumentException("Unknown config key "+name);
        return option;
    }
    public SyncConfig effective() { return state.live; }
    public Path path() { return path; }
    private void publish(SyncConfig saved) {
        var live=new SyncConfig();
        for (var o:OPTIONS.values()) o.set(live,o.value(o.hot?saved:startup));
        live.bind(this);
        state=new State(saved,live);
    }
    static void validate(SyncConfig c) {
        if (c.prewarmOnlineChunksPerSec>c.prewarmIdleChunksPerSec)
            throw new IllegalArgumentException("prewarmOnlineChunksPerSec must be <= prewarmIdleChunksPerSec");
    }
    public String get(String key) {
        var o=option(key);
        State s=state;
        var saved=o.value(s.saved);
        var live=o.value(s.live);
        return o.tag()+" "+key+"="+saved+(saved.equals(live)?"":" effective="+live)+
                " default="+o.initial()+" "+o.type().getSimpleName()+" "+o.range()+" — "+o.description;
    }
    public String list(String filter) {
        State s=state;
        var lines=new StringJoiner("\n");
        for (var o:OPTIONS.values()) if (o.name().toLowerCase(Locale.ROOT).contains(filter.toLowerCase(Locale.ROOT))) {
            var saved=o.value(s.saved);
            var live=o.value(s.live);
            lines.add(o.tag()+" "+o.name()+"="+saved+(saved.equals(live)?"":" effective="+live));
        }
        return lines.length()==0?"No matching config keys":lines.toString();
    }
    public synchronized String set(String key,String value) throws IOException {
        var o=option(key);
        var next=new SyncConfig();
        for (var field:OPTIONS.values()) field.set(next,field.value(state.saved));
        o.set(next,o.parse(value,true));
        validate(next);
        SyncConfig.save(path,next);
        publish(next);
        return key+"="+o.value(next)+" "+(o.hot?"[hot] Saved to voxystream.json. "+
                (key.equals("compactStoreOnStartup")?"Applies to startup compaction only.":
                        key.equals("clientCacheMaxBytes")?"Local client only, applies at next connection.":"Applied."):
                "[restart required] Saved to voxystream.json; restart server to take effect.");
    }
    public String reset(String key) throws IOException { return set(key,option(key).initial().toString()); }
    public synchronized String reload() throws IOException {
        var next=SyncConfig.read(path,true);
        var hot=new ArrayList<String>();
        var restart=new ArrayList<String>();
        for (var o:OPTIONS.values()) if (!o.value(next).equals(o.value(state.live)))
            (o.hot?hot:restart).add(o.name());
        publish(next);
        return "Reloaded voxystream.json [hot] "+hot+(restart.isEmpty()?"":" [restart required] "+restart);
    }

    public static final class Option {
        private final Field field;
        private final long min,max;
        private final boolean hot;
        private final String description;
        private final List<String> choices;
        private Option(String name,boolean hot,long min,long max,String description,String... choices) {
            try { field=SyncConfig.class.getField(name); }
            catch (NoSuchFieldException e) { throw new ExceptionInInitializerError(e); }
            this.hot=hot;
            this.min=min;
            this.max=max;
            this.description=description;
            this.choices=type()==boolean.class?List.of("true","false"):List.of(choices);
        }
        public String name() { return field.getName(); }
        public boolean hot() { return hot; }
        public Class<?> type() { return field.getType(); }
        public List<String> choices() { return choices; }
        public Object initial() { return value(DEFAULTS); }
        private String tag() { return hot?"[hot]":"[restart]"; }
        public String range() {
            if (!choices.isEmpty()) return String.join("|",choices);
            if (type()==String.class) return "namespace:path";
            return min+".."+max+(name().equals("prewarmOnlineChunksPerSec")?" (<= prewarmIdleChunksPerSec)":"");
        }
        Object value(SyncConfig c) {
            try { return field.get(c); } catch (IllegalAccessException e) { throw new AssertionError(e); }
        }
        void set(SyncConfig c,Object v) {
            try { field.set(c,v); } catch (IllegalAccessException e) { throw new AssertionError(e); }
        }
        boolean accepts(JsonPrimitive v) {
            return type()==boolean.class?v.isBoolean():type()==String.class?v.isString():v.isNumber();
        }
        IllegalArgumentException invalid() { return new IllegalArgumentException(name()+" expects "+range()); }
        Object parse(String text,boolean strict) {
            try {
                if (type()==boolean.class) {
                    if (!choices.contains(text)) throw invalid();
                    return Boolean.valueOf(text);
                }
                if (type()==String.class) {
                    if (choices.isEmpty()?text.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"):choices.contains(text)) return text;
                    if (!strict) return initial();
                    throw invalid();
                }
                if (type()==double.class) {
                    if (!text.matches("-?[0-9]+(\\.[0-9]+)?([eE][+-]?[0-9]+)?")) throw invalid();
                    double n=Double.parseDouble(text);
                    if (!Double.isFinite(n) || strict && (n<min || n>max)) throw invalid();
                    return Math.clamp(n,min,max);
                }
                long n=Long.parseLong(text);
                if (strict && (n<min || n>max)) throw invalid();
                n=Math.clamp(n,min,max);
                if (type()==int.class) return (int)n;
                return n;
            } catch (NumberFormatException bad) { throw invalid(); }
        }
    }

    private static Map<String,Option> metadata() {
        var map=new TreeMap<String,Option>();
        for (var o:List.of(
            new Option("autoPrewarmEnabled",true,0,0,"Scan existing regions automatically"),
            new Option("prewarmWhenPlayersOnline",true,0,0,"Allow scanning while players are online"),
            new Option("prewarmOrder",true,0,0,"Automatic region ordering","recent","center"),
            new Option("prewarmDimension",true,0,0,"Automatic and follow dimension"),
            new Option("prewarmCenterX",true,-30000000,30000000,"Automatic center X in blocks"),
            new Option("prewarmCenterZ",true,-30000000,30000000,"Automatic center Z in blocks"),
            new Option("prewarmMaxRegions",true,1,4096,"Automatic and follow region budget"),
            new Option("prewarmMaxLivePending",true,0,8192,"Live backlog allowed during scans"),
            new Option("prewarmIdleChunksPerSec",true,1,256,"Idle scan rate in columns/s (>= online rate)"),
            new Option("prewarmOnlineChunksPerSec",true,1,256,"Online scan rate in columns/s"),
            new Option("prewarmMaxMspt",true,1,100,"Yield above this tick time in ms"),
            new Option("playerFollowPrewarmEnabled",true,0,0,"Scan near online players"),
            new Option("playerFollowRegionRadius",true,0,8,"Follow radius in regions"),
            new Option("playerFollowMaxRegionsPerPlayer",true,1,64,"Region budget per player"),
            new Option("maxStreamRadius",true,1,1024,"Maximum negotiated radius in chunks"),
            new Option("bytesPerSecond",true,16384,67108864,"Per-player byte rate"),
            new Option("globalBytesPerSecond",true,65536,268435456,"Total LOD byte rate across all dimensions"),
            new Option("globalBurstBytes",true,131072,16777216,"Shared LOD token bucket capacity"),
            new Option("clientCacheMaxBytes",true,0,1L<<40,"Local client only, applied on next connection, zero disables disk cache"),
            new Option("burstBytes",true,131072,16777216,"Per-player token bucket capacity"),
            new Option("maxBatchBytes",true,4096,126976,"Packet batch target in bytes"),
            new Option("minRingAnchor",true,0,32,"Minimum refinement anchor in chunks"),
            new Option("chunkSamplesPerTick",true,1,64,"Live columns per tick per dimension"),
            new Option("liveCaptureEnabled",true,0,0,"Capture loaded and edited chunks"),
            new Option("cullFarInterior",true,0,0,"Simplify buried material"),
            new Option("simplifyFarLight",true,0,0,"Simplify interior lighting"),
            new Option("cullInteriorAllLevels",true,0,0,"Include L1 in network projection"),
            new Option("zstdLevel",true,1,9,"Requested compression level (fixed with the Java 21 Airlift backend)"),
            new Option("persistRootViews",true,0,0,"Cache projected L4 frames on disk"),
            new Option("maxStoreBytes",true,0,1L<<40,"Store size ceiling in bytes"),
            new Option("minFreeDiskBytes",true,0,Long.MAX_VALUE,"Minimum free bytes after commit"),
            new Option("persistFlushSeconds",true,1,300,"Periodic flush interval in seconds"),
            new Option("persistCommitBatch",true,1,4096,"Staged operations before commit"),
            new Option("compactStoreOnStartup",true,0,0,"Schedule compaction at startup"),
            new Option("persistenceEnabled",false,0,0,"Enable the world database"),
            new Option("surfaceMode",false,0,0,"Overworld surface sampling"),
            new Option("surfaceProfile",false,0,0,"Overworld sampling profile","pure_shell","conservative"),
            new Option("surfaceDepth",false,4,128,"Surface depth in blocks"),
            new Option("normalizeVisualPalette",false,0,0,"Normalize sampled state palette"),
            new Option("l0HotLimit",false,0,4096,"L0 grid capacity"),
            new Option("coarseCacheLimit",false,256,65536,"Memory backend grid capacity"),
            new Option("hotGridLimit",false,1,32768,"Persistent backend grid capacity"),
            new Option("blobCacheLimit",false,64,65536,"Compressed frame cache capacity"),
            new Option("clientManifestLimit",false,128,32768,"Per-client manifest capacity"),
            new Option("readWorkers",false,1,8,"Database reader threads"),
            new Option("planWorkers",false,1,8,"Stream planning threads"),
            new Option("analysisWorkers",false,1,16,"Snapshot analysis threads")
        )) map.put(o.name(),o);
        return Collections.unmodifiableMap(map);
    }
}
