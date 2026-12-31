import { isTouchDevice } from './device';

// PointerEvent listeners to allow vertical scrolling on touch devices

export type PointerListeners = {
  click?: (e: PointerEvent) => void;
  // chessmen: M-357, a hold function may return false: "not a hold for this button", the touch stays a tap
  hold?: 'click' | ((e: PointerEvent) => void | boolean);
  holdDuration?: number;
};

export function addPointerListeners(el: HTMLElement, listeners: PointerListeners): void {
  const { click, hold } = listeners;
  const g = { timer: 0, x: 0, y: 0 };
  const holdDuration = listeners.holdDuration ?? 500;

  const reset = (e: PointerEvent) => {
    clearTimeout(g.timer);
    el.releasePointerCapture(e.pointerId);
    el.removeEventListener('pointermove', pointermove);
    g.x = g.y = g.timer = 0;
  };

  const pointerdown = (e: PointerEvent) => {
    g.x = e.clientX; // chessmen: M-357
    g.y = e.clientY;
    g.timer = window.setTimeout(() => {
      if (!hold) return;
      if (hold === 'click') click?.(e);
      else if (hold(e) === false) return; // chessmen: M-357, a lift without moving is still a tap
      reset(e);
    }, holdDuration);
    el.addEventListener('pointermove', pointermove, { passive: false });
  };

  const pointermove = (e: PointerEvent) => {
    const dy = e.clientY - g.y;
    if (Math.abs(dy) > 12) return reset(e); // page scroll
    if (Math.abs(e.clientX - g.x) > 12) return reset(e); // chessmen: M-357, a finger sliding sideways is no tap
  };

  const pointerup = (e: PointerEvent) => {
    if (g.timer && click) click(e);
    reset(e);
    e.preventDefault();
  };

  el.addEventListener('pointerup', pointerup, { passive: false });
  el.addEventListener('pointerdown', pointerdown, { passive: true });
  el.addEventListener('pointercancel', reset, { passive: true });

  if (isTouchDevice() && hold) {
    el.addEventListener('contextmenu', e => e.preventDefault(), { passive: false });
  }
}
