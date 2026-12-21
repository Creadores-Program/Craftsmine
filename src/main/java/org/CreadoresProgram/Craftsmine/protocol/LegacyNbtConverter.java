package org.CreadoresProgram.Craftsmine.protocol;

import cn.nukkit.nbt.NBTIO;
import cn.nukkit.nbt.tag.CompoundTag;
import cn.nukkit.nbt.tag.ListTag;
import cn.nukkit.nbt.tag.LongTag;
import cn.nukkit.nbt.tag.ShortTag;
import cn.nukkit.nbt.tag.StringTag;
import cn.nukkit.nbt.tag.Tag;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * Conversor y sanitizador de NBT entre NetworkLittleEndianNBT (usado por Nukkit-MOT v113
 * en chunks, BlockEntityData y slots network) y LittleEndianNBT (usado por MCPE 0.15.x < 90).
 */
public final class LegacyNbtConverter {

    private static final int MAX_DEPTH = 48;

    private static final Set<String> SUPPORTED_TILES_011 = Set.of(
            "Chest", "Sign", "Furnace"
    );

    private static final Set<String> SUPPORTED_TILES_PRE_80 = Set.of(
            "Chest", "Sign", "Furnace", "MobSpawner", "FlowerPot",
            "BrewingStand", "EnchantTable", "Cauldron", "Hopper",
            "Dropper", "Dispenser", "DaylightDetector", "Comparator",
            "ItemFrame", "Skull", "Music"
    );

    private static final Set<String> SUPPORTED_TILES_PRE_90 = Set.of(
            "Chest", "Sign", "Furnace", "MobSpawner", "FlowerPot",
            "BrewingStand", "EnchantTable", "Cauldron", "Hopper",
            "Dropper", "Dispenser", "DaylightDetector", "Comparator",
            "ItemFrame", "PistonArm", "Skull", "Music"
    );

    private static final Set<String> SUPPORTED_TILES_90_91 = Set.of(
            "Chest", "Sign", "Furnace", "MobSpawner", "FlowerPot",
            "BrewingStand", "EnchantTable", "Cauldron", "Hopper",
            "Dropper", "Dispenser", "DaylightDetector", "Comparator",
            "ItemFrame", "PistonArm", "Skull", "Music", "Beacon"
    );

    private static final Set<String> SUPPORTED_TILES_92_102 = Set.of(
            "Chest", "Sign", "Furnace", "MobSpawner", "FlowerPot",
            "BrewingStand", "EnchantTable", "Cauldron", "Hopper",
            "Dropper", "Dispenser", "DaylightDetector", "Comparator",
            "ItemFrame", "PistonArm", "Skull", "Music",
            "Beacon", "EnderChest", "EndGateway"
    );

    private static final Set<String> SUPPORTED_TILES_105_109 = Set.of(
            "Chest", "Sign", "Furnace", "MobSpawner", "FlowerPot",
            "BrewingStand", "EnchantTable", "Cauldron", "Hopper",
            "Dropper", "Dispenser", "DaylightDetector", "Comparator",
            "ItemFrame", "PistonArm", "Skull", "Music",
            "Beacon", "EnderChest", "EndGateway", "CommandBlock"
    );

    private static final Set<String> SUPPORTED_TILES_110_112 = Set.of(
            "Chest", "Sign", "Furnace", "MobSpawner", "FlowerPot",
            "BrewingStand", "EnchantTable", "Cauldron", "Hopper",
            "Dropper", "Dispenser", "DaylightDetector", "Comparator",
            "ItemFrame", "PistonArm", "Skull", "Music",
            "Beacon", "EnderChest", "EndGateway", "CommandBlock",
            "ShulkerBox", "Bed"
    );

    private LegacyNbtConverter() {
    }

