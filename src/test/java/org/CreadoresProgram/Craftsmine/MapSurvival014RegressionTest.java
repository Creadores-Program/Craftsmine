package org.CreadoresProgram.Craftsmine;

import cn.nukkit.nbt.NBTIO;
import cn.nukkit.nbt.tag.CompoundTag;
import cn.nukkit.nbt.tag.LongTag;
import cn.nukkit.nbt.tag.StringTag;
import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;

import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.junit.jupiter.api.Test;

import java.nio.ByteOrder;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regresion del flujo de mapas en SUPERVIVENCIA para 41-70 (MCPE 0.14.x).
 *
 * Evidencia del cliente 0.14.3 (libminecraftpe.so, x86):
 * - MapItem::getMapId @ 0x00666fd0: contains("map_uuid") -> getString -> parseo decimal.
 * - MapItem::setItemInstanceInfo @ 0x00667c20: putString("map_uuid", ...).
 *   Por eso el wire 0.14 lleva StringTag y el nucleo v113 espera LongTag.
 * - ClientboundMapItemDataPacket::read @ 0x005681a0: mapId LongBE, update IntBE,
 *   scale (si update & 6), decoraciones (uint32BE count + halfword BE + 2 bytes + RakString),
 *   textura 4x IntBE y exactamente w*h colores LInt LE.
 * - MapInfoRequestPacket::read @ 0x004ec730: pid + mapId LongBE (8 bytes).
 */
class MapSurvival014RegressionTest {

    private static final ByteOrder LE = ByteOrder.LITTLE_ENDIAN;

    private static byte[] eraMapNbt(long mapId) throws Exception {
        CompoundTag tag = new CompoundTag();
        tag.put("map_uuid", new StringTag("map_uuid", Long.toString(mapId)));
        tag.putByteArray("Colors", new byte[]{1, 2, 3, 4});
        return NBTIO.write(tag, LE, false);
    }

    private static byte[] coreMapNbt(long mapId) throws Exception {
        CompoundTag tag = new CompoundTag();
        tag.putLong("map_uuid", mapId);
        tag.putByteArray("Colors", new byte[]{1, 2, 3, 4});
        return NBTIO.write(tag, LE, false);
    }

    private static byte[] readRawNbt(byte[] packet, LegacyStream core) {
        int nbtLen = core.readShortLE();
        return java.util.Arrays.copyOfRange(packet, core.position(), core.position() + nbtLen);
    }

    @Test
    void containerSetSlotInbound014NormalizesMapUuidAndPreservesRest() throws Exception {
        for (LegacyProtocol src : new LegacyProtocol[]{LegacyProtocol.PROTOCOL_41, LegacyProtocol.PROTOCOL_70}) {
            byte[] eraNbt = eraMapNbt(42L);
            LegacyStream w = LegacyStream.writer(64);
            w.writeByte(0xB7); // CONTAINER_SET_SLOT
            w.writeByte(0); // windowId
            w.writeShortBE(3); // slot
            w.writeShortBE(3); // hotbar
            w.writeShortBE(358);
            w.writeByte(1);
            w.writeShortBE(0);
            w.writeShortLE(eraNbt.length);
            w.writeBytes(eraNbt);

            PacketTranslator.InboundResult res =
                    PacketTranslator.translateInbound(w.toByteArray(), src, null);
            assertNotNull(res.canonicalPacket(), src.name());
            byte[] canonical = res.canonicalPacket();
            LegacyStream core = LegacyStream.reader(canonical);
            assertEquals(ProtocolInfo_v113.CONTAINER_SET_SLOT_PACKET & 0xFF, canonical[0] & 0xFF);
            core.readByte(); // pid
            assertEquals(0, core.readByte(), "windowId");
            assertEquals(3, core.readVarInt(), "slot");
            assertEquals(3, core.readVarInt(), "hotbar");
            assertEquals(358, zigzagDecode(core.readUnsignedVarInt()), "id mapa");
            core.readUnsignedVarInt(); // aux
            byte[] coreNbt = readRawNbt(canonical, core);
            CompoundTag parsed = NBTIO.read(coreNbt, LE, false);
            assertTrue(parsed.get("map_uuid") instanceof LongTag, src.name());
            assertEquals(42L, parsed.getLong("map_uuid"), src.name());
            assertArrayEquals(new byte[]{1, 2, 3, 4}, parsed.getByteArray("Colors"),
                    "el resto del NBT se conserva (" + src.name() + ")");
        }
    }

