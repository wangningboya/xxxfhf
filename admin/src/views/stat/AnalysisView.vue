<template>
  <div class="page-card">
    <div class="toolbar">
      <el-radio-group v-model="rangeKey" size="small" @change="onRangeChange">
        <el-radio-button value="7">最近 7 天</el-radio-button>
        <el-radio-button value="30">30 天</el-radio-button>
        <el-radio-button value="90">90 天</el-radio-button>
        <el-radio-button value="custom">自定义</el-radio-button>
      </el-radio-group>

      <el-date-picker
        v-if="rangeKey === 'custom'"
        v-model="customRange"
        type="daterange"
        value-format="YYYY-MM-DD"
        unlink-panels
        :clearable="false"
        start-placeholder="开始"
        end-placeholder="结束"
        style="width: 260px"
        @change="onCustomChange"
      />
      <span v-else class="muted">{{ from }} ~ {{ to }}</span>

      <div class="toolbar-right">
        <!--
          结账日的金额读快照、其余日子实时算，同一页混着两种来源。
          不说清楚，看的人会拿它去和对账页逐笔对，然后发现差了几块钱。
        -->
        <span v-if="overview && overview.closedDays > 0" class="muted">
          含 {{ overview.closedDays }} 天已结账（金额为结账值）
        </span>
        <el-button :loading="loading" @click="loadAll">刷新</el-button>
      </div>
    </div>

    <!-- 四张指标卡。客单价与订单数的分母不同，副标必须各自写清 -->
    <div class="cards">
      <div class="card">
        <div class="card-label">营业额</div>
        <div class="card-value">{{ money(overview && overview.revenue) }}</div>
        <div class="card-sub">
          净已收{{ overview && overview.closedDays ? '（含结账值）' : '' }}
        </div>
      </div>
      <div class="card">
        <div class="card-label">订单数</div>
        <div class="card-value">{{ overview ? overview.orderCount : '—' }}</div>
        <div class="card-sub">已接单及之后（待接单、取消不计）</div>
      </div>
      <div class="card">
        <div class="card-label">客单价</div>
        <div class="card-value">{{ overview ? money(overview.avgOrderAmount) : '—' }}</div>
        <div class="card-sub">
          营业额 ÷ 已收到钱的 {{ overview ? overview.paidOrderCount : 0 }} 单
        </div>
      </div>
      <div class="card" :class="{ warn: overview && overview.grossProfit < 0 }">
        <div class="card-label">毛利额</div>
        <div class="card-value">{{ overview ? money(overview.grossProfit) : '—' }}</div>
        <div class="card-sub">
          <template v-if="overview && overview.grossProfit !== null">
            毛利率 {{ percent(overview.grossMargin) }} · 基于 {{ overview.costedOrderCount }} 单
          </template>
          <template v-else-if="overview">成本一单都没有，先去菜品库录成本</template>
          <template v-else>—</template>
        </div>
        <div v-if="overview && overview.missingCostOrderCount > 0" class="card-warn">
          另 {{ overview.missingCostOrderCount }} 单缺成本，未计入
        </div>
      </div>
      <!--
        券让利（v3.91）：营业额是券后净已收，光看它看不出做了多少让步。
        这一格不参与毛利 —— 毛利算的是商品成本，让利是「少收的钱」，两者不是一回事，
        混在一起会得出「发券亏了钱」这种过度结论。
      -->
      <div class="card">
        <div class="card-label">券让利</div>
        <div class="card-value">{{ overview ? money(overview.discountAmount) : '—' }}</div>
        <div class="card-sub">券抵扣合计，已从营业额里扣掉</div>
        <div v-if="overview && overview.discountAmount > 0" class="card-note">
          不含配送费 · 只算已接单及之后的有效单
        </div>
      </div>
    </div>

    <!-- 趋势 -->
    <div class="block">
      <div class="block-head">
        <span class="block-title">趋势</span>
        <el-radio-group v-model="granularity" size="small" @change="loadTrend">
          <el-radio-button value="day">按日</el-radio-button>
          <el-radio-button value="week">按周</el-radio-button>
          <el-radio-button value="month">按月</el-radio-button>
        </el-radio-group>
      </div>

      <!--
        图表容器常驻、不随空态销毁：ECharts 实例挂在 DOM 上，
        用 v-if 拆掉容器再重建会出现「宽高为 0」的空白图。
        空态用一层覆盖层，图本身清空。
      -->
      <div class="chart-wrap">
        <div ref="chartRef" class="chart" />
        <el-empty
          v-if="!points.length"
          class="chart-empty"
          description="这段时间没有供餐记录"
          :image-size="72"
        />
      </div>

      <div v-if="hasPartial" class="muted footnote">
        带 * 的周期只含区间内的天数，不可与完整周期直接比高度
      </div>
    </div>

    <div class="grid2">
      <!-- 销量 -->
      <div class="block">
        <div class="block-head">
          <span class="block-title">销量 Top10</span>
          <span class="muted">按份数</span>
        </div>
        <div v-if="rankRows.length" class="bars">
          <div v-for="row in rankRows" :key="row.comboId" class="bar-row">
            <span class="bar-name" :title="row.name">{{ row.name }}</span>
            <div class="bar-track">
              <div class="bar-fill" :style="{ width: barWidth(row.qty, maxQty) }" />
            </div>
            <span class="bar-value">{{ row.qty }}</span>
          </div>
        </div>
        <el-empty v-else description="没有销量" :image-size="60" />
        <div class="muted footnote">改名不拆分销量，显示最近一笔订单的名字</div>
      </div>

      <!-- 区域 -->
      <div class="block">
        <div class="block-head">
          <span class="block-title">区域分布</span>
          <span class="muted">按订单地址快照</span>
        </div>
        <div v-if="regionRows.length" class="bars">
          <div v-for="row in regionRows" :key="row.key" class="bar-row">
            <span class="bar-name" :title="row.name">{{ row.name }}</span>
            <div class="bar-track">
              <div class="bar-fill region" :style="{ width: barWidth(row.orderCount, maxRegionCount) }" />
            </div>
            <span class="bar-value">{{ row.orderCount }} 单</span>
          </div>
        </div>
        <el-empty v-else description="没有订单" :image-size="60" />
        <div class="muted footnote">自取与未记录各占一行，不并入任何区域</div>
      </div>
    </div>

    <!-- 毛利：异常置顶。异常要看得见，但不能打乱「前 10 名」的含义 -->
    <div class="block">
      <div class="block-head">
        <span class="block-title">毛利</span>
        <span class="muted">按商品口径（售价 − 该供餐日生效成本），与总账口径不同</span>
      </div>

      <div v-if="abnormal.length" class="abnormal">
        <div class="abnormal-title">毛利率为负（{{ abnormal.length }}）</div>
        <div v-for="row in abnormal" :key="'a' + row.comboId" class="abnormal-row">
          <span class="abnormal-name">{{ row.name }}</span>
          <span class="abnormal-qty">{{ row.qty }} 份</span>
          <span class="abnormal-margin">{{ percent(row.grossMargin) }}</span>
        </div>
      </div>

      <el-table v-if="rankRows.length" :data="rankRows" size="small" :border="false">
        <el-table-column prop="name" label="盒饭" min-width="140" show-overflow-tooltip />
        <el-table-column prop="qty" label="份数" width="80" align="right" />
        <el-table-column label="商品金额" width="110" align="right">
          <template #default="{ row }">{{ money(row.goodsAmount) }}</template>
        </el-table-column>
        <el-table-column label="成本" width="110" align="right">
          <template #default="{ row }">
            <span v-if="row.cost === null" class="muted">—</span>
            <span v-else>{{ money(row.cost) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="毛利" width="110" align="right">
          <template #default="{ row }">
            <span v-if="row.grossProfit === null" class="muted">—</span>
            <span v-else :class="{ negative: row.grossProfit < 0 }">{{ money(row.grossProfit) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="毛利率" width="100" align="right">
          <template #default="{ row }">
            <span v-if="row.grossMargin === null" class="muted">—</span>
            <span v-else :class="{ negative: row.grossMargin < 0 }">{{ percent(row.grossMargin) }}</span>
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-else description="没有可统计的盒饭" :image-size="60" />
    </div>

    <div class="muted footnote">
      销量与区域按当前订单；毛利按各供餐日生效成本（改菜价不翻旧账）；缺成本的盒饭显示「—」，
      不按 0 计入。客单价的分母是「已收到钱的单数」，与订单数不是同一个数。
      「券让利」是券抵扣的合计，它已经从营业额里扣掉了，不重复计入成本。
    </div>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
// 按需引入：只注册折线 + 网格 + tooltip + 图例 + Canvas 渲染器。
// 全量 import 'echarts' 会把地图、关系图、3D 全打进来（1MB+），这页一个都用不到
import * as echarts from 'echarts/core';
import { LineChart } from 'echarts/charts';
import { GridComponent, LegendComponent, TooltipComponent } from 'echarts/components';
import { CanvasRenderer } from 'echarts/renderers';
import http from '../../api';

echarts.use([LineChart, GridComponent, TooltipComponent, LegendComponent, CanvasRenderer]);

const rangeKey = ref('7');
const customRange = ref([]);
const from = ref('');
const to = ref('');
const granularity = ref('day');
const loading = ref(false);

const overview = ref(null);
const points = ref([]);
const comboRows = ref([]);
const regionRows = ref([]);

/** 本地日期字符串。不能用 toISOString：那是 UTC，东八区凌晨会差一天。 */
function dayStr(date) {
  const y = date.getFullYear();
  const m = String(date.getMonth() + 1).padStart(2, '0');
  const d = String(date.getDate()).padStart(2, '0');
  return `${y}-${m}-${d}`;
}

function applyRange() {
  if (rangeKey.value === 'custom') {
    if (Array.isArray(customRange.value) && customRange.value.length === 2) {
      from.value = customRange.value[0];
      to.value = customRange.value[1];
    }
    return;
  }
  const days = Number(rangeKey.value);
  const end = new Date();
  const start = new Date();
  start.setDate(start.getDate() - (days - 1));
  from.value = dayStr(start);
  to.value = dayStr(end);
}

async function loadAll() {
  applyRange();
  if (!from.value || !to.value) {
    return;
  }
  loading.value = true;
  try {
    const params = { from: from.value, to: to.value };
    // 四个端点并发：合成一个大接口会让「切趋势粒度」变成整页重载
    const [ov, trend, combo, region] = await Promise.all([
      http.get('/admin/stat/overview', { params }),
      http.get('/admin/stat/trend', { params: { ...params, granularity: granularity.value } }),
      // 多取 3 条：负毛利的行要从 Top10 里剔除放进异常区，不多取就会少几条
      http.get('/admin/stat/combo-rank', { params: { ...params, limit: 13 } }),
      http.get('/admin/stat/region-rank', { params }),
    ]);
    overview.value = ov;
    points.value = trend || [];
    comboRows.value = combo || [];
    regionRows.value = region || [];
  } catch (e) {
    // 拦截器已经弹过提示，这里不再重复
  } finally {
    loading.value = false;
  }
}

/** 切粒度只重查趋势：指标卡与排行不受粒度影响，重查是浪费也会闪。 */
async function loadTrend() {
  try {
    points.value =
      (await http.get('/admin/stat/trend', {
        params: { from: from.value, to: to.value, granularity: granularity.value },
      })) || [];
  } catch (e) {
    /* 同上 */
  }
}

function onRangeChange() {
  loadAll();
}

function onCustomChange() {
  loadAll();
}

function money(cent) {
  if (cent === null || cent === undefined) {
    return '—';
  }
  return (
    '¥' +
    (cent / 100).toLocaleString('zh-CN', {
      minimumFractionDigits: 2,
      maximumFractionDigits: 2,
    })
  );
}

/** 毛利率存的是万分比整数（6535 = 65.35%） */
function percent(rate) {
  if (rate === null || rate === undefined) {
    return '—';
  }
  return (rate / 100).toFixed(1) + '%';
}

function barWidth(value, max) {
  if (!max) {
    return '0%';
  }
  return Math.max(2, Math.round((value / max) * 100)) + '%';
}

const hasPartial = computed(() => points.value.some((p) => p.partial));

const abnormal = computed(() =>
  comboRows.value.filter((r) => r.grossMargin !== null && r.grossMargin < 0).slice(0, 3)
);

const rankRows = computed(() =>
  comboRows.value.filter((r) => !(r.grossMargin !== null && r.grossMargin < 0)).slice(0, 10)
);

const maxQty = computed(() => Math.max(...comboRows.value.map((r) => r.qty), 1));
const maxRegionCount = computed(() => Math.max(...regionRows.value.map((r) => r.orderCount), 1));

/**
 * 折线图交给 ECharts（按需引入，只注册这条线用到的模块）。
 *
 * <p>原先手写过一版 SVG：线形能画干净，但悬停查数要靠 SVG 原生 {@code <title>}，
 * 得停一秒才弹且是浏览器默认灰框。这页是每天开店、打烊各看一次的工具，
 * 「点上去立刻读出那天的数」是刚需 —— 图表的价值一半在交互，不在静态线形。
 *
 * <p>只装 {@code LineChart} + 网格 / tooltip / 图例 + Canvas 渲染器，
 * 打包后这个 chunk 约 +200KB（gzip +70KB），且只在打开这页时加载。
 */
const chartRef = ref(null);
let chart = null;

function renderChart() {
  if (!chartRef.value) {
    return;
  }
  if (!chart) {
    chart = echarts.init(chartRef.value);
  }
  const list = points.value;
  if (!list.length) {
    chart.clear();
    return;
  }

  // 轴与系列都取自 Element 的主题变量：写死 #409eff 会在换主题后与全站不同色
  const styles = getComputedStyle(document.documentElement);
  const primary = styles.getPropertyValue('--el-color-primary').trim() || '#409eff';
  const warning = styles.getPropertyValue('--el-color-warning').trim() || '#e6a23c';
  const textColor = styles.getPropertyValue('--el-text-color-secondary').trim() || '#909399';
  const splitColor = styles.getPropertyValue('--el-border-color-lighter').trim() || '#ebeef5';

  // X 轴标签最多 8 个：90 天区间里一天一个标签会糊成一条黑边
  const step = Math.max(1, Math.ceil(list.length / 8));

  chart.setOption(
    {
      animationDuration: 260,
      grid: { left: 16, right: 20, top: 44, bottom: 8, containLabel: true },
      legend: {
        top: 0,
        right: 0,
        itemWidth: 14,
        itemHeight: 8,
        textStyle: { color: textColor, fontSize: 12 },
        data: ['营业额（元）', '订单数（单）'],
      },
      // 十字准星：鼠标停在任意位置都能读出当天两个数，不用去瞄准那个点
      tooltip: {
        trigger: 'axis',
        axisPointer: { type: 'cross', label: { backgroundColor: primary } },
        formatter(params) {
          const index = params[0].dataIndex;
          const point = list[index];
          const flag = point.partial ? '（不完整周期）' : '';
          return [
            `<div style="margin-bottom:4px">${point.label}${flag}</div>`,
            `<div>营业额　<b>${money(point.revenue)}</b></div>`,
            `<div>订单数　<b>${point.orderCount} 单</b></div>`,
          ].join('');
        },
      },
      xAxis: {
        type: 'category',
        boundaryGap: false,
        data: list.map((p) => (p.partial ? p.label + '*' : p.label)),
        axisLine: { lineStyle: { color: splitColor } },
        axisTick: { show: false },
        axisLabel: {
          color: textColor,
          fontSize: 11,
          interval: (index) => index % step === 0 || index === list.length - 1,
        },
      },
      yAxis: [
        {
          type: 'value',
          name: '元',
          nameTextStyle: { color: primary, fontSize: 11, align: 'right' },
          splitLine: { lineStyle: { color: splitColor } },
          axisLabel: { color: primary, fontSize: 11 },
        },
        {
          type: 'value',
          name: '单',
          nameTextStyle: { color: warning, fontSize: 11, align: 'left' },
          splitLine: { show: false },
          axisLabel: { color: warning, fontSize: 11 },
        },
      ],
      series: [
        {
          name: '营业额（元）',
          type: 'line',
          yAxisIndex: 0,
          // 金额在分上算，这里除以 100 只为显示；tooltip 仍用原始的分，避免二次换算误差
          data: list.map((p) => p.revenue / 100),
          showSymbol: list.length <= 31,
          symbolSize: 5,
          lineStyle: { width: 2, color: primary },
          itemStyle: { color: primary },
          areaStyle: { color: primary, opacity: 0.12 },
          emphasis: { focus: 'series' },
        },
        {
          name: '订单数（单）',
          type: 'line',
          yAxisIndex: 1,
          data: list.map((p) => p.orderCount),
          showSymbol: list.length <= 31,
          symbolSize: 4,
          lineStyle: { width: 1.6, color: warning, type: 'dashed' },
          itemStyle: { color: warning },
          emphasis: { focus: 'series' },
        },
      ],
    },
    true
  );
}

function onResize() {
  if (chart) {
    chart.resize();
  }
}

// flush: 'post' 保证容器已完成布局再画，否则首帧宽度为 0
watch(points, renderChart, { flush: 'post' });

onMounted(() => {
  loadAll();
  window.addEventListener('resize', onResize);
});

onBeforeUnmount(() => {
  window.removeEventListener('resize', onResize);
  if (chart) {
    chart.dispose();
    chart = null;
  }
});
</script>

<style scoped>
.cards {
  display: grid;
  /* 五张卡：写死 4 列会让第五张孤零零占半个屏，auto-fit 让它自己排满一行 */
  grid-template-columns: repeat(auto-fit, minmax(170px, 1fr));
  gap: 12px;
  margin: 12px 0 4px;
}

.card {
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
  padding: 12px 14px;
  background: var(--el-fill-color-blank);
}

.card.warn {
  border-color: var(--el-color-danger-light-5);
}

.card-label {
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

.card-value {
  margin-top: 6px;
  font-size: 22px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}

.card-sub {
  margin-top: 4px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.card-warn {
  margin-top: 4px;
  font-size: 12px;
  color: var(--el-color-warning);
}

.card-note {
  margin-top: 4px;
  font-size: 12px;
  color: var(--el-text-color-placeholder);
}

.block {
  margin-top: 16px;
  border-top: 1px solid var(--el-border-color-lighter);
  padding-top: 12px;
}

.block-head {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 8px;
}

.block-title {
  font-weight: 600;
}

/* 推到右边，让粒度切换与标题分居两端 */
.block-head > .el-radio-group,
.block-head > .muted {
  margin-left: auto;
}

/* ECharts 容器必须有确定高度，否则初始化时算出 0 高，画出来是空白 */
.chart-wrap {
  position: relative;
}

.chart {
  width: 100%;
  height: 300px;
}

/* 空态盖在图上：容器不能拆，拆了再建会拿到 0 宽高 */
.chart-empty {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  background: var(--el-bg-color);
}

.grid2 {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 20px;
}

.bars {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.bar-row {
  display: grid;
  grid-template-columns: 110px 1fr 56px;
  align-items: center;
  gap: 8px;
  font-size: 13px;
}

.bar-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.bar-track {
  height: 10px;
  border-radius: 5px;
  background: var(--el-fill-color-light);
  overflow: hidden;
}

.bar-fill {
  height: 100%;
  border-radius: 5px;
  background: var(--el-color-primary);
}

.bar-fill.region {
  background: var(--el-color-success);
}

.bar-value {
  text-align: right;
  color: var(--el-text-color-secondary);
  font-variant-numeric: tabular-nums;
}

.abnormal {
  border: 1px solid var(--el-color-danger-light-5);
  border-radius: 6px;
  padding: 8px 12px;
  margin-bottom: 10px;
  background: var(--el-color-danger-light-9);
}

.abnormal-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--el-color-danger);
  margin-bottom: 4px;
}

.abnormal-row {
  display: grid;
  grid-template-columns: 1fr 64px 72px;
  font-size: 13px;
  color: var(--el-color-danger);
  padding: 2px 0;
}

.abnormal-qty {
  text-align: right;
}

.abnormal-margin {
  text-align: right;
  font-weight: 600;
}

.negative {
  color: var(--el-color-danger);
}

.footnote {
  margin-top: 8px;
  font-size: 12px;
  line-height: 1.7;
}

@media (max-width: 1100px) {
  .cards {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .grid2 {
    grid-template-columns: 1fr;
  }
}
</style>
