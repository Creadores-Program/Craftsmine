package org.CreadoresProgram.Craftsmine.network;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;

import cn.nukkit.Player;
import cn.nukkit.Server;
import cn.nukkit.entity.data.Skin;
import cn.nukkit.network.protocol.v113.ProtocolInfo_v113;

import org.CreadoresProgram.Craftsmine.config.CraftsmineConfig;
import org.CreadoresProgram.Craftsmine.logging.CraftsmineLogger;
import org.CreadoresProgram.Craftsmine.logging.CraftsmineLogger.Category;
import org.CreadoresProgram.Craftsmine.metrics.PerformanceMetrics;
import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry.LegacySessionState;
import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry.SkinSnapshot;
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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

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

        // Sesion canonica 1.1 (113) registrada en el sniff del login: protocolo nativo del
        // nucleo, cero traduccion inbound. Solo se parchean las skins del PlayerListPacket
        // saliente (writeCanonicalV113Outbound, mismo metodo de reemplazo que 41-112).
        if (state != null && state.getProtocol() == LegacyProtocol.PROTOCOL_113) {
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
                boolean canonicalV113Login = false;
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
                            // Login canonico 1.1 (113): Nukkit-MOT habla ese protocolo de forma
                            // nativa (el login NO se reescribe). Se registra la sesion para
                            // extender a 113 el mismo reemplazo de skins del PlayerListPacket
                            // que translatePlayerListOutbound aplica a 41-109: putSkin degrada a
                            // Steve cualquier skin != 8192B en v113 (BinaryStream.java:510-516)
                            // y el AddPlayerPacket v113 no lleva skin (AddPlayerPacket.java:64-74).
                            String canonicalV113User = trySniffCanonicalV113Username(sub);
                            if (canonicalV113User != null) {
                                canonicalV113Login = true;
                                state = registry.registerOrUpdate(
                                        ctx.channel().id(),
                                        ctx.channel().remoteAddress(),
                                        LegacyProtocol.CANONICAL_NUKKIT_PROTOCOL,
                                        canonicalV113User
                                );
                                logger.info(
                                        Category.NEGOTIATION,
                                        String.format(
                                                "Cliente canonico 1.1 (113) registrado para reemplazo de skins: jugador=%s ip=%s",
                                                state.getUsername(),
                                                state.getRemoteAddress()
                                        )
                                );
                            } else {
                                foundModernLogin = true;
                            }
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
                    } else if (canonicalV113Login) {
                        // Login 1.1 nativo ya registrado arriba: el lote original se reenvia
                        // intacto (sin normalizar) y el handler PERMANECE instalado para el
                        // parche de skins saliente. Sin detach ni bypass moderno.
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
                    // 41-84 (jinete montado): el nucleo canonico 113 NO mueve vehiculos desde
                    // MovePlayerPacket (Player.java:4847-4900 ignora el eid del paquete y solo mueve
                    // al PROPIO jinete) y espera el vehiculo por MoveEntityAbsolutePacket
                    // (despachado por DataPacketManager.canProcess, Player.java:4700, hacia
                    // MoveEntityAbsoluteProcessor.java:24-34 -> EntityBoat.onInput EntityBoat.java:481),
                    // que el cliente 113 si envia y el cliente 0.14/0.15 NO: en esa era el MoveEntityPacket
                    // del cliente no existe (VeoZax legacy/p70 y legacy/p84 MoveEntityPacket.decode()
                    // vacio) y el jinete reporta el movimiento del BARCO dentro de su propio
                    // MovePlayerPacket (Nukkit-Retro Player.java:2061-2067: "if (riding instanceof
                    // EntityBoat) riding.setPositionAndRotation(x, y - 1, z, (headYaw + 90) % 360, 0)"
                    // SIN atender al eid del paquete). Sin derivarlo, el barco queda clavado en su
                    // posicion y updatePassengerPosition re-asienta al jinete en el asiento congelado
                    // cada tick: el jinete no avanza aunque su cliente lo muestre avanzando.
                    // El movimiento del jugador sigue intacto por translateInbound (0x13) y se ANADE
                    // el 0x12 derivado del vehiculo rastreado (LegacySessionState.vehicleEntityId,
                    // aprendido del SetEntityLinkPacket saliente en SetEntityLinkOutbound).
                    InboundResult translated = PacketTranslator.translateInbound(rawSub, sourceProto, state);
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
                        if (isRidingVehicleMovePlayerInbound(rawSub, sourceProto, state)) {
                            canonicalSubs.add(buildLegacyVehicleMoveAbsoluteInbound(rawSub, sourceProto, state));
                        }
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

        // Sesion canonica 1.1 (113): solo reemplazo de skins del PlayerListPacket saliente;
        // todo lo demas viaja intacto (buffer original reenviado sin releer si no hay parche).
        if (state.getProtocol() == LegacyProtocol.PROTOCOL_113) {
            writeCanonicalV113Outbound(ctx, msg, buf, promise, state);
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
                        // 0.14.x (41-70): Nukkit-MOT nunca emite ExplodePacket en su Explosion (la
                        // clase solo se registra en el pool v113, Network.java:612, sin uso en el
                        // nucleo), pero toda explosion de era la lleva (Nukkit-Retro
                        // Explosion.java:197-203, MySoft Explosion.php:269-274, Multiversion-014
                        // AnyVersionManager.php:239-251). La particula HugeExplodeSeed (LevelEvent
                        // v113 evid 0x4000|16) llega en CADA explosion (Explosion.java:404) en el
                        // mismo lote que los UpdateBlockPacket de los bloques destruidos:
                        // sintetizar la ExplodePacket 0xA1 de era ANTES del evento de particula
                        // (mismo orden que Nukkit-Retro) y solo para 41-70; 80-112 y 113 intactos.
                        if (targetProto.isBefore80() && v113Pid == (ProtocolInfo_v113.LEVEL_EVENT_PACKET & 0xFF)) {
                            byte[] explode014 = LegacyStream.trySynthesizeExplosion014(v113Sub, targetProto);
                            if (explode014 != null) {
                                legacySubs.add(explode014);
                                logger.debug(
                                        Category.PACKET,
                                        String.format("ExplodePacket 0xA1 de era sintetizada [%s | p%d]",
                                                state.getUsername(), targetProto.getProtocol())
                                );
                            }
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

    /**
     * Sesion canonica 1.1 (113): el lote 0xfe saliente se descomprime solo para buscar
     * PlayerListPacket (0x3f); si alguna entrada ADD necesita restaurar la skin real cacheada
     * (la que BinaryStream.putSkin de Nukkit-MOT degrada a Steve por ser != 8192B en v113,
     * BinaryStream.java:510-516), se parchea ese sub-paquete con el MISMO metodo de reemplazo
     * de 41-112 (patchPlayerListSkinsV113: resolucion cache-primero +
     * LegacyContentMapper.normalizeSkinData + cache de SessionProtocolRegistry) y el lote se
     * re-codifica con el framing v113 nativo (BatchCodec.encodeRakNetBatchBody:
     * zlib(uvarint(len)+sub), identico al que RakNetPlayerSession.sendPacket escribe para
     * protocolos < v1_20_60).
     *
     * <p>Si ningun sub-paquete cambia (lo habitual: el PlayerList solo viaja al entrar/salir
     * jugadores) o el lote no es interpretable (p. ej. sesion cifrada con encryptionCipher !=
     * null, framing inesperado o datos corruptos), el buffer ORIGINAL se reenvia intacto
     * (zero-copy, comportamiento previo a esta extension).
     */
    private void writeCanonicalV113Outbound(
            ChannelHandlerContext ctx,
            Object msg,
            ByteBuf buf,
            ChannelPromise promise,
            LegacySessionState state
    ) throws Exception {
        int readerIdx = buf.readerIndex();
        if (buf.readableBytes() <= 1 || buf.getUnsignedByte(readerIdx) != 0xfe) {
            ctx.write(msg, promise);
            return;
        }
        byte[] compressedV113 = new byte[buf.readableBytes() - 1];
        buf.getBytes(readerIdx + 1, compressedV113);

        byte[] patchedBody = null;
        long startNanos = System.nanoTime();
        try {
            byte[] rawV113 = BatchCodec.inflateZlibOrRaw(
                    compressedV113, 0, compressedV113.length, config.getMaxBatchBytes()
            );
            List<byte[]> v113Subs = BatchCodec.unpackSubPackets(rawV113, false);
            List<byte[]> patchedSubs = null;
            for (int i = 0; i < v113Subs.size(); i++) {
                byte[] sub = v113Subs.get(i);
                if (sub != null && sub.length > 2
                        && (sub[0] & 0xFF) == (ProtocolInfo_v113.PLAYER_LIST_PACKET & 0xFF)) {
                    byte[] patched = patchPlayerListSkinsV113(sub, registry);
                    if (patched != sub) {
                        if (patchedSubs == null) {
                            patchedSubs = new ArrayList<>(v113Subs);
                        }
                        patchedSubs.set(i, patched);
                    }
                }
            }
            if (patchedSubs != null) {
                patchedBody = BatchCodec.encodeRakNetBatchBody(
                        LegacyProtocol.PROTOCOL_113, patchedSubs, config.getCompressionLevel()
                );
                metrics.recordOutboundTranslated(System.nanoTime() - startNanos);
                logger.debug(
                        Category.PACKET,
                        String.format(
                                "OUT skins 113 [%s] PlayerList con skin real restaurada (%d sub-paquetes)",
                                state.getUsername(), patchedSubs.size()
                        )
                );
            }
        } catch (Throwable unpatchable) {
            // Fail-safe: lote no interpretable (sesion cifrada, framing inesperado, datos
            // corruptos); el buffer original viaja intacto igual que antes de esta extension.
            logger.debug(
                    Category.PACKET,
                    "Lote 113 saliente sin parche de skins (" + state.getUsername() + "): "
                            + unpatchable.getClass().getSimpleName()
            );
        }

        if (patchedBody == null) {
            ctx.write(msg, promise);
            return;
        }
        ReferenceCountUtil.release(buf);
        ByteBuf outBuf = ctx.alloc().buffer(1 + patchedBody.length);
        outBuf.writeByte(0xfe);
        outBuf.writeBytes(patchedBody);
        ctx.write(outBuf, promise);
    }

    /**
     * Detecta el username de un LoginPacket v113 canonico (1.1) SIN reescribirlo: el nucleo
     * Nukkit-MOT habla ese protocolo de forma nativa y el paquete se reenvia intacto. Solo se
     * usa para registrar la sesion en SessionProtocolRegistry y extender a 113 el mismo
     * metodo de reemplazo de skins del PlayerListPacket que ya existe para 41-112.
     *
     * <p>Estructura verificada contra Nukkit-MOT (LoginPacket.decode:55-69 y
     * PacketTranslator.tryNormalizeLogin:71-113): pid 0x01 + protocolo intBE 113 +
     * gameEdition byte (90..129) + byteArray de cadena de conexion (uvarint len + bytes).
     * La extraccion del displayName replica de forma compacta la del privado
     * PacketTranslator.extractDisplayName (cadena -> payload base64url del JWT ->
     * "displayName").
     *
     * @return el displayName de la cadena, o null si el paquete no es un login canonico 113
     *         (los legados 41-112 siguen por PacketTranslator.tryNormalizeLogin; los > 113
     *         siguen siendo "modern bypassed" sin registro, como hasta ahora).
     */
    public static String trySniffCanonicalV113Username(byte[] rawPacket) {
        if (rawPacket == null || rawPacket.length < 6) {
            return null;
        }
        if ((rawPacket[0] & 0xFF) != (ProtocolInfo_v113.LOGIN_PACKET & 0xFF)) {
            return null;
        }
        try {
            LegacyStream in = LegacyStream.reader(rawPacket, 1, rawPacket.length - 1);
            int proto = in.readIntBE();
            if (proto == 0 && in.remaining() >= 4) {
                in.position(in.position() - 2);
                proto = in.readIntBE();
            }
            if (proto != LegacyProtocol.CANONICAL_NUKKIT_PROTOCOL) {
                return null;
            }
            if (in.remaining() > 0) {
                in.readByte(); // gameEdition en 90..129
            }
            if (in.remaining() <= 0) {
                return null;
            }
            byte[] connectionPayload = in.readByteArray(LegacyProtocol.PROTOCOL_113);
            return extractCanonicalV113DisplayName(connectionPayload);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * Extension a las sesiones nativas 113 (1.1) del mismo metodo de reemplazo de skins que
     * PacketTranslator.translatePlayerListOutbound aplica a 41-109: BinaryStream.putSkin de
     * Nukkit-MOT degrada a Steve cualquier skin != 8192B para protocolos &lt; v1_2_13
     * (BinaryStream.java:510-516), y como el AddPlayerPacket v113 no lleva skin
     * (AddPlayerPacket.java:64-74), el cliente 1.1 solo conoce la skin degradada del
     * PlayerListPacket. Este metodo restaura la skin real cacheada (misma resolucion
     * cache-primero de resolveRealPlayerSkin + mismo LegacyContentMapper.normalizeSkinData
     * que usan 41-112) parcheando unicamente los bytes de skinId/skinData/geometryName de
     * cada entrada ADD; uuid, eid, nombre, geometryData y xboxUserId se copian del paquete
     * original sin releer.
     *
     * <p>Formato v113 verificado en Nukkit-MOT PlayerListPacket.encode:66-99 (rama
     * protocol &lt; v1_2_0): type byte + count uvarint + por entrada ADD: uuid LE,
     * entityId varint (DataPacket.putEntityUniqueId v113: uvarint sin zigzag), name,
     * skinId, skinData bytearray, geometryName, geometryData, xboxUserId.
     *
     * @return la MISMA referencia del array si no hay nada que parchar o si el paquete no se
     *         puede parsear con seguridad (fail-safe: viaja intacto); un nuevo array solo
     *         cuando al menos una skin fue restaurada.
     */
    public static byte[] patchPlayerListSkinsV113(byte[] v113SubPacket, SessionProtocolRegistry registry) {
        if (v113SubPacket == null
                || v113SubPacket.length < 3
                || (v113SubPacket[0] & 0xFF) != (ProtocolInfo_v113.PLAYER_LIST_PACKET & 0xFF)) {
            return v113SubPacket;
        }
        try {
            LegacyStream in = LegacyStream.reader(v113SubPacket, 1, v113SubPacket.length - 1);
            int type = in.readByte();
            if (type != 0) { // solo TYPE_ADD lleva skin (PlayerListPacket TYPE_ADD=0)
                return v113SubPacket;
            }
            int count = in.readUnsignedVarInt();
            if (count <= 0 || count > 512) {
                return v113SubPacket;
            }
            int headerEnd = in.position();
            List<byte[]> pieces = new ArrayList<>(count * 2 + 1);
            pieces.add(java.util.Arrays.copyOfRange(v113SubPacket, 0, headerEnd));
            boolean patchedAny = false;
            for (int i = 0; i < count; i++) {
                int entryStart = in.position();
                if (in.remaining() < 16) { // uuid de 16 bytes minimo por entrada
                    return v113SubPacket;
                }
                UUID uuid = in.readUUID();
                in.readEntityUniqueId(LegacyProtocol.PROTOCOL_113); // eid: solo avanza el cursor, sus bytes se preservan
                String name = in.readString(LegacyProtocol.PROTOCOL_113);
                int prefixEnd = in.position(); // fin de uuid+eid+name (sin releer)
                String skinId = in.readString(LegacyProtocol.PROTOCOL_113);
                byte[] rawSkin = in.readByteArray(LegacyProtocol.PROTOCOL_113);
                String geometryName = in.remaining() > 0 ? in.readString(LegacyProtocol.PROTOCOL_113) : null;
                int suffixStart = in.position(); // tras geometryName: geometryData + xboxUserId intactos
                if (in.remaining() > 0) {
                    in.readString(LegacyProtocol.PROTOCOL_113); // geometryData
                }
                if (in.remaining() > 0) {
                    in.readString(LegacyProtocol.PROTOCOL_113); // xboxUserId
                }
                int entryEnd = in.position();

                boolean slim = skinId != null && skinId.toLowerCase(java.util.Locale.ROOT).contains("slim");
                SkinSnapshot snap = resolveRealPlayerSkinV113(uuid, name, registry);
                boolean patchEntry = geometryName != null
                        && snap != null
                        && snap.skinData() != null
                        && snap.skinData().length > 0
                        && (!java.util.Arrays.equals(snap.skinData(), rawSkin) || snap.slim() != slim);
                if (!patchEntry) {
                    pieces.add(java.util.Arrays.copyOfRange(v113SubPacket, entryStart, entryEnd));
                    continue;
                }
                byte[] safeSkin = LegacyContentMapper.normalizeSkinData(snap.skinData(), LegacyProtocol.PROTOCOL_113);
                LegacyStream entry = LegacyStream.writer(entryEnd - entryStart + safeSkin.length + 64);
                // uuid + eid + name byte-identicos al original
                entry.writeBytes(java.util.Arrays.copyOfRange(v113SubPacket, entryStart, prefixEnd));
                // mismo convenio de skinId de era que translatePlayerListOutbound (PacketTranslator.java:3201)
                entry.writeString(LegacyProtocol.PROTOCOL_113, snap.slim() ? "Standard_CustomSlim" : "Standard_Custom");
                entry.writeByteArray(LegacyProtocol.PROTOCOL_113, safeSkin);
                // mismo geometryName que BinaryStream.putSkin escribe para skins reales (BinaryStream.java:527)
                entry.writeString(
                        LegacyProtocol.PROTOCOL_113,
                        snap.slim() ? "geometry.humanoid.customSlim" : "geometry.humanoid.custom"
                );
                // geometryData + xboxUserId byte-identicos al original
                entry.writeBytes(java.util.Arrays.copyOfRange(v113SubPacket, suffixStart, entryEnd));
                pieces.add(entry.toByteArray());
                patchedAny = true;
            }
            if (in.remaining() > 0) { // cola defensiva: preservar bytes sobrantes sin interpretar
                pieces.add(java.util.Arrays.copyOfRange(v113SubPacket, in.position(), v113SubPacket.length));
            }
            if (!patchedAny) {
                return v113SubPacket;
            }
            int total = 0;
            for (byte[] piece : pieces) {
                total += piece.length;
            }
            byte[] out = new byte[total];
            int offset = 0;
            for (byte[] piece : pieces) {
                System.arraycopy(piece, 0, out, offset, piece.length);
                offset += piece.length;
            }
            return out;
        } catch (RuntimeException unparseable) {
            return v113SubPacket; // fail-safe: sin parcheo, el paquete viaja intacto
        }
    }

    /**
     * Resolucion de la skin real con la misma semantica que el metodo privado
     * PacketTranslator.resolveRealPlayerSkin (PacketTranslator.java:3218-3247): cache de
     * SessionProtocolRegistry por uuid/nombre primero y jugador en linea despues
     * (Server.getInstance().getOnlinePlayers()/getPlayerExact).
     */
    private static SkinSnapshot resolveRealPlayerSkinV113(UUID uuid, String name, SessionProtocolRegistry registry) {
        if (registry != null) {
            SkinSnapshot cached = registry.getSkin(uuid, name);
            if (cached != null) {
                return cached;
            }
        }
        try {
            Server server = Server.getInstance();
            if (server != null) {
                Player target = null;
                if (uuid != null) {
                    target = server.getOnlinePlayers().get(uuid);
                }
                if (target == null && name != null && !name.isBlank()) {
                    target = server.getPlayerExact(name);
                }
                if (target != null && target.getSkin() != null) {
                    Skin skin = target.getSkin();
                    if (skin.getSkinData() != null && skin.getSkinData().data != null && skin.getSkinData().data.length > 0) {
                        boolean slim = skin.getSkinId() != null
                                && skin.getSkinId().toLowerCase(java.util.Locale.ROOT).contains("slim");
                        return new SkinSnapshot(skin.getSkinId(), skin.getSkinData().data, slim);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Extraccion compacta del displayName de la cadena de conexion de un login 113,
     * equivalente al privado PacketTranslator.extractDisplayName: cadena JSON directa o
     * intLE(chainLen)+cadena, y dentro de cada token tipo JWT decodifica el payload
     * base64url buscando "displayName".
     */
    private static String extractCanonicalV113DisplayName(byte[] connectionPayload) {
        try {
            if (connectionPayload == null || connectionPayload.length == 0) {
                return null;
            }
            String candidateJson;
            if (connectionPayload[0] == '{') {
                candidateJson = new String(connectionPayload, StandardCharsets.UTF_8);
            } else {
                LegacyStream stream = LegacyStream.reader(connectionPayload);
                int chainJsonLen = stream.readIntLE();
                if (chainJsonLen > 0 && chainJsonLen <= stream.remaining()) {
                    candidateJson = new String(stream.readBytes(chainJsonLen), StandardCharsets.UTF_8);
                } else {
                    return null;
                }
            }
            String direct = findDisplayNameInJson(candidateJson);
            if (direct != null) {
                return direct;
            }
            int idx = 0;
            while (idx < candidateJson.length()) {
                int q1 = candidateJson.indexOf('"', idx);
                if (q1 < 0) {
                    break;
                }
                int q2 = candidateJson.indexOf('"', q1 + 1);
                if (q2 < 0) {
                    break;
                }
                String token = candidateJson.substring(q1 + 1, q2);
                int dot1 = token.indexOf('.');
                if (dot1 > 0) {
                    int dot2 = token.indexOf('.', dot1 + 1);
                    if (dot2 > dot1 + 1) {
                        try {
                            String decoded = new String(
                                    java.util.Base64.getUrlDecoder().decode(token.substring(dot1 + 1, dot2)),
                                    StandardCharsets.UTF_8
                            );
                            String found = findDisplayNameInJson(decoded);
                            if (found != null) {
                                return found;
                            }
                        } catch (IllegalArgumentException ignored) {
                            // segmento no base64url: continuar con el siguiente token
                        }
                    }
                }
                idx = q2 + 1;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** Busca "displayName":"valor" (mismo parser literal que PacketTranslator.extractDisplayNameFromJson). */
    private static String findDisplayNameInJson(String json) {
        int marker = json.indexOf("\"displayName\"");
        if (marker < 0) {
            return null;
        }
        int colon = json.indexOf(':', marker);
        if (colon < 0) {
            return null;
        }
        int q1 = json.indexOf('"', colon + 1);
        int q2 = json.indexOf('"', q1 + 1);
        if (q1 >= 0 && q2 > q1) {
            return json.substring(q1 + 1, q2);
        }
        return null;
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        LegacySessionState removed = registry.removeByChannel(ctx.channel().id());
        if (removed != null) {
            // La sesion canonica 113 nunca conto como "legada" en onLegacySessionOpened
            // (solo registro para skins), asi que tampoco descuenta al cerrarse.
            if (removed.getProtocol() == LegacyProtocol.PROTOCOL_113) {
                logger.info(
                        Category.CONNECTION,
                        String.format("Sesion canonica 1.1 (113) cerrada: %s (%s)",
                                removed.getUsername(), removed.getRemoteAddress())
                );
            } else {
                metrics.onLegacySessionClosed();
                logger.info(
                        Category.CONNECTION,
                        String.format("Sesion legada cerrada: %s (%s, proto=%d)",
                                removed.getUsername(), removed.getRemoteAddress(), removed.getRawProtocol())
                );
            }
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
     * 41-84: detecta el MovePlayerPacket entrante enviado por un jinete MONTADO, del que hay que
     * derivar (ademas del propio 0x13 del jugador) el movimiento del vehiculo (barco).
     *
     * <p>El disparador NO es el eid del paquete: Nukkit-Retro (referencia 41-70 funcional)
     * mueve el vehiculo montado desde el propio MovePlayerPacket del jinete SIN atender al eid
     * (Player.java:2061-2067: "if (riding instanceof EntityBoat)
     * riding.setPositionAndRotation(x, y - 1, z, (headYaw + 90) % 360, 0)"), y el cliente
     * 0.14/0.15 envia ese paquete con su propio eid. Un disparador basado en "eid != jugador"
     * nunca dispara con clientes reales y deja el barco clavado (fallo del intento anterior).
     * Por eso el estado de montura se aprende del SetEntityLinkPacket saliente
     * (SetEntityLinkOutbound.trackRidingVehicle -> LegacySessionState.vehicleEntityId, eid
     * canonico v113 del vehiculo cuyo jinete es este jugador, TYPE_RIDE=1).
     *
     * <p>Condiciones:
     *   - Solo protocolos &lt; 90 (41-84): en esa era el cliente no envia MoveEntityPacket
     *     (VeoZax legacy/p70 y p84 MoveEntityPacket.decode() vacio) y el montado reporta el
     *     vehiculo por su propio MovePlayerPacket (Nukkit-Retro Player.java:2061-2067).
     *     90-112 sin cambios (NO VERIFICADO).
     *   - state != null con vehiculo rastreado (vehicleEntityId &gt; 0) y jugador identificado
     *     (playerEntityId &gt; 0, fijado por translateStartGameOutbound).
     *   - Wrapper 0x8e de 0.14.x consumido igual que en translateInbound (Network.java:218-227
     *     de Nukkit-Retro): legacyPid = rawSub[1] y payload desde offset 2; en 0.15 sin wrapper,
     *     legacyPid = rawSub[0] y payload desde offset 1.
     *   - El pid mapea a MovePlayerPacket canonico (0x13) via PacketIdMapper.toV113.
     *   - Payload legible completo (eid long BE + xyz + yaw/headYaw/pitch = 32B), el mismo minimo
     *     que exige translateMovePlayerInbound014Result.
     *
     * <p>El nucleo re-valida todo en MoveEntityAbsoluteProcessor.java:24-31 (player.riding != null,
     * riding.getId() == pk.eid, riding.isControlling(jinete) = EntityBoat.java:370-372
     * pasajero de asiento 0), por lo que un rastro obsoleto (p. ej. desmonte no observado) o un
     * estado corrupto no produce ningun efecto.
     *
     * @return true si el sub-paquete es el MovePlayerPacket de un jinete montado y debe derivarse
     *         el MoveEntityAbsolute del vehiculo; false si debe seguir solo por
     *         PacketTranslator.translateInbound sin cambios.
     */
    public static boolean isRidingVehicleMovePlayerInbound(byte[] rawSub, LegacyProtocol source, LegacySessionState state) {
        if (rawSub == null || source == null || source.getProtocol() >= 90
                || state == null || state.getPlayerEntityId() <= 0L || state.getVehicleEntityId() <= 0L) {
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
            // eid long BE (8) + xyz (12) + yaw/headYaw/pitch (12) = 32B minimos, como
            // translateMovePlayerInbound014Result (PacketTranslator.java:543).
            return rawSub.length - pidOffset >= 32;
        } catch (RuntimeException truncatedOrGarbage) {
            return false;
        }
    }

    /**
     * Deriva del MovePlayerPacket 41-84 del jinete montado un MoveEntityAbsolutePacket canonico
     * v113 (0x12 = ProtocolInfo_v113.MOVE_ENTITY_PACKET) para su vehiculo (barco), con el eid
     * CANONICO DEL VEHICULO RASTREADO (state.vehicleEntityId, aprendido del link saliente), NO
     * con el eid del wire (que es el del propio jinete).
     *
     * Ruta canonica del nucleo que lo consume (verificada en Nukkit-MOT):
     *   - Despacho: Player.java:4700 DataPacketManager.canProcess -> procesadores registrados;
     *     MoveEntityAbsoluteProcessor.handle (MoveEntityAbsoluteProcessor.java:24-34, soportado
     *     v1_1_0 &lt;= protocolo &lt; v1_20_60) exige player.riding != null, riding.getId() == pk.eid
     *     y riding.isControlling(jinete) y llama a EntityBoat.onInput(pk.x, pk.y, pk.z, pk.headYaw)
     *     (EntityBoat.java:481-483), que hace setPositionAndRotation(x, y - getBaseOffset(), z,
     *     headYaw % 360, 0), con getBaseOffset() = 0.375 (EntityBoat.java:109-111).
     *
     * Conversion de coordenadas (verificada contra Nukkit-Retro, servidor 0.14 funcional):
     *   - Nukkit-Retro Player.java:2063-2064: riding.setPositionAndRotation(x, y - 1, z,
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
     * rama protocol &lt; v1_2_0): pid 0x12 + eid (getEntityUniqueId -> unsigned varint SIN zigzag,
     * DataPacket.java:152-156; writeEntityRuntimeId(PROTOCOL_113) produce los mismos bytes para
     * eids de 32 bits) + x/y/z float LE + pitch/yaw/headYaw como bytes de rotacion
     * (BinaryStream.java:2473-2475: (byte) (rotacion / (360d / 256d))) + flags byte
     * (FLAG_GROUND = 0x01, FLAG_TELEPORT = 0).
     *
     * @return paquete canonico completo (pid + payload) listo para forwardCanonicalInbound.
     */
    public static byte[] buildLegacyVehicleMoveAbsoluteInbound(byte[] rawSub, LegacyProtocol source, LegacySessionState state) {
        int pidOffset = 1;
        if (source.isBefore80() && (rawSub[0] & 0xFF) == 0x8e && rawSub.length >= 2) {
            pidOffset = 2;
        }
        LegacyStream in = LegacyStream.reader(rawSub, pidOffset, rawSub.length - pidOffset);
        in.readEntityRuntimeId(source); // eid del wire (el del jinete en 0.14/0.15): el barco usa el rastreado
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

        long vehicleEid = state.getVehicleEntityId();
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