    @Test
    void dropItemAndCraftingEventInbound014NormalizeMapUuid() throws Exception {
        byte[] eraNbt = eraMapNbt(9L);

        // DropItem 0x8e+0xB4 (patron de wrapper real desde 45)
        LegacyStream drop = LegacyStream.writer(64);
        drop.writeByte(0x8E);
        drop.writeByte(0xB4);
        drop.writeByte(0); // type
        drop.writeShortBE(358);
        drop.writeByte(1);
        drop.writeShortBE(0);
        drop.writeShortLE(eraNbt.length);
        drop.writeBytes(eraNbt);
        PacketTranslator.InboundResult dropRes =
                PacketTranslator.translateInbound(drop.toByteArray(), LegacyProtocol.PROTOCOL_70, null);
        LegacyStream dc = LegacyStream.reader(dropRes.canonicalPacket());
        assertEquals(0x2E, dc.readByte());
        dc.readByte(); // type
        assertEquals(358, zigzagDecode(dc.readUnsignedVarInt()));
        dc.readUnsignedVarInt();
        CompoundTag dropNbt = NBTIO.read(readRawNbt(dropRes.canonicalPacket(), dc), LE, false);
        assertTrue(dropNbt.get("map_uuid") instanceof LongTag);
        assertEquals(9L, dropNbt.getLong("map_uuid"));

        // CraftingEvent 0xBB con un mapa en input
        LegacyStream craft = LegacyStream.writer(96);
        craft.writeByte(0xBB);
        craft.writeByte(0);
        craft.writeIntBE(0);
        craft.writeUUID(LegacyProtocol.PROTOCOL_70, UUID.nameUUIDFromBytes("m".getBytes()));
        craft.writeIntBE(1);
        craft.writeShortBE(358);
        craft.writeByte(1);
        craft.writeShortBE(0);
        craft.writeShortLE(eraNbt.length);
        craft.writeBytes(eraNbt);
        craft.writeIntBE(0);
        PacketTranslator.InboundResult craftRes =
                PacketTranslator.translateInbound(craft.toByteArray(), LegacyProtocol.PROTOCOL_60, null);
        LegacyStream cc = LegacyStream.reader(craftRes.canonicalPacket());
        assertEquals(0x36, cc.readByte());
        cc.readByte(); // window
        cc.readVarInt(); // type
        cc.readUUID(); // id
        assertEquals(1, cc.readUnsignedVarInt());
        assertEquals(358, zigzagDecode(cc.readUnsignedVarInt()));
        cc.readUnsignedVarInt();
        CompoundTag craftNbt = NBTIO.read(readRawNbt(craftRes.canonicalPacket(), cc), LE, false);
        assertTrue(craftNbt.get("map_uuid") instanceof LongTag);
        assertEquals(9L, craftNbt.getLong("map_uuid"));
    }

    @Test
    void inboundMapUuidFor80To112IsLeftVerbatim() throws Exception {
        byte[] eraNbt = eraMapNbt(15L);
        LegacyStream w = LegacyStream.writer(64);
        w.writeByte(0x2C); // CONTAINER_SET_SLOT V0_15
        w.writeByte(0); // windowId
        w.writeShortBE(1); // slot
        w.writeShortBE(1); // hotbar
        w.writeShortBE(358);
        w.writeByte(1);
        w.writeShortBE(0);
        w.writeShortLE(eraNbt.length);
        w.writeBytes(eraNbt);
        PacketTranslator.InboundResult res =
                PacketTranslator.translateInbound(w.toByteArray(), LegacyProtocol.PROTOCOL_84, null);
        assertNotNull(res.canonicalPacket());
        LegacyStream c = LegacyStream.reader(res.canonicalPacket());
        c.readByte(); c.readByte(); c.readVarInt(); c.readVarInt();
        c.readUnsignedVarInt(); // id
        c.readUnsignedVarInt(); // aux
        CompoundTag nbt = NBTIO.read(readRawNbt(res.canonicalPacket(), c), LE, false);
        assertTrue(nbt.get("map_uuid") instanceof StringTag, "80-112 no se toca");
        assertEquals("15", ((StringTag) nbt.get("map_uuid")).data);
    }

