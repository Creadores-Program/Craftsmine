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
 * - 41-70 (familia V0_14, cliente 0.14.x REAL): ingenieria inversa de libminecraftpe.so MCPE 0.14.3
 *   (ClientboundMapItemDataPacket::write @ 0x0045A861 / read @ 0x0047468D): mapId LongBE;
 *   updateType IntBE CON bit 0x08 (lista de ids: [1 byte numMapIds = 1 + padres] + padres LongBE,
 *   quirk 0x0045A986); escala solo si updateType & 6; decoraciones = uint32 BE count + halfword BE
 *   2B (img&0xF)<<4|(rot&0xF) + x int8 + y int8 + uint16 BE len + label, SIN color por decoracion;
 *   textura IntBE w,h,x,y + width*height x uint32 ABGR little-endian en bruto (LInt ABGR =
 *   bytes R,G,B,A, identico a 0.15.x: MapInstance::updateTexture 0x00442C44 vuelca el uint32
 *   guardado tal cual al buffer de textura en orden de bytes RGBA).
 *   Sin dimensionId, sin trackedObjects, sin count de colores.
 * - 80-84 (MySoft ClientboundMapItemDataPacket.php L85/L130-146/L195-199/L210-217/L243-247/
 *   L253-257/L261-265/L269/L280-284/L287-296 y NetworkBinaryStream.php L102-105 (ShortString),
 *   L1075-1090 (EntityUniqueId <90 = LongBE); Multiversion-014 legacy p84 L53-81 (LongBE + IntBE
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

    /** Paquete de textura minimo: 2x2 con sus 4 colores toABGR (el cliente 0.14 lee w*h). */
    private byte[] textureOnlyV113() {
        V113Map p = new V113Map(0x1234L, 0x02);
        p.w.writeByte(0); // scale (bc 883-891: presente con update&0x0E)
        p.w.writeVarInt(2); // width
        p.w.writeVarInt(2); // height
        p.w.writeVarInt(0); // offsetX
        p.w.writeVarInt(0); // offsetZ
        // SIN count de colores (solo >=137): 4 colores van seguidos hasta el fin del paquete
        p.w.writeUnsignedVarInt((int) 0xFF0000FFL); // toABGR de alpha=FF, azul
        p.w.writeUnsignedVarInt(0x7F408010); // toABGR arbitrario
        p.w.writeUnsignedVarInt(1);
        p.w.writeUnsignedVarInt(0x11223344);
        return p.packet();
    }

    @Test
    void textureOnlyPacketIsTranslatedTo014015Layout() {
        byte[] v113 = textureOnlyV113();
        // 41-70 (0.14.3 real): colores = LInt ABGR en bruto, IDENTICO al 0.15.x. El v113 ya viaja
        // ABGR (Utils.toABGR) y el cliente de la era vuelca el uint32 tal cual a la textura
        // (updateTexture 0x00442C44-0x00442C70: sin swap, orden de bytes [R,G,B,A]).
        for (LegacyProtocol dst : new LegacyProtocol[]{LegacyProtocol.PROTOCOL_41, LegacyProtocol.PROTOCOL_60,
                LegacyProtocol.PROTOCOL_70}) {
            PacketTranslator.OutboundResult res = translate(v113, dst);
            LegacyStream r = LegacyStream.reader(res.legacyPacket());
            assertEquals(0xC6, r.readByte(), dst.name());
            assertEquals(0x1234L, r.readLongBE(), dst.name() + " mapId LongBE");
            assertEquals(0x02, r.readIntBE(), dst.name() + " update IntBE");
            assertEquals(0, r.readByte(), dst.name() + " scale");
            assertEquals(2, r.readIntBE(), dst.name() + " width");
            assertEquals(2, r.readIntBE(), dst.name() + " height");
            assertEquals(0, r.readIntBE(), dst.name() + " offsetX");
            assertEquals(0, r.readIntBE(), dst.name() + " offsetZ");
            // 0.14.3: LInt ABGR sin conversion (write 0x0045A861 vuelca el valor guardado)
            assertEquals((int) 0xFF0000FFL, r.readIntLE(), dst.name() + " color0");
            assertEquals(0x7F408010, r.readIntLE(), dst.name() + " color1");
            assertEquals(1, r.readIntLE(), dst.name() + " color2");
            assertEquals(0x11223344, r.readIntLE(), dst.name() + " color3");
            assertEquals(0, r.remaining(), dst.name() + " sin bytes extra");
        }
        // 81-84 (0.15.x, MySoft/Multiversion-014): RGBA crudo (sin cambios)
        for (LegacyProtocol dst : new LegacyProtocol[]{LegacyProtocol.PROTOCOL_81, LegacyProtocol.PROTOCOL_84}) {
            PacketTranslator.OutboundResult res = translate(v113, dst);
            LegacyStream r = LegacyStream.reader(res.legacyPacket());
            assertEquals(0x3B, r.readByte(), dst.name());
            assertEquals(0x1234L, r.readLongBE(), dst.name() + " mapId LongBE");
            assertEquals(0x02, r.readIntBE(), dst.name() + " update IntBE");
            assertEquals(0, r.readByte(), dst.name() + " scale");
            assertEquals(2, r.readIntBE(), dst.name() + " width");
            assertEquals(2, r.readIntBE(), dst.name() + " height");
            assertEquals(0, r.readIntBE(), dst.name() + " offsetX");
            assertEquals(0, r.readIntBE(), dst.name() + " offsetZ");
            // LInt(ABGR) = bytes R,G,B,A en ese orden (RGBA crudo p84 L67-76)
            int c0 = r.readIntLE();
            int c1 = r.readIntLE();
            int c2 = r.readIntLE();
            int c3 = r.readIntLE();
            assertEquals((int) 0xFF0000FFL, c0, dst.name() + " color0");
            assertEquals(0x7F408010, c1, dst.name() + " color1");
            assertEquals(1, c2, dst.name() + " color2");
            assertEquals(0x11223344, c3, dst.name() + " color3");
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
            assertEquals(2, r.readVarInt(), dst.name() + " width");
            assertEquals(2, r.readVarInt(), dst.name() + " height");
            assertEquals(0, r.readVarInt(), dst.name() + " offsetX");
            assertEquals(0, r.readVarInt(), dst.name() + " offsetZ");
            assertEquals(0xFF0000FFL, r.readUnsignedVarInt() & 0xFFFFFFFFL, dst.name() + " color0");
            assertEquals(0x7F408010, r.readUnsignedVarInt(), dst.name() + " color1");
            assertEquals(1, r.readUnsignedVarInt(), dst.name() + " color2");
            assertEquals(0x11223344, r.readUnsignedVarInt(), dst.name() + " color3");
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
        // SIN count de colores (solo >=137): w*h = 2 colores van seguidos hasta el fin del paquete
        p.w.writeUnsignedVarInt(7);
        p.w.writeUnsignedVarInt(8);
        byte[] v113 = p.packet();

        // --- 70 (0.14.3 real): bit 0x08 + lista de ids de era, halfword BE 2B, sin color por
        //     decoracion y colores ABGR LE en bruto. trackedObjects (>=135) se descarta igual.
        PacketTranslator.OutboundResult res41 = translate(v113, LegacyProtocol.PROTOCOL_70);
        LegacyStream r = LegacyStream.reader(res41.legacyPacket());
        assertEquals(0xC6, r.readByte(), "pid 0.14");
        assertEquals(77L, r.readLongBE(), "mapId");
        assertEquals(0x02 | 0x04 | 0x08, r.readIntBE(), "update CON bit 0x08 (lista de ids de la era)");
        assertEquals(3, r.readByte(), "numMapIds = 1 (el propio) + 2 padres");
        assertEquals(9L, r.readLongBE(), "padre 0 LongBE");
        assertEquals(-3L, r.readLongBE(), "padre 1 LongBE");
        assertEquals(2, r.readByte(), "scale (0x02|0x04 presente)");
        assertEquals(1, r.readIntBE(), "decCount IntBE");
        assertEquals((3 << 4) | 5, r.readShortBE(), "halfword BE 2B icono<<4|rot");
        assertEquals(0xF4, r.readByte(), "offsetX");
        assertEquals(34, r.readByte(), "offsetZ");
        int labelLen = r.readShortBE();
        assertEquals(4, labelLen, "label uint16 BE len");
        assertEquals("base", new String(r.readBytes(labelLen), java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(2, r.readIntBE(), "w");
        assertEquals(1, r.readIntBE(), "h");
        assertEquals(3, r.readIntBE(), "xOff");
        assertEquals(4, r.readIntBE(), "yOff");
        // 0.14.3: LInt ABGR en bruto (v113 color 7 ABGR -> 7 sin conversion)
        assertEquals(7, r.readIntLE(), "color0");
        assertEquals(8, r.readIntLE(), "color1");
        assertEquals(0, r.remaining(), "sin bytes extra (sin color de decoracion en la era)");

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
        assertEquals(7, r2.readUnsignedVarInt(), "color0 uVarInt");
        assertEquals(8, r2.readUnsignedVarInt(), "color1 uVarInt");
        assertEquals(0, r2.remaining(), "sin bytes extra");
    }

    /**
     * Solo eids (0x08): 41-70 conserva el bit y emite la lista de ids de la era (sin escala, porque
     * el byte de escala solo viaja con updateType & 6); 80-84 quita bit y byte de escala del 113;
     * 90-112 conserva eids sin escala.
     */
    @Test
    void entitiesOnlyPacketKeepsIdListOn0140StripsOn015AndScaleOnBothRanges() {
        V113Map p = new V113Map(5L, 0x08);
        p.w.writeUnsignedVarInt(1);
        p.w.writeVarLong(11L);
        p.w.writeByte(3); // scale del 113 (presente por 0x08)
        byte[] v113 = p.packet();

        // 70 (0.14.3): updateType 8 valido (rama write 0x0045A960); numMapIds = 1 + 1 padre
        // (ids[0] = el mapId de la cabecera, que no se reenvia) y SIN escala (solo-de-ids).
        PacketTranslator.OutboundResult res70 = translate(v113, LegacyProtocol.PROTOCOL_70);
        LegacyStream r70 = LegacyStream.reader(res70.legacyPacket());
        assertEquals(0xC6, r70.readByte(), "pid 0.14");
        assertEquals(5L, r70.readLongBE(), "mapId");
        assertEquals(0x08, r70.readIntBE(), "update conserva 0x08 (lista de ids de la era)");
        assertEquals(2, r70.readByte(), "numMapIds = 1 + 1 padre");
        assertEquals(11L, r70.readLongBE(), "padre LongBE");
        assertEquals(0, r70.remaining(), "sin escala con solo 0x08");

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

    /** 0.14.3 lee exactamente w*h colores: el traductor rellena con 0 si faltan y recorta si sobran. */
    @Test
    void textureColorCountIsAdjustedToWidthTimesHeightOn014() {
        V113Map shortPixels = new V113Map(7L, 0x02);
        shortPixels.w.writeByte(0);
        shortPixels.w.writeVarInt(2);
        shortPixels.w.writeVarInt(2);
        shortPixels.w.writeVarInt(0);
        shortPixels.w.writeVarInt(0);
        shortPixels.w.writeUnsignedVarInt(0x11);
        PacketTranslator.OutboundResult padded = translate(shortPixels.packet(), LegacyProtocol.PROTOCOL_70);
        LegacyStream r = LegacyStream.reader(padded.legacyPacket());
        r.readByte(); r.readLongBE(); r.readIntBE(); r.readByte();
        assertEquals(2, r.readIntBE());
        assertEquals(2, r.readIntBE());
        r.readIntBE(); r.readIntBE();
        assertEquals(0x11, r.readIntLE());
        assertEquals(0, r.readIntLE(), "relleno 0");
        assertEquals(0, r.readIntLE(), "relleno 0");
        assertEquals(0, r.readIntLE(), "relleno 0");
        assertEquals(0, r.remaining(), "sin bytes extra");

        V113Map excessPixels = new V113Map(7L, 0x02);
        excessPixels.w.writeByte(0);
        excessPixels.w.writeVarInt(1);
        excessPixels.w.writeVarInt(1);
        excessPixels.w.writeVarInt(0);
        excessPixels.w.writeVarInt(0);
        excessPixels.w.writeUnsignedVarInt(0x22);
        excessPixels.w.writeUnsignedVarInt(0x33);
        PacketTranslator.OutboundResult trimmed = translate(excessPixels.packet(), LegacyProtocol.PROTOCOL_70);
        LegacyStream r2 = LegacyStream.reader(trimmed.legacyPacket());
        r2.readByte(); r2.readLongBE(); r2.readIntBE(); r2.readByte();
        assertEquals(1, r2.readIntBE());
        assertEquals(1, r2.readIntBE());
        r2.readIntBE(); r2.readIntBE();
        assertEquals(0x22, r2.readIntLE());
        assertEquals(0, r2.remaining(), "el color sobrante no debe desalinear el batch");
    }

    /** 113 nunca se traduce: el paquete debe reenviarse byte-identico (guard explicito). */
    @Test
    void protocol113IsForwardedUntranslated() {
        byte[] v113 = textureOnlyV113();
        PacketTranslator.OutboundResult res = translate(v113, LegacyProtocol.PROTOCOL_113);
        assertArrayEquals(v113, res.legacyPacket(), "113 debe reenviarse sin cambios");
    }

    // ------------------------------------------------------------------
    // Conformidad byte a byte con el hex verificado del binario 0.14.3
    // (libminecraftpe.so, codificador de referencia validado con round-trip)
    // ------------------------------------------------------------------

    private static byte[] fromHex(String hex) {
        String clean = hex.replaceAll("\\s+", "");
        byte[] out = new byte[clean.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    /** Doc 0.14.3 seccion 9.1: textura 2x2 en (10,20), updateType = 2 (46 bytes). */
    @Test
    void textureOnly014Matches0143BinaryGoldenHex() {
        V113Map p = new V113Map(0x1234L, 0x02);
        p.w.writeByte(0); // scale (bc 883-891: presente con update&0x0E)
        p.w.writeVarInt(2); // width
        p.w.writeVarInt(2); // height
        p.w.writeVarInt(10); // offsetX
        p.w.writeVarInt(20); // offsetZ
        // SIN count de colores (solo >=137); v113 viaja ABGR (Utils.toABGR del ARGB de la era):
        // cesped 0xFF7FB238, piedra 0xFF7F7F7F, agua 0xFF3F76E4, cesped 0xFF7FB238
        p.w.writeUnsignedVarInt((int) 0xFF38B27FL);
        p.w.writeUnsignedVarInt((int) 0xFF7F7F7FL);
        p.w.writeUnsignedVarInt((int) 0xFFE4763FL);
        p.w.writeUnsignedVarInt((int) 0xFF38B27FL);

        PacketTranslator.OutboundResult res = translate(p.packet(), LegacyProtocol.PROTOCOL_70);
        // Nota: el listado hex de la seccion 9.1 del documento omite la linea del byte de escala, pero
        // su propio conteo (46 bytes) la incluye: con updateType=2 el bit & 6 es distinto de cero, por
        // lo que el byte de escala SI viaja (misma regla que la seccion 9.2 con updateType=4).
        assertArrayEquals(fromHex(
                "c6"
                + " 00 00 00 00 00 00 12 34" // mapId LongBE
                + " 00 00 00 02" // updateType IntBE
                + " 00" // scale = 0 (updateType & 6 -> presente; 46 bytes en total)
                + " 00 00 00 02 00 00 00 02" // width=2, height=2
                + " 00 00 00 0a 00 00 00 14" // offsetX=10, offsetY=20
                + " 7f b2 38 ff" // pixel (0,0) = ABGR 0xFF38B27F (LE): cesped ARGB 0xFF7FB238
                + " 7f 7f 7f ff" // pixel (1,0) = ABGR 0xFF7F7F7F: piedra ARGB 0xFF7F7F7F
                + " 3f 76 e4 ff" // pixel (0,1) = ABGR 0xFFE4763F: agua ARGB 0xFF3F76E4
                + " 7f b2 38 ff" // pixel (1,1) = ABGR 0xFF38B27F
        ), res.legacyPacket(), "hex verificado del binario 0.14.3 (seccion 9.1, 46 bytes)");
    }

    /** Doc 0.14.3 seccion 9.2: solo decoraciones, updateType = 4 (halfword 2B, sin color). */
    @Test
    void decorationsOnly014Matches0143BinaryGoldenHex() {
        V113Map p = new V113Map(0x1234L, 0x04);
        p.w.writeByte(0); // scale (v113: presente con 0x04)
        p.w.writeUnsignedVarInt(0); // trackedEntities del 113 (>=135): descartar
        p.w.writeUnsignedVarInt(1); // 1 decoracion
        p.w.writeByte(1); // img = 1
        p.w.writeByte(8); // rot = 8
        p.w.writeByte(50); // x
        p.w.writeByte(80); // y
        p.w.writeString(LegacyProtocol.PROTOCOL_113, "~local_player");
        p.w.writeUnsignedVarInt(0xFF00000); // color del v113: NO existe en la decoracion de la era

        PacketTranslator.OutboundResult res = translate(p.packet(), LegacyProtocol.PROTOCOL_70);
        assertArrayEquals(fromHex(
                "c6"
                + " 00 00 00 00 00 00 12 34" // mapId LongBE
                + " 00 00 00 04" // updateType IntBE
                + " 00" // scale = 0 (bit6 -> presente)
                + " 00 00 00 01" // 1 decoracion (uint32 BE)
                + " 00 18" // halfword BE: img=1, rot=8
                + " 32 50" // x=50, y=80
                + " 00 0d" // label uint16 BE len = 13
                + " 7e 6c 6f 63 61 6c 5f 70 6c 61 79 65 72" // "~local_player"
        ), res.legacyPacket(), "hex verificado del binario 0.14.3 (seccion 9.2): sin color por decoracion");
    }

    /** Doc 0.14.3 seccion 9.3: packet completo, updateType = 6 (69 bytes). */
    @Test
    void full014Matches0143BinaryGoldenHex() {
        V113Map p = new V113Map(0x1234L, 0x06);
        p.w.writeByte(1); // scale (v113: presente con 0x02|0x04)
        p.w.writeUnsignedVarInt(0); // trackedEntities del 113 (>=135): descartar
        p.w.writeUnsignedVarInt(1); // 1 decoracion
        p.w.writeByte(0); // img = 0
        p.w.writeByte(0); // rot = 0
        p.w.writeByte(-10); // x (int8 con signo)
        p.w.writeByte(20); // y
        p.w.writeString(LegacyProtocol.PROTOCOL_113, "~local_player");
        p.w.writeUnsignedVarInt(0xFF00000); // color del v113: no viaja en la era
        p.w.writeVarInt(2); // w
        p.w.writeVarInt(2); // h
        p.w.writeVarInt(0); // offsetX
        p.w.writeVarInt(0); // offsetZ
        // SIN count; colores toABGR de la era
        p.w.writeUnsignedVarInt((int) 0xFF38B27FL);
        p.w.writeUnsignedVarInt((int) 0xFF7F7F7FL);
        p.w.writeUnsignedVarInt((int) 0xFFE4763FL);
        p.w.writeUnsignedVarInt((int) 0xFF38B27FL);

        PacketTranslator.OutboundResult res = translate(p.packet(), LegacyProtocol.PROTOCOL_70);
        assertArrayEquals(fromHex(
                "c6"
                + " 00 00 00 00 00 00 12 34" // mapId LongBE
                + " 00 00 00 06" // updateType IntBE
                + " 01" // scale = 1
                + " 00 00 00 01" // 1 decoracion
                + " 00 00" // halfword BE: img=0, rot=0
                + " f6 14" // x=-10 (int8), y=20
                + " 00 0d 7e 6c 6f 63 61 6c 5f 70 6c 61 79 65 72" // "~local_player"
                + " 00 00 00 02 00 00 00 02" // width=2, height=2
                + " 00 00 00 00 00 00 00 00" // offsetX=0, offsetY=0
                + " 7f b2 38 ff 7f 7f 7f ff 3f 76 e4 ff 7f b2 38 ff" // 4 pixeles ABGR LE en bruto
        ), res.legacyPacket(), "hex verificado del binario 0.14.3 (seccion 9.3)");
    }

    /**
     * Doc 0.14.3 seccion 9.4: lista de ids con padre, updateType = 8 (22 bytes). El byte numMapIds
     * cuenta 1 + padres y el propio mapId no se reenvia (el bucle del original empieza en ids[1]).
     * Un eids que incluya al propio mapId (patron de Nukkit-MOT ItemMap para colecciones) se
     * normaliza a "sin padres" en el conteo.
     */
    @Test
    void idList014KeepsParentChainAndExcludesOwnMapId() {
        V113Map p = new V113Map(0x1234L, 0x08);
        p.w.writeUnsignedVarInt(1);
        p.w.writeVarLong(0xABCDL); // el padre
        p.w.writeByte(0); // scale del v113 (presente por 0x08): la era NO lo envia con solo-ids

        PacketTranslator.OutboundResult res = translate(p.packet(), LegacyProtocol.PROTOCOL_70);
        assertArrayEquals(fromHex(
                "c6"
                + " 00 00 00 00 00 00 12 34" // mapId (el primero de la cadena)
                + " 00 00 00 08" // updateType = 8
                + " 02" // numMapIds = 2 (1 + 1 padre)
                + " 00 00 00 00 00 00 ab cd" // el padre (ids[1..])
        ), res.legacyPacket(), "hex verificado del binario 0.14.3 (seccion 9.4)");

        // Variante Nukkit-MOT (ItemMap mete el propio mapId en eids): queda como coleccion de 1.
        V113Map self = new V113Map(5L, 0x08);
        self.w.writeUnsignedVarInt(2);
        self.w.writeVarLong(5L); // el propio mapId
        self.w.writeVarLong(9L); // un padre real
        self.w.writeByte(3); // scale del 113
        PacketTranslator.OutboundResult resSelf = translate(self.packet(), LegacyProtocol.PROTOCOL_41);
        LegacyStream rs = LegacyStream.reader(resSelf.legacyPacket());
        assertEquals(0xC6, rs.readByte(), "pid 0.14");
        assertEquals(5L, rs.readLongBE(), "mapId");
        assertEquals(0x08, rs.readIntBE(), "update conserva 0x08");
        assertEquals(2, rs.readByte(), "numMapIds = 1 + 1 padre (excluye la entrada == mapId)");
        assertEquals(9L, rs.readLongBE(), "padre LongBE");
        assertEquals(0, rs.remaining(), "sin escala con solo 0x08");
    }
}
