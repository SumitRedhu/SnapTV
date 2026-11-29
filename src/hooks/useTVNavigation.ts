import { useEffect, useState, useCallback, useRef } from 'react';
import { playFocusSound, playSelectSound, playBackSound } from '../utils/sound';

interface NavigationOptions {
  onBack?: () => void;
  onEnter?: (focusedId: string | null) => void;
  enabled?: boolean;
}

const NATIVELY_FOCUSABLE_TAGS = new Set(['BUTTON', 'A', 'INPUT', 'TEXTAREA', 'SELECT']);

function ensureFocusableTabIndex(el: HTMLElement) {
  if (!NATIVELY_FOCUSABLE_TAGS.has(el.tagName) && !el.hasAttribute('tabindex')) {
    el.setAttribute('tabindex', '0');
  }
}

export function useTVNavigation(options: NavigationOptions = {}) {
  const { enabled = true } = options;
  const [focusedId, setFocusedId] = useState<string | null>(null);
  const optionsRef = useRef(options);
  optionsRef.current = options;
  const lastFocusedElRef = useRef<HTMLElement | null>(null);

  const applyFocusHighlight = useCallback((nextEl: HTMLElement | null) => {
    if (lastFocusedElRef.current && lastFocusedElRef.current !== nextEl) {
      lastFocusedElRef.current.classList.remove('is-focused');
    }
    if (nextEl) {
      ensureFocusableTabIndex(nextEl);
      nextEl.classList.add('is-focused');
      lastFocusedElRef.current = nextEl;
    } else {
      lastFocusedElRef.current = null;
    }
  }, []);

  const getAllFocusables = useCallback((): HTMLElement[] => {
    // Trap D-pad focus inside the topmost open modal/popover when present
    const openModals = document.querySelectorAll<HTMLElement>('[data-tv-modal="true"]');
    const scope: ParentNode = openModals.length > 0 ? openModals[openModals.length - 1] : document;

    const list = Array.from(
      scope.querySelectorAll<HTMLElement>('[data-tv-focusable="true"]:not([disabled])')
    ).filter((el) => {
      const rect = el.getBoundingClientRect();
      if (rect.width <= 0 || rect.height <= 0) return false;
      const style = window.getComputedStyle(el);
      return style.display !== 'none' && style.visibility !== 'hidden';
    });

    list.forEach(ensureFocusableTabIndex);
    return list;
  }, []);

  const focusElement = useCallback(
    (el: HTMLElement, playSound = true) => {
      ensureFocusableTabIndex(el);
      applyFocusHighlight(el);
      el.focus({ preventScroll: false });
      el.scrollIntoView({ behavior: 'auto', block: 'nearest', inline: 'nearest' });
      setFocusedId(el.id || null);
      if (playSound) {
        playFocusSound();
      }
    },
    [applyFocusHighlight]
  );

  const moveFocus = useCallback(
    (direction: 'up' | 'down' | 'left' | 'right') => {
      const focusables = getAllFocusables();
      if (focusables.length === 0) return;

      const activeEl = document.activeElement as HTMLElement | null;
      const byIdEl = focusedId ? document.getElementById(focusedId) : null;
      const currentEl =
        activeEl && focusables.includes(activeEl)
          ? activeEl
          : byIdEl && focusables.includes(byIdEl)
          ? byIdEl
          : null;

      if (!currentEl) {
        focusElement(focusables[0], true);
        return;
      }

      const currentRect = currentEl.getBoundingClientRect();
      const currentCenter = {
        x: currentRect.left + currentRect.width / 2,
        y: currentRect.top + currentRect.height / 2,
      };

      let bestCandidate: HTMLElement | null = null;
      let shortestDistance = Infinity;

      for (const candidate of focusables) {
        if (candidate === currentEl) continue;

        const candRect = candidate.getBoundingClientRect();
        const candCenter = {
          x: candRect.left + candRect.width / 2,
          y: candRect.top + candRect.height / 2,
        };

        const dx = candCenter.x - currentCenter.x;
        const dy = candCenter.y - currentCenter.y;

        let isValidDirection = false;
        let primaryDistance = 0;
        let secondaryDistance = 0;

        switch (direction) {
          case 'right':
            if (dx > 6 && Math.abs(dy) < Math.max(candRect.height, currentRect.height) * 2.2) {
              isValidDirection = true;
              primaryDistance = dx;
              secondaryDistance = Math.abs(dy);
            }
            break;
          case 'left':
            if (dx < -6 && Math.abs(dy) < Math.max(candRect.height, currentRect.height) * 2.2) {
              isValidDirection = true;
              primaryDistance = -dx;
              secondaryDistance = Math.abs(dy);
            }
            break;
          case 'down':
            if (dy > 6) {
              isValidDirection = true;
              primaryDistance = dy;
              secondaryDistance = Math.abs(dx);
            }
            break;
          case 'up':
            if (dy < -6) {
              isValidDirection = true;
              primaryDistance = -dy;
              secondaryDistance = Math.abs(dx);
            }
            break;
        }

        if (isValidDirection) {
          const score = primaryDistance + secondaryDistance * 2.2;
          if (score < shortestDistance) {
            shortestDistance = score;
            bestCandidate = candidate;
          }
        }
      }

      // Fallback sequential navigation within current scope (modal or page)
      if (!bestCandidate) {
        const currentIndex = focusables.indexOf(currentEl);
        if (direction === 'right' || direction === 'down') {
          bestCandidate = focusables[(currentIndex + 1) % focusables.length];
        } else if (direction === 'left' || direction === 'up') {
          bestCandidate = focusables[(currentIndex - 1 + focusables.length) % focusables.length];
        }
      }

      if (bestCandidate) {
        focusElement(bestCandidate, true);
      }
    },
    [focusedId, getAllFocusables, focusElement]
  );

  useEffect(() => {
    if (!enabled) return;

    const handleKeyDown = (e: KeyboardEvent) => {
      const target = e.target as HTMLElement | null;
      const isInput = target?.tagName === 'INPUT' || target?.tagName === 'TEXTAREA';

      // Inside inputs: allow ArrowUp/ArrowDown to escape focus cleanly on TV remotes;
      // keep typing + Left/Right cursor movement working inside text inputs.
      if (isInput) {
        if (e.key === 'ArrowUp') {
          e.preventDefault();
          (target as HTMLInputElement).blur();
          moveFocus('up');
          return;
        }
        if (e.key === 'ArrowDown') {
          e.preventDefault();
          (target as HTMLInputElement).blur();
          moveFocus('down');
          return;
        }
        if (e.key === 'Escape') {
          e.preventDefault();
          (target as HTMLInputElement).blur();
          playBackSound();
          optionsRef.current.onBack?.();
          return;
        }
        return;
      }

      switch (e.key) {
        case 'ArrowUp':
          e.preventDefault();
          moveFocus('up');
          break;
        case 'ArrowDown':
          e.preventDefault();
          moveFocus('down');
          break;
        case 'ArrowLeft':
          e.preventDefault();
          moveFocus('left');
          break;
        case 'ArrowRight':
          e.preventDefault();
          moveFocus('right');
          break;
        case 'Enter':
        case ' ':
          e.preventDefault();
          playSelectSound();
          if (optionsRef.current.onEnter) {
            optionsRef.current.onEnter(focusedId);
          }
          if (document.activeElement instanceof HTMLElement && document.activeElement !== document.body) {
            document.activeElement.click();
          } else if (lastFocusedElRef.current) {
            lastFocusedElRef.current.click();
          }
          break;
        case 'Escape':
        case 'Backspace':
          e.preventDefault();
          playBackSound();
          if (optionsRef.current.onBack) {
            optionsRef.current.onBack();
          }
          break;
      }
    };

    window.addEventListener('keydown', handleKeyDown);
    return () => window.removeEventListener('keydown', handleKeyDown);
  }, [enabled, focusedId, moveFocus]);

  // Keep state & high-contrast focus ring synced with DOM focus changes
  useEffect(() => {
    const handleFocusIn = (e: FocusEvent) => {
      const el = e.target as HTMLElement | null;
      if (el && el.getAttribute('data-tv-focusable') === 'true') {
        applyFocusHighlight(el);
        setFocusedId(el.id || null);
      }
    };

    window.addEventListener('focusin', handleFocusIn);
    return () => window.removeEventListener('focusin', handleFocusIn);
  }, [applyFocusHighlight]);

  return {
    focusedId,
    moveFocus,
    setFocusedId,
  };
}
