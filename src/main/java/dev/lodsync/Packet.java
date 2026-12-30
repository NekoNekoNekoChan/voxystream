package dev.lodsync;

import dev.lodsync.core.SectionCodec;
import dev.lodsync.core.SectionKey;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

import java.util.*;

/** Two directional PLAY channels. Channel version fixes Zstd, hash and mip schema. */
public record Packet(Kind kind, long session, long challenge, String dimension, int radius,
                     List<Entry> entries,int capacity) implements CustomPacketPayload {
    public Packet(Kind kind,long session,long challenge,String dimension,int radius,List<Entry> entries) {
        this(kind,session,challenge,dimension,radius,entries,0);
    }
    public enum Kind { HELLO, REQUEST, SERVER_SETTINGS, MANIFEST, SECTIONS, INVALIDATE, WITHDRAW }
    public record Entry(SectionKey key, UUID hash, int visible, int empty, Map<Integer,UUID> children, byte[] wire) {
        public Entry reference() { return new Entry(key, hash, 0, 0, Map.of(), null); }
        public Entry body(byte[] bytes) { return new Entry(key, hash, visible, empty, Map.of(), bytes); }
        public int size() { return 32 + 16*children.size() + (wire == null ? 0 : wire.length); }
    }

    public static final Type<Packet> UP = new Type<>(ResourceLocation.fromNamespaceAndPath("voxystream","up_v2"));
    public static final Type<Packet> DOWN = new Type<>(ResourceLocation.fromNamespaceAndPath("voxystream","down_v2"));
    public static final int BATCH = 64;
    public static Packet batch(Kind kind, long session, List<Entry> entries) {
        return new Packet(kind, session, 0, "", 0, entries);
    }
    public static void register() {
        PayloadTypeRegistry.playC2S().register(UP, codec(true));
        PayloadTypeRegistry.playS2C().register(DOWN, codec(false));
    }
    @Override public Type<Packet> type() { return kind == Kind.HELLO || kind == Kind.REQUEST ? UP : DOWN; }

    static StreamCodec<RegistryFriendlyByteBuf,Packet> codec(boolean up) {
        return StreamCodec.ofMember(Packet::write, b -> read(b, up));
    }

    private void write(RegistryFriendlyByteBuf b) {
        b.writeByte(kind.ordinal());
        b.writeLong(session);
        if (kind == Kind.HELLO || kind == Kind.SERVER_SETTINGS) {
            b.writeLong(challenge);
            b.writeUtf(dimension, 256);
            b.writeVarInt(radius);
            b.writeVarInt(capacity);
            return;
        }
        b.writeVarInt(entries.size());
        for (Entry e : entries) {
            b.writeByte(e.key.level());
            b.writeLong(e.key.packed());
            b.writeUUID(e.hash);
            if (kind == Kind.MANIFEST || kind == Kind.SECTIONS) {
                b.writeByte(e.visible);
                b.writeByte(e.empty);
                if (kind == Kind.SECTIONS) b.writeByteArray(e.wire);
                else {
                    int mask = 0;
                    for (int i : e.children.keySet()) mask |= 1 << i;
                    b.writeByte(mask);
                    for (int i=0; i<8; i++) if ((mask & 1<<i)!=0) b.writeUUID(e.children.get(i));
                }
            }
        }
    }

    private static Packet read(RegistryFriendlyByteBuf b, boolean up) {
        if (b.readableBytes() > (up ? 16384 : 131072)) throw new IllegalArgumentException("packet length");
        int tag = b.readUnsignedByte();
        if (tag >= Kind.values().length || (tag <= 1) != up) throw new IllegalArgumentException("direction");
        Kind kind = Kind.values()[tag];
        long session = b.readLong();
        if (kind == Kind.HELLO || kind == Kind.SERVER_SETTINGS)
            return new Packet(kind,session,b.readLong(),b.readUtf(256),b.readVarInt(),List.of(),b.readVarInt());
        int count = b.readVarInt();
        if (count < 1 || count > BATCH) throw new IllegalArgumentException("batch size");
        var entries = new ArrayList<Entry>(count);
        for (int j=0; j<count; j++) {
            int level = b.readUnsignedByte();
            SectionKey key = SectionKey.unpack(b.readLong());
            if (level != key.level() || level == 0) throw new IllegalArgumentException("level");
            UUID hash = b.readUUID();
            int visible = 0, empty = 0;
            Map<Integer,UUID> children = new HashMap<>();
            byte[] wire = null;
            if (kind == Kind.MANIFEST || kind == Kind.SECTIONS) {
                visible = b.readUnsignedByte();
                empty = b.readUnsignedByte();
                if ((visible & empty)!=0) throw new IllegalArgumentException("coverage");
                if (kind == Kind.SECTIONS) wire = b.readByteArray(SectionCodec.MAX_WIRE);
                else {
                    int mask = b.readUnsignedByte();
                    if (mask!=0 && (level==1 || mask!=visible)) throw new IllegalArgumentException("refinement");
                    for (int i=0; i<8; i++) if ((mask & 1<<i)!=0) children.put(i,b.readUUID());
                }
            }
            entries.add(new Entry(key, hash, visible, empty, Map.copyOf(children), wire));
        }
        return batch(kind,session,entries);
    }
}
