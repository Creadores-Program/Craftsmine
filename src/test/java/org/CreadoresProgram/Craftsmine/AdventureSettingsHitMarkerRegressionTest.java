package org.CreadoresProgram.Craftsmine;

import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;

import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regresion de AdventureSettingsPacket saliente (v113 0x37) hacia 0.14.x/0.15.x (41-84),
 * implicado en "atacar a un jugador creativo (invulnerable) reproduce flash rojo fantasma
 * en clientes 0.15.x (80-84)".
 *
 * === DIAGNOSTICO (verificado contra codigo real de era y del nucleo) ===
 *
 * 1) Formato de alambre < 90 (identico para 41-70 y 80-84): 3 x int32 BIG-endian
 *    (flags, userPermission, globalPermission).
 *    - Multiversion-014 legacy/p84/AdventureSettingsPacket.php:44-49 y legacy/p70:44-49
 *      (pack("N") = BE, unica serializacion que estuvo frente a clientes reales 0.14/0.15).
 *    - Nukkit-Retro AdventureSettingsPacket.java:107-110 (putInt = Binary.writeInt BE,
 *      Binary.java:349-356).
 *    - PID: 0xBC en 0.14 (Multiversion p70/Info.php:84), 0x31 en 0.15 (p84/Info.php:86,
 *      MySoft PacketsIds81.php:74, Neko-OLD ProtocolInfo.java:83) - ya mapeados en
 *      PacketIdMapper.initV014/initV015.
 *
 * 2) Layout de bits de ERA 0.13-0.15 (el MISMO para 0.14 y 0.15):
 *      0x01 world_immutable, 0x02 no_pvp, 0x04 no_pvm, 0x08 no_pve,
 *      0x40 auto_jump, 0x80 can_switch_between_walking_and_flying, 0x100 noclip.
 *    - Neko-OLD (Nukkit de era, CURRENT_PROTOCOL=v0_15_10, solo 81-84 aceptados,
 *      ProtocolInfo.java:26-31) usa esta tabla para 0.15: AdventureSettings.update:67-103.
 *    - MySoft define los bits como PRE_V_0_15_0_* y los aplica a TODO < 90
 *      (Player.syncAbilities:1873-1888); Multiversion-014 hace lo mismo
 *      (Player.syncAbilities:1013-1029).
 *    - El layout moderno (AUTO_JUMP=0x20, ALLOW_FLIGHT=0x40, NO_CLIP=0x80, WORLD_BUILDER=0x100,
 *      FLYING=0x200) llega con los VarInts de 0.16+ (Nukkit-Retro encode:111-114 para >= 90),
 *      rango que aqui es passthrough intacto. La rama isBefore0160 de Nukkit-Retro
 *      (AdventureSettingsPacket.java:59-77) contradice a los tres servidores de era y no tiene
 *      cobertura de test 0.15 (Legacy014PacketTest solo fija 0.14 y Legacy100PacketTest 1.0/1.1).
 *
 * 3) RAIZ DEL FLASH ROJO 80-84: faltaba la convencion de era no_pvp|no_pvm|no_pve SIEMPRE
 *    activos ("Remove hit markers client-side", Neko-OLD AdventureSettings.update:81-83;
 *    Multiversion-014 Player.syncAbilities:1014-1016 para todo < 90). El cliente 0.15 predice
 *    el golpe localmente (linaje MCPE: Player::attack -> entity.hurt() local, mHurtTime decae
 *    por tick y ningun paquete lo limpia) aunque el nucleo 113 rechace el ataque en silencio
 *    (InteractProcessor_v113.handleAttack:115-118 retorna antes de target.attack cuando la
 *    victima es creativa, sin difundir nada). Con la base 0x0E el cliente 0.15 deja de predecir
 *    y el feedback de dano queda 100% impulsado por los broadcasts del nucleo
 *    (EntityEvent HURT_ANIMATION, verificado en la reproduccion empirica rakexp/client_run.log
 *    FASE 2), igualando el comportamiento ya observado de 41-70 y 113 (el cliente 1.x bloquea
 *    hurtEffects locales con mAbilities.mInvulnerable: mcpe100-src Player.cpp:1375-1382).
 *
 * 4) Campos que NO existen < 90 y se descartan: entityUniqueId (campo 1.2+, Nukkit-MOT
 *    AdventureSettingsPacket.decode:69-82 solo lo lee >= v1_2_0; MySoft >= PROTOCOL_130),
 *    flags2 ATTACK_PLAYERS/ATTACK_MOBS/OPERATOR/BUILD/TELEPORT/MINE/DOORS/OPEN_CONTAINERS
 *    (BITFLAG_SECOND_SET, 1.2+), MUTED 1.1 (0x400), WORLD_BUILDER/FLYING/SHOW_NAME_TAGS sin
 *    bit de era. El inbound < 90 es irrelevante: los clientes 0.14/0.15 no lo envian (decode()
 *    vacio en Multiversion p70/p84 y Neko-OLD) y el procesador del nucleo lo descarta de todos
 *    modos por entityUniqueId=0 != player.getId() (Nukkit-MOT AdventureSettingsProcessor:27-29).
 *
 * Estos tests fijan los bytes exactos de era para que futuros cambios no rompan la paridad:
 *  - supervivencia (v113 AUTO_JUMP=0x20) -> flags 0x4E = Neko-OLD survival byte a byte.
 *  - creativo (v113 AUTO_JUMP|ALLOW_FLIGHT=0x60) -> flags 0xCE = Neko-OLD creative byte a byte
 *    (pre-fix la captura empirica mostraba 0xC0/0x40 SIN la base 0x0E).
 *  - 41-70 comparte layout, solo cambia el PID (0xBC).
 *  - 90-112 passthrough varint intacto.
 */
