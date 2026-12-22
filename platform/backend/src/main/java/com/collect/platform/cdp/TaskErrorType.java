package com.collect.platform.cdp;

/**
 * 异常分类（与方案 5.2 一致）：分类必须基于可观察证据，502 属于网关异常，不能直接等同平台限流。
 */
public enum TaskErrorType {
    NETWORK("网络异常"),
    GATEWAY_502("网关异常"),
    RATE_LIMIT("平台限流"),
    CAPTCHA("验证码异常"),
    BROWSER("浏览器异常"),
    PROGRAM("程序异常"),
    LOGIN_INVALID("登录失效"),
    DATA("数据异常"),
    STORAGE("存储异常"),
    UNKNOWN("未知异常");

    private final String label;

    TaskErrorType(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    /** 宽松解析：未知/空值回退到 null（或 UNKNOWN），便于事件表写入旧 reason 文本。 */
    public static TaskErrorType parse(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        try {
            return TaskErrorType.valueOf(code.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            return UNKNOWN;
        }
    }
}
