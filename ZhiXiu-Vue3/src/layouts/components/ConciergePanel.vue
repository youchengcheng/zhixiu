<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ArrowUp, Check, Clock, Close, CopyDocument, Plus } from '@element-plus/icons-vue'
import MarkdownView from '@/components/MarkdownView.vue'
import ThinkingHint from '@/components/ThinkingHint.vue'
import ConciergeOperationCard from './ConciergeOperationCard.vue'
import { createFrameBuffer } from '@/utils/streamBuffer'
import {
  createConciergeSession, fetchConciergeOperation, fetchConciergeTable, listConciergeHistory,
  listConciergeSessions, selectConciergeOperation, confirmConciergeOperation, streamConciergeChat
} from '@/api/concierge'

const props = defineProps({
  roleCode: { type: String, required: true },
  orderId: { type: String, default: null }
})

const router = useRouter()
const open = ref(false)
const showingHistory = ref(false)
const sessions = ref([])
const sessionPage = ref(0)
const moreSessions = ref(false)
const sessionsLoading = ref(false)
const selected = ref('')
const messages = ref([])
const messagePage = ref(0)
const moreMessages = ref(false)
const messageLoading = ref(false)
const busy = ref(false)
const issue = ref('')
const draft = ref('')
const logElement = ref(null)
const launcher = ref(null)
const viewportHeight = ref(0)
const viewportTop = ref(0)
const viewportWidth = ref(0)
const narrow = ref(false)
const preferredDrawerWidth = ref(480)
// 吸附边：仅取 left / right，null 表示仍使用默认的右下角。
const launcherEdge = ref(null)
// 沿吸附边的位置比例，0~1，窗口尺寸变化后仍能还原到相近位置。
const launcherRatio = ref(null)
// 拖动过程中的临时像素坐标，松手后用于计算吸附边。
const launcherDragPoint = ref(null)
const launcherHeight = ref(52)
const launcherWidth = ref(44)
const launcherDragging = ref(false)
const minimumDrawerWidth = 360
const tablePreviewSize = 3
const layoutStorageKey = 'zhixiu.concierge.layout'
// 为 AI 管家预留高于业务弹层的层级，展开时面板覆盖入口。
const launcherZIndex = 10000
let drawerDrag = null
let launcherDrag = null
let suppressLauncherClick = false
let abort = null
let activeRun = null
let disposed = false
let copyFeedbackTimer = null
const copiedKey = ref('')

const title = computed(() => sessions.value.find(item => item.id === selected.value)?.title || '新对话')
const maximumDrawerWidth = computed(() => Math.max(minimumDrawerWidth, viewportWidth.value - 24))
const drawerWidth = computed(() => clamp(preferredDrawerWidth.value, minimumDrawerWidth, maximumDrawerWidth.value))
const drawerStyle = computed(() => narrow.value && viewportHeight.value
  ? { '--concierge-height': viewportHeight.value + 'px', '--concierge-top': viewportTop.value + 'px' }
  : {})
// 图标与可视区域边缘的留白，移动端收紧。
function launcherGap() {
  return narrow.value ? 12 : 20
}

/** 按吸附边与沿线比例，算出图标左上角的像素坐标（只支持左右两侧）。 */
function launcherPlacement(edge, ratio) {
  const gap = launcherGap()
  const free = clamp(ratio, 0, 1)
  const start = viewportTop.value + gap
  // 沿边可移动的距离，窗口过小时退化为 0，避免出现负值。
  const travelY = Math.max(0, viewportHeight.value - launcherHeight.value - gap * 2)
  const top = start + free * travelY
  if (edge === 'left') return { left: gap, top }
  // 默认停在右边缘。
  return { left: viewportWidth.value - launcherWidth.value - gap, top }
}

const launcherStyle = computed(() => {
  // 拖动中直接跟随指针，不做吸附，保证跟手。
  if (launcherDragPoint.value) {
    const { left, top } = launcherDragPoint.value
    return { left: `${left}px`, top: `${top}px`, insetInlineEnd: 'auto', insetBlockEnd: 'auto' }
  }
  if (!launcherEdge.value || launcherRatio.value === null) return {}
  const point = launcherPlacement(launcherEdge.value, launcherRatio.value)
  return {
    left: `${point.left}px`, top: `${point.top}px`, insetInlineEnd: 'auto', insetBlockEnd: 'auto'
  }
})
// 气泡方向跟随吸附边，始终朝屏幕内侧弹出。
const launcherTooltipPlacement = computed(() => launcherEdge.value === 'left' ? 'right' : 'left')
const choices = computed(() => {
  const roleChoice = {
    OWNER: '哪些工单已经完成？',
    WORKER: '看看我的待办',
    ADMIN: '哪些师傅手上没有工单？'
  }[props.roleCode]
  if (props.orderId) return ['这张工单到哪一步了？', '查看我的通知']
  return [roleChoice, '查看我的通知', '查看社区公告'].filter(Boolean)
})

function syncViewport() {
  narrow.value = window.matchMedia('(max-width: 640px)').matches
  viewportWidth.value = window.innerWidth
  viewportHeight.value = window.visualViewport?.height || window.innerHeight
  viewportTop.value = window.visualViewport?.offsetTop || 0
  launcherHeight.value = launcher.value?.offsetHeight || launcherHeight.value
  launcherWidth.value = launcher.value?.offsetWidth || launcherWidth.value
}

onMounted(() => {
  syncViewport()
  try {
    const saved = JSON.parse(window.localStorage.getItem(layoutStorageKey))
    if (Number.isFinite(saved?.width)) preferredDrawerWidth.value = Math.max(minimumDrawerWidth, saved.width)
    if (Number.isFinite(saved?.ratio) && (saved?.edge === 'left' || saved?.edge === 'right')) {
      launcherEdge.value = saved.edge
      launcherRatio.value = clamp(saved.ratio, 0, 1)
    } else if (Number.isFinite(saved?.position)) {
      // 兼容早期只记录「右边缘纵向比例」的数据。
      launcherEdge.value = 'right'
      launcherRatio.value = clamp(saved.position, 0, 1)
    }
  } catch {
    // 存储不可用或记录损坏时，使用默认宽度和右下角位置。
  }
  window.addEventListener('resize', syncViewport)
  window.addEventListener('pointermove', trackLayoutPointer, true)
  window.addEventListener('pointerup', finishLayoutPointer, true)
  window.addEventListener('pointercancel', finishLayoutPointer, true)
  window.visualViewport?.addEventListener('resize', syncViewport)
  window.visualViewport?.addEventListener('scroll', syncViewport)
})

onBeforeUnmount(() => {
  disposed = true
  if (copyFeedbackTimer) window.clearTimeout(copyFeedbackTimer)
  activeRun = null
  abort?.()
  window.removeEventListener('resize', syncViewport)
  window.removeEventListener('pointermove', trackLayoutPointer, true)
  window.removeEventListener('pointerup', finishLayoutPointer, true)
  window.removeEventListener('pointercancel', finishLayoutPointer, true)
  window.visualViewport?.removeEventListener('resize', syncViewport)
  window.visualViewport?.removeEventListener('scroll', syncViewport)
})

