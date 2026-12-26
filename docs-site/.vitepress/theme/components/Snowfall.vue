<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'

const STORAGE_KEY = 'hulicode-docs-snowfall'
const enabled = ref(true)
const canvasRef = ref<HTMLCanvasElement | null>(null)

interface Flake {
  x: number
  y: number
  r: number
  speed: number
  phase: number
  swayAmp: number
  swayFreq: number
  opacity: number
}

let flakes: Flake[] = []
let rafId = 0
let lastTime = 0
let width = 0
let height = 0
let dark = false
let observer: MutationObserver | null = null

function flakeCount() {
  const base = Math.round(width / 14)
  return width < 640 ? Math.min(55, Math.max(28, base)) : Math.min(110, Math.max(50, base))
}

function makeFlake(randomY: boolean): Flake {
  const r = 0.8 + Math.random() * 2.4
  return {
    x: Math.random() * width,
    y: randomY ? Math.random() * height : -6,
    r,
    speed: 18 + r * 14 + Math.random() * 18,
    phase: Math.random() * Math.PI * 2,
    swayAmp: 10 + Math.random() * 26,
    swayFreq: 0.4 + Math.random() * 0.9,
    opacity: 0.35 + Math.random() * 0.55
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
    if (f.y > height + 8) flakes[i] = makeFlake(false)
    if (x < -10) f.x = width + 8
    if (x > width + 10) f.x = -8
    ctx.beginPath()
    ctx.arc(x, f.y, f.r, 0, Math.PI * 2)
    ctx.fillStyle = dark
      ? `rgba(255, 255, 255, ${f.opacity})`
      : `rgba(148, 184, 220, ${f.opacity * 0.75})`
    ctx.shadowColor = dark ? 'rgba(255,255,255,0.55)' : 'rgba(120,165,210,0.35)'
    ctx.shadowBlur = f.r * 2.2
    ctx.fill()
  }
  ctx.shadowBlur = 0
  rafId = requestAnimationFrame(frame)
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
  dark = document.documentElement.classList.contains('dark')
  observer = new MutationObserver(() => {
    dark = document.documentElement.classList.contains('dark')
  })
  observer.observe(document.documentElement, { attributes: true, attributeFilter: ['class'] })
  window.addEventListener('resize', resize)
  document.addEventListener('visibilitychange', onVisibility)
  resize()
  if (enabled.value) start()
})

onBeforeUnmount(() => {
  stop()
  observer?.disconnect()
  window.removeEventListener('resize', resize)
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
    :aria-label="enabled ? '关闭雪花特效' : '开启雪花特效'"
    :title="enabled ? '关闭雪花特效' : '开启雪花特效'"
    @click="toggle"
  >
    <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round">
      <path d="M12 2v20M4 6l16 12M20 6L4 18M12 2l-2.5 2.5M12 2l2.5 2.5M12 22l-2.5-2.5M12 22l2.5-2.5" />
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
