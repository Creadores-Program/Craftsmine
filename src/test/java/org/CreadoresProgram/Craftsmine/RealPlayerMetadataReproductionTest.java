package org.CreadoresProgram.Craftsmine;

import cn.nukkit.GameVersion;
import cn.nukkit.entity.Entity;
import cn.nukkit.entity.EntityHuman;
import cn.nukkit.entity.data.EntityMetadata;
import cn.nukkit.entity.data.IntPositionEntityData;
import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;
import cn.nukkit.utils.Binary;
import cn.nukkit.utils.BinaryStream;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reproduccion con el SERIALIZADOR REAL de Nukkit-MOT (Binary.writeMetadata con
 * GameVersion.V1_1_0) de los dumps que un Player difunde al dormir:
 * - Nukkit-MOT difunde DELTAS (Entity.setDataProperty, Entity.java:3509-3523):
 *   al tocar la cama: dump A = solo key 29 (cama); dump B = solo key 27 (pf=2, bit 1 sleep).
 *   (Nukkit-MOT 45b4120: protocol 113 desplaza las keys >=24 en +1.)
 * - Al despertar: removeDataProperty(28) sin difusion + dump C = solo key 27 con pf=0.
 * DATA_PLAYER_FLAG_SLEEP = 1 => BIT 1 (pf=2). Verificado en Nukkit-Retro EntityHuman.java:23-24,
 * Nukkit-MOT EntityHuman.java:28, MySoft Entity.php:160, Multiversion-014 Entity.php:52-53.
 *
 * Regresiones cubiertas:
 * - Dormir (delta B, pf=2): NINGUN protocolo pre90 debe sintetizar cama (0,0,0) junto al
 *   bit de dormir (bug de fix/bed: crash 0.14 al tocar la cama + terceros dormidos en (0,0,0)).
 * - Despertar (delta C, pf=0): key 17 = (0,0,0) para 0.14 Y 0.15 (Nukkit-Retro writeLegacyMetadata
 *   compartido 0.14/0.15, Binary.java:80-83 + Player.java:1117-1118; MySoft NetworkBinaryStream.php:949-955).
 */
class RealPlayerMetadataReproductionTest {

    private static final int[] ALL = {41, 45, 46, 60, 70, 81, 82, 84};

    /** Dump completo de un Player de Nukkit-MOT tal como esta en memoria al dormir. */
    private static EntityMetadata playerDump(boolean sleeping, boolean bedPresent) {
        // Entity.java:480-487 defaults + initEntity (687-689) + EntityHuman.java:117-120/231-233
        EntityMetadata m = new EntityMetadata();
        m.putLong(Entity.DATA_FLAGS,
                (1L << Entity.DATA_FLAG_HAS_COLLISION)   // modern 48
                        | (1L << Entity.DATA_FLAG_GRAVITY) // modern 49
                        | (1L << 46));                      // EntityHuman: protocol <= 201
        m.putInt(Entity.DATA_HEALTH, 20);
        m.putByte(Entity.DATA_COLOR, 0);
        m.putString(Entity.DATA_NAMETAG, "");
        m.putShort(Entity.DATA_AIR, 300);
        m.putByte(EntityHuman.DATA_PLAYER_FLAGS, sleeping ? 2 : 0); // bit 1 = SLEEP => pf=2
        if (bedPresent) {
            m.put(new IntPositionEntityData(Entity.DATA_PLAYER_BED_POSITION, 320, 68, -140));
        } else {
            // Player.stopSleep elimina la propiedad (Player.java:2241)
        }
        m.putLong(Entity.DATA_LEAD_HOLDER_EID, -1);
        m.putFloat(Entity.DATA_SCALE, 1f);
        m.putShort(Entity.DATA_MAX_AIR, 400);
        m.putFloat(Entity.DATA_BOUNDING_BOX_WIDTH, 0.6f);
        m.putFloat(Entity.DATA_BOUNDING_BOX_HEIGHT, 1.8f);
        return m;
    }

    private static byte[] buildV113SetEntityData(long eid, EntityMetadata meta) {
        byte[] dump = Binary.writeMetadata(GameVersion.V1_1_0, meta);
        BinaryStream w = new BinaryStream();
        w.putByte((byte) (ProtocolInfo_v113.SET_ENTITY_DATA_PACKET & 0xFF));
        w.putUnsignedVarInt(eid);
        w.put(dump);
        return w.getBuffer();
    }

    /** Parsea metadata legada (0.14/0.15): (type<<5)|key, valor por tipo, 0x7F final. */
    private static Map<Integer, int[]> parseLegacy(LegacyStream r, StringBuilder log) {
        Map<Integer, int[]> keys = new LinkedHashMap<>();
        while (true) {
            int header = r.readByte() & 0xFF;
            log.append(String.format("%02X ", header));
            if (header == 0x7F) {
                break;
            }
            int type = (header >> 5) & 0x07;
            int key = header & 0x1F;
            int[] value;
            switch (type) {
                case 0 -> { value = new int[]{r.readByte() & 0xFF}; log.append(String.format("[%d] ", value[0])); }
                case 1 -> { value = new int[]{r.readShortLE()}; log.append(String.format("[%d] ", value[0])); }
                case 2 -> { value = new int[]{r.readIntLE()}; log.append(String.format("[%d] ", value[0])); }
                case 3 -> { float f = r.readFloatLE(); value = new int[]{(int) f}; log.append(String.format("[%f] ", f)); }
                case 4 -> {
                    int len = r.readShortLE();
                    byte[] s = r.readBytes(len);
                    value = new int[]{len};
                    log.append(String.format("[len=%d '%s'] ", len, new String(s)));
                }
                case 6 -> {
                    int x = r.readIntLE();
                    int y = r.readIntLE();
                    int z = r.readIntLE();
                    value = new int[]{x, y, z};
                    log.append(String.format("[%d,%d,%d] ", x, y, z));
                }
                case 7 -> { long v = r.readLongLE(); value = new int[]{(int) v}; log.append(String.format("[%d] ", v)); }
                default -> throw new IllegalStateException("tipo invalido " + type);
            }
            keys.put(key, value);
        }
        return keys;
    }

