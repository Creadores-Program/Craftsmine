package org.CreadoresProgram.Craftsmine;

import cn.nukkit.GameVersion;
import cn.nukkit.network.protocol.AnimatePacket;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regresion del fallo "Unable to decode AnimatePacket" al montar/remar un barco en 0.15.x (80-84).
 *
 * === DIAGNOSTICO (verificado contra codigo real) ===
 *
 * 1) El cliente 0.15.x sentado en un barco envia AnimatePacket con action 128 (ROW_RIGHT) o 129
 *    (ROW_LEFT) y anade rowingTime (getLFloat LE) siempre que action & 0x80, SIN condicion de
 *    version en < 90 (MySoft-0.15.x-1.21.x src/pocketmine/network/mcpe/protocol/AnimatePacket.php,
 *    decodePayload: action = getVarInt() si >= PROTOCOL_90, si no getByte(); getEntityRuntimeId();
 *    if(action & 0x80) rowingTime = getLFloat()).
 * 2) Formato de cable 0.15 (< 90): action byte + entityId long BIG-endian
 *    (MySoft src/pocketmine/network/mcpe/NetworkBinaryStream.php:1096-1098, getEntityRuntimeId():
 *    < PROTOCOL_90 -> getLong()).
 * 3) translateAnimateInbound (80-84) descartaba ese float: el paquete v113 resultante con accion ROW
 *    hacía que Nukkit-MOT AnimatePacket.decode (protocol < v1_21_130_28, AnimatePacket.java:48-50)
 *    llamara getLFloat() con el buffer agotado -> Network.java:387-391 envuelve la excepcion como
 *    IllegalStateException("Unable to decode AnimatePacket") y RakNetPlayerSession.java:732 registra
 *    "Failed to decode batch packet" cerrando la sesion -> desconexion al montar el barco.
 * 4) Salida (servidor -> cliente): Nukkit-MOT reenvia la animacion de remado a los viewers
 *    (Player.java:5768-5776, player.dataPacket(packet)); para un cliente 0.15 el float tambien era
 *    omitido (el cliente consumiria 4 bytes ajenos y se desincronizaria). Nukkit-Retro
 *    AnimatePacket.java:35-45 confirma que en era 0.14 el float no existe (solo se lee desde
 *    v1_1_0), por lo que el camino before80 de translateAnimateOutbound no cambia.
 * 5) 90-112 sin cambios: entrada en passthrough (translateAnimateInbound retorna el payload para
 *    >= 90) y salida conserva el float cuando el nucleo lo adjunta. 41-70 sin cambios: la entrada
 *    usa translateAnimateInbound014Result (ya cubre rowingTime con patron defensivo) y la salida
 *    retorna antes (9 bytes byte+longBE, sin float, fiel a Nukkit-Retro).
 *
 * La decodificacion de los paquetes canonicos se hace con el codec REAL de Nukkit-MOT
 * (cn.nukkit.network.protocol.AnimatePacket, protocol 113): es la misma ruta que lanza el
 * IllegalStateException en produccion, por lo que este test reproduce el fallo de extremo a extremo.
 */
public class Animate015RowingRegressionTest {

    private static final GameVersion V113 = GameVersion.byProtocol(113, false);

