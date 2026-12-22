<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { api } from '../api'

/* 任务日志：任务级执行记录（task_runs）+ 当日汇总与异常分布 */
const today = () => new Date().toLocaleDateString('en-CA', { timeZone: 'Asia/Shanghai' })
const date = ref(today())
const terminalCode = ref('')
const slot = ref('')
const status = ref('')
const keyword = ref('')
const page = ref(1)
const size = 20

const loading = ref(false)
const rows = ref([])
const total = ref(0)
const summary = ref({})
const terminals = ref([])

const errors = computed(() => (Array.isArray(summary.value.errors) ? summary.value.errors : []))
const ERROR_LABELS = {
  NETWORK: '网络异常',
  GATEWAY_502: '网关异常(502)',
  RATE_LIMIT: '平台限流',
  CAPTCHA: '验证码异常',
  BROWSER: '浏览器异常',
  PROGRAM: '程序异常',
  LOGIN_INVALID: '登录失效',
  DATA: '数据异常',
  STORAGE: '存储异常',
  UNKNOWN: '未知异常'
}
const STATUS_META = {
  SUCCESS: { label: '成功', type: 'success' },
  FAILED: { label: '失败', type: 'danger' },
  STOPPED: { label: '已停止', type: 'info' },
  RUNNING: { label: '执行中', type: 'warning' }
}

function errorLabel(code) { return code ? (ERROR_LABELS[code] || code) : '' }
function statusLabel(s) { return (STATUS_META[s] || {}).label || s || '—' }
function statusType(s) { return (STATUS_META[s] || {}).type || 'info' }
function slotLabel(s) { return s === 'search' ? '搜索' : s === 'feed' ? '精选' : (s || '—') }
function durationText(sec) {
  const n = Number(sec || 0)
  if (!n) return '—'
  if (n < 60) return n + ' 秒'
  const m = Math.floor(n / 60)
  const s = n % 60
  return m + ' 分' + (s ? ' ' + s + ' 秒' : '')
}
function rateText() {
  const v = summary.value.success_rate
  return v === null || v === undefined ? '—' : v + '%'
}
const counts = computed(() => ({
  raw: Number(summary.value.raw || 0),
  valid: Number(summary.value.valid || 0),
  dup: Number(summary.value.dup || 0),
  inserted: Number(summary.value.inserted || 0),
  failed: Number(summary.value.insert_failed || 0),
  tasks: Number(summary.value.tasks || 0),
  success: Number(summary.value.success || 0),
  failedTasks: Number(summary.value.failed || 0),
  stopped: Number(summary.value.stopped || 0),
  running: Number(summary.value.running || 0)
}))

async function load(silent = false) {
  if (!silent) loading.value = true
  try {
    const [listRes, sumRes] = await Promise.all([
      api.cdpTaskRuns({
        date: date.value,
        terminalCode: terminalCode.value,
        slot: slot.value,
        status: status.value,
        keyword: keyword.value,
        page: page.value,
        size
      }),
      api.cdpTaskRunSummary(date.value)
    ])
    const data = (listRes && listRes.data) || {}
    rows.value = Array.isArray(data.rows) ? data.rows : []
    total.value = Number(data.total || 0)
    summary.value = (sumRes && sumRes.data) || {}
  } catch (e) {
    if (!silent) ElMessage.error(e.message)
  } finally {
    if (!silent) loading.value = false
  }
}

async function loadTerminals() {
  try {
    const r = await api.cdpTerminals()
    terminals.value = (r && r.data) || []
  } catch (e) {
    /* 终端下拉失败不影响查询 */
  }
}

function search() {
  page.value = 1
  load()
}
function reset() {
  terminalCode.value = ''
  slot.value = ''
  status.value = ''
  keyword.value = ''
  page.value = 1
  load()
}
function goToday() {
  if (date.value === today()) load()
  else date.value = today()
}

watch(date, () => { page.value = 1; load() })
watch(page, () => load())
onMounted(() => {
  loadTerminals()
  load()
})
</script>

