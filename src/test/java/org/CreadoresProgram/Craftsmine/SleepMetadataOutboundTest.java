package org.CreadoresProgram.Craftsmine;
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
 * DATA_PLAYER_FLAG_SLEEP = 1 => BIT 1 (pf=2), NO bit 0 (Nukkit-Retro EntityHuman.java:23-24,
 * Nukkit-MOT EntityHuman.java:28, MySoft Entity.php:160, Multiversion-014 Entity.php:52-53:
 * setDataFlag hace flags ^= 1 << id => pf=2 al dormir).
 *
 * Nukkit-MOT difunde DELTAS de metadata al dormir (Entity.setDataProperty, Entity.java:3509-3523):
 * al tocar la cama llegan DOS paquetes: solo key 29 (cama) y luego solo key 27 (pf=2 bit sleep)
 * (Nukkit-MOT 45b4120: protocol 113 desplaza las keys >=24 en +1).
 * Cubre:
 * - Dormir (delta solo key 27, pf=2): 0.14 NO debe sintetizar cama (0,0,0) junto al bit de
 *   dormir (bug de fix/bed: crash 0.14 al tocar la cama y terceros dormidos en (0,0,0)).
 * - Despertar (delta solo key 27, pf=0): se sintetiza key 17 = (0,0,0) para 0.14 Y 0.15
 *   (Nukkit-Retro stopSleep Player.java:1117-1118 + writeLegacyMetadata Binary.java:136-171
 *   compartido por 0.14/0.15; MySoft Player.php:1586 + NetworkBinaryStream.php:949-955).
 * - 0.15.x (80-84): la cama no debe duplicarse en Y ni desincronizar el dump.
 * - 0.14.x (41-70): terceros dormidos byte-exactos; los dumps de mobs NUNCA reciben la key 17.
 * - Nametag PRESERVADO en deltas 0.14.x: NUNCA sintetizar nametag="" cuando el dump no trae la
 *   key 4 (los dumps completos de Nukkit-MOT SIEMPRE la incluyen, Entity.java:480-487). Los
 *   deltas (efectos -> keys 8/9, Entity.java:1202-1213) borraban el nametag del cliente
 *   (Nukkit-Retro escribe el nametag ACTUAL del mapa en cada dump, Binary.java:143; el proxy
 *   Multiversion-014 p70 Binary.php:55-64 escribe solo las keys presentes).
 */
class SleepMetadataOutboundTest {

    private static final int[] P014 = {41, 45, 46, 60, 70};
    private static final int[] P015 = {81, 82, 84};

