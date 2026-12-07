package org.CreadoresProgram.Craftsmine;

import cn.nukkit.entity.data.Skin;
import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import org.CreadoresProgram.Craftsmine.network.LegacyPipelineHandler;
import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry;
import org.CreadoresProgram.Craftsmine.protocol.BatchCodec;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Regresion de la extension a 113 (1.1) del mismo metodo de reemplazo de skins que existe para
 * 41-112 (PacketTranslator.translatePlayerListOutbound + resolveRealPlayerSkin):
 *
 * - BinaryStream.putSkin de Nukkit-MOT degrada a Steve (8192B) cualquier skin != 8192B para
 *   protocolos < v1_2_13 (BinaryStream.java:510-516), incluyendo el canonico 113.
 * - El AddPlayerPacket v113 no lleva skin (AddPlayerPacket.java:64-74), asi que el cliente 1.1
 *   solo conoce la skin del PlayerListPacket.
 * - patchPlayerListSkinsV113 (LegacyPipelineHandler, mismo patron de metodo de paquete que
 *   buildLegacyVehicleMoveAbsoluteInbound) restaura la skin real cacheada (misma cache y
 *   misma resolucion cache-primero que el metodo 41-112) preservando byte a byte uuid, eid,
 *   nombre, geometryData y xboxUserId.
 * - trySniffCanonicalV113Username detecta el login nativo 113 (sin reescribirlo) para registrar
 *   la sesion que luego recibe el parche saliente en LegacyPipelineHandler.
 */
final class Skins113RegressionTest {

    private static byte[] buildConnectionPayload(String displayName) {
        // Cadena realista: el displayName vive DENTRO del payload del JWT (como en un login
        // MCPE real), y extractDisplayName lo recupera decodificando el segmento base64url.
        String jwtPayload = "{\"extraData\":{\"displayName\":\"" + displayName + "\"}}";
        String jwtPayloadB64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(jwtPayload.getBytes(StandardCharsets.UTF_8));
        String chainJson = "{\"chain\":[\"header." + jwtPayloadB64 + ".signature\"]}";
        byte[] chainBytes = chainJson.getBytes(StandardCharsets.UTF_8);
        String skinJwt = "eyJhbGciOiJIUzI1NiJ9.eyJDbGllbnRSYW5kb21JZCI6MX0.sig";
        byte[] skinBytes = skinJwt.getBytes(StandardCharsets.UTF_8);
        LegacyStream payload = LegacyStream.writer(chainBytes.length + skinBytes.length + 16);
        payload.writeIntLE(chainBytes.length);
        payload.writeBytes(chainBytes);
        payload.writeIntLE(skinBytes.length);
        payload.writeBytes(skinBytes);
        return payload.toByteArray();
    }

    /** LoginPacket v113 canonico: pid 0x01 + intBE 113 + gameEdition + byteArray (LoginPacket.decode:55-69). */
    private static byte[] buildCanonicalV113Login(int protocol, String displayName) {
        byte[] connectionPayload = buildConnectionPayload(displayName);
        LegacyStream out = LegacyStream.writer(connectionPayload.length + 16);
        out.writeByte(ProtocolInfo_v113.LOGIN_PACKET & 0xFF);
        out.writeIntBE(protocol);
        out.writeByte(0); // gameEdition (90..129)
        out.writeByteArray(LegacyProtocol.PROTOCOL_113, connectionPayload);
        return out.toByteArray();
    }

    /** PlayerListPacket v113 ADD de 1 entrada, byte a byte como lo emite Nukkit-MOT. */
    private static LegacyStream buildPlayerListV113(
            UUID uuid, long eid, String name, String skinId, byte[] skinData,
            String geometryName, String geometryData, String xboxUserId
    ) {
        LegacyStream pl = LegacyStream.writer(skinData.length + 256);
        pl.writeByte(ProtocolInfo_v113.PLAYER_LIST_PACKET & 0xFF);
        pl.writeByte(0); // TYPE_ADD
        pl.writeUnsignedVarInt(1);
        pl.writeUUID(uuid);
        // DataPacket.putEntityUniqueId v113: uvarint SIN zigzag (DataPacket.java:158-163)
        pl.writeUnsignedVarLong(eid);
        pl.writeString(LegacyProtocol.PROTOCOL_113, name);
        pl.writeString(LegacyProtocol.PROTOCOL_113, skinId);
        pl.writeByteArray(LegacyProtocol.PROTOCOL_113, skinData);
        pl.writeString(LegacyProtocol.PROTOCOL_113, geometryName);
        pl.writeString(LegacyProtocol.PROTOCOL_113, geometryData);
        pl.writeString(LegacyProtocol.PROTOCOL_113, xboxUserId);
        return pl;
    }

