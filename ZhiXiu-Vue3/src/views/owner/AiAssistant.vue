<script setup>
import { computed, nextTick, onActivated, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ChatLineSquare, Check, CircleClose, CopyDocument, Delete, Document, Plus, Promotion } from '@element-plus/icons-vue'
import ChatBubble from '@/components/ChatBubble.vue'
import ImageUpload from '@/components/ImageUpload.vue'
import AppSkeleton from '@/components/AppSkeleton.vue'
import EmptyState from '@/components/EmptyState.vue'
import {
  confirmDraft,
  createSession,
  deleteSession,
  getSessionDraft,
  listSessionMessages,
  listSessions
} from '@/api/ai'
import { listMyProperties } from '@/api/property'
import { getCategoryTree } from '@/api/category'
import { chatStream } from '@/utils/sse'
import { createFrameBuffer } from '@/utils/streamBuffer'
import { buildThinkingPhrases } from '@/utils/thinking'
import { useUserStore } from '@/stores/user'
import { AFFECT_SCOPE, SAFETY_FLAGS, URGENCY, dictOptions } from '@/utils/dict'
import { formatDateTime } from '@/utils/format'

defineOptions({ name: 'OwnerAiAssistant' })

const userStore = useUserStore()
const router = useRouter()
const route = useRoute()

const sessions = ref([])
// 本地「新对话」占位：提问前只存在于前端，不落库
const draftSession = ref(null)
const historyOpen = ref(false)
const sessionsLoading = ref(true)
const activeSessionId = ref('')
const sessionResolved = ref(0)
const submittedOrder = ref(null)
const messages = ref([])
const messagesLoading = ref(false)
const creatingSession = ref(false)
const deletingSession = ref(false)
const confirming = ref(false)

const streaming = ref(false)
const streamAction = ref('')
const streamText = ref('')
const streamIntent = ref('')
const streamCitations = ref([])
const streamCitationItems = ref([])
const streamSlots = ref({ filled: [], missing: [] })
const streamSessionId = ref('')
// 流式分片先累积在普通变量里，按帧写入 streamText；
// 每个分片都直接写会让整段 Markdown 反复全量解析并重建 DOM，肉眼就是卡顿
let streamTextValue = ''
const streamBuffer = createFrameBuffer((text) => {
  streamText.value = text
  // 每帧最多跟随一次滚动，避免每个分片各触发一次布局
  if (streaming.value && streamSessionId.value === activeSessionId.value) scrollToBottom()
})
// 等待首字时轮换的思考文案：按本次提问动态生成，整理草稿走固定流程
const streamQuestion = ref('')
const pendingPhrases = computed(() => buildThinkingPhrases(
  streamQuestion.value,
  streamAction.value === 'GENERATE_DRAFT' ? 'draft' : 'chat'
))
// 草稿字段逐字填入：每 50ms 向目标值推进 2 个字符
const FORM_TYPE_INTERVAL = 50
const FORM_TYPE_STEP = 2
// 后端最新推送的字段目标值，输入框按固定速度追逐目标
const formTargets = ref({})
let formTimer = null
let pendingDraftPayload = null
let abortStream = null
let streamVersion = 0
let disposed = false

const input = ref('')
const compactLayout = ref(false)
const composerRows = computed(() => compactLayout.value
  ? { minRows: 1, maxRows: 4 }
  : { minRows: 1, maxRows: 6 })
let compactQuery = null

function syncCompactLayout() {
  compactLayout.value = compactQuery.matches
}

// 输入框宽度变化后重算自适应高度：Element Plus 只在值变化时测量，
// 若按过渡中的窄宽度换行算到最大行数，宽度恢复后高度不会回退。
const composerRef = ref(null)
let composerObserver = null
let composerWidth = 0

function syncComposerHeight() {
  const width = composerRef.value?.$el?.clientWidth || 0
  if (!width || width === composerWidth) return
  composerWidth = width
  composerRef.value?.resizeTextarea?.()
}

const listRef = ref(null)
const properties = ref([])
const categoryTree = ref([])
const draft = ref(null)
// 草稿数据与展开状态分开，收起不会丢失草稿或已编辑的字段。
const draftOpen = ref(false)
const draftRef = ref(null)
const draftEntryRef = ref(null)
const draftDeadline = ref(0)
const clockNow = ref(Date.now())
let clockTimer = null

const draftForm = reactive({
  categoryId: '',
  title: '',
  description: '',
  urgency: 2,
  faultDuration: '',
  affectScope: 1,
  safetyFlag: '',
  deviceInfo: '',
  propertyId: '',
  expectedVisitTime: '',
  contactPhone: '',
  images: []
})

const urgencyOptions = dictOptions(URGENCY)
const scopeOptions = dictOptions(AFFECT_SCOPE)
const slotLabels = {
  categoryId: '报修类型',
  title: '工单标题',
  description: '故障描述',
  urgency: '紧急程度',
  affectScope: '影响范围',
  faultDuration: '故障时长',
  deviceInfo: '设备型号',
  safetyFlag: '安全隐患'
}
const missingSlotLabels = computed(() => streamSlots.value.missing.map((slot) => slotLabels[slot] || '补充信息'))
const cascaderProps = { value: 'id', label: 'name', children: 'children', emitPath: false }
const visibleSessions = computed(() => (draftSession.value
  ? [draftSession.value, ...sessions.value]
  : sessions.value))
const activeSession = computed(
  () => visibleSessions.value.find((item) => String(item.sessionId) === activeSessionId.value) || null
)
const busy = computed(
  () => creatingSession.value || messagesLoading.value || confirming.value || deletingSession.value
)
const activeStreaming = computed(
  () => streaming.value && streamSessionId.value === activeSessionId.value
)
const canSend = computed(
  () => input.value.trim().length > 0 && !streaming.value && !busy.value && sessionResolved.value === 0
)
const canStop = computed(
  () => activeStreaming.value && ['CHAT', 'UNRESOLVED', 'GENERATE_DRAFT'].includes(streamAction.value)
)
const streamHint = computed(() => {
  if (streamAction.value === 'RESOLVED') return '正在记录反馈…'
  if (streamAction.value === 'GENERATE_DRAFT') return '正在整理草稿…'
  return '正在生成…'
})
const latestAnswer = computed(() => {
  const last = messages.value.at(-1)
  return last?.sender === 'AI' && !last.incomplete && !String(last.id).startsWith('local-') ? last : null
})
const hasProperty = computed(() => properties.value.length > 0)
const orderId = computed(() => submittedOrder.value?.orderId || activeSession.value?.orderId)
const draftSeconds = computed(() =>
  draft.value ? Math.max(0, Math.ceil((draftDeadline.value - clockNow.value) / 1000)) : 0
)
const hasValidDraft = computed(() => Boolean(draft.value) && draftSeconds.value > 0 && sessionResolved.value === 0)
// 整理中：占位草稿已弹出面板，但正式草稿（含 draftId）还没返回
const draftPreparing = computed(() => Boolean(draft.value) && !draft.value.draftId)
const draftExpired = computed(() => Boolean(draft.value?.draftId) && draftSeconds.value === 0)
const hasRepairAnswer = computed(() =>
  ['TROUBLESHOOT', 'FILL_FORM'].includes(latestAnswer.value?.intent)
)
const canGenerateDraft = computed(() =>
  hasRepairAnswer.value && !hasValidDraft.value
)
const draftCountdown = computed(() => {
  const minutes = Math.floor(draftSeconds.value / 60)
  const seconds = draftSeconds.value % 60
  return String(minutes).padStart(2, '0') + ':' + String(seconds).padStart(2, '0')
})

async function scrollToBottom() {
  await nextTick()
  const el = listRef.value
  if (el) el.scrollTop = el.scrollHeight
}

function citationTitles(items) {
  return (items || []).map(item => item.title || '来源标题暂不可用').join('、') || '来源标题暂不可用'
}

