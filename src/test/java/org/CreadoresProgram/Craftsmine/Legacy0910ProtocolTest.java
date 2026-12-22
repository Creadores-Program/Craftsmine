package org.CreadoresProgram.Craftsmine;

import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;
import org.CreadoresProgram.Craftsmine.protocol.BatchCodec;
import org.CreadoresProgram.Craftsmine.protocol.Legacy0910Translator;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketIdMapper;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.Inflater;

import static org.junit.jupiter.api.Assertions.*;

class Legacy0910ProtocolTest {

    private static final LegacyProtocol P18 = LegacyProtocol.PROTOCOL_18;
    private static final LegacyProtocol P20 = LegacyProtocol.PROTOCOL_20;

    @Test
    void protocols17To20ResolveToV09Family() {
        for (int proto : new int[]{17, 18, 20}) {
            LegacyProtocol p = LegacyProtocol.resolve(proto);
            assertEquals(proto, p.getProtocol());
            assertTrue(p.isV09Family(), "protocolo " + proto + " debe pertenecer a 0.9/0.10");
            assertEquals(5, p.getRakNetVersion());
        }
        assertEquals(P18, LegacyProtocol.resolve(18));
        assertEquals(P20, LegacyProtocol.resolve(20));
    }

    @Test
    void packetIdsFollowNostalgiaCoreTable() {
        assertEquals(ProtocolInfo_v113.START_GAME_PACKET & 0xFF, PacketIdMapper.toV113(P18, 0x87));
        assertEquals(ProtocolInfo_v113.MOVE_PLAYER_PACKET & 0xFF, PacketIdMapper.toV113(P18, 0x95));
        assertEquals(ProtocolInfo_v113.FULL_CHUNK_DATA_PACKET & 0xFF, PacketIdMapper.toV113(P20, 0xBA));
        assertEquals(0x99, PacketIdMapper.toLegacy(P18, ProtocolInfo_v113.ADD_PAINTING_PACKET & 0xFF));
    }

    @Test
    void noBatchPacketInV09Era() throws Exception {
        byte[] painting = new byte[]{0x0A, 0x00, 0x00, 0x00, 0x01};
        List<byte[]> decoded = BatchCodec.decodeRakNetBatchBody(painting, 5, P18, 1024 * 1024);
        assertEquals(1, decoded.size());
        assertArrayEquals(painting, decoded.get(0));

        byte[] encoded = BatchCodec.encodeRakNetBatchBody(P18,
                List.of(new byte[]{(byte) 0x87, 0x01}, new byte[]{(byte) 0x86, 0x02}), 6);
        assertEquals(4, encoded.length);
    }

    @Test
    void loginPacketNormalizesToCanonicalV113() throws Exception {
        LegacyStream login = LegacyStream.writer(64);
        login.writeByte(0x82);
        login.writeShortBE("Steve".length());
        login.writeBytes("Steve".getBytes(StandardCharsets.UTF_8));
        login.writeIntBE(18);
        login.writeIntBE(18);
        login.writeIntBE(12345);
        login.writeShortBE(0);

        PacketTranslator.LoginSniffResult sniff = PacketTranslator.tryNormalizeLogin(login.toByteArray(), 17, 113);
        assertNotNull(sniff);
        assertEquals(18, sniff.rawProtocol());
        assertEquals("Steve", sniff.username());
        assertEquals(ProtocolInfo_v113.LOGIN_PACKET & 0xFF, sniff.canonicalV113LoginPacket()[0] & 0xFF);
    }

