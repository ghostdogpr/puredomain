<script lang="ts">
  import { onMount } from 'svelte'
  import { prefersReducedMotion } from 'svelte/motion'
  import type { Airport } from './airport.svelte'
  import { Globe } from './globe'

  let { airport }: { airport: Airport } = $props()
  let canvas: HTMLCanvasElement

  onMount(() => {
    const globe = new Globe(canvas, airport, prefersReducedMotion.current)
    // It isn't drawn while nobody can see it.
    const observer = new IntersectionObserver(entries => (entries.some(entry => entry.isIntersecting) ? globe.run() : globe.stop()))
    observer.observe(canvas)
    return () => {
      observer.disconnect()
      globe.stop()
    }
  })
</script>

<canvas bind:this={canvas} aria-hidden="true"></canvas>

<style>
  canvas {
    display: block;
    width: 100%;
    height: 100%;
  }
</style>
