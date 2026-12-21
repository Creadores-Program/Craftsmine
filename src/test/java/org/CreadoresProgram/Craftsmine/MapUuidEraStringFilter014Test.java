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

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regresion del filtro de era 41-70: el map_uuid de un slot de mapa (id 358) que viaja hacia la
 * familia V0_14 (protocolos 41-70) DEBE llegar como StringTag decimal.
 *
 * Evidencia del binario real del cliente (libminecraftpe014.so, MCPE 0.14.3):
 * MapItem::getMapId @ 0x0051DA21 = atol(getString("map_uuid")) — busqueda del tag por NOMBRE y
 * parseo decimal base 10 (bucle mul 0xA visible en 0x0051DA9C-0x0051DAB4); ante LongTag el
 * lookup por nombre falla y el id del mapa se resuelve a -1 → el ciclo
 * MapInfoRequest/ClientboundMapItemData del flujo de SUPERVIVENCIA (el unico donde el item
 * lleva map_uuid; la lista creativa de la era viaja desnuda) queda roto.
 *
 * Contrato del filtro (cuello de botella writeSlot + codificador manual 0.14 de
 * MobEquipment/MobArmor): map_uuid LongTag -> StringTag decimal para 41-70, VERBATIM si ya es
 * StringTag de la era, y SIN tocar el NBT de otros rangos (80-112 se rige por
 * sanitizeItemNbt y 113 por el nucleo canonico). Inbound, PacketTranslator normaliza el
 * StringTag de la era a LongTag solo para 41-70 antes de writeSlot(113) (ver
 * MapSurvival014RegressionTest); writeSlot(113) en si no reescribe NBT.
 */
class MapUuidEraStringFilter014Test {

    private static final ByteOrder LE = ByteOrder.LITTLE_ENDIAN;

    /** NBT little-endian con map_uuid LongTag (formato interno del nucleo v113). */
    private byte[] coreNbtWithLongMapUuid(long mapId) throws Exception {
        CompoundTag tag = new CompoundTag();
        tag.putLong("map_uuid", mapId);
        tag.putByteArray("Colors", new byte[]{9, 8, 7});
        return NBTIO.write(tag, LE, false);
    }

    /** NBT little-endian con map_uuid StringTag decimal (formato de la era 0.14.x). */
    private byte[] eraNbtWithStringMapUuid(String mapId) throws Exception {
        CompoundTag tag = new CompoundTag();
        tag.put("map_uuid", new StringTag("map_uuid", mapId));
        return NBTIO.write(tag, LE, false);
    }

    // ------------------------------------------------------------------
    // 1. Cuello de botella: writeSlot(familia 41-70) convierte LongTag -> StringTag
    // ------------------------------------------------------------------

    @Test
    void writeSlot014FamilyConvertsLongTagToEraStringTag() throws Exception {
        for (LegacyProtocol dst : new LegacyProtocol[]{LegacyProtocol.PROTOCOL_41, LegacyProtocol.PROTOCOL_60,
                LegacyProtocol.PROTOCOL_70}) {
            byte[] coreNbt = coreNbtWithLongMapUuid(4242L);
            LegacyStream out = LegacyStream.writer(48);
            out.writeSlot(dst, new LegacyStream.LegacySlot(358, 0, 1, coreNbt, new String[0], new String[0]));

            LegacyStream in = LegacyStream.reader(out.toByteArray());
            LegacyStream.LegacySlot wire = in.readSlot(dst);
            assertEquals(358, wire.id(), dst.name());

            CompoundTag parsed = NBTIO.read(wire.nbt(), LE, false);
            assertTrue(parsed.get("map_uuid") instanceof StringTag,
                    "map_uuid debe llegar como StringTag de la era (" + dst.name() + ")");
            assertEquals("4242", ((StringTag) parsed.get("map_uuid")).data, dst.name());
            assertArrayEquals(new byte[]{9, 8, 7}, parsed.getByteArray("Colors"),
                    "el resto del NBT se preserva (" + dst.name() + ")");
        }
    }

    @Test
    void writeSlot014FamilyPassesEraStringTagVerbatim() throws Exception {
        for (LegacyProtocol dst : new LegacyProtocol[]{LegacyProtocol.PROTOCOL_41, LegacyProtocol.PROTOCOL_60,
                LegacyProtocol.PROTOCOL_70}) {
            byte[] eraNbt = eraNbtWithStringMapUuid("4242");
            LegacyStream out = LegacyStream.writer(48);
            out.writeSlot(dst, new LegacyStream.LegacySlot(358, 0, 1, eraNbt, new String[0], new String[0]));

            LegacyStream in = LegacyStream.reader(out.toByteArray());
            LegacyStream.LegacySlot wire = in.readSlot(dst);
            assertArrayEquals(eraNbt, wire.nbt(),
                    "StringTag de la ya debe viajar VERBATIM, sin re-serializar (" + dst.name() + ")");
        }
    }

