<script setup>
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api, getUser } from '../api'

const today = () => new Date().toLocaleDateString('en-CA', { timeZone: 'Asia/Shanghai' })
const isAdmin = String(getUser().role || '').toLowerCase() === 'admin'
/* 排班修改权限：只有白名单账号（向锦灏 INTERN01 / XJH2 INTERN01XJH2）可改，其他人只读 */
const canEdit = ref(false)
const canCreateAccount = computed(() => isAdmin || canEdit.value)

async function loadPermission() {
  try {
    const r = await api.schedulePermission()
    canEdit.value = !!(r.data && r.data.canEdit)
  } catch (e) {
    canEdit.value = false
  }
}

const weekdayNames = ['周日', '周一', '周二', '周三', '周四', '周五', '周六']
const weekdayOptions = [
  { label: '周一', value: 1 }, { label: '周二', value: 2 }, { label: '周三', value: 3 },
  { label: '周四', value: 4 }, { label: '周五', value: 5 }, { label: '周六', value: 6 },
  { label: '周日', value: 7 }
]
const roleOptions = [
  { label: '采集员 collector', value: 'collector' },
  { label: '管理员 admin', value: 'admin' },
  { label: '上传员 uploader', value: 'uploader' },
  { label: '审核员 reviewer', value: 'reviewer' }
]

/* ============ 按天排班（手动优先，未设置按周规则+节假日自动推导） ============ */
const date = ref(today())
const rows = ref([])
const loading = ref(false)
const saving = ref(false)

const weekdayLabel = computed(() => {
  if (!date.value) return ''
  const d = new Date(date.value + 'T00:00:00')
  return isNaN(d.getTime()) ? '' : weekdayNames[d.getDay()]
})

function goToday() {
  if (date.value === today()) load()
  else date.value = today()
}

function markDirty(row) {
  row._dirty = true
}

function sourceText(row) {
  if (row._dirty) return '待保存'
  if (row.source === 'manual') return '手动'
  if (row.source === 'auto') return '自动 · ' + (row.auto_reason || '周规则')
  return '未排班'
}

function sourceType(row) {
  if (row._dirty) return 'warning'
  if (row.source === 'manual') return 'success'
  if (row.source === 'auto') return 'info'
  return 'warning'
}

async function load() {
  loading.value = true
  try {
    const r = await api.schedules(date.value)
    rows.value = (r.data || []).map((x) => ({ ...x, note: x.note || '', _dirty: false }))
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    loading.value = false
  }
}

async function saveAll() {
  const todo = rows.value.filter((r) => r._dirty)
  if (!todo.length) {
    ElMessage.warning('没有改动需要保存')
    return
  }
  saving.value = true
  try {
    for (const r of todo) {
      await api.saveSchedule({
        date: date.value, accountCode: r.account_code, status: r.status || null, note: r.note
      })
    }
    ElMessage.success('已保存 ' + todo.length + ' 条手动排班')
    await load()
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    saving.value = false
  }
}

