<script setup lang="ts">
/**
 * 通知中心（BL-OPS-02 / FR-13）。
 *
 * 语义：
 * - 列表按时间倒序；未读条目加未读标识；
 * - 点击条目标已读（POST read），「全部已读」一次提交；
 * - a11y：通知列表语义 ul/li，未读徽标可被屏幕阅读器读取。
 */
import { computed, onMounted, ref } from "vue";
import { useRouter } from "vue-router";
import { ElMessage } from "element-plus";
import PageState from "@/components/PageState.vue";

const router = useRouter();
import {
  fetchNotifications,
  markAllRead,
  markRead,
  type NotificationItem,
} from "@/api/notification";

const items = ref<NotificationItem[]>([]);
const loading = ref(false);
const errorMessage = ref("");
const markingAll = ref(false);
const markingId = ref("");

const unreadCount = computed(() => items.value.filter((x) => !x.isRead).length);
const pageState = computed(() => {
  if (loading.value) return "loading" as const;
  if (errorMessage.value) return "error" as const;
  if (items.value.length === 0) return "empty" as const;
  return "ready" as const;
});

/** 类型 -> 展示徽标 */
const TYPE_META: Record<string, { text: string; type: "success" | "warning" | "danger" | "info" | "primary" }> = {
  reply: { text: "商家回复", type: "success" },
  like: { text: "点赞", type: "warning" },
  comment: { text: "评论", type: "primary" },
  follow: { text: "关注", type: "info" },
  system: { text: "系统", type: "info" },
};

function typeText(type: string): string {
  return TYPE_META[type]?.text ?? "通知";
}
function typeTag(type: string) {
  return TYPE_META[type]?.type ?? "info";
}

async function load(): Promise<void> {
  loading.value = true;
  errorMessage.value = "";
  try {
    items.value = await fetchNotifications();
  } catch (error) {
    errorMessage.value = error instanceof Error ? error.message : "加载通知失败";
  } finally {
    loading.value = false;
  }
}

async function handleRead(item: NotificationItem): Promise<void> {
  if (item.isRead || markingId.value) return;
  markingId.value = item.id;
  try {
    await markRead(item.id);
    item.isRead = true;
  } catch {
    // 拦截器统一提示
  } finally {
    markingId.value = "";
  }
}

async function handleMarkAll(): Promise<void> {
  if (markingAll.value || unreadCount.value === 0) return;
  markingAll.value = true;
  try {
    await markAllRead();
    items.value = items.value.map((x) => ({ ...x, isRead: true }));
    ElMessage.success("已全部标记为已读");
  } catch {
    // 拦截器统一提示
  } finally {
    markingAll.value = false;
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
        <h1 class="ns-title">通知中心</h1>
        <p class="ns-text-muted">
          未读 {{ unreadCount }} 条
        </p>
      </div>
      <div class="ns-row">
        <el-button text @click="router.push('/')">
          <el-icon><ArrowLeft /></el-icon>
          <span class="ns-btn-text">返回首页</span>
        </el-button>
        <el-button
          text
          :loading="markingAll"
          :disabled="unreadCount === 0"
          @click="handleMarkAll"
        >
          全部已读
        </el-button>
        <el-button text :loading="loading" @click="load">刷新</el-button>
      </div>
    </header>

    <PageState
      :state="pageState"
      empty-text="暂无通知"
      :error-text="errorMessage"
      :skeleton-rows="3"
      @retry="load"
    >
      <ul class="ns-list">
        <li
          v-for="item in items"
          :key="item.id"
          class="ns-item ns-card"
          :class="{ 'ns-item-unread': !item.isRead }"
          role="listitem"
          @click="handleRead(item)"
        >
          <div class="ns-item-main">
            <div class="ns-item-title">
              <strong>{{ item.title }}</strong>
              <el-tag :type="typeTag(item.type)" size="small" disable-transitions>
                {{ typeText(item.type) }}
              </el-tag>
              <span v-if="!item.isRead" class="ns-unread-dot" aria-label="未读"></span>
            </div>
            <p class="ns-text-muted">{{ item.content }}</p>
          </div>
          <span v-if="!item.isRead" class="ns-text-muted ns-read-hint">点击标为已读</span>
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
  margin-bottom: var(--ns-space-4);
}

.ns-header p {
  margin: var(--ns-space-1) 0 0;
}

.ns-list {
  display: flex;
  flex-direction: column;
  gap: var(--ns-space-3);
  list-style: none;
  margin: 0;
  padding: 0;
}

.ns-item {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--ns-space-3);
  cursor: pointer;
}

.ns-item-unread {
  border-left: 3px solid var(--el-color-primary, #409eff);
}

.ns-item-main {
  display: flex;
  flex-direction: column;
  gap: var(--ns-space-1);
  min-width: 0;
}

.ns-item-title {
  display: flex;
  align-items: center;
  gap: var(--ns-space-2);
}

.ns-unread-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--el-color-danger, #f56c6c);
}

.ns-item-main p {
  margin: 0;
  word-break: break-all;
}

.ns-read-hint {
  font-size: 12px;
  white-space: nowrap;
}
</style>
