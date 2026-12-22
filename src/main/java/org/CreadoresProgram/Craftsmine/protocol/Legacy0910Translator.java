package org.CreadoresProgram.Craftsmine.protocol;

import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;

import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry.LegacySessionState;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator.InboundResult;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator.OutboundResult;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.zip.Deflater;

/**
 * Puente de protocolo para MCPE 0.9.x-0.10.x (protocolos 17/18/20).
 *
 * <p>Referencia wire: NostalgiaCore 0.9.5 (src/network/protocol/ProtocolInfo.php,
 * CURRENT_PROTOCOL = 18) y su rama 0.10.5 (protocolo 20). Rasgos de la era frente a 0.11+:
 * <ul>
 *   <li>No existe BatchPacket: cada paquete viaja como un frame RakNet independiente.</li>
 *   <li>El LoginPacket (0x82) lleva username + protocol1 + protocol2 + clientId int32 + loginData.</li>
 *   <li>Los eids de entidad son int32BE (no VarLong) y las rotaciones viajan como bytes.</li>
 *   <li>Los slots son shortBE(itemId) + byte(count) + shortBE(meta), sin NBT.</li>
 *   <li>La metadata usa tipos de ancho fijo little-endian (short/int/float LE).</li>
 *   <li>El FullChunkData (0xBA) es un blob zlib con X/Z int32LE, columnas de 128 bloques,
 *       heightmap de 256 bytes y 1024 bytes de color de bioma.</li>
 * </ul>
 */
public final class Legacy0910Translator {

    private static final int TEXT_TYPE_CHAT = 1;
    private static final int TEXT_TYPE_SYSTEM = 6;

    private static final int DATA_TYPE_BYTE = 0;
    private static final int DATA_TYPE_SHORT = 1;
    private static final int DATA_TYPE_INT = 2;
    private static final int DATA_TYPE_FLOAT = 3;
    private static final int DATA_TYPE_STRING = 4;
    private static final int DATA_TYPE_SLOT = 5;
    private static final int DATA_TYPE_POS = 6;

    private static final int COLUMN_BLOCK_BYTES = 16 * 16 * 128;
    private static final int COLUMN_NIBBLE_BYTES = COLUMN_BLOCK_BYTES / 2;

    private Legacy0910Translator() {
    }

