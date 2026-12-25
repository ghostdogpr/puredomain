<script lang="ts">
  import type { Airport } from './airport.svelte'
  import { isOpen, type Flight, type Seat } from './api'

  let { airport }: { airport: Airport } = $props()

  type SeatState = Flight['seats'][number]

  const flight = $derived(airport.flight)
  const own = $derived(flight?.booking && 'seat' in flight.booking ? flight.booking.seat : null)
  const seats = $derived(flight?.seats ?? [])
  const rows = $derived([...new Set(seats.map(seat => seat.row))].map(row => [row, seats.filter(seat => seat.row === row)] as const))

  const isOwn = (seat: Seat) => own?.row === seat.row && own.letter === seat.letter

  // An aircraft that had already left when it was selected isn't there, and one that leaves takes off.
  let shown = $state<number | null>(null)
  $effect(() => {
    if (!flight) shown = null
    else if (flight.status !== 'Departed') shown = flight.flight
  })
  const isShown = $derived(flight !== null && (shown === flight.flight || flight.status !== 'Departed'))

  function describe(seat: SeatState): string {
    const state = isOwn(seat) ? 'your seat' : seat.isFree ? 'free' : 'taken'
    return `Seat ${seat.row}${seat.letter}, ${state}`
  }
</script>

{#if flight && isShown}
  {#key flight.flight}
    <section class={['aircraft', { 'has-left': flight.status === 'Departed', 'is-dark': flight.status === 'Cancelled' }]} aria-label="Cabin of flight {flight.flight}">
      <svg class="wings" viewBox="0 0 1200 700" aria-hidden="true">
        <defs>
          <linearGradient id="left-wing" x1="1" x2="0">
            <stop offset="0" stop-color="#8f8879" />
            <stop offset="1" stop-color="#bdb4a3" />
          </linearGradient>
          <linearGradient id="right-wing" x1="0" x2="1">
            <stop offset="0" stop-color="#857e70" />
            <stop offset="1" stop-color="#aaa292" />
          </linearGradient>
        </defs>
        <path d="M480 60 L20 400 L10 452 L40 456 L480 300 Z" fill="url(#left-wing)" />
        <path d="M720 60 L1180 400 L1190 452 L1160 456 L720 300 Z" fill="url(#right-wing)" />
        <path d="M480 262 L60 432 M480 276 L330 330 M720 262 L1140 432 M720 276 L870 330" stroke="#6f685b" stroke-width="2" fill="none" />
        <g fill="#b5ad9c" stroke="#7a7365">
          <rect x="300" y="96" width="62" height="150" rx="28" />
          <rect x="838" y="96" width="62" height="150" rx="28" />
        </g>
        <g fill="#2a2825">
          <ellipse cx="331" cy="104" rx="25" ry="9" />
          <ellipse cx="869" cy="104" rx="25" ry="9" />
        </g>
        <circle class="light" cx="16" cy="446" r="6" fill="#ff5a4a" />
        <circle class="light" cx="1184" cy="446" r="6" fill="#6fd04a" />
      </svg>
      <svg class="hull" viewBox="0 0 272 1100" aria-hidden="true">
        <defs>
          <linearGradient id="skin">
            <stop offset="0" stop-color="#8f887a" />
            <stop offset="0.14" stop-color="#d5ccba" />
            <stop offset="0.5" stop-color="#f3ebda" />
            <stop offset="0.86" stop-color="#cfc6b4" />
            <stop offset="1" stop-color="#7f786b" />
          </linearGradient>
        </defs>
        <path d="M-4 900 L-120 1010 L-120 1046 L80 1000 Z M276 900 L392 1010 L392 1046 L192 1000 Z" fill="#b9b1a1" />
        <path d="M136 4 C70 8 6 96 2 214 V760 C2 880 60 1010 112 1100 H160 C212 1010 270 880 270 760 V214 C266 96 202 8 136 4 Z" fill="url(#skin)" />
        <path d="M84 74 L128 58 V92 L76 106 Z M188 74 L144 58 V92 L196 106 Z" fill="#23211f" />
        <path d="M58 114 L70 109 L68 128 L54 136 Z M214 114 L202 109 L204 128 L218 136 Z" fill="#23211f" />
        <path d="M130 830 H142 L146 1100 H126 Z" fill="#5DB53C" />
      </svg>
      <div class={['cabin', { 'is-open': isOpen(flight.status) && !own }]}>
        <p class="letters" aria-hidden="true"><span>A</span><span>B</span><b></b><span>C</span><span>D</span></p>
        {#each rows as [row, seats] (row)}
          <div class="row">
            {#each seats as seat, i (seat.letter)}
              {#if i === seats.length / 2}<b aria-hidden="true">{row}</b>{/if}
              <button
                class={['seat', { 'is-free': seat.isFree, 'is-own': isOwn(seat) }]}
                disabled={!seat.isFree || !isOpen(flight.status) || own !== null || airport.isBusy}
                aria-label={describe(seat)}
                title={`${seat.row}${seat.letter}`}
                onclick={() => airport.book(seat)}
              >
                {#if isOwn(seat)}
                  <svg viewBox="0 0 34 34" aria-hidden="true"><path d="M10 15.5 l5 5 l9 -10" fill="none" stroke="#0f1a0b" stroke-width="3.4" stroke-linecap="round" stroke-linejoin="round" /></svg>
                {:else if seat.isFree}
                  <span aria-hidden="true">{seat.row}{seat.letter}</span>
                {:else}
                  <svg viewBox="0 0 34 34" aria-hidden="true"><path d="M5.5 25 C5.5 15.5 28.5 15.5 28.5 25 C28.5 29 5.5 29 5.5 25 Z" fill="#6d675c" /><circle cx="17" cy="14.5" r="6.4" fill="#9c9484" /></svg>
                {/if}
              </button>
            {/each}
          </div>
        {/each}
      </div>
    </section>
  {/key}
{/if}

<style>
  .aircraft {
    --seat: 2.125rem;
    position: relative;
    width: 17rem;
    height: 56rem;
    margin: 1rem auto 0;
    animation: arrive 1.5s cubic-bezier(0.16, 0.8, 0.24, 1) both;
    filter: drop-shadow(0 1.5rem 2.5rem rgb(0 0 0 / 0.6));
  }

  .hull {
    position: absolute;
    inset: 0 0 auto;
    width: 100%;
    overflow: visible;
  }

  .wings {
    position: absolute;
    top: 17rem;
    left: 50%;
    width: 52rem;
    margin-left: -26rem;
  }

  .light {
    animation: blink 1.4s steps(1) infinite;
  }

  .cabin {
    position: absolute;
    top: 9.5rem;
    left: 1.5rem;
    right: 1.5rem;
    padding: 0.375rem 0.5rem 0.75rem;
    border-radius: 2.5rem 2.5rem 1rem 1rem;
    background: #1c1b1a;
    box-shadow:
      inset 0 0.5rem 1.25rem rgb(0 0 0 / 0.7),
      0 0 0 1px #6f695d;
  }

  .letters,
  .row {
    display: grid;
    grid-template-columns: var(--seat) var(--seat) 1fr var(--seat) var(--seat);
    gap: 0.3125rem;
    align-items: center;
  }

  .letters {
    padding-top: 0.75rem;
    color: var(--quiet);
    font: 400 0.75rem/1.75 var(--data);
    text-align: center;
  }

  .row {
    margin-bottom: 0.4375rem;
  }

  b {
    color: var(--quiet);
    font: 400 0.75rem/1 var(--data);
    text-align: center;
  }

  .seat {
    position: relative;
    width: var(--seat);
    height: var(--seat);
    border-radius: 0.625rem 0.625rem 0.375rem 0.375rem;
    background: #302e2b;
    box-shadow: inset 0 -0.3125rem 0 #24221f;
    transition:
      transform 0.16s,
      background 0.16s;
  }

  .seat svg {
    display: block;
    width: 100%;
  }

  .seat span {
    color: #4d4536;
    font: 700 0.6875rem/1 var(--data);
    position: relative;
    top: -0.125rem;
  }

  .is-free {
    background: #a79f8e;
    box-shadow: inset 0 -0.3125rem 0 #7e7768;
  }

  .is-open .is-free {
    background: #f3ead7;
    box-shadow: inset 0 -0.3125rem 0 #c2b79f;
  }

  .is-open .is-free:not(:disabled):hover,
  .is-open .is-free:not(:disabled):focus-visible {
    background: #8adb63;
    box-shadow: inset 0 -0.3125rem 0 var(--green);
    transform: scale(1.14);
  }

  .is-own {
    z-index: 1;
    background: #78cf52;
    box-shadow:
      inset 0 -0.3125rem 0 #46922b,
      0 0 0 3px #1c1b1a,
      0 0 0 5px #78cf52,
      0 0 1.5rem rgb(111 208 74 / 0.6);
  }

  .has-left {
    animation: leave 3.4s cubic-bezier(0.62, 0, 0.86, 0.34) both;
    pointer-events: none;
  }

  .is-dark {
    filter: brightness(0.42);
  }

  @keyframes arrive {
    from {
      transform: translateY(110vh);
    }
  }

  @keyframes leave {
    to {
      transform: translateY(-190vh);
      visibility: hidden;
    }
  }

  @keyframes blink {
    70% {
      opacity: 0.1;
    }
  }

  @media (max-width: 1159px) {
    .aircraft {
      --seat: 2.5rem;
      width: 20rem;
      height: 48rem;
      margin-top: 1.5rem;
    }

    .cabin {
      top: 11rem;
    }

    .wings {
      top: 17rem;
    }
  }

  @media (min-width: 1160px) {
    .aircraft {
      margin-top: 5.5rem;
    }
  }

  @media (prefers-reduced-motion: reduce) {
    .aircraft,
    .light {
      animation: none;
    }

    .has-left {
      visibility: hidden;
    }
  }
</style>
