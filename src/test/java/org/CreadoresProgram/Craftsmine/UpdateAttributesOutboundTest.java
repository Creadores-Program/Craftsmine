package org.CreadoresProgram.Craftsmine;

import cn.nukkit.entity.Attribute;
import cn.nukkit.network.protocol.UpdateAttributesPacket;
import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;

/**
 * Verificacion independiente de translateUpdateAttributesOutbound contra el encoder real de
 * Nukkit-MOT P113 (UpdateAttributesPacket.encode: putEntityRuntimeId -> putUnsignedVarLong post
 * commit 98a0c7f) y el formato binario de MySoft / Multiversion-API / Nukkit-Retro para
 * P41-70, P80-84 y P90-112.
 */
class UpdateAttributesOutboundTest {

    /**
     * Simula exactamente lo que emite Nukkit-MOT P113 (UpdateAttributesPacket.encode,
     * rama protocol < v1_2_0 post commit 98a0c7f): putEntityRuntimeId -> putUnsignedVarLong(eid)
     * + putUnsignedVarInt(count) + por atributo: putLFloat(min/max/value/default), putString(name).
     */
    private byte[] buildV113Packet(long entityId, Object[][] attrs) {
        LegacyStream w = LegacyStream.writer(128);
        w.writeByte(ProtocolInfo_v113.UPDATE_ATTRIBUTES_PACKET & 0xFF);
        w.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, entityId); // putEntityRuntimeId = UnsignedVarLong
        w.writeUnsignedVarInt(attrs.length);
        for (Object[] a : attrs) {
            w.writeFloatLE((float) a[0]); // min (LFloat)
            w.writeFloatLE((float) a[1]); // max (LFloat)
            w.writeFloatLE((float) a[2]); // current (LFloat)
            w.writeFloatLE((float) a[3]); // default (LFloat)
            w.writeString(LegacyProtocol.PROTOCOL_113, (String) a[4]);
        }
        return w.toByteArray();
    }

    /**
     * P80-84 (0.15.0 - 0.15.10, MySoft getAttributeList < 90): getShort(count) + getFloat BE
     * min/max/current + getShortString(name). Entity id: Long BE sin zigzag coincidiendo con StartGame.
     */
    @Test
    void testPre90FormatMatchesMySoftAndPreservesEntityId() {
        for (long eid : new long[]{1L, 2L, 5L, 300L}) {
            byte[] v113 = buildV113Packet(eid, new Object[][]{
                    {0f, 20f, 14.5f, 20f, "minecraft:health"},
                    {0f, 20f, 17f, 20f, "minecraft:player.hunger"},
                    {0f, 20f, 5f, 5f, "minecraft:player.saturation"}
            });

            for (LegacyProtocol dst : new LegacyProtocol[]{
                    LegacyProtocol.PROTOCOL_80, LegacyProtocol.PROTOCOL_81,
                    LegacyProtocol.PROTOCOL_82, LegacyProtocol.PROTOCOL_83, LegacyProtocol.PROTOCOL_84}) {
                PacketTranslator.OutboundResult res =
                        PacketTranslator.translateOutbound(v113, dst, true);
                assertFalse(res.suppress(), "suprimido para " + dst);
                assertNotNull(res.legacyPacket(), "null para " + dst);

                LegacyStream r = LegacyStream.reader(res.legacyPacket());
                // ID legado 0x1A (PacketsIds81 UPDATE_ATTRIBUTES_PACKET)
                assertEquals(0x1A, r.readByte(), "pid para " + dst);
                // EntityRuntimeId <90 = Long BE igual al entityId real de Nukkit-MOT (1, 2, 5, 300)
                assertEquals(eid, r.readEntityRuntimeId(dst), "eid para " + dst);
                // count = Short BE
                assertEquals(3, r.readShortBE(), "count para " + dst);

                assertEquals(0f, r.readFloatBE());
                assertEquals(20f, r.readFloatBE());
                assertEquals(14.5f, r.readFloatBE());
                assertEquals("generic.health", r.readString(dst));

                assertEquals(0f, r.readFloatBE());
                assertEquals(20f, r.readFloatBE());
                assertEquals(17f, r.readFloatBE());
                assertEquals("player.hunger", r.readString(dst));

                assertEquals(0f, r.readFloatBE());
                assertEquals(20f, r.readFloatBE());
                assertEquals(5f, r.readFloatBE());
                assertEquals("player.saturation", r.readString(dst));

                assertEquals(0, r.remaining(), "bytes restantes para " + dst);
            }
        }
    }

    /**
     * P90-107 (MySoft >= 90): getUnsignedVarInt(count) + getLFloat min/max/current/default
     * + getString(name). Entity id: getEntityRuntimeId >= 90 = UnsignedVarLong igual al jugador real.
     */
    @Test
    void test90Through107FormatMatchesMySoftAndPreservesEntityId() {
        for (long eid : new long[]{1L, 2L, 300L}) {
            byte[] v113 = buildV113Packet(eid, new Object[][]{
                    {0f, 20f, 14.5f, 20f, "minecraft:health"},
                    {0f, 20f, 12f, 20f, "minecraft:player.hunger"},
                    {0f, 1024f, 0f, 0f, "minecraft:luck"} // luck existe en P90+ (AttributeNameIds PROTOCOL_90)
            });

            for (LegacyProtocol dst : new LegacyProtocol[]{
                    LegacyProtocol.PROTOCOL_90, LegacyProtocol.PROTOCOL_91,
                    LegacyProtocol.PROTOCOL_92, LegacyProtocol.PROTOCOL_100, LegacyProtocol.PROTOCOL_101,
                    LegacyProtocol.PROTOCOL_102,
                    LegacyProtocol.PROTOCOL_105, LegacyProtocol.PROTOCOL_106, LegacyProtocol.PROTOCOL_107}) {
                PacketTranslator.OutboundResult res = PacketTranslator.translateOutbound(v113, dst, true);
                assertFalse(res.suppress(), "suprimido para " + dst);
                assertNotNull(res.legacyPacket(), "null para " + dst);

                LegacyStream r = LegacyStream.reader(res.legacyPacket());
                // ID legado: 0x1F para V0_16/V1_0_x (PacketsIds91/100/102/105)
                assertEquals(0x1F, r.readByte(), "pid para " + dst);
                // EntityRuntimeId >= 90 = UnsignedVarLong (eid=1 NO debe corromperse a 18446744073709551615)
                assertEquals(eid, r.readEntityRuntimeId(dst), "eid para " + dst);
                assertEquals(3, r.readUnsignedVarInt());

                assertEquals(0f, r.readFloatLE());
                assertEquals(20f, r.readFloatLE());
                assertEquals(14.5f, r.readFloatLE());
                assertEquals(20f, r.readFloatLE());
                assertEquals("minecraft:health", r.readString(dst));

                assertEquals(0f, r.readFloatLE());
                assertEquals(20f, r.readFloatLE());
                assertEquals(12f, r.readFloatLE());
                assertEquals(20f, r.readFloatLE());
                assertEquals("minecraft:player.hunger", r.readString(dst));

                assertEquals(0f, r.readFloatLE());
                assertEquals(1024f, r.readFloatLE());
                assertEquals(0f, r.readFloatLE());
                assertEquals(0f, r.readFloatLE());
                assertEquals("minecraft:luck", r.readString(dst));

                assertEquals(0, r.remaining(), "bytes restantes para " + dst);
            }
        }
    }

    /**
     * P110-112 (V1_1_0_EARLY, IDs v110): UPDATE_ATTRIBUTES = 0x1E, mismo formato >= 90.
     */
    @Test
    void test110Through112FormatMatchesMySoftAndPreservesEntityId() {
        for (long eid : new long[]{1L, 2L, 300L}) {
            byte[] v113 = buildV113Packet(eid, new Object[][]{
                    {0f, 20f, 16f, 20f, "minecraft:health"},
                    {0f, 20f, 18f, 20f, "minecraft:player.hunger"}
            });

            for (LegacyProtocol dst : new LegacyProtocol[]{
                    LegacyProtocol.PROTOCOL_110, LegacyProtocol.PROTOCOL_111, LegacyProtocol.PROTOCOL_112}) {
                PacketTranslator.OutboundResult res = PacketTranslator.translateOutbound(v113, dst, true);
                assertFalse(res.suppress());
                assertNotNull(res.legacyPacket());

                LegacyStream r = LegacyStream.reader(res.legacyPacket());
                assertEquals(0x1E, r.readByte(), "pid para " + dst); // PacketsIds110
                assertEquals(eid, r.readEntityRuntimeId(dst), "eid para " + dst);
                assertEquals(2, r.readUnsignedVarInt());

                assertEquals(0f, r.readFloatLE());
                assertEquals(20f, r.readFloatLE());
                assertEquals(16f, r.readFloatLE());
                assertEquals(20f, r.readFloatLE());
                assertEquals("minecraft:health", r.readString(dst));

                assertEquals(0f, r.readFloatLE());
                assertEquals(20f, r.readFloatLE());
                assertEquals(18f, r.readFloatLE());
                assertEquals(20f, r.readFloatLE());
                assertEquals("minecraft:player.hunger", r.readString(dst));

                assertEquals(0, r.remaining());
            }
        }
    }

    /**
     * Verificacion con el UpdateAttributesPacket real de Nukkit-MOT (protocol = 113)
     * para confirmar paridad binaria de cable con el servidor real en 80-84 y 90-112.
     */
    @Test
    void testRealNukkitMotUpdateAttributesPacketWireParity() {
        Attribute.init();
        UpdateAttributesPacket pk = new UpdateAttributesPacket() {
            @Override
            public cn.nukkit.network.protocol.DataPacket reset() {
                this.setBuffer(new byte[0], 0);
                this.putByte(ProtocolInfo_v113.UPDATE_ATTRIBUTES_PACKET);
                return this;
            }
        };
        pk.protocol = 113;
        pk.entityId = 1L;
        pk.entries = new Attribute[]{
                Attribute.getAttribute(Attribute.MAX_HEALTH).setValue(13.5f),
                Attribute.getAttribute(Attribute.MAX_HUNGER).setValue(11f).setDefaultValue(20f)
        };
        pk.encode();
        byte[] rawNukkit = pk.getBuffer();

        PacketTranslator.OutboundResult res84 =
                PacketTranslator.translateOutbound(rawNukkit, LegacyProtocol.PROTOCOL_84, true);
        LegacyStream r84 = LegacyStream.reader(res84.legacyPacket());
        assertEquals(0x1A, r84.readByte());
        assertEquals(1L, r84.readLongBE());
        assertEquals(2, r84.readShortBE());
        assertEquals(0f, r84.readFloatBE());
        assertEquals(20f, r84.readFloatBE());
        assertEquals(13.5f, r84.readFloatBE());
        assertEquals("generic.health", r84.readString(LegacyProtocol.PROTOCOL_84));
        assertEquals(0f, r84.readFloatBE());
        assertEquals(20f, r84.readFloatBE());
        assertEquals(11f, r84.readFloatBE());
        assertEquals("player.hunger", r84.readString(LegacyProtocol.PROTOCOL_84));
        assertEquals(0, r84.remaining());

        PacketTranslator.OutboundResult res105 =
                PacketTranslator.translateOutbound(rawNukkit, LegacyProtocol.PROTOCOL_105, true);
        LegacyStream r105 = LegacyStream.reader(res105.legacyPacket());
        assertEquals(0x1F, r105.readByte());
        assertEquals(1L, r105.readUnsignedVarLong());
        assertEquals(2, r105.readUnsignedVarInt());
        assertEquals(0f, r105.readFloatLE());
        assertEquals(20f, r105.readFloatLE());
        assertEquals(13.5f, r105.readFloatLE());
        assertEquals(20f, r105.readFloatLE());
        assertEquals("minecraft:health", r105.readString(LegacyProtocol.PROTOCOL_105));
        assertEquals(0f, r105.readFloatLE());
        assertEquals(20f, r105.readFloatLE());
        assertEquals(11f, r105.readFloatLE());
        assertEquals(20f, r105.readFloatLE());
        assertEquals("minecraft:player.hunger", r105.readString(LegacyProtocol.PROTOCOL_105));
        assertEquals(0, r105.remaining());

        // 0.14.x (41-70): paridad de cable con el eid crudo de StartGamePacket. El paquete real
        // v113 codifica el eid con putEntityRuntimeId (UnsignedVarLong, byte 0x01 para eid=1
        // tanto pre como post commit) y translateUpdateAttributesOutbound debe re-exponer el
        // valor real 1L en el longBE del wire 0.14 — no un eid unzigzag inexistente.
        PacketTranslator.OutboundResult res70 =
                PacketTranslator.translateOutbound(rawNukkit, LegacyProtocol.PROTOCOL_70, true);
        LegacyStream r70 = LegacyStream.reader(res70.legacyPacket());
        assertEquals(0xA6, r70.readByte());
        assertEquals(1L, r70.readLongBE());
        assertEquals(2, r70.readShortBE());
        assertEquals(0f, r70.readFloatBE());
        assertEquals(20f, r70.readFloatBE());
        assertEquals(13.5f, r70.readFloatBE());
        assertEquals("generic.health", r70.readString(LegacyProtocol.PROTOCOL_70));
        assertEquals(0f, r70.readFloatBE());
        assertEquals(20f, r70.readFloatBE());
        assertEquals(11f, r70.readFloatBE());
        assertEquals("player.hunger", r70.readString(LegacyProtocol.PROTOCOL_70));
        assertEquals(0, r70.remaining());
    }

    /**
     * Regresion 0.14.x (41-70): el eid de UpdateAttributes fluye crudo y coincide con el eid
     * real de StartGamePacket en 0.14.x (post commit 98a0c7f ya no se conserva la lectura
     * zigzag del workaround pre-commit, que escribia un eid inexistente y desincronizaba vida).
     */
    @Test
    void test014ParityUnchanged() {
        byte[] v113 = buildV113Packet(1L, new Object[][]{
                {0f, 20f, 18f, 20f, "minecraft:health"}
        });
        for (LegacyProtocol dst : new LegacyProtocol[]{
                LegacyProtocol.PROTOCOL_41, LegacyProtocol.PROTOCOL_45, LegacyProtocol.PROTOCOL_70}) {
            PacketTranslator.OutboundResult res = PacketTranslator.translateOutbound(v113, dst, true);
            assertFalse(res.suppress());
            LegacyStream r = LegacyStream.reader(res.legacyPacket());
            assertEquals(0xA6, r.readByte());
            assertEquals(1L, r.readLongBE()); // mismo wire eid crudo que translateStartGameOutbound en 0.14.x
            assertEquals(1, r.readShortBE());
            assertEquals(0f, r.readFloatBE());
            assertEquals(20f, r.readFloatBE());
            assertEquals(18f, r.readFloatBE());
            assertEquals("generic.health", r.readString(dst));
            assertEquals(0, r.remaining());
        }
    }

    /**
     * Atributos desconocidos para <90 (p.ej. minecraft:luck, minecraft:fall_damage)
     * deben filtrarse y NO romper el stream para los atributos restantes.
     */
    @Test
    void testUnknownAttributesFilteredPre90() {
        byte[] v113 = buildV113Packet(9L, new Object[][]{
                {0f, 1024f, 3f, 0f, "minecraft:luck"},           // no existe en P81
                {0f, 20f, 15f, 20f, "minecraft:health"},          // existe
                {0f, 340282346638528859811704183484516925440f, 1f, 1f, "minecraft:fall_damage"} // no existe en P81
        });
        PacketTranslator.OutboundResult res =
                PacketTranslator.translateOutbound(v113, LegacyProtocol.PROTOCOL_81, true);
        assertFalse(res.suppress());
        LegacyStream r = LegacyStream.reader(res.legacyPacket());
        assertEquals(0x1A, r.readByte());
        assertEquals(9L, r.readEntityUniqueId(LegacyProtocol.PROTOCOL_81));
        assertEquals(1, r.readShortBE()); // solo health sobrevive
        assertEquals(0f, r.readFloatBE());
        assertEquals(20f, r.readFloatBE());
        assertEquals(15f, r.readFloatBE());
        assertEquals("generic.health", r.readString(LegacyProtocol.PROTOCOL_81));
        assertEquals(0, r.remaining());
    }
}