function clamp(value, min, max) {
  return Math.min(max, Math.max(min, value))
}

function citationTitles(items) {
  return (items || []).map(item => item.title).filter(Boolean).join('、') || '来源标题暂不可用'
}

function saveLayout() {
  try {
    window.localStorage.setItem(layoutStorageKey, JSON.stringify({
      width: preferredDrawerWidth.value, edge: launcherEdge.value, ratio: launcherRatio.value
    }))
  } catch {
    // 本轮页面仍可调整，浏览器禁用存储时无需中断交互。
  }
}

function trackLayoutPointer(event) {
  // 即使指针移出边框或图标，窗口仍能处理当前手势。
  if (drawerDrag?.id === event.pointerId) resizeDrawer(event)
  if (launcherDrag?.id === event.pointerId) moveLauncher(event)
}

function finishLayoutPointer(event) {
  if (drawerDrag?.id === event.pointerId) finishDrawerResize(event)
  if (launcherDrag?.id === event.pointerId) finishLauncherDrag(event)
}

function startDrawerResize(event) {
  if (!event.isPrimary || event.button !== 0) return
  event.preventDefault()
  event.currentTarget.focus({ preventScroll: true })
  // 指针离开细窄的边框后仍由边框接收移动和松手事件。
  event.currentTarget.setPointerCapture(event.pointerId)
  drawerDrag = { id: event.pointerId, x: event.clientX, width: drawerWidth.value }
}

function resizeDrawer(event) {
  if (drawerDrag?.id !== event.pointerId) return
  // 抽屉右边固定，指针左移时增加宽度。
  preferredDrawerWidth.value = clamp(drawerDrag.width + drawerDrag.x - event.clientX,
    minimumDrawerWidth, maximumDrawerWidth.value)
}

function finishDrawerResize(event) {
  if (drawerDrag?.id !== event.pointerId) return
  drawerDrag = null
  saveLayout()
}

function resizeDrawerByKey(event) {
  if (event.key !== 'ArrowLeft' && event.key !== 'ArrowRight') return
  event.preventDefault()
  const step = event.key === 'ArrowLeft' ? 24 : -24
  preferredDrawerWidth.value = clamp(drawerWidth.value + step, minimumDrawerWidth, maximumDrawerWidth.value)
  saveLayout()
}

function startLauncherDrag(event) {
  if (!event.isPrimary || event.button !== 0) return
  const button = event.currentTarget
  const rect = button.getBoundingClientRect()
  launcherHeight.value = rect.height || launcherHeight.value
  launcherWidth.value = rect.width || launcherWidth.value
  // 记录按下时的实际像素位置，拖动中直接用指针位移跟随。
  launcherDrag = { id: event.pointerId, x: event.clientX, y: event.clientY, left: rect.left, top: rect.top }
  suppressLauncherClick = false
  button.setPointerCapture(event.pointerId)
}

function moveLauncher(event) {
  if (launcherDrag?.id !== event.pointerId) return
  const dx = event.clientX - launcherDrag.x
  const dy = event.clientY - launcherDrag.y
  // 保留轻触容差，未超过阈值不算拖动，也不会吞掉点击。
  if (!launcherDragging.value && Math.hypot(dx, dy) < 5) return
  launcherDragging.value = true
  // 拖动过程中自由跟随指针，仅限制在可视区域内。
  const gap = launcherGap()
  const maxLeft = Math.max(gap, viewportWidth.value - launcherWidth.value - gap)
  const maxTop = Math.max(viewportTop.value + gap,
    viewportTop.value + viewportHeight.value - launcherHeight.value - gap)
  launcherDragPoint.value = {
    left: clamp(launcherDrag.left + dx, gap, maxLeft),
    top: clamp(launcherDrag.top + dy, viewportTop.value + gap, maxTop)
  }
}

/** 松手后吸附到左右中距离较近的一侧，并记录纵向比例。 */
function snapLauncher(left, top) {
  const gap = launcherGap()
  const start = viewportTop.value
  const centerX = left + launcherWidth.value / 2
  // 只比较左右两侧的横向距离，纵向始终自由。
  const edge = centerX <= viewportWidth.value / 2 ? 'left' : 'right'
  const travel = viewportHeight.value - launcherHeight.value - gap * 2
  const offset = top - start - gap
  launcherEdge.value = edge
  launcherRatio.value = travel > 0 ? clamp(offset / travel, 0, 1) : 0
}

function finishLauncherDrag(event) {
  if (launcherDrag?.id !== event.pointerId) return
  launcherDrag = null
  if (!launcherDragging.value) return
  launcherDragging.value = false
  // 松手瞬间吸附：即使拖到屏幕中央，也会弹回最近的边线。
  if (launcherDragPoint.value) {
    snapLauncher(launcherDragPoint.value.left, launcherDragPoint.value.top)
  }
  launcherDragPoint.value = null
  suppressLauncherClick = true
  saveLayout()
}

function moveLauncherByKey(event) {
  // 只支持沿左右边缘上下移动，其他方向键不响应。
  if (event.key !== 'ArrowUp' && event.key !== 'ArrowDown') return
  // 尚未吸附过时从默认的右下角起步，按键后切到右边缘。
  if (!launcherEdge.value || launcherRatio.value === null) {
    launcherEdge.value = 'right'
    launcherRatio.value = 1
  }
  event.preventDefault()
  const gap = launcherGap()
  const travel = viewportHeight.value - launcherHeight.value - gap * 2
  if (travel <= 0) return
  // 每次按键移动 36px，换算成沿边的比例。
  const step = (event.key === 'ArrowUp' ? -36 : 36) / travel
  launcherRatio.value = clamp(launcherRatio.value + step, 0, 1)
  saveLayout()
}

function openFromLauncher(event) {
  // 拖动松手也可能产生 click。键盘激活与下一次实际轻触仍可打开。
  if (suppressLauncherClick && event.detail !== 0) {
    suppressLauncherClick = false
    return
  }
  show()
}

async function loadSessions(page = 1) {
  if (sessionsLoading.value) return false
  sessionsLoading.value = true
  try {
    const data = await listConciergeSessions(page)
    if (disposed) return false
    const restored = page === 1 ? [] : sessions.value
    const all = new Map(restored.map(item => [item.id, item]))
    data.records.forEach(item => all.set(item.id, item))
    sessions.value = [...all.values()]
    sessionPage.value = page
    moreSessions.value = page < data.pages
    return true
  } catch (error) {
    issue.value = error.message || '会话暂时无法加载'
    return false
  } finally {
    sessionsLoading.value = false
  }
}

async function show() {
  open.value = true
  if (sessionPage.value) return
  issue.value = ''
  if (await loadSessions() && !selected.value && !busy.value && sessions.value.length) {
    await choose(sessions.value[0].id)
  }
}

