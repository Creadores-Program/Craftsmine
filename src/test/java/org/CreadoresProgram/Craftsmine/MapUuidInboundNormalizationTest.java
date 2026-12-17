package org.CreadoresProgram.Craftsmine;

import cn.nukkit.item.ItemMap;
import cn.nukkit.nbt.NBTIO;
import cn.nukkit.nbt.tag.CompoundTag;
import cn.nukkit.nbt.tag.LongTag;
import cn.nukkit.nbt.tag.StringTag;
import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;

import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Regresion del contrato INBOUND de map_uuid para clientes 41-112 (mapas 358).
 *
 * Historia: el ClassCastException de MapInfoRequestPacket
 * ("StringTag cannot be cast to NumberTag" en CompoundTag.getLong, CompoundTag.java:304 ->
 * MapInfoRequestProcessor L36/L43/L53 -> ItemMap.getMapId) se cureaba en Craftsmine
 * reescribiendo el NBT del slot (StringTag -> LongTag) antes de que llegara al nucleo v113
 * (LegacyNbtConverter.normalizeMapUuidToLong + LegacySlot.normalizedForCanonical).
 *
 * Ese parche ya no es necesario y se elimino: Nukkit-MOT normaliza el map_uuid de la era por
 * si mismo al reconstituir el ItemMap del slot (ItemMap.setCompoundTag/setNamedTag ->
 * normalizeMapId, ItemMap.java L90-115 del master; StringTag numerico -> LongTag, y ante
 * valor no numerico asigna un mapCount nuevo en vez de envenenar el item). Verificado contra
 * el artefacto real Nukkit-MOT-SNAPSHOT: getMapId() resuelve "31337" (StringTag) sin CCE,
 * tanto por setNamedTag como por setCompoundTag(bytes) (test nukkitMotResolvesEraStringTagNatively).
 *
 * Contrato vigente (estos tests): el NBT del slot viaja VERBATIM hacia el nucleo, con el
 * map_uuid StringTag de la era intacto byte a byte, tanto por el cuello de botella
 * writeSlot(113) (todos los traductores inbound de slots) como por los traductores manuales
 * 0.14 (MobEquipment/MobArmor) que copian NBT crudo. El outbound LongTag -> StringTag
 * (formato que la era espera, libminecraftpe.so MapItem::getMapId lee getString) NO se toca.
 */
class MapUuidInboundNormalizationTest {

    private static final ByteOrder LE = ByteOrder.LITTLE_ENDIAN;

    // ------------------------------------------------------------------
    // Utilidades de wire 0.14.x (formato era: id ShortBE + count byte + meta ShortBE + NBT ShortLE)
    // ------------------------------------------------------------------

    /** NBT little-endian raiz con un solo map_uuid StringTag, como lo devuelve un cliente 0.14.x. */
    private byte[] eraNbtWithStringMapUuid(long mapId, boolean withColors) throws Exception {
        CompoundTag tag = new CompoundTag();
        tag.put("map_uuid", new StringTag("map_uuid", Long.toString(mapId)));
        if (withColors) {
            tag.putByteArray("Colors", new byte[]{1, 2, 3, 4});
        }
        return NBTIO.write(tag, LE, false);
    }

    /** NBT v113 canonico: map_uuid LongTag. */
    private byte[] canonicalNbtWithLongMapUuid(long mapId) throws Exception {
        CompoundTag tag = new CompoundTag();
        tag.putLong("map_uuid", mapId);
        return NBTIO.write(tag, LE, false);
    }

    // ------------------------------------------------------------------
    // 1. Cuello de botella: slot inbound 41/84/112 -> writeSlot(113) pasa VERBATIM
    // ------------------------------------------------------------------

