package org.CreadoresProgram.Craftsmine;

import cn.nukkit.GameVersion;
import io.netty.channel.ChannelId;
import org.CreadoresProgram.Craftsmine.network.LegacyPipelineHandler;
import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry.LegacySessionState;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regresion del fallo "el barco queda donde mismo aunque el cliente 0.14/0.15 lo vea avanzar"
 * (protocolos 41-84, jinete montado).
 *
 * === DIAGNOSTICO (verificado contra codigo real) ===
 *
 * 1) El cliente 0.14/0.15 sentado en un barco es autoridad del vehiculo: envia el movimiento del
 *    BARCO en el propio MovePlayerPacket usando el eid de la entidad montada (asi lo consume el
 *    servidor 0.14 funcional: Nukkit-Retro Player.java:2063-2065,
 *    "riding.setPositionAndRotation(x, y - 1, z, (headYaw + 90) % 360, 0)"; el MoveEntityPacket de
 *    esa era nunca lo envia el cliente: VeoZax legacy/p70 y p84 MoveEntityPacket.decode() vacio).
 * 2) El nucleo canonico 113 NO mueve vehiculos desde MovePlayerPacket: Nukkit-MOT Player.java
 *    4847-4899 ignora el eid del paquete y lo procesa como movimiento del PROPIO jugador.
 * 3) El puente traducia ese paquete a un MovePlayerPacket v113 (0x13) con el eid del barco intacto:
 *    el nucleo movia al JINETE hacia las coordenadas del barco pero la entidad del barco quedaba
 *    clavada en su posicion, y Entity.entityBaseTick (Entity.java:2201 updatePassengers ->
 *    updatePassengerPosition Entity.java:2556-2558) re-asentaba al jinete en el asiento del barco
 *    congelado cada tick: el jinete no avanza aunque el cliente lo muestre avanzando.
 * 4) La ruta canonica de vehiculos del nucleo es MoveEntityAbsolutePacket: MoveEntityAbsoluteProcessor
 *    (MoveEntityAbsoluteProcessor.java:24-34, isSupported protocol >= v1_1_0 && < v1_20_60,
 *    registrado en Network.java:77 y despachado en Player.java:4700-4703) exige
 *    player.riding.getId() == pk.eid && isControlling y llama a EntityBoat.onInput
 *    (EntityBoat.java:481-483) -> setPositionAndRotation(x, y - getBaseOffset(), z, headYaw, 0),
 *    con getBaseOffset() = 0.375 (EntityBoat.java:109-111).
 *
 * El fix intercepta ese paquete en el pipeline inbound (LegacyPipelineHandler, mismo punto donde ya
 * se interceptan outbound 0x6a y 0x29) y lo convierte en MoveEntityAbsolute canonico (0x12) con el
 * mapeo y' = (y_wire - 1.0) + 0.375 = y_wire - 0.625 y boatYaw = (headYaw + 90) % 360, ambos
 * derivados de Nukkit-Retro (0.14). La difusion a otros visores ya existia y no se toca:
 * Entity.broadcastMovement (Entity.java:2383-2400) emite MoveEntityAbsolute y
 * PacketTranslator.translateMoveEntityOutbound (1830-1871) lo traduce a 0x9C (0.14) / 0x0F (0.15).
 *
 * El paquete canonico se valida con el codec REAL de Nukkit-MOT
 * (cn.nukkit.network.protocol.MoveEntityAbsolutePacket, protocol 113), la misma ruta que usa
 * MoveEntityAbsoluteProcessor en produccion.
 */
public class BoatVehicleMove4184RegressionTest {

    private static final GameVersion V113 = GameVersion.byProtocol(113, false);

    private static final ChannelId DUMMY_CHANNEL = new ChannelId() {
        @Override public String asShortText() { return "test-boat"; }
        @Override public String asLongText() { return "test-boat-channel"; }
        @Override public int compareTo(ChannelId o) { return asLongText().compareTo(o.asLongText()); }
    };

    private static LegacySessionState stateWithPlayer(int rawProtocol, long playerEid) {
        LegacySessionState state = new LegacySessionState(DUMMY_CHANNEL, null, rawProtocol);
        state.setPlayerEntityId(playerEid);
        return state;
    }

