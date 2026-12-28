package dev.lodsync;

import java.nio.file.Files;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class M8ConfigTest {
    @Rule public TemporaryFolder dir=new TemporaryFolder();

    @Test public void allOptionsDefaultsBoundsAndRoundTrips() throws Exception {
        var path=dir.getRoot().toPath().resolve("config.json");
        var base=SyncConfig.load(path);
        var manager=new ConfigManager(path,base);
        assertEquals(47,ConfigManager.options().size());
        for (var o:ConfigManager.options().values()) {
            assertEquals(o.initial(),o.value(base));
            manager.reset(o.name());
            assertEquals(o.initial(),o.value(SyncConfig.read(path,true)));
            if (o.type()==String.class || o.type()==boolean.class) {
                for (var value:o.choices()) assertEquals(value,o.parse(value,true).toString());
                assertThrows(IllegalArgumentException.class,()->o.parse("invalid!",true));
                continue;
            }
            var ends=o.range().split(" ")[0].split("\\.\\.");
            long low=Long.parseLong(ends[0]),high=Long.parseLong(ends[1]);
            assertEquals(low,((Number)o.parse(ends[0],true)).longValue());
            assertEquals(high,((Number)o.parse(ends[1],true)).longValue());
            assertThrows(IllegalArgumentException.class,()->o.parse(""+(low-1),true));
            assertThrows(IllegalArgumentException.class,()->o.parse(high==Long.MAX_VALUE?"9223372036854775808":""+(high+1),true));
        }
    }

    @Test public void isolatedInvalidStartupOptionCannotEraseResourceLimits() throws Exception {
        var path=dir.getRoot().toPath().resolve("config.json");
        Files.writeString(path,"""
                {"analysisWorkers":[],"maxStoreBytes":0,"globalBytesPerSecond":65536,"clientCacheMaxBytes":0}
                """);
        var c=SyncConfig.load(path);
        assertEquals(0,c.maxStoreBytes);
        assertEquals(65536,c.globalBytesPerSecond);
        assertEquals(0,c.clientCacheMaxBytes);
        assertThrows(IllegalArgumentException.class,()->SyncConfig.read(path,true));
    }
}
