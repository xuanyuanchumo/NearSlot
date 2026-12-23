<script setup lang="ts">
import { useRouter } from "vue-router";

const router = useRouter();
/**
 * 关注与粉丝（FR-8 / ADR-028 / BL-FE-02）。
 *
 * 语义：
 * - 统计走冗余计数（followingCount/followerCount/blogCount/likedReceived），不 COUNT；
 * - 列表为 ID 数组（关系服务按缓存优化返回），展示为"用户 #id"占位——
 *   用户昵称解析属后续用户域聚合接口（登记 backlog，不阻塞本页）；
 * - 关注/取关幂等：重复操作返回 false 提示。
 */
import { computed, onMounted, ref } from "vue";
import { ElMessage } from "element-plus";
import PageState from "@/components/PageState.vue";
import {
  fetchFollowers,
  fetchFollowing,
  fetchStat,
  setFollow,
  type FollowStat,
} from "@/api/follow";

const stat = ref<FollowStat | null>(null);
const following = ref<string[]>([]);
const followers = ref<string[]>([]);
const loading = ref(false);
const errorMessage = ref("");
const activeTab = ref<"following" | "followers">("following");
const togglingId = ref("");

const currentList = computed(() =>
  activeTab.value === "following" ? following.value : followers.value,
);
const pageState = computed(() => {
  if (loading.value) return "loading" as const;
  if (errorMessage.value) return "error" as const;
  return "ready" as const;
});

async function load(): Promise<void> {
  loading.value = true;
  errorMessage.value = "";
  try {
    const [s, f, w] = await Promise.all([fetchStat(), fetchFollowing(), fetchFollowers()]);
    stat.value = s;
    following.value = f;
    followers.value = w;
  } catch (error) {
    errorMessage.value = error instanceof Error ? error.message : "加载社交数据失败";
  } finally {
    loading.value = false;
  }
}

async function handleToggle(userId: string): Promise<void> {
  if (togglingId.value) return;
  togglingId.value = userId;
  try {
    const changed = await setFollow(userId, false);
    if (changed) {
      following.value = following.value.filter((x) => x !== userId);
      if (stat.value) {
        stat.value = {
          ...stat.value,
          followingCount: Math.max(stat.value.followingCount - 1, 0),
        };
      }
      ElMessage.success("已取消关注");
    } else {
      ElMessage.info("状态未变化");
    }
  } catch {
    // 拦截器统一提示
  } finally {
    togglingId.value = "";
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
        <h1 class="ns-title">关注与粉丝</h1>
        <p class="ns-text-muted">社交统计走冗余计数，实时可靠</p>
      </div>
      <div class="ns-row">
        <el-button text @click="router.push('/')">
          <el-icon><ArrowLeft /></el-icon>
          <span class="ns-btn-text">返回首页</span>
        </el-button>
        <el-button text :loading="loading" @click="load">刷新</el-button>
      </div>
    </header>

    <PageState :state="pageState" :error-text="errorMessage" :skeleton-rows="2" @retry="load">
      <!-- 统计卡 -->
      <section v-if="stat" class="ns-card ns-stat" aria-live="polite">
        <div class="ns-stat-cell">
          <strong>{{ stat.followingCount }}</strong>
          <span>关注</span>
        </div>
        <div class="ns-stat-cell">
          <strong>{{ stat.followerCount }}</strong>
          <span>粉丝</span>
        </div>
        <div class="ns-stat-cell">
          <strong>{{ stat.blogCount }}</strong>
          <span>笔记</span>
        </div>
        <div class="ns-stat-cell">
          <strong>{{ stat.likedReceived }}</strong>
          <span>获赞</span>
        </div>
      </section>

      <!-- 列表切换 -->
      <el-tabs v-model="activeTab">
        <el-tab-pane label="我的关注" name="following" />
        <el-tab-pane label="我的粉丝" name="followers" />
      </el-tabs>

      <ul class="ns-list" role="list">
        <li
          v-for="uid in currentList"
          :key="activeTab + uid"
          class="ns-item ns-card"
          role="listitem"
        >
          <div class="ns-item-main">
            <strong>用户 #{{ uid }}</strong>
            <span class="ns-text-muted">昵称解析待用户域聚合接口（backlog 登记）</span>
          </div>
          <div class="ns-item-actions">
            <el-button
              v-if="activeTab === 'following'"
              size="small"
              type="danger"
              plain
              :loading="togglingId === uid"
              @click="handleToggle(uid)"
            >
              取消关注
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
  margin-bottom: var(--ns-space-4);
}

.ns-header p {
  margin: var(--ns-space-1) 0 0;
}

.ns-stat {
  display: flex;
  justify-content: space-around;
  gap: var(--ns-space-3);
  margin-bottom: var(--ns-space-4);
}

.ns-stat-cell {
  display: flex;
  flex-direction: column;
  align-items: center;
}

.ns-stat-cell strong {
  font-size: 22px;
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
  align-items: center;
  justify-content: space-between;
  gap: var(--ns-space-3);
}

.ns-item-main {
  display: flex;
  flex-direction: column;
  min-width: 0;
}
</style>
