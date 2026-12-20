package org.CreadoresProgram.Craftsmine.network;

import cn.nukkit.Player;
import io.netty.channel.ChannelId;

import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.CreadoresProgram.Craftsmine.protocol.LegacyProtocol;

/**
 * Registro concurrente de sesiones legadas activas (Protocolo 80 - 112)
 * y estado de entidades por sesion.
 */
public final class SessionProtocolRegistry {

    public record EntitySpawnInfo(int rawType, int mappedType) {
        public boolean isReplaced() {
            return rawType != mappedType;
        }
    }

    public record PlayerSkin(byte[] data, boolean slim) {
    }

    public static final class LegacySessionState {
        private final ChannelId channelId;
        private final String remoteAddress;
        private volatile int rawProtocol;
        private volatile LegacyProtocol protocol;
        private volatile String username = "Desconocido";
        private volatile boolean bypassedResourcePacks;
        private volatile boolean modernDetached;
        private volatile boolean legacy012LengthPrefixed;
        private volatile long clientId;
        private volatile byte[] skinData = new byte[0];
        private volatile boolean slimSkin;
        private volatile long playerEntityId = -1L;
        /**
         * Eid canonico v113 del VEHICULO montado por este jugador (barco/vagon), aprendido del
         * SetEntityLinkPacket (0x29) saliente traducido por SetEntityLinkOutbound: from=vehiculo,
         * to=jinete (Nukkit-MOT Entity.broadcastLinkPacket escribe vehicleUniqueId primero). -1 = sin montura.
         */
        private volatile long vehicleEntityId = -1L;
        private final long connectedAtMillis;
        private final Map<Long, EntitySpawnInfo> spawnedEntities = new ConcurrentHashMap<>();
        private final Map<Long, UUID> trackedPlayerUuids = new ConcurrentHashMap<>();
        private final Map<UUID, PlayerSkin> playerSkins = new ConcurrentHashMap<>();
        private final List<byte[]> pendingPreStartPackets = new ArrayList<>();
        private volatile boolean startGameSent;
        /**
         * Tipo de ventana (InventoryType.getNetworkType) de cada ventana de contenedor abierta,
         * registrado al traducir el ContainerOpenPacket (0x30) saliente para poder ajustar
         * slot counts y propiedades de ContainerSetData/ContainerSetSlot por contenedor
         * (ej. Brewing Stand 4 slots y sin propiedades de fuel < 113).
         */
        private final Map<Integer, Integer> openContainerWindows = new ConcurrentHashMap<>();

        public LegacySessionState(ChannelId channelId, SocketAddress remoteAddress, int rawProtocol) {
            this.channelId = channelId;
            this.remoteAddress = remoteAddress == null ? "unknown" : remoteAddress.toString();
            this.rawProtocol = rawProtocol;
            this.protocol = LegacyProtocol.resolve(rawProtocol);
            // 0.12.0-0.12.2 concatenan sub-paquetes; 0.12.3 usa prefijo int32BE.
            this.legacy012LengthPrefixed = rawProtocol >= 34 && rawProtocol < 37;
            this.connectedAtMillis = System.currentTimeMillis();
        }

        public ChannelId getChannelId() {
            return channelId;
        }

        public String getRemoteAddress() {
            return remoteAddress;
        }

        public int getRawProtocol() {
            return rawProtocol;
        }

        public LegacyProtocol getProtocol() {
            return protocol;
        }

        public void updateProtocol(int rawProtocol) {
            this.rawProtocol = rawProtocol;
            this.protocol = LegacyProtocol.resolve(rawProtocol);
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            if (username != null && !username.isBlank()) {
                this.username = username;
            }
        }

        public boolean isBypassedResourcePacks() {
            return bypassedResourcePacks;
        }

        public void setBypassedResourcePacks(boolean bypassedResourcePacks) {
            this.bypassedResourcePacks = bypassedResourcePacks;
        }

        public boolean isModernDetached() {
            return modernDetached;
        }

        public void setModernDetached(boolean modernDetached) {
            this.modernDetached = modernDetached;
        }

        public long getClientId() {
            return clientId;
        }

        public void setClientId(long clientId) {
            this.clientId = clientId;
        }

        public byte[] getSkinData() {
            return skinData;
        }

        public void setSkinData(byte[] skinData) {
            this.skinData = skinData == null ? new byte[0] : skinData;
        }

        public boolean isSlimSkin() {
            return slimSkin;
        }

        public void setSlimSkin(boolean slimSkin) {
            this.slimSkin = slimSkin;
        }

        public boolean isLegacy012LengthPrefixed() {
            return legacy012LengthPrefixed;
        }

        public void setLegacy012LengthPrefixed(boolean legacy012LengthPrefixed) {
            this.legacy012LengthPrefixed = legacy012LengthPrefixed;
        }