    private static final class ParsedEntry {
        UUID uuid;
        long eid;
        String name;
        String skinId;
        byte[] skinData;
        String geometryName;
        String geometryData;
        String xboxUserId;
    }

    private static ParsedEntry[] parsePlayerListV113(byte[] packet, int count) {
        LegacyStream in = LegacyStream.reader(packet, 1, packet.length - 1);
        assertEquals(0, in.readByte()); // TYPE_ADD
        assertEquals(count, in.readUnsignedVarInt());
        ParsedEntry[] entries = new ParsedEntry[count];
        for (int i = 0; i < count; i++) {
            ParsedEntry e = new ParsedEntry();
            e.uuid = in.readUUID();
            e.eid = in.readUnsignedVarLong();
            e.name = in.readString(LegacyProtocol.PROTOCOL_113);
            e.skinId = in.readString(LegacyProtocol.PROTOCOL_113);
            e.skinData = in.readByteArray(LegacyProtocol.PROTOCOL_113);
            e.geometryName = in.readString(LegacyProtocol.PROTOCOL_113);
            e.geometryData = in.readString(LegacyProtocol.PROTOCOL_113);
            e.xboxUserId = in.readString(LegacyProtocol.PROTOCOL_113);
            entries[i] = e;
        }
        assertEquals(0, in.remaining());
        return entries;
    }

    @Test
    void sniffsCanonicalV113LoginUsername() {
        byte[] login = buildCanonicalV113Login(113, "Jugador113");
        assertEquals("Jugador113", LegacyPipelineHandler.trySniffCanonicalV113Username(login));
    }

    @Test
    void sniffRejectsNonCanonicalProtocolsAndForeignPids() {
        // 137 (1.2.0) y 200: clientes modernos, sin registro (siguen detached como hoy)
        assertNull(LegacyPipelineHandler.trySniffCanonicalV113Username(buildCanonicalV113Login(137, "Modern")));
        assertNull(LegacyPipelineHandler.trySniffCanonicalV113Username(buildCanonicalV113Login(200, "Modern")));
        // 112 (1.1.0.9): legado, lo normaliza tryNormalizeLogin; el sniff canonico NO lo toma
        assertNull(LegacyPipelineHandler.trySniffCanonicalV113Username(buildCanonicalV113Login(112, "Legado")));
        // pid ajeno al login
        byte[] notLogin = buildCanonicalV113Login(113, "X");
        notLogin[0] = 0x09; // TextPacket
        assertNull(LegacyPipelineHandler.trySniffCanonicalV113Username(notLogin));
        // truncado
        assertNull(LegacyPipelineHandler.trySniffCanonicalV113Username(Arrays.copyOf(notLogin, 4)));
        assertNull(LegacyPipelineHandler.trySniffCanonicalV113Username(null));
    }

