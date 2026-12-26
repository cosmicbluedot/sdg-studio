import { act, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { useVirtualRows } from '../hooks/useVirtualRows';

function VirtualHarness({
  count,
  threshold = 50,
  containerHeight = 160,
  itemHeight = 32,
}: {
  count: number;
  threshold?: number;
  containerHeight?: number;
  itemHeight?: number;
}) {
  const items = Array.from({ length: count }, (_, i) => `row-${i}`);
  const {
    containerRef,
    virtualItems,
    topSpacerHeight,
    bottomSpacerHeight,
    totalHeight,
    isVirtualized,
    onScroll,
    scrollToIndex,
  } = useVirtualRows<string, HTMLDivElement>({
    items,
    itemHeight,
    containerHeight,
    overscan: 2,
    threshold,
  });

  return (
    <div>
      <button type="button" onClick={() => scrollToIndex(80)}>
        Jump 80
      </button>
      <button type="button" onClick={() => scrollToIndex(0)}>
        Jump 0
      </button>
      <div
        ref={containerRef}
        data-testid="scroll-box"
        data-virtualized={String(isVirtualized)}
        data-top={topSpacerHeight}
        data-bottom={bottomSpacerHeight}
        data-total={totalHeight}
        style={{ height: containerHeight, overflow: 'auto' }}
        onScroll={onScroll}
      >
        {virtualItems.map(({ item, index }) => (
          <div key={item} data-index={index}>
            {item}
          </div>
        ))}
      </div>
    </div>
  );
}

describe('useVirtualRows', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('disables windowing at or below threshold', () => {
    render(<VirtualHarness count={50} threshold={50} />);
    const box = screen.getByTestId('scroll-box');
    expect(box).toHaveAttribute('data-virtualized', 'false');
    expect(box).toHaveAttribute('data-top', '0');
    expect(box).toHaveAttribute('data-bottom', '0');
    expect(screen.getByText('row-0')).toBeInTheDocument();
    expect(screen.getByText('row-49')).toBeInTheDocument();
  });

  it('windows items above threshold using containerHeight fallback in JSDOM and updates on scroll and scrollToIndex', () => {
    let roCallback: (() => void) | null = null;
    class MockResizeObserver {
      constructor(cb: () => void) {
        roCallback = cb;
      }
      observe() {}
      disconnect() {}
    }
    vi.stubGlobal('ResizeObserver', MockResizeObserver);

    render(<VirtualHarness count={120} threshold={50} containerHeight={160} itemHeight={32} />);
    const box = screen.getByTestId('scroll-box');
    expect(box).toHaveAttribute('data-virtualized', 'true');
    expect(box).toHaveAttribute('data-total', String(120 * 32));
    // Visible 160 / 32 = 5 rows + overscan 2 => rows 0..6
    expect(screen.getByText('row-0')).toBeInTheDocument();
    expect(screen.getByText('row-6')).toBeInTheDocument();
    expect(screen.queryByText('row-50')).not.toBeInTheDocument();

    // Scroll down to row 40 (1280px)
    act(() => {
      Object.defineProperty(box, 'scrollTop', { configurable: true, writable: true, value: 1280 });
      fireEvent.scroll(box);
    });
    expect(screen.getByText('row-40')).toBeInTheDocument();
    expect(Number(box.getAttribute('data-top'))).toBeGreaterThan(0);
    expect(Number(box.getAttribute('data-bottom'))).toBeGreaterThan(0);

    // Jump to row 80 and then back to row 0
    fireEvent.click(screen.getByRole('button', { name: 'Jump 80' }));
    expect(screen.getByText('row-80')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Jump 0' }));
    expect(screen.getByText('row-0')).toBeInTheDocument();

    // ResizeObserver callback updates viewport height cleanly
    act(() => {
      Object.defineProperty(box, 'clientHeight', { configurable: true, value: 320 });
      roCallback?.();
    });
    expect(screen.getByText('row-10')).toBeInTheDocument();
  });
});