// 复制反馈按消息 ID 记录，短暂展示对勾后恢复图标。
const copiedKey = ref('')
let copyTimer = null

/**
 * 复制一条消息原文。
 *
 * Clipboard API 在非安全来源或权限受限时不可用，保留临时 textarea + execCommand 的兼容路径。
 */
async function copyMessage(value, key) {
  const text = String(value || '')
  if (!text.trim()) return
  let copied = false
  if (navigator.clipboard?.writeText) {
    try {
      await navigator.clipboard.writeText(text)
      copied = true
    } catch {
      // 继续尝试兼容方案。
    }
  }
  if (!copied) {
    const textarea = document.createElement('textarea')
    textarea.value = text
    textarea.setAttribute('readonly', '')
    textarea.style.position = 'fixed'
    textarea.style.opacity = '0'
    textarea.style.pointerEvents = 'none'
    document.body.appendChild(textarea)
    try {
      textarea.select()
      copied = document.execCommand('copy')
    } finally {
      textarea.remove()
    }
  }
  if (!copied) {
    ElMessage.error('复制失败，请选中文字后手动复制')
    return
  }
  copiedKey.value = key
  if (copyTimer) window.clearTimeout(copyTimer)
  copyTimer = window.setTimeout(() => {
    copiedKey.value = ''
  }, 1600)
}

// 反馈入口只挂在最新一条可操作回答下。
function showsFeedback(message) {
  return sessionResolved.value === 0
    && !activeStreaming.value
    && hasRepairAnswer.value
    && latestAnswer.value?.id === message.id
}

function resetStreamState() {
  streaming.value = false
  streamAction.value = ''
  // 先丢弃未刷新的分片，再清空展示文本
  streamBuffer.dispose()
  streamTextValue = ''
  streamText.value = ''
  streamIntent.value = ''
  streamCitations.value = []
  streamCitationItems.value = []
  streamSlots.value = { filled: [], missing: [] }
  streamSessionId.value = ''
  streamQuestion.value = ''
  abortStream = null
}

function clearCurrentDraft() {
  draft.value = null
  draftDeadline.value = 0
  draftOpen.value = false
}

function resetConversation(preserveStream = false) {
  messages.value = []
  sessionResolved.value = 0
  submittedOrder.value = null
  resetFormStream()
  clearCurrentDraft()
  if (!preserveStream) resetStreamState()
}

async function rememberSession(sessionId) {
  const query = { ...route.query }
  if (sessionId) query.sessionId = sessionId
  else delete query.sessionId
  await router.replace({ query })
}

async function loadSessions() {
  sessionsLoading.value = true
  try {
    const list = (await listSessions()) || []
    if (disposed) return
    sessions.value = list.filter((item) => (item.messageCount ?? 0) > 0)
    // 本地新对话已经保存并出现在服务端列表后，移除占位，改用服务端标题
    if (draftSession.value
      && sessions.value.some((item) => String(item.sessionId) === String(draftSession.value.sessionId))) {
      draftSession.value = null
    }
  } catch {
    // 刷新失败时保留已有列表，具体错误由请求拦截器提示。
  } finally {
    if (!disposed) sessionsLoading.value = false
  }
}

function findListedSession(sessionId) {
  return sessions.value.find((item) => String(item.sessionId) === String(sessionId)) || null
}

async function ensureSessionListed(sessionId) {
  if (sessionId && !findListedSession(sessionId)) await loadSessions()
}

async function loadConversation(sessionId) {
  messagesLoading.value = true
  try {
    const [messageResult, draftResult] = await Promise.allSettled([
      listSessionMessages(sessionId),
      getSessionDraft(sessionId, { silentCodes: [3002] })
    ])
    if (disposed || sessionId !== activeSessionId.value) return
    if (messageResult.status === 'fulfilled') messages.value = messageResult.value || []
    if (draftResult.status === 'fulfilled') applyDraft(draftResult.value, false)
    else if (draftResult.reason?.code === 3002 && draft.value) draftDeadline.value = 0
    if (sessionResolved.value !== 0) clearCurrentDraft()
  } finally {
    if (sessionId === activeSessionId.value) messagesLoading.value = false
    scrollToBottom()
  }
}

async function selectSession(sessionId) {
  if (String(sessionId) === activeSessionId.value) return
  // 切走时丢弃尚未提问的本地新对话
  if (draftSession.value) draftSession.value = null
  activeSessionId.value = String(sessionId)
  resetConversation(true)
  sessionResolved.value = Number(activeSession.value?.resolved || 0)
  submittedOrder.value = activeSession.value?.orderId ? activeSession.value : null
  historyOpen.value = false
  input.value = ''
  messagesLoading.value = true
  await rememberSession(activeSessionId.value)
  await loadConversation(activeSessionId.value)
}

// 失败后恢复服务端记录，避免未完成的本地消息变成可操作回答。
async function recoverConversation(sessionId) {
  await ensureSessionListed(sessionId)
  if (disposed || sessionId !== activeSessionId.value) return
  messagesLoading.value = true
  sessionResolved.value = Number(activeSession.value?.resolved ?? sessionResolved.value)
  submittedOrder.value = activeSession.value?.orderId ? activeSession.value : submittedOrder.value
  await loadConversation(sessionId)
}

async function createNewSession() {
  // 已在未提问的本地新对话中，不重复创建
  if (draftSession.value
    && String(draftSession.value.sessionId) === activeSessionId.value
    && !messages.value.length && !streaming.value) return
  draftSession.value = {
    sessionId: 'draft-' + Date.now(),
    title: '新对话',
    messageCount: 0,
    updateTime: '',
    resolved: 0,
    local: true
  }
  activeSessionId.value = draftSession.value.sessionId
  resetConversation(true)
  input.value = ''
  historyOpen.value = false
  await rememberSession('')
}

async function onDeleteSession(session) {
  if (deletingSession.value) return
  if (streaming.value && String(session.sessionId) === streamSessionId.value) {
    ElMessage.warning('该会话正在生成内容，请先返回会话并停止生成')
    return
  }
  deletingSession.value = true
  let deleted = false
  try {
    await ElMessageBox.confirm('确认删除会话「' + session.title + '」？聊天记录将一并清除。', '删除会话', {
      confirmButtonText: '删除',
      cancelButtonText: '取消',
      type: 'warning'
    })
    await deleteSession(session.sessionId)
    deleted = true
    ElMessage.success('会话已删除')
    await loadSessions()
  } catch {
    // 取消不提示；接口错误由请求拦截器提示。
  } finally {
    deletingSession.value = false
  }
  if (deleted && String(session.sessionId) === activeSessionId.value) {
    if (sessions.value.length) await selectSession(sessions.value[0].sessionId)
    else await createNewSession()
  }
}

function onStreamEvent(eventName, data, sessionId) {
  const isActiveSession = sessionId === activeSessionId.value
  switch (eventName) {
    case 'message':
      // 只累积完整文本，真正的写入由按帧缓冲统一完成
      streamTextValue += data?.delta || ''
      streamBuffer.set(streamTextValue)
      break
    case 'intent':
      streamIntent.value = data?.intent || ''
      break
    case 'citations':
      streamCitations.value = data?.ids || []
      streamCitationItems.value = data?.items || []
      break
    case 'slot':
      streamSlots.value = { filled: data?.filled || [], missing: data?.missing || [] }
      break
    case 'form':
      // 草稿字段逐条到达：直接写入右侧草稿表单，正式 draft 事件到达后解锁
      if (isActiveSession) applyFormFields(data?.fields)
      break
    case 'followup':
      if (data?.question) {
        streamTextValue += '\n\n' + data.question
        streamBuffer.set(streamTextValue)
      }
      break
    case 'draft':
      if (isActiveSession) receiveDraft(data)
      break
    case 'done':
      // 收尾前补上最后一帧，否则最终文本可能少最后几个字
      streamBuffer.flush()
      finalizeStream(data, sessionId)
      break
    case 'error':
      failStream(data, sessionId)
      break
    default:
      break
  }
}

