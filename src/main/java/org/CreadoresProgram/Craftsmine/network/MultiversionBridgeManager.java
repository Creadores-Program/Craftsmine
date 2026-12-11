package org.CreadoresProgram.Craftsmine.network;

import cn.nukkit.GameVersion;
import cn.nukkit.Server;
import cn.nukkit.network.Network;
import cn.nukkit.network.PacketPool;
import cn.nukkit.network.protocol.ProtocolInfo;
import cn.nukkit.scheduler.TaskHandler;

import org.CreadoresProgram.Craftsmine.config.CraftsmineConfig;
import org.CreadoresProgram.Craftsmine.lang.CraftsmineLang;
import org.CreadoresProgram.Craftsmine.logging.CraftsmineLogger;
import org.CreadoresProgram.Craftsmine.logging.CraftsmineLogger.Category;
import org.CreadoresProgram.Craftsmine.metrics.PerformanceMetrics;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;

import cn.nukkit.plugin.PluginBase;

/**
 * Orquesta la integracion con la API Multiversion de Nukkit-MOT (Network, GameVersion y PacketPool)
 * y coordina el ciclo de vida del hook RakNet y las metricas periodicas.
 */
public final class MultiversionBridgeManager {

    private final PluginBase plugin;
    private final CraftsmineConfig config;
    private final CraftsmineLogger logger;
    private final SessionProtocolRegistry registry;
    private final PerformanceMetrics metrics;
    private final RakNetBridgeHook rakNetHook;

    private TaskHandler metricsTask;
    private int hookedInterfaces;

    public MultiversionBridgeManager(
            PluginBase plugin,
            CraftsmineConfig config,
            CraftsmineLogger logger,
            SessionProtocolRegistry registry,
            PerformanceMetrics metrics
    ) {
        this.plugin = plugin;
        this.config = config;
        this.logger = logger;
        this.registry = registry;
        this.metrics = metrics;
        this.rakNetHook = new RakNetBridgeHook(config, logger, registry, metrics);
    }

    public void initialize() {
        Server server = plugin.getServer();
        verifyMultiversionApi(server.getNetwork());
        this.hookedInterfaces = rakNetHook.install(server);
        logger.info(
                Category.SYSTEM,
                CraftsmineLang.tr(
                        "bridge.active",
                        config.getMinProtocol(),
                        config.getMaxProtocol(),
                        hookedInterfaces,
                        LegacyProtocol.CANONICAL_NUKKIT_PROTOCOL,
                        GameVersion.V1_1_0.name()
                )
        );
        scheduleMetricsTask();
    }

    public void verifyMultiversionApi(Network network) {
        if (network == null) {
            return;
        }
        // Usa la API Multiversion oficial de Nukkit-MOT (Network#getPacketPool(GameVersion))
        PacketPool basePool = network.getPacketPool(GameVersion.V1_1_0);
        int supportedCount = ProtocolInfo.SUPPORTED_PROTOCOLS.size();
        logger.debug(
                Category.SYSTEM,
                CraftsmineLang.tr(
                        "bridge.api.verify",
                        basePool != null ? CraftsmineLang.tr("bridge.api.ok") : CraftsmineLang.tr("bridge.api.null"),
                        supportedCount,
                        ProtocolInfo.v1_1_0,
                        ProtocolInfo.CURRENT_PROTOCOL
                )
        );
    }

    public synchronized void scheduleMetricsTask() {
        if (metricsTask != null) {
            metricsTask.cancel();
            metricsTask = null;
        }
        int interval = config.getMetricsIntervalSeconds();
        if (interval <= 0) {
            return;
        }
        int ticks = interval * 20;
        this.metricsTask = plugin.getServer().getScheduler().scheduleRepeatingTask(plugin, () -> {
            PerformanceMetrics.Snapshot snap = metrics.snapshot();
            if (snap.activeLegacySessions() > 0 || snap.inboundPacketsTranslated() > 0 || config.isDebug()) {
                logger.info(Category.METRICS, snap.formatSummary());
            }
        }, ticks, true);
    }

    public int getHookedInterfaces() {
        return hookedInterfaces;
    }

    public void shutdown() {
        if (metricsTask != null) {
            metricsTask.cancel();
            metricsTask = null;
        }
        rakNetHook.uninstall();
        registry.clear();
    }
}
