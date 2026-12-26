import { type RefObject, useCallback, useEffect, useMemo, useRef, useState } from 'react';

export interface UseVirtualRowsOptions<T> {
  items: readonly T[];
  itemHeight: number;
  containerHeight: number;
  overscan?: number;
  threshold?: number;
}

export interface VirtualItem<T> {
  item: T;
  index: number;
}

export interface UseVirtualRowsResult<T, E extends HTMLElement = HTMLElement> {
  containerRef: RefObject<E | null>;
  virtualItems: VirtualItem<T>[];
  startIndex: number;
  endIndex: number;
  topSpacerHeight: number;
  bottomSpacerHeight: number;
  totalHeight: number;
  isVirtualized: boolean;
  onScroll: () => void;
  scrollToIndex: (index: number) => void;
}

export function useVirtualRows<T, E extends HTMLElement = HTMLElement>({
  items,
  itemHeight,
  containerHeight,
  overscan = 6,
  threshold = 50,
}: UseVirtualRowsOptions<T>): UseVirtualRowsResult<T, E> {
  const containerRef = useRef<E | null>(null);
  const [scrollTop, setScrollTop] = useState(0);
  const [viewportHeight, setViewportHeight] = useState(containerHeight);

  const safeItemHeight = Math.max(1, itemHeight);
  const isVirtualized = items.length > threshold;
  const totalHeight = items.length * safeItemHeight;

  const syncScroll = useCallback(() => {
    const el = containerRef.current;
    if (!el) return;
    setScrollTop(el.scrollTop);
    const measured = el.clientHeight > 0 ? el.clientHeight : containerHeight;
    setViewportHeight((prev) => (prev === measured ? prev : measured));
  }, [containerHeight]);

  useEffect(() => {
    setViewportHeight(containerHeight);
  }, [containerHeight]);

  useEffect(() => {
    const el = containerRef.current;
    if (!el || !isVirtualized) return;
    syncScroll();
    el.addEventListener('scroll', syncScroll, { passive: true });
    let ro: ResizeObserver | null = null;
    if (typeof ResizeObserver !== 'undefined') {
      ro = new ResizeObserver(() => {
        const measured = el.clientHeight > 0 ? el.clientHeight : containerHeight;
        setViewportHeight((prev) => (prev === measured ? prev : measured));
      });
      ro.observe(el);
    }
    return () => {
      el.removeEventListener('scroll', syncScroll);
      ro?.disconnect();
    };
  }, [isVirtualized, containerHeight, syncScroll]);

  const { startIndex, endIndex, topSpacerHeight, bottomSpacerHeight, virtualItems } = useMemo(() => {
    if (!isVirtualized) {
      return {
        startIndex: 0,
        endIndex: items.length,
        topSpacerHeight: 0,
        bottomSpacerHeight: 0,
        virtualItems: items.map((item, index) => ({ item, index })),
      };
    }
    const effectiveHeight = viewportHeight > 0 ? viewportHeight : containerHeight;
    const visibleStart = Math.floor(Math.max(0, scrollTop) / safeItemHeight);
    const visibleCount = Math.max(1, Math.ceil(effectiveHeight / safeItemHeight));
    const start = Math.max(0, visibleStart - overscan);
    const end = Math.min(items.length, visibleStart + visibleCount + overscan);
    const slice: VirtualItem<T>[] = [];
    for (let i = start; i < end; i++) {
      slice.push({ item: items[i], index: i });
    }
    return {
      startIndex: start,
      endIndex: end,
      topSpacerHeight: start * safeItemHeight,
      bottomSpacerHeight: Math.max(0, (items.length - end) * safeItemHeight),
      virtualItems: slice,
    };
  }, [isVirtualized, items, viewportHeight, containerHeight, scrollTop, safeItemHeight, overscan]);

  const scrollToIndex = useCallback(
    (index: number) => {
      if (items.length === 0) return;
      const clamped = Math.max(0, Math.min(items.length - 1, index));
      const el = containerRef.current;
      if (!el) return;
      const effectiveHeight = el.clientHeight > 0 ? el.clientHeight : containerHeight;
      const rowTop = clamped * safeItemHeight;
      const rowBottom = rowTop + safeItemHeight;
      let nextTop = el.scrollTop;
      if (rowTop < el.scrollTop) {
        nextTop = rowTop;
      } else if (rowBottom > el.scrollTop + effectiveHeight) {
        nextTop = Math.max(0, rowBottom - effectiveHeight);
      }
      if (nextTop !== el.scrollTop) {
        el.scrollTop = nextTop;
        setScrollTop(nextTop);
      }
    },
    [items.length, containerHeight, safeItemHeight]
  );

  return {
    containerRef,
    virtualItems,
    startIndex,
    endIndex,
    topSpacerHeight,
    bottomSpacerHeight,
    totalHeight,
    isVirtualized,
    onScroll: syncScroll,
    scrollToIndex,
  };
}
