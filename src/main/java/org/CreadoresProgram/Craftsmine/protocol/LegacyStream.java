package org.CreadoresProgram.Craftsmine.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

/**
 * Lector y escritor binario multiversion optimizado para protocolos 80-113.
 * Soporta tanto la codificacion fija de 0.15.x (< 90) como VarInt/UnsignedVarInt (90-113).
 */
public final class LegacyStream {

    private final byte[] inBuf;
    private int inPos;
    private final int inLimit;

    private final ByteArrayOutputStream out;

    private LegacyStream(byte[] inBuf, int offset, int length, int initialOutCapacity) {
        this.inBuf = inBuf;
        this.inPos = offset;
        this.inLimit = offset + length;
        this.out = new ByteArrayOutputStream(initialOutCapacity);
    }

    public static LegacyStream reader(byte[] buf) {
        return new LegacyStream(buf, 0, buf.length, 0);
    }

    public static LegacyStream reader(byte[] buf, int offset, int length) {
        return new LegacyStream(buf, offset, length, 0);
    }

    public static LegacyStream writer(int initialCapacity) {
        return new LegacyStream(new byte[0], 0, 0, initialCapacity);
    }

    public int remaining() {
        return Math.max(0, inLimit - inPos);
    }

    public boolean eof() {
        return inPos >= inLimit;
    }

    public int position() {
        return inPos;
    }

    public void position(int pos) {
        this.inPos = Math.max(0, Math.min(inLimit, pos));
    }

    public byte[] readRemaining() {
        int rem = remaining();
        if (rem <= 0) {
            return new byte[0];
        }
        byte[] copy = Arrays.copyOfRange(inBuf, inPos, inLimit);
        inPos = inLimit;
        return copy;
    }

    public void copyRemainingTo(LegacyStream dest) {
        int rem = remaining();
        if (rem > 0) {
            dest.out.write(inBuf, inPos, rem);
            inPos = inLimit;
        }
    }

    public byte[] toByteArray() {
        return out.toByteArray();
    }

    // ---- Readers ----

    public int readByte() {
        if (inPos >= inLimit) {
            throw new IndexOutOfBoundsException("Unexpected EOF reading byte");
        }
        return inBuf[inPos++] & 0xFF;
    }

    public boolean readBoolean() {
        return readByte() != 0;
    }

    public byte[] readBytes(int len) {
        if (len < 0 || inPos + len > inLimit) {
            throw new IndexOutOfBoundsException("Unexpected EOF reading " + len + " bytes (remaining=" + remaining() + ")");
        }
        byte[] res = Arrays.copyOfRange(inBuf, inPos, inPos + len);
        inPos += len;
        return res;
    }

    public int readShortBE() {
        return (readByte() << 8) | readByte();
    }

    public int readShortLE() {
        return readByte() | (readByte() << 8);
    }

    public int readSignedShortLE() {
        return (short) readShortLE();
    }

    public int readIntBE() {
        return (readByte() << 24) | (readByte() << 16) | (readByte() << 8) | readByte();
    }

    public int readIntLE() {
        return readByte() | (readByte() << 8) | (readByte() << 16) | (readByte() << 24);
    }

    public long readLongBE() {
        return ((long) readByte() << 56)
                | ((long) readByte() << 48)
                | ((long) readByte() << 40)
                | ((long) readByte() << 32)
                | ((long) readByte() << 24)
                | ((long) readByte() << 16)
                | ((long) readByte() << 8)
                | (long) readByte();
    }

    public long readLongLE() {
        return (long) readByte()
                | ((long) readByte() << 8)
                | ((long) readByte() << 16)
                | ((long) readByte() << 24)
                | ((long) readByte() << 32)
                | ((long) readByte() << 40)
                | ((long) readByte() << 48)
                | ((long) readByte() << 56);
    }

    public float readFloatBE() {
        return Float.intBitsToFloat(readIntBE());
    }

    public float readFloatLE() {
        return Float.intBitsToFloat(readIntLE());
    }