    @Test
    void restoresCachedRealSkinForNative113() {
        SessionProtocolRegistry registry = new SessionProtocolRegistry();
        UUID uuid = UUID.randomUUID();
        byte[] realSkin = new byte[Skin.DOUBLE_SKIN_SIZE]; // 64x64 = 16384B
        Arrays.fill(realSkin, (byte) 0x42);
        registry.cacheSkin(uuid, "JugadorHD", "Standard_CustomSlim", realSkin, true);

        // putSkin ya degrado la skin real (16384B) a Steve de 8192B en el encode v113
        byte[] original = buildPlayerListV113(
                uuid, 77L, "JugadorHD", "Standard_Custom", new byte[Skin.SINGLE_SKIN_SIZE],
                "geometry.humanoid.custom", "{}", "2535411111111"
        ).toByteArray();

        byte[] patched = LegacyPipelineHandler.patchPlayerListSkinsV113(original, registry);
        assertNotSame(original, patched);
        assertEquals(ProtocolInfo_v113.PLAYER_LIST_PACKET & 0xFF, patched[0] & 0xFF);

        ParsedEntry e = parsePlayerListV113(patched, 1)[0];
        assertEquals(uuid, e.uuid);
        assertEquals(77L, e.eid); // eid uvarint preservado sin releer
        assertEquals("JugadorHD", e.name);
        assertEquals("Standard_CustomSlim", e.skinId);
        assertEquals(Skin.DOUBLE_SKIN_SIZE, e.skinData.length);
        assertEquals((byte) 0x42, e.skinData[0]);
        assertEquals("geometry.humanoid.customSlim", e.geometryName);
        assertEquals("{}", e.geometryData); // geometryData preservado
        assertEquals("2535411111111", e.xboxUserId); // xboxUserId preservado
    }

    @Test
    void wideCachedSkinKeepsWideGeometry() {
        SessionProtocolRegistry registry = new SessionProtocolRegistry();
        UUID uuid = UUID.randomUUID();
        byte[] realSkin = new byte[Skin.DOUBLE_SKIN_SIZE];
        registry.cacheSkin(uuid, "Ancho", "Standard_Custom", realSkin, false);

        byte[] original = buildPlayerListV113(
                uuid, 5L, "Ancho", "Standard_Custom", new byte[Skin.SINGLE_SKIN_SIZE],
                "geometry.humanoid.custom", "{}", ""
        ).toByteArray();

        byte[] patched = LegacyPipelineHandler.patchPlayerListSkinsV113(original, registry);
        ParsedEntry e = parsePlayerListV113(patched, 1)[0];
        assertEquals("Standard_Custom", e.skinId);
        assertEquals("geometry.humanoid.custom", e.geometryName);
    }

    @Test
    void keepsHd128SkinFor113Target() {
        SessionProtocolRegistry registry = new SessionProtocolRegistry();
        UUID uuid = UUID.randomUUID();
        byte[] hdSkin = new byte[128 * 128 * 4]; // 65536B
        Arrays.fill(hdSkin, (byte) 0x7F);
        registry.cacheSkin(uuid, "HD", "Standard_Custom", hdSkin, false);

        byte[] original = buildPlayerListV113(
                uuid, 1L, "HD", "Standard_Custom", new byte[Skin.SINGLE_SKIN_SIZE],
                "geometry.humanoid.custom", "{}", "1"
        ).toByteArray();

        byte[] patched = LegacyPipelineHandler.patchPlayerListSkinsV113(original, registry);
        ParsedEntry e = parsePlayerListV113(patched, 1)[0];
        // normalizeSkinData(113) (dst >= 100) deja pasar 65536B tal cual
        assertEquals(65536, e.skinData.length);
        assertEquals((byte) 0x7F, e.skinData[0]);
    }

    @Test
    void noCachedSkinReturnsSameReferenceUntouched() {
        SessionProtocolRegistry registry = new SessionProtocolRegistry();
        UUID unknown = UUID.randomUUID();
        byte[] original = buildPlayerListV113(
                unknown, 9L, "Desconocido", "Standard_Custom", new byte[Skin.SINGLE_SKIN_SIZE],
                "geometry.humanoid.custom", "{}", ""
        ).toByteArray();

        assertSame(original, LegacyPipelineHandler.patchPlayerListSkinsV113(original, registry));
    }

    @Test
    void alreadyRealSkinReturnsSameReference() {
        SessionProtocolRegistry registry = new SessionProtocolRegistry();
        UUID uuid = UUID.randomUUID();
        // skin 8192B REAL (64x32 de era): putSkin no la degrada y la cache coincide byte a byte
        byte[] eraSkin = new byte[Skin.SINGLE_SKIN_SIZE];
        Arrays.fill(eraSkin, (byte) 0x33);
        registry.cacheSkin(uuid, "Era", "Standard_Custom", eraSkin, false);

        byte[] original = buildPlayerListV113(
                uuid, 3L, "Era", "Standard_Custom", Arrays.copyOf(eraSkin, eraSkin.length),
                "geometry.humanoid.custom", "{}", ""
        ).toByteArray();

        assertSame(original, LegacyPipelineHandler.patchPlayerListSkinsV113(original, registry));
    }