function finalizeStream(data, sessionId) {
  if (!data?.messageId) {
    failStream({ message: '回答未完整结束，请重试。' }, sessionId)
    return
  }
  const isActiveSession = sessionId === activeSessionId.value
  const listedSession = findListedSession(sessionId)
  const nextResolved = Number(data.sessionResolved ?? (data.resolved ? 1 : 0))
  const content = streamText.value.trim()
  if (content && isActiveSession) {
    const record = {
      id: String(data.messageId),
      sender: 'AI',
      content,
      intent: streamIntent.value || null,
      citations: streamCitations.value.length ? streamCitations.value.join(',') : null,
      citationItems: streamCitationItems.value,
      citationsVerified: streamCitationItems.value.length > 0,
      createTime: formatDateTime(new Date())
    }
    const existing = messages.value.find((item) => String(item.id) === record.id)
    if (existing) Object.assign(existing, record)
    else messages.value.push(record)
  }
  if (listedSession) listedSession.resolved = nextResolved
  if (isActiveSession) {
    sessionResolved.value = nextResolved
    if (sessionResolved.value !== 0) clearCurrentDraft()
    else if (data.hasDraft === false && draft.value) draftDeadline.value = 0
  }
  resetStreamState()
  // 没有正式草稿就停止填充并收起占位面板；拿到草稿则等队列排空后由 unlockPendingDraft 解锁
  if (!pendingDraftPayload) {
    resetFormStream()
    if (isActiveSession && draftPreparing.value) clearCurrentDraft()
  }
  if (isActiveSession) scrollToBottom()
  if (!listedSession) ensureSessionListed(sessionId)
}

async function failStream(error, sessionId) {
  if (!streaming.value) return
  streamVersion += 1
  abortStream?.()
  resetStreamState()
  resetFormStream()
  if (draftPreparing.value) clearCurrentDraft()
  ElMessage.error(error?.message || '智能助手暂时不可用，请稍后重试')
  await recoverConversation(sessionId)
}

function startStream(action, content = '', messageId) {
  if (streaming.value) return
  const sessionId = activeSessionId.value
  const version = ++streamVersion
  resetStreamState()
  resetFormStream()
  streaming.value = true
  streamAction.value = action
  streamSessionId.value = sessionId
  // 记录本次提问，思考文案据此描述「正在理解什么」
  streamQuestion.value = action === 'GENERATE_DRAFT' ? '' : content
  if (action === 'CHAT' || action === 'UNRESOLVED') {
    messages.value.push({
      id: 'local-' + Date.now() + '-u',
      sender: 'USER',
      content,
      createTime: formatDateTime(new Date())
    })
    if (action === 'CHAT') input.value = ''
  }
  scrollToBottom()
  const abort = chatStream({
    sessionId,
    content,
    action,
    messageId,
    onEvent: (eventName, data) => {
      if (version === streamVersion && streaming.value) onStreamEvent(eventName, data, sessionId)
    },
    onDone: () => {
      if (version === streamVersion && streaming.value) {
        failStream({ message: '回答未完整结束，请重试。' }, sessionId)
      }
    },
    onError: (error) => {
      if (version === streamVersion && streaming.value) failStream(error, sessionId)
    }
  })
  if (version === streamVersion && streaming.value) abortStream = abort
  else abort()
}

async function sendMessage() {
  if (!canSend.value) return
  const content = input.value.trim()
  // 没有活动会话时，先建立本地新对话
  if (!activeSessionId.value) await createNewSession()
  // 本地新对话在首次提问时才真正落库
  if (draftSession.value?.local && String(draftSession.value.sessionId) === activeSessionId.value) {
    creatingSession.value = true
    try {
      const result = await createSession({})
      if (!result?.sessionId) {
        ElMessage.error('创建会话失败，请重试')
        return
      }
      if (disposed) return
      draftSession.value.sessionId = String(result.sessionId)
      draftSession.value.local = false
      // 首条提问已落库，先同步本地条数，回答结束后再由列表接口覆盖
      draftSession.value.messageCount = 1
      draftSession.value.updateTime = formatDateTime(new Date())
      activeSessionId.value = draftSession.value.sessionId
      await rememberSession(draftSession.value.sessionId)
    } catch {
      return
    } finally {
      creatingSession.value = false
    }
  }
  if (!disposed) startStream('CHAT', content)
}

function onAnswerAction(action) {
  if (streaming.value || busy.value || sessionResolved.value !== 0 || !hasRepairAnswer.value) return
  const content = action === 'UNRESOLVED'
    ? '问题还没有解决，请提供其他排查方案，并询问还需要哪些详细信息。'
    : ''
  startStream(action, content, latestAnswer.value.id)
}

function stopStream() {
  if (!canStop.value) return
  const sessionId = streamSessionId.value
  streamVersion += 1
  abortStream?.()
  // 手动停止前先写入未刷新的分片，保留已生成的内容
  streamBuffer.flush()
  const content = streamText.value.trim()
  if (content) {
    messages.value.push({
      id: 'local-' + Date.now() + '-partial',
      sender: 'AI',
      content,
      incomplete: true,
      createTime: formatDateTime(new Date())
    })
  }
  resetStreamState()
  resetFormStream()
  if (draftPreparing.value) clearCurrentDraft()
  scrollToBottom()
  ensureSessionListed(sessionId)
}

function onComposerKeydown(event) {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing && canSend.value) {
    event.preventDefault()
    sendMessage()
  }
}

/**
 * 接收后端推送的字段快照。
 *
 * 后端会把仍在生成的字段按前缀推过来，这里只更新「目标值」，
 * 由定时器按固定速度把每个输入框追到目标，从而做到框内逐字填入。
 *
 * @param {object} fields 字段名到当前文本的映射
 */
function applyFormFields(fields) {
  // 只在本次草稿生成过程中接收字段，避免结束后的残余事件覆盖已生成的草稿
  if (!fields || !streaming.value) return
  let changed = false
  Object.entries(fields).forEach(([key, value]) => {
    if (value == null) return
    const text = String(value)
    if (formTargets.value[key] === text) return
    formTargets.value[key] = text
    changed = true
  })
  if (!changed) return
  ensureDraftPanel()
  startFormTyping()
}

/** 首个字段到达时建立占位草稿并弹出面板。 */
function ensureDraftPanel() {
  if (!draft.value || draft.value.draftId) {
    draft.value = { draftId: null, form: {}, expiresIn: 0 }
    draftDeadline.value = 0
    Object.assign(draftForm, {
      categoryId: '',
      title: '',
      description: '',
      urgency: 2,
      faultDuration: '',
      affectScope: 1,
      safetyFlag: '',
      deviceInfo: ''
    })
  }
  draftOpen.value = true
}

/** 逐字推进的文本字段，数字与类型 ID 不参与打字。 */
const FORM_TEXT_FIELDS = ['title', 'categoryPath', 'description', 'faultDuration', 'deviceInfo', 'safetyFlag']

function startFormTyping() {
  if (formTimer) return
  formTimer = window.setInterval(typeFormStep, FORM_TYPE_INTERVAL)
}

function stopFormTyping() {
  if (formTimer) {
    window.clearInterval(formTimer)
    formTimer = null
  }
}

/** 每一拍把各输入框向目标值推进一小段，追平后停止并解锁草稿。 */
function typeFormStep() {
  let typing = false
  FORM_TEXT_FIELDS.forEach((key) => {
    const target = formTargets.value[key]
    if (target == null) return
    const current = currentFieldValue(key)
    if (current === target) return
    typing = true
    // 目标值被改写（不再是当前值的前缀）时直接替换，避免逐字回退
    writeFormField(key, target.startsWith(current)
      ? target.slice(0, current.length + FORM_TYPE_STEP)
      : target)
  })
  const urgency = Number(formTargets.value.urgency)
  if (urgency >= 1 && urgency <= 4) writeFormField('urgency', urgency)
  const affectScope = Number(formTargets.value.affectScope)
  if (affectScope >= 1 && affectScope <= 3) writeFormField('affectScope', affectScope)
  if (!typing) {
    stopFormTyping()
    unlockPendingDraft()
  }
}

