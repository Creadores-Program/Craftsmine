package org.CreadoresProgram.Craftsmine;

import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;
import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry.EntitySpawnInfo;
import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry.LegacySessionState;
import org.CreadoresProgram.Craftsmine.protocol.LegacyContentMapper;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regresion de silla/cofre de equinos (Horse 23, Donkey 24, Mule 25, SkeletonHorse 26,
 * ZombieHorse 27) y silla de cerdo (Pig 12) en 0.15.x (80-84).
 *
 * CAUSA RAIZ (REA de libminecraftpe015.so, MCPE 0.15.x):
 * El cliente 0.15 NO lee la silla/cofre del byte de DATA_FLAGS (key 0, 6 bits) sino de una
 * key 16 (0x10) dedicada con tipo distinto por familia:
 * - Pig::hasSaddle (0x00bc80e0) = SynchedEntityData::getInt8(this+0x50, 0x10) == 1;
 *   Pig::setSaddle (0x00bc837c) escribe el item BYTE (+7) = 1. PigRenderer::getSkinPtr
 *   (0x009de2ac) usa ese valor para elegir la textura con silla.
 * - Horse::getHorseFlag (0x00bc0120) = SynchedEntityData::getInt(this+0x50, 0x10) & flag;
 *   Horse::hasSaddle (0x00bc1064) = & 0x04, Horse::isChestedHorse (0x00bc026c) = & 0x08
 *   (setSaddled 0x00bc03a4 "orr #4", setChestedHorse 0x00bc0338 "orr #8").
 * - El constructor de Horse (0x00bbf458) define items[0x10] como DataItemType 2 (INT) y el de
 *   Pig (0x00bc77f2) como DataItemType 0 (BYTE); SynchedEntityData::getInt (0x00c218f4) solo
 *   devuelve el valor si el tipo del item es INT y getInt8 (0x00c218a4) si es BYTE.
 * - SynchedEntityData::unpack (0x00c215f4): entrada = (type << 5) | key, terminador 0x7F,
 *   INT como LInt (igual que Nukkit-Retro putLegacyMetadataInt, Binary.java:226-229).
 *
 * El v113 (Nukkit-MOT) transmite la silla como DATA_FLAG_SADDLED y el cofre como
 * DATA_FLAG_CHESTED (EntityPig.java:193, EntityHorseBase.java:184, EntityDonkey.java:120),
 * PERO en el wire v113 el long de DATA_FLAGS no es el valor interno: Nukkit-MOT remapea
 * los bits por version (Entity.setDataFlag / EntityMetadata.convertFlagsToDataVersions /
 * Binary.writeMetadata -> dataVersions[0] para protocolos < v1_2_13=223, toda sesion v113).
 * SADDLED interno 8 -> wire 8 (sin remapeo); CHESTED interno 36 (Entity.java:309) -> wire 34
 * (id291=36; id223=35 por >30; id137=34 por 23<=id223<43). El listado clasico coincide
 * (Nukkit original Entity.java:169 DATA_FLAG_CHESTED = 34). Leer el bit interno 36 en el
 * wire era el bug del cofre: nunca llega seteado (la silla si, porque su bit no se mueve).
 * La mascara & 0x3F de la key 0 de 0.15 ademas descartaba ambos => jamas se renderizaban.
 *
 * Cobertura:
 * - AddEntity completo 80-84: Horse/Donkey/Mule/SkeletonHorse/ZombieHorse -> key 16 INT
 *   (0x50 + LInt) con HorseFlags (SADDLED=0x04, CHESTED=0x08); Pig -> key 16 BYTE (0x10 + 1).
 * - Delta SetEntityData (solo key 0, como Nukkit-MOT setDataFlag -> Entity.setDataProperty,
 *   Entity.java:3509-3523) sobre una entidad rastreada re-sintetiza la key 16.
 * - Delta SIN key 0 (efectos keys 8/9) NO inyecta key 16: el cliente conserva el valor previo.
 * - Llama (29) chested se degrada a Donkey (24) y hereda el bit de cofre 0x08.
 * - 41-70 (0.14): sin sintesis (no existen equinos ni cerdos ensillables).
 * - 90-112: sin cambios ni sintesis de key 16; DATA_FLAGS se remapea por rangos de bits
 *   (PROTOCOL_90: 0..18 iguales, 23..28 -> 19..24, 30..41 -> 25..36; PROTOCOL_110:
 *   0..21 iguales, 23..28 -> 22..27, 30..43 -> 28..41, mas mount/linger) de modo que el
 *   bit de cofre del wire v113 (34) fluye posicionalmente al bit correspondiente del
 *   cliente 0.16/1.0 sin logica por-bit.
 */
