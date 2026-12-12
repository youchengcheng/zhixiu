<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import { getCategoryTree } from '@/api/category'
import { listMyProperties } from '@/api/property'
import ImageUpload from '@/components/ImageUpload.vue'

const props = defineProps({ operation: { type: Object, required: true }, busy: Boolean })
const emit = defineEmits(['confirm'])
const preview = props.operation.preview
const action = props.operation.action
const properties = ref([])
const categories = ref([])
const images = ref([])
const loading = ref(false)
const error = ref('')
// 表单一次性初始化所有动作字段。未使用字段保持空值，切换动作时不会复用旧值。
const form = reactive({
  ...preview.form, propertyId: '', contactPhone: '', expectedVisitTime: '',
  title: preview.form?.title ?? preview.title ?? '', body: preview.body ?? '',
  targetRole: preview.targetRole ?? '', startAt: preview.startAt || '', endAt: preview.endAt || '',
  affectedArea: preview.affectedArea || '', reason: preview.reason ?? '', workerId: preview.workerId ?? '',
  reply: preview.reply ?? '', status: preview.feedbackStatus ?? 1
})
const assignment = action === 'ASSIGN_ORDER' || action === 'REASSIGN_ORDER'
const finishOrder = action === 'SUBMIT_COMPLETION'
const requiredReason = finishOrder || ['PAUSE_ORDER', 'REQUEST_TRANSFER', 'REJECT_TRANSFER'].includes(action)
const showReason = assignment || requiredReason || action === 'CANCEL_ORDER'
const timedNotice = computed(() => preview.requiresSchedule || form.startAt || form.endAt)
const labels = {
  PUBLISH_ANNOUNCEMENT: '确认发布', WITHDRAW_ANNOUNCEMENT: '确认下架', CREATE_REPAIR: '确认提交报修',
  READ_NOTIFICATION: '确认标为已读', PAUSE_ORDER: '确认暂停', RESUME_ORDER: '确认恢复',
  READ_ALL_NOTIFICATIONS: '全部标为已读', REPLY_FEEDBACK: '确认回复',
  ASSIGN_ORDER: '确认派单', REASSIGN_ORDER: '确认改派', REJECT_TRANSFER: '确认驳回转单',
  CANCEL_ORDER: '确认取消', REQUEST_TRANSFER: '确认申请转单', SUBMIT_COMPLETION: '确认提交完工'
}

onMounted(() => {
  if (action === 'CREATE_REPAIR') loadOptions()
})

async function loadOptions() {
  loading.value = true
  error.value = ''
  try {
    const [owned, tree] = await Promise.all([listMyProperties(), getCategoryTree()])
    properties.value = owned
    categories.value = tree.flatMap(group => (group.children || []).map(item => ({
      id: item.id, label: group.name + ' / ' + item.name
    })))
    if (owned.length === 1) form.propertyId = owned[0].id
    if (!categories.value.some(item => item.id === form.categoryId)) form.categoryId = ''
  } catch (problem) {
    error.value = problem.message || '房产或分类加载失败'
  } finally {
    loading.value = false
  }
}

function confirm() {
  if (action === 'PUBLISH_ANNOUNCEMENT') {
    const { title, body, targetRole, startAt, endAt, affectedArea } = form
    emit('confirm', { title, body, targetRole, startAt: startAt || null, endAt: endAt || null, affectedArea })
  } else if (action === 'CREATE_REPAIR') {
    const { propertyId, categoryId, title, description, urgency, contactPhone, expectedVisitTime,
      faultDuration, affectScope, safetyFlag, deviceInfo } = form
    // 统一由原草稿服务校验房产、分类和附件。只发最终编辑内容，不发草稿标识。
    emit('confirm', { propertyId, categoryId, title, description, urgency, contactPhone, expectedVisitTime,
      faultDuration, affectScope, safetyFlag, deviceInfo, images: images.value.join(',') })
  } else if (action === 'REPLY_FEEDBACK') {
    // 回复正文和状态只提交用户最终编辑后的值，不回传模型原始参数。
    emit('confirm', { reply: form.reply, status: form.status })
  } else {
    if (finishOrder && !images.value.length) {
      error.value = '请上传至少 1 张完工照片'
      return
    }
    const details = {}
    if (showReason) details.reason = form.reason
    if (assignment) details.workerId = form.workerId
    if (finishOrder) details.finishImages = images.value.join(',')
    emit('confirm', details)
  }
}
</script>