    /** Wire MovePlayerPacket 0.14 (wrapper 0x8e + pid 0x9D): eid longBE + xyz + yaw + headYaw + pitch (float BE) + mode + onGround. */
    private static byte[] movePlayer014Wire(long eid, float x, float y, float z, float yaw, float headYaw, float pitch, boolean onGround, boolean withWrapper) {
        LegacyStream out = LegacyStream.writer(40);
        if (withWrapper) {
            out.writeByte(0x8e); // wrapper de era 0.14 (Network.java:218-227 de Nukkit-Retro)
        }
        out.writeByte(0x9D); // PacketIdMapper.initV014: 0x9D -> MOVE_PLAYER_PACKET v113 (0x13)
        writeMovePlayerBody(out, eid, x, y, z, yaw, headYaw, pitch, onGround);
        return out.toByteArray();
    }

    /** Wire MovePlayerPacket 0.15 (pid 0x10, sin wrapper): misma estructura BE que 0.14 (VeoZax legacy/p84). */
    private static byte[] movePlayer015Wire(long eid, float x, float y, float z, float yaw, float headYaw, float pitch, boolean onGround) {
        LegacyStream out = LegacyStream.writer(40);
        out.writeByte(0x10); // PacketIdMapper.initV015: 0x10 -> MOVE_PLAYER_PACKET v113 (0x13)
        writeMovePlayerBody(out, eid, x, y, z, yaw, headYaw, pitch, onGround);
        return out.toByteArray();
    }

    private static void writeMovePlayerBody(LegacyStream out, long eid, float x, float y, float z, float yaw, float headYaw, float pitch, boolean onGround) {
        out.writeLongBE(eid);
        out.writeFloatBE(x);
        out.writeFloatBE(y);
        out.writeFloatBE(z);
        out.writeFloatBE(yaw);
        out.writeFloatBE(headYaw);
        out.writeFloatBE(pitch);
        out.writeByte(0); // MODE_NORMAL
        out.writeBoolean(onGround);
    }

    private static cn.nukkit.network.protocol.MoveEntityAbsolutePacket decodeCanonicalV113(byte[] canonical) {
        cn.nukkit.network.protocol.MoveEntityAbsolutePacket pk = new cn.nukkit.network.protocol.MoveEntityAbsolutePacket();
        pk.protocol = 113;
        pk.gameVersion = V113;
        pk.setBuffer(canonical, 1); // offset 1: el byte 0 es el pid canonico 0x12
        pk.decode();
        return pk;
    }

    @Test
    void boatMoveInbound015BecomesCanonicalMoveEntityAbsolute() {
        LegacySessionState state = stateWithPlayer(84, 1001L);
        long boatEid = 2002L;
        byte[] wire = movePlayer015Wire(boatEid, 10.5f, 62.0f, -3.25f, 45.0f, 0.0f, 0.0f, true);

        assertTrue(LegacyPipelineHandler.isLegacyVehicleMovePlayerInbound(wire, LegacyProtocol.PROTOCOL_84, state),
                "eid del barco != eid del jugador: debe detectarse como movimiento de vehiculo");
        byte[] canonical = LegacyPipelineHandler.buildLegacyVehicleMoveAbsoluteInbound(wire, LegacyProtocol.PROTOCOL_84);
        assertEquals(0x12, canonical[0] & 0xFF,
                "el movimiento del barco montado debe salir como MoveEntityAbsolute canonico (0x12), no como MovePlayer (0x13)");

        // Decode con el codec REAL del nucleo (protocol 113): la misma ruta que consume
        // MoveEntityAbsoluteProcessor en produccion.
        cn.nukkit.network.protocol.MoveEntityAbsolutePacket pk = decodeCanonicalV113(canonical);
        assertEquals(2002L, pk.eid, "eid del vehiculo preservado");
        assertEquals(10.5f, (float) pk.x, 1e-4f);
        // y' = (y_wire - 1.0 [Nukkit-Retro]) + 0.375 [getBaseOffset canonico] = 62.0 - 0.625
        assertEquals(61.375f, (float) pk.y, 1e-4f, "y debe compensar el mapeo legacy (-1.0) mas el baseOffset canonico (+0.375)");
        assertEquals(-3.25f, (float) pk.z, 1e-4f);
        // boatYaw = (headYaw_wire + 90) % 360 = 90 (Nukkit-Retro Player.java:2064)
        assertEquals(90.0f, (float) pk.headYaw, 0.1f, "boatYaw = headYaw_wire + 90");
        assertEquals(90.0f, (float) pk.yaw, 0.1f);
        assertTrue(pk.onGround, "onGround del wire debe llegar como FLAG_GROUND");
        assertFalse(pk.teleport, "FLAG_TELEPORT nunca se emite");
    }

