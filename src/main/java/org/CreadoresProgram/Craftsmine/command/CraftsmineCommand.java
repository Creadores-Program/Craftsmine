package org.CreadoresProgram.Craftsmine.command;

import cn.nukkit.command.Command;
import cn.nukkit.command.CommandSender;
import cn.nukkit.utils.TextFormat;

import java.util.Collection;
import java.util.List;
import java.util.Locale;

import org.CreadoresProgram.Craftsmine.CraftsmineNKMPlugin;
import org.CreadoresProgram.Craftsmine.config.CraftsmineConfig;
import org.CreadoresProgram.Craftsmine.lang.CraftsmineLang;
import org.CreadoresProgram.Craftsmine.logging.CraftsmineLogger;
import org.CreadoresProgram.Craftsmine.logging.CraftsmineLogger.Category;
import org.CreadoresProgram.Craftsmine.metrics.PerformanceMetrics;
import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry;
import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry.LegacySessionState;
import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;

/**
 * Comando administrativo /craftsmine para monitoreo en tiempo real, toggle de debug
 * en config.yml, recarga y consulta de sesiones y protocolos.
 */
public final class CraftsmineCommand extends Command {

    private final CraftsmineNKMPlugin plugin;
    private final CraftsmineConfig config;
    private final CraftsmineLogger logger;
    private final SessionProtocolRegistry registry;
    private final PerformanceMetrics metrics;

    public CraftsmineCommand(
            CraftsmineNKMPlugin plugin,
            CraftsmineConfig config,
            CraftsmineLogger logger,
            SessionProtocolRegistry registry,
            PerformanceMetrics metrics
    ) {
        super(
                "craftsmine",
                CraftsmineLang.tr("command.description"),
                "/craftsmine <status|debug <on|off>|reload|logs [n]|protocols|sessions>",
                new String[]{"cmnkm", "nkm"}
        );
        this.setPermission("craftsmine.admin");
        this.plugin = plugin;
        this.config = config;
        this.logger = logger;
        this.registry = registry;
        this.metrics = metrics;
    }

