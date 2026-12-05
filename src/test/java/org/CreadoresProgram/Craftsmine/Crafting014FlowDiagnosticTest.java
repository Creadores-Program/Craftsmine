package org.CreadoresProgram.Craftsmine;

import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Diagnostico byte a byte del flujo de crafteo 0.14.x (41-70):
 * CraftingDataPacket v113 -> 0.14 (0xBA) y CraftingEventPacket 0.14 (0xBB) -> v113.
 *
 * Formatos de referencia (verificados):
 * - PocketMine master-legacy (era 0.14): CraftingDataPacket encode = putInt(count) +
 *   [putInt(type) + putInt(strlen(payload)) + payload] + putByte(cleanRecipes);
 *   writeShapelessRecipe = putInt(n) + slots + putInt(1) + result + putUUID(id);
 *   writeShapedRecipe = putInt(w) + putInt(h) + slots + putInt(1) + result + putUUID(id).
 * - PocketMine master-legacy CraftingEventPacket decode = getByte(windowId) + getInt(type) +
 *   getUUID(id) + getInt(n) + slots + getInt(n) + slots. UUID era = 4x pack("N") = BE.
 * - Nukkit-MOT v113 CraftingDataPacket (protocol < 354): putUnsignedVarInt(count) +
 *   [putVarInt(type) + payload legacy] + putBoolean(cleanRecipes); slots putSlotV113.
 */
class Crafting014FlowDiagnosticTest {

    private static LegacyStream.LegacySlot slot(int id, int meta, int count) {
        return new LegacyStream.LegacySlot(id, meta, count, new byte[0], new String[0], new String[0]);
    }

