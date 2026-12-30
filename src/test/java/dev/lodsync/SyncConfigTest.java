package dev.lodsync;

import java.nio.file.Files;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class SyncConfigTest {
    @Rule public TemporaryFolder dir=new TemporaryFolder();

    @Test public void generatedAndPartial() throws Exception {
        var path=dir.getRoot().toPath().resolve("config/voxystream.json");
        assertEquals(8192,SyncConfig.load(path).coarseCacheLimit);
        assertTrue(Files.readString(path).contains("clientManifestLimit"));
        Files.writeString(path,"{\"burstBytes\":10,\"chunkSamplesPerTick\":0,\"maxBatchBytes\":500000,\"bytesPerSecond\":2097152}");
        var c=SyncConfig.load(path);
        assertEquals(12288,c.clientManifestLimit);
        assertEquals(2097152,c.bytesPerSecond);
        assertEquals(1,c.chunkSamplesPerTick);
        assertEquals(131072,c.burstBytes);
        assertTrue(c.maxBatchBytes<131072);
        assertTrue(c.persistenceEnabled);
        assertFalse(c.autoPrewarmEnabled);
        assertTrue(c.cullFarInterior && c.simplifyFarLight && c.playerFollowPrewarmEnabled);
        assertEquals(2,c.playerFollowRegionRadius);
        assertEquals(16,c.playerFollowMaxRegionsPerPlayer);
        assertEquals(15L<<30,c.minFreeDiskBytes);
        assertEquals(2L<<30,c.maxStoreBytes);
    }

    @Test public void surfaceDefaultsFallbackAndBounds() throws Exception {
        var path=dir.getRoot().toPath().resolve("voxystream.json");
        var defaults=SyncConfig.load(path);
        assertTrue(defaults.surfaceMode);
        assertEquals("pure_shell",defaults.surfaceProfile);
        assertEquals(6,defaults.surfaceDepth);
        for (String profile:new String[]{"null","\"\"","\"bogus\"","\"pure_shell\""}) {
            Files.writeString(path,"{\"surfaceProfile\":"+profile+",\"surfaceDepth\":3}");
            var c=SyncConfig.load(path);
            assertEquals("pure_shell",c.surfaceProfile);
            assertEquals(4,c.surfaceDepth);
        }
        Files.writeString(path,"{\"surfaceProfile\":\"conservative\",\"surfaceDepth\":129}");
        var c=SyncConfig.load(path);
        assertEquals("conservative",c.surfaceProfile);
        assertEquals(128,c.surfaceDepth);
        Files.writeString(path,"{\"surfaceDepth\":16}");
        assertEquals("pure_shell",SyncConfig.load(path).surfaceProfile);
        assertEquals(16,SyncConfig.load(path).surfaceDepth);
    }

    @Test public void clampWithoutWeakeningQuotas() throws Exception {
        var path=dir.getRoot().toPath().resolve("voxystream.json");
        Files.writeString(path,"""
                {"prewarmOrder":"all","prewarmMaxRegions":0,"hotGridLimit":-1,"readWorkers":1000,"planWorkers":0,"analysisWorkers":999,
                "prewarmIdleChunksPerSec":7,"prewarmOnlineChunksPerSec":100,"maxStoreBytes":1234,
                "playerFollowMaxRegionsPerPlayer":10000,"playerFollowRegionRadius":-1,"prewarmMaxMspt":-50,"minFreeDiskBytes":99999999999}
                """);
        var c=SyncConfig.load(path);
        assertEquals("recent",c.prewarmOrder);
        assertEquals(1,c.prewarmMaxRegions);
        assertEquals(1,c.hotGridLimit);
        assertEquals(8,c.readWorkers);
        assertEquals(1,c.planWorkers);
        assertEquals(16,c.analysisWorkers);
        assertEquals(7,c.prewarmOnlineChunksPerSec);
        assertEquals(1234,c.maxStoreBytes);
        assertEquals(0,c.playerFollowRegionRadius);
        assertEquals(64,c.playerFollowMaxRegionsPerPlayer);
        assertEquals(1,c.prewarmMaxMspt,0);
        assertEquals(99999999999L,c.minFreeDiskBytes);
    }
}