    @Test
    void removeTypeAndNonPlayerListPacketsUntouched() {
        SessionProtocolRegistry registry = new SessionProtocolRegistry();
        UUID uuid = UUID.randomUUID();
        byte[] realSkin = new byte[Skin.DOUBLE_SKIN_SIZE];
        registry.cacheSkin(uuid, "X", "Standard_Custom", realSkin, false);

        // TYPE_REMOVE: uuids solamente
        LegacyStream remove = LegacyStream.writer(32);
        remove.writeByte(ProtocolInfo_v113.PLAYER_LIST_PACKET & 0xFF);
        remove.writeByte(1); // TYPE_REMOVE
        remove.writeUnsignedVarInt(1);
        remove.writeUUID(uuid);
        byte[] removePacket = remove.toByteArray();
        assertSame(removePacket, LegacyPipelineHandler.patchPlayerListSkinsV113(removePacket, registry));

        // pid ajeno al PlayerList
        byte[] other = buildPlayerListV113(uuid, 1L, "X", "Standard_Custom", new byte[8192], "g", "{}", "1").toByteArray();
        other[0] = 0x09; // TextPacket
        assertSame(other, LegacyPipelineHandler.patchPlayerListSkinsV113(other, registry));
    }

    @Test
    void multipleEntriesPatchOnlyCachedOne() {
        SessionProtocolRegistry registry = new SessionProtocolRegistry();
        UUID cachedUuid = UUID.randomUUID();
        UUID unknownUuid = UUID.randomUUID();
        byte[] realSkin = new byte[Skin.DOUBLE_SKIN_SIZE];
        Arrays.fill(realSkin, (byte) 0x55);
        registry.cacheSkin(cachedUuid, "ConSkin", "Standard_Custom", realSkin, false);

        byte[] unknownSkin = new byte[Skin.SINGLE_SKIN_SIZE];
        Arrays.fill(unknownSkin, (byte) 0x11);

        LegacyStream pl = LegacyStream.writer(40000);
        pl.writeByte(ProtocolInfo_v113.PLAYER_LIST_PACKET & 0xFF);
        pl.writeByte(0); // TYPE_ADD
        pl.writeUnsignedVarInt(2);
        // entrada 1: con cache -> se parchea
        pl.writeUUID(cachedUuid);
        pl.writeUnsignedVarLong(10L);
        pl.writeString(LegacyProtocol.PROTOCOL_113, "ConSkin");
        pl.writeString(LegacyProtocol.PROTOCOL_113, "Standard_Custom");
        pl.writeByteArray(LegacyProtocol.PROTOCOL_113, new byte[Skin.SINGLE_SKIN_SIZE]);
        pl.writeString(LegacyProtocol.PROTOCOL_113, "geometry.humanoid.custom");
        pl.writeString(LegacyProtocol.PROTOCOL_113, "geom-uno");
        pl.writeString(LegacyProtocol.PROTOCOL_113, "111");
        // entrada 2: sin cache -> byte-identica
        pl.writeUUID(unknownUuid);
        pl.writeUnsignedVarLong(11L);
        pl.writeString(LegacyProtocol.PROTOCOL_113, "SinCache");
        pl.writeString(LegacyProtocol.PROTOCOL_113, "Standard_CustomSlim");
        pl.writeByteArray(LegacyProtocol.PROTOCOL_113, unknownSkin);
        pl.writeString(LegacyProtocol.PROTOCOL_113, "geometry.humanoid.customSlim");
        pl.writeString(LegacyProtocol.PROTOCOL_113, "geom-dos");
        pl.writeString(LegacyProtocol.PROTOCOL_113, "222");
        byte[] original = pl.toByteArray();

        byte[] patched = LegacyPipelineHandler.patchPlayerListSkinsV113(original, registry);
        assertNotSame(original, patched);
        ParsedEntry[] entries = parsePlayerListV113(patched, 2);
        assertEquals(cachedUuid, entries[0].uuid);
        assertEquals(Skin.DOUBLE_SKIN_SIZE, entries[0].skinData.length);
        assertEquals((byte) 0x55, entries[0].skinData[0]);
        assertEquals("geom-uno", entries[0].geometryData);
        assertEquals("111", entries[0].xboxUserId);
        // la entrada sin cache viaja intacta
        assertEquals(unknownUuid, entries[1].uuid);
        assertEquals(11L, entries[1].eid);
        assertEquals("SinCache", entries[1].name);
        assertEquals("Standard_CustomSlim", entries[1].skinId);
        assertArrayEquals(unknownSkin, entries[1].skinData);
        assertEquals("geometry.humanoid.customSlim", entries[1].geometryName);
        assertEquals("geom-dos", entries[1].geometryData);
        assertEquals("222", entries[1].xboxUserId);
    }