    /**
     * Lee un payload NetworkLittleEndianNBT (con 1 byte version prefix en slots >= 1.12 cuando len=0xFFFF)
     * o raw NetworkLittleEndianNBT, avanzando el puntero de {@code in}, y devuelve su equivalente en LittleEndianNBT.
     */
    public static byte[] convertNetworkNbtStreamSlice(LegacyStream in, boolean withSlotVersionByte) {
        if (in == null || in.remaining() <= 0) {
            return new byte[0];
        }
        int startPos = in.position();
        try {
            if (withSlotVersionByte) {
                int ver = in.readByte();
                if (ver <= 0) {
                    return new byte[0];
                }
            }
            LegacyStream leOut = LegacyStream.writer(64);
            if (transcodeRootTag(in, leOut, true, false)) {
                return leOut.toByteArray();
            }
        } catch (RuntimeException ignored) {
            // Rebobinar si el stream no era NBT valido
            in.position(startPos);
        }
        return new byte[0];
    }

    /**
     * Convierte un bloque de multiples CompoundTags concatenados (tile entities al final de un chunk v113)
     * desde NetworkLittleEndianNBT al formato esperado por {@code dst}, eliminando tile entities no soportados.
     */
    public static byte[] convertChunkTileEntities(byte[] v113Tiles, LegacyProtocol dst) {
        if (v113Tiles == null || v113Tiles.length == 0) {
            return new byte[0];
        }
        ByteArrayInputStream bais = new ByteArrayInputStream(v113Tiles);
        LegacyStream out = LegacyStream.writer(v113Tiles.length);
        boolean writeNetworkNbt = !dst.isBefore90();

        while (bais.available() > 0) {
            try {
                Tag parsed = NBTIO.readTag(bais, ByteOrder.LITTLE_ENDIAN, true);
                if (!(parsed instanceof CompoundTag compound)) {
                    break;
                }
                CompoundTag sanitized = sanitizeTileCompound(compound, dst);
                if (sanitized == null) {
                    continue;
                }
                byte[] encoded = NBTIO.write(sanitized, ByteOrder.LITTLE_ENDIAN, writeNetworkNbt);
                out.writeBytes(encoded);
            } catch (IOException e) {
                break;
            }
        }
        return out.toByteArray();
    }


    /**
     * Igual que {@link #convertChunkTileEntities(byte[], LegacyProtocol)} pero envuelve los
     * compounds en un TAG_List raiz. Los clientes 0.11 de era leen los tiles del chunk como
     * lista (PocketMine 1.5 McRegion/Genisys 0.12: NBT::setData($list)), no como compounds
     * concatenados; enviarlos concatenados hacia que el cliente 0.11 crasheara al cargar el chunk.
     */
    public static byte[] convertChunkTileEntitiesAsList(byte[] v113Tiles, LegacyProtocol dst) {
        if (v113Tiles == null || v113Tiles.length == 0) {
            return new byte[0];
        }
        ByteArrayInputStream bais = new ByteArrayInputStream(v113Tiles);
        ListTag<CompoundTag> list = new ListTag<>();
        while (bais.available() > 0) {
            try {
                Tag parsed = NBTIO.readTag(bais, ByteOrder.LITTLE_ENDIAN, true);
                if (!(parsed instanceof CompoundTag compound)) {
                    break;
                }
                CompoundTag sanitized = sanitizeTileCompound(compound, dst);
                if (sanitized != null) {
                    list.add(sanitized);
                }
            } catch (IOException e) {
                break;
            }
        }
        if (list.isEmpty()) {
            return new byte[0];
        }
        try {
            return NBTIO.write(list, ByteOrder.LITTLE_ENDIAN, false);
        } catch (IOException e) {
            return new byte[0];
        }
    }

