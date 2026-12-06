package org.CreadoresProgram.Craftsmine.protocol;

import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;

import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry.LegacySessionState;

/**
 * Traduccion outbound aislada del SetEntityLinkPacket (v113 0x29) hacia los clientes 41-84
 * (0.14.x y 0.15.x), invocada desde LegacyPipelineHandler antes del despacho general.
 *
 * <p>El cliente 0.14.x/0.15.x SOLO renderiza el montaje de una entidad sobre otra mediante este
 * paquete: Nukkit-Retro (referencia 41-70) monta difundiendo el link a los viewers
 * (EntityVehicle.java:104-118) y MySoft difunde el link generico del montaje a TODOS los
 * viewers &lt;90 (Entity.php:1652-1678 mountEntity -&gt; sendLink). Sin el paquete, el jinete y
 * los observadores de 41-84 ven al jugador de pie aunque el servidor (y los clientes 113)
 * registren la monta: el DATA_FLAG_RIDING (bit 2 de la metadata key 0) ya viaja intacto por
 * translateMetadataToPre90, pero ese flag solo no adjunta al jinete en esa era.</p>
 *
 * <p>El translator general (PacketTranslator.translateSetEntityLinkOutbound) conserva el drop
 * &lt;90 heredado del "0.15 crash fix" de MySoft Boat.php:280 - que en MySoft solo aplica al
 * re-link periodico del bote (Boat.php:203-207, cada 100 ticks) y no al montaje generico -
 * por lo que este rango se intercepta en el pipeline con el mismo patron del comodin 0x6a
 * (LegacyPipelineHandler.write). El rango 90-112 sigue por el despacho general, que ya
 * preserva los bytes de los ids (involucion zigzag identica a AddPlayer/AddEntity).</p>
 *
 * <p>NO VERIFICADO en clientes reales: (a) si el desmonte dejara un "jinete fantasma",
 * Nukkit-Retro quita el link con type=3 (EntityVehicle.java:82) mientras v113 reenvia
 * TYPE_REMOVE=0; (b) para el propio jinete 0.14.x, Nukkit-Retro envia ademas un segundo
 * paquete [vehiculo, 0, type] (EntityVehicle.java:112-118) que este puente no replica
 * (un OutboundResult = un solo paquete legado por paquete v113).</p>
 */
public final class SetEntityLinkOutbound {

    private SetEntityLinkOutbound() {
    }

