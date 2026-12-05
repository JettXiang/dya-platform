package com.collect.platform.cdp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 终端换 IP 后的重新发现：只在当前地址连不上时触发，
 * 扫描该终端近期出现过的 /24 网段，找「9223 可连 + 是 Chrome」的候选地址。
 * 只是给出候选，最终是否切换由用户确认。
 */
@Service
public class CdpRediscoverService {

    private static final int PROXY_PORT = 9223;
    private static final int CONNECT_TIMEOUT_MS = 300;
    private static final int MAX_SUBNETS = 3;
    private static final int MAX_CANDIDATES = 5;
    /** 扫描线程池复用，别每次重发现都新建 48 个线程。 */
    private static final ExecutorService SCAN_POOL = Executors.newFixedThreadPool(48, r -> {
        Thread t = new Thread(r, "cdp-rediscover-scan");
        t.setDaemon(true);
        return t;
    });

    private final CdpTerminalStore store;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(1500))
            .build();

    public CdpRediscoverService(CdpTerminalStore store, ObjectMapper mapper) {
        this.store = store;
        this.mapper = mapper;
    }

    public Map<String, Object> rediscover(Map<String, Object> terminal) {
        String code = String.valueOf(terminal.get("code"));
        String current = String.valueOf(terminal.get("host"));
        int port = ((Number) terminal.get("port")).intValue();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("currentHost", current);

        CdpClient client = new CdpClient(current, port, mapper);
        if (Boolean.TRUE.equals(client.status().get("available"))) {
            out.put("online", true);
            out.put("candidates", List.of());
            return out;
        }

        LinkedHashSet<String> subnets = new LinkedHashSet<>();
        addSubnet(subnets, current);
        for (String h : store.recentHosts(code, 10)) {
            addSubnet(subnets, h);
        }
        List<String> subnetList = subnets.stream().limit(MAX_SUBNETS).toList();
        out.put("online", false);
        out.put("subnets", subnetList);

        Set<String> excluded = new HashSet<>(store.otherHosts(code));
        excluded.add(current);

        List<Map<String, Object>> candidates = new ArrayList<>();
        for (String host : scan(subnetList, excluded)) {
            String browser = chromeBrowser(host);
            if (browser != null) {
                candidates.add(Map.of("host", host, "port", PROXY_PORT, "browser", browser));
            }
            if (candidates.size() >= MAX_CANDIDATES) {
                break;
            }
        }
        out.put("candidates", candidates);
        return out;
    }

    private static void addSubnet(Set<String> subnets, String host) {
        if (host == null) {
            return;
        }
        int idx = host.lastIndexOf('.');
        if (idx > 0) {
            subnets.add(host.substring(0, idx));
        }
    }

    /** 并发探测网段内 9223 端口，返回可连的主机。 */
    private List<String> scan(List<String> subnets, Set<String> excluded) {
        List<String> found = new ArrayList<>();
        if (subnets.isEmpty()) {
            return found;
        }
        List<Callable<String>> tasks = new ArrayList<>();
        for (String subnet : subnets) {
            for (int i = 1; i <= 254; i++) {
                String host = subnet + "." + i;
                if (excluded.contains(host)) {
                    continue;
                }
                tasks.add(() -> portOpen(host) ? host : null);
            }
        }
        ExecutorService pool = SCAN_POOL;
        try {
            List<Future<String>> results = pool.invokeAll(tasks, 8, TimeUnit.SECONDS);
            for (Future<String> f : results) {
                if (f.isCancelled()) {
                    continue;
                }
                try {
                    String host = f.get();
                    if (host != null) {
                        found.add(host);
                    }
                } catch (Exception ignore) {
                    // 单机探测失败忽略
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return found;
    }

    private static boolean portOpen(String host) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, PROXY_PORT), CONNECT_TIMEOUT_MS);
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    /** 端口通了还要确认是 Chrome 的调试端口，避免误判别的服务。 */
    private String chromeBrowser(String host) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://" + host + ":" + PROXY_PORT + "/json/version"))
                    .timeout(Duration.ofSeconds(2))
                    .GET()
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                return null;
            }
            JsonNode node = mapper.readTree(resp.body());
            String browser = node.path("Browser").asText("");
            return browser.toLowerCase().contains("chrome") ? browser : null;
        } catch (Exception ex) {
            return null;
        }
    }
}
