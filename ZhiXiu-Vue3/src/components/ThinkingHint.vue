<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { buildThinkingPhrases } from '@/utils/thinking'

// 等待首字阶段的分阶段提示：模型还没吐字时轮播「正在做什么」，避免用户以为页面卡住。
const props = defineProps({
  /** 显式指定的文案；为空时按用户提问生成 */
  phrases: { type: Array, default: () => [] },
  /** 用户这次的提问：用于生成与问题相关的描述 */
  question: { type: String, default: '' },
  /** 场景：chat 普通问答、draft 整理草稿、concierge 全局管家 */
  preset: { type: String, default: 'chat' },
  /** 文案轮换间隔，单位毫秒 */
  interval: { type: Number, default: 1600 }
})

// 最终展示的文案：优先用调用方给的，否则按提问生成
const list = computed(() => (props.phrases.length
  ? props.phrases
  : buildThinkingPhrases(props.question, props.preset)))

const index = ref(0)
// 轮播定时器句柄
let timer = null

/** 停掉轮播，组件卸载或文案变化时都要先清理 */
function stop() {
  if (timer) {
    window.clearInterval(timer)
    timer = null
  }
}

/** 从第一句开始按固定间隔推进文案 */
function start() {
  stop()
  index.value = 0
  // 只有一句时不需要轮播，直接常驻展示
  if (list.value.length < 2) return
  timer = window.setInterval(() => {
    // 走到最后一句就停住，等待很久时也不会把文案循环回开头
    if (index.value >= list.value.length - 1) {
      stop()
      return
    }
    index.value += 1
  }, props.interval)
}

// 文案内容变化时重新开始，保证索引不越界
watch(() => list.value.join('|'), start, { immediate: true })

onBeforeUnmount(stop)
</script>

<template>
  <p class="thinking-hint" role="status">
    <span class="thinking-hint__text">{{ list[index] }}</span>
    <span class="thinking-hint__dots" aria-hidden="true">
      <i />
      <i />
      <i />
    </span>
  </p>
</template>

<style scoped>
.thinking-hint {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin: 0;
  font-size: var(--fs-sm);
  line-height: var(--lh-base);
  color: var(--color-text-3);
}

/* 长文案允许换行，不把气泡撑出横向滚动 */
.thinking-hint__text {
  min-width: 0;
  word-break: break-word;
  transition: opacity 0.2s var(--ease-out);
}

.thinking-hint__dots {
  display: inline-flex;
  align-items: center;
  flex: 0 0 auto;
  gap: 3px;
}

.thinking-hint__dots i {
  width: 4px;
  height: 4px;
  border-radius: var(--radius-full);
  background: var(--color-ai-strong);
  opacity: 0.4;
  animation: thinking-dot 1.2s var(--ease-in-out) infinite;
}

.thinking-hint__dots i:nth-child(2) {
  animation-delay: 0.15s;
}

.thinking-hint__dots i:nth-child(3) {
  animation-delay: 0.3s;
}

@keyframes thinking-dot {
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
  .thinking-hint__dots i {
    animation: none;
    opacity: 0.6;
  }

  .thinking-hint__text {
    transition: none;
  }
}
</style>
