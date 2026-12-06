<script setup>
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { fetchConciergeOperationItems } from '@/api/concierge'
import ConciergeExtendedForm from './ConciergeExtendedForm.vue'

const props = defineProps({
  operation: { type: Object, required: true },
  sessionId: { type: String, required: true },
  busy: Boolean
})
const emit = defineEmits(['submit', 'regenerate'])
const form = reactive({ score: null, content: '' })
const page = ref(null)
const loading = ref(false)
const error = ref('')
const elapsed = ref(false)
let expiryTimer
const operation = computed(() => props.operation)
const states = { PENDING: '待处理', PASSED: '通过', SKIPPED: '跳过', FAILED: '失败' }

watch([() => operation.value.operationId, () => operation.value.state], () => {
  // 只用服务端预览初始化表单，同一状态的进度推送保留正在编辑的值。
  form.score = operation.value.preview?.score ?? null
  form.content = operation.value.preview?.content ?? ''
  page.value = null
  error.value = ''
  if (operation.value.batchProgress && operation.value.state !== 'EXPIRED') loadItems(1)
}, { immediate: true })

watch([() => operation.value.state, () => operation.value.expiresAt], ([state, expiresAt]) => {
  clearTimeout(expiryTimer)
  elapsed.value = false
  if (state !== 'AWAIT_CONFIRM' || !expiresAt) return
  // 后端返回北京时间。计时只用于界面反馈，确认时仍由后端判定有效期。
  const deadline = Date.parse(expiresAt.replace(' ', 'T') + '+08:00')
  if (!Number.isFinite(deadline)) return
  const delay = deadline - Date.now()
  if (delay <= 0) elapsed.value = true
  else expiryTimer = setTimeout(() => { elapsed.value = true }, delay)
}, { immediate: true })
onBeforeUnmount(() => clearTimeout(expiryTimer))

async function loadItems(number) {
  const state = operation.value.state
  const id = operation.value.operationId
  loading.value = true
  error.value = ''
  try {
    const result = await fetchConciergeOperationItems(props.sessionId, id, number)
    // 旧预览的响应可能比结束事件晚到，丢弃它以保留最新名单结果。
    if (operation.value.operationId === id && operation.value.state === state) page.value = result
  } catch (problem) {
    if (operation.value.operationId === id && operation.value.state === state) {
      error.value = problem.message || '无法读取本次名单'
    }
  } finally {
    if (operation.value.operationId === id && operation.value.state === state) loading.value = false
  }
}

function selectScope(scope) {
  emit('submit', { form: { scope } })
}

function confirm(payload = {}) {
  // 只发送本次编辑内容。已确认的目标由服务器在原操作 ID 下查找。
  emit('submit', { confirm: true, form: payload })
}
</script>

<template>
  <div class="operation-preview">
    <template v-if="operation.state === 'EXPIRED' || elapsed">
      <p>办理预览已过期。</p>
      <el-button size="small" :disabled="busy" @click="emit('regenerate')">重新生成</el-button>
    </template>
    <form v-else-if="operation.action === 'SUBMIT_EVALUATION' && operation.state === 'AWAIT_CONFIRM'"
      @submit.prevent="confirm({ score: form.score, content: form.content })">
      <p>工单 {{ operation.preview.orderNo }}</p>
      <p>有效至 {{ operation.expiresAt }}</p>
      <label>评分
        <select v-model.number="form.score" required :disabled="busy">
          <option :value="null" disabled>请选择</option>
          <option v-for="score in 5" :key="score" :value="score">{{ score }} 星</option>
        </select>
      </label>
      <label>评语
        <el-input v-model="form.content" type="textarea" :rows="3" maxlength="500"
          show-word-limit :disabled="busy" />
      </label>
      <el-button type="primary" size="small" native-type="submit" :disabled="busy || !form.score">提交评价</el-button>
    </form>
    <ConciergeExtendedForm v-else-if="operation.state === 'AWAIT_CONFIRM' && operation.preview?.reviewToken"
      :key="operation.preview.reviewToken" :operation="operation" :busy="busy"
      @confirm="confirm({ reviewToken: operation.preview.reviewToken, details: $event })" />
    <template v-else-if="operation.state === 'AWAIT_SCOPE'">
      <p>共有 {{ operation.preview.total }} 位师傅待审核。</p>
      <ul>
        <li v-for="worker in operation.preview.workers" :key="worker.id">{{ worker.label }}</li>
      </ul>
      <div class="operation-preview__controls">
        <el-button size="small" :disabled="busy || !operation.preview.workers.length"
          @click="selectScope('FIRST_PAGE')">固定已展示页</el-button>
        <el-button size="small" :disabled="busy" @click="selectScope('ALL')">固定全部待审核人员</el-button>
      </div>
    </template>
    <template v-else-if="operation.batchProgress">
      <p v-if="operation.state === 'AWAIT_CONFIRM'">
        本次固定名单共 {{ operation.batchProgress.total }} 人，有效至 {{ operation.expiresAt }}。
      </p>
      <p v-else aria-live="polite">
        共 {{ operation.batchProgress.total }} 人，已通过 {{ operation.batchProgress.passed }}，
        已跳过 {{ operation.batchProgress.skipped }}，失败 {{ operation.batchProgress.failed }}。
      </p>
      <ul v-if="page">
        <li v-for="item in page.records" :key="item.targetId">
          {{ item.label }} · {{ states[item.state] }}<template v-if="item.resultMessage"> · {{ item.resultMessage }}</template>
        </li>
      </ul>
      <p v-if="error" role="alert">{{ error }}</p>
      <div class="operation-preview__controls">
        <el-button v-if="page?.current > 1" size="small" :disabled="loading" @click="loadItems(page.current - 1)">上一页</el-button>
        <el-button v-if="page?.current < page?.pages" size="small" :disabled="loading"
          @click="loadItems(page.current + 1)">下一页</el-button>
        <el-button v-if="error" size="small" :disabled="loading" @click="loadItems(page?.current || 1)">重读名单</el-button>
        <el-button v-if="operation.state === 'AWAIT_CONFIRM' || operation.state === 'RUNNING'" type="primary"
          size="small" :disabled="busy || (operation.state === 'AWAIT_CONFIRM' && !page)" @click="confirm()">
          {{ operation.state === 'RUNNING' ? '继续处理' : '确认通过此名单' }}
        </el-button>
      </div>
    </template>
  </div>
</template>

<style scoped>
.operation-preview form,
.operation-preview label {
  display: grid;
  gap: 8px;
}
.operation-preview select {
  max-width: 12rem;
  font: inherit;
}
.operation-preview__controls {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.operation-preview__controls .el-button + .el-button {
  margin-left: 0;
}
</style>