        public long getPlayerEntityId() {
            return playerEntityId;
        }

        public void setPlayerEntityId(long playerEntityId) {
            this.playerEntityId = playerEntityId;
        }

        public long getVehicleEntityId() {
            return vehicleEntityId;
        }

        public void setVehicleEntityId(long vehicleEntityId) {
            this.vehicleEntityId = vehicleEntityId;
        }

        public long getConnectedAtMillis() {
            return connectedAtMillis;
        }

        public void trackEntity(long eid, int rawType, int mappedType) {
            if (spawnedEntities.size() > 8192) {
                spawnedEntities.clear();
            }
            spawnedEntities.put(eid, new EntitySpawnInfo(rawType, mappedType));
        }

        public EntitySpawnInfo getEntity(long eid) {
            return spawnedEntities.get(eid);
        }

        public void removeEntity(long eid) {
            spawnedEntities.remove(eid);
        }

        public void trackPlayerUuid(long eid, UUID uuid) {
            if (uuid == null) {
                return;
            }
            if (trackedPlayerUuids.size() > 4096) {
                trackedPlayerUuids.clear();
            }
            trackedPlayerUuids.put(eid, uuid);
        }

        public UUID getPlayerUuid(long eid) {
            return trackedPlayerUuids.get(eid);
        }

        public UUID removePlayerUuid(long eid) {
            return trackedPlayerUuids.remove(eid);
        }

        public void trackSkin(UUID uuid, byte[] data, boolean slim) {
            if (uuid == null || data == null || data.length == 0) {
                return;
            }
            if (playerSkins.size() > 2048) {
                playerSkins.clear();
            }
            playerSkins.put(uuid, new PlayerSkin(data, slim));
        }

        public PlayerSkin getSkin(UUID uuid) {
            return uuid == null ? null : playerSkins.get(uuid);
        }

        public boolean isStartGameSent() {
            return startGameSent;
        }

        public void setStartGameSent(boolean startGameSent) {
            this.startGameSent = startGameSent;
        }

        public void addPendingPreStartPacket(byte[] packet) {
            if (packet != null && packet.length > 0 && pendingPreStartPackets.size() < 512) {
                pendingPreStartPackets.add(packet);
            }
        }

        public List<byte[]> drainPendingPreStartPackets() {
            List<byte[]> out = new ArrayList<>(pendingPreStartPackets);
            pendingPreStartPackets.clear();
            return out;
        }

        public void clearEntities() {
            spawnedEntities.clear();
            trackedPlayerUuids.clear();
        }

        public void clearPendingPreStartPackets() {
            pendingPreStartPackets.clear();
        }

        public void trackContainerWindow(int windowId, int containerType) {
            if (openContainerWindows.size() > 256) {
                openContainerWindows.clear();
            }
            openContainerWindows.put(windowId, containerType);
        }

        /** Tipo de ventana del contenedor abierto con ese windowId, o -1 si no se conoce. */
        public int getContainerWindowType(int windowId) {
            Integer type = openContainerWindows.get(windowId);
            return type == null ? -1 : type;
        }

        public void removeContainerWindow(int windowId) {
            openContainerWindows.remove(windowId);
        }
    }

    private final Map<ChannelId, LegacySessionState> byChannel = new ConcurrentHashMap<>();
    private final Map<String, LegacySessionState> byUsername = new ConcurrentHashMap<>();

    public LegacySessionState registerOrUpdate(ChannelId channelId, SocketAddress remote, int rawProtocol, String username) {
        LegacySessionState state = byChannel.compute(channelId, (id, existing) -> {
            if (existing == null) {
                return new LegacySessionState(id, remote, rawProtocol);
            }
            existing.updateProtocol(rawProtocol);
            return existing;
        });
        if (username != null && !username.isBlank()) {
            state.setUsername(username);
            byUsername.put(username.toLowerCase(Locale.ROOT), state);
        }
        return state;
    }

    public LegacySessionState getByChannel(ChannelId channelId) {
        return byChannel.get(channelId);
    }

    public LegacySessionState getByPlayer(Player player) {
        if (player == null || player.getName() == null) {
            return null;
        }
        return byUsername.get(player.getName().toLowerCase(Locale.ROOT));
    }

    public LegacySessionState removeByChannel(ChannelId channelId) {
        LegacySessionState removed = byChannel.remove(channelId);
        if (removed != null) {
            removed.clearEntities();
            if (removed.getUsername() != null) {
                byUsername.remove(removed.getUsername().toLowerCase(Locale.ROOT), removed);
            }
        }
        return removed;
    }

    public Collection<LegacySessionState> getActiveSessions() {
        return Collections.unmodifiableCollection(byChannel.values());
    }

    public void clear() {
        byChannel.clear();
        byUsername.clear();
    }
}