    public int readUnsignedVarInt() {
        int value = 0;
        int i = 0;
        int b;
        do {
            if (i > 35) {
                throw new IllegalArgumentException("VarInt too big");
            }
            b = readByte();
            value |= (b & 0x7F) << i;
            i += 7;
        } while ((b & 0x80) != 0);
        return value;
    }

    public int readVarInt() {
        int raw = readUnsignedVarInt();
        return (raw >>> 1) ^ -(raw & 1);
    }

    public long readUnsignedVarLong() {
        long value = 0;
        int i = 0;
        long b;
        do {
            if (i > 70) {
                throw new IllegalArgumentException("VarLong too big");
            }
            b = readByte();
            value |= (b & 0x7FL) << i;
            i += 7;
        } while ((b & 0x80L) != 0);
        return value;
    }

    public long readVarLong() {
        long raw = readUnsignedVarLong();
        return (raw >>> 1) ^ -(raw & 1);
    }

    public String readString(LegacyProtocol protocol) {
        int len = protocol.isBefore90() ? readShortBE() : readUnsignedVarInt();
        return new String(readBytes(len), StandardCharsets.UTF_8);
    }

    public byte[] readByteArray(LegacyProtocol protocol) {
        int len = protocol.isBefore90() ? readIntBE() : readUnsignedVarInt();
        return readBytes(len);
    }

    public UUID readUUID() {
        long msb = readLongLE();
        long lsb = readLongLE();
        return new UUID(msb, lsb);
    }

    public UUID readUUID(LegacyProtocol protocol) {
        if (protocol != null && protocol.isBefore80()) {
            long msb = readLongBE();
            long lsb = readLongBE();
            return new UUID(msb, lsb);
        }
        return readUUID();
    }

    public long readEntityUniqueId(LegacyProtocol protocol) {
        if (protocol.isBefore90()) {
            return readLongBE();
        }
        return readVarLong();
    }

    public long readEntityRuntimeId(LegacyProtocol protocol) {
        if (protocol.isBefore90()) {
            return readLongBE();
        }
        return readUnsignedVarLong();
    }

    public int[] readBlockPosition(LegacyProtocol protocol) {
        if (protocol.isBefore90()) {
            return new int[]{readIntBE(), readIntBE(), readIntBE()};
        }
        int x = readVarInt();
        int y = protocol.isBefore92() ? readByte() : readUnsignedVarInt();
        int z = readVarInt();
        return new int[]{x, y, z};
    }

    public int[] readSignedBlockPosition(LegacyProtocol protocol) {
        if (protocol.isBefore90()) {
            return new int[]{readIntLE(), readIntLE(), readIntLE()};
        }
        return new int[]{readVarInt(), readVarInt(), readVarInt()};
    }

    public float[] readVector3(LegacyProtocol protocol) {
        if (protocol.isBefore90()) {
            return new float[]{readFloatBE(), readFloatBE(), readFloatBE()};
        }
        return new float[]{readFloatLE(), readFloatLE(), readFloatLE()};
    }