    private Map<Integer, int[]> runScenario(String name, EntityMetadata meta, int[] protocols) {
        System.out.println("=== " + name + " ===");
        byte[] v113 = buildV113SetEntityData(7L, meta);
        System.out.println("v113 dump (" + v113.length + "B): " + hex(v113));
        Map<Integer, int[]> lastKeys = null;
        for (int proto : protocols) {
            LegacyProtocol dst = LegacyProtocol.resolve(proto);
            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(v113, dst, true, null);
            assertFalse(out.suppress());
            LegacyStream r = LegacyStream.reader(out.legacyPacket());
            StringBuilder log = new StringBuilder();
            int pid = r.readByte() & 0xFF;
            long eid = r.readEntityRuntimeId(dst);
            log.append(String.format("pid=%02X eid=%d meta: ", pid, eid));
            Map<Integer, int[]> keys = parseLegacy(r, log);
            System.out.println("  p" + proto + ": " + log);
            assertEquals(0, r.remaining(), "bytes de mas en p" + proto);
            for (int key : keys.keySet()) {
                assertTrue(key == 0 || key == 1 || key == 2 || key == 3 || key == 4 || key == 7
                                || key == 8 || key == 14 || key == 15 || key == 16 || key == 17
                                || key == 18 || key == 19 || key == 20 || key == 21 || key == 23 || key == 24,
                        "key invalida " + key + " para p" + proto);
            }
            lastKeys = keys;
        }
        return lastKeys;
    }

    @Test
    void reproduceSleepStartBedTouch() {
        // Al tocar la cama: setDataProperty(cama) -> delta con cama REAL y sin bit sleep
        Map<Integer, int[]> keys = runScenario("DORMIR: dump cama (bit sleep todavia inactivo)",
                playerDump(false, true), ALL);
        // la cama REAL viaja intacta en el dump (tipo AddPlayer / dump de tocar cama)
        assertEquals(320, keys.get(17)[0]);
        assertEquals(68, keys.get(17)[1]);
        assertEquals(-140, keys.get(17)[2]);
        // setDataFlag(SLEEP, true) -> dump con cama y bit sleep
        runScenario("DORMIR: dump cama + bit sleep", playerDump(true, true), ALL);
    }

    /**
     * Delta REAL #2 de Nukkit-MOT al dormir: SOLO key 27 con pf=2 (bit 1 = SLEEP).
     * REGRESION DEL CRASH 0.14: no debe sintetizarse cama (0,0,0) con el bit de dormir activo.
     */
    @Test
    void reproduceRealDeltaSequenceAtBedTouch() {
        EntityMetadata delta1 = new EntityMetadata();
        delta1.put(new IntPositionEntityData(Entity.DATA_PLAYER_BED_POSITION, 320, 68, -140));
        Map<Integer, int[]> keys1 = runScenario("DELTA #1 tocar cama: solo key 29 (cama real)", delta1, ALL);
        assertEquals(320, keys1.get(17)[0]);
        assertEquals(68, keys1.get(17)[1]);
        assertEquals(-140, keys1.get(17)[2]);

        EntityMetadata delta2 = new EntityMetadata();
        delta2.putByte(EntityHuman.DATA_PLAYER_FLAGS, 2); // bit 1 = SLEEP (EntityHuman.java:28)
        Map<Integer, int[]> keys2 = runScenario("DELTA #2 dormir: solo key 27 con pf=2 (bit 1 sleep)", delta2, ALL);
        // La cama del DELTA #1 ya esta en el cliente; el delta de dormir NO debe traer (0,0,0)
        assertNull(keys2.get(17), "delta de dormir no debe sintetizar cama (0,0,0)");
        assertEquals(2, keys2.get(16)[0], "bit 1 = SLEEP debe viajar intacto");

        EntityMetadata deltaWake = new EntityMetadata();
        deltaWake.putByte(EntityHuman.DATA_PLAYER_FLAGS, 0); // despertar: bit limpio
        Map<Integer, int[]> keysWake = runScenario("DELTA #3 despertar: solo key 27 con pf=0", deltaWake, ALL);
        // Al despertar SI se sintetiza la limpieza (Nukkit-Retro stopSleep Player.java:1117-1118;
        // MySoft Player.php:1586): key 17 = (0,0,0) para 0.14 Y 0.15
        assertEquals(0, keysWake.get(17)[0]);
        assertEquals(0, keysWake.get(17)[1]);
        assertEquals(0, keysWake.get(17)[2]);
        assertEquals(0, keysWake.get(16)[0]);
    }

    @Test
    void reproduceAwakeAndWakeScenarios() {
        runScenario("DESPIERTO (nunca dormido): cama (0,0,0) de initEntity", playerDump(false, true), ALL);
        EntityMetadata wake = playerDump(false, false);
        runScenario("DESPERTAR: sin cama (removeda), bit sleep limpio", wake, ALL);
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02X ", b));
        }
        return sb.toString().trim();
    }
}
