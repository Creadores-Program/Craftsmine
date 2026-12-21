package org.CreadoresProgram.Craftsmine;

import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;
import org.CreadoresProgram.Craftsmine.protocol.BatchCodec;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketIdMapper;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Legacy011ProtocolBridgeTest {

    private static final int SKIN_BYTES = 8192;

    @Test
    void protocolResolutionCovers011Through013() {
        assertEquals(LegacyProtocol.PROTOCOL_27, LegacyProtocol.resolve(27));
        assertEquals(LegacyProtocol.PROTOCOL_28, LegacyProtocol.resolve(28));
        assertEquals(LegacyProtocol.PROTOCOL_34, LegacyProtocol.resolve(34));
        assertEquals(LegacyProtocol.PROTOCOL_37, LegacyProtocol.resolve(37));
        assertEquals(LegacyProtocol.PROTOCOL_38, LegacyProtocol.resolve(38));
        assertEquals(LegacyProtocol.PROTOCOL_39, LegacyProtocol.resolve(39));
    }

    @Test
    void packetIdsMatchProtocolInfo27() {
        assertEquals(ProtocolInfo_v113.LOGIN_PACKET & 0xFF,
                PacketIdMapper.toV113(LegacyProtocol.PROTOCOL_27, 0x82));
        assertEquals(ProtocolInfo_v113.PLAY_STATUS_PACKET & 0xFF,
                PacketIdMapper.toV113(LegacyProtocol.PROTOCOL_27, 0x83));
        assertEquals(ProtocolInfo_v113.MOVE_PLAYER_PACKET & 0xFF,
                PacketIdMapper.toV113(LegacyProtocol.PROTOCOL_27, 0x8F));
        assertEquals(ProtocolInfo_v113.MOVE_ENTITY_PACKET & 0xFF,
                PacketIdMapper.toV113(LegacyProtocol.PROTOCOL_27, 0x8E));
        assertEquals(ProtocolInfo_v113.BATCH_PACKET & 0xFF,
                PacketIdMapper.toV113(LegacyProtocol.PROTOCOL_27, 0xB1));
        assertEquals(0x82, PacketIdMapper.toLegacy(LegacyProtocol.PROTOCOL_27, ProtocolInfo_v113.LOGIN_PACKET & 0xFF));
    }

    @Test
    void protocol012OmitsModernOnlyPacketsAndKeepsPlayerList() {
        assertEquals(ProtocolInfo_v113.PLAYER_LIST_PACKET & 0xFF,
                PacketIdMapper.toV113(LegacyProtocol.PROTOCOL_34, 0xC3));
        assertEquals(PacketIdMapper.UNMAPPED,
                PacketIdMapper.toV113(LegacyProtocol.PROTOCOL_34, 0xC8));
        assertEquals(ProtocolInfo_v113.TRANSFER_PACKET & 0xFF,
                PacketIdMapper.toV113(LegacyProtocol.PROTOCOL_34, 0x1B));
    }

    @Test
    void protocol013KeepsMapPacketsOut() {
        assertEquals(PacketIdMapper.UNMAPPED,
                PacketIdMapper.toV113(LegacyProtocol.PROTOCOL_39, 0xC6));
        assertEquals(PacketIdMapper.UNMAPPED,
                PacketIdMapper.toV113(LegacyProtocol.PROTOCOL_39, 0xC9));
        assertEquals(ProtocolInfo_v113.PLAYER_LIST_PACKET & 0xFF,
                PacketIdMapper.toV113(LegacyProtocol.PROTOCOL_39, 0xC3));
    }

    @Test
    void login011UsesIntClientIdAndLegacySkin() throws Exception {
        LegacyStream out = LegacyStream.writer(9000);
        out.writeByte(0x82);
        out.writeString(LegacyProtocol.PROTOCOL_41, "Tester011");
        out.writeIntBE(27);
        out.writeIntBE(0);
        out.writeIntBE(1234);
        out.writeByte(0);
        out.writeShortBE(SKIN_BYTES);
        out.writeBytes(new byte[SKIN_BYTES]);

        PacketTranslator.LoginSniffResult result = PacketTranslator.tryNormalizeLogin(
                out.toByteArray(), 27, 113
        );
        assertNotNull(result);
        assertEquals(27, result.rawProtocol());
        assertEquals("Tester011", result.username());
        assertEquals(0x01, result.canonicalV113LoginPacket()[0] & 0xFF);
        String skinJson = skinPayloadJson(result.canonicalV113LoginPacket());
        assertTrue(skinJson.contains("\"ClientRandomId\":1234"));
    }

    @Test
    void login012UsesLongClientIdAndUuid() throws Exception {
        UUID uuid = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff");
        LegacyStream out = LegacyStream.writer(9000);
        out.writeByte(0x8F);
        out.writeString(LegacyProtocol.PROTOCOL_41, "Tester012");
        out.writeIntBE(34);
        out.writeIntBE(0);
        out.writeLongBE(5678L);
        out.writeUUID(LegacyProtocol.PROTOCOL_41, uuid);
        out.writeString(LegacyProtocol.PROTOCOL_41, "127.0.0.1:19132");
        out.writeString(LegacyProtocol.PROTOCOL_41, "secret");
        out.writeByte(0);
        out.writeShortBE(SKIN_BYTES);
        out.writeBytes(new byte[SKIN_BYTES]);

        PacketTranslator.LoginSniffResult result = PacketTranslator.tryNormalizeLogin(
                out.toByteArray(), 27, 113
        );
        assertNotNull(result);
        assertEquals(34, result.rawProtocol());
        assertEquals("Tester012", result.username());
        String skinJson = skinPayloadJson(result.canonicalV113LoginPacket());
        assertTrue(skinJson.contains("\"ClientRandomId\":5678"));
        assertTrue(new String(result.canonicalV113LoginPacket(), StandardCharsets.ISO_8859_1)
                .contains(uuid.toString()) || chainPayloadJson(result.canonicalV113LoginPacket()).contains(uuid.toString()));
    }

    @Test
    void login013UsesSkinModelString() throws Exception {
        UUID uuid = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff");
        LegacyStream out = LegacyStream.writer(9000);
        out.writeByte(0x8F);
        out.writeString(LegacyProtocol.PROTOCOL_41, "Tester013");
        out.writeIntBE(39);
        out.writeIntBE(0);
        out.writeLongBE(9012L);
        out.writeUUID(LegacyProtocol.PROTOCOL_41, uuid);
        out.writeString(LegacyProtocol.PROTOCOL_41, "127.0.0.1:19132");
        out.writeString(LegacyProtocol.PROTOCOL_41, "secret");
        out.writeString(LegacyProtocol.PROTOCOL_41, "geometry.humanoid.customSlim");
        out.writeShortBE(SKIN_BYTES);
        out.writeBytes(new byte[SKIN_BYTES]);

        PacketTranslator.LoginSniffResult result = PacketTranslator.tryNormalizeLogin(
                out.toByteArray(), 27, 113
        );
        assertNotNull(result);
        assertEquals(39, result.rawProtocol());
        assertTrue(skinPayloadJson(result.canonicalV113LoginPacket())
                .contains("geometry.humanoid.customSlim"));
    }

    @Test
    void batch011UsesBatchPacketB1AndSingleSmallPacketStaysRaw() {
        byte[] playStatus = new byte[]{(byte) 0x83, 0x02};
        byte[] body = BatchCodec.encodeRakNetBatchBody(
                LegacyProtocol.PROTOCOL_27, List.of(playStatus), 6
        );
        assertArrayEquals(playStatus, body);

        byte[] startGame = new byte[300];
        startGame[0] = (byte) 0x87;
        byte[] batch = BatchCodec.encodeRakNetBatchBody(
                LegacyProtocol.PROTOCOL_27, List.of(startGame), 6
        );
        assertEquals(0xB1, batch[0] & 0xFF);
    }

    @Test
    void moveEntity011IsNotStrippedAs014Wrapper() {
        LegacyStream w = LegacyStream.writer(64);
        w.writeByte(0x8E); // MoveEntityAbsolute en 0.11 (no es wrapper 0x8e)
        w.writeLongBE(77L);
        w.writeFloatBE(1f);
        w.writeFloatBE(2f);
        w.writeFloatBE(3f);
        w.writeFloatBE(90f);
        w.writeFloatBE(90f);
        w.writeFloatBE(0f);

        PacketTranslator.InboundResult result = PacketTranslator.translateInbound(
                w.toByteArray(), LegacyProtocol.PROTOCOL_27, null
        );
        assertNotNull(result.canonicalPacket());
        assertEquals(ProtocolInfo_v113.MOVE_ENTITY_PACKET & 0xFF,
                result.canonicalPacket()[0] & 0xFF);
    }

    @Test
    void batch011SplitsSequentialClientPackets() throws Exception {
        byte[] move = new byte[35];
        move[0] = (byte) 0x8F;
        byte[] action = new byte[29];
        action[0] = (byte) 0x9C;
        byte[] input = new byte[10];
        input[0] = (byte) 0xAE;

        byte[] batch = BatchCodec.encodeRakNetBatchBody(
                LegacyProtocol.PROTOCOL_27, List.of(move, action, input), 6
        );
        List<byte[]> decoded = BatchCodec.decodeRakNetBatchBody(
                batch, 5, LegacyProtocol.PROTOCOL_27, 4 * 1024 * 1024
        );
        assertEquals(3, decoded.size());
        assertEquals(35, decoded.get(0).length);
        assertEquals(29, decoded.get(1).length);
        assertEquals(10, decoded.get(2).length);
    }

    @Test
    void batch011RoundTripKeepsRawPacket() throws Exception {
        byte[] startGame = new byte[300];
        startGame[0] = (byte) 0x87;
        for (int i = 1; i < startGame.length; i++) {
            startGame[i] = (byte) i;
        }
        byte[] batch = BatchCodec.encodeRakNetBatchBody(
                LegacyProtocol.PROTOCOL_27, List.of(startGame), 6
        );
        List<byte[]> decoded = BatchCodec.decodeRakNetBatchBody(
                batch, 5, LegacyProtocol.PROTOCOL_27, 4 * 1024 * 1024
        );
        assertEquals(1, decoded.size());
        assertArrayEquals(startGame, decoded.get(0));
    }

    private static String skinPayloadJson(byte[] canonical) {
        LegacyStream c = connectionPayload(canonical);
        int chainLen = c.readIntLE();
        c.readBytes(chainLen);
        int skinLen = c.readIntLE();
        return jwtPayload(new String(c.readBytes(skinLen), StandardCharsets.UTF_8));
    }

    private static String chainPayloadJson(byte[] canonical) {
        LegacyStream c = connectionPayload(canonical);
        int chainLen = c.readIntLE();
        String wrapper = new String(c.readBytes(chainLen), StandardCharsets.UTF_8);
        int jwtStart = wrapper.indexOf("ey");
        int jwtEnd = wrapper.indexOf('"', jwtStart);
        return jwtPayload(wrapper.substring(jwtStart, jwtEnd));
    }

    private static LegacyStream connectionPayload(byte[] canonical) {
        LegacyStream top = LegacyStream.reader(canonical);
        top.readByte();
        top.readIntBE();
        top.readByte();
        return LegacyStream.reader(top.readByteArray(LegacyProtocol.PROTOCOL_113));
    }

    private static String jwtPayload(String jwt) {
        String[] parts = jwt.split("\\.");
        String payload = parts.length > 1 ? parts[1] : parts[0];
        int pad = (4 - payload.length() % 4) % 4;
        payload = payload + "=".repeat(pad);
        return new String(java.util.Base64.getUrlDecoder().decode(payload), StandardCharsets.UTF_8);
    }
}
