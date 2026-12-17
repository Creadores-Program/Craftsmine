package org.CreadoresProgram.Craftsmine;

import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;
import io.netty.channel.DefaultChannelId;
import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry.LegacySessionState;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.CreadoresProgram.Craftsmine.protocol.SetEntityLinkOutbound;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Tests byte-a-byte del SetEntityLinkPacket outbound hacia 41-84 (0.14.x/0.15.x) y de la
 * no-regresion del rango 90-112, que sigue por el despacho general.
 *
 * <p>Referencias de wire: Nukkit-Retro SetEntityLinkPacket.java:24-34 (before 0.16) y
 * Multiversion-014 legacy/p70 + legacy/p84 SetEntityLinkPacket.php:47-52: Long BE 64 bits
 * + type byte, sin immediate. IDs por familia: p70 Info.php:71 = 0xaf, p84 Info.php:73 = 0x24
 * (MySoft PacketsIds81.php = 0x24, PacketsIds91.php = 0x28). v113 escribe los ids como
 * VarLong zigzag (BinaryStream.putEntityUniqueId, post commit 98a0c7f de Nukkit-MOT).</p>
 */
class SetEntityLinkOutboundTest {

    private static byte[] linkV113(long from, long to, int type) {
        LegacyStream out = LegacyStream.writer(16);
        out.writeByte(ProtocolInfo_v113.SET_ENTITY_LINK_PACKET & 0xFF);
        out.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, from); // vehicleUniqueId (VarLong zigzag)
        out.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, to);   // riderUniqueId (VarLong zigzag)
        out.writeByte(type);
        return out.toByteArray();
    }

    @Test
    void linkTo84UsesLongBigEndianPid0x24AndNoImmediate() {
        PacketTranslator.OutboundResult res = SetEntityLinkOutbound.translate(
                linkV113(100L, 200L, 1), LegacyProtocol.PROTOCOL_84, null);
        assertFalse(res.suppress());
        LegacyStream r = LegacyStream.reader(res.legacyPacket());
        assertEquals(0x24, r.readByte());
        assertEquals(100L, r.readLongBE()); // vehiculo (from)
        assertEquals(200L, r.readLongBE()); // jinete (to)
        assertEquals(1, r.readByte());
        assertEquals(0, r.remaining()); // 18 bytes = pid + 8 + 8 + 1, sin byte immediate
    }

    @Test
    void linkTo80UsesPid0x24() {
        PacketTranslator.OutboundResult res = SetEntityLinkOutbound.translate(
                linkV113(9L, 10L, 2), LegacyProtocol.PROTOCOL_80, null);
        assertFalse(res.suppress());
        LegacyStream r = LegacyStream.reader(res.legacyPacket());
        assertEquals(0x24, r.readByte());
        assertEquals(9L, r.readLongBE());
        assertEquals(10L, r.readLongBE());
        assertEquals(2, r.readByte());
    }

    @Test
    void linkTo70UsesLongBigEndianPid0xAF() {
        PacketTranslator.OutboundResult res = SetEntityLinkOutbound.translate(
                linkV113(100L, 200L, 1), LegacyProtocol.PROTOCOL_70, null);
        assertFalse(res.suppress());
        LegacyStream r = LegacyStream.reader(res.legacyPacket());
        assertEquals(0xAF, r.readByte()); // Multiversion-014 p70 Info.php:71
        assertEquals(100L, r.readLongBE());
        assertEquals(200L, r.readLongBE());
        assertEquals(1, r.readByte());
        assertEquals(0, r.remaining());
    }

    @Test
    void linkTo014KeepsRawEidForLocalPlayer() {
        // 0.14.x (before80): post commit 98a0c7f de Nukkit-MOT, StartGamePacket escribe el eid
        // del jugador local crudo y TODO paquete del propio jugador debe usar ese mismo valor
        // (sin el unzigzag del adaptador toLegacy014EntityId, ya eliminado).
        LegacySessionState state = new LegacySessionState(
                DefaultChannelId.newInstance(), new InetSocketAddress("127.0.0.1", 31337), 60);
        state.setPlayerEntityId(200L);
        PacketTranslator.OutboundResult res = SetEntityLinkOutbound.translate(
                linkV113(300L, 200L, 1), LegacyProtocol.PROTOCOL_60, state);
        assertFalse(res.suppress());
        LegacyStream r = LegacyStream.reader(res.legacyPacket());
        assertEquals(0xAF, r.readByte());
        assertEquals(300L, r.readLongBE());                        // vehiculo: crudo
        assertEquals(200L, r.readLongBE());                        // jinete local: crudo, igual que StartGame
        assertEquals(1, r.readByte());
    }

    @Test
    void linkTo84KeepsRawEidForLocalPlayer() {
        // 0.15.x: StartGame escribe el runtimeId crudo (PacketTranslator.java:1534-1539), sin remap.
        LegacySessionState state = new LegacySessionState(
                DefaultChannelId.newInstance(), new InetSocketAddress("127.0.0.1", 31338), 84);
        state.setPlayerEntityId(200L);
        PacketTranslator.OutboundResult res = SetEntityLinkOutbound.translate(
                linkV113(300L, 200L, 1), LegacyProtocol.PROTOCOL_84, state);
        assertFalse(res.suppress());
        LegacyStream r = LegacyStream.reader(res.legacyPacket());
        assertEquals(0x24, r.readByte());
        assertEquals(300L, r.readLongBE());
        assertEquals(200L, r.readLongBE());
        assertEquals(1, r.readByte());
    }

    @Test
    void linkRemoveTypeIsForwarded() {
        PacketTranslator.OutboundResult res = SetEntityLinkOutbound.translate(
                linkV113(100L, 200L, 0), LegacyProtocol.PROTOCOL_70, null);
        assertFalse(res.suppress());
        LegacyStream r = LegacyStream.reader(res.legacyPacket());
        assertEquals(0xAF, r.readByte());
        assertEquals(100L, r.readLongBE());
        assertEquals(200L, r.readLongBE());
        assertEquals(0, r.readByte()); // TYPE_REMOVE de v113 reenviado tal cual
    }

    @Test
    void linkTo91ThroughGeneralTranslatorStaysBytePreserved() {
        // No-regresion 90-112: el despacho general (intacto) preserva los bytes de los ids
        // (read zigzag + write zigzag = involucion, igual que AddPlayer/AddEntity).
        PacketTranslator.OutboundResult res = PacketTranslator.translateOutbound(
                linkV113(100L, 200L, 1), LegacyProtocol.PROTOCOL_91, true);
        assertFalse(res.suppress());
        LegacyStream r = LegacyStream.reader(res.legacyPacket());
        assertEquals(0x28, r.readByte()); // MySoft PacketsIds91.php
        assertEquals(100L, r.readEntityUniqueId(LegacyProtocol.PROTOCOL_91));
        assertEquals(200L, r.readEntityUniqueId(LegacyProtocol.PROTOCOL_91));
        assertEquals(1, r.readByte());
        assertEquals(0, r.remaining());
    }

    @Test
    void linkTranslateDefensiveBranchDelegatesFor90Plus() {
        // Si alguien llamara a SetEntityLinkOutbound.translate con dst >= 90, debe delegar en el
        // despacho general y producir exactamente el mismo resultado byte-a-byte.
        PacketTranslator.OutboundResult viaDefensive = SetEntityLinkOutbound.translate(
                linkV113(100L, 200L, 1), LegacyProtocol.PROTOCOL_91, null);
        PacketTranslator.OutboundResult viaGeneral = PacketTranslator.translateOutbound(
                linkV113(100L, 200L, 1), LegacyProtocol.PROTOCOL_91, true);
        assertFalse(viaDefensive.suppress());
        assertArrayEquals(viaGeneral.legacyPacket(), viaDefensive.legacyPacket());
    }
}
