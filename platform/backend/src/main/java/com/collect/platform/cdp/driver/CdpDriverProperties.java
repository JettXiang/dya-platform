package com.collect.platform.cdp.driver;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 下滑驱动的节奏参数。原来这些数字写死在浏览器端定时器里，
 * 下沉到后端后统一放进配置，改了不用重新打包前端。
 */
@Component
@ConfigurationProperties(prefix = "app.cdp.driver")
public class CdpDriverProperties {

    /** 总开关：false 时所有槽位拒绝启动，退回前端手动操作。 */
    private boolean enabled = true;

    /** 精选页每屏间隔，不限时。 */
    private long feedIntervalMs = 1800;

    /** 搜索页基准间隔。 */
    private long searchBaseIntervalMs = 3600;

    /** 搜索页自适应上限，连续没新内容时逐步放慢到这里。 */
    private long searchMaxIntervalMs = 8000;

    /** 搜索单次时长上限，到点自动停。 */
    private long searchMaxDurationMs = 5 * 60 * 1000L;

    /** 搜索滚多少屏换词。 */
    private int switchSearchAfter = 30;

    /** 精选滚多少屏换栏目。 */
    private int switchFeedAfter = 40;

    /** 换词冷却，冷却期内到屏数也不换（强制换词不受限）。 */
    private long switchCooldownMs = 5 * 60 * 1000L;

    /** 连续多久没有新增扫描内容就强制换词。 */
    private long noProgressRotateMs = 60 * 1000L;

    /** 下滑停止后多久没有任何搜索操作就自动取词续跑，0 表示关闭。 */
    private long autoSearchIdleMs = 3 * 60 * 1000L;

    /** 没有任何前端页面时，驱动最长还跑多久；超过就停机释放终端。 */
    private long idleStopMs = 30 * 60 * 1000L;

    /** 验证码暂停期间多久探测一次是否已解封。 */
    private long blockedProbeMs = 8000;

    /** 通道断开后的首次重连等待。 */
    private long offlineBackoffStartMs = 5000;

    /** 通道断开后的重连等待上限。 */
    private long offlineBackoffMaxMs = 60000;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public long getFeedIntervalMs() {
        return feedIntervalMs;
    }

    public void setFeedIntervalMs(long feedIntervalMs) {
        this.feedIntervalMs = feedIntervalMs;
    }

    public long getSearchBaseIntervalMs() {
        return searchBaseIntervalMs;
    }

    public void setSearchBaseIntervalMs(long searchBaseIntervalMs) {
        this.searchBaseIntervalMs = searchBaseIntervalMs;
    }

    public long getSearchMaxIntervalMs() {
        return searchMaxIntervalMs;
    }

    public void setSearchMaxIntervalMs(long searchMaxIntervalMs) {
        this.searchMaxIntervalMs = searchMaxIntervalMs;
    }

    public long getSearchMaxDurationMs() {
        return searchMaxDurationMs;
    }

    public void setSearchMaxDurationMs(long searchMaxDurationMs) {
        this.searchMaxDurationMs = searchMaxDurationMs;
    }

    public int getSwitchSearchAfter() {
        return switchSearchAfter;
    }

    public void setSwitchSearchAfter(int switchSearchAfter) {
        this.switchSearchAfter = switchSearchAfter;
    }

    public int getSwitchFeedAfter() {
        return switchFeedAfter;
    }

    public void setSwitchFeedAfter(int switchFeedAfter) {
        this.switchFeedAfter = switchFeedAfter;
    }

    public long getSwitchCooldownMs() {
        return switchCooldownMs;
    }

    public void setSwitchCooldownMs(long switchCooldownMs) {
        this.switchCooldownMs = switchCooldownMs;
    }

    public long getNoProgressRotateMs() {
        return noProgressRotateMs;
    }

    public void setNoProgressRotateMs(long noProgressRotateMs) {
        this.noProgressRotateMs = noProgressRotateMs;
    }

    public long getAutoSearchIdleMs() {
        return autoSearchIdleMs;
    }

    public void setAutoSearchIdleMs(long autoSearchIdleMs) {
        this.autoSearchIdleMs = autoSearchIdleMs;
    }

    public long getIdleStopMs() {
        return idleStopMs;
    }

    public void setIdleStopMs(long idleStopMs) {
        this.idleStopMs = idleStopMs;
    }

    public long getBlockedProbeMs() {
        return blockedProbeMs;
    }

    public void setBlockedProbeMs(long blockedProbeMs) {
        this.blockedProbeMs = blockedProbeMs;
    }

    public long getOfflineBackoffStartMs() {
        return offlineBackoffStartMs;
    }

    public void setOfflineBackoffStartMs(long offlineBackoffStartMs) {
        this.offlineBackoffStartMs = offlineBackoffStartMs;
    }

    public long getOfflineBackoffMaxMs() {
        return offlineBackoffMaxMs;
    }

    public void setOfflineBackoffMaxMs(long offlineBackoffMaxMs) {
        this.offlineBackoffMaxMs = offlineBackoffMaxMs;
    }
}
