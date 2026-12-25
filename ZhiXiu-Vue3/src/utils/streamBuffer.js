/**
 * 流式文本按帧合并写入。
 *
 * 模型每秒会推送几十个分片，若每个分片都直接写进响应式状态，
 * 整段 Markdown 会被反复全量解析并重建 DOM，主线程被打满后就是「一顿一顿」。
 * 这里把分片先累积在普通变量里，每帧最多真正写入一次；
 * 完成、中断或读取最终值前调用 flush，切换会话或失败时调用 dispose 丢弃未刷新的内容。
 *
 * @param {(text: string) => void} apply 真正写入响应式状态的回调
 * @returns {{ set: (text: string) => void, flush: () => void, dispose: () => void }}
 */
export function createFrameBuffer(apply) {
  // 尚未写入的最新完整文本；null 表示没有待刷新内容
  let pending = null
  // 当前排队的动画帧句柄，0 表示没有排队
  let frame = 0

  // 排队到下一帧，一帧内多次 set 只会写入最后一份
  const schedule = () => {
    if (frame) return
    frame = requestAnimationFrame(() => {
      frame = 0
      if (pending === null) return
      const text = pending
      pending = null
      apply(text)
    })
  }

  return {
    /** 记录新的完整文本，等下一帧统一写入 */
    set(text) {
      pending = text
      schedule()
    },
    /** 立即写入尚未刷新的内容 */
    flush() {
      if (frame) {
        cancelAnimationFrame(frame)
        frame = 0
      }
      if (pending === null) return
      const text = pending
      pending = null
      apply(text)
    },
    /** 丢弃尚未写入的内容，不触发写入 */
    dispose() {
      if (frame) {
        cancelAnimationFrame(frame)
        frame = 0
      }
      pending = null
    }
  }
}