    @Override
    public boolean execute(CommandSender sender, String commandLabel, String[] args) {
        if (!testPermission(sender)) {
            return true;
        }
        if (args.length == 0) {
            sendHelp(sender);
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "status" -> {
                PerformanceMetrics.Snapshot snap = metrics.snapshot();
                sender.sendMessage(TextFormat.GOLD + CraftsmineLang.tr("cmd.status.header", plugin.getDescription().getVersion()));
                sender.sendMessage(TextFormat.GRAY + CraftsmineLang.tr(
                        "cmd.status.line",
                        TextFormat.GREEN + String.valueOf(config.getMinProtocol()) + " - " + config.getMaxProtocol() + TextFormat.GRAY,
                        config.isDebug() ? TextFormat.GREEN + CraftsmineLang.tr("common.on") + TextFormat.GRAY
                                : TextFormat.RED + CraftsmineLang.tr("common.off") + TextFormat.GRAY,
                        config.isEnableRakNetV6() ? TextFormat.GREEN + CraftsmineLang.tr("common.on") + TextFormat.GRAY
                                : TextFormat.RED + CraftsmineLang.tr("common.off") + TextFormat.GRAY,
                        config.isEnableRakNetV7() ? TextFormat.GREEN + CraftsmineLang.tr("common.on") + TextFormat.GRAY
                                : TextFormat.RED + CraftsmineLang.tr("common.off") + TextFormat.GRAY
                ));
                sender.sendMessage(TextFormat.AQUA + snap.formatSummary());
            }
            case "debug" -> {
                boolean next = args.length > 1
                        ? ("on".equalsIgnoreCase(args[1]) || "true".equalsIgnoreCase(args[1]))
                        : !config.isDebug();
                config.setDebug(next);
                logger.info(Category.SYSTEM, CraftsmineLang.tr("cmd.debug.console", next));
                sender.sendMessage(TextFormat.GREEN + CraftsmineLang.tr(
                        "cmd.debug.sender",
                        next ? TextFormat.BOLD + CraftsmineLang.tr("common.enabled")
                                : TextFormat.RED + CraftsmineLang.tr("common.disabled")
                ));
            }
            case "reload" -> {
                config.reload();
                logger.reopenFileWriter();
                plugin.getBridgeManager().scheduleMetricsTask();
                setDescription(CraftsmineLang.tr("command.description"));
                if (!CraftsmineLang.isLanguageAvailable()) {
                    logger.warn(
                            Category.SYSTEM,
                            CraftsmineLang.tr("system.lang.missing", CraftsmineLang.getLanguage(), CraftsmineLang.FALLBACK_LANGUAGE)
                    );
                }
                logger.info(Category.SYSTEM, CraftsmineLang.tr("cmd.reload.console", config.isDebug()));
                sender.sendMessage(TextFormat.GREEN + CraftsmineLang.tr("cmd.reload.sender"));
            }
            case "logs" -> {
                int limit = 15;
                if (args.length > 1) {
                    try {
                        limit = Math.max(1, Math.min(100, Integer.parseInt(args[1])));
                    } catch (NumberFormatException ignored) {
                    }
                }
                List<String> lines = logger.getRecentLines(limit);
                sender.sendMessage(TextFormat.GOLD + CraftsmineLang.tr("cmd.logs.header", lines.size()));
                if (lines.isEmpty()) {
                    sender.sendMessage(TextFormat.GRAY + CraftsmineLang.tr("cmd.logs.empty"));
                } else {
                    for (String line : lines) {
                        sender.sendMessage(TextFormat.WHITE + line);
                    }
                }
            }
            case "protocols" -> {
                sender.sendMessage(TextFormat.GOLD + CraftsmineLang.tr("cmd.protocols.header"));
                for (LegacyProtocol lp : LegacyProtocol.all()) {
                    sender.sendMessage(TextFormat.GREEN + "p" + lp.getProtocol() + TextFormat.GRAY + " "
                            + CraftsmineLang.tr(
                                    "cmd.protocols.line",
                                    lp.getMcVersion(), lp.getRakNetVersion(), lp.getFamily().name()
                            ));
                }
            }
            case "sessions" -> {
                Collection<LegacySessionState> sessions = registry.getActiveSessions();
                sender.sendMessage(TextFormat.GOLD + CraftsmineLang.tr("cmd.sessions.header", sessions.size()));
                if (sessions.isEmpty()) {
                    sender.sendMessage(TextFormat.GRAY + CraftsmineLang.tr("cmd.sessions.empty"));
                } else {
                    for (LegacySessionState s : sessions) {
                        sender.sendMessage(TextFormat.AQUA + s.getUsername() + TextFormat.GRAY + " "
                                + CraftsmineLang.tr(
                                        "cmd.sessions.line",
                                        s.getRawProtocol(), s.getProtocol().getMcVersion(), s.getRemoteAddress()
                                ));
                    }
                }
            }
            default -> sendHelp(sender);
        }
        return true;
    }

    private void sendHelp(CommandSender sender) {
        sender.sendMessage(TextFormat.GOLD + CraftsmineLang.tr("cmd.help.header"));
        sender.sendMessage(TextFormat.YELLOW + "/craftsmine status" + TextFormat.GRAY + " - " + CraftsmineLang.tr("cmd.help.status"));
        sender.sendMessage(TextFormat.YELLOW + "/craftsmine debug <on|off>" + TextFormat.GRAY + " - " + CraftsmineLang.tr("cmd.help.debug"));
        sender.sendMessage(TextFormat.YELLOW + "/craftsmine reload" + TextFormat.GRAY + " - " + CraftsmineLang.tr("cmd.help.reload"));
        sender.sendMessage(TextFormat.YELLOW + "/craftsmine logs [n]" + TextFormat.GRAY + " - " + CraftsmineLang.tr("cmd.help.logs"));
        sender.sendMessage(TextFormat.YELLOW + "/craftsmine protocols" + TextFormat.GRAY + " - " + CraftsmineLang.tr("cmd.help.protocols"));
        sender.sendMessage(TextFormat.YELLOW + "/craftsmine sessions" + TextFormat.GRAY + " - " + CraftsmineLang.tr("cmd.help.sessions"));
    }
}
