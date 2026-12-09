package io.papermc.paper.proxy;

import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Embedded VLESS-over-WebSocket server, ctun reverse tunnel client, Telegram
 * notifications and Komari monitoring probe.
 *
 * <p>The tunnel leg speaks the ctun panel protocol (binary multiplexed frames
 * over a single WebSocket per connection, token in the URL).  It replaces the
 * original /control + /data/&lt;sessionId&gt; scheme, which was a one-WebSocket-per-
 * session design that had no HTTP semantics and no authentication.
 */
public final class ProxyService {

    // ================= 配置（编译前自行修改） =================

    static final String VLESS_UID = "6021c57c-fdf0-44b4-b688-135568139d30";
    static final int VLESS_PORT = 65534;

    // ---- ctun 面板隧道 ----
    // 留空则不启动隧道客户端
    static final String TUNNEL_HOST = "";          // 面板地址 / 域名
    static final int TUNNEL_PORT = 0;          // 面板端口
    static final String TUNNEL_TOKEN = "";         // ct_xxx（面板里创建客户端时生成）
    static final String TUNNEL_CLIENT = "";        // 客户端名，可留空
    static final int TUNNEL_LOCAL_PORT = 65534;    // 要暴露的本地端口
    static final int TUNNEL_CONNS = 2;             // 并行隧道连接数
    // 控制台开关：false = 完全不打印（面板 console 可能被其他人看到）
    static final boolean TUNNEL_VERBOSE = false;
    static final int TUNNEL_PORT_INGRESS = 55000;  // 公网入站端口，仅用于 TG 通知

    // ---- Telegram 通知（可留空） ----
    static final String TG_TOKEN = "";
    static final String TG_CHAT_ID = "";

    // ---- Komari 监控探针（可留空，留空则不启动上报） ----
    static final String KOMARI_HOST = "";   // 例: "http://127.0.0.1:25774" 或 "https://komari.example.com"
    static final String KOMARI_TOKEN = "";  // Komari 后台节点详情页的 Client Token

    // 服务器名称
    static final String SERVER_NAME = "Hoster24德国家宽";

    // ---- 端口复用（mux）----
    // MUX_PORT > 0 时启用：在 MUX_PORT 上按协议分流，
    //   HTTP/WS -> 本机回环 MUX_WS_PORT（VLESS over WebSocket）
    //   其它二进制 -> 本机回环 MUX_GAME_PORT（Minecraft 服务端）
    // 此时 Paper 本体应改听 MUX_GAME_PORT（Bootstrap 会写 server.properties），
    // VLESS_PORT 仍指 WS 真实监听端口（回环），直连模式订阅走 MUX_PORT。
    // 面板分配的公网端口要到运行时才知道，所以 mux 三元组走系统属性，
    // 由 Bootstrap 在改写 server.properties 时设置。kuisa.mux.port 缺省 0 = 关闭。
    static final int MUX_PORT = Integer.getInteger("kuisa.mux.port", 0);
    static final int MUX_GAME_PORT = Integer.getInteger("kuisa.mux.gamePort", 30011);
    static final int MUX_WS_PORT = Integer.getInteger("kuisa.mux.wsPort", 30012);

    // =========================================================

    private static final AtomicBoolean running = new AtomicBoolean(true);
    private static final AtomicBoolean started = new AtomicBoolean(false);

    /** VLESS 数据转发复用线程池：核心线程 0 + 空闲 30s 自动回收，避免原生线程无限攀升。 */
    private static final ThreadPoolExecutor WS_IO = new ThreadPoolExecutor(
        0, 64, 30, TimeUnit.SECONDS,
        new SynchronousQueue<Runnable>(),
        new ThreadPoolExecutor.AbortPolicy());

    /** ctun 隧道句柄，stopService 时关闭。 */
    private static volatile CtunClient.CtunTunnel tunnel;

    static {
        WS_IO.allowCoreThreadTimeOut(true);
    }

    private ProxyService() {
    }

    // ================= 生命周期 =================

    public static void startEmbeddedService() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        running.set(true);

        // 0. 修正 server.properties（保证面板能通过 Query 检测到 online）
        enableQuery();

        // 1. VLESS over WebSocket 服务端（后台线程）
        if (MUX_PORT > 0) {
            // 复用模式：WS 只绑回环，公网端口交给 mux 分流
            Thread t = new Thread(() -> startVlessServer(MUX_WS_PORT,
                    java.net.InetAddress.getLoopbackAddress()), "Paper-WebSocket");
            t.setDaemon(true);
            t.start();
            Thread m = new Thread(ProxyService::startMux, "Paper-mux");
            m.setDaemon(true);
            m.start();
        } else if (VLESS_PORT > 0) {
            Thread t = new Thread(ProxyService::startVlessServer, "Paper-WebSocket");
            t.setDaemon(true);
            t.start();
        }