/**
 * 复制一条消息原文，并在按钮下显示短暂的成功反馈。
 *
 * Clipboard API 在非安全来源或浏览器权限受限时可能不可用，因此保留
 * 临时 textarea + execCommand 的兼容路径。复制失败时提示用户手动选择。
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
    issue.value = '复制失败，请选中文字后手动复制'
    return
  }
  copiedKey.value = key
  if (copyFeedbackTimer) window.clearTimeout(copyFeedbackTimer)
  copyFeedbackTimer = window.setTimeout(() => {
    copiedKey.value = ''
  }, 1600)
}

async function choose(id) {
  if (busy.value || messageLoading.value) return
  issue.value = ''
  messageLoading.value = true
  try {
    const data = await listConciergeHistory(id)
    if (disposed) return
    selected.value = id
    messages.value = data.records.slice().reverse()
    messagePage.value = 1
    moreMessages.value = data.pages > 1
    showingHistory.value = false
    await scrollToEnd(true)
  } catch (error) {
    issue.value = error.message || '聊天历史暂时无法加载'
  } finally {
    messageLoading.value = false
  }
}

async function loadOlder() {
  if (messageLoading.value || busy.value) return
  messageLoading.value = true
  const oldHeight = logElement.value?.scrollHeight ?? 0
  const oldTop = logElement.value?.scrollTop ?? 0
  const page = messagePage.value + 1
  try {
    const data = await listConciergeHistory(selected.value, page)
    const rendered = new Set(messages.value.map(item => item.id))
    messages.value.unshift(...data.records.slice().reverse().filter(item => !rendered.has(item.id)))
    messagePage.value = page
    moreMessages.value = page < data.pages
    await nextTick()
    if (logElement.value) logElement.value.scrollTop = oldTop + logElement.value.scrollHeight - oldHeight
  } catch (error) {
    issue.value = error.message || '更早的消息加载失败'
  } finally {
    messageLoading.value = false
  }
}

function newConversation() {
  selected.value = ''
  messages.value = []
  messagePage.value = 0
  moreMessages.value = false
  showingHistory.value = false
  issue.value = ''
  draft.value = ''
}

async function send(text = draft.value) {
  const content = text.trim()
  if (!content || busy.value || messageLoading.value || disposed) return
  busy.value = true
  issue.value = ''
  try {
    if (!selected.value) {
      const session = await createConciergeSession()
      if (disposed) return
      selected.value = session.id
      sessions.value = [session, ...sessions.value]
    }
    const turn = reactive({
      requestId: requestId(), content, orderId: props.orderId, state: 'PENDING', answer: '', citations: [], tables: [], tableBlocks: []
    })
    messages.value.push(turn)
    draft.value = ''
    run(turn)
    scrollToEnd(true)
  } catch (error) {
    issue.value = error.message || '会话创建失败'
    busy.value = false
  }
}

function requestId() {
  if (globalThis.crypto.randomUUID) return globalThis.crypto.randomUUID()
  const bytes = globalThis.crypto.getRandomValues(new Uint8Array(16))
  bytes[6] = (bytes[6] & 0x0f) | 0x40
  bytes[8] = (bytes[8] & 0x3f) | 0x80
  const hex = [...bytes].map(value => value.toString(16).padStart(2, '0')).join('')
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-')
}

function run(turn, operationRequest = null) {
  if (activeRun || disposed) return
  const selecting = operationRequest !== null
  const previousAnswer = turn.answer
  busy.value = true
  activeRun = turn
  turn.state = 'PENDING'
  // 重试时保留同一个 requestId，清空上一轮内容；表格使用数组承接多个结果块。
  turn.answer = ''
  turn.tables = []
  turn.link = null
  turn.error = ''
  turn.operationError = ''
  // 完整回答先累积在普通变量里，按帧写入 turn.answer；
  // 每个分片都直接写会让整段 Markdown 反复全量解析并重建 DOM，输出就会一顿一顿
  let answerText = ''
  const answerBuffer = createFrameBuffer((text) => {
    turn.answer = text
    // 文本真正变化后再跟随滚动，避免每个分片各触发一次布局
    scrollToEnd()
  })
  let complete = false
  const finish = (error) => {
    // 旧回合的迟到收尾只清理缓冲，不把内容写回已经切换的对话
    if (activeRun !== turn) {
      answerBuffer.dispose()
      return
    }
    // 收尾前补上尚未写入的分片，避免结尾少字
    answerBuffer.flush()
    if (!complete) {
      const message = error?.message || '连接中断，可以重试这条消息'
      if (selecting) {
        // 点选失败时保留办理卡，让用户可以重查候选或重试同一个目标。
        turn.state = 'COMPLETE'
        turn.answer = turn.operation?.receipt?.text || previousAnswer
        turn.operationError = message
      } else {
        turn.state = 'FAILED'
        turn.error = message
      }
    }
    activeRun = null
    abort = null
    busy.value = false
  }
  const callbacks = {
    onEvent(event, data) {
      // 旧请求的迟到事件不得覆盖当前回合。摘要和表格根据不同事件分别更新。
      if (activeRun !== turn) return
      if (event === 'message') {
        // 分片只累积，写入和滚动都交给按帧缓冲统一处理
        answerText += data.delta || ''
        answerBuffer.set(answerText)
        return
      }
      if (event === 'table') {
        // 一次回答可能包含多个查询块。blockId 用于识别同一张表的迟到事件或重试事件。
        const blockId = data.blockId || `block-${turn.tables.length + 1}`
        const renderedIndex = turn.tables.findIndex(table => table.blockId === blockId)
        const rendered = {
          ...data,
          blockId,
          expanded: false,
          loading: false,
          error: ''
        }
        if (renderedIndex >= 0) turn.tables.splice(renderedIndex, 1, rendered)
        else turn.tables.push(rendered)
      }
      if (event === 'citations') turn.citations = data.items || []
      if (event === 'link') turn.link = data
      if (event === 'operation') {
        turn.operation = data
        turn.operationId = data.operationId
      }
      if (event === 'done') {
        turn.id = data.messageId
        turn.hasTable = data.hasTable
        // 记录本次实际收到的块 ID，消息完成后再重试时可保持相同的表格集合。
        turn.tableBlocks = turn.tables.map(table => table.blockId)
        turn.operationId = data.operationId || turn.operationId
        turn.state = 'COMPLETE'
        complete = true
        finish()
        loadSessions()
      }
      scrollToEnd()
    },
    onDone: () => finish(),
    onError: finish
  }
  // 点选请求带现有办理 ID。重新发送原聊天则沿用 requestId，两条路径都由后端防止重复写入。
  const submitOperation = operationRequest?.confirm ? confirmConciergeOperation : selectConciergeOperation
  abort = selecting
    ? submitOperation(selected.value, turn.operationId, operationRequest.form, callbacks)
    : streamConciergeChat(selected.value, { requestId: turn.requestId, content: turn.content, orderId: turn.orderId }, callbacks)
}

async function loadOperation(turn, page = 1) {
  if (!turn.operationId || turn.operationLoading || busy.value) return
  turn.operationLoading = true
  turn.operationError = ''
  try {
    // 从持久化办理记录恢复状态，候选与回执只允许会话归属人读取。
    turn.operation = await fetchConciergeOperation(selected.value, turn.operationId, page)
    turn.answer = turn.operation.receipt?.text || (turn.operation.state === 'AWAIT_TARGET' ? '请选择要办理的对象。' : '')
  } catch (error) {
    turn.operationError = error.message || '办理记录加载失败，请重试'
  } finally {
    turn.operationLoading = false
  }
}

async function loadTable(turn, blockId = 'block-1', page = 1) {
  // 历史消息只保存“是否有表”，首次打开时按第一块恢复。运行中的新消息则直接用块 ID 定位。
  turn.tables ||= []
  const existing = turn.tables.find(table => table.blockId === blockId)
  if (existing?.loading || !turn.id) return
  if (existing) existing.error = ''
  const placeholder = {
    blockId,
    title: existing?.title || '查询结果',
    columns: [],
    rows: [],
    total: 0,
    page,
    hasMore: false,
    summary: '',
    expanded: false,
    loading: true,
    error: ''
  }
  if (existing) turn.tables.splice(turn.tables.indexOf(existing), 1, placeholder)
  else turn.tables.push(placeholder)
  try {
    const table = await fetchConciergeTable(selected.value, turn.id, page, blockId)
    // 翻页接口会按当前登录权限重新执行该块，只替换对应表格，不覆盖其他结果块。
    const refreshed = { ...table, blockId: table.blockId || blockId, expanded: false, loading: false, error: '' }
    const index = turn.tables.findIndex(item => item.blockId === blockId)
    if (index >= 0) turn.tables.splice(index, 1, refreshed)
    else turn.tables.push(refreshed)
  } catch (error) {
    // 失败提示挂在具体表格上，其他已成功的结果继续可用。
    const index = turn.tables.findIndex(item => item.blockId === blockId)
    if (index >= 0) {
      turn.tables.splice(index, 1, {
        ...placeholder,
        loading: false,
        error: error.message || '查询失败，请重试'
      })
    }
  }
}

function visibleRows(table) {
  // 默认给结论留出空间，用户需要明细时再展开当前页全部行。
  return table.expanded ? table.rows : table.rows.slice(0, tablePreviewSize)
}

function toggleRows(table) {
  table.expanded = !table.expanded
}

function navigate(path) {
  if (!path?.startsWith('/' + props.roleCode.toLowerCase() + '/')) return
  open.value = false
  router.push(path)
}

async function scrollToEnd(force = false) {
  const el = logElement.value
  const nearEnd = !el || el.scrollHeight - el.scrollTop - el.clientHeight < 120
  await nextTick()
  if ((force || nearEnd) && logElement.value) logElement.value.scrollTop = logElement.value.scrollHeight
}

function onComposerKey(event) {
  if (event.key !== 'Enter' || event.shiftKey || event.isComposing) return
  event.preventDefault()
  send()
}
</script>

<template>
  <Teleport to="body">
    <el-tooltip content="AI 管家" :placement="launcherTooltipPlacement" :show-after="120" :offset="14" effect="light"
      :disabled="open || launcherDragging" :popper-style="{ zIndex: launcherZIndex + 1 }">
      <button ref="launcher" type="button" class="concierge-launch"
        :class="{ 'is-dragging': launcherDragging }"
        :style="launcherStyle" :aria-expanded="open" aria-label="AI 管家"
        aria-description="点击打开，拖动后会自动吸附到屏幕左右两侧"
        @pointerdown="startLauncherDrag" @keydown="moveLauncherByKey" @click="openFromLauncher">
        <svg class="concierge-launch__icon" viewBox="0 0 24 24" aria-hidden="true">
          <!-- 整体水平镜像，让小羊头朝左 -->
          <g transform="translate(24 0) scale(-1 1)">
          <!-- 按参考图复刻的大羊毛黑脸小羊：吃草、奔跑、睡觉三种动作 -->
          <g class="doll__sheep">
            <g class="doll__legs doll__legs--back">
              <rect x="12.7" y="17.4" width="1" height="4.6" rx=".5" />
              <rect x="14.5" y="17.4" width="1" height="4.6" rx=".5" />
            </g>
            <g class="doll__legs doll__legs--front">
              <rect x="5.9" y="17.4" width="1" height="4.6" rx=".5" />
              <rect x="7.7" y="17.4" width="1" height="4.6" rx=".5" />
            </g>
            <!-- 羊毛下方的柔和阴影层，偏移后由上层露出边缘 -->
            <g class="doll__wool-shade" transform="translate(.3 .4)">
              <circle cx="10.2" cy="10.8" r="5.4" />
              <circle cx="10.2" cy="6" r="2.2" />
              <circle cx="14" cy="7.6" r="2.2" />
              <circle cx="15.6" cy="11.4" r="2.2" />
              <circle cx="15.3" cy="13.2" r="2.2" />
              <circle cx="13.1" cy="15.8" r="2.2" />
              <circle cx="10.2" cy="16.8" r="2.2" />
              <circle cx="7.3" cy="15.8" r="2.2" />
              <circle cx="5.1" cy="13.2" r="2.2" />
              <circle cx="6.4" cy="7.6" r="2.2" />
            </g>
            <g class="doll__wool">
              <circle cx="10.2" cy="10.8" r="5.4" />
              <circle cx="10.2" cy="6" r="2.2" />
              <circle cx="14" cy="7.6" r="2.2" />
              <circle cx="15.6" cy="11.4" r="2.2" />
              <circle cx="15.3" cy="13.2" r="2.2" />
              <circle cx="13.1" cy="15.8" r="2.2" />
              <circle cx="10.2" cy="16.8" r="2.2" />
              <circle cx="7.3" cy="15.8" r="2.2" />
              <circle cx="5.1" cy="13.2" r="2.2" />
              <circle cx="6.4" cy="7.6" r="2.2" />
            </g>
            <g class="doll__head">
              <ellipse class="doll__ear" cx="14.9" cy="6.4" rx="1.9" ry=".75" transform="rotate(-35 14.9 6.4)" />
              <ellipse class="doll__ear" cx="20.2" cy="8.4" rx="1.8" ry=".7" transform="rotate(28 20.2 8.4)" />
              <ellipse class="doll__head-body" cx="17.6" cy="7.8" rx="2.9" ry="2.7" />
              <ellipse class="doll__head-light" cx="16.7" cy="7" rx="1.8" ry="1.5" />
              <g class="doll__eyes">
                <circle cx="17.2" cy="7.2" r=".48" />
                <circle cx="19" cy="7.5" r=".44" />
              </g>
              <path class="doll__nose" d="M18.1 8.4v.8M17.5 9.2h1.2" />
            </g>
          </g>
          <!-- 睡觉时飘起的 Z -->
          <path class="doll__zzz" d="M2.4 2.2h2.2l-2.2 2.6h2.2" />
          <!-- 草地画在最上层，让羊腿自然踩进草丛 -->
          <path class="doll__meadow-deep" d="M0 24c1.8-1.7 4.4-2.6 7.2-2.6 3.3 0 5.4.8 6.6 1.3 1.2-1 3.4-1.6 6-1.6 2.7 0 4.6.6 5.8 1.7V24H0Z" />
          <path class="doll__meadow" d="M0 24c1.6-2.2 3.9-3.3 6.8-3.3 3.2 0 5.2.9 6.4 1.6 1.1-1.2 3.3-2.1 6-2.1 3.2 0 4.8 1.2 4.8 3.8V24H0Z" />
          <path class="doll__blade" d="M4.4 20.4q-.9-1.8.4-3.1M6.6 20.7q.7-1.6.1-2.8M17.4 20.1q-.5-1.5.6-2.6M19.6 20.4q-.4-1.4.6-2.4" />
          </g>
        </svg>
      </button>
    </el-tooltip>
  </Teleport>
  <el-drawer
    v-model="open"
    title="AI 管家"
    direction="rtl"
    append-to-body
    :z-index="launcherZIndex + 1"
    :modal="narrow"
    :modal-penetrable="!narrow"
    :lock-scroll="narrow"
    :with-header="false"
    :size="narrow ? '100%' : `${drawerWidth}px`"
    :style="drawerStyle"
    class="concierge-drawer"
    @opened="scrollToEnd(true)"
    @closed="launcher?.focus()"
  >
    <section class="concierge-panel" aria-label="AI 管家">
      <div v-if="!narrow" class="concierge-resize" role="separator" tabindex="0"
        aria-label="调整 AI 管家宽度" aria-orientation="vertical" :aria-valuemin="minimumDrawerWidth"
        :aria-valuemax="maximumDrawerWidth" :aria-valuenow="Math.round(drawerWidth)"
        @pointerdown="startDrawerResize" @keydown="resizeDrawerByKey" />
      <header class="concierge-heading">
        <div class="concierge-heading__titles">
          <h2>AI 管家</h2>
          <p v-if="selected">{{ title }}</p>
        </div>
        <button type="button" class="concierge-icon" aria-label="会话历史" title="会话历史"
          :aria-pressed="showingHistory" @click="showingHistory = !showingHistory">
          <el-icon><Clock /></el-icon>
        </button>
        <button type="button" class="concierge-icon" aria-label="新对话" title="新对话"
          :disabled="busy || messageLoading" @click="newConversation">
          <el-icon><Plus /></el-icon>
        </button>
        <button type="button" class="concierge-icon" aria-label="关闭管家" title="关闭管家" @click="open = false">
          <el-icon><Close /></el-icon>
        </button>
      </header>

      <div v-if="issue" class="concierge-alert" role="alert">
        {{ issue }}
        <button v-if="!sessionPage" type="button" class="concierge-link" @click="show">重试</button>
      </div>

      <div v-if="showingHistory" class="concierge-history" aria-label="会话历史" :aria-busy="sessionsLoading">
        <el-skeleton v-if="sessionsLoading && !sessions.length" :rows="3" animated />
        <p v-else-if="!sessions.length" class="concierge-muted">还没有会话记录。</p>
        <ul v-else>
          <li v-for="item in sessions" :key="item.id">
            <button type="button" :aria-current="item.id === selected ? 'true' : undefined"
              :disabled="busy || messageLoading" @click="choose(item.id)">
              <span>{{ item.title }}</span><small>{{ item.updateTime }}</small>
            </button>
          </li>
        </ul>
        <button v-if="moreSessions" type="button" class="concierge-link" :disabled="sessionsLoading"
          @click="loadSessions(sessionPage + 1)">更多会话</button>
      </div>

      <template v-else>
        <div ref="logElement" class="concierge-messages" aria-label="对话消息" :aria-busy="messageLoading">
          <el-skeleton v-if="messageLoading && !messages.length" :rows="3" animated />
          <div v-else-if="!messages.length" class="concierge-start">
            <h3>你想查什么？</h3>
            <button v-for="text in choices" :key="text" type="button" :disabled="busy" @click="send(text)">{{ text }}</button>
          </div>
          <button v-if="moreMessages" type="button" class="concierge-link concierge-earlier"
            :disabled="messageLoading || busy" @click="loadOlder">加载更早消息</button>
          <article v-for="turn in messages" :key="turn.requestId" class="concierge-turn">
            <div class="concierge-question-row">
              <p class="concierge-question">{{ turn.content }}</p>
              <div class="concierge-message-actions">
                <button type="button" class="concierge-copy"
                  :aria-label="copiedKey === `${turn.requestId}:question` ? '问题已复制' : '复制问题'"
                  @click="copyMessage(turn.content, `${turn.requestId}:question`)">
                  <el-icon><Check v-if="copiedKey === `${turn.requestId}:question`" /><CopyDocument v-else /></el-icon>
                </button>
              </div>
            </div>
            <div class="concierge-answer">
              <MarkdownView v-if="turn.answer" :content="turn.answer" :streaming="turn.state === 'PENDING'" />
              <div v-if="turn.answer" class="concierge-message-actions">
                <button type="button" class="concierge-copy"
                  :aria-label="copiedKey === `${turn.requestId}:answer` ? '回复已复制' : '复制回复'"
                  @click="copyMessage(turn.answer, `${turn.requestId}:answer`)">
                  <el-icon><Check v-if="copiedKey === `${turn.requestId}:answer`" /><CopyDocument v-else /></el-icon>
                </button>
              </div>
              <!-- 等待首字：按本次提问轮换思考文案，说明当前在理解、查询还是整理 -->
              <ThinkingHint
                v-if="turn.state === 'PENDING' && !turn.answer && busy"
                :question="turn.content"
                preset="concierge"
              />
              <p v-else-if="turn.state === 'PENDING' && !turn.answer" class="concierge-muted" role="status">
                这轮回复尚未完成
              </p>
              <p v-if="turn.error" class="concierge-alert" role="alert">{{ turn.error }}</p>
              <button v-if="turn.state !== 'COMPLETE' && !busy" type="button" class="concierge-link" @click="run(turn)">
                重试这条消息
              </button>
              <button v-if="turn.link" type="button" class="concierge-link" @click="navigate(turn.link.path)">
                {{ turn.link.label }}
              </button>
              <el-tooltip v-if="turn.citations?.length" placement="top" :show-after="150"
                :content="citationTitles(turn.citations)">
                <p class="concierge-source">引用知识库：{{ citationTitles(turn.citations) }}</p>
              </el-tooltip>
              <div v-for="table in turn.tables" :key="table.blockId" class="concierge-results">
                <div class="concierge-results__heading">
                  <strong>{{ table.title }}</strong>
                  <span>{{ table.total }} 条</span>
                </div>
                <div v-if="table.rows.length" class="concierge-table-scroll" tabindex="0" aria-label="查询结果表格">
                  <table class="concierge-table">
                    <thead><tr><th v-for="col in table.columns" :key="col" scope="col">{{ col }}</th></tr></thead>
                    <tbody>
                      <tr v-for="(entry, index) in visibleRows(table)" :key="index">
                        <td v-for="(cell, column) in entry.cells" :key="column">
                          <button v-if="column === 0 && entry.path" type="button" class="concierge-link"
                            @click="navigate(entry.path)">{{ cell }}</button>
                          <template v-else>{{ cell }}</template>
                        </td>
                      </tr>
                    </tbody>
                  </table>
                </div>
                <p v-else-if="table.loading" class="concierge-muted">正在查询…</p>
                <p v-else class="concierge-muted">暂无符合条件的记录。</p>
                <div v-if="table.rows.length > tablePreviewSize" class="concierge-results__more">
                  <button type="button" class="concierge-link" @click="toggleRows(table)">
                    {{ table.expanded ? '收起明细' : `展开全部 ${table.rows.length} 行` }}
                  </button>
                </div>
                <div v-if="table.page > 1 || table.hasMore" class="concierge-results__pages">
                  <button type="button" class="concierge-link" :disabled="table.loading || table.page <= 1 || !turn.id"
                    @click="loadTable(turn, table.blockId, table.page - 1)">上一页</button>
                  <span>第 {{ table.page }} 页</span>
                  <button type="button" class="concierge-link" :disabled="table.loading || !table.hasMore || !turn.id"
                    @click="loadTable(turn, table.blockId, table.page + 1)">下一页</button>
                </div>
                <p v-if="table.error" class="concierge-alert" role="alert">{{ table.error }}</p>
              </div>
              <div v-if="turn.hasTable && !turn.tables?.length" class="concierge-history-tables">
                <!-- 历史消息只传块 ID，用户需要时再按当前权限恢复对应表格。 -->
                <button v-for="(blockId, index) in (turn.tableBlocks?.length ? turn.tableBlocks : ['block-1'])"
                  :key="blockId" type="button" class="concierge-link" @click="loadTable(turn, blockId, 1)">
                  重新查询{{ turn.tableBlocks?.length > 1 ? `第 ${index + 1} 个结果` : '' }}
                </button>
              </div>
              <p v-if="turn.operationError" class="concierge-alert" role="alert">{{ turn.operationError }}</p>
              <button v-if="turn.operationId && !turn.operation" type="button" class="concierge-link"
                :disabled="busy || turn.operationLoading" @click="loadOperation(turn)">
                {{ turn.operationLoading ? '正在读取…' : '查看办理记录' }}
              </button>
              <div v-if="turn.operation" class="concierge-results concierge-operation">
                <template v-if="turn.operation.state === 'AWAIT_TARGET'">
                  <ul v-if="turn.operation.candidates.length" class="concierge-targets">
                    <li v-for="target in turn.operation.candidates" :key="target.id">
                      <span>{{ target.label }}</span>
                      <button type="button" class="concierge-link" :disabled="busy || turn.operationLoading"
                        @click="run(turn, { form: { targetId: target.id } })">
                        {{ ['APPROVE_WORKER', 'CONFIRM_COMPLETION', 'ACCEPT_ASSIGNMENT', 'MARK_ARRIVAL'].includes(turn.operation.action)
                          ? '选定并办理' : '选定并预览' }}
                      </button>
                    </li>
                  </ul>
                  <p v-else class="concierge-muted">当前没有可办理的候选。</p>
                  <div class="concierge-results__pages">
                    <button v-if="turn.operation.page > 1" type="button" class="concierge-link"
                      :disabled="busy || turn.operationLoading"
                      @click="loadOperation(turn, turn.operation.page - 1)">上一页</button>
                    <button v-if="turn.operation.hasMore" type="button" class="concierge-link"
                      :disabled="busy || turn.operationLoading"
                      @click="loadOperation(turn, turn.operation.page + 1)">下一页</button>
                    <button type="button" class="concierge-link" :disabled="busy || turn.operationLoading"
                      @click="loadOperation(turn, turn.operation.page)">刷新候选</button>
                  </div>
                </template>
                <ConciergeOperationCard v-else-if="(turn.operation.preview && turn.operation.state !== 'READY') || turn.operation.batchProgress
                  || turn.operation.state === 'EXPIRED'" :operation="turn.operation" :session-id="selected"
                  :busy="busy" @submit="request => run(turn, request)" @regenerate="send(turn.content)" />
                <template v-if="turn.operation.receipt">
                  <button type="button" class="concierge-link"
                    @click="navigate(turn.operation.receipt.path)">打开业务页面</button>
                  <button v-if="turn.operation.cachePending" type="button" class="concierge-link"
                    :disabled="busy" @click="run(turn)">重试状态同步</button>
                </template>
                <button v-else-if="turn.operation.state === 'READY'" type="button"
                  class="concierge-link" :disabled="busy" @click="run(turn)">
                  恢复办理
                </button>
              </div>
            </div>
          </article>
        </div>
        <footer class="concierge-footer">
          <div class="concierge-context">
            <span v-if="orderId">当前工单</span>
            <button v-if="roleCode === 'OWNER'" type="button" class="concierge-link"
              @click="navigate('/owner/ai-assistant')">打开维修助手</button>
          </div>
          <form class="concierge-composer" @submit.prevent="send()">
            <textarea v-model="draft" aria-label="给 AI 管家发消息" placeholder="问工单、通知或维修知识"
              maxlength="1000" rows="2" @keydown="onComposerKey" />
            <button type="submit" class="concierge-send" aria-label="发送" :disabled="!draft.trim() || busy || messageLoading">
              <el-icon><ArrowUp /></el-icon>
            </button>
          </form>
        </footer>
      </template>
    </section>
  </el-drawer>
</template>

<style scoped>
.concierge-launch {
  --concierge-launch-gap: 20px;
  position: fixed;
  z-index: v-bind(launcherZIndex);
  inset-inline-end: max(20px, env(safe-area-inset-right));
  inset-block-end: max(var(--concierge-launch-gap), env(safe-area-inset-bottom));
  display: grid;
  place-items: center;
  width: 44px;
  height: 44px;
  padding: 0;
  /* 只保留玩偶轮廓本身，去掉圆形底板与边框。 */
  border: 0;
  border-radius: var(--radius-md);
  background: transparent;
  color: var(--color-ai);
  cursor: grab;
  /* 位置在松手吸附、窗口变化时缓动回去；拖动期间由 .is-dragging 关闭，保证跟手。 */
  transition: color .16s ease, filter .16s ease,
    left .26s cubic-bezier(.22, .61, .36, 1), top .26s cubic-bezier(.22, .61, .36, 1);
  touch-action: none;
  user-select: none;
}

