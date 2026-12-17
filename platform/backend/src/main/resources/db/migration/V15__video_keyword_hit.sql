-- 关键词相关性打标：搜索词去掉 AI 泛词后的限定词与标题是否命中（2-gram 重叠）
-- 1 命中，0 未命中，NULL 不适用（feed 流无搜索词，或搜索词只有泛词）。只打标不拦截。

ALTER TABLE videos
  ADD COLUMN keyword_hit TINYINT DEFAULT NULL AFTER search_keyword;
