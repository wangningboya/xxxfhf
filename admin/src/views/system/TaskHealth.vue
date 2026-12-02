<template>
  <div class="page-card">
    <!-- 总状态：工作台只用一句话，这里的区别是「能点进去看是哪一条」 -->
    <div class="health-bar" :class="'health-' + (view.overall || 'ok')">
      <span class="dot" />
      <span class="health-text">{{ view.message || '正在读取任务状态…' }}</span>
      <span v-if="view.abnormalCount > 0" class="health-extra">
        异常 {{ view.abnormalCount }} 个{{ view.warnCount ? `，需留意 ${view.warnCount} 个` : '' }}
      </span>
      <el-button link :loading="loading" @click="load">刷新</el-button>
    </div>

    <el-table v-loading="loading" :data="view.tasks || []" border size="small" class="task-table">
      <el-table-column label="任务" min-width="200">
        <template #default="{ row }">
          <div class="task-label">{{ row.label }}</div>
          <div class="muted task-code">{{ row.code }}</div>
        </template>
      </el-table-column>
      <el-table-column label="级别" width="72" align="center">
        <template #default="{ row }">
          <el-tag size="small" :type="levelType(row.level)" effect="plain">{{ row.level }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="122">
        <template #default="{ row }">
          <el-tag size="small" :type="statusType(row.status)">{{ row.statusLabel }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="最近执行" width="150">
        <template #default="{ row }">{{ time(row.lastRunAt) }}</template>
      </el-table-column>
      <el-table-column label="耗时" width="86" align="right">
        <template #default="{ row }">{{ row.lastRunAt ? row.durationMs + ' ms' : '—' }}</template>
      </el-table-column>
      <el-table-column label="本次影响" width="104" align="right">
        <template #default="{ row }">
          {{ row.lastRunAt ? row.affectedRows + ' ' + row.affectedUnit : '—' }}
        </template>
      </el-table-column>
      <el-table-column label="连续失败" width="86" align="center">
        <template #default="{ row }">
          <span :class="{ 'streak-bad': row.failStreak > 0 }">{{ row.failStreak || '—' }}</span>
        </template>
      </el-table-column>
      <el-table-column label="下次预计" width="150">
        <template #default="{ row }">{{ time(row.nextExpectAt) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="140" fixed="right">
        <template #default="{ row }">
          <el-button type="primary" link @click="openHistory(row)">历史</el-button>
          <el-button type="danger" link :disabled="row.status === 'disabled'" @click="run(row)">
            立即执行
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <div class="muted foot-tip">
      超期判定：距「上次成功执行」已过下一次该跑的时间 + 宽限（高频任务 1 个周期、日任务 30 分钟），
      且那个时间点上没跑过（或跑过之后再无任何执行）。一直在跑只是一直失败的会显示「连续失败」——
      那不是调度停了，别去查调度。
      一条记录都没有时显示「等待首次执行」，不判异常——新部署第一天不该满屏红。
    </div>

    <el-drawer v-model="drawer" :title="`执行记录 · ${current.label || ''}`" size="720px">
      <el-table v-loading="historyLoading" :data="runs" size="small" border>
        <el-table-column label="开始时间" width="150">
          <template #default="{ row }">{{ time(row.startedAt) }}</template>
        </el-table-column>
        <el-table-column label="触发" width="112">
          <template #default="{ row }">
            <span :class="{ 'manual-tag': row.triggerType === 'manual' }">{{ row.operator }}</span>
          </template>
        </el-table-column>
        <el-table-column label="结果" width="80">
          <template #default="{ row }">
            <el-tag size="small" :type="row.result === 'success' ? 'success' : 'danger'">
              {{ row.result === 'success' ? '成功' : '失败' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="耗时" width="86" align="right">
          <template #default="{ row }">{{ row.durationMs }} ms</template>
        </el-table-column>
        <el-table-column label="影响" width="96" align="right">
          <template #default="{ row }">{{ row.affectedRows }} {{ row.affectedUnit }}</template>
        </el-table-column>
        <el-table-column label="失败原因" min-width="200">
          <template #default="{ row }">
            <span class="error-text">{{ row.errorMsg || '—' }}</span>
          </template>
        </el-table-column>
      </el-table>
      <div class="muted foot-tip">
        执行记录保留：成功 30 天、失败 180 天。失败留得更久，是因为排查「上周三那笔账为什么不对」时它才是线索。
      </div>
    </el-drawer>
  </div>
</template>

<script setup>
import { onMounted, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import http from '../../api';

const view = ref({});
const loading = ref(false);

const drawer = ref(false);
const historyLoading = ref(false);
const runs = ref([]);
const current = ref({});

function load() {
  loading.value = true;
  http
    .get('/admin/task/health')
    .then((data) => {
      view.value = data || {};
    })
    .catch(() => {})
    .finally(() => {
      loading.value = false;
    });
}

function openHistory(row) {
  current.value = row;
  drawer.value = true;
  historyLoading.value = true;
  runs.value = [];
  http
    .get('/admin/task/runs', { params: { code: row.code, limit: 50 } })
    .then((data) => {
      runs.value = data || [];
    })
    .catch(() => {})
    .finally(() => {
      historyLoading.value = false;
    });
}

/**
 * 手动执行：先讲清后果，再动手。
 *
 * 这些任务都是扫描型（重复执行安全），但「关单 / 补结账」会立刻改数据，
 * 用户点之前必须知道自己在做什么 —— 提示文案由后端 manualHint 提供，
 * 不在页面上重写一遍（两处措辞迟早只改一边）。
 */
function run(row) {
  ElMessageBox.confirm(
    `${row.manualHint}\n\n执行结果会记进执行记录，可在「历史」里查看。`,
    `手动执行「${row.label}」`,
    {
      confirmButtonText: '执行',
      cancelButtonText: '取消',
      // P0（关单 / 补结账）用 error 级：它一天只跑一次，手动补跑说明已经出事了
      type: row.level === 'P0' ? 'error' : 'warning',
    }
  )
    .then(() => {
      http
        .post(`/admin/task/${row.code}/run`)
        .then((result) => {
          if (result && result.result === 'success') {
            ElMessage.success(
              `执行完成：影响 ${result.affectedRows} ${row.affectedUnit}，耗时 ${result.durationMs} ms`
            );
          } else {
            ElMessage.error(`执行失败：${(result && result.errorMsg) || '未知原因'}`);
          }
          load();
        })
        .catch(() => {});
    })
    .catch(() => {});
}

function time(value) {
  if (!value) {
    return '—';
  }
  return String(value).replace('T', ' ').slice(0, 19);
}

function levelType(level) {
  if (level === 'P0') {
    return 'danger';
  }
  return level === 'P1' ? 'warning' : 'info';
}

function statusType(status) {
  switch (status) {
    case 'ok':
      return 'success';
    case 'warn':
      return 'warning';
    case 'fail':
    case 'overdue':
      return 'danger';
    default:
      return 'info';
  }
}

onMounted(load);
</script>

<style scoped>
.health-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 14px;
  margin-bottom: 14px;
  border-radius: 6px;
  background: #f6ffed;
  border: 1px solid #b7eb8f;
}

.health-bar .dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: #52c41a;
  flex: none;
}

.health-text {
  font-weight: 600;
}

.health-extra {
  color: #8c8c8c;
  font-size: 12px;
}

.health-bar .el-button {
  margin-left: auto;
}

.health-warn {
  background: #fffbe6;
  border-color: #ffe58f;
}

.health-warn .dot {
  background: #faad14;
}

.health-fail {
  background: #fff1f0;
  border-color: #ffa39e;
}

.health-fail .dot {
  background: #f5222d;
}

.task-table {
  margin-bottom: 12px;
}

.task-label {
  font-weight: 500;
}

.task-code {
  font-size: 11px;
  font-family: Consolas, Monaco, monospace;
}

.streak-bad {
  color: #c45656;
  font-weight: 600;
}

.manual-tag {
  color: #c45656;
}

.error-text {
  color: #c45656;
  word-break: break-all;
}

.foot-tip {
  margin-top: 8px;
  line-height: 1.7;
  font-size: 12px;
}
</style>