.concierge-launch__icon {
  width: 40px;
  height: 40px;
  /* 按参考图取色：暖白羊毛、近黑羊头、橄榄黄绿草地 */
  --sheep-wool: #f8f2e4;
  --sheep-wool-shade: #e6dac4;
  --sheep-ink: #2b2a2f;
  --sheep-ink-light: #3a3940;
  --sheep-nose: #8b857b;
  --sheep-eye: #fffdf8;
  --sheep-grass: #b3b159;
  --sheep-grass-deep: #9c9a48;
  --sheep-blade: #7e7c36;
}
.concierge-launch__icon .doll__wool circle { fill: var(--sheep-wool); }
.concierge-launch__icon .doll__wool-shade circle { fill: var(--sheep-wool-shade); }
.concierge-launch__icon .doll__legs rect { fill: var(--sheep-ink); }
.concierge-launch__icon .doll__head-body { fill: var(--sheep-ink); }
.concierge-launch__icon .doll__head-light { fill: var(--sheep-ink-light); }
.concierge-launch__icon .doll__ear { fill: var(--sheep-ink); }
.concierge-launch__icon .doll__eyes circle { fill: var(--sheep-eye); }
/* 黑色羊脸上用浅灰细线勾出鼻梁与小嘴 */
.concierge-launch__icon .doll__nose {
  fill: none;
  stroke: var(--sheep-nose);
  stroke-width: .5;
  stroke-linecap: round;
}
.concierge-launch__icon .doll__meadow { fill: var(--sheep-grass); }
.concierge-launch__icon .doll__meadow-deep { fill: var(--sheep-grass-deep); }
.concierge-launch__icon .doll__blade {
  fill: none;
  stroke: var(--sheep-blade);
  stroke-width: .8;
  stroke-linecap: round;
}
/* 睡觉的 Z 默认隐藏，由动画在睡觉阶段淡入 */
.concierge-launch__icon .doll__zzz {
  fill: none;
  stroke: var(--p-info);
  stroke-width: .9;
  stroke-linecap: round;
  stroke-linejoin: round;
  opacity: 0;
}