    public LegacySlot readSlot(LegacyProtocol protocol) {
        if (eof()) {
            return LegacySlot.AIR;
        }
        int slotStartPos = inPos;
        if (protocol.getProtocol() == 27) {
            // 0.11.0 (Nukkit-MOT-Retro putSlot_old): short id + byte count + short meta,
            // sin NBT. El slot vacio ocupa tambien 5 bytes (short 0 + byte 0 + short 0).
            int id = (short) readShortBE();
            int count = readByte();
            int meta = (short) readShortBE();
            if (id <= 0) {
                return LegacySlot.AIR;
            }
            return new LegacySlot(id, meta, count, new byte[0], new String[0], new String[0]);
        }
        int id = protocol.isBefore90() ? (short) readShortBE() : readVarInt();
        if (protocol.isBefore90() ? id <= 0 : id == 0) {
            return LegacySlot.AIR;
        }
        int count;
        int meta;
        if (protocol.isBefore90()) {
            count = readByte();
            meta = (short) readShortBE();
        } else {
            int aux = readVarInt();
            meta = aux >> 8;
            count = aux & 0xFF;
            if (!protocol.isBefore110() && meta == 0x7FFF) {
                meta = -1;
            }
        }
        // 0.11.x-0.13.2 usan short big-endian para la longitud NBT; 0.14+ usa LShort.
        int nbtLen = protocol.getProtocol() <= 39 ? readShortBE() : readShortLE();
        byte[] nbt = new byte[0];
        // 0xFFFF es una longitud valida para clientes de era (<90); solo v113 usa el
        // marcador 0xFFFF + byte de version (NetworkLittleEndianNBT).
        if (nbtLen == 0xFFFF && !protocol.isBefore90()) {
            // Formato network (0xFFFF + byte version + NetworkLittleEndianNBT): convertir a LittleEndianNBT
            nbt = LegacyNbtConverter.convertNetworkNbtStreamSlice(this, true);
        } else if (nbtLen > 0) {
            if (nbtLen > remaining()) {
                throw new IndexOutOfBoundsException(
                        "Invalid slot NBT len=" + nbtLen + " (itemId=" + id + ", meta=" + meta
                                + ", slotOffset=" + slotStartPos + ", remaining=" + remaining()
                                + ", preview=" + previewAround(slotStartPos, 24) + ")"
                );
            }
            nbt = readBytes(nbtLen);
        }
        String[] canPlaceOn = new String[0];
        String[] canDestroy = new String[0];
        if (!protocol.isBefore110()) {
            int placeCount = remaining() > 0 ? Math.min(128, Math.max(0, readVarInt())) : 0;
            canPlaceOn = new String[placeCount];
            for (int i = 0; i < placeCount && remaining() > 0; i++) {
                canPlaceOn[i] = readString(LegacyProtocol.PROTOCOL_113);
            }
            int destroyCount = remaining() > 0 ? Math.min(128, Math.max(0, readVarInt())) : 0;
            canDestroy = new String[destroyCount];
            for (int i = 0; i < destroyCount && remaining() > 0; i++) {
                canDestroy[i] = readString(LegacyProtocol.PROTOCOL_113);
            }
        }
        return new LegacySlot(id, meta, count, nbt, canPlaceOn, canDestroy);
    }

    private String previewAround(int startPos, int maxBytes) {
        int from = Math.max(0, Math.min(inLimit, startPos));
        int to = Math.min(inLimit, from + maxBytes);
        StringBuilder sb = new StringBuilder((to - from) * 2);
        for (int i = from; i < to; i++) {
            sb.append(String.format("%02x", inBuf[i] & 0xFF));
        }
        return sb.toString();
    }

    // ---- Writers ----

    public void writeByte(int b) {
        out.write(b & 0xFF);
    }

    public void writeBoolean(boolean b) {
        writeByte(b ? 1 : 0);
    }

    public void writeBytes(byte[] bytes) {
        if (bytes != null && bytes.length > 0) {
            out.write(bytes, 0, bytes.length);
        }
    }

