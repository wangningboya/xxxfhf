<template>
  <div class="page-card">
    <div class="toolbar">
      <span class="muted">
        这里是全部券的流水，不分模板。要某张券的效果统计（发了多少、用了多少、让利多少）
        请进「优惠券」页的核销明细
      </span>
      <div class="toolbar-right">
        <el-select
          v-model="couponId"
          placeholder="全部券"
          clearable
          filterable
          style="width: 200px"
          @change="reload"
        >
          <el-option v-for="item in coupons" :key="item.id" :label="item.name" :value="item.id" />
        </el-select>
        <el-select v-model="status" placeholder="状态" clearable style="width: 120px" @change="reload">
          <el-option label="未使用" value="UNUSED" />
          <el-option label="使用中" value="LOCKED" />
          <el-option label="已使用" value="USED" />
          <el-option label="已过期" value="EXPIRED" />
          <el-option label="已撤回" value="REVOKED" />
        </el-select>
        <el-date-picker
          v-model="range"
          type="daterange"
          value-format="YYYY-MM-DD"
          start-placeholder="领取开始"
          end-placeholder="领取结束"
          style="width: 260px"
          @change="reload"
        />
        <el-button @click="reload">查询</el-button>
        <el-button v-if="auth.has('prep.export')" :disabled="!couponId" @click="exportRecords">
          导出
        </el-button>
      </div>
    </div>

    <div v-if="!couponId" class="hint-block">
      导出是按券导出的（一张券一份核销明细），先在上面选中一张券才会亮。这样文件里
      的让利额才有分母，单独一行行流水商家人工拼不出来
    </div>

    <el-table v-loading="loading" :data="rows" border size="small" style="width: 100%">
      <el-table-column label="券" min-width="150">
        <template #default="{ row }">
          <div class="break">{{ row.couponName }}</div>
        </template>
      </el-table-column>
      <el-table-column label="归属用户" min-width="150">
        <template #default="{ row }">
          <div>{{ row.nickName || '未填昵称' }}</div>
          <div class="muted">{{ row.phone || '无手机号' }}</div>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="130" align="center">
        <template #default="{ row }">
          <el-tag :type="statusTag(row.status)" size="small">{{ row.statusLabel }}</el-tag>
          <div v-if="row.revokeReason" class="muted">原因：{{ row.revokeReason }}</div>
        </template>
      </el-table-column>
      <el-table-column label="领取时间" width="150">
        <template #default="{ row }">{{ timeText(row.receivedAt) }}</template>
      </el-table-column>
      <el-table-column label="到期 / 使用" width="170">
        <template #default="{ row }">
          <div v-if="row.usedAt">使用于 {{ timeText(row.usedAt) }}</div>
          <div v-else>到期 {{ dateText(row.expireAt) }}</div>
          <div v-if="row.orderNo" class="muted">{{ row.orderNo }}</div>
        </template>
      </el-table-column>
      <el-table-column label="发放" min-width="150">
        <template #default="{ row }">
          <div>{{ row.operatorName || (row.operatorId ? '未知操作人' : '系统') }}</div>
          <div class="muted">{{ row.batchNo || '无批次号' }}</div>
        </template>
      </el-table-column>
      <el-table-column label="退回" width="70" align="center">
        <template #default="{ row }">{{ row.releasedCount || 0 }}</template>
      </el-table-column>
    </el-table>

    <div class="pager">
      <el-pagination
        v-model:current-page="page"
        :page-size="pageSize"
        :total="total"
        layout="total, prev, pager, next"
        @current-change="load"
      />
    </div>
  </div>
</template>

<script setup>
import { onMounted, ref } from 'vue';
import { ElMessage } from 'element-plus';
import http from '../../api';
import { useAuthStore } from '../../stores/auth';

const auth = useAuthStore();

const rows = ref([]);
const loading = ref(false);
const coupons = ref([]);
const couponId = ref(null);
const status = ref('');
const range = ref([]);
const page = ref(1);
const pageSize = 20;
const total = ref(0);

/** 券下拉：一次取 200 张（这个店不会有更多），够用且不必做分页搜索 */
function loadCoupons() {
  http
    .get('/admin/coupon', { params: { page: 1, pageSize: 200 } })
    .then((result) => {
      coupons.value = (result && result.list) || [];
    })
    .catch(() => {});
}

function params(withPaging) {
  const result = {
    couponId: couponId.value || undefined,
    status: status.value || undefined,
  };
  if (range.value && range.value.length === 2) {
    result.startDate = range.value[0];
    result.endDate = range.value[1];
  }
  if (withPaging) {
    result.page = page.value;
    result.pageSize = pageSize;
  }
  return result;
}

function load() {
  loading.value = true;
  http
    .get('/admin/coupon/records', { params: params(true) })
    .then((result) => {
      rows.value = (result && result.list) || [];
      total.value = (result && result.total) || 0;
    })
    .catch(() => {})
    .finally(() => {
      loading.value = false;
    });
}

function reload() {
  page.value = 1;
  load();
}

function statusTag(value) {
  // 与服务端同一套大写枚举；比较前统一转一次，避免哪天两边写法又岔开（岔开不报错、只是标签全灰）
  const state = value == null ? '' : String(value).toUpperCase();
  if (state === 'USED') {
    return 'success';
  }
  if (state === 'LOCKED') {
    return 'warning';
  }
  if (state === 'EXPIRED' || state === 'REVOKED') {
    return 'info';
  }
  return '';
}

function exportRecords() {
  if (!couponId.value) {
    ElMessage.warning('先选中一张券再导出');
    return;
  }
  http
    .get('/admin/coupon/records/export', { params: params(false), responseType: 'blob' })
    .then((response) => {
      const blob = new Blob([response.data], {
        type: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
      });
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = '券核销明细.xlsx';
      a.click();
      URL.revokeObjectURL(url);
    })
    .catch(() => {});
}

function timeText(value) {
  return value ? String(value).replace('T', ' ').slice(0, 16) : '—';
}

function dateText(value) {
  return value ? String(value).slice(0, 10) : '—';
}

onMounted(() => {
  loadCoupons();
  load();
});
</script>

<style scoped>
.muted {
  color: #909399;
  font-size: 12px;
  word-break: break-all;
}

.break {
  word-break: break-all;
}

.hint-block {
  margin-bottom: 12px;
  padding: 10px 12px;
  background: #fdf6ec;
  color: #b88230;
  font-size: 12px;
  line-height: 1.7;
  border-radius: 4px;
}

.pager {
  margin-top: 12px;
  display: flex;
  justify-content: flex-end;
}
</style>
