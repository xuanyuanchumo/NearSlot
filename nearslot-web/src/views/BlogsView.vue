<script setup lang="ts">
/**
 * 热门笔记列表（FR-7 / BL-FE-02）。
 *
 * 语义（ADR-026/027/028）：
 * - 热门按 liked 冗余列倒序（服务端排序，前端不排序不 COUNT）；
 * - 点赞幂等（重复点赞后端返回 false，前端按返回值更新状态）；
 * - 详情抽屉含评论列表与发评论（回车提交，防空白）；
 * - a11y：列表语义 ul/li，点赞按钮 aria-label。
 */
import { computed, onMounted, ref } from "vue";
import { ElMessage } from "element-plus";
import PageState from "@/components/PageState.vue";
import {
  addComment,
  fetchComments,
  fetchHotBlogs,
  likeBlog,
  type BlogItem,
  type CommentItem,
} from "@/api/blog";
import { isLoggedIn } from "@/utils/auth";
import { REPORT_REASON_LABELS, submitReport, type ReportReason } from "@/api/contentReport";
import { useRouter } from "vue-router";

const router = useRouter();

const blogs = ref<BlogItem[]>([]);
const loading = ref(false);
const errorMessage = ref("");
const likingId = ref("");

const detailVisible = ref(false);
const detail = ref<BlogItem | null>(null);
const comments = ref<CommentItem[]>([]);
const commentsLoading = ref(false);
const commentDraft = ref("");
const commentSubmitting = ref(false);

const reportVisible = ref(false);
const reportTargetId = ref("");
const reportReason = ref<ReportReason>("spam");
const reportDetail = ref("");
const reportSubmitting = ref(false);

function openReport(targetId: string): void {
  if (!isLoggedIn()) {
    router.push({ name: "login", query: { redirect: router.currentRoute.value.fullPath } });
    return;
  }
  reportTargetId.value = targetId;
  reportReason.value = "spam";
  reportDetail.value = "";
  reportVisible.value = true;
}

async function submitBlogReport(): Promise<void> {
  if (reportSubmitting.value || !reportTargetId.value) return;
  reportSubmitting.value = true;
  try {
    const applied = await submitReport({
      targetType: "blog",
      targetId: reportTargetId.value,
      reason: reportReason.value,
      detail: reportDetail.value,
    });
    if (applied) {
      ElMessage.success("举报已提交，平台管理员将尽快处理");
      reportVisible.value = false;
    } else {
      ElMessage.info("您已举报过该笔记，请勿重复提交");
      reportVisible.value = false;
    }
  } catch {
    // 拦截器统一提示
  } finally {
    reportSubmitting.value = false;
  }
}

const pageState = computed(() => {
  if (loading.value) return "loading" as const;
  if (errorMessage.value) return "error" as const;
  if (blogs.value.length === 0) return "empty" as const;
  return "ready" as const;
});

async function load(): Promise<void> {
  loading.value = true;
  errorMessage.value = "";
  try {
    const page = await fetchHotBlogs();
    blogs.value = page.items;
  } catch (error) {
    errorMessage.value = error instanceof Error ? error.message : "加载笔记失败";
  } finally {
    loading.value = false;
  }
}

/** 点赞：未登录先跳登录（不依赖 401 兜底，与抢约同策略） */
async function handleLike(item: BlogItem): Promise<void> {
  if (!isLoggedIn()) {
    router.push({ name: "login", query: { redirect: router.currentRoute.value.fullPath } });
    return;
  }
  if (likingId.value) return;
  likingId.value = item.id;
  try {
    const applied = await likeBlog(item.id);
    if (applied) {
      item.liked += 1;
      item.isLiked = true;
    }
  } catch {
    // 拦截器统一提示
  } finally {
    likingId.value = "";
  }
}

async function openDetail(item: BlogItem): Promise<void> {
  detail.value = item;
  detailVisible.value = true;
  commentsLoading.value = true;
  comments.value = [];
  try {
    comments.value = await fetchComments(item.id);
  } catch {
    comments.value = [];
  } finally {
    commentsLoading.value = false;
  }
}

