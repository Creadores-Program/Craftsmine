package org.CreadoresProgram.Craftsmine;

import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;

/**
 * Regresion del ClientboundMapItemDataPacket (datapacket de mapa) para 41-112.
 *
 * Entrada v113 tal como la produce Nukkit-MOT ClientboundMapItemDataPacket.encode() rama legacy
 * (protocol 113 < 2168), bytecode verificado del jar MOT-SNAPSHOT:
 * mapId VarLong zigzag + uVarInt update [SIN dimensionId: solo >=137, bc 770-788] +
 * [eids 0x08] + [escala si update&0x0E] + [0x04: trackedObjects + decoraciones] +
 * [0x02: VarInt w/h/x/y + colores uVarInt toABGR hasta el fin del paquete (SIN count: solo >=137,
 * bc 1156-1181)]. La respuesta tipica del nucleo (ItemMap.trySendImage) es update=0x02 con
 * w=h=128, x=z=0, scale=0 y 16384 colores: exactamente el paquete que llega al traductor.
 *
 * Referencias de destino:
 * - 41-84 (<90): MySoft ClientboundMapItemDataPacket.php L85/L130-146/L195-199/L210-217/L243-247/
 *   L253-257/L261-265/L269/L280-284/L287-296 y NetworkBinaryStream.php L102-105 (ShortString),
 *   L1075-1090 (EntityUniqueId <90 = LongBE); Multiversion-014 legacy p70/p84 L53-81 (LongBE + IntBE
 *   + RGBA crudo 4 bytes/color). Sin dimensionId, sin eids, sin trackedObjects, sin count.
 * - 90-112: MySoft mismo archivo (>=90 usa VarInts; <135 sin dimensionId, sin trackedObjects,
 *   sin count, decoracion packed VarInt + LInt ARGB, colores uVarInt).
 * - 113: no se traduce (LegacyPipelineHandler.java:94-97); reenvio identico.
 */
class MapItemDataOutboundTest {

    /** Constructor del paquete v113 con el layout exacto del encode() legacy de Nukkit-MOT (P113). */
    private static final class V113Map {
        final LegacyStream w = LegacyStream.writer(64);

        V113Map(long mapId, int update) {
            w.writeByte(ProtocolInfo_v113.CLIENTBOUND_MAP_ITEM_DATA_PACKET & 0xFF);
            w.writeVarLong(mapId); // putVarLong zigzag (bc 6-13)
            w.writeUnsignedVarInt(update); // bc 764-767
        }

        byte[] packet() {
            return w.toByteArray();
        }
    }

    private PacketTranslator.OutboundResult translate(byte[] v113, LegacyProtocol dst) {
        PacketTranslator.OutboundResult res = PacketTranslator.translateOutbound(v113, dst, true);
        assertFalse(res.suppress(), dst.name());
        assertNotNull(res.legacyPacket(), dst.name());
        return res;
    }

    /** Paquete tipico del nucleo (ItemMap.trySendImage): solo textura 128x128 + 3 colores toABGR. */
    private byte[] textureOnlyV113() {
        V113Map p = new V113Map(0x1234L, 0x02);
        p.w.writeByte(0); // scale (bc 883-891: presente con update&0x0E)
        p.w.writeVarInt(128); // width
        p.w.writeVarInt(128); // height
        p.w.writeVarInt(0); // offsetX
        p.w.writeVarInt(0); // offsetZ
        // SIN count de colores (solo >=137): los 3 colores van seguidos hasta el fin del paquete
        p.w.writeUnsignedVarInt((int) 0xFF0000FFL); // toABGR de alpha=FF, azul
        p.w.writeUnsignedVarInt(0x7F408010); // toABGR arbitrario
        p.w.writeUnsignedVarInt(1);
        return p.packet();
    }

    @Test
    void textureOnlyPacketIsTranslatedTo014015Layout() {
        byte[] v113 = textureOnlyV113();
        for (LegacyProtocol dst : new LegacyProtocol[]{LegacyProtocol.PROTOCOL_41, LegacyProtocol.PROTOCOL_60,
                LegacyProtocol.PROTOCOL_70, LegacyProtocol.PROTOCOL_81, LegacyProtocol.PROTOCOL_84}) {
            PacketTranslator.OutboundResult res = translate(v113, dst);
            LegacyStream r = LegacyStream.reader(res.legacyPacket());
            int pid = r.readByte();
            int expectedPid = dst.getFamily() == LegacyProtocol.Family.V0_14 ? 0xC6 : 0x3B;
            assertEquals(expectedPid, pid, dst.name());
            assertEquals(0x1234L, r.readLongBE(), dst.name() + " mapId LongBE");
            assertEquals(0x02, r.readIntBE(), dst.name() + " update IntBE");
            // No dimensionId ni count de colores: escala inmediatamente tras el update
            assertEquals(0, r.readByte(), dst.name() + " scale");
            assertEquals(128, r.readIntBE(), dst.name() + " width");
            assertEquals(128, r.readIntBE(), dst.name() + " height");
            assertEquals(0, r.readIntBE(), dst.name() + " offsetX");
            assertEquals(0, r.readIntBE(), dst.name() + " offsetZ");
            // LInt(ABGR) = bytes R,G,B,A en ese orden (RGBA crudo p70/p84 L67-76)
            int c0 = r.readIntLE();
            int c1 = r.readIntLE();
            int c2 = r.readIntLE();
            assertEquals((int) 0xFF0000FFL, c0, dst.name() + " color0");
            assertEquals(0x7F408010, c1, dst.name() + " color1");
            assertEquals(1, c2, dst.name() + " color2");
            assertEquals(0, r.remaining(), dst.name() + " sin bytes extra");
        }
    }

