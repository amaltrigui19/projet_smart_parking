package tn.supcom.smartparking.frontendtools;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/** RFC 6455, trames minimales : texte (1), fermeture (8), ping (9), pong (10). */
final class WebSocketFrame {

    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"; // RFC 6455 §1.3

    final int opcode;
    final byte[] data;

    private WebSocketFrame(int opcode, byte[] data) {
        this.opcode = opcode;
        this.data = data;
    }

    /** Valeur de Sec-WebSocket-Accept pour la Sec-WebSocket-Key envoyée par le navigateur. */
    static String acceptKey(String key) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            return Base64.getEncoder().encodeToString(sha1.digest((key + GUID).getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e); // SHA-1 est toujours disponible sur un JDK standard
        }
    }

    /** Trame serveur -> client (jamais masquée). */
    static byte[] serverFrame(int opcode, byte[] data) {
        ByteBuffer header = ByteBuffer.allocate(10);
        header.put((byte) (0x80 | opcode));
        int n = data.length;
        if (n < 126) {
            header.put((byte) n);
        } else if (n < 1 << 16) {
            header.put((byte) 126).putShort((short) n);
        } else {
            header.put((byte) 127).putLong(n);
        }
        header.flip();
        byte[] head = new byte[header.remaining()];
        header.get(head);
        byte[] out = new byte[head.length + n];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(data, 0, out, head.length, n);
        return out;
    }

    static byte[] serverFrame(int opcode, String text) {
        return serverFrame(opcode, text.getBytes(StandardCharsets.UTF_8));
    }

    /** Trame client -> serveur (toujours masquée par le navigateur) ; null si la connexion est fermée. */
    static WebSocketFrame read(InputStream in) throws IOException {
        int b0 = in.read();
        int b1 = in.read();
        if (b0 < 0 || b1 < 0) return null;
        int opcode = b0 & 0x0F;
        boolean masked = (b1 & 0x80) != 0;
        long length = b1 & 0x7F;
        if (length == 126) length = readUnsignedShort(in);
        else if (length == 127) length = readUnsignedLong(in);
        if (length > 1_000_000) throw new IOException("trame WebSocket trop grande : " + length);
        byte[] mask = masked ? in.readNBytes(4) : new byte[0];
        byte[] data = in.readNBytes((int) length);
        if (masked) {
            for (int i = 0; i < data.length; i++) data[i] ^= mask[i % 4];
        }
        return new WebSocketFrame(opcode, data);
    }

    private static int readUnsignedShort(InputStream in) throws IOException {
        byte[] b = in.readNBytes(2);
        return ((b[0] & 0xFF) << 8) | (b[1] & 0xFF);
    }

    private static long readUnsignedLong(InputStream in) throws IOException {
        byte[] b = in.readNBytes(8);
        long v = 0;
        for (byte x : b) v = (v << 8) | (x & 0xFF);
        return v;
    }
}
