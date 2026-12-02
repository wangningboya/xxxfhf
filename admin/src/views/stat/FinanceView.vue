<template>
  <div class="page-card">
    <div class="toolbar">
      <el-date-picker
        v-model="serveDate"
        type="date"
        value-format="YYYY-MM-DD"
        :clearable="false"
        style="width: 150px"
        @change="onDateChange"
      />

      <!--
        版本下拉（P0-1）：只对已结账的日子出现。
        每项都把总额写在右边 —— 不点进去就能看出哪一次重结动过钱。
      -->
      <el-select
        v-if="closed"
        v-model="version"
        style="width: 290px"
        @change="onVersionChange"
      >
        <el-option
          v-for="item in versions"
          :key="item.version"
          :value="item.version"
          :label="versionLabel(item)"
        >
          <div class="ver-row">
            <span class="ver-name">
              v{{ item.version }} · {{ item.createdAt ? item.createdAt.slice(5, 16).replace('T', ' ') : '' }}
            </span>
            <span class="ver-amount">¥{{ yuan(item.receivableAmount) }}</span>
          </div>
          <div class="ver-sub">{{ item.triggerLabel }} · {{ item.reason || '无重结原因' }}</div>
        </el-option>
      </el-select>

      <el-tag v-if="closed" :type="isLatest ? 'success' : 'warning'" size="small">
        {{ isLatest ? '已结账' : '历史版本' }}
      </el-tag>
      <el-tag v-else type="info" size="small">未结账</el-tag>

      <div class="toolbar-right">
        <!--
          「更新于」比一个成功提示更有用：这页的数会自己变（有人收款、有人退款、有人取消），
          说不清多旧，等于不知道自己在看哪一刻的账。
        -->
        <span v-if="updatedAt" class="muted updated">更新于 {{ updatedAt }}</span>
        <el-button :loading="refreshing" @click="onRefresh">刷新</el-button>
        <!-- 不可结时置灰并说清「为什么」+「该怎么办」：只写「明天才能结」，人会以为功能坏了 -->
        <el-tooltip
          v-if="auth.has('finance.view')"
          :disabled="closable"
          :content="closeBlockReason"
          placement="bottom"
        >
          <span>
            <el-button type="primary" :disabled="!closable" :loading="closing" @click="onClose">
              {{ closed ? '重新结账' : '结账' }}
            </el-button>
          </span>
        </el-tooltip>
        <el-button v-if="auth.has('prep.export')" @click="onExport">导出 Excel</el-button>
        <span v-else class="muted">无导出权限</span>
      </div>
    </div>

    <!-- 未结账提醒：工作台之外的第二道保险，点一下直接跳到最近没结的那天 -->
    <div v-if="unclosed.length" class="notice" @click="jumpToUnclosed">
      <span>有 <b>{{ unclosed.length }}</b> 天未结账（最近：{{ unclosed[0] }}）</span>
      <span class="notice-link">去结账</span>
    </div>

    <!-- 看历史版本时必须常驻提醒：否则截图发给会计，自己都忘了看的是旧版 -->
    <div v-if="closed && !isLatest" class="notice warn">
      <span>正在查看历史版本 v{{ version }}，最新为 v{{ latestVersion }}</span>
      <span class="notice-link" @click="backToLatest">回到最新</span>
    </div>

    <!--
      三个数：结账值 / 当前值 / 变动额。
      变动额用「净已收」而不是应收 —— 取消一单应收减 60，但钱根本没进来过，
      谈不上「变动」。净已收才是实际到手的钱。
    -->
    <div v-if="closed" class="change-row">
      <div class="change-cell">
        <span class="change-label">结账值（净已收）</span>
        <span class="change-value">¥{{ yuan(snapshot.checkNetReceived) }}</span>
      </div>
      <div class="change-cell">
        <span class="change-label">当前值（净已收）</span>
        <span class="change-value">¥{{ yuan(current.check?.netReceived) }}</span>
      </div>
      <div class="change-cell">
        <span class="change-label">变动额</span>
        <span class="change-value" :class="changeClass">{{ changeText }}</span>
      </div>
      <div class="change-note">
        <template v-if="change.normalOnly">
          变动全部来自正常业务（补收 / 退款），无需处理
        </template>
        <template v-else-if="change.amount !== 0">
          有改账记录，见下方「差异调整」
        </template>
        <template v-else>结账后没有变化</template>
      </div>
    </div>

    <div class="buckets">
      <div
        v-for="bucket in BUCKETS"
        :key="bucket.key"
        class="bucket"
        :class="{ active: activeBucket === bucket.key, money: bucket.key === 'receivable' }"
        @click="onBucket(bucket)"
      >
        <div class="label">{{ bucket.label }}</div>
        <div class="amount">¥{{ yuan(valueOf(bucket.key)) }}</div>
        <div class="count">{{ countOf(bucket.key) }} 单</div>
        <!-- 结账时这个桶是多少：与当前不一致时描边提示，一眼看出哪个数变了 -->
        <div
          v-if="closed && snapshotValueOf(bucket.key) !== valueOf(bucket.key)"
          class="snap-hint"
        >
          结账时 ¥{{ yuan(snapshotValueOf(bucket.key)) }}
        </div>
        <div v-else class="hint">{{ bucket.hint }}</div>
      </div>
    </div>

    <!-- 勾稽校验（v3.50）：六个桶各自看都对、合起来不平，是最难查的一类账 -->
    <div class="check" :class="checkDiff === 0 ? 'check-ok' : 'check-bad'">
      <span class="check-eq">
        净应收 ¥{{ yuan(current.check?.netReceivable) }} − 净已收 ¥{{ yuan(current.check?.netReceived) }}
        − 未收 ¥{{ yuan(current.unpaid?.amount) }}
        − 待确认 ¥{{ yuan(current.claimed?.amount) }}
        =
      </span>
      <b>差额 ¥{{ yuan(checkDiff) }}</b>
      <span class="muted">{{ checkDiff === 0 ? '（账平）' : '（应为 0，说明有单关了但收款状态没跟着改）' }}</span>
      <el-button v-if="checkDiff !== 0" type="danger" link @click="showCheckRows = !showCheckRows">
        {{ showCheckRows ? '收起' : '看是哪几单' }}
      </el-button>
      <template v-if="closed && snapshot.checkDifference !== 0">
        <span class="snap-bad">｜结账时就不平，差 ¥{{ yuan(snapshot.checkDifference) }}</span>
      </template>
    </div>

    <el-table
      v-if="checkDiff !== 0 && showCheckRows"
      :data="current.check?.rows || []"
      border
      size="small"
      style="width: 100%; margin-bottom: 12px"
    >
      <el-table-column prop="orderNo" label="订单号" width="150" />
      <el-table-column prop="statusLabel" label="订单状态" width="100" />
      <el-table-column prop="payStatusLabel" label="收款状态" width="110" />
      <el-table-column label="应计应收" width="110" align="right">
        <template #default="{ row }">¥{{ yuan(row.receivable) }}</template>
      </el-table-column>
      <el-table-column label="应计已收" width="110" align="right">
        <template #default="{ row }">¥{{ yuan(row.received) }}</template>
      </el-table-column>
      <el-table-column label="对差额的贡献" width="130" align="right">
        <template #default="{ row }">
          <span class="price">¥{{ yuan(row.contribution) }}</span>
        </template>
      </el-table-column>
    </el-table>

    <el-tabs v-model="tab" @tab-change="onTabChange">
      <el-tab-pane label="订单明细（当前）" name="live">
        <el-table v-loading="detailLoading" :data="detail" border size="small" style="width: 100%">
          <el-table-column prop="orderNo" label="订单号" width="150" />
          <el-table-column label="顾客" width="120">
            <template #default="{ row }">{{ row.contactName || '自取顾客' }}</template>
          </el-table-column>
          <el-table-column label="取餐方式" width="90">
            <template #default="{ row }">{{ row.deliveryType === 'delivery' ? '配送' : '自取' }}</template>
          </el-table-column>
          <el-table-column prop="statusLabel" label="订单状态" width="100" />
          <el-table-column prop="payStatusLabel" label="收款状态" width="110" />
          <el-table-column prop="items" label="内容" min-width="200" />
          <el-table-column label="金额" width="100" align="right">
            <template #default="{ row }"><span class="price">¥{{ yuan(row.totalAmount) }}</span></template>
          </el-table-column>
          <el-table-column label="实际退款" width="110" align="right">
            <template #default="{ row }">
              <template v-if="row.refundAmount > 0">
                <span class="price">¥{{ yuan(row.refundAmount) }}</span>
                <div v-if="row.refundRemark" class="muted refund-note">{{ row.refundRemark }}</div>
              </template>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
        </el-table>
        <el-empty v-if="!detailLoading && detail.length === 0" description="点上方任意一栏查看对应订单" />
      </el-tab-pane>

      <!--
        结账快照：读的是快照表里当时存下的状态，不是现在的订单表。
        偷懒读订单表的话，这个标签页点得动、看到的还是现在，等于白做。
      -->
      <el-tab-pane v-if="closed" :label="`结账快照 v${version}`" name="snapshot">
        <div class="muted snap-tip">
          以下是 v{{ version }} 结账那一刻的订单状态，不随之后的改动变化。
        </div>
        <el-table :data="snapshotOrders" border size="small" style="width: 100%">
          <el-table-column prop="orderNo" label="订单号" width="150" />
          <el-table-column prop="statusLabel" label="订单状态" width="110" />
          <el-table-column prop="payStatusLabel" label="收款状态" width="120" />
          <el-table-column label="金额" width="110" align="right">
            <template #default="{ row }">¥{{ yuan(row.totalAmount) }}</template>
          </el-table-column>
          <el-table-column label="当时退款额" width="120" align="right">
            <template #default="{ row }">
              <span v-if="row.refundAmount > 0">¥{{ yuan(row.refundAmount) }}</span>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
        </el-table>
        <el-empty v-if="snapshotOrders.length === 0" description="当日无订单" />
      </el-tab-pane>

      <el-tab-pane v-if="closed" name="adjust" :label="`差异调整（${adjusts.length}）`">
        <div class="muted snap-tip">
          补收不打扰（每天都会发生）；改账必填原因 —— 只有会推翻历史结论的动作才拦人。
        </div>
        <el-table :data="adjusts" border size="small" style="width: 100%">
          <el-table-column label="时间" width="150">
            <template #default="{ row }">{{ fmt(row.createdAt) }}</template>
          </el-table-column>
          <el-table-column prop="orderNo" label="订单号" width="150" />
          <el-table-column label="类型" width="90">
            <template #default="{ row }">
              <el-tag :type="tagType(row.tag)" size="small">{{ row.tagLabel }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="fieldLabel" label="字段" width="100" />
          <el-table-column label="变化" width="180">
            <template #default="{ row }">
              <span class="muted">{{ row.beforeValue || '—' }}</span>
              <span class="arrow">→</span>
              <span>{{ row.afterValue || '—' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="原因" min-width="200">
            <template #default="{ row }">
              <span v-if="row.reason">{{ row.reason }}</span>
              <!-- 按档位给不同的话：补收/退款本来就不该有原因，改账没有原因是真问题 -->
              <span v-else-if="row.tag === 'correct'" class="reason-missing">未填原因，请查订单时间轴</span>
              <span v-else class="muted">系统自动记录</span>
            </template>
          </el-table-column>
        </el-table>
        <el-empty v-if="adjusts.length === 0" description="结账后没有发生金额变化" />
      </el-tab-pane>

      <!--
        渠道汇总（P0-2）：与六桶同一份计算，不分渠道就只能看到总账一个数。
        这张表的价值不在多一个数字，而在于它**能自己证明对不对**：合计必须等于「净已收」。
        不等的时候不用问开发，差额自己就说了话。
      -->
      <el-tab-pane label="渠道汇总" name="method">
        <el-table
          :data="methodRows"
          :row-class-name="methodRowClass"
          border
          size="small"
          style="width: 100%"
        >
          <el-table-column prop="label" label="收款方式" min-width="150" />
          <el-table-column label="收到" width="150" align="right">
            <template #default="{ row }">
              <div class="money">¥{{ yuan(row.receivedAmount) }}</div>
              <div class="money-sub">{{ row.receivedCount }} 笔</div>
            </template>
          </el-table-column>
          <el-table-column label="退出" width="150" align="right">
            <template #default="{ row }">
              <div class="money">¥{{ yuan(row.refundedAmount) }}</div>
              <div class="money-sub">{{ row.refundedCount }} 笔</div>
            </template>
          </el-table-column>
          <el-table-column label="净额" width="170" align="right">
            <template #default="{ row }">
              <div class="money net" :class="{ 'money-neg': row.netAmount < 0 }">
                ¥{{ yuan(row.netAmount) }}
              </div>
              <!-- 结账后才有：同一渠道「当时报了多少」与当前值并排，漂移一眼可见 -->
              <div v-if="row.snapshotNet !== null" class="money-sub">
                结账 ¥{{ yuan(row.snapshotNet) }}
              </div>
            </template>
          </el-table-column>
          <el-table-column label="其中待退" width="140" align="right">
            <template #default="{ row }">
              <div v-if="row.pendingAmount > 0" class="money money-hold">
                ¥{{ yuan(row.pendingAmount) }}
              </div>
              <div v-else class="muted">—</div>
              <div v-if="row.pendingCount > 0" class="money-sub">{{ row.pendingCount }} 笔</div>
            </template>
          </el-table-column>
          <el-table-column label="申报≠确认" width="110" align="right">
            <template #default="{ row }">
              <span v-if="row.mismatchCount > 0" class="money-warn">{{ row.mismatchCount }} 笔</span>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
        </el-table>

        <!-- 合计自校验：两个数一个来自渠道表、一个来自六桶，独立算出来再比，才算证 -->
        <div class="check method-check" :class="methodSumOk ? 'check-ok' : 'check-bad'">
          <template v-if="methodSumOk">
            渠道合计 ¥{{ yuan(methodSum) }}
            <span class="check-eq">= 净已收 ¥{{ yuan(netReceived) }}，各口袋加起来与总账一致</span>
          </template>
          <template v-else>
            渠道合计 ¥{{ yuan(methodSum) }} ≠ 净已收 ¥{{ yuan(netReceived) }}，差 ¥{{ yuan(methodSum - netReceived) }}
            <span class="check-eq">
              多半是已取消 / 已拒单的单收款状态还停在「已收款」：钱收了没退，六桶不认它，渠道表却收着。
              去订单列表按状态筛一下。
            </span>
          </template>
        </div>

        <!-- 未记录：不该出现；出现就是有单没记方式，钱对不上任何账单 -->
        <div v-if="unrecordedRow" class="notice warn method-unrecorded-tip">
          「未记录」里有 {{ unrecordedRow.receivedCount + unrecordedRow.refundedCount }} 笔，合计
          ¥{{ yuan(unrecordedRow.netAmount) }}：这些单钱确实动过，但没记是哪个口袋。
          不并入任何真实渠道，也不猜 —— 请核查后补记（<b>不影响结账</b>，只是这部分的账只能靠人工认）。
        </div>

        <div class="muted snap-tip">
          「收到」是钱进这个口袋，「退出」是从这个口袋退出的钱，按<b>退款方式</b>归集、不看原来怎么收：
          现金收的退到微信，减少的是微信。净额为<b>负</b>说明这个渠道退的比收的多，通常是退款方式记错了。
          「其中待退」是还在口袋里、但已经答应要还的钱，已经算在净额里 —— 它不是能自由支配的钱。
        </div>
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import http, { download } from '../../api';
import { useAuthStore } from '../../stores/auth';

const auth = useAuthStore();

const BUCKETS = [
  { key: 'receivable', label: '应收', hint: '全部有效订单' },
  { key: 'paid', label: '已收', hint: '已确认收款' },
  { key: 'unpaid', label: '未收', hint: '顾客未点已付款' },
  { key: 'claimed', label: '待确认', hint: '顾客称已付款' },
  { key: 'refunding', label: '待退款', hint: '取消或拒单' },
  { key: 'refunded', label: '已退款', hint: '退款已完成' },
];

const serveDate = ref('');
/** 今天（本地日期）。抽成 ref 是为了让「能不能结」的边界跟着刷新走，也免得在 computed 里反复 new Date() */
const todayStr = ref(toDateStr(new Date()));
const version = ref(null);
const daily = ref({ closed: false, versions: [], adjusts: [], orders: [] });
const unclosed = ref([]);
const detail = ref([]);
const detailLoading = ref(false);
const closing = ref(false);
const refreshing = ref(false);
const updatedAt = ref('');
const activeBucket = ref('receivable');
const showCheckRows = ref(false);
const tab = ref('live');

const closed = computed(() => !!daily.value.closed);
const snapshot = computed(() => daily.value.snapshot || {});
const current = computed(() => daily.value.current || {});
const versions = computed(() => daily.value.versions || []);
const adjusts = computed(() => daily.value.adjusts || []);
const snapshotOrders = computed(() => daily.value.orders || []);
const change = computed(() => daily.value.change || { amount: 0, normalOnly: false });
const latestVersion = computed(() => (versions.value.length ? versions.value[0].version : 0));
const isLatest = computed(() => !closed.value || version.value === latestVersion.value);
const checkDiff = computed(() => current.value.check?.difference || 0);

/* ==================== 渠道汇总（P0-2） ==================== */

const byMethod = computed(() => current.value.byMethod || []);

/** 结账那一刻各渠道的净额；未结账、或旧快照没存 JSON 时是空表 */
const snapshotNetMap = computed(() => {
  const map = {};
  for (const row of daily.value.snapshotByMethod || []) {
    map[row.method || ''] = row.netAmount;
  }
  return map;
});

/**
 * 渠道表的数据行 + 表底合计行。
 *
 * <p>合计行直接放进 data，没用 el-table 的 show-summary：合计那格还要带「结账时」的
 * 对比与标黄，summary-method 只能给纯文本，做不到一个格子里两行字。
 */
const methodRows = computed(() => {
  const rows = byMethod.value.map((row) => {
    const key = row.method || '';
    return {
      ...row,
      // null 而不是 0：「当时是 0」与「当时没这个渠道」在账上是两件事
      snapshotNet: key in snapshotNetMap.value ? snapshotNetMap.value[key] : null,
    };
  });
  if (rows.length === 0) {
    return rows;
  }
  const zero = {
    receivedAmount: 0, receivedCount: 0, refundedAmount: 0, refundedCount: 0,
    netAmount: 0, pendingAmount: 0, pendingCount: 0, mismatchCount: 0,
  };
  const total = rows.reduce((acc, row) => ({
    receivedAmount: acc.receivedAmount + row.receivedAmount,
    receivedCount: acc.receivedCount + row.receivedCount,
    refundedAmount: acc.refundedAmount + row.refundedAmount,
    refundedCount: acc.refundedCount + row.refundedCount,
    netAmount: acc.netAmount + row.netAmount,
    pendingAmount: acc.pendingAmount + row.pendingAmount,
    pendingCount: acc.pendingCount + row.pendingCount,
    mismatchCount: acc.mismatchCount + row.mismatchCount,
  }), { ...zero });
  return [...rows, { method: '', label: '合计', ...total, snapshotNet: null, isTotal: true }];
});

/** 渠道净额合计（不含合计行）：必须等于 netReceived，否则这张表自己就是错的 */
const methodSum = computed(() => byMethod.value.reduce((sum, row) => sum + row.netAmount, 0));
const netReceived = computed(() => current.value.check?.netReceived || 0);
const methodSumOk = computed(() => methodSum.value === netReceived.value);

/** 「未记录」行：只有真有钱落进去才算数，空行不提示 */
const unrecordedRow = computed(() => {
  const row = byMethod.value.find((item) => !item.method);
  if (!row) {
    return null;
  }
  return row.receivedCount + row.refundedCount > 0 ? row : null;
});

function methodRowClass({ row }) {
  if (row.isTotal) {
    return 'method-total';
  }
  return row.method ? '' : 'method-unrecorded';
}

/**
 * 最晚能结到哪一天，由**服务端**给（`daily.latestCloseable`）。
 *
 * <p>不在前端用 `new Date()` 自己比：默认值来自配置 `financeCloseAheadDays`（0 = 今天，
 * 1 = 明天，供测试结账用），客户端算不出这个数；而且机器时钟慢一天就会出现
 * 「按钮亮着但点下去 400」。边界只算一次，两边都读它。
 */
const latestCloseable = computed(() => daily.value.latestCloseable || '');

const closable = computed(() => !!serveDate.value && !!latestCloseable.value
  && serveDate.value <= latestCloseable.value);

/** 置灰的原因必须说清「该怎么办」——只说「明天才能结」，人会以为功能坏了 */
const closeBlockReason = computed(() => {
  if (!latestCloseable.value) {
    return '还没取到可结账范围，点「刷新」再看';
  }
  return '这一天还没送出去，结账最晚只能到 ' + latestCloseable.value
    + '。要结账请把日期改到 ' + latestCloseable.value + ' 或更早。';
});

/** 结账弹窗里要先说清「这一刻还差多少钱」：不摆出来，人就会按自己的印象结 */
function pendingText() {
  return '目前未收 ¥' + yuan(valueOf('unpaid')) + '（' + countOf('unpaid') + ' 单）、'
    + '待确认 ¥' + yuan(valueOf('claimed')) + '（' + countOf('claimed') + ' 单）。';
}

const changeText = computed(() => {
  const amount = change.value.amount || 0;
  if (amount === 0) {
    return '¥0.00';
  }
  return (amount > 0 ? '+' : '−') + '¥' + yuan(Math.abs(amount));
});

const changeClass = computed(() => {
  const amount = change.value.amount || 0;
  if (amount === 0 || change.value.normalOnly) {
    return 'neutral';
  }
  return amount > 0 ? 'up' : 'down';
});

function yuan(cents) {
  return (Number(cents || 0) / 100).toFixed(2);
}

function fmt(value) {
  return value ? String(value).slice(5, 16).replace('T', ' ') : '—';
}

function versionLabel(item) {
  return 'v' + item.version + ' · ¥' + yuan(item.receivableAmount);
}

/** 三档的颜色：只有「改账」需要人看一眼，另两档是正常业务 */
function tagType(tag) {
  if (tag === 'correct') {
    return 'warning';
  }
  if (tag === 'refund') {
    return 'success';
  }
  return 'info';
}

/** 卡片主数字永远是「当前值」：结账值放在小字里对比，不抢主位 */
function valueOf(key) {
  return current.value?.[key]?.amount || 0;
}

function countOf(key) {
  return current.value?.[key]?.count || 0;
}

/** 结账时该桶的金额，用于和当前值对比 */
function snapshotValueOf(key) {
  const map = {
    receivable: 'receivableAmount',
    paid: 'paidAmount',
    unpaid: 'unpaidAmount',
    claimed: 'claimedAmount',
    refunding: 'refundingAmount',
    refunded: 'refundedAmount',
  };
  return snapshot.value[map[key]] || 0;
}

function tomorrow() {
  const d = new Date();
  d.setDate(d.getDate() + 1);
  return toDateStr(d);
}

function toDateStr(d) {
  const m = String(d.getMonth() + 1).padStart(2, '0');
  const day = String(d.getDate()).padStart(2, '0');
  return d.getFullYear() + '-' + m + '-' + day;
}

/** 拉完整视图：快照 + 当前值 + 差异 + 版本列表。返回 Promise，刷新按钮要等它回来才知道有没有新版本 */
function load(preserveVersion = false) {
  const params = { serveDate: serveDate.value };
  if (preserveVersion && version.value) {
    params.version = version.value;
  }
  return http
    .get('/admin/finance/daily', { params })
    .then((result) => {
      daily.value = result || { closed: false, versions: [], adjusts: [], orders: [] };
      if (daily.value.closed) {
        version.value = daily.value.snapshot?.version || null;
      } else {
        version.value = null;
      }
      stampUpdated();
      loadDetail();
      loadUnclosed();
    })
    .catch(() => {});
}

function stampUpdated() {
  updatedAt.value = new Date().toTimeString().slice(0, 8);
  // 顺带校准「今天」：页面可能开着过夜，零点后昨天就该变成可结的了
  todayStr.value = toDateStr(new Date());
}

function loadDetail() {
  detailLoading.value = true;
  http
    .get('/admin/finance/detail', {
      params: { serveDate: serveDate.value, bucket: activeBucket.value },
    })
    .then((rows) => {
      detail.value = rows || [];
    })
    .catch(() => {})
    .finally(() => {
      detailLoading.value = false;
    });
}

function loadUnclosed() {
  http
    .get('/admin/finance/unclosed')
    .then((rows) => {
      unclosed.value = rows || [];
    })
    .catch(() => {});
}

function onDateChange() {
  version.value = null;
  tab.value = 'live';
  load();
}

function onVersionChange() {
  // 切版本必须整页换数据：快照、明细、差异都跟着走，只换一个数字等于骗自己
  http
    .get('/admin/finance/daily', {
      params: { serveDate: serveDate.value, version: version.value },
    })
    .then((result) => {
      daily.value = result || {};
    })
    .catch(() => {});
}

function backToLatest() {
  version.value = latestVersion.value;
  onVersionChange();
}

/**
 * 手动刷新这一天的数。
 *
 * 两个细节，不做就会招人烦：
 * ① **正在看历史版本时刷新要保住那一版**。点一下刷新就被踢回最新，等于每核对一次都得重选一次版本。
 * ② **刷新后发现已有人重结，必须主动说一句**。顶部标签会从「已结账」变成「历史版本」，
 *    但没人提醒的话，用户只会以为是自己点错了。
 */
function onRefresh() {
  const keepVersion = closed.value && !isLatest.value;
  const beforeLatest = latestVersion.value;
  refreshing.value = true;
  load(keepVersion)
    .then(() => {
      // beforeLatest 为 0 表示刷新前这天还没结账，那不叫「有人重结」，别乱提示
      if (beforeLatest > 0 && latestVersion.value > beforeLatest) {
        const onLatest = version.value === latestVersion.value;
        ElMessage.info(
          '这一日已有人重新结账，新增 v' + latestVersion.value
            + (onLatest ? '（已切到该版）' : '，当前仍停在 v' + version.value)
        );
      }
    })
    .finally(() => {
      refreshing.value = false;
    });
}

function onBucket(bucket) {
  activeBucket.value = bucket.key;
  tab.value = 'live';
  loadDetail();
}

function onTabChange(name) {
  if (name === 'live' && detail.value.length === 0) {
    loadDetail();
  }
}

/** 跳到最后一天没结的账，省得自己在日历里翻 */
function jumpToUnclosed() {
  if (unclosed.value.length) {
    serveDate.value = unclosed.value[0];
    version.value = null;
    load();
  }
}

/**
 * 结账 / 重新结账。
 *
 * 重新结账必须填原因：这是唯一能把账「改成想要的样子」的入口，
 * 没有原因的版本只会变成一份没人能解释的历史。
 */
function onClose() {
  const isReopen = closed.value;
  const title = isReopen ? '重新结账' : '结账';
  let hint;
  if (isReopen) {
    hint = '重新结账会生成新版本，旧版本保留可查。' + pendingText() + '请填写原因（如「漏记 2 单现金」）。';
  } else if (serveDate.value > todayStr.value) {
    // 只可能在「结账最晚可到」> 0 时走到这里，用来测结账流程
    hint = '这一天还没到：' + pendingText() + '现在结下来的是「计划」不是「成交」，'
      + '之后任何改动都会记为「改账」。正式营业请到系统配置把「结账最晚可到」改回 0 天后。';
  } else if (serveDate.value === todayStr.value) {
    // 当天结账必然「没结完」：把还在动的钱写在弹窗里，比事后解释差异清单便宜得多
    hint = '今天还没过完：' + pendingText() + '现在结完，之后收进来的钱会记为「补收」、改过的记为「改账」，快照本身不变。';
  } else {
    hint = '结账会把这天现在的数字固定下来。' + pendingText() + '之后收进来会记为「补收」，不影响历史。';
  }

  ElMessageBox.prompt(hint, title, {
    inputPlaceholder: isReopen ? '必填：为什么重结' : '选填：备注',
    inputValidator: (value) => {
      if (isReopen && (!value || !value.trim())) {
        return '重新结账请填写原因';
      }
      return true;
    },
    confirmButtonText: isReopen ? '确认重结' : '确认结账',
    cancelButtonText: '取消',
  })
    .then(({ value }) => {
      closing.value = true;
      return http.post('/admin/finance/close', {
        serveDate: serveDate.value,
        reason: (value || '').trim() || null,
      });
    })
    .then((result) => {
      daily.value = result || {};
      version.value = daily.value.snapshot?.version || null;
      stampUpdated();
      ElMessage.success(isReopen ? '已重新结账' : '已结账');
      loadUnclosed();
    })
    .catch(() => {})
    .finally(() => {
      closing.value = false;
    });
}

function onExport() {
  download('/admin/finance/export', { serveDate: serveDate.value }, '对账-' + serveDate.value + '.xlsx')
    .then(() => ElMessage.success('已开始下载'))
    .catch(() => {});
}

onMounted(() => {
  serveDate.value = tomorrow();
  load();
});
</script>

<style scoped>
.check {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 10px 14px;
  border-radius: 8px;
  margin-bottom: 16px;
  font-size: 13px;
}
.check-ok {
  background: #f0f9eb;
  border: 1px solid #e1f3d8;
  color: #529b2e;
}
.check-bad {
  background: #fef0f0;
  border: 1px solid #fde2e2;
  color: #c45656;
}
.check-eq {
  color: inherit;
  opacity: 0.9;
}
.snap-bad {
  font-weight: 600;}

.buckets {
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 16px;
}

.bucket {
  flex: 1 1 150px;
  border: 1px solid #eef0f3;
  border-radius: 8px;
  padding: 12px 14px;
  cursor: pointer;
  background: #fff;
  transition: all 0.15s;
}

.bucket:hover {
  border-color: #c9d2dd;
}

.bucket.active {
  border-color: #409eff;
  box-shadow: 0 0 0 2px rgba(64, 158, 255, 0.12);
}

.bucket.money {
  background: #fff8f0;
}

.label {
  font-size: 13px;
  color: #6b7280;
  margin-bottom: 6px;
}

.amount {
  font-size: 20px;
  font-weight: 600;
  color: #1f2a37;
}

.count {
  font-size: 12px;
  color: #c2410c;
  margin-top: 4px;
}

.hint {
  font-size: 11px;
  color: #b0b6bf;
  margin-top: 4px;
}

.snap-hint {
  font-size: 11px;
  color: #b45309;
  background: #fffbeb;
  border-radius: 4px;
  padding: 2px 6px;
  margin-top: 4px;
  display: inline-block;
}

.refund-note {
  font-size: 12px;
  line-height: 1.4;
  word-break: break-all;
}

.notice {
  display: flex;
  justify-content: space-between;
  align-items: center;
  border: 1px solid #fde2e2;
  background: #fef0f0;
  color: #c45656;
  border-radius: 8px;
  padding: 8px 14px;
  margin-bottom: 12px;
  font-size: 13px;
  cursor: pointer;
}

.notice.warn {
  border-color: #faecd8;
  background: #fdf6ec;
  color: #b88230;
  cursor: default;
}

.notice-link {
  text-decoration: underline;
  cursor: pointer;
}

.change-row {
  display: flex;
  align-items: center;
  gap: 28px;
  flex-wrap: wrap;
  border: 1px solid #eef0f3;
  border-radius: 8px;
  padding: 10px 16px;
  margin-bottom: 16px;
  background: #fafbfc;
}

.change-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.change-label {
  font-size: 12px;
  color: #6b7280;
}

.change-value {
  font-size: 18px;
  font-weight: 600;
}

.change-value.neutral {
  color: #1f2a37;
}

.change-value.up {
  color: #c45656;
}

.change-value.down {
  color: #529b2e;
}

.change-note {
  font-size: 12px;
  color: #909399;
  margin-left: auto;
}

.ver-row {
  display: flex;
  justify-content: space-between;
  gap: 16px;
}

.ver-name {
  font-size: 13px;
}

.ver-amount {
  font-size: 13px;
  font-weight: 600;
}

.ver-sub {
  font-size: 11px;
  color: #909399;
  margin-top: 2px;
}

.snap-tip {
  font-size: 12px;
  margin: 8px 0;
  line-height: 1.6;
}

/* ===== 渠道汇总（P0-2） ===== */

/* 金额与笔数共用一格：格子里两行比多两列好读，也不至于把表挤到横向滚动 */
.money {
  font-variant-numeric: tabular-nums;
}

.money-sub {
  margin-top: 2px;
  font-size: 11px;
  color: #9aa1ab;
}

/* 净额是主数字，加粗；负数（退的比收的多）才是真需要看一眼的信号 */
.net {
  font-weight: 600;
}

.money-neg {
  color: #c45656;
}

/* 待退：钱还在口袋里，但已经许出去了 —— 用琥珀色，不当错误也不当正常 */
.money-hold {
  color: #b88230;
}

.money-warn {
  color: #c45656;
  font-weight: 600;
}

.method-check {
  margin: 12px 0 0;
}

/* 合计行与未记录行：行是 el-table 渲染的，得用 :deep 才够得着 */
:deep(.method-total) {
  font-weight: 600;
}

:deep(.method-total td) {
  background: #fafbfc;
}

:deep(.method-unrecorded) td {
  background: #fffdf5;
}

.method-unrecorded-tip {
  margin: 12px 0 0;
  line-height: 1.6;
}

.arrow {
  margin: 0 6px;
  color: #909399;
}

.reason-missing {
  color: #f56c6c;
  font-size: 12px;
}

/* 工具栏右侧夹了一个纯文字，默认 stretch 会让它顶在按钮上方 */
.toolbar-right {
  align-items: center;
}

.updated {
  white-space: nowrap;
}
</style>