    /**
     * Convierte y sanitiza el CompoundTag de un BlockEntityDataPacket (0x38 -> 0x32) para {@code dst}.
     * Retorna {@code null} si el tile entity no existe en la version destino y el paquete debe suprimirse.
     */
    public static byte[] convertSingleBlockEntity(byte[] v113Nbt, LegacyProtocol dst) {
        if (v113Nbt == null || v113Nbt.length == 0) {
            return null;
        }
        try (ByteArrayInputStream bais = new ByteArrayInputStream(v113Nbt)) {
            Tag parsed = NBTIO.readTag(bais, ByteOrder.LITTLE_ENDIAN, true);
            if (!(parsed instanceof CompoundTag compound)) {
                return null;
            }
            CompoundTag sanitized = sanitizeTileCompound(compound, dst);
            if (sanitized == null) {
                return null;
            }
            return NBTIO.write(sanitized, ByteOrder.LITTLE_ENDIAN, !dst.isBefore90());
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Sanitiza el CompoundTag de un item (slot NBT, siempre LittleEndianNBT en v113 y 0.15-1.1.0).
     */
    public static byte[] sanitizeItemNbt(byte[] littleEndianNbt, LegacyProtocol dst) {
        if (littleEndianNbt == null || littleEndianNbt.length == 0) {
            return new byte[0];
        }
        try (ByteArrayInputStream bais = new ByteArrayInputStream(littleEndianNbt)) {
            Tag parsed = NBTIO.readTag(bais, ByteOrder.LITTLE_ENDIAN, false);
            if (!(parsed instanceof CompoundTag compound)) {
                return new byte[0];
            }
            CompoundTag copy = compound.copy();
            sanitizeItemCompoundInPlace(copy, dst);
            if (copy.isEmpty()) {
                return new byte[0];
            }
            return NBTIO.write(copy, ByteOrder.LITTLE_ENDIAN, false);
        } catch (IOException e) {
            return new byte[0];
        }
    }

    public static CompoundTag sanitizeTileCompound(CompoundTag source, LegacyProtocol dst) {
        if (source == null) {
            return null;
        }
        String tileId = source.getString("id");
        if (tileId == null || tileId.isEmpty()) {
            return null;
        }
        if (dst.getProtocol() == 27) {
            // 0.11 usa un NBT minimo: id, x, y, z + Items/Text1-4/BurnTime.
            // Se descartan tags modernos (Findable, isMovable, etc.) que el cliente de era
            // puede no tolerar; los cofres/hornos se envian vacios para evitar items modernos.
            if (!SUPPORTED_TILES_011.contains(tileId)) {
                // La era 0.11 solo conoce Chest/Sign/Furnace (Nukkit-Retro ProtocolInfo27):
                // cualquier otro tile se suprime antes que enviar un compound desconocido.
                return null;
            }
            CompoundTag clean11 = new CompoundTag();
            clean11.putString("id", tileId);
            clean11.putInt("x", source.getInt("x"));
            clean11.putInt("y", source.getInt("y"));
            clean11.putInt("z", source.getInt("z"));
            if ("Chest".equals(tileId) || "Furnace".equals(tileId)) {
                clean11.putList(new ListTag<CompoundTag>("Items"));
            }
            if ("Furnace".equals(tileId)) {
                clean11.putShort("BurnTime", (short) 0);
                clean11.putShort("CookTime", (short) 0);
            }
            if ("Sign".equals(tileId)) {
                // Conservar el texto del letrero: vaciarlo hacia que el cliente 0.11
                // mostrara letreros en blanco y podia desincronizar el NBT del tile.
                clean11.putString("Text1", source.getString("Text1"));
                clean11.putString("Text2", source.getString("Text2"));
                clean11.putString("Text3", source.getString("Text3"));
                clean11.putString("Text4", source.getString("Text4"));
            }
            return clean11;
        }

        if (dst.isBefore80()) {
            if (!SUPPORTED_TILES_PRE_80.contains(tileId)) {
                return null;
            }
        } else if (dst.isBefore90()) {
            if (!SUPPORTED_TILES_PRE_90.contains(tileId)) {
                return null;
            }
        } else if (dst.isBefore92()) {
            if (!SUPPORTED_TILES_90_91.contains(tileId)) {
                return null;
            }
        } else if (dst.getProtocol() < 105) {
            if (!SUPPORTED_TILES_92_102.contains(tileId)) {
                return null;
            }
        } else if (dst.isBefore110()) {
            if (!SUPPORTED_TILES_105_109.contains(tileId)) {
                return null;
            }
        } else if (dst.needsTranslation()) {
            if (!SUPPORTED_TILES_110_112.contains(tileId)) {
                return null;
            }
        }

        CompoundTag clean = source.copy();
        if ("Skull".equals(tileId) && dst.isBefore92()) {
            byte skullType = (byte) clean.getByte("SkullType");
            if (skullType > 4 || skullType < 0) {
                clean.putByte("SkullType", 0);
            }
        } else if ("Skull".equals(tileId) && dst.needsTranslation()) {
            byte skullType = (byte) clean.getByte("SkullType");
            if (skullType > 5 || skullType < 0) {
                clean.putByte("SkullType", 0);
            }
        }

        if ("MobSpawner".equals(tileId) && clean.contains("EntityId")) {
            int rawMobId = clean.getInt("EntityId");
            int mappedMob = LegacyContentMapper.mapEntityTypeOutbound(rawMobId, dst);
            clean.putInt("EntityId", mappedMob >= 0 ? mappedMob : 32);
        }

        if ("FlowerPot".equals(tileId) && clean.contains("item")) {
            int rawItem = clean.getShort("item");
            if (rawItem > 0) {
                int packed = LegacyContentMapper.mapBlockAndMeta(rawItem, clean.getInt("mData"), dst);
                clean.putShort("item", (packed >>> 8) & 0xFF);
                clean.putInt("mData", packed & 0x0F);
            }
        }

        if ("ItemFrame".equals(tileId) && clean.contains("Item") && clean.get("Item") instanceof CompoundTag itemTag) {
            if (dst.needsTranslation() && itemTag.get("map_uuid") instanceof LongTag mapUuidLong) {
                long v = mapUuidLong.data;
                itemTag.remove("map_uuid");
                itemTag.putString("map_uuid", Long.toString(v));
            }
            sanitizeNestedSerializedItem(itemTag, dst);
            if (!itemTag.contains("id") || itemTag.getShort("id") <= 0) {
                clean.remove("Item");
            }
        }

        if (clean.contains("Items") && clean.get("Items") instanceof ListTag<?> itemsList) {
            for (int i = 0; i < itemsList.size(); i++) {
                if (itemsList.get(i) instanceof CompoundTag itemTag) {
                    sanitizeNestedSerializedItem(itemTag, dst);
                }
            }
        }
        return clean;
    }

    private static void sanitizeNestedSerializedItem(CompoundTag itemTag, LegacyProtocol dst) {
        if (itemTag == null || !itemTag.contains("id")) {
            return;
        }
        int id = itemTag.getShort("id");
        int meta = itemTag.getShort("Damage");
        int count = itemTag.getByte("Count") & 0xFF;
        // Items embebidos en NBT de tiles (ItemFrame "Item", listas "Items"): esta ruta se
        // serializa con NBTIO.putItemHelper (id/damage crudos) y NO pasa por
        // BinaryStream.putSlotV113 (BinaryStream.java:1608-1612), por lo que los ids/metas
        // inexistentes en 1.1.0 NO quedan cubiertos por el core de Nukkit-MOT y se siguen
        // excluyendo aqui (ver LegacyContentMapper.isItemExistentInV113).
        if (!LegacyContentMapper.isItemExistentInV113(id, meta)) {
            itemTag.putShort("id", 0);
            itemTag.putShort("Damage", 0);
            itemTag.putByte("Count", 0);
            itemTag.remove("tag");
            return;
        }
        LegacyStream.LegacySlot mapped = LegacyContentMapper.mapSlotOutbound(
                new LegacyStream.LegacySlot(id, meta, Math.max(1, count), new byte[0], new String[0], new String[0]),
                dst,
                false
        );
        if (mapped == null || mapped.id() <= 0) {
            itemTag.putShort("id", 0);
            itemTag.putShort("Damage", 0);
            itemTag.putByte("Count", 0);
            itemTag.remove("tag");
            return;
        }
        itemTag.putShort("id", mapped.id());
        itemTag.putShort("Damage", Math.max(0, mapped.meta()));
        if (itemTag.contains("tag") && itemTag.get("tag") instanceof CompoundTag inner) {
            sanitizeItemCompoundInPlace(inner, dst);
            if (inner.isEmpty()) {
                itemTag.remove("tag");
            }
        }
    }

    private static void sanitizeItemCompoundInPlace(CompoundTag tag, LegacyProtocol dst) {
        if (dst.isBefore110()) {
            tag.remove("CanPlaceOn");
            tag.remove("CanDestroy");
        }
        if (dst.needsTranslation()) {
            tag.remove("Fireworks");
            tag.remove("FireworksItem");
            tag.remove("CustomColor");
            tag.remove("customColor");

            // Limitar enchantment IDs: <= 24 en < 110, <= 26 en 110..112 (MySoft 110 creative)
            int maxEnchantId = dst.isBefore110() ? 24 : 26;
            if (tag.contains("ench") && tag.get("ench") instanceof ListTag<?> enchList) {
                @SuppressWarnings("unchecked")
                ListTag<CompoundTag> filtered = new ListTag<>("ench");
                for (int i = 0; i < enchList.size(); i++) {
                    if (enchList.get(i) instanceof CompoundTag e) {
                        short eid = (short) e.getShort("id");
                        short lvl = (short) Math.max(1, Math.min(10, e.getShort("lvl")));
                        if (eid >= 0 && eid <= maxEnchantId) {
                            CompoundTag copy = new CompoundTag();
                            copy.put("id", new ShortTag("id", eid));
                            copy.put("lvl", new ShortTag("lvl", lvl));
                            filtered.add(copy);
                        }
                    }
                }
                if (filtered.size() == 0) {
                    tag.remove("ench");
                } else {
                    tag.putList(filtered);
                }
            }

            if (tag.contains("map_uuid") && tag.get("map_uuid") instanceof LongTag lt) {
                long val = lt.data;
                tag.remove("map_uuid");
                tag.put("map_uuid", new StringTag("map_uuid", Long.toString(val)));
            }
        }
        if (dst.isBefore90()) {
            tag.remove("RepairCost");
            if (tag.contains("display") && tag.get("display") instanceof CompoundTag display) {
                if (display.contains("Name")) {
                    String name = display.getString("Name");
                    if (name.length() > 64) {
                        display.put("Name", new StringTag("Name", name.substring(0, 64)));
                    }
                }
                if (display.contains("Lore")) {
                    display.remove("Lore");
                }
            }
            if (tag.contains("BlockEntityTag")) {
                tag.remove("BlockEntityTag");
            }
        }
    }

    /**
     * Quita "Colors" (el PNG cache del render del lado servidor de Nukkit-MOT) del NBT de un
     * item mapa en el wire hacia clientes 0.14/0.15. El cliente 0.14.3 real jamas lo lee del
     * item: MapItem::getMapId solo hace getString("map_uuid") (libminecraftpe.so 0x0051DA21) y
     * el mapa se renderiza desde MapItemSavedData del Level (que llega por el datapacket de
     * mapa), nunca desde el NBT del item; el servidor vanilla de la era nunca lo envio (slots
     * de decenas de bytes).
     * <p>
     * Sin esto, en cuanto el mapa tiene imagen renderizada (MapInfoRequestProcessor ->
     * renderMap -> setImage) el NBT del item crece a ~10-40KB: el eco del MobEquipment
     * inbound re-serializa el NBT del item con Item::writeUserData, que escribe la longitud
     * del string interno con ldrsh (short CON SIGNO, libminecraftpe.so 0x00519CE6) — al cruzar
     * 32767 el prefijo LShort se vuelve negativo y todo lector con signo del wire pierde el
     * NBT. Es copia defensiva: ante cualquier fallo de parseo devuelve el NBT original.
     */
    /**
     * Inversa de la conversion outbound LongTag -> StringTag de la era 0.14.x (41-70). El
     * cliente 0.14.3 envia map_uuid como StringTag decimal (libminecraftpe.so MapItem::getMapId
     * 0x00666fd0 lee getString("map_uuid") y parsea el decimal; MapItem::setItemInstanceInfo
     * 0x00667c20 lo escribe con putString), pero el nucleo v113 espera LongTag
     * (Nukkit-MOT ItemMap.getMapId -> CompoundTag.getLong). Sin esta normalizacion el ItemMap
     * vivo queda envenenado y MapInfoRequestPacket lanza ClassCastException. Devuelve la
     * referencia original si no hay StringTag numerico; ante parseo invalido no toca nada.
     */
    public static byte[] normalizeMapUuidToLong(byte[] littleEndianNbt) {
        if (littleEndianNbt == null || littleEndianNbt.length == 0) {
            return littleEndianNbt == null ? new byte[0] : littleEndianNbt;
        }
        try (ByteArrayInputStream bais = new ByteArrayInputStream(littleEndianNbt)) {
            Tag parsed = NBTIO.readTag(bais, ByteOrder.LITTLE_ENDIAN, false);
            if (!(parsed instanceof CompoundTag compound)
                    || !(compound.get("map_uuid") instanceof StringTag mapUuidStr)) {
                return littleEndianNbt;
            }
            long value;
            try {
                value = Long.parseLong(mapUuidStr.data.trim());
            } catch (NumberFormatException nfe) {
                return littleEndianNbt;
            }
            CompoundTag copy = compound.copy();
            copy.remove("map_uuid");
            copy.putLong("map_uuid", value);
            return NBTIO.write(copy, ByteOrder.LITTLE_ENDIAN, false);
        } catch (IOException | RuntimeException e) {
            return littleEndianNbt;
        }
    }

    public static byte[] stripMapColors(byte[] littleEndianNbt) {
        if (littleEndianNbt == null || littleEndianNbt.length == 0) {
            return littleEndianNbt == null ? new byte[0] : littleEndianNbt;
        }
        try (ByteArrayInputStream bais = new ByteArrayInputStream(littleEndianNbt)) {
            Tag parsed = NBTIO.readTag(bais, ByteOrder.LITTLE_ENDIAN, false);
            if (!(parsed instanceof CompoundTag compound) || compound.get("Colors") == null) {
                return littleEndianNbt;
            }
            CompoundTag copy = compound.copy();
            copy.remove("Colors");
            return NBTIO.write(copy, ByteOrder.LITTLE_ENDIAN, false);
        } catch (IOException | RuntimeException e) {
            return littleEndianNbt;
        }
    }

    /**
     * Garantiza que el map_uuid de un slot de mapa salga como StringTag decimal en el wire hacia
     * la familia 0.14 (protocolos 41-70). El cliente real 0.14.3 lee el id del mapa con
     * MapItem::getMapId = atol(getString("map_uuid")) (libminecraftpe.so 0x0051DA21: lookup del
     * tag por nombre + parseo decimal base 10; ante LongTag la busqueda por nombre falla y el
     * id se resuelve a -1), por lo que el reemplazo Long->String es obligatorio en ese rango.
     * <p>
     * Ambito: solo aplica al flujo de supervivencia en la practica — los mapas de la lista
     * creativa de la era viajan sin map_uuid (inventario creativo desnudo), asi que en creativo
     * esto es no-op nativo y el uuid solo existe en el ciclo de inventario/eco de supervivencia.
     * <p>
     * Idempotente y defensiva: devuelve la referencia original si el NBT ya es canonico de la
     * era (StringTag ya presente o sin map_uuid) o si el parseo falla; ante LongTag reescribe
     * una copia con StringTag decimal. Es el cinturon de seguridad del cuello de botella
     * writeSlot(41-70) y del codificador manual 0.14, independiente de que cada traductor
     * invoque mapSlotOutbound/sanitizeItemNbt.
     */
    public static byte[] ensureMapUuidStringTag(byte[] littleEndianNbt) {
        if (littleEndianNbt == null || littleEndianNbt.length == 0) {
            return littleEndianNbt == null ? new byte[0] : littleEndianNbt;
        }
        try (ByteArrayInputStream bais = new ByteArrayInputStream(littleEndianNbt)) {
            Tag parsed = NBTIO.readTag(bais, ByteOrder.LITTLE_ENDIAN, false);
            if (!(parsed instanceof CompoundTag compound)
                    || !(compound.get("map_uuid") instanceof LongTag mapUuidLong)) {
                return littleEndianNbt;
            }
            CompoundTag copy = compound.copy();
            copy.remove("map_uuid");
            copy.putString("map_uuid", Long.toString(mapUuidLong.data));
            return NBTIO.write(copy, ByteOrder.LITTLE_ENDIAN, false);
        } catch (IOException | RuntimeException e) {
            return littleEndianNbt;
        }
    }

    /**
     * Transcodifica el NBT de un BlockEntityDataPacket entrante desde el formato del cliente legado
     * {@code src} hacia el NetworkLittleEndianNBT canonico v113 que espera Nukkit-MOT
     * (Player.java:6497-6505: NBTIO.read(namedTag, LITTLE_ENDIAN, network=true)).
     * <p>
     * 41-84 envian LittleEndianNBT clasico (strings con Short LE, Int/Long LE fijos; PocketMine-MP
     * 0.14.3/0.15.x Player.php:2820-2821 lee sin flag network) y 90-112 ya envian NBT network
     * (PMMP 0.16 Player.php:2832-2833 con network=true), por lo que la salida de 90-112 es el
     * mismo byte stream (transcodificacion identidad network->network).
     *
     * @return el NBT canonico v113, o {@code null} si el payload no es un CompoundTag raiz valido.
     */
    public static byte[] transcodeBlockEntityNbtToCanonical(byte[] legacyNbt, LegacyProtocol src) {
        if (legacyNbt == null || legacyNbt.length == 0) {
            return null;
        }
        boolean srcNetwork = !src.isBefore90();
        LegacyStream in = LegacyStream.reader(legacyNbt);
        LegacyStream out = LegacyStream.writer(Math.max(16, legacyNbt.length));
        if (!transcodeRootTag(in, out, srcNetwork, true)) {
            return null;
        }
        return out.toByteArray();
    }

    /**
     * Transcodifica directamente un CompoundTag raiz entre formato network y little-endian sin usar NBTIO.
     */
    public static boolean transcodeRootTag(
            LegacyStream in,
            LegacyStream out,
            boolean inNetwork,
            boolean outNetwork
    ) {
        if (in.remaining() <= 0) {
            return false;
        }
        int rootType = in.readByte();
        if (rootType != 10) { // TAG_Compound
            return false;
        }
        out.writeByte(rootType);
        String rootName = readNbtString(in, inNetwork);
        writeNbtString(out, rootName, outNetwork);
        transcodePayload(in, out, rootType, inNetwork, outNetwork, 0);
        return true;
    }

    private static void transcodePayload(
            LegacyStream in,
            LegacyStream out,
            int tagType,
            boolean inNetwork,
            boolean outNetwork,
            int depth
    ) {
        if (depth > MAX_DEPTH) {
            throw new IllegalStateException("NBT depth exceeded");
        }
        switch (tagType) {
            case 0 -> { // TAG_End
            }
            case 1 -> out.writeByte(in.readByte()); // TAG_Byte
            case 2 -> out.writeShortLE(in.readShortLE()); // TAG_Short
            case 3 -> { // TAG_Int
                int v = inNetwork ? in.readVarInt() : in.readIntLE();
                if (outNetwork) {
                    out.writeVarInt(v);
                } else {
                    out.writeIntLE(v);
                }
            }
            case 4 -> { // TAG_Long
                long v = inNetwork ? in.readVarLong() : in.readLongLE();
                if (outNetwork) {
                    out.writeVarLong(v);
                } else {
                    out.writeLongLE(v);
                }
            }
            case 5 -> out.writeIntLE(in.readIntLE()); // TAG_Float
            case 6 -> out.writeLongLE(in.readLongLE()); // TAG_Double
            case 7 -> { // TAG_ByteArray
                int len = inNetwork ? in.readUnsignedVarInt() : in.readIntLE();
                byte[] data = in.readBytes(len);
                if (outNetwork) {
                    out.writeUnsignedVarInt(data.length);
                } else {
                    out.writeIntLE(data.length);
                }
                out.writeBytes(data);
            }
            case 8 -> { // TAG_String
                String s = readNbtString(in, inNetwork);
                writeNbtString(out, s, outNetwork);
            }
            case 9 -> { // TAG_List
                int elemType = in.readByte();
                int count = inNetwork ? in.readVarInt() : in.readIntLE();
                out.writeByte(elemType);
                if (outNetwork) {
                    out.writeVarInt(count);
                } else {
                    out.writeIntLE(count);
                }
                for (int i = 0; i < count; i++) {
                    transcodePayload(in, out, elemType, inNetwork, outNetwork, depth + 1);
                }
            }
            case 10 -> { // TAG_Compound
                while (in.remaining() > 0) {
                    int childType = in.readByte();
                    out.writeByte(childType);
                    if (childType == 0) {
                        break;
                    }
                    String childName = readNbtString(in, inNetwork);
                    writeNbtString(out, childName, outNetwork);
                    transcodePayload(in, out, childType, inNetwork, outNetwork, depth + 1);
                }
            }
            case 11 -> { // TAG_IntArray
                int count = inNetwork ? in.readVarInt() : in.readIntLE();
                if (outNetwork) {
                    out.writeVarInt(count);
                } else {
                    out.writeIntLE(count);
                }
                for (int i = 0; i < count; i++) {
                    int v = inNetwork ? in.readVarInt() : in.readIntLE();
                    if (outNetwork) {
                        out.writeVarInt(v);
                    } else {
                        out.writeIntLE(v);
                    }
                }
            }
            case 12 -> { // TAG_LongArray
                int count = inNetwork ? in.readVarInt() : in.readIntLE();
                if (outNetwork) {
                    out.writeVarInt(count);
                } else {
                    out.writeIntLE(count);
                }
                for (int i = 0; i < count; i++) {
                    long v = inNetwork ? in.readVarLong() : in.readLongLE();
                    if (outNetwork) {
                        out.writeVarLong(v);
                    } else {
                        out.writeLongLE(v);
                    }
                }
            }
            default -> throw new IllegalArgumentException("Unknown NBT tag type: " + tagType);
        }
    }

    private static String readNbtString(LegacyStream in, boolean network) {
        int len = network ? in.readUnsignedVarInt() : in.readShortLE();
        if (len <= 0) {
            return "";
        }
        return new String(in.readBytes(len), StandardCharsets.UTF_8);
    }

    private static void writeNbtString(LegacyStream out, String s, boolean network) {
        byte[] bytes = (s == null ? "" : s).getBytes(StandardCharsets.UTF_8);
        if (network) {
            out.writeUnsignedVarInt(bytes.length);
        } else {
            out.writeShortLE(bytes.length);
        }
        out.writeBytes(bytes);
    }
}
