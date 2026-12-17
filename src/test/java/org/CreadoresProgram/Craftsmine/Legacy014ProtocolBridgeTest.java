package org.CreadoresProgram.Craftsmine;

import cn.nukkit.nbt.NBTIO;
import cn.nukkit.nbt.tag.CompoundTag;
import cn.nukkit.nbt.tag.ListTag;
import cn.nukkit.nbt.tag.ShortTag;
import cn.nukkit.utils.BinaryStream;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import cn.nukkit.network.protocol.EntityEventPacket;
import cn.nukkit.network.protocol.TextPacket;
import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;
import java.util.Base64;
import io.netty.channel.ChannelId;
import org.CreadoresProgram.Craftsmine.network.LegacyPipelineHandler;
import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry;
import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry.LegacySessionState;
import org.CreadoresProgram.Craftsmine.protocol.BatchCodec;
import org.CreadoresProgram.Craftsmine.protocol.ChunkTranslator;
import org.CreadoresProgram.Craftsmine.protocol.LegacyContentMapper;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketIdMapper;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class Legacy014ProtocolBridgeTest {

    private static final ChannelId DUMMY_CHANNEL = new ChannelId() {
        @Override public String asShortText() { return "014-test"; }
        @Override public String asLongText() { return "014-test-long"; }
        @Override public int compareTo(ChannelId o) { return asLongText().compareTo(o.asLongText()); }
    };

    @Test
    void testProtocolRegistrationAndIsolationFrom80Plus() {
        int[] p014 = {41, 42, 43, 44, 45, 46, 60, 70};
        for (int p : p014) {
            LegacyProtocol lp = LegacyProtocol.resolve(p);
            assertEquals(p, lp.getProtocol());
            assertEquals(6, lp.getRakNetVersion());
            assertEquals(LegacyProtocol.Family.V0_14, lp.getFamily());
            assertTrue(lp.isBefore80());
            assertTrue(lp.isBefore90());
            assertTrue(lp.needsTranslation());
        }
        assertFalse(LegacyProtocol.PROTOCOL_80.isBefore80());
        assertFalse(LegacyProtocol.PROTOCOL_84.isBefore80());
        assertFalse(LegacyProtocol.PROTOCOL_112.isBefore80());
        assertEquals(0x8F, PacketIdMapper.toLegacy(LegacyProtocol.PROTOCOL_70, ProtocolInfo_v113.LOGIN_PACKET & 0xFF));
        assertEquals(0x01, PacketIdMapper.toLegacy(LegacyProtocol.PROTOCOL_80, ProtocolInfo_v113.LOGIN_PACKET & 0xFF));
    }

    @Test
    void testBatchCodecPre80Framing() throws Exception {
        byte[] sampleSub = new byte[]{0x8F - 256, 0x01, 0x02, 0x03};
        List<byte[]> unbatchedPreLogin = BatchCodec.decodeRakNetBatchBody(sampleSub, 6, null, 4 * 1024 * 1024);
        assertEquals(1, unbatchedPreLogin.size());
        assertArrayEquals(sampleSub, unbatchedPreLogin.get(0));

        // Outbound single small packet (< 256B) omits 0x92 wrapper
        byte[] smallBody = BatchCodec.encodeRakNetBatchBody(LegacyProtocol.PROTOCOL_70, List.of(sampleSub), 7);
        assertArrayEquals(sampleSub, smallBody);

        // Outbound large packet (>= 256B) wraps in 0x92 + intBE len + zlib
        byte[] largeSub = new byte[320];
        largeSub[0] = (byte) 0x95;
        byte[] batchedBody = BatchCodec.encodeRakNetBatchBody(LegacyProtocol.PROTOCOL_41, List.of(largeSub), 7);
        assertEquals(0x92, batchedBody[0] & 0xFF);
        List<byte[]> decoded = BatchCodec.decodeRakNetBatchBody(batchedBody, 6, LegacyProtocol.PROTOCOL_41, 4 * 1024 * 1024);
        assertEquals(1, decoded.size());
        assertArrayEquals(largeSub, decoded.get(0));
    }

    @Test
    void testOutboundPlayStatus014SplitKeepsRestBatchedIn092() throws Exception {
        // Lote tipico post-login de Nukkit-MOT: PlayStatus(LOGIN_SUCCESS) + Text + paquete grande
        byte[] playStatus = new byte[]{(byte) 0x90, 0x00, 0x00, 0x00, 0x00}; // 0x90 + int status
        byte[] text = new byte[]{(byte) 0x93, 0x04, 'h', 'o', 'l', 'a'};
        byte[] big = new byte[300];
        big[0] = (byte) 0x95; // StartGame simulado >= 256B

        List<byte[]> legacySubs = new ArrayList<>(List.of(playStatus, text, big));

        // Deteccion del 0x90 agrupado (va primero) y resto sin clonar el lote (vista subList)
        int idx = LegacyPipelineHandler.indexOfPlayStatus014(legacySubs);
        assertEquals(0, idx);
        List<byte[]> rest = LegacyPipelineHandler.restWithoutPlayStatus(legacySubs, idx);
        assertEquals(2, rest.size());
        assertSame(text, rest.get(0));
        assertSame(big, rest.get(1));

        // 0x90 en posicion intermedia: el resto conserva el orden sin el extraido
        List<byte[]> midOrder = List.of(text, playStatus, big);
        assertEquals(1, LegacyPipelineHandler.indexOfPlayStatus014(midOrder));
        List<byte[]> restMid = LegacyPipelineHandler.restWithoutPlayStatus(midOrder, 1);
        assertEquals(2, restMid.size());
        assertSame(text, restMid.get(0));
        assertSame(big, restMid.get(1));

        // Lote sin 0x90: no hay division
        assertEquals(-1, LegacyPipelineHandler.indexOfPlayStatus014(List.of(text, big)));

        // Frame 1: el 0x90 suelto sigue viajando directo (sin 0x92, sin zlib)
        byte[] playStatusBody = BatchCodec.encodeRakNetBatchBody(LegacyProtocol.PROTOCOL_70, List.of(playStatus), 6);
        assertArrayEquals(playStatus, playStatusBody);

        // Frame 2: el resto viaja comprimido en 0x92 sin perder ni duplicar paquetes
        byte[] restBody = BatchCodec.encodeRakNetBatchBody(LegacyProtocol.PROTOCOL_70, rest, 6);
        assertEquals(0x92, restBody[0] & 0xFF);
        List<byte[]> decoded = BatchCodec.decodeRakNetBatchBody(restBody, 6, LegacyProtocol.PROTOCOL_70, 4 * 1024 * 1024);
        assertEquals(2, decoded.size());
        assertArrayEquals(text, decoded.get(0));
        assertArrayEquals(big, decoded.get(1));
        for (byte[] sub : decoded) {
            assertNotEquals(0x90, sub[0] & 0xFF, "el 0x90 extraido no debe duplicarse en el 0x92");
        }

        // El 0x90 suelto tambien viaja directo en 41-44 (sin wrapper 0x8e, handler lo antepone desde 45)
        assertArrayEquals(playStatus, BatchCodec.encodeRakNetBatchBody(LegacyProtocol.PROTOCOL_41, List.of(playStatus), 6));
    }

    @Test
    void testBinaryLogin014NormalizationAndMotDecode() throws Exception {
        UUID uuid = UUID.fromString("12345678-1234-4321-8765-123456789abc");
        byte[] rawSkin = new byte[8192];
        for (int i = 0; i < rawSkin.length; i += 4) {
            rawSkin[i] = 0x10;
            rawSkin[i + 3] = (byte) 0xFF;
        }

        for (int proto : new int[]{41, 70}) {
            LegacyStream w = LegacyStream.writer(9000);
            w.writeByte(0x8F);
            w.writeString(LegacyProtocol.PROTOCOL_41, "Steve<014>");
            w.writeIntBE(proto);
            w.writeIntBE(proto);
            w.writeLongBE(987654321L);
            w.writeUUID(LegacyProtocol.PROTOCOL_41, uuid);
            w.writeString(LegacyProtocol.PROTOCOL_41, "127.0.0.1:19132");
            w.writeString(LegacyProtocol.PROTOCOL_41, "secret");
            w.writeString(LegacyProtocol.PROTOCOL_41, "Standard_Custom");
            w.writeShortBE(rawSkin.length);
            w.writeBytes(rawSkin);

            PacketTranslator.LoginSniffResult sniff = PacketTranslator.tryNormalizeLogin(w.toByteArray(), 41, 112);
            assertNotNull(sniff);
            assertEquals(proto, sniff.rawProtocol());
            assertEquals("Steve<014>", sniff.username());

            byte[] v113Raw = sniff.canonicalV113LoginPacket();
            assertEquals(0x01, v113Raw[0] & 0xFF);

            BinaryStream nukkitStream = new BinaryStream(v113Raw, 1);
            assertEquals(113, nukkitStream.getInt());
            assertEquals(0, nukkitStream.getByte());
            byte[] connPayload = nukkitStream.getByteArray();
            BinaryStream connStream = new BinaryStream(connPayload, 0);
            byte[] chainBytes = connStream.get(connStream.getLInt());
            byte[] skinJwtBytes = connStream.get(connStream.getLInt());

            JsonObject chainRoot = JsonParser.parseString(new String(chainBytes, StandardCharsets.UTF_8)).getAsJsonObject();
            String chainJwt = chainRoot.getAsJsonArray("chain").get(0).getAsString();
            String[] chainParts = chainJwt.split("\\.");
            assertEquals(3, chainParts.length);
            assertFalse(chainJwt.contains("="));
            JsonObject chainClaims = JsonParser.parseString(new String(Base64.getDecoder().decode(chainParts[1]), StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject extraData = chainClaims.getAsJsonObject("extraData");
            assertEquals("Steve<014>", extraData.get("displayName").getAsString());
            assertEquals(uuid.toString(), extraData.get("identity").getAsString());
            // Nukkit-MOT ChainValidationResult.createLegacyClaims exige "identityPublicKey" como String
            // en el nodo raiz (childAsType lanza IllegalStateException si falta -> kick invalidName).
            assertTrue(chainClaims.has("identityPublicKey"));
            assertTrue(chainClaims.get("identityPublicKey").isJsonPrimitive());
            assertEquals("", chainClaims.get("identityPublicKey").getAsString());

            String skinJwt = new String(skinJwtBytes, StandardCharsets.UTF_8);
            String[] skinParts = skinJwt.split("\\.");
            assertEquals(3, skinParts.length);
            assertFalse(skinJwt.contains("="));
            JsonObject skinClaims = JsonParser.parseString(new String(Base64.getDecoder().decode(skinParts[1]), StandardCharsets.UTF_8)).getAsJsonObject();
            assertEquals(987654321L, skinClaims.get("ClientRandomId").getAsLong());
            assertEquals("127.0.0.1:19132", skinClaims.get("ServerAddress").getAsString());
            assertEquals("Standard_Custom", skinClaims.get("SkinId").getAsString());
        }
    }

    @Test
    void testAddPlayerRemovePlayerAndMovePackets() {
        LegacySessionState state = new LegacySessionState(DUMMY_CHANNEL, null, 70);
        UUID playerUuid = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee");

        // AddPlayer outbound -> 0x96 con UUID BE
        LegacyStream addIn = LegacyStream.writer(64);
        addIn.writeByte(ProtocolInfo_v113.ADD_PLAYER_PACKET & 0xFF);
        addIn.writeUUID(playerUuid);
        addIn.writeString(LegacyProtocol.PROTOCOL_113, "Alex014");
        addIn.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, 42L);
        addIn.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 42L);
        addIn.writeVector3(LegacyProtocol.PROTOCOL_113, 10f, 64f, -5f);
        addIn.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 0f, 0f);
        addIn.writeFloatLE(0f);
        addIn.writeFloatLE(90f);
        addIn.writeFloatLE(90f);
        addIn.writeSlot(LegacyProtocol.PROTOCOL_113, LegacyStream.LegacySlot.AIR);
        addIn.writeUnsignedVarInt(0);

        PacketTranslator.OutboundResult addOut = PacketTranslator.translateOutbound(addIn.toByteArray(), LegacyProtocol.PROTOCOL_70, true, state);
        assertFalse(addOut.suppress());
        assertEquals(0x96, addOut.legacyPacket()[0] & 0xFF);
        LegacyStream addRead = LegacyStream.reader(addOut.legacyPacket(), 1, addOut.legacyPacket().length - 1);
        assertEquals(playerUuid, addRead.readUUID(LegacyProtocol.PROTOCOL_70));

        // RemoveEntity sobre ese player -> 0x97 RemovePlayerPacket
        LegacyStream remIn = LegacyStream.writer(8);
        remIn.writeByte(ProtocolInfo_v113.REMOVE_ENTITY_PACKET & 0xFF);
        remIn.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, 42L); // VarLong zigzag (post commit 98a0c7f)
        PacketTranslator.OutboundResult remPlayerOut = PacketTranslator.translateOutbound(remIn.toByteArray(), LegacyProtocol.PROTOCOL_70, true, state);
        assertEquals(0x97, remPlayerOut.legacyPacket()[0] & 0xFF);
        LegacyStream remRead = LegacyStream.reader(remPlayerOut.legacyPacket(), 1, remPlayerOut.legacyPacket().length - 1);
        assertEquals(42L, remRead.readLongBE());
        assertEquals(playerUuid, remRead.readUUID(LegacyProtocol.PROTOCOL_70));

        // RemoveEntity sobre entidad no jugador -> 0x99 RemoveEntityPacket
        LegacyStream remMob = LegacyStream.writer(8);
        remMob.writeByte(ProtocolInfo_v113.REMOVE_ENTITY_PACKET & 0xFF);
        remMob.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, 99L); // VarLong zigzag (post commit 98a0c7f)
        PacketTranslator.OutboundResult remMobOut = PacketTranslator.translateOutbound(remMob.toByteArray(), LegacyProtocol.PROTOCOL_70, true, state);
        assertEquals(0x99, remMobOut.legacyPacket()[0] & 0xFF);

        // MoveEntity -> 0x9C con entityCount=1 + floatBE yaw/headYaw/pitch
        LegacyStream mvEnt = LegacyStream.writer(32);
        mvEnt.writeByte(ProtocolInfo_v113.MOVE_ENTITY_PACKET & 0xFF);
        mvEnt.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 99L);
        mvEnt.writeVector3(LegacyProtocol.PROTOCOL_113, 1f, 2f, 3f);
        mvEnt.writeByte(64);  // 90 deg pitch
        mvEnt.writeByte(128); // 180 deg yaw
        mvEnt.writeByte(128); // 180 deg headYaw
        mvEnt.writeByte(1);
        PacketTranslator.OutboundResult mvEntOut = PacketTranslator.translateOutbound(mvEnt.toByteArray(), LegacyProtocol.PROTOCOL_45, true);
        assertEquals(0x9C, mvEntOut.legacyPacket()[0] & 0xFF);
        LegacyStream mvRead = LegacyStream.reader(mvEntOut.legacyPacket(), 1, mvEntOut.legacyPacket().length - 1);
        assertEquals(1, mvRead.readIntBE());
        assertEquals(99L, mvRead.readLongBE());
        mvRead.readVector3(LegacyProtocol.PROTOCOL_45);
        assertEquals(180f, mvRead.readFloatBE(), 0.5f);
        assertEquals(180f, mvRead.readFloatBE(), 0.5f);
        assertEquals(90f, mvRead.readFloatBE(), 0.5f);

        // MovePlayer -> mode 2->1 (RESET) y UpdateBlock recordCount=1
        LegacyStream mvPly = LegacyStream.writer(48);
        mvPly.writeByte(ProtocolInfo_v113.MOVE_PLAYER_PACKET & 0xFF);
        mvPly.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 42L);
        mvPly.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 64f, 0f);
        mvPly.writeFloatLE(0f);
        mvPly.writeFloatLE(0f);
        mvPly.writeFloatLE(0f);
        mvPly.writeByte(2); // MODE_TELEPORT
        mvPly.writeBoolean(true);
        PacketTranslator.OutboundResult mvPlyOut = PacketTranslator.translateOutbound(mvPly.toByteArray(), LegacyProtocol.PROTOCOL_60, true);
        assertEquals(0x9D, mvPlyOut.legacyPacket()[0] & 0xFF);
        LegacyStream mvPlyRead = LegacyStream.reader(mvPlyOut.legacyPacket(), 1, mvPlyOut.legacyPacket().length - 1);
        mvPlyRead.readLongBE();
        mvPlyRead.readVector3(LegacyProtocol.PROTOCOL_60);
        mvPlyRead.readFloatBE(); mvPlyRead.readFloatBE(); mvPlyRead.readFloatBE();
        assertEquals(1, mvPlyRead.readByte());
    }

    @Test
    void testInbound014MovePlayerWithInternalWrapper0x8e() {
        // El cliente 0.14 real antepone el byte de wrapper 0x8e a CADA sub-paquete dentro del
        // BatchPacket 0x92 (Nukkit-Retro Network.java:218-227: pid=buf[1], dataOffset=2;
        // VeoZax Legacy014BatchDecoder.php:84-86). Formato MovePlayer 0.14:
        // [eid longBE][x/y/z floatBE][yaw/headYaw/pitch floatBE][mode byte][onGround byte]
        LegacyStream mv = LegacyStream.writer(48);
        mv.writeByte(0x8e); // wrapper interno del sub-paquete 0.14
        mv.writeByte(0x9D); // MovePlayerPacket 0.14 (PacketsIds70::MOVE_PLAYER_PACKET)
        mv.writeLongBE(42L);
        mv.writeFloatBE(10.5f);
        mv.writeFloatBE(64.25f);
        mv.writeFloatBE(-3.5f);
        mv.writeFloatBE(90f);   // yaw
        mv.writeFloatBE(135f);  // headYaw
        mv.writeFloatBE(-15f);  // pitch
        mv.writeByte(0);        // MODE_NORMAL
        mv.writeBoolean(true);  // onGround
        PacketTranslator.InboundResult res = PacketTranslator.translateInbound(mv.toByteArray(), LegacyProtocol.PROTOCOL_70);
        assertFalse(res.suppress());
        byte[] canonical = res.canonicalPacket();
        assertNotNull(canonical);
        assertEquals(ProtocolInfo_v113.MOVE_PLAYER_PACKET & 0xFF, canonical[0] & 0xFF);
        LegacyStream r = LegacyStream.reader(canonical, 1, canonical.length - 1);
        assertEquals(42L, r.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113));
        assertArrayEquals(new float[]{10.5f, 64.25f, -3.5f}, r.readVector3(LegacyProtocol.PROTOCOL_113), 0.0001f);
        assertEquals(-15f, r.readFloatLE(), 0.0001f); // v113 ordena pitch, yaw, headYaw
        assertEquals(90f, r.readFloatLE(), 0.0001f);
        assertEquals(135f, r.readFloatLE(), 0.0001f);
        assertEquals(0, r.readByte());                 // MODE_NORMAL
        assertTrue(r.readBoolean());                   // onGround
        assertEquals(0L, r.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113)); // ridingEid sintetico
        assertTrue(r.eof());                           // mode != 2 -> sin teleportCause/Item

        // 0.14 MODE_ROTATION (2) -> v113 MODE_PITCH (3) con wrapper interno (protocolo 45)
        LegacyStream rot = LegacyStream.writer(48);
        rot.writeByte(0x8e);
        rot.writeByte(0x9D);
        rot.writeLongBE(42L);
        rot.writeFloatBE(10.5f);
        rot.writeFloatBE(64.25f);
        rot.writeFloatBE(-3.5f);
        rot.writeFloatBE(90f);
        rot.writeFloatBE(135f);
        rot.writeFloatBE(-15f);
        rot.writeByte(2);       // MODE_ROTATION 0.14
        rot.writeBoolean(false);
        PacketTranslator.InboundResult rotRes = PacketTranslator.translateInbound(rot.toByteArray(), LegacyProtocol.PROTOCOL_45);
        assertFalse(rotRes.suppress());
        assertEquals(ProtocolInfo_v113.MOVE_PLAYER_PACKET & 0xFF, rotRes.canonicalPacket()[0] & 0xFF);
        LegacyStream rotRead = LegacyStream.reader(rotRes.canonicalPacket(), 1, rotRes.canonicalPacket().length - 1);
        rotRead.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113);
        rotRead.readVector3(LegacyProtocol.PROTOCOL_113);
        rotRead.readFloatLE(); rotRead.readFloatLE(); rotRead.readFloatLE();
        assertEquals(3, rotRead.readByte()); // v113 MODE_PITCH
        assertFalse(rotRead.readBoolean());
        assertEquals(0L, rotRead.readEntityRuntimeId(LegacyProtocol.PROTOCOL_113));

        // Sin wrapper interno (formato que tambien usa RakLibInterface de VeoZax, pid en byte 0)
        // debe seguir funcionando: compatibilidad con ambas variantes de cliente.
        LegacyStream plain = LegacyStream.writer(48);
        plain.writeByte(0x9D);
        plain.writeLongBE(42L);
        plain.writeFloatBE(1f);
        plain.writeFloatBE(2f);
        plain.writeFloatBE(3f);
        plain.writeFloatBE(0f);
        plain.writeFloatBE(0f);
        plain.writeFloatBE(0f);
        plain.writeByte(0);
        plain.writeBoolean(false);
        PacketTranslator.InboundResult plainRes = PacketTranslator.translateInbound(plain.toByteArray(), LegacyProtocol.PROTOCOL_60);
        assertFalse(plainRes.suppress());
        assertEquals(ProtocolInfo_v113.MOVE_PLAYER_PACKET & 0xFF, plainRes.canonicalPacket()[0] & 0xFF);

        // Un sub-paquete [0x8e] aislado (1 byte) no debe desencajar el offset
        PacketTranslator.InboundResult lone = PacketTranslator.translateInbound(new byte[]{(byte) 0x8e}, LegacyProtocol.PROTOCOL_70);
        assertTrue(lone.suppress());

        // End-to-end: batch 0x92 real del cliente 0.14 (intBE framing + zlib) con dos sub-paquetes
        // con wrapper interno: MovePlayer (0x9d) + RequestChunkRadius (0xc8), ambos deben traducirse.
        try {
            LegacyStream radiusSub = LegacyStream.writer(16);
            radiusSub.writeByte(0x8e);
            radiusSub.writeByte(0xC8); // RequestChunkRadiusPacket 0.14
            radiusSub.writeIntBE(8);
            java.util.List<byte[]> rawSubs = new ArrayList<>(2);
            rawSubs.add(mv.toByteArray());
            rawSubs.add(radiusSub.toByteArray());
            byte[] raw = BatchCodec.packSubPackets(rawSubs, true);
            byte[] compressed = BatchCodec.deflateZlib(raw, 7);
            LegacyStream batchBody = LegacyStream.writer(compressed.length + 8);
            batchBody.writeByte(0x92);
            batchBody.writeIntBE(compressed.length);
            batchBody.writeBytes(compressed);
            List<byte[]> unpacked = BatchCodec.decodeRakNetBatchBody(
                    batchBody.toByteArray(), 6, LegacyProtocol.PROTOCOL_70, 4 * 1024 * 1024);
            assertEquals(2, unpacked.size());
            PacketTranslator.InboundResult mvRes = PacketTranslator.translateInbound(unpacked.get(0), LegacyProtocol.PROTOCOL_70);
            assertFalse(mvRes.suppress());
            assertEquals(ProtocolInfo_v113.MOVE_PLAYER_PACKET & 0xFF, mvRes.canonicalPacket()[0] & 0xFF);
            PacketTranslator.InboundResult radRes = PacketTranslator.translateInbound(unpacked.get(1), LegacyProtocol.PROTOCOL_70);
            assertFalse(radRes.suppress());
            assertEquals(ProtocolInfo_v113.REQUEST_CHUNK_RADIUS_PACKET & 0xFF, radRes.canonicalPacket()[0] & 0xFF);
        } catch (Exception e) {
            fail("Batch 0.14 con wrapper interno fallo: " + e.getMessage());
        }
    }

    @Test
    void testInbound014VariantsTextRemoveBlockUseItemPlayerInput() {
        // TextPopup (tipo 3 con 2 strings) y Tip (tipo 4 -> v113 TYPE_TIP=5)
        LegacyStream txtIn = LegacyStream.writer(32);
        txtIn.writeByte(0x93);
        txtIn.writeByte(4);
        txtIn.writeString(LegacyProtocol.PROTOCOL_41, "");
        txtIn.writeString(LegacyProtocol.PROTOCOL_41, "Hola 0.14");
        PacketTranslator.InboundResult txtRes = PacketTranslator.translateInbound(txtIn.toByteArray(), LegacyProtocol.PROTOCOL_41);
        assertFalse(txtRes.suppress());
        assertEquals(TextPacket.TYPE_TIP, txtRes.canonicalPacket()[1] & 0xFF);

        // RemoveBlock 12-byte Nukkit-Retro
        LegacyStream rbRetro = LegacyStream.writer(16);
        rbRetro.writeByte(0x9E);
        rbRetro.writeIntBE(12);
        rbRetro.writeIntBE(64);
        rbRetro.writeIntBE(-8);
        PacketTranslator.InboundResult rbRes = PacketTranslator.translateInbound(rbRetro.toByteArray(), LegacyProtocol.PROTOCOL_46);
        assertEquals(ProtocolInfo_v113.REMOVE_BLOCK_PACKET & 0xFF, rbRes.canonicalPacket()[0] & 0xFF);
        LegacyStream rbRead = LegacyStream.reader(rbRes.canonicalPacket(), 1, rbRes.canonicalPacket().length - 1);
        assertArrayEquals(new int[]{12, 64, -8}, rbRead.readBlockPosition(LegacyProtocol.PROTOCOL_113));

        // UseItem sin intBE slot (VeoZax p70)
        LegacyStream uiVeo = LegacyStream.writer(64);
        uiVeo.writeByte(0xAA);
        uiVeo.writeIntBE(1); uiVeo.writeIntBE(64); uiVeo.writeIntBE(2);
        uiVeo.writeByte(1);
        uiVeo.writeVector3(LegacyProtocol.PROTOCOL_70, 0.5f, 1.0f, 0.5f);
        uiVeo.writeVector3(LegacyProtocol.PROTOCOL_70, 1.5f, 66.0f, 2.5f);
        uiVeo.writeSlot(LegacyProtocol.PROTOCOL_70, new LegacyStream.LegacySlot(1, 0, 1, new byte[0], new String[0], new String[0]));
        PacketTranslator.InboundResult uiRes = PacketTranslator.translateInbound(uiVeo.toByteArray(), LegacyProtocol.PROTOCOL_70);
        assertFalse(uiRes.suppress());
        assertEquals(ProtocolInfo_v113.USE_ITEM_PACKET & 0xFF, uiRes.canonicalPacket()[0] & 0xFF);

        // PlayerInput 1-byte bitflags
        LegacyStream piIn = LegacyStream.writer(16);
        piIn.writeByte(0xBE);
        piIn.writeFloatBE(0.5f);
        piIn.writeFloatBE(-0.25f);
        piIn.writeByte(0x80 | 0x40);
        PacketTranslator.InboundResult piRes = PacketTranslator.translateInbound(piIn.toByteArray(), LegacyProtocol.PROTOCOL_70);
        LegacyStream piRead = LegacyStream.reader(piRes.canonicalPacket(), 1, piRes.canonicalPacket().length - 1);
        assertEquals(0.5f, piRead.readFloatLE(), 0.001f);
        assertEquals(-0.25f, piRead.readFloatLE(), 0.001f);
        assertTrue(piRead.readBoolean());
        assertTrue(piRead.readBoolean());
    }

    @Test
    void test015PlusFiltersDowngradesCreativeUnionAndChunks() throws IOException {
        // Bloques 0.15+ -> 4:0 / 5:0 (piston extension -> PLANKS, no AIR)
        assertEquals((4 << 8), LegacyContentMapper.mapBlockAndMeta(29, 0, LegacyProtocol.PROTOCOL_70));
        assertEquals((4 << 8), LegacyContentMapper.mapBlockAndMeta(33, 2, LegacyProtocol.PROTOCOL_70));
        // PISTON_HEAD/extension (34) -> PLANKS (5) en 0.14.x; el brazo moderno 472 tambien termina en planks
        assertEquals((5 << 8), LegacyContentMapper.mapBlockAndMeta(34, 0, LegacyProtocol.PROTOCOL_41));
        assertEquals((5 << 8), LegacyContentMapper.mapBlockAndMeta(34, 3, LegacyProtocol.PROTOCOL_70));
        assertEquals((5 << 8), LegacyContentMapper.mapBlockAndMeta(472, 3, LegacyProtocol.PROTOCOL_70));
        assertEquals((4 << 8), LegacyContentMapper.mapBlockAndMeta(251, 0, LegacyProtocol.PROTOCOL_70));
        // En 0.15.x (80) deben seguir siendo validos! (los pistones existen desde 0.15.0)
        assertEquals((29 << 8), LegacyContentMapper.mapBlockAndMeta(29, 0, LegacyProtocol.PROTOCOL_80));
        assertEquals((34 << 8) | 3, LegacyContentMapper.mapBlockAndMeta(472, 3, LegacyProtocol.PROTOCOL_80));

        // Items 0.15+ filtrados < 80
        assertEquals(0, LegacyContentMapper.mapSlotOutbound(new LegacyStream.LegacySlot(262, 6, 1, new byte[0], new String[0], new String[0]), LegacyProtocol.PROTOCOL_70, false).id());
        assertEquals(0, LegacyContentMapper.mapSlotOutbound(new LegacyStream.LegacySlot(420, 0, 1, new byte[0], new String[0], new String[0]), LegacyProtocol.PROTOCOL_70, false).id());
        assertEquals(0, LegacyContentMapper.mapSlotOutbound(new LegacyStream.LegacySlot(423, 0, 1, new byte[0], new String[0], new String[0]), LegacyProtocol.PROTOCOL_70, false).id());
        assertNull(LegacyContentMapper.mapSlotOutbound(new LegacyStream.LegacySlot(262, 6, 1, new byte[0], new String[0], new String[0]), LegacyProtocol.PROTOCOL_70, true));
        assertNull(LegacyContentMapper.mapSlotOutbound(new LegacyStream.LegacySlot(420, 0, 1, new byte[0], new String[0], new String[0]), LegacyProtocol.PROTOCOL_70, true));
        assertNull(LegacyContentMapper.mapSlotOutbound(new LegacyStream.LegacySlot(423, 0, 1, new byte[0], new String[0], new String[0]), LegacyProtocol.PROTOCOL_70, true));
        assertNotNull(LegacyContentMapper.mapSlotOutbound(new LegacyStream.LegacySlot(420, 0, 1, new byte[0], new String[0], new String[0]), LegacyProtocol.PROTOCOL_80, false));

        // Entidades 0.15+ degradadas < 80; WitherSkeleton (48) -> Skeleton (34): el cliente 0.14.x
        // NO conoce la entidad 48 (REA en libminecraftpe014.so: la tabla de mobs del binario solo
        // tiene "Skeleton", clase 8Skeleton con enum SkeletonType; ver testWitherSkeletonVariant)
        assertEquals(11, LegacyContentMapper.mapEntityTypeOutbound(23, LegacyProtocol.PROTOCOL_70));
        assertEquals(34, LegacyContentMapper.mapEntityTypeOutbound(46, LegacyProtocol.PROTOCOL_70));
        assertEquals(34, LegacyContentMapper.mapEntityTypeOutbound(48, LegacyProtocol.PROTOCOL_70));
        assertEquals(32, LegacyContentMapper.mapEntityTypeOutbound(47, LegacyProtocol.PROTOCOL_70));
        assertNull(LegacyContentMapper.mapAttributeNameOutbound("minecraft:horse.jump_strength", LegacyProtocol.PROTOCOL_70));
        assertEquals("horse.jumpStrength", LegacyContentMapper.mapAttributeNameOutbound("minecraft:horse.jump_strength", LegacyProtocol.PROTOCOL_80));

        // Creativo 0.14.x en ContainerSetContent (0x79): FILTRADO DINAMICO de la lista v113 que envia
        // Nukkit-MOT (dump real via Item.getCreativeItems(113): 1029 items / 889 unicos). mapSlotOutbound
        // conserva los bloques/items/spawn eggs validos de 0.14.x EN EL ORDEN upstream (incluye items
        // validos que el creativo vanilla 0.14 no listaba: pociones y brew de 0.12.1, rieles/redstone de
        // 0.13/0.14, mushroom stew, pescado 349:1..3/460..463, conejo 411..415, item frame 389, repeater 356,
        // comparator 404, hopper 410, cauldron 380, mapas 395, cabezas 397:0..4, manzana encantada 466,
        // coarse dirt 3:1, monster egg 97, grass path 198, flores dobles 175, etc.) y elimina los 0.15.0+.
        // Referencias: Nukkit-Retro ProtocolInfo.java:115-119 (todo 0.14.x comparte el pool creativo 60),
        // creativeitems60.json (creativo vanilla 0.14) y Multiversion-014 creative_items/81 (binario 0.15.0).
        List<int[]> keep = List.of(
                // Vanilla 0.14 (creativeitems60.json)
                new int[]{4, 0}, new int[]{98, 0}, new int[]{48, 0}, new int[]{35, 0}, new int[]{324, 0},
                new int[]{330, 0}, new int[]{349, 1}, new int[]{458, 0}, new int[]{383, 15}, new int[]{383, 32},
                new int[]{383, 17},
                // Validos 0.14 fuera del creativo vanilla: bloques (0.9.0..0.14.0)
                new int[]{3, 1}, new int[]{60, 0}, new int[]{66, 0}, new int[]{27, 0}, new int[]{28, 0},
                new int[]{23, 0}, new int[]{25, 0}, new int[]{69, 0}, new int[]{70, 0}, new int[]{72, 0},
                new int[]{76, 0}, new int[]{77, 0}, new int[]{123, 0}, new int[]{125, 0}, new int[]{126, 0},
                new int[]{131, 0}, new int[]{143, 0}, new int[]{146, 0}, new int[]{147, 0}, new int[]{148, 0},
                new int[]{151, 0}, new int[]{97, 0}, new int[]{99, 14}, new int[]{100, 14}, new int[]{165, 0},
                new int[]{179, 0}, new int[]{180, 0}, new int[]{182, 0}, new int[]{175, 0}, new int[]{198, 0},
                // Validos 0.14 fuera del creativo vanilla: items (0.11..0.14.0)
                new int[]{282, 0}, new int[]{333, 0}, new int[]{333, 5}, new int[]{342, 0}, new int[]{356, 0}, new int[]{367, 0},
                new int[]{369, 0}, new int[]{370, 0}, new int[]{372, 0}, new int[]{373, 5}, new int[]{373, 35},
                new int[]{374, 0}, new int[]{375, 0}, new int[]{376, 0}, new int[]{377, 0}, new int[]{378, 0},
                new int[]{380, 0}, new int[]{382, 0}, new int[]{384, 0}, new int[]{389, 0}, new int[]{394, 0},
                new int[]{395, 0}, new int[]{396, 0}, new int[]{404, 0}, new int[]{407, 0}, new int[]{408, 0},
                new int[]{410, 0}, new int[]{411, 0}, new int[]{412, 0}, new int[]{413, 0}, new int[]{414, 0},
                new int[]{415, 0}, new int[]{457, 0}, new int[]{459, 0}, new int[]{460, 0}, new int[]{461, 0},
                new int[]{462, 0}, new int[]{463, 0}, new int[]{466, 0}, new int[]{329, 0},
                // Spawn eggs de mobs nativos de 0.14.x (Nukkit-Retro entity/passive + entity/mob)
                new int[]{383, 10}, new int[]{383, 11}, new int[]{383, 22}, new int[]{383, 33}, new int[]{383, 45});
        // 0.15.0+ (Pocket Edition v0.15.0 alpha + binario MySoft 81) y 1.0.x/1.1.x: EXCLUIDOS
        List<int[]> drop = List.of(
                new int[]{262, 6}, new int[]{385, 0},
                new int[]{398, 0}, new int[]{416, 0}, new int[]{417, 0}, new int[]{418, 0}, new int[]{419, 0},
                new int[]{420, 0}, new int[]{421, 0}, new int[]{423, 0}, new int[]{424, 0}, new int[]{427, 0},
                new int[]{428, 0}, new int[]{429, 0}, new int[]{430, 0}, new int[]{431, 0},
                new int[]{29, 0}, new int[]{33, 0}, new int[]{34, 0}, new int[]{251, 0},
                new int[]{383, 23}, new int[]{383, 24}, new int[]{383, 25}, new int[]{383, 26}, new int[]{383, 27},
                new int[]{383, 28}, new int[]{383, 29}, new int[]{383, 46}, new int[]{383, 47}, new int[]{383, 49},
                new int[]{383, 50}, new int[]{383, 54}, new int[]{383, 55}, new int[]{383, 57}, new int[]{383, 104},
                new int[]{383, 105}, new int[]{383, 121}, new int[]{383, 130},
                new int[]{368, 0}, new int[]{381, 0}, new int[]{426, 0}, new int[]{432, 0}, new int[]{437, 0},
                new int[]{441, 0}, new int[]{444, 0}, new int[]{445, 0}, new int[]{450, 0}, new int[]{452, 0},
                new int[]{208, 0}, new int[]{218, 0}, new int[]{236, 0}, new int[]{241, 0}, new int[]{355, 1},
                new int[]{395, 2}, new int[]{397, 5}, new int[]{464, 0}, new int[]{500, 0});
        // 464 (dried kelp, 1.4+) y 500 (disco 13, 1.2+) hoy los excluye el CORE de Nukkit-MOT,
        // degradandolos a AIR en el origen v113 (isLegacy113ItemId + ItemRecord.isSupportedOn,
        // commits 998b00b y 86827c8); el resto de esta lista lo sigue excluyendo Craftsmine via
        // sus gates de destino intactos (before80/before92/before110, huevos por entidad, bloques).
        // Entrada intercalada (drops entre keeps) para verificar que el filtro conserva el orden upstream
        List<int[]> creativeInput = new ArrayList<>(keep.size() + drop.size());
        int dropIdx = 0;
        for (int i = 0; i < keep.size(); i++) {
            creativeInput.add(keep.get(i));
            if (i % 7 == 6 && dropIdx < drop.size()) {
                creativeInput.add(drop.get(dropIdx++));
            }
        }
        while (dropIdx < drop.size()) {
            creativeInput.add(drop.get(dropIdx++));
        }

        LegacyStream creativeIn = LegacyStream.writer(64);
        creativeIn.writeByte(ProtocolInfo_v113.CONTAINER_SET_CONTENT_PACKET & 0xFF);
        creativeIn.writeUnsignedVarInt(0x79);
        creativeIn.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, -1L);
        creativeIn.writeUnsignedVarInt(creativeInput.size());
        for (int[] e : creativeInput) {
            if ((e[0] == 464 && e[1] == 0) || (e[0] == 500 && e[1] == 0)) {
                // Stream v113 REAL que Craftsmine recibe hoy: el core ya degrado estos ids a AIR
                // en el origen, y Craftsmine los omite del listado creativo (PacketTranslator solo
                // conserva mapped.id() > 0), igual que hacia el filtro propio antiguo: el resultado
                // para el cliente 0.14.x es exactamente el mismo que antes del fix.
                creativeIn.writeSlot(LegacyProtocol.PROTOCOL_113, LegacyStream.LegacySlot.AIR);
            } else {
                creativeIn.writeSlot(LegacyProtocol.PROTOCOL_113,
                        new LegacyStream.LegacySlot(e[0], e[1], 1, new byte[0], new String[0], new String[0]));
            }
        }
        creativeIn.writeUnsignedVarInt(0);

        PacketTranslator.OutboundResult creativeOut = PacketTranslator.translateOutbound(creativeIn.toByteArray(), LegacyProtocol.PROTOCOL_70, true);
        assertFalse(creativeOut.suppress());
        assertEquals(0xB9, creativeOut.legacyPacket()[0] & 0xFF);
        LegacyStream cRead = LegacyStream.reader(creativeOut.legacyPacket(), 1, creativeOut.legacyPacket().length - 1);
        assertEquals(0x79, cRead.readByte());
        int count = cRead.readShortBE();
        assertEquals(keep.size(), count, "El creativo 0.14.x dinamico conserva exactamente los items validos");
        List<Integer> outKeys = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            LegacyStream.LegacySlot s = cRead.readSlot(LegacyProtocol.PROTOCOL_70);
            outKeys.add((s.id() << 16) | (s.meta() & 0xFFFF));
        }
        List<Integer> expectedKeys = new ArrayList<>(keep.size());
        for (int[] e : keep) {
            expectedKeys.add((e[0] << 16) | e[1]);
        }
        assertEquals(expectedKeys, outKeys, "Orden upstream preservado: filtrado puro sin reordenar la lista");
        for (int[] d : drop) {
            assertFalse(outKeys.contains((d[0] << 16) | d[1]),
                    "Item 0.15+/1.x " + d[0] + ":" + d[1] + " no debe llegar al creativo 0.14.x");
        }
        // Eggs explicitos del pedido: Horse 23 / Donkey 24 / Mule 25 / Stray 46 / Husk 47 excluidos;
        // Witch 45 nativo conservado. WitherSkeleton 48 tambien excluido: el huevo viaja con el meta 48
        // que el cliente 0.14.x no conoce (el fix lo representa como Skeleton 34 + metadata de variante
        // al generarse la entidad, no via huevo de aparicion).
        assertFalse(outKeys.contains((383 << 16) | 23));
        assertFalse(outKeys.contains((383 << 16) | 24));
        assertFalse(outKeys.contains((383 << 16) | 25));
        assertFalse(outKeys.contains((383 << 16) | 46));
        assertFalse(outKeys.contains((383 << 16) | 47));
        assertFalse(outKeys.contains((383 << 16) | 48));
        assertTrue(outKeys.contains((383 << 16) | 45));

        // Mismo filtrado dinamico en el protocolo mas bajo del rango (41): sin diferencias de pool
        // (Nukkit-Retro ProtocolInfo.java:115-119: 45/46/60/70 -> pool 60)
        LegacyStream p41In = LegacyStream.writer(64);
        p41In.writeByte(ProtocolInfo_v113.CONTAINER_SET_CONTENT_PACKET & 0xFF);
        p41In.writeUnsignedVarInt(0x79);
        p41In.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, -1L);
        p41In.writeUnsignedVarInt(4);
        p41In.writeSlot(LegacyProtocol.PROTOCOL_113, new LegacyStream.LegacySlot(4, 0, 1, new byte[0], new String[0], new String[0]));
        p41In.writeSlot(LegacyProtocol.PROTOCOL_113, new LegacyStream.LegacySlot(420, 0, 1, new byte[0], new String[0], new String[0]));
        p41In.writeSlot(LegacyProtocol.PROTOCOL_113, new LegacyStream.LegacySlot(383, 46, 1, new byte[0], new String[0], new String[0]));
        p41In.writeSlot(LegacyProtocol.PROTOCOL_113, new LegacyStream.LegacySlot(383, 32, 1, new byte[0], new String[0], new String[0]));
        p41In.writeUnsignedVarInt(0);
        PacketTranslator.OutboundResult p41Out = PacketTranslator.translateOutbound(p41In.toByteArray(), LegacyProtocol.PROTOCOL_41, true);
        assertFalse(p41Out.suppress());
        LegacyStream p41Read = LegacyStream.reader(p41Out.legacyPacket(), 1, p41Out.legacyPacket().length - 1);
        assertEquals(0x79, p41Read.readByte());
        assertEquals(2, p41Read.readShortBE());
        assertEquals(4, p41Read.readSlot(LegacyProtocol.PROTOCOL_41).id());
        assertEquals(383, p41Read.readSlot(LegacyProtocol.PROTOCOL_41).id());

        // Libros encantados (403) en creativo: se conservan solo con encantamientos validos de 0.14.x
        // (LegacyNbtConverter.java:304-313: id <= 24 en < 110; Mending 26 es 1.1.x)
        CompoundTag sharpBook = new CompoundTag();
        ListTag<CompoundTag> sharpEnch = new ListTag<>("ench");
        CompoundTag sharpEntry = new CompoundTag();
        sharpEntry.put("id", new ShortTag("id", (short) 9));
        sharpEntry.put("lvl", new ShortTag("lvl", (short) 1));
        sharpEnch.add(sharpEntry);
        sharpBook.putList(sharpEnch);
        byte[] sharpNbt = NBTIO.write(sharpBook, ByteOrder.LITTLE_ENDIAN, false);
        assertNotNull(LegacyContentMapper.mapSlotOutbound(
                new LegacyStream.LegacySlot(403, 0, 1, sharpNbt, new String[0], new String[0]),
                LegacyProtocol.PROTOCOL_70, true));

        CompoundTag mendingBook = new CompoundTag();
        ListTag<CompoundTag> mendingEnch = new ListTag<>("ench");
        CompoundTag mendingEntry = new CompoundTag();
        mendingEntry.put("id", new ShortTag("id", (short) 26));
        mendingEntry.put("lvl", new ShortTag("lvl", (short) 1));
        mendingEnch.add(mendingEntry);
        mendingBook.putList(mendingEnch);
        byte[] mendingNbt = NBTIO.write(mendingBook, ByteOrder.LITTLE_ENDIAN, false);
        assertNull(LegacyContentMapper.mapSlotOutbound(
                new LegacyStream.LegacySlot(403, 0, 1, mendingNbt, new String[0], new String[0]),
                LegacyProtocol.PROTOCOL_70, true));

        // barcas de madera (333:1..5) y puertas 427..431: exclusivos del binario 0.15.0
        assertNull(LegacyContentMapper.mapSlotOutbound(new LegacyStream.LegacySlot(427, 0, 1, new byte[0], new String[0], new String[0]), LegacyProtocol.PROTOCOL_70, true));
        assertEquals(0, LegacyContentMapper.mapSlotOutbound(new LegacyStream.LegacySlot(427, 0, 1, new byte[0], new String[0], new String[0]), LegacyProtocol.PROTOCOL_70, false).id());
        assertNotNull(LegacyContentMapper.mapSlotOutbound(new LegacyStream.LegacySlot(329, 0, 1, new byte[0], new String[0], new String[0]), LegacyProtocol.PROTOCOL_80, true));
        assertNotNull(LegacyContentMapper.mapSlotOutbound(new LegacyStream.LegacySlot(427, 0, 1, new byte[0], new String[0], new String[0]), LegacyProtocol.PROTOCOL_80, true));

        // ChunkTranslator degrada Piston (33) -> Cobblestone (4) y elimina PistonArm tile entity
        LegacyStream subChunk = LegacyStream.writer(10300);
        subChunk.writeByte(1); // 1 subchunk
        subChunk.writeByte(0); // version 0
        byte[] ids = new byte[4096];
        ids[0] = 33; // Sticky/Piston block at (0,0,0)
        subChunk.writeBytes(ids);
        subChunk.writeBytes(new byte[2048]);
        subChunk.writeBytes(new byte[2048]);
        subChunk.writeBytes(new byte[2048]);
        subChunk.writeBytes(new byte[512]);
        subChunk.writeBytes(new byte[256]);
        subChunk.writeByte(0);
        subChunk.writeVarInt(0);
        byte[] pistonNbt = NBTIO.write(new CompoundTag().putString("id", "PistonArm").putInt("x", 0).putInt("y", 0).putInt("z", 0), ByteOrder.LITTLE_ENDIAN, true);
        subChunk.writeBytes(pistonNbt);

        LegacyStream chunkPkt = LegacyStream.writer(11000);
        chunkPkt.writeByte(ProtocolInfo_v113.FULL_CHUNK_DATA_PACKET & 0xFF);
        chunkPkt.writeVarInt(0);
        chunkPkt.writeVarInt(0);
        chunkPkt.writeByteArray(LegacyProtocol.PROTOCOL_113, subChunk.toByteArray());

        PacketTranslator.OutboundResult chunkOut = PacketTranslator.translateOutbound(chunkPkt.toByteArray(), LegacyProtocol.PROTOCOL_70, true);
        assertEquals(0xBF, chunkOut.legacyPacket()[0] & 0xFF);
        LegacyStream chRead = LegacyStream.reader(chunkOut.legacyPacket(), 1, chunkOut.legacyPacket().length - 1);
        assertEquals(0, chRead.readIntBE());
        assertEquals(0, chRead.readIntBE());
        assertEquals(0, chRead.readByte()); // ORDER_COLUMNS
        byte[] colData = chRead.readByteArray(LegacyProtocol.PROTOCOL_70);
        assertEquals(4, colData[0] & 0xFF); // Piston -> Cobblestone (4)
        assertEquals(83204, colData.length); // PistonArm eliminado -> sin bytes de tile entity al final
    }

    @Test
    void testPre80InventoryWindowKeeps45SlotsWithHotbar() {
        // Nukkit-Retro PlayerInventory.java:392-420 envia 36 slots reales + 9 vacios ("PE is stupid
        // and shows 9 less slots than you send it") y hotbar con offset +9; 0.14.x debe recibir los
        // 45 slots COMPLETOS (el recorte a 36 es solo de 0.15.x 80..89).
        LegacyStream inv = LegacyStream.writer(512);
        inv.writeByte(ProtocolInfo_v113.CONTAINER_SET_CONTENT_PACKET & 0xFF);
        inv.writeUnsignedVarInt(0);
        inv.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, 1L);
        inv.writeUnsignedVarInt(45);
        for (int i = 0; i < 45; i++) {
            inv.writeSlot(LegacyProtocol.PROTOCOL_113, LegacyStream.LegacySlot.AIR);
        }
        inv.writeUnsignedVarInt(9);
        for (int i = 0; i < 9; i++) {
            inv.writeVarInt(i + 9);
        }

        PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(inv.toByteArray(), LegacyProtocol.PROTOCOL_70, true);
        assertFalse(out.suppress());
        assertEquals(0xB9, out.legacyPacket()[0] & 0xFF);
        LegacyStream r = LegacyStream.reader(out.legacyPacket(), 1, out.legacyPacket().length - 1);
        assertEquals(0, r.readByte());
        assertEquals(45, r.readShortBE());
        for (int i = 0; i < 45; i++) {
            assertEquals(0, r.readSlot(LegacyProtocol.PROTOCOL_70).id());
        }
        assertEquals(9, r.readShortBE());
        for (int i = 0; i < 9; i++) {
            assertEquals(i + 9, r.readIntBE());
        }
        assertEquals(0, r.remaining());
    }

    @Test
    void testPre80ContainerOpenSanitizesUnknownTypesAndAppendsEntityId() {
        // 0.14.x ContainerOpenPacket (Nukkit-Retro ContainerOpenPacket.java:33-38): windowId + type +
        // slots shortBE + x/y/z intBE + entityId longBE (SIEMPRE presente, -1 por defecto).
        // Tipos validos 0..8 (Nukkit-Retro InventoryType.java:8-20); Beacon (13) no existe en 0.14.
        LegacyStream hopper = LegacyStream.writer(32);
        hopper.writeByte(ProtocolInfo_v113.CONTAINER_OPEN_PACKET & 0xFF);
        hopper.writeByte(12); // windowId
        hopper.writeByte(8);  // HOPPER
        hopper.writeBlockPosition(LegacyProtocol.PROTOCOL_113, 10, 64, 20);
        // Nukkit-MOT v113 escribe el eid con putEntityUniqueId -> putVarLong zigzag (commit 98a0c7f):
        // -1 -> 0x01 (zigzag exacto de -1), igual que el hex de regresion LEGACY_113 de Nukkit-MOT.
        hopper.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, -1L);
        PacketTranslator.OutboundResult hopperOut = PacketTranslator.translateOutbound(hopper.toByteArray(), LegacyProtocol.PROTOCOL_70, true);
        assertFalse(hopperOut.suppress());
        assertEquals(0xB5, hopperOut.legacyPacket()[0] & 0xFF);
        LegacyStream hr = LegacyStream.reader(hopperOut.legacyPacket(), 1, hopperOut.legacyPacket().length - 1);
        assertEquals(12, hr.readByte());
        assertEquals(8, hr.readByte());
        assertEquals(5, hr.readShortBE()); // hopper = 5 slots (fallback por tipo)
        assertEquals(10, hr.readIntBE());
        assertEquals(64, hr.readIntBE());
        assertEquals(20, hr.readIntBE());
        assertEquals(-1L, hr.readLongBE()); // entityId longBE incondicional
        assertEquals(0, hr.remaining());

        // Cofre simple (type 0) sin Server activo: fallback 27 slots + longBE -1
        LegacyStream chest = LegacyStream.writer(32);
        chest.writeByte(ProtocolInfo_v113.CONTAINER_OPEN_PACKET & 0xFF);
        chest.writeByte(13);
        chest.writeByte(0); // CHEST
        chest.writeBlockPosition(LegacyProtocol.PROTOCOL_113, 1, 2, 3);
        chest.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, -1L); // VarLong zigzag (Nukkit-MOT v113 post 98a0c7f)
        PacketTranslator.OutboundResult chestOut = PacketTranslator.translateOutbound(chest.toByteArray(), LegacyProtocol.PROTOCOL_70, true);
        assertFalse(chestOut.suppress());
        LegacyStream cr = LegacyStream.reader(chestOut.legacyPacket(), 1, chestOut.legacyPacket().length - 1);
        assertEquals(13, cr.readByte());
        assertEquals(0, cr.readByte());
        assertEquals(27, cr.readShortBE());
        cr.readIntBE();
        cr.readIntBE();
        cr.readIntBE();
        assertEquals(-1L, cr.readLongBE());
        assertEquals(0, cr.remaining());

        // Beacon (13) no existe en 0.14.x: el paquete se suprime (la ventana nunca abre en el cliente)
        LegacyStream beacon = LegacyStream.writer(32);
        beacon.writeByte(ProtocolInfo_v113.CONTAINER_OPEN_PACKET & 0xFF);
        beacon.writeByte(14);
        beacon.writeByte(13); // BEACON (0.16+)
        beacon.writeBlockPosition(LegacyProtocol.PROTOCOL_113, 1, 2, 3);
        beacon.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, -1L); // VarLong zigzag (Nukkit-MOT v113 post 98a0c7f)
        PacketTranslator.OutboundResult beaconOut = PacketTranslator.translateOutbound(beacon.toByteArray(), LegacyProtocol.PROTOCOL_70, true);
        assertTrue(beaconOut.suppress());

        // En 0.15.x (84) el Beacon SI es un tipo valido: el paquete sigue pasando (sin cambios 80-112)
        PacketTranslator.OutboundResult beacon84 = PacketTranslator.translateOutbound(beacon.toByteArray(), LegacyProtocol.PROTOCOL_84, true);
        assertFalse(beacon84.suppress());
    }

    @Test
    void testPre80AddEntityModifiersIntStillPresentFor015() {
        // 0.15.10 (84) MANTIENE el int de modificadores y el yaw escalado: protocolos 80-112 intactos.
        LegacyStream blaze = LegacyStream.writer(96);
        blaze.writeByte(ProtocolInfo_v113.ADD_ENTITY_PACKET & 0xFF);
        blaze.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, 100L);
        blaze.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 100L);
        blaze.writeUnsignedVarInt(43);
        blaze.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 64f, 0f);
        blaze.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 0f, 0f);
        blaze.writeFloatLE(32f);  // pitch escalado (v113 escribe pitch primero)
        blaze.writeFloatLE(64f);  // yaw escalado
        blaze.writeUnsignedVarInt(0); // sin atributos
        blaze.writeUnsignedVarInt(0); // sin metadata

        PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(blaze.toByteArray(), LegacyProtocol.PROTOCOL_84, true);
        assertFalse(out.suppress());
        LegacyStream r = LegacyStream.reader(out.legacyPacket(), 1, out.legacyPacket().length - 1);
        assertEquals(100L, r.readEntityRuntimeId(LegacyProtocol.PROTOCOL_84));
        assertEquals(43, r.readIntBE());
        for (int i = 0; i < 6; i++) {
            r.readFloatBE();
        }
        assertEquals(64f, r.readFloatBE(), 0.0001f); // yaw sin conversion
        assertEquals(32f, r.readFloatBE(), 0.0001f);
        assertEquals(0, r.readIntBE()); // int de modificadores PRESENTE en 0.15.x
        assertEquals(0x7F, r.readByte() & 0xFF); // metadata vacia -> solo terminador
        assertEquals(0, r.readShortBE()); // links
        assertEquals(0, r.remaining());
    }

    /** Escribe un ContainerOpenPacket v113 EXACTO como lo codifica Nukkit-MOT para un cliente 113:
     * windowId byte + type byte + putBlockVector3 (varint x, uvarint y, varint z) +
     * putEntityUniqueId -> putVarLong zigzag (post commit 98a0c7f: -1 = 0x01, igual que el hex
     * de regresion LEGACY_113 "0B0014400F01" de Nukkit-MOT). */
    private static byte[] v113ContainerOpen(int windowId, int type, int x, int y, int z, long eid) {
        LegacyStream w = LegacyStream.writer(32);
        w.writeByte(ProtocolInfo_v113.CONTAINER_OPEN_PACKET & 0xFF);
        w.writeByte(windowId);
        w.writeByte(type);
        w.writeBlockPosition(LegacyProtocol.PROTOCOL_113, x, y, z);
        w.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, eid);
        return w.toByteArray();
    }

    /** Abre una ventana y devuelve el estado con el ContainerOpen ya traducido (rastreo de tipo). */
    private static LegacySessionState openTrackedWindow(int rawProto, int windowId, int type) {
        LegacySessionState state = new LegacySessionState(DUMMY_CHANNEL, null, rawProto);
        PacketTranslator.OutboundResult opened = PacketTranslator.translateOutbound(
                v113ContainerOpen(windowId, type, 10, 64, 20, -1),
                LegacyProtocol.resolve(rawProto), true, state);
        assertFalse(opened.suppress());
        return state;
    }

    @Test
    void testPre80ContainerOpenEntityIdDecodesVarLongZigzag() {
        // Nukkit-MOT v113 escribe el entityId del ContainerOpenPacket con putEntityUniqueId ->
        // putVarLong zigzag (commit 98a0c7f elimino el override UnsignedVarInt de DataPacket):
        // -1 -> 0x01. El ContainerOpen 0.14 (0xB5) debe cerrar con el longBE -1 exacto de
        // Nukkit-Retro (ContainerOpenPacket.java:21,38); leerlo como UnsignedVarInt devolveria +1
        // y llevaria al cliente por la ruta fetchEntity() de un contenedor inexistente, crasheando
        // Chest/Trapped Chest/Hopper en 41-70.
        PacketTranslator.OutboundResult chestOut = PacketTranslator.translateOutbound(
                v113ContainerOpen(11, 0, 125, 4, 128, -1), LegacyProtocol.PROTOCOL_70, true);
        assertFalse(chestOut.suppress());
        assertEquals(0xB5, chestOut.legacyPacket()[0] & 0xFF);
        LegacyStream c = LegacyStream.reader(chestOut.legacyPacket(), 1, chestOut.legacyPacket().length - 1);
        assertEquals(11, c.readByte());
        assertEquals(0, c.readByte());
        assertEquals(27, c.readShortBE());
        assertEquals(125, c.readIntBE());
        assertEquals(4, c.readIntBE());
        assertEquals(128, c.readIntBE());
        assertEquals(-1L, c.readLongBE()); // ffffffffffffffff (antes: ffffffff80000000)
        assertEquals(0, c.remaining());

        // Hopper (type 8): 5 slots + longBE -1 (Nukkit-Retro InventoryType.java:20 HOPPER(5,...,8))
        PacketTranslator.OutboundResult hopperOut = PacketTranslator.translateOutbound(
                v113ContainerOpen(11, 8, 10, 64, 20, -1), LegacyProtocol.PROTOCOL_70, true);
        assertFalse(hopperOut.suppress());
        LegacyStream h = LegacyStream.reader(hopperOut.legacyPacket(), 1, hopperOut.legacyPacket().length - 1);
        assertEquals(11, h.readByte());
        assertEquals(8, h.readByte());
        assertEquals(5, h.readShortBE());
        assertEquals(10, h.readIntBE());
        assertEquals(64, h.readIntBE());
        assertEquals(20, h.readIntBE());
        assertEquals(-1L, h.readLongBE());
        assertEquals(0, h.remaining());

        // Contenedor de entidad (minecart): eid positivo se conserva tal cual
        PacketTranslator.OutboundResult entityOut = PacketTranslator.translateOutbound(
                v113ContainerOpen(12, 0, 10, 64, 20, 3141), LegacyProtocol.PROTOCOL_70, true);
        assertFalse(entityOut.suppress());
        LegacyStream e = LegacyStream.reader(entityOut.legacyPacket(), 1, entityOut.legacyPacket().length - 1);
        assertEquals(12, e.readByte());
        assertEquals(0, e.readByte());
        assertEquals(27, e.readShortBE());
        assertEquals(10, e.readIntBE());
        assertEquals(64, e.readIntBE());
        assertEquals(20, e.readIntBE());
        assertEquals(3141L, e.readLongBE());
        assertEquals(0, e.remaining());
    }

    @Test
    void testBrewingStandFourSlotsAndNoFuelBelow113() {
        // Nukkit-Retro InventoryType.java:15: BREWING_STAND(4, "Brewing", 4) = 1 INPUT + 3 POTION;
        // el 5to slot (Blaze Powder fuel, Nukkit-MOT BrewingInventory.java:31-37 / InventoryType.java:19)
        // es de 1.1.0: en 41-70 y 80-112 el ContainerOpen debe declarar 4 y no 5.
        for (LegacyProtocol proto : List.of(
                LegacyProtocol.PROTOCOL_70, LegacyProtocol.PROTOCOL_84, LegacyProtocol.PROTOCOL_105
        )) {
            PacketTranslator.OutboundResult open = PacketTranslator.translateOutbound(
                    v113ContainerOpen(11, 4, 10, 64, 20, -1), proto, true);
            assertFalse(open.suppress(), "proto=" + proto);
            LegacyStream r = LegacyStream.reader(open.legacyPacket(), 1, open.legacyPacket().length - 1);
            assertEquals(11, r.readByte());
            assertEquals(4, r.readByte());
            if (proto.isBefore90()) {
                assertEquals(4, r.readShortBE(), "slots brewing proto=" + proto);
            } else {
                assertEquals(4, r.readVarInt(), "slots brewing proto=" + proto);
            }
        }

        // SetContent de 5 slots de Nukkit-MOT (fuel en el 4): recortado a 4 < 113
        for (LegacyProtocol proto : List.of(
                LegacyProtocol.PROTOCOL_70, LegacyProtocol.PROTOCOL_84, LegacyProtocol.PROTOCOL_105, LegacyProtocol.PROTOCOL_110
        )) {
            LegacySessionState state = openTrackedWindow(proto.getProtocol(), 11, 4);
            LegacyStream setc = LegacyStream.writer(64);
            setc.writeByte(ProtocolInfo_v113.CONTAINER_SET_CONTENT_PACKET & 0xFF);
            setc.writeUnsignedVarInt(11);
            setc.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, 1L); // eid como VarLong zigzag (Nukkit-MOT v113 post 98a0c7f)
            setc.writeUnsignedVarInt(5);
            for (int i = 0; i < 5; i++) {
                if (i == 4) { // fuel: blaze powder 377 x4
                    setc.writeVarInt(377);
                    setc.writeVarInt((0 << 8) | 4);
                    setc.writeShortLE(0);
                    setc.writeVarInt(0);
                    setc.writeVarInt(0);
                } else { // pociones/aire
                    setc.writeVarInt(i == 1 ? 373 : 0);
                    if (i == 1) {
                        setc.writeVarInt((1 << 8) | 1);
                        setc.writeShortLE(0);
                        setc.writeVarInt(0);
                        setc.writeVarInt(0);
                    }
                }
            }
            setc.writeUnsignedVarInt(0);
            PacketTranslator.OutboundResult res = PacketTranslator.translateOutbound(
                    setc.toByteArray(), proto, true, state);
            assertFalse(res.suppress(), "proto=" + proto);
            LegacyStream r = LegacyStream.reader(res.legacyPacket());
            r.readByte(); // pid
            if (proto.isBefore110()) {
                r.readByte(); // windowId byte
            } else {
                r.readUnsignedVarInt();
                r.readEntityUniqueId(proto);
            }
            int count = proto.isBefore90() ? r.readShortBE() : r.readUnsignedVarInt();
            assertEquals(4, count, "SetContent brewing recortado a 4 proto=" + proto);
            // el slot 4 (blaze powder) ya no debe aparecer: recorrer los 4 slots
            for (int i = 0; i < 4; i++) {
                LegacyStream.LegacySlot slot = r.readSlot(proto);
                assertTrue(slot.id() == 0 || slot.id() == 373, "slot " + i + " proto=" + proto);
            }
        }

        // SetSlot con slot 4 (fuel) en ventana brewing: se suprime < 113
        LegacySessionState st70 = openTrackedWindow(70, 11, 4);
        LegacyStream ss = LegacyStream.writer(32);
        ss.writeByte(ProtocolInfo_v113.CONTAINER_SET_SLOT_PACKET & 0xFF);
        ss.writeByte(11);
        ss.writeVarInt(4);
        ss.writeVarInt(0);
        ss.writeVarInt(377);
        ss.writeVarInt((0 << 8) | 4);
        ss.writeShortLE(0);
        ss.writeVarInt(0);
        ss.writeVarInt(0);
        ss.writeByte(0);
        assertTrue(PacketTranslator.translateOutbound(ss.toByteArray(), LegacyProtocol.PROTOCOL_70, true, st70).suppress());
        // slot 0 (ingrediente) SI pasa
        LegacyStream ss0 = LegacyStream.writer(32);
        ss0.writeByte(ProtocolInfo_v113.CONTAINER_SET_SLOT_PACKET & 0xFF);
        ss0.writeByte(11);
        ss0.writeVarInt(0);
        ss0.writeVarInt(0);
        ss0.writeVarInt(0); // air
        ss0.writeByte(0);
        PacketTranslator.OutboundResult ss0Res = PacketTranslator.translateOutbound(
                ss0.toByteArray(), LegacyProtocol.PROTOCOL_70, true, st70);
        assertFalse(ss0Res.suppress());

        // SetData: fuel (1/2) suprimido en ventana brewing < 113; BREW_TIME (0) pasa
        for (int property : new int[]{1, 2}) {
            LegacyStream sd = LegacyStream.writer(16);
            sd.writeByte(ProtocolInfo_v113.CONTAINER_SET_DATA_PACKET & 0xFF);
            sd.writeByte(11);
            sd.writeVarInt(property);
            sd.writeVarInt(20);
            assertTrue(PacketTranslator.translateOutbound(
                    sd.toByteArray(), LegacyProtocol.PROTOCOL_70, true, st70).suppress(),
                    "fuel property " + property);
        }
        LegacyStream sd0 = LegacyStream.writer(16);
        sd0.writeByte(ProtocolInfo_v113.CONTAINER_SET_DATA_PACKET & 0xFF);
        sd0.writeByte(11);
        sd0.writeVarInt(0);
        sd0.writeVarInt(400);
        PacketTranslator.OutboundResult sd0Res = PacketTranslator.translateOutbound(
                sd0.toByteArray(), LegacyProtocol.PROTOCOL_70, true, st70);
        assertFalse(sd0Res.suppress());
        LegacyStream sd0r = LegacyStream.reader(sd0Res.legacyPacket());
        assertEquals(0xB8, sd0r.readByte());
        assertEquals(11, sd0r.readByte());
        assertEquals(0, sd0r.readShortBE());
        assertEquals(400, sd0r.readShortBE());

        // Controles: el FURNACE (tipo 2) conserva sus propiedades 0 y 1
        // (Nukkit-Retro BlockEntityFurnace.java:264-274 envia property 0 y 1)
        LegacySessionState furnace = openTrackedWindow(70, 12, 2);
        for (int property : new int[]{0, 1}) {
            LegacyStream f = LegacyStream.writer(16);
            f.writeByte(ProtocolInfo_v113.CONTAINER_SET_DATA_PACKET & 0xFF);
            f.writeByte(12);
            f.writeVarInt(property);
            f.writeVarInt(7);
            PacketTranslator.OutboundResult fRes = PacketTranslator.translateOutbound(
                    f.toByteArray(), LegacyProtocol.PROTOCOL_70, true, furnace);
            assertFalse(fRes.suppress(), "furnace property " + property);
        }

        // Control: CHEST (tipo 0) mantiene sus 27 slots en SetContent (sin recorte)
        LegacySessionState chest = openTrackedWindow(70, 13, 0);
        LegacyStream chestC = LegacyStream.writer(160);
        chestC.writeByte(ProtocolInfo_v113.CONTAINER_SET_CONTENT_PACKET & 0xFF);
        chestC.writeUnsignedVarInt(13);
        chestC.writeUnsignedVarInt(1);
        chestC.writeUnsignedVarInt(27);
        for (int i = 0; i < 27; i++) {
            chestC.writeVarInt(0); // air
        }
        chestC.writeUnsignedVarInt(0);
        PacketTranslator.OutboundResult chestRes = PacketTranslator.translateOutbound(
                chestC.toByteArray(), LegacyProtocol.PROTOCOL_70, true, chest);
        assertFalse(chestRes.suppress());
        LegacyStream chr = LegacyStream.reader(chestRes.legacyPacket());
        chr.readByte();
        chr.readByte();
        assertEquals(27, chr.readShortBE());

        // ContainerClose libera el rastreo: el windowId puede reutilizarse con otro tipo.
        // Inbound 0.14.x: pid 0xB6 de ContainerClose en la tabla 0x14 de PacketIdMapper
        // (PacketIdMapper.java:110, 0x8f..0xcb) + payload de 1 byte windowId
        // (Nukkit-Retro ContainerClosePacket.java:24-31).
        LegacyStream close = LegacyStream.writer(4);
        close.writeByte(0xB6);
        close.writeByte(11);
        PacketTranslator.InboundResult closed = PacketTranslator.translateInbound(
                close.toByteArray(), LegacyProtocol.PROTOCOL_70, st70);
        assertFalse(closed.suppress());
        LegacyStream sdAfter = LegacyStream.writer(16);
        sdAfter.writeByte(ProtocolInfo_v113.CONTAINER_SET_DATA_PACKET & 0xFF);
        sdAfter.writeByte(11);
        sdAfter.writeVarInt(1);
        sdAfter.writeVarInt(20);
        // tras cerrar la ventana brewing 11, property 1 ya no se filtra (tipo desconocido)
        PacketTranslator.OutboundResult after = PacketTranslator.translateOutbound(
                sdAfter.toByteArray(), LegacyProtocol.PROTOCOL_70, true, st70);
        assertFalse(after.suppress());
    }

    private static byte[] buildV113StartGame(long entityId) {
        LegacyStream w = LegacyStream.writer(128);
        w.writeByte(ProtocolInfo_v113.START_GAME_PACKET & 0xFF);
        // Post commit 98a0c7f: Nukkit-MOT escribe putEntityUniqueId -> putVarLong zigzag y
        // putEntityRuntimeId -> putUnsignedVarLong (sin el override UnsignedVarInt eliminado);
        // igual que el hex LEGACY_113_START_GAME_HEX "0202.." (eid 1 -> 0x02 zigzag).
        w.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, entityId);
        w.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, entityId);
        w.writeVarInt(0);
        w.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 64f, 0f);
        w.writeFloatLE(0f);
        w.writeFloatLE(0f);
        w.writeVarInt(123);
        w.writeVarInt(0);
        w.writeVarInt(1);
        w.writeVarInt(0);
        w.writeVarInt(1);
        w.writeBlockPosition(LegacyProtocol.PROTOCOL_113, 0, 64, 0);
        w.writeBoolean(true);
        w.writeVarInt(0);
        w.writeBoolean(false);
        w.writeFloatLE(0f);
        w.writeFloatLE(0f);
        w.writeBoolean(false);
        w.writeBoolean(false);
        w.writeUnsignedVarInt(0);
        w.writeString(LegacyProtocol.PROTOCOL_113, "world");
        w.writeString(LegacyProtocol.PROTOCOL_113, "World");
        w.writeString(LegacyProtocol.PROTOCOL_113, "");
        w.writeBoolean(false);
        w.writeLongLE(0L);
        return w.toByteArray();
    }

    private static byte[] buildV113EntityEvent(long eid, int event, int data) {
        LegacyStream w = LegacyStream.writer(16);
        w.writeByte(ProtocolInfo_v113.ENTITY_EVENT_PACKET & 0xFF);
        w.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, eid); // putEntityRuntimeId -> UVarLong
        w.writeByte(event);
        w.writeUnsignedVarInt(data);
        return w.toByteArray();
    }

    private static byte[] buildV113SetEntityMotion(long eid, float mx, float my, float mz) {
        LegacyStream w = LegacyStream.writer(24);
        w.writeByte(ProtocolInfo_v113.SET_ENTITY_MOTION_PACKET & 0xFF);
        w.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, eid); // putEntityRuntimeId -> UVarLong
        w.writeVector3(LegacyProtocol.PROTOCOL_113, mx, my, mz);
        return w.toByteArray();
    }

    private static byte[] buildV113SetEntityDataOnFire(long eid) {
        LegacyStream w = LegacyStream.writer(32);
        w.writeByte(ProtocolInfo_v113.SET_ENTITY_DATA_PACKET & 0xFF);
        w.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, eid); // putEntityRuntimeId -> UVarLong
        w.writeUnsignedVarInt(1); // 1 entry
        w.writeUnsignedVarInt(0); // DATA_FLAGS
        w.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_LONG);
        w.writeVarLong(1L);       // DATA_FLAG_ONFIRE
        return w.toByteArray();
    }

    @Test
    void test014HurtAndDeathEntityEventMatchStartGameForLocalPlayerAndKeepThirdPersonEid() {
        int[] p014 = {41, 45, 46, 60, 70};
        for (int proto : p014) {
            LegacyProtocol target = LegacyProtocol.resolve(proto);
            SessionProtocolRegistry registry = new SessionProtocolRegistry();
            LegacySessionState state = registry.registerOrUpdate(DUMMY_CHANNEL, null, proto, "Hurt014_" + proto);

            // StartGamePacket de Nukkit-MOT (v113): registra playerEntityId=1L y escribe el eid
            // crudo 1L en 0.14.x (0x95): post commit 98a0c7f el uniqueId v113 viaja como VarLong
            // zigzag y readEntityUniqueId lo decodifica al valor real (sin unzigzag secundario).
            PacketTranslator.OutboundResult sgOut = PacketTranslator.translateOutbound(
                    buildV113StartGame(1L), target, true, state);
            assertFalse(sgOut.suppress());
            LegacyStream sgReader = LegacyStream.reader(sgOut.legacyPacket());
            assertEquals(0x95, sgReader.readByte());
            sgReader.readIntBE(); // seed
            sgReader.readByte();  // dimension
            sgReader.readIntBE(); // generator
            sgReader.readIntBE(); // gamemode
            long startGameWireEid = sgReader.readLongBE();
            assertEquals(1L, startGameWireEid);
            assertEquals(1L, state.getPlayerEntityId());

            // 1) Jugador local recibe HURT_ANIMATION (2) y DEATH_ANIMATION (3):
            // 0xA4 + longBE(startGameWireEid=1L) + byte(event) = exactos 10 bytes sin VarInt data.
            for (int event : new int[]{EntityEventPacket.HURT_ANIMATION, EntityEventPacket.DEATH_ANIMATION}) {
                PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                        buildV113EntityEvent(1L, event, 0), target, true, state);
                assertFalse(out.suppress());
                assertEquals(10, out.legacyPacket().length, "EntityEvent 0.14.x debe medir 10 bytes proto=" + proto);
                LegacyStream r = LegacyStream.reader(out.legacyPacket());
                assertEquals(0xA4, r.readByte());
                assertEquals(startGameWireEid, r.readLongBE());
                assertEquals(event, r.readByte());
                assertEquals(0, r.remaining());
            }

            // 2) Tercera persona: otro jugador (eid=2L) y mob nativo/reemplazado (42L / 100L) conservan su eid real.
            state.trackEntity(100L, 46, 34); // Stray -> Skeleton en 0.14.x
            for (long thirdEid : new long[]{2L, 42L, 100L}) {
                PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(
                        buildV113EntityEvent(thirdEid, EntityEventPacket.HURT_ANIMATION, 0), target, true, state);
                assertFalse(out.suppress());
                assertEquals(10, out.legacyPacket().length);
                LegacyStream r = LegacyStream.reader(out.legacyPacket());
                assertEquals(0xA4, r.readByte());
                assertEquals(thirdEid, r.readLongBE());
                assertEquals(EntityEventPacket.HURT_ANIMATION, r.readByte());
                assertEquals(0, r.remaining());
            }
        }

        // Segundo jugador en el servidor (playerEntityId=2L -> StartGame 0.14.x escribe 2L crudo)
        LegacySessionState p2 = new LegacySessionState(DUMMY_CHANNEL, null, 70);
        p2.setPlayerEntityId(2L);
        PacketTranslator.OutboundResult p2Out = PacketTranslator.translateOutbound(
                buildV113EntityEvent(2L, EntityEventPacket.HURT_ANIMATION, 0), LegacyProtocol.PROTOCOL_70, true, p2);
        LegacyStream p2r = LegacyStream.reader(p2Out.legacyPacket());
        assertEquals(0xA4, p2r.readByte());
        assertEquals(2L, p2r.readLongBE()); // el eid del jugador local fluye crudo
        assertEquals(EntityEventPacket.HURT_ANIMATION, p2r.readByte());
        assertEquals(0, p2r.remaining());
    }

    @Test
    void test014HurtCompanionMotionAndEntityDataPacketsRespectLocalAndThirdPersonEid() {
        int[] p014 = {41, 45, 46, 60, 70};
        for (int proto : p014) {
            LegacyProtocol target = LegacyProtocol.resolve(proto);
            LegacySessionState state = new LegacySessionState(DUMMY_CHANNEL, null, proto);
            state.setPlayerEntityId(1L);
            state.trackEntity(42L, 32, 32);

            // SetEntityMotion (knockback) al jugador local #1 -> 0xAE + intBE(1) + longBE(1L) + Vector3BE = 25 bytes
            // (post commit 98a0c7f el eid fluye crudo, igual que el de StartGamePacket)
            byte[] selfMotion = buildV113SetEntityMotion(1L, 0.25f, 0.40f, -0.15f);
            PacketTranslator.OutboundResult selfMotionOut = PacketTranslator.translateOutbound(
                    selfMotion, target, true, state);
            assertFalse(selfMotionOut.suppress());
            assertEquals(25, selfMotionOut.legacyPacket().length, "0xAE debe incluir count=1 (25B) proto=" + proto);
            LegacyStream smr = LegacyStream.reader(selfMotionOut.legacyPacket());
            assertEquals(0xAE, smr.readByte());
            assertEquals(1, smr.readIntBE());
            assertEquals(1L, smr.readLongBE());
            assertEquals(0.25f, smr.readFloatBE(), 0.0001f);
            assertEquals(0.40f, smr.readFloatBE(), 0.0001f);
            assertEquals(-0.15f, smr.readFloatBE(), 0.0001f);
            assertEquals(0, smr.remaining());

            // Jugador local con eid 2L y 3L: el eid fluye crudo a 0.14.x (sin unzigzag)
            LegacySessionState stateP2 = new LegacySessionState(DUMMY_CHANNEL, null, proto);
            stateP2.setPlayerEntityId(2L);
            LegacyStream p2mr = LegacyStream.reader(PacketTranslator.translateOutbound(
                    buildV113SetEntityMotion(2L, 0.1f, 0.35f, -0.1f), target, true, stateP2).legacyPacket());
            assertEquals(0xAE, p2mr.readByte());
            assertEquals(1, p2mr.readIntBE());
            assertEquals(2L, p2mr.readLongBE());

            LegacySessionState stateP3 = new LegacySessionState(DUMMY_CHANNEL, null, proto);
            stateP3.setPlayerEntityId(3L);
            LegacyStream p3mr = LegacyStream.reader(PacketTranslator.translateOutbound(
                    buildV113SetEntityMotion(3L, 0.1f, 0.35f, -0.1f), target, true, stateP3).legacyPacket());
            assertEquals(0xAE, p3mr.readByte());
            assertEquals(1, p3mr.readIntBE());
            assertEquals(3L, p3mr.readLongBE());

            // SetEntityMotion a tercera entidad -> intBE(1) + eid 42L (25 bytes)
            byte[] mobMotion = buildV113SetEntityMotion(42L, 0.1f, 0.35f, 0.1f);
            PacketTranslator.OutboundResult mobMotionOut = PacketTranslator.translateOutbound(
                    mobMotion, target, true, state);
            assertEquals(25, mobMotionOut.legacyPacket().length);
            LegacyStream mmr = LegacyStream.reader(mobMotionOut.legacyPacket());
            assertEquals(0xAE, mmr.readByte());
            assertEquals(1, mmr.readIntBE());
            assertEquals(42L, mmr.readLongBE());
            assertEquals(0.1f, mmr.readFloatBE(), 0.0001f);
            assertEquals(0.35f, mmr.readFloatBE(), 0.0001f);
            assertEquals(0.1f, mmr.readFloatBE(), 0.0001f);
            assertEquals(0, mmr.remaining());
        }

        LegacySessionState state = new LegacySessionState(DUMMY_CHANNEL, null, 70);
        state.setPlayerEntityId(1L);
        state.trackEntity(42L, 32, 32);

        // SetEntityData (0x27 -> 0xAD) al jugador local -> eid crudo 1L; tercera entidad -> 42L
        PacketTranslator.OutboundResult selfDataOut = PacketTranslator.translateOutbound(
                buildV113SetEntityDataOnFire(1L), LegacyProtocol.PROTOCOL_70, true, state);
        LegacyStream sdr = LegacyStream.reader(selfDataOut.legacyPacket());
        assertEquals(0xAD, sdr.readByte());
        assertEquals(1L, sdr.readLongBE());

        PacketTranslator.OutboundResult mobDataOut = PacketTranslator.translateOutbound(
                buildV113SetEntityDataOnFire(42L), LegacyProtocol.PROTOCOL_70, true, state);
        LegacyStream mdr = LegacyStream.reader(mobDataOut.legacyPacket());
        assertEquals(0xAD, mdr.readByte());
        assertEquals(42L, mdr.readLongBE());

        // No regresion en 0.15.x (80, 84) y 0.16..1.1.x (91, 105): eid=1L NO debe zigzaguearse y NO lleva count BE
        byte[] selfMotion = buildV113SetEntityMotion(1L, 0.25f, 0.40f, -0.15f);
        byte[] hurt = buildV113EntityEvent(1L, EntityEventPacket.HURT_ANIMATION, 0);
        for (LegacyProtocol modernLegacy : new LegacyProtocol[]{
                LegacyProtocol.PROTOCOL_80, LegacyProtocol.PROTOCOL_84,
                LegacyProtocol.PROTOCOL_91, LegacyProtocol.PROTOCOL_105}) {
            PacketTranslator.OutboundResult rEv = PacketTranslator.translateOutbound(
                    hurt, modernLegacy, true, state);
            LegacyStream er = LegacyStream.reader(rEv.legacyPacket());
            er.readByte();
            assertEquals(1L, er.readEntityRuntimeId(modernLegacy), "eid intacto para " + modernLegacy);

            PacketTranslator.OutboundResult rMo = PacketTranslator.translateOutbound(
                    selfMotion, modernLegacy, true, state);
            if (!modernLegacy.isBefore90()) {
                // 90+: sin prefijo int32BE count
                LegacyStream mr = LegacyStream.reader(rMo.legacyPacket());
                mr.readByte();
                assertEquals(1L, mr.readEntityRuntimeId(modernLegacy), "motion eid intacto para " + modernLegacy);
            } else {
                // 80-84: pid + longBE(eid) + 3 floats BE = exactos 21 bytes (sin intBE count=1)
                assertEquals(21, rMo.legacyPacket().length, "0.15.x 0x23 no debe llevar count=1");
                LegacyStream mr = LegacyStream.reader(rMo.legacyPacket());
                mr.readByte();
                assertEquals(1L, mr.readLongBE());
            }
        }
    }

    @Test
    void testWitherSkeletonVariantMetadataFor014() {
        // Wither Skeleton en 0.14.x (41-70): REA de libminecraftpe014.so confirma que el cliente de la
        // era NO tiene entidad separada para el wither skeleton (tabla de mobs: Zombie..Blaze sin
        // Witherskeleton; unica clase 8Skeleton con enum SkeletonType):
        // - Skeleton::getSkeletonType (0x00512738) lee SynchedEntityData::getInt8(key=0x10)
        // - Skeleton::_setSkeletonType (0x00518df0) escribe la key 0x10 (byte)
        // - SynchedEntityData::_writeDataItem (0x004d1a58): wire = (type<<5)|(key&0x1F)
        // Por tanto el AddEntity debe llegar con type=34 (Skeleton normal) y la metadata de variante
        // key 0x10 (16) BYTE=1 (Wither); el esqueleto normal conserva SkeletonType=0 (no se escribe).
        for (int proto : new int[]{41, 45, 46, 60, 70}) {
            LegacyProtocol target = LegacyProtocol.resolve(proto);
            LegacySessionState state = new LegacySessionState(DUMMY_CHANNEL, null, proto);
            state.setPlayerEntityId(1L);

            // 1) AddEntity de un WitherSkeleton v113 (type 48, sin metadata extra)
            LegacyStream wither = LegacyStream.writer(96);
            wither.writeByte(ProtocolInfo_v113.ADD_ENTITY_PACKET & 0xFF);
            wither.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, 100L);
            wither.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 100L);
            wither.writeUnsignedVarInt(48); // WITHER_SKELETON en v113
            wither.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 64f, 0f);
            wither.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 0f, 0f);
            wither.writeFloatLE(0f); // pitch escalado
            wither.writeFloatLE(0f); // yaw escalado
            wither.writeUnsignedVarInt(0); // sin atributos
            wither.writeUnsignedVarInt(0); // sin metadata (Nukkit-MOT no define DATA_VARIANT para el wither)

            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(wither.toByteArray(), target, true, state);
            assertFalse(out.suppress(), "WitherSkeleton no debe suprimirse en 0.14.x proto=" + proto);
            LegacyStream r = LegacyStream.reader(out.legacyPacket(), 1, out.legacyPacket().length - 1);
            assertEquals(100L, r.readEntityRuntimeId(target));
            assertEquals(34, r.readIntBE(), "WitherSkeleton viaja como Skeleton (34) proto=" + proto);
            for (int i = 0; i < 6; i++) {
                r.readFloatBE(); // pos + motion
            }
            r.readFloatBE(); // yaw
            r.readFloatBE(); // pitch
            // Metadata 0.14.x: defaults (air/leadHolder/lead) + SkeletonType=1 + terminador 0x7F + links shortBE(0)
            byte[] meta = r.readRemaining();
            // metadata = todo menos los 2 bytes finales de links shortBE(0)
            byte[] metaOnly = java.util.Arrays.copyOfRange(meta, 0, meta.length - 2);
            assertEquals(0x7F, metaOnly[metaOnly.length - 1] & 0xFF, "terminador proto=" + proto);
            assertEquals(0x01, metaOnly[metaOnly.length - 2] & 0xFF, "valor SkeletonType=1 antes del terminador proto=" + proto);
            assertEquals(0x10, metaOnly[metaOnly.length - 3] & 0xFF,
                    "penultima entrada de metadata debe ser (BYTE<<5)|16=0x10 proto=" + proto);
            parseLegacyMetadataAndAssertSkeletonType(metaOnly, proto, 1);

            // 2) Esqueleto normal (34): SIN la key 16 (SkeletonType=0 no se escribe; el default del
            // cliente 0.14.x es esqueleto normal)
            LegacyStream skeleton = LegacyStream.writer(96);
            skeleton.writeByte(ProtocolInfo_v113.ADD_ENTITY_PACKET & 0xFF);
            skeleton.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, 101L);
            skeleton.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 101L);
            skeleton.writeUnsignedVarInt(34);
            skeleton.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 64f, 0f);
            skeleton.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 0f, 0f);
            skeleton.writeFloatLE(0f);
            skeleton.writeFloatLE(0f);
            skeleton.writeUnsignedVarInt(0);
            skeleton.writeUnsignedVarInt(0);
            PacketTranslator.OutboundResult skOut = PacketTranslator.translateOutbound(
                    skeleton.toByteArray(), target, true, state);
            assertFalse(skOut.suppress());
            LegacyStream skr = LegacyStream.reader(skOut.legacyPacket(), 1, skOut.legacyPacket().length - 1);
            assertEquals(101L, skr.readEntityRuntimeId(target));
            assertEquals(34, skr.readIntBE(), "esqueleto normal proto=" + proto);
            for (int i = 0; i < 6; i++) {
                skr.readFloatBE();
            }
            skr.readFloatBE();
            skr.readFloatBE();
            byte[] skMeta = skr.readRemaining();
            byte[] skMetaOnly = java.util.Arrays.copyOfRange(skMeta, 0, skMeta.length - 2);
            parseLegacyMetadataAndAssertSkeletonType(skMetaOnly, proto, 0); // 0 = no debe aparecer

            // 3) SetEntityData (delta) sobre el WitherSkeleton ya rastreado: la key 0x10 se re-inyecta
            // (el servidor vanilla 0.14 la escribe en cada dump; el cliente la aplica a la variante)
            PacketTranslator.OutboundResult deltaOut = PacketTranslator.translateOutbound(
                    buildV113SetEntityDataOnFire(100L), target, true, state);
            assertFalse(deltaOut.suppress());
            LegacyStream dr = LegacyStream.reader(deltaOut.legacyPacket(), 1, deltaOut.legacyPacket().length - 1);
            assertEquals(100L, dr.readEntityRuntimeId(target), "delta aplica al eid del wither proto=" + proto);
            byte[] deltaMeta = dr.readRemaining();
            parseLegacyMetadataAndAssertSkeletonType(deltaMeta, proto, 1);
        }

        // Aislamiento: 0.15.x (80) y 1.1.x (113) NO reciben la key de variante (NO tocar 80+)
        for (LegacyProtocol modern : new LegacyProtocol[]{LegacyProtocol.PROTOCOL_80, LegacyProtocol.PROTOCOL_84}) {
            LegacyStream wither = LegacyStream.writer(96);
            wither.writeByte(ProtocolInfo_v113.ADD_ENTITY_PACKET & 0xFF);
            wither.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, 100L);
            wither.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 100L);
            wither.writeUnsignedVarInt(48);
            wither.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 64f, 0f);
            wither.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 0f, 0f);
            wither.writeFloatLE(0f);
            wither.writeFloatLE(0f);
            wither.writeUnsignedVarInt(0);
            wither.writeUnsignedVarInt(0);
            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(wither.toByteArray(), modern, true);
            assertFalse(out.suppress());
            // En 0.15.x la entidad 48 ya es nativa: llega tal cual y SIN la metadata sintetizada
            LegacyStream r = LegacyStream.reader(out.legacyPacket(), 1, out.legacyPacket().length - 1);
            assertEquals(100L, r.readEntityRuntimeId(modern));
            assertEquals(48, r.readIntBE(), "0.15.x conserva la entidad 48 nativa (sin fix pre80)");
            // pos + motion (6 floats BE) + yaw + pitch (2 floats BE) + modifiers intBE
            for (int i = 0; i < 6; i++) {
                r.readFloatBE();
            }
            r.readFloatBE();
            r.readFloatBE();
            assertEquals(0, r.readIntBE(), "modifiers intBE presentes en 0.15.x");
            byte[] meta = r.readRemaining(); // metadata + links shortBE(0)
            byte[] metaOnly = java.util.Arrays.copyOfRange(meta, 0, meta.length - 2);
            String hex = java.util.HexFormat.of().formatHex(meta);
            assertTrue(hex.endsWith("7f0000"), "terminador + links en 0.15.x");
            assertFalse(parseLegacyMetadataHasKey16(metaOnly, modern),
                    "0.15.x NO debe llevar SkeletonType key 0x10");
        }
    }

    @Test
    void testWitherMobBecomesWitherSkeletonVariantFor014() {
        // Wither (52) en 0.14.x (41-70): el Wither es una entidad de 0.16/0.17 (isBefore90 la
        // degrada 52 -> 48 WitherSkeleton) y el cliente 0.14.x no conoce ni 52 ni 48, asi que en
        // pre80 se encadena 52 -> 48 -> 34 (Skeleton). Para que no se vea como esqueleto COMUN
        // (igual que en 0.15.x el 52 se traduce a wither skeleton), la metadata de variante
        // SkeletonType (key 0x10 BYTE=1, misma key REA del test anterior) se sintetiza tambien
        // cuando la entidad ORIGEN es un Wither (52) degradado a 34.
        for (int proto : new int[]{41, 45, 46, 60, 70}) {
            LegacyProtocol target = LegacyProtocol.resolve(proto);
            LegacySessionState state = new LegacySessionState(DUMMY_CHANNEL, null, proto);
            state.setPlayerEntityId(1L);

            // 1) Mapeo de tipos: 52 se degrada a Skeleton (34) para 0.14.x
            assertEquals(34, LegacyContentMapper.mapEntityTypeOutbound(52, target),
                    "Wither (52) degrada a Skeleton (34) en 0.14.x proto=" + proto);

            // 2) AddEntity de un Wither v113 (type 52, sin metadata extra)
            LegacyStream wither = LegacyStream.writer(96);
            wither.writeByte(ProtocolInfo_v113.ADD_ENTITY_PACKET & 0xFF);
            wither.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, 200L);
            wither.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 200L);
            wither.writeUnsignedVarInt(52); // WITHER en v113
            wither.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 64f, 0f);
            wither.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 0f, 0f);
            wither.writeFloatLE(0f); // pitch escalado
            wither.writeFloatLE(0f); // yaw escalado
            wither.writeUnsignedVarInt(0); // sin atributos
            wither.writeUnsignedVarInt(0); // sin metadata

            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(wither.toByteArray(), target, true, state);
            assertFalse(out.suppress(), "Wither no debe suprimirse en 0.14.x proto=" + proto);
            LegacyStream r = LegacyStream.reader(out.legacyPacket(), 1, out.legacyPacket().length - 1);
            assertEquals(200L, r.readEntityRuntimeId(target));
            assertEquals(34, r.readIntBE(), "Wither viaja como Skeleton (34) proto=" + proto);
            for (int i = 0; i < 6; i++) {
                r.readFloatBE(); // pos + motion
            }
            r.readFloatBE(); // yaw
            r.readFloatBE(); // pitch
            // metadata: defaults + SkeletonType=1 + terminador + links
            byte[] meta = r.readRemaining();
            byte[] metaOnly = java.util.Arrays.copyOfRange(meta, 0, meta.length - 2);
            assertEquals(0x7F, metaOnly[metaOnly.length - 1] & 0xFF, "terminador proto=" + proto);
            assertEquals(0x01, metaOnly[metaOnly.length - 2] & 0xFF, "SkeletonType=1 antes del terminador proto=" + proto);
            assertEquals(0x10, metaOnly[metaOnly.length - 3] & 0xFF,
                    "penultima entrada de metadata debe ser (BYTE<<5)|16=0x10 proto=" + proto);
            parseLegacyMetadataAndAssertSkeletonType(metaOnly, proto, 1);

            // 3) SetEntityData (delta) sobre el Wither ya rastreado: la key 0x10=1 se re-inyecta
            PacketTranslator.OutboundResult deltaOut = PacketTranslator.translateOutbound(
                    buildV113SetEntityDataOnFire(200L), target, true, state);
            assertFalse(deltaOut.suppress());
            LegacyStream dr = LegacyStream.reader(deltaOut.legacyPacket(), 1, deltaOut.legacyPacket().length - 1);
            assertEquals(200L, dr.readEntityRuntimeId(target), "delta aplica al eid del wither proto=" + proto);
            byte[] deltaMeta = dr.readRemaining();
            parseLegacyMetadataAndAssertSkeletonType(deltaMeta, proto, 1);
        }

        // Aislamiento 0.15.x (80/84): el Wither sigue traduciendose a WitherSkeleton (48) NATIVO
        // con el reemplazo clasico isBefore90 (52 -> 48) y SIN la key 0x10 sintetizada (NO tocar 80+)
        for (LegacyProtocol modern : new LegacyProtocol[]{LegacyProtocol.PROTOCOL_80, LegacyProtocol.PROTOCOL_84}) {
            assertEquals(48, LegacyContentMapper.mapEntityTypeOutbound(52, modern),
                    "0.15.x mantiene Wither -> WitherSkeleton (48) proto=" + modern);
            LegacyStream wither = LegacyStream.writer(96);
            wither.writeByte(ProtocolInfo_v113.ADD_ENTITY_PACKET & 0xFF);
            wither.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, 200L);
            wither.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 200L);
            wither.writeUnsignedVarInt(52);
            wither.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 64f, 0f);
            wither.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 0f, 0f);
            wither.writeFloatLE(0f);
            wither.writeFloatLE(0f);
            wither.writeUnsignedVarInt(0);
            wither.writeUnsignedVarInt(0);
            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(wither.toByteArray(), modern, true);
            assertFalse(out.suppress());
            LegacyStream r = LegacyStream.reader(out.legacyPacket(), 1, out.legacyPacket().length - 1);
            assertEquals(200L, r.readEntityRuntimeId(modern));
            assertEquals(48, r.readIntBE(), "0.15.x conserva el reemplazo Wither -> WitherSkeleton (48)");
            for (int i = 0; i < 6; i++) {
                r.readFloatBE();
            }
            r.readFloatBE();
            r.readFloatBE();
            assertEquals(0, r.readIntBE(), "modifiers intBE presentes en 0.15.x");
            byte[] meta = r.readRemaining();
            byte[] metaOnly = java.util.Arrays.copyOfRange(meta, 0, meta.length - 2);
            String hex = java.util.HexFormat.of().formatHex(meta);
            assertTrue(hex.endsWith("7f0000"), "terminador + links en 0.15.x");
            assertFalse(parseLegacyMetadataHasKey16(metaOnly, modern),
                    "0.15.x NO debe llevar SkeletonType key 0x10 para el Wither");
        }
    }

    /**
     * Parsea un dump de metadata legacy 0.14.x (formato byte (type<<5)|key hasta 0x7F) y verifica la
     * key 16 (SkeletonType): si expected=1 debe aparecer con valor 1; si expected=0 NO debe aparecer
     * (el cliente 0.14.x asume esqueleto normal por defecto).
     */
    private static void parseLegacyMetadataAndAssertSkeletonType(byte[] metadata, int proto, int expected) {
        LegacyStream r = LegacyStream.reader(metadata);
        boolean found = false;
        int value = -1;
        while (r.remaining() > 0) {
            int b = r.readByte() & 0xFF;
            if (b == 0x7F) {
                break;
            }
            int type = (b >> 5) & 0x7;
            int key = b & 0x1F;
            switch (type) {
                case LegacyContentMapper.DATA_TYPE_BYTE -> {
                    int v = r.readByte() & 0xFF;
                    if (key == 16) {
                        found = true;
                        value = v;
                    }
                }
                case LegacyContentMapper.DATA_TYPE_SHORT -> r.readShortLE();
                case LegacyContentMapper.DATA_TYPE_INT -> r.readIntLE();
                case LegacyContentMapper.DATA_TYPE_LONG -> r.readLongLE();
                case LegacyContentMapper.DATA_TYPE_POS -> { r.readIntLE(); r.readIntLE(); r.readIntLE(); }
                case LegacyContentMapper.DATA_TYPE_STRING -> { int len = r.readShortLE() & 0xFFFF; r.readBytes(len); }
                case LegacyContentMapper.DATA_TYPE_SLOT -> { r.readShortLE(); r.readByte(); r.readShortLE(); }
                case LegacyContentMapper.DATA_TYPE_FLOAT -> r.readFloatLE();
                default -> r.readByte();
            }
        }
        if (expected == 1) {
            assertTrue(found, "SkeletonType key 0x10 debe viajar en el dump proto=" + proto);
            assertEquals(1, value, "SkeletonType=1 (wither) proto=" + proto);
        } else {
            assertFalse(found, "esqueleto normal NO debe llevar SkeletonType proto=" + proto);
        }
    }

    /** Parsea un dump de metadata legacy (formato (type<<5)|key) y dice si aparece la key 16 (0x10). */
    private static boolean parseLegacyMetadataHasKey16(byte[] metadata, LegacyProtocol proto) {
        LegacyStream r = LegacyStream.reader(metadata);
        while (r.remaining() > 0) {
            int b = r.readByte() & 0xFF;
            if (b == 0x7F) {
                return false; // terminador: la key 16 no aparecio antes
            }
            int type = (b >> 5) & 0x7;
            int key = b & 0x1F;
            if (key == 16 && type == LegacyContentMapper.DATA_TYPE_BYTE) {
                return true;
            }
            switch (type) {
                case LegacyContentMapper.DATA_TYPE_BYTE -> r.readByte();
                case LegacyContentMapper.DATA_TYPE_SHORT -> r.readShortLE();
                case LegacyContentMapper.DATA_TYPE_INT -> r.readIntLE();
                case LegacyContentMapper.DATA_TYPE_LONG -> r.readLongLE();
                case LegacyContentMapper.DATA_TYPE_POS -> { r.readIntLE(); r.readIntLE(); r.readIntLE(); }
                case LegacyContentMapper.DATA_TYPE_STRING -> { int len = r.readShortLE() & 0xFFFF; r.readBytes(len); }
                default -> r.readByte();
            }
        }
        return false;
    }
}
