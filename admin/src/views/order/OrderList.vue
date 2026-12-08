<template>
  <div class="page-card">
    <div class="toolbar">
      <el-date-picker
        v-model="serveDate"
        type="date"
        value-format="YYYY-MM-DD"
        placeholder="供餐日"
        :clearable="false"
        style="width: 150px"
        @change="reload"
      />
      <el-select v-model="status" placeholder="全部状态" clearable style="width: 140px" @change="reload">
        <el-option
          v-for="item in statusOptions"
          :key="item.value"
          :label="item.label"
          :value="item.value"
        />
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
      <el-input
        v-model="keyword"
        placeholder="昵称或手机号"
        clearable
        style="width: 180px"
        @keyup.enter="reload"
        @clear="reload"
      />
      <!-- 申请取消的单要一眼能挑出来：以前只有「收款」列下一行灰字，扫一遍就漏掉了。
           数量来自列表接口的 total（连库算，与工作台「待处理取消申请」同一口径） -->
      <el-button :type="cancelOnly ? 'warning' : ''" plain @click="toggleCancelOnly">
        待处理申请（{{ pendingCancelCount }}）
      </el-button>
      <el-button @click="reload">查询</el-button>
      <div class="toolbar-right">
        <el-button v-if="auth.has('order.accept')" @click="proxyVisible = true">代客下单</el-button>
        <el-button
          v-if="auth.has('order.accept')"
          type="primary"
          :disabled="selected.length === 0"
          :loading="accepting"
          @click="onBatchAccept"
        >
          批量接单（{{ selected.length }}）
        </el-button>
        <!-- 批量拒单（v1.53 / F-J11）：整批共用一条原因，逐单走单笔拒单同一条路径 -->
        <el-button
          v-if="auth.has('order.accept')"
          type="danger"
          plain
          :disabled="selected.length === 0"
          :loading="rejecting"
          @click="openBatchReject"
        >
          批量拒单（{{ selected.length }}）
        </el-button>
      </div>
    </div>

    <el-table
      v-loading="loading"
      :data="rows"
      border
      size="small"
      style="width: 100%"
      @selection-change="onSelectionChange"
    >
      <el-table-column type="selection" width="44" :selectable="canSelect" />
      <el-table-column label="订单号" width="150">
        <template #default="{ row }">
          <div>{{ row.order.orderNo }}</div>
          <el-tag v-if="row.order.stockReleased" type="danger" size="small">份数已释放</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="顾客" width="130">
        <template #default="{ row }">
          <div>{{ row.userNickName || '未填昵称' }}</div>
          <div class="muted">{{ row.userPhone || '无手机号' }}</div>
        </template>
      </el-table-column>
      <el-table-column label="盒饭" min-width="200">
        <template #default="{ row }">
          <div v-for="item in row.order.items" :key="item.comboId + item.name">
            {{ item.name }} × {{ item.qty }}
            <span v-if="item.specs && item.specs.length" class="muted">
              （{{ item.specs.map((s) => s.optionName).join('/') }}）
            </span>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="备注" min-width="150">
        <template #default="{ row }">
          <!-- 整单备注要传到后厨与配送，列表里就该看得见，而不是点进详情才知道 -->
          <span v-if="row.order.remark" class="remark-text">{{ row.order.remark }}</span>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="取餐方式" width="110">
        <template #default="{ row }">
          {{ deliveryTypeLabel(row.order.deliveryType) }}
          <div class="muted" v-if="row.order.deliveryType === 'delivery'">
            {{ (row.order.region && row.order.region.name) || '' }}
          </div>
          <div class="muted" v-else>{{ row.order.pickupSlot || '' }}</div>
        </template>
      </el-table-column>
      <el-table-column label="金额" width="100" align="right">
        <template #default="{ row }">
          <span class="price">¥{{ yuan(row.order.totalAmount) }}</span>
          <!-- 券后应付：不标出来，商家会拿原价去核账，以为少记了钱 -->
          <div v-if="row.order.discountAmount > 0" class="muted">
            券 −¥{{ yuan(row.order.discountAmount) }}
          </div>
        </template>
      </el-table-column>
      <el-table-column label="订单状态" width="100">
        <template #default="{ row }">
          <el-tag :type="statusType(row.order)" size="small">
            {{ row.order.statusLabel }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="取消申请" width="176">
        <template #default="{ row }">
          <template v-if="row.order.cancelRequested">
            <el-tag type="warning" size="small">申请取消</el-tag>
            <div class="cancel-reason" :title="row.order.cancelRequest?.reason || '未填原因'">
              {{ row.order.cancelRequest?.reason || '未填原因' }}
            </div>
            <!-- 拖了多久要写出来：只标「申请中」，商家无法判断哪单已经在等第两天 -->
            <div class="muted">已等 {{ waitedLabel(row.order.cancelRequestedAt) }}</div>
          </template>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="收款" width="120">
        <template #default="{ row }">
          <el-tag :type="payType(row.order)" size="small" effect="plain">
            {{ row.order.payStatusLabel }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="取餐码" width="90" align="center">
        <template #default="{ row }">
          <span v-if="row.order.pickupCode" class="code">{{ row.order.pickupCode }}</span>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="150" fixed="right">
        <template #default="{ row }">
          <el-button
            v-if="row.order.status === 'pending_accept' && auth.has('order.accept')"
            link
            type="primary"
            @click="onAccept(row)"
          >
            接单
          </el-button>
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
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

    <!-- 详情抽屉 -->
    <el-drawer v-model="drawer" title="订单详情" size="520px">
      <div v-if="detail">
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="订单号">{{ detail.order.orderNo }}</el-descriptions-item>
          <el-descriptions-item label="供餐日">{{ detail.order.serveDate }}</el-descriptions-item>
          <el-descriptions-item label="顾客">{{ detail.userNickName || '未填昵称' }}</el-descriptions-item>
          <el-descriptions-item label="本单联系电话">
            {{ detail.contactPhone || '未留电话' }}
            <el-button v-if="detail.contactPhone" link type="primary" size="small" @click="callCustomer">联系顾客</el-button>
          </el-descriptions-item>
          <el-descriptions-item label="订单状态">{{ detail.order.statusLabel }}</el-descriptions-item>
          <el-descriptions-item label="收款状态">{{ detail.order.payStatusLabel }}</el-descriptions-item>
          <el-descriptions-item label="收款方式">{{ detail.order.payMethodLabel || '未申报' }}</el-descriptions-item>
          <!--
            券（v3.91）：「合计」一栏此后是券后应付，光看它会把「用户明明下了 15 的单」当成录错。
            有券才多这一行，没券的单不摆一堆 ¥0.00。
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
          <!-- 实收与应收不一致才出现：一致时它就是合计，再摆一行是重复 -->
          <el-descriptions-item
            v-if="detail.order.receivedAmount != null && detail.order.receivedAmount !== detail.order.totalAmount"
            label="实收金额"
            :span="2"
          >
            <b>¥{{ yuan(detail.order.receivedAmount) }}</b>
            <span class="muted-coupon">
              {{ detail.order.receivedAmount > detail.order.totalAmount ? '多收' : '少收' }}
              ¥{{ yuan(Math.abs(detail.order.receivedAmount - detail.order.totalAmount)) }}，
              已记入对账页的「收付差额」
            </span>
          </el-descriptions-item>
          <!--
            退款留痕（v3.71）：只说「退了 80 元」等于把后续核对全推给退款台账。
            金额 / 方式 / 原因 / 时间 / 经办人五项齐了，详情页才能独立支撑一次复盘。
            未退款状态整块不渲染 —— 不要拿「已退款」去补默认值，那会把「没退过」
            显示成「退了但没记方式」。
          -->
          <el-descriptions-item
            v-if="detail.order.payStatus === 'refunded'"
            label="退款信息"
            :span="2"
          >
            <div>
              实退 ¥{{ yuan(detail.order.refundAmount ?? detail.order.totalAmount) }}
              <span
                v-if="
                  detail.order.refundAmount != null &&
                  detail.order.refundAmount < detail.order.totalAmount
                "
                class="muted"
              >
                （订单合计 ¥{{ yuan(detail.order.totalAmount) }}，差额不退）
              </span>
            </div>
            <div class="muted">
              {{ detail.order.refundMethodLabel || '方式未记录' }}
              · {{ detail.order.refundReasonLabel || '原因未记录' }}
              <template v-if="detail.order.refundedAt">· {{ fmtTime(detail.order.refundedAt) }}</template>
              <template v-if="detail.order.refundOperatorName">· 经办 {{ detail.order.refundOperatorName }}</template>
            </div>
            <div v-if="detail.order.refundRemark" class="muted">备注：{{ detail.order.refundRemark }}</div>
          </el-descriptions-item>
          <el-descriptions-item label="取餐码">{{ detail.order.pickupCode || '—' }}</el-descriptions-item>
          <el-descriptions-item label="取餐时段">{{ detail.order.pickupSlot || '—' }}</el-descriptions-item>
          <el-descriptions-item label="取餐方式" :span="2">
            {{ deliveryTypeLabel(detail.order.deliveryType) }}
          </el-descriptions-item>
          <el-descriptions-item v-if="detail.order.address" label="收货信息" :span="2">
            {{ detail.order.address.contactName }} {{ detail.order.address.phone || '未留电话' }}<br />
            {{ detail.order.address.regionName }} {{ detail.order.address.detail }}
          </el-descriptions-item>
          <el-descriptions-item label="备注" :span="2">{{ detail.order.remark || '—' }}</el-descriptions-item>
          <el-descriptions-item v-if="detail.order.rejectReason" label="拒单原因" :span="2">
            {{ detail.order.rejectReason }}
          </el-descriptions-item>
          <el-descriptions-item v-if="detail.order.cancelRequest" label="取消申请" :span="2">
            用户原因：{{ detail.order.cancelRequest.reason || '未填原因' }}
            <div class="muted">
              提交于 {{ detail.order.cancelRequest.appliedAt || '—' }}
              <template v-if="detail.order.cancelRequest.result">
                · 处理结果：{{ cancelResultLabel(detail.order.cancelRequest.result) }}
              </template>
              <template v-if="detail.order.cancelRequest.handledAt">
                · 处理于 {{ detail.order.cancelRequest.handledAt }}
              </template>
              <template v-if="detail.order.cancelRequest.remark">
                · 处理备注：{{ detail.order.cancelRequest.remark }}
              </template>
            </div>
          </el-descriptions-item>
        </el-descriptions>

        <el-table :data="detail.order.items" size="small" border style="margin-top: 14px">
          <el-table-column prop="name" label="盒饭" min-width="140" />
          <el-table-column label="规格" min-width="120">
            <template #default="{ row }">
              {{ (row.specs || []).map((s) => s.optionName).join(' / ') || '—' }}
            </template>
          </el-table-column>
          <el-table-column prop="qty" label="份数" width="70" align="center" />
          <el-table-column label="小计" width="90" align="right">
            <template #default="{ row }">¥{{ yuan(row.price * row.qty) }}</template>
          </el-table-column>
        </el-table>

        <div class="sums">
          <div>商品 ¥{{ yuan(detail.order.goodsAmount) }}</div>
          <div>规格 ¥{{ yuan(detail.order.specAmount) }}</div>
          <div>配送费 ¥{{ yuan(detail.order.deliveryFee) }}</div>
          <div class="total">合计 ¥{{ yuan(detail.order.totalAmount) }}</div>
        </div>

        <!-- 状态流转：订单状态线 / 收款状态线 / 事件合成一条时间轴，最早在上，最新一条高亮 -->
        <div class="timeline">
          <div class="timeline-title">状态流转</div>
          <div v-if="logError" class="timeline-empty">记录加载失败，刷新后重试</div>
          <div v-else-if="logs.length === 0" class="timeline-empty">暂无记录</div>
          <el-timeline v-else>
            <el-timeline-item
              v-for="(item, index) in logs"
              :key="item.id"
              :type="index === logs.length - 1 ? 'primary' : ''"
              :hollow="index !== logs.length - 1"
              :timestamp="formatLogTime(item.createdAt)"
              placement="top"
            >
              <div class="log-item" :class="{ fail: item.action === 'event.notify_fail' }">
                <div class="log-head">
                  <span class="log-action">{{ item.actionLabel }}</span>
                  <template v-if="item.fromStatusLabel || item.toStatusLabel">
                    <el-tag v-if="item.fromStatusLabel" size="small" effect="plain" :type="item.fromStatusTag || 'info'">
                      {{ item.fromStatusLabel }}
                    </el-tag>
                    <span class="log-arrow">→</span>
                    <el-tag v-if="item.toStatusLabel" size="small" :type="item.toStatusTag || 'info'">
                      {{ item.toStatusLabel }}
                    </el-tag>
                  </template>
                  <!-- 用户申报与商家确认各一条，两个标签并排就是「说的是微信、收的是现金」 -->
                  <el-tag v-if="item.payMethodLabel" size="small" effect="plain" type="warning">
                    {{ item.payMethodLabel }}
                  </el-tag>
                </div>
                <div v-if="item.remark" class="log-remark">{{ item.remark }}</div>
                <div class="log-meta">{{ item.operatorName || item.operatorId }} · {{ item.sourceLabel }}</div>
              </div>
            </el-timeline-item>
          </el-timeline>
        </div>

        <div class="actions">
          <el-button
            v-if="detail.order.status === 'pending_accept' && auth.has('order.accept')"
            type="primary"
            @click="onAccept(detail)"
          >
            接单
          </el-button>
          <el-button
            v-if="detail.order.status === 'pending_accept' && auth.has('order.accept')"
            type="danger"
            plain
            @click="onReject(detail)"
          >
            拒单
          </el-button>
          <el-button
            v-if="nextStatus(detail.order.status) && auth.has('order.accept')"
            type="primary"
            plain
            :disabled="detail.order.cancelRequested && nextStatus(detail.order.status) === 'ready'"
            @click="onAdvance(detail)"
          >
            {{ nextLabel(detail.order.status, detail.order.deliveryType) }}
          </el-button>
          <!-- 申请中不能出餐：先批或驳，否则等于一边审批取消一边把餐做出去 -->
          <span
            v-if="detail.order.cancelRequested && nextStatus(detail.order.status) === 'ready'"
            class="muted"
          >用户已申请取消，请先同意或驳回再出餐</span>
          <el-button
            v-if="detail.order.payStatus !== 'paid' && detail.order.payStatus !== 'refunded' && detail.order.payStatus !== 'refunding' && auth.has('order.payment')"
            type="success"
            plain
            @click="onPayment(detail, 'confirm')"
          >
            确认收款
          </el-button>
          <el-button
            v-if="(detail.order.payStatus === 'paid' || detail.order.payStatus === 'claimed') && auth.has('order.payment')"
            plain
            @click="onPayment(detail, 'revert')"
          >
            {{ detail.order.payStatus === 'claimed' ? '核实未收款' : '回退收款' }}
          </el-button>
          <el-button
            v-if="detail.order.payStatus === 'refunding' && auth.has('order.payment')"
            type="danger"
            plain
            @click="onPayment(detail, 'refund')"
          >
            标记已退款
          </el-button>
          <!--
            撤销待退款（v3.70）：拒单时把「钱收到没有」点错了，这单就挂在待退款里。
            不给这条回头路，只能标「已退款」（钱根本没退过）或者让虚账一直占着台账。
          -->
          <el-button
            v-if="detail.order.payStatus === 'refunding' && auth.has('order.payment')"
            plain
            @click="onVoidRefunding(detail)"
          >
            其实没收到，撤销
          </el-button>
          <!--
            两个出口长得像、后果正好相反：一个记账（钱退了），一个撤账（钱没到），
            点错一次账面就差一笔。解释不放按钮悬停上 —— 按钮是拿来点的，
            悬停只该给一点点提示；真要讲清楚，在旁边立个问号，想看的才看。
          -->
          <el-tooltip
            v-if="detail.order.payStatus === 'refunding' && auth.has('order.payment')"
            placement="top"
            popper-class="tip-wide"
          >
            <template #content>
              <div class="tip-line">
                <b>标记已退款</b>：钱确实已经退给顾客了。记下实退金额、退款方式与原因，
                这单从「待退款」移到「已退款」。
              </div>
              <div class="tip-line">
                <b>其实没收到，撤销</b>：核实过钱其实没到账（多半是拒单时「钱收到没有」点错了）。
                这单改回「未收款」，待退款里不再有它，已收也少一笔。原因必填，顾客能看到。
              </div>
            </template>
            <el-icon class="help-dot"><QuestionFilled /></el-icon>
          </el-tooltip>
          <el-button v-if="detail.order.cancelRequested && auth.has('order.accept')" type="warning" plain @click="onCancelRequest(true)">
            同意取消
          </el-button>
          <el-button v-if="detail.order.cancelRequested && auth.has('order.accept')" plain @click="onCancelRequest(false)">
            驳回取消
          </el-button>
        </div>
      </div>
    </el-drawer>

    <!--
      拒单（单笔与批量共用一套）。
      批量场景是一条原因给整批：典型是「明天停业」「主菜缺料」，逐单填一遍等于把最痛的那步留着。

      v3.69 起多一件事：「用户声称已付款」的单必须回答一次钱收到没有 ——
      选具体收款方式 = 钱确实到了（进待退款，并记下从哪个口袋进的）；
      选「没收到」= 用户报了但没付（销掉申报、按未收款结案，待退款里不会多一笔）。
    -->
    <el-dialog
      v-model="rejectDialog"
      :title="rejectTargets.length > 1 ? '批量拒单' : '拒单'"
      width="460px"
    >
      <div class="pay-tip">
        <template v-if="rejectTargets.length > 1">
          将对选中的 {{ rejectTargets.length }} 单填写同一条拒单原因，顾客在订单详情里会看到这句话。
        </template>
        拒单会释放份数。
        <template v-if="rejectNeedsReceipt">
          其中 <b>{{ rejectClaimedCount }}</b> 单用户申报了「已付款」，钱到底收到没有系统不知道，
          必须由你确认 —— 这个答案决定账上是「多一笔要退的钱」还是「什么都没发生」。
        </template>
      </div>
      <el-input
        v-model="rejectReason"
        type="textarea"
        :rows="3"
        maxlength="200"
        show-word-limit
        placeholder="如：明天店面停业，无法供应"
      />
      <div v-if="rejectNeedsReceipt" class="reject-receipt">
        <div class="reject-receipt-title">这笔钱收到了吗？</div>
        <el-radio-group v-model="rejectReceive">
          <el-radio v-for="item in payMethodOptions" :key="item.value" :label="item.value">
            收到了 · {{ item.label }}
          </el-radio>
          <el-radio label="none">没收到，按未收款结案</el-radio>
        </el-radio-group>
      </div>
      <template #footer>
        <el-button @click="rejectDialog = false">取消</el-button>
        <el-button type="danger" :loading="rejecting" @click="submitReject">确定拒单</el-button>
      </template>
    </el-dialog>

    <!--
      退款金额与备注（需求 4.10 / F-F06）。
      金额默认带出订单合计、可改成实际退的 —— 线下退款天然会有部分退（少送一份、扣掉已发生的配送费），
      只标「已退款」不记金额，月底对账没有任何依据。
    -->
    <el-dialog v-model="refundDialog" title="标记已退款" width="420px">
      <div class="pay-tip">
        实际退给顾客多少钱？默认是订单合计 ¥{{ yuan(refundTotal) }}，部分退款请改成实际金额。
      </div>
      <el-form label-width="88px">
        <el-form-item label="退款金额">
          <el-input v-model="refundAmount" placeholder="元">
            <template #append>元</template>
          </el-input>
        </el-form-item>
        <!-- P0-3：方式与原因必填。它们不是备注的替代品 —— 渠道净额与原因统计都靠这两列 -->
        <el-form-item label="退款方式">
          <el-select v-model="refundMethod" style="width: 100%">
            <el-option
              v-for="item in payMethodOptions"
              :key="item.value"
              :label="item.label"
              :value="item.value"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="退款原因">
          <el-select v-model="refundReason" style="width: 100%">
            <el-option
              v-for="item in refundReasonOptions"
              :key="item.code"
              :label="item.label"
              :value="item.code"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="退款备注">
          <el-input
            v-model="refundRemark"
            type="textarea"
            :rows="2"
            maxlength="200"
            show-word-limit
            placeholder="选填：退到哪个账户、为什么少退"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="refundDialog = false">取消</el-button>
        <el-button type="primary" :loading="refunding" @click="submitRefund">确认已退款</el-button>
      </template>
    </el-dialog>

    <!--
      撤销待退款（v3.70）。
      这个动作只在「核实过钱确实没到」时用 —— 撤销后这单回到未收款，
      待退款台账里不再有它，净已收也跟着少一笔。原因原样发给顾客。
    -->
    <el-dialog v-model="voidRefundingDialog" title="撤销待退款" width="440px">
      <div class="pay-tip">
        撤销后这单改回「未收款」：<b>待退款里不再有它，已收也少一笔</b>。
        只在你核对过账单、确认钱没到账时才用；顾客会收到一条说明。
      </div>
      <el-input
        v-model="voidRefundingReason"
        type="textarea"
        :rows="3"
        maxlength="200"
        show-word-limit
        placeholder="如：核对微信账单，没有这笔进账"
      />
      <template #footer>
        <el-button @click="voidRefundingDialog = false">取消</el-button>
        <el-button type="danger" :loading="voidRefundingSubmitting" @click="submitVoidRefunding">
          确认撤销
        </el-button>
      </template>
    </el-dialog>

    <!--
      确认收款前选一次收款方式（需求 4.10 / N-33）。
      默认带出用户申报的值、可改；用户没申报（现金单没点按钮）则必须自己选。
      这里与小程序商家端共用一个接口，服务端已把 confirm 的 payMethod 设为必填。

      「用户申报过」的判据是 payStatus = claimed，不能只看 payMethod 有没有值 ——
      老单 / 脏值（如早期版本预置的 offline_transfer）也会带着一个值，
      那不是用户选的，问「也是吗」没有意义。
    -->
    <el-dialog v-model="payDialog" title="确认收款" width="420px">
      <div class="pay-tip">
        <template v-if="userClaimedMethod">
          用户申报的付款方式是「{{ dict.label('pay_method', userClaimedMethod, userClaimedMethod) }}」，实际收到的也是吗？
        </template>
        <template v-else>用户没有申报付款方式，请选择实际收到的。</template>
      </div>
      <el-radio-group v-model="payMethodValue">
        <el-radio v-for="item in payMethodOptions" :key="item.value" :label="item.value">
          {{ item.label }}
        </el-radio>
      </el-radio-group>

      <!--
        实收金额（v3.91）：券上线后「应收」是券后应付，用户可能付了原价、也可能自己抹零。
        不填就默认等于应收 —— 大多数单收的正好是应收，逼商家每单都手填只会让他随便点。
        填了不一致**只提示不阻断**：钱确实收了，不让记账比记错更糟。
      -->
      <el-form label-width="88px" style="margin-top: 12px">
        <el-form-item label="应收（券后）">
          <span class="pay-amount">¥{{ yuan(payReceivable) }}</span>
          <span v-if="payDiscount > 0" class="pay-origin">
            原价 ¥{{ yuan(payOriginal) }}，券抵 ¥{{ yuan(payDiscount) }}
          </span>
        </el-form-item>
        <el-form-item label="实收金额">
          <el-input-number
            v-model="payReceivedYuan"
            :min="0"
            :precision="2"
            :step="1"
            style="width: 150px"
          />
          <el-button
            v-if="payReceivedYuan !== null && centOf(payReceivedYuan) !== payReceivable"
            link
            type="primary"
            @click="payReceivedYuan = payReceivable / 100"
          >按应收</el-button>
          <el-button
            v-if="payDiscount > 0 && centOf(payReceivedYuan) !== payOriginal"
            link
            type="primary"
            @click="payReceivedYuan = payOriginal / 100"
          >按原价</el-button>
        </el-form-item>
        <el-form-item>
          <span class="pay-hint">{{ payDeltaHint }}</span>
        </el-form-item>
      </el-form>

      <template #footer>
        <el-button @click="payDialog = false">取消</el-button>
        <el-button type="primary" :loading="paySubmitting" @click="submitPay">确定</el-button>
      </template>
    </el-dialog>

    <!--
      回退收款必须填原因（v3.50）：原因原样进用户的站内消息。
      不填原因就回退，用户只看到「未收款」，不知道发生了什么，只能再来问一遍。

      v3.69 起这个入口也接「用户声称已付款」的单：那才是「用户说付了、商家查不到」的
      原始场景，此前只放开 paid，等于把最需要它的一堆单挡在门外。
    -->
    <el-dialog
      v-model="revertDialog"
      :title="revertFromClaimed ? '核实未收款' : '回退为未收款'"
      width="420px"
    >
      <div class="pay-tip">
        <template v-if="revertFromClaimed">
          这单顾客申报了「已付款」，但你还没确认收到。核实后确实没收到，就走这里把它改回「未收款」，
          顾客会收到一条说明；后来发现钱到了，请改用「确认收款」。
        </template>
        <template v-else>回退后该单会重新变为「未收款」，并给顾客发一条站内消息说明原因。</template>
      </div>
      <el-form label-width="88px">
        <el-form-item label="回退原因">
          <el-input
            v-model="revertReason"
            type="textarea"
            :rows="3"
            maxlength="200"
            show-word-limit
            placeholder="必填，会原样展示给顾客，例如：微信账单里没查到这笔，请核对后重新支付"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="revertDialog = false">取消</el-button>
        <el-button type="primary" :loading="reverting" @click="submitRevert">
          {{ revertFromClaimed ? '确认未收到' : '确认回退' }}
        </el-button>
      </template>
    </el-dialog>

    <ProxyOrderDialog v-model="proxyVisible" @created="reload" />
  </div>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue';
import { useRoute } from 'vue-router';
import { ElMessage, ElMessageBox } from 'element-plus';
import { QuestionFilled } from '@element-plus/icons-vue';
import http from '../../api';
import { useAuthStore } from '../../stores/auth';
import { useDictStore } from '../../stores/dict';
import ProxyOrderDialog from './ProxyOrderDialog.vue';

const auth = useAuthStore();
const dict = useDictStore();
const route = useRoute();

/** 字典没加载出来时的兜底；加载完成后以字典为准（商家可改显示名与顺序） */
const STATUS = [
  { value: 'pending_accept', label: '待接单' },
  { value: 'accepted', label: '已接单' },
  { value: 'ready', label: '待取餐' },
  { value: 'completed', label: '已完成' },
  { value: 'cancelled', label: '已取消' },
  { value: 'rejected', label: '已拒单' },
];

/** 默认查明天的单：供餐日是次日，商家每天处理的就是明天那批 */
function tomorrow() {
  const d = new Date();
  d.setDate(d.getDate() + 1);
  const m = String(d.getMonth() + 1).padStart(2, '0');
  const day = String(d.getDate()).padStart(2, '0');
  return d.getFullYear() + '-' + m + '-' + day;
}

/** 今天，格式同 serveDate；用来判断「还没到供餐日」 */
function today() {
  const d = new Date();
  const m = String(d.getMonth() + 1).padStart(2, '0');
  const day = String(d.getDate()).padStart(2, '0');
  return d.getFullYear() + '-' + m + '-' + day;
}

const serveDate = ref(tomorrow());
const status = ref('');
/** 收款状态筛选（v1.53）：工作台「待核对收款 / 待退款」两个待办点进来时带参数落在这里 */
const payStatus = ref('');
const keyword = ref('');
/** 只看有取消申请的单：打开时不限供餐日，专门用来捞漏处理的退订 */
const cancelOnly = ref(false);
/** 工具栏按钮上的数量：待处理取消申请总数（不限供餐日，与工作台「待处理取消申请」同口径） */
const pendingCancelCount = ref(0);
const rows = ref([]);
const total = ref(0);
const page = ref(1);
const pageSize = 20;
const loading = ref(false);
const accepting = ref(false);
const selected = ref([]);

const drawer = ref(false);
const detail = ref(null);
const proxyVisible = ref(false);

/** 确认收款的收款方式弹窗：默认带 user 申报值，用户没申报就留空、必须自己选 */
const payDialog = ref(false);
const payMethodValue = ref('');
const paySubmitting = ref(false);
/** 用户申报过的方式；空串表示没申报（现金单用户不点按钮就是这种） */
const userClaimedMethod = ref('');
/** 实收金额（元）：默认带出应收，商家可改。null 表示还没准备好 */
const payReceivedYuan = ref(0);
/** 打开弹窗那一刻的应收 / 原价 / 优惠，避免边填边跟着 detail 刷新跳数字 */
const payReceivable = ref(0);
const payOriginal = ref(0);
const payDiscount = ref(0);

/** 批量拒单：整批共用一条原因 */
const rejectDialog = ref(false);
const rejectReason = ref('');
const rejecting = ref(false);
/** 本次要拒的订单行：单笔 1 条、批量 N 条，共用一套弹窗与提交逻辑 */
const rejectTargets = ref([]);
/** 收款核实：'' 还没选 / 'none' 没收到 / 其余是字典 pay_method 的存值 */
const rejectReceive = ref('');
/** 待拒的单里有几单是「用户声称已付款」—— 只有这些才需要回答收款情况 */
const rejectClaimedCount = computed(
  () => rejectTargets.value.filter((row) => row.order.payStatus === 'claimed').length
);
const rejectNeedsReceipt = computed(() => rejectClaimedCount.value > 0);

/** 退款：金额默认订单合计（单位元，输入框里给人看的是元，提交时换成分） */
const refundDialog = ref(false);
const refundTargetId = ref(null);
const refundTotal = ref(0);
const refundAmount = ref('');
const refundRemark = ref('');
/** P0-3：方式和原因必填。默认微信 + 订单取消，多数时候不用动 */
const refundMethod = ref('wechat');
const refundReason = ref('cancel');
const refundReasonOptions = ref([
  { code: 'cancel', label: '订单取消' },
  { code: 'undelivered', label: '漏送少送' },
  { code: 'quality', label: '质量问题' },
  { code: 'duplicate', label: '重复付款' },
  { code: 'other', label: '其他' },
]);
const refunding = ref(false);

/** 撤销待退款：核实后其实没收到，待退款 → 未收款。原因必填，顾客会看到 */
const voidRefundingDialog = ref(false);
const voidRefundingTargetId = ref(null);
const voidRefundingReason = ref('');
const voidRefundingSubmitting = ref(false);

/** 回退收款（v3.50）：必填原因，会写进时间轴并原样发给顾客 */
const revertDialog = ref(false);
const revertTargetId = ref(null);
const revertReason = ref('');
const reverting = ref(false);
/** 这单回退前是「用户声称已付款」还是「已确认收款」：决定弹窗讲的是核实还是纠错 */
const revertFromClaimed = ref(false);

/** 字典没加载出来时的兜底：初始三项，与服务端 PayMethod 常量一致 */
const PAY_METHOD_FALLBACK = [
  { value: 'wechat', label: '微信' },
  { value: 'alipay', label: '支付宝' },
  { value: 'cash', label: '现金' },
];

/** 收款状态兜底：与服务端 PayStatus 常量一致，字典加载后以字典为准 */
const PAY_STATUS_FALLBACK = [
  { value: 'unpaid', label: '未收款' },
  { value: 'claimed', label: '用户声称已付款' },
  { value: 'paid', label: '已确认收款' },
  { value: 'refunding', label: '待退款' },
  { value: 'refunded', label: '已退款' },
];

/** 收款状态选项：字典优先，商家改了显示名这里跟着变 */
const payStatusOptions = computed(() => dict.options('pay_status', PAY_STATUS_FALLBACK));

/** 收款方式选项：商家可在「数据字典」里增删改，前端不写死，停用的项不会再出现 */
const payMethodOptions = computed(() => dict.options('pay_method', PAY_METHOD_FALLBACK));

/**
 * 实收与应收的差额提示。
 *
 * <p>文案的目的不是拦截，是让商家在点「确定」之前知道自己在记一笔什么样的账：
 * 多收/少收都会进对账页的「收付差额」，不进六桶 —— 不说清楚，第二天看到那个数会以为系统算错。
 */
const payDeltaHint = computed(() => {
  const received = centOf(payReceivedYuan.value);
  const diff = received - payReceivable.value;
  if (received === 0) {
    return '填 0 会把这张单记成「已收 0 元」。钱如果确实没到，请改用「核实未收款」';
  }
  if (diff === 0) {
    return '与应收一致，按标准收款记账';
  }
  if (diff > 0) {
    return '多收 ¥' + yuan(diff) + '（顾客付了原价或没抹零）。记入对账页的「收付差额」，不动六桶';
  }
  return '少收 ¥' + yuan(-diff) + '（抹零或让步）。记入对账页的「收付差额」，不算顾客欠款';
});
/** 状态流转记录：与详情分开加载，记录挂了不影响详情与操作按钮 */
const logs = ref([]);
const logError = ref(false);

function yuan(cents) {
  const value = Number(cents || 0);
  return (value / 100).toFixed(2);
}

/** 元 → 分。金额一律存分，界面上按元输入，换算只在这一处做 */
function centOf(yuanValue) {
  if (yuanValue === null || yuanValue === undefined || yuanValue === '') {
    return 0;
  }
  return Math.round(Number(yuanValue) * 100);
}

/** 时间点显示到分钟：2026-11-29T18:20:15 → 11-29 18:20，与退款台账同口径 */
function fmtTime(value) {
  return value ? String(value).slice(5, 16).replace('T', ' ') : '—';
}

/** 状态筛选选项：字典里停用的项不会出现，顺序按字典 sort */
const statusOptions = computed(() => dict.options('order_status', STATUS));

/**
 * 状态标签配色。优先用服务端随行下发的 statusTag（同一份字典算出来的），
 * 本地字典还没到也能正确上色；两者都没有时落到 info。
 */
function statusType(row) {
  return row.statusTag || dict.tagType('order_status', row.status);
}

function payType(row) {
  return row.payStatusTag || dict.tagType('pay_status', row.payStatus);
}

function deliveryTypeLabel(value) {
  return dict.label('delivery_type', value, value === 'delivery' ? '配送' : '自取');
}

function canSelect(row) {
  return row.order.status === 'pending_accept' && auth.has('order.accept');
}

function load() {
  loading.value = true;
  http
    .get('/admin/order/list', {
      params: {
        // 只看取消申请、或按收款状态筛时都不限供餐日：漏处理的退订、没核对的钱
        // 往往就在往期，带着「明天」这个默认日期去筛等于先把要处理的那批排除掉了
        serveDate: cancelOnly.value || payStatus.value ? undefined : serveDate.value,
        status: status.value || undefined,
        payStatus: payStatus.value || undefined,
        keyword: keyword.value || undefined,
        cancelRequested: cancelOnly.value ? true : undefined,
        page: page.value,
        pageSize,
      },
    })
    .then((result) => {
      rows.value = (result && result.list) || [];
      total.value = (result && result.total) || 0;
      // 正在筛申请单时，total 本身就是待处理数，不必再发一次请求
      if (cancelOnly.value) {
        pendingCancelCount.value = total.value;
      }
    })
    .catch(() => {})
    .finally(() => {
      loading.value = false;
      // 处理掉一单后按钮上的数要跟着减，所以每次重新查询都刷新一次（pageSize=1，只取 total）
      if (!cancelOnly.value) {
        loadPendingCancelCount();
      }
    });
}

function reload() {
  page.value = 1;
  load();
}

/** 工具栏按钮：点一下只看申请单，再点一下回到全部（原来的勾选框换成带数量的按钮） */
function toggleCancelOnly() {
  cancelOnly.value = !cancelOnly.value;
  reload();
}

function loadPendingCancelCount() {
  http
    .get('/admin/order/list', { params: { cancelRequested: true, page: 1, pageSize: 1 } })
    .then((result) => {
      pendingCancelCount.value = (result && result.total) || 0;
    })
    .catch(() => {});
}

/**
 * 申请已经等了多久。
 *
 * <p>只显示「申请中」看不出轻重缓急：拖到第二天的单和刚提交的单长得一样，
 * 而超时自动同意是按小时走的。这里只做展示，判定仍在服务端。
 */
function waitedLabel(value) {
  if (!value) {
    return '—';
  }
  const at = new Date(String(value).replace(' ', 'T')).getTime();
  if (Number.isNaN(at)) {
    return '—';
  }
  const minutes = Math.floor((Date.now() - at) / 60000);
  if (minutes < 0) {
    return '—';
  }
  if (minutes < 60) {
    return minutes + ' 分钟';
  }
  const hours = Math.floor(minutes / 60);
  if (hours < 24) {
    return hours + ' 小时';
  }
  return Math.floor(hours / 24) + ' 天 ' + (hours % 24) + ' 小时';
}

function onSelectionChange(selection) {
  selected.value = selection;
}

/**
 * 按订单 ID 打开详情。
 *
 * 单独拆出来是为了消息页能直接带 orderId 跳进来定位 —— 那条消息对应的单
 * 未必在当前筛选的供餐日里，所以不能靠「先查列表再找行」。
 */
function openDetailById(orderId) {
  if (!orderId) {
    return;
  }
  http
    .get('/admin/order/detail', { params: { orderId } })
    .then((result) => {
      detail.value = result;
      drawer.value = true;
      loadLogs(orderId);
    })
    .catch(() => {});
}

function openDetail(row) {
  openDetailById(row.order.orderId);
}

/**
 * 联系顾客：向服务端要一次完整号码，直接交给系统拨号。
 *
 * 号码不写进 detail / 不存变量，拿到就拨、拨完即忘 —— 页面上任何一处可反查的地方
 * 都不该出现 11 位号。这一次调取会被记进订单时间轴，并且有频控（同单 24h 5 次）。
 */
function callCustomer() {
  const orderId = detail.value && detail.value.order.orderId;
  if (!orderId) return;
  http
    .get('/admin/order/' + orderId + '/contact-phone')
    .then((phone) => {
      if (!phone) {
        ElMessage.warning('这笔订单没有留联系电话');
        return;
      }
      window.location.href = 'tel:' + phone;
    })
    .catch(() => {
      // 错误提示由 http 拦截器统一弹，这里只保证不会继续拨号
    });
}

function loadLogs(orderId) {
  logError.value = false;
  http
    .get('/admin/order/status-log', { params: { orderId } })
    .then((rows) => {
      logs.value = Array.isArray(rows) ? rows : [];
    })
    .catch(() => {
      logs.value = [];
      logError.value = true;
    });
}

/**
 * 时间轴时间到秒。后端按毫秒排序，显示只到秒：接单后立刻出餐的两条，
 * 秒能看出先后就够了，多三位毫秒纯属噪音
 */
function formatLogTime(value) {
  if (!value) {
    return '';
  }
  const text = String(value).replace('T', ' ');
  return text.length >= 19 ? text.slice(5, 19) : text;
}

function refreshDetail() {
  if (detail.value) {
    openDetail(detail.value);
  }
  load();
}

/** 没有「制作中」：一条直线 已接单 → 出餐(ready) → 已完成，配送方式不改变路径 */
function nextStatus(current) {
  if (current === 'accepted') {
    return 'ready';
  }
  if (current === 'ready') {
    return 'completed';
  }
  return '';
}

/** 同一个 ready，自取是「完成订单」、配送是「确认已送达」；出餐那一步同理 */
function nextLabel(current, deliveryType) {
  const delivery = deliveryType === 'delivery';
  if (current === 'accepted') {
    return delivery ? '开始配送' : '出餐待取';
  }
  if (current === 'ready') {
    return delivery ? '确认已送达' : '完成订单';
  }
  return '';
}

/**
 * 未到供餐日只提示、不拦截：商家要能提前把流程点一遍验证。
 * 确认弹窗只为防手滑，把明天的单当成今天的推成已完成。
 */
function onAdvance(row) {
  const target = nextStatus(row.order.status);
  if (!target) {
    return;
  }
  const serveDateValue = row.order.serveDate;
  if (serveDateValue && serveDateValue > today()) {
    const label = nextLabel(row.order.status, row.order.deliveryType);
    ElMessageBox.confirm(
      `这单的供餐日是 ${serveDateValue}，今天 ${today()} 还没到供餐日。仍要标记为「${label}」吗？`,
      '还没到供餐日',
      { type: 'warning', confirmButtonText: '仍要操作', cancelButtonText: '先等等' }
    )
      .then(() => postAdvance(row, target))
      .catch(() => {});
    return;
  }
  postAdvance(row, target);
}

function postAdvance(row, target) {
  http
    .post('/admin/order/advance', { orderId: row.order.orderId, status: target })
    .then(() => {
      ElMessage.success('已推进');
      refreshDetail();
    })
    .catch(() => {});
}

/**
 * 提交接单（v3.86）。
 *
 * 份数曾被超时释放的单要重新占份，余量不足时服务端**一行都不写**、只回 `oversell` 明细。
 * 这里弹确认框：确认后带 `confirmOversell` 重提交（份数如实累加、允许超限量），
 * 取消则 resolve(null) —— 这批一单都没接，调用方不要刷新列表、别把勾选冲掉。
 */
function submitAccept(orderIds, confirmOversell = false) {
  return http
    .post('/admin/order/accept', { orderIds, confirmOversell })
    .then((result) => {
      const oversell = (result && result.oversell) || [];
      if (!oversell.length) {
        return result;
      }
      const lines = oversell.map((it) => it.orderNo + '「' + it.name + '」超出 ' + it.shortQty + ' 份');
      return ElMessageBox.confirm(
        lines.join('\n')
          + '\n\n继续接单将超出限量，份数如实累加，后续新单将无法下单；取消则这批一单都不接。',
        '份数不足',
        { confirmButtonText: '继续接单', cancelButtonText: '取消', type: 'warning' },
      )
        .then(() => submitAccept(orderIds, true))
        // 取消 / 点 × 关闭都会 reject：转成 null，调用方据此跳过结果提示
        .catch(() => null);
    });
}

function onAccept(row) {
  submitAccept([row.order.orderId])
    .then((result) => {
      if (!result) {
        return;
      }
      if (result.warnings && result.warnings.length) {
        ElMessageBox.alert(result.warnings.join('\n'), '已接单但需注意', { type: 'warning' })
          // 点 × 关闭提示框会 reject，需接住避免全局兜底误报"未知错误"
          .catch(() => {});
      } else {
        ElMessage.success('已接单');
      }
      if (drawer.value) {
        refreshDetail();
      } else {
        load();
      }
    })
    .catch(() => {});
}

function onBatchAccept() {
  const orderIds = selected.value.map((row) => row.order.orderId);
  if (orderIds.length === 0) {
    return;
  }
  accepting.value = true;
  submitAccept(orderIds)
    .then((result) => {
      if (!result) {
        return;
      }
      const accepted = (result.accepted || []).length;
      const skipped = result.skipped || [];
      // 一单都没接成时不能弹「已接单 0 单」：改成把跳过原因列出来，别让绿色提示造成「已经接完了」的错觉
      if (accepted > 0) {
        ElMessage.success('已接单 ' + accepted + ' 单' + (skipped.length ? '，跳过 ' + skipped.length + ' 单' : ''));
      } else if (skipped.length) {
        ElMessageBox.alert(skipped.join('\n'), '这些单没处理', { type: 'warning' })
          .catch(() => {});
      }
      if (result.warnings && result.warnings.length) {
        ElMessageBox.alert(result.warnings.join('\n'), '需要注意', { type: 'warning' })
          // 同上：点 × 关闭会 reject，需接住避免全局兜底误报
          .catch(() => {});
      }
      load();
    })
    .catch(() => {})
    .finally(() => {
      accepting.value = false;
    });
}

/** 单笔拒单：与批量共用弹窗，区别只是目标只有这一单 */
function onReject(row) {
  rejectTargets.value = [row];
  rejectReason.value = '';
  rejectReceive.value = '';
  rejectDialog.value = true;
}

function onPayment(row, action) {
  // 确认收款必须先选一次方式：现金单用户不点按钮，不补选就永远没有方式值
  if (action === 'confirm') {
    const order = row.order;
    // 只有「用户声称已付款」才有申报值可带出；未收款单上残留的旧值不算
    userClaimedMethod.value =
      order.payStatus === 'claimed' && order.payMethod ? order.payMethod : '';
    // 申报的方式若已被停用 / 删除，不预选（提交会被服务端拒掉），让商家自己重选
    payMethodValue.value = payMethodOptions.value.some(
      (item) => item.value === userClaimedMethod.value
    )
      ? userClaimedMethod.value
      : '';
    // 应收 / 原价 / 优惠在打开那一刻定下来：detail 之后可能被刷新，
    // 边填边跳数字会让人不知道自己刚填的是对的还是错的
    payReceivable.value = order.totalAmount || 0;
    payOriginal.value = order.originalAmount || order.totalAmount || 0;
    payDiscount.value = order.discountAmount || 0;
    payReceivedYuan.value = payReceivable.value / 100;
    payDialog.value = true;
    return;
  }
  // 退款要填金额与备注，单独走弹窗（P1-7）：金额默认全额，可改成实际退的
  if (action === 'refund') {
    refundTargetId.value = row.order.orderId;
    refundTotal.value = row.order.totalAmount || 0;
    refundAmount.value = ((Number(row.order.totalAmount) || 0) / 100).toFixed(2);
    refundMethod.value = 'wechat';
    refundReason.value = 'cancel';
    refundRemark.value = '';
    refundDialog.value = true;
    return;
  }
  // 回退必须先填原因（v3.50）：原因会原样进用户的站内消息，不能再点一下「确定」就完事
  if (action === 'revert') {
    revertTargetId.value = row.order.orderId;
    revertFromClaimed.value = row.order.payStatus === 'claimed';
    revertReason.value = '';
    revertDialog.value = true;
  }
}

/**
 * 提交回退收款。
 *
 * 原因由服务端二次校验（为空直接 400）：前端这道只是少跑一趟，
 * 真正的规则不能只写在页面上。
 */
function submitRevert() {
  const reason = (revertReason.value || '').trim();
  if (!reason) {
    ElMessage.warning('请填写回退原因，顾客会看到');
    return;
  }
  reverting.value = true;
  http
    .post('/admin/order/payment', {
      orderId: revertTargetId.value,
      action: 'revert',
      reason,
    })
    .then(() => {
      ElMessage.success(revertFromClaimed.value ? '已改为未收款' : '已回退为未收款');
      revertDialog.value = false;
      refreshDetail();
    })
    .catch(() => {})
    .finally(() => {
      reverting.value = false;
    });
}

/** 打开批量拒单弹窗；没选单时按钮本身是禁用的，这里再兜一次 */
function openBatchReject() {
  if (selected.value.length === 0) {
    ElMessage.warning('请先勾选要拒单的订单');
    return;
  }
  rejectTargets.value = selected.value.slice();
  rejectReason.value = '';
  rejectReceive.value = '';
  rejectDialog.value = true;
}

/**
 * 提交拒单（单笔与批量同一条路）。
 *
 * 单笔走 /admin/order/reject，批量走 /admin/order/reject-batch；后者逐单调用前者的
 * 同一段服务端逻辑，状态已变的单会跳过并列出来，这里把原因原样展示。
 *
 * 「用户声称已付款」的单必须带收款核实：不选就不提交 —— 这个值决定这单是进待退款
 * 还是按未收款结案，随手给个默认值等于替商家下结论。
 */
function submitReject() {
  const reason = (rejectReason.value || '').trim();
  if (!reason) {
    ElMessage.warning('请填写拒单原因');
    return;
  }
  if (rejectNeedsReceipt.value && !rejectReceive.value) {
    ElMessage.warning('这批里有用户申报已付款的单，请先确认钱收到没有');
    return;
  }
  const single = rejectTargets.value.length === 1;
  const payload = { reason };
  if (rejectNeedsReceipt.value) {
    payload.receiveMethod = rejectReceive.value;
  }
  rejecting.value = true;
  const request = single
    ? http.post('/admin/order/reject', {
      orderId: rejectTargets.value[0].order.orderId,
      ...payload,
    })
    : http.post('/admin/order/reject-batch', {
      orderIds: rejectTargets.value.map((row) => row.order.orderId),
      ...payload,
    });
  request
    .then((result) => {
      if (single) {
        ElMessage.success('已拒单');
        refreshDetail();
      } else {
        const done = (result.rejected || []).length;
        const skipped = result.skipped || [];
        // 同上：全都跳过时不弹「已拒单 0 单」，跳过原因由下面的弹窗负责说明
        if (done > 0) {
          ElMessage.success('已拒单 ' + done + ' 单' + (skipped.length ? '，跳过 ' + skipped.length + ' 单' : ''));
        }
        if (skipped.length) {
          ElMessageBox.alert(skipped.join('\n'), '这些单没处理', { type: 'warning' })
            .catch(() => {});
        }
        // 用 reload 而不是 load：被拒的单已经不在待接单里，留着旧的勾选会让「已选 N 单」挂在那儿
        reload();
      }
      rejectDialog.value = false;
    })
    .catch(() => {})
    .finally(() => {
      rejecting.value = false;
    });
}

/**
 * 提交退款。金额按元填写，提交时换回分 —— 服务端只认分，让小数进库是对不上账的根源。
 * 上限校验前端先挡一道，服务端同样校验（绕不过去）。
 */
function submitRefund() {
  const yuanValue = Number(refundAmount.value);
  if (!Number.isFinite(yuanValue) || yuanValue <= 0) {
    ElMessage.warning('退款金额必须大于 0');
    return;
  }
  const cent = Math.round(yuanValue * 100);
  if (refundTotal.value > 0 && cent > refundTotal.value) {
    ElMessage.warning('退款金额不能超过订单合计 ¥' + yuan(refundTotal.value));
    return;
  }
  refunding.value = true;
  http
    .post('/admin/order/refund', {
      orderId: refundTargetId.value,
      refundAmount: cent,
      refundMethod: refundMethod.value,
      refundReason: refundReason.value,
      refundRemark: (refundRemark.value || '').trim() || null,
    })
    .then(() => {
      ElMessage.success('已标记退款');
      refundDialog.value = false;
      refreshDetail();
    })
    .catch(() => {})
    .finally(() => {
      refunding.value = false;
    });
}

/**
 * 撤销待退款（v3.70）：核实后其实没收到这笔钱。
 *
 * 拒单时把「钱收到没有」点错了（该选「没收到」却选了微信），这单会一直挂在待退款里；
 * 没有这个入口只能标「已退款」，等于记一笔根本没发生的退款。
 * 原因必填 —— 顾客那边看着「待退款」，变回未收款必须给个说法。
 */
function onVoidRefunding(row) {
  voidRefundingTargetId.value = row.order.orderId;
  voidRefundingReason.value = '';
  voidRefundingDialog.value = true;
}

function submitVoidRefunding() {
  const reason = (voidRefundingReason.value || '').trim();
  if (!reason) {
    ElMessage.warning('请填写撤销原因，顾客会看到');
    return;
  }
  voidRefundingSubmitting.value = true;
  http
    .post('/admin/order/refunding/cancel', {
      orderId: voidRefundingTargetId.value,
      reason,
    })
    .then(() => {
      ElMessage.success('已撤销，这单改回未收款');
      voidRefundingDialog.value = false;
      refreshDetail();
    })
    .catch(() => {})
    .finally(() => {
      voidRefundingSubmitting.value = false;
    });
}

/** 确认收款：带方式提交，缺值前端先拦一道（服务端同样校验，绕不过去） */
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
      orderId: detail.value.order.orderId,
      action: 'confirm',
      payMethod: payMethodValue.value,
      receivedAmount: received,
    })
    .then(() => {
      // 有差额时隔一句提示，让商家知道自己刚记了一笔非标准收款 ——
      // 否则第二天在对账页看到「收付差额 ¥3」会以为是系统算错
      if (diff === 0) {
        ElMessage.success('已确认收款');
      } else if (diff > 0) {
        ElMessage.success('已确认收款，多收 ¥' + yuan(diff) + ' 记入收付差额');
      } else {
        ElMessage.warning('已确认收款，少收 ¥' + yuan(-diff) + ' 记入收付差额');
      }
      payDialog.value = false;
      refreshDetail();
    })
    .catch(() => {})
    .finally(() => {
      paySubmitting.value = false;
    });
}

