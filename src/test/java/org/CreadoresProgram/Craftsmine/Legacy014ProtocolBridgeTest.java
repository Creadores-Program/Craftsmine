package org.CreadoresProgram.Craftsmine;

import cn.nukkit.nbt.NBTIO;
import cn.nukkit.nbt.tag.CompoundTag;
import cn.nukkit.utils.BinaryStream;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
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

        PacketTranslator.OutboundResult addOut = PacketTranslator.translateOutbound(addIn.toByteArray(), LegacyProtocol.PROTOCOL_70, true, null, state);
        assertFalse(addOut.suppress());
        assertEquals(0x96, addOut.legacyPacket()[0] & 0xFF);
        LegacyStream addRead = LegacyStream.reader(addOut.legacyPacket(), 1, addOut.legacyPacket().length - 1);
        assertEquals(playerUuid, addRead.readUUID(LegacyProtocol.PROTOCOL_70));

        // RemoveEntity sobre ese player -> 0x97 RemovePlayerPacket
        LegacyStream remIn = LegacyStream.writer(8);
        remIn.writeByte(ProtocolInfo_v113.REMOVE_ENTITY_PACKET & 0xFF);
        remIn.writeUnsignedVarLong(42L);
        PacketTranslator.OutboundResult remPlayerOut = PacketTranslator.translateOutbound(remIn.toByteArray(), LegacyProtocol.PROTOCOL_70, true, null, state);
        assertEquals(0x97, remPlayerOut.legacyPacket()[0] & 0xFF);
        LegacyStream remRead = LegacyStream.reader(remPlayerOut.legacyPacket(), 1, remPlayerOut.legacyPacket().length - 1);
        assertEquals(42L, remRead.readLongBE());
        assertEquals(playerUuid, remRead.readUUID(LegacyProtocol.PROTOCOL_70));

        // RemoveEntity sobre entidad no jugador -> 0x99 RemoveEntityPacket
        LegacyStream remMob = LegacyStream.writer(8);
        remMob.writeByte(ProtocolInfo_v113.REMOVE_ENTITY_PACKET & 0xFF);
        remMob.writeUnsignedVarLong(99L);
        PacketTranslator.OutboundResult remMobOut = PacketTranslator.translateOutbound(remMob.toByteArray(), LegacyProtocol.PROTOCOL_70, true, null, state);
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

        // Entidades 0.15+ degradadas < 80; WitherSkeleton (48) ya NO se degrada: es entidad nativa
        // 0.12.1+ (Nukkit-Retro EntityWitherSkeleton NETWORK_ID=48) y debe llegar tal cual a 0.14.x
        assertEquals(11, LegacyContentMapper.mapEntityTypeOutbound(23, LegacyProtocol.PROTOCOL_70));
        assertEquals(48, LegacyContentMapper.mapEntityTypeOutbound(48, LegacyProtocol.PROTOCOL_70));
        assertEquals(34, LegacyContentMapper.mapEntityTypeOutbound(46, LegacyProtocol.PROTOCOL_70));
        assertEquals(32, LegacyContentMapper.mapEntityTypeOutbound(47, LegacyProtocol.PROTOCOL_70));
        assertNull(LegacyContentMapper.mapAttributeNameOutbound("minecraft:horse.jump_strength", LegacyProtocol.PROTOCOL_70));
        assertEquals("horse.jumpStrength", LegacyContentMapper.mapAttributeNameOutbound("minecraft:horse.jump_strength", LegacyProtocol.PROTOCOL_80));

        // Creativo 0.14.x en ContainerSetContent (0x79): lista EXACTA vanilla de creativeitems60.json
        // (Nukkit-Retro Item.java:1475 + Player.java:1255-1259), 474 items, SIN items 0.15.0+
        LegacyStream creativeIn = LegacyStream.writer(64);
        creativeIn.writeByte(ProtocolInfo_v113.CONTAINER_SET_CONTENT_PACKET & 0xFF);
        creativeIn.writeUnsignedVarInt(0x79);
        creativeIn.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, -1L);
        creativeIn.writeUnsignedVarInt(1);
        creativeIn.writeSlot(LegacyProtocol.PROTOCOL_113, new LegacyStream.LegacySlot(1, 0, 1, new byte[0], new String[0], new String[0]));
        creativeIn.writeUnsignedVarInt(0);

        PacketTranslator.OutboundResult creativeOut = PacketTranslator.translateOutbound(creativeIn.toByteArray(), LegacyProtocol.PROTOCOL_70, true);
        assertFalse(creativeOut.suppress());
        assertEquals(0xB9, creativeOut.legacyPacket()[0] & 0xFF);
        LegacyStream cRead = LegacyStream.reader(creativeOut.legacyPacket(), 1, creativeOut.legacyPacket().length - 1);
        assertEquals(0x79, cRead.readByte());
        int count = cRead.readShortBE();
        assertEquals(474, count, "La lista creativa 0.14.x debe ser la exacta de creativeitems60.json");
        Set<Integer> keys = new HashSet<>();
        List<Integer> firstKeys = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            LegacyStream.LegacySlot s = cRead.readSlot(LegacyProtocol.PROTOCOL_70);
            keys.add((s.id() << 16) | (s.meta() & 0xFFFF));
            if (i < 6) {
                firstKeys.add((s.id() << 16) | (s.meta() & 0xFFFF));
            }
            assertNotEquals(29, s.id());
            assertNotEquals(33, s.id());
            assertNotEquals(420, s.id());
            assertNotEquals(421, s.id());
        }
        // Orden vanilla exacto de creativeitems60.json (primeros 6: cobblestone + stone bricks)
        assertEquals(List.of((4 << 16), (98 << 16), (98 << 16) | 1, (98 << 16) | 2, (98 << 16) | 3, (48 << 16)), firstKeys);
        // Items vanilla 0.14 presentes
        assertTrue(keys.contains(5 << 16));
        assertTrue(keys.contains((383 << 16) | 15));
        assertTrue(keys.contains((383 << 16) | 32));
        assertTrue(keys.contains((383 << 16) | 17));
        assertTrue(keys.contains((351 << 16) | 8));
        // Items 0.15.0+ EXCLUIDOS de la lista creativa 0.14.x (crashean la pestana creativa)
        assertFalse(keys.contains(404 << 16));
        assertFalse(keys.contains(389 << 16));
        assertFalse(keys.contains(165 << 16));
        assertFalse(keys.contains(175 << 16));
        assertFalse(keys.contains((460 << 16) | 1));
        assertFalse(keys.contains((373 << 16) | 5));
        assertFalse(keys.contains((383 << 16) | 45));
        assertTrue(keys.contains((349 << 16) | 1)); // conejo crudo: SI es vanilla 0.14
        assertFalse(keys.contains((333 << 16) | 2));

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
        chest.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, -1L);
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
        beacon.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, -1L);
        PacketTranslator.OutboundResult beaconOut = PacketTranslator.translateOutbound(beacon.toByteArray(), LegacyProtocol.PROTOCOL_70, true);
        assertTrue(beaconOut.suppress());

        // En 0.15.x (84) el Beacon SI es un tipo valido: el paquete sigue pasando (sin cambios 80-112)
        PacketTranslator.OutboundResult beacon84 = PacketTranslator.translateOutbound(beacon.toByteArray(), LegacyProtocol.PROTOCOL_84, true);
        assertFalse(beacon84.suppress());
    }

    @Test
    void testPre80AddEntityExactLayoutAndWitherSkeletonMetadata() {
        // Wither Skeleton (48): entidad NATIVA de 0.14.x (anadida en MCPE 0.12.1, Nukkit-Retro
        // EntityWitherSkeleton NETWORK_ID=48) -> AddEntityPacket 0x98 con type intBE(48) tal cual,
        // layout exacto < v0_15_4 (AddEntityPacket.java:40-56): SIN int de modificadores y
        // yaw/pitch en GRADOS (el v113 viaja escalado *256/360).
        LegacyStream wither = LegacyStream.writer(96);
        wither.writeByte(ProtocolInfo_v113.ADD_ENTITY_PACKET & 0xFF);
        wither.writeEntityUniqueId(LegacyProtocol.PROTOCOL_113, 777L);
        wither.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, 777L);
        wither.writeUnsignedVarInt(48); // WitherSkeleton nativo
        wither.writeVector3(LegacyProtocol.PROTOCOL_113, 1.25f, 65.5f, -3.75f);
        wither.writeVector3(LegacyProtocol.PROTOCOL_113, 0f, 0f, 0f);
        wither.writeFloatLE(45f * (256.0f / 360.0f)); // pitch escalado v113 (Nukkit-MOT escribe pitch primero)
        wither.writeFloatLE(90f * (256.0f / 360.0f)); // yaw escalado v113
        wither.writeUnsignedVarInt(0); // sin atributos
        wither.writeUnsignedVarInt(2); // 2 entradas de metadata v113
        wither.writeUnsignedVarInt(0); // key 0 DATA_FLAGS
        wither.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_LONG);
        wither.writeVarLong(1L << 3); // DATA_FLAG_SPRINTING
        wither.writeUnsignedVarInt(7); // key 7 DATA_AIR
        wither.writeUnsignedVarInt(LegacyContentMapper.DATA_TYPE_SHORT);
        wither.writeShortLE(300);

        PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(wither.toByteArray(), LegacyProtocol.PROTOCOL_70, true);
        assertFalse(out.suppress());
        assertEquals(0x98, out.legacyPacket()[0] & 0xFF);
        LegacyStream r = LegacyStream.reader(out.legacyPacket(), 1, out.legacyPacket().length - 1);
        assertEquals(777L, r.readEntityRuntimeId(LegacyProtocol.PROTOCOL_70));
        assertEquals(48, r.readIntBE()); // WitherSkeleton SIN reemplazo
        assertEquals(1.25f, r.readFloatBE(), 0.0001f);
        assertEquals(65.5f, r.readFloatBE(), 0.0001f);
        assertEquals(-3.75f, r.readFloatBE(), 0.0001f);
        assertEquals(0f, r.readFloatBE(), 0.0001f);
        assertEquals(0f, r.readFloatBE(), 0.0001f);
        assertEquals(0f, r.readFloatBE(), 0.0001f);
        assertEquals(90f, r.readFloatBE(), 0.0001f);  // yaw en GRADOS
        assertEquals(45f, r.readFloatBE(), 0.0001f);  // pitch en GRADOS

        // Metadata 0.14.x exacta (Nukkit-Retro Binary.writeLegacyMetadata, Binary.java:147-181):
        // flags byte (bit 3 sprinting) + showNametag/silent/noAi (del handler de flags), air LShort 300,
        // nametag "", leadHolder LLong -1, lead byte 0 y terminador 0x7F. SIN int de modificadores antes.
        byte[] meta = r.readBytes(26);
        byte[] expected = new byte[]{
                0x00, 0x08,             // key 0 (byte) flags = sprinting (1<<3)
                0x03, 0x00,             // key 3 showNametag = 0
                0x04, 0x00,             // key 4 silent = 0
                0x0F, 0x00,             // key 15 noAi = 0
                0x21, 0x2C, 0x01,       // key 1 (short LE) air = 300
                (byte) 0x82, 0x00, 0x00,// key 2 (string) nametag = ""
                (byte) 0xF7,            // key 23 (long): (7 << 5) | 23
                (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF,
                0x18, 0x00,             // key 24 lead = 0
                0x7F                    // terminador
        };
        assertArrayEquals(expected, meta);
        assertEquals(0, r.readShortBE()); // links shortBE(0) al final
        assertEquals(0, r.remaining());

        // El total del payload equivale al layout Nukkit-Retro SIN los 4 bytes del int modificador
        // (antes el paquete 0.14 tenia 00 00 00 00 extra entre pitch y la metadata).
        assertEquals(8 + 4 + 12 + 12 + 8 + meta.length + 2, out.legacyPacket().length - 1);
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
}