    @Test
    void truncatedOrCorruptPacketsFailSafeUntouched() {
        SessionProtocolRegistry registry = new SessionProtocolRegistry();
        UUID uuid = UUID.randomUUID();
        byte[] realSkin = new byte[Skin.DOUBLE_SKIN_SIZE];
        registry.cacheSkin(uuid, "X", "Standard_Custom", realSkin, false);

        byte[] original = buildPlayerListV113(
                uuid, 2L, "X", "Standard_Custom", new byte[Skin.SINGLE_SKIN_SIZE],
                "geometry.humanoid.custom", "{}", "77"
        ).toByteArray();

        // truncado a mitad del xboxUserId: fail-safe sin parchear
        byte[] truncated = Arrays.copyOf(original, original.length - 10);
        assertSame(truncated, LegacyPipelineHandler.patchPlayerListSkinsV113(truncated, registry));

        // count mayor que las entradas reales
        byte[] badCount = original.clone();
        badCount[2] = 0x7F; // uvarint gigante
        assertSame(badCount, LegacyPipelineHandler.patchPlayerListSkinsV113(badCount, registry));

        // paquete demasiado corto
        byte[] tooShort = Arrays.copyOf(original, 3);
        assertSame(tooShort, LegacyPipelineHandler.patchPlayerListSkinsV113(tooShort, registry));

        assertSame(null, LegacyPipelineHandler.patchPlayerListSkinsV113(null, registry));
    }

    @Test
    void batchReencodeFor113RoundTripsSubPackets() throws Exception {
        SessionProtocolRegistry registry = new SessionProtocolRegistry();
        UUID uuid = UUID.randomUUID();
        byte[] realSkin = new byte[Skin.DOUBLE_SKIN_SIZE];
        Arrays.fill(realSkin, (byte) 0x42);
        registry.cacheSkin(uuid, "HD", "Standard_CustomSlim", realSkin, true);

        byte[] playerList = buildPlayerListV113(
                uuid, 21L, "HD", "Standard_Custom", new byte[Skin.SINGLE_SKIN_SIZE],
                "geometry.humanoid.custom", "{}", "42"
        ).toByteArray();
        byte[] patchedPlayerList = LegacyPipelineHandler.patchPlayerListSkinsV113(playerList, registry);

        byte[] otherSub = {0x09, 0x01, 0x02, 0x03}; // TextPacket cualquiera

        // framing v113 (110..113): zlib(uvarint(len)+sub) como encodeRakNetBatchBody
        byte[] body = BatchCodec.encodeRakNetBatchBody(
                LegacyProtocol.PROTOCOL_113, List.of(otherSub, patchedPlayerList), 6
        );
        byte[] raw = BatchCodec.inflateZlibOrRaw(body, 0, body.length, 4 * 1024 * 1024);
        List<byte[]> decoded = BatchCodec.unpackSubPackets(raw, false);

        assertEquals(2, decoded.size());
        assertArrayEquals(otherSub, decoded.get(0));
        assertArrayEquals(patchedPlayerList, decoded.get(1));

        // idempotencia: re-parchear el resultado ya parcheado no cambia nada
        assertSame(decoded.get(1), LegacyPipelineHandler.patchPlayerListSkinsV113(decoded.get(1), registry));
    }
}