/** 表单当前展示值。 */
function currentFieldValue(key) {
  if (key === 'categoryPath') return String(draft.value?.form?.categoryPath || '')
  const value = draftForm[key]
  return value == null ? '' : String(value)
}

function writeFormField(key, value) {
  if (key === 'categoryPath') {
    draft.value.form = { ...(draft.value?.form || {}), categoryPath: value }
    return
  }
  if (key in draftForm) draftForm[key] = value
}

/** 全部追平后，若正式草稿已到就解锁表单。 */
function unlockPendingDraft() {
  if (!pendingDraftPayload) return
  const payload = pendingDraftPayload
  pendingDraftPayload = null
  applyDraft(payload)
}

/** 清空逐字填入状态：切会话、失败或中断时调用。 */
function resetFormStream() {
  stopFormTyping()
  formTargets.value = {}
  pendingDraftPayload = null
}

/** 正式草稿到达：仍在逐字填入时先记下，追平后再解锁。 */
function receiveDraft(payload) {
  if (!payload?.draftId) return
  pendingDraftPayload = payload
  // 合并最终值，未填完的字符继续按节奏补上
  applyFormFields(payload.form)
  if (!formTimer) {
    pendingDraftPayload = null
    applyDraft(payload)
  }
}

function applyDraft(payload, open = true) {
  if (!payload?.draftId) return
  const sameDraft = String(draft.value?.draftId) === String(payload.draftId)
  const deadline = Date.now() + Number(payload.expiresIn || 0) * 1000
  draftDeadline.value = sameDraft ? Math.min(draftDeadline.value, deadline) : deadline
  clockNow.value = Date.now()
  draft.value = payload
  if (!sameDraft) {
    const form = payload.form || {}
    Object.assign(draftForm, {
      categoryId: form.categoryId != null ? String(form.categoryId) : '',
      title: form.title || '',
      description: form.description || '',
      urgency: form.urgency ?? 2,
      faultDuration: form.faultDuration || '',
      affectScope: form.affectScope ?? 1,
      safetyFlag: form.safetyFlag || '',
      deviceInfo: form.deviceInfo || '',
      propertyId: properties.value.find((item) => item.isDefault === 1)?.id || properties.value[0]?.id || '',
      expectedVisitTime: '一个工作日内',
      contactPhone: userStore.userInfo?.phone || '',
      images: []
    })
  }
  if (open) openDraft()
}

async function openDraft() {
  if (!hasValidDraft.value) return
  draftOpen.value = true
  await nextTick()
  if (disposed) return
  draftRef.value?.focus({ preventScroll: true })
  if (window.matchMedia('(max-width: 1280px)').matches) {
    draftRef.value?.scrollIntoView({
      block: 'start',
      behavior: window.matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth'
    })
  }
}

async function closeDraft() {
  draftOpen.value = false
  await nextTick()
  draftEntryRef.value?.focus()
}

function toggleDraft() {
  if (draftOpen.value) closeDraft()
  else openDraft()
}

function openOrder() {
  if (orderId.value) router.push({ name: 'OwnerOrderDetail', params: { id: orderId.value } })
}

async function submitDraft() {
  if (busy.value) return
  clockNow.value = Date.now()
  if (!hasValidDraft.value) {
    ElMessage.warning('草稿已过期，请在最新回答下重新生成')
    return
  }
  if (!draftForm.propertyId) return ElMessage.warning('请选择报修房产')
  if (!/^1[3-9]\d{9}$/.test(draftForm.contactPhone.trim())) return ElMessage.warning('请填写正确的联系电话')
  if (!draftForm.categoryId) return ElMessage.warning('请选择报修类型')
  if (!draftForm.title.trim() || !draftForm.description.trim()) return ElMessage.warning('请补充工单标题和故障描述')

  const sessionId = activeSessionId.value
  const payload = {
    draftId: draft.value.draftId,
    propertyId: draftForm.propertyId,
    categoryId: draftForm.categoryId,
    title: draftForm.title.trim(),
    description: draftForm.description.trim(),
    urgency: Number(draftForm.urgency),
    affectScope: Number(draftForm.affectScope),
    contactPhone: draftForm.contactPhone.trim()
  }
  if (draftForm.faultDuration.trim()) payload.faultDuration = draftForm.faultDuration.trim()
  if (draftForm.safetyFlag) payload.safetyFlag = draftForm.safetyFlag
  if (draftForm.deviceInfo.trim()) payload.deviceInfo = draftForm.deviceInfo.trim()
  if (draftForm.expectedVisitTime) payload.expectedVisitTime = draftForm.expectedVisitTime
  if (draftForm.images.length) payload.images = draftForm.images.join(',')

  confirming.value = true
  try {
    const result = await confirmDraft(sessionId, payload)
    sessionResolved.value = 2
    submittedOrder.value = result
    clearCurrentDraft()
    ElMessage.success('工单已提交，工单号 ' + (result?.orderNo || ''))
    messages.value = (await listSessionMessages(sessionId)) || messages.value
    loadSessions()
    scrollToBottom()
  } catch {
    await recoverConversation(sessionId)
  } finally {
    confirming.value = false
  }
}

async function loadReferenceData() {
  const [propertyResult, categoryResult] = await Promise.allSettled([
    listMyProperties(),
    getCategoryTree()
  ])
  if (propertyResult.status === 'fulfilled') properties.value = propertyResult.value || []
  if (categoryResult.status === 'fulfilled') categoryTree.value = categoryResult.value || []
}

onMounted(async () => {
  compactQuery = window.matchMedia('(max-width: 1024px)')
  syncCompactLayout()
  compactQuery.addEventListener('change', syncCompactLayout)
  clockTimer = setInterval(() => { clockNow.value = Date.now() }, 1000)
  composerObserver = new ResizeObserver(syncComposerHeight)
  if (composerRef.value?.$el) composerObserver.observe(composerRef.value.$el)
  await Promise.allSettled([loadSessions(), loadReferenceData()])
  if (disposed) return
  const requested = typeof route.query.sessionId === 'string' ? route.query.sessionId : ''
  const session = sessions.value.find((item) => String(item.sessionId) === requested) || sessions.value[0]
  if (session) await selectSession(session.sessionId)
})

onActivated(() => {
  scrollToBottom()
})

// 输入框在「已解决」提示与输入区之间切换时会重新挂载，需要重新接上宽度监听
watch(composerRef, (instance) => {
  const el = instance?.$el
  composerObserver?.disconnect()
  composerWidth = 0
  if (el && composerObserver) composerObserver.observe(el)
})

onBeforeUnmount(() => {
  disposed = true
  streamVersion += 1
  abortStream?.()
  stopFormTyping()
  clearInterval(clockTimer)
  if (copyTimer) window.clearTimeout(copyTimer)
  composerObserver?.disconnect()
  compactQuery?.removeEventListener('change', syncCompactLayout)
})
</script>

