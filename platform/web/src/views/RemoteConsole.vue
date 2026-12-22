<script setup>
import { computed, onActivated, onBeforeUnmount, onDeactivated, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api, getToken, getUser } from '../api'

/* 采集工作区 · 一站式
 * 平台后端通过 CDP 接管「采集终端」（一台电脑上的专用 Chrome）：
 *   - Page.startScreencast 实时画面回传
 *   - 平台下发滚动/搜索/刷新/采集开关，由那个 Chrome 执行
 *   - 页面加载到的 /aweme/ 接口数据由后端直接解析入库
 * 不再需要浏览器插件。扩展链路（心跳/上报）作为兼容保留。 */

const me = getUser()
const props = defineProps({
  /** 采集槽位：feed = 精选频道，search = 搜索结果页，两者各绑一个抖音标签，互不抢页面 */
  slot: { type: String, default: '' }
})
const workspaceTitle = computed(() => (props.slot === 'feed' ? '精选采集' : props.slot === 'search' ? '搜索采集' : '采集工作区'))
const isAdmin = computed(() => String(me.role || '').toLowerCase() === 'admin')
const roleLabel = computed(() => {
  const r = String(me.role || '').toLowerCase()
  return r === 'admin' ? '管理员' : r === 'collector' ? '采集员' : r === 'uploader' ? '上传员' : '成员'
})

/* ============ 采集终端 ============ */
const terminals = ref([])
const terminalId = ref(localStorage.getItem('dya_terminal') || '')
const current = computed(() => terminals.value.find(t => t.code === terminalId.value) || null)
const online = computed(() => !!(current.value && current.value.online))

/* ============ WebSocket 画面 ============ */
const wsState = ref('idle') // idle | connecting | ready | error
const wsError = ref('')
let ws = null
const frame = ref('')
/* 最近一次收到画面的时间：后端通道静默失效时用它触发前端重连 */
let lastFrameAt = 0
const pageUrl = ref('')
const ingested = ref(0)
/* 采集口径计数：扫到多少、合集命中、AI 命中、被丢弃 */
const scanned = ref(0)
const mixHits = ref(0)
const aiHits = ref(0)
const droppedCount = ref(0)
const listening = ref(false)
const events = ref([])
const startedAt = ref(0)
const uptime = ref('')

/* ============ 动作参数 ============ */
const keyword = ref('')
/* 搜索后自动点筛选项的延时句柄：切页/卸载时要能清掉 */
let searchFilterTimer = null

/* ============ 推荐词库（5 分钟一批，按人独立） ============ */
const kwOptions = ref([])
const kwRefreshAt = ref(0)
const kwCountdown = ref('')
const kwLoading = ref(false)
let kwRefreshing = false

async function loadKeywordOptions() {
  if (props.slot !== 'search') return
  kwLoading.value = true
  kwRefreshing = true
  try {
    const r = await api.randomKeywords(10)
    const d = (r && r.data) || {}
    kwOptions.value = (d.items || []).map((it) => (typeof it === 'string'
      ? { keyword: it, produced: 0 }
      : { keyword: it.keyword, produced: Number(it.produced || 0) }))
    kwRefreshAt.value = Number(d.refreshAt || 0)
  } catch (e) {
    /* 词库暂不可用时仍可手动输入 */
  } finally {
    kwLoading.value = false
    kwRefreshing = false
  }
}

function useKeyword(word) {
  keyword.value = word
  doSearch()
}

/** 出货量四色：绿 ≥50、蓝 20-49、黄 5-19、红 <5（近 7 天去重入库量） */
function keywordLevel(produced) {
  if (produced >= 50) return 'lv-green'
  if (produced >= 20) return 'lv-blue'
  if (produced >= 5) return 'lv-yellow'
  return 'lv-red'
}

function tickKeywords() {
  if (props.slot !== 'search' || !kwRefreshAt.value) return
  const left = kwRefreshAt.value - Date.now()
  if (left <= 0) {
    // 服务端返回的 refreshAt 可能已过期，加请求中守卫，避免每秒重拉一次词库
    if (kwRefreshing) return
    kwCountdown.value = '刷新中…'
    kwRefreshAt.value = Date.now() + 60000
    loadKeywordOptions()
    return
  }
  const m = String(Math.floor(left / 60000)).padStart(2, '0')
  const s = String(Math.floor((left % 60000) / 1000)).padStart(2, '0')
  kwCountdown.value = `${m}:${s}`
}

/* ============ 终端管理 ============ */
const manageVisible = ref(false)
const formVisible = ref(false)
const editRow = ref(null)
const form = ref({ code: '', name: '', host: '', port: 9222, ownerCode: '', douyinAccount: '', note: '' })
const launcher = ref(null)

/* ============ 抖音登录（一次扫码，长期复用） ============ */
const douyin = ref({ available: false, loggedIn: false })
const douyinBusy = ref(false)
let douyinFastTimer = null
const douyinExpiry = computed(() => {
  if (!douyin.value.expiresAt) return ''
  return new Date(douyin.value.expiresAt).toLocaleDateString('zh-CN')
})

async function loadDouyinStatus() {
  if (!terminalId.value) {
    douyin.value = { available: false, loggedIn: false }
    return
  }
  try {
    const r = await api.cdpDouyinStatus(terminalId.value)
    douyin.value = (r && r.data) || {}
  } catch (e) {
    douyin.value = { available: false, loggedIn: false, message: e.message }
  }
}

async function openDouyinLogin() {
  if (!terminalId.value) {
    ElMessage.warning('先选择采集终端')
    return
  }
  douyinBusy.value = true
  try {
    const r = await api.cdpDouyinLogin(terminalId.value)
    douyin.value = (r && r.data) || douyin.value
    if (douyin.value.message) ElMessage.info(douyin.value.message)
    pushEvent('已唤起抖音登录页，等待扫码')
    if (douyinFastTimer) clearInterval(douyinFastTimer)
    let tries = 0
    douyinFastTimer = setInterval(async () => {
      tries += 1
      await loadDouyinStatus()
      if (douyin.value.loggedIn || tries >= 60) {
        clearInterval(douyinFastTimer)
        douyinFastTimer = null
        if (douyin.value.loggedIn) {
          ElMessage.success('抖音已登录，登录态已写入这台终端')
          pushEvent('抖音登录成功，登录态已持久化')
        }
      }
    }, 5000)
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    douyinBusy.value = false
  }
}

