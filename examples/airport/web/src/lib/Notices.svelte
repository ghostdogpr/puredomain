<script lang="ts">
  import { flip } from 'svelte/animate'
  import { prefersReducedMotion } from 'svelte/motion'
  import { fly } from 'svelte/transition'
  import type { Airport } from './airport.svelte'

  let { airport }: { airport: Airport } = $props()
  const duration = prefersReducedMotion.current ? 0 : 420
</script>

<ul aria-live="polite">
  {#each airport.notices as notice (notice.id)}
    <li class={{ 'is-bad': notice.isBad }} in:fly={{ x: 420, duration, opacity: 1 }} out:fly={{ x: 420, duration: duration / 1.5, opacity: 1 }} animate:flip={{ duration }}>
      <button
        onclick={() => {
          if (notice.flight !== null) airport.select(notice.flight)
          airport.dismiss(notice.id)
        }}
      >
        {#if notice.flight !== null}<strong>CRU {notice.flight}</strong>{/if}
        {notice.text}
      </button>
    </li>
  {/each}
</ul>

<style>
  ul {
    position: fixed;
    z-index: 10;
    top: 1rem;
    right: 0;
    left: 1rem;
    display: grid;
    justify-items: end;
    gap: 0.5rem;
    list-style: none;
    pointer-events: none;
  }

  li {
    max-width: 24rem;
    pointer-events: auto;
    color: #1a1405;
    background: #ffc02e;
    box-shadow: 0 12px 32px rgb(0 0 0 / 0.5);
  }

  .is-bad {
    color: #fff5ee;
    background: #c8372b;
  }

  button {
    display: block;
    width: 100%;
    padding: 0.75rem 1.5rem 0.8125rem 1rem;
    font-size: 1.1875rem;
    line-height: 1.25;
    text-align: left;
  }

  strong {
    display: block;
    font: 700 0.8125rem/1.5 var(--data);
  }

  @media (min-width: 1160px) {
    ul {
      top: 5rem;
    }
  }
</style>
