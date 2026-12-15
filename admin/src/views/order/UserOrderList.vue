<template>
  <div class="page-card">
    <div class="toolbar">
      <!-- 选人：弹框勾选，多选。昵称 / 手机号只是弹框里的搜索条件，不是页面上的必填项 ——
           操作人选人时手里通常只有「一次订 20 份那个」这类线索，给空输入框等于要求他先知道答案。
           候选走 /admin/order/users（挂 order.view），不复用用户模块的接口：
           那个要 user.view，本页只有 order.view，一点就 403 -->
      <div class="picked">
        <span class="muted">用户</span>
        <el-tag
          v-for="user in selectedUsers"
          :key="user.id"
          closable
          size="small"
          @close="removeSelected(user.id)"
        >
          {{ user.nickName || '未填昵称' }} {{ user.phone || '' }}
        </el-tag>
        <span v-if="!selectedUsers.length" class="muted">全部</span>
        <el-button link type="primary" @click="openPicker">选择用户</el-button>
      </div>
      <el-date-picker
        v-model="serveDateStart"
        type="date"
        value-format="YYYY-MM-DD"
        placeholder="供餐日起"
        style="width: 150px"
        @change="reload"
      />
      <el-date-picker
        v-model="serveDateEnd"
        type="date"
        value-format="YYYY-MM-DD"
        placeholder="供餐日止"
        style="width: 150px"
        @change="reload"
      />
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 140px" @change="reload">
        <el-option v-for="item in statusOptions" :key="item.value" :label="item.label" :value="item.value" />
      </el-select>
      <el-select
        v-model="payStatus"
        placeholder="全部收款状态"
        clearable
        style="width: 150px"
        @change="reload"
      >
        <el-option
          v-for="item in payStatusOptions"
          :key="item.value"
          :label="item.label"
          :value="item.value"
        />
      </el-select>
      <el-button type="primary" @click="reload">查询</el-button>
      <el-button @click="onReset">重置</el-button>
      <div class="toolbar-right">
        <span class="muted">共 {{ total }} 单</span>
      </div>
    </div>

    <!-- 默认不限用户与日期、按下单时间倒序：进来就是「最近发生了什么」。
         这一页是查询台，不是排产队列 —— 排产请去「订单管理」 -->
    <el-table v-loading="loading" :data="rows" border stripe>
      <el-table-column label="订单号" min-width="170">
        <template #default="{ row }">
          <span class="code">{{ row.order.orderNo }}</span>
        </template>
      </el-table-column>
      <el-table-column label="供餐日" width="115">
        <template #default="{ row }">{{ row.order.serveDate }}</template>
      </el-table-column>
      <el-table-column label="用户" min-width="150">
        <template #default="{ row }">
          <div>{{ row.userNickName || '未填昵称' }}</div>
          <div class="muted">{{ row.userPhone || '' }}</div>
        </template>
      </el-table-column>
      <el-table-column label="盒饭与份数" min-width="210">
        <template #default="{ row }">
          <div v-for="(item, index) in row.order.items" :key="index">
            {{ item.name }} × {{ item.qty }}
            <span v-if="item.specs && item.specs.length" class="muted">
              （{{ item.specs.map((s) => s.optionName).join('/') }}）
            </span>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="金额" width="105" align="right">
        <template #default="{ row }">
          <span class="price">¥{{ yuan(row.order.totalAmount) }}</span>
          <div v-if="row.order.discountAmount > 0" class="muted">
            券 −¥{{ yuan(row.order.discountAmount) }}
          </div>
        </template>
      </el-table-column>
      <el-table-column label="订单状态" width="100">
        <template #default="{ row }">
          <el-tag :type="row.order.statusTag || dict.tagType('order_status', row.order.status)" size="small">
            {{ row.order.statusLabel }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="收款状态" width="115">
        <template #default="{ row }">
          <el-tag
            :type="row.order.payStatusTag || dict.tagType('pay_status', row.order.payStatus)"
            size="small"
            effect="plain"
          >
            {{ row.order.payStatusLabel }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="下单时间" width="150">
        <template #default="{ row }">
          <span class="muted">{{ prettyTime(row.order.createdAt) }}</span>
        </template>
      </el-table-column>
      <!-- 列表**只有详情入口**，不放接单 / 收款 / 同意取消（v3.117 改）。
           这一页是「查账」，与「订单管理」那个操作台靠这一点分开：
           行内一旦有按钮，两个页面在视觉与手感上就没差别了，而它们的排序口径相反。
           三个动作放在详情抽屉底部 —— 那时人已经在看这一单的完整信息，点下去不会点错行 -->
      <el-table-column label="操作" width="80" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-pagination
      class="pager"
      layout="total, prev, pager, next"
      :total="total"
      :page-size="pageSize"
      :current-page="page"
      @current-change="onPageChange"
    />

    <!-- 详情：**三个动作只在这里**（v3.117）。列表是查账，抽屉才是操作台 ——
         打开抽屉时人已经看全了这一单（金额、收款状态、状态流转），点下去不会点错行。
         仍不给拒单 / 退款 / 推进 / 核销：那四个要附加信息、要资金出账、要扫码，
         一律回「订单管理」（判据见需求 4.29） -->
    <el-drawer v-model="detailVisible" title="订单详情" size="620px">
      <div v-if="detail">
        <el-descriptions :column="2" border>
          <el-descriptions-item label="订单号" :span="2">{{ detail.order.orderNo }}</el-descriptions-item>
          <el-descriptions-item label="供餐日">{{ detail.order.serveDate }}</el-descriptions-item>
          <el-descriptions-item label="下单时间">
            {{ prettyTime(detail.order.createdAt) }}
          </el-descriptions-item>
          <el-descriptions-item label="用户">{{ detail.userNickName || '未填昵称' }}</el-descriptions-item>
          <el-descriptions-item label="手机号">{{ detail.userPhone || '—' }}</el-descriptions-item>
          <el-descriptions-item label="取餐方式">
            {{ deliveryTypeLabel(detail.order.deliveryType) }}
          </el-descriptions-item>
          <el-descriptions-item label="取餐点 / 区域">
            {{ (detail.order.region && detail.order.region.name) || detail.order.pickupSlot || '—' }}
          </el-descriptions-item>
          <el-descriptions-item label="地址" :span="2">
            <span class="wrap">{{ addressText(detail.order) || '—' }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="订单状态">
            <el-tag :type="detail.order.statusTag || dict.tagType('order_status', detail.order.status)" size="small">
              {{ detail.order.statusLabel }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="收款状态">
            <el-tag
              :type="detail.order.payStatusTag || dict.tagType('pay_status', detail.order.payStatus)"
              size="small"
              effect="plain"
            >
              {{ detail.order.payStatusLabel }}
            </el-tag>
          </el-descriptions-item>
          <!--
            券：「应付金额」是券后价，光看它会把「用户明明下了 15 的单」当成录错。
            有券才多这一行，没券的单不摆一堆 ¥0.00（口径与订单管理详情一致）。
          -->
          <el-descriptions-item v-if="detail.order.discountAmount > 0" label="优惠券" :span="2">
            <div class="coupon-line">
              <b>{{ detail.order.couponName || '优惠券' }}</b>
              抵扣 ¥{{ yuan(detail.order.discountAmount) }}
              <span class="muted-coupon">
                原价 ¥{{ yuan(detail.order.originalAmount) }} → 应付 ¥{{ yuan(detail.order.totalAmount) }}
              </span>
            </div>
          </el-descriptions-item>
          <el-descriptions-item label="应付金额">¥{{ yuan(detail.order.totalAmount) }}</el-descriptions-item>
          <el-descriptions-item label="实收">
            {{ detail.order.receivedAmount == null ? '—' : '¥' + yuan(detail.order.receivedAmount) }}
          </el-descriptions-item>
          <el-descriptions-item label="备注" :span="2">
            <span class="wrap">{{ detail.order.remark || '—' }}</span>
          </el-descriptions-item>
        </el-descriptions>

        <div class="section-title">状态流转</div>
        <el-timeline v-if="logs.length">
          <el-timeline-item
            v-for="log in logs"
            :key="log.id"
            :timestamp="log.timeText"
            placement="top"
          >
            <div>{{ log.label }}</div>
            <div v-if="log.remark" class="muted wrap">{{ log.remark }}</div>
          </el-timeline-item>
        </el-timeline>
        <div v-else class="muted">暂无记录</div>
      </div>

      <template #footer>
        <div class="drawer-footer">
          <span class="muted">拒单、退款、推进完成、核销请回「订单管理」</span>
          <div>
            <el-button
              v-if="detail && canAccept(detail)"
              type="primary"
              @click="onAccept(detail)"
            >
              接单
            </el-button>
            <el-button v-if="detail && canPay(detail)" type="primary" @click="onPay(detail)">
              确认收款
            </el-button>
            <el-button
              v-if="detail && canApproveCancel(detail)"
              type="warning"
              @click="onApproveCancel(detail)"
            >
              同意取消
            </el-button>
          </div>
        </div>
      </template>
    </el-drawer>

    <!-- 选人弹框（v3.117）：候选是**全量用户**，昵称 / 手机号只是这里的过滤条件。
         多选、跨页保留、单选行不额外校验 —— 筛出来的是一批人，不是一个人 -->
    <el-dialog v-model="pickerVisible" title="选择用户" width="760px">
      <div class="picker-bar">
        <el-input
          v-model="pickerKeyword"
          placeholder="昵称或手机号（可留空，留空列出全部）"
          clearable
          style="width: 260px"
          @keyup.enter="searchUsers"
          @clear="searchUsers"
        />
        <el-button type="primary" @click="searchUsers">搜索</el-button>
        <span class="muted">已选 {{ draftPicked.size }} 人</span>
      </div>
      <el-table
        ref="pickTable"
        v-loading="pickerLoading"
        :data="candidates"
        height="360"
        row-key="id"
        @selection-change="onPickChange"
      >
        <el-table-column type="selection" width="46" reserve-selection />
        <el-table-column label="用户" min-width="200">
          <template #default="{ row }">
            <div>
              {{ row.nickName || '未填昵称' }}
              <el-tag v-if="row.userType === 'merchant'" size="small" type="info">商家账号</el-tag>
            </div>
            <div class="muted">{{ row.phone || '无手机号' }}</div>
          </template>
        </el-table-column>
        <!-- 订单数与最近下单日比名字更能认人：昵称会重名、手机号只记得尾号时，
             「订了 20 份、上周三」是唯一能对上的线索。0 单也有意义 —— 这人确实没订过 -->
        <el-table-column label="订单数" width="90" align="right">
          <template #default="{ row }">
            <span :class="{ muted: !row.orderCount }">{{ row.orderCount }} 单</span>
          </template>
        </el-table-column>
        <el-table-column label="最近下单" width="140">
          <template #default="{ row }">
            <span class="muted">{{ row.lastOrderAt || '从未下单' }}</span>
          </template>
        </el-table-column>
      </el-table>
      <el-pagination
        class="pager"
        layout="total, prev, pager, next"
        :total="pickerTotal"
        :page-size="pickerPageSize"
        :current-page="pickerPage"
        @current-change="onPickerPageChange"
      />
      <template #footer>
        <el-button @click="clearSelected">清空已选</el-button>
        <el-button @click="pickerVisible = false">取消</el-button>
        <el-button type="primary" @click="confirmPick">确定</el-button>
      </template>
    </el-dialog>

    <!-- 确认收款：必须选一次方式。现金单用户不点按钮，不补选就永远没有方式值 -->
    <el-dialog v-model="payVisible" title="确认收款" width="420px">
      <div class="pay-row">
        <span class="pay-label">应收</span>
        <span class="price">¥{{ yuan(payReceivable) }}</span>
      </div>
      <div class="pay-row">
        <span class="pay-label">收款方式</span>
        <el-select v-model="payMethodValue" placeholder="请选择" style="width: 200px">
          <el-option
            v-for="item in payMethodOptions"
            :key="item.value"
            :label="item.label"
            :value="item.value"
          />
        </el-select>
      </div>
      <div class="pay-row">
        <span class="pay-label">实收金额</span>
        <el-input-number v-model="payReceivedYuan" :min="0" :precision="2" :step="1" style="width: 200px" />
      </div>
      <div v-if="payDiff !== 0" class="pay-diff">
        {{ payDiff > 0 ? '多收' : '少收' }} ¥{{ yuan(Math.abs(payDiff)) }}，会记入收付差额
      </div>
      <template #footer>
        <el-button @click="payVisible = false">取消</el-button>
        <el-button type="primary" :loading="paySubmitting" @click="submitPay">确认收款</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { computed, nextTick, onMounted, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import http from '../../api';
import { useAuthStore } from '../../stores/auth';
import { useDictStore } from '../../stores/dict';

const auth = useAuthStore();
const dict = useDictStore();

/** 字典没加载出来时的兜底；加载完成后以字典为准（商家可改显示名与顺序） */
const STATUS = [
  { value: 'pending_accept', label: '待接单' },
  { value: 'accepted', label: '已接单' },
  { value: 'ready', label: '待取餐' },
  { value: 'completed', label: '已完成' },
  { value: 'cancelled', label: '已取消' },
  { value: 'rejected', label: '已拒单' },
];
const PAY_STATUS = [
  { value: 'unpaid', label: '未收款' },
  { value: 'claimed', label: '用户声称已付款' },
  { value: 'paid', label: '已收款' },
  { value: 'refunding', label: '待退款' },
  { value: 'refunded', label: '已退款' },
];
const PAY_METHOD = [
  { value: 'wechat', label: '微信' },
  { value: 'alipay', label: '支付宝' },
  { value: 'cash', label: '现金' },
];

const statusOptions = computed(() => dict.options('order_status', STATUS));
const payStatusOptions = computed(() => dict.options('pay_status', PAY_STATUS));
const payMethodOptions = computed(() => dict.options('pay_method', PAY_METHOD));

/* 默认全空：不限用户、不限日期 —— 这一页的问题就是「最近发生了什么」 */
const serveDateStart = ref('');
const serveDateEnd = ref('');
const status = ref('');
const payStatus = ref('');

/* 已选用户（多选）。昵称 / 手机号只用于筛选区的 chip 展示，真正的筛选值是 id 列表 */
const selectedUsers = ref([]);

const rows = ref([]);
const total = ref(0);
const page = ref(1);
const pageSize = 20;
const loading = ref(false);

const detailVisible = ref(false);
const detail = ref(null);
const logs = ref([]);

/* ---------------- 选人弹框 ----------------
 * 候选是**全量用户**，不是「只列下过单的人」：没下过单的人选出来是一张空表，
 * 但那张空表本身就是答案（「这人确实没订过」）。
 * 弹框内的搜索框只过滤候选列表，不是页面上的必填项 —— 操作人选人时手里
 * 通常只有「一次订 20 份那个」这类线索，给一个空输入框等于要求他先知道答案。
 */
const pickerVisible = ref(false);
const pickerKeyword = ref('');
const pickerLoading = ref(false);
const candidates = ref([]);
const pickerTotal = ref(0);
const pickerPage = ref(1);
const pickerPageSize = 10;
const pickTable = ref(null);

/* 弹框里的「草稿选择」：跨页保留，点「确定」才写回 selectedUsers。
 * 不直接改 selectedUsers，是为了让「取消」真的等于什么都没发生 */
const draftPicked = ref(new Map());
/* 批量回填勾选时会触发 selection-change，用它挡住，否则会把刚加上的又删掉 */
let syncingSelection = false;

function yuan(cents) {
  return (Number(cents || 0) / 100).toFixed(2);
}

function centOf(yuanValue) {
  if (yuanValue === null || yuanValue === undefined || yuanValue === '') {
    return 0;
  }
  return Math.round(Number(yuanValue) * 100);
}

/** 后端给的是 `yyyy-MM-dd HH:mm:ss`，这里只做展示，不重新格式化日期口径 */
function prettyTime(value) {
  return value ? String(value).replace('T', ' ').slice(0, 16) : '—';
}

function deliveryTypeLabel(value) {
  return dict.label('delivery_type', value, value === 'delivery' ? '配送' : '自取');
}

function addressText(order) {
  const addr = order.address;
  if (!addr) {
    return '';
  }
  // 字段名以 OrderView 的 AddressSnapshot 为准（regionName / detail），
  // 不是 region —— 与「订单管理」详情抽屉保持同一套取值
  return [addr.contactName, addr.phone || '未留电话', addr.regionName, addr.detail]
    .filter(Boolean)
    .join(' ');
}

function load() {
  loading.value = true;
  http
    .get('/admin/order/user-list', {
      params: {
        // 多选：逗号分隔。一个都没选就不传，后端空集合正好等于「不限」
        userIds: selectedUsers.value.length
          ? selectedUsers.value.map((user) => user.id).join(',')
          : undefined,
        serveDateStart: serveDateStart.value || undefined,
        serveDateEnd: serveDateEnd.value || undefined,
        status: status.value || undefined,
        payStatus: payStatus.value || undefined,
        page: page.value,
        pageSize,
      },
    })
    .then((result) => {
      rows.value = result.list || [];
      total.value = result.total || 0;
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

function onReset() {
  selectedUsers.value = [];
  serveDateStart.value = '';
  serveDateEnd.value = '';
  status.value = '';
  payStatus.value = '';
  reload();
}

function onPageChange(next) {
  page.value = next;
  load();
}

/* ---------------- 选人 ----------------
 * 只在一处生效：点「确定」才写回 selectedUsers 并重查。
 * 筛选区显示 chip，是让操作人**看得见自己筛了谁** —— 多选最容易出的错是
 * 「以为筛了 3 个人，其实还留着上次选的第 4 个」
 */

function openPicker() {
  draftPicked.value = new Map(selectedUsers.value.map((user) => [user.id, user]));
  pickerKeyword.value = '';
  pickerPage.value = 1;
  pickerVisible.value = true;
  loadCandidates();
}

function loadCandidates() {
  pickerLoading.value = true;
  http
    .get('/admin/order/users', {
      params: {
        keyword: pickerKeyword.value || undefined,
        page: pickerPage.value,
        pageSize: pickerPageSize,
      },
    })
    .then((result) => {
      candidates.value = result.list || [];
      pickerTotal.value = result.total || 0;
      // 等表格渲染完再回填勾选，否则 toggleRowSelection 找不到这些行
      nextTick(syncSelection);
    })
    .catch(() => {})
    .finally(() => {
      pickerLoading.value = false;
    });
}

function syncSelection() {
  if (!pickTable.value) {
    return;
  }
  syncingSelection = true;
  candidates.value.forEach((row) => {
    pickTable.value.toggleRowSelection(row, draftPicked.value.has(row.id));
  });
  syncingSelection = false;
}

/** 只处理「当前页」的勾选：跨页时上一页的选择要原样留着 */
function onPickChange(selected) {
  if (syncingSelection) {
    return;
  }
  const pageIds = new Set(candidates.value.map((row) => row.id));
  pageIds.forEach((id) => draftPicked.value.delete(id));
  selected.forEach((row) => draftPicked.value.set(row.id, row));
}

function onPickerPageChange(next) {
  pickerPage.value = next;
  loadCandidates();
}

function searchUsers() {
  pickerPage.value = 1;
  loadCandidates();
}

function clearSelected() {
  draftPicked.value = new Map();
  syncSelection();
}

function confirmPick() {
  selectedUsers.value = [...draftPicked.value.values()];
  pickerVisible.value = false;
  reload();
}

/** 筛选区 chip 上的 ×：立刻生效，不再进弹框确认 */
function removeSelected(id) {
  selectedUsers.value = selectedUsers.value.filter((user) => user.id !== id);
  reload();
}

/* ---------------- 详情里的操作（v3.117 从列表挪进来） ----------------
 * 只放「单笔、可当场判定、不直接产生资金流出」的三个动作。
 * 拒单（要填原因 + 触发份数释放/券结算/通知）、退款（资金出账）、
 * 推进完成（批量才有意义）、核销（要扫码）一律回「订单管理」。
 *
 * **为什么不在列表行内**：这一页是查账，与「订单管理」靠「行内有没有按钮」分开。
 * 行内一旦有按钮，两个页面手感就没差别了，而它们的排序口径正好相反
 * （排产队列 vs 下单时间倒序），点错页面就会按错顺序处理。
 * 抽屉里人已经看全了这一单（金额、收款状态、状态流转），点下去不会点错行。
 */

function canAccept(row) {
  return row.order.status === 'pending_accept' && auth.has('order.accept');
}

function canPay(row) {
  return (
    auth.has('order.payment') &&
    (row.order.payStatus === 'unpaid' || row.order.payStatus === 'claimed') &&
    row.order.status !== 'cancelled' &&
    row.order.status !== 'rejected'
  );
}

function canApproveCancel(row) {
  return Boolean(row.order.cancelRequested) && auth.has('order.accept');
}

function onAccept(row) {
  ElMessageBox.confirm(`确认接单？订单号 ${row.order.orderNo}`, '接单', { type: 'warning' })
    .then(() => {
      http
        .post('/admin/order/accept', { orderIds: [row.order.orderId] })
        .then(() => {
          ElMessage.success('已接单');
          afterAction(row.order.orderId);
        })
        .catch(() => {});
    })
    .catch(() => {});
}

function onApproveCancel(row) {
  ElMessageBox.prompt('同意取消会释放份数并进入退款流程。备注可不填。', '同意取消', {
    inputPlaceholder: '备注（可选）',
  })
    .then(({ value }) => {
      http
        .post('/admin/order/cancel-request', {
          orderId: row.order.orderId,
          approve: true,
          remark: value || null,
        })
        .then(() => {
          ElMessage.success('已处理');
          afterAction(row.order.orderId);
        })
        .catch(() => {});
    })
    .catch(() => {});
}

/* ---------------- 确认收款 ---------------- */

const payVisible = ref(false);
const paySubmitting = ref(false);
const payTargetId = ref(null);
const payReceivable = ref(0);
const payMethodValue = ref('');
const payReceivedYuan = ref(0);

const payDiff = computed(() => centOf(payReceivedYuan.value) - payReceivable.value);

function onPay(row) {
  const order = row.order;
  payTargetId.value = order.orderId;
  payReceivable.value = order.totalAmount || 0;
  // 只有「用户声称已付款」才有申报值可带出；申报的方式若已停用则不预选
  const claimed = order.payStatus === 'claimed' ? order.payMethod || '' : '';
  payMethodValue.value = payMethodOptions.value.some((item) => item.value === claimed) ? claimed : '';
  payReceivedYuan.value = (order.totalAmount || 0) / 100;
  payVisible.value = true;
}

function submitPay() {
  if (!payMethodValue.value) {
    ElMessage.warning('请选择收款方式');
    return;
  }
  const received = centOf(payReceivedYuan.value);
  const diff = received - payReceivable.value;
  paySubmitting.value = true;
  http
    .post('/admin/order/payment', {
      orderId: payTargetId.value,
      action: 'confirm',
      payMethod: payMethodValue.value,
      receivedAmount: received,
    })
    .then(() => {
      // 有差额时说一句：否则第二天在对账页看到「收付差额」会以为是系统算错
      if (diff === 0) {
        ElMessage.success('已确认收款');
      } else if (diff > 0) {
        ElMessage.success('已确认收款，多收 ¥' + yuan(diff) + ' 记入收付差额');
      } else {
        ElMessage.warning('已确认收款，少收 ¥' + yuan(-diff) + ' 记入收付差额');
      }
      payVisible.value = false;
      afterAction(payTargetId.value);
    })
    .catch(() => {})
    .finally(() => {
      paySubmitting.value = false;
    });
}

/* ---------------- 详情 ---------------- */

function openDetail(row) {
  // 先用列表数据填上，抽屉立刻有内容；随后再拉一次最新状态
  detail.value = row;
  logs.value = [];
  detailVisible.value = true;
  refreshDetail(row.order.orderId);
  loadLogs(row.order.orderId);
}

/**
 * 操作成功后：刷新抽屉里的这一单 + 刷新列表。
 *
 * <p>**筛选与页码都不动** —— 处理一条就被踢回首页是这一页最难用的地方。
 * 抽屉要单独重拉：筛选「待接单」时接完单，这单会从列表里消失，
 * 但抽屉还开着，不能让它继续显示旧状态。
 */
function afterAction(orderId) {
  load();
  if (detailVisible.value) {
    refreshDetail(orderId);
    loadLogs(orderId);
  }
}

function refreshDetail(orderId) {
  http
    .get('/admin/order/detail', { params: { orderId } })
    .then((row) => {
      // 抽屉在操作期间被关掉 / 换了另一单，就别把结果盖上去
      if (detailVisible.value && detail.value && detail.value.order.orderId === orderId) {
        detail.value = row;
      }
    })
    .catch(() => {});
}

function loadLogs(orderId) {
  http
    .get('/admin/order/status-log', { params: { orderId } })
    .then((list) => {
      logs.value = (list || []).map((log) => ({
        id: log.id,
        // 有前状态就说「变成了什么」，下单这类没有前状态用动作名，
        // 直接取 toStatusLabel 会显示成「待接单」，看着像还没下单
        label: log.fromStatusLabel ? log.toStatusLabel : log.actionLabel,
        timeText: prettyTime(log.createdAt),
        remark: log.remark || '',
      }));
    })
    .catch(() => {});
}

onMounted(() => {
  load();
});
</script>

<style scoped>
.wrap {
  word-break: break-all;
}

.pager {
  margin-top: 16px;
  justify-content: flex-end;
}

.section-title {
  margin: 22px 0 12px;
  font-weight: 600;
}

.pay-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 16px;
}

.pay-label {
  color: #606266;
}

.pay-diff {
  color: #d97600;
  font-size: 13px;
}

/* 筛选区的已选用户：多选时最容易出的错是「以为筛了 3 个人，其实还留着上次选的第 4 个」，
   所以选中的必须一直显示着，而不是收进一个「已选 N 人」的数字里 */
.picked {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  max-width: 420px;
}

.picker-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 12px;
}

.drawer-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

/* 券信息：一行主文案 + 一句小字解释「为什么应付比原价少」，不新开一行把抽屉撑高 */
.muted-coupon {
  margin-left: 8px;
  font-size: 12px;
  color: #909399;
  word-break: break-all;
}
</style>
