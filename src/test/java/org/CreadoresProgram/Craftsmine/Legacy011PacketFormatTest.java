package org.CreadoresProgram.Craftsmine;

import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;
import io.netty.channel.DefaultChannelId;
import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyContentMapper;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Legacy011PacketFormatTest {

    private static final byte[] SKIN = new byte[8192];

    @Test
    void startGame011UsesIntEidWithoutDimensionOrTrailingByte() {
        byte[] v113 = v113StartGame(7L, 99L);
        PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                v113, LegacyProtocol.PROTOCOL_27, false
        );
        LegacyStream r = LegacyStream.reader(out.legacyPacket());
        assertEquals(0x87, r.readByte());
        assertEquals(123, r.readIntBE()); // seed
        assertEquals(1, r.readIntBE()); // generator
        assertEquals(1, r.readIntBE()); // gamemode
        assertEquals(99L, r.readLongBE()); // PocketMine 0.11 usa eid long
        assertEquals(5, r.readIntBE());
        assertEquals(6, r.readIntBE());
        assertEquals(7, r.readIntBE());
        assertEquals(1f, r.readFloatBE());
        assertEquals(2f, r.readFloatBE());
        assertEquals(3f, r.readFloatBE());
        assertEquals(0, r.remaining(), "0.11 StartGame must not append dimension/trailing byte");
    }

    @Test
    void startGame012UsesDimensionLongEidAndFinalByte() {
        byte[] v113 = v113StartGame(7L, 99L);
        PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                v113, LegacyProtocol.PROTOCOL_34, false
        );
        LegacyStream r = LegacyStream.reader(out.legacyPacket());
        assertEquals(0x95, r.readByte());
        assertEquals(123, r.readIntBE());
        assertEquals(0, r.readByte()); // dimension
        assertEquals(1, r.readIntBE());
        assertEquals(1, r.readIntBE());
        assertEquals(99L, r.readLongBE()); // eid long
        assertEquals(5, r.readIntBE());
        assertEquals(6, r.readIntBE());
        assertEquals(7, r.readIntBE());
        assertEquals(1f, r.readFloatBE());
        assertEquals(2f, r.readFloatBE());
        assertEquals(3f, r.readFloatBE());
        assertEquals(0, r.readByte()); // trailing byte 0
        assertEquals(0, r.remaining());
    }

    @Test
    void addPlayer011UsesClientIdAndEmbeddedSkin() {
        SessionProtocolRegistry.LegacySessionState state = new SessionProtocolRegistry.LegacySessionState(
                DefaultChannelId.newInstance(), new InetSocketAddress("127.0.0.1", 19132), 27
        );
        state.setClientId(12345L);
        state.setSkinData(SKIN);
        state.setSlimSkin(true);

        LegacyStream w = LegacyStream.writer(128);
        w.writeByte(ProtocolInfo_v113.ADD_PLAYER_PACKET & 0xFF);
        w.writeUUID(UUID.fromString("00112233-4455-6677-8899-aabbccddeeff"));
        w.writeString(LegacyProtocol.PROTOCOL_113, "Steve011");
        w.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, 99L);
        w.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 99L);
        w.writeVector3(LegacyProtocol.PROTOCOL_113, 1f, 2f, 3f);
        w.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 0f, 0f);
        w.writeFloatLE(0f);
        w.writeFloatLE(90f);
        w.writeFloatLE(90f);
        w.writeSlot(LegacyProtocol.PROTOCOL_113, new LegacyStream.LegacySlot(
                5, 0, 1, new byte[0], new String[0], new String[0]
        ));
        w.writeUnsignedVarInt(0); // metadata count

        PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                w.toByteArray(), LegacyProtocol.PROTOCOL_27, false, state
        );
        LegacyStream r = LegacyStream.reader(out.legacyPacket());
        assertEquals(0x88, r.readByte());
        assertEquals(12345L, r.readLongBE()); // clientId, no UUID
        assertEquals("Steve011", r.readString(LegacyProtocol.PROTOCOL_41));
        assertEquals(99L, r.readLongBE());
        r.readVector3(LegacyProtocol.PROTOCOL_41);
        r.readVector3(LegacyProtocol.PROTOCOL_41);
        r.readFloatBE();
        r.readFloatBE();
        r.readFloatBE();
        assertEquals(5, r.readShortBE()); // item id
        assertEquals(0, r.readShortBE()); // item damage
        assertTrue(r.readBoolean()); // slim
        assertEquals(SKIN.length, r.readShortBE());
        r.readBytes(SKIN.length);
        assertTrue(r.remaining() > 0, "legacy metadata must follow the embedded skin");
    }

    @Test
    void playerList012UsesRawSkinAnd013UsesModelString() {
        LegacyStream w = v113PlayerList();
        PacketTranslator.OutboundResult out12 = PacketTranslator.translateOutbound(
                w.toByteArray(), LegacyProtocol.PROTOCOL_34, false
        );
        LegacyStream r12 = LegacyStream.reader(out12.legacyPacket());
        assertEquals(0xC3, r12.readByte());
        assertEquals(0, r12.readByte()); // type add
        assertEquals(1, r12.readIntBE()); // count
        r12.readUUID(LegacyProtocol.PROTOCOL_41);
        assertEquals(99L, r12.readLongBE());
        assertEquals("Steve012", r12.readString(LegacyProtocol.PROTOCOL_41));
        assertTrue(r12.readBoolean());
        assertEquals(SKIN.length, r12.readShortBE());
        r12.readBytes(SKIN.length);
        assertEquals(0, r12.remaining());

        PacketTranslator.OutboundResult out13 = PacketTranslator.translateOutbound(
                w.toByteArray(), LegacyProtocol.PROTOCOL_39, false
        );
        LegacyStream r13 = LegacyStream.reader(out13.legacyPacket());
        assertEquals(0xC3, r13.readByte());
        assertEquals(0, r13.readByte());
        assertEquals(1, r13.readIntBE());
        r13.readUUID(LegacyProtocol.PROTOCOL_41);
        assertEquals(99L, r13.readLongBE());
        assertEquals("Steve012", r13.readString(LegacyProtocol.PROTOCOL_41));
        assertEquals("geometry.humanoid.customSlim", r13.readString(LegacyProtocol.PROTOCOL_41));
        assertEquals(SKIN.length, r13.readShortBE());
        r13.readBytes(SKIN.length);
        assertEquals(0, r13.remaining());
    }

    @Test
    void levelChunk011OmitsOrderByteAnd012KeepsIt() {
        LegacyStream w = LegacyStream.writer(16);
        w.writeByte(ProtocolInfo_v113.FULL_CHUNK_DATA_PACKET & 0xFF);
        w.writeVarInt(1);
        w.writeVarInt(2);
        w.writeByteArray(LegacyProtocol.PROTOCOL_113, new byte[0]);

        PacketTranslator.OutboundResult out11 = PacketTranslator.translateOutbound(
                w.toByteArray(), LegacyProtocol.PROTOCOL_27, false
        );
        LegacyStream r11 = LegacyStream.reader(out11.legacyPacket());
        assertEquals(0xAF, r11.readByte());
        assertEquals(1, r11.readIntBE());
        assertEquals(2, r11.readIntBE());
        int len11 = r11.readIntBE();
        assertEquals(r11.remaining(), len11);
        assertEquals(83200, len11); // columnas XZY sin extraData int (0.11)

        PacketTranslator.OutboundResult out12 = PacketTranslator.translateOutbound(
                w.toByteArray(), LegacyProtocol.PROTOCOL_34, false
        );
        LegacyStream r12 = LegacyStream.reader(out12.legacyPacket());
        assertEquals(0xBF, r12.readByte());
        assertEquals(1, r12.readIntBE());
        assertEquals(2, r12.readIntBE());
        assertEquals(1, r12.readByte()); // ORDER_LAYERED (ZXY/YZX)
        int len12 = r12.readIntBE();
        assertEquals(r12.remaining(), len12);
        assertEquals(83204, len12);

        PacketTranslator.OutboundResult out13 = PacketTranslator.translateOutbound(
                w.toByteArray(), LegacyProtocol.PROTOCOL_39, false
        );
        LegacyStream r13 = LegacyStream.reader(out13.legacyPacket());
        assertEquals(0xBF, r13.readByte());
        assertEquals(1, r13.readIntBE());
        assertEquals(2, r13.readIntBE());
        assertEquals(1, r13.readByte()); // ORDER_LAYERED
        int len13 = r13.readIntBE();
        assertEquals(r13.remaining(), len13);
        assertEquals(83204, len13);
    }

    @Test
    void disconnectAndChangeDimensionUsePre014Layouts() {
        LegacyStream d = LegacyStream.writer(32);
        d.writeByte(ProtocolInfo_v113.DISCONNECT_PACKET & 0xFF);
        d.writeBoolean(false);
        d.writeString(LegacyProtocol.PROTOCOL_113, "bye");
        LegacyStream dr = LegacyStream.reader(PacketTranslator.translateOutbound(
                d.toByteArray(), LegacyProtocol.PROTOCOL_34, false
        ).legacyPacket());
        assertEquals(0x91, dr.readByte());
        assertEquals("bye", dr.readString(LegacyProtocol.PROTOCOL_41));
        assertEquals(0, dr.remaining());

        LegacyStream c = LegacyStream.writer(32);
        c.writeByte(ProtocolInfo_v113.CHANGE_DIMENSION_PACKET & 0xFF);
        c.writeVarInt(1);
        c.writeVector3(LegacyProtocol.PROTOCOL_113, 10f, 64f, 20f);
        c.writeBoolean(true); // respawn
        LegacyStream cr = LegacyStream.reader(PacketTranslator.translateOutbound(
                c.toByteArray(), LegacyProtocol.PROTOCOL_39, false
        ).legacyPacket());
        assertEquals(0xC1, cr.readByte());
        assertEquals(1, cr.readByte()); // dimension
        assertEquals(0, cr.readByte()); // respawn true -> 0
        assertEquals(0, cr.remaining());
    }

    @Test
    void slot011IsAlwaysFiveBytesWithoutNbt() {
        LegacyStream air = LegacyStream.writer(8);
        air.writeSlot(LegacyProtocol.PROTOCOL_27, LegacyStream.LegacySlot.AIR);
        assertEquals(5, air.toByteArray().length);
        LegacyStream airIn = LegacyStream.reader(air.toByteArray());
        assertEquals(0, airIn.readSlot(LegacyProtocol.PROTOCOL_27).id());
        assertEquals(0, airIn.remaining());

        LegacyStream item = LegacyStream.writer(8);
        item.writeSlot(LegacyProtocol.PROTOCOL_27, new LegacyStream.LegacySlot(
                5, -1, 3, new byte[0], new String[0], new String[0]
        ));
        byte[] wire = item.toByteArray();
        assertEquals(5, wire.length);
        LegacyStream itemIn = LegacyStream.reader(wire);
        LegacyStream.LegacySlot decoded = itemIn.readSlot(LegacyProtocol.PROTOCOL_27);
        assertEquals(5, decoded.id());
        assertEquals(3, decoded.count());
        assertEquals(-1, decoded.meta());
        assertEquals(0, itemIn.remaining());
    }

    @Test
    void playerList011CachesRemoteSkinForAddPlayer() {
        UUID uuid = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff");
        SessionProtocolRegistry.LegacySessionState state = new SessionProtocolRegistry.LegacySessionState(
                DefaultChannelId.newInstance(), new InetSocketAddress("127.0.0.1", 19132), 27
        );
        byte[] localSkin = new byte[SKIN.length];
        java.util.Arrays.fill(localSkin, (byte) 0x11);
        state.setSkinData(localSkin);
        state.setSlimSkin(false);
        state.setClientId(777L);

        PacketTranslator.OutboundResult dropped = PacketTranslator.translateOutbound(
                v113PlayerList().toByteArray(), LegacyProtocol.PROTOCOL_27, false, state
        );
        assertTrue(dropped.suppress());
        SessionProtocolRegistry.PlayerSkin cached = state.getSkin(uuid);
        assertNotNull(cached);
        assertEquals(SKIN.length, cached.data().length);
        assertTrue(cached.slim());

        LegacyStream r = LegacyStream.reader(PacketTranslator.translateOutbound(
                v113AddPlayer(uuid, "Steve011"), LegacyProtocol.PROTOCOL_27, false, state
        ).legacyPacket());
        assertEquals(0x88, r.readByte());
        assertEquals(777L, r.readLongBE());
        r.readString(LegacyProtocol.PROTOCOL_41);
        r.readLongBE();
        r.readVector3(LegacyProtocol.PROTOCOL_41);
        r.readVector3(LegacyProtocol.PROTOCOL_41);
        r.readFloatBE();
        r.readFloatBE();
        r.readFloatBE();
        r.readShortBE();
        r.readShortBE();
        assertTrue(r.readBoolean());
        int skinLen = r.readShortBE();
        byte[] skin = r.readBytes(skinLen);
        assertEquals(SKIN.length, skin.length);
        assertEquals(0, skin[0], "debe usar la skin cacheada de PlayerList, no la local");
    }

    @Test
    void containerOpen011StopsAfterCoordinates() {
        LegacyStream w = LegacyStream.writer(32);
        w.writeByte(ProtocolInfo_v113.CONTAINER_OPEN_PACKET & 0xFF);
        w.writeByte(1); // windowId
        w.writeByte(0); // chest
        w.writeBlockPosition(LegacyProtocol.PROTOCOL_113, 10, 64, 20);
        w.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, -1L);

        LegacyStream r11 = LegacyStream.reader(PacketTranslator.translateOutbound(
                w.toByteArray(), LegacyProtocol.PROTOCOL_27, false
        ).legacyPacket());
        assertEquals(0xA6, r11.readByte());
        assertEquals(1, r11.readByte());
        assertEquals(0, r11.readByte());
        assertEquals(27, r11.readShortBE());
        assertEquals(10, r11.readIntBE());
        assertEquals(64, r11.readIntBE());
        assertEquals(20, r11.readIntBE());
        assertEquals(0, r11.remaining(), "0.11 ContainerOpen has no entityId");

        LegacyStream r45 = LegacyStream.reader(PacketTranslator.translateOutbound(
                w.toByteArray(), LegacyProtocol.PROTOCOL_45, false
        ).legacyPacket());
        assertEquals(0xB5, r45.readByte());
        assertEquals(1, r45.readByte());
        assertEquals(0, r45.readByte());
        assertEquals(27, r45.readShortBE());
        assertEquals(10, r45.readIntBE());
        assertEquals(64, r45.readIntBE());
        assertEquals(20, r45.readIntBE());
        assertEquals(-1L, r45.readLongBE());
    }

    @Test
    void metadataLongTypeIsEightFor011To013() {
        LegacyStream md = LegacyStream.writer(8);
        md.writeUnsignedVarInt(0); // metadata vacia -> defaults legacy
        byte[] out11 = LegacyContentMapper.translateMetadataOutbound(
                LegacyStream.reader(md.toByteArray()), LegacyProtocol.PROTOCOL_27, null
        );
        assertTrue(indexOf(out11, 0x17) >= 0, "0.11-0.13 long metadata usa type 8 -> 0x17");
        assertTrue(indexOf(out11, 0xF7) < 0, "0.11-0.13 no debe usar type 7 (ROTATION)");

        byte[] out14 = LegacyContentMapper.translateMetadataOutbound(
                LegacyStream.reader(md.toByteArray()), LegacyProtocol.PROTOCOL_45, null
        );
        assertTrue(indexOf(out14, 0xF7) >= 0, "0.14 key23 long usa type 7 -> 0xF7");
    }

    private static int indexOf(byte[] data, int value) {
        for (int i = 0; i < data.length; i++) {
            if ((data[i] & 0xFF) == (value & 0xFF)) {
                return i;
            }
        }
        return -1;
    }

    @Test
    void transfer012UsesLegacyIpv4And013UsesString() {
        LegacyStream t = LegacyStream.writer(32);
        t.writeByte(ProtocolInfo_v113.TRANSFER_PACKET & 0xFF);
        t.writeString(LegacyProtocol.PROTOCOL_113, "1.2.3.4");
        t.writeShortLE(19132);
        LegacyStream tr12 = LegacyStream.reader(PacketTranslator.translateOutbound(
                t.toByteArray(), LegacyProtocol.PROTOCOL_34, false
        ).legacyPacket());
        assertEquals(0x1B, tr12.readByte());
        assertEquals(4, tr12.readByte());
        assertEquals(0xFE, tr12.readByte());
        assertEquals(0xFD, tr12.readByte());
        assertEquals(0xFC, tr12.readByte());
        assertEquals(0xFB, tr12.readByte());
        assertEquals(19132, tr12.readShortBE());
        assertEquals(0, tr12.remaining());

        LegacyStream tr13 = LegacyStream.reader(PacketTranslator.translateOutbound(
                t.toByteArray(), LegacyProtocol.PROTOCOL_39, false
        ).legacyPacket());
        assertEquals(0x1B, tr13.readByte());
        assertEquals("1.2.3.4", tr13.readString(LegacyProtocol.PROTOCOL_41));
        assertEquals(19132, tr13.readShortLE());
        assertEquals(0, tr13.remaining());
    }

    private static byte[] v113AddPlayer(UUID uuid, String name) {
        LegacyStream w = LegacyStream.writer(128);
        w.writeByte(ProtocolInfo_v113.ADD_PLAYER_PACKET & 0xFF);
        w.writeUUID(uuid);
        w.writeString(LegacyProtocol.PROTOCOL_113, name);
        w.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, 99L);
        w.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 99L);
        w.writeVector3(LegacyProtocol.PROTOCOL_113, 1f, 2f, 3f);
        w.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 0f, 0f);
        w.writeFloatLE(0f);
        w.writeFloatLE(90f);
        w.writeFloatLE(90f);
        w.writeSlot(LegacyProtocol.PROTOCOL_113, new LegacyStream.LegacySlot(
                5, 0, 1, new byte[0], new String[0], new String[0]
        ));
        w.writeUnsignedVarInt(0);
        return w.toByteArray();
    }


    @Test
    void eraSlotNbtLengthClampsAtU16WithoutMisaligning() {
        for (LegacyProtocol protocol : new LegacyProtocol[]{LegacyProtocol.PROTOCOL_34, LegacyProtocol.PROTOCOL_70}) {
            byte[] maxNbt = new byte[0xFFFF];
            java.util.Arrays.fill(maxNbt, (byte) 0x41);
            LegacyStream.LegacySlot maxSlot = new LegacyStream.LegacySlot(
                    1, 0, 1, maxNbt, new String[0], new String[0]);

            LegacyStream writer = LegacyStream.writer(0xFFFF + 16);
            writer.writeSlot(protocol, maxSlot);
            byte[] encoded = writer.toByteArray();
            assertEquals(2 + 1 + 2 + 2 + 0xFFFF, encoded.length);
            LegacyStream prefix = LegacyStream.reader(encoded);
            assertEquals(1, prefix.readShortBE());
            assertEquals(1, prefix.readByte());
            assertEquals(0, prefix.readShortBE());
            int declared = protocol.getProtocol() <= 39 ? prefix.readShortBE() : prefix.readShortLE();
            assertEquals(0xFFFF, declared, "65535 debe viajar como u16 valido en " + protocol);
            assertEquals(0xFFFF, prefix.remaining());

            LegacyStream roundTrip = LegacyStream.reader(encoded);
            assertEquals(0xFFFF, roundTrip.readSlot(protocol).nbt().length,
                    "readSlot no debe confundir 65535 con el marcador v113 en " + protocol);

            LegacyStream.LegacySlot overflow = new LegacyStream.LegacySlot(
                    1, 0, 1, new byte[0x10000], new String[0], new String[0]);
            LegacyStream overflowWriter = LegacyStream.writer(0x10008);
            overflowWriter.writeSlot(protocol, overflow);
            byte[] overflowEncoded = overflowWriter.toByteArray();
            assertEquals(7, overflowEncoded.length,
                    ">65535 debe viajar sin NBT, sin truncar ni desalinear en " + protocol);
            LegacyStream overflowPrefix = LegacyStream.reader(overflowEncoded);
            overflowPrefix.readShortBE();
            overflowPrefix.readByte();
            overflowPrefix.readShortBE();
            int overflowLen = protocol.getProtocol() <= 39
                    ? overflowPrefix.readShortBE()
                    : overflowPrefix.readShortLE();
            assertEquals(0, overflowLen);
            assertEquals(0, overflowPrefix.remaining());
        }
    }


    @Test
    void equipment011UsesPlayerEquipmentAndArmorLayouts() {
        LegacyStream eq = LegacyStream.writer(64);
        eq.writeByte(ProtocolInfo_v113.MOB_EQUIPMENT_PACKET & 0xFF);
        eq.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 99L);
        eq.writeSlot(LegacyProtocol.PROTOCOL_113, new LegacyStream.LegacySlot(
                276, 0, 1, new byte[0], new String[0], new String[0]));
        eq.writeByte(3); // invSlot
        eq.writeByte(3); // hotbarSlot
        eq.writeByte(0);
        byte[] legacyEq = PacketTranslator.translateOutbound(
                eq.toByteArray(), LegacyProtocol.PROTOCOL_27, false).legacyPacket();
        assertNotNull(legacyEq);
        assertEquals(0x98, legacyEq[0] & 0xFF);
        assertEquals(15, legacyEq.length, "PlayerEquipment 0.11: pid + eid+item+meta+slot+selected");
        LegacyStream r = LegacyStream.reader(legacyEq, 1, legacyEq.length - 1);
        assertEquals(99L, r.readLongBE());
        assertEquals(276, r.readShortBE());
        assertEquals(0, r.readShortBE());
        assertEquals(3, r.readByte());
        assertEquals(3, r.readByte());
        assertEquals(0, r.remaining());

        LegacyStream armor = LegacyStream.writer(64);
        armor.writeByte(ProtocolInfo_v113.MOB_ARMOR_EQUIPMENT_PACKET & 0xFF);
        armor.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 99L);
        armor.writeSlot(LegacyProtocol.PROTOCOL_113, new LegacyStream.LegacySlot(
                298, 0, 1, new byte[0], new String[0], new String[0]));
        armor.writeSlot(LegacyProtocol.PROTOCOL_113, LegacyStream.LegacySlot.AIR);
        armor.writeSlot(LegacyProtocol.PROTOCOL_113, LegacyStream.LegacySlot.AIR);
        armor.writeSlot(LegacyProtocol.PROTOCOL_113, LegacyStream.LegacySlot.AIR);
        byte[] legacyArmor = PacketTranslator.translateOutbound(
                armor.toByteArray(), LegacyProtocol.PROTOCOL_27, false).legacyPacket();
        assertNotNull(legacyArmor);
        assertEquals(0x99, legacyArmor[0] & 0xFF);
        assertEquals(13, legacyArmor.length, "PlayerArmorEquipment 0.11: pid + eid + 4 bytes");
        LegacyStream ar = LegacyStream.reader(legacyArmor, 1, legacyArmor.length - 1);
        assertEquals(99L, ar.readLongBE());
        assertEquals(42, ar.readByte(), "298 -> id legacy 42 en 0.11");
        assertEquals(0, ar.readByte());
        assertEquals(0, ar.readByte());
        assertEquals(0, ar.readByte());
        assertEquals(0, ar.remaining());
    }

    private static byte[] v113StartGame(long unique, long runtime) {
        LegacyStream w = LegacyStream.writer(128);
        w.writeByte(ProtocolInfo_v113.START_GAME_PACKET & 0xFF);
        w.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, unique);
        w.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, runtime);
        w.writeVarInt(1); // playerGamemode
        w.writeVector3(LegacyProtocol.PROTOCOL_113, 1f, 2f, 3f);
        w.writeFloatLE(10f);
        w.writeFloatLE(20f);
        w.writeVarInt(123); // seed
        w.writeVarInt(0); // dimension
        w.writeVarInt(1); // generator
        w.writeVarInt(1); // worldGamemode
        w.writeVarInt(2); // difficulty
        w.writeBlockPosition(LegacyProtocol.PROTOCOL_113, 5, 6, 7);
        w.writeBoolean(false);
        w.writeVarInt(0);
        w.writeBoolean(false);
        w.writeFloatLE(0f);
        w.writeFloatLE(0f);
        w.writeBoolean(false);
        w.writeBoolean(false);
        w.writeUnsignedVarInt(0); // rules
        w.writeString(LegacyProtocol.PROTOCOL_113, "level");
        w.writeString(LegacyProtocol.PROTOCOL_113, "world");
        w.writeString(LegacyProtocol.PROTOCOL_113, "");
        w.writeBoolean(false);
        w.writeLongLE(0L);
        return w.toByteArray();
    }

    private static LegacyStream v113PlayerList() {
        LegacyStream w = LegacyStream.writer(8300);
        w.writeByte(ProtocolInfo_v113.PLAYER_LIST_PACKET & 0xFF);
        w.writeByte(0); // type add
        w.writeUnsignedVarInt(1);
        w.writeUUID(UUID.fromString("00112233-4455-6677-8899-aabbccddeeff"));
        w.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, 99L);
        w.writeString(LegacyProtocol.PROTOCOL_113, "Steve012");
        w.writeString(LegacyProtocol.PROTOCOL_113, "geometry.humanoid.customSlim");
        w.writeByteArray(LegacyProtocol.PROTOCOL_113, SKIN);
        return w;
    }
}
