package org.CreadoresProgram.Craftsmine.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Codificador/decodificador de BatchPackets optimizado con pooling por hilo (ThreadLocal)
 * para minimizar asignaciones en el EventLoop de Netty.
 */
public final class BatchCodec {

    private static final int MAX_SUB_PACKETS = 1024;
    private static final ThreadLocal<byte[]> SCRATCH = ThreadLocal.withInitial(() -> new byte[16384]);

    private BatchCodec() {
    }

    public static byte[] inflateZlib(byte[] compressed, int maxBytes) throws DataFormatException {
        return inflateZlib(compressed, 0, compressed.length, maxBytes);
    }

    public static byte[] inflateZlib(byte[] compressed, int offset, int length, int maxBytes) throws DataFormatException {
        return inflateInternal(compressed, offset, length, maxBytes, false);
    }

    public static byte[] inflateZlibOrRaw(byte[] compressed, int offset, int length, int maxBytes) throws DataFormatException {
        if (length <= 0) {
            throw new DataFormatException("Empty compressed payload");
        }
        boolean looksZlib = (compressed[offset] & 0x0F) == 0x08;
        if (looksZlib) {
            try {
                return inflateInternal(compressed, offset, length, maxBytes, false);
            } catch (DataFormatException primaryEx) {
                try {
                    return inflateInternal(compressed, offset, length, maxBytes, true);
                } catch (DataFormatException ignored) {
                    throw primaryEx;
                }
            }
        }
        return inflateInternal(compressed, offset, length, maxBytes, true);
    }