<template>
  <div class="layout-page ai-page" :class="{ 'is-draft-open': draftOpen && Boolean(draft) }" @keydown.esc="historyOpen = false">
    <div class="ai-layout" :class="{ 'has-draft': draftOpen && Boolean(draft) }">
      <button
        v-if="historyOpen"
        class="ai-history-backdrop"
        type="button"
        aria-label="关闭会话记录"
        @click="historyOpen = false"
      />
      <!-- 会话列表：助手标题 + 新建会话 + 历史会话 -->
      <aside class="ai-sessions surface" :class="{ 'is-history-open': historyOpen }">
        <!-- 助手标识区（原位于页面顶部，现并入左栏，节省首屏纵向空间） -->
        <div class="ai-brand">
          <h1 class="ai-brand__title">智能维修助手</h1>
          <el-button type="primary" :icon="Plus" class="ai-brand__new" aria-label="新建会话" title="新建会话" @click="createNewSession">
            <span class="ai-brand__new-label">新建会话</span>
          </el-button>
          <button class="ai-history-toggle" type="button" :aria-expanded="historyOpen" aria-controls="ai-history" aria-label="会话记录" title="会话记录" @click="historyOpen = !historyOpen">
            <el-icon><ChatLineSquare /></el-icon>
          </button>
        </div>

        <header class="ai-panel__head">
          <span class="ai-panel__title">会话</span>
        </header>

        <div id="ai-history" class="ai-sessions__body">
          <AppSkeleton v-if="sessionsLoading" variant="detail" :rows="3" />
          <EmptyState
            v-else-if="!visibleSessions.length"
            icon="ChatDotRound"
            title="还没有会话"
            size="compact"
          />
          <ul v-else class="ai-session-list">
            <!-- 列表只保留标题；完整标题、条数与时间在悬浮浮层中展示 -->
            <el-tooltip
              v-for="item in visibleSessions"
              :key="item.sessionId"
              placement="right"
              :show-after="150"
              :show-arrow="false"
              effect="light"
              transition="ai-session-tip-fade"
              popper-class="ai-session-tip"
              :popper-style="{
                background: 'var(--color-bg-card)',
                color: 'var(--color-text-1)',
                border: 'none',
                boxShadow: 'var(--shadow-sm)',
                padding: '6px 10px',
                borderRadius: 'var(--radius-sm)',
                fontSize: 'var(--fs-xs)',
                lineHeight: 'var(--lh-base)',
                maxWidth: '320px'
              }"
            >
              <template #content>
                <p class="ai-session-tip__title">{{ item.title }}</p>
                <p class="ai-session-tip__meta">
                  <template v-if="item.messageCount">{{ item.messageCount }} 条 · {{ item.updateTime?.slice(5, 16) || '' }}</template>
                  <template v-else>未提问</template>
                </p>
              </template>
              <!-- 浮层挂在整个条目上，避免遮挡右侧删除按钮 -->
              <li class="ai-session" :class="{ 'is-active': item.sessionId === activeSessionId }">
                <button class="ai-session__main" type="button" @click="selectSession(item.sessionId)">
                  <span class="ai-session__title-row">
                    <span class="ai-session__title truncate">{{ item.title }}</span>
                    <i
                      v-if="streaming && String(item.sessionId) === streamSessionId"
                      class="ai-session__live"
                      aria-label="正在生成"
                    />
                  </span>
                </button>
                <button
                  v-if="!item.local"
                  class="ai-session__delete"
                  type="button"
                  aria-label="删除会话"
                  @click.stop="onDeleteSession(item)"
                >
                  <el-icon><Delete /></el-icon>
                </button>
              </li>
            </el-tooltip>
          </ul>
        </div>
      </aside>

      <!-- 对话区 -->
      <section class="ai-chat surface">
        <header class="ai-panel__head ai-chat__head">
          <span class="ai-panel__title ai-chat__title truncate">{{ activeSession?.title || '智能维修助手' }}</span>
          <div class="ai-panel__tools">
            <!-- 草稿入口与倒计时收进标题栏右侧，避免额外占用对话区高度 -->
            <button
              v-if="hasValidDraft"
              ref="draftEntryRef"
              class="ai-draft-chip"
              :class="{ 'is-open': draftOpen }"
              type="button"
              :aria-expanded="draftOpen"
              aria-controls="ai-draft-panel"
              @click="toggleDraft"
            >
              <el-icon><Document /></el-icon>
              <span>{{ draftOpen ? '收起草稿' : '查看工单草稿' }}</span>
              <span class="ai-draft-chip__time text-mono">剩余 {{ draftCountdown }}</span>
            </button>
            <span v-else-if="draftExpired && sessionResolved === 0" class="ai-draft-chip is-expired" role="status">
              草稿已过期
            </span>
            <!-- 会话已生成工单时提供直达入口，重新进入会话也能查看 -->
            <el-button
              v-if="orderId"
              text
              type="primary"
              size="small"
              :icon="Document"
              @click="openOrder"
            >
              查看工单
            </el-button>
            <span v-if="activeStreaming" class="ai-panel__hint" role="status">{{ streamHint }}</span>
          </div>
        </header>

        <div ref="listRef" class="ai-chat__list" role="region" aria-label="对话消息" tabindex="0">
          <!-- 切换会话时淡出旧内容、淡入新内容，避免硬切 -->
          <!-- out-in 切换时旧内容先离场，消息树插入后再定位到底部，避免停在对话开头 -->
          <Transition name="ai-chat-switch" mode="out-in" @enter="scrollToBottom" @after-enter="scrollToBottom">
            <AppSkeleton v-if="messagesLoading" key="loading" variant="detail" :rows="4" />

            <EmptyState
              v-else-if="!messages.length && !activeStreaming"
              key="empty"
              icon="ChatDotRound"
              title="说清楚遇到的问题"
            />

            <div v-else key="messages" class="ai-chat__messages">
              <ChatBubble
                v-for="message in messages"
                :key="message.id"
                :sender="message.sender"
                :content="message.content"
                :time="message.createTime"
                :name="userStore.displayName"
                v-slot="{ time }"
              >
                <!-- 用户提问：时间在复制按钮左边；AI：时间紧跟复制按钮或引用文件名右侧 -->
                <div
                  v-if="message.content || message.citations || showsFeedback(message)"
                  class="ai-message-bar"
                >
                  <span v-if="message.sender === 'USER' && time" class="ai-message-time text-mono">{{ time }}</span>
                  <button
                    v-if="message.content"
                    class="ai-copy"
                    type="button"
                    :aria-label="copiedKey === message.id ? '已复制' : '复制内容'"
                    :title="copiedKey === message.id ? '已复制' : '复制内容'"
                    @click="copyMessage(message.content, message.id)"
                  >
                    <el-icon>
                      <Check v-if="copiedKey === message.id" />
                      <CopyDocument v-else />
                    </el-icon>
                  </button>
                  <el-tooltip v-if="message.citations" placement="top" :show-after="150"
                    :content="citationTitles(message.citationItems)">
                    <p class="ai-citations ai-citations--truncate">
                      {{ message.citationsVerified ? '引用知识库' : '历史引用（未经核验）' }}：{{ citationTitles(message.citationItems) }}
                    </p>
                  </el-tooltip>
                  <span v-if="message.sender !== 'USER' && time" class="ai-message-time text-mono">{{ time }}</span>
                  <p v-if="showsFeedback(message)" class="ai-answer-actions__label">问题是否已解决？</p>
                </div>
                <p v-if="message.incomplete" class="ai-answer-hint">回答已停止，补充信息后可继续咨询。</p>
                <div v-if="showsFeedback(message)" class="ai-answer-actions__buttons">
                  <el-button size="small" :disabled="busy" @click="onAnswerAction('RESOLVED')">
                    已解决
                  </el-button>
                  <el-button size="small" :disabled="busy" @click="onAnswerAction('UNRESOLVED')">
                    未解决，继续排查
                  </el-button>
                  <el-button v-if="canGenerateDraft" size="small" type="primary" plain :icon="Document" :disabled="busy" @click="onAnswerAction('GENERATE_DRAFT')">
                    生成工单草稿
                  </el-button>
                </div>
              </ChatBubble>

              <!-- 正在生成的回答：无内容时显示思考文案，有内容时尾部带光标 -->
              <ChatBubble
                v-if="activeStreaming && streamAction !== 'RESOLVED'"
                sender="AI"
                :content="streamText"
                :loading="true"
                :pending-phrases="pendingPhrases"
                :name="userStore.displayName"
              >
                <el-tooltip v-if="streamCitations.length" placement="top" :show-after="150"
                  :content="citationTitles(streamCitationItems)">
                  <div class="ai-citations ai-citations--truncate">
                    {{ streamCitationItems.length ? '引用知识库' : '引用（未经核验）' }}：{{ citationTitles(streamCitationItems) }}
                  </div>
                </el-tooltip>
                <div v-if="streamSlots.missing.length" class="ai-citations">
                  待补充：{{ missingSlotLabels.join('、') }}
                </div>
              </ChatBubble>

              <!-- 免责声明作为对话尾注：跟随消息滚动，只在对话结束后显示 -->
              <p v-if="!activeStreaming && messages.length" class="ai-chat__disclaimer">
                助手回答仅供参考，重要操作请与物业确认
              </p>
            </div>
          </Transition>
        </div>

        <footer class="ai-composer">
          <div v-if="sessionResolved !== 0" class="ai-composer__resolved" role="status">
            <p>{{ sessionResolved === 1 ? '问题已解决，感谢你的反馈。' : '工单已提交，可查看处理进度。' }}</p>
            <el-button :icon="Plus" @click="createNewSession">新问题，开始新会话</el-button>
          </div>
          <template v-else>
            <div class="ai-composer__row">
              <el-input
                ref="composerRef"
                v-model="input"
                class="ai-composer__input"
                aria-label="描述故障现象"
                type="textarea"
                :autosize="composerRows"
                resize="none"
                maxlength="2000"
                placeholder="描述故障现象"
                @keydown="onComposerKeydown"
              />
              <el-button v-if="canStop" class="ai-composer__action" :icon="CircleClose" aria-label="停止生成" title="停止生成" @click="stopStream">
                <span class="ai-composer__action-label">停止</span>
              </el-button>
              <el-button
                v-else
                class="ai-composer__action"
                type="primary"
                :icon="Promotion"
                :loading="creatingSession"
                :disabled="!canSend"
                aria-label="发送消息"
                title="发送消息"
                @click="sendMessage"
              >
                <span class="ai-composer__action-label">发送</span>
              </el-button>
            </div>
          </template>
        </footer>
      </section>

      <!-- 工单草稿卡 -->
      <aside v-if="draftOpen && draft" id="ai-draft-panel" ref="draftRef" class="ai-draft surface" tabindex="-1" aria-label="工单草稿">
        <header class="ai-panel__head">
          <span class="ai-panel__title">工单草稿</span>
          <button class="ai-session__delete" type="button" aria-label="收起草稿" @click="closeDraft">
            <el-icon><CircleClose /></el-icon>
          </button>
        </header>

        <div class="ai-draft__body">
          <p class="ai-draft__tip" :class="{ 'is-expired': draftExpired }">
            {{ draftPreparing
              ? 'AI 正在整理草稿，字段会依次填入；整理完成前暂时无法编辑和提交。'
              : draftExpired ? '草稿已过期，请在最新回答下重新生成。'
                : '草稿保留 15 分钟，剩余 ' + draftCountdown + '。请核对信息并补充必填项，确认后才会正式报修。' }}
          </p>

          <el-form label-position="top" size="default" :disabled="busy || !hasValidDraft">
            <el-form-item label="AI 识别类型">
              <span class="ai-draft__readonly">{{ draft.form?.categoryPath || '-' }}</span>
            </el-form-item>

            <el-form-item label="报修类型 *">
              <el-cascader
                v-model="draftForm.categoryId"
                :options="categoryTree"
                :props="cascaderProps"
                placeholder="请选择报修类型"
                clearable
              />
            </el-form-item>

            <el-form-item label="标题 *">
              <el-input v-model="draftForm.title" maxlength="100" />
            </el-form-item>

            <el-form-item label="故障描述 *">
              <el-input v-model="draftForm.description" type="textarea" :rows="3" maxlength="1000" />
            </el-form-item>

            <el-form-item label="紧急程度">
              <el-radio-group v-model="draftForm.urgency">
                <el-radio-button v-for="item in urgencyOptions" :key="item.value" :value="item.value">
                  {{ item.label }}
                </el-radio-button>
              </el-radio-group>
            </el-form-item>

            <el-form-item label="影响范围">
              <el-radio-group v-model="draftForm.affectScope">
                <el-radio-button v-for="item in scopeOptions" :key="item.value" :value="item.value">
                  {{ item.label }}
                </el-radio-button>
              </el-radio-group>
            </el-form-item>

            <el-form-item label="安全隐患">
              <el-select v-model="draftForm.safetyFlag" placeholder="无则不选" clearable>
                <el-option v-for="item in SAFETY_FLAGS" :key="item" :label="item" :value="item" />
              </el-select>
            </el-form-item>

            <div class="grid grid-2">
              <el-form-item label="故障时长">
                <el-input v-model="draftForm.faultDuration" maxlength="50" />
              </el-form-item>
              <el-form-item label="设备型号">
                <el-input v-model="draftForm.deviceInfo" maxlength="100" />
              </el-form-item>
            </div>

            <el-form-item label="报修房产 *">
              <el-select v-model="draftForm.propertyId" placeholder="请选择房产">
                <el-option
                  v-for="item in properties"
                  :key="item.id"
                  :label="item.fullAddress"
                  :value="item.id"
                />
              </el-select>
              <p v-if="!hasProperty" class="ai-draft__warn">
                还没有登记房产，请先到「我的房产」添加一处。
              </p>
            </el-form-item>

            <el-form-item label="期望上门时段">
              <!-- 后端字段是文本（如「今天下午」），这里用输入框并给出默认值 -->
              <el-input v-model="draftForm.expectedVisitTime" maxlength="50" placeholder="如：一个工作日内、今天下午" />
            </el-form-item>

            <el-form-item label="联系电话 *">
              <el-input v-model="draftForm.contactPhone" maxlength="11" />
            </el-form-item>

            <el-form-item label="现场照片">
              <ImageUpload v-model="draftForm.images" :limit="3" :disabled="busy || !hasValidDraft" biz-type="order" />
            </el-form-item>
          </el-form>
        </div>

        <footer class="ai-draft__foot">
          <el-button @click="closeDraft">收起草稿</el-button>
          <el-button type="primary" :loading="confirming" :disabled="!hasProperty || !hasValidDraft || busy" @click="submitDraft">
            确认报修
          </el-button>
        </footer>
      </aside>
    </div>
  </div>