<template>
  <form class="extended-form" @submit.prevent="confirm">
    <p>有效至 {{ operation.expiresAt }}</p>
    <template v-if="action === 'PUBLISH_ANNOUNCEMENT'">
      <p v-if="timedNotice && (!form.startAt || !form.endAt || !form.affectedArea || !form.targetRole)">
        请补齐开始和结束时间、影响范围以及投放角色。
      </p>
      <label>公告标题<input v-model.trim="form.title" maxlength="200" required :disabled="busy"></label>
      <label>公告正文<textarea v-model.trim="form.body" maxlength="10000" rows="4" required :disabled="busy"></textarea></label>
      <label>投放角色
        <select v-model="form.targetRole" required :disabled="busy">
          <option value="" disabled>请选择</option>
          <option value="OWNER">业主</option><option value="WORKER">师傅</option><option value="ALL">全部</option>
        </select>
      </label>
      <template v-if="timedNotice">
        <label>开始时间（北京时间）<input v-model="form.startAt" type="datetime-local" required :disabled="busy"></label>
        <label>结束时间（北京时间）<input v-model="form.endAt" type="datetime-local" required :disabled="busy"></label>
        <label>影响范围<input v-model.trim="form.affectedArea" maxlength="200" required :disabled="busy"></label>
      </template>
    </template>
    <template v-else-if="action === 'CREATE_REPAIR'">
      <label>房产
        <select v-model="form.propertyId" required :disabled="loading || busy">
          <option value="" disabled>请选择本人房产</option>
          <option v-for="item in properties" :key="item.id" :value="item.id">{{ item.fullAddress }}</option>
        </select>
      </label>
      <label>报修分类
        <select v-model="form.categoryId" required :disabled="loading || busy">
          <option value="" disabled>请选择</option>
          <option v-for="item in categories" :key="item.id" :value="item.id">{{ item.label }}</option>
        </select>
      </label>
      <label>工单标题<input v-model.trim="form.title" maxlength="100" required :disabled="busy"></label>
      <label>故障描述<textarea v-model.trim="form.description" maxlength="1000" rows="4" required :disabled="busy"></textarea></label>
      <label>联系人电话<input v-model.trim="form.contactPhone" type="tel" pattern="1[3-9][0-9]{9}" required :disabled="busy"></label>
      <label>期望上门时段<input v-model.trim="form.expectedVisitTime" maxlength="50" :disabled="busy"></label>
      <label>紧急程度
        <select v-model.number="form.urgency" :disabled="busy">
          <option :value="undefined">按普通报修处理</option>
          <option :value="1">低</option><option :value="2">中</option><option :value="3">高</option><option :value="4">紧急</option>
        </select>
      </label>
      <details>
        <summary>其他故障信息</summary>
        <label>故障持续时间<input v-model.trim="form.faultDuration" maxlength="50" :disabled="busy"></label>
        <label>设备信息<input v-model.trim="form.deviceInfo" maxlength="100" :disabled="busy"></label>
        <label>安全隐患<input v-model.trim="form.safetyFlag" maxlength="50" :disabled="busy"></label>
        <label>影响范围
          <select v-model.number="form.affectScope" :disabled="busy">
            <option :value="undefined">默认本户</option>
            <option :value="1">本户</option><option :value="2">本层</option><option :value="3">整栋</option>
          </select>
        </label>
        <div>现场照片</div>
        <ImageUpload v-model="images" :limit="3" :disabled="busy" biz-type="order" />
      </details>
      <button v-if="error && !properties.length" type="button" :disabled="loading" @click="loadOptions">重读房产和分类</button>
      <p v-if="error" role="alert">{{ error }}</p>
    </template>
    <template v-else-if="action === 'REPLY_FEEDBACK'">
      <p>{{ preview.title }}</p>
      <p class="extended-form__body">{{ preview.body }}</p>
      <label>回复内容
        <textarea v-model.trim="form.reply" maxlength="500" rows="4" required :disabled="busy"></textarea>
      </label>
      <label>处理状态
        <select v-model.number="form.status" required :disabled="busy">
          <option :value="1">处理中</option><option :value="2">已处理</option><option :value="3">关闭</option>
        </select>
      </label>
    </template>
    <template v-else-if="action === 'READ_ALL_NOTIFICATIONS'">
      <p>确认后将把本人当前 {{ preview.unreadCount }} 条未读通知全部标记为已读。</p>
    </template>
    <template v-else>
      <p v-if="preview.orderNo">工单 {{ preview.orderNo }}</p>
      <p v-if="preview.title">{{ preview.title }}</p>
      <p v-if="action === 'WITHDRAW_ANNOUNCEMENT'" class="extended-form__body">{{ preview.body }}</p>
      <label v-if="assignment">推荐维修师傅
        <select v-model="form.workerId" required :disabled="busy">
          <option value="" disabled>请选择推荐师傅</option>
          <option v-for="worker in preview.workers" :key="worker.workerId" :value="worker.workerId">
            {{ worker.realName }} · 在手 {{ worker.currentLoad }} 单 · 匹配分 {{ worker.matchScore }}
          </option>
        </select>
      </label>
      <p v-if="assignment && !preview.workers?.length">当前没有合适的师傅可供选择。</p>
      <p v-else-if="assignment && preview.workerSelectionHint" class="extended-form__hint">
        {{ preview.workerSelectionHint }}
      </p>
      <label v-if="showReason">{{ finishOrder ? '处理说明' : action === 'PAUSE_ORDER' ? '暂停原因' : '办理说明' }}
        <textarea v-model.trim="form.reason" :required="requiredReason" :maxlength="finishOrder ? 1000 : 200"
          rows="3" :disabled="busy"></textarea>
      </label>
      <template v-if="finishOrder">
        <div>完工照片</div>
        <ImageUpload v-model="images" :limit="3" :disabled="busy" biz-type="order" />
        <p v-if="error" role="alert">{{ error }}</p>
      </template>
    </template>
    <div><el-button type="primary" size="small" native-type="submit"
       :disabled="busy || loading">{{ labels[action] }}</el-button></div>
  </form>
</template>

<style scoped>
.extended-form, .extended-form label { display: grid; gap: 8px; min-width: 0; }
.extended-form label { margin-bottom: 4px; }
.extended-form input, .extended-form select, .extended-form textarea {
  box-sizing: border-box;
  width: 100%;
  min-width: 0;
  font: inherit;
}
.extended-form__body { white-space: pre-wrap; overflow-wrap: anywhere; }
.extended-form__hint { margin: 0; color: var(--color-text-2); font-size: .8125rem; }
</style>
