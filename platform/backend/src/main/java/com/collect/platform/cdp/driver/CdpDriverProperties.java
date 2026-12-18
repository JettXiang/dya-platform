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

    /** 自动模式下换词前休息时长下限：搜完一个词下滑到底后先歇一会儿，降低搜索风控。 */
    private long searchSwitchRestMinMs = 3 * 60 * 1000L;

    /** 换词前休息时长上限。 */
    private long searchSwitchRestMaxMs = 5 * 60 * 1000L;

    /** 下滑停止后多久没有任何搜索操作就自动取词续跑，0 表示关闭。 */
    private long autoSearchIdleMs = 3 * 60 * 1000L;

    /** 没有任何前端页面时，驱动最长还跑多久；超过就停机释放终端。 */
    private long idleStopMs = 30 * 60 * 1000L;

    /** 验证码暂停期间多久探测一次是否已解封。 */
    private long blockedProbeMs = 8000;

    /* ================= 限流退避（502/验证码/限流后的冷却） ================= */

    /** 命中 502/验证码/限流后的首次冷却时长；连续命中按 2 倍递增。 */
    private long blockBackoffStartMs = 15 * 60 * 1000L;

    /** 冷却时长上限。 */
    private long blockBackoffMaxMs = 120 * 60 * 1000L;

    /** 当天同一槽位命中限流达到该次数后暂停到次日（0 表示不限制）。 */
    private int blockMaxPerDay = 3;

    /** 限流解除后的降速运行时长（0 表示不降速）。 */
    private long blockRecoverSlowMs = 10 * 60 * 1000L;

    /** 降速期间的间隔倍率。 */
    private double blockRecoverSlowFactor = 1.5;

    /** 页面内虚拟光标：仅抖音页面显示，跟随真实鼠标事件移动（纯可视化，不参与风控对抗）。 */
    private boolean virtualCursorEnabled = true;

    /** 通道断开后的首次重连等待。 */
    private long offlineBackoffStartMs = 5000;

    /** 通道断开后的重连等待上限。 */
    private long offlineBackoffMaxMs = 60000;

    /* ================= 行为拟人化 ================= */

    /** 下滑间隔随机抖动比例（0.4 = ±40%），让节奏不是固定值。 */
    private double intervalJitter = 0.4;

    /** 单次滚动距离随机下限（像素）。 */
    private int wheelMinDistance = 520;

    /** 单次滚动距离随机上限（像素）。 */
    private int wheelMaxDistance = 900;

    /** 每滚多少屏随机休息一次，0 表示不休息。 */
    private int restEveryScreens = 12;

    /** 随机休息时长下限。 */
    private long restMinMs = 10000;

    /** 随机休息时长上限。 */
    private long restMaxMs = 20000;

    /** 夜间（22:00-08:00）是否自动降频。 */
    private boolean nightSlowdown = true;

    /** 夜间间隔放大倍数。 */
    private double nightSlowdownFactor = 1.5;

    /* ================= 养号模式：点进详情观看 ================= */

    /** 养号模式总开关：下滑过程中点进视频观看。 */
    private boolean watchEnabled = true;

    /** 每屏点击进详情的概率（0~1）。 */
    private double clickProbability = 0.25;

    /** 观看比例：按视频时长的百分比看。 */
    private double watchRatio = 0.85;

    /** 单次观看最短时长，短视频也至少停这么久。 */
    private long minWatchMs = 8000;

    /** 单次观看最长时长，长视频按这个截断。 */
    private long maxWatchMs = 45000;

    /** 点击后等待详情页加载的时间。 */
    private long detailLoadWaitMs = 2500;

    /* ================= 三连养号（默认关闭，小号灰度时打开） ================= */

    /** 点赞/收藏/关注总开关，默认关闭。 */
    private boolean interactEnabled = false;

    /** 点赞概率。 */
    private double likeProbability = 0.5;

    /** 收藏概率。 */
    private double collectProbability = 0.25;

    /** 关注概率。 */
    private double followProbability = 0.1;

    /** 每天三连总次数上限，超过当天不再互动。 */
    private int dailyInteractLimit = 50;

    /** 只对识别为 AI 漫剧的视频三连，其余内容只看不互动。 */
    private boolean interactAiOnly = true;

    /** 三连点击走拟人鼠标轨迹（CDP 真实鼠标事件）；关掉退回 JS click。 */
    private boolean humanClickEnabled = true;

    /** 拟人点击抖动强度 0-100（55 ≈ 中档）。 */
    private int jitterPercent = 55;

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

    public long getSearchSwitchRestMinMs() {
        return searchSwitchRestMinMs;
    }

    public void setSearchSwitchRestMinMs(long searchSwitchRestMinMs) {
        this.searchSwitchRestMinMs = searchSwitchRestMinMs;
    }

    public long getSearchSwitchRestMaxMs() {
        return searchSwitchRestMaxMs;
    }

    public void setSearchSwitchRestMaxMs(long searchSwitchRestMaxMs) {
        this.searchSwitchRestMaxMs = searchSwitchRestMaxMs;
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

    public long getBlockBackoffStartMs() {
        return blockBackoffStartMs;
    }

    public void setBlockBackoffStartMs(long blockBackoffStartMs) {
        this.blockBackoffStartMs = blockBackoffStartMs;
    }

    public long getBlockBackoffMaxMs() {
        return blockBackoffMaxMs;
    }

    public void setBlockBackoffMaxMs(long blockBackoffMaxMs) {
        this.blockBackoffMaxMs = blockBackoffMaxMs;
    }

    public int getBlockMaxPerDay() {
        return blockMaxPerDay;
    }

    public void setBlockMaxPerDay(int blockMaxPerDay) {
        this.blockMaxPerDay = blockMaxPerDay;
    }

    public long getBlockRecoverSlowMs() {
        return blockRecoverSlowMs;
    }

    public void setBlockRecoverSlowMs(long blockRecoverSlowMs) {
        this.blockRecoverSlowMs = blockRecoverSlowMs;
    }

    public double getBlockRecoverSlowFactor() {
        return blockRecoverSlowFactor;
    }

    public void setBlockRecoverSlowFactor(double blockRecoverSlowFactor) {
        this.blockRecoverSlowFactor = blockRecoverSlowFactor;
    }

    public boolean isVirtualCursorEnabled() {
        return virtualCursorEnabled;
    }

    public void setVirtualCursorEnabled(boolean virtualCursorEnabled) {
        this.virtualCursorEnabled = virtualCursorEnabled;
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

    public double getIntervalJitter() {
        return intervalJitter;
    }

    public void setIntervalJitter(double intervalJitter) {
        this.intervalJitter = intervalJitter;
    }

    public int getWheelMinDistance() {
        return wheelMinDistance;
    }

    public void setWheelMinDistance(int wheelMinDistance) {
        this.wheelMinDistance = wheelMinDistance;
    }

    public int getWheelMaxDistance() {
        return wheelMaxDistance;
    }

    public void setWheelMaxDistance(int wheelMaxDistance) {
        this.wheelMaxDistance = wheelMaxDistance;
    }

    public int getRestEveryScreens() {
        return restEveryScreens;
    }

    public void setRestEveryScreens(int restEveryScreens) {
        this.restEveryScreens = restEveryScreens;
    }

    public long getRestMinMs() {
        return restMinMs;
    }

    public void setRestMinMs(long restMinMs) {
        this.restMinMs = restMinMs;
    }

    public long getRestMaxMs() {
        return restMaxMs;
    }

    public void setRestMaxMs(long restMaxMs) {
        this.restMaxMs = restMaxMs;
    }

    public boolean isNightSlowdown() {
        return nightSlowdown;
    }

    public void setNightSlowdown(boolean nightSlowdown) {
        this.nightSlowdown = nightSlowdown;
    }

    public double getNightSlowdownFactor() {
        return nightSlowdownFactor;
    }

    public void setNightSlowdownFactor(double nightSlowdownFactor) {
        this.nightSlowdownFactor = nightSlowdownFactor;
    }

    public boolean isWatchEnabled() {
        return watchEnabled;
    }

    public void setWatchEnabled(boolean watchEnabled) {
        this.watchEnabled = watchEnabled;
    }

    public double getClickProbability() {
        return clickProbability;
    }

    public void setClickProbability(double clickProbability) {
        this.clickProbability = clickProbability;
    }

    public double getWatchRatio() {
        return watchRatio;
    }

    public void setWatchRatio(double watchRatio) {
        this.watchRatio = watchRatio;
    }

    public long getMinWatchMs() {
        return minWatchMs;
    }

    public void setMinWatchMs(long minWatchMs) {
        this.minWatchMs = minWatchMs;
    }

    public long getMaxWatchMs() {
        return maxWatchMs;
    }

    public void setMaxWatchMs(long maxWatchMs) {
        this.maxWatchMs = maxWatchMs;
    }

    public long getDetailLoadWaitMs() {
        return detailLoadWaitMs;
    }

    public void setDetailLoadWaitMs(long detailLoadWaitMs) {
        this.detailLoadWaitMs = detailLoadWaitMs;
    }

    public boolean isInteractEnabled() {
        return interactEnabled;
    }

    public void setInteractEnabled(boolean interactEnabled) {
        this.interactEnabled = interactEnabled;
    }

    public double getLikeProbability() {
        return likeProbability;
    }

    public void setLikeProbability(double likeProbability) {
        this.likeProbability = likeProbability;
    }

    public double getCollectProbability() {
        return collectProbability;
    }

    public void setCollectProbability(double collectProbability) {
        this.collectProbability = collectProbability;
    }

    public double getFollowProbability() {
        return followProbability;
    }

    public void setFollowProbability(double followProbability) {
        this.followProbability = followProbability;
    }

    public int getDailyInteractLimit() {
        return dailyInteractLimit;
    }

    public void setDailyInteractLimit(int dailyInteractLimit) {
        this.dailyInteractLimit = dailyInteractLimit;
    }

    public boolean isInteractAiOnly() {
        return interactAiOnly;
    }

    public void setInteractAiOnly(boolean interactAiOnly) {
        this.interactAiOnly = interactAiOnly;
    }

    public boolean isHumanClickEnabled() {
        return humanClickEnabled;
    }

    public void setHumanClickEnabled(boolean humanClickEnabled) {
        this.humanClickEnabled = humanClickEnabled;
    }

    public int getJitterPercent() {
        return jitterPercent;
    }

    public void setJitterPercent(int jitterPercent) {
        this.jitterPercent = jitterPercent;
    }
}
