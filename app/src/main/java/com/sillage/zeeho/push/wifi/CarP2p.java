package com.sillage.zeeho.push.wifi;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.WpsInfo;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Public Android P2P APIs only. No remembered MAC, persistent group ID or guessed GO. */
public final class CarP2p implements AutoCloseable {
    public interface Listener {
        void onLine(String line);
        void onPeers(List<WifiP2pDevice> peers);
        void onGroup(WifiP2pInfo info, WifiP2pGroup group);
    }

    private final Context context;
    private final Handler main;
    private final Listener listener;
    private final WifiP2pManager manager;
    private final WifiP2pManager.Channel channel;
    private boolean closed;
    private boolean scanning;
    private boolean connecting;
    private long connectEpoch;
    private Runnable connectRetry;

    private void finishConnect() {
        connecting = false;
        ++connectEpoch;
        if (connectRetry != null) {
            main.removeCallbacks(connectRetry);
            connectRetry = null;
        }
        main.removeCallbacks(connectTimeout);
    }

    private boolean currentConnect(long epoch) {
        return !closed && connecting && epoch == connectEpoch;
    }
    private int rounds;
    private int discoveryFailures;
    private boolean peersRequestPending;
    private long scanGeneration;

    private final Runnable retry = this::discoverRound;
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (closed || !scanning) return;
            requestPeers();
            main.postDelayed(this, 2000);
        }
    };
    private final Runnable scanTimeout = this::onScanTimeout;
    private void onScanTimeout() {
        if (closed || !scanning) return;
        stopDiscovery();
        listener.onLine("扫描结束。若未找到仪表，请检查仪表更新页面及手机 WLAN、定位状态。");
        requestPeers();
    }
    private final Runnable connectTimeout = this::onConnectTimeout;
    private void onConnectTimeout() {
        if (!closed && connecting) {
            finishConnect();
            String cancelError = cleanupError(() -> manager.cancelConnect(channel, null));
            requestPeers();        // 刷新设备列表，便于重新点连接
            listener.onLine("P2P 连接超时；请检查仪表 Key OTA 状态，然后重新扫描。"
                    + (cancelError == null ? "" : " 系统取消未确认：" + cancelError));
        }
    }
    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            // Query framework state instead of trusting broadcast extras.
            if (closed) return;
            String a = intent.getAction();
            try {
                if (WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(a)) requestPeers();
                if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(a)) refreshGroup();
                if (WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION.equals(a)) {
                    if (intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                            == WifiP2pManager.WIFI_P2P_STATE_DISABLED) {
                        stopScanning();
                        finishConnect();
                        listener.onLine("P2P 扫描失败：系统 Wi-Fi Direct 当前不可用，请开启 WLAN 后再扫描。");
                    }
                }
            } catch (SecurityException e) {
                listener.onLine("P2P 权限被撤销：" + e.getMessage());
                stopDiscovery();
            }
        }
    };

    public CarP2p(Context context, Handler main, Listener listener) {
        this.context = context;
        this.main = main;
        this.listener = listener;
        manager = (WifiP2pManager) context.getSystemService(Context.WIFI_P2P_SERVICE);
        if (manager == null) throw new IllegalStateException("手机不支持 Wi-Fi Direct");
        channel = manager.initialize(context, main.getLooper(), () -> {
            if (!closed) {
                stopDiscovery();
                finishConnect();
                listener.onLine("Wi-Fi Direct 已断开，请重新打开仪表更新页面。");
            }
        });
        if (channel == null) throw new IllegalStateException("无法初始化 P2P 系统通道");
        IntentFilter f = new IntentFilter();
        f.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
        f.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
        f.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        try {
            if (Build.VERSION.SDK_INT >= 33)
                context.registerReceiver(receiver, f, Context.RECEIVER_EXPORTED);
            else context.registerReceiver(receiver, f);
        } catch (RuntimeException failure) {
            // Initialization acquired a channel, but the receiver is not registered.
            closed = true;
            if (Build.VERSION.SDK_INT >= 27) {
                try { channel.close(); } catch (RuntimeException ignored) { }
            }
            throw failure;
        }
    }

    public void scan() {
        if (closed || connecting) return;
        if (scanning) {
            listener.onLine("P2P 扫描正在进行，请等待设备结果。");
            return;
        }
        // Do not enqueue stopPeerDiscovery followed immediately by discoverPeers:
        // the asynchronous stop can race the new scan and return BUSY.
        stopScanning();
        scanning = true;
        rounds = 0;
        discoveryFailures = 0;
        ++scanGeneration;
        main.postDelayed(scanTimeout, 40000);
        listener.onLine("正在扫描仪表，最长 40 秒。");
        refreshGroup();
        if (scanning) discoverRound();
    }

    private void discoverRound() {
        if (closed || !scanning) return;
        ++rounds;
        final long generation = scanGeneration;
        try {
            manager.discoverPeers(channel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    if (closed || !scanning || generation != scanGeneration) return;
                    listener.onLine("系统已启动 P2P 发现；等待设备广播与列表更新。");
                    requestPeers();
                    main.removeCallbacks(poll);
                    main.postDelayed(poll, 2000);
                }
                @Override public void onFailure(int reason) {
                    if (closed || !scanning || generation != scanGeneration) return;
                    listener.onLine("P2P 扫描失败：" + reasonName(reason));
                    if ((reason == WifiP2pManager.BUSY || reason == WifiP2pManager.ERROR)
                            && ++discoveryFailures <= 3) {
                        listener.onLine("等待 2 秒后重试发现（" + discoveryFailures + "/3）");
                        main.postDelayed(retry, 2000);
                    } else stopScanning();
                }
            });
        } catch (SecurityException e) {
            stopScanning();
            listener.onLine("P2P 扫描缺少权限：" + e.getMessage());
        } catch (RuntimeException e) {
            stopScanning();
            listener.onLine("P2P 扫描暂不可用，请重试或手动连接仪表网络。");
        }
    }

    private void requestPeers() {
        if (closed || peersRequestPending) return;
        peersRequestPending = true;
        try {
        manager.requestPeers(channel, devices -> {
            peersRequestPending = false;
            if (closed) return;
            List<WifiP2pDevice> peers = new ArrayList<>(devices.getDeviceList());
            peers.sort(Comparator.comparing((WifiP2pDevice d) -> !isCarName(d.deviceName))
                    .thenComparing(d -> d.deviceAddress == null ? "" : d.deviceAddress));
            listener.onPeers(peers);
        });
        } catch (SecurityException e) {
            peersRequestPending = false;
            stopScanning();
            listener.onLine("P2P 设备列表缺少权限：" + e.getMessage());
        } catch (RuntimeException e) {
            peersRequestPending = false;
            stopScanning();
            listener.onLine("P2P 设备列表暂不可用。");
        }
    }

    public static boolean isCarName(String name) {
        return name != null && (name.toUpperCase(java.util.Locale.ROOT).contains("ZEEHO")
                || name.toUpperCase(java.util.Locale.ROOT).contains("CFMOTO"));
    }

    public void connect(WifiP2pDevice device) {
        if (closed || connecting) return;
        if (device == null || device.deviceAddress == null) {
            listener.onLine("P2P 连接目标无效：缺少设备 MAC 地址，请重新扫描。");
            return;
        }
        // 连接前不要停止系统扫描。
        //   stopPeerDiscovery 紧接着 connect 会让 P2P 状态机在 DISCOVERING→IDLE→CONNECTING
        //   之间抢跑，很多机型上 connect 会被丢弃 / 报 BUSY，表现为「点了连接却一直未建组」。
        //   框架在 connect 时会自动停止扫描；这里只停掉本应用的自动重试轮询即可。
        stopScanning();
        connecting = true;
        doConnect(device, 0, ++connectEpoch);
    }

    private void doConnect(final WifiP2pDevice device, final int attempt, final long epoch) {
        if (!currentConnect(epoch)) return;
        main.removeCallbacks(connectTimeout);
        main.postDelayed(connectTimeout, 45000);
        WifiP2pConfig config = new WifiP2pConfig();
        config.deviceAddress = device.deviceAddress;
        config.groupOwnerIntent = 0;          // 手机当客户端，让仪表当组主（组主地址 192.168.0.1）
        config.wps.setup = WpsInfo.PBC;
        listener.onLine("P2P 请求连接 " + device.deviceName + " / " + device.deviceAddress
                + "（第 " + (attempt + 1) + " 次）；优先让仪表当组主。系统可能弹出配对确认。");
        try {
            manager.connect(channel, config, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    if (currentConnect(epoch)) listener.onLine("系统已接受 P2P 连接请求，等待实际建组 / IP 回调。");
                }
                @Override public void onFailure(int reason) {
                    if (!currentConnect(epoch)) return;
                    main.removeCallbacks(connectTimeout);
                    listener.onLine("P2P 连接失败：" + reasonName(reason));
                    if (attempt < 1 && (reason == WifiP2pManager.BUSY || reason == WifiP2pManager.ERROR)) {
                        // Keep the connection busy across the delayed retry and
                        // retire the callback if the attempt ends meanwhile.
                        connectRetry = () -> {
                            if (!currentConnect(epoch) || connectRetry == null) return;
                            connectRetry = null;
                            doConnect(device, attempt + 1, epoch);
                        };
                        main.postDelayed(connectRetry, 2000);
                    } else {
                        finishConnect();
                        requestPeers();
                    }
                }
            });
        } catch (SecurityException e) {
            if (!currentConnect(epoch)) return;
            finishConnect();
            listener.onLine("P2P 连接权限已撤销：" + e.getMessage());
        } catch (RuntimeException e) {
            if (!currentConnect(epoch)) return;
            finishConnect();
            listener.onLine("P2P 连接异常：" + e.getMessage());
            requestPeers();
        }
    }

    public void refreshGroup() {
        if (closed) return;
        final long epoch = connectEpoch;
        try { manager.requestConnectionInfo(channel, info -> {
            if (closed || epoch != connectEpoch) return;
            if (info.groupFormed) {
                stopScanning();
                if (connecting && connectRetry != null) {
                    main.removeCallbacks(connectRetry);
                    connectRetry = null;
                    main.postDelayed(connectTimeout, 45000);
                }
            }
            try { manager.requestGroupInfo(channel, group -> {
                if (closed || epoch != connectEpoch) return;
                if (info.groupFormed && connecting) finishConnect();

                listener.onGroup(info, group);
                if (!closed && info.groupFormed) requestPeers();
            }); } catch (SecurityException e) {
                if (epoch == connectEpoch && info.groupFormed && connecting) finishConnect();
                if (!closed) listener.onLine("P2P 组信息权限已撤销：" + e.getMessage());
            } catch (RuntimeException e) {
                if (epoch == connectEpoch && info.groupFormed && connecting) finishConnect();
                if (!closed) listener.onLine("P2P 组信息暂不可用，请按仪表配对页核对地址。");
            }
        }); } catch (SecurityException e) {
            if (!closed) listener.onLine("P2P 连接信息权限已撤销：" + e.getMessage());
        } catch (RuntimeException e) {
            if (!closed && epoch == connectEpoch) {
                stopScanning();
                listener.onLine("P2P 系统通道暂不可用，请重试或手动连接仪表网络。");
            }
        }
    }

    public void disconnect() {
        if (closed) return;
        stopDiscovery();
        finishConnect();
        String cancelError = cleanupError(
                () -> manager.cancelConnect(channel, action("取消 P2P 连接请求")));
        String groupError = cleanupError(
                () -> manager.removeGroup(channel, action("断开 P2P 组")));
        if (cancelError != null || groupError != null) {
            listener.onLine("P2P 断开未完全确认。"
                    + (cancelError == null ? "" : "取消连接：" + cancelError + "。")
                    + (groupError == null ? "" : "移除组：" + groupError + "。"));
        }
    }

    private static String cleanupError(Runnable operation) {
        try {
            operation.run();
            return null;
        } catch (SecurityException denied) {
            return "缺少权限";
        } catch (RuntimeException unavailable) {
            return "系统通道不可用";
        }
    }

    private void stopDiscovery() {
        stopScanning();
        if (!closed) {
            try { manager.stopPeerDiscovery(channel, null); } catch (RuntimeException ignored) { }
        }
    }

    /** 只停掉本应用的自动重试轮询，<b>不</b>停系统层面的扫描（连接前要用，避免与 connect 抢跑）。 */
    private void stopScanning() {
        scanning = false;
        main.removeCallbacks(retry);
        main.removeCallbacks(poll);
        main.removeCallbacks(scanTimeout);
    }

    private WifiP2pManager.ActionListener action(String operation) {
        return new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() {
                if (!closed) listener.onLine("P2P " + operation + "：请求已接受");
            }
            @Override public void onFailure(int reason) {
                if (!closed) listener.onLine("P2P " + operation + "：" + reasonName(reason));
            }
        };
    }

    public static String reasonName(int reason) {
        switch (reason) {
            case WifiP2pManager.ERROR: return "内部错误 (0)，检查权限、定位开关及 AP/P2P 占用";
            case WifiP2pManager.P2P_UNSUPPORTED: return "系统报告不支持 P2P (1)";
            case WifiP2pManager.BUSY: return "系统忙 (2)，等待或主动断开旧 P2P 组后重试";
            default: return "系统错误 " + reason;
        }
    }

    @Override public void close() {
        if (closed) return;
        stopDiscovery();
        if (connecting) {
            try { manager.cancelConnect(channel, null); } catch (RuntimeException ignored) { }
        }
        finishConnect();
        closed = true;
        cleanupError(() -> context.unregisterReceiver(receiver));
        // Keep an established group alive when leaving the page; never interrupt OTA here.
        if (Build.VERSION.SDK_INT >= 27) cleanupError(() -> channel.close());
    }
}
