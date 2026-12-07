package org.CreadoresProgram.Craftsmine;

import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;

/**
 * Regresion de la explosion en 0.14.x (41-70): sintesis de la ExplodePacket de era (0xA1).
 *
 * <p>Nukkit-MOT nunca emite ExplodePacket en su Explosion (la clase solo se registra en el pool
 * v113, Network.java:612, sin uso en el nucleo), mientras que toda explosion de era la lleva
 * (Nukkit-Retro Explosion.java:197-203, MySoft Explosion.php:269-274, Multiversion-014
 * AnyVersionManager.php:239-251). El puente la sintetiza desde el LevelEventPacket v113 de la
 * particula HugeExplodeSeed que Nukkit-MOT emite en cada explosion (Explosion.java:404) con
 * evid = 0x4000|16 (Particle.getStandardMultiversionId(113, TYPE_HUGE_EXPLODE_SEED=17) = 16).
 *
 * <p>Formato de era verificado byte a byte contra Multiversion-014 legacy/p70/ExplodePacket.php:50-64:
 * pid 0xA1 + x/y/z/radius FloatBE + IntBE(count) + registros de 3 bytes.
 */
class Explosion014RegressionTest {

    private static final int EXPLOSION_SEED_EVID_V113 = 0x4000 | 16;

    /** LevelEventPacket v113 tal como lo codifica Nukkit-MOT: VarInt evid + Vector3f + VarInt data. */
    private byte[] levelEventV113(int evid, float x, float y, float z, int data) {
        LegacyStream w = LegacyStream.writer(24);
        w.writeByte(ProtocolInfo_v113.LEVEL_EVENT_PACKET & 0xFF);
        w.writeVarInt(evid);
        w.writeVector3(LegacyProtocol.PROTOCOL_113, x, y, z);
        w.writeVarInt(data);
        return w.toByteArray();
    }

    private byte[] hugeExplodeSeedV113(float x, float y, float z) {
        return levelEventV113(EXPLOSION_SEED_EVID_V113, x, y, z, 0);
    }

    private static final int[] P014 = {41, 45, 46, 60, 70};

    @Test
    void explosionParticleSynthesizesEraExplodePacketOn014() {
        for (int proto : P014) {
            LegacyProtocol dst = LegacyProtocol.resolve(proto);
            byte[] explode = LegacyStream.trySynthesizeExplosion014(hugeExplodeSeedV113(10.5f, 64.25f, -12.0f), dst);
            assertNotNull(explode, "debe sintetizarse para proto=" + proto);

            // p70 ExplodePacket: pid 0xA1 + 4 FloatBE + IntBE(count) = 21 bytes exactos
            assertEquals(21, explode.length, "tamano exacto p70 proto=" + proto);
            LegacyStream r = LegacyStream.reader(explode);
            assertEquals(0xA1, r.readByte(), "pid proto=" + proto);
            assertEquals(10.5f, r.readFloatBE(), 0.0001f, "x proto=" + proto);
            assertEquals(64.25f, r.readFloatBE(), 0.0001f, "y proto=" + proto);
            assertEquals(-12.0f, r.readFloatBE(), 0.0001f, "z proto=" + proto);
            assertEquals(4.0f, r.readFloatBE(), 0.0001f, "radio por defecto proto=" + proto);
            assertEquals(0, r.readIntBE(), "records=0 (era valida) proto=" + proto);
            assertEquals(0, r.remaining(), "sin bytes extra proto=" + proto);
        }
    }

    @Test
    void noSynthesisOutside014() {
        // 80-84 (0.15.x), 90-112 (0.16-1.1.x) y 113 (canonico) permanecen intactos
        for (LegacyProtocol dst : new LegacyProtocol[]{
                LegacyProtocol.PROTOCOL_80, LegacyProtocol.PROTOCOL_81, LegacyProtocol.PROTOCOL_84,
                LegacyProtocol.PROTOCOL_90, LegacyProtocol.PROTOCOL_100, LegacyProtocol.PROTOCOL_110,
                LegacyProtocol.PROTOCOL_113}) {
            assertNull(
                    LegacyStream.trySynthesizeExplosion014(hugeExplodeSeedV113(10f, 64f, 10f), dst),
                    "no debe sintetizarse para " + dst.name()
            );
        }
        assertNull(LegacyStream.trySynthesizeExplosion014(hugeExplodeSeedV113(10f, 64f, 10f), null),
                "dst nulo tolerado");
    }

