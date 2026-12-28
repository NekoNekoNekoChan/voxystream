package dev.lodsync;

import dev.lodsync.core.SectionKey;
import io.netty.buffer.Unpooled;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class PacketTest {
    private static Packet cycle(Packet packet) {
        var codec=Packet.codec(packet.type()==Packet.UP);
        var buf=new RegistryFriendlyByteBuf(Unpooled.buffer(),RegistryAccess.EMPTY);
        try {
            codec.encode(buf,packet);
            Packet copy=codec.decode(buf);
            assertEquals(0,buf.readableBytes());
            return copy;
        } finally { buf.release(); }
    }

    @Test public void handshakeAndBatches() {
        var hash=UUID.randomUUID();
        var entry=new Packet.Entry(new SectionKey(4,-1,0,-2),hash,128,127,Map.of(7,hash),null);
        for (var kind : Packet.Kind.values()) {
            switch (kind) {
                case HELLO, SERVER_SETTINGS -> {
                    var p=new Packet(kind,12,17,"minecraft:overworld",512,List.of(),6144);
                    assertEquals(p,cycle(p));
                }
                case SECTIONS -> {
                    var p=Packet.batch(kind,12,List.of(entry.body(new byte[]{1,2}),entry.body(new byte[]{3})));
                    var copy=cycle(p);
                    assertArrayEquals(new byte[]{3},copy.entries().get(1).wire());
                    assertEquals(hash,copy.entries().getFirst().hash());
                }
                default -> {
                    var p=Packet.batch(kind,12,List.of(kind==Packet.Kind.MANIFEST ? entry : entry.reference()));
                    assertEquals(p,cycle(p));
                }
            }
        }
        var invalid=new Packet.Entry(new SectionKey(0,0,0,0),hash,0,0,Map.of(),null);
        assertThrows(IllegalArgumentException.class,()->cycle(Packet.batch(Packet.Kind.REQUEST,1,List.of(invalid))));
    }
}
