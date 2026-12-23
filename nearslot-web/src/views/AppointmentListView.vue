<script setup lang="ts">
/** 我的预约：列表 + 状态标签 + 取消（二次确认 + 防重复） */
import { computed, onMounted, ref } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import PageState from "@/components/PageState.vue";
import { cancelAppointment, fetchAppointments } from "@/api/appointment";
import { submitReview } from "@/api/review";
import { uploadImage, type UploadResult } from "@/api/files";
import { APPOINTMENT_STATUS_TEXT, type Appointment, type AppointmentStatus } from "@/types/api";
import { formatCents, formatDateTimeInZone } from "@/utils/format";

const appointments = ref<Appointment[]>([]);
const loading = ref(false);
const errorMessage = ref("");
const cancellingId = ref("");

const pageState = computed(() => {
  if (loading.value) return "loading" as const;
  if (errorMessage.value) return "error" as const;
  if (appointments.value.length === 0) return "empty" as const;
  return "ready" as const;
});

/** 状态 -> Element Plus tag 类型 */
const STATUS_TAG: Record<AppointmentStatus, "success" | "warning" | "danger" | "info" | "primary"> =
  {
    PENDING: "info",
    HELD: "warning",
    CONFIRMED: "success",
    CANCELLED: "info",
    EXPIRED: "danger",
    COMPLETED: "success",
    NO_SHOW: "danger",
  };

function tagType(status: AppointmentStatus) {
  return STATUS_TAG[status] ?? "info";
}

function statusText(status: AppointmentStatus): string {
  return APPOINTMENT_STATUS_TEXT[status] ?? status;
}

/**
 * 后端 OrderStatus → 前端 AppointmentStatus 字典。
 *
 * 契约分裂的收敛点（2026-11-17 审计）：后端用**数字**枚举码
 * （1 PENDING / 2 CONFIRMED / 3 CANCELLED / 4 DONE / 5 REFUNDED），
 * 前端 types/api.ts 用字符串字面量。二者必须显式映射，
 * 否则状态标签恒显示原始数字、取消按钮的 canCancel 判断恒为 false。
 */
const ORDER_STATUS_MAP: Record<number, AppointmentStatus> = {
  1: "PENDING",
  2: "CONFIRMED",
  3: "CANCELLED",
  4: "COMPLETED",
  5: "CANCELLED", // 已退款：对用户而言等同已取消
};

function normalizeAppointment(row: Appointment & { status: number | AppointmentStatus }): Appointment {
  const raw = row.status;
  const status: AppointmentStatus =
    typeof raw === "number" ? (ORDER_STATUS_MAP[raw] ?? "PENDING") : raw;
  return { ...row, status };
}

async function loadAppointments(): Promise<void> {
  loading.value = true;
  errorMessage.value = "";
  try {
    // 后端 GET /appointments 返回裸数组（不是 PageResult），
    // 且 status 是**数字**（OrderStatus code：1待支付 2已确认 3已取消 4已完成 5已退款）。
    // 2026-11-17 审计修复：此前按 page.items 取值，列表恒空。
    const rows = await fetchAppointments();
    appointments.value = rows.map(normalizeAppointment);
  } catch (error) {
    errorMessage.value = error instanceof Error ? error.message : "加载预约列表失败";
  } finally {
    loading.value = false;
  }
}

async function handleCancel(item: Appointment): Promise<void> {
  if (cancellingId.value) return; // 防重复点击
  try {
    await ElMessageBox.confirm(
      `确认取消 ${formatDateTimeInZone(item.startsAt, item.tzId)} 的预约吗？`,
      "取消预约",
      { type: "warning", confirmButtonText: "确认取消", cancelButtonText: "再想想" },
    );
  } catch {
    return; // 用户放弃
  }

  cancellingId.value = item.id;
  try {
    await cancelAppointment(item.id);
    ElMessage.success("预约已取消");
    // 服务端状态回查优先于本地修改
    await loadAppointments();
  } catch {
    // 错误提示已在拦截器统一出口处理
  } finally {
    cancellingId.value = "";
  }
}

function canCancel(item: Appointment): boolean {
  return item.status === "HELD" || item.status === "CONFIRMED" || item.status === "PENDING";
}

/* ------------------------- 评价（FR-12 / BL-FE-01） ------------------------- */

const reviewVisible = ref(false);
const reviewOrder = ref<Appointment | null>(null);
const reviewRating = ref(5);
const reviewContent = ref("");
const reviewAnonymous = ref(false);
const reviewFiles = ref<File[]>([]);
const reviewUploaded = ref<UploadResult[]>([]);
const reviewSubmitting = ref(false);

function canReview(item: Appointment): boolean {
  // 后端 FR-12：仅本人已完成订单可评（一单一评，重复提交 40001）
  return item.status === "COMPLETED";
}

function openReview(item: Appointment): void {
  reviewOrder.value = item;
  reviewRating.value = 5;
  reviewContent.value = "";
  reviewAnonymous.value = false;
  reviewFiles.value = [];
  reviewUploaded.value = [];
  reviewVisible.value = true;
}

