<script lang="ts">
  import type { Airport } from './airport.svelte'
  import type { Booking, Departure, Status } from './api'
  import { clock } from './clock'
  import { passenger } from './passenger'

  let { airport, departure, booking, status }: { airport: Airport; departure: Departure; booking: Booking; status: Status } = $props()

  const seat = $derived('seat' in booking ? `${booking.seat.row}${booking.seat.letter}` : null)
  const stamp = $derived.by(() => {
    if (status === 'Cancelled') return { text: 'Cancelled', isBad: true }
    if (booking.state === 'Aboard') return { text: 'Boarded', isBad: false }
    if (booking.state === 'NoShow') return { text: 'Missed', isBad: true }
    if (booking.state === 'Standby' && (status === 'GateClosed' || status === 'Departed')) return { text: 'Flight full', isBad: true }
    return null
  })
  const canBoard = $derived(booking.state === 'Reservation' && status === 'Boarding')

  const bars = $derived.by(() => {
    let hash = 2166136261
    for (const character of `${passenger}${departure.flight}`) hash = Math.imul(hash ^ character.charCodeAt(0), 16777619)
    const widths: { x: number; width: number }[] = []
    for (let x = 0; x < 150; ) {
      hash = Math.imul(hash ^ (hash >>> 13), 1540483477)
      const width = 1 + ((hash >>> 8) & 3)
      widths.push({ x, width })
      x += width + 1 + ((hash >>> 12) & 1) + ((hash >>> 15) & 1)
    }
    return widths
  })
</script>

