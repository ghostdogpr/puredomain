<script lang="ts">
  import { onMount } from 'svelte'
  import { Airport } from './lib/airport.svelte'
  import Aircraft from './lib/Aircraft.svelte'
  import Board from './lib/Board.svelte'
  import FlightPanel from './lib/FlightPanel.svelte'
  import Globe from './lib/Globe.svelte'
  import Header from './lib/Header.svelte'
  import Notices from './lib/Notices.svelte'

  const airport = new Airport()
  onMount(() => airport.start())
</script>

<div class="terminal">
  <Header {airport} />
  <main>
    <Board {airport} />
    <div class="desk"><FlightPanel {airport} /></div>
    <div class="stand"><Aircraft {airport} /></div>
    <div class="globe"><Globe {airport} /></div>
  </main>
  <Notices {airport} />
</div>

<style>
  .terminal {
    position: relative;
    min-height: 100dvh;
    overflow: clip;
  }

  main {
    padding: 0 1rem 2rem;
  }

  .desk {
    margin-top: 1.5rem;
  }

  .globe {
    height: 22rem;
    margin: 0.5rem -1rem 0;
  }

  @media (min-width: 1160px) {
    .terminal {
      height: 100dvh;
      min-height: 54rem;
    }

    main {
      padding: 0 2rem;
    }

    .desk {
      position: relative;
      z-index: 2;
      width: 50rem;
      margin-top: 1.25rem;
    }

    .globe {
      position: absolute;
      inset: 0 auto 0 50rem;
      width: calc(100vw - 50rem + 13rem);
      height: auto;
      margin: 0;
      z-index: 0;
      /* The routes don't run under the texts next to it. */
      mask:
        linear-gradient(90deg, #0000 3rem, #000 9rem),
        linear-gradient(#0000 4rem, #000 7rem);
      mask-composite: intersect;
    }

    .stand {
      position: absolute;
      z-index: 1;
      top: 0;
      left: max(72rem, calc(100vw - 20rem));
      height: 100%;
    }
  }
</style>
