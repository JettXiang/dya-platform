<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api } from '../api'

/* 质量治理：候选池转正、每日人工抽检、选词加权与自动停用 */
const yesterday = () => new Date(Date.now() - 24 * 3600 * 1000).toLocaleDateString('en-CA', { timeZone: 'Asia/Shanghai' })

const tab = ref('candidates')
const spotLoaded = ref(false)
const kwLoaded = ref(false)

/* ============ 候选池 ============ */
const candLoading = ref(false)
const candSummary = ref({})
const candItems = ref([])
const candTotal = ref(0)
const candFilter = ref({ status: '', keyword: '' })
const candPage = ref(1)
const candSize = ref(20)

async function loadCandidates() {
  candLoading.value = true
  try {
    const [s, l] = await Promise.all([
      api.qualityCandidateSummary(),
      api.qualityCandidates({
        status: candFilter.value.status,
        keyword: candFilter.value.keyword,
        page: candPage.value,
        size: candSize.value
      })
    ])
    candSummary.value = (s && s.data) || {}
    const d = (l && l.data) || {}
    candItems.value = d.items || []
    candTotal.value = d.total || 0
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    candLoading.value = false
  }
}
function searchCandidates() {
  candPage.value = 1
  loadCandidates()
}
function onCandPage(p) {
  candPage.value = p
  loadCandidates()
}
function scoreType(v) {
  const n = Number(v || 0)
  return n >= 60 ? 'success' : n >= 50 ? 'warning' : 'info'
}
function candidateStatusText(s) {
  return s === 'PROMOTED' ? '已转正' : '候选'
}

/* ============ 人工抽检 ============ */
const spotDate = ref(yesterday())
const spotLoading = ref(false)
const spotData = ref({ summary: {}, items: [] })
const spotSummary = computed(() => spotData.value.summary || {})
const spotItems = computed(() => spotData.value.items || [])

async function loadSpotChecks() {
  spotLoading.value = true
  try {
    const r = await api.spotChecks(spotDate.value)
    spotData.value = (r && r.data) || { summary: {}, items: [] }
    spotLoaded.value = true
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    spotLoading.value = false
  }
}
async function generateSpotChecks() {
  spotLoading.value = true
  try {
    const r = await api.generateSpotChecks(spotDate.value)
    spotData.value = (r && r.data) || { summary: {}, items: [] }
    spotLoaded.value = true
    ElMessage.success('抽检批次已生成')
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    spotLoading.value = false
  }
}
async function reviewSpot(row, verdict) {
  let reason = row.reason || ''
  if (verdict !== 'PENDING') {
    const label = verdict === 'RELEVANT' ? '相关' : '不相关'
    try {
      const r = await ElMessageBox.prompt(`标注为「${label}」，可填写原因（选填）`, '人工抽检', {
        inputValue: reason,
        inputPlaceholder: '如：明显不是短剧 / 教程 / 与主题无关',
        confirmButtonText: '确定',
        cancelButtonText: '取消',
        inputValidator: () => true
      })
      reason = (r && r.value) || ''
    } catch (e) {
      return
    }
  }
  try {
    const r = await api.reviewSpotCheck(row.id, { verdict, reason })
    spotData.value = (r && r.data) || spotData.value
    ElMessage.success(verdict === 'PENDING' ? '已重置为待检' : '标注已保存')
  } catch (e) {
    ElMessage.error(e.message)
  }
}
function verdictLabel(v) {
  return v === 'RELEVANT' ? '相关' : v === 'IRRELEVANT' ? '不相关' : '待检'
}
function verdictType(v) {
  return v === 'RELEVANT' ? 'success' : v === 'IRRELEVANT' ? 'danger' : 'warning'
}
function pct(v) {
  return v === null || v === undefined ? '—' : v + '%'
}

/* ============ 选词加权 ============ */
const kwLoading = ref(false)
const kwList = ref([])
const kwRecalculating = ref(false)
const kwStats = computed(() => {
  const list = kwList.value
  return {
    total: list.length,
    enabled: list.filter(k => Number(k.enabled) === 1).length,
    autoDisabled: list.filter(k => Number(k.enabled) !== 1 && k.auto_disabled_at).length,
    manualDisabled: list.filter(k => Number(k.enabled) !== 1 && !k.auto_disabled_at).length
  }
})

