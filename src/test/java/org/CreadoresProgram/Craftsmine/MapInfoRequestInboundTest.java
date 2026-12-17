package org.CreadoresProgram.Craftsmine;

import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketIdMapper;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;

/**
 * Regresion del MapInfoRequestPacket (datapacket de request de mapa, cliente -> servidor) para 41-112.
 *
 * Wire de la era (Nukkit-Retro MapInfoRequestPacket.decode, ProtocolInfo.isBefore0160 -> <90):
 * 41-89: mapId LongBE de 8 bytes (Binary.readLong es big-endian, Binary.java:424-433).
 * 90-112: mapId VarLong zigzag, byte a byte identico al v113 canonico (MOT decode(): getVarLong()).
 *
 * Flujo verificado del lado servidor (MOT MapInfoRequestProcessor, bytecode del jar):
 * busca ItemMap por getMapId() == packet.mapId en offhand + inventario + block entities; si NINGUNO
 * coincide, NO envia nada (trySendImage jamas se llama) y el jugador se queda con el mapa en blanco.
 * Por eso el mapId del request debe conservar exactamente el mismo valor en los dos formatos:
 * LongBE(era) -> VarLong zigzag(v113) sin perdida.
 *
 * El nucleo v113 crea ItemMap con map_uuid LongTag (putLong) y los slots inbound legados viajan
 * verbatim con el map_uuid StringTag de la era (MapUuidInboundNormalizationTest): Nukkit-MOT lo
 * normaliza al reconstituir el ItemMap (ItemMap.normalizeMapId), asi que el unico punto donde el
 * mapId puede corromperse es esta traduccion.
 */
class MapInfoRequestInboundTest {

    /** pid legacy del request segun la tabla de la familia (PacketIdMapper, pids de la era verificados
     *  contra Nukkit-Retro ProtocolInfo: 0xC7 V0_14, 0x3C V0_15, 0x42 V0_16, 0x43 V1_0_4, 0x44 V1_0_5+). */
    private byte legacyPid(LegacyProtocol src) {
        return (byte) (PacketIdMapper.toV113(src, legacyPidOfEra(src)) & 0xFF);
    }

    private int legacyPidOfEra(LegacyProtocol src) {
        return switch (src) {
            case PROTOCOL_41, PROTOCOL_42, PROTOCOL_43, PROTOCOL_45, PROTOCOL_46, PROTOCOL_60, PROTOCOL_70 -> 0xC7;
            case PROTOCOL_80, PROTOCOL_81, PROTOCOL_82, PROTOCOL_83, PROTOCOL_84 -> 0x3C;
            case PROTOCOL_90, PROTOCOL_91 -> 0x42;
            case PROTOCOL_100, PROTOCOL_101, PROTOCOL_102 -> 0x43;
            default -> 0x44;
        };
    }

    /** Request tal como lo enviaria un cliente real de la era: pid + mapId en el formato de la era. */
    private byte[] eraRequest(LegacyProtocol src, long mapId) {
        LegacyStream w = LegacyStream.writer(16);
        w.writeByte(legacyPidOfEra(src));
        if (src.isBefore90()) {
            w.writeLongBE(mapId); // Retro decode(): getLong() = Binary.readLong = BE
        } else {
            w.writeVarLong(mapId); // zigzag, identico al v113
        }
        return w.toByteArray();
    }

    @Test
    void requestLongLeIsConvertedToVarLongForPre90() {
        // 41-89: LongBE -> VarLong zigzag v113, mismo valor exacto
        long expected = 0x1234L;
        for (LegacyProtocol src : new LegacyProtocol[]{
                LegacyProtocol.PROTOCOL_41, LegacyProtocol.PROTOCOL_60, LegacyProtocol.PROTOCOL_70,
                LegacyProtocol.PROTOCOL_80, LegacyProtocol.PROTOCOL_81, LegacyProtocol.PROTOCOL_84}) {
            byte[] wire = eraRequest(src, expected);
            PacketTranslator.InboundResult res = PacketTranslator.translateInbound(wire, src, null);
            assertNotNull(res.canonicalPacket(), src.name());
            byte[] canonical = res.canonicalPacket();
            assertEquals(ProtocolInfo_v113.MAP_INFO_REQUEST_PACKET & 0xFF, canonical[0] & 0xFF, src.name());
            LegacyStream r = LegacyStream.reader(canonical);
            r.readByte(); // pid
            assertEquals(expected, r.readVarLong(), src.name() + " mapId conservado exacto");
            assertEquals(0, r.remaining(), src.name() + " sin bytes extra");
        }
    }

    @Test
    void requestVarLongPassesThroughUnchangedFor90Plus() {
        // 90-112: el request ya llega en VarLong zigzag (formato v113) -> passthrough byte a byte
        long expected = 4242L;
        for (LegacyProtocol src : new LegacyProtocol[]{
                LegacyProtocol.PROTOCOL_90, LegacyProtocol.PROTOCOL_91, LegacyProtocol.PROTOCOL_100,
                LegacyProtocol.PROTOCOL_102, LegacyProtocol.PROTOCOL_105, LegacyProtocol.PROTOCOL_110, LegacyProtocol.PROTOCOL_112}) {
            byte[] wire = eraRequest(src, expected);
            PacketTranslator.InboundResult res = PacketTranslator.translateInbound(wire, src, null);
            assertNotNull(res.canonicalPacket(), src.name());
            // El payload (sin pid) debe llegar identico al nucleo: mapId VarLong + nada mas
            LegacyStream r = LegacyStream.reader(res.canonicalPacket());
            r.readByte(); // pid v113 0x44
            assertEquals(expected, r.readVarLong(), src.name() + " mapId conservado exacto");
            assertEquals(0, r.remaining(), src.name() + " sin bytes extra");
        }
    }

    @Test
    void mapIdZeroIsPreservedNotCorrupted() {
        // mapId=0 (mapa sin curar/mapCount inicial): debe llegar 0 al nucleo, no basura
        byte[] wire = eraRequest(LegacyProtocol.PROTOCOL_81, 0L);
        PacketTranslator.InboundResult res = PacketTranslator.translateInbound(wire, LegacyProtocol.PROTOCOL_81, null);
        LegacyStream r = LegacyStream.reader(res.canonicalPacket());
        r.readByte();
        assertEquals(0L, r.readVarLong(), "mapId 0 conservado");
    }

    @Test
    void largeNegativeMapIdRoundTripsExact() {
        // El mapa en blanco reportado: cualquier corrimiento de bytes cambiaria el mapId y el
        // procesador no encontraria el ItemMap. Valores extremos deben sobrevivir intactos.
        long[] extremes = {Long.MAX_VALUE, Long.MIN_VALUE / 2, -1L, 0xFFFFFFFFL};
        for (long v : extremes) {
            byte[] wire = eraRequest(LegacyProtocol.PROTOCOL_70, v);
            PacketTranslator.InboundResult res = PacketTranslator.translateInbound(wire, LegacyProtocol.PROTOCOL_70, null);
            LegacyStream r = LegacyStream.reader(res.canonicalPacket());
            r.readByte();
            assertEquals(v, r.readVarLong(), "mapId " + v + " conservado exacto");
            assertEquals(0, r.remaining(), "sin bytes extra");
        }
    }
}
