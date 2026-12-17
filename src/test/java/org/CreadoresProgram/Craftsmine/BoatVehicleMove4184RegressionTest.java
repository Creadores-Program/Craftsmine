package org.CreadoresProgram.Craftsmine;

import cn.nukkit.GameVersion;
import io.netty.channel.ChannelId;
import org.CreadoresProgram.Craftsmine.network.LegacyPipelineHandler;
import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry.LegacySessionState;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.CreadoresProgram.Craftsmine.protocol.SetEntityLinkOutbound;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regresion del fallo "el barco queda donde mismo aunque el cliente 0.14/0.15 lo vea avanzar"
 * (protocolos 41-84, jinete montado) - INTENTO 2 con el disparador corregido.
 *
 * === DIAGNOSTICO (verificado contra codigo real) ===
 *
 * 1) En 41-84 el cliente NO envia MoveEntityPacket (VeoZax legacy/p70 y legacy/p84
 *    MoveEntityPacket.decode() vacio: es un paquete solo-de-servidor en esa era) y reporta el
 *    movimiento del BARCO dentro de su PROPIO MovePlayerPacket, con su propio eid: el servidor
 *    0.14 funcional lo consume asi en Nukkit-Retro Player.java:2061-2067
 *    ("if (riding instanceof EntityBoat) riding.setPositionAndRotation(x, y - 1, z,
 *    (headYaw + 90) % 360, 0)") SIN atender al eid del paquete.
 *    El intento 1 disparaba la derivacion solo cuando el eid del wire NO era el del jugador: con
 *    clientes reales ese disparador nunca se cumple (el jinete envia su propio eid) y el barco
 *    seguia clavado (fallo reportado por el usuario).
 * 2) El nucleo canonico 113 NO mueve vehiculos desde MovePlayerPacket: Player.java:4847-4900
 *    ignora el eid del paquete y solo mueve al PROPIO jinete; espera el vehiculo por
 *    MoveEntityAbsolutePacket, que el cliente 113 si envia y el 0.14/0.15 no.
 * 3) Fix: la montura se aprende del SetEntityLinkPacket (0x29) SALIENTE ya interceptado
 *    (SetEntityLinkOutbound.translate -> trackRidingVehicle: from=vehiculo, to=jinete,
 *    TYPE_RIDE=1, learniendo state.vehicleEntityId), y cada MovePlayerPacket 41-84 del jinete
 *    montado se traduce NORMAL (0x13, movimiento propio del jugador intacto) MAS un 0x12 derivado
 *    para el vehiculo rastreado. El nucleo re-valida en MoveEntityAbsoluteProcessor.java:24-31
 *    (riding != null, riding.getId() == pk.eid, isControlling asiento 0) y llama a
 *    EntityBoat.onInput (EntityBoat.java:481-483) -> setPositionAndRotation(x, y - 0.375, z,
 *    headYaw % 360, 0).
 * 4) Mapeo de coordenadas derivado de Nukkit-Retro (0.14 funcional): y' = (y_wire - 1.0) + 0.375
 *    = y_wire - 0.625 y boatYaw = (headYaw + 90) % 360.
 *
 * La difusion a otros visores ya existia y no se toca: Entity.broadcastMovement emite
 * MoveEntityAbsolute y PacketTranslator.translateMoveEntityOutbound lo traduce a 0x9C (0.14) /
 * 0x0F (0.15).
 *
 * El paquete canonico derivado se valida con el codec REAL de Nukkit-MOT
 * (cn.nukkit.network.protocol.MoveEntityAbsolutePacket, protocol 113), la misma ruta que consume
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

    /** Sesion 41-84 montada: jugador playerEid, vehiculo vehicleEid (aprendido del link saliente). */
    private static LegacySessionState stateRiding(int rawProtocol, long playerEid, long vehicleEid) {
        LegacySessionState state = stateWithPlayer(rawProtocol, playerEid);
        state.setVehicleEntityId(vehicleEid);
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

    /** Wire v113 SetEntityLinkPacket (0x29): from VarLong zigzag (vehiculo) + to VarLong zigzag (jinete) + type byte. */
    private static byte[] setEntityLinkV113Wire(long from, long to, int type) {
        LegacyStream out = LegacyStream.writer(16);
        out.writeByte(0x29);
        // Post commit 98a0c7f de Nukkit-MOT: putEntityUniqueId -> putVarLong zigzag
        out.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, from);
        out.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, to);
        out.writeByte(type);
        return out.toByteArray();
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
    void ridingSelfMove015AlsoMovesTrackedBoat() {
        // Jinete montado (vehiculo 2002 rastreado del link saliente) que envia su PROPIO
        // MovePlayerPacket (eid = 1001 = el del jugador): el caso real del cliente 0.15.
        LegacySessionState state = stateRiding(84, 1001L, 2002L);
        byte[] wire = movePlayer015Wire(1001L, 10.5f, 62.0f, -3.25f, 45.0f, 0.0f, 0.0f, true);

        assertTrue(LegacyPipelineHandler.isRidingVehicleMovePlayerInbound(wire, LegacyProtocol.PROTOCOL_84, state),
                "jinete montado + MovePlayerPacket: debe derivarse el movimiento del vehiculo");
        byte[] canonical = LegacyPipelineHandler.buildLegacyVehicleMoveAbsoluteInbound(wire, LegacyProtocol.PROTOCOL_84, state);
        assertEquals(0x12, canonical[0] & 0xFF,
                "el movimiento derivado del barco debe ser MoveEntityAbsolute canonico (0x12)");

        // Decode con el codec REAL del nucleo (protocol 113): la misma ruta que consume
        // MoveEntityAbsoluteProcessor en produccion.
        cn.nukkit.network.protocol.MoveEntityAbsolutePacket pk = decodeCanonicalV113(canonical);
        assertEquals(2002L, pk.eid, "eid del VEHICULO rastreado (link saliente), no el eid del wire (jinete)");
        assertEquals(10.5f, (float) pk.x, 1e-4f);
        // y' = (y_wire - 1.0 [Nukkit-Retro]) + 0.375 [getBaseOffset canonico] = 62.0 - 0.625
        assertEquals(61.375f, (float) pk.y, 1e-4f, "y debe compensar el mapeo legacy (-1.0) mas el baseOffset canonico (+0.375)");
        assertEquals(-3.25f, (float) pk.z, 1e-4f);
        // boatYaw = (headYaw_wire + 90) % 360 = 90 (Nukkit-Retro Player.java:2064)
        assertEquals(90.0f, (float) pk.headYaw, 0.1f, "boatYaw = headYaw_wire + 90");
        assertTrue(pk.onGround, "onGround del wire debe llegar como FLAG_GROUND");
        assertFalse(pk.teleport, "FLAG_TELEPORT nunca se emite");
    }

    @Test
    void ridingSelfMove015KeepsOwnPlayerMovePacket() {
        // El movimiento PROPIO del jinete (0x13) sigue intacto: el pipeline ANADE el 0x12 del
        // vehiculo, no lo sustituye (el nucleo mueve al jinete y su rotacion como en Nukkit-Retro).
        LegacySessionState state = stateRiding(84, 1001L, 2002L);
        byte[] wire = movePlayer015Wire(1001L, 10.5f, 62.0f, -3.25f, 45.0f, 0.0f, 0.0f, true);

        PacketTranslator.InboundResult res = PacketTranslator.translateInbound(wire, LegacyProtocol.PROTOCOL_84, state);
        assertNotNull(res);
        assertNotNull(res.canonicalPacket());
        assertEquals(0x13, res.canonicalPacket()[0] & 0xFF, "el movimiento propio del jinete sigue siendo MovePlayer canonico");
        LegacyStream in = LegacyStream.reader(res.canonicalPacket(), 1, res.canonicalPacket().length - 1);
        assertEquals(1001L, in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113), "eid del propio jugador");
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        assertEquals(10.5f, pos[0], 1e-6f);
        assertEquals(62.0f, pos[1], 1e-6f);
        assertEquals(-3.25f, pos[2], 1e-6f);
    }

    @Test
    void ridingSelfMove014WithWrapperAlsoDerives() {
        // 0.14 con wrapper 0x8e y eid crudo del propio jugador (la forma 0.14 real post
        // commit 98a0c7f: el cliente ecoa el eid tal como lo recibio en StartGamePacket):
        // alineado por translateMovePlayerInbound014Result y con el 0x12 derivado igualmente.
        LegacySessionState state = stateRiding(70, 42L, 77L);
        // headYaw_wire = 270 -> boatYaw = 0; y_wire = 60 -> barco.y = 59.0
        byte[] wire = movePlayer014Wire(42L, 5.0f, 60.0f, 8.0f, 315.0f, 270.0f, 0.0f, false, true);

        assertTrue(LegacyPipelineHandler.isRidingVehicleMovePlayerInbound(wire, LegacyProtocol.PROTOCOL_70, state),
                "0.14 montado con wrapper 0x8e y eid crudo propio: el disparador es la montura, no el eid");
        byte[] canonical = LegacyPipelineHandler.buildLegacyVehicleMoveAbsoluteInbound(wire, LegacyProtocol.PROTOCOL_70, state);
        assertEquals(0x12, canonical[0] & 0xFF);

        cn.nukkit.network.protocol.MoveEntityAbsolutePacket pk = decodeCanonicalV113(canonical);
        assertEquals(77L, pk.eid, "vehiculo rastreado (77), no el eid del wire (42)");
        assertEquals(5.0f, (float) pk.x, 1e-4f);
        assertEquals(59.375f, (float) pk.y, 1e-4f, "60.0 - 1.0 + 0.375");
        assertEquals(8.0f, (float) pk.z, 1e-4f);
        assertEquals(0.0f, (float) pk.headYaw, 0.1f, "(270 + 90) % 360 = 0");
        assertFalse(pk.onGround);
    }

    @Test
    void notRidingSelfMoveInboundStaysOnlyPlayerPacket() {
        // Sin montura rastreada: el mismo self-move NO deriva ningun 0x12 (comportamiento previo).
        LegacySessionState state = stateWithPlayer(84, 1001L);
        byte[] wire = movePlayer015Wire(1001L, 1.0f, 2.0f, 3.0f, 10.0f, 20.0f, 30.0f, true);
        assertFalse(LegacyPipelineHandler.isRidingVehicleMovePlayerInbound(wire, LegacyProtocol.PROTOCOL_84, state),
                "sin vehiculo rastreado no hay derivacion vehicular");
        PacketTranslator.InboundResult res = PacketTranslator.translateInbound(wire, LegacyProtocol.PROTOCOL_84, state);
        assertNotNull(res);
        assertEquals(0x13, res.canonicalPacket()[0] & 0xFF, "el movimiento propio sigue siendo MovePlayer canonico");
    }

    @Test
    void ridingMovePlayerInbound90PlusUntouched() {
        // 90-112 NO VERIFICADO por el usuario: la derivacion no debe aplicar a esas familias
        // aunque haya vehiculo rastreado.
        LegacySessionState state = stateRiding(112, 55L, 2002L);
        // Wire estilo 1.1 early (tabla identidad): pid 0x13 + eid varlong
        LegacyStream out = LegacyStream.writer(32);
        out.writeByte(0x13);
        out.writeUnsignedVarLong(55L);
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
        assertFalse(LegacyPipelineHandler.isRidingVehicleMovePlayerInbound(wire, LegacyProtocol.PROTOCOL_112, state),
                "90-112 debe seguir por el camino previo sin derivacion vehicular");
    }

    @Test
    void truncatedRidingMoveDoesNotDeriveAndLegacyPathKeepsContract() {
        // Payload truncado sin xyz (payload < 32B): el disparador devuelve false (no deriva) y el
        // flujo previo conserva su contrato: translateInbound lanza la misma excepcion que
        // lanzaria con ese payload corto y el catch del loop inbound lo descarta con un warn.
        LegacyStream out = LegacyStream.writer(16);
        out.writeByte(0x10);
        out.writeLongBE(1001L); // eid del jinete, pero sin coordenadas
        byte[] wire = out.toByteArray();
        LegacySessionState state = stateRiding(84, 1001L, 2002L);
        assertFalse(LegacyPipelineHandler.isRidingVehicleMovePlayerInbound(wire, LegacyProtocol.PROTOCOL_84, state),
                "payload corto (< 32B) no deriva vehiculo");
    }

    @Test
    void outboundRideLinkLearnsVehicleForThisPlayer() {
        // SetEntityLinkPacket v113 saliente TYPE_RIDE (1): from=vehiculo 2002, to=jinete 1001 ->
        // la sesion del jinete 1001 aprende vehicleEntityId = 2002 y la traduccion legacy sigue
        // emitiendose (0x24 en 0.15 con from/to Long BE + type).
        LegacySessionState state = stateWithPlayer(84, 1001L);
        byte[] v113Link = setEntityLinkV113Wire(2002L, 1001L, 1);

        PacketTranslator.OutboundResult res = SetEntityLinkOutbound.translate(v113Link, LegacyProtocol.PROTOCOL_84, state);
        assertNotNull(res);
        assertNotNull(res.legacyPacket());
        assertEquals(2002L, state.getVehicleEntityId(), "el link TYPE_RIDE del propio jinete aprende el vehiculo");
        assertEquals(1, res.legacyPacket()[res.legacyPacket().length - 1] & 0xFF, "el type byte llega intacto al final del paquete legado");
    }

    @Test
    void outboundRideLinkForOtherRiderIsNotLearned() {
        // El link se difunde a TODOS los viewers: un link de OTRO jugador (to=9999) montando otro
        // barco (from=3003) no debe tocar el rastro de esta sesion.
        LegacySessionState state = stateRiding(84, 1001L, 2002L);
        SetEntityLinkOutbound.translate(setEntityLinkV113Wire(3003L, 9999L, 1), LegacyProtocol.PROTOCOL_84, state);
        assertEquals(2002L, state.getVehicleEntityId(), "el link de otro jinete no cambia el vehiculo rastreado");
    }

    @Test
    void outboundPassengerLinkIsNotLearnedAsControlledVehicle() {
        // TYPE_PASSENGER (2, segundo asiento): no controla el vehiculo (EntityBoat.isControlling
        // exige asiento 0), no se rastrea.
        LegacySessionState state = stateWithPlayer(84, 1001L);
        SetEntityLinkOutbound.translate(setEntityLinkV113Wire(2002L, 1001L, 2), LegacyProtocol.PROTOCOL_84, state);
        assertEquals(-1L, state.getVehicleEntityId(), "TYPE_PASSENGER no se rastrea como vehiculo controlado");
    }

    @Test
    void outboundRemoveLinkClearsTrackedVehicle() {
        // Desmonte (TYPE_REMOVE=0) del propio jinete sobre el vehiculo rastreado -> rastro limpio.
        LegacySessionState state = stateRiding(84, 1001L, 2002L);
        SetEntityLinkOutbound.translate(setEntityLinkV113Wire(2002L, 1001L, 0), LegacyProtocol.PROTOCOL_84, state);
        assertEquals(-1L, state.getVehicleEntityId(), "el desmonte del propio jinete limpia el vehiculo rastreado");

        // Y el desmonte de OTRO jinete sobre el mismo vehiculo NO limpia el rastro propio.
        LegacySessionState state2 = stateRiding(84, 1001L, 2002L);
        SetEntityLinkOutbound.translate(setEntityLinkV113Wire(2002L, 9999L, 0), LegacyProtocol.PROTOCOL_84, state2);
        assertEquals(2002L, state2.getVehicleEntityId(), "el desmonte de otro jinete no limpia el rastro propio");
    }

    @Test
    void vehicleMoveWithoutSessionStateKeepsLegacyBehavior() {
        // Sin estado de sesion (o ids aun no fijados) el disparador no aplica.
        byte[] wire = movePlayer015Wire(1001L, 10.5f, 62.0f, -3.25f, 45.0f, 0.0f, 0.0f, true);
        assertFalse(LegacyPipelineHandler.isRidingVehicleMovePlayerInbound(wire, LegacyProtocol.PROTOCOL_84, null));
        assertFalse(LegacyPipelineHandler.isRidingVehicleMovePlayerInbound(
                wire, LegacyProtocol.PROTOCOL_84, stateWithPlayer(84, -1L)));
        PacketTranslator.InboundResult res = PacketTranslator.translateInbound(wire, LegacyProtocol.PROTOCOL_84);
        assertNotNull(res);
        assertEquals(0x13, res.canonicalPacket()[0] & 0xFF, "sin estado de sesion no hay derivacion vehicular");
    }
}