async function loadKeywords() {
  kwLoading.value = true
  try {
    const r = await api.qualityKeywords()
    kwList.value = (r && r.data) || []
    kwLoaded.value = true
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    kwLoading.value = false
  }
}
async function recalcKeywords() {
  kwRecalculating.value = true
  try {
    const r = await api.recalculateKeywords()
    const d = (r && r.data) || {}
    ElMessage.success(`已重算：更新 ${d.weights_updated ?? 0} 个词权重，处理 ${d.runs_processed ?? 0} 次任务，自动停用 ${d.auto_disabled ?? 0} 个词`)
    await loadKeywords()
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    kwRecalculating.value = false
  }
}
function kwStatusType(s) {
  return s === '启用' ? 'success' : s === '自动停用' ? 'danger' : 'info'
}
function fmt(v) {
  return v || '—'
}
function hideBroken(e) {
  e.target.style.display = 'none'
}

/* ============ 每日巡检 ============ */
const inspLoading = ref(false)
const inspRunning = ref(false)
const inspections = ref([])
const latestInspection = computed(() => inspections.value[0] || null)
const inspMetrics = computed(() => {
  const m = (latestInspection.value && latestInspection.value.metrics) || {}
  return {
    candidates: m.candidates || {},
    spot: m.spot_check || {},
    keywords: m.keywords || {}
  }
})

async function loadInspections() {
  inspLoading.value = true
  try {
    const r = await api.qualityInspections(14)
    inspections.value = (r && r.data) || []
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    inspLoading.value = false
  }
}
async function runInspection() {
  inspRunning.value = true
  try {
    const r = await api.runQualityInspection()
    const d = (r && r.data) || {}
    ElMessage.success(Number(d.alert_count) > 0 ? `巡检完成：发现 ${d.alert_count} 项异常` : '巡检完成：未发现异常')
    await loadInspections()
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    inspRunning.value = false
  }
}
function inspAlertType(sev) {
  return sev === 'P0' || sev === 'P1' ? 'error' : sev === 'P2' ? 'warning' : 'info'
}
function inspStatusType(s) {
  return s === 'OK' ? 'success' : 'warning'
}
function inspStatusText(s) {
  return s === 'OK' ? '正常' : '有异常'
}
function triggerText(t) {
  return t === 'schedule' ? '自动' : '手动'
}

watch(tab, (t) => {
  if (t === 'spot' && !spotLoaded.value) loadSpotChecks()
  if (t === 'keywords' && !kwLoaded.value) loadKeywords()
  if (t === 'inspection' && inspections.value.length === 0) loadInspections()
})
onMounted(() => {
  loadCandidates()
  loadInspections()
})
</script>