    @Test
    void onlyTheExplosionParticleTriggersSynthesis() {
        // TNT prime (1005), sonido de explosion (3501) y otras particulas 0x4000|pid NO son el
        // disparador: solo evid 0x4000|16 (HugeExplodeSeed en el alambre v113).
        int[] nonTriggers = {1005, 3501, 0x4000 | 5, 0x4000 | 15, 0x4000 | 17, 2001, 3001};
        for (int evid : nonTriggers) {
            assertNull(
                    LegacyStream.trySynthesizeExplosion014(levelEventV113(evid, 10f, 64f, 10f, 0), LegacyProtocol.PROTOCOL_70),
                    "evid " + evid + " no debe disparar la sintesis"
            );
        }
        // Sub-paquetes truncados o de otro tipo tampoco
        assertNull(LegacyStream.trySynthesizeExplosion014(
                new byte[]{(byte) (ProtocolInfo_v113.LEVEL_EVENT_PACKET & 0xFF), (byte) 0xC2, (byte) 0x80},
                LegacyProtocol.PROTOCOL_70), "payload truncado tolerado");
        assertNull(LegacyStream.trySynthesizeExplosion014(
                new byte[]{(byte) (ProtocolInfo_v113.PLAY_SOUND_PACKET & 0xFF), 0x00, 0x00, 0x00, 0x00, 0x00,
                        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00},
                LegacyProtocol.PROTOCOL_70), "pid ajeno tolerado");
    }

    @Test
    void particleEventTranslationUnchangedByTheSynthesis() {
        // El LevelEvent de la particula sigue traduciendose igual (0xA2 + 0x4000|15 de era +
        // 3 FloatBE + IntBE data): la sintesis es aditiva, no sustituye la particula.
        PacketTranslator.OutboundResult res = PacketTranslator.translateOutbound(
                hugeExplodeSeedV113(10f, 64f, 10f), LegacyProtocol.PROTOCOL_70, true);
        assertFalse(res.suppress());
        LegacyStream r = LegacyStream.reader(res.legacyPacket());
        assertEquals(0xA2, r.readByte());
        assertEquals(0x4000 | 15, r.readShortBE(), "HUGE_EXPLODE_SEED de era (0x4000|15)");
        assertEquals(10f, r.readFloatBE(), 0.0001f);
        assertEquals(64f, r.readFloatBE(), 0.0001f);
        assertEquals(10f, r.readFloatBE(), 0.0001f);
        assertEquals(0, r.readIntBE());
        assertEquals(0, r.remaining());
    }

    @Test
    void genuineExplodePacketFromCoreStillPassesThrough() {
        // Si un plugin emite ExplodePacket_v113 (0x18: Vector3f + VarInt radius*32 +
        // UnsignedVarInt count + BlockVector3 por registro), la traduccion existente
        // (translateExplodeOutbound) sigue produciendo el formato p70 correcto.
        LegacyStream w = LegacyStream.writer(24);
        w.writeByte(ProtocolInfo_v113.EXPLODE_PACKET & 0xFF);
        w.writeVector3(LegacyProtocol.PROTOCOL_113, 10f, 64f, 10f);
        w.writeVarInt(4 * 32);
        w.writeUnsignedVarInt(1);
        w.writeBlockPosition(LegacyProtocol.PROTOCOL_113, 2, 1, -1);
        byte[] coreExplode = w.toByteArray();

        PacketTranslator.OutboundResult res = PacketTranslator.translateOutbound(
                coreExplode, LegacyProtocol.PROTOCOL_70, true);
        assertFalse(res.suppress());
        LegacyStream r = LegacyStream.reader(res.legacyPacket());
        assertEquals(0xA1, r.readByte());
        assertEquals(10f, r.readFloatBE(), 0.0001f);
        assertEquals(64f, r.readFloatBE(), 0.0001f);
        assertEquals(10f, r.readFloatBE(), 0.0001f);
        assertEquals(4.0f, r.readFloatBE(), 0.0001f);
        assertEquals(1, r.readIntBE());
        assertEquals(2, r.readByte());
        assertEquals(1, r.readByte());
        assertEquals(-1 & 0xFF, r.readByte() & 0xFF);
        assertEquals(0, r.remaining());
    }
}