class AdventureSettingsHitMarkerRegressionTest {

    private static byte[] v113Adventure(int flags, int cmdPerm) {
        LegacyStream p = LegacyStream.writer(16);
        p.writeByte(ProtocolInfo_v113.ADVENTURE_SETTINGS_PACKET & 0xFF);
        p.writeUnsignedVarInt(flags);
        p.writeUnsignedVarInt(cmdPerm);
        return p.toByteArray();
    }

    private static LegacyStream translatedPayload(byte[] v113Packet, LegacyProtocol proto) {
        PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(v113Packet, proto, true);
        assertFalse(out.suppress());
        byte[] legacy = out.legacyPacket();
        assertNotNull(legacy);
        return LegacyStream.reader(legacy, 1, legacy.length - 1);
    }

    /**
     * Jugador en supervivencia con autojump activo (default del nucleo 113, Nukkit-MOT
     * AdventureSettings.Type.AUTO_JUMP defaultValue=true): v113 0x20 -> 0x4E, exactamente
     * los flags que Neko-OLD enviaba a clientes 0.15.10 reales para el mismo estado
     * (0x02|0x04|0x08|0x40, AdventureSettings.update:79-95).
     */
    @Test
    void survivalPlayerFlagsMatchNekoOldEraBytes() {
        byte[] legacy = PacketTranslator.translateOutbound(
                v113Adventure(0x20, 0), LegacyProtocol.PROTOCOL_84, true).legacyPacket();
        assertEquals(13, legacy.length, "pid + 3 x intBE");
        assertEquals(0x31, legacy[0] & 0xFF, "PID AdventureSettings 0.15 (PacketIdMapper.initV015)");
        LegacyStream r = LegacyStream.reader(legacy, 1, legacy.length - 1);
        assertEquals(0x02 | 0x04 | 0x08 | 0x40, r.readIntBE(), "0x4E: base 0x0E + auto_jump de era");
        assertEquals(0, r.readIntBE(), "userPermission = min(2, cmdPerm=0)");
        assertEquals(2, r.readIntBE(), "globalPermission = PERMISSION_HOST");
        assertEquals(0, r.remaining(), "sin bytes extra en el alambre < 90");
    }

    /**
     * Jugador creativo (nucleo 113: AUTO_JUMP|ALLOW_FLIGHT = 0x60; Nukkit-MOT
     * setAllowFlight(true) al entrar en creativo): -> 0xCE, byte a byte igual que Neko-OLD
     * (0x02|0x04|0x08|0x40|0x80). Pre-fix la captura empirica (rakexp/client_run.log
     * "ADVENTURE_SETTINGS flags=0xc0") carecia de la base 0x0E que suprime la prediccion
     * local de golpes del cliente 0.15.
     */
    @Test
    void creativePlayerFlagsMatchNekoOldEraBytes() {
        LegacyStream r = translatedPayload(v113Adventure(0x20 | 0x40, 0), LegacyProtocol.PROTOCOL_84);
        assertEquals(0x02 | 0x04 | 0x08 | 0x40 | 0x80, r.readIntBE(), "0xCE: base 0x0E + auto_jump + can_fly");
        assertEquals(0, r.readIntBE());
        assertEquals(2, r.readIntBE());
    }

