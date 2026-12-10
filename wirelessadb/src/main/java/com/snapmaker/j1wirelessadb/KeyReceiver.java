package com.snapmaker.j1wirelessadb;

import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.MessageDigest;

/**
 * One-shot receiver for a computer's adb public key.
 *
 * <p>The normal "Allow USB debugging?" screen is made by {@code system_server}
 * ({@code UsbDebuggingManager}), and it does not appear on this printer. This class is the way
 * around it without typing: the app listens on {@link #PORT} for five minutes, a computer sends
 * its public key with {@code curl}, and the app shows the key fingerprint on the printer screen.
 * When the operator confirms it, {@link AdbWifi#trustKey} writes the key where the system
 * screen would have written it.</p>
 *
 * <p>This is not a file receiver. It takes one connection, accepts only a line that has the
 * shape of an adb public key, answers in plain text, closes, and stops.</p>
 */
final class KeyReceiver {
    static final int PORT = 8765;

    private static final String TAG = "J1WirelessAdb";
    /** How long the button waits for a computer to send a key. */
    private static final int WAIT_MS = 300000;
    /** A request body ends when the sender goes quiet for this long. */
    private static final int IDLE_MS = 1500;
    private static final int MAX_BYTES = 8192;
    /** Longest adb key line that is accepted: a 2048-bit key and a short comment. */
    private static final int MAX_KEY_CHARS = 1024;
    private static final int MAX_COMMENT_CHARS = 64;
    /** A 1024, 2048 or 4096 bit RSA public key, in the blob adb sends. */
    private static final int MIN_BLOB_BYTES = 200;
    private static final int MAX_BLOB_BYTES = 800;

    /** Tells the screen that a key arrived, or that the wait ended. */
    interface Callback {
        /**
         * @param key  the checked key line
         * @param from the address of the computer that sent it, so the operator can compare it
         *             with the computer in front of them before approving
         */
        void onKey(String key, String from);

        void onError(String text);
    }

    private volatile boolean stopped;
    private volatile ServerSocket server;

    void start(final Callback callback) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                serve(callback);
            }
        }, "wirelessadb-key");
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        stopped = true;
        closeServer();
    }

    private void serve(Callback callback) {
        try {
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(PORT));
            server.setSoTimeout(WAIT_MS);
            while (!stopped) {
                Socket socket;
                try {
                    socket = server.accept();
                } catch (SocketTimeoutException timeout) {
                    break;
                }
                String from = address(socket);
                Log.i(TAG, "key receiver: connection from " + from);
                String body = read(socket);
                String key = pickKey(body);
                respond(socket, key == null
                        ? "no adb public key in this request\n"
                        : "key received; confirm it on the printer screen\n");
                close(socket);
                if (key != null) {
                    callback.onKey(key, from);
                    return;
                }
            }
            if (!stopped) callback.onError("no key arrived; press Trust PC again");
        } catch (Throwable error) {
            if (!stopped) callback.onError("key listener failed: " + error);
        } finally {
            closeServer();
        }
    }

    /** Reads the request until the sender stops or closes; the key is somewhere in it. */
    private static String read(Socket socket) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try {
            socket.setSoTimeout(IDLE_MS);
            InputStream input = socket.getInputStream();
            byte[] chunk = new byte[1024];
            while (buffer.size() < MAX_BYTES) {
                int count;
                try {
                    count = input.read(chunk);
                } catch (SocketTimeoutException idle) {
                    break;
                }
                if (count < 0) break;
                buffer.write(chunk, 0, count);
            }
            return buffer.toString("UTF-8");
        } catch (Throwable error) {
            return "";
        }
    }

    /**
     * The first line of the request that is a valid adb public key, in its safe form. Header
     * lines are short or contain a colon, so they never pass {@link #sanitize}.
     */
    private static String pickKey(String body) {
        if (body == null || body.isEmpty()) return null;
        for (String raw : body.split("\\n")) {
            String key = sanitize(raw);
            if (key != null) return key;
        }
        return null;
    }

    /**
     * Accepts one adb public key line and returns it in a fixed, safe form, or null.
     *
     * <p>This text arrives from the network, so none of it is trusted. The base64 part must
     * decode to an RSA key of a size adb uses, and the comment is reduced to plain ASCII with
     * every shell metacharacter removed. The result is only written to a file and is never put
     * into a shell command, but a fixed shape also keeps the key file readable by adbd.</p>
     */
    private static String sanitize(String line) {
        if (line == null) return null;
        String text = line.trim();
        if (text.isEmpty() || text.length() > MAX_KEY_CHARS) return null;
        String[] parts = text.split("\\s+", 2);
        String token = parts[0];
        if (!token.matches("[A-Za-z0-9+/]{100,}={0,2}")) return null;
        byte[] blob;
        try {
            blob = Base64.decode(token, Base64.DEFAULT);
        } catch (IllegalArgumentException bad) {
            return null;
        }
        if (blob.length < MIN_BLOB_BYTES || blob.length > MAX_BLOB_BYTES) return null;
        String comment = parts.length > 1 ? printable(parts[1]) : "";
        return comment.isEmpty() ? token : token + " " + comment;
    }

    /** Plain printable ASCII, no shell metacharacters, capped in length. */
    private static String printable(String text) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length() && out.length() < MAX_COMMENT_CHARS; i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c > 0x7e) continue;
            if ("\\\"'$`;|&()<>*?![]{}#".indexOf(c) >= 0) continue;
            out.append(c);
        }
        return out.toString().trim();
    }

    private static void respond(Socket socket, String text) {
        try {
            OutputStream out = socket.getOutputStream();
            byte[] body = text.getBytes("UTF-8");
            String head = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/plain\r\n"
                    + "Content-Length: " + body.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(head.getBytes("UTF-8"));
            out.write(body);
            out.flush();
        } catch (Throwable ignored) {
            // The sender may have closed first; the key has already been read.
        }
    }

    /** MD5 of the key, in the same form the Android screen shows it. */
    static String fingerprint(String key) {
        try {
            String token = key.trim().split("\\s+")[0];
            byte[] digest = MessageDigest.getInstance("MD5")
                    .digest(Base64.decode(token, Base64.DEFAULT));
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < digest.length; i++) {
                if (i > 0) text.append(':');
                text.append(String.format("%02X", digest[i]));
            }
            return text.toString();
        } catch (Throwable error) {
            return "unknown fingerprint";
        }
    }

    /** The part after the key, normally {@code user@host}. */
    static String comment(String key) {
        String[] parts = key.trim().split("\\s+", 2);
        return parts.length > 1 ? parts[1] : "";
    }

    /** The sender's address. A socket from {@link ServerSocket#accept} always has one. */
    private static String address(Socket socket) {
        return socket.getInetAddress().getHostAddress();
    }

    private static void close(Socket socket) {
        try {
            socket.close();
        } catch (Throwable ignored) {
        }
    }

    private void closeServer() {
        ServerSocket open = server;
        server = null;
        if (open == null) return;
        try {
            open.close();
        } catch (Throwable ignored) {
        }
    }
}
