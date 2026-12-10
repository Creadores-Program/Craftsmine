package org.CreadoresProgram.Craftsmine.lang;

import cn.nukkit.utils.Config;
import cn.nukkit.utils.ConfigSection;

import java.io.InputStream;
import java.util.Locale;

/**
 * Lector de mensajes de consola y comandos desde {@code src/main/resources/lang/*.yml}.
 *
 * <p>Lee directamente del recurso empaquetado en cada solicitud, sin guardar
 * traducciones en memoria: no existen mapas de mensajes estaticos, ni caches de
 * archivos parseados, ni estructuras persistentes en campos de instancia/clase.
 * El unico estado guardado es el codigo de idioma configurado en config.yml
 * (un valor de configuracion, igual que el resto de campos de CraftsmineConfig),
 * de modo que no se retiene ninguna referencia al plugin ni a las traducciones.
 *
 * <p>La lectura usa {@code getClass().getClassLoader().getResourceAsStream(...)},
 * equivalente exacto de {@code PluginBase.getResource(...)} de Nukkit-MOT
 * (PluginBase.java:185-187: {@code this.getClass().getClassLoader().getResourceAsStream(filename)}),
 * con try-with-resources para cerrar el stream siempre.
 *
 * <p>Cadena de resolucion: idioma configurado en config.yml -> {@link #FALLBACK_LANGUAGE}
 * ("en") -> la clave literal. Nunca lanza excepciones: cualquier fallo (archivo
 * ausente, YAML invalido, clave faltante) degrada al respaldo sin romper el
 * arranque ni la ejecucion.
 *
 * <p>Los marcadores de posicion son {0}, {1}, ... (sustitucion secuencial simple).
 */
public final class CraftsmineLang {

    /** Idioma de respaldo cuando el configurado no existe en lang/ o falta una clave. */
    public static final String FALLBACK_LANGUAGE = "en";

    /** Idioma por defecto seguro si config.yml no define "language". */
    public static final String DEFAULT_LANGUAGE = "es";

    /** Codigo de idioma normalizado actual (valor de config.yml; NO es una traduccion). */
    private static volatile String language = DEFAULT_LANGUAGE;

    private CraftsmineLang() {
    }

    /**
     * Fija el idioma activo. Acepta variantes de escritura (zh-cn, zh_cn, ZH_CN)
     * y las normaliza al nombre de archivo empaquetado (zh_CN).
     */
    public static void setLanguage(String configured) {
        language = normalize(configured);
    }

    /** Codigo de idioma normalizado actualmente activo. */
    public static String getLanguage() {
        return language;
    }

    /** Comprueba sin leer el archivo que el idioma activo exista en lang/. */
    public static boolean isLanguageAvailable() {
        return CraftsmineLang.class.getClassLoader().getResource("lang/" + language + ".yml") != null;
    }

    /**
     * Devuelve el mensaje traducido para la clave, sustituyendo {0}, {1}, ... por args.
     * Respaldo: idioma activo -> "en" -> clave literal. Nunca retorna null.
     */
    public static String tr(String key, Object... args) {
        String lang = language;
        String template = readTemplate(lang, key);
        if (template == null && !FALLBACK_LANGUAGE.equals(lang)) {
            template = readTemplate(FALLBACK_LANGUAGE, key);
        }
        if (template == null) {
            return key;
        }
        if (args == null || args.length == 0) {
            return template;
        }
        String result = template;
        for (int i = 0; i < args.length; i++) {
            result = result.replace("{" + i + "}", String.valueOf(args[i]));
        }
        return result;
    }

    /**
     * Abre, parsea y cierra lang/&lt;langCode&gt;.yml buscando la clave.
     * El objeto Config es local al metodo: nada queda en memoria tras retornar.
     */
    private static String readTemplate(String langCode, String key) {
        try (InputStream in = CraftsmineLang.class.getClassLoader().getResourceAsStream("lang/" + langCode + ".yml")) {
            if (in == null) {
                return null;
            }
            Config cfg = new Config(Config.YAML);
            cfg.loadFromStream(in);
            ConfigSection section = cfg.getRootSection();
            if (section == null) {
                return null;
            }
            Object value = section.get(key);
            if (value == null) {
                return null;
            }
            String text = String.valueOf(value);
            return text.isBlank() ? null : text;
        } catch (Exception any) {
            return null;
        }
    }

    /**
     * Normaliza el valor configurado al nombre de archivo empaquetado:
     * recorta, pasa a minusculas, convierte '-' en '_' y, si hay region,
     * la pasa a mayusculas (zh-cn / zh_cn / ZH_CN -> zh_CN).
     */
    private static String normalize(String configured) {
        if (configured == null) {
            return DEFAULT_LANGUAGE;
        }
        String value = configured.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (value.isEmpty()) {
            return DEFAULT_LANGUAGE;
        }
        int sep = value.indexOf('_');
        if (sep > 0 && sep < value.length() - 1) {
            value = value.substring(0, sep) + '_' + value.substring(sep + 1).toUpperCase(Locale.ROOT);
        }
        return value;
    }
}