    @Test
    void outboundContainerSetSlot014StripsColorsAndUsesStringMapUuid() throws Exception {
        byte[] coreNbt = coreMapNbt(12345L);
        LegacyStream w = LegacyStream.writer(128);
        w.writeByte(ProtocolInfo_v113.CONTAINER_SET_SLOT_PACKET & 0xFF);
        w.writeByte(0); // windowId
        w.writeVarInt(0); // slot
        w.writeVarInt(0); // hotbar
        w.writeSlot(LegacyProtocol.PROTOCOL_113,
                new LegacyStream.LegacySlot(358, 0, 1, coreNbt, new String[0], new String[0]));
        PacketTranslator.OutboundResult res =
                PacketTranslator.translateOutbound(w.toByteArray(), LegacyProtocol.PROTOCOL_70, true);
        assertFalse(res.suppress());
        LegacyStream in = LegacyStream.reader(res.legacyPacket());
        assertEquals(0xB7, in.readByte(), "pid 0.14 ContainerSetSlot");
        assertEquals(0, in.readByte(), "windowId");
        assertEquals(0, in.readShortBE(), "slot");
        assertEquals(0, in.readShortBE(), "hotbar");
        LegacyStream.LegacySlot wire = in.readSlot(LegacyProtocol.PROTOCOL_70);
        assertEquals(358, wire.id());
        CompoundTag parsed = NBTIO.read(wire.nbt(), LE, false);
        assertTrue(parsed.get("map_uuid") instanceof StringTag);
        assertEquals("12345", ((StringTag) parsed.get("map_uuid")).data);
        assertFalse(parsed.contains("Colors"), "los colores se podan en el slot outbound 0.14");
        assertEquals(0, in.remaining());
    }

    @Test
    void mapInfoRequestAndFull128MapDataSurvivalFlow014() throws Exception {
        // 1) El cliente pide el mapa: LongBE -> VarLong en el nucleo
        LegacyStream req = LegacyStream.writer(16);
        req.writeByte(0xC7);
        req.writeLongBE(0x1234L);
        PacketTranslator.InboundResult reqRes =
                PacketTranslator.translateInbound(req.toByteArray(), LegacyProtocol.PROTOCOL_70, null);
        LegacyStream rc = LegacyStream.reader(reqRes.canonicalPacket());
        assertEquals(ProtocolInfo_v113.MAP_INFO_REQUEST_PACKET & 0xFF, rc.readByte());
        assertEquals(0x1234L, rc.readVarLong());
        assertEquals(0, rc.remaining());

        // 2) El nucleo responde textura 128x128 completa (16384 colores uVarInt)
        LegacyStream data = LegacyStream.writer(70000);
        data.writeByte(ProtocolInfo_v113.CLIENTBOUND_MAP_ITEM_DATA_PACKET & 0xFF);
        data.writeVarLong(0x1234L);
        data.writeUnsignedVarInt(0x02); // TEXTURE_UPDATE
        data.writeByte(0); // scale
        data.writeVarInt(128);
        data.writeVarInt(128);
        data.writeVarInt(0);
        data.writeVarInt(0);
        for (int i = 0; i < 128 * 128; i++) {
            data.writeUnsignedVarInt(0x11223344);
        }
        PacketTranslator.OutboundResult dataRes =
                PacketTranslator.translateOutbound(data.toByteArray(), LegacyProtocol.PROTOCOL_70, true);
        assertFalse(dataRes.suppress());
        byte[] legacy = dataRes.legacyPacket();
        assertEquals(1 + 8 + 4 + 1 + 16 + 128 * 128 * 4, legacy.length,
                "tamano exacto que lee ClientboundMapItemDataPacket::read 0.14.3");
        LegacyStream r = LegacyStream.reader(legacy);
        assertEquals(0xC6, r.readByte());
        assertEquals(0x1234L, r.readLongBE());
        assertEquals(0x02, r.readIntBE());
        assertEquals(0, r.readByte());
        assertEquals(128, r.readIntBE());
        assertEquals(128, r.readIntBE());
        assertEquals(0, r.readIntBE());
        assertEquals(0, r.readIntBE());
        assertEquals(0x11223344, r.readIntLE(), "LInt ABGR LE");
        for (int i = 1; i < 128 * 128; i++) {
            assertEquals(0x11223344, r.readIntLE(), "pixel " + i);
        }
        assertEquals(0, r.remaining());
    }

    private static int zigzagDecode(int raw) {
        return (raw >>> 1) ^ -(raw & 1);
    }
}
