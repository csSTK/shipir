package dev.bethge.shipir.streaming;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Test helper: a minimal STOMP client on a plain socket; nothing is read unless {@link #nextMessage} is called. */
final class RawStompClient {

    private final Socket socket = new Socket();
    private final DataInputStream in;
    private final OutputStream out;

    private RawStompClient(int port, Map<String, String> jar) throws IOException {
        socket.setReceiveBufferSize(4096);
        socket.connect(new InetSocketAddress("127.0.0.1", port));
        socket.setSoTimeout(5000);
        in = new DataInputStream(socket.getInputStream());
        out = socket.getOutputStream();
        out.write(("GET /ws HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nOrigin: http://127.0.0.1:" + port
                + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nCookie: JSESSIONID=" + jar.get("JSESSIONID")
                + "; XSRF-TOKEN=" + jar.get("XSRF-TOKEN") + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        assertThat(header(in)).startsWith("HTTP/1.1 101");
    }

    static RawStompClient connect(int port, Map<String, String> jar, String csrf) throws IOException {
        RawStompClient client = new RawStompClient(port, jar);
        client.send("CONNECT\naccept-version:1.2\nheart-beat:0,0\nX-XSRF-TOKEN:" + csrf + "\n\n\0");
        assertThat(client.nextMessage()).startsWith("CONNECTED");
        return client;
    }

    void subscribe(String destination) throws IOException {
        send("SUBSCRIBE\nid:s\ndestination:" + destination + "\n\n\0");
    }

    void subscribe(String destination, String tail) throws IOException {
        send("SUBSCRIBE\nid:s\ndestination:" + destination + "\ntail:" + tail + "\n\n\0");
    }

    /** A client SEND, e.g. keystrokes; writing does not need the server's frames to be read. */
    void sendTo(String destination, String body) throws IOException {
        send("SEND\ndestination:" + destination + "\n\n" + body + "\0");
    }

    private static String header(InputStream in) throws IOException {
        StringBuilder header = new StringBuilder();
        while (!header.toString().endsWith("\r\n\r\n")) {
            int b = in.read();
            if (b < 0) {
                throw new IOException("connection closed during the handshake");
            }
            header.append((char) b);
        }
        return header.toString();
    }

    private void send(String frame) throws IOException {
        byte[] payload = frame.getBytes(StandardCharsets.UTF_8);
        var bytes = new ByteArrayOutputStream();
        bytes.write(0x81); // final text frame
        if (payload.length < 126) {
            bytes.write(0x80 | payload.length);
        } else {
            bytes.write(0x80 | 126);
            bytes.write(payload.length >> 8);
            bytes.write(payload.length & 0xff);
        }
        bytes.write(new byte[4]); // an all-zero mask leaves the payload as it is
        bytes.write(payload);
        out.write(bytes.toByteArray());
        out.flush();
    }

    /**
     * The next STOMP frame (server frames are unmasked). Like a browser client it reads on up to the terminating NUL:
     * Spring splits a long frame over several WebSocket messages.
     */
    String nextMessage() throws IOException {
        try {
            var message = new ByteArrayOutputStream();
            byte[] payload;
            do {
                in.readUnsignedByte();
                long length = in.readUnsignedByte() & 0x7f;
                if (length == 126) {
                    length = in.readUnsignedShort();
                } else if (length == 127) {
                    length = in.readLong();
                }
                payload = new byte[Math.toIntExact(length)];
                in.readFully(payload);
                message.write(payload);
            } while (payload.length > 0 && payload[payload.length - 1] != 0);
            return message.toString(StandardCharsets.UTF_8);
        } catch (SocketTimeoutException e) {
            throw new AssertionError("no frame within 5 s", e);
        }
    }

    void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // the server may have closed it already
        }
    }
}