</template>

<style scoped>
.ai-page {
  flex: 1 1 0;
  min-height: 0;
  overflow: hidden;
  max-width: var(--layout-content-max);
}

@media (min-width: 1025px) {
  :global(.app-shell.app-shell--owner .layout-page.ai-page) {
    padding-top: 14px;
    padding-bottom: 9.6px;
    transition: max-width var(--dur-base) var(--ease-out);
  }

  /* 展开工单草稿时整页按比例放大到窗口宽度的 90%，并保持居中 */
  :global(.app-shell.app-shell--owner .layout-page.ai-page.is-draft-open) {
    width: 90vw;
    max-width: 90vw;
  }
}

.ai-layout {
  position: relative;
  flex: 1 1 auto;
  display: grid;
  grid-template-columns: 240px minmax(0, 1fr);
  gap: var(--space-4);
  min-height: 0;
}

/* 草稿卡展开时多占一列 */
.ai-layout.has-draft {
  grid-template-columns: 220px minmax(0, 1fr) 320px;
}

/* 聊天窗口边框取分隔线与常规边框之间的中间色，比默认淡一档又不过分隐形 */
.ai-sessions,
.ai-chat,
.ai-draft {
  border-color: color-mix(in srgb, var(--color-border) 55%, var(--color-divider));
}

.ai-panel__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  flex: 0 0 auto;
  min-height: 56px;
  padding: 0 var(--space-4);
  border-bottom: 1px solid var(--color-divider);
}

