# =============================================================================
# proguard.pro — CraftsmineNKM (generación del artefacto -min)
# =============================================================================
# Reglas de ProGuard para producir CraftsmineNKM-min.jar. Lo invoca
# proguard-maven-plugin en la fase <package>, inmediatamente después de que
# maven-jar-plugin deja el .jar original en target/. El .jar original nunca
# se modifica ni se elimina: ProGuard solo lo lee.
#
# Reparto de responsabilidades (proguard-maven-plugin 2.7.0 / ProGuard 7.7.0):
#   * El plugin inyecta automáticamente en la línea de órdenes:
#       -injars     target/CraftsmineNKM.jar          (config <injar>)
#       -outjars    target/CraftsmineNKM-min.jar      (config <outjar>)
#       -libraryjars <dependencias provided/compile>  (Nukkit-MOT, netty,
#                    RakNet, slf4j... vía includeDependency=true)
#       -libraryjars ${java.home}/jmods/java.base.jmod (config <libs> en pom)
#       -printmapping target/proguard_map.txt         (mappingFileName)
#   * Este archivo aporta el resto: keeps de API, atributos, pipeline de
#     optimización y -dontwarn acotados.
#
# Política de compatibilidad:
#   La superficie public/protected de org.CreadoresProgram.Craftsmine.** es un
#   contrato con Nukkit-MOT y con plugins de terceros, y se conserva nombre a
#   nombre (clases, constructores, métodos, campos, anotaciones y genéricos).
#   Lo que no es API (private / package-private) se encoge, se inlined y se
#   ofusca: de ahí sale el ahorro de tamaño, sin riesgo para la compatibilidad.
# =============================================================================


# -----------------------------------------------------------------------------
# 1. Atributos que deben sobrevivir al procesado
# -----------------------------------------------------------------------------
# *Annotation*    -> @EventHandler es una anotación RUNTIME: sin este atributo
#                    Nukkit no vería los listeners al registrarlos, y las
#                    anotaciones de la API pública desaparecerían.
# Signature       -> genéricos de la API (Collection<LegacySessionState>,
#                    Map<InetSocketAddress,...>): sin Signature, la reflexión
#                    genérica y los compiladores de terceros romperían tipos.
# InnerClasses /
# EnclosingMethod -> necesarios para las inner classes públicas de la API
#                    (PacketTranslator.OutboundResult, LegacyProtocol.Family,
#                    PerformanceMetrics.Snapshot, ...) y getDeclaringClass().
# Exceptions      -> cláusulas `throws` de la API pública.
# SourceFile /
# LineNumberTable -> stacktraces legibles en producción (coste ~1-2%).
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,Exceptions,SourceFile,LineNumberTable


# -----------------------------------------------------------------------------
# 2. Clase principal del plugin (instanciada por reflexión desde plugin.yml)
# -----------------------------------------------------------------------------
# Nukkit-MOT lee plugin.yml y hace Class.forName("org.CreadoresProgram.
# Craftsmine.CraftsmineNKMPlugin") + newInstance(): la clase, su nombre y su
# constructor público sin argumentos son intocables o el plugin no arrancaría.
-keep public class org.CreadoresProgram.Craftsmine.CraftsmineNKMPlugin {
    public <init>(...);
}


# -----------------------------------------------------------------------------
# 3. API pública: clases, constructores y miembros public/protected
# -----------------------------------------------------------------------------
# Cualquier plugin externo puede importar org.CreadoresProgram.Craftsmine.api.
# CraftsmineAPI o las inner classes públicas de los traductores. Se conserva el
# nombre de toda clase pública, sus constructores y todos sus miembros
# public/protected. Lo que NO está listado (private / package-private) queda
# sujeto a optimización y ofuscación: ahí está permitido el ahorro.
-keep public class org.CreadoresProgram.Craftsmine.** {
    public <init>(...);
    public *;
    protected <init>(...);
    protected *;
}


# -----------------------------------------------------------------------------
# 4. Eventos de Nukkit: los @EventHandler se descubren por reflexión
# -----------------------------------------------------------------------------
# Nukkit escanea las clases que implementan Listener y registra por reflexión
# los métodos anotados con @EventHandler (con su anotación, punto 1). ProGuard
# no puede deducirlo del bytecode, así que se conservan explícitamente.
-keepclassmembers class org.CreadoresProgram.Craftsmine.** {
    @cn.nukkit.event.EventHandler <methods>;
}


# -----------------------------------------------------------------------------
# 5. Enums: values() / valueOf() sintetizados por javac
# -----------------------------------------------------------------------------
# LegacyProtocol (y futuros enums) se consulta por valueOf(String) con nombres
# en texto procedentes de configuración; las constantes del enum son campos
# públicos y ya quedan cubiertas por `public *` del punto 3.
-keepclassmembers enum org.CreadoresProgram.Craftsmine.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}


# -----------------------------------------------------------------------------
# 6. Serialización (regla defensiva)
# -----------------------------------------------------------------------------
# Hoy ninguna clase de Craftsmine implementa Serializable, pero esta regla
# evita romper la serialización si se añade alguna en el futuro.
-keepclassmembers class org.CreadoresProgram.Craftsmine.** implements java.io.Serializable {
    static final long serialVersionUID;
    private static final java.io.ObjectStreamField[] serialPersistentFields;
    private void writeObject(java.io.ObjectOutputStream);
    private void readObject(java.io.ObjectInputStream);
    java.lang.Object writeReplace();
    java.lang.Object readResolve();
}


# -----------------------------------------------------------------------------
# 7. Pipeline: shrink + optimize + obfuscate (los tres activos)
# -----------------------------------------------------------------------------
# No hay -dontshrink / -dontoptimize / -dontobfuscate de forma deliberada:
#   shrink    -> elimina clases y miembros no alcanzables;
#   optimize  -> inlined métodos de una sola llamada, propaga constantes y
#                elimina campos write-only;
#   obfuscate -> acorta nombres de miembros private/package-private (las
#                clases públicas ya están protegidas por el punto 3).
-optimizationpasses 3
# Permite a ProGuard ensanchar la visibilidad de miembros internos para poder
# fusionar clases e inlined; jamás toca a los protegidos por -keep.
-allowaccessmodification
# Las eventuales clases internas sin API (package-private) se reagrupan en un
# único paquete para acortar referencias del constant pool.
-repackageclasses org.CreadoresProgram.Craftsmine.internal


# -----------------------------------------------------------------------------
# 8. Warnings y notas: acotados a dependencias externas, nunca globales
# -----------------------------------------------------------------------------
# Solo se silencian paquetes de terceros que ProGuard no necesita seguir de
# principio a fin (los provee el servidor en runtime y como libraryjars no se
# ofuscan). Un problema real en org.CreadoresProgram.** o en cn.nukkit.**
# sigue produciendo warning y rompe el build: no hay -dontwarn global ni
# -ignorewarnings en este archivo.
-dontwarn org.cloudburstmc.netty.**
-dontwarn io.netty.**
-dontwarn org.slf4j.**
-dontwarn com.google.**
# java.base.jmod incluye lib/jrt-fs.jar, que duplica en el classpath las
# clases jdk.internal.jrtfs/jimage ya presentes en classes/ del propio .jmod
# (ProGuard 7.7 no soporta filtros de entrada dentro de .jmod). Son "Note:",
# nunca "Warning:": no ocultan errores reales, solo ese ruido conocido.
-dontnote jdk.internal.jrtfs.**
-dontnote jdk.internal.jimage.**
-dontnote module-info
