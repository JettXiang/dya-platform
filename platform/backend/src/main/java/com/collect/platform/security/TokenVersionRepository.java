package com.collect.platform.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 令牌版本查询：用户停用或改密后 token_version 变化，旧令牌立即失效。
 */
@Repository
public class TokenVersionRepository {

    private final JdbcTemplate jdbc;

    public TokenVersionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 用户不存在或已停用时返回 null，由鉴权过滤器统一回 401，而不是抛异常变 500。 */
    public Integer currentVersion(long userId) {
        List<Integer> rows = jdbc.query(
                "SELECT token_version FROM users WHERE id = ? AND status = 1",
                (rs, rowNum) -> rs.getInt(1), userId);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
