package org.CreadoresProgram.Craftsmine;

import org.CreadoresProgram.Craftsmine.protocol.LegacyContentMapper;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Mesa de encantamientos 0.14.x-0.15.x (41-84): el nucleo v113 publica las opciones solo via
 * PlayerEnchantOptionsPacket, que viaja con id 0x6a (paquete ausente del pool 113,
 * Nukkit-MOT DataPacket.java:58-68). Los clientes de era (misma UI 0.14-0.15) exigen recibirlas
 * como una entrada ENTRY_ENCHANT_LIST=4 del CraftingDataPacket de era (Nukkit-Retro
 * EnchantInventory.java:178 sendEnchantmentList; Multiversion-014 legacy/p84
 * CraftingDataPacket.php:44 y :93-106; PocketMine old-src CraftingDataPacket.php:111-126).
 */
class EnchantOptions014Test {

    private static LegacyStream buildV113EnchantOptionsPacket() {
        // PlayerEnchantOptionsPacket v113: 3 opciones con enchants0 reales y enchants1/2 vacios
        // (EnchantmentHelper.createOption), primarySlot 0..2 en desorden para verificar el orden final.
        LegacyStream pk = LegacyStream.writer(96);
        pk.writeByte(0x6a);
        pk.writeUnsignedVarInt(3);
        // primarySlot=1: Protection 0 nivel 2 + Sharpness 9 nivel 3, coste 12
        pk.writeUnsignedVarInt(12);
        pk.writeIntLE(1);
        pk.writeUnsignedVarInt(2);
        pk.writeByte(0);
        pk.writeByte(2);
        pk.writeByte(9);
        pk.writeByte(3);
        pk.writeUnsignedVarInt(0);
        pk.writeUnsignedVarInt(0);
        pk.writeString(LegacyProtocol.PROTOCOL_113, "arcane");
        pk.writeUnsignedVarInt(0x10000001);
        // primarySlot=0: Efficiency 15 nivel 4, coste 5
        pk.writeUnsignedVarInt(5);
        pk.writeIntLE(0);
        pk.writeUnsignedVarInt(1);
        pk.writeByte(15);
        pk.writeByte(4);
        pk.writeUnsignedVarInt(0);
        pk.writeUnsignedVarInt(0);
        pk.writeString(LegacyProtocol.PROTOCOL_113, "elder");
        pk.writeUnsignedVarInt(0x10000002);
        // primarySlot=2: solo un encantamiento moderno (id 26 Mending) que 0.14 no conoce -> filtrado
        pk.writeUnsignedVarInt(7);
        pk.writeIntLE(2);
        pk.writeUnsignedVarInt(1);
        pk.writeByte(26);
        pk.writeByte(1);
        pk.writeUnsignedVarInt(0);
        pk.writeUnsignedVarInt(0);
        pk.writeString(LegacyProtocol.PROTOCOL_113, "mystery");
        pk.writeUnsignedVarInt(0x10000003);
        return pk;
    }

    @Test
    void translatesEnchantOptionsTo014CraftingDataEnchantList() {
        // 0.14.3 (70): CraftingDataPacket 0xBA con ENTRY_ENCHANT_LIST=4 en el sobre intBE de era
        PacketTranslator.OutboundResult res70 = LegacyContentMapper.translateEnchantOptionsOutbound(
                buildV113EnchantOptionsPacket().toByteArray(), LegacyProtocol.PROTOCOL_70);
        assertFalse(res70.suppress());
        assertNotNull(res70.legacyPacket());
        LegacyStream r = LegacyStream.reader(res70.legacyPacket());
        assertEquals(0xBA, r.readByte());
        assertEquals(1, r.readIntBE());
        assertEquals(4, r.readIntBE());
        int entryLen = r.readIntBE();
        byte[] entry = r.readBytes(entryLen);
        assertFalse(r.readBoolean());
        LegacyStream e = LegacyStream.reader(entry);
        assertEquals(3, e.readByte());
        // Opciones ordenadas por primarySlot (0,1,2)
        assertEquals(5, e.readIntBE());
        assertEquals(1, e.readByte());
        assertEquals(15, e.readIntBE());
        assertEquals(4, e.readIntBE());
        assertEquals("elder", e.readString(LegacyProtocol.PROTOCOL_70));
        assertEquals(12, e.readIntBE());
        assertEquals(2, e.readByte());
        assertEquals(0, e.readIntBE());
        assertEquals(2, e.readIntBE());
        assertEquals(9, e.readIntBE());
        assertEquals(3, e.readIntBE());
        assertEquals("arcane", e.readString(LegacyProtocol.PROTOCOL_70));
        assertEquals(7, e.readIntBE());
        assertEquals(0, e.readByte());
        assertEquals("mystery", e.readString(LegacyProtocol.PROTOCOL_70));

        // El reorden de horno del pipeline no toca paquetes con una sola entrada tipo 4
        byte[] reordered = LegacyStream.reorderCraftingDataFurnaceLast014(res70.legacyPacket());
        assertArrayEquals(res70.legacyPacket(), reordered);
    }