.ai-panel__title {
  min-width: 0;
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
  color: var(--color-text-1);
}

.ai-panel__hint {
  font-size: var(--fs-xs);
  color: var(--color-text-3);
}

/* 对话区头部右侧：查看工单入口与生成中提示并排 */
.ai-panel__tools {
  display: flex;
  align-items: center;
  flex: 0 0 auto;
  gap: var(--space-2);
}

/* ---------- 会话列表 ---------- */
.ai-sessions {
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

/* 助手标识区：窄栏内使用次级标题字号，避免压过右栏对话内容 */
.ai-brand {
  flex: 0 0 auto;
  padding: var(--space-4);
  border-bottom: 1px solid var(--color-divider);
  background: var(--color-primary-soft);
  border-radius: var(--radius-xl) var(--radius-xl) 0 0;
}

.ai-brand__title {
  font-size: var(--fs-h2);
  font-weight: var(--fw-semibold);
  line-height: var(--lh-tight);
  color: var(--color-text-1);
}

/* 新建会话是左栏主操作，撑满宽度便于点击 */
.ai-brand__new {
  width: 100%;
  margin-top: var(--space-3);
}

.ai-sessions__body {
  flex: 1 1 auto;
  overflow-y: auto;
  padding: var(--space-2);
  /* 极浅灰底，让白色的悬浮条目有层次 */
  background: color-mix(in srgb, var(--color-bg-sunken) 30%, transparent);
}

.ai-session-list {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}

.ai-session {
  display: flex;
  align-items: center;
  gap: var(--space-1);
  border-radius: var(--radius-sm);
  transition: background var(--dur-fast) var(--ease-out);
}

.ai-session:hover {
  background: var(--color-bg-card);
}

.ai-session.is-active {
  background: var(--color-primary-soft);
}

.ai-session__main {
  display: flex;
  flex-direction: column;
  gap: 2px;
  flex: 1 1 auto;
  min-width: 0;
  padding: var(--space-2) var(--space-3);
  border: none;
  background: transparent;
  text-align: left;
  cursor: pointer;
}

.ai-session__title-row {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.ai-session__title {
  min-width: 0;
  font-size: var(--fs-sm);
  font-weight: var(--fw-medium);
  color: var(--color-text-1);
}

/* 生成中的轻量指示：只用一个小圆点，避免额外占一行 */
.ai-session__live {
  flex: 0 0 auto;
  width: 6px;
  height: 6px;
  border-radius: var(--radius-full);
  background: var(--color-primary);
}

/* 浮层内容：标题保持正常色，条数与时间用淡色 */
.ai-session-tip__title {
  margin: 0;
  font-weight: var(--fw-medium);
  color: var(--color-text-1);
}

.ai-session-tip__meta {
  margin: 2px 0 0;
  color: var(--color-text-3);
}

.ai-session__delete {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: 0 0 auto;
  width: 32px;
  height: 32px;
  margin-right: var(--space-2);
  border: none;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--color-text-2);
  cursor: pointer;
  opacity: 0;
  pointer-events: none;
  transition: opacity var(--dur-fast) var(--ease-out), color var(--dur-fast) var(--ease-out);
}

/* 删除只在悬浮或键盘聚焦时出现，平时保持列表干净 */
.ai-session:hover .ai-session__delete,
.ai-session:focus-within .ai-session__delete {
  opacity: 1;
  pointer-events: auto;
}

/* 触屏设备没有 hover，删除入口常驻可点 */
@media (hover: none) {
  .ai-session__delete {
    opacity: 1;
    pointer-events: auto;
  }
}

.ai-session__delete:hover {
  color: var(--color-danger-strong);
}

/* ---------- 会话标题浮层：白底、柔和淡入 ---------- */
/* 替换默认的线性淡入，用更短的时长和缓出曲线减少突兀感 */
:global(.ai-session-tip-fade-enter-active),
:global(.ai-session-tip-fade-leave-active) {
  transition: opacity 160ms var(--ease-out);
}

:global(.ai-session-tip-fade-enter-from),
:global(.ai-session-tip-fade-leave-to) {
  opacity: 0;
}

/* ---------- 对话区 ---------- */
.ai-chat {
  display: flex;
  flex-direction: column;
  min-width: 0;
  overflow: hidden;
}

.ai-chat__list {
  flex: 1 1 auto;
  min-height: 0;
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
  overflow-y: auto;
  padding: var(--space-5);
  background: var(--color-ai-canvas);
}

/* 空对话时，引导图标与文案在对话区内水平、垂直居中 */
.ai-chat__list :deep(.empty-state) {
  margin-block: auto;
}

/* 会话切换：旧内容淡出、新内容淡入，避免直接闪切 */
.ai-chat__messages {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
  /* 供引用行按对话窗口宽度取 2/3 做省略判断 */
  container-type: inline-size;
}

.ai-chat-switch-enter-active {
  transition: opacity var(--dur-base) var(--ease-out), transform var(--dur-base) var(--ease-out);
}

.ai-chat-switch-leave-active {
  transition: opacity var(--dur-fast) var(--ease-out), transform var(--dur-fast) var(--ease-out);
}

.ai-chat-switch-enter-from {
  opacity: 0;
  transform: translateY(6px);
}

.ai-chat-switch-leave-to {
  opacity: 0;
  transform: translateY(-4px);
}

/* 对话尾注：跟随最后一条消息，始终贴在内容末尾 */
.ai-chat__disclaimer {
  flex: 0 0 auto;
  margin-top: calc(-1 * var(--space-2));
  text-align: center;
  font-size: var(--fs-xs);
  line-height: var(--lh-base);
  color: var(--color-text-3);
}

/* 消息底部操作行：复制按钮、引用来源、时间、反馈标识共用一行 */
.ai-message-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-2);
  min-width: 0;
  /* 与气泡正文同宽，长引用不会撑出气泡 */
  max-width: 78%;
}

/* 消息时间：用户提问在复制按钮左边，AI 紧跟复制按钮或引用文件名右侧，间隔统一由行内 gap 控制 */
.ai-message-time {
  font-size: var(--fs-xs);
  color: var(--color-text-3);
  white-space: nowrap;
}

.ai-copy {
  display: inline-grid;
  place-items: center;
  flex: 0 0 auto;
  width: 24px;
  height: 24px;
  padding: 0;
  border: none;
  border-radius: var(--radius-xs);
  background: transparent;
  color: var(--color-text-3);
  font-size: var(--fs-sm);
  cursor: pointer;
  transition: background var(--dur-fast) var(--ease-out), color var(--dur-fast) var(--ease-out);
}

.ai-copy:hover {
  background: var(--color-bg-hover);
  color: var(--color-text-1);
}

/* 引用来源是纯文本说明，不加边框，避免与气泡边框叠加成双层框 */
.ai-citations {
  min-width: 0;
  margin: 0;
  font-size: var(--fs-xs);
  line-height: var(--lh-base);
  color: var(--color-text-3);
}