<template>
  <div class="quality">
    <el-alert v-if="latestInspection && Number(latestInspection.alert_count) > 0"
              type="warning" show-icon :closable="false" class="insp-banner">
      <template #title>
        最近巡检（{{ latestInspection.inspect_date }}）发现 {{ latestInspection.alert_count }} 项异常：
        <el-button link type="primary" @click="tab = 'inspection'">查看详情</el-button>
      </template>
    </el-alert>
    <el-tabs v-model="tab">
      <el-tab-pane label="候选池" name="candidates">
        <div class="dya-card">
          <div class="card-head">
            <div>
              <div class="card-eyebrow">CANDIDATE POOL</div>
              <div class="card-title">候选池 · 质量分达到 {{ candSummary.promote_score ?? 60 }} 自动转正</div>
            </div>
            <div class="card-actions">
              <el-select v-model="candFilter.status" placeholder="全部状态" clearable style="width: 130px" @change="searchCandidates">
                <el-option label="候选" value="CANDIDATE" />
                <el-option label="已转正" value="PROMOTED" />
              </el-select>
              <el-input v-model="candFilter.keyword" placeholder="标题 / 作者 / 关键词"
                        style="width: 220px" clearable @keyup.enter="searchCandidates" @clear="searchCandidates" />
              <el-button type="primary" @click="searchCandidates">查询</el-button>
              <el-button plain :loading="candLoading" @click="loadCandidates">刷新</el-button>
            </div>
          </div>
          <div class="stat-row">
            <div class="stat"><div class="stat-k">待转正候选</div><div class="stat-v">{{ candSummary.pending ?? 0 }}</div></div>
            <div class="stat"><div class="stat-k">已转正</div><div class="stat-v">{{ candSummary.promoted ?? 0 }}</div></div>
            <div class="stat"><div class="stat-k">候选平均分</div><div class="stat-v">{{ candSummary.avg_score ?? 0 }}</div></div>
            <div class="stat"><div class="stat-k">近 24h 新增</div><div class="stat-v">{{ candSummary.today_new ?? 0 }}</div></div>
            <div class="stat"><div class="stat-k">50 分以上待转正</div><div class="stat-v">{{ candSummary.near_promote ?? 0 }}</div></div>
          </div>
          <div class="dya-note" style="margin: 12px 0">
            官方 AI 声明但缺少短剧形态/核心短剧词的内容先进入候选池，避免漏采也避免直接污染正式库；质量分由官方声明、短剧词、短剧形态、关键词命中与互动热度组成，满 60 分或后续补齐短剧形态时自动转正。
          </div>
          <el-table :data="candItems" v-loading="candLoading" class="dya-table" size="small" max-height="560" empty-text="暂无候选内容">
            <el-table-column label="作品" min-width="260">
              <template #default="{ row }">
                <div class="title-cell">
                  <img v-if="row.cover_url" :src="row.cover_url" class="thumb" referrerpolicy="no-referrer" @error="hideBroken" />
                  <a v-if="row.source_url" :href="row.source_url" target="_blank" rel="noopener" class="title-link">{{ row.title || '无标题' }}</a>
                  <span v-else>{{ row.title || '无标题' }}</span>
                </div>
              </template>
            </el-table-column>
            <el-table-column prop="author_nickname" label="作者" width="130">
              <template #default="{ row }">{{ fmt(row.author_nickname) }}</template>
            </el-table-column>
            <el-table-column label="质量分" width="90">
              <template #default="{ row }">
                <el-tag size="small" :type="scoreType(row.quality_score)">{{ row.quality_score ?? 0 }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="score_detail" label="评分明细" min-width="230">
              <template #default="{ row }">{{ fmt(row.score_detail) }}</template>
            </el-table-column>
            <el-table-column label="来源" width="170">
              <template #default="{ row }">
                <div>{{ fmt(row.search_keyword) }}</div>
                <div class="mini">{{ fmt(row.slot) }}<span v-if="Number(row.keyword_hit) === 1"> · 命中</span><span v-else-if="row.keyword_hit !== null && row.keyword_hit !== undefined"> · 未命中</span></div>
              </template>
            </el-table-column>
            <el-table-column label="采集时间" width="150">
              <template #default="{ row }">{{ fmt(row.created_at) }}</template>
            </el-table-column>
            <el-table-column label="状态" width="90">
              <template #default="{ row }">
                <el-tag size="small" :type="row.status === 'PROMOTED' ? 'success' : 'warning'">{{ candidateStatusText(row.status) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="转正时间" width="150">
              <template #default="{ row }">{{ fmt(row.promoted_at) }}</template>
            </el-table-column>
          </el-table>
          <div class="pager">
            <el-pagination :current-page="candPage" :page-size="candSize" :total="candTotal"
                           layout="prev, pager, next, total" @current-change="onCandPage" />
          </div>
        </div>
      </el-tab-pane>

      <el-tab-pane label="人工抽检" name="spot">
        <div class="dya-card">
          <div class="card-head">
            <div>
              <div class="card-eyebrow">DAILY SPOT CHECK</div>
              <div class="card-title">每日人工抽检（目标 {{ spotSummary.sample_target ?? 50 }} 条）</div>
            </div>
            <div class="card-actions">
              <el-date-picker v-model="spotDate" type="date" value-format="YYYY-MM-DD"
                              :clearable="false" style="width: 150px" @change="loadSpotChecks" />
              <el-button type="primary" :loading="spotLoading" @click="generateSpotChecks">生成批次</el-button>
              <el-button plain :loading="spotLoading" @click="loadSpotChecks">刷新</el-button>
            </div>
          </div>
          <div class="stat-row">
            <div class="stat"><div class="stat-k">抽检总数</div><div class="stat-v">{{ spotSummary.total ?? 0 }}</div></div>
            <div class="stat"><div class="stat-k">已检</div><div class="stat-v">{{ spotSummary.checked ?? 0 }}</div></div>
            <div class="stat"><div class="stat-k">相关</div><div class="stat-v">{{ spotSummary.relevant ?? 0 }}</div></div>
            <div class="stat"><div class="stat-k">不相关</div><div class="stat-v">{{ spotSummary.irrelevant ?? 0 }}</div></div>
            <div class="stat"><div class="stat-k">待检</div><div class="stat-v">{{ spotSummary.pending ?? 0 }}</div></div>
            <div class="stat"><div class="stat-k">人工准确率</div><div class="stat-v">{{ pct(spotSummary.accuracy_rate) }}</div></div>
          </div>
          <div class="dya-note" style="margin: 12px 0">
            每天 00:20 自动抽取前一天入库的 50 条视频；也可手动选择日期生成（重复生成不会覆盖已有批次）。逐条标注「相关 / 不相关」，人工准确率 = 相关 / 已检。
          </div>
          <el-table :data="spotItems" v-loading="spotLoading" class="dya-table" size="small" max-height="600" empty-text="该日期暂无抽检记录，可点「生成批次」">
            <el-table-column label="作品" min-width="240">
              <template #default="{ row }">
                <div class="title-cell">
                  <img v-if="row.cover_url" :src="row.cover_url" class="thumb" referrerpolicy="no-referrer" @error="hideBroken" />
                  <a v-if="row.source_url" :href="row.source_url" target="_blank" rel="noopener" class="title-link">{{ row.title || '无标题' }}</a>
                  <span v-else>{{ row.title || '无标题' }}</span>
                </div>
              </template>
            </el-table-column>
            <el-table-column prop="author_nickname" label="作者" width="120">
              <template #default="{ row }">{{ fmt(row.author_nickname) }}</template>
            </el-table-column>
            <el-table-column label="信号" min-width="190">
              <template #default="{ row }">
                <el-tag v-if="Number(row.has_ai) === 1" size="small" type="danger" class="sig">官方AI</el-tag>
                <el-tag v-if="Number(row.ai_signal) === 1" size="small" type="warning" class="sig">文案/作者信号</el-tag>
                <el-tag v-if="Number(row.keyword_hit) === 1" size="small" type="success" class="sig">关键词命中</el-tag>
                <el-tag v-else-if="row.keyword_hit !== null && row.keyword_hit !== undefined" size="small" type="info" class="sig">关键词未命中</el-tag>
                <el-tag size="small" :type="scoreType(row.quality_score)" class="sig">分 {{ row.quality_score ?? '—' }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="来源" width="150">
              <template #default="{ row }">
                <div>{{ fmt(row.search_keyword) }}</div>
                <div class="mini">{{ fmt(row.slot) }}</div>
              </template>
            </el-table-column>
            <el-table-column label="标注" width="90">
              <template #default="{ row }">
                <el-tag size="small" :type="verdictType(row.verdict)">{{ verdictLabel(row.verdict) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="原因 / 标注人" min-width="150">
              <template #default="{ row }">
                <div>{{ fmt(row.reason) }}</div>
                <div class="mini">{{ row.checked_by || '' }} {{ row.checked_at || '' }}</div>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="180" fixed="right">
              <template #default="{ row }">
                <el-button link type="success" @click="reviewSpot(row, 'RELEVANT')">相关</el-button>
                <el-button link type="danger" @click="reviewSpot(row, 'IRRELEVANT')">不相关</el-button>
                <el-button v-if="row.verdict !== 'PENDING'" link @click="reviewSpot(row, 'PENDING')">重置</el-button>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </el-tab-pane>

      <el-tab-pane label="选词加权" name="keywords">
        <div class="dya-card">
          <div class="card-head">
            <div>
              <div class="card-eyebrow">KEYWORD WEIGHTING</div>
              <div class="card-title">选词加权与连续低产自动停用</div>
            </div>
            <div class="card-actions">
              <el-button type="primary" :loading="kwRecalculating" @click="recalcKeywords">立即重算权重</el-button>
              <el-button plain :loading="kwLoading" @click="loadKeywords">刷新</el-button>
            </div>
          </div>
          <div class="stat-row">
            <div class="stat"><div class="stat-k">词总数</div><div class="stat-v">{{ kwStats.total }}</div></div>
            <div class="stat"><div class="stat-k">启用</div><div class="stat-v">{{ kwStats.enabled }}</div></div>
            <div class="stat"><div class="stat-k">自动停用</div><div class="stat-v">{{ kwStats.autoDisabled }}</div></div>
            <div class="stat"><div class="stat-k">手动停用</div><div class="stat-v">{{ kwStats.manualDisabled }}</div></div>
          </div>
          <div class="dya-note" style="margin: 12px 0">
            随机取词按权重加权（权重越高越容易被抽到）；权重依据近 30 天产出、关键词命中率和最近使用时间计算，每天 00:35 自动重算。连续 3 次成功搜索任务单次入库少于 2 条时自动停用，重新启用会清零连续低产次数。
          </div>
          <el-table :data="kwList" v-loading="kwLoading" class="dya-table" size="small" max-height="600" empty-text="暂无关键词">
            <el-table-column prop="keyword" label="关键词" min-width="200" />
            <el-table-column label="来源" width="80">
              <template #default="{ row }">
                <el-tag size="small" :type="row.source === 'manual' ? 'warning' : 'info'">
                  {{ row.source === 'manual' ? '手动' : '自动' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="100">
              <template #default="{ row }">
                <el-tag size="small" :type="kwStatusType(row.status)">{{ row.status }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="权重" width="90">
              <template #default="{ row }">
                <strong>{{ Number(row.weight ?? 1).toFixed(2) }}</strong>
              </template>
            </el-table-column>
            <el-table-column prop="produced_30d" label="近30天产出" width="105" />
            <el-table-column prop="tagged_30d" label="已打标" width="85" />
            <el-table-column label="关键词命中率" width="115">
              <template #default="{ row }">{{ pct(row.hit_rate) }}</template>
            </el-table-column>
            <el-table-column label="连续低产" width="90">
              <template #default="{ row }">
                <el-tag v-if="Number(row.low_yield_streak) > 0" size="small" type="warning">{{ row.low_yield_streak }} 次</el-tag>
                <span v-else>0</span>
              </template>
            </el-table-column>
            <el-table-column label="最近使用" width="150">
              <template #default="{ row }">{{ fmt(row.last_used_at) }}</template>
            </el-table-column>
            <el-table-column label="权重更新时间" width="150">
              <template #default="{ row }">{{ fmt(row.weight_updated_at) }}</template>
            </el-table-column>
            <el-table-column label="自动停用原因" min-width="200">
              <template #default="{ row }">
                <div>{{ fmt(row.auto_disable_reason) }}</div>
                <div v-if="row.auto_disabled_at" class="mini">{{ row.auto_disabled_at }}</div>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </el-tab-pane>

      <el-tab-pane label="每日巡检" name="inspection">
        <div class="dya-card">
          <div class="card-head">
            <div>
              <div class="card-eyebrow">DAILY QUALITY INSPECTION</div>
              <div class="card-title">每日质量巡检（每天 08:30 自动执行，仅告警不自动处置）</div>
            </div>
            <div class="card-actions">
              <el-button type="primary" :loading="inspRunning" @click="runInspection">立即巡检</el-button>
              <el-button plain :loading="inspLoading" @click="loadInspections">刷新</el-button>
            </div>
          </div>
          <template v-if="latestInspection">
            <div class="insp-meta">
              <span>巡检日期：<strong>{{ latestInspection.inspect_date }}</strong></span>
              <el-tag size="small" :type="inspStatusType(latestInspection.status)">{{ inspStatusText(latestInspection.status) }}</el-tag>
              <span>异常项：{{ latestInspection.alert_count }}</span>
              <span>触发：{{ triggerText(latestInspection.triggered_by) }}</span>
              <span>生成时间：{{ latestInspection.generated_at }}</span>
            </div>
            <div class="dya-note" style="margin: 8px 0 14px">{{ latestInspection.summary }}</div>
            <template v-if="latestInspection.alerts && latestInspection.alerts.length">
              <el-alert v-for="a in latestInspection.alerts" :key="a.key" :type="inspAlertType(a.severity)"
                        :title="a.title + '（' + a.severity + '）'" :description="a.message"
                        show-icon :closable="false" class="insp-alert" />
            </template>
            <div class="stat-row cols4" style="margin-top: 14px">
              <div class="stat"><div class="stat-k">候选待转正</div><div class="stat-v">{{ inspMetrics.candidates.pending ?? 0 }}</div></div>
              <div class="stat"><div class="stat-k">50分以上滞留</div><div class="stat-v">{{ inspMetrics.candidates.stale_near_promote ?? 0 }}</div></div>
              <div class="stat"><div class="stat-k">昨日抽检生成</div><div class="stat-v">{{ inspMetrics.spot.total ?? 0 }}/{{ inspMetrics.spot.sample_target ?? 50 }}</div></div>
              <div class="stat"><div class="stat-k">昨日已检 / 待检</div><div class="stat-v">{{ inspMetrics.spot.checked ?? 0 }} / {{ inspMetrics.spot.pending ?? 0 }}</div></div>
            </div>
            <div class="stat-row cols4" style="margin-top: 12px">
              <div class="stat"><div class="stat-k">昨日人工准确率</div><div class="stat-v">{{ pct(inspMetrics.spot.accuracy_rate) }}</div></div>
              <div class="stat"><div class="stat-k">近24h自动停用词</div><div class="stat-v">{{ inspMetrics.keywords.auto_disabled_24h ?? 0 }}</div></div>
              <div class="stat"><div class="stat-k">连续低产待停用词</div><div class="stat-v">{{ inspMetrics.keywords.near_disable ?? 0 }}</div></div>
              <div class="stat"><div class="stat-k">低权重词（≤{{ inspMetrics.keywords.low_weight_threshold ?? 0.5 }}）</div><div class="stat-v">{{ inspMetrics.keywords.low_weight ?? 0 }}</div></div>
            </div>
          </template>
          <el-empty v-else description="暂无巡检记录，可点击「立即巡检」生成" :image-size="60" />
          <div class="card-eyebrow" style="margin-top: 20px">巡检历史</div>
          <el-table :data="inspections" v-loading="inspLoading" class="dya-table" size="small" max-height="360" empty-text="暂无历史巡检">
            <el-table-column prop="inspect_date" label="巡检日期" width="110" />
            <el-table-column label="结果" width="90">
              <template #default="{ row }">
                <el-tag size="small" :type="inspStatusType(row.status)">{{ inspStatusText(row.status) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="alert_count" label="异常项" width="80" />
            <el-table-column prop="summary" label="巡检摘要" min-width="320" />
            <el-table-column label="触发" width="70">
              <template #default="{ row }">{{ triggerText(row.triggered_by) }}</template>
            </el-table-column>
            <el-table-column prop="generated_at" label="生成时间" width="155" />
          </el-table>
        </div>
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<style scoped>
.stat-row { display: grid; grid-template-columns: repeat(6, minmax(0, 1fr)); gap: 12px; }
.stat-row.cols4 { grid-template-columns: repeat(4, minmax(0, 1fr)); }
.insp-banner { margin-bottom: 12px; }
.insp-meta { display: flex; flex-wrap: wrap; align-items: center; gap: 16px; font-size: 13px; color: var(--dya-ink); }
.insp-alert { margin-bottom: 8px; }
.stat { background: #faf8f4; border: 1px solid #f1ece5; border-radius: 10px; padding: 12px 14px; }
.stat-k { font-size: 11px; color: var(--dya-muted); margin-bottom: 6px; }
.stat-v { font-size: 22px; font-weight: 700; color: var(--dya-ink); }
.title-cell { display: flex; align-items: center; gap: 8px; }
.thumb { width: 44px; height: 58px; object-fit: cover; border-radius: 6px; flex: none; background: #f1ece5; }
.title-link { color: var(--dya-accent); text-decoration: none; }
.title-link:hover { text-decoration: underline; }
.mini { font-size: 11px; color: var(--dya-muted); margin-top: 2px; }
.sig { margin: 0 4px 4px 0; }
.pager { display: flex; justify-content: flex-end; padding-top: 12px; }
@media (max-width: 1100px) {
  .stat-row { grid-template-columns: repeat(3, minmax(0, 1fr)); }
}
</style>