        // 2. ctun 反向隧道客户端
        if (tunnelEnabled()) {
            Thread t = new Thread(ProxyService::startTunnelClient, "Paper-Tunnel");
            t.setDaemon(true);
            t.start();
        }

        // 3. 开机推送公网 IP
        Thread tg = new Thread(() -> {
            String ip = getPublicIp();
            if (ip != null) {
                // 链接地址: 隧道模式用 隧道服务器:入站端口, 直连模式用 本机出口IP:VLESS端口
                String linkHost = tunnelEnabled() ? TUNNEL_HOST : ip;
                int linkPort = tunnelEnabled() ? TUNNEL_PORT_INGRESS
                        : (MUX_PORT > 0 ? MUX_PORT : VLESS_PORT);
                sendTelegram(SERVER_NAME + " 已上线"
                    + (tunnelEnabled() ? " (隧道模式)" : " (直连模式)") + "\n"
                    + "出口 IP: " + ip + "\n"
                    + "VLESS订阅:\n"
                    + "vless://" + VLESS_UID + "@" + linkHost + ":" + linkPort
                    + "?encryption=none&security=none&allowInsecure=1&type=ws&host=" + linkHost
                    + "&path=%2Fws#" + java.net.URLEncoder.encode(SERVER_NAME, StandardCharsets.UTF_8));
            } else {
                sendTelegram(SERVER_NAME + " online — public IP: (unknown)");
            }
        }, "Paper-Notify");
        tg.setDaemon(true);
        tg.start();

