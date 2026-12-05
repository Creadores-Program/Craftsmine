package org.CreadoresProgram.Craftsmine;

import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression del slot wildcard del cable era 0.14.x (protocolos 41-70).
 *
 * v113 codifica el meta "cualquier variante" como aux 0x7FFF (Nukkit-MOT
 * BinaryStream#putSlotV113) y el nucleo lo resuelve con equals(checkDamage=false).
 * La era lo escribe como BE short -1 (0xFFFF):
 * - Nukkit-Retro DataPacket#putSlot (isBefore0160): putShort(item.hasMeta() ? item.getDamage() : -1);
 * - Multiversion-014 LegacyBinaryStream#putSlot: putShort($item->getDamage() === null ? -1 : $item->getDamage()).
 *
 * La lista real del nucleo (capturada en E2E: 109650 bytes, 1964 entradas) contiene ~1015 slots
 * wildcard; escribirlos como 0 colapsaria esas recetas a la variante meta 0 en el libro de
 * recetas del cliente 0.14 real. La era tambien tolera el eco 0x7FFF en entrada
 * (Multiversion-014 Player.php handleCraftingEvent mapea damage===0x7fff a wildcard).
 */
class Crafting014WildcardSlotTest {

    private static LegacyStream.LegacySlot slot(int id, int meta, int count) {
        return new LegacyStream.LegacySlot(id, meta, count, new byte[0], new String[0], new String[0]);
    }

    private static int readShortBE(byte[] b, int off) {
        int v = ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
        return v > 32767 ? v - 65536 : v;
    }

    @Test
    void outboundWildcardMetaTravelsAsFfff() {
        // Shaped 3x1 con ingredientes planks wildcard -> la salida 0.14 debe llevar meta 0xFFFF.
        UUID id = UUID.nameUUIDFromBytes("shaped-wild".getBytes());
        LegacyStream v113 = LegacyStream.writer(256);
        v113.writeByte(0x35);
        v113.writeUnsignedVarInt(1);
        v113.writeVarInt(1);                        // ENTRY_SHAPED
        v113.writeVarInt(3);                        // width
        v113.writeVarInt(1);                        // height
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(5, -1, 1));  // planks cualquier variante
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(5, -1, 1));
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(5, -1, 1));
        v113.writeUnsignedVarInt(1);
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(280, 0, 6)); // 6 sticks
        v113.writeUUID(id);
        v113.writeBoolean(true);

        PacketTranslator.OutboundResult out =
                PacketTranslator.translateOutbound(v113.toByteArray(), LegacyProtocol.PROTOCOL_70, true);
        assertNotNull(out.legacyPacket());
        byte[] legacy = out.legacyPacket();
        assertEquals(0xBA, legacy[0] & 0xFF);

        // entrada shaped 0.14: [pid(1)][count(4)][type(4)][len(4)][w(4)][h(4)][slots...]
        int w = ((legacy[13] & 0xFF) << 24) | ((legacy[14] & 0xFF) << 16) | ((legacy[15] & 0xFF) << 8) | (legacy[16] & 0xFF);
        assertEquals(3, w);
        int q = 21; // pid(1) + count(4) + type(4) + len(4) + w(4) + h(4)
        for (int i = 0; i < 3; i++) {
            int sid = readShortBE(legacy, q);
            assertEquals(5, sid, "ingrediente planks");
            int cnt = legacy[q + 2] & 0xFF;
            assertEquals(1, cnt);
            int meta = readShortBE(legacy, q + 3);
            assertEquals(-1, meta, "slot " + i + ": el wildcard debe viajar como BE short -1 (0xFFFF), era");
            int nbtLen = (legacy[q + 5] & 0xFF) | ((legacy[q + 6] & 0xFF) << 8);
            assertEquals(0, nbtLen);
            q += 7 + nbtLen;
        }
    }

    @Test
    void outboundConcreteMetaUnchanged() {
        UUID id = UUID.nameUUIDFromBytes("shaped-oak".getBytes());
        LegacyStream v113 = LegacyStream.writer(256);
        v113.writeByte(0x35);
        v113.writeUnsignedVarInt(1);
        v113.writeVarInt(1);
        v113.writeVarInt(1);
        v113.writeVarInt(1);
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(17, 0, 1));  // oak log concreto
        v113.writeUnsignedVarInt(1);
        v113.writeSlot(LegacyProtocol.PROTOCOL_113, slot(5, 0, 4));   // 4 planks
        v113.writeUUID(id);
        v113.writeBoolean(false);

        PacketTranslator.OutboundResult out =
                PacketTranslator.translateOutbound(v113.toByteArray(), LegacyProtocol.PROTOCOL_70, true);
        byte[] legacy = out.legacyPacket();
        // slot del ingrediente: empieza tras pid+count+type+len+w+h = 1+4+4+4+4+4 = 21
        int id17 = readShortBE(legacy, 21);
        assertEquals(17, id17);
        assertEquals(0, readShortBE(legacy, 24), "meta concreto 0 se preserva");
        assertTrue(readShortBE(legacy, 24) >= 0, "un meta concreto nunca se vuelve wildcard");
    }

    @Test
    void craftingEventEchoRoundTripWithWildcards() {
        // Un cliente 0.14 real puede hacer eco de un ingrediente wildcard como 0xFFFF (la forma en que
        // lo recibio) o como 0x7FFF (la forma que la era toleraba en entrada). Ambas deben llegar al
        // nucleo v113 como wildcard.
        UUID id = UUID.nameUUIDFromBytes("wildcard-echo".getBytes());
        for (int echoedMeta : new int[]{-1, 0x7FFF}) {
            LegacyStream ev = LegacyStream.writer(64);
            ev.writeByte(0xBB);
            ev.writeByte(0);                       // windowId inventario
            ev.writeIntBE(1);                      // shaped
            ev.writeUUID(LegacyProtocol.PROTOCOL_70, id);
            ev.writeIntBE(1);                      // 1 input
            ev.writeShortBE(17);                   // oak log
            ev.writeByte(1);                       // count
            ev.writeShortBE(echoedMeta);           // 0xFFFF o 0x7FFF
            ev.writeShortLE(0);                    // nbt
            ev.writeIntBE(1);                      // 1 output
            ev.writeShortBE(5);
            ev.writeByte(4);
            ev.writeShortBE(0);
            ev.writeShortLE(0);

            PacketTranslator.InboundResult res =
                    PacketTranslator.translateInbound(ev.toByteArray(), LegacyProtocol.PROTOCOL_70);
            assertNotNull(res.canonicalPacket(), "echo meta=" + echoedMeta + " debe traducirse");
            byte[] canonical = res.canonicalPacket();
            LegacyStream c = LegacyStream.reader(canonical);
            assertEquals(0x36, c.readByte());
            c.readByte();                          // windowId
            c.readVarInt();                        // type
            assertEquals(id, c.readUUID());
            assertEquals(1, c.readUnsignedVarInt());
            LegacyStream.LegacySlot in = c.readSlot(LegacyProtocol.PROTOCOL_113);
            assertEquals(17, in.id());
            assertEquals(-1, in.meta(), "meta " + echoedMeta + " debe normalizarse a wildcard -1 hacia v113");
            assertEquals(1, in.count());
        }
    }
}