/* ============ 每日采集任务 ============ */
function ymd(d = new Date()) {
  const p = (n) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`
}
const today = ymd()
const tasks = ref([])
const taskDialog = ref(false)
const taskForm = ref({ collectorCode: '', targetCount: 30, note: '' })
const collectors = ref([])
let taskRefreshAt = 0

async function loadTasks() {
  try {
    const r = await api.dailyTasks(today)
    tasks.value = (r && r.data && r.data.items) || []
  } catch (e) {
    /* 任务接口异常不影响采集 */
  }
}

function touchTasks() {
  if (Date.now() - taskRefreshAt > 5000) {
    taskRefreshAt = Date.now()
    loadTasks()
  }
}

function taskPercent(t) {
  const target = Number(t.target_count || 0)
  const actual = Number(t.actual_count || 0)
  if (target <= 0) return actual > 0 ? 100 : 0
  return Math.min(100, Math.round((actual * 100) / target))
}

async function openTaskForm() {
  taskDialog.value = true
  taskForm.value = { collectorCode: '', targetCount: 30, note: '' }
  if (collectors.value.length) return
  try {
    const r = await api.users()
    collectors.value = (r.data || []).filter((u) => String(u.role).toLowerCase() === 'collector')
  } catch (e) {
    ElMessage.error('读取采集员列表失败：' + e.message)
  }
}

async function saveTask() {
  const f = taskForm.value
  if (!f.collectorCode) {
    ElMessage.warning('先选采集员')
    return
  }
  try {
    await api.saveDailyTask({ date: today, collectorCode: f.collectorCode, targetCount: f.targetCount, note: f.note })
    ElMessage.success('任务已保存')
    taskDialog.value = false
    await loadTasks()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

async function removeTask(row) {
  try {
    await ElMessageBox.confirm(`删除「${row.collector_name || row.collector_code}」今日任务？`, '确认删除', { type: 'warning' })
  } catch (e) {
    return
  }
  try {
    await api.deleteDailyTask(row.id)
    ElMessage.success('已删除')
    await loadTasks()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

async function exportReport() {
  try {
    await api.exportCollectionCsv(today)
    ElMessage.success('采集日报已下载')
  } catch (e) {
    ElMessage.error(e.message)
  }
}

function onTerminalChange() {
  connect()
  loadDouyinStatus()
  loadTasks()
  refreshDriver()
  loadSchedule()
}

function pushEvent(text, kind = 'info') {
  events.value.unshift({ at: Date.now(), text, kind })
  if (events.value.length > 80) events.value.pop()
}

/* ============ 加载 ============ */
async function loadTerminals() {
  try {
    const r = await api.cdpTerminals()
    terminals.value = (r && r.data) || []
    let next = terminalId.value
    if (!next && terminals.value.length) {
      next = terminals.value[0].code
    }
    if (next && !terminals.value.some(t => t.code === next)) {
      next = terminals.value.length ? terminals.value[0].code : ''
    }
    if (next !== terminalId.value) {
      // 终端被删除/换绑时同步切换连接，否则界面显示新终端、WS 还连着旧终端
      terminalId.value = next
      onTerminalChange()
    }
  } catch (e) {
    /* 无终端时保持空列表 */
  }
}

async function loadLauncher() {
  try {
    const r = await api.cdpLauncher()
    launcher.value = (r && r.data) || null
  } catch (e) { /* 启动命令拿不到时不展示提示 */ }
}

/* ============ WS ============ */
/* 断线自动重连：切页/网络抖动后不用手点「连接」。
 * 后端按「终端 + 槽位」常驻采集会话，重连只是换绑画面出口，采集计数不会归零。 */
const RETRY_MAX = 30000
/* 当前页是否在可见状态：KeepAlive 切走时丢弃画面帧，回来再恢复渲染 */
let pageActive = true
let retryTimer = null
let retryDelay = 3000
let retryAllowed = true

function stopRetry() {
  if (retryTimer) {
    clearTimeout(retryTimer)
    retryTimer = null
  }
}

function scheduleRetry() {
  if (!retryAllowed || !terminalId.value || retryTimer) return
  const delay = retryDelay
  retryDelay = Math.min(RETRY_MAX, retryDelay * 2)
  retryTimer = setTimeout(() => {
    retryTimer = null
    if (retryAllowed && terminalId.value) connect()
  }, delay)
}

function disconnect() {
  stopRetry()
  if (ws) {
    try {
      ws.onclose = null
      ws.close()
    } catch (e) { /* 已断开，忽略 */ }
    ws = null
  }
  wsState.value = 'idle'
  frame.value = ''
  // listening 保持不动：WS 断开只代表本页看不到画面，后端槽位可能仍在采集
  startedAt.value = 0
}

function connect() {
  if (!terminalId.value) {
    ElMessage.warning('先选择一个采集终端')
    return
  }
  disconnect()
  retryAllowed = true
  retryDelay = 3000
  localStorage.setItem('dya_terminal', terminalId.value)
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:'
  const url = `${proto}//${location.host}/ws/cdp?token=${encodeURIComponent(getToken())}&terminalId=${encodeURIComponent(terminalId.value)}&slot=${encodeURIComponent(props.slot)}`
  wsState.value = 'connecting'
  wsError.value = ''
  try {
    ws = new WebSocket(url)
  } catch (e) {
    wsState.value = 'error'
    wsError.value = e.message
    return
  }
  ws.onopen = () => {
    pushEvent('已连上采集终端 ' + terminalId.value)
  }
  ws.onmessage = (ev) => {
    let m = {}
    try {
      m = JSON.parse(ev.data)
    } catch (e) {
      return
    }
    if (m.type === 'ready') {
      wsState.value = 'ready'
      lastFrameAt = Date.now()
      pageUrl.value = m.url || ''
      // 后端常驻会话会把采集状态带回来，切页/重连后不会显示「未开始 / 0」
      listening.value = !!m.listening
      ingested.value = Number(m.ingested || 0)
      scanned.value = Number(m.scanned || 0)
      mixHits.value = Number(m.mixHits || 0)
      aiHits.value = Number(m.aiHits || 0)
      droppedCount.value = Number(m.dropped || 0)
      if (!startedAt.value) startedAt.value = Date.now()
      pushEvent('画面通道已建立 ' + (m.endpoint || '') + (m.listening ? '（采集恢复中）' : ''))
      // 下滑循环在后端跑：重连后把驱动状态带回来，前端只负责显示
      if (m.driver) applyDriver(m.driver)
      else refreshDriver()
    } else if (m.type === 'driver') {
      applyDriver(m)
    } else if (m.type === 'frame') {
      lastFrameAt = Date.now()
      // 页面被 KeepAlive 切走时不写帧，避免后台持续解码大图、触发无意义的重渲染
      if (pageActive) {
        frame.value = 'data:image/jpeg;base64,' + (m.data || '')
      }
    } else if (m.type === 'state') {
      pageUrl.value = m.url || pageUrl.value
      listening.value = !!m.listening
    } else if (m.type === 'ingested') {
      ingested.value = Number(m.total || 0)
      scanned.value = Number(m.scanned || scanned.value)
      mixHits.value = Number(m.mixHits || mixHits.value)
      aiHits.value = Number(m.aiHits || aiHits.value)
      droppedCount.value = Number(m.dropped || droppedCount.value)
      if (Number(m.inserted) > 0) {
        pushEvent(`入库 +${m.inserted}（命中 ${m.count}，扫描 ${m.scanned}）`)
        touchTasks()
      }
    } else if (m.type === 'eval') {
      if (m.value && String(m.value).startsWith('filter')) {
        pushEvent('搜索页筛选项：' + String(m.value).replace('filter:', ''))
      }
    } else if (m.type === 'toast') {
      ElMessage.info(m.message || '')
    } else if (m.type === 'error') {
      wsState.value = 'error'
      wsError.value = m.message || '采集终端异常'
      retryAllowed = false
      ElMessage.error(wsError.value)
      pushEvent(wsError.value, 'bad')
      if (String(wsError.value).includes('无法连接采集终端')) {
        tryRediscover()
      }
    }
  }
  ws.onerror = () => {
    wsState.value = 'error'
    wsError.value = 'WebSocket 连接失败'
  }
  ws.onclose = (ev) => {
    // 4001 = 该槽位被另一个窗口接管：停止自动重连，避免两个页面互相顶掉刷屏
    if (ev && ev.code === 4001) {
      retryAllowed = false
      wsState.value = 'idle'
      pushEvent('该采集终端已在另一个窗口打开，本页停止自动重连', 'bad')
      ElMessage.warning('这个终端已在另一个窗口打开，本页已停止自动重连；要用这里请点「连接」')
      return
    }
    if (wsState.value !== 'error') wsState.value = 'idle'
    // 后端槽位会话可能还在采集，不改 listening，避免显示成「待机」误导
    scheduleRetry()
  }
}

function send(msg) {
  if (!ws || ws.readyState !== 1) {
    ElMessage.warning('还没连上采集终端')
    return false
  }
  ws.send(JSON.stringify(msg))
  return true
}

/* 终端换 IP 后自动重发现：连不上时扫它近期网段，唯一候选直接自动切换，多候选才让人选 */
let lastRediscoverAt = 0

async function tryRediscover() {
  if (!terminalId.value) return
  if (Date.now() - lastRediscoverAt < 5 * 60 * 1000) return
  lastRediscoverAt = Date.now()
  pushEvent('连不上终端，正在检查是不是换了 IP…')
  let data
  try {
    const r = await api.cdpRediscover(terminalId.value)
    data = (r && r.data) || {}
  } catch (e) {
    return
  }
  if (data.online) {
    pushEvent('终端当前登记地址可连通，无需切换')
    return
  }
  const list = data.candidates || []
  if (!list.length) {
    pushEvent('没有找到候选地址，请确认那台电脑的采集代理（9223）已启动', 'bad')
    return
  }
  let host = String(list[0].host)
  if (list.length > 1) {
    // 多个候选可能串机，必须人工确认
    try {
      const r = await ElMessageBox.prompt(
        `检测到多个候选：${list.map((c) => c.host).join('、')}，输入要切换的地址`,
        '终端换了 IP',
        { inputValue: host, confirmButtonText: '切换', cancelButtonText: '不用' })
      host = String((r && r.value) || '').trim()
      if (!host) return
    } catch (e) {
      return
    }
  }
  try {
    await api.cdpAnnounce({ code: terminalId.value, host, port: 9223 })
    pushEvent(list.length > 1 ? `终端地址已切换为 ${host}，正在重连` : `检测到终端新地址 ${host}，已自动切换并重连`)
    retryAllowed = true
    retryDelay = 3000
    await loadTerminals()
    connect()
  } catch (e) {
    ElMessage.error('切换失败：' + e.message)
  }
}