    @Test
    void writeSlotOutside014FamilyLeavesLongTagUntouched() throws Exception {
        // 80-112 y 113: el filtro nuevo NO toca el NBT (rango exclusivo 41-70 del pedido)
        for (LegacyProtocol dst : new LegacyProtocol[]{LegacyProtocol.PROTOCOL_84, LegacyProtocol.PROTOCOL_90,
                LegacyProtocol.PROTOCOL_112, LegacyProtocol.PROTOCOL_113}) {
            byte[] coreNbt = coreNbtWithLongMapUuid(7L);
            LegacyStream out = LegacyStream.writer(48);
            out.writeSlot(dst, new LegacyStream.LegacySlot(358, 0, 1, coreNbt, new String[0], new String[0]));

            LegacyStream in = LegacyStream.reader(out.toByteArray());
            LegacyStream.LegacySlot wire = in.readSlot(dst);
            assertArrayEquals(coreNbt, wire.nbt(),
                    "fuera de la familia 0.14 el NBT viaja VERBATIM (" + dst.name() + ")");
            CompoundTag parsed = NBTIO.read(wire.nbt(), LE, false);
            assertTrue(parsed.get("map_uuid") instanceof LongTag,
                    "LongTag se conserva fuera de 41-70 (" + dst.name() + ")");
        }
    }

    // ------------------------------------------------------------------
    // 2. Codificador manual 0.14: MobEquipment/MobArmor outbound hacia 41-70
    // ------------------------------------------------------------------

    @Test
    void mobEquipment014OutboundCarriesEraStringTag() throws Exception {
        byte[] coreNbt = coreNbtWithLongMapUuid(31337L);
        LegacyStream w = LegacyStream.writer(64);
        w.writeByte(ProtocolInfo_v113.MOB_EQUIPMENT_PACKET & 0xFF);
        w.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 1L);
        w.writeSlot(LegacyProtocol.PROTOCOL_113,
                new LegacyStream.LegacySlot(358, 0, 1, coreNbt, new String[0], new String[0]));
        w.writeByte(0); // invSlot
        w.writeByte(0); // hotbarSlot
        w.writeByte(0); // windowId (>=90)

        PacketTranslator.OutboundResult res =
                PacketTranslator.translateOutbound(w.toByteArray(), LegacyProtocol.PROTOCOL_41, true);
        assertFalse(res.suppress());
        assertNotNull(res.legacyPacket());

        LegacyStream in = LegacyStream.reader(res.legacyPacket());
        in.readByte(); // pid legado
        long eid = in.readLongBE();
        assertEquals(1L, eid);
        LegacyStream.LegacySlot wire = in.readSlot(LegacyProtocol.PROTOCOL_41);
        assertEquals(358, wire.id());
        CompoundTag parsed = NBTIO.read(wire.nbt(), LE, false);
        assertTrue(parsed.get("map_uuid") instanceof StringTag,
                "MobEquipment 0.14 hacia 41-70 debe llevar map_uuid StringTag decimal");
        assertEquals("31337", ((StringTag) parsed.get("map_uuid")).data);
        assertEquals(2, in.remaining(), "invSlot + hotbarSlot cierran el paquete 0.14");
    }

    @Test
    void mobArmor014OutboundCarriesEraStringTag() throws Exception {
        byte[] coreNbt = coreNbtWithLongMapUuid(99L);
        LegacyStream w = LegacyStream.writer(96);
        w.writeByte(ProtocolInfo_v113.MOB_ARMOR_EQUIPMENT_PACKET & 0xFF);
        w.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 1L);
        w.writeSlot(LegacyProtocol.PROTOCOL_113,
                new LegacyStream.LegacySlot(358, 0, 1, coreNbt, new String[0], new String[0]));
        for (int i = 0; i < 3; i++) {
            w.writeSlot(LegacyProtocol.PROTOCOL_113, LegacyStream.LegacySlot.AIR);
        }

        PacketTranslator.OutboundResult res =
                PacketTranslator.translateOutbound(w.toByteArray(), LegacyProtocol.PROTOCOL_70, true);
        assertFalse(res.suppress());
        assertNotNull(res.legacyPacket());

        LegacyStream in = LegacyStream.reader(res.legacyPacket());
        in.readByte(); // pid legado
        long eid = in.readLongBE();
        assertEquals(1L, eid);
        LegacyStream.LegacySlot first = in.readSlot(LegacyProtocol.PROTOCOL_70);
        assertEquals(358, first.id());
        CompoundTag parsed = NBTIO.read(first.nbt(), LE, false);
        assertTrue(parsed.get("map_uuid") instanceof StringTag,
                "MobArmor 0.14 hacia 41-70 debe llevar map_uuid StringTag decimal");
        assertEquals("99", ((StringTag) parsed.get("map_uuid")).data);
        // los 3 slots AIR restantes del formato 0.14
        for (int i = 0; i < 3; i++) {
            LegacyStream.LegacySlot air = in.readSlot(LegacyProtocol.PROTOCOL_70);
            assertTrue(air.id() <= 0);
        }
        assertEquals(0, in.remaining());
    }
}
