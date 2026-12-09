<template>
  <div class="page-card">
    <div class="toolbar">
      <span class="muted">
        券是「模板」，发给人是「实例」。新建后是草稿，启用后才能发放；
        停发只影响新的发放，已经发出去的券照常可用
      </span>
      <div class="toolbar-right">
        <el-input
          v-model="keyword"
          placeholder="券名称"
          clearable
          style="width: 180px"
          @keyup.enter="reload"
        />
        <el-select v-model="status" placeholder="状态" clearable style="width: 120px" @change="reload">
          <el-option label="草稿" value="DRAFT" />
          <el-option label="进行中" value="ACTIVE" />
          <el-option label="已停发" value="STOPPED" />
        </el-select>
        <el-button @click="reload">查询</el-button>
        <el-button v-if="canManage" type="primary" @click="openForm()">新建优惠券</el-button>
      </div>
    </div>

    <el-table v-loading="loading" :data="rows" border size="small" style="width: 100%">
      <el-table-column prop="name" label="券名称" min-width="160">
        <template #default="{ row }">
          <div class="coupon-name">{{ row.name }}</div>
        </template>
      </el-table-column>
      <el-table-column label="内部备注" min-width="140">
        <template #default="{ row }">
          <span v-if="row.remark" class="muted">{{ row.remark }}</span>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="券面" min-width="170">
        <template #default="{ row }">
          <div>{{ row.deductionText }}</div>
          <div class="muted">{{ row.thresholdText }} · {{ row.scopeText || '全部商品' }}</div>
        </template>
      </el-table-column>
      <el-table-column label="有效期" min-width="150">
        <template #default="{ row }">{{ row.validRangeText }}</template>
      </el-table-column>
      <el-table-column label="发放进度" width="130" align="center">
        <template #default="{ row }">
          <div>{{ row.issuedQty }} / {{ row.totalQty || '不限' }}</div>
          <div class="muted">每人限领 {{ row.perUserLimit || '不限' }}</div>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="90" align="center">
        <template #default="{ row }">
          <el-tag :type="statusTag(row.status)" size="small">{{ row.statusLabel }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="230" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openRecords(row)">核销明细</el-button>
          <el-button
            v-if="canManage && norm(row.status) === 'ACTIVE'"
            link
            type="primary"
            @click="openGrant(row)"
          >发券</el-button>
          <el-button v-if="canManage" link type="primary" @click="openForm(row)">编辑</el-button>
          <el-button v-if="canManage" link type="primary" @click="toggleStatus(row)">
            {{ norm(row.status) === 'ACTIVE' ? '停发' : '启用' }}
          </el-button>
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

    <!-- 新建 / 编辑 -->
    <el-dialog v-model="formVisible" :title="form.id ? '编辑优惠券' : '新建优惠券'" width="620px">
      <el-form :model="form" label-width="110px" size="small">
        <el-form-item label="券名称" required>
          <el-input v-model="form.name" maxlength="50" placeholder="如：满 20 减 3" />
        </el-form-item>
        <el-form-item label="减免方式" required>
          <el-radio-group v-model="form.deductionMode" @change="onModeChange">
            <el-radio-button value="AMOUNT">满减 / 直减</el-radio-button>
            <el-radio-button value="RATE">折扣</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="门槛金额">
          <el-input-number v-model="form.thresholdYuan" :min="0" :precision="2" :step="1" />
          <span class="hint-inline">0 = 无门槛</span>
        </el-form-item>
        <template v-if="form.deductionMode === 'AMOUNT'">
          <el-form-item label="减免金额" required>
            <el-input-number v-model="form.discountYuan" :min="0.01" :precision="2" :step="1" />
          </el-form-item>
        </template>
        <template v-else>
          <el-form-item label="折扣率" required>
            <el-input-number v-model="form.discountPercent" :min="1" :max="99" :step="1" />
            <span class="hint-inline">90 = 9 折</span>
          </el-form-item>
          <el-form-item label="最高减">
            <el-input-number v-model="form.maxDiscountYuan" :min="0" :precision="2" :step="1" />
            <span class="hint-inline">留空 = 不封顶</span>
          </el-form-item>
        </template>
        <el-form-item label="适用范围">
          <el-radio-group v-model="form.scopeType">
            <el-radio-button value="ALL">全部商品</el-radio-button>
            <el-radio-button value="CATEGORY">指定分类</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item v-if="form.scopeType === 'CATEGORY'" label="商品分类">
          <el-checkbox-group v-model="form.scopeValues">
            <el-checkbox v-for="item in categories" :key="item.value" :value="item.value">
              {{ item.label }}
            </el-checkbox>
          </el-checkbox-group>
          <div class="hint-inline">
            抵扣基数只算这些分类的商品金额，不含配送费；混装单会提示「本单可用金额 ¥X」
          </div>
        </el-form-item>
        <el-form-item label="有效期类型" required>
          <el-radio-group v-model="form.validType" @change="onValidTypeChange">
            <el-radio-button value="RELATIVE">领取后生效</el-radio-button>
            <el-radio-button value="FIXED">固定起止日</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <template v-if="form.validType === 'RELATIVE'">
          <el-form-item label="领取后多少天生效">
            <el-input-number v-model="form.delayDays" :min="0" :max="365" :step="1" />
            <span class="hint-inline">
              0 = 领取即生效。延迟按天、可与「小时」组合：起点 = 领取时刻 + D 天
            </span>
          </el-form-item>
          <el-form-item label="有效时长" required>
            <el-radio-group v-model="form.durationUnit" style="margin-right: 12px">
              <el-radio-button value="DAY">天</el-radio-button>
              <el-radio-button value="HOUR">小时</el-radio-button>
            </el-radio-group>
            <el-input-number
              v-model="form.durationValue"
              :min="1"
              :max="form.durationUnit === 'HOUR' ? 168 : 365"
              :step="1"
            />
            <span class="hint-inline">
              按天：起点那天 00:00:00、终点第 N 天 23:59:59；按小时：从领到那一刻起算 N 小时（不减一秒）。
              延迟天数不占这段时长
            </span>
          </el-form-item>
        </template>
        <template v-else>
          <el-form-item label="开始时刻" required>
            <el-date-picker
              v-model="form.validStartAt"
              type="datetime"
              value-format="YYYY-MM-DDTHH:mm:ss"
              :default-time="startDefaultTime"
              placeholder="选择开始日期"
            />
          </el-form-item>
          <el-form-item label="结束时刻" required>
            <el-date-picker
              v-model="form.validEndAt"
              type="datetime"
              value-format="YYYY-MM-DDTHH:mm:ss"
              :default-time="endDefaultTime"
              placeholder="选择结束日期"
            />
            <span class="hint-inline">
              时刻默认 00:00:00 / 23:59:59（只改日期就是「那天结束前都能用」）。改到 15:00 就是那天下午三点截止。
              想提前收场请用「停发」—— 把结束时刻改到过去会被拒，因为之后发的券会立刻过期
            </span>
          </el-form-item>
        </template>
        <el-form-item label="发行总量">
          <el-input-number v-model="form.totalQty" :min="0" />
          <span class="hint-inline">0 = 不限（测试期建议填具体数）</span>
        </el-form-item>
        <el-form-item label="每人限领">
          <el-input-number v-model="form.perUserLimit" :min="0" />
          <span class="hint-inline">0 = 不限</span>
        </el-form-item>
        <el-form-item label="内部备注">
          <el-input v-model="form.remark" maxlength="200" placeholder="用户看不到" />
        </el-form-item>
        <el-form-item v-if="form.id">
          <span class="hint-inline">
            已经发出去过的券不能改门槛 / 减免 / 范围 —— 改了等于把用户手上那张券的金额也改了。
            名称、总量、限领、有效期可以改
          </span>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitForm">保存</el-button>
      </template>
    </el-dialog>

    <!-- 批量发券：直接列用户列表勾选，搜索只是附加筛选 -->
    <el-dialog v-model="grantVisible" title="发放优惠券" width="780px" @closed="onGrantClosed">
      <div class="hint-block">
        「{{ grantTarget.name }}」 · 一次最多 200 人。同一次提交重复点「发放」只会发一张，
        已达每人限领的会被跳过并逐条列出原因
      </div>

      <div class="grant-toolbar">
        <el-input
          v-model="userKeyword"
          placeholder="搜索昵称 / 手机号（可选）"
          clearable
          style="width: 220px"
          @input="onKeywordInput"
        />
        <el-select v-model="userAuditFilter" style="width: 160px" @change="loadUsers(1)">
          <el-option label="可发放（已通过）" value="approved" />
          <el-option label="全部状态" value="all" />
          <el-option label="待审核" value="pending" />
          <el-option label="已驳回" value="rejected" />
          <el-option label="已停用" value="disabled" />
        </el-select>
        <span class="grant-count">
          共 {{ userTotal }} 人 · 已选 <b class="picked-num">{{ selectedUsers.length }}</b> / 200
        </span>
      </div>

      <div v-if="selectedUsers.length" class="picked-row">
        <span class="picked-label">已选</span>
        <el-tag
          v-for="u in selectedUsers"
          :key="u.userId"
          closable
          size="small"
          type="info"
          @close="unpick(u)"
        >{{ pickedLabel(u) }}</el-tag>
        <el-button link type="danger" size="small" @click="clearPicked">清空</el-button>
      </div>

      <div v-if="userError" class="grant-error">
        {{ userError }}
        <el-button link type="primary" size="small" @click="loadUsers(userPage)">重试</el-button>
      </div>

      <el-table
        v-loading="userLoading"
        :data="userRows"
        row-key="userId"
        height="300"
        size="small"
        border
        style="width: 100%"
      >
        <el-table-column width="44" align="center">
          <template #header>
            <el-checkbox
              :model-value="pageAllChecked"
              :indeterminate="pageIndeterminate"
              :disabled="!pageSelectableCount || pageFull"
              @change="togglePage"
            />
          </template>
          <template #default="{ row }">
            <el-checkbox
              :model-value="isPicked(row.userId)"
              :disabled="!selectableUser(row)"
              @change="(checked) => togglePick(row, checked)"
            />
          </template>
        </el-table-column>
        <el-table-column label="昵称" min-width="140">
          <template #default="{ row }">
            {{ row.nickName || '未填昵称' }}
            <el-tag v-if="row.userType === 'merchant'" size="small" type="warning" effect="plain">商家</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="手机号" width="130">
          <template #default="{ row }">{{ row.phone || '无手机号' }}</template>
        </el-table-column>
        <el-table-column label="审核状态" min-width="150">
          <template #default="{ row }">
            <el-tag :type="auditTagType(row.auditStatus)" size="small">
              {{ auditText(row.auditStatus) }}
            </el-tag>
            <span v-if="row.auditStatus !== 'approved'" class="muted grant-reason">不能发</span>
            <span v-else-if="!isPicked(row.userId) && selectedUsers.length >= MAX_GRANT"
                  class="muted grant-reason">已满 200 人</span>
          </template>
        </el-table-column>
      </el-table>

      <div class="grant-pager">
        <el-pagination
          v-model:current-page="userPage"
          :page-size="userPageSize"
          :total="userTotal"
          layout="total, prev, pager, next"
          @current-change="loadUsers"
        />
      </div>
      <div class="hint-inline">
        默认只列「已审核通过」的账号；切到「全部状态」能看清谁不能发、为什么。
        翻页与换关键词都不会丢掉已勾选的人
      </div>
      <template #footer>
        <el-button @click="grantVisible = false">取消</el-button>
        <el-button
          type="primary"
          :loading="granting"
          :disabled="!selectedUsers.length"
          @click="submitGrant"
        >发放{{ selectedUsers.length ? '（' + selectedUsers.length + ' 人）' : '' }}</el-button>
      </template>
    </el-dialog>

    <!-- 核销明细（单模板） -->
    <el-drawer v-model="drawer" :title="drawerTitle" size="72%">
      <div v-if="stats" class="stats-row">
        <div class="stat"><div class="value">{{ stats.issued }}</div><div class="label">已发</div></div>
        <div class="stat"><div class="value">{{ stats.used }}</div><div class="label">已使用</div></div>
        <!-- 使用中单独成格：LOCKED 的券被订单占着、还没核销，混进「待用」商家看不出它到底能不能用 -->
        <div class="stat"><div class="value">{{ stats.locked }}</div><div class="label">使用中</div></div>
        <div class="stat"><div class="value">{{ stats.unused }}</div><div class="label">未使用</div></div>
        <div class="stat"><div class="value">{{ stats.expired }}</div><div class="label">已过期</div></div>
        <div class="stat"><div class="value">{{ stats.revoked }}</div><div class="label">已撤回</div></div>
        <div class="stat">
          <div class="value">{{ yuan(stats.discountTotal) }}</div><div class="label">让利额</div>
        </div>
      </div>
      <div class="drawer-toolbar">
        <el-select v-model="recordStatus" clearable placeholder="状态" style="width: 130px" @change="loadRecords">
          <el-option label="未使用" value="UNUSED" />
          <el-option label="使用中" value="LOCKED" />
          <el-option label="已使用" value="USED" />
          <el-option label="已过期" value="EXPIRED" />
          <el-option label="已撤回" value="REVOKED" />
        </el-select>
        <el-date-picker
          v-model="recordRange"
          type="daterange"
          value-format="YYYY-MM-DD"
          start-placeholder="领取开始"
          end-placeholder="领取结束"
          style="width: 260px"
          @change="loadRecords"
        />
        <el-button v-if="auth.has('prep.export')" @click="exportRecords">导出</el-button>
        <span class="muted">撤回只对「未使用」开放；撤回原因只在内部记录，不发给用户</span>
      </div>
      <el-table v-loading="recordLoading" :data="records.list" border size="small" style="width: 100%">
        <el-table-column label="归属用户" min-width="150">
          <template #default="{ row }">
            <div>{{ row.nickName || '未填昵称' }}</div>
            <div class="muted">{{ row.phone || '无手机号' }}</div>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="130" align="center">
          <template #default="{ row }">
            <el-tag :type="recordTag(row.status)" size="small">{{ row.statusLabel }}</el-tag>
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
        <el-table-column label="批次" min-width="140">
          <template #default="{ row }">
            <div>{{ row.batchNo || '—' }}</div>
            <div v-if="row.operatorName" class="muted">{{ row.operatorName }} 发放</div>
          </template>
        </el-table-column>
        <el-table-column label="退回" width="70" align="center">
          <template #default="{ row }">{{ row.releasedCount || 0 }}</template>
        </el-table-column>
        <el-table-column v-if="canManage" label="操作" width="90" fixed="right">
          <template #default="{ row }">
            <el-button v-if="norm(row.status) === 'UNUSED'" link type="danger" @click="onRevoke(row)">
              撤回
            </el-button>
          </template>
        </el-table-column>
      </el-table>
      <div class="pager">
        <el-pagination
          v-model:current-page="recordPage"
          :page-size="recordPageSize"
          :total="records.total"
          layout="total, prev, pager, next"
          @current-change="loadRecords"
        />
      </div>
    </el-drawer>
  </div>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import http from '../../api';
import { useAuthStore } from '../../stores/auth';
import { useDictStore } from '../../stores/dict';

const auth = useAuthStore();
const dict = useDictStore();

/** 券的建、发、撤都归 coupon.manage；只读账号隐藏这些按钮（服务端另有校验） */
const canManage = computed(() => auth.has('coupon.manage'));

const rows = ref([]);
const loading = ref(false);
const keyword = ref('');
const status = ref('');
const page = ref(1);
const pageSize = 20;
const total = ref(0);

/** 适用范围下拉：走字典的 options()，它已经转成 { value, label } 且按 sort 排好 */
const categories = computed(() => dict.options('combo_category'));

function load() {
  loading.value = true;
  http
    .get('/admin/coupon', {
      params: {
        status: status.value || undefined,
        keyword: keyword.value || undefined,
        page: page.value,
        pageSize,
      },
    })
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
  if (norm(value) === 'ACTIVE') {
    return 'success';
  }
  if (norm(value) === 'STOPPED') {
    return 'warning';
  }
  return 'info';
}

/* ==================== 新建 / 编辑 ==================== */

const formVisible = ref(false);
const saving = ref(false);
const form = ref({});

/**
 * 固定期券的时刻默认值（2.7.5 定：预填而不是留空）。
 *
 * 商家选完日期就直接保存了，旁边那行「默认 23:59:59」根本不会看；
 * 预填让「发出去的是什么」在保存前就可见，且不改变任何语义 —— 这两个值本来就是
 * 「那天结束前都能用」的含义。改到 15:00 才是「下午三点截止」。
 */
const startDefaultTime = new Date(2000, 0, 1, 0, 0, 0);
const endDefaultTime = new Date(2000, 0, 1, 23, 59, 59);

/**
 * 枚举值比较前统一转大写。
 *
 * 券域枚举（`AMOUNT` / `ACTIVE` / `RELATIVE` / `UNUSED`）在库、接口、常量里一律大写。
 * 但**回显不能只赌服务端**：一旦哪天两边的写法又岔开，`v-model` 匹配不上的表现是
 * 「三组单选一个都不选中」外加「有效期类型走进 `v-else`，N 天没有输入口」——
 * 全都不报错。这里统一转一次，把这类错挡在界面上。
 */
function norm(value) {
  return value == null ? '' : String(value).toUpperCase();
}

function blankForm() {
  return {
    id: null,
    name: '',
    deductionMode: 'AMOUNT',
    thresholdYuan: 0,
    discountYuan: 1,
    discountPercent: 90,
    maxDiscountYuan: null,
    scopeType: 'ALL',
    scopeValues: [],
    validType: 'RELATIVE',
    delayDays: 0,
    durationValue: 7,
    durationUnit: 'DAY',
    validStartAt: '',
    validEndAt: '',
    totalQty: 100,
    perUserLimit: 1,
    remark: '',
  };
}

function openForm(row) {
  if (!row) {
    form.value = blankForm();
    formVisible.value = true;
    return;
  }
  const deductionMode = norm(row.deductionMode) === 'RATE' ? 'RATE' : 'AMOUNT';
  const scopeType = norm(row.scopeType) === 'CATEGORY' ? 'CATEGORY' : 'ALL';
  const validType = norm(row.validType) === 'FIXED' ? 'FIXED' : 'RELATIVE';
  form.value = {
    id: row.id,
    name: row.name,
    deductionMode,
    thresholdYuan: (row.thresholdAmount || 0) / 100,
    discountYuan: row.discountAmount == null ? null : row.discountAmount / 100,
    discountPercent: row.discountPercent,
    maxDiscountYuan: row.maxDiscountAmount == null ? null : row.maxDiscountAmount / 100,
    scopeType,
    scopeValues: row.scopeValues ? row.scopeValues.split(',') : [],
    validType,
    // 相对期券丢了数值就成了「N 却不知道 N 是几」，回落到 7 而不是留空
    durationValue: row.durationValue || 7,
    durationUnit: norm(row.durationUnit) === 'HOUR' ? 'HOUR' : 'DAY',
    // 延迟天数缺失 = 领取即生效（v1.93 之前建的券全是这种），回落 0 而不是留空
    delayDays: Number(row.delayDays || 0),
    validStartAt: row.validStart || '',
    validEndAt: row.validEnd || '',
    totalQty: row.totalQty,
    perUserLimit: row.perUserLimit,
    remark: row.remark || '',
  };
  formVisible.value = true;
}

/** 切到「满减」时给个能直接保存的默认值：减免金额留空会被服务端拒掉 */
function onModeChange(mode) {
  if (mode === 'AMOUNT' && !form.value.discountYuan) {
    form.value.discountYuan = 1;
  }
}

/** 切到「领取后生效」时同理：数值留空会报「请填写有效时长」 */
function onValidTypeChange(type) {
  if (type === 'RELATIVE') {
    if (!form.value.durationValue) {
      form.value.durationValue = 7;
    }
    if (!form.value.durationUnit) {
      form.value.durationUnit = 'DAY';
    }
    if (form.value.delayDays === null || form.value.delayDays === undefined) {
      // 延迟留空 = 领取即生效，不是「没填所以报错」
      form.value.delayDays = 0;
    }
  }
}

/** 元 → 分。空值返回 null（表示「不填」，与填 0 是两件事） */
function cent(value) {
  if (value === null || value === undefined || value === '') {
    return null;
  }
  return Math.round(Number(value) * 100);
}

function submitForm() {
  const f = form.value;
  const payload = {
    name: f.name,
    deductionMode: f.deductionMode,
    thresholdAmount: cent(f.thresholdYuan) || 0,
    discountAmount: f.deductionMode === 'AMOUNT' ? cent(f.discountYuan) : null,
    discountPercent: f.deductionMode === 'RATE' ? f.discountPercent : null,
    maxDiscountAmount: f.deductionMode === 'RATE' ? cent(f.maxDiscountYuan) : null,
    scopeType: f.scopeType,
    scopeValues: f.scopeType === 'CATEGORY' ? (f.scopeValues || []).join(',') : null,
    totalQty: f.totalQty || 0,
    perUserLimit: f.perUserLimit || 0,
    validType: f.validType,
    // 固定期：直接传 ISO 时刻（picker 已按 YYYY-MM-DDTHH:mm:ss 格式化）
    validStart: f.validType === 'FIXED' ? (f.validStartAt || null) : null,
    validEnd: f.validType === 'FIXED' ? (f.validEndAt || null) : null,
    durationValue: f.validType === 'RELATIVE' ? f.durationValue : null,
    durationUnit: f.validType === 'RELATIVE' ? (f.durationUnit || 'DAY') : null,
    delayDays: f.validType === 'RELATIVE' ? f.delayDays || 0 : null,
    // 本期只有手动发；字段留着，将来加自动发只是多几个取值
    grantType: 'MANUAL',
    remark: f.remark,
  };
  saving.value = true;
  const req = f.id ? http.put('/admin/coupon/' + f.id, payload) : http.post('/admin/coupon', payload);
  req
    .then(() => {
      ElMessage.success(f.id ? '已保存' : '已新建，记得启用后再发放');
      formVisible.value = false;
      load();
    })
    .catch(() => {})
    .finally(() => {
      saving.value = false;
    });
}

function toggleStatus(row) {
  const next = norm(row.status) === 'ACTIVE' ? 'STOPPED' : 'ACTIVE';
  const tip = next === 'ACTIVE'
    ? '启用后才能发放'
    : '停发只影响新的发放，已经发出去的券照常可用；要把已发的收回来请用「撤回」';
  ElMessageBox.confirm(tip, next === 'ACTIVE' ? '启用这张券' : '停止发放').then(() => {
    http
      .post('/admin/coupon/' + row.id + '/status', { status: next })
      .then(() => load())
      .catch(() => {});
  });
}

/* ==================== 批量发券 ==================== */

/** 服务端 `MAX_GRANT_USERS` 同一个数：前端在勾选环节就拦住，别等提交后才 400 */
const MAX_GRANT = 200;
const userPageSize = 20;

const grantVisible = ref(false);
const granting = ref(false);
const grantTarget = ref({});
/**
 * 已选的人 —— 存**对象**而不是 id。
 *
 * 发券要显示「已选：张三、李四」，只有 id 的话翻页/换关键词之后
 * 商家就看不见自己到底选了谁，只能靠计数猜。
 */
const selectedUsers = ref([]);
const userRows = ref([]);
const userTotal = ref(0);
const userPage = ref(1);
const userLoading = ref(false);
/** 列表没出来时得说一句为什么：空白表格 + 一条通用提示，商家只会以为「系统里没人」 */
const userError = ref('');
const userKeyword = ref('');
/** 默认只看「已审核通过」—— 只有这种发得出去，列一堆发不了的等于让商家白点 */
const userAuditFilter = ref('approved');
/** 本次发放的批次号：打开弹框时定一次，重试复用 —— 同批同人只落一行 */
const batchNo = ref('');
let keywordTimer = null;

const AUDIT_LABELS = {
  approved: '已通过',
  pending: '待审核',
  rejected: '已驳回',
  disabled: '已停用',
};

function auditText(status) {
  return AUDIT_LABELS[status] || '未知';
}

function auditTagType(status) {
  if (status === 'approved') {
    return 'success';
  }
  if (status === 'pending') {
    return 'warning';
  }
  return status === 'rejected' ? 'danger' : 'info';
}

function openGrant(row) {
  grantTarget.value = row;
  selectedUsers.value = [];
  userRows.value = [];
  userTotal.value = 0;
  userKeyword.value = '';
  userAuditFilter.value = 'approved';
  batchNo.value = 'b' + Date.now();
  grantVisible.value = true;
  loadUsers(1);
}

/** 关弹窗时把挂着的 debounce 定时器掐掉，避免关掉后还发一个请求 */
function onGrantClosed() {
  if (keywordTimer) {
    clearTimeout(keywordTimer);
    keywordTimer = null;
  }
}

/**
 * 搜索是**附加筛选**，不是唯一入口：打开就列全量（默认已通过），
 * 想找人再输关键词。输入停下来 300ms 再查，免得每敲一个字打一个接口。
 */
function onKeywordInput() {
  if (keywordTimer) {
    clearTimeout(keywordTimer);
  }
  keywordTimer = setTimeout(() => loadUsers(1), 300);
}

function loadUsers(page = 1) {
  userLoading.value = true;
  userError.value = '';
  userPage.value = page;
  http
    // 走地址页那份「小程序用户」列表，不是 /admin/user/list：
    // 那份写死 user_type = customer（群成员审核口径），商家账号搜不到；
    // 这份顾客与商家一起出，行内带 userType，正好够发券选人用。
    .get('/admin/address/miniprogram/users', {
      params: {
        // 「全部状态」用 'all' 而不是空串：el-select 把 '' 当空值处理，
        // 会退回 placeholder 显示，看上去像「一个都没选」
        auditStatus: userAuditFilter.value === 'all' ? undefined : userAuditFilter.value,
        keyword: userKeyword.value || undefined,
        page,
        pageSize: userPageSize,
      },
    })
    .then((result) => {
      userRows.value = (result && result.list) || [];
      userTotal.value = (result && result.total) || 0;
    })
    .catch((err) => {
      userRows.value = [];
      userTotal.value = 0;
      // 这个列表接口挂的是 user.address / user.view：自定义角色只给了 coupon.manage 时会 403，
      // 不写清楚的话商家看到的就是一张空表，以为库里没人
      userError.value = (err && err.code === 403)
        ? '没有查看用户列表的权限，无法选人发券。请联系管理员给该账号加上「用户查看」权限'
        : '用户列表加载失败';
    })
    .finally(() => {
      userLoading.value = false;
    });
}

function isPicked(userId) {
  return selectedUsers.value.some((u) => u.userId === userId);
}

/** 已选标签的文案：昵称重名 / 没填昵称的情况不少，退回手机号，别一排「未填昵称」 */
function pickedLabel(user) {
  const name = user.nickName || user.phone || ('用户 ' + user.userId);
  return user.userType === 'merchant' ? name + '（商家）' : name;
}

/** 能不能勾：先看审核状态，再看是否已满 200（已勾上的行永远可取消） */
function selectableUser(row) {
  if (row.auditStatus !== 'approved') {
    return false;
  }
  return isPicked(row.userId) || selectedUsers.value.length < MAX_GRANT;
}

function togglePick(row, checked) {
  if (checked) {
    if (!selectableUser(row) || isPicked(row.userId)) {
      return;
    }
    selectedUsers.value = selectedUsers.value.concat([
      { userId: row.userId, nickName: row.nickName, phone: row.phone, userType: row.userType },
    ]);
    return;
  }
  selectedUsers.value = selectedUsers.value.filter((u) => u.userId !== row.userId);
}

function unpick(user) {
  selectedUsers.value = selectedUsers.value.filter((u) => u.userId !== user.userId);
}

function clearPicked() {
  selectedUsers.value = [];
}

/**
 * 本页「理论上能发」的行：只看审核状态。
 *
 * 这里**不看 200 上限** —— 若把上限也算进来，选满 200 之后本页就只剩「已选的」，
 * 全选框会显示成「本页全选」，看着像这页所有人都勾上了。
 */
const pageSelectableRows = computed(() => userRows.value.filter((row) => row.auditStatus === 'approved'));
const pageSelectableCount = computed(() => pageSelectableRows.value.length);
const pageFull = computed(() => selectedUsers.value.length >= MAX_GRANT);

const pageAllChecked = computed(() => pageSelectableCount.value > 0
  && pageSelectableRows.value.every((row) => isPicked(row.userId)));

const pageIndeterminate = computed(() => {
  const picked = pageSelectableRows.value.filter((row) => isPicked(row.userId)).length;
  return picked > 0 && picked < pageSelectableCount.value;
});

/**
 * 本页全选：只动本页的可发放账号，别页 / 别的关键词下已选的人原样保留。
 * 到 200 就截断 —— 不能因为点了「全选」就悄悄多发一批。
 */
function togglePage(checked) {
  const ids = new Set(pageSelectableRows.value.map((row) => row.userId));
  const rest = selectedUsers.value.filter((u) => !ids.has(u.userId));
  if (!checked) {
    selectedUsers.value = rest;
    return;
  }
  const room = MAX_GRANT - rest.length;
  if (room <= 0) {
    selectedUsers.value = rest;
    return;
  }
  const add = pageSelectableRows.value
    .filter((row) => !isPicked(row.userId))
    .slice(0, room)
    .map((row) => ({ userId: row.userId, nickName: row.nickName, phone: row.phone, userType: row.userType }));
  selectedUsers.value = rest.concat(add);
}

function submitGrant() {
  if (!selectedUsers.value.length) {
    ElMessage.warning('请选择要发放的用户');
    return;
  }
  if (selectedUsers.value.length > MAX_GRANT) {
    // 界面上已经拦到 200 了，这里只是兜底：真出现了也不该把请求发出去
    ElMessage.warning('一次最多发 ' + MAX_GRANT + ' 人');
    return;
  }
  granting.value = true;
  http
    .post('/admin/coupon/' + grantTarget.value.id + '/grant', {
      userIds: selectedUsers.value.map((u) => u.userId),
      batchNo: batchNo.value,
    })
    .then((result) => {
      const skipped = (result && result.skippedDetail) || [];
      const granted = (result && result.granted) || 0;
      if (granted) {
        ElMessage.success('已发放 ' + granted + ' 张');
      } else {
        ElMessage.warning('一张都没发出去');
      }
      // 跳过原因原样列出：只说「跳过 3 人」，商家会以为是系统抽风
      if (skipped.length) {
        ElMessageBox.alert(skipped.join('\n'), '这些人没有发出去', {
          customStyle: { whiteSpace: 'pre-line' },
        });
      }
      grantVisible.value = false;
      load();
    })
    .catch(() => {})
    .finally(() => {
      granting.value = false;
    });
}

/* ==================== 核销明细 ==================== */

const drawer = ref(false);
const drawerTitle = ref('');
const stats = ref(null);
const records = ref({ list: [], total: 0 });
const recordLoading = ref(false);
const recordStatus = ref('');
const recordRange = ref([]);
const recordPage = ref(1);
const recordPageSize = 20;
const recordCouponId = ref(null);

function openRecords(row) {
  recordCouponId.value = row.id;
  drawerTitle.value = '核销明细 · ' + row.name;
  recordStatus.value = '';
  recordRange.value = [];
  recordPage.value = 1;
  stats.value = null;
  drawer.value = true;
  loadRecords();
}

function recordParams() {
  const params = {
    page: recordPage.value,
    pageSize: recordPageSize,
    status: recordStatus.value || undefined,
  };
  if (recordRange.value && recordRange.value.length === 2) {
    params.startDate = recordRange.value[0];
    params.endDate = recordRange.value[1];
  }
  return params;
}

function loadRecords() {
  recordLoading.value = true;
  http
    .get('/admin/coupon/' + recordCouponId.value + '/records', { params: recordParams() })
    .then((result) => {
      stats.value = (result && result.stats) || null;
      records.value = (result && result.records) || { list: [], total: 0 };
    })
    .catch(() => {})
    .finally(() => {
      recordLoading.value = false;
    });
}

function exportRecords() {
  const params = Object.assign({ couponId: recordCouponId.value }, recordParams());
  delete params.page;
  delete params.pageSize;
  http
    .get('/admin/coupon/records/export', { params, responseType: 'blob' })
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

function onRevoke(row) {
  ElMessageBox.prompt('撤回原因必填，只在内部记录，不会发给用户', '撤回这张券', {
    inputPlaceholder: '如：发错了人',
    inputValidator: (value) => (value && value.trim() ? true : '请填写撤回原因'),
  }).then(({ value }) => {
    http
      .post('/admin/coupon/revoke', { itemId: row.id, reason: value.trim() })
      .then(() => {
        ElMessage.success('已撤回');
        loadRecords();
        load();
      })
      .catch(() => {});
  });
}

function recordTag(value) {
  if (norm(value) === 'USED') {
    return 'success';
  }
  if (norm(value) === 'LOCKED') {
    return 'warning';
  }
  if (norm(value) === 'EXPIRED' || norm(value) === 'REVOKED') {
    return 'info';
  }
  return '';
}

/* ==================== 展示辅助 ==================== */

function timeText(value) {
  return value ? String(value).replace('T', ' ').slice(0, 16) : '—';
}

/** 到期时刻精确到分钟：券的 expire_at 是秒级值，商家对账要看的是「几点几分」，不是「哪天」 */
function dateText(value) {
  if (!value) {
    return '—';
  }
  const text = String(value);
  return text.length >= 16 ? text.slice(0, 16).replace('T', ' ') : text.slice(0, 10);
}

function yuan(cent) {
  const value = Number(cent || 0) / 100;
  return '¥' + value.toFixed(2);
}

onMounted(() => {
  // 分类勾选项来自字典；load() 内部已做「加载过就不再发请求」
  dict.load();
  load();
});
</script>

<style scoped>
.coupon-name {
  word-break: break-all;
}

.muted {
  color: #909399;
  font-size: 12px;
  word-break: break-all;
}

.hint-inline {
  margin-left: 8px;
  color: #909399;
  font-size: 12px;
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

.stats-row {
  display: flex;
  gap: 8px;
  margin-bottom: 12px;
}

.stat {
  flex: 1;
  text-align: center;
  padding: 12px 0;
  background: #f7f8fa;
  border-radius: 6px;
}

.stat .value {
  font-size: 20px;
  font-weight: 600;
}

.stat .label {
  margin-top: 4px;
  font-size: 12px;
  color: #909399;
}

.drawer-toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
}

/* 发放弹窗：搜索 + 状态筛选 + 已选计数在同一行 */
.grant-toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 10px;
}

.grant-count {
  margin-left: auto;
  font-size: 13px;
  color: #606266;
}

.picked-num {
  color: #409eff;
}

/* 已选名单：跨页 / 换关键词已选的人要看得见，能逐个摘掉 */
.picked-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-bottom: 10px;
  padding: 8px 10px;
  background: #f7f8fa;
  border-radius: 6px;
}

.picked-label {
  font-size: 12px;
  color: #909399;
}

.grant-reason {
  margin-left: 6px;
  font-size: 12px;
}

.grant-pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 8px;
}

.grant-error {
  margin-bottom: 8px;
  font-size: 13px;
  color: #f56c6c;
}
</style>