/* ============ 动作 ============ */
function scrollOnce() {
  send({ type: 'wheel', x: 640, y: 420, deltaY: 900 })
}

function scrollTop() {
  send({ type: 'eval', expression: 'window.scrollTo({top:0,behavior:"instant"}); "ok"' })
}

/* ============ 采集行为对齐 v1.4.0 ============ */
/* 下滑循环已经下沉到后端：这里只保留手动动作和搜索筛选。
 * 后端按 1.8 秒/屏（精选）和 3.6 秒基准（搜索）自己滚，关页也不停。 */

/* 在页面里按可见文本找元素并点击（抖音改版时兜底用的 DOM 方案） */
function clickByTextJs() {
  return "var norm=function(s){return String(s||'').replace(/\\s+/g,'')};" +
    "var visible=function(el){return el&&el.offsetParent!==null&&el.getClientRects().length>0};" +
    "var find=function(list,root){var els=[].slice.call((root||document).querySelectorAll('div,span,button,a,li'));" +
    "for(var i=0;i<els.length;i++){var el=els[i];if(visible(el)&&list.indexOf(norm(el.textContent))>-1)return el}return null};"
}

/** 搜索页：筛选 → 最新发布 → 内容形式=视频 */
function applySearchFilters() {
  const expression = '(function(){' + clickByTextJs() +
    'var sleep=function(ms){return new Promise(function(r){setTimeout(r,ms)})};' +
    'return (async function(){var steps=[];try{' +
    'var filter=find(["筛选"]);if(filter){filter.click();steps.push("筛选");await sleep(800)}' +
    'var latest=find(["最新发布"]);if(latest){latest.click();steps.push("最新发布");await sleep(600)}' +
    'var panel=latest;for(var i=0;i<6&&panel&&panel.parentElement;i++){panel=panel.parentElement;' +
    'if(panel.textContent&&(panel.textContent.indexOf("内容形式")>-1||panel.textContent.indexOf("排序依据")>-1))break}' +
    'var video=find(["视频"],panel)||find(["视频"]);if(video){video.click();steps.push("视频");await sleep(600)}' +
    'if(filter){filter.click()}' +
    'return "filter:"+(steps.join(">")||"未找到筛选项")}catch(e){return "filter-error:"+e.message}})()' +
    '})()'
  send({ type: 'eval', expression })
}

/* ============ 后端下滑驱动 ============ */
/* 状态：IDLE 未启动 / RUNNING 下滑中 / PAUSED_BLOCKED 等人工过验证 /
 * PAUSED_OFFLINE 自动重连中 / STOPPED 已停止（搜索 3 分钟后会自动续跑） */
const driverState = ref({ state: 'IDLE', message: '未启动', screens: 0, keyword: '', delayMs: 0, remainMs: 0, restRemainMs: 0 })
const driverRunning = computed(() => ['RUNNING', 'WATCHING', 'RESTING', 'PAUSED_BLOCKED', 'PAUSED_OFFLINE'].includes(driverState.value.state))
/* 搜索模式：auto 词库自动轮换（换词前休息 3-5 分钟）；manual 自己输词，不自动换词 */
const searchMode = ref(localStorage.getItem('dya_search_mode') || 'auto')

function onSearchModeChange() {
  localStorage.setItem('dya_search_mode', searchMode.value)
}
/* 每秒用 nowTick 触发重算，让倒计时本地递减，而不是等 3 秒一次的轮询 */
const nowTick = ref(Date.now())
let remainBaseAt = 0
const driverRemain = computed(() => {
  nowTick.value
  const base = Number(driverState.value.remainMs || 0)
  if (!base) return ''
  const left = Math.max(0, base - (Date.now() - remainBaseAt))
  const m = String(Math.floor(left / 60000)).padStart(2, '0')
  const s = String(Math.floor((left % 60000) / 1000)).padStart(2, '0')
  return m + ':' + s
})
let restBaseAt = 0
const driverRestRemain = computed(() => {
  nowTick.value
  const base = Number(driverState.value.restRemainMs || 0)
  if (!base) return ''
  const left = Math.max(0, base - (Date.now() - restBaseAt))
  const m = String(Math.floor(left / 60000)).padStart(2, '0')
  const s = String(Math.floor((left % 60000) / 1000)).padStart(2, '0')
  return m + ':' + s
})
let lastDriverMessage = ''

/* 只接收驱动状态字段，避免把 WS 消息里的 type 等杂项混进状态对象 */
const DRIVER_FIELDS = ['state', 'message', 'screens', 'keyword', 'delayMs', 'remainMs', 'mode', 'restRemainMs']

function applyDriver(d) {
  if (!d || !d.state) return
  const next = { ...driverState.value }
  DRIVER_FIELDS.forEach((k) => {
    if (d[k] !== undefined) next[k] = d[k]
  })
  driverState.value = next
  if (d.remainMs !== undefined) remainBaseAt = Date.now()
  if (d.restRemainMs !== undefined) restBaseAt = Date.now()
  if (d.message && d.message !== lastDriverMessage) {
    lastDriverMessage = d.message
    // 观看/休息进度每几秒变一次，不写事件流，避免刷屏
    if (!String(d.message).includes('养号观看中') && !String(d.message).includes('休息 ')) {
      pushEvent(d.message, d.state === 'PAUSED_BLOCKED' || d.state === 'PAUSED_OFFLINE' ? 'bad' : 'info')
    }
  }
  if (d.state === 'RUNNING' && d.keyword) keyword.value = d.keyword
}

async function refreshDriver() {
  if (!terminalId.value || !props.slot) return
  try {
    const r = await api.cdpDriverStatus(terminalId.value, props.slot)
    applyDriver(r && r.data)
  } catch (e) {
    /* 状态查询失败不影响画面 */
  }
}

async function startDriver() {
  if (!terminalId.value) {
    ElMessage.warning('先选择采集终端')
    return
  }
  try {
    const mode = props.slot === 'search' ? searchMode.value : 'auto'
    const r = await api.cdpDriverStart(terminalId.value, props.slot, props.slot === 'search' ? keyword.value.trim() : '', mode)
    applyDriver(r && r.data)
    ElMessage.success(mode === 'manual' ? '已按手动模式启动，不自动换词' : '后端已接管下滑，关闭本页也会继续采集')
  } catch (e) {
    ElMessage.error(e.message)
  }
}

async function stopDriver() {
  if (!terminalId.value) return
  try {
    const r = await api.cdpDriverStop(terminalId.value, props.slot)
    applyDriver(r && r.data)
  } catch (e) {
    ElMessage.error(e.message)
  }
}

/* ============ 采集告警 ============ */
const alerts = ref([])
let lastAlertPollAt = 0

/* 横幅 × 关闭：只在本机隐藏（localStorage 记 key + at），
 * 告警恢复后清掉记录，重新触发（at 变化）会再次显示。 */
const ALERT_DISMISS_KEY = 'collect_alert_dismissed'
function loadDismissedAlerts() {
  try {
    return JSON.parse(localStorage.getItem(ALERT_DISMISS_KEY) || '{}') || {}
  } catch (e) {
    return {}
  }
}
const dismissedAlerts = ref(loadDismissedAlerts())
const visibleAlerts = computed(() => alerts.value.filter((a) => dismissedAlerts.value[a.key] !== a.at))

function dismissAlert(a) {
  dismissedAlerts.value = { ...dismissedAlerts.value, [a.key]: a.at }
  localStorage.setItem(ALERT_DISMISS_KEY, JSON.stringify(dismissedAlerts.value))
}

async function loadAlerts() {
  try {
    const r = await api.cdpActiveAlerts()
    alerts.value = (r && r.data) || []
    const activeKeys = new Set(alerts.value.map((a) => a.key))
    const kept = {}
    Object.keys(dismissedAlerts.value).forEach((k) => {
      if (activeKeys.has(k)) kept[k] = dismissedAlerts.value[k]
    })
    if (Object.keys(kept).length !== Object.keys(dismissedAlerts.value).length) {
      dismissedAlerts.value = kept
      localStorage.setItem(ALERT_DISMISS_KEY, JSON.stringify(kept))
    }
  } catch (e) {
    /* 告警接口异常不影响采集 */
  }
}

