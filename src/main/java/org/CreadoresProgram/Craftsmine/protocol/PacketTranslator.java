package org.CreadoresProgram.Craftsmine.protocol;

import cn.nukkit.network.protocol.TextPacket;
import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.zip.DataFormatException;

import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry;
import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry.EntitySpawnInfo;
import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry.LegacySessionState;

/**
 * Traductor de paquetes bidireccional entre los protocolos legados 41-112 y el protocolo canonico
 * 113 (v1_1_0) de Nukkit-MOT, con parches completos de entidades, bloques, items, NBT y sonidos.
 * Las skins NUNCA se interceptan ni reemplazan: Nukkit-MOT las gestiona de forma nativa y el
 * traductor solo serializa la estructura de skin que espera cada protocolo, byte a byte igual
 * a como la envia el nucleo.
 */
public final class PacketTranslator {

    private static final int SPECIAL_CREATIVE_WINDOW = 0x79;

    /**
     * Tipo de ventana del Brewing Stand en el alambre (identico en 0.14.x y v113):
     * Nukkit-Retro InventoryType.java:15 BREWING_STAND(..., 4) y Nukkit-MOT
     * InventoryType.java:19 BREWING_STAND(..., 4); Multiversion-014 WindowTypes::BREWING_STAND = 4.
     */
    private static final int BREWING_STAND_WINDOW_TYPE = 4;

    /** TYPE_SYSTEM en el alambre legado 80..112: valor 5 de la tabla PROTOCOL_81 de MySoft
     *  (TextPacketTypeIds.php). Esa tabla rige todo 81..132 porque MultiversionEnums elige la
     *  primera tabla con clave menor o igual al protocolo destino (la siguiente es PROTOCOL_133). */
    private static final int TEXT_TYPE_SYSTEM_LEGACY_WIRE = 5;

    public record InboundResult(byte[] canonicalPacket, boolean suppress) {
        public static InboundResult forward(byte[] canonicalPacket) {
            return new InboundResult(canonicalPacket, false);
        }

        public static InboundResult drop() {
            return new InboundResult(null, true);
        }
    }

    public record OutboundResult(byte[] legacyPacket, boolean suppress, boolean synthesizeResourceComplete) {
        public static OutboundResult forward(byte[] legacyPacket) {
            return new OutboundResult(legacyPacket, false, false);
        }

        public static OutboundResult drop(boolean synthesizeResourceComplete) {
            return new OutboundResult(null, true, synthesizeResourceComplete);
        }
    }

    public record LoginSniffResult(
            int rawProtocol,
            String username,
            byte[] canonicalV113LoginPacket,
            long clientId,
            byte[] skinData,
            boolean slim
    ) {
    }

    private PacketTranslator() {
    }

    /**
     * Detecta y normaliza un LoginPacket entrante (desde 80..112 hacia canonico 113).
     * Retorna null si el paquete ya es >= 113 o no es LoginPacket.
     */
    public static LoginSniffResult tryNormalizeLogin(byte[] rawPacket, int minAllowed, int maxAllowed) throws DataFormatException {
        if (rawPacket == null || rawPacket.length < 5) {
            return null;
        }
        int pid = rawPacket[0] & 0xFF;
        if (pid == 0x8F || pid == 0x82) {
            return tryNormalizePre80Login(rawPacket, minAllowed, maxAllowed);
        }
        if (pid != (ProtocolInfo_v113.LOGIN_PACKET & 0xFF)) {
            return null;
        }
        LegacyStream in = LegacyStream.reader(rawPacket, 1, rawPacket.length - 1);
        int proto = in.readIntBE();
        if (proto == 0 && in.remaining() >= 4) {
            in.position(in.position() - 2);
            proto = in.readIntBE();
        }
        if (proto >= LegacyProtocol.CANONICAL_NUKKIT_PROTOCOL || proto < minAllowed || proto > maxAllowed) {
            return null;
        }

        LegacyProtocol source = LegacyProtocol.resolve(proto);
        if (proto >= 90 && in.remaining() > 0) {
            in.readByte(); // gameEdition en 90..129
        }

        byte[] connectionPayload;
        if (proto < 110) {
            byte[] compressed = in.readByteArray(source);
            connectionPayload = BatchCodec.inflateZlibOrRaw(compressed, 0, compressed.length, 8 * 1024 * 1024);
        } else {
            connectionPayload = in.readByteArray(LegacyProtocol.PROTOCOL_113);
        }

        String username = extractDisplayName(connectionPayload);

        LegacyStream out = LegacyStream.writer(connectionPayload.length + 16);
        out.writeByte(ProtocolInfo_v113.LOGIN_PACKET & 0xFF);
        out.writeIntBE(LegacyProtocol.CANONICAL_NUKKIT_PROTOCOL);
        out.writeByte(0);
        out.writeByteArray(LegacyProtocol.PROTOCOL_113, connectionPayload);
        return new LoginSniffResult(proto, username, out.toByteArray(), 0L, null, false);
    }

    public static byte[] buildSyntheticResourcePackCompleteV113() {
        LegacyStream out = LegacyStream.writer(8);
        out.writeByte(ProtocolInfo_v113.RESOURCE_PACK_CLIENT_RESPONSE_PACKET & 0xFF);
        out.writeByte(4); // STATUS_COMPLETED
        out.writeShortLE(0);
        return out.toByteArray();
    }

    /**
     * Traduce un sub-paquete entrante desde el protocolo legado hacia v113 canonico.
     */
    public static InboundResult translateInbound(byte[] rawPacket, LegacyProtocol source) {
        return translateInbound(rawPacket, source, null);
    }

    /**
     * Traduce un sub-paquete entrante desde el protocolo legado hacia v113 canonico con contexto de sesion.
     */
    public static InboundResult translateInbound(byte[] rawPacket, LegacyProtocol source, LegacySessionState state) {
        if (rawPacket == null || rawPacket.length == 0) {
            return InboundResult.drop();
        }
        // 0.14.0+ (45-70): el cliente antepone el byte de wrapper 0x8e a CADA sub-paquete dentro del
        // BatchPacket 0x92 (el mismo byte que usa como cabecera de frame RakNet). Nukkit-Retro lo
        // consume en Network.processBatch con "is014orLater = (buf[0] & 0xff) == 0x8e && buf.length >= 2"
        // -> dataOffset=2, packetId=buf[1] (Network.java:218-227) y VeoZax lee el pid en pktBuf[1] con el
        // stream arrancando en offset 2 (Legacy014BatchDecoder.php:84-86). Sin consumirlo, el pid se leia
        // como 0x8e (no mapeado en PacketIdMapper.initV014, tabla 0x8f..0xcb) y TODO el inbound post-login
        // del cliente 0.14 se descartaba: el servidor nunca veia el MovePlayerPacket (0x9d) y el jugador
        // quedaba congelado para el servidor. 0x8e no es un pid valido 0.14, por lo que la deteccion es
        // inequivoca y los sub-paquetes sin wrapper (VeoZax RakLibInterface.php:186-188) siguen funcionando.
        int pidOffset = 1;
        // El wrapper 0x8e solo existe desde 0.14.0 (protocolo 45). En 0.11.x-0.13.x el id
        // de paquete viaja directo y 0x8e es MoveEntity en la tabla de 0.11.
        if (source.usesWrapper8e() && (rawPacket[0] & 0xFF) == 0x8e && rawPacket.length >= 2) {
            pidOffset = 2;
        }
        int legacyId = rawPacket[pidOffset - 1] & 0xFF;
        int v113Id = PacketIdMapper.toV113(source, legacyId);
        if (v113Id == PacketIdMapper.UNMAPPED) {
            return InboundResult.drop();
        }

        byte[] payload = java.util.Arrays.copyOfRange(rawPacket, pidOffset, rawPacket.length);

        // En 0.15.x (< 90), los comandos "/" y "./" se envian en TextPacket tipo CHAT -> CommandStepPacket_v113 (0x4f)
        if ((v113Id & 0xFF) == 0x09 && source.isBefore90()) {
            InboundResult cmdStep = tryTranslatePre90CommandTextInbound(payload, source);
            if (cmdStep != null) {
                return cmdStep;
            }
        }

        // En 0.15.x (< 90), RespawnPacket del cliente solicita reaparicion (Nukkit < 388 lo ignora -> usar PlayerAction ACTION_RESPAWN=7)
        if ((v113Id & 0xFF) == 0x2d && source.isBefore90()) {
            return InboundResult.forward(buildPre90RespawnActionPacket(state));
        }

        // En 0.14.x (< 80), MovePlayerPacket debe alinear eid con StartGamePacket y evitar VarLong > 32-bit o payloads cortos en P113
        if ((v113Id & 0xFF) == 0x13 && source.isBefore80()) {
            return translateMovePlayerInbound014Result(payload, state);
        }

        // En 0.14.x (< 80), PlayerActionPacket debe alinear eid con StartGamePacket (evitando VarLong > 32-bit en P113),
        // aceptar payloads de 28/22 bytes o cortos sin EOF y mapear actionId hacia v113.
        if ((v113Id & 0xFF) == 0x24 && source.isBefore80()) {
            return translatePlayerActionInbound014Result(payload, state);
        }

        // En 0.14.x (< 80), MobArmorEquipmentPacket debe alinear eid con StartGamePacket (evitando VarLong > 32-bit)
        // y decodificar los 4 slots (incluyendo formato corto de 16/17B y formato completo con daño/NBT) sin EOF.
        if ((v113Id & 0xFF) == 0x20 && source.isBefore80()) {
            return translateMobArmorInbound014Result(payload, source, state);
        }

        // En 0.14.x (< 80), MobEquipmentPacket debe alinear eid con StartGamePacket (evitando VarLong > 32-bit)
        // y decodificar payloads de 18B (con item/windowId/nbt) y variantes cortas sin EOF.
        if ((v113Id & 0xFF) == 0x1f && source.isBefore80()) {
            return translateMobEquipmentInbound014Result(payload, source, state);
        }

        // En 0.14.x (< 80), AnimatePacket debe alinear eid con StartGamePacket (evitando VarLong > 32-bit)
        // y aceptar payloads estandar (9B) y extendidos (12..15B) sin EOF.
        if ((v113Id & 0xFF) == 0x2c && source.isBefore80()) {
            return translateAnimateInbound014Result(payload, state);
        }

        byte[] translatedPayload = switch (v113Id & 0xFF) {
            case 0x09 -> translateTextInbound(payload, source);
            case 0x13 -> translateMovePlayerInbound(payload, source);
            case 0x15 -> translateRemoveBlockInbound(payload, source);
            case 0x1f -> translateMobEquipmentInbound(payload, source);
            case 0x20 -> translateMobArmorInbound(payload, source);
            case 0x21 -> translateInteractInbound(payload, source);
            case 0x23 -> translateUseItemInbound(payload, source);
            case 0x24 -> translatePlayerActionInbound(payload, source);
            case 0x2c -> translateAnimateInbound(payload, source);
            case 0x2d -> translateRespawnInbound(payload, source);
            case 0x2e -> translateDropItemInbound(payload, source);
            case 0x31 -> translateContainerCloseInbound(payload, source, state);
            case 0x32 -> translateContainerSetSlotInbound(payload, source);
            case 0x36 -> translateCraftingEventInbound(payload, source);
            case 0x37 -> translateAdventureSettingsInbound(payload, source);
            case 0x38 -> translateBlockEntityDataInbound(payload, source);
            case 0x39 -> translatePlayerInputInbound(payload, source);
            case 0x44 -> translateMapInfoRequestInbound(payload, source);
            case 0x45 -> translateRequestChunkRadiusInbound(payload, source);
            case 0x47 -> translateItemFrameDropInbound(payload, source);
            default -> payload;
        };

        byte[] result = new byte[1 + translatedPayload.length];
        result[0] = (byte) (v113Id & 0xFF);
        System.arraycopy(translatedPayload, 0, result, 1, translatedPayload.length);
        return InboundResult.forward(result);
    }

    /**
     * Traduce un sub-paquete saliente desde v113 canonico hacia el protocolo del cliente legado.
     */
    public static OutboundResult translateOutbound(byte[] v113Packet, LegacyProtocol target, boolean bypassResourcePacks015) {
        return translateOutbound(v113Packet, target, bypassResourcePacks015, null);
    }

    /**
     * Traduce un sub-paquete saliente desde v113 canonico hacia el protocolo legado usando estado de sesion.
     * Las skins viajan sin tocar: solo se re-serializa la estructura que espera cada protocolo.
     */
    public static OutboundResult translateOutbound(
            byte[] v113Packet,
            LegacyProtocol target,
            boolean bypassResourcePacks015,
            LegacySessionState state
    ) {
        if (v113Packet == null || v113Packet.length == 0) {
            return OutboundResult.drop(false);
        }
        int v113Id = v113Packet[0] & 0xFF;

        if (target.isBefore90() && bypassResourcePacks015) {
            if (v113Id == (ProtocolInfo_v113.RESOURCE_PACKS_INFO_PACKET & 0xFF)) {
                return OutboundResult.drop(true);
            }
            if (v113Id == (ProtocolInfo_v113.RESOURCE_PACK_STACK_PACKET & 0xFF)) {
                return OutboundResult.drop(false);
            }
        }

        byte[] payload = java.util.Arrays.copyOfRange(v113Packet, 1, v113Packet.length);

        // 0.11 no tiene PlayerList: se usa como cache de skins para AddPlayer.
        if (target.getProtocol() == 27 && v113Id == (ProtocolInfo_v113.PLAYER_LIST_PACKET & 0xFF)) {
            cachePlayerListFor011(payload, state);
            return OutboundResult.drop(false);
        }

        // Paquetes con logica especial de supresion o puente entre tipos
        switch (v113Id) {
            case 0x0d -> {
                return translateAddEntityOutbound(payload, target, state);
            }
            case 0x0e -> {
                return translateRemoveEntityOutbound(payload, target, state);
            }
            case 0x0f -> {
                return translateAddItemEntityOutbound(payload, target);
            }
            case 0x11 -> {
                return translateTakeItemEntityOutbound(payload, target);
            }
            case 0x19 -> {
                return LegacyContentMapper.translateLevelSoundEventOutbound(payload, target);
            }
            case 0x1a -> {
                return LegacyContentMapper.translateLevelEventOutbound(payload, target);
            }
            case 0x1c -> {
                EntitySpawnInfo spawnInfo = resolveEntitySpawnInfo(payload, state, true);
                return LegacyContentMapper.translateEntityEventOutbound(payload, target, spawnInfo, state);
            }
            case 0x1d -> {
                return translateMobEffectOutboundResult(payload, target, state);
            }
            case 0x29 -> {
                return translateSetEntityLinkOutbound(payload, target);
            }
            case 0x30 -> {
                return translateContainerOpenOutboundResult(payload, target, state);
            }
            case 0x31 -> {
                // Evita reenviar inventarios modernos mal mapeados a 0x31 como ContainerClosePacket (1 byte)
                if (payload.length > 1) {
                    return OutboundResult.drop(false);
                }
            }
            case 0x32 -> {
                return translateContainerSetSlotOutboundResult(payload, target, state);
            }
            case 0x33 -> {
                // SetData de fuel del Brewing Stand (propiedades 1/2) se suprime < 113: sube al switch
                // superior porque necesita estado de sesion (tipo de ventana) y puede suprimirse.
                return translateContainerSetDataOutbound(payload, target, state);
            }
            case 0x34 -> {
                return translateContainerSetContentOutboundResult(payload, target, state);
            }
            case 0x38 -> {
                return translateBlockEntityDataOutbound(payload, target);
            }
            case 0x43 -> {
                return translateMapItemDataOutbound(payload, target);
            }
            case 0x57 -> {
                return LegacyContentMapper.translatePlaySoundOutbound(payload, target);
            }
            default -> {
            }
        }

        int legacyId = PacketIdMapper.toLegacy(target, v113Id);
        if (legacyId == PacketIdMapper.UNMAPPED) {
            return OutboundResult.drop(false);
        }

        byte[] translatedPayload = switch (v113Id) {
            case 0x02 -> translatePlayStatusOutbound(payload, target);
            case 0x05 -> translateDisconnectOutbound(payload, target);
            case 0x06 -> translateResourcePacksInfoOutbound(payload, target);
            case 0x07 -> translateResourcePackStackOutbound(payload, target);
            case 0x09 -> translateTextOutbound(payload, target);
            case 0x0a -> translateSetTimeOutbound(payload, target);
            case 0x0b -> translateStartGameOutbound(payload, target, state);
            case 0x0c -> translateAddPlayerOutbound(payload, target, state);
            // 0x0e (RemoveEntity) y 0x11 (TakeItemEntity) se manejan en el switch superior
            // con traduccion completa (pid + payload) via OutboundResult
            case 0x12 -> translateMoveEntityOutbound(payload, target);
            case 0x13 -> translateMovePlayerOutbound(payload, target, state);
            case 0x16 -> translateUpdateBlockOutbound(payload, target);
            case 0x17 -> translateAddPaintingOutbound(payload, target);
            case 0x18 -> translateExplodeOutbound(payload, target);
            case 0x1b -> translateBlockEventOutbound(payload, target);
            case 0x1e -> translateUpdateAttributesOutbound(payload, target);
            case 0x1f -> translateMobEquipmentOutbound(payload, target, state);
            case 0x20 -> translateMobArmorOutbound(payload, target, state);
            case 0x24 -> translatePlayerActionOutbound(payload, target, state);
            case 0x26 -> translateHurtArmorOutbound(payload, target);
            case 0x27 -> translateSetEntityDataOutbound(payload, target, state);
            case 0x28 -> translateSetEntityMotionOutbound(payload, target, state);
            case 0x2a -> translateSetHealthOutbound(payload, target);
            case 0x2b -> translateSetSpawnPositionOutbound(payload, target);
            case 0x2c -> translateAnimateOutbound(payload, target, state);
            case 0x2d -> translateRespawnOutbound(payload, target);
            // 0x30 (ContainerOpen) se maneja en el switch superior con traduccion completa
            // (pid + payload) via OutboundResult: sanitizacion de tipo de ventana y slots reales 0.14.x.
            case 0x31 -> translateContainerCloseOutbound(payload, target, state);
            case 0x35 -> translateCraftingDataOutbound(payload, target);
            case 0x37 -> translateAdventureSettingsOutbound(payload, target);
            case 0x3a -> ChunkTranslator.translateOutbound(payload, target);
            case 0x3c -> translateSetDifficultyOutbound(payload, target);
            case 0x3d -> {
                if (state != null) {
                    state.clearEntities();
                }
                yield translateChangeDimensionOutbound(payload, target);
            }
            case 0x3e -> translateSetPlayerGameTypeOutbound(payload, target);
            case 0x3f -> translatePlayerListOutbound(payload, target);
            case 0x42 -> translateSpawnExperienceOrbOutbound(payload, target);
            case 0x46 -> translateChunkRadiusUpdatedOutbound(payload, target);
            case 0x49 -> translateGameRulesChangedOutbound(payload, target);
            case 0x56 -> translateTransferOutbound(payload, target);
            default -> payload;
        };

        byte[] result = new byte[1 + translatedPayload.length];
        result[0] = (byte) (legacyId & 0xFF);
        System.arraycopy(translatedPayload, 0, result, 1, translatedPayload.length);
        return OutboundResult.forward(result);
    }

    private static EntitySpawnInfo resolveEntitySpawnInfo(byte[] v113Payload, LegacySessionState state, boolean runtimeId) {
        if (state == null || v113Payload == null || v113Payload.length == 0) {
            return null;
        }
        try {
            LegacyStream r = LegacyStream.reader(v113Payload);
            long eid = runtimeId
                    ? r.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113)
                    : r.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
            return state.getEntity(eid);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static InboundResult tryTranslatePre90CommandTextInbound(byte[] payload, LegacyProtocol src) {
        if (payload.length < 3) {
            return null;
        }
        LegacyStream in = LegacyStream.reader(payload);
        int type = in.readByte();
        if (type != 1 || in.remaining() < 4) { // TYPE_CHAT
            return null;
        }
        in.readString(src); // source
        String message = in.readString(src);
        if (message == null) {
            return null;
        }
        String trimmed = message.trim();
        if (!trimmed.startsWith("/") && !trimmed.startsWith("./")) {
            return null;
        }
        String cmd = trimmed.startsWith("./") ? trimmed.substring(2).trim() : trimmed.substring(1).trim();
        if (cmd.isEmpty()) {
            return InboundResult.drop();
        }
        LegacyStream out = LegacyStream.writer(cmd.length() + 32);
        out.writeByte(ProtocolInfo_v113.COMMAND_STEP_PACKET & 0xFF);
        out.writeString(LegacyProtocol.PROTOCOL_113, cmd);
        out.writeString(LegacyProtocol.PROTOCOL_113, "default");
        out.writeUnsignedVarInt(0); // uvarint1
        out.writeUnsignedVarInt(0); // currentStep
        out.writeBoolean(true);     // done
        out.writeUnsignedVarInt(0); // clientId
        out.writeString(LegacyProtocol.PROTOCOL_113, "{}");
        out.writeString(LegacyProtocol.PROTOCOL_113, "");
        return InboundResult.forward(out.toByteArray());
    }

    private static byte[] buildPre90RespawnActionPacket(LegacySessionState state) {
        long eid = (state != null && state.getPlayerEntityId() > 0) ? state.getPlayerEntityId() : 1L;
        LegacyStream out = LegacyStream.writer(24);
        out.writeByte(ProtocolInfo_v113.PLAYER_ACTION_PACKET & 0xFF);
        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, eid);
        out.writeVarInt(7); // PlayerActionPacket.ACTION_RESPAWN
        out.writeBlockPosition(LegacyProtocol.PROTOCOL_113, 0, 0, 0);
        out.writeVarInt(0);
        return out.toByteArray();
    }

    // =========================================================================
    // Inbound translators (Client [80..112] -> Canonical [113])
    // =========================================================================

