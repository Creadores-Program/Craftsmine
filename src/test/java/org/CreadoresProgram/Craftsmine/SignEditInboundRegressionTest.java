package org.CreadoresProgram.Craftsmine;

import cn.nukkit.nbt.NBTIO;
import cn.nukkit.nbt.tag.CompoundTag;
import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteOrder;

import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketIdMapper;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;

/**
 * Regresion del BlockEntityDataPacket inbound (edicion de letreros, cliente -> servidor) para 41-112.
 *
 * Wire de la era verificado contra PocketMine-MP commit a commit (el servidor de referencia que
 * entretenia a los clientes reales 0.14/0.15/0.16):
 * - 0.14.2 (p60, ac482621a) y 0.14.3/0.15.x (p70-84, e2d079a7d/ef8227a07): 3xInt big-endian
 *   (Binary::readInt = unpack("N")) + NBT LITTLE_ENDIAN clasico sin flag network
 *   (Player.php:2820-2821: new NBT(NBT::LITTLE_ENDIAN); $nbt->read($packet->namedtag)).
 * - 0.16 (p91, 902dd4258): getBlockCoords = VarInt(x) + Byte(y) + VarInt(z)
 *   (BinaryStream.php:290-294) + NBT network=true (Player.php:2832-2833; NBT.php:648-651
 *   getString=getByte, NBT.php:609-614 getInt=Binary::readVarInt).
 * - 1.0+ (92-112): layout VarInt/UnsignedVarInt/VarInt + NBT network, byte a byte identico al
 *   v113 canonico (295d9bc80 DataPacket.php:228-232 getBlockPosition).
 *
 * Lo que espera Nukkit-MOT v113 (jar MOT-SNAPSHOT): Player.java:6497-6505 decodifica
 * BlockVector3(getVarInt, getUnsignedVarInt, getVarInt) y namedTag = get(); el procesamiento
 * (Player.java:6504-6505) hace NBTIO.read(namedTag, LITTLE_ENDIAN, network=true) y
 * BlockEntitySign.updateCompoundTag (protocol 113 < v1_2_0=137) lee id="Sign" + Text1..Text4
 * via readLegacyLines. Sin el case 0x38 inbound, el payload crudo 41-84 (IntBE + NBT clasico)
 * producian coordenadas inservibles -> getBlockEntity(pos)=null -> el texto nunca llegaba,
 * aunque el de jugadores 1.1+ (paquete ya canonico) funcionaba.
 */
class SignEditInboundRegressionTest {

    /** pid legacy del BlockEntityDataPacket segun la familia (PacketIdMapper: 0xBD V0_14,
     *  0x32 V0_15, 0x37 V0_16, 0x38 V1_0_0/V1_0_4/V1_1_0_EARLY, 0x39 V1_0_5; V1_1_0 es canonico). */
    private int legacyBlockEntityPid(LegacyProtocol src) {
        switch (src.getFamily()) {
            case V0_9_10 -> {
                return 0xB8;
            }
            case V0_11 -> {
                return 0xAD;
            }
            case V0_12, V0_13, V0_14 -> {
                return 0xBD;
            }
            case V0_15 -> {
                return 0x32;
            }
            case V0_16 -> {
                return 0x37;
            }
            case V1_0_5 -> {
                return 0x39;
            }
            default -> {
                return 0x38;
            }
        }
    }

    private static void writeNbtStringClassic(LegacyStream out, String s) {
        byte[] bytes = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        out.writeShortLE(bytes.length);
        out.writeBytes(bytes);
    }

