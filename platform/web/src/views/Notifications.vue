<script setup>
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api, getToken, getUser } from '../api'

const list = ref([])
const loading = ref(false)
const role = getUser().role || ''
const form = ref({ kind: 'daily', title: '', body: '', targetUserId: null })
const selectedIds = ref([])
let controller = new AbortController()
let retryTimer = null
let unmounted = false

const unread = () => list.value.filter((n) => !n.read_flag).length

function onSelectionChange(rows) {
  selectedIds.value = rows.map((r) => r.id)
}

async function load() {
  loading.value = true
  try {
    const r = await api.notifications()
    list.value = r.data || []
    selectedIds.value = []
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    loading.value = false
  }
}

async function markRead(row) {
  try {
    await api.readNotification(row.id)
    row.read_flag = 1
  } catch (e) {
    ElMessage.error(e.message)
  }
}

async function markAllRead() {
  try {
    await api.readAllNotifications()
    ElMessage.success('已全部标为已读')
    await load()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

async function markSelectedRead() {
  const ids = selectedIds.value
  if (!ids.length) return
  try {
    await api.readNotifications(ids)
    ElMessage.success('已标为已读 ' + ids.length + ' 条')
    await load()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

async function confirmDelete(text) {
  try {
    await ElMessageBox.confirm(text, '删除通知', {
      type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消'
    })
    return true
  } catch (e) {
    return false
  }
}

async function removeOne(row) {
  if (!(await confirmDelete('删除这条通知？只对你自己隐藏，别人不受影响。'))) return
  try {
    await api.deleteNotification(row.id)
    ElMessage.success('已删除')
    await load()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

/* 告警处置状态：PENDING / PROCESSING / RECOVERED / CLOSED */
const STATUS_LABELS = { PENDING: '待处理', PROCESSING: '处理中', RECOVERED: '已恢复', CLOSED: '已关闭' }
const STATUS_TYPES = { PENDING: 'danger', PROCESSING: 'warning', RECOVERED: 'success', CLOSED: 'info' }
function severityType(s) {
  if (s === 'P0') return 'danger'
  if (s === 'P1') return 'warning'
  if (s === 'P2') return 'primary'
  return 'info'
}
async function setStatus(row, status) {
  try {
    await api.notificationStatus(row.id, status, '')
    ElMessage.success('已标记为' + (STATUS_LABELS[status] || status))
    await load()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

async function removeSelected() {
  const ids = selectedIds.value
  if (!ids.length) return
  if (!(await confirmDelete(`删除选中的 ${ids.length} 条通知？只对你自己隐藏，别人不受影响。`))) return
  try {
    await api.deleteNotifications(ids)
    ElMessage.success('已删除 ' + ids.length + ' 条')
    await load()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

async function removeAll() {
  if (!(await confirmDelete('删除全部通知？只对你自己隐藏，别人不受影响。'))) return
  try {
    await api.deleteAllNotifications()
    ElMessage.success('已清空')
    await load()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

async function send() {
  if (!form.value.title) {
    ElMessage.warning('请填写标题')
    return
  }
  try {
    await api.sendNotification({
      kind: form.value.kind, title: form.value.title, body: form.value.body,
      targetUserId: form.value.targetUserId || null
    })
    ElMessage.success('已发送')
    form.value.title = ''
    form.value.body = ''
    await load()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

async function startStream() {
  try {
    controller = new AbortController()
    const res = await fetch('/api/v1/events', {
      headers: { Authorization: 'Bearer ' + getToken() },
      signal: controller.signal
    })
    // 令牌失效不重连，交给 api 层的登录续期流程
    if (res.status === 401) return
    if (!res.ok || !res.body) throw new Error('HTTP ' + res.status)
    const reader = res.body.getReader()
    const decoder = new TextDecoder()
    let buf = ''
    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      buf += decoder.decode(value, { stream: true })
      // 按事件边界切分，最后一个残片留到下一轮
      const events = buf.split('\n\n')
      buf = events.pop() || ''
      for (const evt of events) {
        if (evt.indexOf('data:') >= 0) load()
      }
    }
  } catch (e) {
    /* 断线由 finally 里的退避重连接手 */
  } finally {
    if (!unmounted) {
      if (retryTimer) clearTimeout(retryTimer)
      retryTimer = setTimeout(startStream, 5000)
    }
  }
}

onMounted(() => {
  load()
  startStream()
})
onBeforeUnmount(() => {
  unmounted = true
  if (retryTimer) clearTimeout(retryTimer)
  controller.abort()
})
</script>

<template>
  <div v-loading="loading">
    <div v-if="role === 'admin'" class="dya-card send-card">
      <div class="card-head">
        <div>
          <div class="card-eyebrow">BROADCAST</div>
          <div class="card-title">发送通知</div>
        </div>
      </div>
      <el-form inline>
        <el-form-item label="类型">
          <el-select v-model="form.kind" style="width: 100px">
            <el-option label="日常" value="daily" />
            <el-option label="告警" value="alert" />
            <el-option label="发版" value="release" />
          </el-select>
        </el-form-item>
        <el-form-item label="标题">
          <el-input v-model="form.title" style="width: 220px" maxlength="128" />
        </el-form-item>
        <el-form-item label="正文">
          <el-input v-model="form.body" style="width: 300px" />
        </el-form-item>
        <el-form-item label="用户ID">
          <el-input v-model="form.targetUserId" style="width: 90px" placeholder="留空=全员" />
        </el-form-item>
        <el-button type="primary" @click="send">发送</el-button>
      </el-form>
    </div>

    <div class="dya-card">
      <div class="card-head">
        <div>
          <div class="card-eyebrow">NOTIFICATIONS</div>
          <div class="card-title">通知中心</div>
        </div>
        <div class="card-actions">
          <span class="count-chip">未读 {{ unread() }}</span>
          <span v-if="selectedIds.length" class="count-chip">已选 {{ selectedIds.length }} 条</span>
          <el-button :disabled="!unread()" @click="markAllRead">全部已读</el-button>
          <el-button :disabled="!selectedIds.length" @click="markSelectedRead">批量已读</el-button>
          <el-button type="danger" plain :disabled="!selectedIds.length" @click="removeSelected">批量删除</el-button>
          <el-button type="danger" plain :disabled="!list.length" @click="removeAll">全部删除</el-button>
          <el-button @click="load">刷新</el-button>
        </div>
      </div>
      <el-table :data="list" size="small" class="dya-table" @selection-change="onSelectionChange">
        <el-table-column type="selection" width="44" />
        <el-table-column prop="id" label="ID" width="70" />
        <el-table-column prop="kind" label="类型" width="90" />
        <el-table-column label="等级" width="70">
          <template #default="{ row }">
            <el-tag v-if="row.severity" size="small" :type="severityType(row.severity)" effect="dark">{{ row.severity }}</el-tag>
            <span v-else>—</span>
          </template>
        </el-table-column>
        <el-table-column label="处置" width="86">
          <template #default="{ row }">
            <el-tag v-if="row.kind === 'alert'" size="small" :type="STATUS_TYPES[row.status] || 'info'" effect="light">
              {{ STATUS_LABELS[row.status] || row.status || '—' }}
            </el-tag>
            <span v-else>—</span>
          </template>
        </el-table-column>
        <el-table-column prop="title" label="标题" width="230" />
        <el-table-column label="次数" width="64">
          <template #default="{ row }">{{ row.occurrences || 1 }}</template>
        </el-table-column>
        <el-table-column prop="body" label="正文" />
        <el-table-column prop="created_at" label="时间" width="190" />
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag :type="row.read_flag ? 'info' : 'warning'" effect="light" round>
              {{ row.read_flag ? '已读' : '未读' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="210">
          <template #default="{ row }">
            <el-button link type="primary" :disabled="!!row.read_flag" @click="markRead(row)">标为已读</el-button>
            <el-dropdown v-if="row.kind === 'alert'" style="margin: 0 6px" @command="(c) => setStatus(row, c)">
              <el-button link type="warning">处置</el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item command="PROCESSING">处理中</el-dropdown-item>
                  <el-dropdown-item command="RECOVERED">已恢复</el-dropdown-item>
                  <el-dropdown-item command="CLOSED">已关闭</el-dropdown-item>
                  <el-dropdown-item command="PENDING">退回待处理</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
            <el-button link type="danger" @click="removeOne(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>
  </div>
</template>

<style scoped>
.send-card { margin-bottom: 16px; }
</style>
