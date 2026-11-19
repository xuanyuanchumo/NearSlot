<script setup lang="ts">
/**
 * 发布笔记（FR-7 / ADR-026 / BL-FE-02）。
 *
 * 履约驱动语义：
 * - 订单下拉数据源 = 我的已完成订单（GET /appointments?status=4）；
 * - 后端 publish 仍会经 CompletedOrderQuery 校验（前端选择只是体验优化，
 *   不是第二套校验口径——安全与正确性单点在后端）；
 * - 一单一笔记：重复提交后端 40001/唯一键兜底，前端展示后端消息。
 */
import { computed, onMounted, ref } from "vue";
import { ElMessage } from "element-plus";
import { useRouter } from "vue-router";
import { publishBlog, type PublishPayload } from "@/api/blog";
import { uploadImage, type UploadResult } from "@/api/files";
import { fetchAppointments } from "@/api/appointment";
import { isLoggedIn } from "@/utils/auth";
import type { Appointment } from "@/types/api";

const router = useRouter();

const doneOrders = ref<Appointment[]>([]);
const orderId = ref("");
const title = ref("");
const content = ref("");
const images = ref<UploadResult[]>([]);
const uploading = ref(false);
const submitting = ref(false);
const loadingOrders = ref(false);
const errorMessage = ref("");

const canSubmit = computed(
  () =>
    orderId.value !== "" &&
    title.value.trim().length > 0 &&
    content.value.trim().length > 0 &&
    !submitting.value &&
    !uploading.value,
);

async function loadOrders(): Promise<void> {
  loadingOrders.value = true;
  try {
    // 4 = DONE（契约见 AppointmentListView 的 ORDER_STATUS_MAP）
    doneOrders.value = (await fetchAppointments(4)) || [];
  } catch (error) {
    errorMessage.value = error instanceof Error ? error.message : "加载已完成订单失败";
  } finally {
    loadingOrders.value = false;
  }
}

async function handleUpload(event: Event): Promise<void> {
  const input = event.target as HTMLInputElement;
  const files = Array.from(input.files ?? []);
  for (const file of files) {
    if (images.value.length >= 9) {
      ElMessage.warning("最多 9 张图");
      break;
    }
    uploading.value = true;
    try {
      images.value.push(await uploadImage(file));
    } catch (error) {
      ElMessage.error(error instanceof Error ? error.message : "图片上传失败");
    } finally {
      uploading.value = false;
    }
  }
  input.value = "";
}

async function submit(): Promise<void> {
  if (!isLoggedIn()) {
    router.push({ name: "login", query: { redirect: router.currentRoute.value.fullPath } });
    return;
  }
  if (!canSubmit.value) return;
  submitting.value = true;
  try {
    const payload: PublishPayload = {
      orderId: orderId.value,
      title: title.value.trim(),
      content: content.value.trim(),
      images: images.value.map((u) => u.url).join(",") || undefined,
    };
    await publishBlog(payload);
    ElMessage.success("笔记已发布");
    router.push({ name: "blogs" });
  } catch {
    // 40001（订单未完成/重复发布）等由拦截器统一提示
  } finally {
    submitting.value = false;
  }
}

onMounted(() => {
  void loadOrders();
});
</script>

<template>
  <div class="ns-page">
    <header class="ns-header">
      <div>
        <h1 class="ns-title">发布笔记</h1>
        <p class="ns-text-muted">履约驱动：仅可选择你已完成的订单（防刷内容，ADR-026）</p>
      </div>
      <div class="ns-row">
        <el-button text @click="router.push('/')">
          <el-icon><ArrowLeft /></el-icon>
          <span class="ns-btn-text">返回首页</span>
        </el-button>
      </div>
    </header>

    <el-form label-position="top" class="ns-card ns-publish">
      <el-form-item label="已完成订单">
        <el-select
          v-model="orderId"
          placeholder="选择要分享的已完成订单"
          :loading="loadingOrders"
          style="width: 100%"
        >
          <el-option
            v-for="o in doneOrders"
            :key="o.id"
            :label="'订单 ' + o.id + (o.shopId ? ' · 店铺 ' + o.shopId : '')"
            :value="o.id"
          />
        </el-select>
        <p v-if="doneOrders.length === 0 && !loadingOrders" class="ns-text-muted">
          暂无已完成订单——完成一次核销后即可分享体验
        </p>
      </el-form-item>
      <el-form-item label="标题">
        <el-input v-model="title" maxlength="128" placeholder="一句话概括体验" />
      </el-form-item>
      <el-form-item label="内容">
        <el-input
          v-model="content"
          type="textarea"
          :rows="6"
          placeholder="详细描述服务体验"
        />
      </el-form-item>
      <el-form-item label="图片（可选，最多 9 张）">
        <input type="file" accept="image/*" multiple @change="handleUpload" />
        <ul v-if="images.length" class="ns-uploads">
          <li v-for="u in images" :key="u.key">{{ u.url }}</li>
        </ul>
      </el-form-item>
      <p v-if="errorMessage" class="ns-text-muted">{{ errorMessage }}</p>
      <el-button
        type="primary"
        :loading="submitting"
        :disabled="!canSubmit"
        @click="submit"
      >
        发布笔记
      </el-button>
    </el-form>
  </div>
</template>

<style scoped>
.ns-header {
  margin-bottom: var(--ns-space-4);
}

.ns-header p {
  margin: var(--ns-space-1) 0 0;
}

.ns-publish {
  display: flex;
  flex-direction: column;
}

.ns-uploads {
  list-style: none;
  margin: var(--ns-space-2) 0 0;
  padding: 0;
}
</style>