/* 9 秒一轮：低头吃草、抬腿奔跑、趴着睡觉 */
.concierge-launch__icon .doll__sheep {
  animation: sheep-body 9s ease-in-out infinite;
}
/* 头部绕脖子点转动，低头吃草时凑向草地 */
.concierge-launch__icon .doll__head {
  transform-origin: 15.8px 9.8px;
  animation: sheep-head 9s ease-in-out infinite;
}
.concierge-launch__icon .doll__eyes {
  transform-box: fill-box;
  transform-origin: center;
  animation: sheep-eyes 9s ease-in-out infinite;
}
.concierge-launch__icon .doll__legs {
  animation-duration: 9s;
  animation-timing-function: ease-in-out;
  animation-iteration-count: infinite;
}
.concierge-launch__icon .doll__legs--front { transform-origin: 7.3px 17.4px; animation-name: sheep-legs-front; }
.concierge-launch__icon .doll__legs--back { transform-origin: 14.1px 17.4px; animation-name: sheep-legs-back; }
.concierge-launch__icon .doll__zzz {
  transform-box: fill-box;
  transform-origin: center;
  animation: sheep-zzz 9s ease-in-out infinite;
}

@keyframes sheep-body {
  0%, 33% { transform: translateY(.8px); }
  36% { transform: translateY(-2.4px); }
  40% { transform: translateY(.2px); }
  44% { transform: translateY(-2.4px); }
  48% { transform: translateY(.2px); }
  52% { transform: translateY(-2.4px); }
  56% { transform: translateY(.2px); }
  60% { transform: translateY(-2.4px); }
  66% { transform: translateY(.2px); }
  72%, 96% { transform: translateY(1.5px); }
  100% { transform: translateY(.8px); }
}

