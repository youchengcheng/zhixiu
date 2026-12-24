/**
 * 将文本写入系统剪贴板。
 *
 * 优先使用异步 Clipboard API；在 HTTP 内网地址、iframe 或权限受限场景中，
 * 自动回退到临时 textarea，保证后台与本地开发环境都能复制。
 */
export async function copyTextToClipboard(value) {
  const text = String(value || '')
  if (!text.trim()) return false

  if (navigator.clipboard?.writeText) {
    try {
      await navigator.clipboard.writeText(text)
      return true
    } catch {
      // 继续尝试兼容方案。
    }
  }

  const textarea = document.createElement('textarea')
  textarea.value = text
  textarea.setAttribute('readonly', '')
  textarea.style.position = 'fixed'
  textarea.style.opacity = '0'
  textarea.style.pointerEvents = 'none'
  document.body.appendChild(textarea)
  try {
    textarea.select()
    return document.execCommand('copy')
  } catch {
    return false
  } finally {
    textarea.remove()
  }
}