async function submitComment(): Promise<void> {
  const blog = detail.value;
  const text = commentDraft.value.trim();
  if (!blog || !text || commentSubmitting.value) return;
  commentSubmitting.value = true;
  try {
    await addComment(blog.id, { content: text });
    commentDraft.value = "";
    const refreshed = await fetchComments(blog.id);
    comments.value = refreshed;
    blog.comments += 1;
  } catch {
    // 拦截器统一提示
  } finally {
    commentSubmitting.value = false;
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
        <h1 class="ns-title">社区笔记</h1>
        <p class="ns-text-muted">履约用户分享的真实体验（发布需已完成订单）</p>
      </div>
      <div class="ns-row">
        <el-button text type="primary" @click="router.push('/blogs/publish')">
          <el-icon><EditPen /></el-icon>
          <span class="ns-btn-text">发布笔记</span>
        </el-button>
        <el-button text @click="router.push('/follows')">
          <el-icon><User /></el-icon>
          <span class="ns-btn-text">我的关注</span>
        </el-button>
        <el-button text @click="router.push('/notifications')">
          <el-icon><Bell /></el-icon>
          <span class="ns-btn-text">消息中心</span>
        </el-button>
        <el-button text @click="router.push('/content-moderation')">
          <el-icon><Flag /></el-icon>
          <span class="ns-btn-text">举报审核</span>
        </el-button>
        <el-button text :loading="loading" @click="load">刷新</el-button>
      </div>
    </header>

    <PageState
      :state="pageState"
      empty-text="还没有笔记"
      :error-text="errorMessage"
      :skeleton-rows="4"
      @retry="load"
    >
      <ul class="ns-list">
        <li v-for="item in blogs" :key="item.id" class="ns-item ns-card" role="listitem">
          <div class="ns-item-main">
            <div class="ns-item-title">
              <strong>{{ item.title }}</strong>
              <span class="ns-text-muted">· {{ item.comments }} 评论</span>
            </div>
            <p class="ns-text-muted ns-blog-content">{{ item.content }}</p>
            <p v-if="item.images.length" class="ns-text-muted">🖼 {{ item.images.length }} 张图</p>
          </div>
          <div class="ns-item-actions">
            <el-button
              size="small"
              :type="item.isLiked ? 'primary' : 'default'"
              :loading="likingId === item.id"
              :aria-label="'点赞 ' + item.title"
              @click="handleLike(item)"
            >
              👍 {{ item.liked }}
            </el-button>
            <el-button size="small" plain @click="openDetail(item)">详情</el-button>
            <el-button
              size="small"
              plain
              :aria-label="'举报 ' + item.title"
              @click="openReport(item.id)"
            >
              举报
            </el-button>
          </div>
        </li>
      </ul>
    </PageState>

    <!-- 详情抽屉：笔记全文 + 评论 -->
    <el-drawer v-model="detailVisible" :title="detail?.title" size="min(92vw, 480px)">
      <template v-if="detail">
        <p class="ns-detail-content">{{ detail.content }}</p>
        <el-divider />
        <h3 class="ns-comments-title">评论（{{ comments.length }}）</h3>
        <div v-if="commentsLoading" v-loading="true" class="ns-comments-loading"></div>
        <ul v-else class="ns-comments" role="list">
          <li v-for="c in comments" :key="c.id" class="ns-comment" role="listitem">
            <p class="ns-comment-content">{{ c.content }}</p>
          </li>
        </ul>
        <div class="ns-comment-form">
          <el-input
            v-model="commentDraft"
            placeholder="写下你的评论"
            maxlength="1024"
            @keydown.enter="submitComment"
          />
          <el-button
            type="primary"
            :loading="commentSubmitting"
            :disabled="!commentDraft.trim()"
            @click="submitComment"
          >
            发送
          </el-button>
        </div>
      </template>
    </el-drawer>

    <!-- 举报弹窗 -->
    <el-dialog v-model="reportVisible" title="举报笔记" width="min(92vw, 440px)">
      <el-form label-position="top">
        <el-form-item label="举报理由">
          <el-select v-model="reportReason" class="ns-report-select">
            <el-option
              v-for="(label, key) in REPORT_REASON_LABELS"
              :key="key"
              :label="label"
              :value="key"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="补充说明（选填）">
          <el-input
            v-model="reportDetail"
            type="textarea"
            :rows="3"
            maxlength="512"
            show-word-limit
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="reportVisible = false">取消</el-button>
        <el-button type="danger" :loading="reportSubmitting" @click="submitBlogReport">
          提交举报
        </el-button>
      </template>
    </el-dialog>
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
}

.ns-item-main {
  display: flex;
  flex-direction: column;
  gap: var(--ns-space-1);
  min-width: 0;
  flex: 1;
}

.ns-item-title {
  display: flex;
  align-items: center;
  gap: var(--ns-space-2);
}

.ns-blog-content {
  margin: 0;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  word-break: break-all;
}

.ns-detail-content {
  white-space: pre-wrap;
  word-break: break-all;
}

.ns-comments {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: var(--ns-space-2);
}

.ns-comment {
  background: var(--el-fill-color-light, #f5f7fa);
  border-radius: 6px;
  padding: var(--ns-space-2);
}

.ns-comment-content {
  margin: 0;
  word-break: break-all;
}

.ns-comments-loading {
  height: 60px;
}

.ns-comment-form {
  display: flex;
  gap: var(--ns-space-2);
  margin-top: var(--ns-space-3);
}

.ns-report-select {
  width: 100%;
}
</style>
