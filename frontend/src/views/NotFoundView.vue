<template>
  <section class="missing" aria-labelledby="missing-title">
    <span>404</span>
    <h1 id="missing-title">页面不存在</h1>
    <p>请检查链接地址，或通过检索查找学者和成果。</p>
    <div>
      <RouterLink class="btn primary" to="/">回到首页</RouterLink>
      <RouterLink class="btn" to="/search">检索成果</RouterLink>
    </div>
  </section>
</template>

<style scoped>
.missing { max-width: 480px; margin: clamp(40px, 12vh, 128px) auto; text-align: center; }
.missing span { font: 500 52px/1.2 var(--mono, monospace); color: var(--cn-accent); }
.missing h1 { margin: 16px 0 8px; font-size: 26px; }
.missing p { margin: 0 0 24px; color: var(--cn-ink-muted); }
.missing div { display: flex; justify-content: center; gap: 12px; flex-wrap: wrap; }
.missing .btn { border-radius: 8px; height: 40px; }
</style>
