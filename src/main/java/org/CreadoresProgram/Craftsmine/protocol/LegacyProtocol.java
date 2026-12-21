package org.CreadoresProgram.Craftsmine.protocol;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Enumeracion completa de protocolos legados desde 0.15.0 (80) hasta 1.1.x (113).
 * Basada en la matriz de protocolos de MySoft-0.15.x-1.21.x y Nukkit-MOT.
 */
public enum LegacyProtocol {

    PROTOCOL_17(17, "0.9.0", 5, Family.V0_9_10),
    PROTOCOL_18(18, "0.9.5", 5, Family.V0_9_10),
    PROTOCOL_20(20, "0.10.0 - 0.10.5", 5, Family.V0_9_10),
    PROTOCOL_27(27, "0.11.0", 5, Family.V0_11),
    PROTOCOL_28(28, "0.12.0", 6, Family.V0_12),
    PROTOCOL_34(34, "0.12.3", 6, Family.V0_12),
    PROTOCOL_37(37, "0.13.0", 6, Family.V0_13),
    PROTOCOL_38(38, "0.13.1", 6, Family.V0_13),
    PROTOCOL_39(39, "0.13.2", 6, Family.V0_13),
    PROTOCOL_41(41, "0.14.0 beta", 6, Family.V0_14),
    PROTOCOL_42(42, "0.14.0 beta", 6, Family.V0_14),
    PROTOCOL_43(43, "0.14.0 beta", 6, Family.V0_14),
    PROTOCOL_44(44, "0.14.0 beta", 6, Family.V0_14),
    PROTOCOL_45(45, "0.14.0", 6, Family.V0_14),
    PROTOCOL_46(46, "0.14.1", 6, Family.V0_14),
    PROTOCOL_60(60, "0.14.2", 6, Family.V0_14),
    PROTOCOL_70(70, "0.14.3", 6, Family.V0_14),
    PROTOCOL_80(80, "0.15.0 alpha", 7, Family.V0_15),
    PROTOCOL_81(81, "0.15.0 - 0.15.3", 7, Family.V0_15),
    PROTOCOL_82(82, "0.15.4 - 0.15.8", 7, Family.V0_15),
    PROTOCOL_83(83, "0.15.9", 7, Family.V0_15),
    PROTOCOL_84(84, "0.15.10", 7, Family.V0_15),
    PROTOCOL_90(90, "0.15.90 / 0.16.0", 8, Family.V0_16),
    PROTOCOL_91(91, "0.16.0 - 0.17.0", 8, Family.V0_16),
    PROTOCOL_92(92, "1.0.0.0 - 1.0.0.1", 8, Family.V1_0_0),
    PROTOCOL_100(100, "1.0.0 - 1.0.2", 8, Family.V1_0_0),
    PROTOCOL_101(101, "1.0.3 - 1.0.4.0", 8, Family.V1_0_0),
    PROTOCOL_102(102, "1.0.4", 8, Family.V1_0_4),
    PROTOCOL_105(105, "1.0.5 - 1.0.6.0", 8, Family.V1_0_5),
    PROTOCOL_106(106, "1.0.6", 8, Family.V1_0_5),
    PROTOCOL_107(107, "1.0.7 - 1.0.9", 8, Family.V1_0_5),
    PROTOCOL_110(110, "1.1.0.0 - 1.1.0.5", 8, Family.V1_1_0_EARLY),
    PROTOCOL_111(111, "1.1.0.8", 8, Family.V1_1_0_EARLY),
    PROTOCOL_112(112, "1.1.0.9", 8, Family.V1_1_0_EARLY),
    PROTOCOL_113(113, "1.1.0 - 1.1.7", 8, Family.V1_1_0);

