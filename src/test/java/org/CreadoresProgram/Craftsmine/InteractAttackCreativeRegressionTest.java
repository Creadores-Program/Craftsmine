package org.CreadoresProgram.Craftsmine;

import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;
import io.netty.channel.ChannelId;

import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry.LegacySessionState;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regresion del camino de paquetes implicado en "atacar a un jugador en modo creativo
 * (invulnerable) reproduce animacion de dano en clientes 0.15.x (80-84)".
 *
 * === DIAGNOSTICO (verificado contra codigo real y reproducido de extremo a extremo) ===
 *
 * 1) El nucleo 113 NO emite ningun paquete al rechazar un ataque contra un jugador creativo:
 *    - InteractProcessor_v113.handleAttack (Nukkit-MOT
 *      src/main/java/cn/nukkit/network/process/processor/v113/InteractProcessor_v113.java:115-118)
 *      hace "return" anticipado si ((Player) target).gamemode & 0x01) > 0, ANTES de llamar a
 *      target.attack(...).
 *    - Player.attack (Nukkit-MOT Player.java:8381-8384) cancela el EntityDamageEvent para
 *      creativo/espectador y devuelve false sin difundir nada.
 *    - EntityLiving.attack solo difunde EntityEventPacket.HURT_ANIMATION cuando el dano SE APLICA
 *      (EntityLiving.java:161-166); Player.attack reenvia HURT solo a la propia victima cuando
 *      hay dano real (Player.java:8407-8413).
 *    El comportamiento es identico para cualquier protocolo del cliente: el chequeo ocurre antes
 *    de cualquier ramificacion por protocolo.
 *
 * 2) Reproduccion empirica (Nukkit-MOT real + CraftsmineNKM + dos clientes 0.15.10 simulados
 *    proto 84/RakNet 7, ambos generados en el mundo, victima creativa):
 *    - FASE 1 (victima CREATIVA): 5x InteractPacket ATTACK (0x1e accion 2) llegan al nucleo y se
 *      traducen correctamente (log plugin: "IN [Atk | p84] 0x1e -> v113 0x21"). El unico trafico
 *      saliente hacia el atacante en esa ventana son UpdateBlockPacket (v113 0x16 -> 0x13) del
 *      asentamiento del mundo: CERO EntityEvent/HURT, SetHealth, SetEntityMotion,
 *      UpdateAttributes o Animate.
 *    - FASE 2 (CONTROL, victima en SUPERVIVENCIA tras /gamemode 0): el mismo ataque produce
 *      EntityEventPacket HURT_ANIMATION (v113 0x1c -> 0x18, eid=1, event=2) hacia el atacante y
 *      hacia la victima, exactamente como Nukkit-MOT con un cliente 1.1 real.
 *    Conclusion: el servidor y la capa de traduccion se comportan de forma identica a la era
 *    (Nukkit-Retro 0.14 Player.java:2804-2808, MySoft attackEntity, Multiversion-014/VeoZax
 *    p84: ningun servidor de era envia nada al cancelarse un ataque).
 *
 * 3) Por tanto, el "flash rojo + animacion de dano" que muestran los clientes 0.15.x reales al
 *    golpear a un jugador creativo es PREDICCION LOCAL del propio cliente 0.15 (el linaje del
 *    cliente MCPE simula el ataque localmente: Player::attack -> entity.hurt(); ver cliente
 *    MCPE 1.0.0 restaurado, Player.cpp:1481-1540 y Player.cpp:1375-1380 "mAbilities.mInvulnerable",
 *    Mob.cpp:811+ hurtEffects). El estado local mHurtTime solo decae por tick (Mob.cpp:475-476)
 *    y NINGUN paquete del servidor lo limpia, por lo que no existe correccion servidor posible:
 *    0.14 (41-70) no predice y 1.1 (113) tampoco (hurtEffects esta bloqueado por isClientSide()
 *    en Mob.cpp:812-814), lo que explica exactamente la matriz observada por el usuario:
 *    41-70 sin flash, 80-84 con flash, 113 sin flash. Estado de 90-112 respecto al flash del
 *    CLIENTE: NO VERIFICADO (requiere cliente real de esa era; el comportamiento del SERVIDOR
 *    es identico por construccion, ver punto 1).
 *
 * 4) NO VERIFICADO (pendiente de prueba con cliente real 0.15.10 frente a servidor vanilla de
 *    era): si el ghost flash tambien aparece alli. El analisis de mecanismo (ningun servidor de
 *    era envia nada al rechazar el ataque) indica que si apareceria igual.
 *
 * Estos tests fijan el contrato del camino de paquetes para que futuros cambios no rompan la
 * paridad de era verificada:
 *  - Entrada: InteractPacket ATTACK 0.15 -> v113 0x21 byte-exacto.
 *  - Salida: EntityEventPacket HURT (v113 0x1c) -> 0x18 con eid SIN remapear en 80-84
 *    (el eid crudo coincide con el de StartGamePacket en todas las familias post 98a0c7f).
 *  - Salida: AnimatePacket SWING -> 0x27 accion byte plano + eid longBE en 80-84.
 */
