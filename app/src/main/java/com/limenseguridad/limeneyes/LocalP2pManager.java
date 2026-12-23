package com.limenseguridad.limeneyes;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class LocalP2pManager {

    private static final String TAG = "LimenLocalP2P";
    private static volatile LocalP2pManager instance;

    private final File dhFwdBin;
    private final Map<String, TunnelEntry> activeTunnels = new ConcurrentHashMap<>();
    private final Map<String, Object> snLocks = new ConcurrentHashMap<>();
    private final ExecutorService bgExecutor = Executors.newCachedThreadPool();

    private static class TunnelEntry {
        final String sn;
        final int localPort;
        final Process process;
        volatile long lastUsedMs;

        TunnelEntry(String sn, int localPort, Process process) {
            this.sn = sn;
            this.localPort = localPort;
            this.process = process;
            this.lastUsedMs = System.currentTimeMillis();
        }

        boolean isAlive() {
            try {
                process.exitValue();
                return false;
            } catch (IllegalThreadStateException stillRunning) {
                return true;
            }
        }
    }

    private LocalP2pManager(Context context) {
        String nativeDir = context.getApplicationInfo().nativeLibraryDir;
        this.dhFwdBin = new File(nativeDir, "libdh_fwd.so");
        Log.d(TAG, "libdh_fwd.so path=" + dhFwdBin.getAbsolutePath() + " exists=" + dhFwdBin.exists() + " canExec=" + dhFwdBin.canExecute());
    }

    public static LocalP2pManager getInstance(Context context) {
        if (instance == null) {
            synchronized (LocalP2pManager.class) {
                if (instance == null) {
                    instance = new LocalP2pManager(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    public boolean isSupported() {
        return dhFwdBin != null && dhFwdBin.exists() && dhFwdBin.canExecute();
    }

    private Object getLockForSn(String sn) {
        Object lock = snLocks.get(sn);
        if (lock == null) {
            Object newLock = new Object();
            Object prev = snLocks.putIfAbsent(sn, newLock);
            lock = prev != null ? prev : newLock;
        }
        return lock;
    }

    public void prewarmAsync(String sn, String user, String pass) {
        if (!isSupported() || sn == null || sn.trim().length() < 8) return;
        final String cleanSn = sn.trim().toUpperCase();
        bgExecutor.execute(() -> {
            try {
                int port = ensureTunnel(cleanSn, user, pass, 12000);
                Log.d(TAG, "Prewarm P2P directo listo para " + cleanSn + " -> 127.0.0.1:" + port);
            } catch (Exception e) {
                Log.w(TAG, "Prewarm P2P directo omitido para " + cleanSn + ": " + e.getMessage());
            }
        });
    }

    public int ensureTunnel(String sn, String user, String pass, int timeoutMs) throws Exception {
        if (!isSupported()) throw new Exception("Motor P2P local no disponible");
        final String cleanSn = sn.trim().toUpperCase();
        final String u = (user != null && !user.trim().isEmpty()) ? user.trim() : "admin";
        final String p = (pass != null) ? pass : "";

        synchronized (getLockForSn(cleanSn)) {
            TunnelEntry existing = activeTunnels.get(cleanSn);
            if (existing != null && existing.isAlive()) {
                existing.lastUsedMs = System.currentTimeMillis();
                return existing.localPort;
            }
            stopTunnel(cleanSn);

            // Limitar a 2 túneles simultáneos en el celular para cuidar batería y RAM
            if (activeTunnels.size() >= 2) {
                evictOldestTunnel();
            }

            // Intento 1: Perfil completo con credenciales (--race compite SmartPSS vs DMSS en paralelo)
            try {
                int port = allocateFreePort();
                List<String> cmd = new ArrayList<>();
                cmd.add(dhFwdBin.getAbsolutePath());
                cmd.add(cleanSn);
                cmd.add("--yes");
                cmd.add("--race");
                if (!p.isEmpty()) {
                    cmd.add("-c");
                    cmd.add(u + ":" + p);
                }
                cmd.add("-p");
                cmd.add(port + ":554");
                cmd.add("-ar");

                TunnelEntry entry = startAndAwaitTunnel(cleanSn, port, cmd, timeoutMs);
                activeTunnels.put(cleanSn, entry);
                return port;
            } catch (Exception firstErr) {
                Log.w(TAG, "Intento 1 P2P local falló (" + firstErr.getMessage() + "), reintentando modo clásico sin -ar...");
                // Intento 2: Modo clásico (Dahua 5L03 / sin -ar)
                int port = allocateFreePort();
                List<String> cmd2 = new ArrayList<>();
                cmd2.add(dhFwdBin.getAbsolutePath());
                cmd2.add(cleanSn);
                cmd2.add("--yes");
                cmd2.add("--race");
                cmd2.add("-p");
                cmd2.add(port + ":554");

                TunnelEntry entry = startAndAwaitTunnel(cleanSn, port, cmd2, Math.max(8000, timeoutMs - 2000));
                activeTunnels.put(cleanSn, entry);
                return port;
            }
        }
    }

    private TunnelEntry startAndAwaitTunnel(String sn, int port, List<String> cmd, int timeoutMs) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        // Evitar que dh-fwd intente escribir logs en /
        Map<String, String> env = pb.environment();
        env.put("HOME", "/data/local/tmp");

        final Process proc = pb.start();
        final boolean[] ready = {false};
        final StringBuilder lastOut = new StringBuilder();

        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (lastOut.length() > 1500) lastOut.delete(0, 800);
                    lastOut.append(line).append('\n');
                    if (!ready[0] && (line.contains("Listening on") || line.contains("100 %") || line.contains("Tunnel uptime"))) {
                        synchronized (ready) {
                            ready[0] = true;
                            ready.notifyAll();
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                synchronized (ready) {
                    ready.notifyAll();
                }
            }
        }, "p2p-reader-" + sn);
        reader.setDaemon(true);
        reader.start();

        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (ready) {
            while (!ready[0]) {
                long rem = deadline - System.currentTimeMillis();
                if (rem <= 0) break;
                try {
                    ready.wait(Math.min(rem, 400));
                } catch (InterruptedException ie) {
                    break;
                }
                if (!isProcessAlive(proc)) break;
            }
        }

        if (!ready[0]) {
            try { proc.destroyForcibly(); } catch (Throwable ignored) {}
            throw new Exception("Timeout P2P directo (" + sn + ")");
        }

        // Pequeña pausa de 150ms para que el socket local acepte conexiones
        try { Thread.sleep(150); } catch (InterruptedException ignored) {}
        return new TunnelEntry(sn, port, proc);
    }

    private boolean isProcessAlive(Process p) {
        try {
            p.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    private int allocateFreePort() throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            ss.setReuseAddress(true);
            return ss.getLocalPort();
        }
    }

    public void stopTunnel(String sn) {
        if (sn == null) return;
        TunnelEntry entry = activeTunnels.remove(sn.trim().toUpperCase());
        if (entry != null) {
            try { entry.process.destroyForcibly(); } catch (Throwable ignored) {}
        }
    }

    private void evictOldestTunnel() {
        String oldestSn = null;
        long oldestTs = Long.MAX_VALUE;
        for (Map.Entry<String, TunnelEntry> e : new HashMap<>(activeTunnels).entrySet()) {
            if (e.getValue().lastUsedMs < oldestTs) {
                oldestTs = e.getValue().lastUsedMs;
                oldestSn = e.getKey();
            }
        }
        if (oldestSn != null) stopTunnel(oldestSn);
    }

    public void shutdownAll() {
        for (String sn : new ArrayList<>(activeTunnels.keySet())) {
            stopTunnel(sn);
        }
    }
}
