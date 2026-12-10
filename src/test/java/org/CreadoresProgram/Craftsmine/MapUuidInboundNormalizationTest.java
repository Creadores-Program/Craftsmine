package org.CreadoresProgram.Craftsmine;

import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;
import cn.nukkit.nbt.tag.CompoundTag;
import cn.nukkit.nbt.tag.LongTag;
import cn.nukkit.nbt.tag.StringTag;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

import org.CreadoresProgram.Craftsmine.protocol.LegacyNbtConverter;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Regresion del ClassCastException en MapInfoRequestPacket
 * ("An error occurred whilst handling MapInfoRequestPacket for <jugador>":
 * cn.nukkit.nbt.tag.StringTag cannot be cast to cn.nukkit.nbt.tag.NumberTag
 * at cn.nukkit.nbt.tag.CompoundTag.getLong(CompoundTag.java:304),
 * MapInfoRequestProcessor L36/L43/L53 -> ItemMap.getMapId L88).
 *
 * Causa raiz: asimetria de ida y vuelta en map_uuid. El outbound escribe el formato de la era
 * (StringTag, Nukkit-Retro ItemMap.java:36) hacia clientes 41-112, pero faltaba la inversa en los
 * slots inbound: el cliente legado devuelve el slot con StringTag, llegaba verbatim al nucleo v113,
 * el ItemMap vivo quedaba envenenado y getLong("map_uuid") hacia el cast invalido.
 *
 * Fix (Pieza A): LegacyStream.LegacySlot#normalizedForCanonical + LegacyNbtConverter#
 * normalizeMapUuidToLong aplican la misma regla que MySoft al decodificar slots < 130
 * (NetworkBinaryStream.php L339-340): StringTag numerico -> LongTag antes de llegar al nucleo.
 * Aplica en el cuello de botella writeSlot(113) (los 7 call sites inbound) y en los 2
 * traductores manuales 0.14 (MobEquipment/MobArmor) que copian NBT crudo.
 */
class MapUuidInboundNormalizationTest {

    private static final java.nio.ByteOrder LE = java.nio.ByteOrder.LITTLE_ENDIAN;

    // ------------------------------------------------------------------
    // Utilidades de wire 0.14.x (formato era: id ShortBE + count byte + meta ShortBE + NBT ShortLE)
    // ------------------------------------------------------------------

    /** Slot 0.14.x con NBT dado, tal como lo enviaria un cliente real de la era. */
    private byte[] wire014SlotWithNbt(int id, int count, int meta, byte[] nbt) {
        LegacyStream w = LegacyStream.writer(16 + nbt.length);
        w.writeShortBE(id);
        w.writeByte(count);
        w.writeShortBE(meta);
        w.writeShortLE(nbt.length);
        w.writeBytes(nbt);
        return w.toByteArray();
    }

    /** NBT little-endian raiz con un solo map_uuid StringTag, como lo devuelve un cliente 0.14.x. */
    private byte[] eraNbtWithStringMapUuid(long mapId, boolean withColors) throws Exception {
        CompoundTag tag = new CompoundTag();
        tag.put("map_uuid", new StringTag("map_uuid", Long.toString(mapId)));
        if (withColors) {
            tag.putByteArray("Colors", new byte[]{1, 2, 3, 4});
        }
        return cn.nukkit.nbt.NBTIO.write(tag, java.nio.ByteOrder.LITTLE_ENDIAN, false);
    }

    /** NBT v113 canonico: map_uuid LongTag. */
    private byte[] canonicalNbtWithLongMapUuid(long mapId) throws Exception {
        CompoundTag tag = new CompoundTag();
        tag.putLong("map_uuid", mapId);
        return cn.nukkit.nbt.NBTIO.write(tag, java.nio.ByteOrder.LITTLE_ENDIAN, false);
    }

    // ------------------------------------------------------------------
    // 1. La normalizacion pura (bytes -> bytes)
    // ------------------------------------------------------------------

    @Test
    void normalizeMapUuidToLongConvertsEraStringTag() throws Exception {
        byte[] era = eraNbtWithStringMapUuid(9999L, true);
        byte[] fixed = LegacyNbtConverter.normalizeMapUuidToLong(era);
        assertNotSame(era, fixed, "debe devolver nuevos bytes cuando normaliza");
        CompoundTag parsed = cn.nukkit.nbt.NBTIO.read(fixed, java.nio.ByteOrder.LITTLE_ENDIAN, false);
        assertTrue(parsed.get("map_uuid") instanceof LongTag, "map_uuid debe ser LongTag tras la cura");
        assertEquals(9999L, parsed.getLong("map_uuid"));
        assertArrayEquals(new byte[]{1, 2, 3, 4}, parsed.getByteArray("Colors"), "el resto del NBT se preserva");
    }

