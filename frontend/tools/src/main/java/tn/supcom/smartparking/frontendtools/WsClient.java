package tn.supcom.smartparking.frontendtools;

import java.io.IOException;
import java.io.OutputStream;

/** Un navigateur connecté en WebSocket (contrat §2.6 : événements et statut du Pi, opérateurs seulement). */
final class WsClient {

    private final OutputStream out;
    private final Object lock = new Object(); // le thread de diffusion et celui du client écrivent tous les deux
    final String role; // DRIVER ou OPERATOR

    WsClient(OutputStream out, String role) {
        this.out = out;
        this.role = role;
    }

    void sendText(String json) throws IOException {
        byte[] frame = WebSocketFrame.serverFrame(1, json);
        synchronized (lock) {
            out.write(frame);
            out.flush();
        }
    }

    void send(byte[] frame) throws IOException {
        synchronized (lock) {
            out.write(frame);
            out.flush();
        }
    }
}
