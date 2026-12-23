<script setup lang="ts">
import { useRouter } from "vue-router";

const router = useRouter();
/**
 * 商家经营报表（BL-OPS-01 / FR-14）。
 *
 * 语义：
 * - 概览四格 + 近 7 日趋势柱状图（纯 CSS 渲染，无需图表库——成熟库优先的
 *   轻量替代，数据量大或需要交互图表时再引 ECharts，ADR-016）；
 * - 收入口径 CONFIRMED+DONE（后端聚合）；缺数据日补零；
 * - 角色语义：MERCHANT 本店 / PLATFORM 全量（后端裁定，前端只渲染）。
 */
import { computed, onMounted, ref } from "vue";
import PageState from "@/components/PageState.vue";
import {
  fetchDailyTrend,
  fetchSummary,
  type ReportSummary,
  type TrendPoint,
} from "@/api/reports";
import { formatCents } from "@/utils/format";

const summary = ref<ReportSummary | null>(null);
const trend = ref<TrendPoint[]>([]);
const loading = ref(false);
const errorMessage = ref("");

const pageState = computed(() => {
  if (loading.value) return "loading" as const;
  if (errorMessage.value) return "error" as const;
  if (summary.value) return "ready" as const;
  return "empty" as const;
});

const maxOrders = computed(() =>
  Math.max(1, ...trend.value.map((t) => Number(t.orders))),
);

/** 后端串化数字（ADR-012）统一转 number 渲染 */
function toNum(v: number | string | undefined | null): number {
  return Number(v ?? 0);
}

/** 状态码 -> 中文（与 AppointmentListView 的字典一致） */
const STATUS_TEXT: Record<string, string> = {
  "1": "待支付",
  "2": "已确认",
  "3": "已取消",
  "4": "已完成",
  "5": "已退款",
};

async function load(): Promise<void> {
  loading.value = true;
  errorMessage.value = "";
  try {
    const [s, t] = await Promise.all([fetchSummary(), fetchDailyTrend(7)]);
    summary.value = s;
    trend.value = t;
  } catch (error) {
    errorMessage.value = error instanceof Error ? error.message : "加载报表失败";
  } finally {
    loading.value = false;
  }
}

onMounted(() => {
  void load();
});
</script>

<template>
  <div class="ns-page">
    <header class="ns-header">
      <div>
        <h1 class="ns-title">经营报表</h1>
        <p class="ns-text-muted">收入口径：支付成功（已确认/已完成）订单</p>
      </div>
      <div class="ns-row">
        <el-button text @click="router.push('/')">
          <el-icon><ArrowLeft /></el-icon>
          <span class="ns-btn-text">返回首页</span>
        </el-button>
        <el-button text :loading="loading" @click="load">刷新</el-button>
      </div>
    </header>

    <PageState :state="pageState" :error-text="errorMessage" :skeleton-rows="3" @retry="load">
      <!-- 概览四格 -->
      <section v-if="summary" class="ns-card ns-overview" aria-live="polite">
        <div class="ns-overview-cell">
          <span class="ns-overview-label">今日订单</span>
          <strong class="ns-overview-value">{{ toNum(summary.todayOrders) }}</strong>
        </div>
        <div class="ns-overview-cell">
          <span class="ns-overview-label">本周订单</span>
          <strong class="ns-overview-value">{{ toNum(summary.weekOrders) }}</strong>
        </div>
        <div class="ns-overview-cell">
          <span class="ns-overview-label">今日收入</span>
          <strong class="ns-overview-value">{{ formatCents(toNum(summary.todayRevenueCent)) }}</strong>
        </div>
        <div class="ns-overview-cell">
          <span class="ns-overview-label">本周收入</span>
          <strong class="ns-overview-value">{{ formatCents(toNum(summary.weekRevenueCent)) }}</strong>
        </div>
      </section>

      <!-- 近 7 日趋势（CSS 柱状图） -->
      <section v-if="trend.length" class="ns-card ns-trend">
        <h2 class="ns-trend-title">近 7 日订单趋势</h2>
        <div class="ns-trend-chart" role="img" aria-label="近 7 日订单柱状图">
          <div v-for="p in trend" :key="p.date" class="ns-trend-col">
            <div class="ns-trend-bar-wrap">
              <div
                class="ns-trend-bar"
                :style="{ height: (Number(p.orders) / maxOrders) * 100 + '%' }"
              ></div>
            </div>
            <span class="ns-trend-count">{{ Number(p.orders) }}</span>
            <span class="ns-trend-date">{{ p.date.slice(5) }}</span>
          </div>
        </div>
      </section>

      <!-- 状态分布 -->
      <section v-if="summary" class="ns-card ns-dist">
        <h2 class="ns-trend-title">订单状态分布</h2>
        <ul class="ns-dist-list" role="list">
          <li
            v-for="(count, code) in summary.statusDistribution"
            :key="code"
            class="ns-dist-row"
            role="listitem"
          >
            <span>{{ STATUS_TEXT[code] ?? code }}</span>
            <strong>{{ count }}</strong>
          </li>
        </ul>
      </section>
    </PageState>
  </div>
</template>

<style scoped>
.ns-header {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--ns-space-3);
  margin-bottom: var(--ns-space-4);
}

.ns-header p {
  margin: var(--ns-space-1) 0 0;
}

.ns-overview {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(120px, 1fr));
  gap: var(--ns-space-3);
  margin-bottom: var(--ns-space-4);
}

.ns-overview-cell {
  display: flex;
  flex-direction: column;
  gap: var(--ns-space-1);
}

.ns-overview-label {
  color: var(--el-text-color-secondary, #909399);
  font-size: 13px;
}

.ns-overview-value {
  font-size: 24px;
}

.ns-trend {
  margin-bottom: var(--ns-space-4);
}

.ns-trend-title,
.ns-dist-title {
  margin: 0 0 var(--ns-space-3);
}

.ns-trend-chart {
  display: flex;
  align-items: flex-end;
  gap: var(--ns-space-2);
  height: 160px;
}

.ns-trend-col {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 2px;
  height: 100%;
}

.ns-trend-bar-wrap {
  flex: 1;
  width: 100%;
  display: flex;
  align-items: flex-end;
  justify-content: center;
}

.ns-trend-bar {
  width: 60%;
  min-height: 2px;
  background: var(--el-color-primary, #409eff);
  border-radius: 3px 3px 0 0;
}

.ns-trend-count {
  font-size: 12px;
}

.ns-trend-date {
  font-size: 11px;
  color: var(--el-text-color-secondary, #909399);
}

.ns-dist-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: var(--ns-space-2);
}

.ns-dist-row {
  display: flex;
  justify-content: space-between;
  padding: var(--ns-space-2) 0;
  border-bottom: 1px solid var(--el-border-color-lighter, #ebeef5);
}
</style>