    /** Wire 0.15.x real del AnimatePacket: pid legado 0x27 + action byte + eid longBE (+ rowingTime). */
    private static byte[] animate015Wire(int action, long eid, boolean withRowingTime, float rowingTime) {
        LegacyStream out = LegacyStream.writer(16);
        out.writeByte(0x27); // PacketIdMapper.initV015: 0x27 -> ANIMATE_PACKET v113 (0x2c)
        out.writeByte(action);
        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_84, eid);
        if (withRowingTime) {
            out.writeFloatLE(rowingTime);
        }
        return out.toByteArray();
    }

    private static AnimatePacket decodeCanonicalV113(byte[] canonical) {
        AnimatePacket pk = new AnimatePacket();
        pk.protocol = 113;
        pk.gameVersion = V113;
        pk.setBuffer(canonical, 1); // offset 1: el byte 0 es el pid canonico 0x2c
        pk.decode();
        return pk;
    }

    @Test
    void rowLeftInbound015PreservesRowingTimeAndDecodesWithRealNukkitCodec() {
        byte[] wire = animate015Wire(129, 7L, true, 0.75f);
        PacketTranslator.InboundResult res = PacketTranslator.translateInbound(wire, LegacyProtocol.PROTOCOL_84);
        assertNotNull(res);
        assertFalse(res.suppress());
        assertNotNull(res.canonicalPacket());
        assertEquals(0x2c, res.canonicalPacket()[0] & 0xFF, "Animate conserva el id canonico 0x2c");

        // Sin el fix este decode lanza IndexOutOfBoundsException dentro de AnimatePacket.decode
        // (getLFloat en EOF para accion ROW) -> IllegalStateException("Unable to decode AnimatePacket").
        AnimatePacket decoded = decodeCanonicalV113(res.canonicalPacket());
        assertEquals(AnimatePacket.Action.ROW_LEFT, decoded.action, "action 129 debe sobrevivir el zigzag varint");
        assertEquals(7L, decoded.eid);
        assertEquals(0.75f, decoded.rowingTime, 1e-6f, "rowingTime debe viajar en el paquete v113");
    }

    @Test
    void rowRightInbound015ShortPacketStillDecodes() {
        // Paquete corto/malformado (sin float): el puente debe completarlo con 0.0 en lugar de dejar
        // que el nucleo lance getLFloat en EOF y cierre la sesion.
        byte[] wire = animate015Wire(128, 3L, false, 0.0f);
        PacketTranslator.InboundResult res = PacketTranslator.translateInbound(wire, LegacyProtocol.PROTOCOL_84);
        assertNotNull(res);
        assertNotNull(res.canonicalPacket());
        AnimatePacket decoded = decodeCanonicalV113(res.canonicalPacket());
        assertEquals(AnimatePacket.Action.ROW_RIGHT, decoded.action);
        assertEquals(3L, decoded.eid);
        assertEquals(0.0f, decoded.rowingTime, 1e-6f);
    }

    @Test
    void swingInbound015StaysCompact() {
        byte[] wire = animate015Wire(1, 5L, false, 0.0f);
        PacketTranslator.InboundResult res = PacketTranslator.translateInbound(wire, LegacyProtocol.PROTOCOL_84);
        assertNotNull(res);
        assertNotNull(res.canonicalPacket());
        AnimatePacket decoded = decodeCanonicalV113(res.canonicalPacket());
        assertEquals(AnimatePacket.Action.SWING_ARM, decoded.action);
        assertEquals(5L, decoded.eid);
        assertEquals(0.0f, decoded.rowingTime, 1e-6f, "SWING_ARM no lleva rowingTime");
    }

    @Test
    void rowOutbound015IncludesRowingTime() {
        // v113 canonico entrante al traductor: action varint zigzag + eid + rowingTime float LE
        // (lo que emite Nukkit-MOT AnimatePacket.encode para una accion ROW en protocol 113).
        LegacyStream v113 = LegacyStream.writer(16);
        v113.writeByte(0x2c);
        v113.writeVarInt(128);
        v113.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 9L);
        v113.writeFloatLE(0.5f);
        PacketTranslator.OutboundResult res = PacketTranslator.translateOutbound(v113.toByteArray(), LegacyProtocol.PROTOCOL_84, true);
        assertNotNull(res);
        assertNotNull(res.legacyPacket());
        assertEquals(0x27, res.legacyPacket()[0] & 0xFF, "id Animate 0.15 (PacketIdMapper.initV015: 0x27)");

        LegacyStream in = LegacyStream.reader(res.legacyPacket(), 1, res.legacyPacket().length - 1);
        assertEquals(128, in.readByte(), "en < 90 el action viaja como byte");
        assertEquals(9L, in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_84), "en < 90 el eid viaja como long BE");
        assertTrue(in.remaining() >= 4, "el cliente 0.15 lee rowingTime cuando action & 0x80");
        assertEquals(0.5f, in.readFloatLE(), 1e-6f);
        assertEquals(0, in.remaining(), "sin bytes sobrantes que desincronicen el stream del cliente");
    }

    @Test
    void swingOutbound015StaysCompact() {
        LegacyStream v113 = LegacyStream.writer(16);
        v113.writeByte(0x2c);
        v113.writeVarInt(1);
        v113.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 11L);
        PacketTranslator.OutboundResult res = PacketTranslator.translateOutbound(v113.toByteArray(), LegacyProtocol.PROTOCOL_84, true);
        assertNotNull(res);
        assertNotNull(res.legacyPacket());
        assertEquals(0x27, res.legacyPacket()[0] & 0xFF);
        LegacyStream in = LegacyStream.reader(res.legacyPacket(), 1, res.legacyPacket().length - 1);
        assertEquals(1, in.readByte());
        assertEquals(11L, in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_84));
        assertEquals(0, in.remaining(), "SWING_ARM 0.15 no lleva float");
    }

    @Test
    void outbound112RowingUnchanged() {
        // 90-112 debe seguir igual: el float solo se reenvia si el nucleo lo adjunta.
        LegacyStream v113 = LegacyStream.writer(16);
        v113.writeByte(0x2c);
        v113.writeVarInt(129);
        v113.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 21L);
        v113.writeFloatLE(0.25f);
        PacketTranslator.OutboundResult res = PacketTranslator.translateOutbound(v113.toByteArray(), LegacyProtocol.PROTOCOL_112, true);
        assertNotNull(res);
        assertNotNull(res.legacyPacket());
        assertEquals(0x2c, res.legacyPacket()[0] & 0xFF, "1.1 early usa tabla identidad (initV110Table: 0x01..0x5B)");
        LegacyStream in = LegacyStream.reader(res.legacyPacket(), 1, res.legacyPacket().length - 1);
        assertEquals(129, in.readVarInt(), "en >= 90 el action viaja como varint zigzag");
        assertEquals(21L, in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_112), "en >= 90 el eid viaja como UnsignedVarLong");
        assertEquals(0.25f, in.readFloatLE(), 1e-6f);
        assertEquals(0, in.remaining());
    }

    @Test
    void inbound112AnimatePassesThroughByteForByte() {
        // 1.1 early (110-112) comparte ids y formato de wire con v113 (initV110Table identidad):
        // la entrada debe ser passthrough exacto (translateAnimateInbound retorna payload para >= 90).
        LegacyStream out = LegacyStream.writer(16);
        out.writeByte(0x2c); // mismo id que v113 (identidad)
        out.writeVarInt(129);
        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 33L);
        out.writeFloatLE(0.5f);
        byte[] wire = out.toByteArray();
        PacketTranslator.InboundResult res = PacketTranslator.translateInbound(wire, LegacyProtocol.PROTOCOL_112);
        assertNotNull(res);
        assertFalse(res.suppress());
        assertArrayEquals(wire, res.canonicalPacket(), "112 entrada: passthrough byte a byte");
        AnimatePacket decoded = decodeCanonicalV113(res.canonicalPacket());
        assertEquals(AnimatePacket.Action.ROW_LEFT, decoded.action);
        assertEquals(33L, decoded.eid);
        assertEquals(0.5f, decoded.rowingTime, 1e-6f);
    }
}