    @Test
    void diagnosticFullCraftingFlow014() {
        UUID shapedId = UUID.nameUUIDFromBytes("shaped-sticks".getBytes());
        UUID shapelessId = UUID.nameUUIDFromBytes("shapeless-flint".getBytes());

        // ===== 1) CraftingDataPacket v113 (como lo codifica Nukkit-MOT para 113) =====
        LegacyStream v113 = LegacyStream.writer(256);
        v113.writeByte(0x35); // CRAFTING_DATA_PACKET v113
        v113.writeUnsignedVarInt(2); // 2 recetas

        // SHAPED: palos (1x2 planks -> 4 sticks)
        v113.writeVarInt(1); // ENTRY_SHAPED
        v113.writeVarInt(1); // width
        v113.writeVarInt(2); // height
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(5, 0, 1));  // planks
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(5, 0, 1));  // planks
        v113.writeUnsignedVarInt(1);
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(280, 0, 4)); // 4 sticks
        v113.writeUUID(shapedId); // LE en v113

        // SHAPELESS: 1 flint + 1 steel? usar flint+coal -> something
        v113.writeVarInt(0); // ENTRY_SHAPELESS
        v113.writeUnsignedVarInt(2);
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(318, 0, 1)); // flint? (0.14: 318? se usa solo para parsear)
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(263, 0, 1)); // coal
        v113.writeUnsignedVarInt(1);
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(265, 0, 1)); // iron ingot (demo)
        v113.writeUUID(shapelessId);
        v113.writeBoolean(true); // cleanRecipes

        PacketTranslator.OutboundResult out =
                PacketTranslator.translateOutbound(v113.toByteArray(), LegacyProtocol.PROTOCOL_70, true);
        assertNotNull(out.legacyPacket(), "CraftingData 0.14 no debe suprimirse");
        byte[] legacy = out.legacyPacket();

        System.out.println("=== CraftingData 0.14 (0xBA) primeros bytes ===");
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < Math.min(48, legacy.length); i++) {
            hex.append(String.format("%02X ", legacy[i] & 0xFF));
        }
        System.out.println(hex);
        System.out.println("len=" + legacy.length);

        LegacyStream r = LegacyStream.reader(legacy);
        assertEquals(0xBA, r.readByte(), "pid 0.14 CRAFTING_DATA");
        int count = r.readIntBE();
        assertEquals(2, count, "count BE int32");

        // --- receta 1 SHAPED ---
        int type1 = r.readIntBE();
        assertEquals(1, type1);
        int len1 = r.readIntBE();
        assertTrue(len1 > 0, "entry con prefijo de longitud BE int32");
        int afterLenPos = r.position();
        LegacyStream e1 = LegacyStream.reader(r.readBytes(len1));
        assertEquals(1, e1.readIntBE(), "width BE int32");
        assertEquals(2, e1.readIntBE(), "height BE int32");
        LegacyStream.LegacySlot s1 = e1.readSlot(LegacyProtocol.PROTOCOL_70);
        assertEquals(5, s1.id());
        assertEquals(1, s1.count());
        assertEquals(0, s1.meta());
        LegacyStream.LegacySlot s2 = e1.readSlot(LegacyProtocol.PROTOCOL_70);
        assertEquals(5, s2.id());
        assertEquals(1, e1.readIntBE(), "result count BE int32 = 1");
        LegacyStream.LegacySlot res1 = e1.readSlot(LegacyProtocol.PROTOCOL_70);
        assertEquals(280, res1.id());
        assertEquals(4, res1.count());
        UUID parsedShapedId = e1.readUUID(LegacyProtocol.PROTOCOL_70); // BE
        assertEquals(shapedId, parsedShapedId, "UUID de receta debe preservarse (BE en 0.14)");
        assertEquals(0, e1.remaining(), "entry shaped completamente consumida");
        assertEquals(afterLenPos + len1, r.position());

        // --- receta 2 SHAPELESS ---
        int type2 = r.readIntBE();
        assertEquals(0, type2);
        int len2 = r.readIntBE();
        assertTrue(len2 > 0);
        LegacyStream e2 = LegacyStream.reader(r.readBytes(len2));
        assertEquals(2, e2.readIntBE(), "ingredientes BE int32");
        assertNotNull(e2.readSlot(LegacyProtocol.PROTOCOL_70));
        assertNotNull(e2.readSlot(LegacyProtocol.PROTOCOL_70));
        assertEquals(1, e2.readIntBE());
        assertNotNull(e2.readSlot(LegacyProtocol.PROTOCOL_70));
        assertEquals(shapelessId, e2.readUUID(LegacyProtocol.PROTOCOL_70));
        assertEquals(0, e2.remaining());

        assertTrue(r.readBoolean(), "cleanRecipes al final");

        // ===== 2) CraftingEventPacket 0.14 (0xBB) del cliente -> v113 =====
        // El cliente 0.14 coloca 2 planks en el grid 2x2 y toma 4 sticks:
        LegacyStream ev = LegacyStream.writer(64);
        ev.writeByte(0xBB); // pid 0.14 CRAFTING_EVENT
        ev.writeByte(0);    // windowId = 0 (inventario del jugador en 0.14)
        ev.writeIntBE(1);   // type = TYPE_SHAPED (BE int32)
        ev.writeUUID(LegacyProtocol.PROTOCOL_70, shapedId); // eco del UUID de la receta (BE)
        ev.writeIntBE(4);   // input count (grid 2x2 = 4 slots)
        ev.writeSlot(LegacyProtocol.PROTOCOL_70, slot(5, 0, 1));  // planks
        ev.writeSlot(LegacyProtocol.PROTOCOL_70, slot(5, 0, 1));  // planks
        ev.writeSlot(LegacyProtocol.PROTOCOL_70, LegacyStream.LegacySlot.AIR);
        ev.writeSlot(LegacyProtocol.PROTOCOL_70, LegacyStream.LegacySlot.AIR);
        ev.writeIntBE(1);   // output count
        ev.writeSlot(LegacyProtocol.PROTOCOL_70, slot(280, 0, 4)); // 4 sticks

        PacketTranslator.InboundResult inRes =
                PacketTranslator.translateInbound(ev.toByteArray(), LegacyProtocol.PROTOCOL_70);
        assertNotNull(inRes.canonicalPacket(), "CraftingEvent 0.14 debe traducirse (no suprimirse)");
        byte[] canonical = inRes.canonicalPacket();
        System.out.println("=== CraftingEvent -> v113 (0x36) ===");
        StringBuilder hex2 = new StringBuilder();
        for (byte b : canonical) {
            hex2.append(String.format("%02X ", b & 0xFF));
        }
        System.out.println(hex2);

        LegacyStream c = LegacyStream.reader(canonical);
        assertEquals(0x36, c.readByte(), "pid v113 CRAFTING_EVENT");
        assertEquals(0, c.readByte(), "windowId");
        assertEquals(1, c.readVarInt(), "type varint");
        assertEquals(shapedId, c.readUUID(), "UUID preservado (LE en v113)");
        assertEquals(4, c.readUnsignedVarInt(), "input count uvarint");
        LegacyStream.LegacySlot i1 = c.readSlot(LegacyProtocol.PROTOCOL_113);
        assertEquals(5, i1.id());
        assertEquals(1, i1.count());
        assertNotNull(c.readSlot(LegacyProtocol.PROTOCOL_113));
        assertNotNull(c.readSlot(LegacyProtocol.PROTOCOL_113));
        assertNotNull(c.readSlot(LegacyProtocol.PROTOCOL_113));
        assertEquals(1, c.readUnsignedVarInt(), "output count uvarint");
        LegacyStream.LegacySlot o1 = c.readSlot(LegacyProtocol.PROTOCOL_113);
        assertEquals(280, o1.id());
        assertEquals(4, o1.count());
        assertEquals(0, c.remaining(), "paquete v113 completamente consumido");
        System.out.println(">>> FLUJO COMPLETO OK (traduccion CraftingData + CraftingEvent correcta)");
    }

    @Test
    void diagnosticCraftingEventInsideWrapper8e() {
        // El pipeline reporta que 0.14 antepone 0x8e a cada sub-paquete dentro del batch 0x92.
        UUID id = UUID.nameUUIDFromBytes("w".getBytes());
        LegacyStream ev = LegacyStream.writer(64);
        ev.writeByte(0x8e); // wrapper
        ev.writeByte(0xBB); // pid CRAFTING_EVENT
        ev.writeByte(0);
        ev.writeIntBE(0);
        ev.writeUUID(LegacyProtocol.PROTOCOL_70, id);
        ev.writeIntBE(1);
        ev.writeSlot(LegacyProtocol.PROTOCOL_70, slot(5, 0, 1));
        ev.writeIntBE(1);
        ev.writeSlot(LegacyProtocol.PROTOCOL_70, slot(280, 0, 4));

        PacketTranslator.InboundResult res =
                PacketTranslator.translateInbound(ev.toByteArray(), LegacyProtocol.PROTOCOL_70);
        assertNotNull(res.canonicalPacket());
        assertEquals(0x36, res.canonicalPacket()[0] & 0xFF);
        System.out.println(">>> wrapper 0x8e + 0xBB -> v113 0x36 OK");
    }
}
