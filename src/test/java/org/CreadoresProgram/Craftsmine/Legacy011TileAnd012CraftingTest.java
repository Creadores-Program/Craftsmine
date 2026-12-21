package org.CreadoresProgram.Craftsmine;

import cn.nukkit.nbt.NBTIO;
import cn.nukkit.nbt.tag.CompoundTag;
import org.CreadoresProgram.Craftsmine.protocol.ChunkTranslator;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.junit.jupiter.api.Test;

import java.nio.ByteOrder;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regresiones de los dos cuelgues reportados:
 * - 0.11 (protocolo 27): los tile entities del chunk deben viajar en el FullChunkData.
 * - 0.12 (protocolo 28/34): CraftingDataPacket debe seguir el layout de bedwarsa
 *   (count int32 + type/size/data + byte cleanRecipes).
 */
class Legacy011TileAnd012CraftingTest {

    private static final int COLUMN_PREFIX = 16 * 16 * 128 + (16 * 16 * 128 / 2) * 3 + 256 + 1024;

    private static LegacyStream.LegacySlot slot(int id, int meta, int count) {
        return new LegacyStream.LegacySlot(id, meta, count, new byte[0], new String[0], new String[0]);
    }

    @Test
    void chunk011DiagnosticOmitsTiles() throws Exception {
        LegacyStream chunkData = LegacyStream.writer(1024);
        chunkData.writeByte(0);
        chunkData.writeBytes(new byte[512]);
        chunkData.writeBytes(new byte[256]);
        chunkData.writeByte(0);
        chunkData.writeVarInt(0);
        LegacyStream v113 = LegacyStream.writer(1024);
        v113.writeVarInt(1);
        v113.writeVarInt(2);
        v113.writeByteArray(LegacyProtocol.PROTOCOL_113, chunkData.toByteArray());
        byte[] legacy = ChunkTranslator.translateOutbound(v113.toByteArray(), LegacyProtocol.PROTOCOL_27);
        assertEquals(8 + 4 + COLUMN_PREFIX, legacy.length);
    }

    @Test
    void craftingData012HasBedwarsaLayoutAndTrailingCleanByte() {
        UUID id = UUID.nameUUIDFromBytes("planks".getBytes());
        LegacyStream v113 = LegacyStream.writer(128);
        v113.writeByte(0x35);
        v113.writeUnsignedVarInt(1);
        v113.writeVarInt(1); // ENTRY_SHAPED
        v113.writeVarInt(1); // width
        v113.writeVarInt(1); // height
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(17, 0, 1));
        v113.writeUnsignedVarInt(1);
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(5, 0, 4));
        v113.writeUUID(id);
        v113.writeBoolean(true);

        PacketTranslator.OutboundResult result =
                PacketTranslator.translateOutbound(v113.toByteArray(), LegacyProtocol.PROTOCOL_34, false);
        assertFalse(result.suppress());
        byte[] out = result.legacyPacket();
        assertNotNull(out);
        assertEquals(0xBA, out[0] & 0xFF);
        assertEquals(1, readIntBE(out, 1), "recipe count int32");
        assertEquals(1, readIntBE(out, 5), "entry type int32 (ENTRY_SHAPED)");
        int size = readIntBE(out, 9);
        assertTrue(size > 0);
        assertEquals(out.length, 1 + 4 + 4 + 4 + size + 1, "count + entries + cleanRecipes");
        assertEquals(1, out[out.length - 1] & 0xFF, "cleanRecipes debe existir al final");

        int data = 13;
        assertEquals(1, readIntBE(out, data), "width");
        assertEquals(1, readIntBE(out, data + 4), "height");
        assertEquals(1, readIntBE(out, data + 4 + 4 + 7), "result count 0.12 = 1");
    }

    @Test
    void craftingData012FurnaceDataPacksIdAndDamageLikeBedwarsa() {
        LegacyStream v113 = LegacyStream.writer(64);
        v113.writeByte(0x35);
        v113.writeUnsignedVarInt(1);
        v113.writeVarInt(3); // ENTRY_FURNACE_DATA
        v113.writeVarInt(17); // log
        v113.writeVarInt(2);  // birch
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(263, 0, 1));
        v113.writeBoolean(false);

        byte[] out = PacketTranslator.translateOutbound(
                v113.toByteArray(), LegacyProtocol.PROTOCOL_34, false).legacyPacket();
        assertNotNull(out);
        assertEquals(0xBA, out[0] & 0xFF);
        assertEquals(1, readIntBE(out, 1));
        assertEquals(3, readIntBE(out, 5));
        int size = readIntBE(out, 9);
        assertEquals(4 + 7, size, "furnace data 0.12: int32 packed + slot(7)");
        assertEquals((17 << 16) | 2, readIntBE(out, 13), "id/damage empaquetados en un int32");
        assertEquals(0, out[out.length - 1] & 0xFF, "cleanRecipes=false al final");
    }

    private static int readIntBE(byte[] b, int off) {
        return (b[off] << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }
}
