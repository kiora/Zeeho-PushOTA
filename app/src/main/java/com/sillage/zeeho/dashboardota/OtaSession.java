package com.sillage.zeeho.dashboardota;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

/** Per-task cancellation owns sockets, including blocked writes. No static connection state. */
public final class OtaSession implements AutoCloseable {
    private final Set<Socket> sockets = new HashSet<>();
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
    public OtaSession() { timer.setRemoveOnCancelPolicy(true); }
    private volatile boolean cancelled;
    public boolean isCancelled() { return cancelled; }
    public void check() throws InterruptedIOException {
        if (cancelled || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("操作已取消");
    }
    public synchronized void track(Socket socket) throws IOException { check(); sockets.add(socket); }
    public synchronized void untrack(Socket socket) { sockets.remove(socket); }
    public Socket connect(String host, int port) throws IOException {
        Socket socket = new Socket();
        track(socket);
        try {
            String source = NetworkAddress.sourceFor(host);
            if (source == null) throw new IOException("未找到通往仪表的本地网卡，请先连接仪表 WLAN 或 Wi-Fi Direct");
            socket.bind(new InetSocketAddress(source, 0));
            socket.setTcpNoDelay(true); socket.connect(new InetSocketAddress(host, port), 4000);
            socket.setSoTimeout(500); check(); return socket;
        } catch (IOException e) { release(socket); throw e; }
    }
    public void release(Socket socket) { untrack(socket); try { socket.close(); } catch (IOException ignored) {} }
    public void write(Socket socket, byte[] data, int length) throws IOException {
        check();
        ScheduledFuture<?> watchdog = timer.schedule(() -> { try { socket.close(); } catch (IOException ignored) {} }, 30, TimeUnit.SECONDS);
        try { socket.getOutputStream().write(data, 0, length); socket.getOutputStream().flush(); check(); }
        finally { watchdog.cancel(false); }
    }
    public void pause(long millis) throws IOException {
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (System.nanoTime() < until) {
            check();
            try { Thread.sleep(Math.min(100, millis)); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); check(); }
        }
    }
    @Override public synchronized void close() {
        cancelled = true;
        for (Socket socket : sockets) try { socket.close(); } catch (IOException ignored) {}
        sockets.clear(); timer.shutdownNow();
    }
}
