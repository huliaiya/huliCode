<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'

const STORAGE_KEY = 'hulicode-docs-snowfall'
const enabled = ref(true)
const isEnglish = ref(false)
const toggleLabel = ref('关闭雪花特效')
function refreshToggleLabel() {
  isEnglish.value = document.documentElement.lang?.toLowerCase().startsWith('en') ?? false
  toggleLabel.value = isEnglish.value
    ? (enabled.value ? 'Turn off snowfall effect' : 'Turn on snowfall effect')
    : (enabled.value ? '关闭雪花特效' : '开启雪花特效')
}
const canvasRef = ref<HTMLCanvasElement | null>(null)

interface Flake {
  x: number
  y: number
  size: number
  speed: number
  phase: number
  swayAmp: number
  swayFreq: number
  opacity: number
  angle: number
  spin: number
}

// Lucide Icons "snowflake"（ISC License，https://lucide.dev/icons/snowflake）
// 24x24 线性路径：横/竖主干 + 四向分支，简洁线性描边。
const SNOWFLAKE_PATH =
  'M2 12h20M12 2v20M20 16l-4-4 4-4M4 8l4 4-4 4M16 4l-4 4-4-4M8 20l4-4 4 4'
let snowflakePath: Path2D | null = null
function getSnowflakePath(): Path2D {
  if (!snowflakePath) snowflakePath = new Path2D(SNOWFLAKE_PATH)
  return snowflakePath
}

let flakes: Flake[] = []
let rafId = 0
let lastTime = 0
let width = 0
let height = 0
let dark = false
let observer: MutationObserver | null = null

function flakeCount() {
  const base = Math.round(width / 22)
  let count = width < 640 ? Math.min(36, Math.max(18, base)) : Math.min(72, Math.max(34, base))
  // 省流量/低核设备减半雪花数，降低每帧描边开销。
  const nav = navigator as Navigator & { connection?: { saveData?: boolean } }
  if (nav.connection?.saveData || (navigator.hardwareConcurrency || 8) <= 4) {
    count = Math.max(10, Math.round(count / 2))
  }
  return count
}

function makeFlake(randomY: boolean): Flake {
  const size = 7 + Math.random() * 13
  return {
    x: Math.random() * width,
    y: randomY ? Math.random() * height : -24,
    size,
    speed: 16 + size * 1.6 + Math.random() * 16,
    phase: Math.random() * Math.PI * 2,
    swayAmp: 10 + Math.random() * 26,
    swayFreq: 0.4 + Math.random() * 0.9,
    opacity: 0.3 + Math.random() * 0.5,
    angle: Math.random() * Math.PI * 2,
    spin: (Math.random() - 0.5) * 0.7
  }
}

function resize() {
  const canvas = canvasRef.value
  if (!canvas) return
  width = window.innerWidth
  height = window.innerHeight
  const dpr = Math.min(window.devicePixelRatio || 1, 1.5)
  canvas.width = Math.round(width * dpr)
  canvas.height = Math.round(height * dpr)
  canvas.style.width = `${width}px`
  canvas.style.height = `${height}px`
  const ctx = canvas.getContext('2d')
  ctx?.setTransform(dpr, 0, 0, dpr, 0, 0)
  const target = flakeCount()
  if (flakes.length < target) {
    while (flakes.length < target) flakes.push(makeFlake(true))
  } else if (flakes.length > target) {
    flakes.length = target
  }
}

function frame(time: number) {
  if (!enabled.value || document.hidden) return
  const canvas = canvasRef.value
  const ctx = canvas?.getContext('2d')
  if (!canvas || !ctx) return
  const dt = Math.min((time - lastTime) / 1000 || 0.016, 0.05)
  lastTime = time
  ctx.clearRect(0, 0, width, height)
  const t = time / 1000
  const wind = Math.sin(t * 0.18) * 8
  for (let i = 0; i < flakes.length; i++) {
    const f = flakes[i]
    f.y += f.speed * dt
    f.phase += f.swayFreq * dt
    const x = f.x + Math.sin(f.phase) * f.swayAmp * 0.35 + wind * dt * 4
    if (f.y > height + 24) flakes[i] = makeFlake(false)
    if (x < -24) f.x = width + 20
    if (x > width + 24) f.x = -20
    f.angle += f.spin * dt
    const scale = f.size / 24
    ctx.save()
    ctx.translate(x, f.y)
    ctx.rotate(f.angle)
    ctx.scale(scale, scale)
    ctx.translate(-12, -12)
    ctx.strokeStyle = dark
      ? `rgba(255, 255, 255, ${f.opacity})`
      : `rgba(125, 170, 215, ${f.opacity * 0.8})`
    ctx.lineWidth = 1.7
    ctx.lineCap = 'round'
    ctx.lineJoin = 'round'
    ctx.stroke(getSnowflakePath())
    ctx.restore()
  }
  rafId = requestAnimationFrame(frame)
}

