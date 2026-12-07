package tn.supcom.smartparking.frontendtools;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Charge un module JS du frontend (ES module : import/export) dans un moteur GraalVM, comme un
 * script classique : ses propres dépendances sont toujours remplacées par les tests (readToken,
 * loadSpots, WebSocket...), donc "import" n'a besoin d'aucune résolution de module réelle.
 */
final class FrontendScripts {

    private FrontendScripts() {
    }

    static Context newJsContext() {
        // Pas de GraalVM natif installé sur les machines de dev / la CI : l'interpréteur de
        // secours (sans JIT) suffit largement pour ces tests, l'avertissement est inutile ici.
        return Context.newBuilder("js").option("engine.WarnInterpreterOnly", "false").build();
    }

    /**
     * Évalue le fichier JS à l'emplacement donné, en retirant les imports et les "export " (les
     * fonctions/const exportées deviennent alors des liaisons visibles de exposeOnGlobal).
     */
    static void load(Context ctx, Path file) throws IOException {
        ctx.eval(Source.newBuilder("js", stripModuleSyntax(Files.readString(file)), file.getFileName().toString()).build());
    }

    /**
     * Retire la syntaxe de module ES ("import ...;", y compris sur plusieurs lignes, et "export ")
     * pour charger le fichier comme un script classique : les tests remplacent toujours les
     * dépendances du module (readToken, loadSpots, WebSocket...), donc "import" n'a besoin
     * d'aucune résolution de module réelle.
     */
    static String stripModuleSyntax(String src) {
        src = src.replaceAll("(?m)^import\\b[\\s\\S]*?;", "");
        src = src.replaceAll("(?m)^export (default )?", "");
        return src;
    }

    /** Rend visibles sur globalThis les liaisons top-level "const"/"class" (les "function" le sont déjà). */
    static void exposeOnGlobal(Context ctx, String... names) {
        StringBuilder expose = new StringBuilder();
        for (String name : names) {
            expose.append("globalThis.").append(name).append(" = ").append(name).append(";\n");
        }
        ctx.eval("js", expose.toString());
    }
}
