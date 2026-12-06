import { onMounted, onUnmounted } from 'vue'

/**
 * 学术工作台键盘快捷键：
 * - 按 `/` 聚焦当前页主检索框（`[data-search-input]`），输入控件内不拦截；
 * - 按 `Esc` 依次回调当前打开的抽屉/弹窗关闭处理器，并恢复触发焦点。
 */
export function useKeyboardWorkspace(options: {
  onEscape?: () => boolean | void
  onSlash?: () => boolean | void
}) {
  function isEditableTarget(target: EventTarget | null): boolean {
    if (!(target instanceof HTMLElement)) return false
    const tag = target.tagName
    return (
      tag === 'INPUT' ||
      tag === 'TEXTAREA' ||
      tag === 'SELECT' ||
      target.isContentEditable
    )
  }

  function handleKeydown(event: KeyboardEvent) {
    if (event.key === 'Escape') {
      const handled = options.onEscape?.()
      if (handled) {
        event.preventDefault()
      }
      return
    }
    if (
      event.key === '/' &&
      !event.ctrlKey &&
      !event.metaKey &&
      !event.altKey &&
      !isEditableTarget(event.target)
    ) {
      const customHandled = options.onSlash?.()
      if (customHandled) {
        event.preventDefault()
        return
      }
      const primary =
        document.querySelector<HTMLInputElement>('[data-search-input="primary"]') ??
        document.querySelector<HTMLInputElement>('[data-search-input]')
      if (primary) {
        event.preventDefault()
        primary.focus()
        primary.select?.()
      }
    }
  }

  onMounted(() => window.addEventListener('keydown', handleKeydown))
  onUnmounted(() => window.removeEventListener('keydown', handleKeydown))
}