let resizeTimer = 0
function onResize() {
  // resize 防抖：拖窗口时不每帧重建画布与雪花数组。
  window.clearTimeout(resizeTimer)
  resizeTimer = window.setTimeout(resize, 150)
}

function start() {
  cancelAnimationFrame(rafId)
  lastTime = performance.now()
  rafId = requestAnimationFrame(frame)
}

function stop() {
  cancelAnimationFrame(rafId)
  const ctx = canvasRef.value?.getContext('2d')
  ctx?.clearRect(0, 0, width, height)
}

function onVisibility() {
  if (document.hidden) stop()
  else if (enabled.value) start()
}

function toggle() {
  enabled.value = !enabled.value
  try {
    localStorage.setItem(STORAGE_KEY, enabled.value ? 'on' : 'off')
  } catch { /* ignore */ }
}

watch(enabled, (on) => {
  refreshToggleLabel()
  if (on) {
    resize()
    start()
  } else {
    stop()
  }
})

onMounted(() => {
  let stored: string | null = null
  try {
    stored = localStorage.getItem(STORAGE_KEY)
  } catch { /* ignore */ }
  if (stored === 'off') enabled.value = false
  else if (stored !== 'on' && window.matchMedia('(prefers-reduced-motion: reduce)').matches) {
    enabled.value = false
  }
  refreshToggleLabel()
  dark = document.documentElement.classList.contains('dark')
  observer = new MutationObserver(() => {
    dark = document.documentElement.classList.contains('dark')
  })
  observer.observe(document.documentElement, { attributes: true, attributeFilter: ['class'] })
  window.addEventListener('resize', onResize)
  document.addEventListener('visibilitychange', onVisibility)
  resize()
  if (enabled.value) start()
})

onBeforeUnmount(() => {
  stop()
  observer?.disconnect()
  window.removeEventListener('resize', onResize)
  window.clearTimeout(resizeTimer)
  document.removeEventListener('visibilitychange', onVisibility)
})
</script>

<template>
  <canvas v-show="enabled" ref="canvasRef" class="snowfall-canvas" aria-hidden="true" />
  <button
    type="button"
    class="snowfall-toggle"
    :class="{ 'is-off': !enabled }"
    :aria-pressed="enabled"
    :aria-label="toggleLabel"
    :title="toggleLabel"
    @click="toggle"
  >
    <!-- Lucide Icons snowflake -->
    <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
      <path d="M2 12h20M12 2v20M20 16l-4-4 4-4M4 8l4 4-4 4M16 4l-4 4-4-4M8 20l4-4 4 4" />
    </svg>
  </button>
</template>

<style scoped>
.snowfall-canvas {
  position: fixed;
  inset: 0;
  z-index: 20;
  pointer-events: none;
}
.snowfall-toggle {
  position: fixed;
  right: 18px;
  bottom: 18px;
  z-index: 40;
  display: flex;
  align-items: center;
  justify-content: center;
  width: 38px;
  height: 38px;
  border-radius: 50%;
  border: 1px solid var(--vp-c-divider);
  background: var(--vp-c-bg-soft);
  color: var(--vp-c-text-2);
  cursor: pointer;
  opacity: 0.85;
  transition: opacity 0.2s, color 0.2s, transform 0.2s;
}
.snowfall-toggle:hover {
  opacity: 1;
  color: var(--vp-c-brand-1);
  transform: translateY(-1px);
}
.snowfall-toggle.is-off {
  opacity: 0.45;
}
</style>