/* 低头吃草时头部向草地转动并小幅度咀嚼，睡觉时头略下垂 */
@keyframes sheep-head {
  0% { transform: rotate(0deg); }
  6% { transform: rotate(42deg); }
  13% { transform: rotate(34deg); }
  20% { transform: rotate(42deg); }
  27% { transform: rotate(34deg); }
  33% { transform: rotate(0deg); }
  40%, 60% { transform: rotate(-4deg); }
  67% { transform: rotate(0deg); }
  74%, 96% { transform: rotate(10deg); }
  100% { transform: rotate(0deg); }
}

@keyframes sheep-eyes {
  0%, 70% { transform: scaleY(1); }
  74%, 96% { transform: scaleY(.1); }
  100% { transform: scaleY(1); }
}

@keyframes sheep-legs-front {
  0%, 34% { transform: rotate(0deg); }
  38% { transform: rotate(18deg); }
  44% { transform: rotate(-18deg); }
  50% { transform: rotate(18deg); }
  56% { transform: rotate(-18deg); }
  62% { transform: rotate(18deg); }
  66%, 100% { transform: rotate(0deg); }
}

@keyframes sheep-legs-back {
  0%, 34% { transform: rotate(0deg); }
  38% { transform: rotate(-18deg); }
  44% { transform: rotate(18deg); }
  50% { transform: rotate(-18deg); }
  56% { transform: rotate(18deg); }
  62% { transform: rotate(-18deg); }
  66%, 100% { transform: rotate(0deg); }
}

