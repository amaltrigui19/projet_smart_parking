package tn.supcom.smartparking.frontendtools;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Une requête HTTP/1.1 lue à la main sur une connexion TCP (pas de serveur HTTP : il n'offre pas
 * d'accès au socket brut, nécessaire pour passer la main au WebSocket - RFC 6455 §1.3).
 */
final class HttpConnection implements AutoCloseable {

    final Socket socket;
    final BufferedInputStream in;
    final OutputStream out;

    String method;
    String path;      // sans la query string
    String query;     // "" si absente
    final Map<String, String> headers = new LinkedHashMap<>();
    byte[] body = new byte[0];

    boolean keepAlive = true;

    HttpConnection(Socket socket) throws IOException {
        this.socket = socket;
        this.in = new BufferedInputStream(socket.getInputStream());
        this.out = socket.getOutputStream();
    }

    /** Lit la ligne de requête et les en-têtes. false si la connexion est fermée avant la moindre donnée. */
    boolean readRequest() throws IOException {
        String requestLine = readLine();
        if (requestLine == null || requestLine.isEmpty()) return false;
        String[] parts = requestLine.split(" ", 3);
        if (parts.length < 2) throw new IOException("ligne de requête invalide : " + requestLine);
        method = parts[0];
        String target = parts[1];
        int q = target.indexOf('?');
        path = q < 0 ? target : target.substring(0, q);
        query = q < 0 ? "" : target.substring(q + 1);

        headers.clear();
        String line;
        while ((line = readLine()) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            headers.put(line.substring(0, colon).trim().toLowerCase(java.util.Locale.ROOT),
                line.substring(colon + 1).trim());
        }
        keepAlive = !"close".equalsIgnoreCase(headers.getOrDefault("connection", ""));

        int length = parseInt(headers.get("content-length"), 0);
        body = length > 0 ? in.readNBytes(length) : new byte[0];
        return true;
    }

    private static int parseInt(String s, int fallback) {
        try {
            return s == null ? fallback : Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** Une ligne terminée par \r\n ou \n (tolérant), sans la relever. null en fin de flux. */
    private String readLine() throws IOException {
        StringBuilder line = new StringBuilder();
        int c;
        boolean any = false;
        while ((c = in.read()) != -1) {
            any = true;
            if (c == '\n') break;
            if (c != '\r') line.append((char) c);
        }
        return any ? line.toString() : null;
    }

    String header(String name) {
        return headers.get(name.toLowerCase(java.util.Locale.ROOT));
    }

    String bodyAsUtf8() {
        return new String(body, StandardCharsets.UTF_8);
    }

    /** En-tête Authorization: Bearer <jeton>, ou "" si absent/mal formé. */
    String bearerToken() {
        String h = header("authorization");
        return h != null && h.startsWith("Bearer ") ? h.substring(7).trim() : "";
    }

    void sendJson(int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        sendResponse(status, "application/json; charset=utf-8", bytes, Map.of("Cache-Control", "no-store"));
    }

    void sendError(int status, String error, String message) throws IOException {
        sendJson(status, "{\"error\":" + Json.quote(error) + ",\"message\":" + Json.quote(message) + "}");
    }

    void sendBytes(int status, String contentType, byte[] body, Map<String, String> extraHeaders) throws IOException {
        sendResponse(status, contentType, body, extraHeaders);
    }

    void sendResponse(int status, String contentType, byte[] body, Map<String, String> extraHeaders) throws IOException {
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n");
        head.append("Content-Type: ").append(contentType).append("\r\n");
        head.append("Content-Length: ").append(body.length).append("\r\n");
        head.append("Connection: close\r\n"); // une requête par connexion : simplicité avant tout pour un outil de dev
        for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
            head.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        }
        head.append("\r\n");
        out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    /** Réponse de redirection (301), sans corps utile. */
    void sendRedirect(String location) throws IOException {
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 301 Moved Permanently\r\n");
        head.append("Location: ").append(location).append("\r\n");
        head.append("Content-Length: 0\r\n");
        head.append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    /** Écrit des octets bruts (poignée de main WebSocket, jamais suivie d'une autre requête). */
    void writeRaw(byte[] bytes) throws IOException {
        out.write(bytes);
        out.flush();
    }

    private static String reason(int status) {
        return switch (status) {
            case 200 -> "OK";
            case 201 -> "Created";
            case 204 -> "No Content";
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 409 -> "Conflict";
            default -> "";
        };
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
