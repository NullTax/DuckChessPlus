package com.duckchess.live.debug;

import android.os.Process;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Minimal detached helper launched by the user's own Wireless Debugging pairing.
 * It exposes only authenticated PING/STOP over loopback and reports actual OOM values.
 * It never runs arbitrary shell commands and never modifies the app process priority.
 */
public final class DetachedHelper {
    private DetachedHelper() {}

    public static void main(String[] args) {
        if (args == null || args.length < 3) return;
        final int appPid;
        try {
            appPid = Integer.parseInt(args[0]);
        } catch (NumberFormatException ignored) {
            return;
        }
        final String statusPath = args[1];
        final byte[] token = args[2].getBytes(StandardCharsets.UTF_8);
        ServerSocket server = null;
        try {
            server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
            server.setReuseAddress(true);
            writeOwnOomAdj("-1000");
            final int helperPid = Process.myPid();
            final int helperUid = Process.myUid();
            writeStatus(statusPath, helperPid, helperUid, readOomAdj("/proc/self/oom_score_adj"),
                    appPid, readOomAdj("/proc/" + appPid + "/oom_score_adj"), server.getLocalPort());

            boolean running = true;
            while (running) {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(2500);
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    PrintWriter writer = new PrintWriter(
                            new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
                    String request = reader.readLine();
                    if (request == null) continue;
                    if (matches(request, "PING ", token)) {
                        int helperOom = readOomAdj("/proc/self/oom_score_adj");
                        int appOom = readOomAdj("/proc/" + appPid + "/oom_score_adj");
                        boolean appAlive = new File("/proc/" + appPid).exists();
                        writer.println("OK|" + helperPid + "|" + helperUid + "|" + helperOom
                                + "|" + appPid + "|" + appOom + "|" + appAlive);
                        writeStatus(statusPath, helperPid, helperUid, helperOom, appPid, appOom,
                                server.getLocalPort());
                    } else if (matches(request, "STOP ", token)) {
                        writer.println("STOPPING");
                        running = false;
                    } else {
                        writer.println("DENIED");
                    }
                } catch (Exception ignored) {
                    // A failed local client must not terminate the detached helper.
                }
            }
        } catch (Throwable error) {
            error.printStackTrace(System.err);
        } finally {
            if (server != null) {
                try { server.close(); } catch (Exception ignored) {}
            }
            try { new File(statusPath).delete(); } catch (Exception ignored) {}
        }
    }

    private static boolean matches(String request, String prefix, byte[] expected) {
        if (!request.startsWith(prefix)) return false;
        byte[] supplied = request.substring(prefix.length()).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(supplied, expected);
    }

    private static void writeOwnOomAdj(String value) {
        try (FileOutputStream output = new FileOutputStream("/proc/self/oom_score_adj")) {
            output.write(value.getBytes(StandardCharsets.US_ASCII));
            output.flush();
        } catch (Exception ignored) {
            // Report the actual value below; never claim that the write succeeded.
        }
    }

    private static int readOomAdj(String path) {
        try (FileInputStream input = new FileInputStream(path);
             BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.US_ASCII))) {
            return Integer.parseInt(reader.readLine().trim());
        } catch (Exception ignored) {
            return Integer.MIN_VALUE;
        }
    }

    private static void writeStatus(String path, int pid, int uid, int helperOom,
                                    int appPid, int appOom, int port) throws Exception {
        File file = new File(path);
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IllegalStateException("Could not create helper status directory");
        }
        try (FileOutputStream output = new FileOutputStream(file, false)) {
            String status = pid + "|" + uid + "|" + helperOom + "|" + appPid + "|" + appOom + "|" + port;
            output.write(status.getBytes(StandardCharsets.US_ASCII));
            output.flush();
            output.getFD().sync();
        }
    }
}