class InteractAttackCreativeRegressionTest {

    private static final ChannelId DUMMY_CHANNEL = new ChannelId() {
        @Override public String asShortText() { return "regress015"; }
        @Override public String asLongText() { return "regress015-long"; }
        @Override public int compareTo(ChannelId o) { return asLongText().compareTo(o.asLongText()); }
    };

    /**
     * InteractPacket LEFT_CLICK (2) de un cliente 0.15.x debe llegar al nucleo 113 como
     * InteractPacket v113 (0x21) con accion 2 y el eid del objetivo intacto.
     * Es el unico paquete que el cliente envia al atacar; si el nucleo rechaza el ataque
     * (objetivo creativo) no hay respuesta, y eso es exactamente el comportamiento de era.
     */
    @Test
    void interactAttackInbound015TranslatesFaithfully() {
        for (LegacyProtocol proto : new LegacyProtocol[]{
                LegacyProtocol.PROTOCOL_80, LegacyProtocol.PROTOCOL_81, LegacyProtocol.PROTOCOL_84
        }) {
            // p84 InteractPacket: action byte + target longBE (Multiversion-014 p84/InteractPacket.php:37-44,
            // Nukkit-Retro InteractPacket.java:21-24)
            LegacyStream legacy = LegacyStream.writer(16);
            legacy.writeByte(0x1E); // PID_INTERACT (PacketIdMapper.initV015)
            legacy.writeByte(2);    // ACTION_LEFT_CLICK (ataque)
            legacy.writeLongBE(12345L);

            PacketTranslator.InboundResult result = PacketTranslator.translateInbound(
                    legacy.toByteArray(), proto, new LegacySessionState(DUMMY_CHANNEL, null, proto.getProtocol())
            );
            assertFalse(result.suppress(), "proto " + proto.getProtocol());
            byte[] canonical = result.canonicalPacket();
            assertNotNull(canonical);
            assertEquals(ProtocolInfo_v113.INTERACT_PACKET & 0xFF, canonical[0] & 0xFF, "proto " + proto.getProtocol());
            LegacyStream reader = LegacyStream.reader(canonical, 1, canonical.length - 1);
            assertEquals(2, reader.readByte(), "accion de ataque preservada");
            assertEquals(12345L, reader.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113),
                    "eid del objetivo preservado (proto " + proto.getProtocol() + ")");
        }
    }

    /**
     * Cuando el nucleo SI difunde dano (objetivo NO creativo), el HURT_ANIMATION (v113 0x1c,
     * event=2) debe llegar al cliente 0.15 como 0x18 con eid longBE del runtime id crudo:
     * el eid coincide con el de StartGamePacket en todas las familias (sin remapeo), tanto
     * en 0.14.x como en 0.15.x (el adaptador toLegacy014EntityId ya fue eliminado).
     */
    @Test
    void entityEventHurtOutbound015KeepsRuntimeEidUnmapped() {
        long victimEid = 77L;

        LegacyStream hurtV113 = LegacyStream.writer(16);
        hurtV113.writeByte(ProtocolInfo_v113.ENTITY_EVENT_PACKET & 0xFF);
        hurtV113.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, victimEid);
        hurtV113.writeByte(2); // HURT_ANIMATION
        hurtV113.writeUnsignedVarInt(0); // data (ignorado en < 90)

        LegacySessionState state = new LegacySessionState(DUMMY_CHANNEL, null, 84);
        state.setPlayerEntityId(77L); // el eid de la victima COINCIDE con el del jugador local

        PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                hurtV113.toByteArray(), LegacyProtocol.PROTOCOL_84, true, state
        );
        assertFalse(out.suppress());
        byte[] legacy = out.legacyPacket();
        assertEquals(0x18, legacy[0] & 0xFF, "ENTITY_EVENT 0.15");
        LegacyStream reader = LegacyStream.reader(legacy, 1, legacy.length - 1);
        // El eid debe pasar INTACTO: el jugador local recibe su eid crudo en 80-84
        assertEquals(77L, reader.readEntityRuntimeId(LegacyProtocol.PROTOCOL_84),
                "80-84 conserva el eid crudo igual que StartGamePacket");
        assertEquals(2, reader.readByte(), "event HURT_ANIMATION preservado");
        assertEquals(0, reader.remaining(), "0.15 EntityEvent no lleva campo data");
    }

    /**
     * Contraste 41-70: para el jugador LOCAL, el eid fluye crudo y coincide con el eid real
     * que StartGamePacket escribio en 0.14 (post commit 98a0c7f el wire v113 es VarLong zigzag
     * y el adaptador toLegacy014EntityId ya no es necesario). Este test garantiza que el eid
     * viaja igual en todas las familias (41-70 y 80-84).
     */
    @Test
    void entityEventHurtOutbound014KeepsRawEidForLocalPlayer() {
        long victimEid = 77L;

        LegacyStream hurtV113 = LegacyStream.writer(16);
        hurtV113.writeByte(ProtocolInfo_v113.ENTITY_EVENT_PACKET & 0xFF);
        hurtV113.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, victimEid);
        hurtV113.writeByte(2);

        LegacySessionState state = new LegacySessionState(DUMMY_CHANNEL, null, 70);
        state.setPlayerEntityId(77L);

        PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                hurtV113.toByteArray(), LegacyProtocol.PROTOCOL_70, true, state
        );
        assertFalse(out.suppress());
        LegacyStream reader = LegacyStream.reader(out.legacyPacket(), 1, out.legacyPacket().length - 1);
        // El eid del jugador local viaja crudo en 0.14.x, igual que en 0.15.x
        assertEquals(77L, reader.readEntityRuntimeId(LegacyProtocol.PROTOCOL_70),
                "0.14 conserva el eid crudo del jugador local, igual que StartGamePacket");
    }

    /**
     * El swing del atacante (AnimatePacket v113 accion 1) se difunde a los observadores 0.15
     * como 0x27 con accion byte plano (sin zigzag varint) y eid longBE.
     */
    @Test
    void animateSwingOutbound015UsesPlainByteAction() {
        LegacyStream swingV113 = LegacyStream.writer(16);
        swingV113.writeByte(ProtocolInfo_v113.ANIMATE_PACKET & 0xFF);
        swingV113.writeVarInt(1); // SWING_ARM (zigzag varint en v113)
        swingV113.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 55L);

        PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                swingV113.toByteArray(), LegacyProtocol.PROTOCOL_84, true, null
        );
        assertFalse(out.suppress());
        byte[] legacy = out.legacyPacket();
        assertEquals(0x27, legacy[0] & 0xFF, "ANIMATE 0.15");
        assertEquals(1, legacy[1] & 0xFF, "accion byte plano (p84 AnimatePacket.php:37-44)");
        LegacyStream reader = LegacyStream.reader(legacy, 2, legacy.length - 2);
        assertEquals(55L, reader.readEntityRuntimeId(LegacyProtocol.PROTOCOL_84));
        assertEquals(0, reader.remaining(), "sin rowingTime para acciones no-remo en 0.15");
    }
}
