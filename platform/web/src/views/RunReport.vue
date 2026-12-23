<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { api, getUser } from '../api'

/* 运行日报：每日运行报告（P2）+ 夜间试点指标 + 部署记录 + 账号级熔断 */
const yesterday = () => new Date(Date.now() - 24 * 3600 * 1000).toLocaleDateString('en-CA', { timeZone: 'Asia/Shanghai' })
const today = () => new Date().toLocaleDateString('en-CA', { timeZone: 'Asia/Shanghai' })
const date = ref(yesterday())
const loading = ref(false)
const generating = ref(false)
const report = ref({})
const night = ref({})
const deployments = ref([])
const breakers = ref([])
const isAdmin = computed(() => String((getUser().role || '')).toLowerCase() === 'admin')

const output = computed(() => report.value.output || {})
const stability = computed(() => report.value.stability || {})
const quality = computed(() => report.value.quality || {})
const ops = computed(() => report.value.ops || {})
const terminals = computed(() => (Array.isArray(report.value.terminals) ? report.value.terminals : []))
const errors = computed(() => (Array.isArray(stability.value.errors) ? stability.value.errors : []))

const ERROR_LABELS = {
  NETWORK: '网络异常', GATEWAY_502: '网关异常(502)', RATE_LIMIT: '平台限流', CAPTCHA: '验证码异常',
  BROWSER: '浏览器异常', PROGRAM: '程序异常', LOGIN_INVALID: '登录失效', DATA: '数据异常',
  STORAGE: '存储异常', UNKNOWN: '未知异常'
}
function errorLabel(c) { return c ? (ERROR_LABELS[c] || c) : '—' }
function pctText(v) { return v === null || v === undefined ? '—' : v + '%' }
function duration(sec) {
  const n = Number(sec || 0)
  if (!n) return '—'
  if (n < 60) return n + ' 秒'
  const m = Math.floor(n / 60)
  const s = n % 60
  return m + ' 分' + (s ? ' ' + s + ' 秒' : '')
}
function hours(sec) { return (Number(sec || 0) / 3600).toFixed(1) + ' h' }
function numText(v) { return v === null || v === undefined ? '—' : v }

const nightRows = computed(() => {
  const n = night.value.night || {}
  const b = night.value.baseline || {}
  const rows = [
    ['任务数', 'tasks', ''],
    ['任务成功率', 'success_rate', '%'],
    ['原始获取', 'raw', ''],
    ['有效数据', 'valid', ''],
    ['重复', 'dup', ''],
    ['成功入库', 'inserted', ''],
    ['过滤通过率（有效/原始）', 'filter_pass_rate', '%'],
    ['主题准确率（规则估算）', 'theme_accuracy_rate', '%'],
    ['重复率（重复/有效）', 'dup_rate', '%'],
    ['有效任务运行时长', 'running_hours', ' h'],
    ['单位时间有效产出（入库/运行小时）', 'inserted_per_hour', ' 条/h'],
    ['关键词命中率', 'keyword_hit_rate', '%'],
    ['作者数', 'authors', '']
  ]
  return rows.map(([label, key, unit]) => ({
    label,
    night: fmtCell(n[key], unit),
    baseline: fmtCell(b[key], unit)
  }))
})
function fmtCell(v, unit) {
  if (v === null || v === undefined || v === '') return '—'
  return v + unit
}

async function load(silent = false) {
  if (!silent) loading.value = true
  try {
    const [r1, r2, r3, r4] = await Promise.all([
      api.dailyRunReport(date.value),
      api.nightExperiment(date.value),
      api.deployments(10),
      api.breakers()
    ])
    report.value = (r1 && r1.data) || {}
    night.value = (r2 && r2.data) || {}
    deployments.value = (r3 && r3.data) || []
    breakers.value = (r4 && r4.data) || []
  } catch (e) {
    if (!silent) ElMessage.error(e.message)
  } finally {
    if (!silent) loading.value = false
  }
}

async function regenerate() {
  generating.value = true
  try {
    const r = await api.generateDailyRunReport(date.value)
    report.value = (r && r.data) || {}
    ElMessage.success('已重新生成')
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    generating.value = false
  }
}

async function release(row) {
  try {
    await api.releaseBreaker(row.terminal_code)
    ElMessage.success('已解除 ' + row.terminal_code + ' 的熔断')
    await load(true)
  } catch (e) {
    ElMessage.error(e.message)
  }
}

function goToday() { date.value = today() }
function goYesterday() { date.value = yesterday() }

watch(date, () => load())
onMounted(() => load())
</script>

