package org.CreadoresProgram.Craftsmine.listener;

import cn.nukkit.Player;
import cn.nukkit.blockentity.BlockEntity;
import cn.nukkit.blockentity.BlockEntityItemFrame;
import cn.nukkit.entity.data.Skin;
import cn.nukkit.event.EventHandler;
import cn.nukkit.event.EventPriority;
import cn.nukkit.event.Listener;
import cn.nukkit.event.player.PlayerChangeSkinEvent;
import cn.nukkit.event.player.PlayerJoinEvent;
import cn.nukkit.event.player.PlayerQuitEvent;
import cn.nukkit.event.server.DataPacketReceiveEvent;
import cn.nukkit.item.Item;
import cn.nukkit.item.ItemMap;
import cn.nukkit.nbt.tag.CompoundTag;
import cn.nukkit.nbt.tag.LongTag;
import cn.nukkit.nbt.tag.StringTag;
import cn.nukkit.network.protocol.DataPacket;
import cn.nukkit.network.protocol.MapInfoRequestPacket;

import java.util.Locale;

import org.CreadoresProgram.Craftsmine.logging.CraftsmineLogger;
import org.CreadoresProgram.Craftsmine.logging.CraftsmineLogger.Category;
import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry;
import org.CreadoresProgram.Craftsmine.network.SessionProtocolRegistry.LegacySessionState;

/**
 * Escucha eventos de Nukkit-MOT para auditar sesiones legadas, cachear skins reales
 * y registrar trazas en el logger en tiempo real sin interferir en el flujo normal.
 */
public final class CraftsmineListener implements Listener {

    private final SessionProtocolRegistry registry;
    private final CraftsmineLogger logger;

    public CraftsmineListener(SessionProtocolRegistry registry, CraftsmineLogger logger) {
        this.registry = registry;
        this.logger = logger;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        cachePlayerSkin(player, player.getSkin());

        LegacySessionState state = registry.getByPlayer(player);
        if (state != null) {
            logger.info(
                    Category.CONNECTION,
                    String.format(
                            "Jugador legado conectado al mundo: %s | protocolo=%d (%s) | puente canonico=%d",
                            player.getName(),
                            state.getRawProtocol(),
                            state.getProtocol().getMcVersion(),
                            player.protocol
                    )
            );
        } else {
            logger.debug(
                    Category.CONNECTION,
                    "Jugador moderno unido: " + player.getName() + " (proto=" + player.protocol + ")"
            );
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerChangeSkin(PlayerChangeSkinEvent event) {
        Player player = event.getPlayer();
        Skin skin = event.getSkin() != null ? event.getSkin() : player.getSkin();
        cachePlayerSkin(player, skin);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        registry.removeCachedSkin(player.getUniqueId(), player.getName());
        LegacySessionState state = registry.getByPlayer(player);
        if (state != null) {
            long secs = Math.max(0L, (System.currentTimeMillis() - state.getConnectedAtMillis()) / 1000L);
            logger.info(
                    Category.CONNECTION,
                    String.format(
                            "Jugador legado desconectado: %s (proto=%d, sesion=%ds)",
                            player.getName(), state.getRawProtocol(), secs
                    )
            );
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPacketReceive(DataPacketReceiveEvent event) {
        Player player = event.getPlayer();
        LegacySessionState state = registry.getByPlayer(player);
        if (state == null) {
            return;
        }
        DataPacket pk = event.getPacket();
        if (pk != null) {
            logger.debug(
                    Category.PACKET,
                    String.format(
                            "Nukkit dispatch [%s | orig=%d]: %s (pid=%d)",
                            player.getName(),
                            state.getRawProtocol(),
                            pk.getClass().getSimpleName(),
                            pk.pid()
                    )
            );
        }
    }

    /**
     * Cura los ItemMap envenenados con map_uuid StringTag (formato de la era 0.14.x/0.15.x) antes
     * de que el nucleo v113 procese un MapInfoRequestPacket. Origen del envenenamiento: antes del
     * fix, los slots inbound legados pasaban su NBT verbatim al nucleo y el ItemMap vivo quedaba
     * con StringTag; ItemMap.getMapId() (ItemMap.java:88) hace CompoundTag.getLong("map_uuid")
     * (CompoundTag.java:304), que casteara StringTag a NumberTag y lanza ClassCastException en
     * MapInfoRequestProcessor L36/L43/L53 ("An error occurred whilst handling
     * MapInfoRequestPacket for <jugador>"). Este handler corre en LOWEST, antes del dispatch al
     * procesador (Player.handleDataPacket:4683 dispara DataPacketReceiveEvent antes de
     * DataPacketManager.canProcess), y normaliza sobre el objeto VIVO del servidor: inventario
     * + offhand + todos los BlockEntityItemFrame del nivel (los tres puntos donde el procesador
     * llama getMapId()). Solo sesiones legadas 41-112; los clientes 113 reales nunca traen
     * StringTag (su nucleo crea LongTag, ItemMap.java:43-44 putLong).
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onMapInfoRequestCure(DataPacketReceiveEvent event) {
        DataPacket pk = event.getPacket();
        if (!(pk instanceof MapInfoRequestPacket)) {
            return;
        }
        Player player = event.getPlayer();
        LegacySessionState state = registry.getByPlayer(player);
        if (state == null) {
            return; // sesion moderna 113: el nucleo crea LongTag, nada que curar
        }
        int cured = 0;
        for (Item item : player.getInventory().getContents().values()) {
            if (cureMapItem(item)) {
                cured++;
            }
        }
        for (Item item : player.getOffhandInventory().getContents().values()) {
            if (cureMapItem(item)) {
                cured++;
            }
        }
        for (BlockEntity be : player.level.getBlockEntities().values()) {
            if (be instanceof BlockEntityItemFrame frame) {
                Item inFrame = frame.getItem();
                if (inFrame instanceof ItemMap && cureMapItem(inFrame)) {
                    cured++;
                }
            }
        }
        if (cured > 0) {
            logger.info(
                    Category.PACKET,
                    String.format(
                            "Curados %d mapa(s) con map_uuid en formato legado (StringTag->LongTag) antes de procesar MapInfoRequestPacket de %s",
                            cured,
                            player.getName()
                    )
            );
        }
    }

    /**
     * Normaliza map_uuid StringTag->LongTag sobre el tag VIVO del item del servidor.
     * Devuelve true solo si aplico la curacion. Nunca crea tags ni toca items no-mapas.
     */
    private boolean cureMapItem(Item item) {
        if (!(item instanceof ItemMap) || !item.hasCompoundTag()) {
            return false;
        }
        CompoundTag tag = item.getNamedTag();
        if (tag == null || !(tag.get("map_uuid") instanceof StringTag mapUuidStr)) {
            return false;
        }
        long value;
        try {
            value = Long.parseLong(mapUuidStr.data.trim());
        } catch (NumberFormatException nfe) {
            return false;
        }
        tag.remove("map_uuid");
        tag.put("map_uuid", new LongTag("map_uuid", value));
        return true;
    }

    private void cachePlayerSkin(Player player, Skin skin) {
        if (player == null || skin == null || skin.getSkinData() == null || skin.getSkinData().data == null) {
            return;
        }
        String skinId = skin.getSkinId();
        boolean slim = skinId != null && skinId.toLowerCase(Locale.ROOT).contains("slim");
        registry.cacheSkin(player.getUniqueId(), player.getName(), skinId, skin.getSkinData().data, slim);
    }
}