function onCancelRequest(approve) {
  ElMessageBox.prompt(
    approve ? '同意取消会释放份数并进入退款流程。备注可不填。' : '驳回原因会展示给顾客，建议填写。',
    approve ? '同意取消' : '驳回取消',
    { inputPlaceholder: '备注（可选）' }
  )
    .then(({ value }) => {
      http
        .post('/admin/order/cancel-request', {
          orderId: detail.value.order.orderId,
          approve,
          remark: value || null,
        })
        .then(() => {
          ElMessage.success('已处理');
          refreshDetail();
        })
        .catch(() => {});
    })
    .catch(() => {});
}

function cancelResultLabel(result) {
  return {
    approved: '已同意',
    rejected: '已驳回',
    auto_approved: '超时未处理，系统自动同意',
  }[result] || result;
}

onMounted(() => {
  // 从工作台「待处理取消申请」点进来时带上这个参数，直接筛出要处理的那批
  if (route.query.cancelRequested === '1') {
    cancelOnly.value = true;
  }
  // 从工作台「待核对收款 / 待退款」点进来：按收款状态筛，且不限供餐日
  if (route.query.payStatus) {
    payStatus.value = String(route.query.payStatus);
  }
  load();
  // 从消息通知点进来：直接打开那一单，不要求它在当前筛选结果里
  if (route.query.orderId) {
    openDetailById(String(route.query.orderId));
  }
});
</script>

