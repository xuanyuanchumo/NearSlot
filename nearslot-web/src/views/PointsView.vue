<script setup lang="ts">
/**
 * 签到与积分（FR-9 / ADR-029 / BL-FE-02）。
 *
 * 语义：
 * - 签到幂等：重复签到 fresh=false，不重复发积分；
 * - 未读式状态卡：signedToday / continuousDays / monthSignedDays / balance；
 * - 流水走分页（PageResult），changeAmount 正负染色。
 */
import { computed, onMounted, ref } from "vue";
import { ElMessage } from "element-plus";
import PageState from "@/components/PageState.vue";
import {
  fetchPointsLogs,
  fetchSignStatus,
  signToday,
  type PointsLogItem,
  type SignStatus,
} from "@/api/points";
import { isLoggedIn } from "@/utils/auth";
import { useRouter } from "vue-router";

const router = useRouter();

const status = ref<SignStatus | null>(null);
const logs = ref<PointsLogItem[]>([]);
const loading = ref(false);
const errorMessage = ref("");
const signing = ref(false);
const signingResult = ref<{ points: number; continuousDays: number } | null>(null);

const pageState = computed(() => {
  if (loading.value) return "loading" as const;
  if (errorMessage.value) return "error" as const;
  if (!status.value) return "empty" as const;
  return "ready" as const;
});

async function load(): Promise<void> {
  loading.value = true;
  errorMessage.value = "";
  try {
    status.value = await fetchSignStatus();
    const page = await fetchPointsLogs();
    logs.value = page.items;
  } catch (error) {
    errorMessage.value = error instanceof Error ? error.message : "加载积分数据失败";
  } finally {
    loading.value = false;
  }
}

/** 签到：未登录先跳登录；幂等返回 fresh=false 给出提示 */
async function handleSign(): Promise<void> {
  if (!isLoggedIn()) {
    router.push({ name: "login", query: { redirect: router.currentRoute.value.fullPath } });
    return;
  }
  if (signing.value) return;
  signing.value = true;
  try {
    const r = await signToday();
    signingResult.value = { points: r.points, continuousDays: r.continuousDays };
    if (r.fresh) {
      ElMessage.success(`签到成功 +${r.points} 积分，连续 ${r.continuousDays} 天`);
    } else {
      ElMessage.info("今天已签到过啦");
    }
    await load();
  } catch {
    // 拦截器统一提示
  } finally {
    signing.value = false;
  }
}

function sourceText(source: string): string {
  const map: Record<string, string> = {
    SIGN: "签到",
    ORDER: "订单",
    ADMIN: "管理员调整",
    REFUND: "退款",
  };
  return map[source] ?? source;
}

onMounted(() => {
  void load();
});
</script>

<template>
  <div class="ns-page">
    <header class="ns-header">
      <div>
        <h1 class="ns-title">签到与积分</h1>
        <p class="ns-text-muted">每日签到得积分，连续签到有额外奖励</p>
      </div>
      <div class="ns-row">
        <el-button text @click="router.push('/')">
          <el-icon><ArrowLeft /></el-icon>
          <span class="ns-btn-text">返回首页</span>
        </el-button>
        <el-button text :loading="loading" @click="load">刷新</el-button>
      </div>
    </header>

    <PageState
      :state="pageState"
      :error-text="errorMessage"
      :skeleton-rows="3"
      @retry="load"
    >
      <!-- 签到卡片 -->
      <section class="ns-card ns-sign" aria-live="polite">
        <div class="ns-sign-balance">
          <span class="ns-sign-label">积分余额</span>
          <strong class="ns-sign-value">{{ status?.balance ?? 0 }}</strong>
        </div>
        <div class="ns-sign-stats">
          <span>连续签到 <strong>{{ status?.continuousDays ?? 0 }}</strong> 天</span>
          <span>本月已签 <strong>{{ status?.monthSignedDays ?? 0 }}</strong> 天</span>
        </div>
        <el-button
          type="primary"
          size="large"
          :loading="signing"
          :disabled="Boolean(status?.signedToday)"
          @click="handleSign"
        >
          {{ status?.signedToday ? "今日已签到" : "立即签到" }}
        </el-button>
        <p v-if="signingResult" class="ns-text-muted" role="status">
          +{{ signingResult.points }} 积分 · 连续 {{ signingResult.continuousDays }} 天
        </p>
      </section>

      <!-- 流水 -->
      <section class="ns-logs">
        <h2 class="ns-logs-title">积分流水</h2>
        <ul v-if="logs.length" class="ns-logs-list" role="list">
          <li v-for="log in logs" :key="log.id" class="ns-log ns-card" role="listitem">
            <div class="ns-log-main">
              <strong>{{ sourceText(log.source) }}</strong>
              <span class="ns-text-muted">{{ log.remark || "" }}</span>
            </div>
            <div class="ns-log-right">
              <span :class="log.changeAmount >= 0 ? 'ns-points-plus' : 'ns-points-minus'">
                {{ log.changeAmount >= 0 ? "+" : "" }}{{ log.changeAmount }}
              </span>
              <span class="ns-text-muted">{{ log.createdAt }}</span>
            </div>
          </li>
        </ul>
        <p v-else class="ns-text-muted">暂无流水记录</p>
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

.ns-sign {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--ns-space-3);
  margin-bottom: var(--ns-space-4);
}

.ns-sign-balance {
  display: flex;
  flex-direction: column;
}

.ns-sign-label {
  color: var(--el-text-color-secondary, #909399);
  font-size: 13px;
}

.ns-sign-value {
  font-size: 28px;
}

.ns-sign-stats {
  display: flex;
  gap: var(--ns-space-4);
}

.ns-logs-title {
  margin: 0 0 var(--ns-space-3);
}

.ns-logs-list {
  display: flex;
  flex-direction: column;
  gap: var(--ns-space-2);
  list-style: none;
  margin: 0;
  padding: 0;
}

.ns-log {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--ns-space-3);
}

.ns-log-main {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.ns-log-right {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
}

.ns-points-plus {
  color: var(--el-color-success, #67c23a);
  font-weight: 600;
}

.ns-points-minus {
  color: var(--el-color-danger, #f56c6c);
  font-weight: 600;
}
</style>