    @Test
    void translatesEnchantOptionsTo015CraftingDataEnchantList() {
        // 0.15.x (80-84): misma UI de era que 0.14, misma entrada ENTRY_ENCHANT_LIST=4 con el
        // mismo sobre intBE (Multiversion-014 legacy/p84/CraftingDataPacket.php:93-106 y :125-142,
        // byte-identico a p70); solo cambia el id de paquete: CRAFTING_DATA_PACKET=0x2f en la
        // familia V0_15 (legacy/p84/Info.php:84) resuelto por PacketIdMapper.
        byte[] v113 = buildV113EnchantOptionsPacket().toByteArray();
        byte[] p70 = LegacyContentMapper.translateEnchantOptionsOutbound(v113, LegacyProtocol.PROTOCOL_70).legacyPacket();
        assertNotNull(p70);

        PacketTranslator.OutboundResult res84 = LegacyContentMapper.translateEnchantOptionsOutbound(v113, LegacyProtocol.PROTOCOL_84);
        assertFalse(res84.suppress());
        byte[] p84 = res84.legacyPacket();
        assertNotNull(p84);
        assertEquals(0x2F, p84[0] & 0xFF);
        assertEquals(p70.length, p84.length);
        // El payload tras el id de paquete es byte-identico al de 0.14 (sobre y entrada de era)
        assertArrayEquals(Arrays.copyOfRange(p70, 1, p70.length), Arrays.copyOfRange(p84, 1, p84.length));

        // Camino completo 0.15.10 (84): sobre intBE + entrada tipo 4 + cleanRecipes=false
        LegacyStream r = LegacyStream.reader(p84);
        assertEquals(0x2F, r.readByte());
        assertEquals(1, r.readIntBE());
        assertEquals(4, r.readIntBE());
        int entryLen = r.readIntBE();
        byte[] entry = r.readBytes(entryLen);
        assertFalse(r.readBoolean());
        LegacyStream e = LegacyStream.reader(entry);
        assertEquals(3, e.readByte());
        // Opciones ordenadas por primarySlot (0,1,2), strings shortBE como en 0.14
        assertEquals(5, e.readIntBE());
        assertEquals(1, e.readByte());
        assertEquals(15, e.readIntBE());
        assertEquals(4, e.readIntBE());
        assertEquals("elder", e.readString(LegacyProtocol.PROTOCOL_84));
        assertEquals(12, e.readIntBE());
        assertEquals(2, e.readByte());
        assertEquals(0, e.readIntBE());
        assertEquals(2, e.readIntBE());
        assertEquals(9, e.readIntBE());
        assertEquals(3, e.readIntBE());
        assertEquals("arcane", e.readString(LegacyProtocol.PROTOCOL_84));
        assertEquals(7, e.readIntBE());
        assertEquals(0, e.readByte());
        assertEquals("mystery", e.readString(LegacyProtocol.PROTOCOL_84));

        // Toda la familia V0_15 (80, 81) usa el mismo id 0x2f y el mismo payload de era
        for (LegacyProtocol dst : new LegacyProtocol[]{LegacyProtocol.PROTOCOL_80, LegacyProtocol.PROTOCOL_81}) {
            PacketTranslator.OutboundResult res = LegacyContentMapper.translateEnchantOptionsOutbound(v113, dst);
            assertFalse(res.suppress());
            byte[] out = res.legacyPacket();
            assertNotNull(out);
            assertEquals(0x2F, out[0] & 0xFF);
            assertArrayEquals(p84, out);
        }
    }