<template>
  <div v-loading="loading" class="taskruns">
    <div class="dya-card top-bar">
      <div>
        <div class="card-eyebrow">TASK RUNS</div>
        <div class="card-title">任务日志</div>
      </div>
      <div class="card-actions">
        <el-date-picker v-model="date" type="date" value-format="YYYY-MM-DD" :clearable="false" style="width: 150px" />
        <el-button @click="goToday">今天</el-button>
        <el-button type="primary" @click="load()">刷新</el-button>
      </div>
    </div>

    <div class="overview">
      <div class="dya-card metric">
        <div class="card-eyebrow">TASKS</div>
        <div class="metric-value">{{ counts.tasks }}</div>
        <div class="metric-label">当日任务数</div>
        <div class="metric-hint">成功 {{ counts.success }} · 失败 {{ counts.failedTasks }} · 停止 {{ counts.stopped }}<span v-if="counts.running"> · 执行中 {{ counts.running }}</span></div>
      </div>
      <div class="dya-card metric">
        <div class="card-eyebrow">SUCCESS RATE</div>
        <div class="metric-value">{{ rateText() }}</div>
        <div class="metric-label">任务成功率</div>
        <div class="metric-hint">按已结束任务统计（成功 ÷ 已结束）</div>
      </div>
      <div class="dya-card metric">
        <div class="card-eyebrow">INSERTED</div>
        <div class="metric-value">{{ counts.inserted }}</div>
        <div class="metric-label">当日入库视频</div>
        <div class="metric-hint">原始 {{ counts.raw }} · 有效 {{ counts.valid }} · 重复 {{ counts.dup }} · 写入失败 {{ counts.failed }}</div>
      </div>
      <div class="dya-card metric">
        <div class="card-eyebrow">AVG DURATION</div>
        <div class="metric-value sm">{{ durationText(summary.avg_duration_sec) }}</div>
        <div class="metric-label">平均任务时长</div>
        <div class="metric-hint">口径：有效 = 重复 + 入库 + 写入失败</div>
      </div>
    </div>

    <div v-if="errors.length" class="dya-card err-strip">
      <div class="card-eyebrow">ERROR TYPES</div>
      <div class="err-tags">
        <el-tag v-for="e in errors" :key="e.error_type" size="small" type="danger" effect="plain">
          {{ errorLabel(e.error_type) }} × {{ e.n }}
        </el-tag>
      </div>
    </div>

    <div class="dya-card filters">
      <el-select v-model="terminalCode" placeholder="全部终端" clearable style="width: 170px" @change="search">
        <el-option v-for="t in terminals" :key="t.code" :label="t.name ? t.code + ' · ' + t.name : t.code" :value="t.code" />
      </el-select>
      <el-select v-model="slot" placeholder="全部槽位" clearable style="width: 120px" @change="search">
        <el-option label="搜索" value="search" />
        <el-option label="精选" value="feed" />
      </el-select>
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 130px" @change="search">
        <el-option label="成功" value="SUCCESS" />
        <el-option label="失败" value="FAILED" />
        <el-option label="已停止" value="STOPPED" />
        <el-option label="执行中" value="RUNNING" />
      </el-select>
      <el-input v-model="keyword" placeholder="关键词包含…" clearable style="width: 180px" @keyup.enter="search" @clear="search" />
      <el-button type="primary" @click="search">查询</el-button>
      <el-button @click="reset">重置</el-button>
    </div>

    <div class="dya-card table-card">
      <el-table :data="rows" size="small" style="width: 100%" empty-text="当日暂无任务记录">
        <el-table-column prop="start_time" label="开始时间" width="150" />
        <el-table-column prop="terminal_code" label="终端" min-width="120" show-overflow-tooltip />
        <el-table-column label="槽位" width="64">
          <template #default="{ row }">{{ slotLabel(row.slot) }}</template>
        </el-table-column>
        <el-table-column label="关键词" min-width="110" show-overflow-tooltip>
          <template #default="{ row }">{{ row.keyword || (row.slot === 'feed' ? '精选' : '—') }}</template>
        </el-table-column>
        <el-table-column label="状态" width="80">
          <template #default="{ row }">
            <el-tag size="small" :type="statusType(row.status)">{{ statusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="raw_count" label="原始" width="66" align="right" />
        <el-table-column prop="valid_count" label="有效" width="66" align="right" />
        <el-table-column prop="dup_count" label="重复" width="66" align="right" />
        <el-table-column prop="inserted_count" label="入库" width="66" align="right" />
        <el-table-column prop="insert_failed_count" label="写入失败" width="80" align="right" />
        <el-table-column label="异常类型" width="112">
          <template #default="{ row }">
            <el-tag v-if="row.error_type" size="small" type="danger" effect="plain">{{ errorLabel(row.error_type) }}</el-tag>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
        <el-table-column prop="error_message" label="异常摘要" min-width="150" show-overflow-tooltip />
        <el-table-column label="耗时" width="86">
          <template #default="{ row }">{{ durationText(row.duration_sec) }}</template>
        </el-table-column>
        <el-table-column prop="task_id" label="任务 ID" width="110" show-overflow-tooltip />
      </el-table>
      <div class="pager">
        <el-pagination
          v-model:current-page="page"
          :page-size="size"
          :total="total"
          background
          layout="total, prev, pager, next"
        />
      </div>
    </div>
  </div>
</template>

<style scoped>
.taskruns { display: flex; flex-direction: column; gap: 14px; }
.taskruns .dya-card + .dya-card { margin-top: 0; }

.top-bar { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 14px 18px; }

.overview { display: grid; grid-template-columns: repeat(4, 1fr); gap: 14px; }
.metric { display: flex; flex-direction: column; justify-content: center; padding: 16px 18px; }
.metric-value { font-size: 27px; font-weight: 650; letter-spacing: -1px; margin-top: 4px; line-height: 1.15; }
.metric-value.sm { font-size: 20px; }
.metric-label { font-size: 13px; color: var(--dya-ink); margin-top: 2px; }
.metric-hint { font-size: 11px; color: var(--dya-muted); margin-top: 4px; }

.err-strip { padding: 12px 18px; }
.err-tags { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 6px; }

.filters { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; padding: 12px 18px; }

.table-card { padding: 8px 12px 12px; }
.pager { display: flex; justify-content: flex-end; padding-top: 10px; }
.muted { color: var(--dya-muted); }

@media (max-width: 960px) {
  .overview { grid-template-columns: repeat(2, 1fr); }
}
</style>