    private static byte[] translateTextInbound(byte[] payload, LegacyProtocol src) {
        if (!src.isBefore90()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(payload.length + 8);
        int type = in.readByte();
        if (src.isBefore80()) {
            switch (type) {
                case 1 -> { // TYPE_CHAT
                    out.writeByte(TextPacket.TYPE_CHAT);
                    out.writeString(LegacyProtocol.PROTOCOL_113, in.readString(src));
                    out.writeString(LegacyProtocol.PROTOCOL_113, in.readString(src));
                }
                case 2 -> { // TYPE_TRANSLATION
                    out.writeByte(TextPacket.TYPE_TRANSLATION);
                    out.writeString(LegacyProtocol.PROTOCOL_113, in.readString(src));
                    int count = in.readByte();
                    out.writeUnsignedVarInt(count);
                    for (int i = 0; i < count && in.remaining() > 0; i++) {
                        out.writeString(LegacyProtocol.PROTOCOL_113, in.readString(src));
                    }
                }
                case 3 -> { // TYPE_POPUP (VeoZax: source+message | Retro: message)
                    String first = in.readString(src);
                    String source = "";
                    String message = first;
                    if (in.remaining() >= 2) {
                        source = first;
                        message = in.readString(src);
                    }
                    out.writeByte(TextPacket.TYPE_POPUP);
                    out.writeString(LegacyProtocol.PROTOCOL_113, message);
                    if (!source.isEmpty()) {
                        out.writeUnsignedVarInt(1);
                        out.writeString(LegacyProtocol.PROTOCOL_113, source);
                    } else {
                        out.writeUnsignedVarInt(0);
                    }
                }
                case 4 -> { // 0.14 TYPE_TIP -> v113 TYPE_TIP (5, solo message)
                    String first = in.readString(src);
                    String message = in.remaining() >= 2 ? in.readString(src) : first;
                    out.writeByte(TextPacket.TYPE_TIP);
                    out.writeString(LegacyProtocol.PROTOCOL_113, message);
                }
                case 5 -> { // 0.14 TYPE_SYSTEM -> v113 TYPE_SYSTEM (6)
                    out.writeByte(TextPacket.TYPE_SYSTEM);
                    out.writeString(LegacyProtocol.PROTOCOL_113, in.readString(src));
                }
                default -> { // TYPE_RAW (0) u otros
                    out.writeByte(type);
                    out.writeString(LegacyProtocol.PROTOCOL_113, in.readString(src));
                }
            }
            return out.toByteArray();
        }
        out.writeByte(type);
        switch (type) {
            case 1, 7, 8 -> {
                out.writeString(LegacyProtocol.PROTOCOL_113, in.readString(src));
                out.writeString(LegacyProtocol.PROTOCOL_113, in.readString(src));
            }
            case 3 -> {
                out.writeString(LegacyProtocol.PROTOCOL_113, in.readString(src));
                out.writeString(LegacyProtocol.PROTOCOL_113, in.readString(src));
            }
            case 2 -> {
                out.writeString(LegacyProtocol.PROTOCOL_113, in.readString(src));
                int count = in.readByte();
                out.writeUnsignedVarInt(count);
                for (int i = 0; i < count && in.remaining() > 0; i++) {
                    out.writeString(LegacyProtocol.PROTOCOL_113, in.readString(src));
                }
            }
            default -> out.writeString(LegacyProtocol.PROTOCOL_113, in.readString(src));
        }
        return out.toByteArray();
    }

    private static InboundResult translateMovePlayerInbound014Result(byte[] payload, LegacySessionState state) {
        if (payload == null || payload.length < 32) {
            return InboundResult.drop();
        }
        long eid = readLongBE(payload, 0);
        if (state != null && state.getPlayerEntityId() > 0) {
            // Post commit 98a0c7f de Nukkit-MOT el StartGame v113 escribe el uniqueId como VarLong
            // zigzag y translateStartGameOutbound envia al cliente 0.14.x el eid crudo (sin unzigzag):
            // el eco del cliente ES el playerId real; 0/negativos/oversized son basura de cliente.
            long playerId = state.getPlayerEntityId();
            if (eid == playerId || eid == 0L || eid < 0L || eid > 0xFFFFFFFFL) {
                eid = playerId;
            }
        } else if (eid < 0L || eid > 0xFFFFFFFFL) {
            eid &= 0xFFFFFFFFL;
        }

        int rawMode = payload.length >= 33 ? (payload[32] & 0xFF) : 0;
        int mode = switch (rawMode) {
            case 0 -> 0; // MODE_NORMAL
            case 1 -> 1; // MODE_RESET
            case 2 -> 3; // 0.14 MODE_ROTATION (2) -> v113 MODE_PITCH (3)
            default -> 0; // nunca emitir MODE_TELEPORT (2) sin teleportCause/teleportItem
        };
        boolean onGround = payload.length >= 34 && payload[33] != 0;

        int eidLen = 1;
        long tmp = eid;
        while ((tmp & ~0x7FL) != 0L) {
            eidLen++;
            tmp >>>= 7;
        }

        byte[] out = new byte[28 + eidLen];
        int p = 0;
        out[p++] = ProtocolInfo_v113.MOVE_PLAYER_PACKET;
        tmp = eid;
        while ((tmp & ~0x7FL) != 0L) {
            out[p++] = (byte) ((tmp & 0x7FL) | 0x80L);
            tmp >>>= 7;
        }
        out[p++] = (byte) (tmp & 0x7FL);

        // x, y, z (BE -> LE)
        writeIntLE(out, p, readIntBE(payload, 8));
        writeIntLE(out, p + 4, readIntBE(payload, 12));
        writeIntLE(out, p + 8, readIntBE(payload, 16));
        // v113 ordena pitch, yaw, headYaw (0.14 ordena yaw[20], headYaw[24], pitch[28])
        writeIntLE(out, p + 12, readIntBE(payload, 28));
        writeIntLE(out, p + 16, readIntBE(payload, 20));
        writeIntLE(out, p + 20, readIntBE(payload, 24));
        p += 24;
        out[p++] = (byte) mode;
        out[p++] = (byte) (onGround ? 1 : 0);
        out[p] = 0; // ridingEid = 0
        return InboundResult.forward(out);
    }

    private static byte[] translateMovePlayerInbound(byte[] payload, LegacyProtocol src) {
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(64);
        long eid = in.readEntityRuntimeId(src);
        float[] pos = in.readVector3(src);
        float pitch, yaw, headYaw;
        if (src.isBefore90()) {
            yaw = in.readFloatBE();
            headYaw = in.readFloatBE();
            pitch = in.readFloatBE();
        } else {
            pitch = in.readFloatLE();
            yaw = in.readFloatLE();
            headYaw = in.readFloatLE();
        }
        int mode = in.readByte();
        if (src.isBefore80() && mode == 2) {
            mode = 3; // 0.14 MODE_ROTATION (2) -> v113 MODE_PITCH (3)
        }
        boolean onGround = in.readBoolean();
        long ridingEid = !src.isBefore110() ? in.readEntityRuntimeId(src) : 0L;
        int teleportCause = 0;
        int teleportItem = 0;
        if (mode == 2 && !src.isBefore110() && in.remaining() >= 8) {
            teleportCause = in.readIntLE();
            teleportItem = in.readIntLE();
        }

        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, eid);
        out.writeVector3(LegacyProtocol.PROTOCOL_113, pos[0], pos[1], pos[2]);
        out.writeFloatLE(pitch);
        out.writeFloatLE(yaw);
        out.writeFloatLE(headYaw);
        out.writeByte(mode);
        out.writeBoolean(onGround);
        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, ridingEid);
        if (mode == 2) {
            out.writeIntLE(teleportCause);
            out.writeIntLE(teleportItem);
        }
        return out.toByteArray();
    }

    private static byte[] translateRemoveBlockInbound(byte[] payload, LegacyProtocol src) {
        if (!src.isBefore90()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(16);
        if (src.isBefore80() && payload.length == 12) {
            int x = in.readIntBE();
            int y = in.readIntBE();
            int z = in.readIntBE();
            out.writeBlockPosition(LegacyProtocol.PROTOCOL_113, x, y, z);
            return out.toByteArray();
        }
        in.readEntityRuntimeId(src);
        int x = in.readIntBE();
        int z = in.readIntBE();
        int y = in.readByte();
        out.writeBlockPosition(LegacyProtocol.PROTOCOL_113, x, y, z);
        return out.toByteArray();
    }

    private static byte[] translateUseItemInbound(byte[] payload, LegacyProtocol src) {
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(64);
        int[] bp = in.readBlockPosition(src);
        int blockId = src.getProtocol() >= 92 ? in.readUnsignedVarInt() : 0;
        // En 0.15.x face es signed byte (0xFF = -1 para usar item en el aire / comer / lanzar)
        int face = src.isBefore90() ? (byte) in.readByte() : in.readVarInt();
        float[] clickPos = in.readVector3(src);
        float[] playerPos = in.readVector3(src);
        int slot;
        if (src.isBefore0140()) {
            // 0.11.x-0.13.x no envian el slot tras la posicion del jugador.
            slot = 0;
        } else if (src.isBefore80()) {
            slot = canReadPre80SlotAfterInt(in) ? in.readIntBE() : 0;
        } else {
            slot = src.isBefore90() ? in.readIntBE() : in.readVarInt();
        }
        LegacyStream.LegacySlot item = normalizeInboundMapSlot(in.readSlot(src), src);

        out.writeBlockPosition(LegacyProtocol.PROTOCOL_113, bp[0], bp[1], bp[2]);
        out.writeUnsignedVarInt(blockId);
        out.writeVarInt(face);
        out.writeVector3(LegacyProtocol.PROTOCOL_113, clickPos[0], clickPos[1], clickPos[2]);
        out.writeVector3(LegacyProtocol.PROTOCOL_113, playerPos[0], playerPos[1], playerPos[2]);
        out.writeByte(slot);
        out.writeSlot(LegacyProtocol.PROTOCOL_113, item);
        return out.toByteArray();
    }

    private static InboundResult translatePlayerActionInbound014Result(byte[] payload, LegacySessionState state) {
        if (payload == null || payload.length < 12) {
            return InboundResult.drop();
        }
        long eid = readLongBE(payload, 0);
        if (state != null && state.getPlayerEntityId() > 0) {
            // Post commit 98a0c7f: el cliente 0.14.x ecoa el eid crudo recibido en StartGamePacket
            // (sin unzigzag); 0/negativos/oversized se normalizan al playerId de la sesion.
            long playerId = state.getPlayerEntityId();
            if (eid == playerId || eid == 0L || eid < 0L || eid > 0xFFFFFFFFL) {
                eid = playerId;
            }
        } else if (eid < 0L || eid > 0xFFFFFFFFL) {
            eid &= 0xFFFFFFFFL;
        }

        int rawAction = readIntBE(payload, 8);
        int action = rawAction == 13 ? 14 : rawAction; // 0.14 ACTION_DIMENSION_CHANGE (13) -> v113 ACK (14)

        int x;
        int y;
        int z;
        int face;
        if (payload.length >= 28) {
            x = readIntBE(payload, 12);
            y = readIntBE(payload, 16);
            z = readIntBE(payload, 20);
            face = readIntBE(payload, 24);
        } else if (payload.length == 22) {
            x = readIntBE(payload, 12);
            y = payload[16] & 0xFF;
            z = readIntBE(payload, 17);
            face = (byte) payload[21];
        } else {
            x = payload.length >= 16 ? readIntBE(payload, 12) : 0;
            y = payload.length >= 20 ? readIntBE(payload, 16) : (payload.length >= 17 ? (payload[16] & 0xFF) : 0);
            z = payload.length >= 24 ? readIntBE(payload, 20) : 0;
            face = payload.length >= 25 ? (byte) payload[24] : 0;
        }

        int zigAction = (action << 1) ^ (action >> 31);
        int zigX = (x << 1) ^ (x >> 31);
        int zigZ = (z << 1) ^ (z >> 31);
        int zigFace = (face << 1) ^ (face >> 31);

        int totalLen = 1
                + unsignedVarLongSize(eid)
                + unsignedVarIntSize(zigAction)
                + unsignedVarIntSize(zigX)
                + unsignedVarIntSize(y)
                + unsignedVarIntSize(zigZ)
                + unsignedVarIntSize(zigFace);

        byte[] out = new byte[totalLen];
        int p = 0;
        out[p++] = ProtocolInfo_v113.PLAYER_ACTION_PACKET;
        p = writeUnsignedVarLongTo(out, p, eid);
        p = writeUnsignedVarIntTo(out, p, zigAction);
        p = writeUnsignedVarIntTo(out, p, zigX);
        p = writeUnsignedVarIntTo(out, p, y);
        p = writeUnsignedVarIntTo(out, p, zigZ);
        writeUnsignedVarIntTo(out, p, zigFace);
        return InboundResult.forward(out);
    }

    private static byte[] translatePlayerActionInbound(byte[] payload, LegacyProtocol src) {
        if (!src.isBefore90() && !src.isBefore92()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(32);
        long eid = in.readEntityRuntimeId(src);
        int action = src.isBefore90() ? in.readIntBE() : in.readVarInt();
        int[] bp = in.readBlockPosition(src);
        int face = src.isBefore90() ? in.readIntBE() : in.readVarInt();

        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, eid);
        out.writeVarInt(action);
        out.writeBlockPosition(LegacyProtocol.PROTOCOL_113, bp[0], bp[1], bp[2]);
        out.writeVarInt(face);
        return out.toByteArray();
    }

    private static byte[] translatePlayerActionOutbound(byte[] payload, LegacyProtocol dst, LegacySessionState state) {
        // Espejo exacto del inbound: < 90 usa Long + IntBE x5 (Nukkit-Retro PlayerActionPacket.java:49-56;
        // MySoft PlayerActionPacket.php:107-109,115-118); 90..91 usan VarLong/VarInt con Y como byte
        // (MySoft NetworkBinaryStream.php:1120-1128, umbral PROTOCOL_92 para Y UnsignedVarInt);
        // >= 92 comparte layout con v113. Los valores de action 0..18 son identicos en la tabla
        // PROTOCOL_81 de MySoft (PlayerActionIds.php:360-380, rige 81..129) y en v113: no se remapean.
        if (!dst.isBefore90() && !dst.isBefore92()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        int action = in.readVarInt();
        int[] bp = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);
        int face = in.readVarInt();

        if (dst.isBefore80()) {
            // El eid fluye crudo: post commit 98a0c7f de Nukkit-MOT el StartGame v113 escribe
            // el uniqueId como VarLong zigzag y translateStartGameOutbound envia el valor real
            // al cliente 0.14.x, asi que el resto de paquetes del propio jugador debe usar ese
            // mismo eid (readEntityRuntimeId ya lo decodifica exacto).
            int wireAction = action == 14 ? 13 : action;
            byte[] out = new byte[28];
            writeLongBE(out, 0, eid);
            writeIntBE(out, 8, wireAction);
            writeIntBE(out, 12, bp[0]);
            writeIntBE(out, 16, bp[1]);
            writeIntBE(out, 20, bp[2]);
            writeIntBE(out, 24, face);
            return out;
        }

        LegacyStream out = LegacyStream.writer(32);
        out.writeEntityRuntimeId(dst, eid);
        if (dst.isBefore90()) {
            out.writeIntBE(action);
            out.writeBlockPosition(dst, bp[0], bp[1], bp[2]);
            out.writeIntBE(face);
        } else {
            out.writeVarInt(action);
            out.writeBlockPosition(dst, bp[0], bp[1], bp[2]);
            out.writeVarInt(face);
        }
        return out.toByteArray();
    }

    private static byte[] translateInteractInbound(byte[] payload, LegacyProtocol src) {
        if (!src.isBefore90()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(16);
        int action = in.readByte();
        long target = in.readEntityRuntimeId(src);
        out.writeByte(action);
        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, target);
        return out.toByteArray();
    }

    private static long normalize014InboundEid(long eid, LegacySessionState state) {
        if (state != null && state.getPlayerEntityId() > 0) {
            // Post commit 98a0c7f: el eco del cliente 0.14.x es el eid crudo de StartGamePacket
            // (el wire ya no lleva el unzigzag del workaround pre-commit).
            long playerId = state.getPlayerEntityId();
            if (eid == playerId || eid == 0L || eid < 0L || eid > 0xFFFFFFFFL) {
                return playerId;
            }
            return eid;
        }
        if (eid < 0L || eid > 0xFFFFFFFFL) {
            return eid & 0xFFFFFFFFL;
        }
        return eid;
    }

    private static InboundResult translateAnimateInbound014Result(byte[] payload, LegacySessionState state) {
        if (payload == null || payload.length < 9) {
            return InboundResult.drop();
        }
        int action;
        long eid;
        int rowOff;
        if (payload.length >= 12
                && payload[0] == 0
                && payload[1] == 0
                && payload[2] == 0
                && (payload[3] & 0xFF) != 0
                && (payload[3] & 0xFF) <= 130) {
            action = payload[3] & 0xFF;
            eid = readLongBE(payload, 4);
            rowOff = 12;
        } else {
            action = payload[0] & 0xFF;
            eid = readLongBE(payload, 1);
            rowOff = 9;
        }
        eid = normalize014InboundEid(eid, state);

        int zigAction = (action << 1) ^ (action >> 31);
        boolean hasRowingTime = (action == 128 || action == 129);
        int totalLen = 1
                + unsignedVarIntSize(zigAction)
                + unsignedVarLongSize(eid)
                + (hasRowingTime ? 4 : 0);

        byte[] out = new byte[totalLen];
        int p = 0;
        out[p++] = ProtocolInfo_v113.ANIMATE_PACKET;
        p = writeUnsignedVarIntTo(out, p, zigAction);
        p = writeUnsignedVarLongTo(out, p, eid);
        if (hasRowingTime) {
            if (payload.length >= rowOff + 4) {
                out[p++] = payload[rowOff + 3];
                out[p++] = payload[rowOff + 2];
                out[p++] = payload[rowOff + 1];
                out[p] = payload[rowOff];
            } else {
                out[p++] = 0;
                out[p++] = 0;
                out[p++] = 0;
                out[p] = 0;
            }
        }
        return InboundResult.forward(out);
    }

    private static byte[] translateAnimateInbound(byte[] payload, LegacyProtocol src) {
        if (!src.isBefore90()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(16);
        int action = in.readByte();
        long eid = in.readEntityRuntimeId(src);
        out.writeVarInt(action);
        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, eid);
        // 0.15.x (80-84): el cliente incluye "rowingTime" (getLFloat LE) cuando action & 0x80
        // (ACTION_ROW_RIGHT=128 / ACTION_ROW_LEFT=129, barcos desde 0.15.0) tambien en < 90
        // (MySoft AnimatePacket.php decodePayload: getProtocol() < 90 -> getByte() + getEntityRuntimeId
        // (long BE) + getLFloat si action & 0x80). Nukkit-MOT AnimatePacket.decode (protocol
        // < v1_21_130_28) exige ese float para acciones ROW (AnimatePacket.java:48-50): omitirlo
        // deja el buffer vacio, getLFloat lanza IndexOutOfBoundsException y Network.java:391 lo
        // envuelve como IllegalStateException("Unable to decode AnimatePacket") dentro del lote
        // (RakNetPlayerSession: "Failed to decode batch packet") -> desconexion al montar/remar el barco.
        if ((action & 0x80) != 0) {
            if (in.remaining() >= 4) {
                out.writeFloatLE(in.readFloatLE());
            } else {
                // Paquete corto/malformado: conservar el mismo patron defensivo del camino 0.14
                // (translateAnimateInbound014Result escribe 4 bytes en cero) para no desconectar.
                out.writeFloatLE(0.0f);
            }
        }
        return out.toByteArray();
    }

    private static byte[] translateRespawnInbound(byte[] payload, LegacyProtocol src) {
        if (!src.isBefore90()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(16);
        float[] pos = in.readVector3(src);
        out.writeVector3(LegacyProtocol.PROTOCOL_113, pos[0], pos[1], pos[2]);
        return out.toByteArray();
    }

    /**
     * Familia 0.14.x (41-70): el cliente manda map_uuid StringTag decimal (MapItem::getMapId
     * 0x00666fd0 lee getString + parseo decimal; MapItem::setItemInstanceInfo 0x00667c20 escribe
     * putString), pero el nucleo v113 lo espera como LongTag. Se normaliza solo el NBT de mapas
     * inbound de 41-70 antes de reenviarlo al nucleo; otros rangos no se tocan.
     */
    private static boolean is014MapInbound(LegacyProtocol src) {
        return src != null && src.getProtocol() >= 41 && src.getProtocol() <= 70;
    }

    private static LegacyStream.LegacySlot normalizeInboundMapSlot(LegacyStream.LegacySlot slot, LegacyProtocol src) {
        if (!is014MapInbound(src) || slot == null || slot.id() != 358
                || slot.nbt() == null || slot.nbt().length == 0) {
            return slot;
        }
        byte[] fixed = LegacyNbtConverter.normalizeMapUuidToLong(slot.nbt());
        return fixed == slot.nbt() ? slot
                : new LegacyStream.LegacySlot(slot.id(), slot.meta(), slot.count(), fixed,
                        slot.canPlaceOn(), slot.canDestroy());
    }

    private static byte[] translateDropItemInbound(byte[] payload, LegacyProtocol src) {
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(32);
        int type = in.readByte();
        LegacyStream.LegacySlot item = normalizeInboundMapSlot(in.readSlot(src), src);
        out.writeByte(type);
        out.writeSlot(LegacyProtocol.PROTOCOL_113, item);
        return out.toByteArray();
    }

    private static InboundResult translateMobEquipmentInbound014Result(byte[] payload, LegacyProtocol src, LegacySessionState state) {
        if (payload == null || payload.length < 10) {
            return InboundResult.drop();
        }
        long eid = normalize014InboundEid(readLongBE(payload, 0), state);
        int len = payload.length;
        int id = (short) (((payload[8] & 0xFF) << 8) | (payload[9] & 0xFF));
        int count = 0;
        int meta = 0;
        int nbtOff = 0;
        int nbtLen = 0;
        int invSlot = 0;
        int hotbarSlot = 0;
        int windowId = 0;

        if (id <= 0) {
            id = 0;
            if (src.getProtocol() == 27 && len >= 15) {
                // 0.11: slot vacio = short 0 + byte 0 + short 0; inv/hotbar en 13/14.
                invSlot = payload[13] & 0xFF;
                hotbarSlot = payload[14] & 0xFF;
                windowId = 0;
            } else if (len >= 17
                    && payload[10] == 0
                    && payload[11] == 0
                    && payload[12] == 0
                    && payload[13] == 0
                    && payload[14] == 0) {
                invSlot = payload[15] & 0xFF;
                hotbarSlot = payload[16] & 0xFF;
                windowId = len >= 18 ? (payload[17] & 0xFF) : 0;
            } else if (len >= 12) {
                invSlot = payload[10] & 0xFF;
                hotbarSlot = payload[11] & 0xFF;
                windowId = len == 13 ? (payload[12] & 0xFF) : 0;
            } else {
                invSlot = len == 11 ? (payload[10] & 0xFF) : 0;
                hotbarSlot = invSlot;
            }
        } else if (len >= 17) {
            count = payload[10] & 0xFF;
            if (count == 0) {
                count = 1;
            }
            meta = (short) (((payload[11] & 0xFF) << 8) | (payload[12] & 0xFF));
            int rawNbtLen = src.getProtocol() <= 39
                    ? (((payload[13] & 0xFF) << 8) | (payload[14] & 0xFF))
                    : ((payload[13] & 0xFF) | ((payload[14] & 0xFF) << 8));
            // El cliente 0.14.3 lee la longitud del NBT del slot como UNSIGNED (uxth en
            // Item::readUserData, libminecraftpe.so 0x00519776): acepta hasta 65535. El
            // limite historico de 32767 descartaba NBTs validos de 32767..65535 (p.ej. el
            // eco de un mapa con imagen antes del strip de Colors) dejando el item sin
            // map_uuid hacia el nucleo.
            if (rawNbtLen <= 0xFFFF && 15 + rawNbtLen + 2 <= len) {
                nbtOff = 15;
                nbtLen = rawNbtLen;
                invSlot = payload[15 + nbtLen] & 0xFF;
                hotbarSlot = payload[16 + nbtLen] & 0xFF;
                windowId = (17 + nbtLen < len) ? (payload[17 + nbtLen] & 0xFF) : 0;
            } else {
                nbtLen = 0;
                invSlot = payload[len - 2] & 0xFF;
                hotbarSlot = payload[len - 1] & 0xFF;
            }
        } else if (len >= 15) {
            count = payload[10] & 0xFF;
            if (count == 0) {
                count = 1;
            }
            meta = (short) (((payload[11] & 0xFF) << 8) | (payload[12] & 0xFF));
            invSlot = payload[13] & 0xFF;
            hotbarSlot = payload[14] & 0xFF;
            windowId = len == 16 ? (payload[15] & 0xFF) : 0;
        } else if (len == 14) {
            count = 1;
            meta = (short) (((payload[10] & 0xFF) << 8) | (payload[11] & 0xFF));
            invSlot = payload[12] & 0xFF;
            hotbarSlot = payload[13] & 0xFF;
        } else if (len >= 12) {
            count = 1;
            invSlot = payload[10] & 0xFF;
            hotbarSlot = payload[11] & 0xFF;
            windowId = len == 13 ? (payload[12] & 0xFF) : 0;
        } else {
            count = 1;
            invSlot = len == 11 ? (payload[10] & 0xFF) : 0;
            hotbarSlot = invSlot;
        }

        int zigId = 0;
        int zigAux = 0;
        int slotSize;
        byte[] slotNbt = null;
        if (id <= 0) {
            slotSize = 1;
        } else {
            zigId = (id << 1) ^ (id >> 31);
            int encodedMeta = meta < 0 ? 0x7FFF : (meta & 0x7FFF);
            int aux = (encodedMeta << 8) | (count & 0xFF);
            zigAux = (aux << 1) ^ (aux >> 31);
            // NBT crudo verbatim hacia el nucleo: map_uuid StringTag de la era (41-112) se
            // resuelve en el propio nucleo v113 al reconstituir el ItemMap
            // (Nukkit-MOT ItemMap.setCompoundTag -> normalizeMapId), ya sin ClassCastException.
            slotNbt = nbtLen > 0
                    ? Arrays.copyOfRange(payload, nbtOff, nbtOff + nbtLen)
                    : new byte[0];
            if (is014MapInbound(src) && id == 358 && slotNbt.length > 0) {
                slotNbt = LegacyNbtConverter.normalizeMapUuidToLong(slotNbt);
            }
            slotSize = unsignedVarIntSize(zigId) + unsignedVarIntSize(zigAux) + 4 + slotNbt.length;
        }

        int totalLen = 1 + unsignedVarLongSize(eid) + slotSize + 3;
        byte[] out = new byte[totalLen];
        int p = 0;
        out[p++] = ProtocolInfo_v113.MOB_EQUIPMENT_PACKET;
        p = writeUnsignedVarLongTo(out, p, eid);
        if (id <= 0) {
            out[p++] = 0;
        } else {
            p = writeUnsignedVarIntTo(out, p, zigId);
            p = writeUnsignedVarIntTo(out, p, zigAux);
            out[p++] = (byte) (slotNbt.length & 0xFF);
            out[p++] = (byte) ((slotNbt.length >>> 8) & 0xFF);
            if (slotNbt.length > 0) {
                System.arraycopy(slotNbt, 0, out, p, slotNbt.length);
                p += slotNbt.length;
            }
            out[p++] = 0; // canPlaceOn count
            out[p++] = 0; // canDestroy count
        }
        out[p++] = (byte) (invSlot & 0xFF);
        out[p++] = (byte) (hotbarSlot & 0xFF);
        out[p] = (byte) (windowId & 0xFF);
        return InboundResult.forward(out);
    }

    private static byte[] translateMobEquipmentInbound(byte[] payload, LegacyProtocol src) {
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(32);
        long eid = in.readEntityRuntimeId(src);
        LegacyStream.LegacySlot item = normalizeInboundMapSlot(in.readSlot(src), src);
        int invSlot = in.readByte();
        int hotbarSlot = in.readByte();
        int windowId = src.isBefore90() ? 0 : in.readByte();

        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, eid);
        out.writeSlot(LegacyProtocol.PROTOCOL_113, item);
        out.writeByte(invSlot);
        out.writeByte(hotbarSlot);
        out.writeByte(windowId);
        return out.toByteArray();
    }

    private static InboundResult translateMobArmorInbound014Result(byte[] payload, LegacyProtocol src, LegacySessionState state) {
        if (payload == null || payload.length < 8) {
            return InboundResult.drop();
        }
        long eid = readLongBE(payload, 0);
        if (state != null && state.getPlayerEntityId() > 0) {
            // Post commit 98a0c7f: el cliente 0.14.x ecoa su eid crudo de StartGamePacket.
            long playerId = state.getPlayerEntityId();
            if (eid == playerId || eid == 0L || eid < 0L || eid > 0xFFFFFFFFL) {
                eid = playerId;
            }
        } else if (eid < 0L || eid > 0xFFFFFFFFL) {
            eid &= 0xFFFFFFFFL;
        }

        int[] slotIds = new int[4];
        int[] slotCounts = new int[4];
        int[] slotMetas = new int[4];
        int[] nbtOffs = new int[4];
        int[] nbtLens = new int[4];

        int len = payload.length;
        int off = 8;
        // Con eid (8B) + 1 item completo (minimo 7B) + 3 vacios (6B), un payload estandar con armadura mide >= 21B.
        // Payloads de 16..20B (17B con ID 0xA8 o cortos de 4 shorts) solo pueden contener 4 slots de 2 bytes cada uno.
        boolean compactShortsOnly = len < 21;
        for (int i = 0; i < 4; i++) {
            if (src.getProtocol() == 27) {
                if (off + 5 > len) {
                    break;
                }
                int id11 = (short) (((payload[off] & 0xFF) << 8) | (payload[off + 1] & 0xFF));
                int count11 = payload[off + 2] & 0xFF;
                int meta11 = (short) (((payload[off + 3] & 0xFF) << 8) | (payload[off + 4] & 0xFF));
                off += 5;
                if (id11 <= 0) {
                    continue;
                }
                slotIds[i] = id11;
                slotCounts[i] = count11 == 0 ? 1 : count11;
                slotMetas[i] = meta11;
                continue;
            }
            if (off + 2 > len) {
                break;
            }
            int id = (short) (((payload[off] & 0xFF) << 8) | (payload[off + 1] & 0xFF));
            off += 2;
            if (id <= 0) {
                continue;
            }
            if (compactShortsOnly || off + 5 > len) {
                slotIds[i] = id;
                slotCounts[i] = 1;
                slotMetas[i] = 0;
                if (!compactShortsOnly) {
                    off = len;
                    break;
                }
                continue;
            }
            int count = payload[off++] & 0xFF;
            int meta = (short) (((payload[off] & 0xFF) << 8) | (payload[off + 1] & 0xFF));
            off += 2;
            int nbtLen = src.getProtocol() <= 39
                    ? (((payload[off] & 0xFF) << 8) | (payload[off + 1] & 0xFF))
                    : ((payload[off] & 0xFF) | ((payload[off + 1] & 0xFF) << 8));
            off += 2;

            slotIds[i] = id;
            slotCounts[i] = count == 0 ? 1 : count;
            slotMetas[i] = meta;
            if (nbtLen > 0) {
                if (nbtLen < 32767 && nbtLen <= len - off) {
                    nbtOffs[i] = off;
                    nbtLens[i] = nbtLen;
                    off += nbtLen;
                } else {
                    off = len;
                }
            }
        }

        // NBT hacia el nucleo: 41-70 normaliza map_uuid StringTag->LongTag (el cliente 0.14
        // manda StringTag y el nucleo v113 lee LongTag); 80-112 viaja verbatim y el core lo
        // resuelve en ItemMap.setCompoundTag -> normalizeMapId.
        byte[][] slotNbts = new byte[4][];
        for (int i = 0; i < 4; i++) {
            slotNbts[i] = nbtLens[i] > 0
                    ? Arrays.copyOfRange(payload, nbtOffs[i], nbtOffs[i] + nbtLens[i])
                    : new byte[0];
            if (is014MapInbound(src) && slotIds[i] == 358 && slotNbts[i].length > 0) {
                slotNbts[i] = LegacyNbtConverter.normalizeMapUuidToLong(slotNbts[i]);
                nbtLens[i] = slotNbts[i].length;
            }
        }

        int totalLen = 1 + unsignedVarLongSize(eid);
        for (int i = 0; i < 4; i++) {
            if (slotIds[i] <= 0) {
                totalLen += 1;
            } else {
                int zigId = (slotIds[i] << 1) ^ (slotIds[i] >> 31);
                int encodedMeta = slotMetas[i] < 0 ? 0x7FFF : (slotMetas[i] & 0x7FFF);
                int aux = (encodedMeta << 8) | (slotCounts[i] & 0xFF);
                int zigAux = (aux << 1) ^ (aux >> 31);
                totalLen += unsignedVarIntSize(zigId) + unsignedVarIntSize(zigAux) + 4 + nbtLens[i];
            }
        }
        byte[] out = new byte[totalLen];
        int p = 0;
        out[p++] = ProtocolInfo_v113.MOB_ARMOR_EQUIPMENT_PACKET;
        p = writeUnsignedVarLongTo(out, p, eid);
        for (int i = 0; i < 4; i++) {
            if (slotIds[i] <= 0) {
                out[p++] = 0;
            } else {
                int zigId = (slotIds[i] << 1) ^ (slotIds[i] >> 31);
                int encodedMeta = slotMetas[i] < 0 ? 0x7FFF : (slotMetas[i] & 0x7FFF);
                int aux = (encodedMeta << 8) | (slotCounts[i] & 0xFF);
                int zigAux = (aux << 1) ^ (aux >> 31);
                p = writeUnsignedVarIntTo(out, p, zigId);
                p = writeUnsignedVarIntTo(out, p, zigAux);
                byte[] slotNbt = slotNbts[i];
                out[p++] = (byte) (slotNbt.length & 0xFF);
                out[p++] = (byte) ((slotNbt.length >>> 8) & 0xFF);
                if (slotNbt.length > 0) {
                    System.arraycopy(slotNbt, 0, out, p, slotNbt.length);
                    p += slotNbt.length;
                }
                out[p++] = 0; // canPlaceOn count
                out[p++] = 0; // canDestroy count
            }
        }
        return InboundResult.forward(out);
    }

    private static byte[] translateMobArmorInbound(byte[] payload, LegacyProtocol src) {
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(64);
        long eid = in.readEntityRuntimeId(src);
        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, eid);
        for (int i = 0; i < 4; i++) {
            out.writeSlot(LegacyProtocol.PROTOCOL_113, normalizeInboundMapSlot(in.readSlot(src), src));
        }
        return out.toByteArray();
    }

    private static byte[] translateContainerCloseInbound(byte[] payload, LegacyProtocol src, LegacySessionState state) {
        // El cliente cierra la ventana: liberar el tipo rastreado (el windowId puede reutilizarse
        // para otro contenedor despues de removeWindow y un tipo obsoleto filtraria SetData/SetSlot).
        if (state != null && payload.length >= 1) {
            state.removeContainerWindow(payload[0] & 0xFF);
        }
        return payload;
    }

    private static byte[] translateContainerSetSlotInbound(byte[] payload, LegacyProtocol src) {
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(48);
        int windowId = in.readByte();
        int slot = src.isBefore90() ? (short) in.readShortBE() : in.readVarInt();
        int hotbar = src.isBefore90() ? (short) in.readShortBE() : in.readVarInt();
        LegacyStream.LegacySlot item = normalizeInboundMapSlot(in.readSlot(src), src);
        int selectSlot = src.getProtocol() >= 92 ? in.readByte() : 0;

        out.writeByte(windowId);
        out.writeVarInt(slot);
        out.writeVarInt(hotbar);
        out.writeSlot(LegacyProtocol.PROTOCOL_113, item);
        out.writeByte(selectSlot);
        return out.toByteArray();
    }

    private static byte[] translateCraftingEventInbound(byte[] payload, LegacyProtocol src) {
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(64);
        int windowId = in.readByte();
        int type = src.isBefore90() ? in.readIntBE() : in.readVarInt();
        UUID uuid = in.readUUID(src);
        int inCount = src.isBefore90() ? in.readIntBE() : in.readUnsignedVarInt();
        out.writeByte(windowId);
        out.writeVarInt(type);
        out.writeUUID(uuid);
        out.writeUnsignedVarInt(inCount);
        for (int i = 0; i < inCount && in.remaining() > 0; i++) {
            out.writeSlot(LegacyProtocol.PROTOCOL_113, normalizeInboundMapSlot(in.readSlot(src), src));
        }
        int outCount = in.remaining() > 0 ? (src.isBefore90() ? in.readIntBE() : in.readUnsignedVarInt()) : 0;
        out.writeUnsignedVarInt(outCount);
        for (int i = 0; i < outCount && in.remaining() > 0; i++) {
            out.writeSlot(LegacyProtocol.PROTOCOL_113, normalizeInboundMapSlot(in.readSlot(src), src));
        }
        return out.toByteArray();
    }

    private static byte[] translateAdventureSettingsInbound(byte[] payload, LegacyProtocol src) {
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(16);
        int flags = src.isBefore90() ? in.readIntBE() : in.readUnsignedVarInt();
        int cmdPerm = src.isBefore90() ? in.readIntBE() : in.readUnsignedVarInt();
        if (src.isBefore90() && (flags & 0x1C0) != 0) {
            int mapped = flags & 0x03;
            if ((flags & 0x40) != 0) {
                mapped |= 0x20; // PRE_V_0_15_0_AUTO_JUMP -> AUTO_JUMP
            }
            if ((flags & 0x80) != 0) {
                mapped |= 0x40; // PRE_V_0_15_0_ALLOW_FLIGHT -> ALLOW_FLIGHT
            }
            if ((flags & 0x100) != 0) {
                mapped |= 0x80; // PRE_V_0_15_0_NO_CLIP -> NO_CLIP
            }
            flags = mapped;
        }
        out.writeUnsignedVarInt(flags);
        out.writeUnsignedVarInt(cmdPerm);
        return out.toByteArray();
    }

    private static byte[] translatePlayerInputInbound(byte[] payload, LegacyProtocol src) {
        if (!src.isBefore90()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(12);
        out.writeFloatLE(in.readFloatBE());
        out.writeFloatLE(in.readFloatBE());
        if (src.isBefore80() && in.remaining() == 1) {
            int flags = in.readByte();
            out.writeBoolean((flags & 0x80) != 0);
            out.writeBoolean((flags & 0x40) != 0);
        } else {
            out.writeBoolean(in.readBoolean());
            out.writeBoolean(in.readBoolean());
        }
        return out.toByteArray();
    }

    private static byte[] translateMapInfoRequestInbound(byte[] payload, LegacyProtocol src) {
        // Wire de la era (Nukkit-Retro MapInfoRequestPacket.decode): isBefore0160 -> getLong() = LongBE
        // de 8 bytes; >=0160 -> getVarLong() zigzag, byte a byte identico al v113 canonico.
        // Borde 90 (no 91): convencion de toda la base (familia V0_16 "VarInts iniciales" para 90,
        // isBefore90 en cada traductor, MySoft NetworkBinaryStream L1075-1090). El request ya era
        // correcto para 41-89 (LongBE->VarLong) y 91-112 (passthrough): el dano del mapa blanco NO
        // estaba aqui sino en la respuesta (translateMapItemDataOutbound leia dimensionId y count de
        // colores que MOT jamas escribe en 113, desalineando escala/w/h/colores).
        if (!src.isBefore90()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(8);
        out.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, in.readLongBE());
        return out.toByteArray();
    }

    private static byte[] translateRequestChunkRadiusInbound(byte[] payload, LegacyProtocol src) {
        if (!src.isBefore90()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(8);
        out.writeVarInt(in.readIntBE());
        return out.toByteArray();
    }

    private static byte[] translateItemFrameDropInbound(byte[] payload, LegacyProtocol src) {
        if (!src.isBefore90() && !src.isBefore92()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        int[] bp = in.readBlockPosition(src);
        LegacyStream out = LegacyStream.writer(16);
        out.writeBlockPosition(LegacyProtocol.PROTOCOL_113, bp[0], bp[1], bp[2]);
        return out.toByteArray();
    }

    // =========================================================================
    // Outbound translators (Canonical [113] -> Client [80..112])
    // =========================================================================

    private static byte[] translateTransferOutbound(byte[] payload, LegacyProtocol dst) {
        LegacyStream in = LegacyStream.reader(payload);
        String address = in.readString(LegacyProtocol.PROTOCOL_113);
        int port = in.remaining() >= 2 ? (in.readShortLE() & 0xFFFF) : 19132;
        LegacyStream out = LegacyStream.writer(64);
        if (dst.getProtocol() < 37) {
            // 0.11.x/0.12.x: version byte + IPv4 invertida (little-endian por octeto) + shortBE.
            out.writeByte(4);
            String[] parts = address == null ? new String[0] : address.split("\\.");
            if (parts.length == 4) {
                for (String part : parts) {
                    try {
                        int val = Integer.parseInt(part);
                        out.writeByte((~val) & 0xFF);
                    } catch (NumberFormatException ignored) {
                        out.writeByte(0);
                    }
                }
            } else {
                out.writeBytes(new byte[4]);
            }
            out.writeShortBE(port);
            return out.toByteArray();
        }
        out.writeString(dst, address == null ? "" : address);
        out.writeShortLE(port);
        return out.toByteArray();
    }


    private static byte[] translatePlayStatusOutbound(byte[] payload, LegacyProtocol dst) {
        if (dst.getProtocol() != 27) {
            return payload;
        }
        int status = payload.length > 0 ? (payload[0] & 0xFF) : 0;
        LegacyStream out = LegacyStream.writer(4);
        out.writeIntBE(status);
        return out.toByteArray();
    }

    private static byte[] translateDisconnectOutbound(byte[] payload, LegacyProtocol dst) {
        if (!dst.isBefore90()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        boolean hideScreen = in.readBoolean();
        String msg = hideScreen ? "" : in.readString(LegacyProtocol.PROTOCOL_113);
        // 0.11.x-0.15.x: DisconnectPacket solo lleva el string (sin boolean hide).
        LegacyStream out = LegacyStream.writer(msg.length() + 8);
        out.writeString(dst, msg);
        return out.toByteArray();
    }

    private static byte[] translateResourcePacksInfoOutbound(byte[] payload, LegacyProtocol dst) {
        if (dst.getProtocol() >= 110) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(payload.length);
        boolean mustAccept = in.readBoolean();
        out.writeBoolean(mustAccept);
        int bCount = in.readShortLE();
        out.writeShortLE(bCount);
        for (int i = 0; i < bCount; i++) {
            out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
            out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
            out.writeLongLE(in.readLongLE());
            in.readString(LegacyProtocol.PROTOCOL_113);
        }
        int rCount = in.readShortLE();
        out.writeShortLE(rCount);
        for (int i = 0; i < rCount; i++) {
            out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
            out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
            out.writeLongLE(in.readLongLE());
            in.readString(LegacyProtocol.PROTOCOL_113);
        }
        return out.toByteArray();
    }

    private static byte[] translateResourcePackStackOutbound(byte[] payload, LegacyProtocol dst) {
        return payload;
    }

    private static byte[] translateTextOutbound(byte[] payload, LegacyProtocol dst) {
        if (!dst.isBefore90()) {
            // 90..112 comparten numeracion y layout de campos con v113; solo degrada TYPE_ANNOUNCEMENT,
            // invalido para todo destino < 113 (tabla PROTOCOL_81 de MySoft: valor maximo 7).
            if (payload.length == 0 || payload[0] != TextPacket.TYPE_ANNOUNCEMENT) {
                return payload;
            }
            LegacyStream in = LegacyStream.reader(payload);
            in.readByte(); // type
            in.readString(LegacyProtocol.PROTOCOL_113); // source: TYPE_SYSTEM no lo serializa
            String message = in.readString(LegacyProtocol.PROTOCOL_113);
            LegacyStream out = LegacyStream.writer(payload.length);
            out.writeByte(TEXT_TYPE_SYSTEM_LEGACY_WIRE);
            out.writeString(dst, message);
            return out.toByteArray();
        }
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(payload.length + 8);
        int type = in.readByte();
        if (dst.getProtocol() == 27) {
            switch (type) {
                case 1 -> {
                    out.writeByte(1);
                    out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
                    out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
                }
                case 2 -> {
                    out.writeByte(2);
                    out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
                    int count = Math.min(255, in.readUnsignedVarInt());
                    out.writeByte(count);
                    for (int i = 0; i < count && in.remaining() > 0; i++) {
                        out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
                    }
                }
                case 3, 4 -> {
                    out.writeByte(3);
                    out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
                }
                case 5 -> {
                    out.writeByte(4);
                    out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
                }
                case 6, 7, 8 -> {
                    String first = in.readString(LegacyProtocol.PROTOCOL_113);
                    String message = type == 6 ? first : in.readString(LegacyProtocol.PROTOCOL_113);
                    out.writeByte(0);
                    out.writeString(dst, message);
                }
                default -> {
                    out.writeByte(0);
                    out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
                }
            }
            return out.toByteArray();
        }
        if (dst.isBefore80()) {
            // 0.14.x: TYPE_RAW=0, CHAT=1, TRANSLATION=2, POPUP=3 (source+msg), TIP->POPUP(3), SYSTEM=5
            switch (type) {
                case 0 -> {
                    out.writeByte(0);
                    out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
                }
                case 1 -> {
                    out.writeByte(1);
                    out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
                    out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
                }
                case 2 -> {
                    out.writeByte(2);
                    out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
                    int count = Math.min(255, in.readUnsignedVarInt());
                    out.writeByte(count);
                    for (int i = 0; i < count && in.remaining() > 0; i++) {
                        out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
                    }
                }
                case 3, 4 -> { // POPUP / JUKEBOX_POPUP -> 0.14 POPUP (3)
                    String message = in.readString(LegacyProtocol.PROTOCOL_113);
                    int pCount = in.remaining() > 0 ? Math.min(255, in.readUnsignedVarInt()) : 0;
                    String title = "";
                    for (int i = 0; i < pCount && in.remaining() > 0; i++) {
                        String param = in.readString(LegacyProtocol.PROTOCOL_113);
                        if (i == 0 && type == 3) {
                            title = param;
                        }
                    }
                    out.writeByte(3);
                    out.writeString(dst, title);
                    out.writeString(dst, message);
                }
                case 5 -> { // v113 TYPE_TIP -> 0.14 TYPE_POPUP (3)
                    out.writeByte(3);
                    out.writeString(dst, "");
                    out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
                }
                case 7, 8 -> { // WHISPER / ANNOUNCEMENT -> 0.14 TYPE_SYSTEM (5) sin source
                    in.readString(LegacyProtocol.PROTOCOL_113);
                    out.writeByte(TEXT_TYPE_SYSTEM_LEGACY_WIRE);
                    out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
                }
                case 6 -> { // v113 TYPE_SYSTEM (6) -> 0.14 TYPE_SYSTEM (5)
                    out.writeByte(TEXT_TYPE_SYSTEM_LEGACY_WIRE);
                    out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
                }
                default -> {
                    out.writeByte(0);
                    out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
                }
            }
            return out.toByteArray();
        }
        // < 90 (anterior a 0.16.0): TYPE_WHISPER y TYPE_ANNOUNCEMENT se degradan a TYPE_SYSTEM
        // (solo message, sin source). La regla < 113 para TYPE_ANNOUNCEMENT queda subsumida:
        // todo destino < 90 tambien es < 113.
        boolean degradeToSystem = type == TextPacket.TYPE_WHISPER || type == TextPacket.TYPE_ANNOUNCEMENT;
        out.writeByte(degradeToSystem ? TEXT_TYPE_SYSTEM_LEGACY_WIRE : type);
        switch (type) {
            case 1, 7, 8 -> {
                String source = in.readString(LegacyProtocol.PROTOCOL_113);
                String message = in.readString(LegacyProtocol.PROTOCOL_113);
                if (type == TextPacket.TYPE_CHAT) { // TYPE_CHAT conserva el source; los degradados lo descartan
                    out.writeString(dst, source);
                }
                out.writeString(dst, message);
            }
            case 3 -> {
                String message = in.readString(LegacyProtocol.PROTOCOL_113);
                int pCount = in.remaining() > 0 ? Math.min(255, in.readUnsignedVarInt()) : 0;
                String title = "";
                for (int i = 0; i < pCount && in.remaining() > 0; i++) {
                    String param = in.readString(LegacyProtocol.PROTOCOL_113);
                    if (i == 0) {
                        title = param;
                    }
                }
                out.writeString(dst, title);
                out.writeString(dst, message);
            }
            case 2 -> {
                out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
                int count = Math.min(255, in.readUnsignedVarInt());
                out.writeByte(count);
                for (int i = 0; i < count; i++) {
                    out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
                }
            }
            default -> out.writeString(dst, in.readString(LegacyProtocol.PROTOCOL_113));
        }
        return out.toByteArray();
    }

    private static byte[] translateSetTimeOutbound(byte[] payload, LegacyProtocol dst) {
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(12);
        int time = in.readVarInt();
        if (dst.isBefore90()) {
            out.writeIntBE(time);
            out.writeBoolean(true);
        } else if (dst.isBefore110()) {
            out.writeVarInt(time);
            out.writeBoolean(true);
        } else {
            out.writeVarInt(time);
        }
        return out.toByteArray();
    }

    private static byte[] translateStartGameOutbound(byte[] payload, LegacyProtocol dst, LegacySessionState state) {
        LegacyStream in = LegacyStream.reader(payload);
        long entityUniqueId = in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        long entityRuntimeId = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        if (state != null) {
            state.setPlayerEntityId(entityRuntimeId);
        }
        int playerGamemode = in.readVarInt();
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        float pitch = in.readFloatLE();
        float yaw = in.readFloatLE();
        int seed = in.readVarInt();
        int dimension = in.readVarInt();
        int generator = in.readVarInt();
        int worldGamemode = in.readVarInt();
        int difficulty = in.readVarInt();
        int[] spawn = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);
        boolean hasAchievementsDisabled = in.readBoolean();
        int time = in.readVarInt();
        boolean eduMode = in.readBoolean();
        float rainLevel = in.readFloatLE();
        float lightningLevel = in.readFloatLE();
        boolean commandsEnabled = in.readBoolean();
        boolean textureRequired = in.readBoolean();
        int ruleCount = in.remaining() > 0 ? in.readUnsignedVarInt() : 0;
        byte[] rulesFiltered = ruleCount > 0 ? filterEncodedGameRules(in, ruleCount, dst) : new byte[]{0};
        String levelId = in.remaining() > 0 ? in.readString(LegacyProtocol.PROTOCOL_113) : "";
        String worldName = in.remaining() > 0 ? in.readString(LegacyProtocol.PROTOCOL_113) : "World";
        String premiumTemplate = in.remaining() > 0 ? in.readString(LegacyProtocol.PROTOCOL_113) : "";
        boolean isTrial = in.remaining() > 0 && in.readBoolean();
        long currentTick = in.remaining() >= 8 ? in.readLongLE() : 0L;
        int safeDim = clampDimension(dimension, dst);

        LegacyStream out = LegacyStream.writer(256);
        if (dst.getProtocol() == 27) {
            // 0.11.0 (Nukkit-MOT-Retro StartGamePacket.encode): sin byte de dimension,
            // entidad como int32 y sin byte final.
            out.writeIntBE(seed);
            out.writeIntBE(1); // generator
            out.writeIntBE(playerGamemode);
            // PocketMine 0.11 StartGamePacket escribe eid como long (pack NN).
            out.writeLongBE(entityRuntimeId);
            out.writeIntBE(spawn[0]);
            out.writeIntBE(spawn[1]);
            out.writeIntBE(spawn[2]);
            out.writeVector3(dst, pos[0], pos[1], pos[2]);
            return out.toByteArray();
        }
        if (dst.isBefore80()) {
            out.writeIntBE(seed);
            out.writeByte(safeDim);
            out.writeIntBE(1); // generator
            out.writeIntBE(playerGamemode);
            out.writeLongBE(entityRuntimeId);
            out.writeIntBE(spawn[0]);
            out.writeIntBE(spawn[1]);
            out.writeIntBE(spawn[2]);
            out.writeVector3(dst, pos[0], pos[1], pos[2]);

            if (dst.getProtocol() < 45) {
                // 0.12.x-0.14.0 beta: termina con un byte.
                out.writeByte(0);
            } else {
                // Formato 0.14.x: b1=true, b2=true, b3=false y unknownstr vacío.
                out.writeBoolean(true);
                out.writeBoolean(true);
                out.writeBoolean(false);
                out.writeString(dst, "");
            }
            return out.toByteArray();
        }
        if (dst.isBefore90()) {
            out.writeIntBE(seed);
            out.writeByte(safeDim);
            out.writeIntBE(generator);
            out.writeIntBE(worldGamemode);
            out.writeEntityRuntimeId(dst, entityRuntimeId);
            out.writeIntBE(spawn[0]);
            out.writeIntBE(spawn[1]);
            out.writeIntBE(spawn[2]);
            out.writeVector3(dst, pos[0], pos[1], pos[2]);
            out.writeBoolean(hasAchievementsDisabled);
            out.writeBoolean(false);
            out.writeBoolean(eduMode);
            out.writeString(dst, levelId);
            return out.toByteArray();
        }

        out.writeEntityUniqueId(dst, entityUniqueId);
        out.writeEntityRuntimeId(dst, entityRuntimeId);
        if (!dst.isBefore110()) {
            out.writeVarInt(playerGamemode);
        }
        out.writeVector3(dst, pos[0], pos[1], pos[2]);
        out.writeFloatLE(pitch);
        out.writeFloatLE(yaw);
        out.writeVarInt(seed);
        out.writeVarInt(safeDim);
        out.writeVarInt(generator);
        out.writeVarInt(worldGamemode);
        out.writeVarInt(difficulty);
        out.writeBlockPosition(dst, spawn[0], spawn[1], spawn[2]);
        out.writeBoolean(hasAchievementsDisabled);
        out.writeVarInt(time);
        out.writeBoolean(eduMode);
        out.writeFloatLE(rainLevel);
        out.writeFloatLE(lightningLevel);
        out.writeBoolean(commandsEnabled);
        out.writeBoolean(textureRequired);
        if (!dst.isBefore110()) {
            out.writeBytes(rulesFiltered);
        }
        out.writeString(dst, levelId);
        out.writeString(dst, worldName);
        if (!dst.isBefore110()) {
            out.writeString(dst, premiumTemplate);
            out.writeBoolean(isTrial);
            out.writeLongLE(currentTick);
        }
        return out.toByteArray();
    }

    private static void cachePlayerListFor011(byte[] payload, LegacySessionState state) {
        if (state == null) {
            return;
        }
        try {
            LegacyStream in = LegacyStream.reader(payload);
            int type = in.readByte();
            int count = in.readUnsignedVarInt();
            for (int i = 0; i < count && in.remaining() >= 16; i++) {
                UUID uuid = in.readUUID();
                if (type != 0) {
                    continue;
                }
                in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
                in.readString(LegacyProtocol.PROTOCOL_113); // name
                String skinId = in.readString(LegacyProtocol.PROTOCOL_113);
                byte[] skin = in.readByteArray(LegacyProtocol.PROTOCOL_113);
                // geometryName + geometryData + xboxUserId (si existen)
                for (int extra = 0; extra < 3 && in.remaining() >= 2; extra++) {
                    in.readString(LegacyProtocol.PROTOCOL_113);
                }
                boolean slim = skinId != null
                        && (skinId.toLowerCase(java.util.Locale.ROOT).contains("slim")
                        || skinId.toLowerCase(java.util.Locale.ROOT).contains("alex"));
                state.trackSkin(uuid, skin, slim);
            }
        } catch (RuntimeException ignored) {
            // PlayerList malformado: se conserva la skin de login como fallback.
        }
    }

    private static byte[] translateAddPlayerOutbound(byte[] payload, LegacyProtocol dst, LegacySessionState state) {
        LegacyStream in = LegacyStream.reader(payload);
        UUID uuid = in.readUUID();
        String username = in.readString(LegacyProtocol.PROTOCOL_113);
        long eidUnique = in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        long eidRuntime = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        if (dst.isBefore80() && state != null) {
            state.trackPlayerUuid(eidRuntime, uuid);
            if (eidUnique != eidRuntime) {
                state.trackPlayerUuid(eidUnique, uuid);
            }
        }
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        float[] motion = in.readVector3(LegacyProtocol.PROTOCOL_113);
        float pitch = in.readFloatLE();
        float yaw = in.readFloatLE();
        float headYaw = in.readFloatLE();
        LegacyStream.LegacySlot item = LegacyContentMapper.mapSlotOutbound(in.readSlot(LegacyProtocol.PROTOCOL_113), dst, false);
        byte[] metadata = LegacyContentMapper.translateMetadataOutbound(in, dst);

        LegacyStream out = LegacyStream.writer(128);
        if (dst.getProtocol() == 27) {
            // 0.11.0 (Nukkit-MOT-Retro AddPlayerPacket.encode): long clientId en lugar de UUID,
            // item como short id + short damage y skin embebida (no existe PlayerList).
            long clientId = state != null ? state.getClientId() : 0L;
            if (clientId == 0L && uuid != null) {
                clientId = uuid.getMostSignificantBits();
            }
            out.writeLongBE(clientId);
            out.writeString(dst, username);
            out.writeEntityRuntimeId(dst, eidRuntime);
            out.writeVector3(dst, pos[0], pos[1], pos[2]);
            out.writeVector3(dst, motion[0], motion[1], motion[2]);
            out.writeFloatBE(yaw);
            out.writeFloatBE(yaw); // headYaw: 0.11 reutiliza yaw
            out.writeFloatBE(pitch);
            int itemId = item == null ? 0 : Math.max(0, item.id());
            int itemMeta = item == null || item.meta() < 0 ? 0 : item.meta();
            out.writeShortBE(itemId);
            out.writeShortBE(itemMeta);
            SessionProtocolRegistry.PlayerSkin cached = state != null ? state.getSkin(uuid) : null;
            byte[] skin = cached != null ? cached.data() : (state != null ? state.getSkinData() : new byte[0]);
            boolean slim = cached != null ? cached.slim() : (state != null && state.isSlimSkin());
            out.writeBoolean(slim);
            out.writeShortBE(skin.length);
            out.writeBytes(skin);
            out.writeBytes(metadata);
            return out.toByteArray();
        }
        out.writeUUID(dst, uuid);
        out.writeString(dst, username);
        if (!dst.isBefore90()) {
            out.writeEntityUniqueId(dst, eidUnique);
        }
        out.writeEntityRuntimeId(dst, eidRuntime);
        out.writeVector3(dst, pos[0], pos[1], pos[2]);
        out.writeVector3(dst, motion[0], motion[1], motion[2]);
        if (dst.isBefore90()) {
            out.writeFloatBE(yaw);
            out.writeFloatBE(headYaw);
            out.writeFloatBE(pitch);
        } else {
            out.writeFloatLE(pitch);
            out.writeFloatLE(yaw);
            out.writeFloatLE(headYaw);
        }
        out.writeSlot(dst, item);
        out.writeBytes(metadata);
        return out.toByteArray();
    }

    private static OutboundResult translateAddEntityOutbound(byte[] payload, LegacyProtocol dst, LegacySessionState state) {
        int legacyId = PacketIdMapper.toLegacy(dst, ProtocolInfo_v113.ADD_ENTITY_PACKET & 0xFF);
        if (legacyId == PacketIdMapper.UNMAPPED) {
            return OutboundResult.drop(false);
        }
        LegacyStream in = LegacyStream.reader(payload);
        long eidUnique = in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        long eidRuntime = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        int rawType = in.readUnsignedVarInt();
        int mappedType = LegacyContentMapper.mapEntityTypeOutbound(rawType, dst);
        if (mappedType < 0) {
            return OutboundResult.drop(false);
        }
        EntitySpawnInfo spawnInfo = new EntitySpawnInfo(rawType, mappedType);
        if (state != null) {
            state.trackEntity(eidRuntime, rawType, mappedType);
            if (eidUnique != eidRuntime) {
                state.trackEntity(eidUnique, rawType, mappedType);
            }
        }
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        float[] motion = in.readVector3(LegacyProtocol.PROTOCOL_113);
        float pitch = in.readFloatLE();
        float yaw = in.readFloatLE();

        int attrCount = in.readUnsignedVarInt();
        record AttrEntry(String name, float min, float max, float val) {
        }
        List<AttrEntry> attrs = new ArrayList<>(attrCount);
        for (int i = 0; i < attrCount && in.remaining() > 0; i++) {
            String rawName = in.readString(LegacyProtocol.PROTOCOL_113);
            float min = in.readFloatLE();
            float val = in.readFloatLE();
            float max = in.readFloatLE();
            String mappedName = LegacyContentMapper.mapAttributeNameOutbound(rawName, dst);
            if (mappedName != null) {
                attrs.add(new AttrEntry(mappedName, min, max, val));
            }
        }
        byte[] meta = LegacyContentMapper.translateMetadataOutbound(in, dst, spawnInfo);

        LegacyStream out = LegacyStream.writer(128);
        out.writeByte(legacyId & 0xFF);
        if (dst.isBefore80()) {
            // Layout exacto 0.14.x (protocolos < v0_15_4=82; Nukkit-Retro AddEntityPacket.java:40-56 y
            // test Legacy014PacketTest.addEntityShouldUseClassic014Layout byte-a-byte):
            // entityRuntimeId longBE + type intBE + pos/motion floatBE + yaw/pitch floatBE EN GRADOS
            // (el v113 viaja escalado *256/360, Nukkit-MOT AddEntityPacket.java:225-226) + metadata
            // legacy + links shortBE(0), SIN el int de "modificadores" que solo aparece desde 0.15.4.
            out.writeEntityRuntimeId(dst, eidRuntime);
            out.writeIntBE(mappedType);
            out.writeVector3(dst, pos[0], pos[1], pos[2]);
            out.writeVector3(dst, motion[0], motion[1], motion[2]);
            out.writeFloatBE(yaw * (360.0f / 256.0f));
            out.writeFloatBE(pitch * (360.0f / 256.0f));
            out.writeBytes(meta);
            out.writeShortBE(0);
            return OutboundResult.forward(out.toByteArray());
        }
        if (dst.isBefore90()) {
            // Formato AddActorPacket < 90 (MySoft lines 189-231):
            // entityRuntimeId + intBE(type) + pos BE + motion BE + yaw BE + pitch BE + modifiers(intBE 0) + meta + links(shortBE 0)
            out.writeEntityRuntimeId(dst, eidRuntime);
            out.writeIntBE(mappedType);
            out.writeVector3(dst, pos[0], pos[1], pos[2]);
            out.writeVector3(dst, motion[0], motion[1], motion[2]);
            out.writeFloatBE(yaw);
            out.writeFloatBE(pitch);
            out.writeIntBE(0);
            out.writeBytes(meta);
            out.writeShortBE(0);
            return OutboundResult.forward(out.toByteArray());
        }

        out.writeEntityUniqueId(dst, eidUnique);
        out.writeEntityRuntimeId(dst, eidRuntime);
        out.writeUnsignedVarInt(mappedType);
        out.writeVector3(dst, pos[0], pos[1], pos[2]);
        out.writeVector3(dst, motion[0], motion[1], motion[2]);
        out.writeFloatLE(pitch);
        out.writeFloatLE(yaw);
        out.writeUnsignedVarInt(attrs.size());
        for (AttrEntry a : attrs) {
            out.writeString(dst, a.name());
            out.writeFloatLE(a.min());
            out.writeFloatLE(a.val());
            out.writeFloatLE(a.max());
        }
        out.writeBytes(meta);
        out.writeUnsignedVarInt(0); // links
        return OutboundResult.forward(out.toByteArray());
    }

    private static OutboundResult translateRemoveEntityOutbound(byte[] payload, LegacyProtocol dst, LegacySessionState state) {
        // MySoft PacketPool no define tabla para el protocolo 90: getPacketIdByMagic() resuelve
        // hacia abajo hasta PacketsIds81 (REMOVE_ACTOR_PACKET = 0x0c) aunque la serializacion de
        // campos ya es varlong (umbral >= 90). Usar la tabla 91 (0x0f) hace que el cliente 0.15.90
        // lea un MoveActorAbsolute y la entidad nunca desaparezca.
        int legacyId = dst.getProtocol() == 90
                ? 0x0c
                : PacketIdMapper.toLegacy(dst, ProtocolInfo_v113.REMOVE_ENTITY_PACKET & 0xFF);
        if (legacyId == PacketIdMapper.UNMAPPED) {
            return OutboundResult.drop(false);
        }
        LegacyStream in = LegacyStream.reader(payload);
        // Nukkit-MOT v113 escribe el uniqueId del RemoveEntityPacket con putEntityUniqueId ->
        // putVarLong zigzag (commit 98a0c7f: elimino el override DataPacket.putEntityUniqueId ->
        // putUnsignedVarInt de protocol < v1_2_0). La lectura zigzag aplica a TODAS las familias
        // para que el cliente vea el MISMO id en el spawn y en el remove:
        // - dst < 90: los Add* exponen el VALOR real del id (longBE); el remove debe exponer ese
        //   mismo valor (leerlo como UnsignedVarLong devolveria el doble del eid real, p.ej.
        //   77 -> 154, y la entidad jamas desapareceria en clientes 0.14.x/0.15.x).
        // - dst >= 90: los Add* preservan los bytes zigzag originales (involucion
        //   varlong(zigzagdec(x)) == x); el remove debe preservar esos mismos bytes.
        long eid = in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        UUID playerUuid = null;
        if (state != null) {
            state.removeEntity(eid);
            if (dst.isBefore80()) {
                playerUuid = state.removePlayerUuid(eid);
            }
        }
        if (dst.isBefore80() && playerUuid != null) {
            LegacyStream out = LegacyStream.writer(28);
            // 0.11.0 usa RemovePlayer 0x89; 0.12.x-0.14.x usan 0x97.
            out.writeByte(dst.getProtocol() < 28 ? 0x89 : 0x97);
            out.writeEntityUniqueId(dst, eid);
            out.writeUUID(dst, playerUuid);
            return OutboundResult.forward(out.toByteArray());
        }
        LegacyStream out = LegacyStream.writer(12);
        out.writeByte(legacyId & 0xFF);
        out.writeEntityUniqueId(dst, eid);
        return OutboundResult.forward(out.toByteArray());
    }

    private static OutboundResult translateAddItemEntityOutbound(byte[] payload, LegacyProtocol dst) {
        int legacyId = PacketIdMapper.toLegacy(dst, ProtocolInfo_v113.ADD_ITEM_ENTITY_PACKET & 0xFF);
        if (legacyId == PacketIdMapper.UNMAPPED) {
            return OutboundResult.drop(false);
        }
        LegacyStream in = LegacyStream.reader(payload);
        long eidUnique = in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        long eidRuntime = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        LegacyStream.LegacySlot item = LegacyContentMapper.mapSlotOutbound(in.readSlot(LegacyProtocol.PROTOCOL_113), dst, false);
        if (item == null || item.id() <= 0) {
            return OutboundResult.drop(false);
        }
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        float[] motion = in.readVector3(LegacyProtocol.PROTOCOL_113);

        LegacyStream out = LegacyStream.writer(64);
        out.writeByte(legacyId & 0xFF);
        if (!dst.isBefore90()) {
            out.writeEntityUniqueId(dst, eidUnique);
        }
        out.writeEntityRuntimeId(dst, eidRuntime);
        out.writeSlot(dst, item);
        out.writeVector3(dst, pos[0], pos[1], pos[2]);
        out.writeVector3(dst, motion[0], motion[1], motion[2]);
        return OutboundResult.forward(out.toByteArray());
    }

    private static OutboundResult translateTakeItemEntityOutbound(byte[] payload, LegacyProtocol dst) {
        // MySoft PacketPool no define tabla para el protocolo 90: getPacketIdByMagic() resuelve
        // hacia abajo hasta PacketsIds81 (TAKE_ITEM_ACTOR_PACKET = 0x0e) aunque la serializacion de
        // campos ya es UnsignedVarLong (umbral >= 90). Usar la tabla 91 (0x12) hace que el cliente
        // 0.15.90 lea un RemoveBlock y el item recogido nunca desaparezca del suelo.
        int legacyId = dst.getProtocol() == 90
                ? 0x0e
                : PacketIdMapper.toLegacy(dst, ProtocolInfo_v113.TAKE_ITEM_ENTITY_PACKET & 0xFF);
        if (legacyId == PacketIdMapper.UNMAPPED) {
            return OutboundResult.drop(false);
        }
        LegacyStream in = LegacyStream.reader(payload);
        long target = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        LegacyStream out = LegacyStream.writer(16);
        out.writeByte(legacyId & 0xFF);
        out.writeEntityRuntimeId(dst, target);
        out.writeEntityRuntimeId(dst, eid);
        return OutboundResult.forward(out.toByteArray());
    }

    private static byte[] translateMoveEntityOutbound(byte[] payload, LegacyProtocol dst) {
        LegacyStream in = LegacyStream.reader(payload);
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        int pitch = in.readByte();
        int yaw = in.readByte();
        int headYaw = in.readByte();
        int flags = in.remaining() > 0 ? in.readByte() : 0;

        LegacyStream out = LegacyStream.writer(40);
        if (dst.isBefore80()) {
            // 0.14.x: intBE(count=1) + eid + pos BE + floatBE yaw, headYaw, pitch (en grados)
            out.writeIntBE(1);
            out.writeEntityRuntimeId(dst, eid);
            out.writeVector3(dst, pos[0], pos[1], pos[2]);
            out.writeFloatBE((yaw & 0xFF) * (360.0f / 256.0f));
            out.writeFloatBE((headYaw & 0xFF) * (360.0f / 256.0f));
            out.writeFloatBE((pitch & 0xFF) * (360.0f / 256.0f));
            return out.toByteArray();
        }
        out.writeEntityRuntimeId(dst, eid);
        out.writeVector3(dst, pos[0], pos[1], pos[2]);
        if (dst.isBefore90()) {
            // MySoft < 90: pitch, yaw, headYaw (sin flags)
            out.writeByte(pitch);
            out.writeByte(yaw);
            out.writeByte(headYaw);
        } else if (dst.isBefore110()) {
            // MySoft 90..109: pitch, headYaw, yaw (sin flags)
            out.writeByte(pitch);
            out.writeByte(headYaw);
            out.writeByte(yaw);
        } else {
            // MySoft 110..112: pitch, headYaw, yaw + boolean onGround + boolean teleport
            out.writeByte(pitch);
            out.writeByte(headYaw);
            out.writeByte(yaw);
            out.writeBoolean((flags & 0x01) != 0);
            out.writeBoolean((flags & 0x02) != 0);
        }
        return out.toByteArray();
    }

    private static byte[] translateMovePlayerOutbound(byte[] payload, LegacyProtocol dst, LegacySessionState state) {
        LegacyStream in = LegacyStream.reader(payload);
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        float pitch = in.readFloatLE();
        float yaw = in.readFloatLE();
        float headYaw = in.readFloatLE();
        int mode = in.readByte();
        boolean onGround = in.readBoolean();
        long ridingEid = in.remaining() > 0 ? in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113) : 0L;
        int teleportCause = 0;
        int teleportItem = 0;
        if (mode == 2 && in.remaining() >= 8) {
            teleportCause = in.readIntLE();
            teleportItem = in.readIntLE();
        }

        if (dst.isBefore80()) {
            // El eid viaja crudo: post commit 98a0c7f de Nukkit-MOT, StartGamePacket entrega al
            // cliente 0.14.x el eid real del jugador (sin unzigzag), y MovePlayerPacket (0x9d) debe
            // usar ese mismo eid con MODE_RESET (1) al corregir/teletransportar posicion.
            boolean isLocalPlayer = state != null && state.getPlayerEntityId() > 0 && eid == state.getPlayerEntityId();
            int wireMode = switch (mode) {
                case 0 -> isLocalPlayer ? 1 : 0;
                case 1, 2 -> 1; // MODE_RESET (1) / v113 MODE_TELEPORT (2) -> 0.14 MODE_RESET (1)
                case 3 -> 2;    // v113 MODE_PITCH (3) -> 0.14 MODE_ROTATION (2)
                default -> 0;
            };
            byte[] out = new byte[34];
            writeLongBE(out, 0, eid);
            writeFloatBE(out, 8, pos[0]);
            writeFloatBE(out, 12, pos[1]);
            writeFloatBE(out, 16, pos[2]);
            writeFloatBE(out, 20, yaw);
            writeFloatBE(out, 24, headYaw);
            writeFloatBE(out, 28, pitch);
            out[32] = (byte) wireMode;
            out[33] = (byte) (onGround ? 1 : 0);
            return out;
        }

        LegacyStream out = LegacyStream.writer(56);
        out.writeEntityRuntimeId(dst, eid);
        out.writeVector3(dst, pos[0], pos[1], pos[2]);
        if (dst.isBefore90()) {
            out.writeFloatBE(yaw);
            out.writeFloatBE(headYaw);
            out.writeFloatBE(pitch);
        } else {
            out.writeFloatLE(pitch);
            out.writeFloatLE(yaw);
            out.writeFloatLE(headYaw);
        }
        out.writeByte(mode);
        out.writeBoolean(onGround);
        if (!dst.isBefore110()) {
            out.writeEntityRuntimeId(dst, ridingEid);
            if (mode == 2) {
                out.writeIntLE(teleportCause);
                out.writeIntLE(teleportItem);
            }
        }
        return out.toByteArray();
    }

    private static long readLongBE(byte[] buf, int off) {
        return ((long) (buf[off] & 0xFF) << 56)
                | ((long) (buf[off + 1] & 0xFF) << 48)
                | ((long) (buf[off + 2] & 0xFF) << 40)
                | ((long) (buf[off + 3] & 0xFF) << 32)
                | ((long) (buf[off + 4] & 0xFF) << 24)
                | ((long) (buf[off + 5] & 0xFF) << 16)
                | ((long) (buf[off + 6] & 0xFF) << 8)
                | (long) (buf[off + 7] & 0xFF);
    }

    private static int readIntBE(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 24)
                | ((buf[off + 1] & 0xFF) << 16)
                | ((buf[off + 2] & 0xFF) << 8)
                | (buf[off + 3] & 0xFF);
    }

    private static void writeLongBE(byte[] buf, int off, long v) {
        buf[off] = (byte) (v >>> 56);
        buf[off + 1] = (byte) (v >>> 48);
        buf[off + 2] = (byte) (v >>> 40);
        buf[off + 3] = (byte) (v >>> 32);
        buf[off + 4] = (byte) (v >>> 24);
        buf[off + 5] = (byte) (v >>> 16);
        buf[off + 6] = (byte) (v >>> 8);
        buf[off + 7] = (byte) v;
    }

    private static void writeFloatBE(byte[] buf, int off, float f) {
        int v = Float.floatToRawIntBits(f);
        buf[off] = (byte) (v >>> 24);
        buf[off + 1] = (byte) (v >>> 16);
        buf[off + 2] = (byte) (v >>> 8);
        buf[off + 3] = (byte) v;
    }

    private static void writeIntLE(byte[] buf, int off, int v) {
        buf[off] = (byte) v;
        buf[off + 1] = (byte) (v >>> 8);
        buf[off + 2] = (byte) (v >>> 16);
        buf[off + 3] = (byte) (v >>> 24);
    }

    private static void writeIntBE(byte[] buf, int off, int v) {
        buf[off] = (byte) (v >>> 24);
        buf[off + 1] = (byte) (v >>> 16);
        buf[off + 2] = (byte) (v >>> 8);
        buf[off + 3] = (byte) v;
    }

    private static int unsignedVarLongSize(long v) {
        int len = 1;
        while ((v & ~0x7FL) != 0L) {
            len++;
            v >>>= 7;
        }
        return len;
    }

    private static int unsignedVarIntSize(int v) {
        int len = 1;
        while ((v & ~0x7F) != 0) {
            len++;
            v >>>= 7;
        }
        return len;
    }

    private static int writeUnsignedVarLongTo(byte[] buf, int off, long v) {
        while ((v & ~0x7FL) != 0L) {
            buf[off++] = (byte) ((v & 0x7FL) | 0x80L);
            v >>>= 7;
        }
        buf[off++] = (byte) (v & 0x7FL);
        return off;
    }

    private static int writeUnsignedVarIntTo(byte[] buf, int off, int v) {
        while ((v & ~0x7F) != 0) {
            buf[off++] = (byte) ((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        buf[off++] = (byte) (v & 0x7F);
        return off;
    }

    private static byte[] translateUpdateBlockOutbound(byte[] payload, LegacyProtocol dst) {
        LegacyStream in = LegacyStream.reader(payload);
        int[] bp = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);
        int rawBlockId = in.readUnsignedVarInt();
        int aux = in.readUnsignedVarInt();
        int flags = (aux >> 4) & 0x0F;
        int rawMeta = aux & 0x0F;

        int packed = LegacyContentMapper.mapBlockAndMeta(rawBlockId, rawMeta, dst);
        int mappedId = (packed >>> 8) & 0xFF;
        int mappedAux = (flags << 4) | (packed & 0x0F);

        LegacyStream out = LegacyStream.writer(16);
        if (dst.isBefore90()) {
            if (dst.isBefore80()) {
                out.writeIntBE(1);
            }
            out.writeIntBE(bp[0]);
            out.writeIntBE(bp[2]);
            out.writeByte(bp[1]);
            out.writeByte(mappedId);
            out.writeByte(mappedAux);
        } else {
            out.writeBlockPosition(dst, bp[0], bp[1], bp[2]);
            out.writeUnsignedVarInt(mappedId);
            out.writeUnsignedVarInt(mappedAux);
        }
        return out.toByteArray();
    }

    private static byte[] translateAddPaintingOutbound(byte[] payload, LegacyProtocol dst) {
        if (!dst.isBefore90()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        int[] bp = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);
        int direction = in.readVarInt();
        String title = in.readString(LegacyProtocol.PROTOCOL_113);

        LegacyStream out = LegacyStream.writer(32 + title.length());
        out.writeEntityRuntimeId(dst, eid);
        out.writeBlockPosition(dst, bp[0], bp[1], bp[2]);
        out.writeIntBE(direction);
        out.writeString(dst, title);
        return out.toByteArray();
    }

    private static byte[] translateExplodeOutbound(byte[] payload, LegacyProtocol dst) {
        if (!dst.isBefore110()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        float radius = in.readVarInt() / 32.0f;
        int count = in.readUnsignedVarInt();

        LegacyStream out = LegacyStream.writer(32 + count * 6);
        out.writeVector3(dst, pos[0], pos[1], pos[2]);
        if (dst.isBefore90()) {
            out.writeFloatBE(radius);
            out.writeIntBE(count);
            for (int i = 0; i < count && in.remaining() > 0; i++) {
                int[] off = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);
                out.writeByte(off[0]);
                out.writeByte(off[1]);
                out.writeByte(off[2]);
            }
        } else {
            out.writeFloatLE(radius);
            out.writeUnsignedVarInt(count);
            for (int i = 0; i < count && in.remaining() > 0; i++) {
                int[] off = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);
                out.writeSignedBlockPosition(dst, off[0], off[1], off[2]);
            }
        }
        return out.toByteArray();
    }

    private static byte[] translateBlockEventOutbound(byte[] payload, LegacyProtocol dst) {
        if (!dst.isBefore90() && !dst.isBefore92()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        int[] bp = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);
        int c1 = in.readVarInt();
        int c2 = in.readVarInt();

        LegacyStream out = LegacyStream.writer(24);
        out.writeBlockPosition(dst, bp[0], bp[1], bp[2]);
        if (dst.isBefore90()) {
            out.writeIntBE(c1);
            out.writeIntBE(c2);
        } else {
            out.writeVarInt(c1);
            out.writeVarInt(c2);
        }
        return out.toByteArray();
    }

    private static OutboundResult translateMobEffectOutboundResult(byte[] payload, LegacyProtocol dst, LegacySessionState state) {
        // MySoft PacketPool no define tabla para el protocolo 90: getPacketIdByMagic() resuelve
        // hacia abajo hasta PacketsIds81 (MOB_EFFECT_PACKET = 0x19) aunque la serializacion de
        // campos ya es VarInt/UnsignedVarLong (umbral >= 90, MobEffectPacket.php:54-87). Usar la
        // tabla 91 (0x1e) hace que el cliente 0.15.90 lea un InteractPacket (PacketsIds81.php:55)
        // y el efecto nunca se aplique.
        int legacyId = dst.getProtocol() == 90
                ? 0x19
                : PacketIdMapper.toLegacy(dst, ProtocolInfo_v113.MOB_EFFECT_PACKET & 0xFF);
        if (legacyId == PacketIdMapper.UNMAPPED) {
            return OutboundResult.drop(false);
        }
        LegacyStream in = LegacyStream.reader(payload);
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        int eventId = in.readByte();
        int effectId = in.readVarInt();
        int amplifier = in.readVarInt();
        boolean particles = in.readBoolean();
        int duration = in.readVarInt();

        // Filtro de efectos inexistentes en la version del cliente. Nukkit-MOT conoce efectos hasta
        // RAID_OMEN=36 (Effect.java:26-68) y su gate canReceiveEffectPacket (Player.java:2674-2682)
        // solo excluye los 4 efectos de 1.21.0 (WIND_CHARGED/WEAVING/OOZING/INFESTED) por debajo de
        // v1_21_0: en la sesion puente P113 los IDs 24-31 y 36 llegan hasta aqui y el puente debe
        // filtrarlos. Validos por version: 1-23 existen desde 0.11 (todos los legacy); LEVITATION (24)
        // llega con 1.0.0 (Ender Update, shulkers), no en 0.15.x/0.16.x, y la frontera de version es
        // el protocolo 92 (LegacyProtocol.java:18-20: P90/P91 = 0.15.90/0.16.x Family V0_16, P92 =
        // 1.0.0.0 Family V1_0_0; MySoft ProtocolInfo.php:202-204); 25+ (FATAL_POISON...RAID_OMEN,
        // Effect.java:57-68) no existen en ninguna version <= 1.1.13 y se descartan siempre.
        // isBefore92() delimita la version del cliente; isBefore90() mas abajo solo la serializacion.
        if (effectId <= 0 || (dst.isBefore92() && effectId > 23) || effectId > 24) {
            return OutboundResult.drop(false);
        }

        if (dst.isBefore80()) {
            if (eventId < 1 || eventId > 3) {
                return OutboundResult.drop(false);
            }
            // El eid fluye crudo: post commit 98a0c7f, StartGamePacket ya entrega el eid real
            // (zigzag solo en el wire v113) y el cliente 0.14.x reconoce ese mismo valor.
            int wireAmplifier = Math.max(0, Math.min(255, amplifier));
            int wireDuration = eventId == 3 ? 0 : (duration < 0 ? Integer.MAX_VALUE : duration);
            byte[] pkt = new byte[17];
            pkt[0] = (byte) (legacyId & 0xFF);
            pkt[1] = (byte) (eid >>> 56);
            pkt[2] = (byte) (eid >>> 48);
            pkt[3] = (byte) (eid >>> 40);
            pkt[4] = (byte) (eid >>> 32);
            pkt[5] = (byte) (eid >>> 24);
            pkt[6] = (byte) (eid >>> 16);
            pkt[7] = (byte) (eid >>> 8);
            pkt[8] = (byte) eid;
            pkt[9] = (byte) eventId;
            pkt[10] = (byte) effectId;
            pkt[11] = (byte) wireAmplifier;
            pkt[12] = (byte) (particles ? 1 : 0);
            pkt[13] = (byte) (wireDuration >>> 24);
            pkt[14] = (byte) (wireDuration >>> 16);
            pkt[15] = (byte) (wireDuration >>> 8);
            pkt[16] = (byte) wireDuration;
            return OutboundResult.forward(pkt);
        }

        LegacyStream out = LegacyStream.writer(24);
        out.writeByte(legacyId & 0xFF);
        out.writeEntityRuntimeId(dst, eid);
        out.writeByte(eventId);
        if (!dst.isBefore90()) {
            out.writeVarInt(effectId);
            out.writeVarInt(amplifier);
            out.writeBoolean(particles);
            out.writeVarInt(duration);
        } else {
            out.writeByte(effectId);
            out.writeByte(amplifier);
            out.writeBoolean(particles);
            out.writeIntBE(duration);
        }
        return OutboundResult.forward(out.toByteArray());
    }

    private static byte[] translateUpdateAttributesOutbound(byte[] payload, LegacyProtocol dst) {
        LegacyStream in = LegacyStream.reader(payload);
        // Nukkit-MOT v113 escribe el entityId de UpdateAttributesPacket con putEntityRuntimeId ->
        // putUnsignedVarLong (commit 98a0c7f: la rama protocol < v1_2_0 ya NO pasa por el override
        // putUnsignedVarInt de DataPacket, eliminado; ver el test de regresion
        // testLegacy113RuntimeEntityIdsUseUnsignedVarLong de Nukkit-MOT). La lectura es
        // UnsignedVarLong para TODAS las familias destino: el valor real fluye igual que el de
        // StartGamePacket/AddPlayer en cada familia (0.14.x: longBE crudo; 0.15.x: longBE;
        // 90+: UnsignedVarLong), sin la lectura zigzag condicional del workaround pre-commit que
        // hoy desincronizaria la vida/hambre del jugador 0.14.x respecto a su eid de StartGame.
        long eid = in.readUnsignedVarLong();
        int count = in.readUnsignedVarInt();

        record AttrValue(float min, float max, float current, float defVal, String name) {
        }
        List<AttrValue> mapped = new ArrayList<>(count);
        for (int i = 0; i < count && in.remaining() > 0; i++) {
            float min = in.readFloatLE();
            float max = in.readFloatLE();
            float current = in.readFloatLE();
            float defVal = in.readFloatLE();
            String rawName = in.readString(LegacyProtocol.PROTOCOL_113);
            String name = LegacyContentMapper.mapAttributeNameOutbound(rawName, dst);
            if (name != null) {
                mapped.add(new AttrValue(min, max, current, defVal, name));
            }
        }

        if (!dst.isBefore90()) {
            LegacyStream out = LegacyStream.writer(payload.length + 8);
            out.writeEntityRuntimeId(dst, eid);
            out.writeUnsignedVarInt(mapped.size());
            for (AttrValue a : mapped) {
                out.writeFloatLE(a.min());
                out.writeFloatLE(a.max());
                out.writeFloatLE(a.current());
                out.writeFloatLE(a.defVal());
                out.writeString(dst, a.name());
            }
            return out.toByteArray();
        }

        LegacyStream out = LegacyStream.writer(32 + mapped.size() * 24);
        out.writeEntityRuntimeId(dst, eid);
        out.writeShortBE(mapped.size());
        for (AttrValue a : mapped) {
            out.writeFloatBE(a.min());
            out.writeFloatBE(a.max());
            out.writeFloatBE(a.current());
            out.writeString(dst, a.name());
        }
        return out.toByteArray();
    }

    private static byte[] translateMobEquipmentOutbound(byte[] payload, LegacyProtocol dst, LegacySessionState state) {
        LegacyStream in = LegacyStream.reader(payload);
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        LegacyStream.LegacySlot item = LegacyContentMapper.mapSlotOutbound(in.readSlot(LegacyProtocol.PROTOCOL_113), dst, false);
        int invSlot = in.remaining() > 0 ? in.readByte() : 0;
        int hotbarSlot = in.remaining() > 0 ? in.readByte() : 0;
        int windowId = in.remaining() > 0 ? in.readByte() : 0;

        if (dst.getProtocol() == 27) {
            // 0.11 PlayerEquipment (0x98): eid long + item short + meta short + slot byte
            // + selectedSlot byte. NO usa el slot de 5 bytes de 0.12+.
            int id = item == null ? 0 : Math.max(0, item.id());
            int meta = item == null || item.meta() < 0 ? 0 : item.meta();
            byte[] out = new byte[14];
            writeLongBE(out, 0, eid);
            out[8] = (byte) ((id >>> 8) & 0xFF);
            out[9] = (byte) (id & 0xFF);
            out[10] = (byte) ((meta >>> 8) & 0xFF);
            out[11] = (byte) (meta & 0xFF);
            out[12] = (byte) (invSlot & 0xFF);
            out[13] = (byte) (hotbarSlot & 0xFF);
            return out;
        }

        if (dst.isBefore80()) {
            // El eid fluye crudo y coincide con el eid real de StartGamePacket en 0.14.x.
            // Familia 0.14 (41-70): forzar map_uuid a StringTag de la era ANTES de dimensionar
            // (legacy014SlotSize/writeLegacy014SlotTo calculan ambos desde slot.nbt()).
            if (dst.getProtocol() >= 45) {
                item = forceEraMapUuidString(item);
            }
            byte[] out = new byte[8 + legacy014SlotSize(item, dst) + 2];
            writeLongBE(out, 0, eid);
            int p = writeLegacy014SlotTo(out, 8, item, dst);
            out[p++] = (byte) (invSlot & 0xFF);
            out[p] = (byte) (hotbarSlot & 0xFF);
            return out;
        }

        LegacyStream out = LegacyStream.writer(40);
        out.writeEntityRuntimeId(dst, eid);
        out.writeSlot(dst, item);
        out.writeByte(invSlot);
        out.writeByte(hotbarSlot);
        if (!dst.isBefore90()) {
            out.writeByte(windowId);
        }
        return out.toByteArray();
    }

    private static byte[] translateMobArmorOutbound(byte[] payload, LegacyProtocol dst, LegacySessionState state) {
        LegacyStream in = LegacyStream.reader(payload);
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        if (dst.getProtocol() == 27) {
            // 0.11 PlayerArmorEquipment (0x99): eid long + 4 bytes con el itemId de cada
            // pieza (sin slot de 5 bytes, sin count/meta/NBT).
            byte[] out = new byte[12];
            writeLongBE(out, 0, eid);
            for (int i = 0; i < 4; i++) {
                LegacyStream.LegacySlot armor = in.remaining() > 0
                        ? LegacyContentMapper.mapSlotOutbound(in.readSlot(LegacyProtocol.PROTOCOL_113), dst, false)
                        : LegacyStream.LegacySlot.AIR;
                out[8 + i] = (byte) (armor == null ? 0 : Math.max(0, armor.id()));
            }
            return out;
        }
        if (dst.isBefore80()) {
            // El eid fluye crudo y coincide con el eid real de StartGamePacket en 0.14.x.
            LegacyStream.LegacySlot s0 = in.remaining() > 0
                    ? LegacyContentMapper.mapSlotOutbound(in.readSlot(LegacyProtocol.PROTOCOL_113), dst, false)
                    : LegacyStream.LegacySlot.AIR;
            LegacyStream.LegacySlot s1 = in.remaining() > 0
                    ? LegacyContentMapper.mapSlotOutbound(in.readSlot(LegacyProtocol.PROTOCOL_113), dst, false)
                    : LegacyStream.LegacySlot.AIR;
            LegacyStream.LegacySlot s2 = in.remaining() > 0
                    ? LegacyContentMapper.mapSlotOutbound(in.readSlot(LegacyProtocol.PROTOCOL_113), dst, false)
                    : LegacyStream.LegacySlot.AIR;
            LegacyStream.LegacySlot s3 = in.remaining() > 0
                    ? LegacyContentMapper.mapSlotOutbound(in.readSlot(LegacyProtocol.PROTOCOL_113), dst, false)
                    : LegacyStream.LegacySlot.AIR;
            // Familia 0.14 (41-70): forzar map_uuid a StringTag de la era ANTES de dimensionar
            // (legacy014SlotSize/writeLegacy014SlotTo calculan ambos desde slot.nbt()).
            if (dst.getProtocol() >= 45) {
                s0 = forceEraMapUuidString(s0);
                s1 = forceEraMapUuidString(s1);
                s2 = forceEraMapUuidString(s2);
                s3 = forceEraMapUuidString(s3);
            }
            int totalLen = 8
                    + legacy014SlotSize(s0, dst)
                    + legacy014SlotSize(s1, dst)
                    + legacy014SlotSize(s2, dst)
                    + legacy014SlotSize(s3, dst);
            byte[] out = new byte[totalLen];
            writeLongBE(out, 0, eid);
            int p = 8;
            p = writeLegacy014SlotTo(out, p, s0, dst);
            p = writeLegacy014SlotTo(out, p, s1, dst);
            p = writeLegacy014SlotTo(out, p, s2, dst);
            writeLegacy014SlotTo(out, p, s3, dst);
            return out;
        }
        LegacyStream out = LegacyStream.writer(64);
        out.writeEntityRuntimeId(dst, eid);
        for (int i = 0; i < 4; i++) {
            LegacyStream.LegacySlot armor = LegacyContentMapper.mapSlotOutbound(in.readSlot(LegacyProtocol.PROTOCOL_113), dst, false);
            out.writeSlot(dst, armor);
        }
        return out.toByteArray();
    }

    /**
     * Cinturon de seguridad del codificador manual 0.14: garantiza map_uuid StringTag decimal en
     * el slot que viaja a la familia 0.14 (41-70) — MapItem::getMapId del cliente real es
     * atol(getString("map_uuid")) (libminecraftpe.so 0x0051DA21: lookup del tag por nombre +
     * parseo decimal; ante LongTag la busqueda falla y el id se resuelve a -1). Idempotente:
     * no-op si ya es StringTag de la era o no hay map_uuid (lista creativa desnuda de la era);
     * en la practica solo toca el flujo de supervivencia. Debe invocarse ANTES de
     * legacy014SlotSize/writeLegacy014SlotTo: ambos dimensionan desde slot.nbt() y la
     * reescritura cambia la longitud del NBT.
     */
    private static LegacyStream.LegacySlot forceEraMapUuidString(LegacyStream.LegacySlot slot) {
        if (slot == null || slot.id() <= 0 || slot.nbt() == null || slot.nbt().length == 0) {
            return slot;
        }
        byte[] fixed = LegacyNbtConverter.ensureMapUuidStringTag(slot.nbt());
        return fixed == slot.nbt()
                ? slot
                : new LegacyStream.LegacySlot(slot.id(), slot.meta(), slot.count(), fixed, slot.canPlaceOn(), slot.canDestroy());
    }

    private static int legacy014SlotSize(LegacyStream.LegacySlot slot, LegacyProtocol protocol) {
        if (protocol.getProtocol() == 27) {
            // 0.11: short id + byte count + short meta, sin NBT (5 bytes, tambien vacio).
            return 5;
        }
        if (slot == null || slot.id() <= 0) {
            return 2;
        }
        byte[] nbt = slot.nbt();
        // Mismo tope u16 que writeLegacy014SlotTo (>0xFFFF => sin NBT): tamano y escritor
        // deben coincidir para que el buffer manual no quede corto ni largo.
        int nbtLen = (nbt == null || nbt.length > 0xFFFF) ? 0 : nbt.length;
        return 7 + nbtLen;
    }

    private static int writeLegacy014SlotTo(byte[] buf, int off, LegacyStream.LegacySlot slot, LegacyProtocol protocol) {
        if (protocol.getProtocol() == 27) {
            if (slot == null || slot.id() <= 0) {
                buf[off++] = 0;
                buf[off++] = 0;
                buf[off++] = 0;
                buf[off++] = 0;
                buf[off++] = 0;
                return off;
            }
            buf[off++] = (byte) (slot.id() >>> 8);
            buf[off++] = (byte) slot.id();
            buf[off++] = (byte) (slot.count() & 0xFF);
            int m = slot.meta();
            buf[off++] = (byte) ((m >>> 8) & 0xFF);
            buf[off++] = (byte) (m & 0xFF);
            return off;
        }
        if (slot == null || slot.id() <= 0) {
            buf[off++] = 0;
            buf[off++] = 0;
            return off;
        }
        int id = slot.id();
        buf[off++] = (byte) (id >>> 8);
        buf[off++] = (byte) id;
        buf[off++] = (byte) (slot.count() & 0xFF);
        // Meta siempre big-endian; 0.11-0.13.2 conserva -1 (0xFFFF), 0.14+ lo normaliza a 0.
        // La longitud NBT es BE hasta 0.13.2 y LShort en 0.14+.
        int meta = slot.meta();
        if (protocol.getProtocol() > 39 && meta < 0) {
            meta = 0;
        }
        buf[off++] = (byte) ((meta >>> 8) & 0xFF);
        buf[off++] = (byte) (meta & 0xFF);
        byte[] nbt = slot.nbt();
        int nbtLen = nbt != null ? nbt.length : 0;
        if (nbtLen > 0xFFFF) {
            // Prefijo u16 en el cliente de era: >0xFFFF viaja sin NBT, nunca truncado.
            nbtLen = 0;
        }
        if (protocol.getProtocol() <= 39) {
            buf[off++] = (byte) ((nbtLen >>> 8) & 0xFF);
            buf[off++] = (byte) (nbtLen & 0xFF);
        } else {
            buf[off++] = (byte) (nbtLen & 0xFF);
            buf[off++] = (byte) ((nbtLen >>> 8) & 0xFF);
        }
        if (nbtLen > 0) {
            System.arraycopy(nbt, 0, buf, off, nbtLen);
            off += nbtLen;
        }
        return off;
    }

    private static byte[] translateHurtArmorOutbound(byte[] payload, LegacyProtocol dst) {
        if (!dst.isBefore90()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        int health = in.readVarInt();
        LegacyStream out = LegacyStream.writer(4);
        out.writeByte(health);
        return out.toByteArray();
    }

    private static byte[] translateSetEntityDataOutbound(byte[] payload, LegacyProtocol dst, LegacySessionState state) {
        LegacyStream in = LegacyStream.reader(payload);
        // Nukkit-MOT v113 escribe el eid de SetEntityData con putEntityRuntimeId ->
        // putUnsignedVarLong (commit 98a0c7f, rama protocol < v1_2_0 de SetEntityDataPacket.java:38):
        // la lectura readUnsignedVarLong es exacta para el wire actual, sin workaround de bytes.
        // El eid fluye crudo a cada familia y matchea el del spawn (AddPlayer/AddEntity), y en
        // 0.14.x coincide con el eid real recibido en StartGamePacket, para que el cliente aplique
        // la metadata (sneak, onfire, variantes) a la entidad correcta.
        long eid = in.readUnsignedVarLong();
        EntitySpawnInfo spawnInfo = state != null ? state.getEntity(eid) : null;
        LegacyStream out = LegacyStream.writer(64);
        out.writeEntityRuntimeId(dst, eid);
        out.writeBytes(LegacyContentMapper.translateMetadataOutbound(in, dst, spawnInfo));
        return out.toByteArray();
    }

    private static byte[] translateSetEntityMotionOutbound(byte[] payload, LegacyProtocol dst, LegacySessionState state) {
        LegacyStream in = LegacyStream.reader(payload);
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        float[] motion = in.readVector3(LegacyProtocol.PROTOCOL_113);
        LegacyStream out = LegacyStream.writer(24);
        if (dst.isBefore80()) {
            // 0.14.x (41-70): SetEntityMotionPacket (0xAE) reads a 4-byte BE int entry count before
            // [longBE eid, floatBE mx, my, mz] (Multiversion-014 legacy/p70/SetEntityMotionPacket.php:48-57,
            // matching MoveEntityPacket 0x9C). Without this count, the eid longBE bytes leaked into
            // the count field (~4.29B entries) and crashed the client on knockback damage.
            out.writeIntBE(1);
        }
        out.writeEntityRuntimeId(dst, eid);
        out.writeVector3(dst, motion[0], motion[1], motion[2]);
        return out.toByteArray();
    }

    private static OutboundResult translateSetEntityLinkOutbound(byte[] payload, LegacyProtocol dst) {
        // MySoft Boat.php: "if($player->getProtocol() >= PROTOCOL_90) // 0.15 crash fix"
        if (dst.isBefore90()) {
            return OutboundResult.drop(false);
        }
        int legacyId = PacketIdMapper.toLegacy(dst, ProtocolInfo_v113.SET_ENTITY_LINK_PACKET & 0xFF);
        if (legacyId == PacketIdMapper.UNMAPPED) {
            return OutboundResult.drop(false);
        }
        LegacyStream in = LegacyStream.reader(payload);
        long from = in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        long to = in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        int type = in.readByte();
        LegacyStream out = LegacyStream.writer(24);
        out.writeByte(legacyId & 0xFF);
        out.writeEntityUniqueId(dst, from);
        out.writeEntityUniqueId(dst, to);
        out.writeByte(type);
        return OutboundResult.forward(out.toByteArray());
    }

    private static byte[] translateSetHealthOutbound(byte[] payload, LegacyProtocol dst) {
        if (!dst.isBefore90()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(4);
        out.writeIntBE(in.readVarInt());
        return out.toByteArray();
    }

    private static byte[] translateSetSpawnPositionOutbound(byte[] payload, LegacyProtocol dst) {
        if (!dst.isBefore90() && !dst.isBefore92()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        int spawnType = in.readVarInt();
        int[] bp = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);
        boolean forced = in.remaining() > 0 && in.readBoolean();
        LegacyStream out = LegacyStream.writer(20);
        if (dst.isBefore90()) {
            out.writeIntBE(bp[0]);
            out.writeIntBE(bp[1]);
            out.writeIntBE(bp[2]);
        } else {
            out.writeVarInt(spawnType);
            out.writeBlockPosition(dst, bp[0], bp[1], bp[2]);
            out.writeBoolean(forced);
        }
        return out.toByteArray();
    }

    private static byte[] translateAnimateOutbound(byte[] payload, LegacyProtocol dst, LegacySessionState state) {
        LegacyStream in = LegacyStream.reader(payload);
        int action = in.readVarInt();
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        if (dst.isBefore80()) {
            // El eid fluye crudo y coincide con el eid real de StartGamePacket en 0.14.x.
            byte[] out = new byte[9];
            out[0] = (byte) (action & 0xFF);
            writeLongBE(out, 1, eid);
            return out;
        }
        LegacyStream out = LegacyStream.writer(16);
        if (dst.isBefore90()) {
            out.writeByte(action);
        } else {
            out.writeVarInt(action);
        }
        out.writeEntityRuntimeId(dst, eid);
        // rowingTime hacia el cliente: en 90-112 el nucleo v113 lo adjunta solo para acciones ROW y
        // se reenvia tal cual (comportamiento previo, sin cambios). En 0.15.x (80-84) el cliente TAMBIEN
        // lo lee cuando action & 0x80 (MySoft AnimatePacket.encodePayload: putLFloat si action & 0x80,
        // sin condicion de version en < 90); omitirlo consumiria 4 bytes ajenos y desincronizaria el
        // stream del cliente. En 41-70 no cambia nada: el camino before80 retorna antes y Nukkit-Retro
        // AnimatePacket solo lee el float desde v1_1_0.
        if (in.remaining() >= 4 && (!dst.isBefore90() || (action & 0x80) != 0)) {
            out.writeFloatLE(in.readFloatLE());
        }
        return out.toByteArray();
    }

    private static byte[] translateRespawnOutbound(byte[] payload, LegacyProtocol dst) {
        if (!dst.isBefore90()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        LegacyStream out = LegacyStream.writer(12);
        out.writeVector3(dst, pos[0], pos[1], pos[2]);
        return out.toByteArray();
    }

    private static OutboundResult translateContainerOpenOutboundResult(byte[] payload, LegacyProtocol dst, LegacySessionState state) {
        int legacyId = PacketIdMapper.toLegacy(dst, ProtocolInfo_v113.CONTAINER_OPEN_PACKET & 0xFF);
        if (legacyId == PacketIdMapper.UNMAPPED) {
            return OutboundResult.drop(false);
        }
        // Registrar el tipo de ventana para que SetContent/SetSlot/SetData puedan ajustar slot counts
        // y propiedades por contenedor (Brewing Stand: 4 slots y sin fuel < 113). El windowId y el
        // type van al inicio del payload en todas las variantes 41-113 (ContainerOpenPacket.java:63-64).
        if (state != null && payload.length >= 2) {
            state.trackContainerWindow(payload[0] & 0xFF, payload[1] & 0xFF);
        }
        if (!dst.isBefore110()) {
            byte[] passthrough = new byte[1 + payload.length];
            passthrough[0] = (byte) (legacyId & 0xFF);
            System.arraycopy(payload, 0, passthrough, 1, payload.length);
            return OutboundResult.forward(passthrough);
        }
        LegacyStream in = LegacyStream.reader(payload);
        int windowId = in.readByte();
        int type = in.readByte();
        int[] bp = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);
        // Nukkit-MOT v113 escribe el entityId del ContainerOpenPacket con putEntityUniqueId ->
        // putVarLong zigzag (commit 98a0c7f elimino el override UnsignedVarInt de DataPacket):
        // -1 se serializa como 0x01 (zigzag exacto de -1), igual que el wire real del test de
        // regresion LEGACY_113 de Nukkit-MOT (testContainerOpenPacketLegacy113UsesSignedVarLongEntityId,
        // "0B0014400F01"). readEntityUniqueId decodifica el -1 exacto; leerlo como UnsignedVarInt
        // devolveria +1 y llevaria al cliente por la ruta fetchEntity() de un contenedor inexistente.
        long eid = in.remaining() > 0 ? in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113) : -1L;

        // 0.14.x (41-70): el cliente solo conoce los tipos de ventana 0..8 del InventoryType de
        // Nukkit-Retro (CHEST=0, CRAFTING=1, FURNACE=2, ENCHANT=3, BREWING=4, ANVIL=5, DISPENSER=6,
        // DROPPER=7, HOPPER=8, InventoryType.java:8-20). Un tipo posterior (Beacon 13, Trading 15,
        // Structure 14, CommandBlock 16, Loom 24+...) no existe en 0.14 y crashea el cliente:
        // se suprime el paquete (la ventana nunca se abre en el cliente).
        if (dst.isBefore80() && (type < 0 || type > 8)) {
            return OutboundResult.drop(false);
        }

        int legacySlots = dst.isBefore80()
                ? resolvePre80WindowSlots(windowId, type, state, dst)
                : resolveLegacyWindowSlots((byte) type, dst);
        LegacyStream out = LegacyStream.writer(24);
        out.writeByte(legacyId & 0xFF);
        out.writeByte(windowId);
        out.writeByte(type);
        if (dst.isBefore90()) {
            out.writeShortBE(legacySlots);
            out.writeIntBE(bp[0]);
            out.writeIntBE(bp[1]);
            out.writeIntBE(bp[2]);
            if (dst.getProtocol() > 39) {
                // 0.14.x (41+): long entityId. 0.11-0.13.2 termina tras x/y/z.
                out.writeLongBE(eid);
            }
        } else {
            out.writeVarInt(legacySlots);
            out.writeBlockPosition(dst, bp[0], bp[1], bp[2]);
            out.writeEntityUniqueId(dst, eid);
        }
        return OutboundResult.forward(out.toByteArray());
    }

    /**
     * Resuelve el numero REAL de slots de la ventana para 0.14.x consultando el inventario abierto
     * del jugador (Nukkit-MOT Player.getWindowById, Player.java:8990; el v113 ContainerOpenPacket no lleva
     * tamano y un doble cofre (DoubleChestInventory, 54 slots) necesita 54 en el campo slots:
     * con 27 el SetContent posterior escribe indices 27..53 fuera de la ventana del cliente y lo
     * crashea (Nukkit-Retro ContainerInventory.onOpen envia this.getSize(), ContainerInventory.java:36-52).
     * El Brewing Stand de Nukkit-MOT lleva 5 slots (1 input + 3 pociones + 1 fuel, BrewingInventory.java:26-31)
     * pero el GUI 0.14-1.0.x solo tiene 4 (Nukkit-Retro InventoryType.java:15): se limita a 4 < 113.
     * Fallback a la tabla por tipo si no hay jugador/servidor (tests unitarios).
     */
    private static int resolvePre80WindowSlots(int windowId, int type, LegacySessionState state, LegacyProtocol dst) {
        if (type == BREWING_STAND_WINDOW_TYPE && dst.getProtocol() < LegacyProtocol.CANONICAL_NUKKIT_PROTOCOL) {
            // Nukkit-Retro InventoryType.java:15: BREWING_STAND(4, "Brewing", 4) = 1 INPUT + 3 POTION
            return 4;
        }
        try {
            if (state != null && cn.nukkit.Server.getInstance() != null) {
                cn.nukkit.Player player = cn.nukkit.Server.getInstance().getPlayerExact(state.getUsername());
                if (player != null) {
                    cn.nukkit.inventory.Inventory inv = player.getWindowById(windowId);
                    if (inv != null && inv.getSize() > 0) {
                        return inv.getSize();
                    }
                }
            }
        } catch (Throwable ignored) {
            // Sin acceso al mundo (tests): fallback a la tabla por tipo
        }
        return resolveLegacyWindowSlots((byte) type, dst);
    }

    /**
     * Tabla de slots por tipo de ventana ajustada al protocolo destino. Antes de 1.1.0 (protocolo
     * < 113) el Brewing Stand solo tiene 4 slots (Nukkit-Retro InventoryType.java:15: 1 INPUT +
     * 3 POTION); el quinto slot de Blaze Powder como fuel es de 1.1.0 (Nukkit-MOT
     * InventoryType.java:19: BREWING_STAND(5, "Brewing", 4) "1 INPUT, 3 POTION, 1 FUEL").
     */
    private static int resolveLegacyWindowSlots(byte signedWindowType, LegacyProtocol dst) {
        if (signedWindowType == BREWING_STAND_WINDOW_TYPE
                && dst.getProtocol() < LegacyProtocol.CANONICAL_NUKKIT_PROTOCOL) {
            return 4;
        }
        return resolveHardcodedWindowSlots(signedWindowType);
    }

    private static int resolveHardcodedWindowSlots(int signedWindowType) {
        return switch (signedWindowType) {
            case -1 -> 36;
            case 1, 6, 7, 10 -> 9;
            case 2, 15 -> 3;
            case 3, 5, 12 -> 2;
            case 4, 8, 11 -> 5;
            case 9, 13 -> 1;
            case 14 -> 0;
            default -> 27;
        };
    }

    private static byte[] translateContainerCloseOutbound(byte[] payload, LegacyProtocol dst, LegacySessionState state) {
        if (state != null && payload.length >= 1) {
            state.removeContainerWindow(payload[0] & 0xFF);
        }
        return payload;
    }

    private static OutboundResult translateContainerSetSlotOutboundResult(byte[] payload, LegacyProtocol dst, LegacySessionState state) {
        int legacyId = PacketIdMapper.toLegacy(dst, ProtocolInfo_v113.CONTAINER_SET_SLOT_PACKET & 0xFF);
        if (legacyId == PacketIdMapper.UNMAPPED) {
            return OutboundResult.drop(false);
        }
        LegacyStream in = LegacyStream.reader(payload);
        int windowId = in.readByte();
        if ((dst.isBefore110() && windowId == 119) || windowId == 124 || windowId >= 122) {
            return OutboundResult.drop(false);
        }
        int slot = in.readVarInt();
        int hotbar = in.readVarInt();
        // 0.11-0.13 (< 40): el inventario de jugador de la era tiene 36 slots. Nukkit-MOT v113
        // puede emitir slots >= 36 hacia windowId 0 y el cliente de era indexa fuera de rango.
        // 0.14.x (41-70) SI admite 36..44: son los 9 slots de armadura del layout de 45
        // ("PE is stupid and shows 9 less slots than you send it", Nukkit-Retro
        // PlayerInventory.java:392-420) -> el guard se mantiene en < 40.
        if (dst.getProtocol() < 40 && windowId == 0 && slot >= 36) {
            return OutboundResult.drop(false);
        }
        // Antes de 1.1.0 (protocolo < 113) el Brewing Stand solo tiene 4 slots (Nukkit-Retro
        // InventoryType.java:15: 1 INPUT + 3 POTION): el slot 4 (Blaze Powder fuel de Nukkit-MOT,
        // BrewingInventory.java:26-31) se sale del GUI del cliente y lo crashea -> se suprime.
        if (dst.getProtocol() < LegacyProtocol.CANONICAL_NUKKIT_PROTOCOL
                && state != null
                && state.getContainerWindowType(windowId) == BREWING_STAND_WINDOW_TYPE
                && slot >= 4) {
            return OutboundResult.drop(false);
        }
        LegacyStream.LegacySlot item = LegacyContentMapper.mapSlotOutbound(in.readSlot(LegacyProtocol.PROTOCOL_113), dst, false);
        int selectSlot = in.remaining() > 0 ? in.readByte() : 0;

        LegacyStream out = LegacyStream.writer(48);
        out.writeByte(legacyId & 0xFF);
        out.writeByte(windowId);
        if (dst.isBefore90()) {
            out.writeShortBE(slot);
            out.writeShortBE(hotbar);
        } else {
            out.writeVarInt(slot);
            out.writeVarInt(hotbar);
        }
        out.writeSlot(dst, item);
        if (dst.getProtocol() >= 92) {
            out.writeByte(selectSlot);
        }
        return OutboundResult.forward(out.toByteArray());
    }

    private static OutboundResult translateContainerSetDataOutbound(byte[] payload, LegacyProtocol dst, LegacySessionState state) {
        int legacyId = PacketIdMapper.toLegacy(dst, ProtocolInfo_v113.CONTAINER_SET_DATA_PACKET & 0xFF);
        if (legacyId == PacketIdMapper.UNMAPPED) {
            return OutboundResult.drop(false);
        }
        // Antes de 1.1.0 (protocolo < 113) el Brewing Stand solo conoce la propiedad 0 (BREW_TIME):
        // Nukkit-Retro BlockEntityBrewingStand.java:190-192 solo envia property=0, y las propiedades
        // de fuel 1 (FUEL_AMOUNT) y 2 (FUEL_TOTAL) de Nukkit-MOT (BlockEntityBrewingStand.java:352-368
        // sendFuel, Multiversion-014 ContainerSetDataPacket.php:46-48) son de 1.1+ y crashean al
        // cliente pre-1.1 al indexar fuera del arreglo de datos de la ventana. El FURNACE (tipo 2)
        // conserva sus propiedades 0 y 1 (Nukkit-Retro BlockEntityFurnace.java:264-274).
        if (dst.getProtocol() < LegacyProtocol.CANONICAL_NUKKIT_PROTOCOL && state != null && payload.length >= 2) {
            try {
                LegacyStream peek = LegacyStream.reader(payload);
                int windowId = peek.readByte();
                int property = peek.readVarInt();
                if (state.getContainerWindowType(windowId) == BREWING_STAND_WINDOW_TYPE
                        && (property == 1 || property == 2)) {
                    return OutboundResult.drop(false);
                }
            } catch (RuntimeException ignored) {
                // Payload truncado: continuar con la traduccion normal
            }
        }
        if (!dst.isBefore90()) {
            byte[] passthrough = new byte[1 + payload.length];
            passthrough[0] = (byte) (legacyId & 0xFF);
            System.arraycopy(payload, 0, passthrough, 1, payload.length);
            return OutboundResult.forward(passthrough);
        }
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(8);
        out.writeByte(legacyId & 0xFF);
        out.writeByte(in.readByte());
        out.writeShortBE(in.readVarInt());
        out.writeShortBE(in.readVarInt());
        return OutboundResult.forward(out.toByteArray());
    }

    private static OutboundResult translateContainerSetContentOutboundResult(byte[] payload, LegacyProtocol dst, LegacySessionState state) {
        int legacyId = PacketIdMapper.toLegacy(dst, ProtocolInfo_v113.CONTAINER_SET_CONTENT_PACKET & 0xFF);
        if (legacyId == PacketIdMapper.UNMAPPED) {
            return OutboundResult.drop(false);
        }
        LegacyStream in = LegacyStream.reader(payload);
        int windowId = in.readUnsignedVarInt();
        if ((dst.isBefore110() && windowId == 119) || windowId == 124 || windowId >= 122) {
            return OutboundResult.drop(false);
        }
        // Nukkit-MOT v113 (ContainerSetContentPacket_v113.encode) escribe el eid con
        // putEntityUniqueId -> putVarLong zigzag tras el commit 98a0c7f: el hex de regresion
        // LEGACY_113_CONTAINER_SET_CONTENT_HEX paso de "000B0000" a "00160000" (eid 11 -> 0x16
        // zigzag). readEntityUniqueId decodifica el valor real, que re-expone el wire 110..112 y
        // mantiene el offset exacto de count/slots/hotbar en todas las familias.
        long eid = in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        int count = in.readUnsignedVarInt();
        boolean isCreative = (windowId == SPECIAL_CREATIVE_WINDOW);

        List<LegacyStream.LegacySlot> mappedSlots = new ArrayList<>(count);
        for (int i = 0; i < count && in.remaining() > 0; i++) {
            try {
                LegacyStream.LegacySlot rawSlot = in.readSlot(LegacyProtocol.PROTOCOL_113);
                LegacyStream.LegacySlot mapped = LegacyContentMapper.mapSlotOutbound(rawSlot, dst, isCreative);
                if (isCreative) {
                    if (mapped != null && mapped.id() > 0) {
                        mappedSlots.add(mapped);
                    }
                } else {
                    mappedSlots.add(mapped == null ? LegacyStream.LegacySlot.AIR : mapped);
                }
            } catch (RuntimeException malformed) {
                if (isCreative) {
                    break;
                }
                throw malformed;
            }
        }
        // Creativo 0.14.x (< 80): FILTRADO DINAMICO de la lista v113 de Nukkit-MOT. mapSlotOutbound
        // (creativeMode=true) conserva los bloques/items/spawn eggs validos en 0.14.x en el orden
        // upstream (incluye items custom con NBT saneado y libros encantados con encantamientos
        // <= 24) y elimina los de 0.15.0+ (Lead, Name Tag, Fire Charge, Carrot on a Stick, Horse
        // Armors, Mutton, Saddle, barcas de madera, puertas 427..431, Tipped Arrows, Observer,
        // pistones y Spawn Eggs de mobs 0.15+: Horse/Donkey/Mule/Stray/Husk/etc.) que crashean la
        // pestana creativa del cliente 0.14. Referencias: Nukkit-Retro ProtocolInfo.java:115-119
        // (todo 0.14.x = pool creativo 60), creativeitems60.json, Multiversion-014 creative_items/81.
        // Nukkit-MOT envia 45 slots (36 + 9 vacios) en PlayerInventory: 0.14.x los necesita COMPLETOS
        // (Nukkit-Retro PlayerInventory.java:392-420 "PE is stupid and shows 9 less slots than you send
        // it"; VeoZax BaseInventory.php:327-359 anade 9 airs), mientras que 0.15.x solo soporta 36 en
        // windowId=0 (recorte historico intacto para 80..89).
        if (windowId == 0 && !dst.isBefore80() && dst.isBefore90() && mappedSlots.size() > 36) {
            mappedSlots = new ArrayList<>(mappedSlots.subList(0, 36));
        }
        // 0.11-0.13 (< 40): el inventario de jugador tiene 36 slots; Nukkit-MOT v113 puede
        // enviar 45 y el cliente de era indexa fuera de rango. 0.14.x (41-70) SI requiere los
        // 45 (36 + 9 de armadura: "PE is stupid and shows 9 less slots than you send it",
        // Nukkit-Retro PlayerInventory.java:392-420) -> el guard se mantiene en < 40.
        if (windowId == 0 && dst.getProtocol() < 40 && mappedSlots.size() > 36) {
            mappedSlots = new ArrayList<>(mappedSlots.subList(0, 36));
        }

        // Antes de 1.1.0 (protocolo < 113) el Brewing Stand solo tiene 4 slots (Nukkit-Retro
        // InventoryType.java:15: 1 INPUT + 3 POTION). Nukkit-MOT envia 5 (el slot 4 es Blaze Powder
        // fuel, BrewingInventory.java:26-31): recortar a 4 evita escribir el indice 4 fuera del
        // GUI del cliente 0.14-1.0.x y crashearlo (el SetSlot de fuel se suprime en su propio traductor).
        if (dst.getProtocol() < LegacyProtocol.CANONICAL_NUKKIT_PROTOCOL
                && state != null
                && state.getContainerWindowType(windowId) == BREWING_STAND_WINDOW_TYPE
                && mappedSlots.size() > 4) {
            mappedSlots = new ArrayList<>(mappedSlots.subList(0, 4));
        }

        int hotbarCount = in.remaining() > 0 ? Math.min(36, in.readUnsignedVarInt()) : 0;
        int[] hotbar = new int[hotbarCount];
        for (int i = 0; i < hotbarCount && in.remaining() > 0; i++) {
            hotbar[i] = in.readVarInt();
        }

        LegacyStream out = LegacyStream.writer(64 + mappedSlots.size() * 12);
        out.writeByte(legacyId & 0xFF);
        if (!dst.isBefore110()) {
            out.writeUnsignedVarInt(windowId);
            out.writeEntityUniqueId(dst, eid);
        } else {
            out.writeByte(windowId);
        }
        if (dst.isBefore90()) {
            out.writeShortBE(mappedSlots.size());
        } else {
            out.writeUnsignedVarInt(mappedSlots.size());
        }
        for (LegacyStream.LegacySlot slot : mappedSlots) {
            out.writeSlot(dst, slot);
        }
        if (dst.isBefore90()) {
            out.writeShortBE(hotbarCount);
            for (int h : hotbar) {
                out.writeIntBE(h);
            }
        } else {
            out.writeUnsignedVarInt(hotbarCount);
            for (int h : hotbar) {
                out.writeVarInt(h);
            }
        }
        return OutboundResult.forward(out.toByteArray());
    }

    private static byte[] translateCraftingDataOutbound(byte[] payload, LegacyProtocol dst) {
        // 0.12/0.13 usan el mismo layout que bedwarsa (PocketMine 1.5):
        // int32 count, [int32 type, int32 size, data]..., byte cleanRecipes.
        // Antes se devolvia solo int32(0) SIN el byte cleanRecipes: el cliente 0.12
        // leia fuera del paquete y crasheaba al abrir inventario/mesa de crafteo.
        LegacyStream in = LegacyStream.reader(payload);
        int count = in.readUnsignedVarInt();

        record EncodedRecipe(int type, byte[] data) {
        }
        List<EncodedRecipe> validRecipes = new ArrayList<>(Math.min(count, 2048));

        for (int i = 0; i < count && in.remaining() > 0; i++) {
            int recipeType = in.readVarInt();
            if (recipeType < 0) {
                continue;
            }

            LegacyStream entry = LegacyStream.writer(64);
            boolean unsupported = false;
            switch (recipeType) {
                case 0 -> { // ENTRY_SHAPELESS
                    int ingCount = in.readUnsignedVarInt();
                    if (dst.isBefore90()) {
                        entry.writeIntBE(ingCount);
                    } else {
                        entry.writeUnsignedVarInt(ingCount);
                    }
                    for (int j = 0; j < ingCount && in.remaining() > 0; j++) {
                        LegacyStream.LegacySlot raw = in.readSlot(LegacyProtocol.PROTOCOL_113);
                        LegacyStream.LegacySlot mapped = LegacyContentMapper.mapSlotOutbound(raw, dst, false);
                        if (raw.id() != 0 && (mapped == null || mapped.id() <= 0)) {
                            unsupported = true;
                        }
                        entry.writeSlot(dst, mapped);
                    }
                    int resCount = in.remaining() > 0 ? in.readUnsignedVarInt() : 0;
                    boolean legacySingleResult = dst.getProtocol() < 40;
                    if (dst.isBefore90()) {
                        entry.writeIntBE(legacySingleResult ? 1 : resCount);
                    } else {
                        entry.writeUnsignedVarInt(resCount);
                    }
                    for (int j = 0; j < resCount && in.remaining() > 0; j++) {
                        LegacyStream.LegacySlot raw = in.readSlot(LegacyProtocol.PROTOCOL_113);
                        LegacyStream.LegacySlot mapped = LegacyContentMapper.mapSlotOutbound(raw, dst, false);
                        if (raw.id() != 0 && (mapped == null || mapped.id() <= 0)) {
                            unsupported = true;
                        }
                        if (!legacySingleResult || j == 0) {
                            entry.writeSlot(dst, mapped);
                        }
                    }
                    entry.writeUUID(dst, in.remaining() >= 16 ? in.readUUID() : new UUID(0L, 0L));
                }
                case 1 -> { // ENTRY_SHAPED
                    int width = in.readVarInt();
                    int height = in.readVarInt();
                    if (dst.isBefore90()) {
                        entry.writeIntBE(width);
                        entry.writeIntBE(height);
                    } else {
                        entry.writeVarInt(width);
                        entry.writeVarInt(height);
                    }
                    int gridSize = Math.max(0, width) * Math.max(0, height);
                    for (int j = 0; j < gridSize && in.remaining() > 0; j++) {
                        LegacyStream.LegacySlot raw = in.readSlot(LegacyProtocol.PROTOCOL_113);
                        LegacyStream.LegacySlot mapped = LegacyContentMapper.mapSlotOutbound(raw, dst, false);
                        if (raw.id() != 0 && (mapped == null || mapped.id() <= 0)) {
                            unsupported = true;
                        }
                        entry.writeSlot(dst, mapped);
                    }
                    int resCount = in.remaining() > 0 ? in.readUnsignedVarInt() : 0;
                    boolean legacySingleResult = dst.getProtocol() < 40;
                    if (dst.isBefore90()) {
                        entry.writeIntBE(legacySingleResult ? 1 : resCount);
                    } else {
                        entry.writeUnsignedVarInt(resCount);
                    }
                    for (int j = 0; j < resCount && in.remaining() > 0; j++) {
                        LegacyStream.LegacySlot raw = in.readSlot(LegacyProtocol.PROTOCOL_113);
                        LegacyStream.LegacySlot mapped = LegacyContentMapper.mapSlotOutbound(raw, dst, false);
                        if (raw.id() != 0 && (mapped == null || mapped.id() <= 0)) {
                            unsupported = true;
                        }
                        if (!legacySingleResult || j == 0) {
                            entry.writeSlot(dst, mapped);
                        }
                    }
                    entry.writeUUID(dst, in.remaining() >= 16 ? in.readUUID() : new UUID(0L, 0L));
                }
                case 2 -> { // ENTRY_FURNACE
                    int inputId = in.readVarInt();
                    LegacyStream.LegacySlot rawRes = in.readSlot(LegacyProtocol.PROTOCOL_113);
                    LegacyStream.LegacySlot mappedRes = LegacyContentMapper.mapSlotOutbound(rawRes, dst, false);
                    if (inputId <= 0 || inputId > 460 || (rawRes.id() != 0 && (mappedRes == null || mappedRes.id() <= 0))) {
                        unsupported = true;
                    }
                    if (dst.isBefore90()) {
                        entry.writeIntBE(inputId);
                    } else {
                        entry.writeVarInt(inputId);
                    }
                    entry.writeSlot(dst, mappedRes);
                }
                case 3 -> { // ENTRY_FURNACE_DATA
                    int inputId = in.readVarInt();
                    int inputDamage = in.readVarInt();
                    LegacyStream.LegacySlot rawRes = in.readSlot(LegacyProtocol.PROTOCOL_113);
                    LegacyStream.LegacySlot mappedRes = LegacyContentMapper.mapSlotOutbound(rawRes, dst, false);
                    if (inputId <= 0 || inputId > 460 || (rawRes.id() != 0 && (mappedRes == null || mappedRes.id() <= 0))) {
                        unsupported = true;
                    }
                    if (dst.isBefore90()) {
                        entry.writeIntBE(((inputId & 0xFFFF) << 16) | (inputDamage & 0xFFFF));
                    } else {
                        entry.writeVarInt(inputId);
                        entry.writeVarInt(inputDamage);
                    }
                    entry.writeSlot(dst, mappedRes);
                }
                case 4 -> {
                    if (dst.getProtocol() < 40) {
                        // 0.12/0.13 solo conocen tipos 0..4 y el 4 es enchant-list, no UUID.
                        in.position(in.position() + in.remaining());
                        unsupported = true;
                    } else {
                        entry.writeUUID(dst, in.remaining() >= 16 ? in.readUUID() : new UUID(0L, 0L));
                    }
                }
                default -> {
                    in.position(in.position() + in.remaining());
                    unsupported = true;
                }
            }

            if (!unsupported) {
                validRecipes.add(new EncodedRecipe(recipeType, entry.toByteArray()));
            }
        }

        boolean cleanRecipes = in.remaining() > 0 && in.readBoolean();
        LegacyStream out = LegacyStream.writer(Math.max(64, payload.length));
        if (dst.isBefore90()) {
            out.writeIntBE(validRecipes.size());
        } else {
            out.writeUnsignedVarInt(validRecipes.size());
        }
        for (EncodedRecipe er : validRecipes) {
            if (dst.isBefore90()) {
                out.writeIntBE(er.type());
                out.writeIntBE(er.data().length);
            } else {
                out.writeVarInt(er.type());
            }
            out.writeBytes(er.data());
        }
        out.writeBoolean(cleanRecipes);
        return out.toByteArray();
    }

    private static byte[] translateAdventureSettingsOutbound(byte[] payload, LegacyProtocol dst) {
        if (!dst.isBefore90()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        int flags = in.readUnsignedVarInt();
        int cmdPerm = in.readUnsignedVarInt();
        // Layout de era 0.13-0.15, identico para 41-70 y 80-84 (payload = 3 x intBE:
        // flags, userPermission, globalPermission - Multiversion-014 legacy/p84/AdventureSettingsPacket.php:44-49
        // con pack("N") BE; Nukkit-Retro AdventureSettingsPacket.encode:107-110 con Binary.writeInt BE):
        //   0x01 world_immutable, 0x02 no_pvp, 0x04 no_pvm, 0x08 no_pve,
        //   0x40 auto_jump, 0x80 can_switch_between_walking_and_flying, 0x100 noclip.
        // MySoft nombra estos bits PRE_V_0_15_0_* pero los aplica a TODO < 90 (Player.syncAbilities:1873-1888)
        // y Neko-OLD -servidor de era con CURRENT_PROTOCOL=v0_15_10 y solo 81-84 aceptados
        // (ProtocolInfo.java:26-31)- usa estos mismos bits para 0.15 (AdventureSettings.update:79-103).
        // El layout moderno (AUTO_JUMP=0x20/ALLOW_FLIGHT=0x40/NO_CLIP=0x80) llega con los VarInts
        // de 0.16+ (>= 90), que aqui es passthrough intacto.
        //
        // Convencion de era: no_pvp|no_pvm|no_pve SIEMPRE activos ("Remove hit markers client-side",
        // Neko-OLD AdventureSettings.update:81-83; Multiversion-014 Player.syncAbilities:1014-1016
        // para todo < 90). El cliente 0.15 predice el golpe localmente (flash rojo + mHurtTime que
        // decae por tick) aunque el nucleo 113 rechace el ataque en silencio (victima creativa:
        // InteractProcessor_v113.handleAttack:115-118 retorna antes de target.attack sin difundir
        // nada). Estos bits desactivan esa prediccion local y dejan el feedback de dano 100%
        // impulsado por los broadcasts del servidor (EntityEvent HURT_ANIMATION), igualando el
        // comportamiento ya verificado de 41-70 y 113 (el cliente 1.x bloquea hurtEffects locales
        // con mAbilities.mInvulnerable, mcpe100-src Player.cpp:1375-1382).
        int mappedFlags = 0x02 | 0x04 | 0x08; // no_pvp | no_pvm | no_pve: base fija de era (< 90)
        if ((flags & 0x01) != 0) {
            mappedFlags |= 0x01; // v113 WORLD_IMMUTABLE -> world_immutable
        }
        if ((flags & 0x02) != 0) {
            mappedFlags |= 0x04; // v113 NO_PVM -> no_pvm (ya cubierto por la base fija)
        }
        if ((flags & 0x04) != 0) {
            mappedFlags |= 0x08; // v113 NO_MVP -> no_pve (ya cubierto por la base fija)
        }
        if ((flags & 0x20) != 0) {
            mappedFlags |= 0x40; // v113 AUTO_JUMP -> auto_jump de era pre-varint
        }
        if ((flags & 0x40) != 0) {
            mappedFlags |= 0x80; // v113 ALLOW_FLIGHT -> can_switch_between_walking_and_flying
        }
        if ((flags & 0x80) != 0) {
            mappedFlags |= 0x100; // v113 NO_CLIP -> noclip
        }
        // v113 SHOW_NAME_TAGS (0x10), WORLD_BUILDER (0x100), FLYING (0x200) y MUTED (0x400) no
        // tienen bit equivalente en 0.13-0.15 y se descartan (la tabla de era termina en 0x100 noclip,
        // Neko-OLD AdventureSettings.update:67-78). entityUniqueId es campo 1.2+ (>= 130) y no existe
        // en el alambre < 90.
        LegacyStream out = LegacyStream.writer(12);
        out.writeIntBE(mappedFlags);
        out.writeIntBE(Math.min(2, cmdPerm));
        out.writeIntBE(2); // PERMISSION_HOST (Neko-OLD update:107-108 manda userPermission=0x2/globalPermission=0x2)
        return out.toByteArray();
    }

    /**
     * Traduce un BlockEntityDataPacket entrante (edicion de letreros, cofres con NBT custom, etc.)
     * desde el protocolo legado hacia el canonico v113 de Nukkit-MOT.
     * <p>
     * Wire legado verificado con PocketMine-MP de la era commit a commit:
     * 0.14.3/0.15.x (41-84) usan 3xInt big-endian + NBT LittleEndian clasico
     * (Player.php:2820-2821 lee NBT::LITTLE_ENDIAN sin flag network; Binary::readInt = unpack("N")
     * = BE), 0.16 (90-91) usa VarInt(x)+Byte(y)+VarInt(z) + NBT network (Player.php:2832-2833 con
     * network=true: getString=getByte len, getInt=Binary::readVarInt) y 92-112 comparte el layout
     * VarInt/UnsignedVarInt/VarInt + NBT network de v113.
     * <p>
     * Sin este case, el switch inbound reenviaba el payload crudo: el lector v113
     * (Player.java:6497-6505 decodifica BlockVector3 con VarInt/UnsignedVarInt/VarInt y el NBT con
     * NBTIO.read(..., LITTLE_ENDIAN, network=true)) consumia los IntBE del 0.14/0.15 como VarInts
     * inservibles -> coordenadas invalidas -> getBlockEntity(pos)=null y el texto del letrero
     * jamas llegaba a BlockEntitySign.updateCompoundTag (Text1-Text4), aunque el texto escrito
     * por jugadores 1.1+ (que si genera 0x38 canonico) funcionaba. Espejo exacto del outbound
     * translateBlockEntityDataOutbound: solo coords + transcodificacion NBT, sin tocar el contenido.
     */
    private static byte[] translateBlockEntityDataInbound(byte[] payload, LegacyProtocol src) {
        LegacyStream in = LegacyStream.reader(payload);
        int[] bp;
        byte[] rawNbt;
        byte[] canonicalNbt;
        try {
            if (src.getProtocol() == 27) {
                bp = new int[]{in.readIntBE(), in.readByte(), in.readIntBE()};
            } else {
                bp = in.readBlockPosition(src);
            }
            rawNbt = in.readRemaining();
            canonicalNbt = LegacyNbtConverter.transcodeBlockEntityNbtToCanonical(rawNbt, src);
        } catch (RuntimeException malformed) {
            // NBT truncado/corrupto (IndexOutOfBoundsException, tipo desconocido, depth): dropear
            // el paquete en vez de propagar la excepcion al pipeline; un cliente legado maliciosa o
            // desincronizada no debe tumbar el lote completo de sub-paquetes validos.
            return new byte[0];
        }
        if (canonicalNbt == null || canonicalNbt.length == 0) {
            // Sin NBT valido no hay nada que el servidor pueda aplicar: suprimir evita ecos corruptos.
            return new byte[0];
        }
        LegacyStream out = LegacyStream.writer(16 + canonicalNbt.length);
        out.writeBlockPosition(LegacyProtocol.PROTOCOL_113, bp[0], bp[1], bp[2]);
        out.writeBytes(canonicalNbt);
        return out.toByteArray();
    }

    private static OutboundResult translateBlockEntityDataOutbound(byte[] payload, LegacyProtocol dst) {
        int legacyId = PacketIdMapper.toLegacy(dst, ProtocolInfo_v113.BLOCK_ENTITY_DATA_PACKET & 0xFF);
        if (legacyId == PacketIdMapper.UNMAPPED) {
            return OutboundResult.drop(false);
        }
        LegacyStream in = LegacyStream.reader(payload);
        int[] bp = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);
        byte[] rawNbt = in.readRemaining();
        byte[] convertedNbt = LegacyNbtConverter.convertSingleBlockEntity(rawNbt, dst);
        if (convertedNbt == null || convertedNbt.length == 0) {
            return OutboundResult.drop(false);
        }

        LegacyStream out = LegacyStream.writer(16 + convertedNbt.length);
        out.writeByte(legacyId & 0xFF);
        if (dst.getProtocol() == 27) {
            // 0.11.0: x int32, y int8, z int32 (Nukkit-MOT-Retro BlockEntityDataPacket).
            out.writeIntBE(bp[0]);
            out.writeByte(bp[1]);
            out.writeIntBE(bp[2]);
        } else {
            // 0.12.x-0.14.x: tres int32 (pre90); 0.15+ usa block coords VarInt.
            out.writeBlockPosition(dst, bp[0], bp[1], bp[2]);
        }
        out.writeBytes(convertedNbt);
        return OutboundResult.forward(out.toByteArray());
    }

    private static byte[] translateSetDifficultyOutbound(byte[] payload, LegacyProtocol dst) {
        if (!dst.isBefore90()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(4);
        out.writeIntBE(in.readUnsignedVarInt());
        return out.toByteArray();
    }

    private static byte[] translateChangeDimensionOutbound(byte[] payload, LegacyProtocol dst) {
        LegacyStream in = LegacyStream.reader(payload);
        int dimension = in.readVarInt();
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        boolean respawn = in.remaining() > 0 && in.readBoolean();
        int safeDim = clampDimension(dimension, dst);

        LegacyStream out = LegacyStream.writer(20);
        if (dst.isBefore80()) {
            // 0.11-0.13: byte(dimension) + byte(respawn?0:1), SIN Vector3.
            if (dst.getProtocol() < 40) {
                out.writeByte(safeDim);
                out.writeByte(respawn ? 0 : 1);
                return out.toByteArray();
            }
            // 0.14.x (41-70): ChangeDimensionPacket::read de la era (libminecraftpe014.so 0x00437038)
            // lee byte(dimension) + Vector3(int32 x3) + byte(flag): el layout SIEMPRE lleva los
            // 12 bytes de posicion. Sin ellos el BitStream quedaba desalineado y el siguiente
            // paquete del batch se leia con bytes del actual (crash/estado corrupto al cambiar
            // de dimension). El byte final es el flag de la era: 0 mantiene el layout byte a
            // byte con main (writeBoolean(respawn)).
            out.writeByte(safeDim);
            out.writeVector3(dst, pos[0], pos[1], pos[2]);
            out.writeBoolean(respawn);
            return out.toByteArray();
        }
        if (dst.isBefore90()) {
            // 0.15.x: comportamiento historico de MySoft (sin Vector3).
            out.writeByte(safeDim);
            out.writeBoolean(respawn);
            return out.toByteArray();
        }
        out.writeVarInt(safeDim);
        out.writeVector3(dst, pos[0], pos[1], pos[2]);
        out.writeBoolean(respawn);
        return out.toByteArray();
    }

    private static int clampDimension(int dimension, LegacyProtocol dst) {
        if (dst.getProtocol() < 100) {
            return dimension & 0x01; // MySoft getClientFriendlyDimension (< 100): solo Overworld (0) y Nether (1)
        }
        return (dimension < 0 || dimension > 2) ? 0 : dimension;
    }

    private static byte[] translateGameRulesChangedOutbound(byte[] payload, LegacyProtocol dst) {
        if (dst.isBefore90()) {
            return new byte[0];
        }
        LegacyStream in = LegacyStream.reader(payload);
        int count = in.remaining() > 0 ? in.readUnsignedVarInt() : 0;
        return filterEncodedGameRules(in, count, dst);
    }

    private static byte[] filterEncodedGameRules(LegacyStream in, int count, LegacyProtocol dst) {
        LegacyStream entries = LegacyStream.writer(128);
        int kept = 0;
        for (int i = 0; i < count && in.remaining() > 0; i++) {
            String name = in.readString(LegacyProtocol.PROTOCOL_113);
            int type = in.readUnsignedVarInt();
            boolean supported = isGameRuleSupported(name, dst);
            switch (type) {
                case 1 -> {
                    boolean val = in.readBoolean();
                    if (supported) {
                        kept++;
                        entries.writeString(dst, name);
                        entries.writeUnsignedVarInt(1);
                        entries.writeBoolean(val);
                    }
                }
                case 2 -> {
                    int val = in.readUnsignedVarInt();
                    if (supported) {
                        kept++;
                        entries.writeString(dst, name);
                        entries.writeUnsignedVarInt(2);
                        entries.writeUnsignedVarInt(val);
                    }
                }
                case 3 -> {
                    float val = in.readFloatLE();
                    if (supported) {
                        kept++;
                        entries.writeString(dst, name);
                        entries.writeUnsignedVarInt(3);
                        entries.writeFloatLE(val);
                    }
                }
                default -> {
                }
            }
        }
        LegacyStream out = LegacyStream.writer(entries.toByteArray().length + 4);
        out.writeUnsignedVarInt(kept);
        out.writeBytes(entries.toByteArray());
        return out.toByteArray();
    }

    private static boolean isGameRuleSupported(String name, LegacyProtocol dst) {
        if (name == null || name.isEmpty() || dst.isBefore90()) {
            return false;
        }
        String key = name.toLowerCase(Locale.ROOT);
        return switch (key) {
            case "dodaylightcycle", "doentitydrops", "dofiretick", "domobloot", "domobspawning",
                    "dotiledrops", "doweathercycle", "drowningdamage", "falldamage", "firedamage",
                    "keepinventory", "mobgriefing", "naturalregeneration", "pvp",
                    "showdeathmessages", "tntexplodes" -> true;
            case "commandblockoutput", "sendcommandfeedback" -> dst.getProtocol() >= 105;
            case "maxcommandchainlength", "randomtickspeed" -> !dst.isBefore110();
            default -> false;
        };
    }

    private static byte[] translateSetPlayerGameTypeOutbound(byte[] payload, LegacyProtocol dst) {
        if (!dst.isBefore90()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(4);
        out.writeIntBE(in.readVarInt());
        return out.toByteArray();
    }

    /**
     * Traduce la estructura del PlayerListPacket v113 hacia el formato legado (&lt; 110).
     * Las skins viajan SIN tocar (Nukkit-MOT las gestiona de forma nativa): skinId y bytes
     * RGBA se copian tal cual del nucleo; solo cambia la serializacion (shortBE para &lt; 90,
     * bytearray para 90-109). Sin restauracion de skins cacheadas, sin reescalado.
     */
    private static byte[] translatePlayerListOutbound(byte[] payload, LegacyProtocol dst) {
        if (!dst.isBefore110()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        int type = in.readByte();
        int count = in.readUnsignedVarInt();

        LegacyStream out = LegacyStream.writer(payload.length + 16);
        out.writeByte(type);
        if (dst.isBefore90()) {
            out.writeIntBE(count);
        } else {
            out.writeUnsignedVarInt(count);
        }
        for (int i = 0; i < count && in.remaining() >= 16; i++) {
            UUID uuid = in.readUUID();
            out.writeUUID(dst, uuid);
            if (type == 0) {
                long eid = in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
                String name = in.readString(LegacyProtocol.PROTOCOL_113);
                String skinId = in.readString(LegacyProtocol.PROTOCOL_113);
                byte[] rawSkin = in.readByteArray(LegacyProtocol.PROTOCOL_113);
                if (in.remaining() > 0) {
                    in.readString(LegacyProtocol.PROTOCOL_113);
                }
                if (in.remaining() > 0) {
                    in.readString(LegacyProtocol.PROTOCOL_113);
                }
                if (in.remaining() > 0) {
                    in.readString(LegacyProtocol.PROTOCOL_113);
                }

                out.writeEntityUniqueId(dst, eid);
                out.writeString(dst, name);
                boolean slim = skinId != null
                        && (skinId.toLowerCase(java.util.Locale.ROOT).contains("slim")
                        || skinId.toLowerCase(java.util.Locale.ROOT).contains("alex"));
                if (dst.getProtocol() <= 34) {
                    // 0.12.x (Nukkit-MOT-Retro PlayerListPacket.encode): bool slim +
                    // shortBE longitud + bytes de skin (no Base64).
                    out.writeBoolean(slim);
                    out.writeShortBE(rawSkin.length);
                    out.writeBytes(rawSkin);
                } else {
                    // 0.13.x/0.14.x: modelo de skin + byteArray (shortBE).
                    out.writeString(dst, skinId);
                    out.writeShortBE(rawSkin.length);
                    out.writeBytes(rawSkin);
                }
            }
        }
        return out.toByteArray();
    }

    private static byte[] translateSpawnExperienceOrbOutbound(byte[] payload, LegacyProtocol dst) {
        if (!dst.isBefore90()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(16);
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        int amount = in.readVarInt();
        out.writeVector3(dst, pos[0], pos[1], pos[2]);
        out.writeIntBE(amount);
        return out.toByteArray();
    }

    private static OutboundResult translateMapItemDataOutbound(byte[] payload, LegacyProtocol dst) {
        int legacyId = PacketIdMapper.toLegacy(dst, ProtocolInfo_v113.CLIENTBOUND_MAP_ITEM_DATA_PACKET & 0xFF);
        if (legacyId == PacketIdMapper.UNMAPPED) {
            return OutboundResult.drop(false);
        }
        // 113 (nativo) no se traduce: LegacyPipelineHandler.java:94-97 excluye esas sesiones antes
        // de llegar aqui; se garantiza reenvio byte-identico si el metodo se invocara con 113.
        if (dst == LegacyProtocol.PROTOCOL_113) {
            LegacyStream out = LegacyStream.writer(payload.length + 1);
            out.writeByte(ProtocolInfo_v113.CLIENTBOUND_MAP_ITEM_DATA_PACKET & 0xFF);
            out.writeBytes(payload);
            return OutboundResult.forward(out.toByteArray());
        }
        boolean before90 = dst.isBefore90();
        /*
         * Entrada v113 = Nukkit-MOT ClientboundMapItemDataPacket.encode() rama legacy (protocol < 2168),
         * bytecode verificado del jar MOT-SNAPSHOT: putVarLong(mapId) zigzag + uVarInt(update);
         * dimensionId SOLO con protocol >= 137 (bc 770-788): EN 113 NO EXISTE EN EL WIRE;
         * si update&0x08: uVarInt n + n x putEntityUniqueId(VarLong zigzag);
         * si update&0x0E: putByte(scale) (bc 876-891);
         * si update&0x04: uVarInt trackedN + {LInt type + BlockVector3(VarInt,uVarInt,VarInt)|EntityUniqueId}
         *       + uVarInt decN + {icono byte, rotacion byte, x byte, z byte, putString, uVarInt color.getRGB()};
         * si update&0x02: putVarInt w,h,x,z (zigzag) + colores uVarInt toABGR(image.getRGB) hasta el fin
         *       del paquete: el count SOLO se escribe con protocol >= 137 (bc 1156-1181/1247-1267), EN 113 NO EXISTE.
         *
         * Salida 41-70 (familia V0_14, cliente 0.14.x REAL): ingenieria inversa de libminecraftpe.so
         * MCPE 0.14.3, ClientboundMapItemDataPacket::write @ 0x0045A861 / read @ 0x0047468D:
         * - mapId LongBE; updateType IntBE CON bit 0x08 (lista de ids de mapas, rama write 0x0045A960 /
         *   read 0x00474750). MySoft lo creia inexistente <90, pero el binario de la era lo define y usa
         *   (ctor parcial 0x0048C13D con la cadena hasParentMap()).
         * - lista de ids: [1 byte numMapIds = 1 + padres] y SOLO si numMapIds*8 > 15 (quirk cmp #0xF,
         *   bls @ 0x0045A986) los ids[1..] como LongBE; ids[0] es el mapId que ya viajo en la cabecera.
         * - escala solo si updateType & 6 (un packet solo-de-ids NO lleva escala).
         * - decoraciones: uint32 BE count + {halfword BE de 2 bytes (img&0xF)<<4 | rot&0xF (empaquetado
         *   0x0045AB02, lectura simetrica UBFX 0x0047490C), x int8, y int8, uint16 BE len + label UTF-8}
         *   SIN color por decoracion (MapDecoration de la era no tiene color, 0x00612119).
         * - textura: IntBE w,h,offsetX,offsetY + width*height x uint32 ARGB little-endian EN BRUTO
         *   (WriteBits directo sobre el vector sin swap: pixel 0xFF7FB238 -> bytes 38 b2 7f ff).
         *
         * Salida 80-84 (MySoft ClientboundMapItemDataPacket.php):
         * - mapId LongBE (NetworkBinaryStream.php:1084-1090 putEntityUniqueId <90 = LongBE);
         *       type IntBE sin bit 0x08 (bloque eids inexistente <90, MySoft L183-187/L210-217);
         *       escala solo si (0x02|0x04) (MySoft L105-112: <140 excluye 0x08);
         *       decoraciones IntBE count + {IntBE weird (icono<<4|rot&0xF) (L256), x byte, z byte,
         *       ShortString label (L264 + NetworkBinaryStream L102-105), LInt ARGB (L269)};
         *       textura IntBE w,h,x,z (L280-284) + LInt ABGR por color (L296) SIN count (L287-289).
         *       LInt(ABGR) = bytes R,G,B,A = RGBA crudo de Multiversion-014 legacy p84 L67-76.
         * - 90-112: mapId VarLong; type uVarInt (bit 0x08 valido con eids); escala solo si (0x02|0x04);
         *       decoraciones uVarInt count + {VarInt weird (L254), x byte, z byte, String, LInt ARGB};
         *       textura VarInt w,h,x,z + uVarInt ABGR por color SIN count.
         */
        boolean before80 = dst.isBefore80(); // 41-70: familia V0_14 (0.14.0-0.14.3), formato del binario de era
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(payload.length + 16);
        out.writeByte(legacyId & 0xFF);
        long mapId = in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        if (before90) {
            out.writeLongBE(mapId);
        } else {
            out.writeEntityUniqueId(dst, mapId);
        }
        int update = in.readUnsignedVarInt();
        // dimensionId y count de colores NO existen en el wire v113: MOT encode() solo los escribe
        // con protocol >= 137 (bytecode 770-788 y 1156-1181/1247-1267). Para 113 el layout real es:
        // mapId VarLong | uVarInt update | [eids si 0x08] | [scale si update&0x0E] | [0x04] | [0x02: w,h,x,z + colores].
        // 41-70: el 0.14.3 real SI soporta el bit 0x08 (lista de ids); 80-84 lo descarta como antes.
        int legacyUpdate = before90 && !before80 ? (update & ~0x08) : update;
        if (before90) {
            out.writeIntBE(legacyUpdate);
        } else {
            out.writeUnsignedVarInt(legacyUpdate);
        }
        if ((update & 0x08) != 0) {
            int eidCount = in.readUnsignedVarInt();
            if (before80) {
                // 0.14.3 (41-70): lista de ids de la era (colecciones de mapas). Formato del binario:
                // [1 byte numMapIds = 1 + padres] y solo si numMapIds >= 2 (quirk 0x0045A986: el bucle
                // empieza en el elemento 1) los ids[1..] como LongBE — ids[0] = el mapId de la cabecera,
                // que no se reenvia. El v113 lista la coleccion completa de mapas (Nukkit-MOT ItemMap
                // mete el propio mapId en eids), asi que se excluyen las entradas iguales al mapId para
                // que el byte cuente 1 + padres reales; el read() del cliente valida que numMapIds
                // quepa en el vector de ids (0x0047468D), por eso se acota a 0xFF.
                long[] parents = new long[Math.min(eidCount, 0xFE)];
                int parentCount = 0;
                for (int i = 0; i < eidCount && in.remaining() > 0; i++) {
                    long eid = in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
                    if (eid != mapId && parentCount < parents.length) {
                        parents[parentCount++] = eid;
                    }
                }
                out.writeByte(1 + parentCount); // numMapIds cuenta TAMBIEN el mapId de la cabecera
                for (int i = 0; i < parentCount; i++) {
                    out.writeLongBE(parents[i]);
                }
            } else if (!before90) {
                out.writeUnsignedVarInt(eidCount);
                for (int i = 0; i < eidCount && in.remaining() > 0; i++) {
                    long eid = in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
                    out.writeEntityUniqueId(dst, eid);
                }
            } else {
                // 80-84: el bloque no existe en 0.15.x (MySoft L210-217); solo se avanza la entrada.
                for (int i = 0; i < eidCount && in.remaining() > 0; i++) {
                    in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
                }
            }
        }
        if ((update & (0x08 | 0x02 | 0x04)) != 0) {
            int scale = in.readByte();
            if ((legacyUpdate & (0x02 | 0x04)) != 0) {
                out.writeByte(scale);
            }
        }
        if ((update & 0x04) != 0) {
            // trackedEntities del 113: inexistente en 41-134 (MySoft L229-241: solo >=135) -> descartar
            int trackedCount = in.readUnsignedVarInt();
            for (int i = 0; i < trackedCount && in.remaining() > 0; i++) {
                int type = in.readIntLE();
                if (type == 1) { // TYPE_BLOCK: putBlockVector3 = VarInt x + uVarInt y + VarInt z (zigzag)
                    in.readVarInt();
                    in.readUnsignedVarInt();
                    in.readVarInt();
                } else {
                    in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
                }
            }
            int decCount = in.readUnsignedVarInt();
            if (before90) {
                out.writeIntBE(decCount);
            } else {
                out.writeUnsignedVarInt(decCount);
            }
            for (int i = 0; i < decCount && in.remaining() > 0; i++) {
                int icon = in.readByte();
                int rotation = in.readByte();
                int xOffset = in.readByte();
                int zOffset = in.readByte();
                String label = in.readString(LegacyProtocol.PROTOCOL_113);
                int argb = in.readUnsignedVarInt();
                if (before80) {
                    // 0.14.3: halfword BE de 2 bytes ((img&0xF)<<4)|(rot&0xF), empaquetado 0x0045AB02,
                    // lectura simetrica UBFX 0x0047490C — NO el IntBE de 4 bytes de MySoft 0.15.x.
                    out.writeShortBE(((icon & 0xF) << 4) | (rotation & 0xF));
                } else if (before90) {
                    out.writeIntBE((icon << 4) | (rotation & 0x0F));
                } else {
                    out.writeVarInt((icon << 4) | (rotation & 0x0F));
                }
                out.writeByte(xOffset);
                out.writeByte(zOffset);
                out.writeString(dst, label); // LegacyStream: <90 ShortBE len, >=90 uVarInt len
                if (!before80) {
                    // 80-84/90-112: color por decoracion (LInt ARGB, MySoft L269). 0.14.3 no lo tiene:
                    // MapDecoration de la era = {img, rot, x, y, label} unicamente (0x00612119).
                    out.writeIntLE(argb);
                }
            }
        }
        if ((update & 0x02) != 0 && in.remaining() > 0) {
            int w = in.readVarInt();
            int h = in.readVarInt();
            int xOff = in.readVarInt();
            int yOff = in.readVarInt();
            if (before90) {
                out.writeIntBE(w);
                out.writeIntBE(h);
                out.writeIntBE(xOff);
                out.writeIntBE(yOff);
            } else {
                out.writeVarInt(w);
                out.writeVarInt(h);
                out.writeVarInt(xOff);
                out.writeVarInt(yOff);
            }
            // Sin count en el wire v113 (MOT solo lo escribe con protocol >= 137): tras los offsets,
            // el resto del payload ES el arreglo de colores (w*h uVarInt toABGR). El cliente 0.14.3
            // (ClientboundMapItemDataPacket::read @ 0x005681a0) NO lee un count: dimensiona el
            // vector a w*h y hace ReadBits(w*h*32) sobre el batch. Si el arreglo trae menos de
            // w*h colores el cliente consume bytes del sub-paquete siguiente (desincroniza el batch
            // y crashea); si trae de mas, sobran bytes que tambien rompen el siguiente sub-paquete.
            // Por eso se emite EXACTAMENTE w*h colores: se rellena con 0 y se recorta el exceso.
            long expectedLong = (long) w * (long) h;
            int expectedColors = (expectedLong > 0 && expectedLong <= 128L * 128L) ? (int) expectedLong : -1;
            int writtenColors = 0;
            while (in.remaining() > 0) {
                int color = in.readUnsignedVarInt(); // ABGR (Nukkit-MOT Utils.toABGR)
                if (expectedColors > 0 && writtenColors >= expectedColors) {
                    continue; // exceso: consumir sin emitir para no desalinear el batch 0.14
                }
                if (before80) {
                    // 0.14.3: LInt ABGR en bruto, IDENTICO al 0.15.x (Multiversion-014 legacy p84
                    // L67-76: "LInt(ABGR) = bytes R,G,B,A = RGBA crudo"). MapInstance::updateTexture
                    // (libminecraftpe.so 0x00442C44-0x00442C70) copia el uint32 guardado TAL CUAL al
                    // buffer de textura y el tablero de fondo usa el alpha en el byte mas significativo
                    // (((i>>7)+i & 1)+2) << 0x1B, 0x00442C52-0x00442C64), o sea un volcado en orden de
                    // bytes [R,G,B,A]: el int del wire debe llevar R en el byte MENOS significativo
                    // (ABGR). Una reconversion a ARGB hacia que arena se viera celeste y el mar
                    // naranja (R y B intercambiados en pantalla).
                    out.writeIntLE(color);
                } else if (before90) {
                    out.writeIntLE(color); // LInt ABGR = bytes R,G,B,A
                } else {
                    out.writeUnsignedVarInt(color);
                }
                writtenColors++;
            }
            if (expectedColors > 0) {
                while (writtenColors < expectedColors) {
                    if (before90) {
                        out.writeIntLE(0);
                    } else {
                        out.writeUnsignedVarInt(0);
                    }
                    writtenColors++;
                }
            }
        }
        return OutboundResult.forward(out.toByteArray());
    }

    private static byte[] translateChunkRadiusUpdatedOutbound(byte[] payload, LegacyProtocol dst) {
        if (!dst.isBefore90()) {
            return payload;
        }
        LegacyStream in = LegacyStream.reader(payload);
        LegacyStream out = LegacyStream.writer(4);
        out.writeIntBE(in.readVarInt());
        return out.toByteArray();
    }

    private static String extractDisplayName(byte[] connectionPayload) {
        try {
            if (connectionPayload == null || connectionPayload.length == 0) {
                return "Jugador";
            }
            String candidateJson;
            if (connectionPayload[0] == '{') {
                candidateJson = new String(connectionPayload, StandardCharsets.UTF_8);
            } else {
                LegacyStream stream = LegacyStream.reader(connectionPayload);
                int chainJsonLen = stream.readIntLE();
                if (chainJsonLen > 0 && chainJsonLen <= stream.remaining()) {
                    candidateJson = new String(stream.readBytes(chainJsonLen), StandardCharsets.UTF_8);
                } else {
                    candidateJson = new String(connectionPayload, StandardCharsets.UTF_8);
                }
            }

            String direct = extractDisplayNameFromJson(candidateJson);
            if (direct != null) {
                return direct;
            }

            int idx = 0;
            while (idx < candidateJson.length()) {
                int q1 = candidateJson.indexOf('"', idx);
                if (q1 < 0) {
                    break;
                }
                int q2 = candidateJson.indexOf('"', q1 + 1);
                if (q2 < 0) {
                    break;
                }
                String token = candidateJson.substring(q1 + 1, q2);
                int dot1 = token.indexOf('.');
                if (dot1 > 0) {
                    int dot2 = token.indexOf('.', dot1 + 1);
                    if (dot2 > dot1 + 1) {
                        String payloadPart = token.substring(dot1 + 1, dot2);
                        String decoded = decodeJwtSegment(payloadPart);
                        if (decoded != null) {
                            String found = extractDisplayNameFromJson(decoded);
                            if (found != null) {
                                return found;
                            }
                        }
                    }
                }
                idx = q2 + 1;
            }
        } catch (Exception ignored) {
        }
        return "Jugador";
    }

    private static String decodeJwtSegment(String b64) {
        try {
            byte[] raw = java.util.Base64.getUrlDecoder().decode(b64);
            return new String(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            try {
                byte[] raw = java.util.Base64.getDecoder().decode(b64);
                return new String(raw, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
    }

    private static LoginSniffResult tryNormalizePre80Login(byte[] rawPacket, int minAllowed, int maxAllowed) {
        LegacyStream in = LegacyStream.reader(rawPacket, 1, rawPacket.length - 1);
        String username = in.readString(LegacyProtocol.PROTOCOL_41);
        if (in.remaining() < 4) {
            return null;
        }
        int proto = in.readIntBE();
        if (in.remaining() >= 4) {
            int proto2 = in.readIntBE();
            if (proto == 0 && proto2 != 0) {
                proto = proto2;
            }
        }
        if (proto >= 80 || proto < minAllowed || proto > maxAllowed) {
            return null;
        }
        LegacyProtocol source = LegacyProtocol.resolve(proto);
        long clientId;
        UUID clientUuid;
        String serverAddress;
        String skinName;
        byte[] rawSkin;
        boolean slim;

        if (source.isV09Family()) {
            // 0.9.x-0.10.x (NostalgiaCore LoginPacket): username + protocol1 + protocol2 +
            // [int32 clientId] + [loginData string]. La era no envia skin ni UUID.
            clientId = in.remaining() >= 4 ? (in.readIntBE() & 0xFFFFFFFFL) : 0L;
            clientUuid = UUID.nameUUIDFromBytes(("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8));
            serverAddress = "127.0.0.1:19132";
            slim = false;
            skinName = "Standard_Custom";
            rawSkin = new byte[0];
            if (in.remaining() >= 2) {
                try {
                    in.readString(source); // loginData (no usado por el servidor)
                } catch (RuntimeException ignored) {
                    // loginData truncado: continuar con skin por defecto
                }
            }
        } else if (source.getProtocol() < 28) {
            // 0.11.0: [int32 clientId] + [byte slim] + [shortBE len + skin]. Sin UUID,
            // direccion de servidor ni identityPublicKey (LoginPacket de Nukkit-MOT-Retro).
            clientId = in.remaining() >= 4 ? (in.readIntBE() & 0xFFFFFFFFL) : 0L;
            clientUuid = UUID.nameUUIDFromBytes(("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8));
            serverAddress = "127.0.0.1:19132";
            slim = in.remaining() > 0 && in.readByte() > 0;
            skinName = slim ? "Standard_CustomSlim" : "Standard_Custom";
            rawSkin = readPre80SkinBytes(in);
        } else if (source.isBefore0130()) {
            // 0.12.0-0.12.3: [int64 clientId] + UUID(BE) + serverAddress + clientSecret +
            // [byte slim] + [shortBE len + skin].
            clientId = in.remaining() >= 8 ? in.readLongBE() : 0L;
            clientUuid = in.remaining() >= 16
                    ? in.readUUID(LegacyProtocol.PROTOCOL_41)
                    : UUID.nameUUIDFromBytes(("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8));
            serverAddress = in.remaining() >= 2 ? in.readString(LegacyProtocol.PROTOCOL_41) : "127.0.0.1:19132";
            if (in.remaining() >= 2) {
                in.readString(LegacyProtocol.PROTOCOL_41); // clientSecret
            }
            slim = in.remaining() > 0 && in.readByte() > 0;
            skinName = slim ? "Standard_CustomSlim" : "Standard_Custom";
            rawSkin = readPre80SkinBytes(in);
        } else {
            // 0.13.0-0.14.3: [int64 clientId] + UUID(BE) + serverAddress + clientSecret +
            // modelo de skin (string) + skin.
            clientId = in.remaining() >= 8 ? in.readLongBE() : 0L;
            clientUuid = in.remaining() >= 16
                    ? in.readUUID(LegacyProtocol.PROTOCOL_41)
                    : UUID.nameUUIDFromBytes(("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8));
            serverAddress = in.remaining() >= 2 ? in.readString(LegacyProtocol.PROTOCOL_41) : "127.0.0.1:19132";
            if (in.remaining() >= 2) {
                in.readString(LegacyProtocol.PROTOCOL_41); // clientSecret (sin uso en v113)
            }
            skinName = in.remaining() >= 2 ? in.readString(LegacyProtocol.PROTOCOL_41) : "Standard_Custom";
            slim = skinName != null && (skinName.toLowerCase(java.util.Locale.ROOT).contains("slim")
                    || skinName.toLowerCase(java.util.Locale.ROOT).contains("alex"));
            rawSkin = readPre80SkinBytes(in);
        }
        // La skin del cliente legado se copia byte a byte al JWT de login v113: sin
        // reescalado ni alteracion de bytes (Nukkit-MOT gestiona las skins nativamente).
        String safeUsername = (username == null || username.isBlank()) ? "Jugador" : username;
        String safeSkinId = (skinName == null || skinName.isBlank()) ? "Standard_Custom" : skinName;
        if (rawSkin == null || rawSkin.length == 0) {
            // Skin transparente 64x32 valida para clientes de era (Nukkit valida el tamano).
            rawSkin = new byte[64 * 32 * 4];
        }

        StringBuilder chainPayload = new StringBuilder(192);
        chainPayload.append("{\"extraData\":{\"displayName\":");
        appendJsonStringLiteral(chainPayload, safeUsername);
        chainPayload.append(",\"identity\":");
        appendJsonStringLiteral(chainPayload, clientUuid.toString());
        // "identityPublicKey" en el nodo raiz es obligatorio para Nukkit-MOT:
        // ChainValidationResult.createLegacyClaims (ChainValidationResult.java:70) lo lee con
        // childAsType y lanza IllegalStateException("identityPublicKey node is missing") si falta;
        // ClientChainData lo envuelve en IllegalArgumentException("Invalid JWT") (ClientChainData.java:428-430),
        // LoginChainVerifier lo reporta como failure y Player expulsa con disconnectionScreen.invalidName
        // (Player.java:10008-10012) aunque LoginPacket.decodeChainData (leniente) ya extrajo el displayName
        // que se muestra al desconectar (Player.java:7766). Vacio es seguro: solo se parsea como clave EC en
        // el cifrado de red (protocolo >= v1_7_0 = 291, Player.isEnableNetworkEncryption) o en el binding
        // NetherNet, rutas que nunca corren en sesiones RakNet canonizadas a P113.
        chainPayload.append(",\"XUID\":\"\"},\"identityPublicKey\":\"\"}");
        String chainJwt = buildUnpaddedBase64Jwt(chainPayload.toString());
        byte[] chainWrapper = ("{\"chain\":[\"" + chainJwt + "\"]}").getBytes(StandardCharsets.UTF_8);

        String skinB64 = java.util.Base64.getEncoder().encodeToString(rawSkin);
        StringBuilder skinPayload = new StringBuilder(skinB64.length() + 192);
        skinPayload.append("{\"ClientRandomId\":").append(clientId)
                .append(",\"ServerAddress\":");
        appendJsonStringLiteral(skinPayload, serverAddress == null ? "127.0.0.1:19132" : serverAddress);
        skinPayload.append(",\"GameVersion\":");
        appendJsonStringLiteral(skinPayload, source.getMcVersion());
        skinPayload.append(",\"SkinId\":");
        appendJsonStringLiteral(skinPayload, safeSkinId);
        skinPayload.append(",\"SkinData\":\"").append(skinB64).append("\"}");
        byte[] skinJwt = buildUnpaddedBase64Jwt(skinPayload.toString()).getBytes(StandardCharsets.UTF_8);

        LegacyStream conn = LegacyStream.writer(chainWrapper.length + skinJwt.length + 12);
        conn.writeIntLE(chainWrapper.length);
        conn.writeBytes(chainWrapper);
        conn.writeIntLE(skinJwt.length);
        conn.writeBytes(skinJwt);
        byte[] connectionPayload = conn.toByteArray();

        LegacyStream out = LegacyStream.writer(connectionPayload.length + 16);
        out.writeByte(ProtocolInfo_v113.LOGIN_PACKET & 0xFF);
        out.writeIntBE(LegacyProtocol.CANONICAL_NUKKIT_PROTOCOL);
        out.writeByte(0); // gameEdition
        out.writeByteArray(LegacyProtocol.PROTOCOL_113, connectionPayload);
        return new LoginSniffResult(proto, safeUsername, out.toByteArray(), clientId, rawSkin, slim);
    }

    private static byte[] readPre80SkinBytes(LegacyStream in) {
        int rem = in.remaining();
        if (rem <= 0) {
            return new byte[0];
        }
        if (rem == 8192 || rem == 16384) {
            return in.readBytes(rem);
        }
        if (rem >= 2) {
            int len = in.readShortBE() & 0xFFFF;
            if (len <= in.remaining()) {
                return in.readBytes(len);
            }
            return in.readRemaining();
        }
        return in.readRemaining();
    }

    private static boolean canReadPre80SlotAfterInt(LegacyStream in) {
        int rem = in.remaining();
        if (rem < 6) {
            return false;
        }
        int pos = in.position();
        try {
            int candidateSlot = in.readIntBE();
            if (candidateSlot < -1 || candidateSlot > 44) {
                return false;
            }
            int idAfter = (short) in.readShortBE();
            if (idAfter <= 0) {
                return rem == 6;
            }
            return rem >= 11 && idAfter <= 512;
        } finally {
            in.position(pos);
        }
    }

    private static String buildUnpaddedBase64Jwt(String jsonPayload) {
        String header = "{\"alg\":\"none\"}"; // 14 bytes (14 % 3 == 2 -> añadir 1 espacio = 15B)
        byte[] paddedHeader = (header + " ").getBytes(StandardCharsets.UTF_8);
        StringBuilder paddedJson = new StringBuilder(jsonPayload);
        int mod = paddedJson.toString().getBytes(StandardCharsets.UTF_8).length % 3;
        if (mod != 0) {
            for (int i = 0; i < 3 - mod; i++) {
                paddedJson.append(' ');
            }
        }
        java.util.Base64.Encoder enc = java.util.Base64.getEncoder().withoutPadding();
        return enc.encodeToString(paddedHeader) + "."
                + enc.encodeToString(paddedJson.toString().getBytes(StandardCharsets.UTF_8)) + ".AA";
    }

    private static void appendJsonStringLiteral(StringBuilder sb, String value) {
        sb.append('"');
        if (value != null) {
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\b' -> sb.append("\\b");
                    case '\f' -> sb.append("\\f");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        // Escapar <, >, ?, ~ y >= 0x80 para evitar '+' '/' '=' al codificar Base64/Base64URL
                        if (c < 0x20 || c >= 0x7F || c == '<' || c == '>' || c == '?' || c == '~') {
                            sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
        }
        sb.append('"');
    }

    private static String extractDisplayNameFromJson(String json) {
        int marker = json.indexOf("\"displayName\"");
        if (marker < 0) {
            return null;
        }
        int colon = json.indexOf(':', marker);
        if (colon < 0) {
            return null;
        }
        int q1 = json.indexOf('"', colon + 1);
        int q2 = json.indexOf('"', q1 + 1);
        if (q1 >= 0 && q2 > q1) {
            return json.substring(q1 + 1, q2);
        }
        return null;
    }
}