    /**
     * Serializa el NBT del letrero como lo enviaba el cliente 41-84: LittleEndianNBT clasico
     * (strings con Short LE de longitud, Int LE fijos), igual que el NBT::read de la era.
     */
    private byte[] buildSignNbtClassic(int x, int y, int z, String l1, String l2, String l3, String l4) {
        LegacyStream out = LegacyStream.writer(96);
        out.writeByte(10); // TAG_Compound (raiz con nombre, como lo escribe el cliente)
        writeNbtStringClassic(out, "");
        out.writeByte(8);
        writeNbtStringClassic(out, "id");
        writeNbtStringClassic(out, "Sign");
        out.writeByte(8);
        writeNbtStringClassic(out, "Text1");
        writeNbtStringClassic(out, l1);
        out.writeByte(8);
        writeNbtStringClassic(out, "Text2");
        writeNbtStringClassic(out, l2);
        out.writeByte(8);
        writeNbtStringClassic(out, "Text3");
        writeNbtStringClassic(out, l3);
        out.writeByte(8);
        writeNbtStringClassic(out, "Text4");
        writeNbtStringClassic(out, l4);
        out.writeByte(3); // TAG_Int x
        writeNbtStringClassic(out, "x");
        out.writeIntLE(x);
        out.writeByte(3); // TAG_Int y
        writeNbtStringClassic(out, "y");
        out.writeIntLE(y);
        out.writeByte(3); // TAG_Int z
        writeNbtStringClassic(out, "z");
        out.writeIntLE(z);
        out.writeByte(0); // TAG_End
        return out.toByteArray();
    }

    private static void writeNbtStringNetwork(LegacyStream out, String s) {
        byte[] bytes = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        out.writeUnsignedVarInt(bytes.length);
        out.writeBytes(bytes);
    }

    /**
     * Serializa el NBT del letrero como lo enviaba el cliente 90-112: NetworkLittleEndianNBT
     * (strings con UnsignedVarInt de longitud, Int VarInt zigzag).
     */
    private byte[] buildSignNbtNetwork(int x, int y, int z, String l1, String l2, String l3, String l4) {
        LegacyStream out = LegacyStream.writer(96);
        out.writeByte(10);
        writeNbtStringNetwork(out, "");
        out.writeByte(8);
        writeNbtStringNetwork(out, "id");
        writeNbtStringNetwork(out, "Sign");
        for (int i = 1; i <= 4; i++) {
            out.writeByte(8);
            writeNbtStringNetwork(out, "Text" + i);
            writeNbtStringNetwork(out, switch (i) {
                case 1 -> l1;
                case 2 -> l2;
                case 3 -> l3;
                default -> l4;
            });
        }
        out.writeByte(3);
        writeNbtStringNetwork(out, "x");
        out.writeVarInt(x);
        out.writeByte(3);
        writeNbtStringNetwork(out, "y");
        out.writeVarInt(y);
        out.writeByte(3);
        writeNbtStringNetwork(out, "z");
        out.writeVarInt(z);
        out.writeByte(0);
        return out.toByteArray();
    }

    /** Bloquea el paquete completo legado: pid de la era + coords de la era + NBT de la era. */
    private byte[] buildLegacySignEditPacket(LegacyProtocol src, int x, int y, int z, String[] lines) {
        LegacyStream out = LegacyStream.writer(160);
        out.writeByte(legacyBlockEntityPid(src));
        if (src.isV09Family()) {
            // 0.9/0.10: x int32, y int8, z int32 + NBT LittleEndian clasico
            out.writeIntBE(x);
            out.writeByte(y);
            out.writeIntBE(z);
            out.writeBytes(buildSignNbtClassic(x, y, z, lines[0], lines[1], lines[2], lines[3]));
        } else if (src.getProtocol() == 27) {
            // 0.11: x int32, y int8, z int32
            out.writeIntBE(x);
            out.writeByte(y);
            out.writeIntBE(z);
            out.writeBytes(buildSignNbtClassic(x, y, z, lines[0], lines[1], lines[2], lines[3]));
        } else if (src.isBefore90()) {
            // 0.12-0.15: 3xInt big-endian
            out.writeIntBE(x);
            out.writeIntBE(y);
            out.writeIntBE(z);
            out.writeBytes(buildSignNbtClassic(x, y, z, lines[0], lines[1], lines[2], lines[3]));
        } else {
            out.writeBlockPosition(src, x, y, z);
            out.writeBytes(buildSignNbtNetwork(x, y, z, lines[0], lines[1], lines[2], lines[3]));
        }
        return out.toByteArray();
    }

