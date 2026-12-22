<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { api } from '../api'

/* 今日总览：以 videos 实时入库为准，不依赖排班/批次/日终流程 */
const today = () => new Date().toLocaleDateString('en-CA', { timeZone: 'Asia/Shanghai' })
const date = ref(today())
const data = ref({})
const loading = ref(false)
let timer = null

const videos = computed(() => Number(data.value.videos || 0))
const authors = computed(() => Number(data.value.authors || 0))
const prevVideos = computed(() => Number(data.value.prev_videos || 0))
const prevAuthors = computed(() => Number(data.value.prev_authors || 0))

function deltaText(cur, prev) {
  if (!prev) return '昨日 0'
  const pct = Math.round(((cur - prev) / prev) * 100)
  return '昨日 ' + prev + ' · ' + (pct >= 0 ? '+' : '') + pct + '%'
}
const videosHint = computed(() => deltaText(videos.value, prevVideos.value))
const authorsHint = computed(() => deltaText(authors.value, prevAuthors.value))

const lastAtText = computed(() => {
  const ms = Number(data.value.last_at || 0)
  if (!ms) return '—'
  return new Date(ms).toLocaleTimeString('zh-CN', { hour12: false })
})

const upload = computed(() => ({ pending: 0, uploaded: 0, failed: 0, ...(data.value.upload || {}) }))
const keyword = computed(() => ({ hit: 0, miss: 0, untagged: 0, ...(data.value.keyword || {}) }))
const tagged = computed(() => Number(keyword.value.hit) + Number(keyword.value.miss))
const keywordRate = computed(() =>
  tagged.value ? Math.round((Number(keyword.value.hit) * 100) / tagged.value) + '%' : '—')
const keywordHint = computed(() =>
  '命中 ' + keyword.value.hit + ' / 已标记 ' + tagged.value + '（未标记 ' + keyword.value.untagged + '）')

const hourly = computed(() => {
  const list = Array.isArray(data.value.hourly) ? data.value.hourly : []
  return Array.from({ length: 24 }, (_, h) => Number(list[h] || 0))
})
const hourlyMax = computed(() => Math.max(1, ...hourly.value))
const peak = computed(() => Math.max(0, ...hourly.value))

const terminals = computed(() => data.value.terminals || [])
const schedule = computed(() => data.value.schedule || {})
const accounts = computed(() => schedule.value.accounts || [])
const scheduleChips = computed(() => [
  { label: '在岗', value: Number(schedule.value.work || 0), cls: 'work' },
  { label: '请假', value: Number(schedule.value.leave || 0), cls: 'leave' },
  { label: '休假', value: Number(schedule.value.vacation || 0), cls: 'vacation' },
  { label: '未排班', value: Number(schedule.value.unset || 0), cls: 'unset' }
])

function clock(ms) {
  if (!ms) return '—'
  return new Date(Number(ms)).toLocaleTimeString('zh-CN', { hour12: false })
}

function scheduleLabel(s) {
  if (s === 'work') return '在岗'
  if (s === 'leave') return '请假'
  if (s === 'vacation') return '休假'
  return '未排班'
}

function scheduleTag(s) {
  if (s === 'work') return 'success'
  if (s === 'leave') return 'warning'
  if (s === 'vacation') return 'info'
  return ''
}

async function load(silent = false) {
  if (!silent) loading.value = true
  try {
    const r = await api.daily(date.value)
    data.value = r.data || {}
  } catch (e) {
    if (!silent) ElMessage.error(e.message)
  } finally {
    if (!silent) loading.value = false
  }
}

function goToday() {
  if (date.value === today()) load()
  else date.value = today()
}

watch(date, () => load())
onMounted(() => {
  load()
  // 实时刷新：30 秒静默拉一次
  timer = setInterval(() => {
    if (!loading.value) load(true)
  }, 30000)
})
onBeforeUnmount(() => {
  if (timer) clearInterval(timer)
})
</script>

