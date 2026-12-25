<script setup lang="ts">
/**
 * UGC 内容举报与工单处理（BL-CONTENT-03 / BL-REVIEW-03 / FR-7 / FR-12）。
 *
 * - 普通登录用户：查看「我的举报」与处理状态；
 * - PLATFORM 角色：查看待处理工单，按「判定违规（下架）」或「驳回」处置；
 *   RESOLVED 由后端在事务内完成目标下架与评价评分回滚。
 */
import { computed, onMounted, ref } from "vue";
import { ElMessage } from "element-plus";
import PageState from "@/components/PageState.vue";
import {
  fetchMyReports,
  fetchPendingReports,
  resolveReport,
  REPORT_REASON_LABELS,
  TARGET_TYPE_LABELS,
  type ReportItem,
  type ResolveAction,
} from "@/api/contentReport";
import { isLoggedIn, isPlatform } from "@/utils/auth";
import { useRouter } from "vue-router";

const router = useRouter();
const activeTab = ref<"mine" | "pending">(isPlatform() ? "pending" : "mine");
const mine = ref<ReportItem[]>([]);
const pending = ref<ReportItem[]>([]);
const loading = ref(false);
const errorMessage = ref("");
const resolvingId = ref("");

const rows = computed(() => (activeTab.value === "pending" ? pending.value : mine.value));
const pageState = computed(() => {
  if (loading.value) return "loading" as const;
  if (errorMessage.value) return "error" as const;
  if (rows.value.length === 0) return "empty" as const;
  return "ready" as const;
});

async function load(): Promise<void> {
  if (!isLoggedIn()) {
    router.push({ name: "login", query: { redirect: router.currentRoute.value.fullPath } });
    return;
  }
  loading.value = true;
  errorMessage.value = "";
  try {
    const tasks: Promise<void>[] = [
      fetchMyReports().then((r) => {
        mine.value = r;
      }),
    ];
    if (isPlatform()) {
      tasks.push(
        fetchPendingReports().then((r) => {
          pending.value = r;
        }),
      );
    }
    await Promise.all(tasks);
  } catch (error) {
    errorMessage.value = error instanceof Error ? error.message : "加载举报记录失败";
  } finally {
    loading.value = false;
  }
}

async function handleResolve(row: ReportItem, action: ResolveAction): Promise<void> {
  if (resolvingId.value) return;
  resolvingId.value = row.id;
  try {
    await resolveReport(row.id, action);
    ElMessage.success(action === "RESOLVED" ? "已判定违规并下架目标" : "已驳回该举报");
    await load();
  } catch {
    // 拦截器统一提示
  } finally {
    resolvingId.value = "";
  }
}

function statusText(status?: string): string {
  if (status === "RESOLVED") return "已处理（违规下架）";
  if (status === "DISMISSED") return "已驳回";
  return "待处理";
}

onMounted(() => {
  void load();
});
</script>

<template>
  <div class="ns-page">
    <header class="ns-header">
      <div>
        <h1 class="ns-title">举报与内容审核</h1>
        <p class="ns-text-muted">查看举报处理进度；平台管理员可处置待审工单</p>
      </div>
      <div class="ns-row">
        <el-button text @click="router.push('/blogs')">
          <el-icon><ArrowLeft /></el-icon>
          <span class="ns-btn-text">返回社区</span>
        </el-button>
        <el-button text :loading="loading" @click="load">刷新</el-button>
      </div>
    </header>

    <el-tabs v-model="activeTab" class="ns-tabs">
      <el-tab-pane label="我的举报" name="mine" />
      <el-tab-pane v-if="isPlatform()" label="待处理工单" name="pending" />
    </el-tabs>

    <PageState
      :state="pageState"
      :error-text="errorMessage"
      empty-text="暂无举报记录"
      :skeleton-rows="3"
      @retry="load"
    >
      <ul v-if="rows.length" class="ns-report-list" role="list">
        <li v-for="row in rows" :key="row.id" class="ns-card ns-report" role="listitem">
          <div class="ns-report-main">
            <div class="ns-row">
              <el-tag size="small">{{
                TARGET_TYPE_LABELS[row.targetType] ?? row.targetType
              }}</el-tag>
              <strong>{{ REPORT_REASON_LABELS[row.reason] ?? row.reason }}</strong>
              <el-tag
                v-if="row.status"
                size="small"
                :type="row.status === 'PENDING' ? 'warning' : 'info'"
              >
                {{ statusText(row.status) }}
              </el-tag>
            </div>
            <p v-if="row.detail" class="ns-text-muted">{{ row.detail }}</p>
            <p class="ns-text-muted ns-report-id">目标 #{{ row.targetId }}</p>
          </div>
          <div v-if="activeTab === 'pending'" class="ns-report-actions">
            <el-button
              type="danger"
              size="small"
              :loading="resolvingId === row.id"
              @click="handleResolve(row, 'RESOLVED')"
            >
              违规下架
            </el-button>
            <el-button
              size="small"
              :loading="resolvingId === row.id"
              @click="handleResolve(row, 'DISMISSED')"
            >
              驳回
            </el-button>
          </div>
        </li>
      </ul>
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
  margin-bottom: var(--ns-space-3);
}
.ns-tabs {
  margin-bottom: var(--ns-space-3);
}
.ns-report-list {
  display: grid;
  gap: var(--ns-space-2);
  list-style: none;
  margin: 0;
  padding: 0;
}
.ns-report {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--ns-space-3);
  padding: var(--ns-space-3);
}
.ns-report-main {
  display: grid;
  gap: var(--ns-space-1);
  min-width: 0;
}
.ns-report-main p {
  margin: 0;
}
.ns-report-id {
  font-size: 12px;
}
.ns-report-actions {
  display: flex;
  gap: var(--ns-space-2);
}
@media (max-width: 600px) {
  .ns-report-actions {
    width: 100%;
  }
  .ns-report-actions :deep(.el-button) {
    flex: 1;
  }
}
</style>