    public enum Family {
        /**
         * 0.9.0 - 0.10.5 (RakNet 5, sin BatchPacket: cada paquete viaja como frame RakNet propio,
         * IDs 0x82..0xbb, eids int32BE, rotaciones en bytes y slots short/byte/short).
         * Referencia: NostalgiaCore 0.9.5 (ProtocolInfo::CURRENT_PROTOCOL = 18) y su rama 0.10.5 (20).
         */
        V0_9_10,
        /** 0.11.0 (RakNet 5, batch 0xb1, IDs 0x82..0xb0, sin wrapper 0x8e) */
        V0_11,
        /** 0.12.0 - 0.12.3 (batch 0x92, IDs base 0x8f, sub-paquetes sin prefijo) */
        V0_12,
        /** 0.13.0 - 0.13.2 (batch 0x92, IDs base 0x8f, sub-paquetes con prefijo int32BE) */
        V0_13,
        /** 0.14.0 - 0.14.3 (RakNet 6, wrapper 0x8e desde 45, batch 0x92, IDs 0x8f..0xcb, UUID BE) */
        V0_14,
        /** 0.15.0 - 0.15.10 (RakNet 7, sin VarInts, sin ResourcePacks, chunks 128-col) */
        V0_15,
        /** 0.15.90 - 0.17.0 (RakNet 8, VarInts iniciales, IDs v91, chunks order + ARGB) */
        V0_16,
        /** 1.0.0 - 1.0.4.0 (SubChunks XZY, IDs v100, Batch prefijo 0x06) */
        V1_0_0,
        /** 1.0.4 (IDs v102) */
        V1_0_4,
        /** 1.0.5 - 1.0.9 (IDs v105) */
        V1_0_5,
        /** 1.1.0.0 - 1.1.0.9 (IDs v110, Login sin compresion, Batch sin 0x06) */
        V1_1_0_EARLY,
        /** 1.1.0 - 1.1.7 (Canonico v113 en Nukkit-MOT) */
        V1_1_0
    }

    public static final int MIN_LEGACY_PROTOCOL = 17;
    public static final int CANONICAL_NUKKIT_PROTOCOL = 113;

    private static final List<LegacyProtocol> ALL = Collections.unmodifiableList(Arrays.asList(values()));

    private final int protocol;
    private final String mcVersion;
    private final int rakNetVersion;
    private final Family family;

    LegacyProtocol(int protocol, String mcVersion, int rakNetVersion, Family family) {
        this.protocol = protocol;
        this.mcVersion = mcVersion;
        this.rakNetVersion = rakNetVersion;
        this.family = family;
    }

    public int getProtocol() {
        return protocol;
    }

    public String getMcVersion() {
        return mcVersion;
    }

    public int getRakNetVersion() {
        return rakNetVersion;
    }

    public Family getFamily() {
        return family;
    }

    /** Familia 0.9.x-0.10.x: protocolo sin BatchPacket y con eids/slots de 32 bits. */
    public boolean isV09Family() {
        return family == Family.V0_9_10;
    }

    public boolean isBefore0140() {
        return protocol < 45;
    }

    /**
     * Indica si esta era antepone el wrapper 0x8e a cada paquete. Solo 0.14.0+ (45+).
     * En 0.11.x 0x8e es MoveEntityAbsolute y 0.12/0.13 no usan wrapper.
     */
    public boolean usesWrapper8e() {
        return protocol >= 45;
    }

    public boolean isBefore0132() {
        return protocol < 39;
    }

    public boolean isBefore0131() {
        return protocol < 38;
    }

    public boolean isBefore0130() {
        return protocol < 37;
    }

    public boolean isBefore80() {
        return protocol < 80;
    }

    public boolean isBefore90() {
        return protocol < 90;
    }

    public boolean isBefore92() {
        return protocol < 92;
    }

    public boolean isBefore110() {
        return protocol < 110;
    }

    public boolean needsTranslation() {
        return protocol >= MIN_LEGACY_PROTOCOL && protocol < CANONICAL_NUKKIT_PROTOCOL;
    }

    public static List<LegacyProtocol> all() {
        return ALL;
    }

    public static boolean isLegacyBridgeRange(int protocol, int minAllowed, int maxAllowed) {
        return protocol >= minAllowed && protocol <= maxAllowed && protocol < CANONICAL_NUKKIT_PROTOCOL;
    }

    public static LegacyProtocol resolve(int protocol) {
        LegacyProtocol best = null;
        for (LegacyProtocol candidate : values()) {
            if (candidate.protocol == protocol) {
                return candidate;
            }
            if (candidate.protocol < protocol) {
                best = candidate;
            }
        }
        return best != null ? best : PROTOCOL_17;
    }
}