    @Test
    void boatMoveInbound014BecomesCanonicalMoveEntityAbsolute() {
        LegacySessionState state = stateWithPlayer(70, 42L);
        long boatEid = 77L;
        // headYaw_wire = 270 -> boatYaw = 0; y_wire = 60 -> barco.y = 59.0
        byte[] wire = movePlayer014Wire(boatEid, 5.0f, 60.0f, 8.0f, 315.0f, 270.0f, 0.0f, false, true);

        assertTrue(LegacyPipelineHandler.isLegacyVehicleMovePlayerInbound(wire, LegacyProtocol.PROTOCOL_70, state));
        byte[] canonical = LegacyPipelineHandler.buildLegacyVehicleMoveAbsoluteInbound(wire, LegacyProtocol.PROTOCOL_70);
        assertEquals(0x12, canonical[0] & 0xFF);

        cn.nukkit.network.protocol.MoveEntityAbsolutePacket pk = decodeCanonicalV113(canonical);
        assertEquals(77L, pk.eid);
        assertEquals(5.0f, (float) pk.x, 1e-4f);
        assertEquals(59.375f, (float) pk.y, 1e-4f, "60.0 - 1.0 + 0.375");
        assertEquals(8.0f, (float) pk.z, 1e-4f);
        assertEquals(0.0f, (float) pk.headYaw, 0.1f, "(270 + 90) % 360 = 0");
        assertFalse(pk.onGround);
    }

    @Test
    void boatMoveInbound014WithoutWrapperAlsoDetected() {
        // translateInbound y el intercepto aceptan sub-paquetes 0.14 con y sin wrapper 0x8e.
        LegacySessionState state = stateWithPlayer(70, 42L);
        byte[] wire = movePlayer014Wire(77L, 5.0f, 60.0f, 8.0f, 315.0f, 270.0f, 0.0f, false, false);
        assertTrue(LegacyPipelineHandler.isLegacyVehicleMovePlayerInbound(wire, LegacyProtocol.PROTOCOL_70, state));
        byte[] canonical = LegacyPipelineHandler.buildLegacyVehicleMoveAbsoluteInbound(wire, LegacyProtocol.PROTOCOL_70);
        cn.nukkit.network.protocol.MoveEntityAbsolutePacket pk = decodeCanonicalV113(canonical);
        assertEquals(77L, pk.eid);
        assertEquals(59.375f, (float) pk.y, 1e-4f);
    }

