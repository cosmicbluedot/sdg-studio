import { useState } from 'react';
import type React from 'react';

export function useSidebarResize(defaultWidth = 240, minWidth = 200, maxWidth = 380) {
  const [sidebarWidth, setSidebarWidth] = useState<number>(() => {
    try {
      const saved = Number(window.localStorage.getItem('sdg.sidebarWidth'));
      return Number.isFinite(saved) && saved >= minWidth && saved <= maxWidth ? saved : defaultWidth;
    } catch {
      return defaultWidth;
    }
  });
  const [resizingSidebar, setResizingSidebar] = useState(false);

  function handleStartSidebarResize(e: React.MouseEvent) {
    e.preventDefault();
    setResizingSidebar(true);
    const startX = e.clientX;
    const startWidth = sidebarWidth;
    let latestWidth = startWidth;
    document.body.style.cursor = 'col-resize';
    document.body.style.userSelect = 'none';

    const onMouseMove = (ev: MouseEvent) => {
      latestWidth = Math.min(maxWidth, Math.max(minWidth, startWidth + (ev.clientX - startX)));
      setSidebarWidth(latestWidth);
    };
    const onMouseUp = () => {
      setResizingSidebar(false);
      document.body.style.cursor = '';
      document.body.style.userSelect = '';
      try {
        window.localStorage.setItem('sdg.sidebarWidth', String(Math.round(latestWidth)));
      } catch {
        // ignore storage errors
      }
      window.removeEventListener('mousemove', onMouseMove);
      window.removeEventListener('mouseup', onMouseUp);
    };
    window.addEventListener('mousemove', onMouseMove);
    window.addEventListener('mouseup', onMouseUp);
  }

  return { sidebarWidth, resizingSidebar, handleStartSidebarResize };
}