<template>
  <div v-loading="loading" class="runreport">
    <div class="dya-card top-bar">
      <div>
        <div class="card-eyebrow">DAILY RUN REPORT</div>
        <div class="card-title">运行日报</div>
      </div>
      <div class="card-actions">
        <el-date-picker v-model="date" type="date" value-format="YYYY-MM-DD" :clearable="false" style="width: 150px" />
        <el-button @click="goYesterday">昨天</el-button>
        <el-button @click="goToday">今天</el-button>
        <el-button :loading="generating" @click="regenerate">重新生成</el-button>
        <el-button type="primary" @click="load()">刷新</el-button>
      </div>
    </div>

    <div class="overview">
      <div class="dya-card metric">
        <div class="card-eyebrow">INSERTED</div>
        <div class="metric-value">{{ output.inserted ?? 0 }}</div>
        <div class="metric-label">成功入库</div>
        <div class="metric-hint">原始 {{ output.raw ?? 0 }} · 有效 {{ output.valid ?? 0 }} · 重复 {{ output.dup ?? 0 }} · 失败 {{ output.insert_failed ?? 0 }}</div>
      </div>
      <div class="dya-card metric">
        <div class="card-eyebrow">TASK SUCCESS</div>
        <div class="metric-value">{{ pctText(stability.success_rate) }}</div>
        <div class="metric-label">任务成功率</div>
        <div class="metric-hint">任务 {{ stability.tasks ?? 0 }} · 成功 {{ stability.success ?? 0 }} · 失败 {{ stability.failed ?? 0 }} · 停止 {{ stability.stopped ?? 0 }}</div>
      </div>
      <div class="dya-card metric">
        <div class="card-eyebrow">AVG DURATION</div>
        <div class="metric-value sm">{{ duration(stability.avg_duration_sec) }}</div>
        <div class="metric-label">平均任务时长</div>
        <div class="metric-hint">口径：有效 = 重复 + 入库 + 写入失败</div>
      </div>
      <div class="dya-card metric">
        <div class="card-eyebrow">OPS</div>
        <div class="metric-value sm">告警 {{ ops.alerts_total ?? 0 }} · 人工 {{ ops.manual_interventions ?? 0 }}</div>
        <div class="metric-label">告警与人工介入</div>
        <div class="metric-hint">P1 {{ ops.alerts_p1 ?? 0 }} · P2 {{ ops.alerts_p2 ?? 0 }} · P3 {{ ops.alerts_p3 ?? 0 }} · 熔断 {{ ops.breakers ?? 0 }} · 部署 {{ ops.deployments ?? 0 }}</div>
      </div>
    </div>

    <div class="dya-card">
      <div class="card-head">
        <div>
          <div class="card-eyebrow">OUTPUT & QUALITY</div>
          <div class="card-title">采集产出与数据质量</div>
        </div>
      </div>
      <div class="minor-strip">
        <div class="minor"><div class="minor-value">{{ output.videos ?? 0 }}</div><div class="minor-label">入库视频</div></div>
        <div class="minor"><div class="minor-value">{{ output.authors ?? 0 }}</div><div class="minor-label">去重作者</div></div>
        <div class="minor"><div class="minor-value">{{ pctText(quality.filter_pass_rate) }}</div><div class="minor-label">过滤通过率</div></div>
        <div class="minor"><div class="minor-value">{{ pctText(quality.theme_accuracy_rate) }}</div><div class="minor-label">主题准确率</div></div>
        <div class="minor"><div class="minor-value">{{ pctText(quality.dup_rate) }}</div><div class="minor-label">重复率</div></div>
        <div class="minor"><div class="minor-value">{{ pctText(quality.keyword_hit_rate) }}</div><div class="minor-label">关键词命中率</div></div>
      </div>
      <div class="errors">
        <span class="muted small">异常分布：</span>
        <el-tag v-for="e in errors" :key="e.error_type" size="small" type="danger" effect="plain">
          {{ errorLabel(e.error_type) }} × {{ e.n }}
        </el-tag>
        <span v-if="!errors.length" class="small muted">当日无失败任务</span>
      </div>
      <div class="small muted">{{ report.metrics_note }}</div>
    </div>

    <div class="dya-card">
      <div class="card-head">
        <div>
          <div class="card-eyebrow">TERMINALS</div>
          <div class="card-title">终端运行（在线率与任务运行时长分开统计）</div>
        </div>
      </div>
      <el-table :data="terminals" size="small" empty-text="暂无终端">
        <el-table-column prop="code" label="终端" min-width="150" />
        <el-table-column prop="owner_code" label="归属" width="140" />
        <el-table-column prop="tasks" label="任务数" width="80" />
        <el-table-column label="任务运行时长" width="120">
          <template #default="{ row }">{{ hours(row.running_sec) }}</template>
        </el-table-column>
        <el-table-column prop="inserted" label="入库" width="80" />
        <el-table-column label="在线率" width="90">
          <template #default="{ row }">{{ pctText(row.online_rate) }}</template>
        </el-table-column>
        <el-table-column label="资源 CPU/内存/磁盘">
          <template #default="{ row }">
            <template v-if="row.cpu_pct != null || row.mem_pct != null || row.disk_pct != null">
              {{ row.cpu_pct ?? '—' }}% / {{ row.mem_pct ?? '—' }}% / {{ row.disk_pct ?? '—' }}%
            </template>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <div class="dya-card">
      <div class="card-head">
        <div>
          <div class="card-eyebrow">NIGHT PILOT</div>
          <div class="card-title">夜间试点指标（值守节点：{{ night.terminal_code || '未配置' }}）</div>
        </div>
        <span class="small muted">窗口 {{ (night.window && night.window.night_start) || '' }} ~ {{ (night.window && night.window.night_end) || '' }}</span>
      </div>
      <template v-if="night.enabled">
        <div class="night-grid">
          <div class="small muted">夜间窗口（22:00–02:00，仅值守节点）</div>
          <div class="small muted">对照基线（{{ night.baseline_scope || '白天 09:30–18:30' }}）</div>
        </div>
        <el-table :data="nightRows" size="small">
          <el-table-column prop="label" label="指标" min-width="230" />
          <el-table-column prop="night" label="夜间试点" width="140" />
          <el-table-column prop="baseline" label="白天基线" width="140" />
        </el-table>
        <div class="small muted" style="margin-top: 8px">
          {{ night.decision_note }}
          <span v-if="night.human_cost"> · 夜间 P1 告警/人工介入 {{ night.human_cost.manual_interventions }} 次</span>
        </div>
      </template>
      <div v-else class="small muted">{{ night.message || '未配置夜间试点终端' }}</div>
    </div>

    <div class="dya-card">
      <div class="card-head">
        <div>
          <div class="card-eyebrow">BREAKERS & DEPLOYMENTS</div>
          <div class="card-title">账号级熔断与部署记录</div>
        </div>
      </div>
      <el-table :data="breakers" size="small" empty-text="今日无账号级熔断">
        <el-table-column prop="terminal_code" label="终端" width="170" />
        <el-table-column prop="owner_code" label="账号" width="150" />
        <el-table-column prop="reason" label="原因" />
        <el-table-column prop="tripped_at" label="触发时间" width="170" />
        <el-table-column label="操作" width="110">
          <template #default="{ row }">
            <el-button v-if="isAdmin && !row.released_at" link type="primary" @click="release(row)">解除</el-button>
            <span v-else class="small muted">{{ row.released_at ? '已解除' : '—' }}</span>
          </template>
        </el-table-column>
      </el-table>
      <el-table :data="deployments" size="small" style="margin-top: 10px" empty-text="暂无部署记录">
        <el-table-column prop="version" label="版本" width="90" />
        <el-table-column prop="commit_id" label="Commit" width="120" />
        <el-table-column prop="deploy_time" label="部署时间" width="170" />
        <el-table-column prop="deployer" label="部署人" width="110" />
        <el-table-column prop="test_result" label="测试结果" width="170" />
        <el-table-column prop="deploy_status" label="状态" width="90" />
        <el-table-column prop="rollback_version" label="回滚版本" width="100" />
        <el-table-column prop="note" label="备注" />
      </el-table>
    </div>
  </div>