    /**
     * El paquete traducido debe ser decodificable por el lector v113 canonico de Nukkit-MOT
     * (BlockEntityDataPacket.decode + NBTIO.read network) y conservar id/Text1-4/coords intactos,
     * que es exactamente lo que consume BlockEntitySign.updateCompoundTag (readLegacyLines).
     */
    private void assertSignEditReachesNukkit(LegacyProtocol src, int x, int y, int z, String[] lines) {
        byte[] legacyPacket = buildLegacySignEditPacket(src, x, y, z, lines);
        int legacyPid = legacyPacket[0] & 0xFF;
        assertEquals(ProtocolInfo_v113.BLOCK_ENTITY_DATA_PACKET & 0xFF,
                PacketIdMapper.toV113(src, legacyPid), "pid debe mapear a 0x38 v113");

        PacketTranslator.InboundResult res = src.isV09Family()
                ? org.CreadoresProgram.Craftsmine.protocol.Legacy0910Translator.translateInbound(legacyPacket, src, null)
                : PacketTranslator.translateInbound(legacyPacket, src);
        assertFalse(res.suppress(), "el paquete no debe suprimirse");
        byte[] canonical = res.canonicalPacket();
        assertNotNull(canonical);
        assertEquals(ProtocolInfo_v113.BLOCK_ENTITY_DATA_PACKET & 0xFF, canonical[0] & 0xFF);

        // Decodificar como lo hace Nukkit-MOT v113
        LegacyStream in = LegacyStream.reader(canonical, 1, canonical.length - 1);
        int[] bp = in.readBlockPosition(LegacyProtocol.PROTOCOL_113);
        assertArrayEquals(new int[]{x, y, z}, bp, "coords deben preservarse para " + src);
        byte[] nbtBytes = in.readRemaining();
        CompoundTag nbt;
        try {
            nbt = NBTIO.read(new java.io.ByteArrayInputStream(nbtBytes), ByteOrder.LITTLE_ENDIAN, true);
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        }
        assertEquals("Sign", nbt.getString("id"), "id del tile");
        assertEquals(lines[0], nbt.getString("Text1"));
        assertEquals(lines[1], nbt.getString("Text2"));
        assertEquals(lines[2], nbt.getString("Text3"));
        assertEquals(lines[3], nbt.getString("Text4"));
    }

    @Test
    void signEditTextReachesServerFromAllLegacyEras() {
        String[] lines = {"Craftsmine", "Puente multiversion", "Letrero 41-112", "hola!"};
        for (LegacyProtocol src : LegacyProtocol.all()) {
            if (src.getProtocol() >= LegacyProtocol.CANONICAL_NUKKIT_PROTOCOL) {
                continue;
            }
            assertSignEditReachesNukkit(src, 12, 64, -34, lines);
        }
    }

    @Test
    void signEditNegativeAndLargeCoordsSurvive() {
        String[] lines = {"x", "y", "z", ""};
        for (LegacyProtocol src : LegacyProtocol.all()) {
            if (src.getProtocol() >= LegacyProtocol.CANONICAL_NUKKIT_PROTOCOL) {
                continue;
            }
            assertSignEditReachesNukkit(src, -400, 255, -400, lines);
        }
    }

    @Test
    void malformedNbtDropsPacketInsteadOfCorruptingServer() {
        // 41-84: pid + coords validas + NBT truncado: debe suprimirse en vez de reenviar basura.
        LegacyStream out = LegacyStream.writer(32);
        out.writeByte(0x32); // pid V0_15
        out.writeIntBE(10);
        out.writeIntBE(64);
        out.writeIntBE(10);
        out.writeByte(10); // raiz TAG_Compound truncada
        PacketTranslator.InboundResult res =
                PacketTranslator.translateInbound(out.toByteArray(), LegacyProtocol.PROTOCOL_81);
        assertTrue(res.suppress() || res.canonicalPacket() == null || res.canonicalPacket().length <= 1,
                "NBT invalido no debe llegar al servidor");
    }

    @Test
    void utf8SpanishTextSurvivesTranscoding() {
        String[] lines = {"¡Hola!", "áéíóú ñ", "0.14 → 1.1", ""};
        assertSignEditReachesNukkit(LegacyProtocol.PROTOCOL_70, 5, 32, 5, lines);
        assertSignEditReachesNukkit(LegacyProtocol.PROTOCOL_84, 5, 32, 5, lines);
        assertSignEditReachesNukkit(LegacyProtocol.PROTOCOL_91, 5, 32, 5, lines);
        assertSignEditReachesNukkit(LegacyProtocol.PROTOCOL_112, 5, 32, 5, lines);
    }
}
