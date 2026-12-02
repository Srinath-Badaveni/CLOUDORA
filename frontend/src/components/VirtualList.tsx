import React, { useEffect, useRef, useState } from 'react';

interface VirtualListProps<T> {
  items: T[];
  itemHeight: number;
  overscan?: number;
  getKey: (item: T, index: number) => string;
  renderItem: (item: T, index: number) => React.ReactNode;
}

/**
 * Lightweight window-scrolled virtualizer for long file lists/grid rows.
 * Renders all items directly for short lists (<= 36) and slices to visible window above that.
 */
export function VirtualList<T>({
  items,
  itemHeight,
  overscan = 6,
  getKey,
  renderItem,
}: VirtualListProps<T>) {
  const containerRef = useRef<HTMLDivElement>(null);
  const [range, setRange] = useState<{ start: number; end: number }>({ start: 0, end: 40 });

  useEffect(() => {
    if (items.length <= 36) {
      setRange({ start: 0, end: items.length });
      return;
    }

    let rafId = 0;
    const compute = () => {
      rafId = 0;
      const el = containerRef.current;
      if (!el) return;
      const rect = el.getBoundingClientRect();
      const viewportH = window.innerHeight || 800;
      const visibleTop = Math.max(0, -rect.top);
      const visibleBottom = Math.max(0, viewportH - rect.top);
      const start = Math.max(0, Math.floor(visibleTop / itemHeight) - overscan);
      const end = Math.min(items.length, Math.ceil(visibleBottom / itemHeight) + overscan);
      setRange((prev) => (prev.start === start && prev.end === end ? prev : { start, end }));
    };

    const schedule = () => {
      if (!rafId) rafId = window.requestAnimationFrame(compute);
    };

    compute();
    window.addEventListener('scroll', schedule, { passive: true });
    window.addEventListener('resize', schedule, { passive: true });
    return () => {
      if (rafId) window.cancelAnimationFrame(rafId);
      window.removeEventListener('scroll', schedule);
      window.removeEventListener('resize', schedule);
    };
  }, [items.length, itemHeight, overscan]);

  if (items.length <= 36) {
    return (
      <div ref={containerRef}>
        {items.map((item, idx) => (
          <React.Fragment key={getKey(item, idx)}>{renderItem(item, idx)}</React.Fragment>
        ))}
      </div>
    );
  }

  const topPad = range.start * itemHeight;
  const bottomPad = Math.max(0, (items.length - range.end) * itemHeight);
  const visible = items.slice(range.start, range.end);

  return (
    <div ref={containerRef}>
      {topPad > 0 && <div style={{ height: topPad }} aria-hidden="true" />}
      {visible.map((item, offset) => {
        const idx = range.start + offset;
        return <React.Fragment key={getKey(item, idx)}>{renderItem(item, idx)}</React.Fragment>;
      })}
      {bottomPad > 0 && <div style={{ height: bottomPad }} aria-hidden="true" />}
    </div>
  );
}