<div class="desk">
  <div class="slot"></div>
  <div class="printer">
    <article class="pass" aria-label="Your boarding pass">
      <div class="main">
        <p class="airline">Blackbird Air <span>{booking.state === 'Standby' ? 'Standby' : 'Boarding pass'}</span></p>
        <p class="route">
          <span>{airport.board?.hub.code}</span>
          <svg viewBox="0 0 60 24" aria-hidden="true"><path d="M0 12 H50" stroke="currentColor" stroke-width="2.5" /><path d="M44 4 L56 12 L44 20 Z" fill="currentColor" /></svg>
          <span>{departure.destination.code}</span>
        </p>
        <dl>
          <div class="name"><dt>Passenger</dt><dd>{passenger}</dd></div>
          <div><dt>Flight</dt><dd>BLK{departure.flight}</dd></div>
          <div><dt>Boarding</dt><dd>{clock(departure.boarding)}</dd></div>
        </dl>
      </div>
      <div class="stub">
        <dl>
          <div><dt>Gate</dt><dd>{departure.gate}</dd></div>
          <div>
            {#if booking.state === 'Standby'}<dt>In line</dt><dd>{booking.place}</dd>{:else}<dt>Seat</dt><dd>{seat ?? '--'}</dd>{/if}
          </div>
        </dl>
        {#if canBoard}
          <button class="board" disabled={airport.isBusy} onclick={airport.boardFlight}>Board</button>
        {:else}
          <svg class="bars" viewBox="0 0 150 40" preserveAspectRatio="none" aria-hidden="true">
            {#each bars as { x, width } (x)}<rect {x} {width} height="40" />{/each}
          </svg>
        {/if}
      </div>
      {#if stamp}
        {#key stamp.text}<p class={['stamp', { 'is-bad': stamp.isBad }]}>{stamp.text}</p>{/key}
      {/if}
    </article>
  </div>
  {#if !stamp}
    <button class="give-up" disabled={airport.isBusy} onclick={airport.giveUp}>{booking.state === 'Standby' ? 'Leave the standby list' : 'Give up this seat'}</button>
  {/if}
</div>

<style>
  .desk {
    position: relative;
  }

  .slot {
    position: relative;
    z-index: 1;
    max-width: 43rem;
    height: 0.5rem;
    margin: 0 -0.5rem;
    border-radius: 0.25rem;
    background: #050505;
    box-shadow:
      0 1px 0 #3a3835,
      inset 0 2px 3px #000;
  }

  .printer {
    max-width: 42rem;
    margin-top: -0.25rem;
    overflow: hidden;
    padding-bottom: 1.25rem;
  }

  .pass {
    --hole: 0.5rem;
    --stub: 12.5rem;
    position: relative;
    display: flex;
    color: var(--ink);
    background: linear-gradient(#cfc4ab, var(--paper) 1.5rem);
    mask:
      radial-gradient(circle var(--hole) at calc(100% - var(--stub)) 100%, #0000 98%, #000) bottom / 100% 51% no-repeat,
      radial-gradient(circle var(--hole) at calc(100% - var(--stub)) 0, #0000 98%, #000) top / 100% 51% no-repeat;
    animation: print 1.5s steps(26) both;
  }

  .main {
    flex: 1;
    padding: 1rem 1.25rem 1rem;
  }

  .stub {
    display: flex;
    flex-direction: column;
    justify-content: space-between;
    width: var(--stub);
    padding: 1rem 1.25rem;
    border-left: 2px dashed #a99d84;
  }

  .airline {
    display: flex;
    justify-content: space-between;
    font-weight: 700;
    line-height: 1;
  }

  .airline span {
    font-weight: 500;
  }

  .route {
    display: flex;
    align-items: center;
    gap: 1rem;
    margin: 0.375rem 0 0.5rem;
    font-size: 5.25rem;
    font-weight: 700;
    line-height: 0.9;
    letter-spacing: -0.015em;
  }

  .route svg {
    width: 3.25rem;
  }

  dl {
    display: flex;
    justify-content: space-between;
    gap: 1rem;
  }

  dt {
    color: #6d6350;
    font-size: 0.9375rem;
    line-height: 1.1;
  }

  dd {
    font-size: 1.375rem;
    font-weight: 600;
    line-height: 1.1;
    white-space: nowrap;
  }

  .stub dd {
    font: 700 2.75rem/0.95 var(--sign);
  }

  .bars {
    width: 100%;
    height: 3.25rem;
    fill: var(--ink);
  }

  .board {
    height: 3.25rem;
    color: #fff;
    background: #2f7d17;
    border-radius: 3px;
    font-size: 1.625rem;
    font-weight: 700;
    line-height: 1;
    animation: call 1.3s ease-in-out infinite alternate;
  }

  .board:hover {
    background: #25660f;
  }

  .board:focus-visible {
    outline-color: var(--ink);
  }

  .stamp {
    position: absolute;
    top: 50%;
    left: 60%;
    padding: 0.125rem 0.875rem 0.25rem;
    color: #2d7a16;
    border: 0.25rem solid;
    border-radius: 0.375rem;
    font-size: 2.375rem;
    font-weight: 700;
    line-height: 1.05;
    text-transform: uppercase;
    white-space: nowrap;
    mix-blend-mode: multiply;
    transform: translate(-50%, -50%) rotate(-9deg);
    animation: stamp 0.32s cubic-bezier(0.3, 0, 0.2, 1) both;
    opacity: 0.86;
  }

  .stamp.is-bad {
    color: #b3261a;
  }

  .give-up {
    color: var(--quiet);
    text-decoration: underline;
    text-decoration-thickness: 1px;
    text-underline-offset: 0.2em;
  }

  .give-up:hover {
    color: var(--light);
  }

  @keyframes print {
    from {
      transform: translateY(-101%);
    }
  }

  @keyframes stamp {
    from {
      opacity: 0;
      transform: translate(-50%, -50%) rotate(-3deg) scale(2.1);
    }
  }

  @keyframes call {
    to {
      background: #3f9a22;
    }
  }

  @media (min-width: 1160px) {
    .give-up {
      position: absolute;
      bottom: 1.25rem;
      left: 43.25rem;
      width: 7rem;
      line-height: 1.2;
      text-align: left;
    }
  }

  @media (max-width: 560px) {
    .pass {
      --stub: 7.25rem;
    }

    .main {
      padding: 0.875rem 0.875rem;
    }

    .stub {
      padding: 0.875rem 0.75rem;
      gap: 0.75rem;
    }

    .stub dl,
    .main dl {
      flex-wrap: wrap;
      gap: 0.375rem 0.875rem;
    }

    .name {
      width: 100%;
    }

    .route {
      gap: 0.5rem;
      font-size: 3.5rem;
    }

    .route svg {
      width: 1.75rem;
    }

    dd {
      font-size: 1.25rem;
    }

    .stub dd {
      font-size: 2.25rem;
    }

    .stamp {
      top: 57%;
      left: 58%;
      padding: 0.0625rem 0.5rem 0.125rem;
      border-width: 0.1875rem;
      font-size: 1.375rem;
    }
  }

  @media (prefers-reduced-motion: reduce) {
    .pass,
    .stamp,
    .board {
      animation: none;
    }
  }
</style>