    private static byte[] buildV113SleepSetEntityData(long eid, boolean sleeping, boolean withBedPos) {
        // SetEntityDataPacket v113 real: pid 0x27 + eid con putEntityRuntimeId ->
        // putUnsignedVarLong (post commit 98a0c7f, SetEntityDataPacket.java:38) + metadata estilo
        // Binary.writeMetadata. Dump tipo AddPlayer de jugador dormido: DATA_FLAGS + DATA_PLAYER_FLAGS + cama + lead.
        LegacyStream w = LegacyStream.writer(48);
        w.writeByte(ProtocolInfo_v113.SET_ENTITY_DATA_PACKET & 0xFF);
        w.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, eid);
        w.writeUnsignedVarInt(withBedPos ? 4 : 1);
        if (withBedPos) {
            w.writeUnsignedVarInt(0);  // DATA_FLAGS (Entity.java:90)
            w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_LONG);
            w.writeVarLong(0L);
        }
        w.writeUnsignedVarInt(27);  // DATA_PLAYER_FLAGS wire v113 (26+1, Nukkit-MOT 45b4120)
        w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_BYTE);
        w.writeByte(sleeping ? 2 : 0); // BIT 1 = DATA_PLAYER_FLAG_SLEEP => pf=2 (EntityHuman.java:28)
        if (withBedPos) {
            w.writeUnsignedVarInt(29);  // DATA_PLAYER_BED_POSITION wire v113 (28+1, Nukkit-MOT 45b4120)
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

    /** Delta #2 real de Nukkit-MOT al dormir: SOLO key 27 con el bit sleep (pf=2). */
    private static byte[] buildV113SleepFlagDelta(long eid) {
        LegacyStream w = LegacyStream.writer(16);
        w.writeByte(ProtocolInfo_v113.SET_ENTITY_DATA_PACKET & 0xFF);
        w.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, eid);
        w.writeUnsignedVarInt(1);  // delta: solo la key cambiada (Entity.java:3515-3523)
        w.writeUnsignedVarInt(27);
        w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_BYTE);
        w.writeByte(2);            // bit 1 = SLEEP => pf=2
        return w.toByteArray();
    }

    /** Delta #1 real de Nukkit-MOT al tocar la cama: SOLO key 29 (posicion de cama). */
    private static byte[] buildV113BedPosDelta(long eid) {
        LegacyStream w = LegacyStream.writer(24);
        w.writeByte(ProtocolInfo_v113.SET_ENTITY_DATA_PACKET & 0xFF);
        w.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, eid);
        w.writeUnsignedVarInt(1);
        w.writeUnsignedVarInt(29);
        w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_POS);
        w.writeVarInt(320);
        w.writeVarInt(68);
        w.writeVarInt(-140);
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
        v113.putUnsignedVarInt(7L);   // eid de un tercer jugador (byte identico a putUnsignedVarLong para 7 < 128)
        v113.putUnsignedVarInt(3);
        v113.putUnsignedVarInt(27);   // DATA_PLAYER_FLAGS wire v113 (Nukkit-MOT 45b4120)
        v113.putUnsignedVarInt(LegacyContentMapper.DATA_TYPE_BYTE);
        v113.putByte((byte) 2);       // BIT 1 = DATA_PLAYER_FLAG_SLEEP (EntityHuman.java:28)
        v113.putUnsignedVarInt(29);   // DATA_PLAYER_BED_POSITION wire v113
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
            assertEquals(2, r.readByte());      // bit 1 = SLEEP (pf=2)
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
    void sleepStartDeltaMustNotSynthesizeZeroBedFor014Or015() {
        // REGRESION DEL CRASH 0.14 (fix/bed): al tocar la cama, Nukkit-MOT difunde la key 27
        // sola (delta) con pf=2 (bit 1 = sleep). El bit mal leido (pf & 1 en vez de pf & 2)
        // hacia sleepFlagActive=false AL DORMIR y sintetizaba key 17 = (0,0,0) junto al bit
        // de dormir: el cliente 0.14 metia al jugador (propio y de terceros) en una cama en
        // (0,0,0) => crash al tocar la cama y "posicion de dormir de otros jugadores" mal.
        // Ningun protocolo pre90 debe recibir cama (0,0,0) cuando el bit de dormir esta ACTIVO.
        for (int proto : P014) {
            LegacyProtocol target = LegacyProtocol.resolve(proto);
            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                    buildV113SleepFlagDelta(7L), target, true, null);
            assertFalse(out.suppress());
            LegacyStream r = LegacyStream.reader(out.legacyPacket());
            assertEquals(0xAD, r.readByte());
            assertEquals(7L, r.readLongBE());
            assertEquals(0x10, r.readByte());   // (BYTE << 5) | 16 player flags
            assertEquals(0x02, r.readByte());  // bit 1 = SLEEP activo
            assertEquals(0x21, r.readByte());   // default air=300
            assertEquals(300, r.readSignedShortLE());
            // SIN default nametag="": el delta de dormir no debe borrar el nametag del cliente
            // 0.14.x (bug: al actualizar metadata/efectos desaparecian los nametags).
            assertEquals(0xF7, r.readByte());   // leadHolder=-1
            assertEquals(-1L, r.readLongLE());
            assertEquals(0x18, r.readByte());   // lead=0
            assertEquals(0x00, r.readByte());
            assertEquals(0x7F, r.readByte());   // terminador: SIN cama (0,0,0) sintetizada
            assertEquals(0, r.remaining());
        }
        for (int proto : P015) {
            LegacyProtocol target = LegacyProtocol.resolve(proto);
            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                    buildV113SleepFlagDelta(7L), target, true, null);
            assertFalse(out.suppress());
            LegacyStream r = LegacyStream.reader(out.legacyPacket());
            assertEquals(0x22, r.readByte());
            assertEquals(7L, r.readLongBE());
            assertEquals(0x10, r.readByte());   // player flags
            assertEquals(0x02, r.readByte());  // bit 1 = SLEEP
            assertEquals(0x7F, r.readByte());   // terminador inmediato: nada mas
            assertEquals(0, r.remaining());
        }
    }

    @Test
    void bedPosDeltaTranslatesRealBedFor014And015() {
        // Delta #1 al tocar la cama: solo key 29. 0.14 recibe la cama REAL + defaults (SIN nametag
        // default: el delta no trae la key 4 y escribir "" borraria el nametag del cliente),
        // 0.15 solo la cama real. Ninguno recibe (0,0,0).
        for (int proto : P014) {
            LegacyProtocol target = LegacyProtocol.resolve(proto);
            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                    buildV113BedPosDelta(7L), target, true, null);
            assertFalse(out.suppress());
            LegacyStream r = LegacyStream.reader(out.legacyPacket());
            assertEquals(0xAD, r.readByte());
            assertEquals(7L, r.readLongBE());
            assertEquals(0xD1, r.readByte());   // cama real
            assertEquals(320, r.readIntLE());
            assertEquals(68, r.readIntLE());
            assertEquals(-140, r.readIntLE());
            assertEquals(0x21, r.readByte());   // default air
            assertEquals(300, r.readSignedShortLE());
            assertEquals(0xF7, r.readByte());
            assertEquals(-1L, r.readLongLE());
            assertEquals(0x18, r.readByte());
            assertEquals(0x00, r.readByte());
            assertEquals(0x7F, r.readByte());
            assertEquals(0, r.remaining());
        }
        for (int proto : P015) {
            LegacyProtocol target = LegacyProtocol.resolve(proto);
            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                    buildV113BedPosDelta(7L), target, true, null);
            assertFalse(out.suppress());
            LegacyStream r = LegacyStream.reader(out.legacyPacket());
            assertEquals(0x22, r.readByte());
            assertEquals(7L, r.readLongBE());
            assertEquals(0xD1, r.readByte());
            assertEquals(320, r.readIntLE());
            assertEquals(68, r.readIntLE());
            assertEquals(-140, r.readIntLE());
            assertEquals(0x7F, r.readByte());
            assertEquals(0, r.remaining());
        }
    }

    @Test
    void test014ThirdPartySleeperBedPositionAndDefaultsStayByteExact() {
        // Bug de terceros en 41-70: la cama del dormido llegaba con y duplicada y el resto del
        // dump desincronizado, ubicando al jugador en otra posicion ("desfasada/tronchada").
        // Formato esperado (Nukkit-Retro Binary.writeLegacyMetadata, Binary.java:136-171):
        // keys 0,3,4,15 (flags y derivadas), 16 (flags jugador), 17 (cama 3 x LInt),
        // defaults 1 (air=300), 23 (leadHolder=-1), 24 (lead=0) + 0x7F. SIN key 2: el dump
        // no trae DATA_NAMETAG (key 4) y el nametag default borraria el ya renderizado.
        for (int proto : P014) {
            LegacyProtocol target = LegacyProtocol.resolve(proto);
            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                    buildV113SleepSetEntityData(7L, true, true), target, true, null);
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
            assertEquals(0x02, r.readByte());   // bit 1 = SLEEP (pf=2)
            assertEquals(0xD1, r.readByte());   // (POS << 5) | 17 cama
            assertEquals(320, r.readIntLE());
            assertEquals(68, r.readIntLE());    // y SIN duplicar
            assertEquals(-140, r.readIntLE());
            assertEquals(0x21, r.readByte());   // (SHORT << 5) | 1 default air=300
            assertEquals(300, r.readSignedShortLE());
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
        // 165-167) - PERO el nametag con su valor ACTUAL del mapa (Binary.java:143), nunca
        // vacio. El gating por "count >= 4" suprimia la cama en los deltas; el default
        // nametag="" borraba el nametag ya renderizado: se sintetiza (0,0,0) con air/leadHolder/
        // lead y SIN nametag default.
        for (int proto : P014) {
            LegacyProtocol target = LegacyProtocol.resolve(proto);
            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                    buildV113SleepSetEntityData(7L, false, false), target, true, null);
            assertFalse(out.suppress());
            LegacyStream r = LegacyStream.reader(out.legacyPacket());
            assertEquals(0xAD, r.readByte());
            assertEquals(7L, r.readLongBE());
            assertEquals(0x10, r.readByte());   // player flags
            assertEquals(0x00, r.readByte());   // bit sleep LIMPIO
            assertEquals(0x21, r.readByte());   // default air=300 PRESENTE en el delta
            assertEquals(300, r.readSignedShortLE());
            // SIN default nametag="": el delta de despertar no debe borrar el nametag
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
    void test015WakeUpDeltaClearsBedPositionToo() {
        // Nukkit-Retro usa writeLegacyMetadata para TODOS los protocolos < 0.16 (0.14 y 0.15,
        // Binary.java:80-83) y su stopSleep envia key 17 = (0,0,0) tambien a 0.15; MySoft
        // igual (setBlockPos null -> (0,0,0) en pre90, NetworkBinaryStream.php:949-955).
        // El delta de despertar de 0.15 debe llevar la limpieza de la cama.
        for (int proto : P015) {
            LegacyProtocol target = LegacyProtocol.resolve(proto);
            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                    buildV113SleepSetEntityData(7L, false, false), target, true, null);
            assertFalse(out.suppress());
            LegacyStream r = LegacyStream.reader(out.legacyPacket());
            assertEquals(0x22, r.readByte());
            assertEquals(7L, r.readLongBE());
            assertEquals(0x10, r.readByte());   // player flags
            assertEquals(0x00, r.readByte());   // bit sleep LIMPIO
            assertEquals(0xD1, r.readByte());   // cama sintetizada (0,0,0)
            assertEquals(0, r.readIntLE());
            assertEquals(0, r.readIntLE());
            assertEquals(0, r.readIntLE());
            assertEquals(0x7F, r.readByte());
            assertEquals(0, r.remaining());
        }
    }

    @Test
    void effectsDeltaMustNotEraseNametagFor014() {
        // REGRESION DEL BUG DEL NAMETAG (0.14.x): "al actualizar el metadata y/o efectos
        // desaparecen los nametags de los jugadores/entidades". Al aplicar/quitar un efecto,
        // Nukkit-MOT difunde DELTAS con SOLO la key cambiada (Entity.setDataProperty,
        // Entity.java:3506-3524: nuevo EntityMetadata con una sola propiedad):
        // DATA_POTION_COLOR=8 (Entity.java:1208) y DATA_POTION_AMBIENT=9 (Entity.java:1209).
        // El default nametag="" se disparaba exactamente en esos deltas (los dumps completos
        // SIEMPRE traen la key 4, Entity.java:480-487) y borraba el nametag del cliente
        // 0.14.x. Nukkit-Retro escribe el nametag ACTUAL del mapa en cada dump (Binary.java:143,
        // getStringMetadata(map, DATA_NAMETAG, "")), nunca lo vacia; el proxy VeoZax para
        // 0.14 escribe solo las keys presentes (Multiversion-014 p70 Binary.php:55-64).
        // Ningun protocolo pre90 debe recibir la key 2 (0x82) en estos deltas.
        for (int proto : P014) {
            LegacyProtocol target = LegacyProtocol.resolve(proto);

            // Delta real #1 de efecto: solo DATA_POTION_COLOR (8) con el color ARGB.
            LegacyStream wc = LegacyStream.writer(16);
            wc.writeByte(ProtocolInfo_v113.SET_ENTITY_DATA_PACKET & 0xFF);
            wc.writeUnsignedVarInt(7);
            wc.writeUnsignedVarInt(1);
            wc.writeUnsignedVarInt(8);  // DATA_POTION_COLOR (v113 key 8, Entity.java:100)
            wc.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_INT);
            wc.writeVarInt((0 << 16) + (255 << 8) + 0); // verde, como Entity.java:1208 (r<<16)+(g<<8)+b
            PacketTranslator.OutboundResult outC = PacketTranslator.translateOutbound(
                    wc.toByteArray(), target, true, null);
            assertFalse(outC.suppress());
            LegacyStream rc = LegacyStream.reader(outC.legacyPacket());
            assertEquals(0xAD, rc.readByte());
            assertEquals(7L, rc.readLongBE());
            assertEquals(0x47, rc.readByte());   // (INT << 5) | 7 = color de pocion 0.15
            assertEquals(65280, rc.readIntLE());
            assertEquals(0x21, rc.readByte());   // default air=300
            assertEquals(300, rc.readSignedShortLE());
            assertEquals(0xF7, rc.readByte());   // leadHolder=-1
            assertEquals(-1L, rc.readLongLE());
            assertEquals(0x18, rc.readByte());   // lead=0
            assertEquals(0x00, rc.readByte());
            assertEquals(0x7F, rc.readByte());   // terminador: SIN key 2 (nametag)
            assertEquals(0, rc.remaining());

            // Delta real #2 de efecto: solo DATA_POTION_AMBIENT (9).
            LegacyStream wa = LegacyStream.writer(16);
            wa.writeByte(ProtocolInfo_v113.SET_ENTITY_DATA_PACKET & 0xFF);
            wa.writeUnsignedVarInt(7);
            wa.writeUnsignedVarInt(1);
            wa.writeUnsignedVarInt(9);  // DATA_POTION_AMBIENT (v113 key 9, Entity.java:101)
            wa.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_BYTE);
            wa.writeByte(1);            // ambient
            PacketTranslator.OutboundResult outA = PacketTranslator.translateOutbound(
                    wa.toByteArray(), target, true, null);
            assertFalse(outA.suppress());
            LegacyStream ra = LegacyStream.reader(outA.legacyPacket());
            assertEquals(0xAD, ra.readByte());
            assertEquals(7L, ra.readLongBE());
            assertEquals(0x08, ra.readByte());   // (BYTE << 5) | 8 = ambient 0.15
            assertEquals(1, ra.readByte());
            assertEquals(0x21, ra.readByte());   // default air=300
            assertEquals(300, ra.readSignedShortLE());
            assertEquals(0xF7, ra.readByte());   // leadHolder=-1
            assertEquals(-1L, ra.readLongLE());
            assertEquals(0x18, ra.readByte());   // lead=0
            assertEquals(0x00, ra.readByte());
            assertEquals(0x7F, ra.readByte());   // terminador: SIN key 2 (nametag)
            assertEquals(0, ra.remaining());
        }
        // 0.15.x (80-84) nunca tuvo el default: color/ambient + terminador, nada mas.
        for (int proto : P015) {
            LegacyProtocol target = LegacyProtocol.resolve(proto);
            LegacyStream wc = LegacyStream.writer(16);
            wc.writeByte(ProtocolInfo_v113.SET_ENTITY_DATA_PACKET & 0xFF);
            wc.writeUnsignedVarInt(7);
            wc.writeUnsignedVarInt(1);
            wc.writeUnsignedVarInt(8);
            wc.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_INT);
            wc.writeVarInt(65280);
            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                    wc.toByteArray(), target, true, null);
            assertFalse(out.suppress());
            LegacyStream r = LegacyStream.reader(out.legacyPacket());
            assertEquals(0x22, r.readByte());
            assertEquals(7L, r.readLongBE());
            assertEquals(0x47, r.readByte());   // color de pocion
            assertEquals(65280, r.readIntLE());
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
                w.toByteArray(), LegacyProtocol.PROTOCOL_70, true, null);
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