class EquineMetadataOutboundTest {

    private static final int[] P015 = {81, 82, 84};
    private static final int[] P014 = {41, 45, 46, 60, 70};

    private static final long V113_SADDLED = 1L << 8;  // DATA_FLAG_SADDLED (wire v113: bit 8 sin remapeo)
    // CHESTED en el WIRE v113 = bit 34 (Nukkit-MOT remapea el interno 36 -> 34 para protocolos
    // < v1_2_13: Entity.setDataFlag / EntityMetadata.convertFlagsToDataVersions / Binary
    // .writeMetadata dataVersions[0]; coincide con Nukkit original Entity.java:169).
    private static final long V113_CHESTED = 1L << 34;
    // Fallback: long crudo interno si dataVersions es invalido (Binary.writeMetadata
    // recurre a getData()); en un wire remapeado el bit 36 es SHOWBASE (interno 38,
    // exclusivo de guardianes), jamas seteado en cerdo/equinos.
    private static final long V113_CHESTED_RAW = 1L << 36;

    // =====================================================================
    // Builders v113
    // =====================================================================

    /** Dump estilo AddEntity de Nukkit-MOT v113: DATA_FLAGS + DATA_AIR + DATA_NAMETAG (+variant). */
    private static byte[] buildV113Metadata(long flags, int variant) {
        LegacyStream w = LegacyStream.writer(48);
        int n = 3 + (variant >= 0 ? 1 : 0);
        w.writeUnsignedVarInt(n);
        w.writeUnsignedVarInt(0); // DATA_FLAGS
        w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_LONG);
        w.writeVarLong(flags);
        w.writeUnsignedVarInt(7); // DATA_AIR
        w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_SHORT);
        w.writeShortLE(300);
        w.writeUnsignedVarInt(4); // DATA_NAMETAG
        w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_STRING);
        w.writeString(LegacyProtocol.PROTOCOL_113, "");
        if (variant >= 0) {
            w.writeUnsignedVarInt(2); // DATA_VARIANT
            w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_INT);
            w.writeVarInt(variant);
        }
        return w.toByteArray();
    }

    /** AddEntityPacket v113 completo (AddEntityPacket.java: uniqueId, runtimeId, type, pos,
     * motion, pitch, yaw, attrs count 0, metadata). */
    private static byte[] buildV113AddEntity(int type, long flags) {
        LegacyStream w = LegacyStream.writer(96);
        w.writeByte(ProtocolInfo_v113.ADD_ENTITY_PACKET & 0xFF);
        w.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, 42L);
        w.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 42L);
        w.writeUnsignedVarInt(type);
        w.writeVector3(LegacyProtocol.PROTOCOL_113, 100f, 65f, 100f);
        w.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 0f, 0f);
        w.writeFloatLE(0f); // pitch
        w.writeFloatLE(0f); // yaw
        w.writeUnsignedVarInt(0); // attributes
        w.writeBytes(buildV113Metadata(flags, -1));
        return w.toByteArray();
    }

    /** SetEntityDataPacket v113 real: pid 0x27 + eid putUnsignedVarLong + metadata
     * (SetEntityDataPacket.java:38). Delta de setDataFlag = SOLO la key 0. */
    private static byte[] buildV113SetEntityDataFlagsDelta(long eid, long flags) {
        LegacyStream w = LegacyStream.writer(24);
        w.writeByte(ProtocolInfo_v113.SET_ENTITY_DATA_PACKET & 0xFF);
        w.writeUnsignedVarLong(eid);
        w.writeUnsignedVarInt(1); // delta: solo DATA_FLAGS
        w.writeUnsignedVarInt(0);
        w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_LONG);
        w.writeVarLong(flags);
        return w.toByteArray();
    }

    /** Delta de efectos (keys 8/9, Nukkit-MOT Entity.java:1202-1213): SIN key 0. */
    private static byte[] buildV113SetEntityDataPotionDelta(long eid) {
        LegacyStream w = LegacyStream.writer(24);
        w.writeByte(ProtocolInfo_v113.SET_ENTITY_DATA_PACKET & 0xFF);
        w.writeUnsignedVarLong(eid);
        w.writeUnsignedVarInt(2);
        w.writeUnsignedVarInt(8); // DATA_POTION_COLOR
        w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_INT);
        w.writeVarInt(0x808080);
        w.writeUnsignedVarInt(9); // DATA_POTION_AMBIENT
        w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_BYTE);
        w.writeByte(1);
        return w.toByteArray();
    }

    // =====================================================================
    // Parsers
    // =====================================================================

    /** Parsea metadata legada 0.14/0.15 ((type<<5)|key ... 0x7F): key -> [type, value]. */
    private static Map<Integer, int[]> parseLegacyMetadata(byte[] metadata) {
        LegacyStream r = LegacyStream.reader(metadata);
        Map<Integer, int[]> map = new HashMap<>();
        while (r.remaining() > 0) {
            int header = r.readByte() & 0xFF;
            if (header == 0x7F) {
                break;
            }
            int key = header & 0x1F;
            int type = (header & 0xE0) >> 5;
            int value = 0;
            switch (type) {
                case LegacyContentMapper.DATA_TYPE_BYTE -> value = r.readByte() & 0xFF;
                case LegacyContentMapper.DATA_TYPE_SHORT -> value = r.readShortLE() & 0xFFFF;
                case LegacyContentMapper.DATA_TYPE_INT -> value = r.readIntLE();
                case LegacyContentMapper.DATA_TYPE_FLOAT -> r.readFloatLE();
                // strings legados viajan con longitud shortLE (writeLegacyMetaString ->
                // out.writeShortLE(len), igual que putLegacyMetadataString de Nukkit-Retro)
                case LegacyContentMapper.DATA_TYPE_STRING -> r.readBytes(r.readShortLE());
                case LegacyContentMapper.DATA_TYPE_POS -> {
                    r.readIntLE();
                    r.readIntLE();
                    r.readIntLE();
                }
                case LegacyContentMapper.DATA_TYPE_LONG -> value = (int) r.readLongLE();
                default -> throw new AssertionError("tipo inesperado " + type);
            }
            if (type == LegacyContentMapper.DATA_TYPE_BYTE
                    || type == LegacyContentMapper.DATA_TYPE_SHORT
                    || type == LegacyContentMapper.DATA_TYPE_INT
                    || type == LegacyContentMapper.DATA_TYPE_LONG) {
                map.put(key, new int[]{type, value});
            }
        }
        return map;
    }

    /** Extrae el blob de metadata de un AddEntity 0.14/0.15 ya traducido (antes de links). */
    private static byte[] addEntityMetadata(byte[] packet, int headerLen) {
        assertNotNull(packet);
        assertTrue(packet.length > headerLen + 2, "AddEntity muy corto");
        byte[] meta = new byte[packet.length - headerLen - 2];
        System.arraycopy(packet, headerLen, meta, 0, meta.length);
        return meta;
    }

    /** Parsea metadata moderna (90-112): count + [key, type, valor]; retorna key 0 (LONG) o -1. */
    private static long parseModernFlags(byte[] metadata) {
        LegacyStream r = LegacyStream.reader(metadata);
        int count = r.readUnsignedVarInt();
        long flags = -1L;
        for (int i = 0; i < count && r.remaining() > 0; i++) {
            int key = r.readUnsignedVarInt();
            int type = r.readUnsignedVarInt();
            if (key == 0 && type == LegacyContentMapper.DATA_TYPE_LONG) {
                flags = r.readVarLong();
            } else {
                switch (type) {
                    case LegacyContentMapper.DATA_TYPE_BYTE -> r.readByte();
                    case LegacyContentMapper.DATA_TYPE_SHORT -> r.readShortLE();
                    case LegacyContentMapper.DATA_TYPE_INT -> r.readVarInt();
                    case LegacyContentMapper.DATA_TYPE_FLOAT -> r.readFloatLE();
                    case LegacyContentMapper.DATA_TYPE_STRING -> r.readBytes(r.readUnsignedVarInt());
                    case LegacyContentMapper.DATA_TYPE_LONG -> r.readVarLong();
                    default -> throw new AssertionError("tipo moderno inesperado " + type);
                }
            }
        }
        return flags;
    }

    private static Map<Integer, int[]> translateAddEntity(int type, long flags, LegacyProtocol dst) {
        PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                buildV113AddEntity(type, flags), dst, false);
        // 0.15: pid(1) + longBE eid(8) + intBE type(4) + pos(12) + motion(12) + yaw(4) + pitch(4)
        //       + modifiers intBE(4) + meta + links shortBE(2)  => header 49
        // 0.14: sin modifiers => header 45
        int header = dst.isBefore80() ? 45 : 49;
        return parseLegacyMetadata(addEntityMetadata(out.legacyPacket(), header));
    }

    // =====================================================================
    // 1) AddEntity 80-84: familia Horse -> key 16 INT con HorseFlags
    // =====================================================================

    @Test
    void horseSaddleSynthesizedAsKey16IntFor015() {
        for (int proto : P015) {
            LegacyProtocol dst = LegacyProtocol.resolve(proto);
            Map<Integer, int[]> meta = translateAddEntity(23, V113_SADDLED, dst);
            int[] key16 = meta.get(16);
            assertNotNull(key16, "falta key 16 (HorseFlags) en proto " + proto);
            assertEquals(LegacyContentMapper.DATA_TYPE_INT, key16[0],
                    "HorseFlags debe ser INT (getInt 0x00c218f4 exige tipo 2) proto " + proto);
            assertEquals(0x04, key16[1], "SADDLED = HorseFlags bit 0x04 proto " + proto);
            // la silla NUNCA viaja en la key 0 (byte de 6 bits)
            assertEquals(0, meta.get(0)[1] & 0x3F, "key 0 sin bits altos proto " + proto);
        }
    }

    @Test
    void donkeyAndMuleSynthesizeSaddleAndChestBitsFor015() {
        for (int proto : P015) {
            LegacyProtocol dst = LegacyProtocol.resolve(proto);
            for (int type : new int[]{24, 25}) {
                Map<Integer, int[]> meta = translateAddEntity(type, V113_SADDLED | V113_CHESTED, dst);
                int[] key16 = meta.get(16);
                assertNotNull(key16, "falta key 16 en tipo " + type + " proto " + proto);
                assertEquals(LegacyContentMapper.DATA_TYPE_INT, key16[0]);
                assertEquals(0x04 | 0x08, key16[1],
                        "SADDLED|CHESTED = 0x0C en tipo " + type + " proto " + proto);
            }
        }
    }

    @Test
    void chestWireBit34AloneSynthesizesChestWithoutSaddle() {
        // Caso real: burro/mula SOLO con cofre (sin silla). El wire v113 lleva CHESTED en el
        // bit 34 remapeado (Nukkit-MOT convertFlagsToDataVersions: interno 36 -> wire 34).
        // Este era el fallo en vivo: leer el bit interno 36 nunca veia el cofre.
        for (int proto : P015) {
            LegacyProtocol dst = LegacyProtocol.resolve(proto);
            for (int type : new int[]{24, 25}) {
                Map<Integer, int[]> meta = translateAddEntity(type, V113_CHESTED, dst);
                int[] key16 = meta.get(16);
                assertNotNull(key16, "falta key 16 en tipo " + type + " proto " + proto);
                assertEquals(LegacyContentMapper.DATA_TYPE_INT, key16[0]);
                assertEquals(0x08, key16[1],
                        "CHESTED solo = 0x08 (isChestedHorse 0x00bc026c = key 16 & 0x08) tipo "
                                + type + " proto " + proto);
            }
        }
    }

    @Test
    void chestRawInternalBit36FallbackStillSynthesizes() {
        // Fallback de Binary.writeMetadata: si dataVersions es invalido escribe el long crudo
        // interno (CHESTED bit 36). En equinos el bit 36 remapeado es SHOWBASE (interno 38,
        // guardianes), por lo que aceptarlo no puede activar cofres falsos en la practica.
        for (int proto : P015) {
            Map<Integer, int[]> meta = translateAddEntity(24, V113_CHESTED_RAW, LegacyProtocol.resolve(proto));
            int[] key16 = meta.get(16);
            assertNotNull(key16, "falta key 16 proto " + proto);
            assertEquals(0x08, key16[1], "bit 36 crudo (fallback) debe sintetizar el cofre proto " + proto);
        }
    }

    @Test
    void skeletonAndZombieHorseAlsoCarryHorseFlagsKey16() {
        for (int proto : P015) {
            for (int type : new int[]{26, 27}) {
                Map<Integer, int[]> meta = translateAddEntity(type, V113_SADDLED, LegacyProtocol.resolve(proto));
                int[] key16 = meta.get(16);
                assertNotNull(key16, "falta key 16 en tipo " + type + " proto " + proto);
                assertEquals(LegacyContentMapper.DATA_TYPE_INT, key16[0]);
                assertEquals(0x04, key16[1]);
            }
        }
    }

    @Test
    void unsaddledHorseEmitsZeroedKey16() {
        // vanilla 0.15 define items[0x10] = 0 en cada dump (constructor 0x00bbf458):
        // sin silla el dump tambien lleva la key 16 INT en 0.
        for (int proto : P015) {
            Map<Integer, int[]> meta = translateAddEntity(23, 0L, LegacyProtocol.resolve(proto));
            int[] key16 = meta.get(16);
            assertNotNull(key16, "falta key 16 proto " + proto);
            assertEquals(0, key16[1]);
        }
    }

    // =====================================================================
    // 2) AddEntity 80-84: cerdo -> key 16 BYTE (getInt8 == 1)
    // =====================================================================

    @Test
    void pigSaddleSynthesizedAsKey16ByteFor015() {
        for (int proto : P015) {
            LegacyProtocol dst = LegacyProtocol.resolve(proto);
            Map<Integer, int[]> meta = translateAddEntity(12, V113_SADDLED, dst);
            int[] key16 = meta.get(16);
            assertNotNull(key16, "falta key 16 (silla de cerdo) proto " + proto);
            assertEquals(LegacyContentMapper.DATA_TYPE_BYTE, key16[0],
                    "Pig::hasSaddle (0x00bc80e0) lee getInt8 => BYTE en proto " + proto);
            assertEquals(1, key16[1], "Pig::setSaddle (0x00bc837c) escribe 1 proto " + proto);
            // cerdo sin silla: key 16 BYTE = 0 (default vanilla)
            assertEquals(0, translateAddEntity(12, 0L, dst).get(16)[1]);
        }
    }

    // =====================================================================
    // 3) Deltas SetEntityData sobre entidades rastreadas
    // =====================================================================

    @Test
    void flagDeltaResynthesizesKey16ForTrackedHorseAndDonkey() {
        for (int proto : P015) {
            LegacyProtocol dst = LegacyProtocol.resolve(proto);
            LegacySessionState state = new LegacySessionState(null, null, proto);
            // spawn sin silla (aprende el eid -> tipo 23/24 en el estado)
            PacketTranslator.translateOutbound(buildV113AddEntity(23, 0L), dst, false, state);
            // delta real de Nukkit-MOT al ensillar: SOLO key 0 con bit 8
            PacketTranslator.OutboundResult delta = PacketTranslator.translateOutbound(
                    buildV113SetEntityDataFlagsDelta(42L, V113_SADDLED), dst, false, state);
            assertNotNull(delta.legacyPacket());
            // [pid][eid longBE 8][metadata] => metadata desde 9
            byte[] meta = new byte[delta.legacyPacket().length - 9];
            System.arraycopy(delta.legacyPacket(), 9, meta, 0, meta.length);
            Map<Integer, int[]> map = parseLegacyMetadata(meta);
            int[] key16 = map.get(16);
            assertNotNull(key16, "delta de ensillar debe re-sintetizar key 16 proto " + proto);
            assertEquals(LegacyContentMapper.DATA_TYPE_INT, key16[0]);
            assertEquals(0x04, key16[1], "ensillado via delta proto " + proto);

            // burro + cofre via delta (SetEntityData key 0 con SADDLED|CHESTED)
            state = new LegacySessionState(null, null, proto);
            PacketTranslator.translateOutbound(buildV113AddEntity(24, 0L), dst, false, state);
            delta = PacketTranslator.translateOutbound(
                    buildV113SetEntityDataFlagsDelta(42L, V113_SADDLED | V113_CHESTED), dst, false, state);
            meta = new byte[delta.legacyPacket().length - 9];
            System.arraycopy(delta.legacyPacket(), 9, meta, 0, meta.length);
            key16 = parseLegacyMetadata(meta).get(16);
            assertNotNull(key16);
            assertEquals(0x04 | 0x08, key16[1], "ensillar + cofre via delta proto " + proto);
        }
    }

    @Test
    void chestOnlyDeltaWithWireBit34ResynthesizesKey16() {
        // Flujo real de EntityDonkey.onInteract + setChested(true) en un burro SIN silla:
        // setDataFlag(DATA_FLAGS, 36, true) -> el wire v113 lleva SOLO el bit 34 remapeado.
        // El cliente 0.15 debe recibir key 16 INT = 0x08 (Horse::isChestedHorse = & 0x08).
        for (int proto : P015) {
            LegacyProtocol dst = LegacyProtocol.resolve(proto);
            LegacySessionState state = new LegacySessionState(null, null, proto);
            PacketTranslator.translateOutbound(buildV113AddEntity(24, 0L), dst, false, state);
            PacketTranslator.OutboundResult delta = PacketTranslator.translateOutbound(
                    buildV113SetEntityDataFlagsDelta(42L, V113_CHESTED), dst, false, state);
            assertNotNull(delta.legacyPacket());
            byte[] meta = new byte[delta.legacyPacket().length - 9];
            System.arraycopy(delta.legacyPacket(), 9, meta, 0, meta.length);
            int[] key16 = parseLegacyMetadata(meta).get(16);
            assertNotNull(key16, "delta de cofre debe re-sintetizar key 16 proto " + proto);
            assertEquals(LegacyContentMapper.DATA_TYPE_INT, key16[0]);
            assertEquals(0x08, key16[1], "cofre via delta con bit de wire 34 proto " + proto);
        }
    }

    @Test
    void deltaWithoutFlagsKeyNeverInjectsKey16() {
        for (int proto : P015) {
            LegacyProtocol dst = LegacyProtocol.resolve(proto);
            LegacySessionState state = new LegacySessionState(null, null, proto);
            PacketTranslator.translateOutbound(buildV113AddEntity(23, V113_SADDLED), dst, false, state);
            // delta de efectos (keys 8/9): sin key 0 => sin key 16 (semantica de delta intacta)
            PacketTranslator.OutboundResult delta = PacketTranslator.translateOutbound(
                    buildV113SetEntityDataPotionDelta(42L), dst, false, state);
            assertNotNull(delta.legacyPacket());
            byte[] meta = new byte[delta.legacyPacket().length - 9];
            System.arraycopy(delta.legacyPacket(), 9, meta, 0, meta.length);
            assertFalse(parseLegacyMetadata(meta).containsKey(16),
                    "delta sin key 0 no debe tocar la key 16 proto " + proto);
        }
    }

    @Test
    void untrackedEntityDeltaStaysUntouched() {
        // entidad nunca vista por el proxy (p.ej. spawn anterior a la sesion): sin tipo conocido
        PacketTranslator.OutboundResult delta = PacketTranslator.translateOutbound(
                buildV113SetEntityDataFlagsDelta(999L, V113_SADDLED),
                LegacyProtocol.PROTOCOL_84, false, new LegacySessionState(null, null, 84));
        assertNotNull(delta.legacyPacket());
        byte[] meta = new byte[delta.legacyPacket().length - 9];
        System.arraycopy(delta.legacyPacket(), 9, meta, 0, meta.length);
        assertFalse(parseLegacyMetadata(meta).containsKey(16),
                "sin tipo rastreado no se sintetiza nada");
    }

    // =====================================================================
    // 4) Llama chested -> Donkey (degradacion < 110)
    // =====================================================================

    @Test
    void chestedLlamaDegradesToDonkeyWithChestBit() {
        for (int proto : P015) {
            Map<Integer, int[]> meta = translateAddEntity(29, V113_CHESTED, LegacyProtocol.resolve(proto));
            int[] key16 = meta.get(16);
            assertNotNull(key16, "Llama->Donkey debe llevar key 16 proto " + proto);
            assertEquals(LegacyContentMapper.DATA_TYPE_INT, key16[0]);
            assertEquals(0x08, key16[1], "CHESTED puro = 0x08 (sin silla: llamas no se ensillan)");
        }
    }

    // =====================================================================
    // 5) 0.14 (41-70): sin sintesis
    // =====================================================================

    @Test
    void pre80NeverSynthesizesEquineOrPigKey16() {
        for (int proto : P014) {
            LegacyProtocol dst = LegacyProtocol.resolve(proto);
            // cerdo ensillado (los cerdos si existen en 0.14, aunque no se puedan ensillar alli)
            Map<Integer, int[]> pig = translateAddEntity(12, V113_SADDLED, dst);
            assertFalse(pig.containsKey(16), "0.14 no usa key 16 para cerdos proto " + proto);
            // caballo ensillado+cofre: en 0.14 se degrada a Cow (11) y jamas lleva key 16
            Map<Integer, int[]> horse = translateAddEntity(23, V113_SADDLED | V113_CHESTED, dst);
            assertFalse(horse.containsKey(16), "0.14 no usa key 16 para equinos proto " + proto);
        }
    }

    // =====================================================================
    // 6) 90-112: sin cambios (flags por DATA_FLAGS, sin key 16)
    // =====================================================================

    @Test
    void protocols90Through112KeepFlagsBitsAndNeverEmitKey16() {
        // 0.16/1.0 (91/100): SADDLED bit 8 igual; CHESTED wire v113 bit 34 -> bit 31
        // (ActorMetadataList FLAGS PROTOCOL_90: 30..41 -> 27..36, CHESTED=31). El input es el
        // wire v113 real (dataVersions[0], bit 34 = CHESTED interno 36).
        for (LegacyProtocol dst : new LegacyProtocol[]{LegacyProtocol.PROTOCOL_91, LegacyProtocol.PROTOCOL_100}) {
            LegacyStream in = LegacyStream.reader(buildV113Metadata(V113_SADDLED | V113_CHESTED, -1));
            byte[] out = LegacyContentMapper.translateMetadataOutbound(in, dst, new EntitySpawnInfo(23, 23));
            long flags = parseModernFlags(out);
            assertTrue((flags & (1L << 8)) != 0, "SADDLED bit 8 en proto " + dst.getProtocol());
            assertTrue((flags & (1L << 31)) != 0, "CHESTED 34 -> bit 31 en proto " + dst.getProtocol());
            assertFalse(hasModernKey16(out), "90-112 no lleva key 16");
        }
        // 1.1 temprano (110): layout 1.1 identico al wire v113 (ActorMetadataList FLAGS
        // PROTOCOL_110: CHESTED=34): identidad, bit 34 -> bit 34
        LegacyStream in = LegacyStream.reader(buildV113Metadata(V113_SADDLED | V113_CHESTED, -1));
        byte[] out = LegacyContentMapper.translateMetadataOutbound(in, LegacyProtocol.PROTOCOL_110,
                new EntitySpawnInfo(23, 23));
        long flags = parseModernFlags(out);
        assertTrue((flags & (1L << 8)) != 0, "SADDLED bit 8 en 110");
        assertTrue((flags & (1L << 34)) != 0, "CHESTED 34 -> bit 34 (identidad 1.1) en 110");
        assertFalse(hasModernKey16(out), "110 no lleva key 16");
    }

    private static boolean hasModernKey16(byte[] metadata) {
        LegacyStream r = LegacyStream.reader(metadata);
        int count = r.readUnsignedVarInt();
        for (int i = 0; i < count && r.remaining() > 0; i++) {
            int key = r.readUnsignedVarInt();
            int type = r.readUnsignedVarInt();
            if (key == 16) {
                return true;
            }
            switch (type) {
                case LegacyContentMapper.DATA_TYPE_BYTE -> r.readByte();
                case LegacyContentMapper.DATA_TYPE_SHORT -> r.readShortLE();
                case LegacyContentMapper.DATA_TYPE_INT -> r.readVarInt();
                case LegacyContentMapper.DATA_TYPE_FLOAT -> r.readFloatLE();
                case LegacyContentMapper.DATA_TYPE_STRING -> r.readBytes(r.readUnsignedVarInt());
                case LegacyContentMapper.DATA_TYPE_LONG -> r.readVarLong();
                default -> throw new AssertionError("tipo moderno inesperado " + type);
            }
        }
        return false;
    }
}