    @Test
    void normalizeMapUuidToLongIsIdempotentOnCanonical() throws Exception {
        byte[] canonical = canonicalNbtWithLongMapUuid(7L);
        assertSame(canonical, LegacyNbtConverter.normalizeMapUuidToLong(canonical),
                "NBT ya canonico debe devolver la misma referencia (sin re-serializar)");
        byte[] era = eraNbtWithStringMapUuid(9999L, false);
        byte[] fixedOnce = LegacyNbtConverter.normalizeMapUuidToLong(era);
        assertSame(fixedOnce, LegacyNbtConverter.normalizeMapUuidToLong(fixedOnce),
                "aplicar dos veces no debe cambiar nada");
    }

    @Test
    void normalizeMapUuidToLongLeavesNonNumericAndOtherTagsAlone() throws Exception {
        // StringTag no numerico: no es un map_uuid de la era valido, se deja intacto
        CompoundTag tag = new CompoundTag();
        tag.put("map_uuid", new StringTag("map_uuid", "not-a-number"));
        tag.putString("display", "Mi mapa");
        byte[] raw = cn.nukkit.nbt.NBTIO.write(tag, java.nio.ByteOrder.LITTLE_ENDIAN, false);
        assertSame(raw, LegacyNbtConverter.normalizeMapUuidToLong(raw));
        // NBT sin map_uuid en absoluto
        CompoundTag other = new CompoundTag();
        other.putString("display", "x");
        byte[] rawOther = cn.nukkit.nbt.NBTIO.write(other, java.nio.ByteOrder.LITTLE_ENDIAN, false);
        assertSame(rawOther, LegacyNbtConverter.normalizeMapUuidToLong(rawOther));
    }

    // ------------------------------------------------------------------
    // 2. Roundtrip del cuello de botella: slot inbound 41/84 -> writeSlot(113)
    // ------------------------------------------------------------------

    @Test
    void inboundSlotNormalizationAtWriteSlot113() throws Exception {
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
            assertNotNull(slot.nbt(), src.name());
            assertTrue(slot.nbt().length > 0, src.name());

            // writeSlot(113) debe normalizar el NBT del mapa (el NBT viaja LE plano tras aux)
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
            CompoundTag parsed = cn.nukkit.nbt.NBTIO.read(coreNbt, java.nio.ByteOrder.LITTLE_ENDIAN, false);
            assertTrue(parsed.get("map_uuid") instanceof LongTag, "map_uuid debe llegar al nucleo como LongTag (" + src.name() + ")");
            assertEquals(4242L, parsed.getLong("map_uuid"), src.name());
        }
    }

    private static int zigzagDecode(int raw) {
        return (raw >>> 1) ^ -(raw & 1);
    }

    // ------------------------------------------------------------------
    // 3. Roundtrip completo por PacketTranslator (MobEquipment y ContainerSetSlot)
    // ------------------------------------------------------------------

    @Test
    void mobEquipmentInbound014CuresMapUuid() throws Exception {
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
        // Slot 113: eid VarLong(no-zigzag? ver writeEntityRuntimeId) + id zigzag + aux zigzag + ShortLE nbtLen + NBT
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
        CompoundTag parsed = cn.nukkit.nbt.NBTIO.read(coreNbt, java.nio.ByteOrder.LITTLE_ENDIAN, false);
        assertTrue(parsed.get("map_uuid") instanceof LongTag);
        assertEquals(31337L, parsed.getLong("map_uuid"));
    }

    @Test
    void containerSetSlotInbound81CuresMapUuid() throws Exception {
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
        CompoundTag parsed = cn.nukkit.nbt.NBTIO.read(coreNbt, java.nio.ByteOrder.LITTLE_ENDIAN, false);
        assertTrue(parsed.get("map_uuid") instanceof LongTag);
        assertEquals(77L, parsed.getLong("map_uuid"));
    }

    // ------------------------------------------------------------------
    // 4. La curacion en vivo (Pieza B) sobre el objeto VIVO del servidor
    // ------------------------------------------------------------------

    @Test
    void liveCureOnServerObjectSemantics() {
        // El tag vivo de un ItemMap envenenado tal como queda en el servidor:
        // getNamedTag() devuelve referencia viva; la cura debe reemplazar en el mismo objeto.
        CompoundTag liveTag = new CompoundTag();
        liveTag.put("map_uuid", new StringTag("map_uuid", "555"));
        liveTag.putByteArray("Colors", new byte[]{9, 9});

        // Simula ItemMap.getMapId() del nucleo v113: getLong sobre StringTag -> CCE sin cura
        assertThrows(ClassCastException.class, () -> liveTag.getLong("map_uuid"),
                "getLong sobre StringTag debe lanzar CCE (reproduce el bug)");

        // La cura de la Pieza B in-line (mismo codigo que CraftsmineListener.cureMapItem)
        cn.nukkit.nbt.tag.StringTag mapUuidStr = (cn.nukkit.nbt.tag.StringTag) liveTag.get("map_uuid");
        long value = Long.parseLong(mapUuidStr.data.trim());
        liveTag.remove("map_uuid");
        liveTag.put("map_uuid", new LongTag("map_uuid", value));

        // Tras la cura, la llamada exacta del nucleo ya no explota
        assertEquals(555L, liveTag.getLong("map_uuid"));
        assertArrayEquals(new byte[]{9, 9}, liveTag.getByteArray("Colors"));
    }
}