async function handleUploadChange(): Promise<void> {
  for (const file of reviewFiles.value) {
    try {
      reviewUploaded.value.push(await uploadImage(file));
    } catch (error) {
      ElMessage.error(error instanceof Error ? error.message : "图片上传失败");
    }
  }
  reviewFiles.value = [];
}

async function handleReviewSubmit(): Promise<void> {
  const order = reviewOrder.value;
  if (!order || reviewSubmitting.value) return;
  reviewSubmitting.value = true;
  try {
    await submitReview({
      orderId: order.id,
      rating: reviewRating.value,
      content: reviewContent.value.trim() || undefined,
      images: reviewUploaded.value.map((u) => u.url).join(",") || undefined,
      anonymous: reviewAnonymous.value,
    });
    ElMessage.success("评价已提交");
    reviewVisible.value = false;
    // FR-12：技师评分聚合在服务端回写，这里无需本地刷新列表
  } catch {
    // 40001（越界/重复）等由拦截器统一提示
  } finally {
    reviewSubmitting.value = false;
  }
}

onMounted(() => {
  void loadAppointments();
});
</script>

<template>
  <div class="ns-page">
    <header class="ns-header">
      <div>
        <h1 class="ns-title">我的预约</h1>
        <p class="ns-text-muted">查看预约状态、取消或前往支付</p>
      </div>
      <div class="ns-row">
        <el-button text :loading="loading" @click="loadAppointments">
          <el-icon><Refresh /></el-icon>
          <span class="ns-btn-text">刷新</span>
        </el-button>
        <el-button text @click="$router.push('/')">去逛逛</el-button>
      </div>
    </header>

    <PageState
      :state="pageState"
      empty-text="还没有预约记录"
      empty-action-text="去选一个时段"
      :error-text="errorMessage"
      :skeleton-rows="4"
      @action="$router.push('/')"
      @retry="loadAppointments"
    >
      <div class="ns-list">
        <article v-for="item in appointments" :key="item.id" class="ns-item ns-card">
          <div class="ns-item-main">
            <div class="ns-item-title">
              <strong>{{ item.shopName || "服务商" }}</strong>
              <el-tag :type="tagType(item.status)" size="small" disable-transitions>
                {{ statusText(item.status) }}
              </el-tag>
            </div>
            <p class="ns-text-muted">
              {{ formatDateTimeInZone(item.startsAt, item.tzId) }}
              <span v-if="item.technicianName"> · 技师 {{ item.technicianName }}</span>
            </p>
            <p class="ns-text-muted">
              预约单号 {{ item.id }}
              <span v-if="item.amountCents !== undefined">
                · {{ formatCents(item.amountCents) }}</span
              >
            </p>
          </div>

          <div class="ns-item-actions">
            <el-button
              v-if="canReview(item)"
              type="primary"
              plain
              size="small"
              @click="openReview(item)"
            >
              评价
            </el-button>
            <el-button
              v-if="canCancel(item)"
              type="danger"
              plain
              size="small"
              :loading="cancellingId === item.id"
              :disabled="Boolean(cancellingId) && cancellingId !== item.id"
              @click="handleCancel(item)"
            >
              取消预约
            </el-button>
          </div>
        </article>
      </div>
    </PageState>

    <!-- 评价弹窗（FR-12）：星级 + 内容 + 图片上传 + 匿名 -->
    <el-dialog v-model="reviewVisible" title="评价本次服务" width="min(92vw, 480px)">
      <el-form label-position="top">
        <el-form-item label="服务评分">
          <el-rate v-model="reviewRating" :max="5" show-text />
        </el-form-item>
        <el-form-item label="评价内容（可选）">
          <el-input
            v-model="reviewContent"
            type="textarea"
            :rows="3"
            maxlength="1000"
            show-word-limit
            placeholder="说说服务体验"
          />
        </el-form-item>
        <el-form-item label="图片（可选，最多 9 张）">
          <input
            type="file"
            accept="image/*"
            multiple
            @change="handleUploadChange"
          />
          <ul v-if="reviewUploaded.length" class="ns-review-uploads">
            <li v-for="u in reviewUploaded" :key="u.key">{{ u.url }}</li>
          </ul>
        </el-form-item>
        <el-form-item>
          <el-checkbox v-model="reviewAnonymous">匿名评价</el-checkbox>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="reviewVisible = false">取消</el-button>
        <el-button
          type="primary"
          :loading="reviewSubmitting"
          :disabled="reviewRating < 1"
          @click="handleReviewSubmit"
        >
          提交评价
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
}

.ns-item-title {
  display: flex;
  align-items: center;
  gap: var(--ns-space-2);
}

.ns-item-main p {
  margin: 0;
  word-break: break-all;
}

@media (max-width: 767px) {
  .ns-item-actions {
    width: 100%;
  }

  .ns-item-actions .el-button {
    width: 100%;
    min-height: var(--ns-touch-target);
  }

  .ns-btn-text {
    display: none;
  }
}
</style>