    public static PacketTranslator.OutboundResult translate(byte[] v113Packet, LegacyProtocol dst, LegacySessionState state) {
        if (v113Packet == null || v113Packet.length < 2 || !dst.isBefore90()) {
            // Rango 90-112 (o payload invalido): despacho general, que ya preserva los ids
            // (null registry es seguro: solo lo usa translatePlayerListOutbound con null-check).
            return PacketTranslator.translateOutbound(v113Packet, dst, false, null, state);
        }
        // IDs por familia (Multiversion-014 legacy/p70 Info.php:71 = 0xaf;
        // legacy/p84 Info.php:73 = 0x24; MySoft PacketsIds81.php = 0x24).
        int legacyId = PacketIdMapper.toLegacy(dst, ProtocolInfo_v113.SET_ENTITY_LINK_PACKET & 0xFF);
        if (legacyId == PacketIdMapper.UNMAPPED) {
            return PacketTranslator.OutboundResult.drop(false);
        }
        // Wire 41-84 exacto (Nukkit-Retro SetEntityLinkPacket.java:24-34 "before 0.16" y
        // Multiversion-014 legacy/p70 + legacy/p84 SetEntityLinkPacket.php:47-52):
        //   from: Long de 64 bits BIG-ENDIAN (Nukkit-Retro Binary.writeLong, Binary.java:435-446;
        //         p70/p84 Binary::writeLong = pack "NN": palabra alta primero)
        //   to:   Long de 64 bits BIG-ENDIAN
        //   type: byte (TYPE_REMOVE=0, TYPE_RIDE=1, TYPE_PASSENGER=2)
        //   SIN byte immediate (no existe antes de PROTOCOL_130: MySoft NetworkBinaryStream.php
        //   putEntityLink:1373-1386; Nukkit-MOT SetEntityLinkPacket.java:35-37 tampoco lo escribe
        //   con protocol < v1_2_0=137).
        // Orden vehiculo -> jinete, los tres referentes coinciden:
        //   - Nukkit-MOT SetEntityLinkPacket.java:30-35 escribe vehicleUniqueId y luego
        //     riderUniqueId (Entity.java:2532-2539 broadcastLinkPacket: pk.vehicleUniqueId=id del
        //     vehiculo, pk.riderUniqueId=id del jinete);
        //   - MySoft Entity.php:1668 $entity->sendLink($entity->getViewers(), $this->getId(),
        //     EntityLink::TYPE_RIDER): from=vehiculo, to=jinete (EntityLink constructor
        //     EntityLink.php:45-52; putEntityLink NetworkBinaryStream.php:1373-1376);
        //   - Nukkit-Retro EntityVehicle.java:107-108 asigna slot1=getId() del VEHICULO
        //     ("//Weird Weird Weird", this=EntityVehicle) y slot2=getId() del JINETE (param entity).
        //
        // Lectura v113: DataPacket.java:157-163 (protocol < v1_2_0=137) escribe AMBOS ids con
        // putEntityUniqueId -> putUnsignedVarInt SIN zigzag. Leerlos con readEntityUniqueId
        // (VarLong zigzag) corromperia el valor (p.ej. eid 100 -> 50), el mismo bug ya corregido
        // en PacketTranslator.translateSetEntityDataOutbound y translateRemoveEntityOutbound.
        LegacyStream in = LegacyStream.reader(v113Packet, 1, v113Packet.length - 1);
        long from = in.readUnsignedVarLong();
        long to = in.readUnsignedVarLong();
        int type = in.readByte();
        trackRidingVehicle(state, from, to, type);
        LegacyStream out = LegacyStream.writer(24);
        out.writeByte(legacyId & 0xFF);
        // writeEntityUniqueId(<90) = writeLongBE (LegacyStream.java:448-454). toLegacy014EntityId
        // remapea el eid del JUGADOR LOCAL en 0.14.x: StartGame escribe ese eid zigzagueado y el
        // cliente solo reconoce ese valor (PacketTranslator.java:384-395); para el resto (otros
        // players via AddPlayer raw, mobs, vehiculos) es identidad, igual que en los demas packets.
        out.writeEntityUniqueId(dst, PacketTranslator.toLegacy014EntityId(dst, from, state));
        out.writeEntityUniqueId(dst, PacketTranslator.toLegacy014EntityId(dst, to, state));
        out.writeByte(type);
        return PacketTranslator.OutboundResult.forward(out.toByteArray());
    }

    /**
     * Aprende del link saliente el eid canonico v113 del vehiculo montado por ESTE jugador, para que
     * el pipeline inbound pueda derivar el movimiento del barco desde el propio MovePlayerPacket del
     * jinete 41-84 (mecanica Nukkit-Retro Player.java:2061-2067: el servidor 0.14 funcional mueve
     * el vehiculo montado desde el MovePlayerPacket del jinete sin atender al eid del paquete).
     *
     * Orden del wire v113 (SetEntityLinkPacket.encode:32-33 + Entity.broadcastLinkPacket
     * Entity.java:2532-2539): from = vehicleUniqueId (vehiculo), to = riderUniqueId (jinete),
     * ambos unsigned varint sin zigzag (DataPacket.getEntityUniqueId protocol &lt; v1_2_0). Tipos
     * (SetEntityLinkPacket.java:10-12): TYPE_REMOVE=0, TYPE_RIDE=1, TYPE_PASSENGER=2. El link se
     * difunde a TODOS los viewers, por lo que solo se aprende cuando el jinete del link es el
     * jugador de esta sesion (to == playerEntityId, fijado por translateStartGameOutbound:1499).
     *
     * Solo TYPE_RIDE (asiento de control) se rastrea: el pasajero (asiento 2, TYPE_PASSENGER) no
     * controla el vehiculo y el nucleo lo rechazaria en EntityBoat.isControlling
     * (EntityBoat.java:370-372: passengers.indexOf(entity) == 0). El desmonte (TYPE_REMOVE) limpia
     * el rastro solo si el jinete que desmonta es este jugador y el vehiculo coincide.
     */
    private static void trackRidingVehicle(LegacySessionState state, long from, long to, int type) {
        if (state == null || from <= 0L) {
            return;
        }
        long playerEid = state.getPlayerEntityId();
        if (playerEid <= 0L) {
            return;
        }
        if (type == cn.nukkit.network.protocol.SetEntityLinkPacket.TYPE_RIDE && to == playerEid) {
            state.setVehicleEntityId(from);
        } else if (type == cn.nukkit.network.protocol.SetEntityLinkPacket.TYPE_REMOVE
                && to == playerEid && state.getVehicleEntityId() == from) {
            state.setVehicleEntityId(-1L);
        }
    }
}