    @Test
    void dropsEnchantOptionsForClientsThatComputeThemLocally() {
        // 90-112 (0.16-1.1): los clientes calculan las opciones localmente y aplican el
        // encantamiento en el cliente (el CraftingDataPacket de esa era ya no define
        // ENTRY_ENCHANT_LIST, Multiversion-014 src/.../CraftingDataPacket.php) -> el metodo
        // las suprime igual que el traductor general hacia antes del fix (id 0x6a no mapeado)
        byte[] pk = buildV113EnchantOptionsPacket().toByteArray();
        assertTrue(LegacyContentMapper.translateEnchantOptionsOutbound(pk, LegacyProtocol.PROTOCOL_90).suppress());
        assertTrue(LegacyContentMapper.translateEnchantOptionsOutbound(pk, LegacyProtocol.PROTOCOL_91).suppress());
        assertTrue(LegacyContentMapper.translateEnchantOptionsOutbound(pk, LegacyProtocol.PROTOCOL_105).suppress());
        assertTrue(LegacyContentMapper.translateEnchantOptionsOutbound(pk, LegacyProtocol.PROTOCOL_112).suppress());
    }

    @Test
    void dropsEmptyAndForeign0x6aPackets() {
        // Lista vacia (item retirado): suprimida
        LegacyStream empty = LegacyStream.writer(8);
        empty.writeByte(0x6a);
        empty.writeUnsignedVarInt(0);
        assertTrue(LegacyContentMapper.translateEnchantOptionsOutbound(empty.toByteArray(), LegacyProtocol.PROTOCOL_70).suppress());

        // 0x6a es el ID comodin de TODO paquete moderno ausente del pool 113 (DataPacket.java:58-68):
        // InventorySlotPacket/InventoryContentPacket del PlayerUIInventory deben descartarse igual
        // que antes del fix.
        // InventorySlotPacket UI (inventoryId 124, slot 14, item 278x1 sin NBT)
        LegacyStream uiSlot = LegacyStream.writer(16);
        uiSlot.writeByte(0x6a);
        uiSlot.writeUnsignedVarInt(124);
        uiSlot.writeUnsignedVarInt(14);
        uiSlot.writeVarInt(278);
        uiSlot.writeVarInt(1);
        uiSlot.writeShortLE(0);
        assertTrue(LegacyContentMapper.translateEnchantOptionsOutbound(uiSlot.toByteArray(), LegacyProtocol.PROTOCOL_70).suppress());

        // InventoryContentPacket de una ventana pequena (windowId 3, 3 slots vacios)
        LegacyStream winContent = LegacyStream.writer(16);
        winContent.writeByte(0x6a);
        winContent.writeUnsignedVarInt(3);
        winContent.writeUnsignedVarInt(3);
        for (int i = 0; i < 3; i++) {
            winContent.writeVarInt(0);
        }
        assertTrue(LegacyContentMapper.translateEnchantOptionsOutbound(winContent.toByteArray(), LegacyProtocol.PROTOCOL_70).suppress());

        // Opciones validas con bytes sobrantes al final: descartadas (no era el paquete real)
        LegacyStream trailing = LegacyStream.writer(24);
        trailing.writeByte(0x6a);
        trailing.writeUnsignedVarInt(1);
        trailing.writeUnsignedVarInt(5);
        trailing.writeIntLE(0);
        trailing.writeUnsignedVarInt(0);
        trailing.writeUnsignedVarInt(0);
        trailing.writeUnsignedVarInt(0);
        trailing.writeString(LegacyProtocol.PROTOCOL_113, "arcane");
        trailing.writeUnsignedVarInt(1);
        trailing.writeByte(0x42);
        assertTrue(LegacyContentMapper.translateEnchantOptionsOutbound(trailing.toByteArray(), LegacyProtocol.PROTOCOL_70).suppress());
    }
}