/* 超过对话窗口三分之二时省略，完整引用由悬停浮窗展示 */
.ai-citations--truncate {
  max-width: 66.67%;
  max-width: min(66.67cqw, 100%);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ai-composer {
  flex: 0 0 auto;
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
  padding: var(--space-3) var(--space-4) var(--space-2);
  border-top: 1px solid var(--color-divider);
}

/* 输入框与按钮同一行；底部对齐，输入框自动增高时按钮跟随下移 */
.ai-composer__row {
  display: flex;
  align-items: flex-end;
  gap: var(--space-2);
}

/* 输入框占满剩余宽度，长文本在框内自动增高到 6 行 */
.ai-composer__input {
  flex: 1 1 auto;
  min-width: 0;
}

.ai-composer__input :deep(.el-textarea__inner) {
  min-height: 41.6px !important;
  padding: 10px 12px;
  line-height: 21px;
}

/* 操作按钮与输入框的默认高度一致。 */
.ai-composer__action {
  flex: 0 0 auto;
  min-width: 96px;
  height: 41.6px;
}

.ai-history-toggle {
  display: none;
  border: none;
  padding: var(--space-2);
  background: transparent;
  color: var(--color-primary);
  cursor: pointer;
  font-size: var(--fs-sm);
}

.ai-history-backdrop {
  display: none;
}

/* 最新回答的反馈标识与按钮：标识在操作行内，按钮紧随其下 */
.ai-answer-actions__label {
  margin: 0;
  font-size: var(--fs-xs);
  font-weight: var(--fw-medium);
  color: var(--color-text-1);
  white-space: nowrap;
}

.ai-answer-hint {
  margin: 0;
  font-size: var(--fs-xs);
  color: var(--color-text-2);
}

.ai-answer-actions__buttons {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
  margin-top: var(--space-2);
}

.ai-answer-actions__buttons :deep(.el-button + .el-button) {
  margin-left: 0;
}

/* 标题栏右侧的草稿入口：图标 + 文案 + 倒计时胶囊 */
.ai-draft-chip {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  height: 30px;
  padding: 0 var(--space-3);
  border: 1px solid var(--color-primary-border);
  border-radius: var(--radius-full);
  background: var(--color-primary-soft);
  color: var(--color-primary);
  font-size: var(--fs-xs);
  white-space: nowrap;
  cursor: pointer;
  transition: border-color var(--dur-fast) var(--ease-out), background var(--dur-fast) var(--ease-out);
}

.ai-draft-chip:hover {
  border-color: var(--color-primary);
}

.ai-draft-chip.is-open {
  background: var(--color-bg-card);
  border-color: var(--color-primary);
}

.ai-draft-chip__time {
  padding-left: var(--space-2);
  border-left: 1px solid var(--color-primary-border);
  color: var(--color-text-2);
}

.ai-draft-chip.is-expired,
.ai-draft-chip.is-expired:hover {
  border-color: var(--color-border);
  background: var(--color-bg-sunken);
  color: var(--color-text-3);
  cursor: default;
}

.ai-session__main:disabled,
.ai-session__delete:disabled {
  cursor: default;
  opacity: 0.6;
}

.ai-composer__resolved {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: var(--space-3);
  font-size: var(--fs-sm);
  color: var(--color-text-2);
}

.ai-draft__tip.is-expired {
  background: var(--color-bg-sunken);
  color: var(--color-text-2);
}

/* ---------- 草稿卡 ---------- */
.ai-draft {
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.ai-draft__body {
  flex: 1 1 auto;
  overflow-y: auto;
  padding: var(--space-4);
}

.ai-draft__tip {
  margin-bottom: var(--space-4);
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--color-ai-soft);
  color: var(--color-ai-strong);
  font-size: var(--fs-xs);
  line-height: var(--lh-base);
}

.ai-draft__readonly {
  font-size: var(--fs-sm);
  color: var(--color-text-2);
}

.ai-draft__warn {
  margin-top: var(--space-1);
  font-size: var(--fs-xs);
  color: var(--color-danger-strong);
}

.ai-draft__foot {
  flex: 0 0 auto;
  display: flex;
  justify-content: flex-end;
  gap: var(--space-2);
  padding: var(--space-3) var(--space-4);
  border-top: 1px solid var(--color-divider);
}

@media (max-width: 1280px) {
  .ai-layout,
  .ai-layout.has-draft {
    grid-template-columns: 200px minmax(0, 1fr);
  }

  .ai-draft {
    position: absolute;
    z-index: 2;
    inset: 0 0 0 auto;
    width: min(380px, calc(100% - 216px));
    min-height: 0;
    box-shadow: var(--shadow-lg);
  }
}

@media (max-width: 1024px) {
  :global(.app-shell.app-shell--owner .layout-page.ai-page) {
    padding: 0;
    gap: 0;
    max-width: none;
  }

  :global(.app-shell.app-shell--owner .ai-page .ai-layout),
  :global(.app-shell.app-shell--owner .ai-page .ai-layout.has-draft) {
    grid-template-columns: minmax(0, 1fr);
    min-height: 0;
    grid-template-rows: auto minmax(0, 1fr);
    gap: 0;
  }

  .ai-sessions {
    overflow: visible;
  }

  :global(.app-shell.app-shell--owner .ai-page .ai-brand) {
    display: flex;
    align-items: center;
    gap: 8px;
    min-height: 56px;
    padding: 6px 12px;
    border-bottom: 1px solid var(--color-divider);
    border-radius: 0;
  }

  :global(.app-shell.app-shell--owner .ai-page .ai-brand__title) {
    flex: 1;
    min-width: 0;
    font-size: 20px;
    line-height: 1.3;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .ai-brand__new,
  .ai-history-toggle {
    flex: 0 0 44px;
    width: 44px;
    min-width: 44px;
    height: 44px;
    padding: 0;
    margin: 0;
    display: inline-flex;
    align-items: center;
    justify-content: center;
  }

  .ai-brand__new-label,
  .ai-sessions > .ai-panel__head,
  .ai-chat__title {
    display: none;
  }

  .ai-history-toggle {
    font-size: 20px;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-md);
  }

  .ai-history-backdrop {
    display: block;
    position: absolute;
    z-index: 2;
    inset: 56px 0 0;
    border: 0;
    background: transparent;
  }

  :global(.app-shell.app-shell--owner .ai-page .ai-sessions__body) {
    display: none;
    position: absolute;
    z-index: 3;
    inset: 64px 12px auto;
    max-height: min(50dvh, 360px);
    padding: 8px;
    background: var(--color-bg-card);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-lg);
    box-shadow: var(--shadow-lg);
    overscroll-behavior-y: contain;
  }

  :global(.app-shell.app-shell--owner .ai-page .is-history-open .ai-sessions__body) {
    display: block;
  }

  :global(.app-shell.app-shell--owner .ai-page .ai-chat) {
    min-height: 0;
    border: 0;
    border-radius: 0;
    box-shadow: none;
  }

  .ai-chat__head {
    min-height: 0;
    padding-block: 8px;
    justify-content: flex-end;
  }

  .ai-chat__head:not(:has(.ai-panel__tools > *)) {
    display: none;
  }

  .ai-panel__tools {
    flex-wrap: wrap;
    justify-content: flex-end;
  }

  :global(.app-shell.app-shell--owner .ai-page .ai-chat__list) {
    padding: 16px 12px;
    overscroll-behavior-y: contain;
  }

  .ai-chat__list :deep(.chat-bubble) {
    flex-shrink: 0;
  }

  .ai-chat__list :deep(.empty-state) {
    flex-shrink: 0;
    padding: 24px 12px;
  }

  :global(.app-shell.app-shell--owner .ai-page .ai-composer) {
    padding: 10px 12px max(10px, env(safe-area-inset-bottom));
  }

  :global(.app-shell.app-shell--owner .ai-page .ai-composer__row) {
    padding: 0;
    gap: 8px;
  }

  .ai-composer__input :deep(.el-textarea__inner) {
    min-height: 44px !important;
    padding: 11px 12px;
    line-height: 22px;
    font-size: 16px;
  }

  .ai-composer__action {
    width: 44px;
    min-width: 44px;
    height: 44px;
    padding: 0;
    margin: 0;
  }

  .ai-composer__action-label {
    display: none;
  }

  .ai-brand__new :deep(.el-icon + span),
  .ai-composer__action :deep(.el-icon + span) {
    display: none;
  }

  .ai-draft {
    inset: 0;
    width: 100%;
    height: auto;
  }
}

@media (max-width: 640px) {
  .ai-answer-actions__buttons :deep(.el-button) {
    min-height: 44px;
  }

  .ai-draft-chip {
    height: 36px;
  }

  .ai-draft__body .grid-2 {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