    /**
     * 41-70 (0.14.x) comparte el MISMO layout de bits de era; solo cambia el PID (0xBC,
     * Multiversion-014 p70/Info.php:84). La base 0x0E aplica igual (Multiversion-014
     * Player.syncAbilities:1013-1016 para todo < 90).
     */
    @Test
    void sameEraLayoutAppliesTo014Family() {
        for (LegacyProtocol proto : new LegacyProtocol[]{LegacyProtocol.PROTOCOL_41, LegacyProtocol.PROTOCOL_70}) {
            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                    v113Adventure(0x20 | 0x40, 1), proto, true);
            assertFalse(out.suppress(), "proto " + proto.getProtocol());
            byte[] legacy = out.legacyPacket();
            assertEquals(0xBC, legacy[0] & 0xFF, "PID AdventureSettings 0.14 (proto " + proto.getProtocol() + ")");
            LegacyStream r = LegacyStream.reader(legacy, 1, legacy.length - 1);
            assertEquals(0x02 | 0x04 | 0x08 | 0x40 | 0x80, r.readIntBE(), "proto " + proto.getProtocol());
            assertEquals(1, r.readIntBE(), "userPermission = min(2, cmdPerm=1) OPERATOR");
            assertEquals(2, r.readIntBE());
        }
    }

    /**
     * La base fija no_pvp|no_pvm|no_pve (0x0E) debe estar SIEMPRE presente, incluso con
     * flags v113 = 0 (jugador sin autojump ni permisos): sin ella el cliente 0.15 reactiva
     * la prediccion local de golpes y reaparece el flash rojo fantasma al atacar entidades
     * cuyo dano el nucleo rechaza en silencio (p.ej. victima creativa).
     */
    @Test
    void noPvpNoPvmNoPveBaseIsAlwaysPresent() {
        LegacyStream r = translatedPayload(v113Adventure(0x00, 0), LegacyProtocol.PROTOCOL_84);
        assertEquals(0x0E, r.readIntBE(), "base fija de era aunque el nucleo no envie flags");
        assertEquals(0, r.readIntBE());
        assertEquals(2, r.readIntBE());
    }

    /**
     * v113 NO_PVM (0x02) mapea a no_pvm de era (0x04) y v113 NO_MVP (0x04) a no_pve (0x08),
     * nunca a no_pvp (0x02): en v113 NO EXISTE flag PVP (es control de servidor:
     * pvpEnabled/gamerule, InteractProcessor_v113.handleAttack:119-121). La salida es la
     * base 0x0E (los bits ya estan cubiertos); el mapeo explicito fija la semantica.
     */
    @Test
    void v113NoPvmNoMvpMapToTheirEraCounterparts() {
        LegacyStream r = translatedPayload(v113Adventure(0x02 | 0x04, 0), LegacyProtocol.PROTOCOL_84);
        assertEquals(0x0E, r.readIntBE());
    }

    /**
     * Espectador (v113 AUTO_JUMP|ALLOW_FLIGHT|NO_CLIP|FLYING = 0x2E0 + WORLD_IMMUTABLE):
     * NO_CLIP (0x80) -> noclip de era (0x100); FLYING (0x200) no tiene bit < 90 y se descarta
     * (la tabla de era termina en 0x100, Neko-OLD AdventureSettings.update:67-78).
     * WORLD_IMMUTABLE (0x01) pasa directo al mismo bit.
     */
    @Test
    void spectatorNoClipTranslatesAndFlyingIsDropped() {
        int v113Spectator = 0x01 | 0x20 | 0x40 | 0x80 | 0x200;
        LegacyStream r = translatedPayload(v113Adventure(v113Spectator, 0), LegacyProtocol.PROTOCOL_84);
        assertEquals(0x0E | 0x01 | 0x40 | 0x80 | 0x100, r.readIntBE(),
                "0x1CF: base + world_immutable + auto_jump + can_fly + noclip, sin flying");
    }

    /**
     * 90-112 ya habla el formato varint del nucleo (Nukkit-Retro encode:111-114): el payload
     * v113 debe pasar intacto SIN reescribirse (ni base 0x0E ni intBE), solo se reetiqueta el
     * PID por familia: 0x36 en V0_16 (90, PacketIdMapper.initV016:247), 0x37 en V1_0_0 (100,
     * initV100:324) y 0x37 identidad en 1.1.x (initV110Table:465-468).
     */
    @Test
    void protocols90To112RemainPurePassthrough() {
        int[][] cases = {
                {90, 0x36}, {100, 0x37}, {112, 0x37}
        };
        for (int[] c : cases) {
            LegacyProtocol proto = LegacyProtocol.resolve(c[0]);
            assertEquals(c[0], proto.getProtocol());
            byte[] v113 = v113Adventure(0x60, 1);
            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(v113, proto, true);
            assertFalse(out.suppress(), "proto " + c[0]);
            byte[] legacy = out.legacyPacket();
            assertEquals(c[1], legacy[0] & 0xFF, "PID por familia en proto " + c[0]);
            assertEquals(v113.length, legacy.length, "longitud intacta en proto " + c[0]);
            assertArrayEquals(
                    java.util.Arrays.copyOfRange(v113, 1, v113.length),
                    java.util.Arrays.copyOfRange(legacy, 1, legacy.length),
                    "payload varint intacto en proto " + c[0]);
        }
    }
}