    @Test
    void selfMoveInbound015StillMovesPlayer() {
        // Movimiento propio del jugador (eid = playerEntityId): el intercepto NO aplica y el flujo
        // original MovePlayer 0x13 queda intacto.
        LegacySessionState state = stateWithPlayer(84, 1001L);
        byte[] wire = movePlayer015Wire(1001L, 1.0f, 2.0f, 3.0f, 10.0f, 20.0f, 30.0f, true);

        assertFalse(LegacyPipelineHandler.isLegacyVehicleMovePlayerInbound(wire, LegacyProtocol.PROTOCOL_84, state),
                "el self-move no debe tratarse como vehiculo");
        PacketTranslator.InboundResult res = PacketTranslator.translateInbound(wire, LegacyProtocol.PROTOCOL_84, state);
        assertNotNull(res);
        assertNotNull(res.canonicalPacket());
        assertEquals(0x13, res.canonicalPacket()[0] & 0xFF, "el movimiento propio sigue siendo MovePlayer canonico");
        LegacyStream in = LegacyStream.reader(res.canonicalPacket(), 1, res.canonicalPacket().length - 1);
        assertEquals(1001L, in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113));
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        assertEquals(1.0f, pos[0], 1e-6f);
        assertEquals(2.0f, pos[1], 1e-6f);
        assertEquals(3.0f, pos[2], 1e-6f);
    }

    @Test
    void selfMoveInbound014ZigzagEidStillMovesPlayer() {
        // El cliente 0.14 puede enviar su eid con zigzag (localWireEid de translateMovePlayerInbound014Result):
        // tras la alineacion es un self-move y no debe tratarse como vehiculo.
        LegacySessionState state = stateWithPlayer(70, 42L);
        long wireEid = (42L >>> 1) ^ -(42L & 1L); // zigzag de 42 -> 21
        byte[] wire = movePlayer014Wire(wireEid, 1.0f, 2.0f, 3.0f, 10.0f, 20.0f, 30.0f, true, false);

        assertFalse(LegacyPipelineHandler.isLegacyVehicleMovePlayerInbound(wire, LegacyProtocol.PROTOCOL_70, state),
                "el eid zigzag del propio jugador es un self-move");
        PacketTranslator.InboundResult res = PacketTranslator.translateInbound(wire, LegacyProtocol.PROTOCOL_70, state);
        assertNotNull(res);
        assertEquals(0x13, res.canonicalPacket()[0] & 0xFF, "el self-move con eid zigzag sigue siendo MovePlayer");
        LegacyStream in = LegacyStream.reader(res.canonicalPacket(), 1, res.canonicalPacket().length - 1);
        assertEquals(42L, in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113), "eid alineado con StartGamePacket");
    }

    @Test
    void vehicleMoveWithoutSessionStateKeepsLegacyBehavior() {
        // Sin estado de sesion (o playerEntityId aun no fijado) el intercepto no aplica.
        byte[] wire = movePlayer015Wire(2002L, 10.5f, 62.0f, -3.25f, 45.0f, 0.0f, 0.0f, true);
        assertFalse(LegacyPipelineHandler.isLegacyVehicleMovePlayerInbound(wire, LegacyProtocol.PROTOCOL_84, null));
        assertFalse(LegacyPipelineHandler.isLegacyVehicleMovePlayerInbound(
                wire, LegacyProtocol.PROTOCOL_84, stateWithPlayer(84, -1L)));
        PacketTranslator.InboundResult res = PacketTranslator.translateInbound(wire, LegacyProtocol.PROTOCOL_84);
        assertNotNull(res);
        assertEquals(0x13, res.canonicalPacket()[0] & 0xFF, "sin estado de sesion no hay reroute vehicular");
    }

    @Test
    void movePlayerInbound90PlusUntouched() {
        // 90-112 NO VERIFICADO por el usuario: el intercepto no debe aplicar a esas familias.
        LegacySessionState state = stateWithPlayer(112, 55L);
        // Wire estilo 1.1 early (tabla identidad): pid 0x13 + eid varlong
        LegacyStream out = LegacyStream.writer(32);
        out.writeByte(0x13);
        out.writeUnsignedVarLong(2002L);
        out.writeFloatLE(1f);
        out.writeFloatLE(2f);
        out.writeFloatLE(3f);
        out.writeFloatLE(10f);
        out.writeFloatLE(20f);
        out.writeFloatLE(30f);
        out.writeByte(0);
        out.writeBoolean(true);
        out.writeUnsignedVarLong(0L);
        byte[] wire = out.toByteArray();
        assertFalse(LegacyPipelineHandler.isLegacyVehicleMovePlayerInbound(wire, LegacyProtocol.PROTOCOL_112, state),
                "90-112 debe seguir por el camino previo sin reroute vehicular");
    }

    @Test
    void truncatedVehicleMoveBuildThrowsLikeLegacyPath() {
        // Payload truncado sin xyz: el detector pasa (el eid si es legible) y el builder lanza la
        // misma excepcion que lanzaria translateInbound con ese payload corto. Comportamiento
        // preexistente intacto: el pipeline captura RuntimeException por sub-paquete
        // (LegacyPipelineHandler, catch del loop inbound) y descarta el sub-paquete con un warn.
        LegacyStream out = LegacyStream.writer(16);
        out.writeByte(0x10);
        out.writeLongBE(2002L); // eid del barco, pero sin coordenadas
        byte[] wire = out.toByteArray();
        LegacySessionState state = stateWithPlayer(84, 1001L);
        assertTrue(LegacyPipelineHandler.isLegacyVehicleMovePlayerInbound(wire, LegacyProtocol.PROTOCOL_84, state));
        assertThrows(RuntimeException.class,
                () -> LegacyPipelineHandler.buildLegacyVehicleMoveAbsoluteInbound(wire, LegacyProtocol.PROTOCOL_84),
                "payload truncado conserva el contrato preexistente (drop por el catch del loop)");
    }
}
