<script lang="ts">
  import type { Airport } from './airport.svelte'
  import { clockWithSeconds } from './clock'
  import { passenger } from './passenger'

  let { airport }: { airport: Airport } = $props()
</script>

<header>
  <h1>
    <img src="/puredomain.svg" alt="" />
    <span>Blackbird Air</span>
  </h1>
  <p class="place">Departures <span>{airport.board?.hub.city ?? 'Lisbon'}</span></p>
  {#if airport.isDown}
    <p class="down" role="status">The tower doesn’t answer. Trying again.</p>
  {/if}
  <p class="passenger"><span>Passenger</span> {passenger}</p>
  <p class="clock">{clockWithSeconds(airport.time)}</p>
</header>

<style>
  header {
    position: relative;
    z-index: 3;
    display: grid;
    grid-template-columns: 1fr auto;
    align-items: center;
    gap: 0.25rem 1rem;
    padding: 1rem 1rem 0.875rem;
  }

  h1 {
    display: flex;
    align-items: center;
    gap: 0.5rem;
    font-size: 1.5rem;
    font-weight: 700;
    line-height: 1;
  }

  img {
    width: 1.75rem;
  }

  .place {
    display: none;
  }

  .passenger {
    grid-row: 2;
    grid-column: 1 / -1;
    color: var(--quiet);
  }

  .passenger span {
    display: none;
  }

  .clock {
    font-size: 1.5rem;
    font-variant-numeric: tabular-nums;
    line-height: 1;
  }

  .down {
    grid-row: 3;
    grid-column: 1 / -1;
    color: var(--amber);
  }

  @media (min-width: 1160px) {
    header {
      display: flex;
      height: 5rem;
      gap: 1.5rem;
      padding: 0 2rem;
      background: linear-gradient(var(--night) 4rem, transparent);
    }

    h1 {
      font-size: 2rem;
    }

    img {
      width: 2.25rem;
    }

    .place {
      display: block;
      padding-left: 1.5rem;
      border-left: 1px solid var(--line);
      font-size: 2rem;
      font-weight: 500;
      line-height: 1.1;
    }

    .place span {
      color: var(--quiet);
    }

    .passenger {
      margin-left: auto;
      color: inherit;
    }

    .passenger span {
      display: inline;
      color: var(--quiet);
      margin-right: 0.25rem;
    }
  }
</style>