<template>
  <div v-loading="loading" class="daily">
    <div class="dya-card day-bar">
      <div>
        <div class="card-eyebrow">DAILY OVERVIEW</div>
        <div class="card-title">实时采集总览</div>
      </div>
      <div class="card-actions">
        <span class="auto-hint">每 30 秒自动刷新</span>
        <el-date-picker v-model="date" type="date" value-format="YYYY-MM-DD" :clearable="false" style="width: 150px" />
        <el-button @click="goToday">今天</el-button>
        <el-button @click="load()">刷新</el-button>
      </div>
    </div>

    <div class="overview">
      <div class="dya-card metric">
        <div class="card-eyebrow">VIDEOS</div>
        <div class="metric-value">{{ videos }}</div>
        <div class="metric-label">今日入库视频</div>
        <div class="metric-hint">{{ videosHint }}</div>
      </div>
      <div class="dya-card metric">
        <div class="card-eyebrow">AUTHORS</div>
        <div class="metric-value">{{ authors }}</div>
        <div class="metric-label">今日去重作者</div>
        <div class="metric-hint">{{ authorsHint }}</div>
      </div>
      <div class="dya-card metric">
        <div class="card-eyebrow">LAST INGEST</div>
        <div class="metric-value sm">{{ lastAtText }}</div>
        <div class="metric-label">最近入库时间</div>
        <div class="metric-hint">当日最后一次入库</div>
      </div>
      <div class="dya-card metric">
        <div class="card-eyebrow">KEYWORD HIT</div>
        <div class="metric-value">{{ keywordRate }}</div>
        <div class="metric-label">关键词命中率</div>
        <div class="metric-hint">{{ keywordHint }}</div>
      </div>
    </div>

    <div class="dya-card minor-strip">
      <div class="minor">
        <div class="minor-value">{{ upload.pending }}</div>
        <div class="minor-label">待上传</div>
      </div>
      <div class="minor">
        <div class="minor-value">{{ upload.uploaded }}</div>
        <div class="minor-label">已上传</div>
      </div>
      <div class="minor">
        <div class="minor-value">{{ upload.failed }}</div>
        <div class="minor-label">上传失败</div>
      </div>
      <div class="minor">
        <div class="minor-value">{{ keyword.untagged }}</div>
        <div class="minor-label">关键词未标记</div>
      </div>
    </div>

    <div class="dya-card">
      <div class="card-head">
        <div>
          <div class="card-eyebrow">HOURLY INGEST</div>
          <div class="card-title">分时段入库</div>
        </div>
        <span class="count-chip">峰值 {{ peak }} 条/时</span>
      </div>
      <div class="bars">
        <div v-for="(n, h) in hourly" :key="h" class="bar-col" :title="h + ' 时：' + n + ' 条'">
          <div class="bar-track">
            <div class="bar-fill" :class="{ zero: !n }"
                 :style="{ height: n ? Math.max(4, Math.round((n / hourlyMax) * 100)) + '%' : '0' }"></div>
          </div>
          <div class="bar-label">{{ h % 3 === 0 ? h + '时' : '' }}</div>
        </div>
      </div>
    </div>

    <div class="dya-card">
      <div class="card-head">
        <div>
          <div class="card-eyebrow">TERMINALS</div>
          <div class="card-title">终端采集明细</div>
        </div>
        <span class="count-chip">{{ terminals.length }} 台终端</span>
      </div>
      <el-table :data="terminals" size="small" class="dya-table" empty-text="暂无终端">
        <el-table-column prop="code" label="终端" width="140" />
        <el-table-column prop="name" label="名称" width="150" />
        <el-table-column label="归属" width="140">
          <template #default="{ row }">{{ row.owner_code || '—' }}</template>
        </el-table-column>
        <el-table-column prop="videos" label="今日入库" width="100" />
        <el-table-column prop="authors" label="去重作者" width="100" />
        <el-table-column prop="feed_videos" label="精选 feed" width="100" />
        <el-table-column prop="search_videos" label="搜索 search" width="110" />
        <el-table-column label="最近入库">
          <template #default="{ row }">{{ clock(row.last_at) }}</template>
        </el-table-column>
        <el-table-column label="资源（CPU/内存/磁盘）" width="190">
          <template #default="{ row }">
            <template v-if="row.cpu_pct != null || row.mem_pct != null || row.disk_pct != null">
              {{ row.cpu_pct ?? '—' }}% / {{ row.mem_pct ?? '—' }}% / {{ row.disk_pct ?? '—' }}%
            </template>
            <span v-else class="small muted">—</span>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <div class="dya-card">
      <div class="card-head">
        <div>
          <div class="card-eyebrow">DUTY SCHEDULE</div>
          <div class="card-title">今日排班</div>
        </div>
        <div class="chips">
          <span v-for="c in scheduleChips" :key="c.label" class="count-chip" :class="c.cls">
            {{ c.label }} {{ c.value }}
          </span>
        </div>
      </div>
      <el-table :data="accounts" size="small" class="dya-table" empty-text="暂无账号">
        <el-table-column prop="account_code" label="账号" width="170" />
        <el-table-column prop="name" label="姓名" width="130" />
        <el-table-column label="排班" width="100">
          <template #default="{ row }">
            <el-tag :type="scheduleTag(row.status)" effect="light" round>{{ scheduleLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="videos" label="今日入库" width="100" />
        <el-table-column label="备注">
          <template #default="{ row }">{{ row.note || '—' }}</template>
        </el-table-column>
      </el-table>
    </div>
  </div>
</template>

<style scoped>
.daily { display: flex; flex-direction: column; gap: 14px; }
.daily .dya-card + .dya-card { margin-top: 0; }

.day-bar { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 14px 18px; }
.auto-hint { font-size: 11px; color: var(--dya-muted); }

.overview { display: grid; grid-template-columns: repeat(4, 1fr); gap: 14px; }
.metric { display: flex; flex-direction: column; justify-content: center; padding: 16px 18px; transition: transform .24s cubic-bezier(.22,.8,.3,1), box-shadow .24s ease; }
.metric:hover { transform: translateY(-2px); box-shadow: 0 10px 22px rgba(120,70,40,.08); }
.metric-value { font-size: 27px; font-weight: 650; letter-spacing: -1px; margin-top: 4px; line-height: 1.15; }
.metric-value.sm { font-size: 20px; }
.metric-label { font-size: 13px; color: var(--dya-ink); margin-top: 2px; }
.metric-hint { font-size: 11px; color: var(--dya-muted); margin-top: 4px; }

.minor-strip { display: grid; grid-template-columns: repeat(4, 1fr); padding: 12px 8px; }
.minor { text-align: center; border-right: 1px solid var(--dya-line); }
.minor:last-child { border-right: 0; }
.minor-value { font-size: 19px; font-weight: 600; }
.minor-label { font-size: 11px; color: var(--dya-muted); margin-top: 2px; }

.bars { display: flex; align-items: flex-end; gap: 6px; padding-top: 10px; }
.bar-col { flex: 1; display: flex; flex-direction: column; align-items: center; gap: 4px; min-width: 0; }
.bar-track { width: 100%; height: 110px; display: flex; align-items: flex-end; background: rgba(120, 90, 60, .05); border-radius: 4px; }
.bar-fill { width: 100%; background: var(--dya-accent); border-radius: 4px 4px 0 0; transition: height .5s cubic-bezier(.22,.8,.3,1); }
.bar-fill.zero { background: transparent; }
.bar-label { font-size: 10px; color: var(--dya-muted); height: 14px; white-space: nowrap; }

.chips { display: flex; gap: 6px; flex-wrap: wrap; }
.chips .work { color: #2f8f5b; }
.chips .leave { color: #b7791f; }
.chips .vacation { color: #4a6fa5; }
.chips .unset { color: var(--dya-muted); }
</style>
