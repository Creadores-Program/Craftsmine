import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;
import org.CreadoresProgram.Craftsmine.protocol.LegacyContentMapper;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Regresion de metadata de dormir (fix/bed): la posicion de cama v113 llega como
 * 3 x putVarInt ZIGZAG (Nukkit-MOT Binary.writeMetadata, Binary.java:243-248;
 * VarInt.writeVarInt zigzag, VarInt.java:174-176), NO como (varint x, byte y, varint z).
 * Cubre:
 * - 0.15.x (80-84): al dormir, la cama no debe duplicarse en Y ni desincronizar el dump.
 * - 0.14.x (41-70): terceros dormidos byte-exactos; despertar sintetiza (0,0,0) sin perder
 *   los defaults obligatorios de Nukkit-Retro (writeLegacyMetadata, Binary.java:136-171);
 *   los dumps de mobs NUNCA reciben la key 17.
 */
class SleepMetadataOutboundTest {

    private static final int[] P014 = {41, 45, 46, 60, 70};

    private static byte[] buildV113SleepSetEntityData(long eid, boolean sleeping, boolean withBedPos) {
        // SetEntityDataPacket v113 real: pid 0x27 + UVarInt(eid) (putEntityUniqueId ->
        // putUnsignedVarInt, SetEntityDataPacket.java:38-39) + metadata estilo Binary.writeMetadata.
        // Dump tipo AddPlayer de jugador dormido: DATA_FLAGS + DATA_PLAYER_FLAGS + cama + lead.
        LegacyStream w = LegacyStream.writer(48);
        w.writeByte(ProtocolInfo_v113.SET_ENTITY_DATA_PACKET & 0xFF);
        w.writeUnsignedVarInt((int) eid);
        w.writeUnsignedVarInt(withBedPos ? 4 : 1);
        if (withBedPos) {
            w.writeUnsignedVarInt(0);  // DATA_FLAGS (Entity.java:90)
            w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_LONG);
            w.writeVarLong(0L);
        }
        w.writeUnsignedVarInt(26);  // DATA_PLAYER_FLAGS (EntityHuman.java:31)
        w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_BYTE);
        w.writeByte(sleeping ? 1 : 0);
        if (withBedPos) {
            w.writeUnsignedVarInt(28);  // DATA_PLAYER_BED_POSITION (Entity.java:121)
            w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_POS);
            w.writeVarInt(320);         // x
            w.writeVarInt(68);          // y: zigzag 136 -> 0x88 0x01 (2 bytes)
            w.writeVarInt(-140);        // z
            w.writeUnsignedVarInt(38);  // DATA_LEAD_HOLDER_EID wire (37+1, Binary.java:160-161)
            w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_LONG);
            w.writeVarLong(-1L);
        }
        return w.toByteArray();
    }

    @Test
    void translatesSleepBedPositionExactFor015WithoutDoublingOrDesync() {
        // Bug de la posicion al dormir en 80-84: el lector legado leia y con readByte sobre un
        // varint zigzag de 2 bytes (y=68 -> 0x88 0x01): y decodificaba como 136 (el doble,
        // "hacia arriba") y el byte 0x01 residual desincronizaba el resto del dump (key 38
        // leadHolder perdido o convertido en basura: posicion "lejos/desfasada/tronchada").
        // Salida esperada (Nukkit-Retro/Multiversion-014 p70+p84 Binary.writeMetadata):
        // (BYTE << 5) | 16 = 0x10 + flags, (POS << 5) | 17 = 0xD1 + 3 x LInt,
        // (LONG << 5) | 23 = 0xF7 + LLong, terminador 0x7F.
        cn.nukkit.utils.BinaryStream v113 = new cn.nukkit.utils.BinaryStream();
        v113.putByte((byte) (ProtocolInfo_v113.SET_ENTITY_DATA_PACKET & 0xFF));
        v113.putUnsignedVarInt(7L);   // eid de un tercer jugador
        v113.putUnsignedVarInt(3);
        v113.putUnsignedVarInt(26);   // DATA_PLAYER_FLAGS
        v113.putUnsignedVarInt(LegacyContentMapper.DATA_TYPE_BYTE);
        v113.putByte((byte) 1);       // DATA_PLAYER_FLAG_SLEEP (bit 1)
        v113.putUnsignedVarInt(28);   // DATA_PLAYER_BED_POSITION
        v113.putUnsignedVarInt(LegacyContentMapper.DATA_TYPE_POS);
        v113.putVarInt(320);          // x
        v113.putVarInt(68);           // y (2 bytes zigzag: 136 -> 0x88 0x01)
        v113.putVarInt(-140);         // z
        v113.putUnsignedVarInt(38);   // DATA_LEAD_HOLDER_EID wire
        v113.putUnsignedVarInt(LegacyContentMapper.DATA_TYPE_LONG);
        v113.putVarLong(-1L);

        for (LegacyProtocol dst : new LegacyProtocol[]{LegacyProtocol.PROTOCOL_81, LegacyProtocol.PROTOCOL_84}) {
            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(v113.getBuffer(), dst, false);
            assertFalse(out.suppress());
            LegacyStream r = LegacyStream.reader(out.legacyPacket());
            assertEquals(0x22, r.readByte());    // SET_ENTITY_DATA_PACKET 0.15.x
            assertEquals(7L, r.readLongBE());
            assertEquals(0x10, r.readByte());    // (BYTE << 5) | 16
            assertEquals(1, r.readByte());      // bit 1 = SLEEP
            assertEquals(0xD1, r.readByte());    // (POS << 5) | 17
            assertEquals(320, r.readIntLE());    // x intacto
            assertEquals(68, r.readIntLE());     // y SIN duplicar (no 136)
            assertEquals(-140, r.readIntLE());   // z intacto
            assertEquals(0xF7, r.readByte());    // (LONG << 5) | 23: leadHolder tras la cama (sin desync)
            assertEquals(-1L, r.readLongLE());
            assertEquals(0x7F, r.readByte());     // terminador
            assertEquals(0, r.remaining());      // ni bytes de mas ni de menos
        }
    }

    @Test
    void test014ThirdPartySleeperBedPositionAndDefaultsStayByteExact() {
        // Bug de terceros en 41-70: la cama del dormido llegaba con y duplicada y el resto del
        // dump desincronizado, ubicando al jugador en otra posicion ("desfasada/tronchada").
        // Formato esperado (Nukkit-Retro Binary.writeLegacyMetadata, Binary.java:136-171):
        // keys 0,3,4,15 (flags y derivadas), 16 (flags jugador), 17 (cama 3 x LInt),
        // defaults 1 (air=300), 2 (nametag=""), 23 (leadHolder=-1), 24 (lead=0) + 0x7F.
        for (int proto : P014) {
            LegacyProtocol target = LegacyProtocol.resolve(proto);
            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                    buildV113SleepSetEntityData(7L, true, true), target, true, null, null);
            assertFalse(out.suppress());
            LegacyStream r = LegacyStream.reader(out.legacyPacket());
            assertEquals(0xAD, r.readByte());   // SET_ENTITY_DATA_PACKET 0.14.x
            assertEquals(7L, r.readLongBE());    // tercer jugador: eid real sin remapeo
            assertEquals(0x00, r.readByte());   // (BYTE << 5) | 0 flags
            assertEquals(0x00, r.readByte());
            assertEquals(0x03, r.readByte());   // SHOW_NAMETAG derivado de flags
            assertEquals(0x00, r.readByte());
            assertEquals(0x04, r.readByte());   // SILENT derivado
            assertEquals(0x00, r.readByte());
            assertEquals(0x0F, r.readByte());   // NO_AI derivado
            assertEquals(0x00, r.readByte());
            assertEquals(0x10, r.readByte());   // (BYTE << 5) | 16 player flags
            assertEquals(0x01, r.readByte());   // bit 1 = SLEEP
            assertEquals(0xD1, r.readByte());   // (POS << 5) | 17 cama
            assertEquals(320, r.readIntLE());
            assertEquals(68, r.readIntLE());    // y SIN duplicar
            assertEquals(-140, r.readIntLE());
            assertEquals(0x21, r.readByte());   // (SHORT << 5) | 1 default air=300
            assertEquals(300, r.readSignedShortLE());
            assertEquals(0x82, r.readByte());   // (STRING << 5) | 2 default nametag=""
            assertEquals(0, r.readShortLE());
            assertEquals(0xF7, r.readByte());   // (LONG << 5) | 23 leadHolder
            assertEquals(-1L, r.readLongLE());
            assertEquals(0x18, r.readByte());   // (BYTE << 5) | 24 lead
            assertEquals(0x00, r.readByte());
            assertEquals(0x7F, r.readByte());   // terminador
            assertEquals(0, r.remaining());
        }
    }

    @Test
    void test014WakeUpDeltaClearsBedPositionAndKeepsMandatoryDefaults() {
        // Al despertar, Nukkit-MOT elimina DATA_PLAYER_BED_POSITION (Player.java:2241) y envia
        // solo el delta de DATA_PLAYER_FLAGS sin el bit sleep (count=1), mientras Nukkit-Retro
        // envia explicitamente key 17 = (0,0,0) (Player.stopSleep, Player.java:1117-1118) MAS
        // las keys obligatorias de writeLegacyMetadata en cada paquete (Binary.java:142-143,
        // 165-167). El gating por "count >= 4" sintetizaba la cama pero SUPRIMIA air/nametag/
        // leadHolder/lead en los deltas: debe sintetizarse (0,0,0) SIN perder los defaults.
        for (int proto : P014) {
            LegacyProtocol target = LegacyProtocol.resolve(proto);
            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                    buildV113SleepSetEntityData(7L, false, false), target, true, null, null);
            assertFalse(out.suppress());
            LegacyStream r = LegacyStream.reader(out.legacyPacket());
            assertEquals(0xAD, r.readByte());
            assertEquals(7L, r.readLongBE());
            assertEquals(0x10, r.readByte());   // player flags
            assertEquals(0x00, r.readByte());   // bit sleep LIMPIO
            assertEquals(0x21, r.readByte());   // default air=300 PRESENTE en el delta
            assertEquals(300, r.readSignedShortLE());
            assertEquals(0x82, r.readByte());   // default nametag=""
            assertEquals(0, r.readShortLE());
            assertEquals(0xD1, r.readByte());   // cama sintetizada (0,0,0)
            assertEquals(0, r.readIntLE());
            assertEquals(0, r.readIntLE());
            assertEquals(0, r.readIntLE());
            assertEquals(0xF7, r.readByte());   // leadHolder=-1
            assertEquals(-1L, r.readLongLE());
            assertEquals(0x18, r.readByte());   // lead=0
            assertEquals(0x00, r.readByte());
            assertEquals(0x7F, r.readByte());
            assertEquals(0, r.remaining());
        }
    }

    @Test
    void test014MobFullDumpKeepsDefaultsButNeverGetsBedPositionKey() {
        // Nukkit-Retro NUNCA escribe key 17 para entidades que no son jugadores (solo EntityHuman
        // lleva DATA_PLAYER_BED_POSITION en su mapa, EntityHuman.java:89): un dump completo de
        // mob (count=4) NO debe recibir una cama (0,0,0) sintetizada, pero SI los defaults
        // obligatorios de writeLegacyMetadata (air/nametag/leadHolder/lead).
        LegacyStream w = LegacyStream.writer(48);
        w.writeByte(ProtocolInfo_v113.SET_ENTITY_DATA_PACKET & 0xFF);
        w.writeUnsignedVarInt(42);
        w.writeUnsignedVarInt(4);
        w.writeUnsignedVarInt(0);  // DATA_FLAGS
        w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_LONG);
        w.writeVarLong(0L);
        w.writeUnsignedVarInt(4);  // DATA_NAMETAG (Entity.java:96)
        w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_STRING);
        byte[] tag = "Zombie".getBytes(StandardCharsets.UTF_8);
        w.writeUnsignedVarInt(tag.length);
        w.writeBytes(tag);
        w.writeUnsignedVarInt(7);  // DATA_AIR
        w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_SHORT);
        w.writeShortLE(300);      // putLShort (Binary.writeMetadata DATA_TYPE_SHORT)
        w.writeUnsignedVarInt(38); // DATA_LEAD_HOLDER_EID wire
        w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_LONG);
        w.writeVarLong(-1L);

        PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                w.toByteArray(), LegacyProtocol.PROTOCOL_70, true, null, null);
        assertFalse(out.suppress());
        LegacyStream r = LegacyStream.reader(out.legacyPacket());
        assertEquals(0xAD, r.readByte());
        assertEquals(42L, r.readLongBE());
        assertEquals(0x00, r.readByte());   // flags
        assertEquals(0x00, r.readByte());
        assertEquals(0x03, r.readByte());   // show nametag
        assertEquals(0x00, r.readByte());
        assertEquals(0x04, r.readByte());   // silent
        assertEquals(0x00, r.readByte());
        assertEquals(0x0F, r.readByte());   // no ai
        assertEquals(0x00, r.readByte());
        assertEquals(0x82, r.readByte());   // nametag "Zombie"
        assertEquals(6, r.readShortLE());
        assertEquals("Zombie", new String(r.readBytes(6), StandardCharsets.UTF_8));
        assertEquals(0x21, r.readByte());   // air 300 explicito
        assertEquals(300, r.readSignedShortLE());
        assertEquals(0xF7, r.readByte());   // leadHolder
        assertEquals(-1L, r.readLongLE());
        assertEquals(0x18, r.readByte());  // lead
        assertEquals(0x00, r.readByte());
        assertEquals(0x7F, r.readByte());
        assertEquals(0, r.remaining());
    }
}