    @Test
    void textureOnlyPacketIsTranslatedTo90112Layout() {
        byte[] v113 = textureOnlyV113();
        for (LegacyProtocol dst : new LegacyProtocol[]{LegacyProtocol.PROTOCOL_90, LegacyProtocol.PROTOCOL_91,
                LegacyProtocol.PROTOCOL_100, LegacyProtocol.PROTOCOL_102, LegacyProtocol.PROTOCOL_105,
                LegacyProtocol.PROTOCOL_110, LegacyProtocol.PROTOCOL_112}) {
            PacketTranslator.OutboundResult res = translate(v113, dst);
            LegacyStream r = LegacyStream.reader(res.legacyPacket());
            int pid = r.readByte();
            int expectedPid = dst.getFamily() == LegacyProtocol.Family.V0_16 ? 0x41
                    : (dst.getProtocol() <= 102 ? 0x42 : 0x43);
            assertEquals(expectedPid, pid, dst.name());
            assertEquals(0x1234L, r.readVarLong(), dst.name() + " mapId VarLong zigzag");
            assertEquals(0x02, r.readUnsignedVarInt(), dst.name() + " update uVarInt");
            // Sin dimensionId y sin count: escala inmediatamente tras el update
            assertEquals(0, r.readByte(), dst.name() + " scale");
            assertEquals(128, r.readVarInt(), dst.name() + " width");
            assertEquals(128, r.readVarInt(), dst.name() + " height");
            assertEquals(0, r.readVarInt(), dst.name() + " offsetX");
            assertEquals(0, r.readVarInt(), dst.name() + " offsetZ");
            assertEquals(0xFF0000FFL, r.readUnsignedVarInt() & 0xFFFFFFFFL, dst.name() + " color0");
            assertEquals(0x7F408010, r.readUnsignedVarInt(), dst.name() + " color1");
            assertEquals(1, r.readUnsignedVarInt(), dst.name() + " color2");
            assertEquals(0, r.remaining(), dst.name() + " sin bytes extra");
        }
    }

