package org.CreadoresProgram.Craftsmine;

import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression del orden de entradas del CraftingDataPacket 0.14.x (protocolos 41-70).
 *
 * El nucleo v113 antepone las entradas de horno (Nukkit-MOT CraftingManager#packetFor(V1_1_0):
 * "1.1.x sends furnace first" porque el cliente 1.1 lo exige). La era hace lo contrario:
 * - Multiversion-014 CraftingDataBuildTask#onRun: shapeless -> shaped -> furnace;
 * - Nukkit-Retro CraftingManager#rebuildPacket: recetas -> furnace.
 *
 * El reorden se aplica en el pipeline saliente (LegacyPipelineHandler, unico punto de traduccion
 * de produccion) via LegacyStream#reorderCraftingDataFurnaceLast014 para clientes 0.14 (<80),
 * conservando el orden relativo dentro de cada grupo y el tamano total del paquete.
 *
 * La captura real E2E (109650 bytes, 1964 entradas, 115 furnaceData primero) se reordena a
 * [crafting..., furnace...] y ambos flujos de crafteo (2x2 inventario y 3x3 mesa) se verificaron
 * contra el nucleo real.
 */
class Crafting014FurnaceOrderTest {

    private static LegacyStream.LegacySlot slot(int id, int meta, int count) {
        return new LegacyStream.LegacySlot(id, meta, count, new byte[0], new String[0], new String[0]);
    }

    /**
     * CraftingDataPacket v113 (pid 0x35) con el orden real del nucleo:
     * furnaceData primero, luego shaped wildcard, shaped concreto y shapeless.
     */
    private static byte[] buildCoreOrderV113Packet(UUID[] uuids) {
        LegacyStream v113 = LegacyStream.writer(512);
        v113.writeByte(0x35);
        v113.writeUnsignedVarInt(5);

        for (int i = 0; i < 2; i++) {
            v113.writeVarInt(3);         // ENTRY_FURNACE_DATA
            v113.writeVarInt(17);        // input id
            v113.writeVarInt(0);         // input damage
            v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(263, 0, 1)); // coal
        }

