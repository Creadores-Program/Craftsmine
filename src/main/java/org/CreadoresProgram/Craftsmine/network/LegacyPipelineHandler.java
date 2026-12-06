package org.CreadoresProgram.Craftsmine.network;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;

import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;

import org.CreadoresProgram.Craftsmine.config.CraftsmineConfig;
import org.CreadoresProgram.Craftsmine.logging.CraftsmineLogger;
import org.CreadoresProgram.Craftsmine.logging.CraftsmineLogger.Category;
import org.CreadoresProgram.Craftsmine.metrics.PerformanceMetrics;
import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry.LegacySessionState;
import org.CreadoresProgram.Craftsmine.protocol.BatchCodec;
import org.CreadoresProgram.Craftsmine.protocol.LegacyContentMapper;
import org.CreadoresProgram.Craftsmine.protocol.PacketIdMapper;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;
import org.CreadoresProgram.Craftsmine.protocol.LegacyStream;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator.InboundResult;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator.LoginSniffResult;
import org.CreadoresProgram.Craftsmine.protocol.PacketTranslator.OutboundResult;
import org.CreadoresProgram.Craftsmine.protocol.SetEntityLinkOutbound;
import org.cloudburstmc.netty.channel.raknet.RakChildChannel;
import org.cloudburstmc.netty.channel.raknet.packet.RakMessage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Handler Netty bidireccional inyectado antes de "nukkit-handler" en RakChildChannel.
 * Traduce en tiempo real paquetes legados (protocolos 80-112) <-> protocolo canonico 113 de Nukkit-MOT
 * y se auto-desacopla para clientes modernos (>= 113) con sobrecarga cero.
 */
public final class LegacyPipelineHandler extends ChannelDuplexHandler {

    public static final String HANDLER_NAME = "craftsmine-bridge";

    /** PID del PlayStatusPacket en 0.14.x (protocolos 41-70, familia V0_14; PacketIdMapper.initV014). */
    public static final int PLAY_STATUS_PID_014 = 0x90;

    private final SessionProtocolRegistry registry;
    private final CraftsmineConfig config;
    private final CraftsmineLogger logger;
    private final PerformanceMetrics metrics;
    private final int rakNetVersion;