</template>

<style scoped>
.runreport { display: flex; flex-direction: column; gap: 14px; }
.runreport .dya-card + .dya-card { margin-top: 0; }
.top-bar { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 14px 18px; }
.overview { display: grid; grid-template-columns: repeat(4, 1fr); gap: 14px; }
.metric { display: flex; flex-direction: column; justify-content: center; padding: 16px 18px; }
.metric-value { font-size: 26px; font-weight: 650; letter-spacing: -1px; margin-top: 4px; line-height: 1.15; }
.metric-value.sm { font-size: 18px; }
.metric-label { font-size: 13px; color: var(--dya-ink); margin-top: 2px; }
.metric-hint { font-size: 11px; color: var(--dya-muted); margin-top: 4px; }
.minor-strip { display: grid; grid-template-columns: repeat(4, 1fr); padding: 6px 4px 10px; }
.minor { text-align: center; border-right: 1px solid var(--dya-line); }
.minor:last-child { border-right: 0; }
.minor-value { font-size: 19px; font-weight: 600; }
.minor-label { font-size: 11px; color: var(--dya-muted); margin-top: 2px; }
.errors { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; margin: 6px 0; }
.night-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; margin-bottom: 4px; }
@media (max-width: 960px) {
  .overview { grid-template-columns: repeat(2, 1fr); }
}
</style>
