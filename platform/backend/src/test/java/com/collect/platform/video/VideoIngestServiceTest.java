package com.collect.platform.video;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VideoIngestServiceTest {

    private final VideoIngestService service = new VideoIngestService(null);

    private static Map<String, Object> item(String desc, String nickname, String signature) {
        Map<String, Object> item = new HashMap<>();
        item.put("aweme_id", "1001");
        item.put("desc", desc);
        if (nickname != null || signature != null) {
            Map<String, Object> author = new HashMap<>();
            author.put("sec_uid", "sec-1");
            author.put("nickname", nickname);
            author.put("signature", signature);
            item.put("author", author);
        }
        return item;
    }

    @Test
    void officialDeclarationIsSeparatedFromTextSignal() {
        VideoIngestService.Judgement plain = service.judge(item("今天天气不错", "路人", null));
        assertFalse(plain.hasAi());
        assertFalse(plain.aiSignal());
        assertFalse(plain.qualified());

        Map<String, Object> declared = item("第1集", "路人", null);
        declared.put("aigc_info", Map.of("aigc_label_type", 1));
        VideoIngestService.Judgement official = service.judge(declared);
        assertTrue(official.hasAi());
        assertTrue(official.qualified());

        VideoIngestService.Judgement textOnly = service.judge(item("AI短剧 霸总 第1集", "路人", null));
        assertFalse(textOnly.hasAi());
        assertTrue(textOnly.aiSignal());
        assertTrue(textOnly.qualified());
    }

    @Test
    void genericSignalRequiresDramaForm() {
        assertFalse(service.judge(item("aigc 美食制作过程", "路人", null)).qualified());
        assertTrue(service.judge(item("aigc 动画 第3集", "路人", null)).qualified());
        assertTrue(service.judge(item("aigc 动画 合集", "路人", null)).qualified());
    }

    @Test
    void authorSignalCannotQualifyAlone() {
        VideoIngestService.Judgement alone = service.judge(item("今天更新啦", "AI短剧导演", "专注AI漫剧"));
        assertFalse(alone.qualified());
        assertFalse(alone.hasAi());
        assertTrue(alone.aiSignal());

        assertTrue(service.judge(item("第2集 更新啦", "AI短剧导演", null)).qualified());
    }

    @Test
    void excludesTutorialPromoAndNonDrama() {
        assertFalse(service.judge(item("AI短剧 教程 从0到1", "路人", null)).qualified());
        assertFalse(service.judge(item("AI短剧 霸总 第1集 广告", "路人", null)).qualified());
        assertFalse(service.judge(item("AI短剧 霸总 第1集 沙雕", "路人", null)).qualified());

        Map<String, Object> image = item("AI短剧 霸总 第1集", "路人", null);
        image.put("aweme_type", 68);
        assertFalse(service.judge(image).qualified());
    }

    @Test
    void keywordHitRequiresWholeWordOrMajorityGrams() {
        assertEquals(0, VideoIngestService.keywordHit("ai短剧 偏心父母", "父母爱情故事"));
        assertEquals(1, VideoIngestService.keywordHit("ai短剧 偏心父母", "偏心父母 第1集"));
        assertEquals(1, VideoIngestService.keywordHit("ai短剧 偏心父母", "偏心的父母"));
        assertEquals(0, VideoIngestService.keywordHit("ai短剧 大女主", "女主重生"));
        assertEquals(1, VideoIngestService.keywordHit("ai短剧 大女主", "大女主逆袭"));
        assertEquals(1, VideoIngestService.keywordHit("ai短剧 重生", "重生之豪门"));
        assertEquals(1, VideoIngestService.keywordHit("ai短剧 萌宝、", "萌宝驾到"));
        assertNull(VideoIngestService.keywordHit("ai短剧", "随便什么标题"));
    }

    @Test
    void judgeExposesSignalFlagsForQualityScore() {
        Map<String, Object> declared = item("今天更新啦", "路人", null);
        declared.put("aigc_info", Map.of("aigc_label_type", 1));
        VideoIngestService.Judgement low = service.judge(declared);
        assertTrue(low.hasAi());
        assertTrue(low.qualified());
        assertFalse(low.dramaForm());
        assertFalse(low.coreSignal());

        Map<String, Object> drama = item("AI漫剧 霸总 第1集", "路人", null);
        drama.put("aigc_info", Map.of("aigc_label_type", 1));
        VideoIngestService.Judgement full = service.judge(drama);
        assertTrue(full.hasAi());
        assertTrue(full.dramaForm());
        assertTrue(full.coreSignal());
    }

    @Test
    void qualityScoreSeparatesCandidateFromPromoted() {
        VideoIngestService.Judgement officialOnly = new VideoIngestService.Judgement(
                false, true, false, null, null, 1, true, false, false, false, false);
        VideoIngestService.QualityScore bare = VideoIngestService.qualityScore(officialOnly, 0, 0, null);
        assertEquals(40, bare.score());
        assertTrue(bare.score() < VideoIngestService.CANDIDATE_PROMOTE_SCORE);

        VideoIngestService.QualityScore noHit = VideoIngestService.qualityScore(officialOnly, 50, 10, 0);
        assertEquals(40, noHit.score());

        VideoIngestService.QualityScore promoted = VideoIngestService.qualityScore(officialOnly, 10000, 500, 1);
        assertEquals(75, promoted.score());
        assertTrue(promoted.score() >= VideoIngestService.CANDIDATE_PROMOTE_SCORE);
        assertTrue(promoted.detail().contains("官方AI声明"));
        assertTrue(promoted.detail().contains("关键词命中"));
        assertTrue(promoted.detail().contains("互动热度"));

        VideoIngestService.QualityScore hot = VideoIngestService.qualityScore(officialOnly, 10000, 500, 0);
        assertEquals(60, hot.score());
    }

    @Test
    void qualityScoreCapsAtHundred() {
        VideoIngestService.Judgement strong = new VideoIngestService.Judgement(
                true, true, true, "m1", "AI短剧合集", 1, true, true, true, true, true);
        assertEquals(100, VideoIngestService.qualityScore(strong, 10000, 500, 1).score());
    }
}