    public LegacyPipelineHandler(
            SessionProtocolRegistry registry,
            CraftsmineConfig config,
            CraftsmineLogger logger,
            PerformanceMetrics metrics,
            int rakNetVersion
    ) {
        this.registry = registry;
        this.config = config;
        this.logger = logger;
        this.metrics = metrics;
        this.rakNetVersion = rakNetVersion;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (!(msg instanceof RakMessage rakMsg)) {
            ctx.fireChannelRead(msg);
            return;
        }

        ByteBuf content = rakMsg.content();
        if (content == null || !content.isReadable()) {
            ctx.fireChannelRead(msg);
            return;
        }

        LegacySessionState state = registry.getByChannel(ctx.channel().id());
        if (state != null && state.isModernDetached()) {
            ctx.fireChannelRead(msg);
            return;
        }

        int readerIdx = content.readerIndex();
        int firstByte = content.getUnsignedByte(readerIdx);
        if (firstByte != 0xfe && firstByte != 0x8e) {
            ctx.fireChannelRead(msg);
            return;
        }

        byte[] body = new byte[content.readableBytes() - 1];
        content.getBytes(readerIdx + 1, body);
        if (body.length == 0) {
            if (state != null || rakNetVersion <= 7) {
                ReferenceCountUtil.release(rakMsg);
                return;
            }
            ctx.fireChannelRead(msg);
            return;
        }

        long startNanos = System.nanoTime();
        try {
            if (state == null) {
                List<byte[]> subPackets = BatchCodec.decodeRakNetBatchBody(
                        body, rakNetVersion, null, config.getMaxBatchBytes()
                );
                if (subPackets == null || subPackets.isEmpty()) {
                    if (rakNetVersion <= 7) {
                        logger.warn(
                                Category.PACKET,
                                "Paquete pre-login RakNet v" + rakNetVersion + " no reconocido de "
                                        + ctx.channel().remoteAddress() + " hex=" + hexPreview(body, 24)
                        );
                        ReferenceCountUtil.release(rakMsg);
                        return;
                    }
                    ctx.fireChannelRead(msg);
                    return;
                }

                boolean foundLegacyLogin = false;
                boolean foundModernLogin = false;
                List<byte[]> normalizedSubs = new ArrayList<>(subPackets.size());

                for (byte[] sub : subPackets) {
                    if (sub.length > 0 && ((sub[0] & 0xFF) == 0x01 || (sub[0] & 0xFF) == 0x8f)) {
                        LoginSniffResult sniff = PacketTranslator.tryNormalizeLogin(
                                sub, config.getMinProtocol(), config.getMaxProtocol()
                        );
                        if (sniff != null) {
                            foundLegacyLogin = true;
                            state = registry.registerOrUpdate(
                                    ctx.channel().id(),
                                    ctx.channel().remoteAddress(),
                                    sniff.rawProtocol(),
                                    sniff.username()
                            );
                            metrics.onLegacySessionOpened();
                            LegacyProtocol lp = state.getProtocol();
                            logger.info(
                                    Category.NEGOTIATION,
                                    String.format(
                                            "Handshake legado detectado: jugador=%s ip=%s proto=%d (%s, RakNet v%d) -> normalizado a v113",
                                            state.getUsername(),
                                            state.getRemoteAddress(),
                                            sniff.rawProtocol(),
                                            lp.getMcVersion(),
                                            lp.getRakNetVersion()
                                    )
                            );
                            normalizedSubs.add(sniff.canonicalV113LoginPacket());
                            continue;
                        } else {
                            foundModernLogin = true;
                        }
                    }
                    normalizedSubs.add(sub);
                }

                if (!foundLegacyLogin) {
                    if (foundModernLogin) {
                        metrics.onModernBypassed();
                        logger.debug(
                                Category.NEGOTIATION,
                                "Cliente moderno (>= 113) detectado en " + ctx.channel().remoteAddress()
                                        + "; detach=" + config.isDetachModernClients()
                        );
                        if (config.isDetachModernClients() && ctx.pipeline().get(HANDLER_NAME) != null) {
                            ctx.pipeline().remove(this);
                        }
                    } else if (rakNetVersion <= 7) {
                        logger.warn(
                                Category.NEGOTIATION,
                                "Lote pre-login sin LoginPacket valido en RakNet v" + rakNetVersion
                                        + " de " + ctx.channel().remoteAddress() + " hex=" + hexPreview(body, 24)
                        );
                        ReferenceCountUtil.release(rakMsg);
                        return;
                    }
                    ctx.fireChannelRead(msg);
                    return;
                }

                // Traducir cualquier sub-paquete adicional en el mismo batch del login
                List<byte[]> canonicalSubs = new ArrayList<>(normalizedSubs.size());
                for (byte[] sub : normalizedSubs) {
                    if (sub.length > 0 && (sub[0] & 0xFF) == 0x01) {
                        canonicalSubs.add(sub);
                    } else if (sub.length > 0) {
                        try {
                            InboundResult res = PacketTranslator.translateInbound(sub, state.getProtocol(), state);
                            if (!res.suppress() && res.canonicalPacket() != null) {
                                canonicalSubs.add(res.canonicalPacket());
                            }
                        } catch (RuntimeException subEx) {
                            metrics.recordDroppedPacket();
                            logger.warn(
                                    Category.PACKET,
                                    String.format("Error traduciendo sub-paquete en lote de login (%s, pid=0x%02x, hex=%s): %s",
                                            state.getUsername(), sub[0] & 0xFF, hexPreview(sub, 24), subEx.getMessage())
                            );
                        }
                    }
                }

                if (canonicalSubs.isEmpty()) {
                    ReferenceCountUtil.release(rakMsg);
                    return;
                }
                forwardCanonicalInbound(ctx, rakMsg, canonicalSubs, System.nanoTime() - startNanos);
                return;
            }

            // Sesion legada ya identificada
            LegacyProtocol sourceProto = state.getProtocol();
            List<byte[]> rawSubs = BatchCodec.decodeRakNetBatchBody(
                    body, rakNetVersion, sourceProto, config.getMaxBatchBytes()
            );
            if (rawSubs == null || rawSubs.isEmpty()) {
                ReferenceCountUtil.release(rakMsg);
                return;
            }
            List<byte[]> canonicalSubs = new ArrayList<>(rawSubs.size());

            for (byte[] rawSub : rawSubs) {
                if (rawSub == null || rawSub.length == 0) {
                    continue;
                }
                int legacyPid = rawSub[0] & 0xFF;
                try {
                    // 41-84 (jinete montado): el cliente 0.14/0.15 es autoridad del vehiculo y reporta
                    // el movimiento del BARCO en el propio MovePlayerPacket usando el eid de la entidad
                    // montada (el servidor 0.14 funcional lo consume asi: Nukkit-Retro Player.java:2063-2065,
                    // riding.setPositionAndRotation; el MoveEntityPacket de esa era nunca lo envia el
                    // cliente: VeoZax legacy/p70 y p84 MoveEntityPacket.decode() vacio).
                    // El nucleo canonico 113 NO mueve vehiculos desde MovePlayerPacket (Player.java:4847-4899
                    // ignora el eid y mueve al PROPIO jinete) y Entity.entityBaseTick (Entity.java:2201
                    // updatePassengers -> updatePassengerPosition Entity.java:2556-2558) re-asienta al
                    // jinete en el asiento del barco cada tick: sin conversion, el barco queda clavado
                    // en su posicion y arrastra de vuelta al jinete aunque el cliente lo vea avanzar.
                    // Intercepto simetrico a los interceptos outbound 0x6a (encantamientos) y 0x29
                    // (SetEntityLink): se convierte a MoveEntityAbsolutePacket canonico v113 (0x12), la
                    // ruta de vehiculos del nucleo (MoveEntityAbsoluteProcessor.java:24-34, soportado
                    // v113 <= proto < 1.20.60, registrado via Network.java:77 y despachado en
                    // Player.java:4700-4703 -> EntityBoat.onInput EntityBoat.java:481-483).
                    InboundResult translated;
                    if (isLegacyVehicleMovePlayerInbound(rawSub, sourceProto, state)) {
                        translated = new InboundResult(buildLegacyVehicleMoveAbsoluteInbound(rawSub, sourceProto), false);
                    } else {
                        translated = PacketTranslator.translateInbound(rawSub, sourceProto, state);
                    }
                    if (translated.suppress() || translated.canonicalPacket() == null) {
                        metrics.recordDroppedPacket();
                        if (!config.isSuppressUnknownPackets()) {
                            logger.warn(Category.DROP, "Paquete entrante sin mapeo (" + state.getUsername() + "): proto="
                                    + sourceProto.getProtocol() + " pid=0x" + Integer.toHexString(legacyPid));
                        } else {
                            logger.debug(Category.DROP, "Sub-paquete entrante omitido (" + state.getUsername() + "): proto="
                                    + sourceProto.getProtocol() + " pid=0x" + Integer.toHexString(legacyPid));
                        }
                    } else {
                        int v113Pid = translated.canonicalPacket()[0] & 0xFF;
                        logger.debug(
                                Category.PACKET,
                                String.format("IN [%s | p%d] 0x%02x -> v113 0x%02x (%d bytes)",
                                        state.getUsername(), sourceProto.getProtocol(), legacyPid, v113Pid,
                                        translated.canonicalPacket().length)
                        );
                        canonicalSubs.add(translated.canonicalPacket());
                    }
                } catch (RuntimeException subEx) {
                    metrics.recordDroppedPacket();
                    logger.warn(
                            Category.PACKET,
                            String.format("Error traduciendo sub-paquete entrante [%s | p%d] pid=0x%02x hex=%s: %s",
                                    state.getUsername(), sourceProto.getProtocol(), legacyPid,
                                    hexPreview(rawSub, 24), subEx.getMessage())
                    );
                }
            }

            if (canonicalSubs.isEmpty()) {
                ReferenceCountUtil.release(rakMsg);
                return;
            }

            forwardCanonicalInbound(ctx, rakMsg, canonicalSubs, System.nanoTime() - startNanos);
        } catch (Throwable ex) {
            logger.warn(
                    Category.PACKET,
                    "Error traduciendo lote entrante ("
                            + (state != null ? state.getUsername() : ctx.channel().remoteAddress())
                            + ", rak=" + rakNetVersion
                            + ", hex=" + hexPreview(body, 24)
                            + "): " + ex.getClass().getSimpleName() + ": " + ex.getMessage()
            );
            if (state != null || rakNetVersion <= 7) {
                ReferenceCountUtil.release(rakMsg);
                return;
            }
            ctx.fireChannelRead(msg);
        }
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        if (!(msg instanceof ByteBuf buf)) {
            ctx.write(msg, promise);
            return;
        }

        LegacySessionState state = registry.getByChannel(ctx.channel().id());
        if (state == null || state.isModernDetached() || !buf.isReadable()) {
            ctx.write(msg, promise);
            return;
        }

        int readerIdx = buf.readerIndex();
        if (buf.getUnsignedByte(readerIdx) != 0xfe || buf.readableBytes() <= 1) {
            ctx.write(msg, promise);
            return;
        }

        long startNanos = System.nanoTime();
        byte[] compressedV113 = new byte[buf.readableBytes() - 1];
        buf.getBytes(readerIdx + 1, compressedV113);

        try {
            byte[] rawV113 = BatchCodec.inflateZlibOrRaw(
                    compressedV113, 0, compressedV113.length, config.getMaxBatchBytes()
            );
            List<byte[]> v113Subs = BatchCodec.unpackSubPackets(rawV113, false);
            List<byte[]> legacySubs = new ArrayList<>(v113Subs.size());
            LegacyProtocol targetProto = state.getProtocol();
            boolean needSyntheticRpComplete = false;

            for (byte[] v113Sub : v113Subs) {
                if (v113Sub.length == 0) {
                    continue;
                }
                int v113Pid = v113Sub[0] & 0xFF;
                try {
                    // 0x6a es el comodin del pool 113 (Nukkit-MOT DataPacket.java:58-68): en la mesa de
                    // encantamientos lleva el PlayerEnchantOptionsPacket con las opciones que el cliente
                    // 0.14.x-0.15.x (41-84, misma UI de era) debe recibir como entrada ENTRY_ENCHANT_LIST=4
                    // del CraftingDataPacket (Nukkit-Retro EnchantInventory.java:178 sendEnchantmentList sin
                    // condicion de protocolo para su rango 0.12-1.1.7). En 90-112 el cliente calcula las
                    // opciones localmente (UI moderna) y el metodo las suprime como antes (id no mapeado).
                    //
                    // 0x29 (SetEntityLinkPacket) en 41-84: translateOutbound lo suprime (<90) por el
                    // "0.15 crash fix" de MySoft Boat.php:280, pero ese guard en MySoft solo cubre el
                    // re-link periodico del bote (Boat.php:203-207); el montaje generico difunde el link
                    // a TODOS los viewers <90 (MySoft Entity.php:1668 mountEntity -> sendLink) y
                    // Nukkit-Retro monta igual (EntityVehicle.java:104-118). Sin el paquete, 41-84 nunca
                    // renderiza el montaje (el DATA_FLAG_RIDING bit 2 ya viaja en la metadata key 0, pero
                    // solo no adjunta al jinete en esa era). Mismo patron de intercepcion que el 0x6a,
                    // dejando intacto el despacho general de 90-112 (ids byte-preservados).
                    OutboundResult translated;
                    if (v113Pid == 0x6a) {
                        translated = LegacyContentMapper.translateEnchantOptionsOutbound(v113Sub, targetProto);
                    } else if (v113Pid == 0x29 && targetProto.isBefore90()) {
                        translated = SetEntityLinkOutbound.translate(v113Sub, targetProto, state);
                    } else {
                        translated = PacketTranslator.translateOutbound(
                                v113Sub, targetProto, config.isAutoBypassResourcePacks015(), registry, state
                        );
                    }

                    if (translated.synthesizeResourceComplete() && !state.isBypassedResourcePacks()) {
                        state.setBypassedResourcePacks(true);
                        needSyntheticRpComplete = true;
                        logger.info(
                                Category.NEGOTIATION,
                                "Bypass de ResourcePacks aplicado automaticamente para 0.15.x (" + state.getUsername() + ")"
                        );
                    }

                    if (translated.suppress() || translated.legacyPacket() == null) {
                        metrics.recordDroppedPacket();
                        logger.debug(
                                Category.DROP,
                                String.format("OUT omitido [%s | p%d] v113 pid=0x%02x",
                                        state.getUsername(), targetProto.getProtocol(), v113Pid)
                        );
                    } else {
                        if (v113Pid == 0x3a) {
                            metrics.recordChunkConverted();
                            logger.debug(
                                    Category.CHUNK,
                                    String.format("Chunk convertido [%s | p%d] v113=%dB -> legacy=%dB",
                                            state.getUsername(), targetProto.getProtocol(),
                                            v113Sub.length, translated.legacyPacket().length)
                            );
                        } else {
                            int legacyPid = translated.legacyPacket()[0] & 0xFF;
                            logger.debug(
                                    Category.PACKET,
                                    String.format("OUT [%s | p%d] v113 0x%02x -> 0x%02x (%d bytes)",
                                            state.getUsername(), targetProto.getProtocol(), v113Pid, legacyPid,
                                            translated.legacyPacket().length)
                            );
                        }
                        byte[] legacyPacketBytes = translated.legacyPacket();
                        // 0.14.x (<80): la era envia las entradas de horno del CraftingDataPacket (0xBA)
                        // AL FINAL (Multiversion-014 CraftingDataBuildTask#onRun, Nukkit-Retro
                        // CraftingManager#rebuildPacket); el nucleo v113 las antepone y ese orden no debe
                        // llegar intacto a un cliente 0.14. El reorden conserva el tamano del paquete.
                        if (targetProto.isBefore80() && (legacyPacketBytes[0] & 0xFF) == 0xBA) {
                            legacyPacketBytes = LegacyStream.reorderCraftingDataFurnaceLast014(legacyPacketBytes);
                        }
                        legacySubs.add(legacyPacketBytes);
                    }
                } catch (RuntimeException subEx) {
                    metrics.recordDroppedPacket();
                    logger.warn(
                            Category.PACKET,
                            String.format("Error traduciendo sub-paquete saliente [%s | p%d] v113 pid=0x%02x: %s",
                                    state.getUsername(), targetProto.getProtocol(), v113Pid, subEx.getMessage())
                    );
                }
            }

            if (needSyntheticRpComplete) {
                scheduleSyntheticResourcePackComplete(ctx);
            }

            if (legacySubs.isEmpty()) {
                ReferenceCountUtil.release(buf);
                promise.trySuccess();
                return;
            }

            // 0.14.x (41-70): el cliente ignora un PlayStatusPacket (0x90) agrupado dentro de un
            // 0x92 (BatchPacket) comprimido y se queda atascado en "Localizando servidor", pero
            // crashea si el resto del lote (chunks y demas) viaja sin comprimir. El 0x90 sale
            // primero y crudo como frame RakNet propio (0x8e + sub-paquete) y el resto se envia
            // inmediatamente despues en su 0x92 comprimido normal. No afecta a 80-112.
            if (targetProto.isBefore80() && legacySubs.size() > 1) {
                int playStatusIdx = indexOfPlayStatus014(legacySubs);
                if (playStatusIdx >= 0) {
                    boolean needsWrapper = targetProto.getProtocol() >= 45; // wrapper 0x8e desde 0.14.0 (45)
                    byte[] playStatus = legacySubs.get(playStatusIdx);
                    List<byte[]> restSubs = restWithoutPlayStatus(legacySubs, playStatusIdx);

                    // Frame 1: PlayStatusPacket (0x90) directo, sin 0x92 ni zlib
                    ByteBuf playStatusBuf = ctx.alloc().buffer((needsWrapper ? 1 : 0) + playStatus.length);
                    if (needsWrapper) {
                        playStatusBuf.writeByte(0x8e);
                    }
                    playStatusBuf.writeBytes(playStatus);

                    // Frame 2: resto del lote comprimido en 0x92 (BatchPacket)
                    byte[] restBody = BatchCodec.encodeRakNetBatchBody(
                            targetProto, restSubs, config.getCompressionLevel()
                    );
                    ByteBuf restBuf = ctx.alloc().buffer((needsWrapper ? 1 : 0) + restBody.length);
                    if (needsWrapper) {
                        restBuf.writeByte(0x8e);
                    }
                    restBuf.writeBytes(restBody);

                    // El promise original tambien refleja el fallo del frame del 0x90
                    ChannelPromise playStatusPromise = ctx.newPromise();
                    playStatusPromise.addListener((ChannelFutureListener) future -> {
                        if (!future.isSuccess()) {
                            promise.tryFailure(future.cause());
                        }
                    });

                    metrics.recordOutboundTranslated(System.nanoTime() - startNanos);
                    ReferenceCountUtil.release(buf);
                    ctx.write(playStatusBuf, playStatusPromise);
                    ctx.write(restBuf, promise);
                    return;
                }
            }

            byte[] legacyBatchBody = BatchCodec.encodeRakNetBatchBody(
                    targetProto, legacySubs, config.getCompressionLevel()
            );
            ByteBuf outBuf = ctx.alloc().buffer(1 + legacyBatchBody.length);
            if (targetProto.isBefore80()) {
                if (targetProto.getProtocol() >= 45) {
                    outBuf.writeByte(0x8e);
                }
            }else{
                outBuf.writeByte(0xfe);
            }
            outBuf.writeBytes(legacyBatchBody);

            metrics.recordOutboundTranslated(System.nanoTime() - startNanos);
            ReferenceCountUtil.release(buf);
            ctx.write(outBuf, promise);
        } catch (Throwable ex) {
            logger.warn(
                    Category.PACKET,
                    "Error traduciendo lote saliente (" + state.getUsername() + ", hex="
                            + hexPreview(compressedV113, 24) + "): "
                            + ex.getClass().getSimpleName() + ": " + ex.getMessage()
            );
            ReferenceCountUtil.release(buf);
            promise.tryFailure(ex);
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        LegacySessionState removed = registry.removeByChannel(ctx.channel().id());
        if (removed != null) {
            metrics.onLegacySessionClosed();
            logger.info(
                    Category.CONNECTION,
                    String.format("Sesion legada cerrada: %s (%s, proto=%d)",
                            removed.getUsername(), removed.getRemoteAddress(), removed.getRawProtocol())
            );
        }
        ctx.fireChannelInactive();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        LegacySessionState state = registry.getByChannel(ctx.channel().id());
        if (state != null) {
            logger.warn(
                    Category.CONNECTION,
                    String.format("Excepcion en pipeline (%s, proto=%d): %s: %s",
                            state.getUsername(), state.getRawProtocol(),
                            cause.getClass().getSimpleName(), cause.getMessage())
            );
        }
        ctx.fireExceptionCaught(cause);
    }

    /**
     * 41-84: detecta el MovePlayerPacket entrante que trae el movimiento del VEHICULO (barco)
     * reportado por el cliente montado, es decir, cuyo campo eid NO es el eid del propio jugador.
     *
     * Condiciones (espejo exacto del preprocesado de translateInbound y de la alineacion de eid de
     * translateMovePlayerInbound014Result en PacketTranslator):
     *   - Solo protocolos < 90 (41-84): en esa era el cliente no envia MoveEntityPacket
     *     (VeoZax legacy/p70 y p84 MoveEntityPacket.decode() vacio) y el montado reporta el vehiculo
     *     por MovePlayerPacket (Nukkit-Retro Player.java:2063-2065). 90-112 sin cambios (NO VERIFICADO).
     *   - Wrapper 0x8e de 0.14.x consumido igual que en translateInbound (Network.java:218-227 de
     *     Nukkit-Retro): legacyPid = rawSub[1] y payload desde offset 2; en 0.15 sin wrapper,
     *     legacyPid = rawSub[0] y payload desde offset 1.
     *   - El pid mapea a MovePlayerPacket canonico (0x13) via PacketIdMapper.toV113.
     *   - El eid inicial (long BE en 41-84: LegacyStream.readEntityRuntimeId -> readLongBE para
     *     ambas familias) es positivo, distinto del eid del jugador y, en 0.14, distinto del eid
     *     zigzag de alineacion con StartGamePacket y dentro de 32 bits (mismas reglas que
     *     translateMovePlayerInbound014Result: eid == localWireEid || eid == 0 || eid < 0 ||
     *     eid > 0xFFFFFFFF se trata como self-move).
     *
     * El nucleo re-valida todo en MoveEntityAbsoluteProcessor (player.riding.getId() == pk.eid &&
     * riding.isControlling(jinete)), por lo que un cliente sin montura que fingiera el eid de un
     * barco no provoca ningun efecto.
     *
     * @return true si el sub-paquete es un movimiento de vehiculo que debe convertirse a
     *         MoveEntityAbsolute canonico; false si es un self-move (o ilegible) y debe seguir por
     *         PacketTranslator.translateInbound sin cambios.
     */
    public static boolean isLegacyVehicleMovePlayerInbound(byte[] rawSub, LegacyProtocol source, LegacySessionState state) {
        if (rawSub == null || rawSub.length < 2 || source == null
                || source.getProtocol() >= 90
                || state == null || state.getPlayerEntityId() <= 0L) {
            return false;
        }
        try {
            int pidOffset = 1;
            if (source.isBefore80() && (rawSub[0] & 0xFF) == 0x8e && rawSub.length >= 2) {
                pidOffset = 2;
            }
            if (rawSub.length < pidOffset) {
                return false;
            }
            int legacyId = rawSub[pidOffset - 1] & 0xFF;
            int v113Id = PacketIdMapper.toV113(source, legacyId);
            if ((v113Id & 0xFF) != (ProtocolInfo_v113.MOVE_PLAYER_PACKET & 0xFF)) {
                return false;
            }
            LegacyStream in = LegacyStream.reader(rawSub, pidOffset, rawSub.length - pidOffset);
            long eid = in.readEntityRuntimeId(source); // 41-84: long BE en ambas familias
            long playerEid = state.getPlayerEntityId();
            if (eid <= 0L || eid == playerEid) {
                return false;
            }
            if (source.isBefore80()) {
                long localWireEid = (playerEid >>> 1) ^ -(playerEid & 1L);
                if (eid == localWireEid || eid > 0xFFFFFFFFL) {
                    return false; // self-move o basura: mismas reglas de alineacion 0.14
                }
            }
            return true;
        } catch (RuntimeException truncatedOrGarbage) {
            return false;
        }
    }

    /**
     * Convierte el MovePlayerPacket vehicular de 41-84 (eid = eid del barco montado) en un
     * MoveEntityAbsolutePacket canonico v113 (0x12 = ProtocolInfo_v113.MOVE_ENTITY_PACKET).
     *
     * Ruta canonica del nucleo que lo consume (verificada en Nukkit-MOT):
     *   - MoveEntityAbsoluteProcessor.handle (MoveEntityAbsoluteProcessor.java:24-34; soportado
     *     para protocol >= v1_1_0 y < v1_20_60 segun isSupported, registrado via Network.java:77
     *     DataPacketManager.registerDefaultProcessors y despachado en Player.java:4700-4703)
     *     exige player.riding.getId() == pk.eid && riding.isControlling(jinete) y llama a
     *     EntityBoat.onInput(pk.x, pk.y, pk.z, pk.headYaw) (EntityBoat.java:481-483), que hace
     *     setPositionAndRotation(x, y - getBaseOffset(), z, headYaw % 360, 0), con
     *     getBaseOffset() = 0.375 (EntityBoat.java:109-111).
     *
     * Conversion de coordenadas (verificada contra Nukkit-Retro, servidor 0.14 funcional):
     *   - Nukkit-Retro Player.java:2064: riding.setPositionAndRotation(x, y - 1, z,
     *     (headYaw + 90) % 360, 0) -> el wire 41-84 trae y = barco.y + 1 y boatYaw = headYaw + 90.
     *   - El canonico v113 espera y = barco.y + baseOffset (Entity.broadcastMovement,
     *     Entity.java:2389: pk.y = this.y + this.getBaseOffset()) -> y' = (y_wire - 1) + 0.375.
     *   - 0.15 (80-84) comparte la estructura exacta del MovePlayerPacket con 0.14 (VeoZax
     *     legacy/p70 y legacy/p84 MovePlayerPacket: eid long BE, xyz/yaw/bodyYaw/pitch float BE,
     *     mode, onGround), por lo que se aplica el mismo mapeo; convencion de y/yaw del cliente
     *     0.15 real NO VERIFICADA en vivo hasta la prueba con cliente.
     *
     * La difusion a los demas visores ya existe y no se toca: Entity.broadcastMovement
     * (Entity.java:2383-2400) emite MoveEntityAbsolute y PacketTranslator.translateMoveEntityOutbound
     * (PacketTranslator.java:1830-1871) ya lo traduce a 0x9C (0.14, yaw en grados float BE) y
     * 0x0F (0.15, bytes de rotacion).
     *
     * Estructura del paquete canonico emitido (decode v113 de MoveEntityAbsolutePacket.java:45-58,
     * rama protocol < v1_2_0): pid 0x12 + eid (unsigned varint/varlong, mismo encoding que ya usa
     * el puente para v113) + x/y/z float LE + pitch/yaw/headYaw como bytes de rotacion
     * (BinaryStream.java:2473-2475: (byte) (rotacion / (360d / 256d))) + flags byte
     * (FLAG_GROUND = 0x01, FLAG_TELEPORT = 0).
     *
     * @return paquete canonico completo (pid + payload) listo para forwardCanonicalInbound.
     */
    public static byte[] buildLegacyVehicleMoveAbsoluteInbound(byte[] rawSub, LegacyProtocol source) {
        int pidOffset = 1;
        if (source.isBefore80() && (rawSub[0] & 0xFF) == 0x8e && rawSub.length >= 2) {
            pidOffset = 2;
        }
        LegacyStream in = LegacyStream.reader(rawSub, pidOffset, rawSub.length - pidOffset);
        long vehicleEid = in.readEntityRuntimeId(source); // 41-84: long BE
        float[] pos = in.readVector3(source); // < 90: float BE
        // Estructura 41-84 (VeoZax legacy/p70 y p84 MovePlayerPacket): xyz, yaw, bodyYaw(=headYaw),
        // pitch en float BE; luego mode y onGround.
        in.readFloatBE(); // yaw del paquete: el barco usa headYaw + 90 (Nukkit-Retro)
        float headYaw = in.readFloatBE();
        in.readFloatBE(); // pitch del jinete: no aplica al barco
        boolean onGround = false;
        if (in.remaining() > 0) {
            in.readByte(); // mode (MODE_NORMAL en movimiento de vehiculo)
            if (in.remaining() > 0) {
                onGround = in.readBoolean();
            }
        }

        float boatYaw = (headYaw + 90f) % 360f;
        if (boatYaw < 0f) {
            boatYaw += 360f;
        }
        float boatY = pos[1] - 0.625f; // (y_wire - 1.0 [mapeo Nukkit-Retro]) + 0.375 [baseOffset canonico]

        LegacyStream out = LegacyStream.writer(24);
        out.writeByte(ProtocolInfo_v113.MOVE_ENTITY_PACKET); // 0x12 canonico
        out.writeEntityRuntimeId(LegacyProtocol.PROTOCOL_113, vehicleEid);
        out.writeVector3(LegacyProtocol.PROTOCOL_113, pos[0], boatY, pos[2]);
        out.writeByte((int) (0d / (360d / 256d))); // pitch del barco = 0
        out.writeByte((int) (boatYaw / (360d / 256d))); // yaw
        out.writeByte((int) (boatYaw / (360d / 256d))); // headYaw = yaw del barco (onInput)
        out.writeByte(onGround ? 0x01 : 0x00); // FLAG_GROUND; FLAG_TELEPORT = 0
        return out.toByteArray();
    }

    private void forwardCanonicalInbound(
            ChannelHandlerContext ctx,
            RakMessage originalMsg,
            List<byte[]> canonicalSubs,
            long elapsedNanos
    ) {
        byte[] canonicalBody = BatchCodec.encodeCanonicalV113Body(canonicalSubs, config.getCompressionLevel());
        ByteBuf canonicalBuf = ctx.alloc().buffer(1 + canonicalBody.length);
        canonicalBuf.writeByte(0xfe);
        canonicalBuf.writeBytes(canonicalBody);
        RakMessage forwardMsg = originalMsg.replace(canonicalBuf);
        metrics.recordInboundTranslated(elapsedNanos);
        ReferenceCountUtil.release(originalMsg);
        ctx.fireChannelRead(forwardMsg);
    }

    private void scheduleSyntheticResourcePackComplete(ChannelHandlerContext ctx) {
        ctx.channel().eventLoop().execute(() -> {
            ChannelHandlerContext bridgeCtx = ctx.pipeline().context(HANDLER_NAME);
            if (bridgeCtx == null || !ctx.channel().isActive()) {
                return;
            }
            byte[] syntheticPk = PacketTranslator.buildSyntheticResourcePackCompleteV113();
            byte[] body = BatchCodec.encodeCanonicalV113Body(
                    Collections.singletonList(syntheticPk), config.getCompressionLevel()
            );
            ByteBuf buf = ctx.alloc().buffer(1 + body.length);
            buf.writeByte(0xfe);
            buf.writeBytes(body);
            bridgeCtx.fireChannelRead(new RakMessage(buf));
        });
    }

    /**
     * Localiza el primer PlayStatusPacket (0x90) de un lote saliente 0.14.x (< 80).
     *
     * @return indice del primer 0x90 en la lista, o -1 si el lote no contiene ninguno.
     */
    public static int indexOfPlayStatus014(List<byte[]> subPackets) {
        for (int i = 0; i < subPackets.size(); i++) {
            byte[] pk = subPackets.get(i);
            if (pk != null && pk.length > 0 && (pk[0] & 0xFF) == PLAY_STATUS_PID_014) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Resto de sub-paquetes tras extraer el PlayStatusPacket (0x90) para enviarlo por separado.
     * No clona el lote cuando el 0x90 va primero (subList es una vista de solo lectura).
     */
    public static List<byte[]> restWithoutPlayStatus(List<byte[]> subPackets, int playStatusIdx) {
        if (playStatusIdx == 0) {
            return subPackets.subList(1, subPackets.size());
        }
        List<byte[]> rest = new ArrayList<>(subPackets.size() - 1);
        for (int i = 0; i < subPackets.size(); i++) {
            if (i != playStatusIdx) {
                rest.add(subPackets.get(i));
            }
        }
        return rest;
    }

    private static String hexPreview(byte[] data, int maxLen) {
        if (data == null || data.length == 0) {
            return "<empty>";
        }
        int n = Math.min(data.length, maxLen);
        StringBuilder sb = new StringBuilder(n * 2 + 8);
        for (int i = 0; i < n; i++) {
            sb.append(String.format("%02x", data[i] & 0xFF));
        }
        if (data.length > n) {
            sb.append("...").append(data.length).append("B)");
        }
        return sb.toString();
    }

    public static int resolveRakVersion(io.netty.channel.Channel channel) {
        if (channel instanceof RakChildChannel rakChild) {
            return rakChild.config().getProtocolVersion();
        }
        return 8;
    }
}