@keyframes sheep-zzz {
  0%, 68% { opacity: 0; transform: translate(-1px, 3px); }
  74% { opacity: 1; transform: translate(0, 0); }
  88% { opacity: 1; transform: translate(1px, -3px); }
  96% { opacity: 0; transform: translate(1px, -5px); }
  100% { opacity: 0; transform: translate(-1px, 3px); }
}

/* 拖动调整位置时暂停羊的动作，避免手势期间画面跳动。 */
.concierge-launch.is-dragging {
  cursor: grabbing;
  /* 拖动中关掉位置过渡，图标像素级跟随指针。 */
  transition: color .16s ease, filter .16s ease;
}
.concierge-launch.is-dragging .concierge-launch__icon * { animation-play-state: paused; }

/* 悬停做轻微明暗变化作为反馈，不打断小羊的动作。 */
.concierge-launch:hover { filter: brightness(.94); }
.concierge-send:hover:not(:disabled) { background: var(--color-ai-hover); }

:global(.concierge-drawer.el-drawer) {
  height: var(--concierge-height, 100%);
  top: var(--concierge-top, 0px);
  max-height: none;
}

:global(.concierge-drawer .el-drawer__body) { padding: 0; overflow: hidden; }

.concierge-panel { position: relative; display: flex; flex-direction: column; height: 100%; color: var(--color-text-1); container-type: inline-size; }
.concierge-resize {
  position: absolute;
  z-index: 2;
  inset-block: 0;
  inset-inline-start: 0;
  display: grid;
  place-items: center;
  width: 12px;
  cursor: ew-resize;
  touch-action: none;
  user-select: none;
}
.concierge-resize::before {
  content: '';
  width: 3px;
  height: 32px;
  border-radius: var(--radius-full);
  background: var(--color-text-2);
  opacity: .45;
}
.concierge-resize:hover::before, .concierge-resize:focus-visible::before { opacity: 1; }
.concierge-resize:focus-visible { outline: 2px solid var(--color-ai); outline-offset: -2px; }
.concierge-heading { display: flex; align-items: center; gap: 5px; padding: 16px; border-bottom: 1px solid var(--color-border); }
.concierge-heading__titles { flex: 1; min-width: 0; }
.concierge-heading h2 { margin: 0; font-size: 1rem; font-weight: 650; }
.concierge-heading p { overflow: hidden; margin: 4px 0 0; color: var(--color-text-2); font-size: .8125rem; text-overflow: ellipsis; white-space: nowrap; }
.concierge-icon { display: grid; place-items: center; min-width: 38px; min-height: 38px; border: 0; border-radius: var(--radius-md); background: transparent; color: var(--color-text-2); font-size: 1.125rem; cursor: pointer; }
.concierge-icon:hover:not(:disabled), .concierge-icon[aria-pressed="true"] { background: var(--color-bg-hover); color: var(--color-text-1); }
.concierge-messages, .concierge-history { flex: 1; min-height: 0; overflow-y: auto; overscroll-behavior: contain; padding: 16px; }
.concierge-start { display: grid; justify-items: start; gap: 8px; padding: 18px 0; }
.concierge-start h3 { margin: 0 0 4px; font-size: 1.0625rem; font-weight: 600; }
.concierge-start button { padding: 8px 11px; min-height: 36px; border: 1px solid var(--color-border); border-radius: var(--radius-md); background: var(--color-bg-card); color: var(--color-text-1); font: inherit; cursor: pointer; text-align: start; }
.concierge-start button:hover:not(:disabled) { background: var(--color-bg-hover); }
.concierge-history ul { list-style: none; padding: 0; margin: 0 0 10px; }
.concierge-history li + li { border-top: 1px solid var(--color-border); }
.concierge-history li button { display: flex; flex-wrap: wrap; gap: 4px 12px; width: 100%; justify-content: space-between; padding: 11px 8px; border: 0; background: transparent; text-align: start; color: var(--color-text-1); cursor: pointer; }
.concierge-history li button:hover, .concierge-history li button[aria-current="true"] { background: var(--color-bg-hover); }
.concierge-history small, .concierge-muted { color: var(--color-text-2); }
.concierge-muted { margin: 6px 0; font-size: .875rem; }
.concierge-turn { display: grid; gap: 9px; margin: 0 0 18px; }
.concierge-question-row { justify-self: end; display: grid; justify-items: end; gap: 4px; max-width: 86%; }
.concierge-question { max-width: 100%; margin: 0; padding: 8px 11px; border-radius: var(--radius-lg); background: var(--color-ai-soft); white-space: pre-wrap; overflow-wrap: anywhere; }
.concierge-message-actions { display: flex; align-items: center; min-height: 28px; }
.concierge-copy { display: inline-grid; place-items: center; width: 28px; height: 28px; padding: 0; border: 0; border-radius: var(--radius-sm); background: transparent; color: var(--color-text-2); font: inherit; cursor: pointer; }
.concierge-copy:hover:not(:disabled) { background: var(--color-bg-hover); color: var(--color-text-1); }
.concierge-answer { min-width: 0; overflow-wrap: anywhere; }
.concierge-targets { list-style: none; margin: 0; padding: 0; }
.concierge-targets li { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 0.5rem; padding: 0.5rem 0; }
/* 引用超过抽屉宽度三分之二时省略，完整引用由悬停浮窗展示 */
.concierge-source {
  margin: 6px 0;
  max-width: 66.67%;
  max-width: min(66.67cqw, 100%);
  overflow: hidden;
  color: var(--color-text-2);
  font-size: .8125rem;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.concierge-alert { margin: 0; padding: 7px 12px; background: var(--color-danger-soft); color: var(--color-danger-strong); font-size: .875rem; }
.concierge-link { min-height: 28px; padding: 0 1px; border: 0; background: transparent; color: var(--color-link); text-align: start; font: inherit; cursor: pointer; }
.concierge-link:hover:not(:disabled) { text-decoration: underline; text-underline-offset: 3px; }
.concierge-earlier { margin: 0 0 14px; }
.concierge-results { margin-top: 8px; border: 1px solid var(--color-border); border-radius: var(--radius-md); overflow: hidden; }
.concierge-results__heading, .concierge-results__pages { display: flex; align-items: center; gap: 8px; justify-content: space-between; padding: 8px 10px; background: var(--color-bg-sunken); font-size: .8125rem; }
.concierge-results__more { padding: 4px 10px 7px; background: var(--color-bg-sunken); }
.concierge-history-tables { display: flex; flex-wrap: wrap; gap: 10px; }
.concierge-results__heading > span { flex: none; white-space: nowrap; }
.concierge-results > .concierge-muted { padding-inline: 10px; }
.concierge-table-scroll { overflow-x: auto; }
.concierge-table { width: 100%; border-collapse: collapse; font-size: .8125rem; font-variant-numeric: tabular-nums; }
.concierge-table th, .concierge-table td { padding: 6px 8px; border-top: 1px solid var(--color-border); text-align: start; vertical-align: top; }
.concierge-table th { color: var(--color-text-2); font-weight: 550; white-space: nowrap; }
.concierge-table td:first-child { white-space: nowrap; }
.concierge-footer { padding: 8px 16px max(12px, env(safe-area-inset-bottom)); border-top: 1px solid var(--color-border); }
.concierge-context { display: flex; justify-content: space-between; align-items: center; color: var(--color-text-2); font-size: .8125rem; }
.concierge-context .concierge-link { margin-inline-start: auto; }
.concierge-composer { display: flex; align-items: center; gap: 7px; border: 1px solid var(--color-border); border-radius: var(--radius-lg); padding: 6px; }
.concierge-composer:focus-within { border-color: var(--color-ai); }
.concierge-composer textarea { flex: 1; min-width: 0; min-height: 42px; resize: none; border: 0; padding: 5px; outline: none; background: transparent; color: var(--color-text-1); font: inherit; }
.concierge-composer textarea::placeholder { color: var(--color-text-2); }
.concierge-send { display: grid; place-items: center; flex: 0 0 36px; height: 36px; border: 0; border-radius: var(--radius-md); background: var(--color-ai); color: var(--color-on-primary); cursor: pointer; }
.concierge-panel button:disabled { opacity: .55; cursor: default; }
.concierge-panel button:focus-visible, .concierge-launch:focus-visible, .concierge-table-scroll:focus-visible { outline: 2px solid var(--color-ai); outline-offset: 2px; }

@media (max-width: 640px) {
  /* 手机端进一步缩小透明轮廓的点击区域与图标。 */
  .concierge-launch {
    --concierge-launch-gap: 12px;
    inset-inline-end: max(12px, env(safe-area-inset-right));
    width: 40px;
    height: 40px;
  }
  .concierge-launch__icon { width: 32px; height: 32px; }
  .concierge-heading, .concierge-messages, .concierge-history { padding-inline: 12px; }
  .concierge-heading { padding-top: max(12px, env(safe-area-inset-top)); padding-bottom: 9px; }
  .concierge-footer { padding-inline: 12px; }
}

/* 尊重系统的减少动态效果设置，关闭小羊的全部动作。 */
@media (prefers-reduced-motion: reduce) {
  .concierge-launch__icon .doll__sheep,
  .concierge-launch__icon .doll__head,
  .concierge-launch__icon .doll__eyes,
  .concierge-launch__icon .doll__legs,
  .concierge-launch__icon .doll__zzz {
    animation: none;
  }
  /* 减少动态效果时位置直接落位，不做回弹滑动。 */
  .concierge-launch {
    transition: color .16s ease, filter .16s ease;
  }
}
</style>