    public void writeShortBE(int v) {
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    public void writeShortLE(int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
    }

    public void writeIntBE(int v) {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    public void writeIntLE(int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    public void writeLongBE(long v) {
        out.write((int) (v >>> 56) & 0xFF);
        out.write((int) (v >>> 48) & 0xFF);
        out.write((int) (v >>> 40) & 0xFF);
        out.write((int) (v >>> 32) & 0xFF);
        out.write((int) (v >>> 24) & 0xFF);
        out.write((int) (v >>> 16) & 0xFF);
        out.write((int) (v >>> 8) & 0xFF);
        out.write((int) v & 0xFF);
    }

    public void writeLongLE(long v) {
        out.write((int) v & 0xFF);
        out.write((int) (v >>> 8) & 0xFF);
        out.write((int) (v >>> 16) & 0xFF);
        out.write((int) (v >>> 24) & 0xFF);
        out.write((int) (v >>> 32) & 0xFF);
        out.write((int) (v >>> 40) & 0xFF);
        out.write((int) (v >>> 48) & 0xFF);
        out.write((int) (v >>> 56) & 0xFF);
    }

    public void writeFloatBE(float v) {
        writeIntBE(Float.floatToRawIntBits(v));
    }

    public void writeFloatLE(float v) {
        writeIntLE(Float.floatToRawIntBits(v));
    }

    public void writeUnsignedVarInt(int v) {
        int val = v;
        while ((val & ~0x7F) != 0) {
            out.write((val & 0x7F) | 0x80);
            val >>>= 7;
        }
        out.write(val & 0x7F);
    }

    public void writeVarInt(int v) {
        writeUnsignedVarInt((v << 1) ^ (v >> 31));
    }

    public void writeUnsignedVarLong(long v) {
        long val = v;
        while ((val & ~0x7FL) != 0L) {
            out.write((int) ((val & 0x7FL) | 0x80L));
            val >>>= 7;
        }
        out.write((int) (val & 0x7FL));
    }

    public void writeVarLong(long v) {
        writeUnsignedVarLong((v << 1) ^ (v >> 63));
    }

    public void writeString(LegacyProtocol protocol, String s) {
        byte[] bytes = (s == null ? "" : s).getBytes(StandardCharsets.UTF_8);
        if (protocol.isBefore90()) {
            writeShortBE(bytes.length);
        } else {
            writeUnsignedVarInt(bytes.length);
        }
        writeBytes(bytes);
    }

    public void writeByteArray(LegacyProtocol protocol, byte[] bytes) {
        byte[] data = bytes == null ? new byte[0] : bytes;
        if (protocol.isBefore90()) {
            writeIntBE(data.length);
        } else {
            writeUnsignedVarInt(data.length);
        }
        writeBytes(data);
    }

    public void writeUUID(UUID uuid) {
        UUID u = uuid == null ? new UUID(0L, 0L) : uuid;
        writeLongLE(u.getMostSignificantBits());
        writeLongLE(u.getLeastSignificantBits());
    }

    public void writeUUID(LegacyProtocol protocol, UUID uuid) {
        if (protocol != null && protocol.isBefore80()) {
            UUID u = uuid == null ? new UUID(0L, 0L) : uuid;
            writeLongBE(u.getMostSignificantBits());
            writeLongBE(u.getLeastSignificantBits());
            return;
        }
        writeUUID(uuid);
    }

    public void writeEntityUniqueId(LegacyProtocol protocol, long eid) {
        if (protocol.isBefore90()) {
            writeLongBE(eid);
        } else {
            writeVarLong(eid);
        }
    }

    public void writeEntityRuntimeId(LegacyProtocol protocol, long eid) {
        if (protocol.isBefore90()) {
            writeLongBE(eid);
        } else {
            writeUnsignedVarLong(eid);
        }
    }

    public void writeBlockPosition(LegacyProtocol protocol, int x, int y, int z) {
        if (protocol.isBefore90()) {
            writeIntBE(x);
            writeIntBE(y);
            writeIntBE(z);
            return;
        }
        writeVarInt(x);
        if (protocol.isBefore92()) {
            writeByte(y);
        } else {
            writeUnsignedVarInt(y);
        }
        writeVarInt(z);
    }

    public void writeSignedBlockPosition(LegacyProtocol protocol, int x, int y, int z) {
        if (protocol.isBefore90()) {
            writeIntLE(x);
            writeIntLE(y);
            writeIntLE(z);
            return;
        }
        writeVarInt(x);
        writeVarInt(y);
        writeVarInt(z);
    }

    public void writeVector3(LegacyProtocol protocol, float x, float y, float z) {
        if (protocol.isBefore90()) {
            writeFloatBE(x);
            writeFloatBE(y);
            writeFloatBE(z);
            return;
        }
        writeFloatLE(x);
        writeFloatLE(y);
        writeFloatLE(z);
    }

    public void writeSlot(LegacyProtocol protocol, LegacySlot slot) {
        if (protocol.getProtocol() == 27) {
            // 0.11.0: short id + byte count + short meta; sin NBT. Vacio = 5 bytes.
            if (slot == null || slot.id() <= 0) {
                writeShortBE(0);
                writeByte(0);
                writeShortBE(0);
                return;
            }
            writeShortBE(slot.id());
            writeByte(slot.count());
            writeShortBE(slot.meta());
            return;
        }
        if (slot == null || slot.id() <= 0) {
            if (protocol.isBefore90()) {
                writeShortBE(0);
            } else {
                writeVarInt(0);
            }
            return;
        }
        if (protocol.isBefore90()) {
            writeShortBE(slot.id());
            writeByte(slot.count());
            // 0.14.x (<80): la era escribe el meta wildcard como BE short -1 (0xFFFF), no como 0.
            // Nukkit-Retro DataPacket#putSlot (isBefore0160): putShort(item.hasMeta() ? item.getDamage() : -1);
            // Multiversion-014 LegacyBinaryStream#putSlot: putShort($item->getDamage() === null ? -1 : $item->getDamage()).
            // v113 codifica estos slots con aux 0x7FFF (BinaryStream#putSlotV113) y el nucleo los resuelve como
            // "cualquier variante" (Item con meta null -> equals con checkDamage=false). Escribir 0 colapsaria los
            // ingredientes wildcard (1015 slots en la lista real) a la variante meta 0, y el cliente 0.14 real solo
            // ofreceria esas recetas con esa variante concreta.
            if (protocol.isBefore80()) {
                writeShortBE(slot.meta()); // -1 (wildcard) -> 0xFFFF, fiel al formato era
            } else {
                writeShortBE(slot.meta() < 0 ? 0 : slot.meta());
            }
        } else {
            writeVarInt(slot.id());
            // Nukkit-MOT v113 envia meta 0x7FFF como wildcard "sin meta" (BinaryStream#putSlotV113,
            // Nukkit-MOT utils/BinaryStream.java:1598-1612). MySoft solo interpreta 0x7fff como wildcard
            // en >= 110 (NetworkBinaryStream.php:302-304); en 90..109 un cliente lo lee como damage
            // 32767 y crashea al renderizar tintes/pociones/flechas (icon lookup fuera de rango).
            // Normalizar a 0 en 90..109; en 110..112 se conserva el wildcard nativo.
            int encodedMeta;
            if (slot.meta() == -1) {
                encodedMeta = protocol.isBefore110() ? 0 : 0x7FFF;
            } else {
                encodedMeta = slot.meta() & 0x7FFF;
            }
            int aux = (encodedMeta << 8) | (slot.count() & 0xFF);
            writeVarInt(aux);
        }
        byte[] nbt = slot.nbt();
        if (protocol.getFamily() == LegacyProtocol.Family.V0_14 && nbt != null && nbt.length > 0) {
            // Familia 0.14 (41-70): el cliente real lee map_uuid como StringTag decimal
            // (MapItem::getMapId = atol(getString), libminecraftpe.so 0x0051DA21). El reemplazo
            // Long->String es obligatorio en el wire hacia ese rango; el filtro es idempotente
            // (no-op si ya es StringTag de la era) y solo toca el flujo de supervivencia en la
            // practica: los mapas de la lista creativa de la era viajan sin map_uuid.
            nbt = LegacyNbtConverter.ensureMapUuidStringTag(nbt);
        }
        if (protocol.getProtocol() <= 39) {
            // Prefijo u16 big-endian en 0.11-0.13.2: un NBT > 0xFFFF no cabe; el slot
            // viaja sin NBT antes que truncar la longitud y desalinear el resto.
            if (nbt != null && nbt.length > 0 && nbt.length <= 0xFFFF) {
                writeShortBE(nbt.length);
                writeBytes(nbt);
            } else {
                writeShortBE(0);
            }
        } else if (protocol.isBefore90()) {
            // 0.14-0.15 usan u16 little-endian; mismo tope.
            if (nbt != null && nbt.length > 0 && nbt.length <= 0xFFFF) {
                writeShortLE(nbt.length);
                writeBytes(nbt);
            } else {
                writeShortLE(0);
            }
        } else if (nbt != null && nbt.length > 0) {
            writeShortLE(nbt.length);
            writeBytes(nbt);
        } else {
            writeShortLE(0);
        }
        if (!protocol.isBefore110()) {
            String[] place = slot.canPlaceOn();
            writeVarInt(place.length);
            for (String s : place) {
                writeString(LegacyProtocol.PROTOCOL_113, s);
            }
            String[] destroy = slot.canDestroy();
            writeVarInt(destroy.length);
            for (String s : destroy) {
                writeString(LegacyProtocol.PROTOCOL_113, s);
            }
        }
    }

    /**
     * Reordena las entradas de un CraftingDataPacket 0.14 ya traducido (pid 0xBA) poniendo las de
     * horno (tipo 2/3) AL FINAL, fiel al cable era:
     * - Multiversion-014 CraftingDataBuildTask#onRun: shapeless -> shaped -> furnace;
     * - Nukkit-Retro CraftingManager#rebuildPacket: recetas -> furnace.
     * El nucleo v113 antepone las entradas de horno (Nukkit-MOT CraftingManager#packetFor: el cliente
     * 1.1 exige horno primero) y ese orden no debe llegar intacto a un cliente 0.14. Se conserva el
     * orden relativo dentro de cada grupo y el tamano total del paquete.
     *
     * Defensivo: ante cualquier estructura inesperada devuelve el paquete sin cambios.
     */
    public static byte[] reorderCraftingDataFurnaceLast014(byte[] packet) {
        if (packet == null || packet.length < 6 || (packet[0] & 0xFF) != 0xBA) {
            return packet;
        }
        int count = readIntBEAt(packet, 1);
        if (count <= 0 || count > 100000) {
            return packet;
        }
        int[] types = new int[count];
        int[] headerOffsets = new int[count];
        int[] lengths = new int[count];
        int pos = 5;
        for (int i = 0; i < count; i++) {
            if (pos + 8 > packet.length) {
                return packet;
            }
            types[i] = readIntBEAt(packet, pos);
            lengths[i] = readIntBEAt(packet, pos + 4);
            headerOffsets[i] = pos;
            if (lengths[i] < 0 || pos + 8 + lengths[i] > packet.length) {
                return packet;
            }
            pos += 8 + lengths[i];
        }
        boolean needsReorder = false;
        boolean furnaceSeen = false;
        for (int i = 0; i < count && !needsReorder; i++) {
            if (types[i] == 2 || types[i] == 3) {
                furnaceSeen = true;
            } else if (furnaceSeen) {
                needsReorder = true;
            }
        }
        if (!needsReorder) {
            return packet;
        }
        byte[] out = new byte[packet.length];
        out[0] = packet[0];
        writeIntBEAt(out, 1, count);
        int w = 5;
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < count; i++) {
                boolean furnace = types[i] == 2 || types[i] == 3;
                if (furnace != (pass == 1)) {
                    continue;
                }
                writeIntBEAt(out, w, types[i]);
                writeIntBEAt(out, w + 4, lengths[i]);
                System.arraycopy(packet, headerOffsets[i] + 8, out, w + 8, lengths[i]);
                w += 8 + lengths[i];
            }
        }
        // cola: byte cleanRecipes (y cualquier byte extra) sin cambios
        System.arraycopy(packet, pos, out, w, packet.length - pos);
        return out;
    }

    private static int readIntBEAt(byte[] b, int off) {
        return (b[off] << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static void writeIntBEAt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    /**
     * Sintetiza la ExplodePacket de era 0.14.x (0xA1) a partir del sub-paquete v113 del
     * LevelEventPacket de la particula de explosion (HugeExplodeSeedParticle), para protocolos
     * 41-70 (&lt; 80) unicamente. Mismo patron de util estatica de era 0.14.x que
     * {@link #reorderCraftingDataFurnaceLast014(byte[])}.
     *
     * <p>Causa raiz: Nukkit-MOT nunca emite {@code ExplodePacket_v113} en su Explosion (la clase
     * solo se registra en el pool v113, Network.java:612, sin ningun uso en el nucleo), mientras
     * que TODAS las referencias de era la envian como parte de cada explosion: Nukkit-Retro
     * Explosion.java:197-203 (ExplodePacket con pos/radio/records via addChunkPacket, ANTES de la
     * particula y el sonido), MySoft Explosion.php:269-274 y Multiversion-014
     * AnyVersionManager.php:239-251 (el proxy de VeoZax traduce la ExplodePacket moderna al
     * formato p70/p84 para sus clientes 0.14.x). El cliente 0.14.x recibia la secuencia de
     * explosion (UpdateBlockPacket de los bloques destruidos + particula + sonido) SIN la
     * ExplodePacket que acompana a toda explosion de era y crasheaba.
     *
     * <p>Disparador: la particula HugeExplodeSeed llega en CADA explosion (Explosion.java:404,
     * WeakExplosion.java:227, StrongExplosion.java:240) como LevelEventPacket v113 (pid 0x1a,
     * ProtocolInfo_v113.LEVEL_EVENT_PACKET) con evid = 0x4000|16: Nukkit-MOT resuelve el id
     * multiversion de la semilla (Particle.TYPE_HUGE_EXPLODE_SEED=17 declarado moderno) para
     * protocolo 113 con Particle.getStandardMultiversionId (Particle.java:207-216: -1 para
     * id &gt;= 9 cuando protocol &lt; v1_17_10), resultando 16 en el alambre v113.
     *
     * <p>Formato de salida (Multiversion-014 legacy/p70/ExplodePacket.php:50-64, byte a byte):
     * pid 0xA1 + x/y/z/radius como FloatBE + IntBE(count); la posicion es la de la particula
     * (= fuente de la explosion, Explosion.java:404 usa this.source); count=0 es valido de era
     * (Nukkit-Retro la envia igual con affectedBlocks vacia, p.ej. mobGriefing desactivado; los
     * bloques destruidos ya viajan como UpdateBlockPacket en el mismo lote) y el radio usa la
     * fuerza por defecto 4.0 de EntityExplosionPrimeEvent (EntityPrimedTNT.java:164).
     *
     * @param v113Sub sub-paquete v113 completo (pid 0x1a + payload), tal como llega del lote saliente
     * @param dst     protocolo destino; solo 41-70 sintetiza
     * @return la ExplodePacket 0xA1 lista para el lote 0.14.x, o null si el sub-paquete no es
     *         el LevelEvent de la particula de explosion o el destino no es 41-70
     */
    public static byte[] trySynthesizeExplosion014(byte[] v113Sub, LegacyProtocol dst) {
        if (dst == null || !dst.isBefore80()) {
            return null;
        }
        if (v113Sub == null
                || v113Sub.length < 14
                || (v113Sub[0] & 0xFF) != 0x1a) { // ProtocolInfo_v113.LEVEL_EVENT_PACKET
            return null;
        }
        try {
            LegacyStream in = LegacyStream.reader(v113Sub, 1, v113Sub.length - 1);
            int evid = in.readVarInt();
            if (evid != (0x4000 | 16)) {
                return null;
            }
            float[] pos = in.readVector3(LegacyProtocol.PROTOCOL_113);

            int legacyId = PacketIdMapper.toLegacy(dst, 0x18); // ProtocolInfo_v113.EXPLODE_PACKET
            if (legacyId == PacketIdMapper.UNMAPPED) {
                return null;
            }
            LegacyStream out = LegacyStream.writer(20);
            out.writeByte(legacyId & 0xFF);
            out.writeVector3(dst, pos[0], pos[1], pos[2]);
            out.writeFloatBE(4.0f);
            out.writeIntBE(0);
            return out.toByteArray();
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    public record LegacySlot(int id, int meta, int count, byte[] nbt, String[] canPlaceOn, String[] canDestroy) {
        public static final LegacySlot AIR = new LegacySlot(0, 0, 0, new byte[0], new String[0], new String[0]);
    }
}