    @Test
    void inboundEraStringTagPassesThroughWriteSlot113() throws Exception {
        for (LegacyProtocol src : new LegacyProtocol[]{LegacyProtocol.PROTOCOL_41, LegacyProtocol.PROTOCOL_84,
                LegacyProtocol.PROTOCOL_112}) {
            byte[] eraNbt = eraNbtWithStringMapUuid(4242L, false);
            // Wire del cliente con el layout real de la era de cada protocolo:
            // <90: ShortBE id + byte count + ShortBE meta; >=90: zigzag VarInt id + zigzag VarInt aux(meta<<8|count)
            LegacyStream w = LegacyStream.writer(32);
            if (src.isBefore90()) {
                w.writeShortBE(358);
                w.writeByte(1);
                w.writeShortBE(0);
            } else {
                w.writeVarInt(358);
                w.writeVarInt((0 << 8) | 1);
            }
            w.writeShortLE(eraNbt.length);
            w.writeBytes(eraNbt);
            LegacyStream in = LegacyStream.reader(w.toByteArray());
            LegacyStream.LegacySlot slot = in.readSlot(src);
            assertEquals(358, slot.id(), src.name());

            // writeSlot(113) debe reenviar el NBT VERBATIM: el nucleo normaliza map_uuid por si mismo
            LegacyStream out = LegacyStream.writer(48);
            out.writeSlot(LegacyProtocol.PROTOCOL_113, slot);
            byte[] toCore = out.toByteArray();
            LegacyStream coreReader = LegacyStream.reader(toCore);
            // Slot 113: id zigzag VarInt + aux zigzag VarInt + ShortLE nbtLen + NBT
            int coreId = zigzagDecode(coreReader.readUnsignedVarInt());
            assertEquals(358, coreId, src.name());
            coreReader.readUnsignedVarInt(); // aux
            int nbtLen = coreReader.readShortLE();
            // Slot 113 completo: tras el NBT van canPlaceOn count + canDestroy count (2 VarInt=0)
            assertEquals(toCore.length - coreReader.position() - 2, nbtLen, src.name());
            byte[] coreNbt = Arrays.copyOfRange(toCore, coreReader.position(), coreReader.position() + nbtLen);
            assertArrayEquals(eraNbt, coreNbt, "el NBT de la era debe llegar VERBATIM al nucleo (" + src.name() + ")");
            CompoundTag parsed = NBTIO.read(coreNbt, LE, false);
            assertTrue(parsed.get("map_uuid") instanceof StringTag,
                    "map_uuid debe seguir siendo StringTag de la era (" + src.name() + ")");
            assertEquals("4242", ((StringTag) parsed.get("map_uuid")).data, src.name());
        }
    }

    @Test
    void inboundCanonicalLongTagPassesThroughWriteSlot113() throws Exception {
        byte[] canonical = canonicalNbtWithLongMapUuid(7L);
        LegacyStream w = LegacyStream.writer(32);
        w.writeShortBE(358);
        w.writeByte(1);
        w.writeShortBE(0);
        w.writeShortLE(canonical.length);
        w.writeBytes(canonical);
        LegacyStream in = LegacyStream.reader(w.toByteArray());
        LegacyStream.LegacySlot slot = in.readSlot(LegacyProtocol.PROTOCOL_41);

        LegacyStream out = LegacyStream.writer(48);
        out.writeSlot(LegacyProtocol.PROTOCOL_113, slot);
        byte[] toCore = out.toByteArray();
        LegacyStream coreReader = LegacyStream.reader(toCore);
        coreReader.readUnsignedVarInt(); // id
        coreReader.readUnsignedVarInt(); // aux
        int nbtLen = coreReader.readShortLE();
        byte[] coreNbt = Arrays.copyOfRange(toCore, coreReader.position(), coreReader.position() + nbtLen);
        assertArrayEquals(canonical, coreNbt, "el NBT canonico LongTag tampoco debe reescribirse");
        CompoundTag parsed = NBTIO.read(coreNbt, LE, false);
        assertTrue(parsed.get("map_uuid") instanceof LongTag);
        assertEquals(7L, parsed.getLong("map_uuid"));
    }

