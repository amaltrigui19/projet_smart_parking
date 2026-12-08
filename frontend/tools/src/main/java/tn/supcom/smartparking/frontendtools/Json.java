package tn.supcom.smartparking.frontendtools;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;

/**
 * JSON minimal : GraalVM JS (déjà une dépendance du module, pour tester les fichiers JS du
 * frontend) fournit aussi un analyseur JSON éprouvé, plutôt que d'en écrire un à la main ou
 * d'ajouter une dépendance (Jackson...) à un outil de développement local.
 */
final class Json {

    private Json() {
    }

    /**
     * Un moteur GraalVM n'autorise qu'un seul thread à la fois (serveur de test local, pas
     * besoin de plus) : tout ce qui touche une Value issue de ce contexte (analyse, lecture de
     * champs, validation, sérialisation) doit se faire en tenant ce verrou.
     */
    static final Object LOCK = new Object();

    static final Context CTX = Context.newBuilder("js")
        .option("engine.WarnInterpreterOnly", "false")
        .build();

    /** Analyse un texte JSON. Lève une PolyglotException (RuntimeException) si le texte est invalide. Tenir LOCK. */
    static Value parse(String text) {
        return CTX.eval("js", "JSON").getMember("parse").execute(text);
    }

    /** Sérialise une Value JS (ou toute valeur hôte convertible) en JSON indenté, lisible par un humain. Tenir LOCK. */
    static String stringify(Object value) {
        Value json = CTX.eval("js", "JSON");
        Value result = json.getMember("stringify").execute(value, null, 2);
        return result.isNull() ? "null" : result.asString();
    }

    /** Échappe une chaîne pour l'insérer telle quelle dans un littéral JSON (avec ses guillemets). */
    static String quote(String s) {
        StringBuilder out = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        return out.append('"').toString();
    }
}