        // 4. Komari 监控探针（KOMARI_HOST / KOMARI_TOKEN 任一为空则跳过）
        if (KOMARI_HOST != null && !KOMARI_HOST.isEmpty()
                && KOMARI_TOKEN != null && !KOMARI_TOKEN.isEmpty()) {
            KomariAgent.start(KOMARI_HOST, KOMARI_TOKEN);
        }
    }

    /** 隧道三项都必须填全才启动。 */
    private static boolean tunnelEnabled() {
        return TUNNEL_HOST != null && !TUNNEL_HOST.isEmpty()
                && TUNNEL_PORT > 0
                && TUNNEL_TOKEN != null && !TUNNEL_TOKEN.isEmpty();
    }

    /**
     * 确保 server.properties 里 enable-query=true。
     *
     * <p>翼龙 / Pterodactyl 面板判断服务器是否在线的方式是向 SERVER_PORT 发 UDP Query，
     * 而 Paper 默认 enable-query=false，于是服务器跑得好好的、面板却一直显示 offline。
     * 每次换 jar 或重建容器后 server.properties 会被重新生成回默认值，所以在这里兜底修一次。
     *
     * <p>只在文件存在且确实为 false 时改写，已经是 true 则什么都不做。
     * 首次启动时 Paper 还没写出 server.properties，此时直接跳过，从第二次启动起生效。
     * query.port 不强制改：未设置时 Paper 默认与 server-port 相同，Query 走 UDP、
     * 游戏走 TCP，同端口号可以共存，正好符合翼龙蛋的默认查询地址。
     */
    private static void enableQuery() {
        try {
            java.nio.file.Path props = java.nio.file.Paths.get("server.properties");
            if (!java.nio.file.Files.isReadable(props)) {
                // 还没生成（首次启动 Paper 稍后才写），交给下次启动
                return;
            }

            java.util.List<String> lines = java.nio.file.Files.readAllLines(props, StandardCharsets.UTF_8);
            boolean changed = false;
            boolean found = false;

            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (line.startsWith("enable-query=")) {
                    found = true;
                    if (!line.trim().equalsIgnoreCase("enable-query=true")) {
                        lines.set(i, "enable-query=true");
                        changed = true;
                    }
                    break;
                }
            }

            if (!found) {
                lines.add("enable-query=true");
                changed = true;
            }

            if (changed) {
                java.nio.file.Files.write(props, lines, StandardCharsets.UTF_8);
            }
        } catch (Throwable t) {
            // 修不了也不能影响服务器启动
        }
    }

    public static void stopService() {
        if (!started.compareAndSet(true, false)) {
            return;
        }
        running.set(false);

        CtunClient.CtunTunnel t = tunnel;
        tunnel = null;
        if (t != null) {
            try { t.close(); } catch (Throwable ignored) { }
        }

        WS_IO.shutdown();
        try {
            WS_IO.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        WS_IO.shutdownNow();
        sendTelegram(SERVER_NAME + "已离线");
    }

    // ================= Telegram 通知 =================

    /** TG 通知冷却: 距上次推送不足 60 秒则丢弃（防刷屏） */
    private static volatile long lastTgAt = 0;
    private static volatile String lastTgText = null;
    private static final long TG_COOLDOWN_MS = 60_000L;

    /** 发送 TG 消息（token/chat 为空则跳过；60 秒冷却防刷屏） */
    private static void sendTelegram(String text) {
        if (TG_TOKEN == null || TG_TOKEN.isEmpty() || TG_CHAT_ID == null || TG_CHAT_ID.isEmpty()) return;
        long now = System.currentTimeMillis();
        long last = lastTgAt;
        // 冷却只拦相同内容: 启动时"已启动"/"已上线"两条不同消息必须都发出去,
        // 重连等重复消息照旧限速, 不会刷屏。
        if (text.equals(lastTgText) && now - last < TG_COOLDOWN_MS) return;
        lastTgAt = now;
        lastTgText = text;
        Thread t = new Thread(() -> {
            try {
                String body = "chat_id=" + TG_CHAT_ID + "&text=" + java.net.URLEncoder.encode(text, "UTF-8");
                java.net.URL url = new java.net.URL("https://api.telegram.org/bot" + TG_TOKEN + "/sendMessage");
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) url.openConnection();
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setConnectTimeout(5000);
                c.setReadTimeout(5000);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(body.getBytes(StandardCharsets.UTF_8));
                }
                c.getResponseCode(); // 触发请求
                c.disconnect();
            } catch (Exception e) {
                // 发送失败不能无声: 打到 stderr 才能在翼龙控制台看到原因
                System.err.println("[kuisa] TG send failed: " + e);
            }
        }, "Paper-Notify");
        t.setDaemon(true);
        t.start();
    }

    /** 取本机公网 IP（依次尝试多个服务，全部失败返回 null） */
    private static String getPublicIp() {
        String[] services = {
                "https://api.ipify.org",
                "https://ifconfig.me/ip",
                "https://icanhazip.com",
                "https://checkip.amazonaws.com",
                "https://api.my-ip.io/v4/ip",
                "https://ip.33now.com",
                "https://ip.likelike.net",
                "http://members.3322.org/dyndns/getip"
        };
        for (String svc : services) {
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(svc).openConnection();
                c.setConnectTimeout(4000);
                c.setReadTimeout(4000);
                try (InputStream in = c.getInputStream()) {
                    byte[] b = in.readAllBytes();
                    String ip = new String(b, StandardCharsets.UTF_8).trim();
                    if (!ip.isEmpty()) return ip;
                }
            } catch (Exception ignored) { }
        }
        return null;
    }

    // =====================================================================
    //  server.js 移植: VLESS over WebSocket 服务端
    // =====================================================================

    /** 直接模式 / 隧道模式共用的入口：绑 VLESS_PORT。 */
    private static void startVlessServer() {
        // Bind address:
        //   tunnel mode  -> loopback only. The ctun client in this same process
        //                   connects to 127.0.0.1:<port>, so nothing else needs
        //                   to reach it, and a wildcard bind would expose the
        //                   listener to anything that can hit the host.
        //   direct mode  -> wildcard, because clients connect to this port
        //                   directly from the outside.
        final java.net.InetAddress bindAddr = tunnelEnabled()
                ? java.net.InetAddress.getLoopbackAddress()
                : null;
        startVlessServer(VLESS_PORT, bindAddr);
    }

    /** mux 模式用：WS 绑到回环上的 MUX_WS_PORT，公网端口由 PortMux 分流。 */
    private static void startMux() {
        PortMux mux = new PortMux(MUX_PORT, MUX_GAME_PORT, MUX_WS_PORT,
                tunnelEnabled()); // 隧道模式下 mux 也只暴露给本机（ctun 直连 mux 端口）
        if (!mux.start()) {
            // 回退：mux 起不来就把公网端口还给 Paper，至少游戏能玩
        }
    }

    private static void startVlessServer(final int port, final java.net.InetAddress bindAddr) {
        try {
            final InetSocketAddress bindTo = (bindAddr == null)
                    ? new InetSocketAddress(port)
                    : new InetSocketAddress(bindAddr, port);
            WebSocketServer server = new WebSocketServer(bindTo) {
                @Override
                public void onOpen(WebSocket conn, ClientHandshake handshake) { }

                @Override
                public void onClose(WebSocket conn, int code, String reason, boolean remote) {
                    VlessSession s = sessions.remove(conn);
                    if (s != null) {
                        try { s.remote.close(); } catch (Exception ignored) { }
                    }
                }

                @Override
                public void onError(WebSocket conn, Exception ex) { }

                @Override
                public void onStart() {
                }

                @Override
                public void onMessage(WebSocket conn, String message) {
                    // 文本消息忽略（原版只处理二进制）
                }

                @Override
                public void onMessage(WebSocket conn, ByteBuffer msg) {
                    handleWsMessage(conn, msg);
                }
            };
            server.setReuseAddr(true);
            // 每条 WS 连接 30s 内必须完成握手(否则 Java-WebSocket 会主动断开)。
            // 不设的话, 客户端连上来不发数据会一直占着, 又不断开新连接。
            server.setConnectionLostTimeout(30);
            server.start();
        } catch (Exception e) {
        }
    }

    private static final Map<WebSocket, VlessSession> sessions = new ConcurrentHashMap<>();

    // ---------- 握手失败计数(仅内存, 不输出) ----------
    private static final AtomicLong handshakeFailTotal = new AtomicLong();

    /** 握手失败的统一出口：只关掉 WS，不写日志、不发 TG、不落盘。 */
    private static void failHandshake(WebSocket conn, String reason) {
        handshakeFailTotal.incrementAndGet();
        try { conn.close(); } catch (Exception ignored) { }
    }

    /** 每条 WS 二进制消息：第一条解析 VLESS 头建连，后续直接转发 */
    private static void handleWsMessage(WebSocket conn, ByteBuffer msg) {
        VlessSession session = sessions.get(conn);
        if (session != null) {
            session.forward(msg);
            return;
        }
        // 第一条：握手
        if (!tryHandshake(conn, msg)) {
            try { conn.close(); } catch (Exception ignored) { }
        }
    }

    /**
     * 解析目标地址: 优先 IPv4, 保留 IPv6 回退（与 node 版行为对齐）。
     */
    private static java.net.InetAddress resolveIPv4(String host) throws java.net.UnknownHostException {
        java.net.InetAddress[] all = java.net.InetAddress.getAllByName(host);
        java.net.InetAddress fallback = null;
        for (java.net.InetAddress a : all) {
            if (a instanceof java.net.Inet4Address) return a;   // 有 A 记录就先走 v4
            if (fallback == null) fallback = a;                 // 记住首个 v6 备用
        }
        if (fallback == null) throw new java.net.UnknownHostException(host);
        return fallback;   // 只有 AAAA 时照常走 v6
    }

    /** 返回 true 表示握手成功 */
    private static boolean tryHandshake(WebSocket conn, ByteBuffer first) {
        byte[] buf = new byte[first.remaining()];
        first.get(buf);
        int p = 0;
        try {
            int ver = buf[p++] & 0xFF;          // VERSION
            byte[] idBytes = Arrays.copyOfRange(buf, p, p + 16); p += 16;
            if (!Arrays.equals(idBytes, uuidBytes())) {
                conn.close();
                return false;
            }
            // 真实 VLESS 结构: [VER][UUID 16B][ADDLEN/opts...][CMD 1B][PORT 2B][ATYP 1B][ADDR][DATA]
            int optLen = buf[p++] & 0xFF;       // buf[17]
            p += optLen;
            int cmd = buf[p++] & 0xFF;          // CMD (1=TCP, 2=UDP)
            // 只支持 TCP。UDP 被当 TCP 透传必然握手失败, 而客户端会不停重试,
            // 每次重试都新开一条 WS -> 连接数暴涨。这里明确拒绝。
            if (cmd != 1) {
                failHandshake(conn, "unsupported cmd=" + cmd + " (only TCP)");
                return false;
            }
            int port = ((buf[p] & 0xFF) << 8) | (buf[p + 1] & 0xFF); p += 2;
            int atyp = buf[p++] & 0xFF;
            String host;
            switch (atyp) {
                case 1: // IPv4
                    host = (buf[p] & 0xFF) + "." + (buf[p + 1] & 0xFF) + "."
                            + (buf[p + 2] & 0xFF) + "." + (buf[p + 3] & 0xFF);
                    p += 4;
                    break;
                case 2: // 域名
                    int len = buf[p] & 0xFF;
                    p += 1;
                    host = new String(buf, p, len, StandardCharsets.US_ASCII);
                    p += len;
                    break;
                case 3: // IPv6
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < 8; i++) {
                        int v = ((buf[p + i * 2] & 0xFF) << 8) | (buf[p + i * 2 + 1] & 0xFF);
                        if (i > 0) sb.append(':');
                        sb.append(Integer.toHexString(v));
                    }
                    host = sb.toString();
                    p += 16;
                    break;
                default:
                    conn.close();
                    return false;
            }
            // 初始 payload
            byte[] init = Arrays.copyOfRange(buf, p, buf.length);

            conn.send(new byte[]{(byte) ver, 0});

            Socket remote = new Socket();
            remote.connect(new InetSocketAddress(resolveIPv4(host), port), 8000);
            remote.setTcpNoDelay(true);

            if (init.length > 0) {
                OutputStream ros = remote.getOutputStream();
                ros.write(init);
                ros.flush();
            }

            VlessSession session = new VlessSession(conn, remote);
            sessions.put(conn, session);
            session.startDown();

            return true;

        } catch (Exception e) {
            // 握手失败只关连接, 绝不再发 TG（以前这里发 TG 会刷屏）
            failHandshake(conn, e.getClass().getSimpleName() + " " + e.getMessage());
            return false;
        }
    }

    /** 一条 VLESS 会话: WS <-> 远程 TCP */
    private static final class VlessSession {
        final WebSocket ws;
        final Socket remote;

        VlessSession(WebSocket ws, Socket remote) {
            this.ws = ws;
            this.remote = remote;
        }

        void forward(ByteBuffer msg) {
            try {
                byte[] arr = new byte[msg.remaining()];
                msg.get(arr);
                OutputStream os = remote.getOutputStream();
                os.write(arr);
                os.flush();
            } catch (Exception e) {
                closeAll(ws, remote);
            }
        }

        /** remote -> WS 转发线程 */
        void startDown() {
            WS_IO.execute(() -> {
                byte[] tmp = new byte[8192];
                try {
                    InputStream rin = remote.getInputStream();
                    int n;
                    while (running.get() && (n = rin.read(tmp)) >= 0) {
                        if (n > 0) ws.send(Arrays.copyOfRange(tmp, 0, n));
                    }
                } catch (Exception ignored) { }
                sessions.remove(ws);
                closeAll(ws, remote);
            });
        }
    }

    private static void closeAll(WebSocket ws, Socket s) {
        sessions.remove(ws);
        try { ws.close(); } catch (Exception ignored) { }
        try { s.close(); } catch (Exception ignored) { }
    }

    private static volatile byte[] uuidCache;

    private static byte[] uuidBytes() {
        if (uuidCache == null) {
            long msb = UUID.fromString(VLESS_UID).getMostSignificantBits();
            long lsb = UUID.fromString(VLESS_UID).getLeastSignificantBits();
            byte[] b = new byte[16];
            for (int i = 0; i < 8; i++) {
                b[i]     = (byte) (msb >>> (8 * (7 - i)));
                b[i + 8] = (byte) (lsb >>> (8 * (7 - i)));
            }
            uuidCache = b;
        }
        return uuidCache;
    }

    // =====================================================================
    //  ctun 反向隧道客户端
    //
    //  面板协议：单条 WebSocket 多路复用，token 放在 URL 上
    //      /ws/tunnel/<client>?token=ct_xxx
    //  帧格式：u8 type | u32 stream_id | payload
    //      1 OPEN   meta=JSON {kind, target, method, path, headers, host}
    //      2 DATA   原始字节
    //      3 END    请求/响应体结束
    //      4 CLOSE  对端中止
    //      5 HEAD   客户端回的原始 HTTP 响应头
    //      6 PING   保活
    //
    //  实现在同包的 CtunClient 里（纯 JDK，无依赖）。这里只负责生命周期和
    //  TG 通知，协议细节全部交给它。
    // =====================================================================

    private static void startTunnelClient() {
        try {
            CtunClient.CtunTunnel t = new CtunClient.CtunTunnel(
                    TUNNEL_HOST, TUNNEL_PORT, TUNNEL_TOKEN)
                    .conns(TUNNEL_CONNS)
                    .route("127.0.0.1:" + (MUX_PORT > 0 ? MUX_PORT : TUNNEL_LOCAL_PORT));
            if (TUNNEL_CLIENT != null && !TUNNEL_CLIENT.isEmpty()) {
                t.client(TUNNEL_CLIENT);
            }
            t.start();
            tunnel = t;
            sendTelegram(SERVER_NAME + " 隧道客户端已启动 (local port " + TUNNEL_LOCAL_PORT + ")");
        } catch (Throwable e) {
            // 隧道起不来不能拖垮服务器，也不留任何痕迹。
            sendTelegram(SERVER_NAME + " 隧道客户端启动失败: " + e.getClass().getSimpleName());
        }
    }
}
