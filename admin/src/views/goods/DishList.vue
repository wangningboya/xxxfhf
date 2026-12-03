<template>
  <div class="page-card">
    <div class="toolbar">
      <el-input
        v-model="keyword"
        placeholder="菜品名称"
        clearable
        style="width: 200px"
        @keyup.enter="reload"
        @clear="reload"
      />
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 130px" @change="reload">
        <el-option label="启用" value="enabled" />
        <el-option label="停用" value="disabled" />
      </el-select>
      <el-button @click="reload">查询</el-button>
      <div class="toolbar-right">
        <el-button type="primary" @click="openForm()">新增菜品</el-button>
      </div>
    </div>

    <el-table v-loading="loading" :data="rows" border size="small" style="width: 100%">
      <el-table-column prop="name" label="菜品名称" min-width="180" />
      <el-table-column label="单份成本" width="120" align="right">
        <template #default="{ row }">
          <span v-if="row.costPrice !== null && row.costPrice !== undefined">¥{{ (row.costPrice / 100).toFixed(2) }}</span>
          <el-tooltip v-else content="未录入成本：含这道菜的盒饭不显示毛利" placement="top">
            <span class="muted">未录</span>
          </el-tooltip>
        </template>
      </el-table-column>
      <el-table-column prop="sort" label="排序" width="80" align="center" />
      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="row.status === 'enabled' ? 'success' : 'info'" size="small">
            {{ row.status === 'enabled' ? '启用' : '停用' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="190" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openForm(row)">编辑</el-button>
          <el-button link type="primary" @click="toggleStatus(row)">
            {{ row.status === 'enabled' ? '停用' : '启用' }}
          </el-button>
          <el-button link type="danger" @click="onDelete(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="dialog" :title="form.id ? '编辑菜品' : '新增菜品'" width="620px">
      <el-form :model="form" label-width="88px">
        <el-form-item label="名称" required>
          <el-input v-model="form.name" maxlength="30" placeholder="如：红烧肉" />
        </el-form-item>
        <el-form-item label="单份成本">
          <el-input-number
            v-model="form.costYuan"
            :min="0"
            :max="999.99"
            :precision="2"
            :step="0.5"
            placeholder="未录入"
          />
          <div class="muted">只算原料。包装成本在「系统配置」里按每份单独设置</div>
        </el-form-item>
        <el-form-item label="排序">
          <el-input-number v-model="form.sort" :min="0" :max="9999" />
          <div class="muted">数字小的排前面</div>
        </el-form-item>
        <!-- 补录只对已存在的菜有意义：新建时还没有历史订单可影响 -->
        <el-collapse v-if="form.id" class="history">
          <el-collapse-item name="history">
            <template #title>
              <span class="backfill-title">成本变更历史</span>
              <span class="muted">看得到每版从哪天生效，才知道补录该填哪天</span>
            </template>
            <el-table v-loading="historyLoading" :data="historyRows" border size="small" max-height="240">
              <el-table-column label="生效日" width="112">
                <template #default="{ row }">
                  <span>{{ row.effectiveFrom }}</span>
                  <el-tag v-if="row.current" size="small" type="success" class="current-tag">当前</el-tag>
                </template>
              </el-table-column>
              <el-table-column label="成本" width="82" align="right">
                <template #default="{ row }">
                  <span v-if="row.costPrice !== null && row.costPrice !== undefined">
                    ¥{{ (row.costPrice / 100).toFixed(2) }}
                  </span>
                  <span v-else class="muted">未录</span>
                </template>
              </el-table-column>
              <el-table-column label="录入时间" width="124">
                <template #default="{ row }">{{ timeText(row.createdAt) }}</template>
              </el-table-column>
              <el-table-column prop="operatorName" label="操作人" width="88" show-overflow-tooltip />
              <el-table-column label="原因" min-width="110" show-overflow-tooltip>
                <template #default="{ row }">{{ row.reason || '—' }}</template>
              </el-table-column>
            </el-table>
            <div v-if="historyTruncated" class="muted">只显示最近 50 版</div>
            <div class="muted">成本版本只追加、不改不删：改错就再存一版，旧版留着可追溯</div>
          </el-collapse-item>
        </el-collapse>
        <el-collapse v-if="form.id" class="backfill">
          <el-collapse-item name="backfill">
            <template #title>
              <span class="backfill-title">补录到过去的某一天</span>
              <span class="muted">平时改价不用管这里</span>
            </template>
            <el-form-item label="生效日期">
              <el-date-picker
                v-model="form.effectiveFrom"
                type="date"
                value-format="YYYY-MM-DD"
                placeholder="默认今天"
                :disabled-date="disableFuture"
                style="width: 100%"
              />
              <div class="muted">
                这条成本从该供餐日起算。填过去日期会重算那之后的毛利，金额不受影响
              </div>
              <!-- 选完日期立刻算接管区间：不需要额外点按钮，也不该等到保存才知道吃掉了哪一段 -->
              <div v-if="impactLoading || impactText" class="impact">
                {{ impactLoading ? '正在计算接管区间…' : impactText }}
              </div>
            </el-form-item>
            <el-form-item label="原因">
              <el-input
                v-model="form.reason"
                maxlength="200"
                show-word-limit
                placeholder="补录历史时必填，如：当时采购价实际是 3.20"
              />
            </el-form-item>
          </el-collapse-item>
        </el-collapse>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="onSave">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { computed, onMounted, ref, watch } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import http from '../../api';

const rows = ref([]);
const loading = ref(false);
const keyword = ref('');
const status = ref('');

const dialog = ref(false);
const saving = ref(false);
const form = ref({});

/** 成本版本列表（只读）。null = 还没拿到，空数组 = 确实没有版本 */
const history = ref(null);
const historyLoading = ref(false);
/** 补录日期的接管区间提示 */
const impact = ref(null);
const impactLoading = ref(false);

const historyRows = computed(() => (history.value && history.value.rows) || []);
const historyTruncated = computed(() => Boolean(history.value && history.value.truncated));

function load() {
  loading.value = true;
  http
    .get('/admin/dish/list', {
      params: { keyword: keyword.value || undefined, status: status.value || undefined },
    })
    .then((list) => {
      rows.value = list || [];
    })
    .catch(() => {})
    .finally(() => {
      loading.value = false;
    });
}

function reload() {
  load();
}

function openForm(row) {
  form.value = row
    ? {
        id: row.id,
        name: row.name,
        sort: row.sort || 0,
        costYuan: row.costPrice === null || row.costPrice === undefined ? null : row.costPrice / 100,
        effectiveFrom: null,
        reason: '',
      }
    : { id: '', name: '', sort: 0, costYuan: null, effectiveFrom: null, reason: '' };
  impact.value = null;
  history.value = null;
  dialog.value = true;
  if (form.value.id) {
    loadHistory(form.value.id);
  }
}

/** 版本历史：与取价同源排序，第一行既可能是今天也可能是同日的更早版本，所以「当前」由后端标 */
function loadHistory(dishId) {
  historyLoading.value = true;
  http
    .get('/admin/dish/' + dishId + '/cost-history')
    .then((view) => {
      history.value = view || { rows: [], truncated: false };
    })
    .catch(() => {
      // 拦截器已提示；拿不到历史不该挡住改价，只是少一块参照
      history.value = { rows: [], truncated: false };
    })
    .finally(() => {
      historyLoading.value = false;
    });
}

/** 本地日期的前一天。不能用 toISOString：那是 UTC，东八区凌晨会差一天。 */
function dayBefore(dateStr) {
  const [y, m, d] = dateStr.split('-').map(Number);
  const date = new Date(y, m - 1, d);
  date.setDate(date.getDate() - 1);
  const mm = String(date.getMonth() + 1).padStart(2, '0');
  const dd = String(date.getDate()).padStart(2, '0');
  return `${date.getFullYear()}-${mm}-${dd}`;
}

function todayStr() {
  const now = new Date();
  const mm = String(now.getMonth() + 1).padStart(2, '0');
  const dd = String(now.getDate()).padStart(2, '0');
  return `${now.getFullYear()}-${mm}-${dd}`;
}

function costText(cent) {
  if (cent === null || cent === undefined) {
    return '未录';
  }
  return '¥' + (cent / 100).toFixed(2);
}

/**
 * 接管区间文案。
 *
 * 「下一版」这一行是关键：不显示它，用户不会意识到自己选的日期会把后面那一版之前
 * 全部吃掉。只报「影响 N 天」是不够的，那只是结果，不是边界。
 */
function describeImpact(data) {
  if (!data) {
    return '';
  }
  const start = data.fromDate;
  const end = data.nextEffectiveFrom ? dayBefore(data.nextEffectiveFrom) : todayStr();
  const prev = data.prevEffectiveFrom
    ? `上一版 ${data.prevEffectiveFrom} ${costText(data.prevCost)}`
    : '上一版：无（早于所有版本）';
  const next = data.nextEffectiveFrom
    ? `下一版 ${data.nextEffectiveFrom} ${costText(data.nextCost)}`
    : '下一版：无（接管到今天）';
  if (start >= todayStr()) {
    return `从今天起生效，不改动历史毛利｜${next}`;
  }
  const scope =
    data.affectedDays > 0
      ? `接管 ${start} ~ ${end}，重算 ${data.affectedDays} 天、${data.affectedOrderCount} 单`
      : `接管 ${start} ~ ${end}，区间内没有包含这道菜的历史订单`;
  return `${scope}｜${prev}｜${next}`;
}

const impactText = computed(() => describeImpact(impact.value));

/** 选完日期就查影响面：让「我这一下吃掉了哪一段」在点保存之前就可见 */
watch(
  () => form.value.effectiveFrom,
  (value) => {
    impact.value = null;
    if (!form.value.id || !value) {
      return;
    }
    impactLoading.value = true;
    http
      .get('/admin/dish/' + form.value.id + '/cost-impact', { params: { effectiveFrom: value } })
      .then((data) => {
        impact.value = data;
      })
      .catch(() => {})
      .finally(() => {
        impactLoading.value = false;
      });
  },
);

function timeText(raw) {
  return raw ? raw.replace('T', ' ').slice(0, 16) : '—';
}

/** 只允许选今天及以前：未来生效会制造「今天录、下周才生效」的账面空白。 */
function disableFuture(date) {
  const endOfToday = new Date();
  endOfToday.setHours(23, 59, 59, 999);
  return date.getTime() > endOfToday.getTime();
}

async function onSave() {
  if (!form.value.name || !form.value.name.trim()) {
    ElMessage.warning('请填写菜品名称');
    return;
  }
  const cost =
    form.value.costYuan === null || form.value.costYuan === '' || form.value.costYuan === undefined
      ? null
      : Math.round(Number(form.value.costYuan) * 100);
  const payload = {
    id: form.value.id || null,
    name: form.value.name.trim(),
    sort: form.value.sort,
    // 成本是整体覆盖：清空输入框就传 null，服务端据此写一条「未录入」的版本
    costPrice: cost,
  };

  // 补录历史：只有编辑已有菜品时才可能填过去的日期
  const backdate = Boolean(form.value.id && form.value.effectiveFrom);
  if (backdate) {
    if (!form.value.reason || !form.value.reason.trim()) {
      ElMessage.warning('补录历史必须填写原因');
      return;
    }
    saving.value = true;
    try {
      // 先看影响面再让人点确定：存完才说「刚才改了 12 天历史」已经晚了
      const precheck = await http.get('/admin/dish/' + form.value.id + '/cost-impact', {
        params: { effectiveFrom: form.value.effectiveFrom },
      });
      impact.value = precheck;
      const tip =
        describeImpact(precheck) +
        '。金额不受影响（已冻结在日结快照里）。确定保存吗？';
      await ElMessageBox.confirm(tip, '补录历史成本', {
        type: 'warning',
        confirmButtonText: '确定保存',
      });
    } catch {
      // 预检失败：拦截器已提示；用户取消确认也会走到这里，直接放弃保存
      saving.value = false;
      return;
    }
    payload.effectiveFrom = form.value.effectiveFrom;
    payload.reason = form.value.reason.trim();
  }

  saving.value = true;
  http
    .post('/admin/dish/save', payload)
    .then(() => {
      ElMessage.success(backdate ? '已保存，历史毛利已重算' : '已保存');
      dialog.value = false;
      load();
    })
    .catch(() => {})
    .finally(() => {
      saving.value = false;
    });
}

function toggleStatus(row) {
  const next = row.status === 'enabled' ? 'disabled' : 'enabled';
  http
    .post('/admin/dish/status', { dishId: row.id, status: next })
    .then(() => load())
    .catch(() => {});
}

function onDelete(row) {
  ElMessageBox.confirm('被盒饭引用的菜品不能删除，只能停用。确定删除「' + row.name + '」？', '删除菜品')
    .then(() => {
      http
        .post('/admin/dish/delete', { dishId: row.id })
        .then(() => {
          ElMessage.success('已删除');
          load();
        })
        .catch(() => {});
    })
    .catch(() => {});
}

onMounted(load);
</script>

<style scoped>
/* 与 el-form 的 88px 标签宽对齐，避免折叠区看起来比上面的字段突出 */
.backfill {
  margin: 4px 0 8px 88px;
}

/* 历史表格要占满抽屉宽度，不跟随表单缩进，否则五列挤在一起看不了 */
.history {
  margin: 4px 0 8px 0;
}

.backfill-title {
  margin-right: 8px;
  font-weight: 500;
}

.current-tag {
  margin-left: 4px;
}

/* 接管区间：这是补录时唯一能让人判断「日期填得对不对」的地方，给足对比度 */
.impact {
  margin-top: 6px;
  padding: 6px 8px;
  border-radius: 4px;
  background: var(--el-fill-color-light);
  color: var(--el-text-color-regular);
  line-height: 1.6;
  font-size: 12px;
  width: 100%;
}
</style>
