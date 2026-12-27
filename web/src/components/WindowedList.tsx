import { useLayoutEffect, useRef, useState, type ReactNode } from 'react';

// 等高行沿用页面或抽屉的滚动条。按实际网格整行取，留出上下缓冲和完整滚动高度。
export function WindowedList<T>({ as: Tag = 'ol', className, items, children }: {
  as?: 'ul' | 'ol' | 'div'; className: string; items: readonly T[];
  children: (item: T, index: number) => ReactNode;
}) {
  const host = useRef<HTMLElement | null>(null);
  const total = items.length;
  const large = total > 100;
  // 收藏和播放队列按页追加。首次跨过阈值时保留上一页的高度，避免浏览器把滚动位置夹回页中。
  const [range, setRange] = useState({ start: 0, end: large ? 36 : 100, before: 0, after: 0 });
  useLayoutEffect(() => {
    const list = host.current;
    if (!large || !list) return;
    const sheet = list.closest('.sheet-body');
    const scroll = sheet ?? window;
    let columns = 1, stride = 0;
    const update = () => {
      if (!stride) return;
      const height = sheet?.clientHeight ?? innerHeight;
      const top = (sheet?.getBoundingClientRect().top ?? 0) - list.getBoundingClientRect().top;
      const rows = Math.ceil(total / columns);
      const visible = Math.ceil(height / stride) + 1;
      const buffer = Math.max(3, Math.ceil(visible / 2));
      const first = Math.max(0, Math.min(rows - visible, Math.floor(top / stride)));
      // 每次挪半个缓冲区，慢滚时不用逐像素更新 React。
      const step = Math.max(1, Math.floor(buffer / 2));
      const start = Math.max(0, Math.floor(first / step) * step - buffer);
      const end = Math.min(rows, first - first % step + visible + buffer);
      const next = { start: start * columns, end: end * columns, before: start * stride, after: (rows - end) * stride };
      setRange(old => old.start === next.start && old.end === next.end && old.before === next.before && old.after === next.after ? old : next);
    };
    const measure = () => {
      const row = list.firstElementChild;
      if (!row) return;
      const style = getComputedStyle(list);
      columns = style.gridTemplateColumns.split(' ').length;
      stride = parseFloat(getComputedStyle(row).height) + (parseFloat(style.rowGap) || 0);
      update();
    };
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(list);
    observer.observe(sheet ?? document.body);
    scroll.addEventListener('scroll', update, { passive: true });
    window.addEventListener('resize', measure);
    return () => {
      observer.disconnect();
      scroll.removeEventListener('scroll', update);
      window.removeEventListener('resize', measure);
    };
  }, [large, total, className]);

  // 过滤结果变少时先从头量，不能让旧的起点留下空列表。
  const active = large && range.start < total;
  const start = active ? range.start : 0;
  const visible = large ? items.slice(start, active ? range.end : 36) : items;
  return <Tag ref={(el: HTMLElement | null) => { host.current = el; }} className={className}
    style={active ? { paddingTop: range.before, paddingBottom: range.after } : undefined}>
    {visible.map((item, i) => children(item, start + i))}
  </Tag>;
}