    /** Paquete con eids + trackedObjects + decoraciones + textura: ejercita el descarte de secciones 113. */
    @Test
    void fullPacketDropsLegacyInexistentSectionsAndRepacksDecorations() {
        V113Map p = new V113Map(77L, 0x02 | 0x04 | 0x08);
        p.w.writeUnsignedVarInt(2); // eids.length (L162-166)
        p.w.writeVarLong(9L);
        p.w.writeVarLong(-3L);
        p.w.writeByte(2); // scale (L168: presente con 0x08|0x02|0x04)
        // trackedEntities (L172-183): 1 bloque + 1 entidad
        p.w.writeUnsignedVarInt(2);
        p.w.writeIntLE(1); // TYPE_BLOCK
        p.w.writeVarInt(-64); // x zigzag
        p.w.writeUnsignedVarInt(65); // y
        p.w.writeVarInt(64); // z zigzag
        p.w.writeIntLE(0); // TYPE_ENTITY
        p.w.writeVarLong(4242L);
        // decoraciones modernas (L185-193)
        p.w.writeUnsignedVarInt(1);
        p.w.writeByte(3); // icon
        p.w.writeByte(5); // rotation
        p.w.writeByte(-12); // offsetX
        p.w.writeByte(34); // offsetZ
        p.w.writeString(LegacyProtocol.PROTOCOL_113, "base");
        p.w.writeUnsignedVarInt((int) 0xFF00FF00L); // ARGB
        // textura
        p.w.writeVarInt(2); // w
        p.w.writeVarInt(1); // h
        p.w.writeVarInt(3); // offsetX
        p.w.writeVarInt(4); // offsetZ
        // SIN count de colores (solo >=137): los colores van seguidos hasta el fin del paquete
        p.w.writeUnsignedVarInt(7);
        byte[] v113 = p.packet();

        // --- 41-84: sin eids, sin trackedObjects, decoracion IntBE packed + ShortString + LInt ARGB
        PacketTranslator.OutboundResult res41 = translate(v113, LegacyProtocol.PROTOCOL_70);
        LegacyStream r = LegacyStream.reader(res41.legacyPacket());
        assertEquals(0xC6, r.readByte(), "pid 0.14");
        assertEquals(77L, r.readLongBE(), "mapId");
        assertEquals(0x02 | 0x04, r.readIntBE(), "update sin bit 0x08");
        assertEquals(2, r.readByte(), "scale (0x02|0x04 presente)");
        assertEquals(1, r.readIntBE(), "decCount IntBE");
        assertEquals((3 << 4) | 5, r.readIntBE(), "weird IntBE icono<<4|rot");
        assertEquals(0xF4, r.readByte(), "offsetX");
        assertEquals(34, r.readByte(), "offsetZ");
        int labelLen = r.readShortBE();
        assertEquals(4, labelLen, "label ShortString len");
        assertEquals("base", new String(r.readBytes(labelLen), java.nio.charset.StandardCharsets.UTF_8));
        assertEquals((int) 0xFF00FF00L, r.readIntLE(), "ARGB LInt");
        assertEquals(2, r.readIntBE(), "w");
        assertEquals(1, r.readIntBE(), "h");
        assertEquals(3, r.readIntBE(), "xOff");
        assertEquals(4, r.readIntBE(), "yOff");
        assertEquals(7, r.readIntLE(), "color");
        assertEquals(0, r.remaining(), "sin bytes extra");

        // --- 90-112: eids conservados, trackedObjects descartados, decoracion VarInt packed + String
        PacketTranslator.OutboundResult res105 = translate(v113, LegacyProtocol.PROTOCOL_105);
        LegacyStream r2 = LegacyStream.reader(res105.legacyPacket());
        assertEquals(0x43, r2.readByte(), "pid 1.0.5");
        assertEquals(77L, r2.readVarLong(), "mapId");
        assertEquals(0x02 | 0x04 | 0x08, r2.readUnsignedVarInt(), "update con 0x08");
        assertEquals(2, r2.readUnsignedVarInt(), "eidCount");
        assertEquals(9L, r2.readVarLong(), "eid0");
        assertEquals(-3L, r2.readVarLong(), "eid1");
        assertEquals(2, r2.readByte(), "scale");
        assertEquals(1, r2.readUnsignedVarInt(), "decCount uVarInt");
        assertEquals((3 << 4) | 5, r2.readVarInt(), "weird VarInt");
        assertEquals(0xF4, r2.readByte(), "offsetX");
        assertEquals(34, r2.readByte(), "offsetZ");
        int labelLen2 = r2.readUnsignedVarInt();
        assertEquals(4, labelLen2, "label String len");
        assertEquals("base", new String(r2.readBytes(labelLen2), java.nio.charset.StandardCharsets.UTF_8));
        assertEquals((int) 0xFF00FF00L, r2.readIntLE(), "ARGB LInt");
        assertEquals(2, r2.readVarInt(), "w");
        assertEquals(1, r2.readVarInt(), "h");
        assertEquals(3, r2.readVarInt(), "xOff");
        assertEquals(4, r2.readVarInt(), "yOff");
        assertEquals(7, r2.readUnsignedVarInt(), "color uVarInt");
        assertEquals(0, r2.remaining(), "sin bytes extra");
    }

    /** Solo eids (0x08): <90 debe quitar bit y byte de escala del 113; 90-112 conserva eids sin escala. */
    @Test
    void entitiesOnlyPacketStripsFlagOn014015AndScaleOnBothRanges() {
        V113Map p = new V113Map(5L, 0x08);
        p.w.writeUnsignedVarInt(1);
        p.w.writeVarLong(11L);
        p.w.writeByte(3); // scale del 113 (presente por 0x08)
        byte[] v113 = p.packet();

        PacketTranslator.OutboundResult res41 = translate(v113, LegacyProtocol.PROTOCOL_84);
        LegacyStream r = LegacyStream.reader(res41.legacyPacket());
        assertEquals(0x3B, r.readByte(), "pid 0.15");
        assertEquals(5L, r.readLongBE(), "mapId");
        assertEquals(0, r.readIntBE(), "update limpia de 0x08 y sin escala en salida");
        assertEquals(0, r.remaining(), "solo mapId+type");

        PacketTranslator.OutboundResult res91 = translate(v113, LegacyProtocol.PROTOCOL_91);
        LegacyStream r2 = LegacyStream.reader(res91.legacyPacket());
        assertEquals(0x41, r2.readByte(), "pid 0.16");
        assertEquals(5L, r2.readVarLong(), "mapId");
        assertEquals(0x08, r2.readUnsignedVarInt(), "update conserva 0x08");
        assertEquals(1, r2.readUnsignedVarInt(), "eidCount");
        assertEquals(11L, r2.readVarLong(), "eid");
        // 90-112 (<140) no lleva escala con update solo-eids (MySoft L105-112)
        assertEquals(0, r2.remaining(), "sin escala con solo 0x08");
    }

    /** 113 nunca se traduce: el paquete debe reenviarse byte-identico (guard explicito). */
    @Test
    void protocol113IsForwardedUntranslated() {
        byte[] v113 = textureOnlyV113();
        PacketTranslator.OutboundResult res = translate(v113, LegacyProtocol.PROTOCOL_113);
        assertArrayEquals(v113, res.legacyPacket(), "113 debe reenviarse sin cambios");
    }
}