async function restoreAuto(row) {
  try {
    await ElMessageBox.confirm(
      `清除 ${row.account_code} 在 ${date.value} 的手动排班，恢复按周规则/节假日自动推导？`,
      '恢复自动', { type: 'warning', confirmButtonText: '恢复自动', cancelButtonText: '取消' })
  } catch (e) {
    return
  }
  try {
    await api.deleteSchedule(date.value, row.account_code)
    ElMessage.success('已恢复自动')
    await load()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

/* ============ 每周固定上班日 ============ */
const weekly = ref([])
const weeklySaving = ref(false)
const weeklyDialog = reactive({ visible: false, mode: 'add', accountCode: '', days: [] })

const configured = computed(() => weekly.value.filter((w) => w.weekdays && String(w.weekdays).trim()))
const candidates = computed(() => weekly.value.filter((w) => !w.weekdays || !String(w.weekdays).trim()))
const dialogAccounts = computed(() =>
  weeklyDialog.mode === 'edit' ? weekly.value : candidates.value)

function daysOf(weekdays) {
  return String(weekdays || '').split(',')
    .map((x) => Number(x.trim()))
    .filter((n) => n >= 1 && n <= 7)
}

function dayLabel(d) {
  return (weekdayOptions.find((o) => o.value === d) || {}).label || d
}

async function loadWeekly() {
  try {
    const r = await api.scheduleWeekly()
    weekly.value = r.data || []
  } catch (e) {
    ElMessage.error(e.message)
  }
}

function openAddWeekly() {
  if (!candidates.value.length) {
    ElMessage.info('所有启用账号都已配置每周上班日，可直接编辑现有规则')
    return
  }
  Object.assign(weeklyDialog, {
    visible: true, mode: 'add', accountCode: candidates.value[0].account_code, days: [1, 2, 3, 4, 5]
  })
}

function openEditWeekly(row) {
  Object.assign(weeklyDialog, {
    visible: true, mode: 'edit', accountCode: row.account_code, days: daysOf(row.weekdays)
  })
}

async function saveWeekly() {
  if (!weeklyDialog.accountCode) {
    ElMessage.warning('请选择账号')
    return
  }
  if (!weeklyDialog.days.length) {
    ElMessage.warning('至少选择一天上班')
    return
  }
  weeklySaving.value = true
  try {
    await api.saveScheduleWeekly({ accountCode: weeklyDialog.accountCode, weekdays: weeklyDialog.days })
    ElMessage.success('周排班已保存')
    weeklyDialog.visible = false
    await Promise.all([loadWeekly(), load()])
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    weeklySaving.value = false
  }
}

async function removeWeekly(row) {
  try {
    await ElMessageBox.confirm(
      `移除 ${row.account_code} 的每周上班日规则？移除后未手动设置的日期会变成未排班。`,
      '移除周排班', { type: 'warning', confirmButtonText: '移除', cancelButtonText: '取消' })
  } catch (e) {
    return
  }
  try {
    await api.deleteScheduleWeekly(row.account_code)
    ElMessage.success('已移除')
    await Promise.all([loadWeekly(), load()])
  } catch (e) {
    ElMessage.error(e.message)
  }
}

/* ============ 法定节假日 / 补班日 ============ */
const calendar = ref([])
const calSaving = ref(false)
const calDialog = reactive({ visible: false, date: '', kind: 'holiday', name: '' })

async function loadCalendar() {
  try {
    const r = await api.scheduleCalendar()
    calendar.value = r.data || []
  } catch (e) {
    ElMessage.error(e.message)
  }
}

function openAddCalendar() {
  Object.assign(calDialog, { visible: true, date: date.value, kind: 'holiday', name: '' })
}

async function saveCalendar() {
  if (!calDialog.date) {
    ElMessage.warning('请选择日期')
    return
  }
  calSaving.value = true
  try {
    await api.saveScheduleCalendar({ date: calDialog.date, kind: calDialog.kind, name: calDialog.name })
    ElMessage.success('已保存')
    calDialog.visible = false
    await Promise.all([loadCalendar(), load()])
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    calSaving.value = false
  }
}

async function removeCalendar(row) {
  try {
    await ElMessageBox.confirm(
      `删除 ${row.date} 的${row.kind === 'holiday' ? '节假日' : '补班日'}设置？`,
      '删除日历', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
  } catch (e) {
    return
  }
  try {
    await api.deleteScheduleCalendar(row.date)
    ElMessage.success('已删除')
    await Promise.all([loadCalendar(), load()])
  } catch (e) {
    ElMessage.error(e.message)
  }
}

/* ============ 新建账号（管理员） ============ */
const accountDialog = reactive({
  visible: false, saving: false, code: '', name: '', password: '', role: 'collector', machineLabel: ''
})

function openCreateAccount() {
  Object.assign(accountDialog, {
    visible: true, saving: false, code: '', name: '', password: '', role: 'collector', machineLabel: ''
  })
}

async function createAccount() {
  const code = accountDialog.code.trim()
  const name = accountDialog.name.trim()
  if (!code) {
    ElMessage.warning('请填写账号编码')
    return
  }
  if (!name) {
    ElMessage.warning('请填写姓名')
    return
  }
  if (accountDialog.password.length < 6) {
    ElMessage.warning('初始密码至少 6 位')
    return
  }
  accountDialog.saving = true
  try {
    const u = await api.createUser({ code, name, role: accountDialog.role, password: accountDialog.password })
    const userId = u.data && u.data.id
    await api.createAccount({ code, userId, machineLabel: accountDialog.machineLabel.trim() })
    ElMessage.success('账号已创建，可继续点「添加账号排班」设置每周上班日')
    accountDialog.visible = false
    await Promise.all([loadWeekly(), load()])
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    accountDialog.saving = false
  }
}

watch(date, () => load())
onMounted(() => {
  loadPermission()
  load()
  loadWeekly()
  loadCalendar()
})
</script>

<template>
  <div v-loading="loading" class="schedule-page">
    <div class="dya-card">
      <div class="card-head">
        <div>
          <div class="card-eyebrow">DAILY SCHEDULE</div>
          <div class="card-title">按天排班</div>
        </div>
        <div class="card-actions">
          <el-date-picker v-model="date" type="date" value-format="YYYY-MM-DD" :clearable="false" style="width: 150px" />
          <span class="weekday-chip">{{ weekdayLabel }}</span>
          <el-button @click="goToday">今天</el-button>
          <el-button @click="load">刷新</el-button>
          <el-button v-if="canCreateAccount" @click="openCreateAccount">新建账号</el-button>
          <el-button v-if="canEdit" type="primary" :loading="saving" @click="saveAll">保存全部</el-button>
        </div>
      </div>
      <p class="hint">
        <span v-if="!canEdit" class="readonly-chip">只读：仅向锦灏（INTERN01）/ XJH2（INTERN01XJH2）可修改排班</span>
        手动设置优先；没手动设置的日期自动按「每周上班日 + 节假日/补班日」推导（来源列显示自动及原因）。
        只有改动过的行会被保存；把下拉清空再保存 = 恢复自动。
      </p>
      <el-table :data="rows" size="small" class="dya-table">
        <el-table-column prop="account_code" label="账号" width="170" />
        <el-table-column prop="name" label="姓名" width="120" />
        <el-table-column label="当天排班" width="170">
          <template #default="{ row }">
            <el-select v-model="row.status" placeholder="未排班" clearable :disabled="!canEdit"
                       style="width: 130px" @change="markDirty(row)">
              <el-option label="在岗 work" value="work" />
              <el-option label="请假 leave" value="leave" />
              <el-option label="休假 vacation" value="vacation" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="来源" width="170">
          <template #default="{ row }">
            <el-tag :type="sourceType(row)" effect="light" round size="small">{{ sourceText(row) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="备注">
          <template #default="{ row }">
            <el-input v-model="row.note" maxlength="255" placeholder="可留空" :disabled="!canEdit" @input="markDirty(row)" />
          </template>
        </el-table-column>
        <el-table-column label="操作" width="100">
          <template #default="{ row }">
            <el-button v-if="canEdit && row.source === 'manual' && !row._dirty" link type="danger" @click="restoreAuto(row)">恢复自动</el-button>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <div class="dya-card">
      <div class="card-head">
        <div>
          <div class="card-eyebrow">WEEKLY SCHEDULE</div>
          <div class="card-title">每周固定上班日</div>
        </div>
        <div class="card-actions">
          <el-button v-if="canEdit" type="primary" @click="openAddWeekly">添加账号排班</el-button>
          <el-button @click="loadWeekly">刷新</el-button>
        </div>
      </div>
      <p class="hint">
        给每个账号选定每周哪几天上班；周末自动记「休假」，法定节假日自动记「休假」，补班日自动记「在岗」。
        改完立即影响所有未手动调整的日期。
      </p>
      <el-table :data="configured" size="small" class="dya-table"
                empty-text="还没有周排班，点「添加账号排班」给账号设置每周上班日">
        <el-table-column prop="account_code" label="账号" width="170" />
        <el-table-column prop="name" label="姓名" width="120" />
        <el-table-column label="每周上班日">
          <template #default="{ row }">
            <el-tag v-for="d in daysOf(row.weekdays)" :key="d" size="small" class="day-tag" effect="light">
              {{ dayLabel(d) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="140">
          <template #default="{ row }">
            <template v-if="canEdit">
              <el-button link type="primary" @click="openEditWeekly(row)">编辑</el-button>
              <el-button link type="danger" @click="removeWeekly(row)">移除</el-button>
            </template>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <div class="dya-card">
      <div class="card-head">
        <div>
          <div class="card-eyebrow">HOLIDAYS</div>
          <div class="card-title">法定节假日 / 补班日</div>
        </div>
        <div class="card-actions">
          <el-button v-if="canEdit" type="primary" @click="openAddCalendar">添加日期</el-button>
          <el-button @click="loadCalendar">刷新</el-button>
        </div>
      </div>
      <p class="hint">
        节假日：有周排班的账号当天自动记「休假」；补班日：当天自动记「在岗」（即使落在周末）。手动按天设置优先。
      </p>
      <el-table :data="calendar" size="small" class="dya-table" empty-text="还没有节假日/补班日配置">
        <el-table-column prop="date" label="日期" width="140" />
        <el-table-column label="类型" width="130">
          <template #default="{ row }">
            <el-tag :type="row.kind === 'holiday' ? 'danger' : 'success'" effect="light" round size="small">
              {{ row.kind === 'holiday' ? '法定节假日' : '补班日' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="名称">
          <template #default="{ row }">{{ row.name || '—' }}</template>
        </el-table-column>
        <el-table-column label="操作" width="100">
          <template #default="{ row }">
            <el-button v-if="canEdit" link type="danger" @click="removeCalendar(row)">删除</el-button>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 添加 / 编辑周排班 -->
    <el-dialog v-model="weeklyDialog.visible" :title="weeklyDialog.mode === 'add' ? '添加账号排班' : '编辑周排班'" width="460px">
      <el-form label-width="90px">
        <el-form-item label="账号">
          <el-select v-model="weeklyDialog.accountCode" :disabled="weeklyDialog.mode === 'edit'" style="width: 100%">
            <el-option v-for="c in dialogAccounts" :key="c.account_code"
                       :label="c.account_code + (c.name ? ' · ' + c.name : '')" :value="c.account_code" />
          </el-select>
        </el-form-item>
        <el-form-item label="每周上班">
          <el-checkbox-group v-model="weeklyDialog.days">
            <el-checkbox v-for="o in weekdayOptions" :key="o.value" :value="o.value">{{ o.label }}</el-checkbox>
          </el-checkbox-group>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="weeklyDialog.visible = false">取消</el-button>
        <el-button type="primary" :loading="weeklySaving" @click="saveWeekly">保存</el-button>
      </template>
    </el-dialog>

    <!-- 添加节假日 / 补班日 -->
    <el-dialog v-model="calDialog.visible" title="添加节假日 / 补班日" width="440px">
      <el-form label-width="80px">
        <el-form-item label="日期">
          <el-date-picker v-model="calDialog.date" type="date" value-format="YYYY-MM-DD" :clearable="false" style="width: 100%" />
        </el-form-item>
        <el-form-item label="类型">
          <el-radio-group v-model="calDialog.kind">
            <el-radio value="holiday">法定节假日（休息）</el-radio>
            <el-radio value="workday">补班日（上班）</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="名称">
          <el-input v-model="calDialog.name" maxlength="64" placeholder="如：国庆节 / 调休补班" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="calDialog.visible = false">取消</el-button>
        <el-button type="primary" :loading="calSaving" @click="saveCalendar">保存</el-button>
      </template>
    </el-dialog>

    <!-- 新建账号（管理员） -->
    <el-dialog v-model="accountDialog.visible" title="新建账号" width="440px">
      <el-form label-width="90px">
        <el-form-item label="账号编码">
          <el-input v-model="accountDialog.code" maxlength="32" placeholder="如 INTERN01ZGD" />
        </el-form-item>
        <el-form-item label="姓名">
          <el-input v-model="accountDialog.name" maxlength="64" />
        </el-form-item>
        <el-form-item label="初始密码">
          <el-input v-model="accountDialog.password" type="password" show-password placeholder="至少 6 位" />
        </el-form-item>
        <el-form-item label="角色">
          <el-select v-model="accountDialog.role" style="width: 100%">
            <el-option v-for="r in roleOptions" :key="r.value" :label="r.label" :value="r.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="机器标识">
          <el-input v-model="accountDialog.machineLabel" maxlength="64" placeholder="可留空" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="accountDialog.visible = false">取消</el-button>
        <el-button type="primary" :loading="accountDialog.saving" @click="createAccount">创建</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.schedule-page { display: flex; flex-direction: column; gap: 14px; }
.schedule-page .dya-card + .dya-card { margin-top: 0; }
.weekday-chip { font-size: 12px; color: var(--dya-muted); }
.hint { margin: 4px 0 10px; font-size: 12px; color: var(--dya-muted); line-height: 1.6; }
.day-tag { margin-right: 4px; }
.muted { color: var(--dya-muted); }
.readonly-chip {
  display: inline-block;
  margin-right: 8px;
  padding: 1px 8px;
  border-radius: 10px;
  font-size: 11px;
  color: #b7791f;
  background: rgba(245, 199, 106, .18);
}
</style>
