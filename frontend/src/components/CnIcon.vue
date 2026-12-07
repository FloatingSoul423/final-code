<script setup lang="ts">
withDefaults(defineProps<{ name: string; size?: number }>(), { size: 17 })

const paths: Record<string, string> = {
  home: 'M3 10.5 12 3l9 7.5M5 9v11h14V9M9 20v-6h6v6',
  search: 'M20 20l-4-4M17 10.5a6.5 6.5 0 1 1-13 0 6.5 6.5 0 0 1 13 0Z',
  trend: 'm3 17 6-6 4 4 8-8m-6 0h6v6',
  building: 'M3 21h18M5 21V8l7-4 7 4v13M9 11h.01m6 0h.01M9 15h.01m6 0h.01M11 21v-3h2v3',
  network: 'M7 12h10M6 10l4-5m4 0 4 5M6 14l4 5m4 0 4-5M7 12a2 2 0 1 1-4 0 2 2 0 0 1 4 0Zm14 0a2 2 0 1 1-4 0 2 2 0 0 1 4 0ZM14 4a2 2 0 1 1-4 0 2 2 0 0 1 4 0Zm0 16a2 2 0 1 1-4 0 2 2 0 0 1 4 0Z',
  user: 'M4 21v-2a5 5 0 0 1 5-5h6a5 5 0 0 1 5 5v2M16 7a4 4 0 1 1-8 0 4 4 0 0 1 8 0Z',
  file: 'M6 3h8l4 4v14H6zM14 3v5h4M9 13h6m-6 4h6',
  plus: 'M12 5v14M5 12h14',
  star: 'm12 3 2.8 5.8 6.4.9-4.6 4.5 1.1 6.4-5.7-3-5.7 3 1.1-6.4L2.8 9.7l6.4-.9z',
  bell: 'M18 8a6 6 0 0 0-12 0c0 7-3 7-3 9h18c0-2-3-2-3-9m-8 12a2 2 0 0 0 4 0',
  settings: 'm10 3-.6 2.5-2 .9L5 5.6 3 9l1.9 1.8v2.4L3 15l2 3.4 2.4-.8 2 .9L10 21h4l.6-2.5 2-.9 2.4.8 2-3.4-1.9-1.8v-2.4L21 9l-2-3.4-2.4.8-2-.9L14 3zM15 12a3 3 0 1 1-6 0 3 3 0 0 1 6 0Z',
  login: 'M13 4h7v16h-7M3 12h12m-4-4 4 4-4 4',
  activity: 'M3 12h4l3-7 4 14 3-7h4',
  list: 'M8 6h12M8 12h12M8 18h12M4 6h.01M4 12h.01M4 18h.01',
  check: 'm5 12 4 4L19 6',
  swap: 'M4 8h16m-4-4 4 4-4 4m4 4H4m4-4-4 4 4 4',
  shield: 'M12 22s7-3 7-10V5l-7-3-7 3v7c0 7 7 10 7 10Zm-3-10 2 2 4-4',
  inbox: 'M3 14l3-9h12l3 9v5H3zm0 0h5l2 3h4l2-3h5',
  download: 'M12 3v12m-4-4 4 4 4-4M4 16v4h16v-4',
  quote: 'M4 13c0-4 2-6 5-7m6 7c0-4 2-6 5-7M4 12h5v6H4zm11 0h5v6h-5z',
  flag: 'M5 21V4m0 1c4-4 6 2 10 0l3-1v10l-3 1c-4 2-6-4-10 0',
  menu: 'M4 6h16M4 12h16M4 18h16',
  close: 'm6 6 12 12M18 6 6 18',
  'chevron-left': 'm15 5-7 7 7 7',
  'chevron-right': 'm9 5 7 7-7 7',
  'chevron-down': 'm6 9 6 6 6-6',
  'arrow-up': 'M12 20V4m-6 6 6-6 6 6',
  'arrow-right': 'M4 12h16m-6-6 6 6-6 6',
  external: 'M14 4h6v6m0-6-9 9M10 5H5v14h14v-5',
  calendar: 'M4 6h16v15H4zm0 5h16M8 3v5m8-5v5',
  spark: 'M12 2l2.5 7.5L22 12l-7.5 2.5L12 22l-2.5-7.5L2 12l7.5-2.5z',
  alert: 'M12 3 2 20h20L12 3zm0 6v5m0 3h.01',
  'book-open': 'M12 6v14M3 4c4-1 7 0 9 2 2-2 5-3 9-2v14c-4-1-7 0-9 2-2-2-5-3-9-2z',
}
</script>

<template>
  <svg
    :width="size"
    :height="size"
    viewBox="0 0 24 24"
    fill="none"
    stroke="currentColor"
    stroke-width="1.5"
    stroke-linecap="round"
    stroke-linejoin="round"
    aria-hidden="true"
    focusable="false"
    class="cn-icon"
  >
    <path :d="paths[name]" />
  </svg>
</template>