    @Test
    void startGameUsesLegacy0910Layout() {
        LegacyStream in = LegacyStream.writer(128);
        in.writeByte(ProtocolInfo_v113.START_GAME_PACKET & 0xFF);
        in.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, 7L);
        in.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 7L);
        in.writeVarInt(1); // gamemode
        in.writeFloatLE(8.5f);
        in.writeFloatLE(64f);
        in.writeFloatLE(8.5f);
        in.writeFloatLE(0f); // pitch
        in.writeFloatLE(90f); // yaw
        in.writeVarInt(1234); // seed
        in.writeVarInt(0); // dimension
        in.writeVarInt(1); // generator
        in.writeVarInt(1); // world gamemode
        in.writeVarInt(1); // difficulty
        in.writeBlockPosition(LegacyProtocol.PROTOCOL_113, 8, 64, 8);

        PacketTranslator.OutboundResult result = Legacy0910Translator.translateOutbound(in.toByteArray(), P18, null);
        assertFalse(result.suppress());
        byte[] out = result.legacyPacket();
        assertNotNull(out);
        assertEquals(0x87, out[0] & 0xFF);

        LegacyStream r = LegacyStream.reader(out, 1, out.length - 1);
        assertEquals(1234, r.readIntBE());
        assertEquals(1, r.readIntBE());
        assertEquals(1, r.readIntBE());
        assertEquals(7, r.readIntBE());
        assertEquals(8, r.readIntBE());
        assertEquals(64, r.readIntBE());
        assertEquals(8, r.readIntBE());
        assertEquals(8.5f, r.readFloatBE(), 0.001f);
        assertEquals(64f, r.readFloatBE(), 0.001f);
        assertEquals(8.5f, r.readFloatBE(), 0.001f);
    }

    @Test
    void movePlayerInboundConvertsIntEidAndRotations() {
        LegacyStream legacy = LegacyStream.writer(64);
        legacy.writeByte(0x95);
        legacy.writeIntBE(7);
        legacy.writeFloatBE(1f);
        legacy.writeFloatBE(2f);
        legacy.writeFloatBE(3f);
        legacy.writeFloatBE(90f);
        legacy.writeFloatBE(10f);
        legacy.writeFloatBE(90f);
        legacy.writeByte(0x81); // teleport + onGround

        PacketTranslator.InboundResult result = Legacy0910Translator.translateInbound(legacy.toByteArray(), P18, null);
        assertFalse(result.suppress());
        byte[] out = result.canonicalPacket();
        assertEquals(ProtocolInfo_v113.MOVE_PLAYER_PACKET & 0xFF, out[0] & 0xFF);

        LegacyStream r = LegacyStream.reader(out, 1, out.length - 1);
        assertEquals(7L, r.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113));
        assertEquals(1f, r.readFloatLE(), 0.001f);
        assertEquals(2f + 1.62f, r.readFloatLE(), 0.001f);
        assertEquals(3f, r.readFloatLE(), 0.001f);
        assertEquals(10f, r.readFloatLE(), 0.001f); // pitch
        assertEquals(90f, r.readFloatLE(), 0.001f); // yaw
        assertEquals(90f, r.readFloatLE(), 0.001f); // headYaw
        assertEquals(1, r.readByte());
        assertTrue(r.readBoolean());
    }

    @Test
    void metadataUsesLittleEndianFixedTypes() {
        LegacyStream meta = LegacyStream.writer(48);
        meta.writeUnsignedVarInt(3);
        meta.writeUnsignedVarInt(0); // DATA_FLAGS long
        meta.writeUnsignedVarInt(7);
        meta.writeVarLong(0x81L);
        meta.writeUnsignedVarInt(1); // air short
        meta.writeUnsignedVarInt(1);
        meta.writeShortLE(300);
        meta.writeUnsignedVarInt(2); // nametag string
        meta.writeUnsignedVarInt(4);
        meta.writeString(LegacyProtocol.PROTOCOL_113, "Steve");

        byte[] legacy = Legacy0910Translator.metadataOutbound(LegacyStream.reader(meta.toByteArray()));
        LegacyStream r = LegacyStream.reader(legacy);
        assertEquals((0 << 5) | 0, r.readByte());
        assertEquals(0x81, r.readByte());
        assertEquals((1 << 5) | 1, r.readByte());
        assertEquals(300, r.readShortLE());
        assertEquals((4 << 5) | 2, r.readByte());
        assertEquals(5, r.readShortLE());
        assertEquals("Steve", new String(r.readBytes(5), StandardCharsets.UTF_8));
        assertEquals(0x7F, r.readByte());
    }

    @Test
    void chunkIsCompressedColumnPayloadWithLittleEndianCoords() throws Exception {
        LegacyStream chunkData = LegacyStream.writer(1024);
        chunkData.writeByte(0); // sin subchunks
        chunkData.writeBytes(new byte[512]); // heightmap + padding
        chunkData.writeBytes(new byte[256]); // biomas

        LegacyStream v113 = LegacyStream.writer(1024);
        v113.writeByte(ProtocolInfo_v113.FULL_CHUNK_DATA_PACKET & 0xFF);
        v113.writeVarInt(-3);
        v113.writeVarInt(5);
        v113.writeByteArray(LegacyProtocol.PROTOCOL_113, chunkData.toByteArray());

        PacketTranslator.OutboundResult result = Legacy0910Translator.translateOutbound(v113.toByteArray(), P20, null);
        assertFalse(result.suppress());
        byte[] out = result.legacyPacket();
        assertEquals(0xBA, out[0] & 0xFF);

        byte[] inflation = inflate(java.util.Arrays.copyOfRange(out, 1, out.length));
        LegacyStream r = LegacyStream.reader(inflation);
        assertEquals(-3, r.readIntLE());
        assertEquals(5, r.readIntLE());
        assertEquals(16 * 16 * 128 + 16 * 16 * 64 * 3 + 256 + 1024, r.remaining());
    }

    @Test
    void serverHandshakeEchoesSession() {
        LegacyStream connect = LegacyStream.writer(32);
        connect.writeByte(0x09);
        connect.writeLongBE(0x1122334455667788L);
        connect.writeLongBE(0x99AABBCCDDEEFF00L);
        connect.writeByte(0);

        byte[] reply = Legacy0910Translator.buildServerHandshake(connect.toByteArray(), 19132);
        assertEquals(0x10, reply[0] & 0xFF);
        // pid + cookie(4) + security(1) + port(2) + 10 entradas(3B len + 4B data) + short(2)
        int offset = 1 + 4 + 1 + 2 + 10 * 7 + 2;
        assertEquals(96, reply.length, "ServerHandshake 0.9 con prefijos triad");
        assertEquals(0x99AABBCCDDEEFF00L, readLongBE(reply, offset));
        assertEquals(0x0000000004440ba9L, readLongBE(reply, offset + 8));
    }

    private static byte[] inflate(byte[] compressed) throws Exception {
        Inflater inflater = new Inflater();
        inflater.setInput(compressed);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        while (!inflater.finished()) {
            int n = inflater.inflate(buf);
            if (n == 0 && inflater.needsInput()) {
                break;
            }
            out.write(buf, 0, n);
        }
        inflater.end();
        return out.toByteArray();
    }

    private static long readLongBE(byte[] buf, int off) {
        long v = 0L;
        for (int i = 0; i < 8; i++) {
            v = (v << 8) | (buf[off + i] & 0xFFL);
        }
        return v;
    }
}
