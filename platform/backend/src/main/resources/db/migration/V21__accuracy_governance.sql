-- 准确率治理：AI 信号与官方声明分离、历史错位打标清洗
-- 1) ai_signal 记录文案/作者中的 AI 信号；has_ai 只保留官方 AI 声明口径
ALTER TABLE videos
  ADD COLUMN ai_signal TINYINT DEFAULT NULL AFTER has_ai;

-- 历史 has_ai 是“文本出现 AI 词”的粗口径（全表为 1），回填为 ai_signal；has_ai 仅保留有官方 AI 标签的记录
UPDATE videos SET ai_signal = has_ai WHERE ai_signal IS NULL;
UPDATE videos SET has_ai = 0 WHERE aigc_label_type IS NULL;

-- 2) keyword_hit 只对搜索槽位有意义：清掉 feed 或来源不明的历史错位标记
UPDATE videos SET keyword_hit = NULL
 WHERE keyword_hit IS NOT NULL
   AND (slot = 'feed' OR (slot IS NULL AND search_keyword IS NULL));