    private static byte[] inflateInternal(byte[] compressed, int offset, int length, int maxBytes, boolean nowrap) throws DataFormatException {
        Inflater inflater = new Inflater(nowrap);
        try {
            inflater.setInput(compressed, offset, length);
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, length * 3 + 256));
            byte[] buf = SCRATCH.get();
            int total = 0;
            while (!inflater.finished()) {
                int count = inflater.inflate(buf);
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        break;
                    }
                } else {
                    total += count;
                    if (total > maxBytes) {
                        throw new DataFormatException("Decompressed batch exceeds maxBytes=" + maxBytes);
                    }
                    out.write(buf, 0, count);
                }
            }
            byte[] result = out.toByteArray();
            if (result.length == 0 && length > 0) {
                throw new DataFormatException("Inflated payload produced 0 bytes (nowrap=" + nowrap + ")");
            }
            return result;
        } finally {
            inflater.end();
        }
    }

    public static byte[] deflateZlib(byte[] raw, int level) {
        Deflater deflater = new Deflater(level, false);
        try {
            deflater.setInput(raw);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, raw.length / 2));
            byte[] buf = SCRATCH.get();
            while (!deflater.finished()) {
                int count = deflater.deflate(buf);
                if (count > 0) {
                    out.write(buf, 0, count);
                }
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    /**
     * Extrae los sub-paquetes de un batch ya descomprimido.
     * En < 90 los sub-paquetes usan longitud int32 BE; en >= 90 usan UnsignedVarInt.
     */
    public static List<byte[]> unpackSubPackets(byte[] decompressed, boolean pre90Framing) {
        List<byte[]> packets = new ArrayList<>(8);
        LegacyStream reader = LegacyStream.reader(decompressed);
        int count = 0;
        while (!reader.eof()) {
            if (++count > MAX_SUB_PACKETS) {
                throw new IllegalStateException("Batch exceeds max sub-packet count: " + MAX_SUB_PACKETS);
            }
            int len = pre90Framing ? reader.readIntBE() : reader.readUnsignedVarInt();
            if (len <= 0 || len > reader.remaining()) {
                throw new IllegalStateException("Invalid sub-packet length " + len + " (remaining=" + reader.remaining() + ", pre90=" + pre90Framing + ")");
            }
            packets.add(reader.readBytes(len));
        }
        return packets;
    }

    /**
     * Empaqueta multiples sub-paquetes en un bloque sin comprimir para un protocolo destino.
     */
    public static byte[] packSubPackets(List<byte[]> subPackets, boolean pre90Framing) {
        LegacyStream writer = LegacyStream.writer(subPackets.size() * 64 + 64);
        for (byte[] pk : subPackets) {
            if (pk == null || pk.length == 0) {
                continue;
            }
            if (pre90Framing) {
                writer.writeIntBE(pk.length);
            } else {
                writer.writeUnsignedVarInt(pk.length);
            }
            writer.writeBytes(pk);
        }
        return writer.toByteArray();
    }

    /**
     * Concatenacion cruda sin prefijos de longitud (0.11.0-0.12.2).
     */
    private static byte[] packSubPacketsRaw(List<byte[]> subPackets) {
        int total = 0;
        for (byte[] pk : subPackets) {
            if (pk != null) {
                total += pk.length;
            }
        }
        byte[] out = new byte[total];
        int pos = 0;
        for (byte[] pk : subPackets) {
            if (pk != null && pk.length > 0) {
                System.arraycopy(pk, 0, out, pos, pk.length);
                pos += pk.length;
            }
        }
        return out;
    }

    /**
     * Decodifica el cuerpo entrante despues de 0xfe de RakNet segun el protocolo conocido (o heuristica pre-login).
     *
     * Framing verificado contra MySoft (OldBatchPacket / BatchPacket / RakLibInterface):
     * - 80..89 (0.15.x): paquete suelto o 0x06 + int32BE(compLen) + zlib(int32BE(subLen)+sub ...)
     * - 90..109 (0.16..1.0.9): 0x06 + UnsignedVarInt(compLen) + zlib(UnsignedVarInt(subLen)+sub ...)
     * - 110..113 (1.1.0+): zlib(UnsignedVarInt(subLen)+sub ...)
     */
    public static List<byte[]> decodeRakNetBatchBody(
            byte[] body,
            int rakNetVersion,
            LegacyProtocol knownProto,
            int maxBytes
    ) throws DataFormatException {
        if (body == null || body.length == 0) {
            return List.of();
        }
        int pid = body[0] & 0xFF;

        if (knownProto != null) {
            if (knownProto.isV09Family()) {
                // 0.9.x-0.10.x no usa BatchPacket: 0x92 es AddPainting y 0xB1 ContainerClose.
                return List.of(body);
            }
            if (knownProto.getProtocol() < 28) {
                // 0.11.0: BatchPacket propio 0xb1 + int32BE(compLen) + zlib.
                if (pid == 0xB1) {
                    return decodeExplicitBatch011(body, maxBytes);
                }
                if (pid == 0x92) {
                    return decodeExplicitBatch012(body, maxBytes);
                }
                return List.of(body);
            }
            if (knownProto.isBefore0130()) {
                // 0.12.x: BatchPacket 0x92. Los clientes antiguos concatenan los sub-paquetes
                // sin prefijo; 0.12.3 usa int32BE. Se prueban ambos y, si no hay framing,
                // se reenvia el bloque como un unico paquete.
                if (pid == 0x92) {
                    return decodeExplicitBatch012(body, maxBytes);
                }
                return List.of(body);
            }
            if (knownProto.isBefore80()) {
                if (pid == 0x92) {
                    return decodeExplicitBatch06(body, true, maxBytes);
                }
                return List.of(body);
            }
            if (knownProto.isBefore90()) {
                if (pid == 0x06) {
                    return decodeExplicitBatch06(body, true, maxBytes);
                }
                return List.of(body);
            }
            if (knownProto.isBefore110()) {
                if (pid == 0x06) {
                    return decodeExplicitBatch06(body, false, maxBytes);
                }
                if (isLikelyZlib(body, 0)) {
                    byte[] raw = inflateZlibOrRaw(body, 0, body.length, maxBytes);
                    return unpackSubPackets(raw, false);
                }
                return List.of(body);
            }
            byte[] raw = inflateZlibOrRaw(body, 0, body.length, maxBytes);
            return unpackSubPackets(raw, false);
        }

        // Pre-login (knownProto == null)
        if (pid == 0x01 || pid == 0x8f || pid == 0x82) {
            return List.of(body);
        }
        if (pid == 0xB1) {
            return decodeExplicitBatch011(body, maxBytes);
        }
        if (pid == 0x92) {
            return decodeExplicitBatch012(body, maxBytes);
        }
        if (pid == 0x06) {
            boolean preferPre90 = rakNetVersion <= 7;
            return decodeExplicitBatch06(body, preferPre90, maxBytes);
        }
        if (isLikelyZlib(body, 0)) {
            byte[] raw = inflateZlibOrRaw(body, 0, body.length, maxBytes);
            return unpackSubPackets(raw, false);
        }
        if (rakNetVersion <= 7) {
            return List.of(body);
        }
        return null;
    }

    private static List<byte[]> decodeExplicitBatch06(byte[] body, boolean preferPre90, int maxBytes) throws DataFormatException {
        if (body.length < 2) {
            throw new DataFormatException("Truncated 0x06 batch packet (len=" + body.length + ")");
        }

        if (preferPre90) {
            List<byte[]> pre90 = tryDecodePre90Batch06(body, maxBytes);
            if (pre90 != null) {
                return pre90;
            }
            List<byte[]> v90 = tryDecodeV90Batch06(body, maxBytes);
            if (v90 != null) {
                return v90;
            }
        } else {
            List<byte[]> v90 = tryDecodeV90Batch06(body, maxBytes);
            if (v90 != null) {
                return v90;
            }
            List<byte[]> pre90 = tryDecodePre90Batch06(body, maxBytes);
            if (pre90 != null) {
                return pre90;
            }
        }

        // Respaldo: 0x06 seguido directamente por stream zlib sin cabecera de longitud
        byte[] raw = inflateZlibOrRaw(body, 1, body.length - 1, maxBytes);
        try {
            return unpackSubPackets(raw, preferPre90);
        } catch (RuntimeException primaryEx) {
            try {
                return unpackSubPackets(raw, !preferPre90);
            } catch (RuntimeException ignored) {
                throw primaryEx;
            }
        }
    }

    /**
     * 0.11.0: BatchPacket 0xb1 + int32BE(compLen) + zlib. La era no usa prefijos de longitud
     * para los sub-paquetes; si el cliente los incluyera, tambien se aceptan.
     */
    private static List<byte[]> decodeExplicitBatch011(byte[] body, int maxBytes) throws DataFormatException {
        if (body.length < 6) {
            throw new DataFormatException("Truncated 0.11 batch packet (len=" + body.length + ")");
        }
        LegacyStream r = LegacyStream.reader(body, 1, body.length - 1);
        int compLen = r.readIntBE();
        if (compLen <= 0 || compLen > r.remaining()) {
            throw new DataFormatException("Invalid 0.11 batch length " + compLen);
        }
        byte[] raw = inflateZlibOrRaw(body, r.position(), compLen, maxBytes);
        return unpack011Sequential(raw);
    }

    /**
     * 0.12.x: BatchPacket 0x92 + int32BE(compLen) + zlib. Acepta sub-paquetes con prefijo
     * int32BE (0.12.3) o concatenados sin prefijo (0.12.0-0.12.2).
     */
    private static List<byte[]> decodeExplicitBatch012(byte[] body, int maxBytes) throws DataFormatException {
        if (body.length < 6) {
            throw new DataFormatException("Truncated 0.12 batch packet (len=" + body.length + ")");
        }
        LegacyStream r = LegacyStream.reader(body, 1, body.length - 1);
        int compLen = r.readIntBE();
        if (compLen <= 0 || compLen > r.remaining()) {
            throw new DataFormatException("Invalid 0.12 batch length " + compLen);
        }
        byte[] raw = inflateZlibOrRaw(body, r.position(), compLen, maxBytes);
        return unpackPre90OrRaw(raw);
    }

    /**
     * 0.11.0 encadena los sub-paquetes SIN prefijo de longitud. Se calcula el tamano de
     * cada pid conocido; si aparece uno desconocido, el resto se reenvia como un solo
     * bloque para no perder datos (MOT-Retro lo resuelve con los decode() de sus clases).
     */
    private static List<byte[]> unpack011Sequential(byte[] raw) {
        if (raw.length == 0) {
            return List.of();
        }
        List<byte[]> packets = new ArrayList<>();
        int offset = 0;
        while (offset < raw.length) {
            int len = legacy011PacketLength(raw, offset);
            if (len <= 0 || offset + len > raw.length) {
                packets.add(Arrays.copyOfRange(raw, offset, raw.length));
                break;
            }
            packets.add(Arrays.copyOfRange(raw, offset, offset + len));
            offset += len;
        }
        return packets;
    }

    private static int legacy011PacketLength(byte[] raw, int offset) {
        int pid = raw[offset] & 0xFF;
        int p = offset + 1;
        switch (pid) {
            case 0x8F: // MovePlayer: long + 6 floats + mode + onGround
                return 35;
            case 0x9C: // PlayerAction: long + 5 ints
                return 29;
            case 0xA3: // Animate: byte action + long eid
                return 10;
            case 0xAE: // PlayerInput: 2 floats + flags byte
                return 10;
            case 0xA7: // ContainerClose: window byte
                return 2;
            case 0xA4: // Respawn: 3 floats
                return 13;
            case 0xAC: // AdventureSettings: 3 ints
                return 13;
            case 0x9A: // Interact: action byte + long target (0.11-0.15)
                return 10;
            case 0x85: // Text: type + legacy strings
                return legacyTextLength(raw, p);
            case 0x9B: // UseItem: 3 ints + face byte + 6 floats + slot(5B en 0.11)
                return p + 37 + 5;
            case 0x98: // MobEquipment: long eid + slot(5B) + 2 bytes
                return p + 8 + 5 + 2;
            case 0x99: // MobArmorEquipment: long eid + 4 slots(5B)
                return p + 8 + 20;
            case 0xA5: // DropItem: type byte + slot(5B)
                return p + 1 + 5;
            case 0xA8: // ContainerSetSlot: window byte + 2 shorts + slot(5B)
                return p + 5 + 5;
            default:
                return -1;
        }
    }

    private static int legacyTextLength(byte[] raw, int offset) {
        if (offset >= raw.length) {
            return -1;
        }
        int type = raw[offset] & 0xFF;
        int p = offset + 1;
        if (type == 1 || type == 3) {
            p = skipLegacyString(raw, p);
            p = skipLegacyString(raw, p);
            return p < 0 ? -1 : p;
        }
        if (type == 2) {
            p = skipLegacyString(raw, p);
            if (p < 0 || p >= raw.length) {
                return -1;
            }
            int count = raw[p++] & 0xFF;
            for (int i = 0; i < count; i++) {
                p = skipLegacyString(raw, p);
                if (p < 0) {
                    return -1;
                }
            }
            return p;
        }
        return skipLegacyString(raw, p);
    }

    private static int skipLegacyString(byte[] raw, int offset) {
        if (offset < 0 || offset + 2 > raw.length) {
            return -1;
        }
        int len = ((raw[offset] & 0xFF) << 8) | (raw[offset + 1] & 0xFF);
        int end = offset + 2 + len;
        return end <= raw.length ? end : -1;
    }

    private static List<byte[]> unpackPre90OrRaw(byte[] raw) {
        if (raw.length == 0) {
            return List.of();
        }
        if (looksLengthPrefixed(raw)) {
            try {
                return unpackSubPackets(raw, true);
            } catch (RuntimeException ignored) {
                // cae al paquete unico
            }
        }
        return List.of(raw);
    }

    private static boolean looksLengthPrefixed(byte[] raw) {
        if (raw.length < 5) {
            return false;
        }
        int len = ((raw[0] & 0xFF) << 24) | ((raw[1] & 0xFF) << 16)
                | ((raw[2] & 0xFF) << 8) | (raw[3] & 0xFF);
        if (len <= 0 || len > raw.length - 4) {
            return false;
        }
        int pid = raw[4] & 0xFF;
        return pid >= 0x80;
    }

    /**
     * Indica si un BatchPacket 0x92 de 0.12.x usa prefijo int32BE por sub-paquete.
     */
    public static boolean detectLegacy012LengthPrefixed(byte[] body, int maxBytes) {
        try {
            if (body == null || body.length < 6 || (body[0] & 0xFF) != 0x92) {
                return false;
            }
            LegacyStream r = LegacyStream.reader(body, 1, body.length - 1);
            int compLen = r.readIntBE();
            if (compLen <= 0 || compLen > r.remaining()) {
                return false;
            }
            byte[] raw = inflateZlibOrRaw(body, r.position(), compLen, maxBytes);
            return looksLengthPrefixed(raw);
        } catch (DataFormatException | RuntimeException ignored) {
            return false;
        }
    }

    private static List<byte[]> tryDecodePre90Batch06(byte[] body, int maxBytes) {
        if (body.length < 6) {
            return null;
        }
        try {
            LegacyStream r = LegacyStream.reader(body, 1, body.length - 1);
            int compLen = r.readIntBE();
            if (compLen <= 0 || compLen > r.remaining()) {
                return null;
            }
            byte[] raw = inflateZlibOrRaw(body, r.position(), compLen, maxBytes);
            return unpackSubPackets(raw, true);
        } catch (DataFormatException | RuntimeException ignored) {
            return null;
        }
    }

    private static List<byte[]> tryDecodeV90Batch06(byte[] body, int maxBytes) {
        if (body.length < 3) {
            return null;
        }
        try {
            LegacyStream r = LegacyStream.reader(body, 1, body.length - 1);
            int compLen = r.readUnsignedVarInt();
            if (compLen <= 0 || compLen > r.remaining()) {
                return null;
            }
            byte[] raw = inflateZlibOrRaw(body, r.position(), compLen, maxBytes);
            return unpackSubPackets(raw, false);
        } catch (DataFormatException | RuntimeException ignored) {
            return null;
        }
    }

    private static boolean isLikelyZlib(byte[] data, int offset) {
        return data.length - offset >= 2 && (data[offset] & 0x0F) == 0x08;
    }

    /**
     * Construye el payload completo (despues del byte 0xfe de RakNet) para un cliente destino.
     */
    public static byte[] encodeRakNetBatchBody(LegacyProtocol target, List<byte[]> translatedSubPackets, int compressionLevel) {
        return encodeRakNetBatchBody(target, translatedSubPackets, compressionLevel, false);
    }

    public static byte[] encodeRakNetBatchBody(
            LegacyProtocol target,
            List<byte[]> translatedSubPackets,
            int compressionLevel,
            boolean legacy012LengthPrefixed
    ) {
        if (target.isV09Family()) {
            // 0.9.x-0.10.x: sin BatchPacket. El pipeline envia cada sub-paquete como frame
            // RakNet independiente; si se pide un unico cuerpo, se concatenan en crudo.
            return packSubPacketsRaw(translatedSubPackets);
        }
        if (target.getProtocol() < 28) {
            // 0.11.0: paquete suelto si es pequeno; si no, BatchPacket 0xb1 con sub-paquetes
            // concatenados sin prefijo.
            if (translatedSubPackets.size() == 1) {
                byte[] only = translatedSubPackets.get(0);
                if (only != null && only.length < 256) {
                    return only;
                }
            }
            byte[] raw = packSubPacketsRaw(translatedSubPackets);
            byte[] compressed = deflateZlib(raw, compressionLevel);
            LegacyStream out = LegacyStream.writer(compressed.length + 8);
            out.writeByte(0xB1);
            out.writeIntBE(compressed.length);
            out.writeBytes(compressed);
            return out.toByteArray();
        }
        if (target.isBefore0130()) {
            // 0.12.x: BatchPacket 0x92. Se replica el framing que uso el cliente.
            if (translatedSubPackets.size() == 1) {
                byte[] only = translatedSubPackets.get(0);
                if (only != null && only.length < 256) {
                    return only;
                }
            }
            byte[] raw = legacy012LengthPrefixed
                    ? packSubPackets(translatedSubPackets, true)
                    : packSubPacketsRaw(translatedSubPackets);
            byte[] compressed = deflateZlib(raw, compressionLevel);
            LegacyStream out = LegacyStream.writer(compressed.length + 8);
            out.writeByte(0x92);
            out.writeIntBE(compressed.length);
            out.writeBytes(compressed);
            return out.toByteArray();
        }
        if (target.isBefore80()) {
            // 0.13.x-0.14.x: un sub-paquete pequeno (< 256B) o un PlayStatusPacket (0x90) suelto
            // viaja directo; el resto se agrupa en 0x92 (BatchPacket) comprimido.
            if (translatedSubPackets.size() == 1) {
                byte[] only = translatedSubPackets.get(0);
                if (only != null
                        && (only.length < 256 || (only.length > 0 && (only[0] & 0xFF) == 0x90))) {
                    return only;
                }
            }
            byte[] raw = packSubPackets(translatedSubPackets, true);
            byte[] compressed = deflateZlib(raw, compressionLevel);
            LegacyStream out = LegacyStream.writer(compressed.length + 8);
            out.writeByte(0x92);
            out.writeIntBE(compressed.length);
            out.writeBytes(compressed);
            return out.toByteArray();
        }
        if (target.isBefore90()) {
            // 0.15.x (< 90): 0x06 + int32BE(compressedLen) + zlib(int32BE(len)+pkt ...)
            byte[] raw = packSubPackets(translatedSubPackets, true);
            byte[] compressed = deflateZlib(raw, compressionLevel);
            LegacyStream out = LegacyStream.writer(compressed.length + 8);
            out.writeByte(0x06);
            out.writeIntBE(compressed.length);
            out.writeBytes(compressed);
            return out.toByteArray();
        }
        byte[] raw = packSubPackets(translatedSubPackets, false);
        byte[] compressed = deflateZlib(raw, compressionLevel);
        if (target.isBefore110()) {
            // 0.16.0 - 1.0.9 (90..109): 0x06 + UnsignedVarInt(compressedLen) + zlib(UnsignedVarInt(len)+pkt ...)
            LegacyStream out = LegacyStream.writer(compressed.length + 8);
            out.writeByte(0x06);
            out.writeUnsignedVarInt(compressed.length);
            out.writeBytes(compressed);
            return out.toByteArray();
        }
        // 1.1.0+ (110..113): zlib(UnsignedVarInt(len)+pkt ...)
        return compressed;
    }

    /**
     * Construye un BatchPacket canonico v113 listo para RakNetPlayerSession de Nukkit-MOT.
     */
    public static byte[] encodeCanonicalV113Body(List<byte[]> v113SubPackets, int compressionLevel) {
        byte[] raw = packSubPackets(v113SubPackets, false);
        return deflateZlib(raw, compressionLevel);
    }
}