    // ------------------------------------------------------------------
    // 2. Roundtrip completo por PacketTranslator (MobEquipment/MobArmor 0.14 y ContainerSetSlot)
    // ------------------------------------------------------------------

    @Test
    void mobEquipmentInbound014KeepsEraMapUuidVerbatim() throws Exception {
        // pid legacy 0xA7 (MOB_EQUIPMENT en V0_14) + eid 8B LongBE + slot era + invSlot + hotbarSlot
        byte[] eraNbt = eraNbtWithStringMapUuid(31337L, false);
        LegacyStream w = LegacyStream.writer(64);
        w.writeByte(0xA7);
        w.writeLongBE(5L);
        w.writeShortBE(358);
        w.writeByte(1);
        w.writeShortBE(0);
        w.writeShortLE(eraNbt.length);
        w.writeBytes(eraNbt);
        w.writeByte(9);
        w.writeByte(9);
        byte[] wire = w.toByteArray();

        PacketTranslator.InboundResult res = PacketTranslator.translateInbound(wire, LegacyProtocol.PROTOCOL_41, null);
        assertFalse(res.suppress(), "el paquete debe llegar al nucleo");
        assertNotNull(res.canonicalPacket());
        byte[] canonical = res.canonicalPacket();
        LegacyStream core = LegacyStream.reader(canonical);
        assertEquals(ProtocolInfo_v113.MOB_EQUIPMENT_PACKET & 0xFF, canonical[0] & 0xFF);
        core.readByte(); // pid
        long eid = core.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        assertEquals(5L, eid);
        int id = zigzagDecode(core.readUnsignedVarInt());
        assertEquals(358, id);
        core.readUnsignedVarInt(); // aux
        int nbtLen = core.readShortLE();
        byte[] coreNbt = Arrays.copyOfRange(canonical, core.position(), core.position() + nbtLen);
        assertArrayEquals(eraNbt, coreNbt, "el eco de MobEquipment debe llevar el NBT VERBATIM (sin cura)");
        CompoundTag parsed = NBTIO.read(coreNbt, LE, false);
        assertTrue(parsed.get("map_uuid") instanceof StringTag);
        assertEquals("31337", ((StringTag) parsed.get("map_uuid")).data);
    }

    @Test
    void mobArmorInbound014KeepsEraMapUuidVerbatim() throws Exception {
        // pid legacy 0xA8 (MOB_ARMOR_EQUIPMENT en V0_14) + eid 8B LongBE + slot 0 (mapa era) + 3 slots vacios
        byte[] eraNbt = eraNbtWithStringMapUuid(4711L, false);
        LegacyStream w = LegacyStream.writer(64);
        w.writeByte(0xA8);
        w.writeLongBE(5L);
        w.writeShortBE(358);
        w.writeByte(1);
        w.writeShortBE(0);
        w.writeShortLE(eraNbt.length);
        w.writeBytes(eraNbt);
        for (int i = 0; i < 3; i++) {
            w.writeShortBE(0);
        }
        byte[] wire = w.toByteArray();

        PacketTranslator.InboundResult res = PacketTranslator.translateInbound(wire, LegacyProtocol.PROTOCOL_41, null);
        assertFalse(res.suppress());
        byte[] canonical = res.canonicalPacket();
        assertNotNull(canonical);
        LegacyStream core = LegacyStream.reader(canonical);
        assertEquals(ProtocolInfo_v113.MOB_ARMOR_EQUIPMENT_PACKET & 0xFF, canonical[0] & 0xFF);
        core.readByte(); // pid
        long eid = core.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        assertEquals(5L, eid);
        int id = zigzagDecode(core.readUnsignedVarInt());
        assertEquals(358, id);
        core.readUnsignedVarInt(); // aux
        int nbtLen = core.readShortLE();
        byte[] coreNbt = Arrays.copyOfRange(canonical, core.position(), core.position() + nbtLen);
        assertArrayEquals(eraNbt, coreNbt, "el eco de MobArmor debe llevar el NBT VERBATIM (sin cura)");
        CompoundTag parsed = NBTIO.read(coreNbt, LE, false);
        assertTrue(parsed.get("map_uuid") instanceof StringTag);
        assertEquals("4711", ((StringTag) parsed.get("map_uuid")).data);
    }

