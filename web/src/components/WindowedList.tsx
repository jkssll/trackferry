import { useLayoutEffect, useRef, useState, type ReactNode } from 'react';

export type WindowedAria = { 'aria-setsize': number; 'aria-posinset': number };

/** 计算 el 顶部相对滚动容器 ancestor 内容顶部的布局纵坐标，不受旋转/缩放 transform 影响。 */
function offsetWithin(el: HTMLElement, ancestor: HTMLElement): number {
  let top = 0;
  let cur: HTMLElement | null = el;
  while (cur && cur !== ancestor) {
    top += cur.offsetTop;
    cur = cur.offsetParent as HTMLElement | null;
  }
  if (cur === ancestor) return top;
  let base = 0;
  let a: HTMLElement | null = ancestor;
  while (a && a !== cur) {
    base += a.offsetTop;
    a = a.offsetParent as HTMLElement | null;
  }
  return top - base;
}

// 等高行沿用页面或抽屉的滚动条。按实际网格整行取，留出上下缓冲和完整滚动高度。
export function WindowedList<T>({ as: Tag = 'ol', className, items, children }: {
  as?: 'ul' | 'ol' | 'div'; className: string; items: readonly T[];
  children: (item: T, index: number, aria?: WindowedAria) => ReactNode;
}) {
  const host = useRef<HTMLElement | null>(null);
  const total = items.length;
  const large = total > 100;
  // 收藏和播放队列按页追加。首次跨过阈值时保留上一页的高度，避免浏览器把滚动位置夹回页中。
  const [range, setRange] = useState({ start: 0, end: large ? 36 : 100, before: 0, after: 0 });
  // 渲染提交前如果焦点在列表子项里，卸载该行时由下方 useLayoutEffect 接回列表容器，避免掉回页首。
  const keepFocus = large && !!host.current && !!document.activeElement &&
    document.activeElement !== host.current && host.current.contains(document.activeElement);

  useLayoutEffect(() => {
    const list = host.current;
    if (!large || !list) return;
    const sheet = list.closest('.sheet-body') as HTMLElement | null;
    const ownDialog = list.closest('dialog');
    const scroll = sheet ?? window;
    let columns = 1, stride = 0, lastWidth = -1, dirty = false;
    // 行内弹窗（非自身所在的抽屉）打开期间不能重算窗口，否则转屏/缩窄会卸载所在行导致弹窗关闭。
    const blocked = () => [...document.querySelectorAll('dialog.sheet[open]')].some((d) => d !== ownDialog);
    const update = () => {
      if (blocked()) { dirty = true; return; }
      if (!stride) return;
      const height = sheet?.clientHeight ?? innerHeight;
      const top = sheet ? sheet.scrollTop - offsetWithin(list, sheet) : -list.getBoundingClientRect().top;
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
      if (blocked()) { dirty = true; return; }
      if (!list.clientWidth || !list.firstElementChild) return;
      const style = getComputedStyle(list);
      const cols = style.gridTemplateColumns.split(' ').length;
      const gap = parseFloat(style.rowGap) || 0;
      const rowHeights: number[] = [];
      const limit = Math.min(list.children.length, cols * 12);
      for (let i = 0; i < limit; i += cols) {
        let maxH = 0;
        for (let j = i; j < Math.min(limit, i + cols); j++) {
          const h = parseFloat(getComputedStyle(list.children[j]).height);
          if (h > maxH) maxH = h;
        }
        if (maxH > 0) rowHeights.push(maxH);
      }
      if (!rowHeights.length) return;
      rowHeights.sort((a, b) => a - b);
      columns = cols;
      stride = rowHeights[Math.floor(rowHeights.length / 2)] + gap;
      lastWidth = list.clientWidth;
      dirty = false;
      update();
    };
    measure();
    // 只在列表宽度变化时重算行距，不因内容高度变化重算，避免不等高行滚过首行时总高突跳。
    const listObserver = new ResizeObserver(() => {
      if (blocked()) { dirty = true; return; }
      const w = list.clientWidth;
      if (!w) return;
      if (!stride || w !== lastWidth) measure();
    });
    listObserver.observe(list);
    const onResize = () => {
      if (blocked()) { dirty = true; return; }
      const w = list.clientWidth;
      if (!w) return;
      if (!stride || w !== lastWidth) measure();
      else update();
    };
    const sheetObserver = sheet ? new ResizeObserver(onResize) : null;
    sheetObserver?.observe(sheet!);
    const onSheetClosed = () => {
      if (dirty && !blocked()) { dirty = false; measure(); }
    };
    scroll.addEventListener('scroll', update, { passive: true });
    window.addEventListener('resize', onResize);
    window.addEventListener('trackferry:sheet-closed', onSheetClosed);
    return () => {
      listObserver.disconnect();
      sheetObserver?.disconnect();
      scroll.removeEventListener('scroll', update);
      window.removeEventListener('resize', onResize);
      window.removeEventListener('trackferry:sheet-closed', onSheetClosed);
    };
  }, [large, total, className]);

  useLayoutEffect(() => {
    const list = host.current;
    if (!keepFocus || !list) return;
    if (!list.contains(document.activeElement) &&
      (!document.activeElement || document.activeElement === document.body || document.activeElement === document.documentElement)) {
      list.focus({ preventScroll: true });
    }
  });

  // 过滤结果变少时先从头量，不能让旧的起点留下空列表。
  const active = large && range.start < total;
  const start = active ? range.start : 0;
  const visible = large ? items.slice(start, active ? range.end : 36) : items;
  return <Tag ref={(el: HTMLElement | null) => { host.current = el; }} className={className}
    tabIndex={large ? -1 : undefined}
    style={active ? { paddingTop: range.before, paddingBottom: range.after } : undefined}>
    {visible.map((item, i) => children(item, start + i, large ? { 'aria-setsize': total, 'aria-posinset': start + i + 1 } : undefined))}
  </Tag>;
}