    /** Estado minimo de handshake 0.9/0.10 (ClientConnect 0x09 -> ServerHandshake 0x10). */
    public static byte[] buildServerHandshake(byte[] clientConnectPayload, int serverPort) {
        long session = 0L;
        if (clientConnectPayload != null && clientConnectPayload.length >= 16) {
            session = readLongBE(clientConnectPayload, 9);
        }
        LegacyStream out = LegacyStream.writer(64);
        out.writeByte(0x10);
        out.writeBytes(new byte[]{0x04, 0x3f, 0x57, (byte) 0xfe}); // cookie fija de la era
        out.writeByte(0xcd); // security flags
        out.writeShortBE(serverPort & 0xFFFF);
        // putDataArray: cada entrada lleva un prefijo triad BE de longitud + bytes.
        writeDataArrayEntry(out, new byte[]{(byte) 0xf5, (byte) 0xff, (byte) 0xff, (byte) 0xf5});
        for (int i = 0; i < 9; i++) {
            writeDataArrayEntry(out, new byte[]{(byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff});
        }
        out.writeShortBE(0);
        out.writeLongBE(session);
        out.writeLongBE(0x0000000004440ba9L);
        return out.toByteArray();
    }


    private static void writeDataArrayEntry(LegacyStream out, byte[] data) {
        int len = data.length;
        out.writeByte((len >>> 16) & 0xFF);
        out.writeByte((len >>> 8) & 0xFF);
        out.writeByte(len & 0xFF);
        out.writeBytes(data);
    }

    /**
     * Traduce un paquete del cliente 0.9/0.10 a un paquete canonico v113.
     * Devuelve {@code null} si el paquete debe descartarse.
     */
    public static InboundResult translateInbound(byte[] rawPacket, LegacyProtocol source, LegacySessionState state) {
        if (rawPacket == null || rawPacket.length < 1) {
            return InboundResult.drop();
        }
        int pid = rawPacket[0] & 0xFF;
        LegacyStream in = LegacyStream.reader(rawPacket, 1, rawPacket.length - 1);
        try {
            return switch (pid) {
                case 0x00 -> InboundResult.drop(); // Ping (RakNet ya responde)
                case 0x03 -> InboundResult.drop(); // Pong
                case 0x09, 0x10, 0x13, 0x84, 0x83 -> InboundResult.drop(); // handshake/status gestionados por el pipeline
                case 0x85 -> translateMessageInbound(in, state);
                case 0x8F -> InboundResult.drop(); // TakeItemEntity no lo envia el cliente
                case 0x95 -> translateMovePlayerInbound(in, source, state);
                case 0x97 -> translateRemoveBlockInbound(in);
                case 0x9E -> translateRequestChunkInbound(in);
                case 0xA0 -> translateMobEquipmentInbound(in);
                case 0xA1 -> translateMobArmorInbound(in);
                case 0xA2 -> translateInteractInbound(in);
                case 0xA3 -> translateUseItemInbound(in, source);
                case 0xA4 -> translatePlayerActionInbound(in, state);
                case 0xAC -> translateAnimateInbound(in);
                case 0xAD -> translateRespawnInbound(in, state);
                case 0xAF -> translateDropItemInbound(in);
                case 0xB1 -> translateContainerCloseInbound(in, state);
                case 0xB2 -> translateContainerSetSlotInbound(in);
                case 0xB6 -> translateChatInbound(in, state);
                case 0xB7 -> translateAdventureSettingsInbound(in);
                case 0xB8 -> translateBlockEntityDataInbound(in, source);
                case 0xB9 -> translatePlayerInputInbound(in);
                default -> InboundResult.drop();
            };
        } catch (RuntimeException malformed) {
            return InboundResult.drop();
        }
    }

    /** Traduce un paquete canonico v113 a la era 0.9/0.10. */
    public static OutboundResult translateOutbound(byte[] v113Packet, LegacyProtocol target, LegacySessionState state) {
        if (v113Packet == null || v113Packet.length < 1) {
            return OutboundResult.drop(false);
        }
        int id = v113Packet[0] & 0xFF;
        LegacyStream in = LegacyStream.reader(v113Packet, 1, v113Packet.length - 1);
        try {
            byte[] translated = switch (id) {
                case 0x02 -> playStatus(in);
                case 0x05 -> disconnect(in);
                case 0x09 -> text(in);
                case 0x0A -> setTime(in);
                case 0x0B -> startGame(in, state);
                case 0x0C -> addPlayer(in, state);
                case 0x0D -> addEntity(in, target);
                case 0x0E -> removeEntity(in);
                case 0x0F -> addItemEntity(in, target);
                case 0x11 -> takeItemEntity(in);
                case 0x12 -> moveEntity(in);
                case 0x13 -> movePlayer(in, state);
                case 0x16 -> updateBlock(in, target);
                case 0x17 -> addPainting(in);
                case 0x18 -> explode(in);
                case 0x1A -> levelEvent(in, target);
                case 0x1B -> blockEvent(in);
                case 0x1C -> entityEvent(in);
                case 0x1F -> mobEquipment(in, target);
                case 0x20 -> mobArmor(in, target);
                case 0x27 -> setEntityData(in);
                case 0x28 -> setEntityMotion(in);
                case 0x29 -> setEntityLink(in);
                case 0x2A -> setHealth(in);
                case 0x2B -> setSpawnPosition(in);
                case 0x2C -> animate(in);
                case 0x2D -> respawn(in, state);
                case 0x30 -> containerOpen(in);
                case 0x31 -> containerClose(in, state);
                case 0x32 -> containerSetSlot(in, target);
                case 0x33 -> containerSetData(in);
                case 0x34 -> containerSetContent(in, target, state);
                case 0x37 -> adventureSettings(in);
                case 0x38 -> blockEntityData(in);
                case 0x3A -> chunk(in, target);
                default -> null;
            };
            if (translated == null || translated.length == 0) {
                return OutboundResult.drop(false);
            }
            return OutboundResult.forward(translated);
        } catch (RuntimeException malformed) {
            return OutboundResult.drop(false);
        }
    }

    // ---------------------------------------------------------------------
    // Inbound (cliente 0.9/0.10 -> v113)
    // ---------------------------------------------------------------------

    private static InboundResult translateMessageInbound(LegacyStream in, LegacySessionState state) {
        String source = readString09(in);
        String message = readString09(in);
        return InboundResult.forward(textV113(TEXT_TYPE_CHAT, source, message));
    }

    private static InboundResult translateChatInbound(LegacyStream in, LegacySessionState state) {
        String message = readString09(in);
        return InboundResult.forward(textV113(TEXT_TYPE_CHAT, state != null ? state.getUsername() : "", message));
    }

    private static byte[] textV113(int type, String source, String message) {
        LegacyStream out = LegacyStream.writer(32);
        out.writeByte(ProtocolInfo_v113.TEXT_PACKET & 0xFF);
        out.writeByte(type);
        out.writeString(LegacyProtocol.PROTOCOL_113, source == null ? "" : source);
        out.writeString(LegacyProtocol.PROTOCOL_113, message == null ? "" : message);
        return out.toByteArray();
    }

    private static InboundResult translateMovePlayerInbound(LegacyStream in, LegacyProtocol source, LegacySessionState state) {
        long eid = in.readIntBE() & 0xFFFFFFFFL;
        eid = normalizeInboundEid(eid, state);
        float x = in.readFloatBE();
        // Nukkit espera packet.y = pies + baseOffset(1.62); el cliente 0.10 envia pies.
        float y = in.readFloatBE() + 1.62f;
        float z = in.readFloatBE();
        float yaw = in.readFloatBE();
        float pitch = in.readFloatBE();
        float bodyYaw = in.readFloatBE();
        int teleport = in.remaining() > 0 ? in.readByte() : 0;

        LegacyStream out = LegacyStream.writer(64);
        out.writeByte(ProtocolInfo_v113.MOVE_PLAYER_PACKET & 0xFF);
        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, eid);
        out.writeFloatLE(x);
        out.writeFloatLE(y);
        out.writeFloatLE(z);
        out.writeFloatLE(pitch);
        out.writeFloatLE(yaw);
        out.writeFloatLE(bodyYaw);
        out.writeByte((teleport & 0x80) != 0 ? 1 : 0);
        // 0.9/0.10 no envian onGround; marcar suelo evita que Nukkit aplique
        // gravedad y devuelva un teleport de correccion cada tick.
        out.writeBoolean(true);
        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 0L);
        return InboundResult.forward(out.toByteArray());
    }

    private static InboundResult translateRemoveBlockInbound(LegacyStream in) {
        in.readIntBE(); // eid
        int x = in.readIntBE();
        int z = in.readIntBE();
        int y = in.readByte();
        LegacyStream out = LegacyStream.writer(16);
        out.writeByte(ProtocolInfo_v113.REMOVE_BLOCK_PACKET & 0xFF);
        out.writeBlockPosition(LegacyProtocol.PROTOCOL_113, x, y, z);
        return InboundResult.forward(out.toByteArray());
    }

    private static InboundResult translateRequestChunkInbound(LegacyStream in) {
        in.readIntBE();
        in.readIntBE();
        LegacyStream out = LegacyStream.writer(8);
        out.writeByte(ProtocolInfo_v113.REQUEST_CHUNK_RADIUS_PACKET & 0xFF);
        out.writeVarInt(8);
        return InboundResult.forward(out.toByteArray());
    }

    private static InboundResult translateMobEquipmentInbound(LegacyStream in) {
        long eid = in.readIntBE() & 0xFFFFFFFFL;
        LegacyStream.LegacySlot slot = readSlot09(in);
        int hotbar = in.remaining() > 0 ? in.readByte() : 0;
        LegacyStream out = LegacyStream.writer(48);
        out.writeByte(ProtocolInfo_v113.MOB_EQUIPMENT_PACKET & 0xFF);
        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, eid);
        out.writeSlot(LegacyProtocol.PROTOCOL_113, slot);
        out.writeByte(hotbar);
        out.writeByte(hotbar);
        out.writeByte(0);
        return InboundResult.forward(out.toByteArray());
    }

    private static InboundResult translateMobArmorInbound(LegacyStream in) {
        long eid = in.readIntBE() & 0xFFFFFFFFL;
        int[] ids = new int[]{in.readByte(), in.readByte(), in.readByte(), in.readByte()};
        LegacyStream out = LegacyStream.writer(32);
        out.writeByte(ProtocolInfo_v113.MOB_ARMOR_EQUIPMENT_PACKET & 0xFF);
        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, eid);
        for (int id : ids) {
            out.writeSlot(LegacyProtocol.PROTOCOL_113,
                    id <= 0 ? LegacyStream.LegacySlot.AIR : new LegacyStream.LegacySlot(id, 0, 1, new byte[0], new String[0], new String[0]));
        }
        return InboundResult.forward(out.toByteArray());
    }

    private static InboundResult translateInteractInbound(LegacyStream in) {
        int action = in.readByte();
        in.readIntBE(); // eid del jugador
        long target = in.readIntBE() & 0xFFFFFFFFL;
        LegacyStream out = LegacyStream.writer(16);
        out.writeByte(ProtocolInfo_v113.INTERACT_PACKET & 0xFF);
        out.writeByte(action);
        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, target);
        return InboundResult.forward(out.toByteArray());
    }

    private static InboundResult translateUseItemInbound(LegacyStream in, LegacyProtocol source) {
        int x = in.readIntBE();
        int y = in.readIntBE();
        int z = in.readIntBE();
        int face = source.getProtocol() >= 20 ? (byte) in.readByte() : in.readIntBE();
        LegacyStream.LegacySlot slot = readSlot09(in);
        in.readIntBE(); // eid
        float fx = in.readFloatBE();
        float fy = in.readFloatBE();
        float fz = in.readFloatBE();
        float px = in.readFloatBE();
        float py = in.readFloatBE();
        float pz = in.readFloatBE();

        LegacyStream out = LegacyStream.writer(64);
        out.writeByte(ProtocolInfo_v113.USE_ITEM_PACKET & 0xFF);
        out.writeBlockPosition(LegacyProtocol.PROTOCOL_113, x, y, z);
        out.writeUnsignedVarInt(0);
        out.writeVarInt(face);
        out.writeFloatLE(fx);
        out.writeFloatLE(fy);
        out.writeFloatLE(fz);
        out.writeFloatLE(px);
        out.writeFloatLE(py);
        out.writeFloatLE(pz);
        out.writeByte(0);
        out.writeSlot(LegacyProtocol.PROTOCOL_113, slot);
        return InboundResult.forward(out.toByteArray());
    }

    private static InboundResult translatePlayerActionInbound(LegacyStream in, LegacySessionState state) {
        long eid = normalizeInboundEid(in.readIntBE() & 0xFFFFFFFFL, state);
        int action = in.readIntBE();
        int x = in.readIntBE();
        int y = in.readIntBE();
        int z = in.readIntBE();
        int face = in.readIntBE();
        LegacyStream out = LegacyStream.writer(48);
        out.writeByte(ProtocolInfo_v113.PLAYER_ACTION_PACKET & 0xFF);
        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, eid);
        out.writeVarInt(action);
        out.writeBlockPosition(LegacyProtocol.PROTOCOL_113, x, y, z);
        out.writeVarInt(face);
        return InboundResult.forward(out.toByteArray());
    }

    private static InboundResult translateAnimateInbound(LegacyStream in) {
        int action = in.readByte();
        long eid = in.readIntBE() & 0xFFFFFFFFL;
        LegacyStream out = LegacyStream.writer(24);
        out.writeByte(ProtocolInfo_v113.ANIMATE_PACKET & 0xFF);
        out.writeVarInt(action);
        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, eid);
        if ((action & 0x80) != 0) {
            out.writeFloatLE(in.remaining() >= 4 ? in.readFloatBE() : 0.0f);
        }
        return InboundResult.forward(out.toByteArray());
    }

    private static InboundResult translateRespawnInbound(LegacyStream in, LegacySessionState state) {
        long eid = state != null && state.getPlayerEntityId() > 0
                ? state.getPlayerEntityId()
                : (in.readIntBE() & 0xFFFFFFFFL);
        if (in.remaining() >= 12) {
            in.readFloatBE();
            in.readFloatBE();
            in.readFloatBE();
        }
        LegacyStream out = LegacyStream.writer(24);
        out.writeByte(ProtocolInfo_v113.PLAYER_ACTION_PACKET & 0xFF);
        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, eid);
        out.writeVarInt(7); // ACTION_RESPAWN
        out.writeBlockPosition(LegacyProtocol.PROTOCOL_113, 0, 0, 0);
        out.writeVarInt(0);
        return InboundResult.forward(out.toByteArray());
    }

    private static InboundResult translateDropItemInbound(LegacyStream in) {
        in.readIntBE(); // eid
        int type = in.readByte();
        LegacyStream.LegacySlot slot = readSlot09(in);
        LegacyStream out = LegacyStream.writer(32);
        out.writeByte(ProtocolInfo_v113.DROP_ITEM_PACKET & 0xFF);
        out.writeByte(type);
        out.writeSlot(LegacyProtocol.PROTOCOL_113, slot);
        return InboundResult.forward(out.toByteArray());
    }

    private static InboundResult translateContainerCloseInbound(LegacyStream in, LegacySessionState state) {
        int window = in.readByte();
        if (state != null) {
            state.removeContainerWindow(window);
        }
        LegacyStream out = LegacyStream.writer(4);
        out.writeByte(ProtocolInfo_v113.CONTAINER_CLOSE_PACKET & 0xFF);
        out.writeByte(window);
        return InboundResult.forward(out.toByteArray());
    }

    private static InboundResult translateContainerSetSlotInbound(LegacyStream in) {
        int window = in.readByte();
        int slot = in.readShortBE();
        LegacyStream.LegacySlot item = readSlot09(in);
        LegacyStream out = LegacyStream.writer(48);
        out.writeByte(ProtocolInfo_v113.CONTAINER_SET_SLOT_PACKET & 0xFF);
        out.writeByte(window);
        out.writeVarInt(slot);
        out.writeVarInt(0);
        out.writeSlot(LegacyProtocol.PROTOCOL_113, item);
        out.writeByte(0);
        return InboundResult.forward(out.toByteArray());
    }

    private static InboundResult translateBlockEntityDataInbound(LegacyStream in, LegacyProtocol source) {
        int x = in.readIntBE();
        int y = in.readByte();
        int z = in.readIntBE();
        byte[] canonicalNbt = LegacyNbtConverter.transcodeBlockEntityNbtToCanonical(in.readRemaining(), source);
        if (canonicalNbt == null) {
            return InboundResult.drop();
        }
        LegacyStream out = LegacyStream.writer(32 + canonicalNbt.length);
        out.writeByte(ProtocolInfo_v113.BLOCK_ENTITY_DATA_PACKET & 0xFF);
        out.writeBlockPosition(LegacyProtocol.PROTOCOL_113, x, y, z);
        out.writeBytes(canonicalNbt);
        return InboundResult.forward(out.toByteArray());
    }

    private static InboundResult translateAdventureSettingsInbound(LegacyStream in) {
        int flags = in.readIntBE();
        LegacyStream out = LegacyStream.writer(12);
        out.writeByte(ProtocolInfo_v113.ADVENTURE_SETTINGS_PACKET & 0xFF);
        out.writeUnsignedVarInt(flags);
        out.writeUnsignedVarInt(0);
        return InboundResult.forward(out.toByteArray());
    }

    private static InboundResult translatePlayerInputInbound(LegacyStream in) {
        float strafe = in.readFloatBE();
        float forward = in.readFloatBE();
        boolean jumping = in.remaining() > 0 && (in.readByte() & 0x04) != 0;
        boolean sneaking = in.remaining() > 0 && (in.readByte() & 0x04) != 0;
        LegacyStream out = LegacyStream.writer(16);
        out.writeByte(ProtocolInfo_v113.PLAYER_INPUT_PACKET & 0xFF);
        out.writeFloatLE(strafe);
        out.writeFloatLE(forward);
        out.writeBoolean(jumping);
        out.writeBoolean(sneaking);
        return InboundResult.forward(out.toByteArray());
    }

    // ---------------------------------------------------------------------
    // Outbound (v113 -> cliente 0.9/0.10)
    // ---------------------------------------------------------------------

    private static byte[] playStatus(LegacyStream in) {
        int status = in.readByte();
        LegacyStream out = LegacyStream.writer(8);
        out.writeByte(0x83);
        out.writeIntBE(status);
        return out.toByteArray();
    }

    private static byte[] disconnect(LegacyStream in) {
        boolean hide = in.readBoolean();
        String message = hide ? "" : in.readString(LegacyProtocol.PROTOCOL_113);
        LegacyStream out = LegacyStream.writer(64);
        out.writeByte(0x15);
        writeString09(out, message);
        return out.toByteArray();
    }

    private static byte[] text(LegacyStream in) {
        int type = in.readByte();
        String source;
        String message;
        switch (type) {
            case 1, 7, 8 -> {
                source = in.readString(LegacyProtocol.PROTOCOL_113);
                message = in.readString(LegacyProtocol.PROTOCOL_113);
            }
            case 2 -> {
                source = "";
                message = in.readString(LegacyProtocol.PROTOCOL_113);
                int count = in.remaining() > 0 ? in.readUnsignedVarInt() : 0;
                for (int i = 0; i < count && in.remaining() > 0; i++) {
                    in.readString(LegacyProtocol.PROTOCOL_113);
                }
            }
            case 3 -> {
                message = in.readString(LegacyProtocol.PROTOCOL_113);
                source = "";
                int count = in.remaining() > 0 ? in.readUnsignedVarInt() : 0;
                for (int i = 0; i < count && in.remaining() > 0; i++) {
                    in.readString(LegacyProtocol.PROTOCOL_113);
                }
            }
            default -> {
                source = "";
                message = in.remaining() > 0 ? in.readString(LegacyProtocol.PROTOCOL_113) : "";
            }
        }
        if (type == TEXT_TYPE_SYSTEM || type == 3 || type == 5) {
            source = "";
        }
        LegacyStream out = LegacyStream.writer(64);
        out.writeByte(0x85);
        writeString09(out, source == null ? "" : source);
        writeString09(out, message == null ? "" : message);
        return out.toByteArray();
    }

    private static byte[] setTime(LegacyStream in) {
        int time = in.readVarInt();
        LegacyStream out = LegacyStream.writer(8);
        out.writeByte(0x86);
        out.writeIntBE(time);
        out.writeByte(0x80);
        return out.toByteArray();
    }

    private static byte[] startGame(LegacyStream in, LegacySessionState state) {
        in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        if (state != null) {
            state.setPlayerEntityId(eid & 0xFFFFFFFFL);
        }
        int gamemode = in.readVarInt();
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        in.readFloatLE(); // pitch
        in.readFloatLE(); // yaw
        int seed = in.readVarInt();
        in.readVarInt(); // dimension
        int generator = in.readVarInt();
        in.readVarInt(); // world gamemode
        in.readVarInt(); // difficulty
        int[] spawn = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);

        LegacyStream out = LegacyStream.writer(64);
        out.writeByte(0x87);
        out.writeIntBE(seed);
        out.writeIntBE(generator);
        out.writeIntBE(gamemode);
        out.writeIntBE((int) eid);
        out.writeIntBE(spawn[0]);
        out.writeIntBE(spawn[1]);
        out.writeIntBE(spawn[2]);
        out.writeFloatBE(pos[0]);
        out.writeFloatBE(pos[1]);
        out.writeFloatBE(pos[2]);
        return out.toByteArray();
    }

    private static byte[] addPlayer(LegacyStream in, LegacySessionState state) {
        UUID uuid = in.readUUID(LegacyProtocol.PROTOCOL_113);
        String username = in.readString(LegacyProtocol.PROTOCOL_113);
        in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        in.readVector3(LegacyProtocol.PROTOCOL_113); // motion
        float pitch = in.readFloatLE();
        float yaw = in.readFloatLE();
        in.readFloatLE(); // headYaw
        LegacyStream.LegacySlot slot = LegacyContentMapper.mapSlotOutbound(in.readSlot(LegacyProtocol.PROTOCOL_113), LegacyProtocol.PROTOCOL_20, false);
        byte[] metadata = metadataOutbound(in);

        long clientId = state != null ? state.getClientId() : 0L;
        if (clientId == 0L && uuid != null) {
            clientId = uuid.getMostSignificantBits();
        }
        LegacyStream out = LegacyStream.writer(160);
        out.writeByte(0x89);
        out.writeLongBE(clientId);
        writeString09(out, username);
        out.writeIntBE((int) eid);
        out.writeFloatBE(pos[0]);
        out.writeFloatBE(pos[1]);
        out.writeFloatBE(pos[2]);
        out.writeByte((int) (yaw / (360.0f / 256.0f)) & 0xFF);
        out.writeByte((int) (pitch / (360.0f / 256.0f)) & 0xFF);
        out.writeShortBE(slot == null ? 0 : slot.id());
        out.writeShortBE(slot == null ? 0 : Math.max(0, slot.meta()));
        out.writeBytes(metadata);
        return out.toByteArray();
    }

    private static byte[] addEntity(LegacyStream in, LegacyProtocol target) {
        in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        int rawType = in.readUnsignedVarInt();
        int mappedType = LegacyContentMapper.mapEntityTypeOutbound(rawType, target);
        if (mappedType < 0) {
            return null;
        }
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        in.readVector3(LegacyProtocol.PROTOCOL_113);
        float pitch = in.readFloatLE();
        float yaw = in.readFloatLE();
        int attrCount = in.readUnsignedVarInt();
        for (int i = 0; i < attrCount && in.remaining() > 0; i++) {
            in.readString(LegacyProtocol.PROTOCOL_113);
            in.readFloatLE();
            in.readFloatLE();
            in.readFloatLE();
        }
        byte[] metadata = metadataOutbound(in);

        boolean mob = mappedType >= 10 && mappedType <= 99;
        LegacyStream out = LegacyStream.writer(128);
        out.writeByte(mob ? 0x88 : 0x8C);
        out.writeIntBE((int) eid);
        out.writeIntBE(mappedType);
        if (mob) {
            out.writeIntBE((int) Math.floor(pos[0]));
            out.writeIntBE((int) Math.floor(pos[1]));
            out.writeIntBE((int) Math.floor(pos[2]));
            out.writeByte((int) (yaw / (360.0f / 256.0f)) & 0xFF);
            out.writeByte((int) (pitch / (360.0f / 256.0f)) & 0xFF);
        } else {
            out.writeFloatBE(pos[0]);
            out.writeFloatBE(pos[1]);
            out.writeFloatBE(pos[2]);
            out.writeIntBE(0);
            return out.toByteArray();
        }
        out.writeBytes(metadata);
        return out.toByteArray();
    }

    private static byte[] removeEntity(LegacyStream in) {
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        LegacyStream out = LegacyStream.writer(8);
        out.writeByte(0x8D);
        out.writeIntBE((int) eid);
        return out.toByteArray();
    }

    private static byte[] addItemEntity(LegacyStream in, LegacyProtocol target) {
        in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        LegacyStream.LegacySlot slot = LegacyContentMapper.mapSlotOutbound(in.readSlot(LegacyProtocol.PROTOCOL_113), target, false);
        if (slot == null || slot.id() <= 0) {
            return null;
        }
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        float[] motion = in.readVector3(LegacyProtocol.PROTOCOL_113);
        LegacyStream out = LegacyStream.writer(40);
        out.writeByte(0x8E);
        out.writeIntBE((int) eid);
        writeSlot09(out, slot);
        out.writeFloatBE(pos[0]);
        out.writeFloatBE(pos[1]);
        out.writeFloatBE(pos[2]);
        out.writeByte((int) (Math.atan2(motion[2], motion[0]) * 180.0 / Math.PI) & 0xFF);
        out.writeByte((int) (Math.atan2(motion[1], Math.hypot(motion[0], motion[2])) * 180.0 / Math.PI) & 0xFF);
        out.writeByte(0);
        return out.toByteArray();
    }

    private static byte[] takeItemEntity(LegacyStream in) {
        long target = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        LegacyStream out = LegacyStream.writer(12);
        out.writeByte(0x8F);
        out.writeIntBE((int) target);
        out.writeIntBE((int) eid);
        return out.toByteArray();
    }

    private static byte[] moveEntity(LegacyStream in) {
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        int pitch = in.readByte();
        int yaw = in.readByte();
        int headYaw = in.remaining() > 0 ? in.readByte() : yaw;
        LegacyStream out = LegacyStream.writer(32);
        out.writeByte(0x93);
        out.writeIntBE((int) eid);
        out.writeFloatBE(pos[0]);
        out.writeFloatBE(pos[1]);
        out.writeFloatBE(pos[2]);
        out.writeFloatBE(((yaw & 0xFF) * 360.0f) / 256.0f);
        out.writeFloatBE(((pitch & 0xFF) * 360.0f) / 256.0f);
        return out.toByteArray();
    }

    private static byte[] movePlayer(LegacyStream in, LegacySessionState state) {
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        float pitch = in.readFloatLE();
        float yaw = in.readFloatLE();
        float headYaw = in.readFloatLE();
        int mode = in.readByte();
        boolean onGround = in.readBoolean();
        LegacyStream out = LegacyStream.writer(40);
        out.writeByte(0x95);
        out.writeIntBE((int) eid);
        out.writeFloatBE(pos[0]);
        out.writeFloatBE(pos[1]);
        out.writeFloatBE(pos[2]);
        out.writeFloatBE(yaw);
        out.writeFloatBE(pitch);
        out.writeFloatBE(headYaw);
        out.writeByte(mode == 1 || mode == 2 ? 0x80 : 0x00);
        return out.toByteArray();
    }

    private static byte[] updateBlock(LegacyStream in, LegacyProtocol target) {
        int[] bp = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);
        int rawId = in.readUnsignedVarInt();
        int aux = in.readUnsignedVarInt();
        int packed = LegacyContentMapper.mapBlockAndMeta(rawId, aux & 0x0F, target);
        LegacyStream out = LegacyStream.writer(16);
        out.writeByte(0x98);
        out.writeIntBE(bp[0]);
        out.writeIntBE(bp[2]);
        out.writeByte(bp[1]);
        out.writeByte((packed >>> 8) & 0xFF);
        out.writeByte(packed & 0x0F);
        return out.toByteArray();
    }

    private static byte[] addPainting(LegacyStream in) {
        in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        int[] bp = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);
        int direction = in.readVarInt();
        String title = in.readString(LegacyProtocol.PROTOCOL_113);
        LegacyStream out = LegacyStream.writer(64);
        out.writeByte(0x99);
        out.writeIntBE((int) eid);
        out.writeIntBE(bp[0]);
        out.writeIntBE(bp[1]);
        out.writeIntBE(bp[2]);
        out.writeIntBE(direction);
        writeString09(out, title);
        return out.toByteArray();
    }

    private static byte[] explode(LegacyStream in) {
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        float radius = in.readVarInt() / 32.0f;
        int count = in.readUnsignedVarInt();
        LegacyStream out = LegacyStream.writer(32 + count * 3);
        out.writeByte(0x9A);
        out.writeFloatBE(pos[0]);
        out.writeFloatBE(pos[1]);
        out.writeFloatBE(pos[2]);
        out.writeFloatBE(radius);
        out.writeIntBE(count);
        for (int i = 0; i < count && in.remaining() > 0; i++) {
            int[] off = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);
            out.writeByte(off[0]);
            out.writeByte(off[1]);
            out.writeByte(off[2]);
        }
        return out.toByteArray();
    }

    private static byte[] levelEvent(LegacyStream in, LegacyProtocol target) {
        int evid = in.readVarInt();
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        int data = in.readVarInt();
        if (evid == 2001) {
            int packed = LegacyContentMapper.mapBlockAndMeta(data & 0xFF, (data >> 8) & 0x0F, target);
            data = ((packed >>> 8) & 0xFF) | ((packed & 0x0F) << 8);
        }
        LegacyStream out = LegacyStream.writer(24);
        out.writeByte(0x9B);
        out.writeShortBE(evid);
        out.writeShortBE((int) pos[0]);
        out.writeShortBE((int) pos[1]);
        out.writeShortBE((int) pos[2]);
        out.writeIntBE(data);
        return out.toByteArray();
    }

    private static byte[] blockEvent(LegacyStream in) {
        int[] bp = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);
        int c1 = in.readVarInt();
        int c2 = in.readVarInt();
        LegacyStream out = LegacyStream.writer(24);
        out.writeByte(0x9C);
        out.writeIntBE(bp[0]);
        out.writeIntBE(bp[1]);
        out.writeIntBE(bp[2]);
        out.writeIntBE(c1);
        out.writeIntBE(c2);
        return out.toByteArray();
    }

    private static byte[] entityEvent(LegacyStream in) {
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        int event = in.readByte();
        LegacyStream out = LegacyStream.writer(8);
        out.writeByte(0x9D);
        out.writeIntBE((int) eid);
        out.writeByte(event);
        return out.toByteArray();
    }

    private static byte[] mobEquipment(LegacyStream in, LegacyProtocol target) {
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        LegacyStream.LegacySlot slot = LegacyContentMapper.mapSlotOutbound(in.readSlot(LegacyProtocol.PROTOCOL_113), target, false);
        int invSlot = in.remaining() > 0 ? in.readByte() : 0;
        LegacyStream out = LegacyStream.writer(24);
        out.writeByte(0xA0);
        out.writeIntBE((int) eid);
        out.writeShortBE(slot == null ? 0 : slot.id());
        out.writeShortBE(slot == null ? 0 : Math.max(0, slot.meta()));
        out.writeByte(invSlot);
        return out.toByteArray();
    }

    private static byte[] mobArmor(LegacyStream in, LegacyProtocol target) {
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        LegacyStream out = LegacyStream.writer(16);
        out.writeByte(0xA1);
        out.writeIntBE((int) eid);
        for (int i = 0; i < 4; i++) {
            LegacyStream.LegacySlot slot = i < 4 && in.remaining() > 0
                    ? LegacyContentMapper.mapSlotOutbound(in.readSlot(LegacyProtocol.PROTOCOL_113), target, false)
                    : LegacyStream.LegacySlot.AIR;
            out.writeByte(slot == null ? 0 : slot.id());
        }
        return out.toByteArray();
    }

    private static byte[] setEntityData(LegacyStream in) {
        long eid = in.readUnsignedVarLong();
        LegacyStream out = LegacyStream.writer(96);
        out.writeByte(0xA7);
        out.writeIntBE((int) eid);
        out.writeBytes(metadataOutbound(in));
        return out.toByteArray();
    }

    private static byte[] setEntityMotion(LegacyStream in) {
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        float[] motion = in.readVector3(LegacyProtocol.PROTOCOL_113);
        LegacyStream out = LegacyStream.writer(24);
        out.writeByte(0xA8);
        out.writeIntBE(1);
        out.writeIntBE((int) eid);
        out.writeShortBE((int) (motion[0] * 8000.0f));
        out.writeShortBE((int) (motion[1] * 8000.0f));
        out.writeShortBE((int) (motion[2] * 8000.0f));
        return out.toByteArray();
    }

    private static byte[] setEntityLink(LegacyStream in) {
        long rider = in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        long riding = in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        int type = in.readByte();
        LegacyStream out = LegacyStream.writer(16);
        out.writeByte(0xA9);
        out.writeIntBE((int) rider);
        out.writeIntBE((int) riding);
        out.writeIntBE(type);
        return out.toByteArray();
    }

    private static byte[] setHealth(LegacyStream in) {
        int health = in.readVarInt();
        LegacyStream out = LegacyStream.writer(4);
        out.writeByte(0xAA);
        out.writeByte(health);
        return out.toByteArray();
    }

    private static byte[] setSpawnPosition(LegacyStream in) {
        in.readVarInt();
        int[] bp = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);
        LegacyStream out = LegacyStream.writer(12);
        out.writeByte(0xAB);
        out.writeIntBE(bp[0]);
        out.writeIntBE(bp[2]);
        out.writeByte(bp[1]);
        return out.toByteArray();
    }

    private static byte[] animate(LegacyStream in) {
        int action = in.readVarInt();
        long eid = in.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        LegacyStream out = LegacyStream.writer(16);
        out.writeByte(0xAC);
        out.writeByte(action);
        out.writeIntBE((int) eid);
        return out.toByteArray();
    }

    private static byte[] respawn(LegacyStream in, LegacySessionState state) {
        float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);
        long eid = state != null && state.getPlayerEntityId() > 0 ? state.getPlayerEntityId() : 0L;
        LegacyStream out = LegacyStream.writer(24);
        out.writeByte(0xAD);
        out.writeIntBE((int) eid);
        out.writeFloatBE(pos[0]);
        out.writeFloatBE(pos[1]);
        out.writeFloatBE(pos[2]);
        return out.toByteArray();
    }

    private static byte[] containerOpen(LegacyStream in) {
        int window = in.readByte();
        int type = in.readByte();
        int[] bp = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);
        in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        LegacyStream out = LegacyStream.writer(24);
        out.writeByte(0xB0);
        out.writeByte(window);
        out.writeByte(type);
        out.writeShortBE(windowSlots(type));
        out.writeIntBE(bp[0]);
        out.writeIntBE(bp[1]);
        out.writeIntBE(bp[2]);
        return out.toByteArray();
    }

    private static int windowSlots(int type) {
        return switch (type) {
            case 1, 6, 7, 10 -> 9;
            case 2, 15 -> 3;
            case 3, 5, 12 -> 2;
            case 4, 8, 11 -> 5;
            case 9, 13 -> 1;
            case 14 -> 0;
            default -> 27;
        };
    }

    private static byte[] containerClose(LegacyStream in, LegacySessionState state) {
        int window = in.readByte();
        if (state != null) {
            state.removeContainerWindow(window);
        }
        LegacyStream out = LegacyStream.writer(4);
        out.writeByte(0xB1);
        out.writeByte(window);
        return out.toByteArray();
    }

    private static byte[] containerSetSlot(LegacyStream in, LegacyProtocol target) {
        int window = in.readByte();
        int slot = in.readVarInt();
        in.readVarInt();
        LegacyStream.LegacySlot item = LegacyContentMapper.mapSlotOutbound(in.readSlot(LegacyProtocol.PROTOCOL_113), target, false);
        LegacyStream out = LegacyStream.writer(24);
        out.writeByte(0xB2);
        out.writeByte(window);
        out.writeShortBE(slot);
        writeSlot09(out, item);
        return out.toByteArray();
    }

    private static byte[] containerSetData(LegacyStream in) {
        int window = in.readByte();
        int property = in.readVarInt();
        int value = in.readVarInt();
        LegacyStream out = LegacyStream.writer(8);
        out.writeByte(0xB3);
        out.writeByte(window);
        out.writeShortBE(property);
        out.writeShortBE(value);
        return out.toByteArray();
    }

    private static byte[] containerSetContent(LegacyStream in, LegacyProtocol target, LegacySessionState state) {
        int window = in.readUnsignedVarInt();
        in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113);
        int count = in.readUnsignedVarInt();
        List<LegacyStream.LegacySlot> slots = new ArrayList<>(count);
        for (int i = 0; i < count && in.remaining() > 0; i++) {
            LegacyStream.LegacySlot slot = LegacyContentMapper.mapSlotOutbound(in.readSlot(LegacyProtocol.PROTOCOL_113), target, false);
            slots.add(slot == null ? LegacyStream.LegacySlot.AIR : slot);
        }
        if (window == 0 && slots.size() > 36) {
            slots = new ArrayList<>(slots.subList(0, 36));
        }
        int hotbarCount = in.remaining() > 0 ? Math.min(9, in.readUnsignedVarInt()) : 0;
        int[] hotbar = new int[hotbarCount];
        for (int i = 0; i < hotbarCount && in.remaining() > 0; i++) {
            hotbar[i] = in.readVarInt();
        }
        LegacyStream out = LegacyStream.writer(128 + slots.size() * 8);
        out.writeByte(0xB4);
        out.writeByte(window);
        out.writeShortBE(slots.size());
        for (LegacyStream.LegacySlot slot : slots) {
            writeSlot09(out, slot);
        }
        if (window == 0) {
            out.writeShortBE(hotbarCount);
            for (int h : hotbar) {
                out.writeIntBE(h);
            }
        }
        return out.toByteArray();
    }

    private static byte[] adventureSettings(LegacyStream in) {
        int flags = in.readUnsignedVarInt();
        in.readUnsignedVarInt();
        int mapped = 0x02 | 0x04 | 0x08;
        if ((flags & 0x01) != 0) {
            mapped |= 0x01;
        }
        if ((flags & 0x20) != 0) {
            mapped |= 0x40;
        }
        if ((flags & 0x40) != 0) {
            mapped |= 0x80;
        }
        if ((flags & 0x80) != 0) {
            mapped |= 0x100;
        }
        LegacyStream out = LegacyStream.writer(8);
        out.writeByte(0xB7);
        out.writeIntBE(mapped);
        return out.toByteArray();
    }

    private static byte[] blockEntityData(LegacyStream in) {
        int[] bp = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);
        byte[] nbt = LegacyNbtConverter.convertSingleBlockEntity(in.readRemaining(), LegacyProtocol.PROTOCOL_20);
        if (nbt == null) {
            return null;
        }
        LegacyStream out = LegacyStream.writer(32 + nbt.length);
        out.writeByte(0xB8);
        out.writeIntBE(bp[0]);
        out.writeByte(bp[1]);
        out.writeIntBE(bp[2]);
        out.writeBytes(nbt);
        return out.toByteArray();
    }

    // ---------------------------------------------------------------------
    // Chunks 0.9/0.10
    // ---------------------------------------------------------------------

    private static byte[] chunk(LegacyStream in, LegacyProtocol target) {
        int chunkX = in.readVarInt();
        int chunkZ = in.readVarInt();
        byte[] chunkData = in.readByteArray(LegacyProtocol.PROTOCOL_113);
        byte[] payload = convertChunk(chunkX, chunkZ, chunkData, target);
        LegacyStream out = LegacyStream.writer(payload.length + 8);
        out.writeByte(0xBA);
        out.writeBytes(payload);
        return out.toByteArray();
    }

    static byte[] convertChunk(int chunkX, int chunkZ, byte[] chunkData, LegacyProtocol target) {
        LegacyStream in = LegacyStream.reader(chunkData);
        byte[] blockIds = new byte[COLUMN_BLOCK_BYTES];
        byte[] blockData = new byte[COLUMN_NIBBLE_BYTES];
        byte[] skyLight = new byte[COLUMN_NIBBLE_BYTES];
        byte[] blockLight = new byte[COLUMN_NIBBLE_BYTES];
        Arrays.fill(skyLight, (byte) 0xFF);

        int subChunkCount = in.remaining() > 0 ? in.readByte() : 0;
        for (int s = 0; s < subChunkCount; s++) {
            if (in.remaining() < 1) {
                break;
            }
            in.readByte(); // version
            if (in.remaining() < 4096 + 2048 + 2048 + 2048) {
                break;
            }
            byte[] subIds = in.readBytes(4096);
            byte[] subData = in.readBytes(2048);
            byte[] subSky = in.readBytes(2048);
            byte[] subBlock = in.readBytes(2048);
            if (s >= 8) {
                continue; // 0.9 solo tiene 128 bloques de altura
            }
            patchBlocks(subIds, subData, LegacyProtocol.PROTOCOL_27);

            int yBase = s << 4;
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    int subCol = (x << 8) | (z << 4);
                    int colBase = (x << 11) | (z << 7) | yBase;
                    System.arraycopy(subIds, subCol, blockIds, colBase, 16);
                    int subNibble = (x << 7) | (z << 3);
                    int colNibble = (x << 10) | (z << 6) | (yBase >> 1);
                    System.arraycopy(subData, subNibble, blockData, colNibble, 8);
                    System.arraycopy(subSky, subNibble, skyLight, colNibble, 8);
                    System.arraycopy(subBlock, subNibble, blockLight, colNibble, 8);
                }
            }
        }

        byte[] heightMap = new byte[256];
        if (in.remaining() >= 512) {
            in.readBytes(256);
            in.readBytes(256);
        }
        byte[] biomeIds = in.remaining() >= 256 ? in.readBytes(256) : new byte[256];

        LegacyStream out = LegacyStream.writer(COLUMN_BLOCK_BYTES + COLUMN_NIBBLE_BYTES * 3 + 1536);
        out.writeIntLE(chunkX);
        out.writeIntLE(chunkZ);
        out.writeBytes(blockIds);
        out.writeBytes(blockData);
        out.writeBytes(skyLight);
        out.writeBytes(blockLight);
        out.writeBytes(heightMap);
        for (int i = 0; i < 256; i++) {
            // Patron exacto de NostalgiaCore para chunks generados (ARGB little-endian).
            out.writeBytes(new byte[]{0x00, (byte) 0x85, (byte) 0xB2, 0x4A});
        }
        return deflate(out.toByteArray());
    }

    private static void patchBlocks(byte[] ids, byte[] data, LegacyProtocol target) {
        for (int i = 0; i < 4096; i++) {
            int id = ids[i] & 0xFF;
            if (id == 0) {
                continue;
            }
            int nibble = i >> 1;
            int shift = (i & 1) << 2;
            int meta = (data[nibble] >>> shift) & 0x0F;
            int packed = LegacyContentMapper.mapBlockAndMeta(id, meta, target);
            ids[i] = (byte) ((packed >>> 8) & 0xFF);
            data[nibble] = (byte) ((data[nibble] & ~(0x0F << shift)) | ((packed & 0x0F) << shift));
        }
    }

    private static int biomeColor(int biomeId) {
        return switch (biomeId) {
            case 2, 17 -> 0xFFBFB755;
            case 4, 18 -> 0xFF79C05A;
            case 5, 19 -> 0xFF596651;
            case 6 -> 0xFF6A7039;
            case 8 -> 0xFF905957;
            case 12, 13 -> 0xFF80B497;
            case 14, 15 -> 0xFF55C93F;
            case 21, 22, 23 -> 0xFF59C93C;
            case 35, 36 -> 0xFFAEA42A;
            case 37, 38, 39 -> 0xFF90814D;
            default -> 0xFF91BD59;
        };
    }

    private static byte[] deflate(byte[] raw) {
        Deflater deflater = new Deflater(6, false);
        try {
            deflater.setInput(raw);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length / 2 + 64);
            byte[] buf = new byte[16384];
            while (!deflater.finished()) {
                int count = deflater.deflate(buf);
                if (count > 0) {
                    out.write(buf, 0, count);
                }
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    // ---------------------------------------------------------------------
    // Slots / metadata / strings
    // ---------------------------------------------------------------------

    static LegacyStream.LegacySlot readSlot09(LegacyStream in) {
        if (in.remaining() < 5) {
            return LegacyStream.LegacySlot.AIR;
        }
        int id = (short) in.readShortBE();
        int count = in.readByte();
        int meta = (short) in.readShortBE();
        if (id <= 0) {
            return LegacyStream.LegacySlot.AIR;
        }
        return new LegacyStream.LegacySlot(id, meta, count, new byte[0], new String[0], new String[0]);
    }

    static void writeSlot09(LegacyStream out, LegacyStream.LegacySlot slot) {
        if (slot == null || slot.id() <= 0) {
            out.writeShortBE(0);
            out.writeByte(0);
            out.writeShortBE(0);
            return;
        }
        out.writeShortBE(slot.id());
        out.writeByte(Math.max(0, Math.min(64, slot.count())));
        out.writeShortBE(slot.meta());
    }

    /**
     * Convierte la metadata v113 (keys/tipos VarInt) al wire 0.9/0.10: cabecera
     * (tipo &lt;&lt; 5 | key), valor little-endian de ancho fijo y terminador 0x7F.
     */
    public static byte[] metadataOutbound(LegacyStream in) {
        LegacyStream out = LegacyStream.writer(96);
        int count = in.remaining() > 0 ? in.readUnsignedVarInt() : 0;
        for (int i = 0; i < count && in.remaining() > 0; i++) {
            int key = in.readUnsignedVarInt();
            int type = in.readUnsignedVarInt();
            switch (type) {
                case 0 -> { // byte
                    int value = in.readByte();
                    if (key <= 31) {
                        out.writeByte((DATA_TYPE_BYTE << 5) | key);
                        out.writeByte(value);
                    }
                }
                case 1 -> { // short
                    int value = in.readShortLE();
                    if (key <= 31) {
                        out.writeByte((DATA_TYPE_SHORT << 5) | key);
                        out.writeShortLE(value);
                    }
                }
                case 2 -> { // int
                    int value = in.readVarInt();
                    if (key <= 31) {
                        out.writeByte((DATA_TYPE_INT << 5) | key);
                        out.writeIntLE(value);
                    }
                }
                case 3 -> { // float
                    float value = in.readFloatLE();
                    if (key <= 31) {
                        out.writeByte((DATA_TYPE_FLOAT << 5) | key);
                        out.writeFloatLE(value);
                    }
                }
                case 4 -> { // string
                    String value = in.readString(LegacyProtocol.PROTOCOL_113);
                    if (key <= 31) {
                        out.writeByte((DATA_TYPE_STRING << 5) | key);
                        out.writeShortLE(value.getBytes(StandardCharsets.UTF_8).length);
                        out.writeBytes(value.getBytes(StandardCharsets.UTF_8));
                    }
                }
                case 5 -> { // slot
                    LegacyStream.LegacySlot slot = in.readSlot(LegacyProtocol.PROTOCOL_113);
                    if (key <= 31) {
                        out.writeByte((DATA_TYPE_SLOT << 5) | key);
                        writeSlot09(out, slot);
                    }
                }
                case 6 -> { // block position (3 x int)
                    int x = in.readVarInt();
                    int y = in.readVarInt();
                    int z = in.readVarInt();
                    if (key <= 31) {
                        out.writeByte((DATA_TYPE_POS << 5) | key);
                        out.writeIntLE(x);
                        out.writeIntLE(y);
                        out.writeIntLE(z);
                    }
                }
                case 7 -> { // long: DATA_FLAGS (key 0) cabe en el byte de flags de 0.9
                    long value = in.readVarLong();
                    if (key == 0) {
                        out.writeByte(DATA_TYPE_BYTE << 5);
                        out.writeByte((int) value & 0xFF);
                    }
                }
                case 8 -> { // vector3f
                    in.readFloatLE();
                    in.readFloatLE();
                    in.readFloatLE();
                }
                default -> {
                    // Tipo desconocido: no se puede seguir leyendo con seguridad.
                    // El llamador ya copio los bytes previos; terminar aqui.
                    i = count;
                }
            }
        }
        out.writeByte(0x7F);
        return out.toByteArray();
    }

    static String readString09(LegacyStream in) {
        int len = in.readShortBE();
        return new String(in.readBytes(len), StandardCharsets.UTF_8);
    }

    static void writeString09(LegacyStream out, String value) {
        byte[] bytes = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
        out.writeShortBE(bytes.length);
        out.writeBytes(bytes);
    }

    private static long normalizeInboundEid(long eid, LegacySessionState state) {
        if (state != null && state.getPlayerEntityId() > 0) {
            long player = state.getPlayerEntityId();
            if (eid == 0L || eid == (player & 0xFFFFFFFFL) || eid > 0xFFFFFFFFL) {
                return player;
            }
        }
        return eid;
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
}