/* ============ 定时采集（当前终端 + 当前槽位） ============ */
const scheduleRule = ref(null)
const scheduleSaving = ref(false)
const weekdayOptions = [
  { label: '一', value: 1 }, { label: '二', value: 2 }, { label: '三', value: 3 },
  { label: '四', value: 4 }, { label: '五', value: 5 }, { label: '六', value: 6 },
  { label: '日', value: 7 }
]
const scheduleForm = ref({ enabled: false, weekdays: [1, 2, 3, 4, 5], startTime: '09:00', endTime: '18:00', keyword: '' })

function resetScheduleForm() {
  scheduleForm.value = { enabled: false, weekdays: [1, 2, 3, 4, 5], startTime: '09:00', endTime: '18:00', keyword: '' }
}

async function loadSchedule() {
  if (!terminalId.value || !props.slot) return
  try {
    const r = await api.cdpCollectSchedules(terminalId.value)
    const rows = (r && r.data) || []
    const row = rows.find(item => item.slot === props.slot) || null
    scheduleRule.value = row
    if (row) {
      scheduleForm.value = {
        enabled: Number(row.enabled) === 1,
        weekdays: String(row.weekdays || '').split(',').map(Number).filter(n => n >= 1 && n <= 7),
        startTime: String(row.start_time || '09:00').slice(0, 5),
        endTime: String(row.end_time || '18:00').slice(0, 5),
        keyword: row.keyword || ''
      }
    } else {
      resetScheduleForm()
    }
  } catch (e) {
    /* 规则加载失败不阻塞采集 */
  }
}

async function saveSchedule() {
  if (!terminalId.value) {
    ElMessage.warning('先选择采集终端')
    return
  }
  if (!scheduleForm.value.weekdays.length) {
    ElMessage.warning('至少选择一个星期')
    return
  }
  scheduleSaving.value = true
  try {
    const r = await api.saveCdpCollectSchedule({
      terminalId: terminalId.value,
      slot: props.slot,
      weekdays: scheduleForm.value.weekdays.join(','),
      startTime: scheduleForm.value.startTime,
      endTime: scheduleForm.value.endTime,
      keyword: scheduleForm.value.keyword.trim(),
      enabled: scheduleForm.value.enabled
    })
    scheduleRule.value = (r && r.data) || null
    pushEvent('定时采集规则已保存')
    ElMessage.success('定时采集规则已保存')
    return true
  } catch (e) {
    ElMessage.error(e.message)
    return false
  } finally {
    scheduleSaving.value = false
  }
}

/** 顶部总开关：已有规则时立即生效；首次配置需点保存。 */
async function onScheduleToggle() {
  if (!scheduleRule.value) {
    return
  }
  const ok = await saveSchedule()
  if (!ok) {
    loadSchedule()
    return
  }
  pushEvent(scheduleForm.value.enabled ? '定时采集总开关已打开' : '定时采集总开关已关闭')
}

async function deleteSchedule() {
  if (!scheduleRule.value) return
  try {
    await ElMessageBox.confirm('删除当前槽位的定时采集规则？', '确认删除', { type: 'warning' })
  } catch (e) {
    return
  }
  try {
    await api.deleteCdpCollectSchedule(scheduleRule.value.id)
    scheduleRule.value = null
    resetScheduleForm()
    ElMessage.success('已删除')
  } catch (e) {
    ElMessage.error(e.message)
  }
}

async function doSearch() {
  const word = keyword.value.trim()
  if (!word) {
    ElMessage.warning('先填关键词')
    return
  }
  // 后端驱动在跑时，换词也交给后端（start 即换词重启），避免两边各发一次导航互相打断
  if (driverRunning.value) {
    try {
      const r = await api.cdpDriverStart(terminalId.value, props.slot, word, searchMode.value)
      applyDriver(r && r.data)
      pushEvent('已通知后端换词：' + word)
    } catch (e) {
      ElMessage.error(e.message)
    }
    return
  }
  send({ type: 'navigate', url: 'https://www.douyin.com/search/' + encodeURIComponent(word) })
  pushEvent('搜索：' + word)
  // 页面加载后自动切「最新发布 + 视频」，与插件 v1.4.0 一致
  if (searchFilterTimer) clearTimeout(searchFilterTimer)
  searchFilterTimer = setTimeout(() => {
    searchFilterTimer = null
    if (ws && ws.readyState === 1) applySearchFilters()
  }, 2600)
  // 搜过的词自动进词库（失败不影响采集）
  api.recordKeyword(word).catch(() => {})
}

function openHome() {
  const url = props.slot === 'feed' ? 'https://www.douyin.com/jingxuan' : 'https://www.douyin.com'
  send({ type: 'navigate', url })
  pushEvent(props.slot === 'feed' ? '回到精选频道' : '回到抖音首页')
}

function reloadPage() {
  send({ type: 'reload' })
}

function toggleListening() {
  const on = !listening.value
  if (send({ type: 'listening', on })) {
    listening.value = on
  }
}

/* ============ 终端管理 ============ */
function openManage() {
  manageVisible.value = true
}

function openCreate() {
  editRow.value = null
  form.value = { code: '', name: '', host: '', port: 9222, ownerCode: me.code || '', douyinAccount: '', note: '' }
  formVisible.value = true
}

function openEdit(row) {
  editRow.value = row
  form.value = {
    code: row.code, name: row.name, host: row.host, port: row.port || 9222,
    ownerCode: row.owner_code || '', douyinAccount: row.douyin_account || '', note: row.note || ''
  }
  formVisible.value = true
}