        v113.writeVarInt(1);             // ENTRY_SHAPED (wildcard)
        v113.writeVarInt(3);
        v113.writeVarInt(1);
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(5, -1, 1));
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(5, -1, 1));
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(5, -1, 1));
        v113.writeUnsignedVarInt(1);
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(280, 0, 6));
        v113.writeUUID(uuids[0]);

        v113.writeVarInt(1);             // ENTRY_SHAPED (concreto)
        v113.writeVarInt(1);
        v113.writeVarInt(1);
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(17, 0, 1));
        v113.writeUnsignedVarInt(1);
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(5, 0, 4));
        v113.writeUUID(uuids[1]);

        v113.writeVarInt(0);             // ENTRY_SHAPELESS
        v113.writeUnsignedVarInt(2);
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(318, 0, 1));
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(263, 0, 1));
        v113.writeUnsignedVarInt(1);
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(265, 0, 1));
        v113.writeUUID(uuids[2]);

        v113.writeBoolean(true);
        return v113.toByteArray();
    }

    private static int readIntBE(byte[] b, int off) {
        return (b[off] << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static List<Integer> entryOrder(byte[] legacy) {
        int count = readIntBE(legacy, 1);
        List<Integer> order = new java.util.ArrayList<>(count);
        int pos = 5;
        for (int i = 0; i < count; i++) {
            int type = readIntBE(legacy, pos); pos += 4;
            int len = readIntBE(legacy, pos); pos += 4;
            assertTrue(len > 0);
            order.add(type);
            pos += len;
        }
        return order;
    }

    @Test
    void furnaceEntriesMovedToTheEndFor014() {
        UUID[] uuids = {
                UUID.nameUUIDFromBytes("shaped-wildcard".getBytes()),
                UUID.nameUUIDFromBytes("shaped-oak".getBytes()),
                UUID.nameUUIDFromBytes("shapeless-flint".getBytes())
        };
        byte[] v113 = buildCoreOrderV113Packet(uuids);

        // traduccion (conserva el orden del nucleo)...
        PacketTranslator.OutboundResult out =
                PacketTranslator.translateOutbound(v113, LegacyProtocol.PROTOCOL_70, true);
        assertNotNull(out.legacyPacket());
        byte[] legacy = out.legacyPacket();
        assertEquals(0xBA, legacy[0] & 0xFF, "pid 0.14 CRAFTING_DATA");
        assertEquals(List.of(3, 3, 1, 1, 0), entryOrder(legacy), "la traduccion conserva el orden del nucleo");

        // ...y el reorden del pipeline para 0.14 (horno al final, era)
        byte[] reordered = LegacyStream.reorderCraftingDataFurnaceLast014(legacy);
        assertEquals(legacy.length, reordered.length, "el reorden conserva el tamano total");
        assertEquals(5, readIntBE(reordered, 1), "las 5 entradas se conservan");
        assertEquals(List.of(1, 1, 0, 3, 3), entryOrder(reordered),
                "era: recetas de crafteo primero, horno al final (orden relativo preservado)");
    }

    @Test
    void reorderIsIdempotentAndSafe() {
        UUID[] uuids = {
                UUID.nameUUIDFromBytes("shaped-wildcard".getBytes()),
                UUID.nameUUIDFromBytes("shaped-oak".getBytes()),
                UUID.nameUUIDFromBytes("shapeless-flint".getBytes())
        };
        byte[] v113 = buildCoreOrderV113Packet(uuids);
        byte[] legacy = PacketTranslator.translateOutbound(v113, LegacyProtocol.PROTOCOL_70, true).legacyPacket();

        // idempotente: reordenar dos veces deja el mismo resultado
        byte[] once = LegacyStream.reorderCraftingDataFurnaceLast014(legacy);
        byte[] twice = LegacyStream.reorderCraftingDataFurnaceLast014(once);
        assertArrayEquals(once, twice);

        // paquete ya ordenado: devuelve la misma referencia sin copiar
        assertSame(once, LegacyStream.reorderCraftingDataFurnaceLast014(once));

        // entradas defensivas: pid incorrecto / truncado / null -> sin cambios
        byte[] notCrafting = java.util.Arrays.copyOf(legacy, legacy.length);
        notCrafting[0] = (byte) 0xB9;
        assertSame(notCrafting, LegacyStream.reorderCraftingDataFurnaceLast014(notCrafting));
        byte[] truncated = java.util.Arrays.copyOf(legacy, 4);
        assertSame(truncated, LegacyStream.reorderCraftingDataFurnaceLast014(truncated));
        assertSame(null, LegacyStream.reorderCraftingDataFurnaceLast014(null));
    }

    @Test
    void zeroFifteenKeepsCoreOrderUntouched() {
        // 0.15.x (80..89) esta fuera del alcance del reorden: el pipeline solo lo aplica a <80
        // y la traduccion en si nunca reordena.
        UUID[] uuids = {
                UUID.nameUUIDFromBytes("shaped-wildcard".getBytes()),
                UUID.nameUUIDFromBytes("shaped-oak".getBytes()),
                UUID.nameUUIDFromBytes("shapeless-flint".getBytes())
        };
        byte[] v113 = buildCoreOrderV113Packet(uuids);

        for (LegacyProtocol p : new LegacyProtocol[]{LegacyProtocol.PROTOCOL_81, LegacyProtocol.PROTOCOL_84}) {
            PacketTranslator.OutboundResult out = PacketTranslator.translateOutbound(v113, p, true);
            assertNotNull(out.legacyPacket());
            assertEquals(3, entryOrder(out.legacyPacket()).get(0),
                    "protocolo " + p.getProtocol() + ": sin reorden (fuera de alcance 0.14)");
        }
    }
}