    @Test
    void containerSetSlotInbound81KeepsEraMapUuidVerbatim() throws Exception {
        // pid legacy 0x2C (CONTAINER_SET_SLOT en V0_15) + windowId + slot/hotbar ShortBE + slot era
        byte[] eraNbt = eraNbtWithStringMapUuid(77L, true);
        LegacyStream w = LegacyStream.writer(64);
        w.writeByte(0x2C);
        w.writeByte(0x7B);
        w.writeShortBE(10);
        w.writeShortBE(10);
        w.writeShortBE(358);
        w.writeByte(1);
        w.writeShortBE(0);
        w.writeShortLE(eraNbt.length);
        w.writeBytes(eraNbt);
        byte[] wire = w.toByteArray();

        PacketTranslator.InboundResult res = PacketTranslator.translateInbound(wire, LegacyProtocol.PROTOCOL_81, null);
        assertNotNull(res.canonicalPacket());
        byte[] canonical = res.canonicalPacket();
        LegacyStream core = LegacyStream.reader(canonical);
        core.readByte(); // pid
        core.readByte(); // windowId
        core.readVarInt(); // slot
        core.readVarInt(); // hotbar
        int id = zigzagDecode(core.readUnsignedVarInt());
        assertEquals(358, id);
        core.readUnsignedVarInt(); // aux
        int nbtLen = core.readShortLE();
        byte[] coreNbt = Arrays.copyOfRange(canonical, core.position(), core.position() + nbtLen);
        assertArrayEquals(eraNbt, coreNbt, "el NBT (incluidos Colors) debe llegar VERBATIM (sin cura)");
        CompoundTag parsed = NBTIO.read(coreNbt, LE, false);
        assertTrue(parsed.get("map_uuid") instanceof StringTag);
        assertEquals("77", ((StringTag) parsed.get("map_uuid")).data);
        assertArrayEquals(new byte[]{1, 2, 3, 4}, parsed.getByteArray("Colors"), "el resto del NBT se preserva");
    }

    private static int zigzagDecode(int raw) {
        return (raw >>> 1) ^ -(raw & 1);
    }

    // ------------------------------------------------------------------
    // 3. Premisa de la eliminacion: el nucleo v113 resuelve StringTag map_uuid NATIVAMENTE
    // ------------------------------------------------------------------

    @Test
    void nukkitMotResolvesEraStringTagNatively() throws Exception {
        // ItemMap reconstituido desde un slot de la era (map_uuid StringTag numerico):
        // Nukkit-MOT setNamedTag/setCompoundTag -> normalizeMapId lo vuelve LongTag por si mismo,
        // por lo que MapInfoRequestProcessor -> getMapId() ya no lanza ClassCastException.
        ItemMap map = new ItemMap();
        CompoundTag eraTag = new CompoundTag();
        eraTag.put("map_uuid", new StringTag("map_uuid", "31337"));
        eraTag.putByteArray("Colors", new byte[]{1, 2, 3, 4});
        map.setNamedTag(eraTag);
        assertEquals(31337L, map.getMapId(), "setNamedTag(StringTag) debe resolver el mapId sin CCE");

        // Mismo camino por bytes de wire (como llega el slot decodificado del cliente legado)
        ItemMap map2 = new ItemMap();
        map2.setCompoundTag(NBTIO.write(eraTag, LE, false));
        assertEquals(31337L, map2.getMapId(), "setCompoundTag(bytes con StringTag) debe resolver sin CCE");
        assertArrayEquals(new byte[]{1, 2, 3, 4}, map2.getNamedTag().getByteArray("Colors"),
                "la normalizacion del nucleo preserva el resto del NBT");
    }
}