async function saveTerminal() {
  const f = form.value
  if (!f.code || !f.name || !f.host) {
    ElMessage.warning('编码、名称、主机都要填')
    return
  }
  try {
    if (editRow.value) {
      await api.cdpUpdateTerminal(editRow.value.id, f)
      ElMessage.success('已更新')
    } else {
      await api.cdpCreateTerminal(f)
      ElMessage.success('已新增')
    }
    formVisible.value = false
    await loadTerminals()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

async function removeTerminal(row) {
  try {
    await ElMessageBox.confirm(`删除终端「${row.name}」？只删平台登记，不影响那台电脑上的 Chrome。`, '确认删除', { type: 'warning' })
  } catch (e) {
    return
  }
  try {
    await api.cdpDeleteTerminal(row.id)
    ElMessage.success('已删除')
    await loadTerminals()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

function copyCommand() {
  const cmd = launcher.value && launcher.value.command
  if (!cmd) return
  navigator.clipboard.writeText(cmd).then(
    () => ElMessage.success('启动命令已复制'),
    () => ElMessage.warning('复制失败，请手动选中复制')
  )
}

/* ============ 生命周期 ============ */
let pollTimer = null
let uptimeTimer = null
let douyinTimer = null
let kwTimer = null
let lastDriverPollAt = 0

function tickUptime() {
  nowTick.value = Date.now()
  if (!startedAt.value) {
    uptime.value = ''
    return
  }
  const s = Math.floor((Date.now() - startedAt.value) / 1000)
  const h = String(Math.floor(s / 3600)).padStart(2, '0')
  const m = String(Math.floor((s % 3600) / 60)).padStart(2, '0')
  const ss = String(s % 60).padStart(2, '0')
  uptime.value = `${h}:${m}:${ss}`
}

/* 画面看门狗：后端通道静默断掉时界面会一直显示「已连接」，
 * 超过 15 秒没收到任何帧就主动重连，重连后后端会重建会话。 */
function tickFrameWatch() {
  if (wsState.value !== 'ready' || !lastFrameAt) return
  if (Date.now() - lastFrameAt <= 15000) return
  lastFrameAt = 0
  retryAllowed = true
  retryDelay = 3000
  pushEvent('15 秒没有收到画面，自动重连采集通道', 'bad')
  connect()
}

onMounted(async () => {
  await loadTerminals()
  loadLauncher()
  loadDouyinStatus()
  loadTasks()
  loadKeywordOptions()
  loadAlerts()
  loadSchedule()
  if (terminalId.value && !ws) connect()
  startTimers()
})

/* 轮询定时器统一收口：切走时停掉，避免 KeepAlive 缓存页在后台继续打接口。
 * WS 连接不受影响，后端采集会话和驱动继续跑。 */
function startTimers() {
  stopTimers()
  pollTimer = setInterval(() => {
    loadTerminals()
  }, 8000)
  uptimeTimer = setInterval(tickUptime, 1000)
  kwTimer = setInterval(() => {
    tickKeywords()
    tickFrameWatch()
    if (Date.now() - lastDriverPollAt > 3000) {
      lastDriverPollAt = Date.now()
      refreshDriver()
    }
    if (Date.now() - lastAlertPollAt > 30000) {
      lastAlertPollAt = Date.now()
      loadAlerts()
    }
  }, 1000)
  douyinTimer = setInterval(loadDouyinStatus, 60000)
}

function stopTimers() {
  if (pollTimer) {
    clearInterval(pollTimer)
    pollTimer = null
  }
  if (uptimeTimer) {
    clearInterval(uptimeTimer)
    uptimeTimer = null
  }
  if (kwTimer) {
    clearInterval(kwTimer)
    kwTimer = null
  }
  if (douyinTimer) {
    clearInterval(douyinTimer)
    douyinTimer = null
  }
  if (douyinFastTimer) {
    clearInterval(douyinFastTimer)
    douyinFastTimer = null
  }
  if (searchFilterTimer) {
    clearTimeout(searchFilterTimer)
    searchFilterTimer = null
  }
}

/* 切回本页：连接还在就直接用；已断开就自动重连，后端会把 listening/计数带回来。
 * 切走时保持 WS 不断（KeepAlive 只是缓存页面），另一路采集不受影响；
 * 但轮询定时器在切走期间停掉，回来再恢复。 */
let firstActivate = true
onActivated(() => {
  if (firstActivate) {
    firstActivate = false
    return
  }
  retryAllowed = true
  retryDelay = 3000
  pageActive = true
  loadTerminals()
  loadDouyinStatus()
  if (terminalId.value && (!ws || ws.readyState === 2 || ws.readyState === 3)) {
    connect()
  }
  startTimers()
})

onDeactivated(() => {
  pageActive = false
  stopTimers()
})

onBeforeUnmount(() => {
  stopTimers()
  if (douyinFastTimer) clearInterval(douyinFastTimer)
  stopRetry()
  disconnect()
})

const stateText = computed(() => ({
  idle: '未连接',
  connecting: '连接中',
  ready: '已连接',
  error: '连接失败'
}[wsState.value] || '未连接'))

const lastLogin = localStorage.getItem('dya_last_login') || ''
</script>

<template>
  <div class="console">
    <!-- 顶部：终端 + 状态 -->
    <div class="dya-card head">
      <div class="head-left">
        <div class="card-eyebrow">COLLECTION TERMINAL</div>
        <div class="card-title">{{ workspaceTitle }}</div>
      </div>
      <div class="head-right">
        <el-select v-model="terminalId" placeholder="选择采集终端" style="width: 240px" @change="onTerminalChange">
          <el-option v-for="t in terminals" :key="t.code" :label="t.name" :value="t.code">
            <span class="opt">
              <span class="dot" :class="t.online ? 'on' : 'off'"></span>
              <span>{{ t.name }}</span>
              <span class="opt-endpoint">{{ t.host }}:{{ t.port }}</span>
            </span>
          </el-option>
        </el-select>
        <span class="chip" :class="wsState === 'ready' ? 'on' : wsState === 'error' ? 'bad' : 'off'">{{ stateText }}</span>
        <el-button v-if="wsState === 'ready'" size="small" @click="disconnect">断开</el-button>
        <el-button v-else size="small" type="primary" @click="connect">连接</el-button>
        <el-button v-if="isAdmin" size="small" plain @click="openManage">终端管理</el-button>
      </div>
    </div>

    <!-- 账号名下没有采集终端：明确告诉用户怎么让终端出现 -->
    <div v-if="!terminals.length" class="no-terminal">
      <template v-if="isAdmin">还没有登记采集终端：点右上角「终端管理」新增，或在新电脑上启动采集终端包等代理自动上报（约 1 分钟）后刷新。</template>
      <template v-else>当前账号（{{ me.code }}）名下还没有采集终端：请管理员在「终端管理」把该终端的「归属账号」改成「{{ me.code }}」；若新电脑 terminal-code.txt 写的是账号编码，上报后会自动归属。</template>
    </div>

    <!-- 采集告警：后端巡检发现的问题，恢复后自动消失；× 只在本机隐藏 -->
    <div v-if="visibleAlerts.length" class="alert-bar">
      <div v-for="a in visibleAlerts" :key="a.key" class="alert-item">
        <span class="alert-title">{{ a.title }}</span>
        <span class="alert-msg">{{ a.message }}</span>
        <button class="alert-close" title="本机不再提示这条告警" @click="dismissAlert(a)">×</button>
      </div>
    </div>

    <!-- 定时采集：总开关 + 宽松配置 -->
    <div class="dya-card schedule-card">
      <div class="sched-head">
        <div>
          <div class="card-eyebrow">AUTO COLLECTION</div>
          <div class="card-title">定时采集</div>
        </div>
        <div class="sched-head-right">
          <span class="unit">
            {{ scheduleRule ? (Number(scheduleRule.enabled) === 1 ? '已启用' : '已停用') : '未配置' }}
          </span>
          <el-switch v-model="scheduleForm.enabled" size="large" active-text="总开关"
                     @change="onScheduleToggle" />
        </div>
      </div>
      <transition name="sched-expand">
        <div v-if="scheduleForm.enabled" class="sched-body">
          <div class="sched-field">
            <span class="sched-label">采集时段</span>
            <el-time-select v-model="scheduleForm.startTime" start="00:00" step="00:30" end="23:30"
                            placeholder="开始" style="width: 120px" />
            <span class="unit">至</span>
            <el-time-select v-model="scheduleForm.endTime" start="00:00" step="00:30" end="23:30"
                            placeholder="结束" style="width: 120px" />
          </div>
          <div class="sched-field">
            <span class="sched-label">重复</span>
            <el-checkbox-group v-model="scheduleForm.weekdays" size="small" class="sched-days">
              <el-checkbox-button v-for="d in weekdayOptions" :key="d.value" :value="d.value">
                {{ d.label }}
              </el-checkbox-button>
            </el-checkbox-group>
          </div>
          <div class="sched-field" v-if="props.slot === 'search'">
            <span class="sched-label">搜索词</span>
            <el-input v-model="scheduleForm.keyword" placeholder="留空自动取词库" style="width: 220px" />
          </div>
          <div class="sched-actions">
            <el-button plain :loading="scheduleSaving" @click="saveSchedule">保存</el-button>
            <el-button v-if="scheduleRule" link type="danger" @click="deleteSchedule">删除规则</el-button>
          </div>
        </div>
      </transition>
    </div>

    <!-- 记忆行：已登录身份 -->
    <div class="dya-card memory">
      <div class="avatar">{{ (me.name || me.code || 'U').slice(0, 1) }}</div>
      <div class="mem-main">
        <div class="mem-name">已登录 {{ me.name || me.code }} <span class="mem-role">{{ roleLabel }}</span></div>
        <div class="mem-sub">
          账号 {{ me.code || '—' }}
          <span v-if="lastLogin"> · 上次登录 {{ lastLogin }}</span>
        </div>
      </div>
      <div class="mem-right">
        <span v-if="current" class="mem-term">{{ current.name }} · {{ current.host }}:{{ current.port }}</span>
        <span v-if="uptime" class="mem-uptime">运行 {{ uptime }}</span>
      </div>
    </div>

    <!-- 抖音登录：一次扫码，后续免登录 -->
    <div class="dya-card douyin" :class="{ ok: douyin.loggedIn }">
      <div class="dy-main">
        <div class="dy-icon">抖</div>
        <div class="dy-text">
          <div class="card-eyebrow">DOUYIN ACCOUNT</div>
          <div class="card-title">
            抖音登录
            <span class="chip" :class="douyin.loggedIn ? 'on' : douyin.available === false ? 'off' : 'bad'">
              {{ douyin.loggedIn ? '已登录' : douyin.available === false ? '未检测到终端' : '未登录' }}
            </span>
          </div>
          <div class="dy-sub">
            <template v-if="douyin.loggedIn">
              扫码一次即可：登录态保存在专用 Chrome 配置
              <template v-if="douyinExpiry">（有效期至 {{ douyinExpiry }}）</template>，
              重启电脑、重新打开采集终端都不用再登录。
            </template>
            <template v-else>
              点右侧「扫码登录」，二维码会直接出现在 LIVE FRAME 画面里；扫完状态自动变绿，后续免登录。
            </template>
          </div>
          <div v-if="douyin.message && !douyin.loggedIn" class="dy-msg">{{ douyin.message }}</div>
        </div>
      </div>
      <div class="dy-right">
        <el-button size="small" :loading="douyinBusy" :disabled="!terminalId" @click="loadDouyinStatus">刷新状态</el-button>
        <el-button size="small" type="primary" :loading="douyinBusy" :disabled="!terminalId" @click="openDouyinLogin">
          {{ douyin.loggedIn ? '打开抖音页' : '扫码登录' }}
        </el-button>
      </div>
    </div>

    <!-- 每日采集任务 + 日报导出 -->
    <div class="dya-card tasks">
      <div class="card-head">
        <div>
          <div class="card-eyebrow">DAILY TASKS</div>
          <div class="card-title">今日采集任务 <span class="task-date">{{ today }}</span></div>
        </div>
        <div class="task-actions">
          <el-button size="small" @click="exportReport">导出采集日报 CSV</el-button>
          <el-button v-if="isAdmin" size="small" type="primary" plain @click="openTaskForm">设置任务</el-button>
        </div>
      </div>
      <div v-if="tasks.length" class="task-list">
        <div v-for="t in tasks" :key="t.id" class="task-item">
          <div class="task-top">
            <span class="task-name">{{ t.collector_name || t.collector_code }}</span>
            <span class="task-count">{{ t.actual_count }}<span class="task-target"> / {{ t.target_count || '—' }}</span></span>
            <el-button v-if="isAdmin" link type="danger" size="small" @click="removeTask(t)">删除</el-button>
          </div>
          <el-progress
            :percentage="taskPercent(t)"
            :stroke-width="8"
            :status="t.target_count > 0 && t.actual_count >= t.target_count ? 'success' : ''"
          />
          <div class="task-meta">作者 {{ t.author_count || 0 }} · {{ t.note || '无备注' }}</div>
        </div>
      </div>
      <div v-else class="hint">
        {{ isAdmin ? '今天还没给采集员设任务，点「设置任务」分配目标。' : '今天还没有分配给你的采集任务。' }}
      </div>
    </div>

    <div class="grid">
      <!-- 画面 -->
      <div class="dya-card panel">
        <div class="panel-head">
          <div>
            <div class="card-eyebrow">LIVE FRAME</div>
            <div class="card-title">实时画面</div>
          </div>
          <span class="status-pill" :class="{ on: listening }">
            <i class="pill-dot"></i>{{ listening ? '采集中' : '待机' }}
          </span>
        </div>
        <div class="screen">
          <img v-if="frame" :src="frame" alt="采集终端实时画面" />
          <div v-else class="empty">
            <template v-if="wsState === 'ready'">等待画面，页面加载后 1~2 秒出现</template>
            <template v-else-if="wsState === 'error'">{{ wsError }}</template>
            <template v-else-if="!terminals.length">
              {{ isAdmin ? '还没有登记采集终端，点右上角「终端管理」新增' : '你的账号还没有绑定采集终端，请联系管理员登记' }}
            </template>
            <template v-else>未连接采集终端，点右上角「连接」</template>
          </div>
        </div>
        <div class="stat-grid">
          <div class="stat-cell main">
            <span class="stat-num">{{ ingested }}</span>
            <span class="stat-label">入库</span>
          </div>
          <div class="stat-cell">
            <span class="stat-num">{{ scanned }}</span>
            <span class="stat-label">扫描</span>
          </div>
          <div class="stat-cell">
            <span class="stat-num">{{ mixHits }}</span>
            <span class="stat-label">合集命中</span>
          </div>
          <div class="stat-cell">
            <span class="stat-num">{{ aiHits }}</span>
            <span class="stat-label">AI 命中</span>
          </div>
          <div class="stat-cell">
            <span class="stat-num">{{ droppedCount }}</span>
            <span class="stat-label">已过滤</span>
          </div>
        </div>
        <div v-if="pageUrl" class="url">{{ pageUrl }}</div>
      </div>

      <!-- 控制台 -->
      <div class="dya-card panel">
        <div class="panel-head">
          <div>
            <div class="card-eyebrow">REMOTE ACTIONS</div>
            <div class="card-title">操作</div>
          </div>
          <span class="status-pill" :class="{ on: wsState === 'ready' }">
            <i class="pill-dot"></i>{{ wsState === 'ready' ? '已连接' : '未连接' }}
          </span>
        </div>

        <div class="actions-body">
        <div class="primary-block">
          <el-button class="big" :type="listening ? 'warning' : 'success'" :disabled="wsState !== 'ready'" @click="toggleListening">
            {{ listening ? '停止采集' : '开始采集' }}
          </el-button>
          <div class="tip">
            <i class="tip-dot"></i>
            <span>开始后页面加载到的作品实时入库；只收 AI 生成内容，解说、AI 图片、AI 舞蹈这类不收，其余全量入库。</span>
          </div>
        </div>

        <div class="action-group">
          <div class="group-label">页面动作</div>
          <div class="btn-grid">
            <el-button :disabled="wsState !== 'ready'" @click="scrollOnce">下滑一屏</el-button>
            <el-button :disabled="wsState !== 'ready'" @click="scrollTop">回顶部</el-button>
            <el-button :disabled="wsState !== 'ready'" @click="reloadPage">刷新页面</el-button>
            <el-button plain :disabled="wsState !== 'ready'" @click="openHome">{{ props.slot === 'feed' ? '回精选页' : '打开抖音首页' }}</el-button>
          </div>
        </div>

        <div class="action-group">
          <div class="group-label">
            持续下滑（后端接管）
            <span class="unit">
              {{ driverRunning
                ? (driverState.state === 'PAUSED_BLOCKED' ? '等待人工过验证，过完自动继续'
                  : driverState.state === 'PAUSED_OFFLINE' ? '通道断开，自动重连中'
                  : driverState.state === 'RESTING' ? '下滑到底，休息 ' + driverRestRemain + ' 后换词'
                  : driverState.state === 'WATCHING' ? driverState.message
                  : (props.slot === 'search' ? '剩余 ' + driverRemain : '运行中，手动停止'))
                : (props.slot === 'search' ? '单次上限 5 分钟 · 关页也会继续跑' : '不限时 · 关页也会继续跑') }}
            </span>
          </div>
          <el-button class="wide" :type="driverRunning ? 'warning' : 'default'" :disabled="!terminalId"
                     @click="driverRunning ? stopDriver() : startDriver()">
            {{ driverRunning ? '停止下滑' : '开始下滑' }}
          </el-button>
        </div>

        <div class="action-group" v-if="props.slot !== 'feed'">
          <div class="group-label">
            关键词搜索
            <el-radio-group v-model="searchMode" size="small" class="mode-switch" @change="onSearchModeChange">
              <el-radio-button label="auto">自动</el-radio-button>
              <el-radio-button label="manual">手动</el-radio-button>
            </el-radio-group>
            <span class="unit">{{ searchMode === 'auto' ? '词库轮换，下滑到底歇 3-5 分钟后换词' : '只按你输入的词跑，不自动换词' }}</span>
          </div>
          <div class="search-row">
            <el-input v-model="keyword" placeholder="搜索关键词，如 AI漫剧" :disabled="wsState !== 'ready'" @keyup.enter="doSearch" />
            <el-button type="primary" plain :disabled="wsState !== 'ready'" @click="doSearch">搜索</el-button>
          </div>
          <div class="kw-lib" v-if="searchMode === 'auto'">
            <div class="kw-head">
              <span class="label">推荐词库</span>
              <span class="unit">{{ kwCountdown ? '下次刷新 ' + kwCountdown : '每 5 分钟刷新一批' }}</span>
              <el-button link type="primary" size="small" :loading="kwLoading" @click="loadKeywordOptions">换一批</el-button>
            </div>
            <div class="kw-chips">
              <button v-for="w in kwOptions" :key="w.keyword" class="kw-chip"
                      :class="keywordLevel(w.produced)"
                      :title="'近 7 天去重入库 ' + w.produced + ' 条'"
                      :disabled="wsState !== 'ready'" @click="useKeyword(w.keyword)">{{ w.keyword }}</button>
              <span v-if="!kwOptions.length" class="unit">词库为空，管理员可在「关键词分析」页补充</span>
            </div>
          </div>
        </div>

        <div class="launch" v-if="launcher">
          <div class="launch-title">终端没连上？在那台电脑上运行一次：</div>
          <code class="cmd">{{ launcher.command }}</code>
          <el-button size="small" @click="copyCommand">复制命令</el-button>
        </div>
        </div>
      </div>
    </div>

    <!-- 事件流 -->
    <div class="dya-card">
      <div class="card-head">
        <div>
          <div class="card-eyebrow">ACTIVITY</div>
          <div class="card-title">运行日志</div>
        </div>
        <el-button size="small" @click="events = []">清空</el-button>
      </div>
      <div class="log" v-if="events.length">
        <div v-for="(e, i) in events" :key="i" class="log-line" :class="e.kind">
          <span class="log-time">{{ new Date(e.at).toLocaleTimeString('zh-CN', { hour12: false }) }}</span>
          <span>{{ e.text }}</span>
        </div>
      </div>
      <div v-else class="log-empty">连接终端、开始采集后，这里会实时显示入库与异常</div>
    </div>

    <!-- 终端管理：列表 -->
    <el-dialog v-model="manageVisible" title="采集终端管理" width="92%" style="max-width: 720px">
      <el-table :data="terminals" size="small" empty-text="还没有登记采集终端">
        <el-table-column prop="code" label="编码" width="110" />
        <el-table-column prop="name" label="名称" min-width="140" />
        <el-table-column label="地址" min-width="150">
          <template #default="{ row }">{{ row.host }}:{{ row.port }}</template>
        </el-table-column>
        <el-table-column prop="owner_code" label="归属账号" width="130" />
        <el-table-column prop="douyin_account" label="抖音号" width="120" />
        <el-table-column label="状态" width="80">
          <template #default="{ row }">
            <span class="chip" :class="row.online ? 'on' : 'off'">{{ row.online ? '在线' : '离线' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="120" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
            <el-button link type="danger" size="small" @click="removeTerminal(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
      <template #footer>
        <el-button @click="manageVisible = false">关闭</el-button>
        <el-button type="primary" @click="openCreate">新增终端</el-button>
      </template>
    </el-dialog>

    <!-- 终端管理：新增/编辑表单 -->
    <el-dialog v-model="formVisible" :title="editRow ? '编辑采集终端' : '新增采集终端'" width="460px">
      <el-form label-width="86px">
        <el-form-item label="终端编码">
          <el-input v-model="form.code" :disabled="!!editRow" placeholder="如 PC-XJH" />
        </el-form-item>
        <el-form-item label="名称">
          <el-input v-model="form.name" placeholder="如 向锦灏的采集机" />
        </el-form-item>
        <el-form-item label="主机地址">
          <el-input v-model="form.host" placeholder="那台电脑的局域网 IP，如 10.1.2.113" />
        </el-form-item>
        <el-form-item label="调试端口">
          <el-input-number v-model="form.port" :min="1024" :max="65535" />
        </el-form-item>
        <el-form-item label="归属账号">
          <el-input v-model="form.ownerCode" placeholder="如 INTERN01XJH" />
        </el-form-item>
        <el-form-item label="抖音号">
          <el-input v-model="form.douyinAccount" placeholder="选填，方便识别" />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.note" placeholder="选填" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" @click="saveTerminal">保存</el-button>
      </template>
    </el-dialog>

    <!-- 每日任务设置 -->
    <el-dialog v-model="taskDialog" title="设置今日采集任务" width="420px">
      <el-form label-width="80px">
        <el-form-item label="采集员">
          <el-select v-model="taskForm.collectorCode" filterable placeholder="选择采集员" style="width: 100%">
            <el-option
              v-for="u in collectors"
              :key="u.code"
              :label="`${u.name || u.code}（${u.code}）`"
              :value="u.code"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="目标条数">
          <el-input-number v-model="taskForm.targetCount" :min="1" :max="100000" />
        </el-form-item>
        <el-form-item label="说明">
          <el-input v-model="taskForm.note" placeholder="选填，如：主攻 AI 漫剧" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="taskDialog = false">取消</el-button>
        <el-button type="primary" @click="saveTask">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.console { display: flex; flex-direction: column; gap: 14px; }

/* 星期选择组：拆成独立的圆形按钮（胶囊全局样式已覆盖普通按钮） */
.sched-days :deep(.el-checkbox-button) {
  margin-right: 4px;
}
.sched-days :deep(.el-checkbox-button__inner) {
  border-radius: 999px;
  border-left: 1px solid var(--el-checkbox-button-border-color, #dcdfe6);
}
.sched-days :deep(.el-checkbox-button:last-child) {
  margin-right: 0;
}

.head { display: flex; align-items: center; justify-content: space-between; padding: 16px 18px; }
.head-right { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.opt { display: flex; align-items: center; gap: 8px; width: 100%; }
.opt-endpoint { margin-left: auto; font-size: 11px; color: var(--dya-muted); }
.dot { width: 7px; height: 7px; border-radius: 50%; display: inline-block; }
.dot.on { background: #22b07d; box-shadow: 0 0 0 3px rgba(34, 176, 125, .15); }
.dot.off { background: #c9ced8; }
.chip { font-size: 11px; padding: 4px 10px; border-radius: 999px; }
.chip.on { background: rgba(34, 176, 125, .12); color: #1c8f66; }
.chip.off { background: rgba(160, 168, 180, .16); color: #6b7480; }
.chip.bad { background: rgba(220, 80, 80, .12); color: #c0392b; }

.memory { display: flex; align-items: center; gap: 12px; padding: 12px 18px; }
.avatar {
  width: 36px; height: 36px; border-radius: 10px; flex: none;
  display: flex; align-items: center; justify-content: center;
  background: linear-gradient(135deg, #2b4cff, #6a8bff); color: #fff; font-weight: 600;
}
.mem-name { font-size: 14px; font-weight: 600; color: var(--dya-ink); }
.mem-role { font-size: 11px; font-weight: 500; margin-left: 6px; padding: 1px 7px; border-radius: 999px; background: var(--dya-accent-soft); color: var(--dya-accent); }
.mem-sub { font-size: 11px; color: var(--dya-muted); margin-top: 3px; }
.mem-right { margin-left: auto; text-align: right; }
.mem-term { display: block; font-size: 11px; color: var(--dya-muted); }
.mem-uptime { display: block; font-size: 12px; color: var(--dya-ink); font-variant-numeric: tabular-nums; }

.douyin { display: flex; align-items: center; justify-content: space-between; gap: 16px; padding: 14px 18px; }
.douyin.ok { box-shadow: inset 3px 0 0 #22b07d; }
.dy-main { display: flex; align-items: flex-start; gap: 12px; min-width: 0; }
.dy-icon {
  width: 36px; height: 36px; border-radius: 10px; flex: none;
  display: flex; align-items: center; justify-content: center;
  background: #161823; color: #fff; font-weight: 700; font-size: 15px;
}
.dy-text { min-width: 0; }
.dy-sub { font-size: 11px; color: var(--dya-muted); line-height: 1.7; margin-top: 4px; }
.dy-msg { font-size: 11px; color: #c0392b; margin-top: 4px; }
.dy-right { display: flex; gap: 8px; flex: none; }

.tasks { padding: 16px 18px; }
.task-date { font-size: 11px; font-weight: 500; color: var(--dya-muted); margin-left: 6px; }
.task-actions { display: flex; gap: 8px; }
.task-list { display: grid; grid-template-columns: repeat(auto-fit, minmax(240px, 1fr)); gap: 12px; margin-top: 12px; }
.task-item { border: 1px solid var(--dya-line, #e8ebf1); border-radius: 10px; padding: 10px 12px; }
.task-top { display: flex; align-items: baseline; gap: 8px; margin-bottom: 8px; }
.task-name { font-size: 13px; font-weight: 600; color: var(--dya-ink); }
.task-count { margin-left: auto; font-size: 15px; font-weight: 600; color: var(--dya-accent); font-variant-numeric: tabular-nums; }
.task-target { font-size: 11px; font-weight: 400; color: var(--dya-muted); }
.task-meta { font-size: 11px; color: var(--dya-muted); margin-top: 6px; }

@media (max-width: 900px) {
  .douyin { flex-direction: column; align-items: stretch; }
  .dy-right { justify-content: flex-end; }
  .head { flex-direction: column; align-items: flex-start; gap: 10px; }
  .head-right { flex-wrap: wrap; }
}

.grid { display: grid; grid-template-columns: minmax(0, 1.45fr) minmax(340px, 1fr); gap: 14px; align-items: stretch; }
.grid > .panel { display: flex; flex-direction: column; }
/* 操作栏撑到与左侧同高，内容垂直居中，避免右下角空一大块 */
.actions-body { flex: 1; display: flex; flex-direction: column; justify-content: center; gap: 12px; }
@media (max-width: 1080px) {
  .grid { grid-template-columns: minmax(0, 1fr); }
}
/* 全局 .dya-card + .dya-card 有 16px 上边距，会把右栏压低，这里清掉 */
.grid .dya-card + .dya-card { margin-top: 0; }
.panel { padding: 16px 18px; display: flex; flex-direction: column; gap: 12px; }
.panel-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; }
.card-head { display: flex; align-items: center; justify-content: space-between; }

.status-pill {
  display: inline-flex; align-items: center; gap: 6px; flex: none;
  font-size: 11px; padding: 4px 10px; border-radius: 999px;
  background: rgba(160, 168, 180, .16); color: #6b7480;
}
.status-pill.on { background: rgba(34, 176, 125, .12); color: #1c8f66; }
.pill-dot { width: 6px; height: 6px; border-radius: 50%; background: currentColor; display: inline-block; }
.status-pill.on .pill-dot { animation: pulse 1.4s infinite; }
@keyframes pulse { 0%, 100% { opacity: 1; } 50% { opacity: .35; } }

.screen {
  background: #0b0e13; border-radius: 12px; overflow: hidden; aspect-ratio: 16 / 9;
  display: flex; align-items: center; justify-content: center; position: relative;
  box-shadow: inset 0 0 0 1px rgba(255, 255, 255, .04);
}
.screen img { width: 100%; height: 100%; object-fit: contain; }
.empty { color: #7d8794; font-size: 12px; line-height: 1.8; text-align: center; padding: 0 24px; }

.stat-grid { display: grid; grid-template-columns: repeat(5, minmax(0, 1fr)); gap: 8px; }
.stat-cell {
  display: flex; flex-direction: column; gap: 2px; padding: 9px 11px;
  border: 1px solid var(--dya-line); border-radius: 10px; background: #fbfaf8;
}
.stat-cell.main { background: var(--dya-accent-soft); border-color: rgba(43, 69, 217, .16); }
.stat-num { font-size: 17px; font-weight: 600; line-height: 1.25; color: var(--dya-ink); font-variant-numeric: tabular-nums; }
.stat-cell.main .stat-num { color: var(--dya-accent); }
.stat-label { font-size: 11px; color: var(--dya-muted); white-space: nowrap; }
.url { font-size: 11px; color: var(--dya-muted); word-break: break-all; }

/* 操作栏 */
.primary-block { display: flex; flex-direction: column; gap: 8px; }
.big { width: 100%; height: 44px; font-size: 15px; font-weight: 600; margin-left: 0; }
.wide { width: 100%; margin-left: 0; }
.tip {
  display: flex; align-items: flex-start; gap: 7px;
  font-size: 11px; line-height: 1.7; color: var(--dya-muted);
  background: #fbfaf8; border: 1px solid var(--dya-line); border-radius: 10px; padding: 8px 10px;
}
.tip-dot { width: 5px; height: 5px; border-radius: 50%; background: var(--dya-accent); flex: none; margin-top: 6px; }

.action-group { display: flex; flex-direction: column; gap: 8px; padding-top: 12px; border-top: 1px dashed var(--dya-line); }
.group-label {
  display: flex; align-items: center; justify-content: space-between; gap: 8px;
  font-size: 12px; font-weight: 600; color: var(--dya-ink);
}
.group-label .unit { font-weight: 400; }
.btn-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; }
.btn-grid :deep(.el-button) { width: 100%; margin-left: 0; }
.search-row { display: flex; gap: 8px; }
.search-row :deep(.el-input) { flex: 1; }
.search-row :deep(.el-button) { margin-left: 0; }

.unit { font-size: 12px; color: var(--dya-muted); }
.kw-lib { border: 1px dashed #e6ded2; border-radius: 10px; padding: 10px 12px; }
.kw-head { display: flex; align-items: center; gap: 10px; margin-bottom: 8px; }
.kw-head .label { font-size: 12px; font-weight: 600; color: var(--dya-ink); }
.kw-head :deep(.el-button) { margin-left: auto; }
.kw-chips { display: flex; flex-wrap: wrap; gap: 8px; }
.kw-chip {
  border: 1px solid #e3d9c9; background: #fbf8f2; color: var(--dya-ink);
  font-size: 12px; padding: 5px 11px; border-radius: 999px; cursor: pointer;
  transition: all .15s ease; font-family: inherit;
}
.kw-chip:hover:not(:disabled) { border-color: #d2a24c; background: #fdf3df; color: #8a5a12; }
.kw-chip:disabled { opacity: .5; cursor: not-allowed; }
/* 出货量四色：绿 ≥50 / 蓝 20-49 / 黄 5-19 / 红 <5 */
.kw-chip.lv-green { border-color: rgba(34,176,125,.55); background: rgba(34,176,125,.12); color: #1c8f66; }
.kw-chip.lv-blue { border-color: rgba(43,69,217,.45); background: rgba(43,69,217,.10); color: #2b45d9; }
.kw-chip.lv-yellow { border-color: rgba(210,162,76,.55); background: rgba(245,199,106,.20); color: #8a5a12; }
.kw-chip.lv-red { border-color: rgba(220,80,80,.45); background: rgba(220,80,80,.10); color: #c0392b; }
.hint { font-size: 11px; color: var(--dya-muted); line-height: 1.7; margin: 2px 0; }

/* 采集告警横幅 */
.alert-bar {
  background: rgba(220, 80, 80, .07);
  border: 1px solid rgba(220, 80, 80, .3);
  border-radius: 10px;
  padding: 10px 14px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.alert-item { display: flex; gap: 10px; font-size: 12px; color: #c0392b; align-items: baseline; }
.alert-title { font-weight: 600; flex: none; }
.alert-msg { line-height: 1.6; flex: 1; }
.alert-close {
  flex: none;
  border: none;
  background: transparent;
  color: #c0392b;
  font-size: 16px;
  line-height: 1;
  cursor: pointer;
  padding: 0 2px;
  opacity: .65;
}
.alert-close:hover { opacity: 1; }

/* 定时采集：顶部总开关 + 宽松配置 */
.schedule-card { padding: 16px 18px; }
.sched-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.sched-head-right { display: flex; align-items: center; gap: 12px; }
.sched-body { display: flex; flex-wrap: wrap; align-items: center; gap: 16px 28px; margin-top: 16px; overflow: hidden; }
/* 展开/收起过渡：放慢一些，高度、透明度、位移一起动 */
.sched-expand-enter-active,
.sched-expand-leave-active {
  transition: opacity .32s ease, transform .32s ease, max-height .4s ease, margin-top .4s ease;
  max-height: 320px;
}
.sched-expand-enter-from,
.sched-expand-leave-to {
  opacity: 0;
  transform: translateY(-8px);
  max-height: 0;
  margin-top: 0;
}
.sched-field { display: flex; align-items: center; gap: 8px; }
.sched-label { font-size: 12px; color: var(--dya-muted); flex: none; }
.sched-actions { margin-left: auto; display: flex; align-items: center; gap: 8px; }
.sched-days { display: flex; flex-wrap: wrap; gap: 4px; }
.sched-days :deep(.el-checkbox-button__inner) { padding: 4px 9px; }

.launch { padding: 10px 12px; border-radius: 10px; background: rgba(43, 76, 255, .05); }
.launch-title { font-size: 11px; color: var(--dya-muted); margin-bottom: 6px; }
.cmd { display: block; font-size: 10.5px; color: #2b4cff; word-break: break-all; line-height: 1.7; margin-bottom: 6px; }

.log { display: flex; flex-direction: column; gap: 4px; max-height: 220px; overflow: auto; }
.log-line { display: flex; gap: 10px; font-size: 12px; color: var(--dya-ink); }
.log-line.bad { color: #c0392b; }
.log-time { color: var(--dya-muted); flex: none; font-variant-numeric: tabular-nums; }
.log-empty { font-size: 12px; color: var(--dya-muted); padding: 8px 0 2px; }
.no-terminal { padding: 10px 14px; border-radius: 10px; background: #fff7e6; border: 1px solid #f2d8a7; color: #8a5a00; font-size: 12.5px; line-height: 1.6; }
</style>