<style scoped>
.code {
  font-family: 'SFMono-Regular', Consolas, monospace;
  font-size: 16px;
  letter-spacing: 2px;
  color: #c2410c;
}

/* 备注：给它一点存在感，别混在普通单元格里被划过去 */
.remark-text {
  color: #a86b00;
  word-break: break-all;
}

/* 申请原因：一行省略，完整原因悬停看 title —— 列宽固定，长原因不能把表格撑开 */
.cancel-reason {
  margin: 3px 0 2px;
  font-size: 12px;
  color: #b88230;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.sums {
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px solid #eef0f3;
  display: flex;
  gap: 18px;
  font-size: 13px;
  color: #6b7280;
}

.sums .total {
  margin-left: auto;
  font-size: 16px;
  font-weight: 600;
  color: #c2410c;
}

.actions {
  margin-top: 18px;
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.pay-tip {
  margin-bottom: 12px;
  font-size: 13px;
  line-height: 1.6;
  color: #606266;
}

/* 实收金额（v3.91）：应收是券后应付，原价与优惠并排才解释得清为什么和印象里不一样 */
.pay-amount {
  font-size: 15px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}

.pay-origin {
  margin-left: 10px;
  font-size: 12px;
  color: #909399;
}

.pay-hint {
  font-size: 12px;
  line-height: 1.6;
  color: #909399;
}

/* 券信息与实收差额：一行主文案 + 一句小字解释，不新开一列把两列表格撑歪 */
.muted-coupon {
  margin-left: 8px;
  font-size: 12px;
  color: #909399;
  word-break: break-all;
}

/* 收款核实：和拒单原因分开，别让人以为它是可选的备注 */
.reject-receipt {
  margin-top: 12px;
  padding: 10px 12px;
  border-radius: 6px;
  background: #fdf6ec;
  border: 1px solid #faecd8;
}

.reject-receipt-title {
  margin-bottom: 6px;
  font-size: 13px;
  font-weight: 600;
  color: #b88230;
}

.timeline {
  margin-top: 16px;
  padding-top: 12px;
  border-top: 1px solid #eef0f3;
}

.timeline-title {
  font-size: 13px;
  font-weight: 600;
  color: #374151;
  margin-bottom: 10px;
}

.timeline-empty {
  font-size: 13px;
  color: #9ca3af;
  padding: 2px 0 6px;
}

.log-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 13px;
}

.log-action {
  font-weight: 600;
  color: #111827;
}

/* 推送失败整条标红：时间轴一屏里要一眼看出「这条没发出去」，不是流水账 */
.log-item.fail .log-action,
.log-item.fail .log-remark,
.log-item.fail .log-meta {
  color: #f56c6c;
}

.log-arrow {
  color: #9ca3af;
}

.log-remark {
  margin-top: 4px;
  font-size: 12px;
  color: #6b7280;
  word-break: break-all;
}

.log-meta {
  margin-top: 4px;
  font-size: 12px;
  color: #9ca3af;
}
</style>
