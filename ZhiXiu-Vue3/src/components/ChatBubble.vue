<script setup>
import { computed } from 'vue'
import MarkdownView from './MarkdownView.vue'
import ThinkingHint from './ThinkingHint.vue'
import { formatTime } from '@/utils/format'

// 对话气泡：USER 靠右纯文本，AI 靠左走 MarkdownView（AI 回答必须经 MarkdownView 渲染防 XSS）
const props = defineProps({
  /** USER 用户提问；AI 智能助手回答 */
  sender: { type: String, default: 'AI' },
  content: { type: String, default: '' },
  /** AI 正在生成：无内容时显示打字动画，有内容时尾部显示光标 */
  loading: { type: Boolean, default: false },
  /** 时间，展示为 HH:mm */
  time: { type: [String, Number, Date], default: '' },
  /** 用户显示名；不传则用「我」 */
  name: { type: String, default: '' },
  /** 等待首字时轮换的思考文案；为空时退回三点打字动画 */
  pendingPhrases: { type: Array, default: () => [] }
})

const isUser = computed(() => props.sender === 'USER')
const who = computed(() => (isUser.value ? props.name || '我' : '智能助手'))
const timeText = computed(() => (props.time ? formatTime(props.time, '') : ''))
</script>

<template>
  <div class="chat-bubble" :class="isUser ? 'is-user' : 'is-ai'">
    <!-- 不再展示头像与角色名，仅保留给读屏的角色说明 -->
    <span class="sr-only">{{ who }}</span>

    <div class="chat-bubble__body">
      <!-- AI：Markdown 渲染 -->
      <MarkdownView v-if="!isUser && props.content" :content="props.content" :streaming="props.loading" />

      <!-- 用户：纯文本，保留换行 -->
      <p v-else-if="isUser && props.content" class="chat-bubble__plain">{{ props.content }}</p>

      <!-- 等待首字：有文案时展示分阶段思考提示 -->
      <ThinkingHint v-else-if="props.loading && props.pendingPhrases.length" :phrases="props.pendingPhrases" />

      <!-- 等待首字：无文案时退回打字动画 -->
      <span v-else-if="props.loading" class="chat-bubble__typing" role="status" aria-label="正在生成回答">
        <i />
        <i />
        <i />
      </span>
    </div>

    <!-- 引用来源 / 复制按钮等附加内容由页面通过默认插槽注入，时间由插槽传出与按钮同行 -->
    <slot :time="timeText" />
  </div>
</template>

<style scoped>
.chat-bubble {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: var(--space-1);
  min-width: 0;
}

/* 用户消息整体靠右，AI 消息靠左；去掉头像后各消息文字区顶部自然对齐 */
.chat-bubble.is-user {
  align-items: flex-end;
}

.chat-bubble__body {
  max-width: 78%;
  padding: var(--space-3) var(--space-4);
  /* 四个角统一弧度，不再为某个角单独做突出的小圆角 */
  border-radius: var(--radius-lg);
  font-size: var(--fs-body);
}

.is-ai .chat-bubble__body {
  background: var(--color-bg-card);
}

.is-user .chat-bubble__body {
  background: var(--color-primary-soft);
  color: var(--color-text-1);
}

@media (max-width: 768px) {
  .chat-bubble__body {
    max-width: calc(100% - 24px);
  }
}

.chat-bubble__plain {
  margin: 0;
  white-space: pre-wrap;
  word-break: break-word;
  line-height: var(--lh-base);
}

/* 打字动画：三点依次起落，降低动态偏好下静默 */
.chat-bubble__typing {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 20px;
}

.chat-bubble__typing i {
  width: 6px;
  height: 6px;
  border-radius: var(--radius-full);
  background: var(--color-ai-strong);
  opacity: 0.4;
  animation: bubble-typing 1.2s var(--ease-in-out) infinite;
}

.chat-bubble__typing i:nth-child(2) {
  animation-delay: 0.15s;
}

.chat-bubble__typing i:nth-child(3) {
  animation-delay: 0.3s;
}

@keyframes bubble-typing {
  0%,
  60%,
  100% {
    opacity: 0.35;
    transform: translateY(0);
  }
  30% {
    opacity: 1;
    transform: translateY(-3px);
  }
}

@media (prefers-reduced-motion: reduce) {
  .chat-bubble__typing i {
    animation: none;
    opacity: 0.6;
  }
}
</style>
