<template>
  <div class="page-card">
    <div class="toolbar">
      <el-radio-group v-model="tab" @change="onTabChange">
        <el-radio-button label="refunding">待退款</el-radio-button>
        <el-radio-button label="refunded">已退款</el-radio-button>
      </el-radio-group>
      <el-input
        v-model="keyword"
        placeholder="搜订单号"
        clearable
        style="width: 200px"
        @keyup.enter="load(1)"
        @clear="load(1)"
      />
      <span class="hint">
        {{ tab === 'refunding' ? '挂得最久的排最前' : '最近退的排最前' }}
      </span>
      <div class="toolbar-right">
        <el-button :loading="loading" @click="load(page)">刷新</el-button>
        <el-button v-if="auth.has('prep.export')" @click="onExport">导出 Excel</el-button>
      </div>
    </div>

    <!--
      退款台账（P0-3）。
      与催收清单同形、方向相反：那边是「钱该进来没进来」，这边是「钱该出去没出去」。
      差额列是全表最该看的 —— 应退 60、实退 50，差那 10 块就是月底说不清的钱。
    -->
    <el-table v-loading="loading" :data="rows" border stripe size="small">
      <el-table-column label="订单号" width="150">
        <template #default="{ row }">{{ row.orderNo }}</template>
      </el-table-column>
      <el-table-column label="顾客" width="110">
        <template #default="{ row }">{{ row.contactName || '自取顾客' }}</template>
      </el-table-column>
      <el-table-column label="供餐日" width="105">
        <template #default="{ row }">{{ row.serveDate || '—' }}</template>
      </el-table-column>
      <el-table-column label="应退" width="130" align="right">
        <template #default="{ row }">
          ¥{{ yuan(row.totalAmount) }}
          <!-- 有券才标：应退是券后价，不写券名/原价，月底对账会拿菜单价当成少记了钱（口径与订单管理一致） -->
          <div v-if="row.discountAmount > 0" class="muted">
            券{{ row.couponName ? '「' + row.couponName + '」' : '' }} −¥{{ yuan(row.discountAmount) }}
          </div>
          <div v-if="row.discountAmount > 0" class="muted">原价 ¥{{ yuan(row.originalAmount) }}</div>
        </template>
      </el-table-column>
      <el-table-column label="实退" width="95" align="right">
        <template #default="{ row }">
          <span v-if="row.refundAmount != null">¥{{ yuan(row.refundAmount) }}</span>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <!-- 差额有钱没解释：标黄。这是月底最容易被追问的一行 -->
      <el-table-column label="差额" width="95" align="right">
        <template #default="{ row }">
          <span v-if="row.diff !== 0" :class="row.diffUnexplained ? 'diff-bad' : 'diff-ok'">
            {{ row.diff > 0 ? '−' : '+' }}¥{{ yuan(Math.abs(row.diff)) }}
          </span>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="原因" width="105">
        <template #default="{ row }">
          <span v-if="row.refundReasonLabel">{{ row.refundReasonLabel }}</span>
          <span v-else class="muted">未记录</span>
        </template>
      </el-table-column>
      <el-table-column label="方式" width="90">
        <template #default="{ row }">
          <span v-if="row.refundMethodLabel">{{ row.refundMethodLabel }}</span>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column v-if="tab === 'refunding'" label="挂了多久" width="105" align="center">
        <template #default="{ row }">
          <span :class="row.overdue ? 'overdue' : 'muted'">
            {{ row.pendingDays }} 天
          </span>
        </template>
      </el-table-column>
      <el-table-column v-else label="退款时间" width="150">
        <template #default="{ row }">{{ fmtTime(row.refundedAt) }}</template>
      </el-table-column>
      <el-table-column label="备注" min-width="150" show-overflow-tooltip>
        <template #default="{ row }">{{ row.refundRemark || '—' }}</template>
      </el-table-column>
      <el-table-column label="操作" :width="tab === 'refunding' ? 172 : 110" fixed="right">
        <template #default="{ row }">
          <template v-if="tab === 'refunding' && auth.has('order.payment')">
            <el-button type="primary" link @click="openRefund(row)">标记已退</el-button>
            <!-- 撤销待退款：拒单时「钱收到没有」点错了，这单会一直挂在这里 -->
            <el-button type="danger" link @click="openVoid(row)">未收到</el-button>
            <!-- 一行里两个动作方向相反：一个记账、一个撤账。解释立在问号上，不占按钮的悬停 -->
            <el-tooltip placement="top" popper-class="tip-wide">
              <template #content>
                <div class="tip-line">
                  <b>标记已退</b>：钱确实已经退给顾客了。填实退金额、退款方式与原因，
                  这行从「待退款」移到「已退款」。
                </div>
                <div class="tip-line">
                  <b>未收到</b>：核实过钱其实没到账。这行改回「未收款」，待退款里不再有它，
                  已收也少一笔。原因必填，顾客能看到。
                </div>
              </template>
              <el-icon class="help-dot"><QuestionFilled /></el-icon>
            </el-tooltip>
          </template>
          <el-button
            v-else-if="tab === 'refunded' && auth.has('order.payment')"
            type="warning"
            link
            @click="openCorrect(row)"
          >
            更正
          </el-button>
          <span v-else class="muted">—</span>
        </template>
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

    <el-dialog v-model="dialog" :title="dialogTitle" width="460px">
      <el-form label-width="90px">
        <el-form-item label="实退金额">
          <el-input v-model="form.amountYuan" placeholder="元">
            <template #append>元</template>
          </el-input>
          <div class="form-hint">默认是订单合计，部分退款请改成实际退的金额</div>
        </el-form-item>
        <el-form-item label="退款方式">
          <el-select v-model="form.method" style="width: 100%">
            <el-option
              v-for="item in payMethods"
              :key="item.value"
              :label="item.label"
              :value="item.value"
            />
          </el-select>
          <div class="form-hint">从哪个口袋退的 —— 渠道净额靠它，不填就算不出来</div>
        </el-form-item>
        <el-form-item label="退款原因">
          <el-select v-model="form.reason" style="width: 100%">
            <el-option
              v-for="item in reasons"
              :key="item.code"
              :label="item.label"
              :value="item.code"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="备注">
          <el-input
            v-model="form.remark"
            type="textarea"
            :rows="2"
            maxlength="200"
            show-word-limit
            placeholder="选填：退到哪个账户、为什么少退"
          />
        </el-form-item>
        <!-- 更正必须写原因：这是唯一能无声改掉历史金额的入口 -->
        <el-form-item v-if="mode === 'correct'" label="更正原因">
          <el-input
            v-model="form.correctReason"
            type="textarea"
            :rows="2"
            maxlength="200"
            placeholder="必填：为什么改（如「金额填错了，实际退了 50」）"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="onSubmit">确认</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { computed, onMounted, reactive, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { QuestionFilled } from '@element-plus/icons-vue';
import http, { download } from '../../api';
import { useAuthStore } from '../../stores/auth';
import { useDictStore } from '../../stores/dict';

const auth = useAuthStore();
const dict = useDictStore();

const PAY_METHOD_FALLBACK = [
  { value: 'wechat', label: '微信' },
  { value: 'alipay', label: '支付宝' },
  { value: 'cash', label: '现金' },
];
const payMethods = computed(() => dict.options('pay_method', PAY_METHOD_FALLBACK));
const reasons = ref([]);

const tab = ref('refunding');
const keyword = ref('');
const rows = ref([]);
const total = ref(0);
const page = ref(1);
const pageSize = 20;
const loading = ref(false);

const dialog = ref(false);
const saving = ref(false);
const mode = ref('refund');
const current = ref(null);
const form = reactive({
  amountYuan: '',
  method: 'wechat',
  reason: '',
  remark: '',
  correctReason: '',
});

const dialogTitle = computed(() => (mode.value === 'correct' ? '更正退款记录' : '标记已退款'));

function yuan(fen) {
  return (Number(fen || 0) / 100).toFixed(2);
}

function fmtTime(value) {
  return value ? String(value).slice(5, 16).replace('T', ' ') : '—';
}

function load(toPage = 1) {
  page.value = toPage;
  loading.value = true;
  http
    .get('/admin/order/refunds', {
      params: {
        page: page.value,
        pageSize,
        tab: tab.value,
        keyword: keyword.value || undefined,
      },
    })
    .then((result) => {
      rows.value = result?.records || [];
      total.value = result?.total || 0;
    })
    .catch(() => {})
    .finally(() => {
      loading.value = false;
    });
}

function onTabChange() {
  load(1);
}

function openRefund(row) {
  mode.value = 'refund';
  current.value = row;
  form.amountYuan = yuan(row.totalAmount);
  // 预选微信：这是最高频的方式，多数时候不用动，避免每次都要点一下
  form.method = 'wechat';
  form.reason = 'cancel';
  form.remark = '';
  form.correctReason = '';
  dialog.value = true;
}

/**
 * 撤销待退款（v3.70）：核实后钱其实没到账。
 *
 * 拒单时「钱收到没有」点错了（该选没收到却选了微信），这单就留在待退款台账里。
 * 没有这条路，商家只能「标记已退」，记一笔根本没发生的退款。
 * 原因必填 —— 顾客那边看着「待退款」，变回未收款得有个说法。
 */
function openVoid(row) {
  ElMessageBox.prompt(
    '撤销后这单改回「未收款」：待退款里不再有它，已收也少一笔。\n'
      + '只在你核对过账单、确认钱没到账时使用；原因会发给顾客。',
    '撤销待退款 · ' + row.orderNo,
    {
      inputType: 'textarea',
      inputPlaceholder: '如：核对微信账单，没有这笔进账',
      inputValidator: (value) => (value && value.trim() ? true : '必须填写撤销原因'),
    }
  )
    .then(({ value }) => {
      http
        .post('/admin/order/refunding/cancel', { orderId: row.orderId, reason: value.trim() })
        .then(() => {
          ElMessage.success('已撤销，这单改回未收款');
          load(page.value);
        })
        .catch(() => {});
    })
    .catch(() => {});
}

function openCorrect(row) {
  mode.value = 'correct';
  current.value = row;
  form.amountYuan = yuan(row.refundAmount ?? row.totalAmount);
  form.method = row.refundMethod || 'wechat';
  form.reason = row.refundReason || 'cancel';
  form.remark = row.refundRemark || '';
  form.correctReason = '';
  dialog.value = true;
}

function onSubmit() {
  const amountYuan = Number(form.amountYuan);
  if (!isFinite(amountYuan) || amountYuan <= 0) {
    ElMessage.warning('退款金额必须大于 0');
    return;
  }
  if (mode.value === 'correct' && !form.correctReason.trim()) {
    ElMessage.warning('请填写更正原因');
    return;
  }
  const payload = {
    orderId: current.value.orderId,
    refundAmount: Math.round(amountYuan * 100),
    refundMethod: form.method,
    refundReason: form.reason,
    refundRemark: form.remark.trim() || null,
  };
  const url =
    mode.value === 'correct' ? '/admin/order/refund/correct' : '/admin/order/refund';
  if (mode.value === 'correct') {
    payload.correctReason = form.correctReason.trim();
  }
  saving.value = true;
  http
    .post(url, payload)
    .then(() => {
      ElMessage.success(mode.value === 'correct' ? '已更正' : '已标记退款');
      dialog.value = false;
      load(page.value);
    })
    .catch(() => {})
    .finally(() => {
      saving.value = false;
    });
}

function onExport() {
  const name = tab.value === 'refunded' ? '已退款' : '待退款';
  download('/admin/order/refunds/export', { tab: tab.value }, name + '.xlsx')
    .then(() => ElMessage.success('已开始下载'))
    .catch(() => {});
}

onMounted(() => {
  dict.load();
  http
    .get('/admin/order/refund/reasons')
    .then((result) => {
      reasons.value = result || [];
    })
    .catch(() => {});
  load(1);
});
</script>

<style scoped>
.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 12px;
}

.overdue {
  color: #f56c6c;
  font-weight: 600;
}

.diff-bad {
  color: #e6a23c;
  font-weight: 600;
}

.diff-ok {
  color: #67c23a;
}

.form-hint {
  font-size: 12px;
  color: #909399;
  line-height: 1.5;
  margin-top: 2px;
}

.hint {
  font-size: 12px;
  color: #909399;
}
</style>
