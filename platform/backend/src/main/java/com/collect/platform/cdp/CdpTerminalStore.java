package com.collect.platform.cdp;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 采集终端注册表：一台终端 = 一台电脑上的专用 Chrome（host + 调试端口）。
 * 支持多终端，采集员各绑各的。
 */
@Component
public class CdpTerminalStore {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public CdpTerminalStore(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public List<Map<String, Object>> list() {
        return jdbc.queryForList("""
                SELECT id, code, name, host, port, owner_code, douyin_account, note,
                       cpu_pct, mem_pct, disk_pct, metrics_at, created_at
                FROM cdp_terminals ORDER BY id
                """);
    }

    public Map<String, Object> byCode(String code) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, code, name, host, port, owner_code, douyin_account, note
                FROM cdp_terminals WHERE code = ?
                """, code);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> byId(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, code, name, host, port, owner_code, douyin_account, note
                FROM cdp_terminals WHERE id = ?
                """, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 新增终端；编码重复时由调用方捕获 DataIntegrityViolationException。 */
    public void create(String code, String name, String host, int port,
                       String ownerCode, String douyinAccount, String note) {
        jdbc.update("""
                INSERT INTO cdp_terminals (code, name, host, port, owner_code, douyin_account, note)
                VALUES (?,?,?,?,?,?,?)
                """, code, name, host, port, ownerCode, douyinAccount, note);
        recordHost(code, host);
    }

    public Long findIdByCode(String code) {
        return jdbc.queryForObject("SELECT id FROM cdp_terminals WHERE code = ?", Long.class, code);
    }

    public void update(long id, String name, String host, int port,
                       String ownerCode, String douyinAccount, String note) {
        jdbc.update("""
                UPDATE cdp_terminals SET name = ?, host = ?, port = ?, owner_code = ?,
                       douyin_account = ?, note = ? WHERE id = ?
                """, name, host, port, ownerCode, douyinAccount, note, id);
        jdbc.queryForList("SELECT code FROM cdp_terminals WHERE id = ?", id).stream().findFirst()
                .ifPresent(row -> recordHost(String.valueOf(row.get("code")), host));
    }

    public int delete(long id) {
        return jdbc.update("DELETE FROM cdp_terminals WHERE id = ?", id);
    }

    /**
     * 采集端上报当前地址：已存在则更新，不存在则自动登记（待管理员分配归属）。
     * @return true 表示本次是自动新建
     */
    public boolean announce(String code, String host, int port, String name) {
        return announce(code, host, port, name, null, null, null);
    }

    /** 带资源指标的上报：cpu/mem/disk 百分比（旧代理不传时为 null，保留上一次值）。 */
    public boolean announce(String code, String host, int port, String name, Double cpu, Double mem, Double disk) {
        boolean hasMetrics = cpu != null || mem != null || disk != null;
        int n;
        if (hasMetrics) {
            n = jdbc.update("""
                    UPDATE cdp_terminals
                    SET host = ?, port = ?, cpu_pct = COALESCE(?, cpu_pct), mem_pct = COALESCE(?, mem_pct),
                        disk_pct = COALESCE(?, disk_pct), metrics_at = NOW(3)
                    WHERE code = ?
                    """, host, port, cpu, mem, disk, code);
        } else {
            n = jdbc.update("UPDATE cdp_terminals SET host = ?, port = ? WHERE code = ?", host, port, code);
        }
        recordHost(code, host);
        if (n > 0) {
            bindOwnerIfUserExists(code);
            return false;
        }
        try {
            jdbc.update("""
                    INSERT INTO cdp_terminals
                      (code, name, host, port, owner_code, douyin_account, note, cpu_pct, mem_pct, disk_pct, metrics_at)
                    VALUES (?,?,?,?,NULL,NULL,?,?,?,?, CASE WHEN ? THEN NOW(3) ELSE NULL END)
                    """, code, name == null ? code : name, host, port, "自动注册，待分配归属账号",
                    cpu, mem, disk, hasMetrics);
            bindOwnerIfUserExists(code);
            return true;
        } catch (DataIntegrityViolationException dup) {
            // 并发上报时另一条已经建好了，退回纯更新
            jdbc.update("UPDATE cdp_terminals SET host = ?, port = ? WHERE code = ?", host, port, code);
            bindOwnerIfUserExists(code);
            return false;
        }
    }

    /**
     * 终端编码正好等于某个启用账号的编码时，自动把归属账号补成该编码：
     * 采集端 terminal-code.txt 写自己的账号编码即可自动出现在名下，不用管理员再手动分配。
     * 已经分配过归属的终端不动。
     */
    private void bindOwnerIfUserExists(String code) {
        if (code == null || code.isBlank()) {
            return;
        }
        try {
            jdbc.update("""
                    UPDATE cdp_terminals t
                    SET t.owner_code = t.code
                    WHERE t.code = ? AND (t.owner_code IS NULL OR t.owner_code = '')
                      AND EXISTS (SELECT 1 FROM users u WHERE u.code = t.code AND u.status = 1)
                    """, code);
        } catch (Exception ex) {
            // 自动归属失败不影响地址上报
        }
    }

    /** 记录终端用过的地址，供换 IP 后重新发现。 */
    public void recordHost(String code, String host) {
        if (code == null || host == null || host.isBlank()) {
            return;
        }
        jdbc.update("""
                INSERT INTO cdp_terminal_hosts (code, host, seen_at) VALUES (?,?,NOW(3))
                ON DUPLICATE KEY UPDATE seen_at = NOW(3)
                """, code, host);
    }

    /** 该终端最近用过的地址，新的在前。 */
    public List<String> recentHosts(String code, int limit) {
        List<String> out = new java.util.ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT host FROM cdp_terminal_hosts WHERE code = ? ORDER BY seen_at DESC LIMIT ?", code, limit)) {
            out.add(String.valueOf(row.get("host")));
        }
        return out;
    }

    /** 其他终端当前登记的地址，重新发现时要排除，避免串机。 */
    public List<String> otherHosts(String code) {
        List<String> out = new java.util.ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT host FROM cdp_terminals WHERE code <> ?", code)) {
            out.add(String.valueOf(row.get("host")));
        }
        return out;
    }

    /** 按终端建一个只读 CDP 客户端（不复用全局默认端点）。 */
    public CdpClient clientFor(Map<String, Object> terminal) {
        String host = String.valueOf(terminal.get("host"));
        int port = ((Number) terminal.get("port")).intValue();
        return new CdpClient(host, port, mapper);
    }

    /** 终端在线状态：探一次 /json/version，顺便带出标签页标题。 */
    public Map<String, Object> probe(Map<String, Object> terminal) {
        Map<String, Object> out = new LinkedHashMap<>(terminal);
        CdpClient client = clientFor(terminal);
        Map<String, Object> st = client.status();
        out.put("online", Boolean.TRUE.equals(st.get("available")));
        out.put("endpoint", client.baseUrl());
        out.put("browser", st.get("browser"));
        out.put("error", st.get("error"));
        out.put("pages", st.get("pages"));
        return out;
    }
}
